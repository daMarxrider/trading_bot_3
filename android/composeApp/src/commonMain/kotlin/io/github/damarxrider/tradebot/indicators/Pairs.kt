// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Numbers for a pair of assets that move together, as the desktop's `tradebot.analysis.pairs`: the z-score of the
 * gap between their log prices (rolling OLS or Kalman hedge ratio), the half-life of the gap and summary stats.
 *
 * The legs are given as close prices on the same candles. Candles where a leg is missing (NaN) or not positive are
 * left out of the calculation and come back as NaN, as on the desktop's pairs page.
 */
object Pairs {
    /** Hedge ratio, correlation and z-score per candle; every value uses only candles before its bar. */
    class Rolling(val beta: DoubleArray, val correlation: DoubleArray, val zscore: DoubleArray)

    class Stats(
        val bars: Int,
        /** Of the legs' log returns. */
        val correlation: Double,
        /** Hedge ratio: log a ≈ α + β · log b. */
        val beta: Double,
        /** Where the log spread is now, in standard deviations from its mean. */
        val zscore: Double,
        /** Candles for a gap to close halfway; null when the spread doesn't revert. */
        val halfLife: Double?,
        val spreadMean: Double,
        val spreadStd: Double,
    )

    /** Indices of the candles where both legs are there and positive, and their log prices. */
    internal class Logs(val keep: IntArray, val a: DoubleArray, val b: DoubleArray) {
        /** [x], one value per kept candle, back on all [size] candles (NaN on the left-out ones). */
        fun spread(x: DoubleArray, size: Int): DoubleArray = scatter(keep, x, size)
    }

    private fun scatter(keep: IntArray, x: DoubleArray, size: Int): DoubleArray {
        val out = DoubleArray(size) { NAN }
        for ((i, k) in keep.withIndex()) out[k] = x[i]
        return out
    }

    internal fun logs(a: DoubleArray, b: DoubleArray): Logs {
        require(a.size == b.size) { "both legs need the same candles: ${a.size} vs ${b.size}" }
        val keep = a.indices.filter { a[it] > 0 && b[it] > 0 }.toIntArray() // NaN compares false
        return Logs(keep, DoubleArray(keep.size) { ln(a[keep[it]]) }, DoubleArray(keep.size) { ln(b[keep[it]]) })
    }

    /** Sample covariance (ddof 1) of each [window]-candle window ending at a bar; NaN while warming up or with a NaN. */
    private fun rollingCov(x: DoubleArray, y: DoubleArray, window: Int): DoubleArray = series(x.size) { t ->
        if (t < window - 1) return@series NAN
        var sx = 0.0
        var sy = 0.0
        for (i in t - window + 1..t) {
            sx += x[i]
            sy += y[i]
        }
        val mx = sx / window
        val my = sy / window
        var s = 0.0
        for (i in t - window + 1..t) s += (x[i] - mx) * (y[i] - my)
        s / (window - 1)
    }

    private fun rollingMean(x: DoubleArray, window: Int): DoubleArray = series(x.size) { t ->
        if (t < window - 1) return@series NAN
        var s = 0.0
        for (i in t - window + 1..t) s += x[i]
        s / window
    }

    /**
     * Rolling OLS hedge ratio, correlation and z-score of the gap over [window] candles (NaN until that many exist).
     * β and the regression line come from the window ending at the previous bar, so a bar never shapes its own
     * yardstick.
     */
    fun rolling(a: DoubleArray, b: DoubleArray, window: Int = 60): Rolling {
        require(window >= 2) { "the window needs at least 2 candles, not $window" }
        val l = logs(a, b)
        val la = l.a
        val lb = l.b
        val n = la.size
        val varA = rollingCov(la, la, window)
        val varB = rollingCov(lb, lb, window)
        val cov = rollingCov(la, lb, window)
        val meanA = rollingMean(la, window)
        val meanB = rollingMean(lb, window)
        val beta = series(n) { cov[it] / varB[it] }
        val alpha = series(n) { meanA[it] - beta[it] * meanB[it] }
        val corr = series(n) { cov[it] / sqrt(varA[it] * varB[it]) }
        val residStd = series(n) {
            val q = 1 - corr[it] * corr[it]
            sqrt(varA[it]) * sqrt(if (q < 1e-12) 1e-12 else q) // NaN stays NaN
        }
        val pb = shift(beta)
        val pa = shift(alpha)
        val pc = shift(corr)
        val ps = shift(residStd)
        val z = series(n) { (la[it] - pa[it] - pb[it] * lb[it]) / ps[it] }
        return Rolling(l.spread(pb, a.size), l.spread(pc, a.size), l.spread(z, a.size))
    }

