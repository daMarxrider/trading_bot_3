// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.account.PortfolioState
import io.github.damarxrider.tradebot.account.BASE_CURRENCY
import io.github.damarxrider.tradebot.account.PORTFOLIO_CURRENCIES
import io.github.damarxrider.tradebot.account.pyFloat
import io.github.damarxrider.tradebot.alerts.Alert
import io.github.damarxrider.tradebot.alerts.AlertKind
import io.github.damarxrider.tradebot.alerts.AlertStore
import io.github.damarxrider.tradebot.alerts.PriceOp
import io.github.damarxrider.tradebot.chart.Drawing
import io.github.damarxrider.tradebot.chart.DrawingStore
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.news.NEWS_SOURCES
import io.github.damarxrider.tradebot.scanner.FilterOp
import io.github.damarxrider.tradebot.scanner.ScanFilter
import io.github.damarxrider.tradebot.settings.AppSettings
import io.github.damarxrider.tradebot.studies.StudyStore
import io.github.damarxrider.tradebot.studies.layoutJson
import io.github.damarxrider.tradebot.studies.readLayout
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.Watchlist
import io.github.damarxrider.tradebot.symbols.Watchlists
import io.github.damarxrider.tradebot.wallets.Chain
import io.github.damarxrider.tradebot.wallets.DECOY_DEFAULT
import io.github.damarxrider.tradebot.wallets.Decoy
import io.github.damarxrider.tradebot.wallets.WalletStore
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/*
 * Syncing the user's settings with the desktop (#345), the desktop's `tradebot.sync_settings`: watchlists, wallets,
 * alerts, the portfolio setup, chart layouts and drawings, news sources. Each item is a record `set:<kind>:<id>` whose
 * one field `json` is the item as canonical JSON ([canonical]), so both apps hash the same bytes. Deletions come from
 * the last sync's base, a value this app keeps only in part is held and offered back while unchanged here, and the
 * defaults ([settingDefaults]) stand in for a missing base. android/tools/sync_goldens.py checks the bytes.
 */

const val SETTING = "set:"

private fun jsonString(s: String): String = buildString {
    append('"')
    for (ch in s) {
        when {
            ch == '"' || ch == '\\' -> append('\\').append(ch)
            ch == '\n' -> append("\\n")
            ch == '\r' -> append("\\r")
            ch == '\t' -> append("\\t")
            ch.code < 0x20 -> append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            else -> append(ch)
        }
    }
    append('"')
}

/**
 * [value] as the JSON both apps write the same way: objects with sorted keys, no spaces, numbers as Python writes a
 * float (`20.0`, `1e-05`), text unescaped but for quotes, backslashes and control characters.
 */
fun canonical(value: JsonElement): String = when (value) {
    is JsonNull -> "null"
    is JsonPrimitive -> when {
        value.isString -> jsonString(value.content)
        value.content == "true" || value.content == "false" -> value.content
        else -> {
            val d = value.content.toDoubleOrNull() ?: throw IllegalArgumentException("not a number: ${value.content}")
            require(d.isFinite()) { "not a finite number: ${value.content}" }
            pyFloat(d)
        }
    }
    is JsonArray -> value.joinToString(",", "[", "]") { canonical(it) }
    is JsonObject -> value.keys.sorted().joinToString(",", "{", "}") { k -> jsonString(k) + ":" + canonical(value.getValue(k)) }
}

fun setting(key: String, value: JsonElement): Record = Record(key, mapOf("json" to canonical(value)))

/**
 * One kind of setting on the phone: [items] key -> value of what it has; [write] saves a received value (null deletes
 * it; a kind that never deletes ignores that); [normal] is what the phone keeps of a value, null when it can't keep it.
 * Kinds are applied in their order in the list.
 */
class SettingKind(
    val prefix: String,
    val items: () -> Map<String, JsonElement>,
    val write: (key: String, value: JsonElement?) -> Unit,
    val normal: (JsonElement) -> JsonElement? = { it },
)

private fun kindOf(kinds: List<SettingKind>, key: String) = kinds.firstOrNull { key.startsWith(it.prefix) }

private fun normalText(kind: SettingKind, text: String): String? = try {
    kind.normal(Json.parseToJsonElement(text))?.let(::canonical)
} catch (e: SerializationException) {
    null
} catch (e: IllegalArgumentException) {
    null
}

