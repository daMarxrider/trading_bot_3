// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.alerts

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.scanner.FilterOp
import io.github.damarxrider.tradebot.scanner.ScanFilter
import io.github.damarxrider.tradebot.scanner.formatBound
import io.github.damarxrider.tradebot.scanner.scanIndicators
import io.github.damarxrider.tradebot.studies.studyTitle
import io.github.damarxrider.tradebot.studies.toOhlc
import io.github.damarxrider.tradebot.ui.formatPrice
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

// Price and indicator alerts, as the desktop's src/tradebot/alerts.py: an alert fires on the edge (its condition
// turns true), then either switches itself off or, with repeat, waits until the condition was false again. The
// phone checks them while the app is open and, in the background, about every 15 minutes (Android's minimum).

/** Price and indicator alerts watch one symbol; a scan alert runs the indicator's condition over [Alert.symbols]. */
enum class AlertKind { Price, Indicator, Scan }

enum class PriceOp(val symbol: String) {
    AtOrAbove(">="), AtOrBelow("<="), Above(">"), Below("<");

    fun hit(price: Double, level: Double): Boolean = when (this) {
        AtOrAbove -> price >= level
        AtOrBelow -> price <= level
        Above -> price > level
        Below -> price < level
    }

    /** How the alert sentence reads it. */
    val words: String
        get() = when (this) {
            AtOrAbove -> "reaches or rises above"
            AtOrBelow -> "reaches or falls below"
            Above -> "rises above"
            Below -> "falls below"
        }
}

/**
 * One alert. [every] is minutes between checks, or null for once per closed candle of [timeframe] (the desktop's
 * "close"). An indicator alert fires on [filter] (a value condition on an output) or, when [signal] is set, when
 * that alert series of the indicator (e.g. "cross_up") is on at the last closed candle.
 */
data class Alert(
    val id: String,
    val kind: AlertKind,
    val symbol: String,
    val timeframe: Timeframe = Timeframe.H1,
    val op: PriceOp = PriceOp.AtOrAbove,
    val value: Double = 0.0,
    val indicatorId: String = "",
    val params: Map<String, Double> = emptyMap(),
    val filter: ScanFilter? = null,
    val signal: String? = null,
    val every: Int? = 15,
    val repeat: Boolean = false,
    val enabled: Boolean = true,
    /** False while the condition still holds after a repeat alert fired. */
    val armed: Boolean = true,
    val lastRun: Long = 0,
    val lastFired: Long = 0,
    /** Why the last check failed, shown under the alert; null when it worked. */
    val error: String? = null,
    /** A scan alert's symbols (the desktop's `symbols`). */
    val symbols: List<String> = emptyList(),
    /** A scan alert's matches at the last run: only symbols new since then are reported (desktop `last_matches`). */
    val lastMatches: List<String> = emptyList(),
) {
    /** The alert as a sentence: "BTC/USDT reaches or rises above 100,000 (1h close)". */
    fun describe(): String = when (kind) {
        AlertKind.Price -> "$symbol ${op.words} ${formatPrice(value)}"
        AlertKind.Indicator -> "$symbol ${condition()}"
        AlertKind.Scan -> "Scan of ${symbols.size} symbol${if (symbols.size == 1) "" else "s"}: ${condition()}"
    }

    /** "RSI 14: value below 30", "MACD: crosses up". */
    fun condition(): String {
        val ind = Indicators.find(indicatorId)
        val name = ind?.let { studyTitle(it, params) } ?: indicatorId
        val cond = when {
            signal != null -> ind?.alerts?.get(signal)?.replaceFirstChar { it.lowercase() } ?: signal
            filter != null -> filterText(filter)
            else -> "any"
        }
        return "$name: $cond"
    }

    /** "1h candles · checks every 15 min, once" etc. */
    fun schedule(): String {
        val how = if (every == null) "at each close" else "every $every min"
        return "${timeframe.label} candles · $how · " + if (repeat) "repeats" else "once"
    }
}

private fun filterText(f: ScanFilter): String {
    val bounds = if (f.op.twoBounds) "${formatBound(f.low)}–${formatBound(f.high)}" else formatBound(f.low)
    return "${f.output} ${f.op.label} $bounds"
}

