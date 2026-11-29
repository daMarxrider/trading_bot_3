// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Does the gap of a pair come back at all? The Engle-Granger test of the desktop's `tradebot.analysis.pairs`:
 * regress log a on log b, then an augmented Dickey-Fuller test on the residual. Levels are coarse (1 / 5 / 10 %),
 * enough to rank pairs.
 */
object Cointegration {
    /** Engle-Granger critical values for two series with a constant (MacKinnon), by significance level. */
    val CRITICAL: Map<Double, Double> = mapOf(0.01 to -3.90, 0.05 to -3.34, 0.10 to -3.04)

    class Result(
        /** ADF t value of the residual; the more negative, the more the gap comes back. NaN: the test can't judge. */
        val stat: Double,
        /** Smallest level in [CRITICAL] the test passes, else 1.0. */
        val level: Double,
        val beta: Double,
    ) {
        val passed: Boolean get() = level < 1.0
        val p: Double get() = pValue(stat)
    }

    /**
     * Approximate p-value of an Engle-Granger t value: log-linear between the critical values, extended past 1 % with
     * the last slope, 1.0 from the 10 % value on (and for NaN).
     */
    fun pValue(stat: Double): Double {
        val pts = CRITICAL.entries.sortedBy { it.value }.map { it.key to it.value } // 0.01 first
        val (p0, t0) = pts[0]
        val (p1, t1) = pts[1]
        if (stat.isNaN() || stat >= pts.last().second) return 1.0
        for (k in 0 until pts.size - 1) {
            val (pa, ta) = pts[k]
            val (pb, tb) = pts[k + 1]
            if (ta <= stat && stat <= tb) return exp(ln(pa) + (stat - ta) / (tb - ta) * (ln(pb) - ln(pa)))
        }
        val slope = (ln(p1) - ln(p0)) / (t1 - t0)
        return max(exp(ln(p0) + (stat - t0) * slope), 1e-12)
    }

    /** ADF lag count for [n] values: Schwert's rule, capped so short series keep enough rows. */
    fun lags(n: Int): Int = minOf((12 * (n / 100.0).pow(0.25)).toInt(), max(0, n / 5))

    /** Augmented Dickey-Fuller t value on [x], no constant (for regression residuals). */
    fun adfStat(x: DoubleArray, lags: Int = lags(x.size)): Double {
        val dx = DoubleArray(x.size - 1) { x[it + 1] - x[it] }
        val rows = dx.size - lags
        require(rows >= 10) { "series too short for the test" }
        val k = lags + 1
        // columns: x[t-1], then the lagged differences dx[t-1] .. dx[t-lags]
        fun col(c: Int, r: Int): Double = if (c == 0) x[lags + r] else dx[lags + r - c]
        val xtx = Array(k) { DoubleArray(k) }
        val xty = DoubleArray(k)
        for (r in 0 until rows) {
            val y = dx[lags + r]
            for (i in 0 until k) {
                val ci = col(i, r)
                xty[i] += ci * y
                for (j in i until k) xtx[i][j] += ci * col(j, r)
            }
        }
        for (i in 0 until k) for (j in 0 until i) xtx[i][j] = xtx[j][i]
        val inv = invert(xtx) ?: return NAN
        val coef = DoubleArray(k) { i -> (0 until k).sumOf { j -> inv[i][j] * xty[j] } }
        var ss = 0.0
        for (r in 0 until rows) {
            var fit = 0.0
            for (i in 0 until k) fit += col(i, r) * coef[i]
            val e = dx[lags + r] - fit
            ss += e * e
        }
        val s2 = ss / (rows - k)
        val stat = coef[0] / sqrt(s2 * inv[0][0])
        return if (stat.isFinite()) stat else NAN
    }

    /** Gauss-Jordan inverse with partial pivoting; null when [m] is singular. */
    private fun invert(m: Array<DoubleArray>): Array<DoubleArray>? {
        val n = m.size
        val a = Array(n) { i -> DoubleArray(2 * n) { j -> if (j < n) m[i][j] else if (j - n == i) 1.0 else 0.0 } }
        for (c in 0 until n) {
            val p = (c until n).maxBy { kotlin.math.abs(a[it][c]) }
            if (a[p][c] == 0.0 || a[p][c].isNaN()) return null
            val t = a[p]; a[p] = a[c]; a[c] = t
            val d = a[c][c]
            for (j in 0 until 2 * n) a[c][j] /= d
            for (r in 0 until n) {
                if (r == c) continue
                val f = a[r][c]
                if (f != 0.0) for (j in 0 until 2 * n) a[r][j] -= f * a[c][j]
            }
        }
        return Array(n) { i -> DoubleArray(n) { j -> a[i][n + j] } }
    }

    /** The test on two close-price series over the candles both have (positive, not NaN); needs 30 of them. */
    fun test(a: DoubleArray, b: DoubleArray): Result {
        val l = Pairs.logs(a, b)
        return testLogs(l.a, l.b)
    }

    /** [test] on log prices that are already clean (both legs there and positive). */
    fun testLogs(la: DoubleArray, lb: DoubleArray): Result {
        require(la.size >= 30) { "need at least 30 common candles" }
        val (beta, alpha) = Pairs.fit(lb, la)
        val stat = adfStat(DoubleArray(la.size) { la[it] - alpha - beta * lb[it] })
        return Result(stat, level(stat), beta)
    }

    private fun level(stat: Double): Double = CRITICAL.keys.sorted().firstOrNull { stat < CRITICAL.getValue(it) } ?: 1.0

    /** Pairs a test at 5 % lets through with no real pairs among [tested]: the desktop's `expected_by_chance`. */
    fun expectedByChance(tested: Int): Double = tested * 0.05
}
