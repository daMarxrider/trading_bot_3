// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

/**
 * An indicator drawn in its own pane below the price (RSI, MACD): its lines, the horizontal [levels] (RSI 30 / 70)
 * and a [title] in the pane's corner. It shares the price pane's x-axis, so pan and zoom move both.
 */
class ChartPane(val title: String, val lines: List<OverlaySeries>, val levels: List<Double> = emptyList())

/** Top and bottom of one pane in pixels, top = 0. */
data class PaneBounds(val top: Float, val bottom: Float) {
    val height: Float get() = bottom - top
}

/**
 * Splits [height] between the price pane (first) and [panes] sub-panes below it, [gap] pixels apart. Each sub-pane
 * gets [paneShare] of the height, but together they never take more than [maxPanesShare], so the price stays the
 * main pane however many indicators are open; they shrink evenly instead.
 */
fun paneLayout(
    height: Float,
    panes: Int,
    gap: Float,
    paneShare: Float = 0.22f,
    maxPanesShare: Float = 0.6f,
): List<PaneBounds> {
    if (panes <= 0 || height <= 0f) return listOf(PaneBounds(0f, height.coerceAtLeast(0f)))
    val gap = minOf(gap, height * maxPanesShare / panes) // tiny charts: the gaps must fit in the panes' share too
    val each = minOf(height * paneShare, (height * maxPanesShare - panes * gap) / panes).coerceAtLeast(0f)
    val price = height - panes * (each + gap)
    return buildList {
        add(PaneBounds(0f, price))
        var top = price + gap
        repeat(panes) {
            add(PaneBounds(top, top + each))
            top += each + gap
        }
    }
}

/**
 * Lowest and highest finite value of [series] over [range], widened to the [levels]; null when there is none.
 * A flat line gets a small band around it, so it draws in the middle of its pane.
 */
fun seriesRange(series: List<DoubleArray>, range: IntRange, levels: List<Double> = emptyList()): Pair<Double, Double>? {
    var lo = Double.POSITIVE_INFINITY
    var hi = Double.NEGATIVE_INFINITY
    for (values in series) {
        for (i in range) {
            val v = values.getOrNull(i) ?: continue
            if (v.isFinite()) {
                lo = minOf(lo, v)
                hi = maxOf(hi, v)
            }
        }
    }
    if (!lo.isFinite()) return null
    for (level in levels) {
        lo = minOf(lo, level)
        hi = maxOf(hi, level)
    }
    if (hi == lo) {
        val pad = if (lo == 0.0) 1.0 else kotlin.math.abs(lo) * 0.01
        return (lo - pad) to (hi + pad)
    }
    return lo to hi
}
