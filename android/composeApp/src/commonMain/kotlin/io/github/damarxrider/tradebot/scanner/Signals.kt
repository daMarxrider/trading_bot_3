// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scanner

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.studies.studyTitle
import io.github.damarxrider.tradebot.studies.toOhlc

/** How the feed badges a signal: an upward or downward event, a filter starting to hold, or neither. */
enum class SignalKind { Up, Down, Threshold, Neutral }

/**
 * One hit of the feed. [barTime] is the open time of the closed candle it fired on; [id] is what makes it unique,
 * so polling the same candle again doesn't post it twice.
 */
data class Signal(
    val symbol: String,
    /** What fired, e.g. "RSI 14 · RSI crosses above 70" or "RSI 14 outside 30–70". */
    val text: String,
    val kind: SignalKind,
    /** The badge: "Up", "Down", "Above", "Spike". */
    val label: String,
    val barTime: Long,
    /** Which column alert or filter fired, so two events of one candle stay apart. */
    val source: String,
) {
    val id: String get() = "$symbol|$source|$barTime"
}

/** The table row of one symbol: the value of each column (by column key) on the latest candle, or why it's empty. */
data class ScanRow(
    val symbol: String,
    val values: Map<Long, Double> = emptyMap(),
    /** All enabled filters hold on the latest candle (true when there are none). */
    val matches: Boolean = true,
    val error: String? = null,
)

/** What one symbol's scan gives: its row and the signals of its last closed candle. */
class SymbolScan(val row: ScanRow, val signals: List<Signal>)

/**
 * The last candle that has closed at [nowMillis]: the live candle is still moving, and a cross on it may undo
 * itself before it closes, so signals fire on closed candles only. -1 when none has closed.
 */
fun lastClosedIndex(candles: List<Candle>, timeframe: Timeframe, nowMillis: Long): Int =
    candles.indexOfLast { it.time + timeframe.millis <= nowMillis }

/** "cross_up" → Up, "below_lower" → Down, "spike" → Neutral; by the words the indicator library uses. */
fun alertKind(alert: String): SignalKind {
    val words = alert.split('_')
    return when {
        words.any { it in UP_WORDS } -> SignalKind.Up
        words.any { it in DOWN_WORDS } -> SignalKind.Down
        else -> SignalKind.Neutral
    }
}

private val UP_WORDS = setOf("up", "above", "bull", "bullish")
private val DOWN_WORDS = setOf("down", "below", "bear", "bearish")

/** "shooting_star" → "Shooting star". */
private fun humanize(name: String) = name.replace('_', ' ').replaceFirstChar { it.uppercase() }

/**
 * Runs the [setup]'s columns over [candles] of [symbol]. The row takes the latest candle (it updates while the
 * candle is live); signals come from the last closed candle and only while every enabled filter holds there:
 *
 * - an alert of a column that turns on (off on the candle before): crosses fire for one candle, state alerts
 *   such as "close above the upper band" fire when they begin, not on every candle they last
 * - a filter that starts holding (false on the candle before), e.g. RSI leaving 30–70
 */
