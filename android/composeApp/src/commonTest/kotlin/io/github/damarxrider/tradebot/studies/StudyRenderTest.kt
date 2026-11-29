// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.indicators.Candles
import io.github.damarxrider.tradebot.indicators.ElliottWaves
import io.github.damarxrider.tradebot.theme.GraphiteColors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StudyRenderTest {
    private val nan = Double.NaN

    @Test
    fun patternLabelsAlternateSidesByDirectionAndThinOut() {
        val codes = doubleArrayOf(nan, 2.0, nan, 1.0, -3.0, nan, nan, nan, nan, nan, 4.0, 10.0)
        val n = codes.size
        val out = mapOf("pattern" to codes, "anchor" to DoubleArray(n) { 100.0 + it })
        val labels = placeLabels(Candles, "pattern", out, DoubleArray(n) { 100.0 }, GraphiteColors)
        // 1 at bar 3 is within 8 bars of the bullish label at 1: dropped; the bearish one has its own side. The
        // neutral 10 at bar 11 sits on a rising anchor, so above, 7 bars after the bearish label: dropped too
        assertEquals(listOf(1, 4, 10), labels.map { it.index })
        assertEquals(listOf(false, true, false), labels.map { it.above })
        assertEquals(listOf(GraphiteColors.up, GraphiteColors.down, GraphiteColors.up), labels.map { it.color })
        assertTrue(labels.all { it.chip })
    }

    @Test
    fun waveLabelsSitAboveHighsAndBelowLowsOfTheZigzag() {
        val zz = doubleArrayOf(1.0, 2.0, 3.0, 2.0, 1.0, 2.0)
        val wave = doubleArrayOf(0.0, nan, 1.0, nan, 2.0, nan)
        val labels = placeLabels(ElliottWaves, "wave", mapOf("wave" to wave, "zigzag" to zz), zz, GraphiteColors)
        assertEquals(listOf("0", "1", "2"), labels.map { it.text })
        assertEquals(listOf(false, true, false), labels.map { it.above })
        assertEquals(GraphiteColors.text, labels[0].color)
    }

    @Test
    fun zonesAreRunsOfOneLevelAndShortRunsGo() {
        val v = doubleArrayOf(10.0, 10.0, 10.0, 10.0, 12.0, 12.0, nan, 11.0, 11.0, 11.0, 11.0, 13.0)
        val bands = zoneBands(v, 0.02, GraphiteColors.up, "S", latestOnly = false)
        assertEquals(listOf(Triple(0, 3, 10.0), Triple(7, 10, 11.0), Triple(11, 11, 13.0)), bands.map { Triple(it.first, it.last, it.level) })
        assertEquals(0.13, bands.last().half, 1e-12)
        assertEquals(listOf(null, null, "S"), bands.map { it.tag })
        assertEquals(listOf(11), zoneBands(v, 0.02, GraphiteColors.muted, "POC", latestOnly = true).map { it.first })
    }

    @Test
    fun aMarketDataStudyWithoutDataSaysWhy() {
        val candles = List(30) { Candle(it * 3_600_000L, 1.0, 1.0, 1.0, 1.0, 1.0) }
        val study = Study(1, "funding")
        val loading = renderStudies(listOf(study), candles, GraphiteColors, marketErrors = null)
        assertTrue(loading.panes.single().title.endsWith("loading market data…"), loading.panes.single().title)
        val failed = renderStudies(listOf(study), candles, GraphiteColors, marketErrors = mapOf("funding_rate" to "AAPL is not a crypto pair"))
        assertTrue(failed.panes.single().title.endsWith("no data: AAPL is not a crypto pair"))
        assertEquals(setOf("funding_rate"), failed.marketData)
    }

    @Test
    fun regimeShadesAreRunsOfOneColour() {
        val up = GraphiteColors.up
        val down = GraphiteColors.down
        val runs = shadeRuns(doubleArrayOf(nan, 1.0, 1.0, 0.0, -1.0, -1.0, 1.0), mapOf(1 to up, -1 to down))
        assertEquals(listOf(ShadeRun(1, 2, up), ShadeRun(4, 5, down), ShadeRun(6, 6, up)), runs)
    }
}
