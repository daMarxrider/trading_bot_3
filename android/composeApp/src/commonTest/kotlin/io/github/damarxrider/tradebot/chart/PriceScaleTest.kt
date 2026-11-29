// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PriceScaleTest {
    private fun near(expected: Double, actual: Double, tolerance: Double = 1e-6) =
        assertTrue(abs(expected - actual) <= tolerance * maxOf(1.0, abs(expected)), "expected $expected, got $actual")

    @Test
    fun linearScaleSplitsThePixelsEvenly() {
        val s = PriceScale.of(100.0, 200.0, log = false, top = 0f, bottom = 100f, padding = 0.0)
        assertEquals(0f, s.y(200.0))
        assertEquals(50f, s.y(150.0))
        assertEquals(100f, s.y(100.0))
    }

    @Test
    fun logScaleGivesEqualPercentMovesEqualHeight() {
        val s = PriceScale.of(10.0, 1000.0, log = true, top = 0f, bottom = 100f, padding = 0.0)
        assertEquals(50f, s.y(100.0), 1e-4f) // 10 → 100 and 100 → 1000 are both ×10
        assertEquals(s.y(10.0) - s.y(20.0), s.y(400.0) - s.y(800.0), 1e-3f)
    }

    @Test
    fun priceIsTheInverseOfY() {
        for (log in listOf(false, true)) {
            val s = PriceScale.of(3.0, 70.0, log, top = 12f, bottom = 412f, padding = 0.06)
            for (p in listOf(3.0, 9.5, 42.0, 70.0)) near(p, s.price(s.y(p)))
        }
    }

    @Test
    fun logScaleFallsBackToLinearForPricesAtOrBelowZero() {
        val s = PriceScale.of(-5.0, 20.0, log = true, top = 0f, bottom = 100f, padding = 0.0)
        assertFalse(s.log)
        assertFalse(PriceScale.logPossible(0.0))
    }

    @Test
    fun logScaleHasNoPlaceForZeroOrBelow() {
        val s = PriceScale.of(1.0, 10.0, log = true, top = 0f, bottom = 100f, padding = 0.0)
        assertTrue(s.y(0.0).isNaN())
        assertTrue(s.y(-1.0).isNaN())
    }

    @Test
    fun logScalePadsByAPercentage() {
        val s = PriceScale.of(100.0, 400.0, log = true, top = 0f, bottom = 100f, padding = 0.1)
        val (low, high) = s.prices
        near(high / 400.0, 100.0 / low) // the same factor above the high as below the low
    }

    @Test
    fun logTicksAreOneTwoFivePerDecadeOverManyDecades() {
        val s = PriceScale.of(1.0, 1000.0, log = true, top = 0f, bottom = 1000f, padding = 0.0)
        assertEquals(listOf(1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1000.0), s.ticks(40f).map { (it * 1e6).toLong() / 1e6 })
    }

    @Test
    fun logTicksThinOutWhenTheyDontFit() {
        val s = PriceScale.of(1.0, 1e8, log = true, top = 0f, bottom = 200f, padding = 0.0)
        val ticks = s.ticks(40f)
        assertTrue(ticks.size in 2..5, "$ticks")
    }

    @Test
    fun logTicksOverANarrowRangeAreRoundLinearSteps() {
        val s = PriceScale.of(60_000.0, 62_000.0, log = true, top = 0f, bottom = 400f, padding = 0.0)
        val ticks = s.ticks(40f)
        assertTrue(ticks.size >= 2, "$ticks")
        assertTrue(ticks.all { it % 500.0 == 0.0 }, "$ticks")
    }

    @Test
    fun panAndZoomMoveTheRange() {
        val s = PriceScale.of(100.0, 200.0, log = false, top = 0f, bottom = 100f, padding = 0.0)
        near(110.0, s.panned(10f).prices.first)
        val (low, high) = s.zoomed(2f).prices
        near(125.0, low)
        near(175.0, high)
    }
}
