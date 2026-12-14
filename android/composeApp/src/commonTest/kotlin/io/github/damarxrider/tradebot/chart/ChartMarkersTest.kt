// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.CorporateEvent
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.EconEvent
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.data.mergeLatest
import io.github.damarxrider.tradebot.theme.GraphiteColors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChartMarkersTest {
    private val day = 86_400_000L
    private val start = Day(2026, 11, 2).epochDay * day
    private fun candle(i: Int, close: Double = 10.0) = Candle(start + i * day, close, close + 1, close - 1, close, 1.0)
    private val candles = (0 until 10).map { candle(it) }

    @Test
    fun eventsLandOnTheNearestCandleOrNowhere() {
        assertEquals(3, nearestCandle(candles, start + 3 * day + 3_600_000))
        assertEquals(4, nearestCandle(candles, start + 3 * day + 13 * 3_600_000))
        assertEquals(9, nearestCandle(candles, start + 10 * day)) // within a step after the last
        assertNull(nearestCandle(candles, start + 12 * day))
        assertNull(nearestCandle(candles, start - 2 * day))
    }

    @Test
    fun oneMarkPerCandleAndSideWithTheMostImportantLetter() {
        val corporate = listOf(
            CorporateEvent(Day(2026, 11, 4), "dividend", "Ex-dividend 0.27"),
            CorporateEvent(Day(2026, 11, 4), "earnings", "Earnings"),
            CorporateEvent(Day(2026, 12, 30), "split", "Split 2:1"), // outside the candles
        )
        val economic = listOf(
            EconEvent(start + 4 * day + 13 * 3_600_000, "CPI m/m", "USD", "high", "cpi"),
            EconEvent(start + 4 * day + 14 * 3_600_000, "Federal Funds Rate", "USD", "high", "rates"),
        )
        val marks = chartMarkers(candles, corporate, economic, GraphiteColors)
        val below = marks.single { !it.above }
        assertEquals(2, below.index)
        assertEquals("E", below.letter)
        assertEquals(listOf("Ex-dividend 0.27", "Earnings"), below.details)
        val above = marks.single { it.above }
        assertEquals("R", above.letter)
        assertEquals(GraphiteColors.down, above.color) // rate decisions stand out, as on desktop
        assertEquals(listOf("USD CPI m/m", "USD Federal Funds Rate"), above.details)
    }

    @Test
    fun liveCandlesReplaceTheFormingOneAndAppendNewOnes() {
        val shown = candles.take(5)
        val forming = candle(4, close = 11.0)
        assertEquals(shown.dropLast(1) + forming, mergeLatest(shown, listOf(forming), Timeframe.D1))
        val next = candle(5, close = 12.0)
        assertEquals(shown.dropLast(1) + forming + next, mergeLatest(shown, listOf(candle(3), forming, next), Timeframe.D1))
    }

    @Test
    fun aLateUpdateFromBeforeTheLastLoadChangesNothing() {
        val shown = candles.take(5)
        assertEquals(shown, mergeLatest(shown, listOf(candle(1, close = 99.0)), Timeframe.D1))
    }
}
