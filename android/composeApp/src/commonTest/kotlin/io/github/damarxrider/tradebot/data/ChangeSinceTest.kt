// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChangeSinceTest {
    private val h = Timeframe.H1.millis
    private val candles = listOf(
        Candle(0, 100.0, 101.0, 99.0, 100.0, 1.0),
        Candle(h, 100.0, 111.0, 99.0, 110.0, 1.0),
        Candle(2 * h, 110.0, 121.0, 109.0, 120.0, 1.0),
    )

    @Test
    fun changeRunsFromTheOpenOfThePublishCandleToTheLastClose() {
        assertEquals(20.0, percentChangeSince(candles, h + 10, Timeframe.H1)!!, 1e-9)
        assertEquals(20.0, percentChangeSince(candles, 0, Timeframe.H1)!!, 1e-9)
        assertEquals(120.0 / 110 * 100 - 100, percentChangeSince(candles, 2 * h + 5, Timeframe.H1)!!, 1e-9)
    }

    @Test
    fun unknownWhenTheCandlesDontCoverThePublishTime() {
        assertNull(percentChangeSince(candles, -1, Timeframe.H1))
        assertNull(percentChangeSince(candles, 3 * h + 1, Timeframe.H1))
        assertNull(percentChangeSince(emptyList(), 0, Timeframe.H1))
    }

    @Test
    fun olderHeadlinesUseCoarserCandles() {
        assertEquals(Timeframe.M1, timeframeForAge(2 * h))
        assertEquals(Timeframe.M15, timeframeForAge(3 * Timeframe.D1.millis))
        assertEquals(Timeframe.H1, timeframeForAge(20 * Timeframe.D1.millis))
        assertEquals(Timeframe.D1, timeframeForAge(90 * Timeframe.D1.millis))
    }
}
