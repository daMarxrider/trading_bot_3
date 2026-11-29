// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.ui.niceTicks
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * Maps prices to y pixels between [top] and [bottom], linearly or on a log scale (desktop #60). On the log scale
 * equal percent moves take equal height, so a 10x run over years reads as clearly as last week's 5 %. [lo] and [hi]
 * are view units: prices, or log10 of prices on the log scale.
 */
class PriceScale private constructor(
    val log: Boolean,
    val lo: Double,
    val hi: Double,
    val top: Float,
    val bottom: Float,
) {
    private fun view(price: Double): Double = if (log) log10(price) else price

    /** Y of [price]; NaN for a price the scale can't show (0 or below on the log scale). */
    fun y(price: Double): Float {
        if (log && !(price > 0)) return Float.NaN
        return (top + (hi - view(price)) / (hi - lo) * (bottom - top)).toFloat()
    }

    /** The price at pixel [y]. */
    fun price(y: Float): Double {
        val v = hi - (y - top) / (bottom - top) * (hi - lo)
        return if (log) 10.0.pow(v) else v
    }

    /** The lowest and highest price in view. */
    val prices: Pair<Double, Double> get() = price(bottom) to price(top)

    /** Moved with a drag of [dy] pixels: dragging down pulls the prices down, so higher ones come into view. */
    fun panned(dy: Float): PriceScale {
        val shift = dy / (bottom - top) * (hi - lo)
        return PriceScale(log, lo + shift, hi + shift, top, bottom)
    }

    /** Stretched by [factor] around the middle (above 1 shows a smaller price range). */
    fun zoomed(factor: Float): PriceScale {
        val mid = (lo + hi) / 2
        val half = (hi - lo) / 2 / factor.coerceAtLeast(0.01f)
        return PriceScale(log, mid - half, mid + half, top, bottom)
    }

    /** The same price range drawn between other pixel bounds (the chart was resized). */
    fun between(top: Float, bottom: Float) = PriceScale(log, lo, hi, top, bottom)

    /**
     * Round prices to label, at least [spacing] pixels apart. Linear: 1-2-5 steps. Log, as the desktop axis does:
     * 1-2-5 per decade while they fit, then 1-3, then powers of ten; under about a factor of 2.5 in view, round
     * linear steps of the real prices.
     */
    fun ticks(spacing: Float): List<Double> {
        val fits = maxOf(((bottom - top) / spacing).toInt(), 2)
        if (!log) return niceTicks(lo, hi, minOf(fits, 5))
        val decades = (floor(lo).toInt() - 1)..(ceil(hi).toInt() + 1)
        var ticks = emptyList<Double>()
        for (steps in listOf(listOf(1.0, 2.0, 5.0), listOf(1.0, 3.0), listOf(1.0))) {
            ticks = decades.flatMap { d -> steps.map { m -> m * 10.0.pow(d) } }.filter { log10(it) in lo..hi }
            if (ticks.size in 2..fits) return ticks
        }
        if (ticks.size > fits) {
            val every = ceil(ticks.size.toDouble() / fits).toInt()
            return ticks.filterIndexed { i, _ -> i % every == 0 }
        }
        val (low, high) = prices
        return niceTicks(low, high, minOf(fits, 5)).filter { it > 0 }
    }

    companion object {
        /**
         * The scale for prices [low]..[high], widened by [padding] of the range at both ends (in view units, so the
         * log scale pads by a percentage). [log] falls back to linear when a price is 0 or below; see [logPossible].
         */
        fun of(low: Double, high: Double, log: Boolean, top: Float, bottom: Float, padding: Double): PriceScale {
            val useLog = log && logPossible(low)
            var a = if (useLog) log10(low) else low
            var b = if (useLog) log10(high) else high
            if (b - a <= 0) {
                val half = if (useLog) 0.01 else maxOf(kotlin.math.abs(a) * 0.01, 1e-9)
                a -= half
                b += half
            }
            val pad = (b - a) * padding
            return PriceScale(useLog, a - pad, b + pad, top, bottom)
        }

        /** The log scale can only show prices above 0 (a ratio or a spread can go negative). */
        fun logPossible(low: Double): Boolean = low > 0 && low.isFinite()
    }
}
