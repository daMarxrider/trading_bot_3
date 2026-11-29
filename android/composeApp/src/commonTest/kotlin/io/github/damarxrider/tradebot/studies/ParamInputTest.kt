// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import io.github.damarxrider.tradebot.indicators.Bollinger
import io.github.damarxrider.tradebot.indicators.Macd
import io.github.damarxrider.tradebot.indicators.Rsi
import io.github.damarxrider.tradebot.indicators.VolumeProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class ParamInputTest {
    private val period = Rsi.params.single() // whole number, 2 to 100
    private val width = Bollinger.params.first { it.name == "width" } // 0.5 to 4
    private val valueArea = VolumeProfile.params.first { it.share }

    private fun invalid(spec: io.github.damarxrider.tradebot.indicators.ParamSpec, text: String) =
        assertIs<ParamCheck.Invalid>(checkParam(spec, text), "'$text'").message

    @Test
    fun acceptsNumbersInsideTheRegistryRange() {
        assertEquals(ParamCheck.Valid(14.0), checkParam(period, " 14 "))
        assertEquals(ParamCheck.Valid(2.5), checkParam(width, "2,5"))
        assertEquals(ParamCheck.Valid(2.0), checkParam(period, "2"))
        assertEquals(ParamCheck.Valid(100.0), checkParam(period, "100"))
    }

    @Test
    fun refusesEmptyTextAndNonNumbers() {
        assertEquals("Enter a number", invalid(period, "  "))
        assertEquals("Not a number", invalid(period, "abc"))
        assertEquals("Not a number", invalid(width, "NaN"))
        assertEquals("Not a number", invalid(width, "Infinity"))
    }

    @Test
    fun wholeNumberParamsRefuseFractions() {
        assertEquals("Must be a whole number", invalid(period, "14.5"))
    }

    @Test
    fun valuesOutsideTheRangeNameTheRange() {
        assertEquals("Must be 2 to 100", invalid(period, "1"))
        assertEquals("Must be 2 to 100", invalid(period, "101"))
        assertEquals("Must be 2 to 100", invalid(period, "-3"))
        assertEquals("Must be 0.5 to 4", invalid(width, "4.01"))
    }

    @Test
    fun sharesTakeAFractionOrAPercentage() {
        val low = valueArea.low
        assertEquals(ParamCheck.Valid(0.7), checkParam(valueArea, "0.7"))
        assertEquals(ParamCheck.Valid(0.7), checkParam(valueArea, "70"))
        assertIs<ParamCheck.Invalid>(checkParam(valueArea, "150"))
        assertIs<ParamCheck.Invalid>(checkParam(valueArea, (low / 2).toString()))
    }

    @Test
    fun formGivesParamsOnlyWhenEveryFieldIsValid() {
        val ok = checkForm(Macd, mapOf("fast" to "8", "slow" to "21", "signal" to "5"))
        assertEquals(mapOf("fast" to 8.0, "slow" to 21.0, "signal" to 5.0), ok.params)
        val bad = checkForm(Macd, mapOf("fast" to "8", "slow" to "x"))
        assertNull(bad.params)
        assertEquals(setOf("slow", "signal"), bad.errors.keys)
    }

    @Test
    fun fieldsStartWithTheValueAsTheRangeReadsIt() {
        assertEquals("14", paramText(period, 14.0))
        assertEquals("2", paramText(width, 2.0))
        assertEquals("2.5", paramText(width, 2.5))
        assertEquals("Vol period", paramLabel(io.github.damarxrider.tradebot.indicators.Regime.params.last()))
    }
}
