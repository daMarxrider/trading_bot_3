// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import kotlin.math.E
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/*
 * The normal distribution as Python's statistics.NormalDist computes it (Wichura's AS241 for the inverse, erf for the
 * cumulative), and the deflated Sharpe ratio of the desktop's backtest metrics.
 */

/** erf to about 1e-15: the Taylor series near zero, the continued fraction of erfc further out. */
fun erf(x: Double): Double {
    if (x.isNaN()) return x
    val a = abs(x)
    if (a < 2.5) {
        var term = a
        var sum = a
        var n = 0
        while (abs(term) > 1e-17 * abs(sum)) {
            n++
            term *= -a * a / n
            sum += term / (2 * n + 1)
            if (n > 200) break
        }
        val r = 2 / sqrt(PI) * sum
        return if (x < 0) -r else r
    }
    // erfc(a) = exp(-a²)/√π · 1/(a + 1/2/(a + 1/(a + 3/2/(a + ...)))) by Lentz's method
    val tiny = 1e-300
    var f = a
    var c = a
    var d = 0.0
    for (k in 1..300) {
        val ak = k / 2.0
        d = a + ak * d
        d = if (d == 0.0) tiny else 1 / d
        c = a + ak / c
        if (c == 0.0) c = tiny
        val delta = c * d
        f *= delta
        if (abs(delta - 1) < 1e-16) break
    }
    val erfc = exp(-a * a) / sqrt(PI) / f
    val r = 1 - erfc
    return if (x < 0) -r else r
}

/** Python's `NormalDist().cdf(x)`. */
fun normalCdf(x: Double): Double = 0.5 * (1 + erf(x / sqrt(2.0)))

/** Python's `NormalDist().inv_cdf(p)` (Wichura, AS241), for 0 < p < 1. */
fun normalInvCdf(p: Double): Double {
    require(p > 0 && p < 1) { "p must be in (0.0, 1.0)" }
    val q = p - 0.5
    if (abs(q) <= 0.425) {
        val r = 0.180625 - q * q
        val num = (((((((2.5090809287301226727e+3 * r + 3.3430575583588128105e+4) * r + 6.7265770927008700853e+4) * r +
            4.5921953931549871457e+4) * r + 1.3731693765509461125e+4) * r + 1.9715909503065514427e+3) * r +
            1.3314166789178437745e+2) * r + 3.3871328727963666080e+0) * q
        val den = (((((((5.2264952788528545610e+3 * r + 2.8729085735721942674e+4) * r + 3.9307895800092710610e+4) * r +
            2.1213794301586595867e+4) * r + 5.3941960214247511077e+3) * r + 6.8718700749205790830e+2) * r +
            4.2313330701600911252e+1) * r + 1.0)
        return num / den
    }
    var r = if (q <= 0) p else 1 - p
    r = sqrt(-ln(r))
    val x = if (r <= 5.0) {
        r -= 1.6
        val num = (((((((7.74545014278341407640e-4 * r + 2.27238449892691845833e-2) * r + 2.41780725177450611770e-1) * r +
            1.27045825245236838258e+0) * r + 3.64784832476320460504e+0) * r + 5.76949722146069140550e+0) * r +
            4.63033784615654529590e+0) * r + 1.42343711074968357734e+0)
        val den = (((((((1.05075007164441684324e-9 * r + 5.47593808499534494600e-4) * r + 1.51986665636164571966e-2) * r +
            1.48103976427480074590e-1) * r + 6.89767334985100004550e-1) * r + 1.67638483018380384940e+0) * r +
            2.05319162663775882187e+0) * r + 1.0)
        num / den
    } else {
        r -= 5.0
        val num = (((((((2.01033439929228813265e-7 * r + 2.71155556874348757815e-5) * r + 1.24266094738807843860e-3) * r +
            2.65321895265761230930e-2) * r + 2.96560571828504891230e-1) * r + 1.78482653991729133580e+0) * r +
            5.46378491116411436990e+0) * r + 6.65790464350110377720e+0)
        val den = (((((((2.04426310338993978564e-15 * r + 1.42151175831644588870e-7) * r + 1.84631831751005468180e-5) * r +
            7.86869131145613259100e-4) * r + 1.48753612908506148525e-2) * r + 1.36929880922735805310e-1) * r +
            5.99832206555887937690e-1) * r + 1.0)
        num / den
    }
    return if (q < 0.0) -x else x
}

/**
 * Deflated Sharpe ratio (Bailey & López de Prado, 2014; desktop `metrics.deflated_sharpe`): the probability that the
 * per-candle Sharpe ratio of [returns] beats the best one expected from [trials] strategies without an edge, whose
 * Sharpe ratios are [trialSharpes]. Returns (probability, the luck threshold), both per candle; NaN when undefined.
 */
fun deflatedSharpe(returns: DoubleArray, trialSharpes: DoubleArray, trials: Int? = null): Pair<Double, Double> {
    val r = returns.filter { it.isFinite() }
    val srTrials = trialSharpes.filter { it.isFinite() }
    val n = trials ?: srTrials.size
    if (r.size < 3) return Double.NaN to Double.NaN
    val mean = r.average()
    val std = sqrt(r.sumOf { (it - mean) * (it - mean) } / r.size)
    if (!(std > 0)) return Double.NaN to Double.NaN
    val sr = mean / std
    val gamma = 0.5772156649
    val luck = if (n > 1 && srTrials.size > 1) {
        val m = srTrials.average()
        val sd = sqrt(srTrials.sumOf { (it - m) * (it - m) } / (srTrials.size - 1))
        sd * ((1 - gamma) * normalInvCdf(1 - 1.0 / n) + gamma * normalInvCdf(1 - 1 / (n * E)))
    } else 0.0
    val centred = r.map { (it - mean) / std }
    val skew = centred.sumOf { it * it * it } / r.size
    val kurt = centred.sumOf { it * it * it * it } / r.size
    val spread = 1 - skew * sr + (kurt - 1) / 4 * sr * sr
    if (!(spread > 0)) return Double.NaN to luck
    return normalCdf((sr - luck) * sqrt(r.size - 1.0) / sqrt(spread)) to luck
}