/** Why [a] could never run, or null. The desktop's `validate`. */
fun problem(a: Alert): String? {
    val watchesIndicator = a.kind == AlertKind.Indicator || a.kind == AlertKind.Scan
    return when {
        a.kind == AlertKind.Scan && a.symbols.isEmpty() -> "Pick the symbols to scan"
        a.kind != AlertKind.Scan && a.symbol.isBlank() -> "Pick a symbol"
        a.every != null && a.every < 1 -> "Check at least every minute"
        a.kind == AlertKind.Price && !a.value.isFinite() -> "Enter a price"
        watchesIndicator && Indicators.find(a.indicatorId) == null -> "Pick an indicator"
        watchesIndicator && a.signal == null && a.filter == null -> "Add a condition"
        watchesIndicator && a.signal != null && a.signal !in Indicators[a.indicatorId].alerts -> "Unknown signal ${a.signal}"
        else -> null
    }
}

/** The number of the [timeframe] candle holding [time] (UTC): weeks from Monday (#419; day 0 was a Thursday), the rest from the epoch. */
private fun period(time: Long, timeframe: Timeframe): Long =
    if (timeframe == Timeframe.W1) (time.floorDiv(Timeframe.D1.millis) + 3).floorDiv(7L) else time.floorDiv(timeframe.millis)

/**
 * Whether [candle] has closed at [now]. A week is stamped with its exchange's Monday midnight, up to 12 hours off the UTC one: it
 * goes by the calendar week, or New York's would seem open until 05:00 on Monday, after the check that waits for its close.
 * A day goes by the calendar too. It is stamped with the exchange's opening time (Yahoo: New York 14:30 UTC, Sydney 23:00 the
 * evening before) or its midnight (Tokyo 15:00 the evening before): 9 hours on, each lies in the day it belongs to.
 */
private fun closed(candle: Candle, timeframe: Timeframe, now: Long): Boolean =
    when (timeframe) {
        Timeframe.W1 -> period(candle.time + Timeframe.D1.millis / 2, timeframe) < period(now, timeframe)
        Timeframe.D1 -> period(candle.time + 9 * Timeframe.H1.millis, timeframe) < period(now, timeframe)
        else -> candle.time + timeframe.millis <= now
    }

/** Due at [now] (ms): enabled, and [Alert.every] minutes since the last run, or a new candle has closed. */
fun isDue(a: Alert, now: Long): Boolean {
    if (!a.enabled) return false
    val every = a.every ?: return a.lastRun == 0L || period(now, a.timeframe) > period(a.lastRun, a.timeframe)
    return now - a.lastRun >= every * 60_000L
}

/** Whether [a]'s indicator condition holds for [symbol] at the last closed candle (a cross undone before the close never counts). */
private fun indicatorHit(a: Alert, symbol: String, candles: List<Candle>, now: Long): Boolean {
    require(candles.isNotEmpty()) { "No data for $symbol" }
    val out = Indicators[a.indicatorId].compute(toOhlc(candles), a.params)
    val at = candles.indexOfLast { closed(it, a.timeframe, now) }
    require(at >= 0) { "No closed ${a.timeframe.label} candle yet for $symbol" }
    return when {
        a.signal != null -> out[a.signal]?.getOrNull(at) == 1.0
        else -> a.filter!!.matches(out[a.filter.output]?.getOrNull(at) ?: Double.NaN)
    }
}

/**
 * One run of scan alert [a] (the desktop's scan alert): the symbols whose condition holds now, and a notification of
 * those that didn't at the last run. Symbols without data ([candles] lacks them) are skipped; with none at all the
 * run fails and the last matches are kept.
 */
fun evaluateScan(a: Alert, candles: Map<String, List<Candle>>, now: Long): Pair<Alert, Fired?> {
    val scanned = a.symbols.filter { candles[it].orEmpty().isNotEmpty() }
    require(scanned.isNotEmpty()) { "No data for any of the ${a.symbols.size} symbols" }
    val matches = scanned.filter { s -> runCatching { indicatorHit(a, s, candles.getValue(s), now) }.getOrDefault(false) }
    val new = matches.filter { it !in a.lastMatches }
    val fired = if (new.isEmpty()) null else Fired(
        a, "Scan ${Indicators.find(a.indicatorId)?.displayName ?: a.indicatorId} ${a.timeframe.label}: ${new.size} new",
        new.joinToString(", "),
    )
    return a.copy(lastRun = now, error = null, lastMatches = matches, lastFired = if (fired != null) now else a.lastFired) to fired
}