/**
 * The phone's setting records: its items (the held value while the item is what the phone made of it), held items it
 * can't keep, held keys of unknown kinds, and a tombstone for each item of a known kind the last sync had that is gone.
 */
fun settingRecords(kinds: List<SettingKind>, held: Map<String, String>, base: Map<String, String>): Map<String, Record> {
    val out = LinkedHashMap<String, Record>()
    for (kind in kinds) {
        val items = try {
            kind.items()
        } catch (e: IllegalArgumentException) {
            continue // one unreadable setting never stops the rest of the sync
        } catch (e: IllegalStateException) {
            continue
        }
        for ((key, value) in items) {
            var text = try {
                canonical(value)
            } catch (e: IllegalArgumentException) {
                continue
            }
            val h = held[key]
            if (h != null && normalText(kind, h) == text) text = h
            out[key] = Record(key, mapOf("json" to text))
        }
    }
    for ((key, h) in held) {
        if (key in out) continue
        val kind = kindOf(kinds, key)
        if (kind == null || normalText(kind, h) == null) out[key] = Record(key, mapOf("json" to h))
    }
    for ((key, d) in base) {
        if (key.startsWith(SETTING) && key !in out && d != DELETED && kindOf(kinds, key) != null) out[key] = Record(key, null)
    }
    return out
}

/** Writes received setting records in the order of [kinds] and holds them; key -> why, of those that couldn't be written. */
fun applySettings(kinds: List<SettingKind>, held: MutableMap<String, String>, records: List<Record>): Map<String, String> {
    val errors = LinkedHashMap<String, String>()
    val rank = kinds.withIndex().associate { (i, k) -> k.prefix to i }
    val ordered = records.filter { it.key.startsWith(SETTING) }.sortedBy { r -> kindOf(kinds, r.key)?.let { rank.getValue(it.prefix) } ?: kinds.size }
    for (r in ordered) {
        val kind = kindOf(kinds, r.key)
        try {
            if (r.data == null) {
                kind?.write?.invoke(r.key, null)
                held.remove(r.key)
                continue
            }
            val text = r.data["json"].orEmpty()
            val value = Json.parseToJsonElement(text)
            if (kind != null && kind.normal(value) != null) kind.write(r.key, value)
            held[r.key] = text
        } catch (e: SerializationException) {
            errors[r.key] = "${describeSetting(r.key, r.data)}: ${e.message}"
        } catch (e: IllegalArgumentException) {
            errors[r.key] = "${describeSetting(r.key, r.data)}: ${e.message}"
        } catch (e: IllegalStateException) {
            errors[r.key] = "${describeSetting(r.key, r.data)}: ${e.message}"
        }
    }
    return errors
}

/** The received values, as they came, under `sync.held`. */
class HeldSettings(private val store: KeyValueStore) {
    fun load(): MutableMap<String, String> = runCatching {
        Json.parseToJsonElement(store.get(KEY) ?: return mutableMapOf()).jsonObject.mapValues { it.value.jsonPrimitive.content }.toMutableMap()
    }.getOrDefault(mutableMapOf())

    fun save(held: Map<String, String>) = store.put(KEY, JsonObject(held.mapValues { JsonPrimitive(it.value) }).toString())

    companion object {
        const val KEY = "sync.held"
    }
}

// ---- values ----

