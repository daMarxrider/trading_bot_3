// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.round

/**
 * How likely a pair's gap closes before the stop, as the desktop's `tradebot.analysis.reversion` (#223): the
 * Feynman–Kac formula on the Ornstein–Uhlenbeck model of the z-score, dz = −κ z dt + √(2κ) dW.
 *
 * The probability u of |z| reaching the exit band before the stop within N candles solves u_s = −x u_x + u_xx with
 * x = |z| and s = κ·N, u(exit) = 1, u(stop) = 0, u(x, 0) = 0. It is solved once per (exit, stop) into a table over
 * x and s with fully implicit steps (each a tridiagonal solve), and every candle is a bilinear lookup.
 */
object Reversion {
    /** Beyond this κ·N the probability no longer depends on the horizon. */
    const val S_MAX = 20.0
    private const val NX = 201
    private const val STEPS = 8000
    private const val ROWS = 400

    /** The probability `u[i][j]` of reaching |z| = exit before |z| = stop within κ·N = `s[i]` from |z| = `x[j]`. */
    class Table internal constructor(val s: DoubleArray, val x: DoubleArray, val u: Array<DoubleArray>)

    private val tables = LinkedHashMap<Pair<Double, Double>, Table>()

    fun table(exit: Double, stop: Double): Table {
        require(exit >= 0 && exit < stop) { "need 0 <= exit < stop, not exit $exit, stop $stop" }
        tables[exit to stop]?.let { return it }
        return solve(exit, stop).also {
            if (tables.size >= 16) tables.remove(tables.keys.first())
            tables[exit to stop] = it
        }
    }

    private fun solve(exit: Double, stop: Double): Table {
        val step = (stop - exit) / (NX - 1) // NumPy's linspace: i * step + start, the last point exactly stop
        val x = DoubleArray(NX) { if (it == NX - 1) stop else it * step + exit }
        val h = x[1] - x[0]
        val k = S_MAX / STEPS
        val m = NX - 2 // inner points
        val below = DoubleArray(m) { 1 / (h * h) + x[it + 1] / (2 * h) } // weight of u[j-1] in −x u_x + u_xx
        val above = DoubleArray(m) { 1 / (h * h) - x[it + 1] / (2 * h) }
        // (I − k A) u_new = u_old + k b: a tridiagonal M-matrix, so 0 <= u <= 1
        val diag = 1 + k * 2 / (h * h)
        val sub = DoubleArray(m) { -k * below[it] } // row r, column r − 1
        val sup = DoubleArray(m) { -k * above[it] } // row r, column r + 1
        // Thomas algorithm: the elimination factors are the same every step
        val cPrime = DoubleArray(m)
        val denom = DoubleArray(m)
        for (r in 0 until m) {
            denom[r] = if (r == 0) diag else diag - sub[r] * cPrime[r - 1]
            cPrime[r] = sup[r] / denom[r]
        }
        val keep = (0 until ROWS).map { i ->
            val t = if (i == ROWS - 1) 1.0 else i * (1.0 / (ROWS - 1))
            round(STEPS * (t * t)).toInt() // ties to even, as NumPy
        }.distinct().sorted()
        val u = Array(keep.size) { DoubleArray(NX).also { row -> row[0] = 1.0 } }
        var cur = DoubleArray(m)
        val rhs = DoubleArray(m)
        val d = DoubleArray(m)
        var row = 1 // keep[0] == 0: no time, no chance
        for (i in 1..STEPS) {
            for (r in 0 until m) rhs[r] = cur[r]
            rhs[0] += k * below[0] // u(exit) = 1 feeds the first inner point; u(stop) = 0 feeds nothing
            for (r in 0 until m) d[r] = (if (r == 0) rhs[0] else rhs[r] - sub[r] * d[r - 1]) / denom[r]
            val next = DoubleArray(m)
            next[m - 1] = d[m - 1]
            for (r in m - 2 downTo 0) next[r] = d[r] - cPrime[r] * next[r + 1]
            cur = next
            if (row < keep.size && i == keep[row]) {
                cur.copyInto(u[row], destinationOffset = 1)
                row += 1
            }
        }
        return Table(DoubleArray(keep.size) { keep[it] * k }, x, u)
    }

    /**
     * The probability that a trade opened at z-score [z] reaches |z| <= [exit] before |z| >= [stop] within [horizon]
     * candles, at reversion speed [kappa] per candle. NaN where z or κ is NaN or the gap doesn't revert (κ <= 0);
     * 1 inside the exit band, 0 at or beyond the stop.
     */
    fun probability(z: Double, kappa: Double, horizon: Double, exit: Double, stop: Double): Double {
        require(horizon > 0) { "the horizon must be at least one candle, not $horizon" }
        val tab = table(exit, stop)
        if (z.isNaN() || kappa.isNaN() || !(kappa > 0)) return NAN
        val x = abs(z)
        if (x <= exit) return 1.0
        if (x >= stop) return 0.0
        val sg = tab.s
        val s = (kappa * horizon).let { if (it.isNaN()) 0.0 else it }.coerceIn(0.0, S_MAX)
        var right = sg.size // searchsorted(side="right"): the first index with sg[i] > s
        for (idx in sg.indices) if (sg[idx] > s) { right = idx; break }
        val i = (right - 1).coerceIn(0, sg.size - 2)
        val di = (s - sg[i]) / (sg[i + 1] - sg[i])
        val fj = ((x - exit) / (tab.x[1] - tab.x[0])).coerceIn(0.0, NX - 1 - 1e-9)
        val j = fj.toInt()
        val dj = fj - j
        val u = tab.u
        return (u[i][j] * (1 - di) * (1 - dj) + u[i + 1][j] * di * (1 - dj) +
            u[i][j + 1] * (1 - di) * dj + u[i + 1][j + 1] * di * dj)
    }

    /**
     * κ per candle from an AR(1) fit z[t] = c + φ · z[t−1] over the [window] candles before each bar: κ = −ln φ, with
     * φ corrected for the small-sample bias (Kendall: + (1 + 3φ) / n). NaN while fewer than [window] candles exist or
     * when φ is not between 0 and 1. The bar never enters its own estimate.
     */
    fun reversionSpeed(zscore: DoubleArray, window: Int = 60): DoubleArray {
        require(window >= 3) { "the window needs at least 3 candles, not $window" }
        val prev = shift(zscore)
        val n = zscore.size
        val phi = shift(series(n) { t -> windowCov(zscore, prev, t, window) / windowCov(prev, prev, t, window) })
        return series(n) { t ->
            val p = phi[t] + (1 + 3 * phi[t]) / window
            if (p > 0 && p < 1) -ln(p) else NAN
        }
    }

    /** Sample covariance of the [window] values ending at [t]; NaN before that or with a NaN inside. */
    private fun windowCov(x: DoubleArray, y: DoubleArray, t: Int, window: Int): Double {
        if (t < window - 1) return NAN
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
        return s / (window - 1)
    }

    class Result(val probability: DoubleArray, val halfLife: DoubleArray, val kappa: DoubleArray)

    /** Per candle: the [probability] of closing in time and the half-life in candles it assumes. */
    fun reversion(zscore: DoubleArray, horizon: Double, exit: Double, stop: Double, window: Int = 60): Result {
        val kappa = reversionSpeed(zscore, window)
        val p = series(zscore.size) { probability(zscore[it], kappa[it], horizon, exit, stop) }
        return Result(p, series(zscore.size) { ln(2.0) / kappa[it] }, kappa)
    }
}