/** A notification to show. */
data class Fired(val alert: Alert, val title: String, val text: String)

/**
 * Evaluates [a] on [candles] (oldest first) at [now]: the new state to store, and what to notify if it fired.
 * Price alerts use the latest close (the live candle, as on the desktop); indicator alerts use the last closed one,
 * so a cross that undoes itself before the close never fires. Throws [IllegalArgumentException] without data.
 */
fun evaluate(a: Alert, candles: List<Candle>, now: Long): Pair<Alert, Fired?> {
    require(candles.isNotEmpty()) { "No data for ${a.symbol}" }
    val (hit, title, text) = when (a.kind) {
        AlertKind.Price -> {
            val price = candles.last().close
            Triple(a.op.hit(price, a.value), "Price alert ${a.symbol}", "${a.symbol} at ${formatPrice(price)} (${a.op.symbol} ${formatPrice(a.value)})")
        }
        AlertKind.Indicator -> Triple(indicatorHit(a, a.symbol, candles, now), "Indicator alert ${a.symbol}", a.describe())
        AlertKind.Scan -> throw IllegalArgumentException("a scan alert runs over its symbols: evaluateScan")
    }
    var next = a.copy(lastRun = now, error = null)
    var fired: Fired? = null
    if (hit && a.armed) {
        fired = Fired(a, title, text)
        next = next.copy(lastFired = now, armed = if (a.repeat) false else a.armed, enabled = if (a.repeat) a.enabled else false)
    } else if (!hit && !a.armed) {
        next = next.copy(armed = true)
    }
    return next to fired
}

/**
 * The stored alerts (in [store], as JSON) and one pass over the due ones: the desktop's `run_due`. Callers: the app
 * while it is open, and the background worker; only one runs at a time ([runDue] is guarded by the caller's lock).
 */
class AlertStore(private val store: KeyValueStore) {
    fun load(): List<Alert> = store.get(KEY)?.let(::alertsFromJson).orEmpty()

    fun save(alerts: List<Alert>) = store.put(KEY, alertsToJson(alerts))

    fun put(alert: Alert) {
        val all = load()
        save(if (all.any { it.id == alert.id }) all.map { if (it.id == alert.id) alert else it } else all + alert)
    }

    fun remove(id: String) = save(load().filterNot { it.id == id })

    /** Runs every due alert; returns what fired. A failing symbol stores its error and never stops the others. */
    suspend fun runDue(market: MarketData, now: Long): List<Fired> {
        val fired = ArrayList<Fired>()
        val updated = load().map { a ->
            if (!isDue(a, now)) return@map a
            try {
                val (next, f) = if (a.kind == AlertKind.Scan) {
                    val data = a.symbols.associateWith { s ->
                        try {
                            market.candles(s, a.timeframe)
                        } catch (e: MarketDataException) {
                            emptyList() // one symbol without data never stops the scan
                        }
                    }
                    evaluateScan(a, data, now)
                } else {
                    evaluate(a, market.candles(a.symbol, a.timeframe), now)
                }
                f?.let(fired::add)
                next
            } catch (e: MarketDataException) {
                a.copy(lastRun = now, error = e.message ?: "No data")
            } catch (e: IllegalArgumentException) {
                a.copy(lastRun = now, error = e.message ?: "Can't check")
            }
        }
        // re-read so an alert added or switched meanwhile (the UI, while the worker ran) isn't overwritten
        val byId = updated.associateBy { it.id }
        save(load().map { cur -> byId[cur.id]?.takeIf { it.lastRun != cur.lastRun }?.mergeRunState(cur) ?: cur })
        return fired
    }

    private fun Alert.mergeRunState(current: Alert) = current.copy(
        lastRun = lastRun, lastFired = lastFired, armed = armed, error = error, lastMatches = lastMatches,
        enabled = if (current.enabled && !enabled) false else current.enabled,
    )

    companion object {
        const val KEY = "alerts"
    }
}

