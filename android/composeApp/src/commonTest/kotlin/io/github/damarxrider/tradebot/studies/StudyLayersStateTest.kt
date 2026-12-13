// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import io.github.damarxrider.tradebot.data.Candle
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StudyLayersStateTest {
    private fun bars(from: Int, n: Int) = (from until from + n).map { Candle(it * 60_000L, 1.0, 1.0, 1.0, 1.0, 0.0) }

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
