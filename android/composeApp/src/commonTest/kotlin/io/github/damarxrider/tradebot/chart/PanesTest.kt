// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import androidx.compose.ui.graphics.Color
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.studies.ChartStudies
import io.github.damarxrider.tradebot.studies.renderStudies
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PanesTest {
    private fun assertNear(expected: Float, actual: Float) = assertEquals(expected, actual, 1e-3f)

    @Test
    fun withoutPanesThePriceTakesTheWholeHeight() {
        assertEquals(listOf(PaneBounds(0f, 500f)), paneLayout(500f, 0, 6f))
    }

    @Test
    fun onePaneGetsItsShareBelowThePriceAfterAGap() {
        val (price, rsi) = paneLayout(500f, 1, 6f, paneShare = 0.2f)
        assertNear(100f, rsi.height)
        assertNear(500f, rsi.bottom)
        assertNear(6f, rsi.top - price.bottom)
        assertEquals(0f, price.top)
    }

    @Test
    fun manyPanesShrinkEvenlyAndLeaveThePriceItsPart() {
        val layout = paneLayout(500f, 6, 6f, paneShare = 0.2f, maxPanesShare = 0.6f)
        assertEquals(7, layout.size)
        val heights = layout.drop(1).map { it.height }
        heights.forEach { assertNear(heights[0], it) }
        assertTrue(layout[0].height >= 500f * 0.4f - 1e-3f, "price ${layout[0].height}")
        assertNear(500f, layout.last().bottom)
        layout.zipWithNext().forEach { (a, b) -> assertNear(6f, b.top - a.bottom) }
    }

    @Test
    fun panesNeverGetANegativeHeight() {
        val layout = paneLayout(20f, 5, 6f)
        assertTrue(layout.all { it.height >= 0f }, "$layout")
    }

    @Test
    fun seriesRangeSkipsNaNAndIncludesTheLevels() {
        val rsi = doubleArrayOf(Double.NaN, 45.0, 55.0, 60.0)
        assertEquals(45.0 to 60.0, seriesRange(listOf(rsi), 0..3))
        assertEquals(30.0 to 70.0, seriesRange(listOf(rsi), 0..3, listOf(30.0, 70.0)))
        assertEquals(55.0 to 60.0, seriesRange(listOf(rsi), 2..9))
        assertNull(seriesRange(listOf(rsi), 0..0))
    }

    @Test
    fun aFlatSeriesGetsABandAroundIt() {
        val (lo, hi) = seriesRange(listOf(doubleArrayOf(0.0, 0.0)), 0..1)!!
        assertTrue(lo < 0.0 && hi > 0.0)
    }

    @Test
    fun overlaysGoOnThePriceAndOscillatorsGetAPaneEach() {
        val candles = List(60) { i -> Candle(i * 3_600_000L, 100.0 + i, 101.0 + i, 99.0 + i, 100.5 + i, 10.0) }
        val palette = List(6) { Color(it * 40, 0, 0) }
        val studies = ChartStudies().add("sma").add("rsi").add("bbands").add("macd").add("ema").toggle(5).studies
        val layers = renderStudies(studies, candles, io.github.damarxrider.tradebot.theme.GraphiteColors.copy(series = palette))
        // sma 1 line, bbands 3 lines (only the first named); the hidden ema is left out
        assertEquals(listOf("SMA 20", "Bollinger Bands 20, 2", "", ""), layers.overlays.map { it.name })
        assertEquals(listOf("RSI 14", "MACD 12, 26, 9"), layers.panes.map { it.title })
        assertEquals(listOf(30.0, 70.0), layers.panes[0].levels)
        assertEquals(3, layers.panes[1].lines.size)
        assertEquals(palette[studies[0].color], layers.overlays[0].color)
        assertEquals(palette[studies[2].color + 1], layers.overlays[2].color)
        assertTrue(layers.overlays.all { it.values.size == candles.size })
    }
}
