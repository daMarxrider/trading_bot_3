// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.data.Candle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * How the price is drawn (desktop #163). Heikin-Ashi and Renko only change the drawing; Compare draws the symbol and
 * others as percent change; Ratio charts the symbol divided by another one. Indicators, alerts and backtests always
 * use the real candles.
 */
enum class ChartType(val label: String, val key: String) {
    Candles("Candles", "candles"),
    Line("Line", "line"),
    HeikinAshi("Heikin-Ashi", "heikin-ashi"),
    Renko("Renko", "renko"),
    Compare("Compare", "compare"),
    Ratio("Ratio", "ratio"),
    ;

    /** Needs other symbols ("vs"). */
    val needsOthers: Boolean get() = this == Compare || this == Ratio

    /** Draws something other than one bar per real candle, so indicators drawn over the price wouldn't line up. */
    val hidesOverlays: Boolean get() = this == Renko || this == Compare

    companion object {
        fun of(key: String?): ChartType = entries.firstOrNull { it.key == key } ?: Candles
    }
}

/**
 * Heikin-Ashi candles: the average of open, high, low and close as the close, and an open at the midpoint of the
 * previous Heikin-Ashi body, so trends show as runs of one colour. Same times and volume (port of `heikin_ashi`).
 */
fun heikinAshi(candles: List<Candle>): List<Candle> {
    val out = ArrayList<Candle>(candles.size)
    var prevOpen = 0.0
    var prevClose = 0.0
    candles.forEachIndexed { i, c ->
        val close = (c.open + c.high + c.low + c.close) / 4
        val open = if (i == 0) (c.open + c.close) / 2 else (prevOpen + prevClose) / 2
        out += Candle(c.time, open, max(c.high, max(open, close)), min(c.low, min(open, close)), close, c.volume)
        prevOpen = open
        prevClose = close
    }
    return out
}

/** A Renko brick size: the mean true range of the last [period] candles (port of `atr_brick`). */
fun atrBrick(candles: List<Candle>, period: Int = 14): Double {
    if (candles.isEmpty()) return 0.0
    val ranges = candles.indices.map { i ->
        val c = candles[i]
        val prev = candles[maxOf(i - 1, 0)].close
        maxOf(c.high - c.low, abs(c.high - prev), abs(c.low - prev))
    }.filter { it.isFinite() }
    val tail = ranges.takeLast(period)
    return if (tail.isEmpty()) 0.0 else tail.average()
}

/**
 * Renko bricks from the closes (port of `renko`): a brick of height [brick] (default: [atrBrick]) forms when the close
 * moves a full brick beyond the last one; a reversal needs a full brick beyond the last brick's open, so two bricks
 * of movement. Each brick carries the time of the candle that completed it; several bricks from one candle share
 * its span evenly, so times stay strictly increasing. Volume is 0.
 */
fun renko(candles: List<Candle>, brick: Double? = null): List<Candle> {
    if (candles.isEmpty()) return emptyList()
    val size = brick ?: atrBrick(candles)
    require(size > 0) { "Renko brick size must be above 0" }
    val step = if (candles.size > 1) {
        val gaps = candles.zipWithNext { a, b -> b.time - a.time }.sorted()
        gaps[gaps.size / 2]
    } else 86_400_000L
    var lastOpen = candles[0].close
    var lastClose = candles[0].close
    val out = ArrayList<Candle>()
    candles.forEachIndexed { i, candle ->
        val c = candle.close
        if (!c.isFinite()) return@forEachIndexed
        val made = ArrayList<Pair<Double, Double>>()
        while (c >= max(lastOpen, lastClose) + size) {
            val top = max(lastOpen, lastClose)
            lastOpen = top
            lastClose = top + size
            made += lastOpen to lastClose
        }
        while (c <= min(lastOpen, lastClose) - size) {
            val bottom = min(lastOpen, lastClose)
            lastOpen = bottom
            lastClose = bottom - size
            made += lastOpen to lastClose
        }
        val span = if (i + 1 < candles.size) candles[i + 1].time - candle.time else step
        made.forEachIndexed { k, (o, cl) ->
            out += Candle(candle.time + span * k / made.size, o, max(o, cl), min(o, cl), cl, 0.0)
        }
    }
    return out
}

/**
 * The closes of [main] and [others] as percent change from the first time all of them have (port of
 * `percent_change`), one array per symbol aligned with [main]; NaN where a symbol has no candle at that time.
 * [mainName] keys the charted symbol. Symbols with no time in common with all others give an empty map.
 */
fun percentChange(mainName: String, main: List<Candle>, others: Map<String, List<Candle>>): Map<String, DoubleArray> {
    val closes: Map<String, Map<Long, Double>> =
        mapOf(mainName to main.associate { it.time to it.close }) + others.mapValues { (_, cs) -> cs.associate { it.time to it.close } }
    val shared = main.map { it.time }.filter { t -> closes.values.all { (it[t] ?: Double.NaN).isFinite() } }
    val first = shared.firstOrNull() ?: return emptyMap()
    val sharedSet = shared.toHashSet()
    return closes.mapValues { (_, byTime) ->
        val base = byTime.getValue(first)
        DoubleArray(main.size) { i ->
            val t = main[i].time
            if (t in sharedSet) (byTime.getValue(t) / base - 1) * 100 else Double.NaN
        }
    }
}

/**
 * Candles of the ratio [a] / [b] on the times both have (port of `ratio_ohlc`): open and close are the ratios of
 * the legs' opens and closes, high and low bound those two. Non-finite ratios (a leg at 0) are dropped. Volume is 0.
 */
fun ratioCandles(a: List<Candle>, b: List<Candle>): List<Candle> {
    val byTime = b.associateBy { it.time }
    return a.mapNotNull { x ->
        val y = byTime[x.time] ?: return@mapNotNull null
        val open = x.open / y.open
        val close = x.close / y.close
        if (!open.isFinite() || !close.isFinite()) null else Candle(x.time, open, max(open, close), min(open, close), close, 0.0)
    }
}