    /**
     * Hedge ratio and z-score from a Kalman filter: log a = α + β · log b with (α, β) drifting as a random walk.
     * [delta] is how fast (α, β) may drift, [obsVar] the assumed noise of the gap. The z-score is each bar's forecast
     * error from the state before the bar, in units of the recent errors (exponentially weighted over [span]
     * candles). The first 30 candles are NaN while the filter settles; the correlation is the rolling one over 60.
     */
    fun kalman(a: DoubleArray, b: DoubleArray, delta: Double = 1e-4, obsVar: Double = 1e-3, span: Int = 100): Rolling {
        val l = logs(a, b)
        val y = l.a
        val x = l.b
        val n = y.size
        var s0 = 1.0 // β
        var s1 = 0.0 // α
        var c00 = 1.0
        var c01 = 0.0
        var c10 = 0.0
        var c11 = 1.0
        val drift = delta / (1 - delta)
        val lam = 1 - 2.0 / (span + 1)
        val warm = 30
        val beta = DoubleArray(n) { NAN }
        val z = DoubleArray(n) { NAN }
        val errs = DoubleArray(n)
        var variance = 0.0
        for (t in 0 until n) {
            val h0 = x[t]
            val h1 = 1.0
            c00 += drift
            c11 += drift
            val err = y[t] - (h0 * s0 + h1 * s1)
            errs[t] = err
            if (t == warm) {
                var sum = 0.0
                for (i in 0 until warm) sum += errs[i] * errs[i]
                variance = sum / warm
            }
            if (t >= warm) {
                beta[t] = s0
                z[t] = if (variance > 0) err / sqrt(variance) else NAN
                variance = lam * variance + (1 - lam) * err * err
            }
            // cov @ h, then h @ cov @ h
            val ch0 = c00 * h0 + c01 * h1
            val ch1 = c10 * h0 + c11 * h1
            val sVar = (h0 * c00 + h1 * c10) * h0 + (h0 * c01 + h1 * c11) * h1 + obsVar
            val g0 = ch0 / sVar
            val g1 = ch1 / sVar
            s0 += g0 * err
            s1 += g1 * err
            // cov - outer(gain, h) @ cov
            val m00 = g0 * h0
            val m01 = g0 * h1
            val m10 = g1 * h0
            val m11 = g1 * h1
            val n00 = c00 - (m00 * c00 + m01 * c10)
            val n01 = c01 - (m00 * c01 + m01 * c11)
            val n10 = c10 - (m10 * c00 + m11 * c10)
            val n11 = c11 - (m10 * c01 + m11 * c11)
            c00 = n00
            c01 = n01
            c10 = n10
            c11 = n11
        }
        val varA = rollingCov(y, y, 60)
        val varB = rollingCov(x, x, 60)
        val cov = rollingCov(y, x, 60)
        val corr = shift(series(n) { cov[it] / sqrt(varA[it] * varB[it]) })
        return Rolling(l.spread(beta, a.size), l.spread(corr, a.size), l.spread(z, a.size))
    }

    /** Least-squares slope and intercept of y = intercept + slope · x. */
    internal fun fit(x: DoubleArray, y: DoubleArray, from: Int = 0, to: Int = x.size): Pair<Double, Double> {
        val n = to - from
        var mx = 0.0
        var my = 0.0
        for (i in from until to) {
            mx += x[i]
            my += y[i]
        }
        mx /= n
        my /= n
        var sxy = 0.0
        var sxx = 0.0
        for (i in from until to) {
            sxy += (x[i] - mx) * (y[i] - my)
            sxx += (x[i] - mx) * (x[i] - mx)
        }
        val slope = sxy / sxx
        return slope to my - slope * mx
    }

    /**
     * Mean-reversion half-life in candles from an AR(1) fit x[t] = c + φ · x[t−1]: −ln 2 / ln φ. Null unless
     * 0 < φ < 1 (the series wanders off instead of coming back) or with fewer than 10 values.
     */
    fun halfLife(x: DoubleArray): Double? {
        if (x.size < 10) return null
        val phi = fit(x.copyOfRange(0, x.size - 1), x.copyOfRange(1, x.size)).first
        return if (phi > 0 && phi < 1) -ln(2.0) / ln(phi) else null
    }

    /** Statistics of two close-price series over the candles both have. */
    fun stats(a: DoubleArray, b: DoubleArray): Stats {
        val l = logs(a, b)
        val la = l.a
        val lb = l.b
        val n = la.size
        require(n >= 10) { "need at least 10 common candles" }
        val beta = fit(lb, la).first
        val spread = DoubleArray(n) { la[it] - beta * lb[it] }
        val mean = spread.sum() / n
        var ss = 0.0
        for (v in spread) ss += (v - mean) * (v - mean)
        val std = sqrt(ss / n)
        val ra = DoubleArray(n - 1) { la[it + 1] - la[it] }
        val rb = DoubleArray(n - 1) { lb[it + 1] - lb[it] }
        val cr = rollingCov(ra, rb, n - 1).last() / sqrt(rollingCov(ra, ra, n - 1).last() * rollingCov(rb, rb, n - 1).last())
        return Stats(
            bars = n, correlation = cr, beta = beta,
            zscore = if (std > 0) (spread.last() - mean) / std else 0.0,
            halfLife = halfLife(spread), spreadMean = mean, spreadStd = std,
        )
    }

    /** Everything the pairs page shows per candle: hedge ratio, correlation, z-score, and the chance to close. */
    class Analysis(
        val beta: DoubleArray,
        val correlation: DoubleArray,
        val zscore: DoubleArray,
        /** Chance that a trade opened at the candle closes to ±exit before ±stop within the horizon. */
        val probability: DoubleArray,
        /** Half-life in candles the chance assumes, from the last 2 × window candles. */
        val halfLife: DoubleArray,
    )

    /**
     * The desktop pairs page: the z-score by the rolling ([kalman] false) or Kalman method, and the gap-closing
     * chance ([Reversion]) with κ estimated over the last 2 × [window] candles. Needs 0 ≤ [exit] < [stop].
     */
    fun analyse(a: DoubleArray, b: DoubleArray, window: Int = 60, kalman: Boolean = false, horizon: Double = 30.0,
                exit: Double = 0.5, stop: Double = 4.0): Analysis {
        val roll = if (kalman) kalman(a, b) else rolling(a, b, window)
        val keep = logs(a, b).keep
        val z = DoubleArray(keep.size) { roll.zscore[keep[it]] } // the candles both legs have, as the desktop's series
        val rev = Reversion.reversion(z, horizon, exit, stop, 2 * window)
        return Analysis(roll.beta, roll.correlation, roll.zscore, scatter(keep, rev.probability, a.size), scatter(keep, rev.halfLife, a.size))
    }
}