private fun str(s: String) = JsonPrimitive(s)
private fun num(d: Double) = JsonPrimitive(d)
private fun bool(b: Boolean) = JsonPrimitive(b)
private fun obj(vararg pairs: Pair<String, JsonElement>) = JsonObject(mapOf(*pairs))
private fun strings(list: List<String>) = JsonArray(list.map(::str))
private fun JsonElement.field(k: String): JsonElement? = (this as? JsonObject)?.get(k)
private fun JsonElement.text(k: String): String? = (field(k) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonElement.number(k: String): Double? = (field(k) as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
private fun JsonElement.flag(k: String): Boolean? = (field(k) as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
private fun JsonElement.texts(k: String): List<String>? = (field(k) as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return null }

/** The portfolio setup's settings on the phone and their defaults (the desktop's `PORTFOLIO_DEFAULTS`). */
private const val DEFAULT_BENCHMARK = "SPY"

/** The settings every device has before the user changes them (the desktop's `defaults`). */
fun settingDefaults(): Map<String, JsonElement> {
    val out = LinkedHashMap<String, JsonElement>()
    val main = Watchlists.Default.lists.first()
    out["set:watchlist:${main.name}"] = obj("name" to str(main.name), "symbols" to strings(main.entries.map { it.symbol }))
    for (c in Chain.entries) out["set:chain:${c.value}"] = obj("enabled" to bool(!c.optional), "decoys" to bool(false), "decoy_count" to num(DECOY_DEFAULT.toDouble()))
    out["set:portfolio:benchmark"] = str(DEFAULT_BENCHMARK)
    out["set:portfolio:targets"] = str("")
    out["set:portfolio:etps_by_coin"] = bool(false)
    out["set:portfolio:currency"] = str(BASE_CURRENCY)
    out["set:news:sources"] = strings(NEWS_SOURCES.filter { it.default }.map { it.id }.sorted())
    return out
}

/** [base] with the defaults' digests where it has none: what the merge compares with. */
fun withDefaults(base: Map<String, String>): Map<String, String> = settingDefaults().mapValues { (k, v) -> setting(k, v).digest } + base

/** One line for the preview: `Watchlist “Main”`, `Drawings on AAPL (deleted)` (the desktop's `describe_setting`). */
fun describeSetting(key: String, data: Map<String, String>?): String {
    val parts = key.split(':', limit = 3) + listOf("", "")
    val kind = parts[1]
    val ident = parts[2]
    val value = data?.get("json")?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
    val text = when (kind) {
        "watchlist" -> "Watchlist “$ident”"
        "wallet" -> {
            val (chain, address) = ident.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            "${chain.uppercase()} wallet “${value?.text("label")?.ifEmpty { null } ?: address.take(10)}”"
        }
        "decoy" -> "A ${ident.substringBefore(':').uppercase()} decoy address"
        "chain" -> "${ident.uppercase()} wallet settings"
        "alert" -> value?.let { alertOf("", it) }?.describe()?.let { "Alert $it" } ?: "An alert"
        "portfolio" -> when (ident) {
            "benchmark" -> "Portfolio benchmark"
            "targets" -> "Target allocation"
            "etps_by_coin" -> "Crypto ETP pricing"
            "currency" -> "Portfolio currency"
            else -> "Portfolio $ident"
        }
        "layout" -> "Chart layout “$ident”"
        "drawings" -> "Drawings on $ident"
        "news" -> if (ident == "sources") "News sources switched on" else "News feed “${value?.text("name")?.ifEmpty { null } ?: ident.substringAfter(':')}”"
        else -> "$kind $ident".trim()
    }
    return if (data == null) "$text (deleted)" else text
}

// ---- alerts: the desktop's fields; what the phone can't run is held ----

private val TIMEFRAMES = Timeframe.entries.associateBy { it.binance }

/** An alert as it syncs (the desktop's `alert_value`): what the user set, not when it last ran or fired. */
fun alertValue(a: Alert): JsonElement {
    val filters = when {
        a.kind == AlertKind.Price -> emptyList()
        a.signal != null -> listOf(obj("alert" to str(a.signal), "state" to bool(true)))
        else -> a.filter?.let { f ->
            when (f.op) {
                FilterOp.Above -> listOf(obj("output" to str(f.output), "op" to str(">"), "value" to num(f.low)))
                FilterOp.Below -> listOf(obj("output" to str(f.output), "op" to str("<"), "value" to num(f.low)))
                FilterOp.Between -> listOf(
                    obj("output" to str(f.output), "op" to str(">="), "value" to num(f.low)),
                    obj("output" to str(f.output), "op" to str("<="), "value" to num(f.high)),
                )
                // the desktop has no "outside": it holds the alert without running it
                FilterOp.Outside -> listOf(obj("output" to str(f.output), "op" to str("outside"), "value" to num(f.low), "high" to num(f.high)))
            }
        }.orEmpty()
    }
    return obj(
        "kind" to str(a.kind.name.lowercase()),
        "symbols" to strings(if (a.kind == AlertKind.Scan) a.symbols else listOf(a.symbol)),
        "timeframe" to str(a.timeframe.binance),
        "op" to str(a.op.symbol),
        "value" to num(a.value),
        "indicator" to str(a.indicatorId),
        "params" to JsonObject(a.params.mapValues { num(it.value) }),
        "filters" to JsonArray(filters),
        "every" to (a.every?.let { num(it.toDouble()) } ?: str("close")),
        "repeat" to bool(a.repeat),
        "enabled" to bool(a.enabled),
        "note" to str(""),
    )
}

/** The phone's alert of a synced value, or null when the phone can't run it (two conditions, a 5-minute chart, ...). */
fun alertOf(id: String, v: JsonElement): Alert? {
    val kind = AlertKind.entries.firstOrNull { it.name.lowercase() == v.text("kind") } ?: return null
    val symbols = v.texts("symbols") ?: return null
    val timeframe = TIMEFRAMES[v.text("timeframe")] ?: return null
    val op = PriceOp.entries.firstOrNull { it.symbol == v.text("op") } ?: PriceOp.AtOrAbove
    val every = when (val e = v.field("every")) {
        is JsonPrimitive -> if (e.isString) (if (e.content == "close") null else return null) else e.doubleOrNull?.toInt() ?: return null
        else -> return null
    }
    val params = (v.field("params") as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.doubleOrNull ?: return null } ?: emptyMap()
    val filters = (v.field("filters") as? JsonArray)?.map { it as? JsonObject ?: return null } ?: return null
    var signal: String? = null
    var filter: ScanFilter? = null
    if (kind != AlertKind.Price) {
        val f0 = filters.firstOrNull() ?: return null
        when {
            filters.size == 1 && f0.text("alert") != null -> if (f0.flag("state") == false) return null else signal = f0.text("alert")
            filters.size == 1 -> {
                val output = f0.text("output") ?: return null
                val value = f0.number("value") ?: return null
                filter = when (f0.text("op")) {
                    ">", ">=" -> ScanFilter(0, 0, output, FilterOp.Above, value)
                    "<", "<=" -> ScanFilter(0, 0, output, FilterOp.Below, value)
                    "outside" -> ScanFilter(0, 0, output, FilterOp.Outside, value, f0.number("high") ?: return null)
                    else -> return null
                }
            }
            filters.size == 2 -> {
                val lo = filters.firstOrNull { it.text("op") == ">=" } ?: return null
                val hi = filters.firstOrNull { it.text("op") == "<=" } ?: return null
                val output = lo.text("output") ?: return null
                if (hi.text("output") != output) return null
                filter = ScanFilter(0, 0, output, FilterOp.Between, lo.number("value") ?: return null, hi.number("value") ?: return null)
            }
            else -> return null
        }
    }
    if (kind != AlertKind.Scan && symbols.size != 1) return null
    return Alert(
        id = id, kind = kind, symbol = if (kind == AlertKind.Scan) "" else symbols.first(), timeframe = timeframe, op = op,
        value = v.number("value") ?: 0.0, indicatorId = v.text("indicator").orEmpty(), params = params, filter = filter, signal = signal,
        every = every, repeat = v.flag("repeat") ?: false, enabled = v.flag("enabled") ?: true,
        symbols = if (kind == AlertKind.Scan) symbols else emptyList(),
    )
}

// ---- the phone's kinds ----

/**
 * The phone's setting kinds, over the app's store. In-memory state that shows them (the watchlists, the settings, the
 * portfolio setup, layouts, drawings, wallets) reloads after a sync from what is written here.
 */
class PhoneSettings(private val store: KeyValueStore, private val secrets: SecretStore) {
    // decoys and chain settings before the wallets, so no new address reaches an explorer alone; feeds before the
    // switched-on list that names them
    fun kinds(): List<SettingKind> = listOf(
        SettingKind("set:watchlist:", ::watchlists, ::writeWatchlist),
        SettingKind("set:chain:", ::chains, ::writeChain),
        SettingKind("set:decoy:", ::decoys, ::writeDecoy),
        SettingKind("set:wallet:", ::wallets, ::writeWallet),
        SettingKind("set:alert:", ::alerts, ::writeAlert) { v -> alertOf("", v)?.let(::alertValue) },
        SettingKind("set:portfolio:", ::portfolio, ::writePortfolio),
        SettingKind("set:layout:", ::layouts, ::writeLayout) { v -> readLayout(v)?.let(::layoutJson) },
        SettingKind("set:drawings:", ::drawings, ::writeDrawings) { v -> keptDrawings(v)?.let { d -> JsonArray(d.map { it.toJson() }) } },
        SettingKind("set:news:feed:", ::feeds, ::writeFeed),
        SettingKind("set:news:sources", ::sources, ::writeSources),
    )

    // -- watchlists
    private fun lists() = store.get(MarketsState.KEY_WATCHLISTS)?.let(Watchlists::fromJson) ?: Watchlists.Default

    private fun watchlists(): Map<String, JsonElement> =
        lists().lists.associate { w -> "set:watchlist:${w.name}" to obj("name" to str(w.name), "symbols" to strings(w.entries.map { it.symbol })) }

    private fun writeWatchlist(key: String, value: JsonElement?) {
        val name = key.removePrefix("set:watchlist:")
        val now = lists()
        val at = now.lists.indexOfFirst { it.name == name }
        val next = if (value == null) {
            if (at < 0) return
            now.removeList(at) // the last list stays
        } else {
            val known = (now.lists.flatMap { it.entries } + now.recent).associateBy { it.symbol }
            val entries = (value.texts("symbols") ?: throw IllegalArgumentException("a watchlist without symbols")).map { known[it] ?: SymbolInfo(it) }
            if (at < 0) now.copy(lists = now.lists + Watchlist(name, entries))
            else now.copy(lists = now.lists.mapIndexed { i, w -> if (i == at) w.copy(entries = entries) else w })
        }
        store.put(MarketsState.KEY_WATCHLISTS, next.toJson())
    }

    // -- wallets
    private fun wallets(): Map<String, JsonElement> = WalletStore(store, secrets).wallets().associate { w ->
        "set:wallet:${w.chain.value}:${w.address.lowercase()}" to obj("chain" to str(w.chain.value), "address" to str(w.address), "label" to str(w.label))
    }

    private fun writeWallet(key: String, value: JsonElement?) {
        val s = WalletStore(store, secrets)
        if (value == null) {
            val (chain, address) = key.removePrefix("set:wallet:").split(':', limit = 2)
            s.wallets(Chain.of(chain)).filter { it.address.lowercase() == address }.forEach { s.removeWallet(it.chain, it.address) }
            return
        }
        s.putWallet(Chain.of(value.text("chain") ?: throw IllegalArgumentException("a wallet without a chain")), value.text("address").orEmpty(), value.text("label").orEmpty())
    }

    private fun chains(): Map<String, JsonElement> {
        val s = WalletStore(store, secrets)
        return Chain.entries.associate { c ->
            "set:chain:${c.value}" to obj("enabled" to bool(s.enabled(c)), "decoys" to bool(s.decoyOn(c)), "decoy_count" to num(s.decoyCount(c).toDouble()))
        }
    }

    private fun writeChain(key: String, value: JsonElement?) {
        value ?: return
        val chain = Chain.of(key.removePrefix("set:chain:"))
        val s = WalletStore(store, secrets)
        val on = value.flag("enabled") ?: throw IllegalArgumentException("no enabled")
        if (s.enabled(chain) != on) s.setEnabled(chain, on)
        s.setDecoys(chain, value.flag("decoys") ?: false, value.number("decoy_count")?.toInt())
    }

    private fun decoys(): Map<String, JsonElement> {
        val s = WalletStore(store, secrets)
        return Chain.entries.flatMap { c ->
            s.decoys(c).map { d -> "set:decoy:${c.value}:${d.address.lowercase()}" to obj("chain" to str(c.value), "address" to str(d.address), "kind" to str(d.kind)) }
        }.toMap()
    }

    private fun writeDecoy(key: String, value: JsonElement?) {
        value ?: return // decoys are only ever added: the set an explorer saw never changes
        val chain = Chain.of(value.text("chain") ?: throw IllegalArgumentException("a decoy without a chain"))
        WalletStore(store, secrets).addDecoys(chain, listOf(Decoy(value.text("address").orEmpty(), value.text("kind").orEmpty())))
    }

    // -- alerts
    private fun alerts(): Map<String, JsonElement> = AlertStore(store).load().associate { "set:alert:${it.id}" to alertValue(it) }

    private fun writeAlert(key: String, value: JsonElement?) {
        val id = key.removePrefix("set:alert:")
        val alerts = AlertStore(store)
        if (value == null) {
            alerts.remove(id)
            return
        }
        val got = alertOf(id, value) ?: return
        val old = alerts.load().firstOrNull { it.id == id }
        // an edit keeps the run state; a switched-on alert starts armed
        alerts.put(if (old == null) got else got.copy(armed = if (got.enabled) true else old.armed, lastRun = old.lastRun, lastFired = old.lastFired, lastMatches = old.lastMatches))
    }

    // -- the portfolio setup
    private fun portfolio(): Map<String, JsonElement> = mapOf(
        "set:portfolio:benchmark" to str(store.get(PortfolioState.KEY_BENCH) ?: DEFAULT_BENCHMARK),
        "set:portfolio:targets" to str(store.get(PortfolioState.KEY_TARGETS).orEmpty()),
        "set:portfolio:etps_by_coin" to bool(store.get(AppSettings.KEY_ETPS) == "true"),
        "set:portfolio:currency" to str(AppSettings.portfolioCurrency(store)),
    )

    private fun writePortfolio(key: String, value: JsonElement?) {
        val v = value as? JsonPrimitive ?: return
        when (key.removePrefix("set:portfolio:")) {
            "benchmark" -> store.put(PortfolioState.KEY_BENCH, v.content.ifBlank { DEFAULT_BENCHMARK })
            "targets" -> store.put(PortfolioState.KEY_TARGETS, v.content)
            "etps_by_coin" -> store.put(AppSettings.KEY_ETPS, (v.booleanOrNull == true).toString())
            "currency" -> {
                require(v.content in PORTFOLIO_CURRENCIES) { "unknown currency ${v.content}" }
                store.put(AppSettings.KEY_CURRENCY, v.content)
            }
        }
    }

    // -- chart layouts and drawings
    private fun layouts(): Map<String, JsonElement> = StudyStore(store).layouts().associate { (name, l) -> "set:layout:$name" to layoutJson(l) }

    private fun writeLayout(key: String, value: JsonElement?) {
        val name = key.removePrefix("set:layout:")
        val studies = StudyStore(store)
        val now = studies.layouts()
        if (value == null) {
            studies.saveLayouts(now.filterNot { it.first == name })
            return
        }
        val layout = readLayout(value) ?: throw IllegalArgumentException("not a layout")
        studies.saveLayouts(if (now.any { it.first == name }) now.map { if (it.first == name) name to layout else it } else now + (name to layout))
    }

    private fun allDrawings(): JsonObject =
        store.get(DrawingStore.KEY)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: JsonObject(emptyMap())

    private fun drawings(): Map<String, JsonElement> =
        allDrawings().filterValues { (it as? JsonArray)?.isNotEmpty() == true }.mapKeys { "set:drawings:${it.key}" }

    /** The drawings of a synced list the phone draws, null when it draws none of them. */
    private fun keptDrawings(v: JsonElement): List<Drawing>? =
        (v as? JsonArray)?.mapNotNull { Drawing.fromJson(it, NO_COLOR) }?.takeIf { it.isNotEmpty() }

    private fun writeDrawings(key: String, value: JsonElement?) {
        DrawingStore(store).save(key.removePrefix("set:drawings:"), value?.let(::keptDrawings).orEmpty())
    }

    // -- news
    private fun feeds(): Map<String, JsonElement> =
        AppSettings.parseCustom(store.get(AppSettings.KEY_CUSTOM)).associate { "set:news:feed:${it.url}" to obj("name" to str(it.name), "url" to str(it.url)) }

    private fun writeFeed(key: String, value: JsonElement?) {
        val url = key.removePrefix("set:news:feed:")
        val kept = AppSettings.parseCustom(store.get(AppSettings.KEY_CUSTOM)).filter { it.url != url }
        val name = value?.text("name")?.replace('|', ' ')?.split(' ')?.filter { it.isNotEmpty() }?.joinToString(" ")
        val next = if (value == null) kept else kept + AppSettings.customSource(name.orEmpty(), url)
        store.put(AppSettings.KEY_CUSTOM, next.joinToString("\n") { "${it.name} | ${it.url}" })
    }

    private fun sources(): Map<String, JsonElement> {
        val on = store.get(AppSettings.KEY_SOURCES)?.split('\n')?.filter { it.isNotBlank() } ?: NEWS_SOURCES.filter { it.default }.map { it.id }
        return mapOf("set:news:sources" to strings(on.distinct().sorted()))
    }

    private fun writeSources(key: String, value: JsonElement?) {
        value ?: return
        val ids = (value as? JsonArray)?.map { it.jsonPrimitive.contentOrNull ?: throw IllegalArgumentException("not a source id") } ?: throw IllegalArgumentException("not a list")
        store.put(AppSettings.KEY_SOURCES, ids.joinToString("\n"))
    }

    private companion object {
        /** The colour of a drawing that came without one (the desktop always sends one): the chart's default. */
        const val NO_COLOR = "#5b5bd6"
    }
}
