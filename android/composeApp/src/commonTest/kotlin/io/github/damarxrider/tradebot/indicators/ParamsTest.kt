// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Parameter handling follows the desktop's resolve_params. */
class ParamsTest {
    @Test
    fun defaultsFillInWhatIsNotGiven() {
        assertEquals(mapOf("fast" to 12.0, "slow" to 30.0, "signal" to 9.0), Macd.resolve(mapOf("slow" to 30.0)).asMap())
    }

    @Test
    fun unknownParameterIsRejected() {
        assertFailsWith<IllegalArgumentException> { Rsi.resolve(mapOf("length" to 14.0)) }
    }

    @Test
    fun wholeNumbersAreTruncatedAndMustNotBeTooSmall() {
        assertEquals(14.0, Rsi.resolve(mapOf("period" to 14.9))["period"])
        assertFailsWith<IllegalArgumentException> { Rsi.resolve(mapOf("period" to 0.0)) }
        assertEquals(0.0, MaCross.resolve(mapOf("ema" to 0.0))["ema"]) // a 0..1 flag may be 0
        assertFailsWith<IllegalArgumentException> { MaCross.resolve(mapOf("ema" to -1.0)) }
    }

    @Test
    fun aShareTakesAPercentageAndMustStayBetween0And1() {
        assertEquals(0.5, VolumeProfile.resolve(mapOf("value_area" to 50.0))["value_area"])
        assertEquals(0.7, VolumeProfile.resolve(mapOf("value_area" to 0.7))["value_area"])
        assertFailsWith<IllegalArgumentException> { VolumeProfile.resolve(mapOf("value_area" to 150.0)) }
        assertFailsWith<IllegalArgumentException> { VolumeProfile.resolve(mapOf("value_area" to -0.1)) }
    }

    @Test
    fun nonFiniteValuesAreRejected() {
        assertFailsWith<IllegalArgumentException> { Bollinger.resolve(mapOf("width" to Double.NaN)) }
        assertFailsWith<IllegalArgumentException> { Bollinger.resolve(mapOf("width" to Double.POSITIVE_INFINITY)) }
    }

    @Test
    fun labelReadsLikeTheDesktopChartLegend() {
        assertEquals("rsi(14)", Rsi.label())
        assertEquals("bbands(20,2.0)", Bollinger.label())
        assertEquals("halving", Halving.label())
    }

    @Test
    fun alertsAreHiddenFromThePlot() {
        assertEquals(listOf("value"), Rsi.plotOutputs)
        assertEquals(listOf("up", "down"), Supertrend.plotOutputs)
    }

    @Test
    fun anEmptyCandleListGivesEmptyOutputs() {
        val empty = Ohlc(DoubleArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0))
        for (ind in Indicators.all) for ((name, values) in ind.compute(empty)) assertEquals(0, values.size, "${ind.id}.$name")
    }

    @Test
    fun legsOfDifferentLengthAreRejected() {
        assertFailsWith<IllegalArgumentException> { Ohlc(DoubleArray(3), DoubleArray(3), DoubleArray(3), DoubleArray(2)) }
    }
}
