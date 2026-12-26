// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.sha256
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.random.Random

/*
 * The phone's side of Sync Devices (#336): it connects to the desktop (src/tradebot/sync_server.py has the protocol).
 * The desktop's certificate is pinned: from the QR code, or, when found by the search, the one seen on first
 * contact, confirmed by the user comparing the pairing code both screens show.
 */

/** A desktop that answered the search, or the one a QR code names. [fingerprint] is only trusted from a QR code. */
data class FoundDesktop(val name: String, val address: String, val port: Int, val fingerprint: String)

/** A desktop this phone is paired with. */
data class PairedDesktop(val id: String, val name: String, val address: String, val port: Int, val fingerprint: String, val synced: Long = 0)

class SyncException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The six digits both screens show when pairing without a QR code (the desktop's `pairing_code`). */
fun pairingCode(certFingerprint: String, phoneNonce: String, desktopNonce: String): String {
    val h = sha256("tradebot-pair\n$certFingerprint\n$phoneNonce\n$desktopNonce".encodeToByteArray())
    var n = 0UL
    for (i in 0 until 8) n = (n shl 8) or (h[i].toULong() and 0xffUL)
    return (n % 1_000_000UL).toString().padStart(6, '0')
}

fun commitment(nonce: String): String = sha256("tradebot-commit\n$nonce".encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

private fun nonce(): String = Random.Default.nextBytes(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

/** A scanned `tradebot-sync://<address>:<port>?fp=<fingerprint>&s=<secret>&a=<other address>…`; null for anything else. */
data class QrPairing(val addresses: List<String>, val port: Int, val fingerprint: String, val secret: String) {
    companion object {
        fun parse(text: String): QrPairing? {
            val rest = text.trim().removePrefix("tradebot-sync://").takeIf { it != text.trim() } ?: return null
            val (host, query) = rest.split('?', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            val address = host.substringBeforeLast(':')
            val port = host.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val args = query.split('&').mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 } }
            val fp = args.firstOrNull { it[0] == "fp" }?.get(1)?.lowercase()?.takeIf { it.length == 64 && it.all { c -> c in "0123456789abcdef" } } ?: return null
            val secret = args.firstOrNull { it[0] == "s" }?.get(1)?.takeIf { it.isNotEmpty() } ?: return null
            if (address.isEmpty()) return null
            return QrPairing(listOf(address) + args.filter { it[0] == "a" && it[1].isNotEmpty() }.map { it[1] }, port, fp, secret)
        }
    }
}

/** The paired desktops (in the store) and their tokens (in the Keystore), this phone's id, and the bases. */
class SyncPairings(private val store: KeyValueStore, private val secrets: SecretStore) {
    val deviceId: String
        get() = store.get(KEY_DEVICE) ?: ("phone-" + nonce()).also { store.put(KEY_DEVICE, it) }

    fun all(): List<PairedDesktop> = runCatching {
        (Json.parseToJsonElement(store.get(KEY_PAIRED) ?: return emptyList()) as JsonArray).map { e ->
            val o = e.jsonObject
            fun s(k: String) = o[k]?.jsonPrimitive?.contentOrNull.orEmpty()
            PairedDesktop(s("id"), s("name"), s("address"), s("port").toInt(), s("fingerprint"), s("synced").toLongOrNull() ?: 0)
        }
    }.getOrDefault(emptyList())

    fun token(id: String): String? = secrets.get(KEY_TOKEN + id)

    fun add(d: PairedDesktop, token: String) {
        secrets.put(KEY_TOKEN + d.id, token)
        save(all().filter { it.id != d.id } + d)
        store.remove(KEY_BASE + d.id)
    }

    fun update(d: PairedDesktop) = save(all().map { if (it.id == d.id) d else it })

    fun remove(id: String) {
        secrets.remove(KEY_TOKEN + id)
        store.remove(KEY_BASE + id)
        save(all().filter { it.id != id })
    }

    fun base(id: String): Map<String, String> = runCatching {
        Json.parseToJsonElement(store.get(KEY_BASE + id) ?: return emptyMap()).jsonObject.mapValues { it.value.jsonPrimitive.content }
    }.getOrDefault(emptyMap())

    fun saveBase(id: String, base: Map<String, String>) = store.put(KEY_BASE + id, JsonObject(base.mapValues { JsonPrimitive(it.value) }).toString())

    private fun save(list: List<PairedDesktop>) = store.put(KEY_PAIRED, JsonArray(list.map { d ->
        buildJsonObject {
            put("id", d.id); put("name", d.name); put("address", d.address); put("port", d.port.toString())
            put("fingerprint", d.fingerprint); put("synced", d.synced.toString())
        }
    }).toString())

    companion object {
        const val KEY_DEVICE = "sync.device"
        const val KEY_PAIRED = "sync.paired"
        const val KEY_TOKEN = "sync.token."
        const val KEY_BASE = "sync.base."
    }
}

/** What a sync would do, for the phone's preview and the conflict choices. */
data class SyncPreview(
    val desktop: String,
    /** Records the phone receives / sends. */
    val take: List<Record>,
    val give: List<Record>,
    /** Key -> (the phone's version, the desktop's). */
    val conflicts: Map<String, Pair<Record, Record>>,
    /** Both sides' key -> digest when the sync started: the next base is built from them. */
    val mine: Map<String, String> = emptyMap(),
    val theirs: Map<String, String> = emptyMap(),
) {
    val isEmpty: Boolean get() = take.isEmpty() && give.isEmpty() && conflicts.isEmpty()

    /** The conflicts whose file on the computer goes on longer than the phone's: the choice to start from. */
    val newerThere: Set<String> get() = conflicts.filterValues { (phone, desktop) -> endsEarlier(phone, desktop) }.keys
}

/**
 * Talks to one desktop. [client] is pinned to the desktop's certificate ([createPinnedHttpClient]); [seen] is the
 * fingerprint it saw (for the pairing code when no QR code pinned it). [poll] waits between status requests.
 */
class SyncClient(
    private val client: HttpClient,
    private val address: String,
    private val port: Int,
    private val seen: () -> String?,
    private val poll: suspend () -> Unit = { delay(1_000) },
) {
    private val base get() = "https://${if (':' in address) "[$address]" else address}:$port"

    /** Starts pairing by code; returns the code to show, and the wait for the desktop's answer (a token or null). */
    suspend fun pairByCode(device: String, name: String): Pair<String, suspend () -> String?> {
        val mine = nonce()
        val start = post("/pair/start", null, buildJsonObject { put("device", device); put("name", name); put("commit", commitment(mine)) })
        val fp = seen() ?: throw SyncException("The desktop's certificate wasn't seen.")
        post("/pair/reveal", null, buildJsonObject { put("device", device); put("nonce", mine) })
        return pairingCode(fp, mine, start.str("nonce")) to { awaitPairing(device) }
    }

    /** Pairs with the QR code's secret (the code was pinned by the client already); the token. */
    suspend fun pairByQr(device: String, name: String, secret: String): String {
        post("/pair/start", null, buildJsonObject { put("device", device); put("name", name); put("secret", secret) })
        return awaitPairing(device) ?: throw SyncException("The desktop refused the QR code.")
    }

    private suspend fun awaitPairing(device: String): String? {
        while (true) {
            val r = get("/pair/status?device=$device", null)
            when (r.str("state")) {
                "accepted" -> return r.str("token")
                "declined" -> return null
            }
            poll()
        }
    }

    /**
     * Asks the desktop to sync; once accepted there, the plan against [mine] and the [base] of the last sync. A file that
     * would replace one that goes on longer is a conflict to settle, whichever side changed (#412).
     */
    suspend fun start(token: String, desktop: String, mine: Map<String, Record>, base: Map<String, String>): Pair<String, SyncPreview>? {
        val digests = JsonObject(mine.mapValues { JsonPrimitive(it.value.digest) })
        val session = post("/sync/start", token, buildJsonObject {
            put("digests", digests)
            put("rebuilt", JsonArray(mine.values.filter { it.rebuilt }.map { JsonPrimitive(it.key) })) // for the computer's own count ([yieldRebuilt])
        }).str("session")
        var theirs: Map<String, String>
        while (true) {
            val r = get("/sync/status?session=$session", token)
            when (r.str("state")) {
                "declined" -> return null
                "accepted" -> {
                    theirs = r["digests"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
                    break
                }
            }
            poll()
        }
        val p = plan(yieldRebuilt(mine, theirs).mapValues { it.value.digest }, theirs, base)
        val replaced = p.give.filter { it.startsWith("doc:") && theirs[it].let { d -> d != null && d != DELETED } }
        val fetched = records(token, session, p.take + p.conflicts + replaced)
        val replace = fetched.values.filter { replacesRebuilt(mine[it.key], it) }.map { it.key }.toSet()
        val give = p.give + replace
        val take = p.take - replace
        val older = give.filter { k -> fetched[k]?.let { endsEarlier(mine.getValue(k), it) } == true } +
            take.filter { k -> mine[k]?.let { endsEarlier(fetched[k] ?: return@let false, it) } == true }
        val preview = SyncPreview(
            desktop,
            take = (take - older.toSet()).mapNotNull { fetched[it] },
            give = (give - older.toSet()).map { mine.getValue(it) },
            conflicts = (p.conflicts - replace + older).mapNotNull { k -> fetched[k]?.let { k to (mine.getValue(k) to it) } }.toMap(),
            mine = mine.mapValues { it.value.digest },
            theirs = theirs,
        )
        return session to preview
    }

    private suspend fun records(token: String, session: String, keys: List<String>): Map<String, Record> {
        if (keys.isEmpty()) return emptyMap()
        val r = post("/sync/records", token, buildJsonObject { put("session", session); put("keys", JsonArray(keys.map { JsonPrimitive(it) })) })
        return (r["records"] as? JsonArray).orEmpty().map { recordOf(it) }.associateBy { it.key }
    }

    /**
     * Finishes a sync: [side] applies what the phone takes (and the conflicts [keepDesktop] chose the desktop's
     * version for), the rest of the conflicts and [SyncPreview.give] go to the desktop, and both keep the merged
     * digests as the next base, except records one side couldn't write. Returns the base and the errors.
     */
    suspend fun finish(token: String, session: String, preview: SyncPreview, keepDesktop: Set<String>, side: PhoneSide, oldBase: Map<String, String>): Pair<Map<String, String>, List<String>> {
        val take = preview.take + preview.conflicts.filterKeys { it in keepDesktop }.values.map { it.second }
        val give = preview.give + preview.conflicts.filterKeys { it !in keepDesktop }.values.map { it.first }
        val failedHere = side.apply(take)
        val base = (preview.mine + preview.theirs + take.associate { it.key to it.digest } + give.associate { it.key to it.digest }).toMutableMap()
        for (k in failedHere.keys) if (k in oldBase) base[k] = oldBase.getValue(k) else base.remove(k)
        val body = buildJsonObject {
            put("session", session)
            put("records", JsonArray(give.map { recordJson(it) }))
            put("base", JsonObject(base.mapValues { JsonPrimitive(it.value) }))
        }
        val r = post("/sync/apply", token, body)
        val failedThere = (r["errors"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
        return base to (failedHere.values.toList() + failedThere)
    }

    suspend fun unpair(token: String) {
        post("/unpair", token, JsonObject(emptyMap()))
    }

    private suspend fun get(path: String, token: String?): JsonObject = answer { client.get(base + path) { token?.let { header("Authorization", "Bearer $it") } } }

    private suspend fun post(path: String, token: String?, body: JsonObject): JsonObject = answer {
        client.post(base + path) {
            token?.let { header("Authorization", "Bearer $it") }
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
    }

    private suspend fun answer(call: suspend () -> HttpResponse): JsonObject {
        val r = try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SyncException("The desktop can't be reached: ${e.message ?: e::class.simpleName}", e)
        }
        val o = runCatching { Json.parseToJsonElement(r.bodyAsText()).jsonObject }.getOrNull()
        if (!r.status.isSuccess()) {
            throw SyncException(o?.get("error")?.jsonPrimitive?.contentOrNull ?: "The desktop answered ${r.status.value}.")
        }
        return o ?: throw SyncException("The desktop's answer wasn't readable.")
    }

    private fun JsonObject.str(key: String): String = this[key]?.jsonPrimitive?.contentOrNull ?: throw SyncException("The desktop's answer lacks $key.")

    companion object {
        fun recordJson(r: Record): JsonElement = buildJsonObject {
            put("key", r.key)
            put("data", r.data?.let { d -> JsonObject(d.mapValues { JsonPrimitive(it.value) }) } ?: JsonNull)
        }

        fun recordOf(e: JsonElement): Record {
            val o = e.jsonObject
            val data = o["data"]?.takeIf { it !is JsonNull }?.jsonObject?.mapValues { it.value.jsonPrimitive.content }
            return Record(o.getValue("key").jsonPrimitive.content, data)
        }
    }
}
