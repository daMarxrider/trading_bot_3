// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.ui.settleStop
import io.github.damarxrider.tradebot.ui.formatAmount
import io.github.damarxrider.tradebot.ui.formatPrice
import io.github.damarxrider.tradebot.ui.formatPriceCompact
import io.github.damarxrider.tradebot.ui.niceStep
import io.github.damarxrider.tradebot.ui.niceTicks
import io.github.damarxrider.tradebot.ui.stepDecimals
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChartViewportTest {
    private val limits = ChartViewport.Limits(minCandleWidth = 2f, maxCandleWidth = 40f, minVisible = 5)
    private val plot = 300f

    @Test
    fun latestShowsTheNewestCandleAtTheRight() {
        val vp = ChartViewport.latest(count = 100, candleWidth = 10f)
        assertEquals(72..99, vp.visible(plot, 100))
        assertEquals(99, vp.candleAt(plot - 25f, plot, 100)) // two empty slots, then the newest candle
    }

    @Test
    fun panningRightShowsOlderCandles() {
        val vp = ChartViewport(10f, 100f).panBy(50f, plot, 100, limits)
        assertEquals(95f, vp.rightIndex)
    }

    @Test
    fun panStopsAtBothEnds() {
        assertEquals(5f, ChartViewport(10f, 100f).panBy(10_000f, plot, 100, limits).rightIndex)
        assertEquals(115f, ChartViewport(10f, 100f).panBy(-10_000f, plot, 100, limits).rightIndex) // half a screen
    }

    @Test
    fun zoomKeepsTheCandleUnderTheFingers() {
        val vp = ChartViewport(10f, 100f)
        val focus = 120f
        val before = vp.candleAt(focus, plot, 200)
        val zoomed = vp.zoomBy(2f, focus, plot, 200, limits)
        assertEquals(20f, zoomed.candleWidth)
        assertEquals(before, zoomed.candleAt(focus, plot, 200))
    }

    @Test
    fun zoomIsClampedToTheCandleWidthLimits() {
        assertEquals(40f, ChartViewport(10f, 100f).zoomBy(100f, 0f, plot, 200, limits).candleWidth)
        assertEquals(2f, ChartViewport(10f, 100f).zoomBy(0.01f, 0f, plot, 200, limits).candleWidth)
    }

    @Test
    fun newCandlesAreFollowedOnlyWhenTheNewestWasInView() {
        assertEquals(103f, ChartViewport(10f, 102f).follow(100, 101).rightIndex)
        assertEquals(50f, ChartViewport(10f, 50f).follow(100, 101).rightIndex)
    }

    @Test
    fun priceRangeCoversCandlesAndOverlaysButSkipsGaps() {
        val lows = doubleArrayOf(10.0, 8.0, 12.0)
        val highs = doubleArrayOf(11.0, 9.0, 13.0)
        val overlay = doubleArrayOf(Double.NaN, 20.0, Double.NaN)
        assertEquals(8.0 to 20.0, priceRange({ lows[it] }, { highs[it] }, 0..2, listOf(overlay)))
        assertEquals(10.0 to 11.0, priceRange({ lows[it] }, { highs[it] }, 0..0, listOf(overlay)))
        assertNull(priceRange({ 0.0 }, { 0.0 }, IntRange.EMPTY))
    }

    @Test
    fun sheetSettlesOnTheNearestStopOrFlingsToTheNext() {
        val stops = listOf(80f, 400f, 700f)
        assertEquals(400f, settleStop(300f, 0f, stops))
        assertEquals(400f, settleStop(300f, -2000f, stops)) // a fling moves one stop
        assertEquals(80f, settleStop(300f, 2000f, stops))
        assertEquals(700f, settleStop(700f, -2000f, stops))
    }
}

class PriceFormatTest {
    @Test
    fun pricesUseTheMockupsDecimals() {
        assertEquals("64,218.50", formatPrice(64218.5))
        assertEquals("0.3621", formatPrice(0.3621))
        assertEquals("0.002309", formatPrice(0.002309))
        assertEquals("—", formatPrice(null))
        assertEquals("63,980", formatPriceCompact(63980.4))
        assertEquals("3,412.07", formatPriceCompact(3412.07))
    }

    @Test
    fun amounts() {
        assertEquals("0.5000", formatAmount(0.5))
        assertEquals("14.820", formatAmount(14.82))
        assertEquals("1,234", formatAmount(1234.4))
    }

    @Test
    fun gridStepsAreOneTwoFive() {
        assertEquals(100.0, niceStep(500.0, 5))
        assertEquals(200.0, niceStep(1000.0, 5))
        assertEquals(0.5, niceStep(2.5, 5))
        assertEquals(listOf(100.0, 200.0, 300.0), niceTicks(55.0, 310.0, 3))
        assertEquals(2, stepDecimals(0.05))
        assertEquals(0, stepDecimals(100.0))
    }
}
