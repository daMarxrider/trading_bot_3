// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.screener

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenerTest {
    private fun row(symbol: String, vararg values: Pair<ScreenColumn, Double>) = ScreenRow(symbol, values.toMap())

    @Test
    fun parsesDesktopFilterText() {
        assertEquals(Condition(ScreenColumn.Rsi14, Op.Lt, Operand.Number(30.0)), parseCondition("rsi < 30"))
        assertEquals(Condition(ScreenColumn.Close, Op.Ge, Operand.Column(ScreenColumn.Sma50)), parseCondition(" close>=sma50 "))
        assertEquals(2, parseFilters("close > sma50; ; sma50 > sma200").size)
    }

    @Test
    fun refusesWhatItCannotRead() {
        assertFailsWith<IllegalArgumentException> { parseCondition("market_cap > 1e11") } // no market cap on the phone
        assertFailsWith<IllegalArgumentException> { parseCondition("rsi < cheap") }
        assertFailsWith<IllegalArgumentException> { parseCondition("rsi << 30") }
        assertFailsWith<IllegalArgumentException> { parseCondition("rsi < NaN") }
    }

    @Test
    fun conditionTextRoundTripsAndLabelsShowPercent() {
        val c = parseCondition("change_1m > 0.1")
        assertEquals("change_1m > 0.1", c.toText())
        assertEquals(c, parseCondition(c.toText()))
        assertEquals("Chg 1M > 10%", c.label())
        assertEquals("Rel vol ≥ 1.5×", parseCondition("volume_ratio >= 1.5").label())
    }

    @Test
    fun missingValuesFailEveryComparisonButNotEqual() {
        val r = row("X", ScreenColumn.Rsi14 to Double.NaN)
        assertFalse(parseCondition("rsi < 30").matches(r))
        assertFalse(parseCondition("rsi >= 30").matches(r))
        assertTrue(parseCondition("rsi != 30").matches(r))
    }

    @Test
    fun anyLogicNeedsOneConditionAllNeedsEvery() {
        val conditions = parseFilters("rsi > 60; volume_ratio > 1.5")
        val r = row("X", ScreenColumn.Rsi14 to 70.0, ScreenColumn.VolumeRatio to 1.0)
        assertTrue(matches(r, conditions, Logic.Any))
        assertFalse(matches(r, conditions, Logic.All))
        assertTrue(matches(r, emptyList(), Logic.Any))
    }

    @Test
    fun sortingPutsMissingValuesLastBothWays() {
        val rows = listOf(row("A", ScreenColumn.Rsi14 to 40.0), row("N"), row("B", ScreenColumn.Rsi14 to 60.0))
        assertEquals(listOf("B", "A", "N"), sortRows(rows, ScreenColumn.Rsi14, descending = true).map { it.symbol })
        assertEquals(listOf("A", "B", "N"), sortRows(rows, ScreenColumn.Rsi14, descending = false).map { it.symbol })
    }

    @Test
    fun compactCountsAndNumbers() {
        assertEquals("1.2M", compactCount(1_234_567.0))
        assertEquals("15.3K", compactCount(15_300.0))
        assertEquals("950", compactCount(950.0))
        assertEquals("10", numberText(0.1 * 100))
        assertEquals("0.1", numberText(0.1))
    }

    /** Rising closes for every symbol except those in [failing], which throw like an unknown ticker does. */
    private class FakeMarket(private val failing: Set<String> = emptySet()) : MarketData {
        val gate = CompletableDeferred<Unit>()
        var open = true
        var maxInFlight = 0
        private var inFlight = 0

        override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> {
            assertEquals(Timeframe.D1, timeframe)
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            try {
                if (!open) gate.await()
                if (symbol in failing) throw MarketDataException("Yahoo: no data for $symbol")
                val step = if (symbol.startsWith("UP")) 1.0 else -1.0
                return List(260) { i ->
                    val c = 500 + step * i
                    Candle(i * 86_400L, c, c + 1, c - 1, c, 1000.0)
                }
            } finally {
                inFlight--
            }
        }

        override suspend fun quotes(symbols: List<String>) = emptyMap<String, Quote>()
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String) = emptyList<SymbolInfo>()
    }

    private fun spec(symbols: List<String>, filters: String) =
        ScreenSpec(Universe("test", "Test", symbols), parseFilters(filters))

    @Test
    fun runScreensEverySymbolAndCountsTheFailures() = runTest {
        val state = ScreenerState(FakeMarket(failing = setOf("GONE")), clock = { 42L })
        state.run(spec(listOf("UP1", "DOWN1", "GONE", "UP2", "UP1"), "close > sma50"))
        assertEquals(listOf("UP1", "DOWN1", "UP2"), state.rows.map { it.symbol }, "universe order, duplicates once")
        assertEquals(listOf("UP1", "UP2"), state.results.map { it.symbol }.sorted())
        assertEquals(ScreenProgress(4, 4, failed = 1), state.progress)
        assertEquals(42L, state.updatedAt)
        assertFalse(state.running)
    }

    @Test
    fun atMostSixRequestsAtOnce() = runTest {
        val market = FakeMarket()
        val state = ScreenerState(market)
        state.run(spec(List(20) { "UP$it" }, ""))
        assertEquals(20, state.rows.size)
        assertTrue(market.maxInFlight <= SCREEN_CONCURRENCY, "max in flight ${market.maxInFlight}")
    }

    @Test
    fun leavingThePageStopsTheRunAndSaysSo() = runTest {
        val market = FakeMarket().apply { open = false }
        val state = ScreenerState(market)
        val job = launch { state.run(spec(listOf("UP1", "UP2"), "")) }
        runCurrent()
        assertTrue(state.running)
        job.cancel()
        runCurrent()
        assertFalse(state.running)
        assertTrue(state.cancelled)
        assertNull(state.updatedAt)
    }

    @Test
    fun removingAChipRefiltersWithoutFetchingAndUpdatesTheDraft() = runTest {
        val state = ScreenerState(FakeMarket())
        state.run(spec(listOf("UP1", "DOWN1"), "close > sma50; change_1d > 1"))
        assertEquals(emptyList(), state.results)
        state.removeCondition(parseCondition("change_1d > 1"))
        assertEquals(listOf("UP1"), state.results.map { it.symbol })
        assertEquals(listOf(parseCondition("close > sma50")), state.draft.conditions)
        assertNull(state.draft.preset, "an edited preset is Custom")
    }

    @Test
    fun theSameSortColumnFlipsTheDirection() = runTest {
        val state = ScreenerState(FakeMarket())
        state.run(spec(listOf("UP1", "DOWN1"), "rsi >= 0"))
        assertEquals(ScreenColumn.Rsi14, state.sortedBy, "the first condition's column by default")
        state.sortBy(ScreenColumn.Rsi14)
        assertFalse(state.descending)
        state.sortBy(ScreenColumn.Close)
        assertEquals(ScreenColumn.Close, state.sortedBy)
        assertTrue(state.descending)
    }

    @Test
    fun requestedRunsUseTheDraftOnce() = runTest {
        val state = ScreenerState(FakeMarket())
        state.draft = spec(listOf("UP1"), "")
        state.builderOpen = true
        state.requestRun()
        assertFalse(state.builderOpen)
        state.runPending()
        state.runPending()
        assertEquals(1, state.rows.size)
        assertEquals(state.draft, state.applied)
    }
}
