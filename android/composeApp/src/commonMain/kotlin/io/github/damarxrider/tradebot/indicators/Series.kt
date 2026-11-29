// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.math.abs
import kotlin.math.sqrt

/*
 * Time-series primitives, ported from the desktop's tradebot.core.ops. Missing values are NaN, warm-up is NaN, and
 * the arithmetic follows the Python code step by step (a rolling sum is a difference of running sums, the standard
 * deviation is sqrt(mean(x²) − mean²)), so the results agree with the desktop to rounding.
 */

internal const val NAN = Double.NaN

internal inline fun series(n: Int, f: (Int) -> Double): DoubleArray = DoubleArray(n) { f(it) }

internal fun constant(like: DoubleArray, value: Double): DoubleArray = series(like.size) { like[it] * 0.0 + value }

/** `shift(x, n)[t] == x[t - n]`; the first `n` values are [fill]. */
internal fun shift(x: DoubleArray, n: Int = 1, fill: Double = NAN): DoubleArray {
    require(n >= 0) { "shift needs a lag of 0 or more, not $n" }
    return series(x.size) { if (it >= n) x[it - n] else fill }
}

/** Running sum; a NaN makes every later value NaN, as NumPy's cumsum does. */
internal fun cumsum(x: DoubleArray): DoubleArray {
    val out = DoubleArray(x.size)
    var s = 0.0
    for (t in x.indices) {
        s += x[t]
        out[t] = s
    }
    return out
}

/** Running sum of [x] that restarts wherever [start] is true; before the first start it runs from the first bar. */
internal fun cumsumSince(x: DoubleArray, start: BooleanArray): DoubleArray {
    val cs = cumsum(x)
    var last = 0
    return series(x.size) { t ->
        if (start[t] && t > last) last = t
        if (last > 0) cs[t] - (cs[last] - x[last]) else cs[t]
    }
}

/** Rolling sum over [n] values; NaN during the warm-up. */
internal fun windowSum(x: DoubleArray, n: Int): DoubleArray {
    val cs = cumsum(x)
    return series(x.size) { t -> if (t < n - 1) NAN else cs[t] - (if (t >= n) cs[t - n] else 0.0) }
}

/** Simple moving average; any NaN inside the window gives NaN. */
internal fun sma(x: DoubleArray, n: Int): DoubleArray {
    val total = windowSum(series(x.size) { if (x[it].isNaN()) 0.0 else x[it] }, n)
    val count = windowSum(series(x.size) { if (x[it].isNaN()) 0.0 else 1.0 }, n)
    return series(x.size) { if (count[it] == n.toDouble()) total[it] / n else NAN }
}

/** Population (ddof = 0) rolling standard deviation. */
internal fun rollingStd(x: DoubleArray, n: Int): DoubleArray {
    val mean = sma(x, n)
    val sq = sma(series(x.size) { x[it] * x[it] }, n)
    return series(x.size) { sqrt(nanMax(sq[it] - mean[it] * mean[it], 0.0)) }
}

private inline fun rollingReduce(x: DoubleArray, n: Int, pick: (Double, Double) -> Double): DoubleArray {
    if (x.size < n) return DoubleArray(x.size) { NAN }
    return series(x.size) { t ->
        if (t < n - 1) {
            NAN
        } else {
            var r = x[t - n + 1]
            for (i in t - n + 2..t) r = pick(r, x[i])
            r
        }
    }
}

/** Highest value of the last [n] (NaN if one of them is). */
internal fun rollingMax(x: DoubleArray, n: Int): DoubleArray = rollingReduce(x, n, ::nanMax)

/** Lowest value of the last [n] (NaN if one of them is). */
internal fun rollingMin(x: DoubleArray, n: Int): DoubleArray = rollingReduce(x, n, ::nanMin)

/** NaN-propagating maximum, like NumPy's `maximum`. */
internal fun nanMax(a: Double, b: Double): Double = if (a.isNaN() || b.isNaN()) NAN else if (a >= b) a else b

/** NaN-propagating minimum, like NumPy's `minimum`. */
internal fun nanMin(a: Double, b: Double): Double = if (a.isNaN() || b.isNaN()) NAN else if (a <= b) a else b

/**
 * Exponential moving average with pandas' `adjust=False` semantics: NaN until the first value, seeded with it, and
 * a NaN later on keeps the previous average.
 */
internal fun ewm(x: DoubleArray, alpha: Double): DoubleArray {
    // With no NaN after the first value the desktop runs a parallel scan that seeds with alpha * (x / alpha), which
    // can be an ulp off x. Seed the same way, so two averages of the same close start exactly equal or unequal as
    // they do there (a cross alert on the second bar depends on it).
    val first = x.indexOfFirst { !it.isNaN() }
    val scan = first < 0 || (first until x.size).none { x[it].isNaN() }
    val out = DoubleArray(x.size)
    var state = NAN
    for (t in x.indices) {
        val xt = x[t]
        state = when {
            state.isNaN() -> if (scan) alpha * (xt / alpha) else xt
            xt.isNaN() -> state
            else -> alpha * xt + (1 - alpha) * state
        }
        out[t] = state
    }
    return out
}

internal fun ema(x: DoubleArray, n: Int): DoubleArray = ewm(x, 2.0 / (n + 1))

/** Wilder's smoothing (RMA), used by the RSI and the ATR. */
internal fun wilder(x: DoubleArray, n: Int): DoubleArray = ewm(x, 1.0 / n)

/** True range: the candle's range widened to the previous close; the first candle's is its own range. */
internal fun trueRange(o: Ohlc): DoubleArray {
    val prev = shift(o.close)
    return series(o.size) { t ->
        val hl = o.high[t] - o.low[t]
        if (prev[t].isNaN()) hl else nanMax(hl, nanMax(abs(o.high[t] - prev[t]), abs(o.low[t] - prev[t])))
    }
}

/** A 0/1 alert series from [cond], NaN wherever one of [inputs] is NaN (warm-up). */
internal fun flag(cond: (Int) -> Boolean, vararg inputs: DoubleArray): DoubleArray {
    val n = inputs[0].size
    return series(n) { t -> if (inputs.any { it[t].isNaN() }) NAN else if (cond(t)) 1.0 else 0.0 }
}

/** Alert: [a] crosses above ([up]) or below [b] on this bar; NaN until both have two values. */
internal fun cross(a: DoubleArray, b: DoubleArray, up: Boolean): DoubleArray {
    val pa = shift(a)
    val pb = shift(b)
    return flag({ t -> if (up) a[t] > b[t] && pa[t] <= pb[t] else a[t] < b[t] && pa[t] >= pb[t] }, a, b, pa, pb)
}

internal fun cross(a: DoubleArray, level: Double, up: Boolean): DoubleArray = cross(a, constant(a, level), up)