fun alertsToJson(alerts: List<Alert>): String = buildJsonArray {
    alerts.forEach { a ->
        add(buildJsonObject {
            put("id", a.id)
            put("kind", a.kind.name)
            put("symbol", a.symbol)
            put("timeframe", a.timeframe.name)
            put("op", a.op.name)
            put("value", a.value)
            put("indicator", a.indicatorId)
            put("params", buildJsonObject { a.params.forEach { (k, v) -> put(k, v) } })
            a.filter?.let { f ->
                put("filter", buildJsonObject {
                    put("output", f.output)
                    put("op", f.op.name)
                    put("low", f.low)
                    put("high", f.high)
                })
            }
            a.signal?.let { put("signal", it) }
            a.every?.let { put("every", it) }
            put("repeat", a.repeat)
            put("enabled", a.enabled)
            put("armed", a.armed)
            put("last_run", a.lastRun)
            put("last_fired", a.lastFired)
            a.error?.let { put("error", it) }
            if (a.symbols.isNotEmpty()) put("symbols", buildJsonArray { a.symbols.forEach { add(JsonPrimitive(it)) } })
            if (a.lastMatches.isNotEmpty()) put("last_matches", buildJsonArray { a.lastMatches.forEach { add(JsonPrimitive(it)) } })
        })
    }
}.toString()

/** Reads [alertsToJson]; a malformed entry is skipped (the desktop's `load`), unreadable text gives an empty list. */
fun alertsFromJson(text: String): List<Alert> = try {
    (Json.parseToJsonElement(text) as? JsonArray).orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        fun p(k: String) = o[k] as? JsonPrimitive
        val kind = AlertKind.entries.firstOrNull { it.name == p("kind")?.content } ?: return@mapNotNull null
        val filter = (o["filter"] as? JsonObject)?.let { f ->
            fun fp(k: String) = f[k] as? JsonPrimitive
            val low = fp("low")?.doubleOrNull ?: return@let null
            ScanFilter(
                key = 0, column = 0, output = fp("output")?.content ?: return@let null,
                op = FilterOp.entries.firstOrNull { it.name == fp("op")?.content } ?: return@let null,
                low = low, high = fp("high")?.doubleOrNull ?: low,
            )
        }
        Alert(
            id = p("id")?.content ?: return@mapNotNull null,
            kind = kind,
            symbol = p("symbol")?.content ?: if (kind == AlertKind.Scan) "" else return@mapNotNull null,
            timeframe = Timeframe.entries.firstOrNull { it.name == p("timeframe")?.content } ?: Timeframe.H1,
            op = PriceOp.entries.firstOrNull { it.name == p("op")?.content } ?: PriceOp.AtOrAbove,
            value = p("value")?.doubleOrNull ?: Double.NaN,
            indicatorId = p("indicator")?.content.orEmpty(),
            params = (o["params"] as? JsonObject).orEmpty().mapNotNull { (k, v) -> (v as? JsonPrimitive)?.doubleOrNull?.let { k to it } }.toMap(),
            filter = filter,
            signal = p("signal")?.content,
            every = p("every")?.intOrNull,
            repeat = p("repeat")?.booleanOrNull ?: false,
            enabled = p("enabled")?.booleanOrNull ?: true,
            armed = p("armed")?.booleanOrNull ?: true,
            lastRun = p("last_run")?.longOrNull ?: 0,
            lastFired = p("last_fired")?.longOrNull ?: 0,
            error = p("error")?.content,
            symbols = (o["symbols"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
            lastMatches = (o["last_matches"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
        ).takeIf { problem(it) == null || !it.enabled }
    }
} catch (e: SerializationException) {
    emptyList()
} catch (e: IllegalArgumentException) {
    emptyList()
}

/** Indicators an alert can watch: the scanner's, so every one has outputs to compare. */
val alertIndicators get() = scanIndicators

/** One alert pass at a time: the app's loop and the background worker share the process and the stored list. */
val AlertRunLock = kotlinx.coroutines.sync.Mutex()

/** How alerts reach the user: notifications, the background schedule and the notification permission. */
interface AlertDelivery {
    fun notify(fired: Fired)

    /** A plain notification that opens the app (e.g. a finished evolve run); [id] replaces an earlier one. */
    fun notifyText(id: String, title: String, text: String) {}

    /** The system's notification settings for this app (its channels: alerts, evolve runs). */
    fun openSettings() {}

    /** Turns the background checks (about every 15 minutes) on while any alert is enabled, off otherwise. */
    fun schedule(anyEnabled: Boolean)

    /** False when the system blocks notifications (Android 13+ until the user allows them). */
    val allowed: Boolean

    /** Asks for the notification permission; [onResult] gets whether it was granted. */
    fun requestPermission(onResult: (Boolean) -> Unit)
}

@androidx.compose.runtime.Composable
expect fun rememberAlertDelivery(): AlertDelivery
