// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.theme.GraphiteColors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StudyLayersStateTest {
    private fun bars(from: Int, n: Int) = (from until from + n).map {
        val c = 100.0 + kotlin.math.sin(it / 5.0) * 10
        Candle(it * 60_000L, c, c + 1, c - 1, c, 1.0)
    }

    private val studies = listOf(Study(1, "sma"), Study(2, "rsi"), Study(3, "macd", color = 2), Study(4, "bbands", visible = false))

    /** What decides the layout: overlay names and colours, and each pane's caption, line names, colours and levels. */
    private fun structure(l: StudyLayers) = l.overlays.map { it.name to it.color } to
        l.panes.map { p -> Triple(p.title, p.lines.map { it.name to it.color }, p.levels) }

    @Test
    fun theSkeletonHasTheRendersPanesAndLegendWithoutValues() {
        val skeleton = studySkeleton(studies, GraphiteColors)
        val rendered = renderStudies(studies, bars(0, 200), GraphiteColors)
        assertEquals(structure(rendered), structure(skeleton))
        assertEquals(2, skeleton.panes.size) // RSI and MACD, the hidden Bollinger Bands left out
        assertTrue((skeleton.overlays + skeleton.panes.flatMap { it.lines }).all { it.values.isEmpty() })
    }

    @Test
    fun beforeAnyRenderTheChartDrawsTheSkeleton() {
        // the pane structure is there on the first frame, before the background render completes
        val skeleton = studySkeleton(studies, GraphiteColors)
        val shown = shownLayers(null, "AAPL", bars(0, 200), listOf(studies), skeleton)
        assertSame(skeleton, shown)
        assertEquals(2, shown.panes.size)
    }

    @Test
    fun anotherSymbolsLinesAreNeverDrawnOverTheNewCandles() {
        val skeleton = studySkeleton(studies, GraphiteColors)
        val old = Rendered("AAPL", bars(0, 200), listOf(studies), renderStudies(studies, bars(0, 200), GraphiteColors))
        // the same candle times, another symbol: its lines would be wrong here
        assertSame(skeleton, shownLayers(old, "MSFT", bars(0, 200), listOf(studies), skeleton))
        // other studies: the old layers lack the new panes
        assertSame(skeleton, shownLayers(old, "AAPL", bars(0, 200), listOf(studies.take(1)), skeleton))
    }

    @Test
    fun aLiveCandleKeepsTheLinesUntilTheNextRender() {
        val skeleton = studySkeleton(studies, GraphiteColors)
        val layers = renderStudies(studies, bars(0, 200), GraphiteColors)
        val old = Rendered("AAPL", bars(0, 200), listOf(studies), layers)
        assertSame(layers, shownLayers(old, "AAPL", bars(0, 201), listOf(studies), skeleton))
    }

    @Test
    fun newMarketDataWithTheSameStudiesKeepsTheLines() {
        // a crypto chart's funding or open interest arrives as a new map with every new candle: the lines stay until
        // the render with it lands, they don't blank
        val withFunding = listOf(Study(1, "funding"))
        val candles = bars(0, 200)
        val before = renderStudies(withFunding, candles, GraphiteColors, market = emptyMap(), marketErrors = null)
        val old = Rendered("BTC/USDT", candles, withFunding, before)
        val skeleton = studySkeleton(withFunding, GraphiteColors, market = mapOf("funding_rate" to DoubleArray(201)))
        assertSame(before, shownLayers(old, "BTC/USDT", bars(0, 201), withFunding, skeleton))
    }

    @Test
    fun aStudyThatCantBeComputedKeepsItsPane() {
        // the price pane mustn't change size when the render lands with an error
        val broken = listOf(Study(1, "rsi", params = mapOf("period" to -5.0)))
        val rendered = renderStudies(broken, bars(0, 50), GraphiteColors)
        assertEquals(structure(studySkeleton(broken, GraphiteColors)).second.map { it.first }, rendered.panes.map { it.title })
    }

    @Test
    fun layersOfTheSameSeriesStayWhileANewCandleIsComputed() {
        assertTrue(lineUp(bars(0, 100), bars(0, 101)))
        assertTrue(lineUp(bars(0, 100), bars(0, 100)))
    }

    @Test
    fun layersOfAnotherSeriesOrALongerOneAreDropped() {
        assertFalse(lineUp(bars(0, 100), bars(5, 100))) // another symbol or timeframe
        assertFalse(lineUp(bars(0, 100), bars(0, 99))) // would index past the candles
        assertFalse(lineUp(bars(0, 100), emptyList()))
    }
}