fun scanSymbol(symbol: String, candles: List<Candle>, setup: ScanSetup, nowMillis: Long): SymbolScan {
    if (candles.isEmpty()) return SymbolScan(ScanRow(symbol, error = "No candles"), emptyList())
    val ohlc = toOhlc(candles)
    val outputs = mutableMapOf<Long, Map<String, DoubleArray>>()
    for (col in setup.columns) {
        outputs[col.key] = try {
            col.indicator.compute(ohlc, col.params)
        } catch (e: IllegalArgumentException) {
            return SymbolScan(ScanRow(symbol, error = "${col.title}: ${e.message}"), emptyList())
        }
    }
    fun value(column: Long, output: String, at: Int): Double =
        if (at < 0) Double.NaN else outputs[column]?.get(output)?.getOrNull(at) ?: Double.NaN
    val filters = setup.filters.filter { f -> f.enabled && setup.columns.any { it.key == f.column } }
    fun holds(f: ScanFilter, at: Int) = f.matches(value(f.column, f.output, at))
    fun allHold(at: Int) = filters.all { holds(it, at) }

    val last = candles.lastIndex
    val row = ScanRow(
        symbol = symbol,
        values = setup.columns.associate { it.key to value(it.key, it.shownOutput, last) },
        matches = allHold(last),
    )

    val at = lastClosedIndex(candles, setup.timeframe, nowMillis)
    if (at < 1 || !allHold(at)) return SymbolScan(row, emptyList())
    val barTime = candles[at].time
    val signals = mutableListOf<Signal>()
    for (col in setup.columns) {
        val title = studyTitle(col.indicator, col.params)
        for ((alert, description) in col.indicator.alerts) {
            if (value(col.key, alert, at) == 1.0 && value(col.key, alert, at - 1) != 1.0) {
                val kind = alertKind(alert)
                val label = when (kind) {
                    SignalKind.Up -> "Up"
                    SignalKind.Down -> "Down"
                    else -> humanize(alert)
                }
                signals += Signal(symbol, "$title · $description", kind, label, barTime, "c${col.key}:$alert")
            }
        }
    }
    for (f in filters) {
        if (!holds(f, at - 1)) {
            val v = value(f.column, f.output, at)
            val label = when (f.op) {
                FilterOp.Above -> "Above"
                FilterOp.Below -> "Below"
                FilterOp.Between -> "Inside"
                FilterOp.Outside -> if (v > f.high) "Above" else "Below"
            }
            signals += Signal(symbol, f.title(setup.columns), SignalKind.Threshold, label, barTime, "f${f.key}")
        }
    }
    return SymbolScan(row, signals)
}

/**
 * The feed: signals newest first, each [Signal.id] once. Remembers ids it has dropped off the end as well, so a
 * signal that scrolled out of [capacity] doesn't come back when its candle is polled again.
 */
class SignalFeed(val signals: List<Signal> = emptyList(), private val seen: Set<String> = signals.map { it.id }.toSet(), private val capacity: Int = MAX_SIGNALS) {
    /** The feed with the unseen [found] signals on top (newest candle first); the rest are dropped. */
    fun add(found: List<Signal>): SignalFeed {
        val fresh = found.distinctBy { it.id }.filter { it.id !in seen }
        if (fresh.isEmpty()) return this
        val merged = (fresh + signals).sortedByDescending { it.barTime } // stable: within a candle, the new ones first
        return SignalFeed(merged.take(capacity), seen + fresh.map { it.id }, capacity)
    }

    fun clear(): SignalFeed = SignalFeed(emptyList(), seen, capacity)

    companion object {
        const val MAX_SIGNALS = 200
    }
}

/** What the table is sorted by: the symbol, the change column, or an indicator column (by key). */
sealed interface SortKey {
    data object Symbol : SortKey
    data object Change : SortKey
    data class Column(val key: Long) : SortKey
}

data class TableSort(val key: SortKey, val descending: Boolean)

/** Tapping a header: a new column sorts descending (numbers) or A–Z (symbol); the same one flips direction. */
fun TableSort?.tap(key: SortKey): TableSort =
    if (this?.key == key) copy(descending = !descending) else TableSort(key, descending = key != SortKey.Symbol)

/**
 * [rows] in [sort] order (null: as given). Missing values (NaN, an error row, no quote) go last in both
 * directions, as on the desktop; ties keep the given order.
 */
fun sortRows(rows: List<ScanRow>, sort: TableSort?, change: (String) -> Double): List<ScanRow> {
    if (sort == null) return rows
    if (sort.key == SortKey.Symbol) {
        val asc = rows.sortedBy { it.symbol.lowercase() }
        return if (sort.descending) asc.reversed() else asc
    }
    fun number(row: ScanRow): Double = when (val k = sort.key) {
        SortKey.Change -> change(row.symbol)
        is SortKey.Column -> row.values[k.key] ?: Double.NaN
        SortKey.Symbol -> Double.NaN
    }
    val (present, missing) = rows.partition { number(it).isFinite() }
    val ordered = if (sort.descending) present.sortedByDescending(::number) else present.sortedBy(::number)
    return ordered + missing
}
