// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.indicators.Ohlc
import kotlin.math.floor

/*
 * Multi-timeframe values (desktop #161, src/tradebot/core/mtf.py): an indicator or strategy computed on higher-
 * timeframe candles and lined up with the candles it runs on, without look-ahead. Candles group into the higher
 * timeframe's UTC calendar buckets (4h from midnight, days, weeks from Monday, calendar months); a higher candle is
 * used from the first candle whose close reaches the bucket's end, never before the bucket's last candle.
 */

/** The desktop's timeframes in seconds (a month: 28 days, its shortest length). */
val MTF_TIMEFRAMES: Map<String, Double> = linkedMapOf(
    "1m" to 60.0, "5m" to 300.0, "15m" to 900.0, "30m" to 1800.0, "1h" to 3600.0, "2h" to 7200.0, "4h" to 14_400.0,
    "6h" to 21_600.0, "8h" to 28_800.0, "12h" to 43_200.0, "1d" to 86_400.0, "3d" to 259_200.0, "1w" to 604_800.0,
    "1mo" to 28 * 86_400.0,
)

fun checkTimeframe(tf: String): String {
    require(tf in MTF_TIMEFRAMES) { "unknown timeframe tf=$tf; use one of ${MTF_TIMEFRAMES.keys.joinToString()}" }
    return tf
}

/** (start, end) in Unix seconds of the bucket [time] (Unix seconds) falls into. */
private fun bucket(time: Double, tf: String): Pair<Double, Double> {
    if (tf == "1mo") {
        val d = Day.ofMillis((time * 1000).toLong())
        val start = Day(d.year, d.month, 1)
        val next = if (d.month == 12) Day(d.year + 1, 1, 1) else Day(d.year, d.month + 1, 1)
        return start.epochDay * 86_400.0 to next.epochDay * 86_400.0
    }
    val step = MTF_TIMEFRAMES.getValue(tf)
    val origin = if (tf == "1w") 4 * 86_400.0 else 0.0 // 1970-01-05 was a Monday
    val start = floor((time - origin) / step) * step + origin
    return start to start + step
}

/** The median gap between candles in seconds (0 for a single candle). */
fun spacing(time: DoubleArray): Double {
    val gaps = (1 until time.size).map { time[it] - time[it - 1] }.filter { it > 0 }.sorted()
    if (gaps.isEmpty()) return 0.0
    return if (gaps.size % 2 == 1) gaps[gaps.size / 2] else (gaps[gaps.size / 2 - 1] + gaps[gaps.size / 2]) / 2
}

/** The [tf] candles of [o] and how they line up with [o] (desktop `mtf.Higher`). */
class Higher(o: Ohlc, val tf: String) {
    val candles: Ohlc
    /** Per candle of [o], the index of the last higher candle closed at its close (-1: none yet). */
    private val at: IntArray

    init {
        checkTimeframe(tf)
        val time = requireNotNull(o.time) { "tf=$tf needs candles with timestamps" }
        require(time.all { it.isFinite() }) { "tf=$tf needs candles with timestamps" }
        val dt = spacing(time)
        require(dt <= MTF_TIMEFRAMES.getValue(tf) * (1 + 1e-9)) { "tf=$tf is shorter than the candles; use a longer timeframe" }
        val n = time.size
        val starts = DoubleArray(n)
        val ends = DoubleArray(n)
        for (i in 0 until n) bucket(time[i], tf).let { (s, e) -> starts[i] = s; ends[i] = e }
        val first = (0 until n).filter { it == 0 || starts[it] != starts[it - 1] }
        val last = first.drop(1).map { it - 1 } + (n - 1)
        val m = first.size
        candles = Ohlc(
            open = DoubleArray(m) { o.open[first[it]] },
            high = DoubleArray(m) { k -> (first[k]..last[k]).maxOf { o.high[it] } },
            low = DoubleArray(m) { k -> (first[k]..last[k]).minOf { o.low[it] } },
            close = DoubleArray(m) { o.close[last[it]] },
            time = DoubleArray(m) { starts[first[it]] },
            volume = DoubleArray(m) { k -> (first[k]..last[k]).sumOf { o.volume[it] } },
        )
        val bucketEnds = DoubleArray(m) { ends[first[it]] }
        val isLast = BooleanArray(n).also { arr -> last.forEach { arr[it] = true } }
        var b = -1
        at = IntArray(n) { i ->
            if (i == 0 || starts[i] != starts[i - 1]) b++
            // searchsorted(end[first], time + dt, side="right") - 1
            var lo = 0
            var hi = m
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (bucketEnds[mid] <= time[i] + dt) lo = mid + 1 else hi = mid
            }
            minOf(lo - 1, b - if (isLast[i]) 0 else 1) // never a bucket that later candles still belong to
        }
    }

    /** [x] (one value per higher candle) on the original candles: NaN before the first closed higher candle. */
    fun lineUp(x: DoubleArray): DoubleArray = DoubleArray(at.size) { i -> if (at[i] < 0) Double.NaN else x[at[i]] }

    fun lineUp(x: Map<String, DoubleArray>): Map<String, DoubleArray> = x.mapValues { lineUp(it.value) }
}
