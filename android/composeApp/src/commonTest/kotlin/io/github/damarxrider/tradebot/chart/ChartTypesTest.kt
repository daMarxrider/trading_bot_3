// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.indicators.assertSeries
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Checks the chart types against `resources/chart/charttypes.json`, written by `android/tools/charttype_goldens.py`. */
class ChartTypesTest {
    private val golden = parseJson(readTestResource("chart/charttypes.json")).obj()

    private fun candles(key: String): List<Candle> = golden.getValue(key).list().map { row ->
        val r = row.list()
        Candle((r[0] as Double).toLong(), r[1] as Double, r[2] as Double, r[3] as Double, r[4] as Double, (r[5] as Double?) ?: 0.0)
    }

    private val a = candles("a")

    private fun assertCandles(expected: List<Candle>, actual: List<Candle>, what: String) {
        assertEquals(expected.map { it.time }, actual.map { it.time }, "$what: times")
        assertSeries(expected.map { it.open }.toDoubleArray(), actual.map { it.open }.toDoubleArray(), "$what open")
        assertSeries(expected.map { it.high }.toDoubleArray(), actual.map { it.high }.toDoubleArray(), "$what high")
        assertSeries(expected.map { it.low }.toDoubleArray(), actual.map { it.low }.toDoubleArray(), "$what low")
        assertSeries(expected.map { it.close }.toDoubleArray(), actual.map { it.close }.toDoubleArray(), "$what close")
    }

    @Test
    fun heikinAshiMatchesTheDesktop() = assertCandles(candles("heikin_ashi"), heikinAshi(a), "heikin-ashi")

    @Test
    fun atrBrickMatchesTheDesktop() = assertSeries(doubleArrayOf(golden["atr_brick"] as Double), doubleArrayOf(atrBrick(a)), "brick")

    @Test
    fun renkoWithTheAtrBrickMatchesTheDesktop() = assertCandles(candles("renko"), renko(a), "renko")

    @Test
    fun renkoWithAFixedBrickMatchesTheDesktop() =
        assertCandles(candles("renko_fixed"), renko(a, golden["renko_brick"] as Double), "renko fixed")

    @Test
    fun renkoBricksHaveStrictlyIncreasingTimes() {
        val times = renko(a).map { it.time }
        assertTrue(times.zipWithNext().all { (x, y) -> y > x })
    }

    @Test
    fun renkoRejectsABrickOfZero() {
        assertFailsWith<IllegalArgumentException> { renko(a, 0.0) }
    }

    @Test
    fun percentChangeMatchesTheDesktopOnTheChartedCandles() {
        val expected = golden.getValue("percent").obj()
        val actual = percentChange("A", a, mapOf("B" to candles("b"), "C" to candles("c")))
        for (name in listOf("A", "B", "C")) assertSeries(expected.getValue(name).doubles(), actual.getValue(name), "percent $name")
    }

    @Test
    fun percentChangeWithNoSharedTimeIsEmpty() {
        val later = a.map { it.copy(time = it.time + 1) }
        assertTrue(percentChange("A", a, mapOf("B" to later)).isEmpty())
    }

    @Test
    fun ratioCandlesMatchTheDesktop() = assertCandles(candles("ratio"), ratioCandles(a, candles("b")), "ratio")
}
