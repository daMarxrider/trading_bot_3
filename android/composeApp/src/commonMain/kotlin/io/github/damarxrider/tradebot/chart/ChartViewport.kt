// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import kotlin.math.ceil
import kotlin.math.floor

/**
 * The horizontal view of the candle chart. Candle `i` spans `[i, i + 1)` in index space; [rightIndex] is the index
 * at the plot's right edge and [candleWidth] the pixels per candle. Pure math, so gestures and drawing agree and it
 * can be tested without a device.
 */
data class ChartViewport(val candleWidth: Float, val rightIndex: Float) {

    /** X of index-space position [t] in a plot [plotWidth] pixels wide; the centre of candle i is `xOf(i + 0.5f)`. */
    fun xOf(t: Float, plotWidth: Float): Float = plotWidth - (rightIndex - t) * candleWidth

    /** The candle under [x], clamped to the data. */
    fun candleAt(x: Float, plotWidth: Float, count: Int): Int =
        floor(rightIndex - (plotWidth - x) / candleWidth).toInt().coerceIn(0, (count - 1).coerceAtLeast(0))

    /** First and last candle (inclusive) at least partly on screen; empty when nothing is. */
    fun visible(plotWidth: Float, count: Int): IntRange {
        val first = floor(rightIndex - plotWidth / candleWidth).toInt().coerceAtLeast(0)
        val last = (ceil(rightIndex).toInt() - 1).coerceAtMost(count - 1)
        return first..last
    }

    /** Dragging [dx] pixels to the right shows older candles. */
    fun panBy(dx: Float, plotWidth: Float, count: Int, limits: Limits): ChartViewport =
        copy(rightIndex = rightIndex - dx / candleWidth).clamped(plotWidth, count, limits)

    /** Pinch by [factor] around [focusX]: the candle under the fingers stays under them. */
    fun zoomBy(factor: Float, focusX: Float, plotWidth: Float, count: Int, limits: Limits): ChartViewport {
        val anchor = rightIndex - (plotWidth - focusX) / candleWidth
        val width = (candleWidth * factor).coerceIn(limits.minCandleWidth, limits.maxCandleWidth)
        return ChartViewport(width, anchor + (plotWidth - focusX) / width).clamped(plotWidth, count, limits)
    }

    /**
     * Keeps some candles on screen: the right edge may run up to half a screen past the newest candle and no further
     * left than [Limits.minVisible] candles into the data.
     */
    fun clamped(plotWidth: Float, count: Int, limits: Limits): ChartViewport {
        val onScreen = plotWidth / candleWidth
        val max = count + onScreen / 2
        val min = minOf(limits.minVisible.toFloat(), count.toFloat())
        return copy(rightIndex = rightIndex.coerceIn(min, maxOf(min, max)))
    }

    /**
     * After a reload from [oldCount] to [newCount] candles: a view that showed the newest candle keeps following it,
     * one scrolled back stays on the same candles.
     */
    fun follow(oldCount: Int, newCount: Int): ChartViewport =
        if (rightIndex >= oldCount && newCount > oldCount) copy(rightIndex = rightIndex + (newCount - oldCount)) else this

    data class Limits(val minCandleWidth: Float, val maxCandleWidth: Float, val minVisible: Int = 5)

    companion object {
        /** The newest candles, with [rightPad] empty candle slots on the right for the last-price tag to breathe. */
        fun latest(count: Int, candleWidth: Float, rightPad: Float = 2f) = ChartViewport(candleWidth, count + rightPad)
    }
}

/** Lowest low and highest high of [range], widened by [overlays]' values; null when there is nothing to show. */
fun priceRange(
    lows: (Int) -> Double,
    highs: (Int) -> Double,
    range: IntRange,
    overlays: List<DoubleArray> = emptyList(),
): Pair<Double, Double>? {
    if (range.isEmpty()) return null
    var lo = Double.POSITIVE_INFINITY
    var hi = Double.NEGATIVE_INFINITY
    for (i in range) {
        lo = minOf(lo, lows(i))
        hi = maxOf(hi, highs(i))
        for (o in overlays) {
            val v = o.getOrNull(i) ?: continue
            if (v.isFinite()) {
                lo = minOf(lo, v)
                hi = maxOf(hi, v)
            }
        }
    }
    if (!lo.isFinite() || !hi.isFinite()) return null
    if (hi == lo) return (lo - lo * 0.01 - 1e-9) to (hi + hi * 0.01 + 1e-9)
    return lo to hi
}
