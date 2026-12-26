// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.account.Fill
import io.github.damarxrider.tradebot.account.Journal
import io.github.damarxrider.tradebot.account.PortfolioState
import io.github.damarxrider.tradebot.account.pyFloat
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.sha256
import io.github.damarxrider.tradebot.zlibCompress
import io.github.damarxrider.tradebot.zlibDecompress
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/*
 * Syncing the portfolio with the desktop (#336), the desktop's `tradebot.sync` (src/tradebot/sync.py): journal fills
 * row by row (`fill:<id>`, a deletion as a tombstone) and broker documents as whole files (`doc:<broker>:<kind>`:
 * Scalable's transaction export, a holdings file, a trades file; packed, see [pack]), merged three-way against what both devices had
 * after their last sync. Keys and digests must be the desktop's to the byte (android/tools/sync_goldens.py checks).
 */

/** The digest of a tombstone. */
const val DELETED = "deleted"

/** Broker -> its document kinds (the desktop's `DOCUMENTS`). */
val DOCUMENTS = mapOf("scalable" to listOf("transactions", "holdings", "trades"), "traderepublic" to listOf("holdings", "trades"))

private fun hex(bytes: ByteArray): String = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

private fun hash(text: String): String = hex(sha256(text.encodeToByteArray()))

/** SHA-256 of the fields sorted by name, one `name=value` line each, backslashes and line breaks escaped. */
fun digest(data: Map<String, String>): String =
    hash(data.keys.sorted().joinToString("\n") { k -> "$k=" + data.getValue(k).replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r") })

/** A fill as a record's fields: every value text, numbers as Python writes them, the time in epoch milliseconds. */
fun fillData(f: Fill): Map<String, String> = mapOf(
    "time" to f.time.toString(), "mode" to f.mode, "broker" to f.broker, "bot" to f.bot, "symbol" to f.symbol,
    "side" to f.side, "amount" to pyFloat(f.amount), "price" to pyFloat(f.price), "fee" to pyFloat(f.fee),
    "order_id" to f.orderId, "status" to f.status, "note" to f.note, "tags" to f.tags,
)

/** `fill:` and 20 hex digits of what identifies the fill: broker and order id, else time, symbol, side, amount, price. */
fun fillKey(data: Map<String, String>): String {
    val basis = if (data.getValue("order_id").isNotEmpty()) "order\n${data["broker"]}\n${data["order_id"]}"
    else listOf("fill", data["time"], data["symbol"], data["side"], data["amount"], data["price"]).joinToString("\n")
    return "fill:" + hash(basis).take(20)
}

fun docKey(broker: String, kind: String) = "doc:$broker:$kind"

/**
 * A document as it is sent and kept here: zlib at the best ratio, base64 (an export shrinks five- to tenfold). Its
 * digest is the plain text's ([docDigest]), so it doesn't matter which zlib packed it.
 */
fun pack(text: String): String = Base64.encode(zlibCompress(text.encodeToByteArray()))

/** The text of [pack]; throws [IllegalArgumentException] on anything that isn't one. */
fun unpack(packed: String): String = try {
    zlibDecompress(Base64.decode(packed)).decodeToString(throwOnInvalidSequence = true)
} catch (e: IllegalArgumentException) {
    throw IllegalArgumentException("not a packed document: ${e.message}", e)
} catch (e: CharacterCodingException) {
    throw IllegalArgumentException("not a packed document: ${e.message}", e)
}

/** A document's version: the digest of its plain text. */
fun docDigest(text: String): String = digest(mapOf("text" to text))

/**
 * A record; [data] null is a tombstone. A document's data is `{"packed": …}` and its digest the plain text's,
 * taken from [known] when the side already has it (the phone keeps it with the packed text). [rebuilt]: a document
 * rebuilt from what an import kept, here ([rebuiltDocument]) or on another phone, which yields to the computer's file.
 */
data class Record(val key: String, val data: Map<String, String>?, private val known: String? = null, val rebuilt: Boolean = false) {
    val digest: String by lazy {
        when {
            data == null -> DELETED
            known != null -> known
            key.startsWith("doc:") -> docDigest(unpack(data.getValue("packed")))
            else -> digest(data)
        }
    }
}

/** The keys this side gives, takes, and the conflicts (changed differently on both since the last sync). */
data class Plan(val give: List<String> = emptyList(), val take: List<String> = emptyList(), val conflicts: List<String> = emptyList()) {
    val isEmpty: Boolean get() = give.isEmpty() && take.isEmpty() && conflicts.isEmpty()
}

/**
 * Three-way merge of two sides' key -> digest against the digests of the last sync: a key on one side only goes to
 * the other (a tombstone the other never knew of has nothing to delete); unchanged here takes theirs, unchanged
 * there gives mine, changed differently on both is a conflict.
 */
fun plan(mine: Map<String, String>, theirs: Map<String, String>, base: Map<String, String>): Plan {
    val give = mutableListOf<String>()
    val take = mutableListOf<String>()
    val conflicts = mutableListOf<String>()
    for (key in (mine.keys + theirs.keys).sorted()) {
        val m = mine[key]
        val t = theirs[key]
        val b = base[key]
        when {
            m == t -> {}
            m == null -> if (t != DELETED) take += key
            t == null -> if (m != DELETED) give += key
            m == b -> take += key
            t == b -> give += key
            else -> conflicts += key
        }
    }
    return Plan(give, take, conflicts)
}

/**
 * [mine] without the documents rebuilt here that the computer has another file of: the computer's is taken, as when this
 * phone had none (before #407), so a rebuilt file never replaces an export nor stands against one as a conflict.
 */
fun yieldRebuilt(mine: Map<String, Record>, theirs: Map<String, String>): Map<String, Record> =
    mine.filterNot { (key, r) -> r.rebuilt && theirs[key].let { it != null && it != r.digest } }

/** True when the computer's version of a document, [theirs], is a rebuilt export and [mine] a real one: this phone's is sent, whatever the plan said. */
fun replacesRebuilt(mine: Record?, theirs: Record): Boolean =
    mine != null && !mine.rebuilt && theirs.key == docKey("scalable", "transactions") && packedRebuilt(theirs.data?.get("packed"))

/** The last day in a transactions or trades file's date column (dates as 2026-12-31); null for any other record or without one. */
fun newestDay(r: Record): Day? {
    val packed = r.data?.get("packed") ?: return null
    if (!r.key.startsWith("doc:") || r.key.endsWith(":holdings")) return null
    val lines = runCatching { unpack(packed) }.getOrNull()?.lines() ?: return null
    val delimiter = if (';' in lines.first()) ';' else ','
    val column = lines.first().removePrefix("\uFEFF").split(delimiter).indexOfFirst { it.trim().trim('"').equals("date", ignoreCase = true) }
    if (column < 0) return null
    return lines.drop(1).mapNotNull { line -> line.split(delimiter).getOrNull(column)?.trim()?.trim('"')?.takeIf { it.length == 10 }?.let { Day.parse(it) } }.maxByOrNull { it.epochDay }
}

/** True when [older]'s file ends on an earlier day than [newer]'s: taking it would lose the days since (#412). */
fun endsEarlier(older: Record, newer: Record): Boolean {
    val a = newestDay(older) ?: return false
    val b = newestDay(newer) ?: return false
    return a.epochDay < b.epochDay
}

private fun packedRebuilt(packed: String?): Boolean = packed != null && runCatching { isRebuilt(unpack(packed)) }.getOrDefault(false)

/**
 * Where the phone keeps a document: the holdings file as plain text where the Portfolio reads it, the others only
 * for a sync, packed with their digest ([saveDocument]).
 */
fun documentStoreKey(broker: String, kind: String): String = if (kind == "holdings") "holdings.$broker" else "sync.doc.$broker.$kind"

/** Keeps an imported transactions or trades file for the next sync: packed, with its digest, and marked when it is a rebuilt export ([isRebuilt]), which never passes for a real one. */
fun saveDocument(store: KeyValueStore, broker: String, kind: String, text: String) {
    store.put(documentStoreKey(broker, kind), buildJsonObject { put("digest", docDigest(text)); put("packed", pack(text)); if (isRebuilt(text)) put("rebuilt", true) }.toString())
}

/** True when the kept transactions file is a rebuilt export another device sent ([saveDocument]). */
private fun keptIsRebuilt(store: KeyValueStore, broker: String, kind: String): Boolean = kind == "transactions" &&
    runCatching { Json.parseToJsonElement(store.get(documentStoreKey(broker, kind)).orEmpty()).jsonObject["rebuilt"]?.jsonPrimitive?.booleanOrNull }.getOrNull() == true

/** The packed document and its digest as [saveDocument] kept it (or a holdings file, packed here); null without one. */
fun loadDocument(store: KeyValueStore, broker: String, kind: String): Pair<String, String>? {
    val raw = store.get(documentStoreKey(broker, kind))?.takeIf { it.isNotBlank() } ?: return null
    if (kind == "holdings") return pack(raw) to docDigest(raw)
    val o = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
    val packed = o["packed"]?.jsonPrimitive?.contentOrNull ?: return null
    return packed to (o["digest"]?.jsonPrimitive?.contentOrNull ?: return null)
}

/**
 * True when a Scalable export was imported here before the phone kept exports for a sync (v2.46.0) and the export
 * rebuilt from its ledger and dividends ([rebuiltDocument]) wouldn't read back the same: there is no file to send, so
 * the computer can't have that history until the export is imported again.
 */
fun scalableExportMissing(store: KeyValueStore): Boolean =
    hasScalableImport(store) && (loadDocument(store, "scalable", "transactions") == null || keptIsRebuilt(store, "scalable", "transactions")) &&
        rebuiltDocument(store, "scalable", "transactions") == null

/** The brokers whose trades file was imported here before the phone kept it, and can't be rebuilt from its share changes: their titles, for the same message. */
fun tradesFilesMissing(store: KeyValueStore): List<String> = DOCUMENTS.keys.filter { broker ->
    store.get(PortfolioState.KEY_TRADES + broker).let { !it.isNullOrBlank() && it != "[]" } &&
        loadDocument(store, broker, "trades") == null && rebuiltDocument(store, broker, "trades") == null
}.map { BROKER_TITLES[it] ?: it }

/** Deleted fills' keys -> when, in the store, so a deletion reaches the desktop. */
class Tombstones(private val store: KeyValueStore) {
    fun all(): Map<String, Long> = runCatching {
        Json.parseToJsonElement(store.get(KEY) ?: return emptyMap()).jsonObject.mapValues { it.value.jsonPrimitive.longOrNull ?: 0L }
    }.getOrDefault(emptyMap())

    fun add(key: String, now: Long) = save(all() + (key to now))

    fun remove(key: String) {
        val all = all()
        if (key in all) save(all - key)
    }

    private fun save(map: Map<String, Long>) = store.put(KEY, JsonObject(map.mapValues { JsonPrimitive(it.value) }).toString())

    companion object {
        const val KEY = "sync.tombstones"
    }
}

/**
 * The phone's records: the journal's fills and tombstones, and the broker documents imported here (rebuilt from the
 * parsed data when an import before v2.46.0 didn't keep the file, #407). Applying writes
 * the journal, and hands a received document to [importDocument] (the app's own import: holdings, ledger and
 * dividends rebuilt from it), which returns an error message or null.
 */
class PhoneSide(
    private val journal: Journal,
    private val store: KeyValueStore,
    private val now: () -> Long,
    /** The setting kinds (#345); null syncs fills and documents only. */
    private val settings: (() -> List<SettingKind>)? = null,
    private val importDocument: suspend (broker: String, kind: String, text: String) -> String?,
) {
    private val tombstones = Tombstones(store)
    private val held = HeldSettings(store)

    /** Every record; [base], the last sync's digests with that computer, tells which settings were deleted here since. */
    fun records(base: Map<String, String> = emptyMap()): Map<String, Record> {
        val out = LinkedHashMap<String, Record>()
        for (f in journal.fills) {
            val data = fillData(f)
            out[fillKey(data)] = Record(fillKey(data), data)
        }
        for (key in tombstones.all().keys) if (key !in out) out[key] = Record(key, null)
        for ((broker, kinds) in DOCUMENTS) for (kind in kinds) {
            val key = docKey(broker, kind)
            val kept = loadDocument(store, broker, kind)
            if (kept != null) out[key] = Record(key, mapOf("packed" to kept.first), kept.second, keptIsRebuilt(store, broker, kind))
            else rebuiltDocument(store, broker, kind)?.let { out[key] = Record(key, mapOf("packed" to pack(it)), docDigest(it), rebuilt = true) }
        }
        settings?.let { out.putAll(settingRecords(it(), held.load(), base)) }
        return out
    }

    /** Writes received records; key -> why, of the documents that couldn't be imported. */
    suspend fun apply(records: List<Record>): Map<String, String> {
        val local = journal.fills.associateBy { fillKey(fillData(it)) }
        val errors = LinkedHashMap<String, String>()
        for (r in records) {
            when {
                r.key.startsWith("fill:") -> applyFill(r, local[r.key])
                r.key.startsWith("doc:") && r.data != null -> {
                    val (_, broker, kind) = r.key.split(':', limit = 3)
                    if (kind !in DOCUMENTS[broker].orEmpty()) continue
                    val text = try {
                        unpack(r.data.getValue("packed"))
                    } catch (e: IllegalArgumentException) {
                        errors[r.key] = "${r.key}: ${e.message}"
                        continue
                    }
                    // a rebuilt export can have another cost than the import it came from: over an import of its own this phone
                    // keeps what it has, and the file only as what the computer has, so the next sync is a no-op
                    val error = if (isRebuilt(text) && hasScalableImport(store)) null else importDocument(broker, kind, text)
                    if (error != null) errors[r.key] = error else if (kind != "holdings") saveDocument(store, broker, kind, text)
                }
            }
        }
        settings?.let { kinds ->
            val h = held.load()
            errors.putAll(applySettings(kinds(), h, records))
            held.save(h)
        }
        return errors
    }

    private fun applyFill(r: Record, local: Fill?) {
        if (local != null) journal.delete(local.id, keepTombstone = false)
        val d = r.data
        if (d == null) {
            tombstones.add(r.key, now())
            return
        }
        tombstones.remove(r.key)
        journal.record(
            d.getValue("symbol"), d.getValue("side"), d.getValue("amount").toDouble(), d.getValue("price").toDouble(), d.getValue("time").toLong(),
            fee = d.getValue("fee").toDouble(), mode = d.getValue("mode"), broker = d.getValue("broker"), bot = d.getValue("bot"),
            orderId = d.getValue("order_id"), status = d.getValue("status"), note = d.getValue("note"), tags = d.getValue("tags"),
        )
    }
}

private val BROKER_TITLES = mapOf("scalable" to "Scalable Capital", "traderepublic" to "Trade Republic")

/** One line for the preview: `buy 2 SAP.DE · 2026-03-02`, `Scalable Capital trades file` (the desktop's `describe`). */
fun describe(r: Record): String {
    if (r.key.startsWith(SETTING)) return describeSetting(r.key, r.data)
    if (r.key.startsWith("doc:")) {
        val (_, broker, kind) = r.key.split(':', limit = 3)
        return "${BROKER_TITLES[broker] ?: broker} $kind file"
    }
    val d = r.data ?: return "a deleted trade"
    val amount = d["amount"]?.toDoubleOrNull()?.let { io.github.damarxrider.tradebot.account.plainNumber(it) } ?: d["amount"]
    val day = d["time"]?.toLongOrNull()?.let { Day.ofMillis(it).toString() }.orEmpty()
    return "${d["side"]} $amount ${d["symbol"]} · $day"
}

/** How the phone's and the computer's versions of one record differ, for a conflict. */
fun differences(phone: Record, desktop: Record): List<String> {
    val a = phone.data
    val b = desktop.data
    if (a == null) return listOf("deleted on this phone, changed on the computer")
    if (b == null) return listOf("changed on this phone, deleted on the computer")
    if (phone.key.startsWith("doc:")) {
        val here = newestDay(phone)
        val there = newestDay(desktop)
        return listOf(if (here == null || there == null || here == there) "a different file on each side" else "up to $here on this phone, up to $there on the computer")
    }
    if (phone.key.startsWith(SETTING)) return listOf("changed differently on each side")
    return (a.keys + b.keys).filter { a[it] != b[it] }.sorted().map { k ->
        val label = k.replace('_', ' ')
        "$label: “${a[k].orEmpty()}” here, “${b[k].orEmpty()}” on the computer"
    }
}
