// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scanner

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.symbols.Watchlist
import io.github.damarxrider.tradebot.symbols.Watchlists
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScannerTest {
    private val hour = Timeframe.H1.millis

    /** Hourly candles at the given closes; open = high = low = close. */
    private fun candles(vararg closes: Double) = closes.mapIndexed { i, c -> Candle(i * hour, c, c, c, c, 100.0) }

    /** Flat at 10, then a jump to 20 on the second-to-last candle and 21 on the live one. */
    private val crossUp = candles(*DoubleArray(30) { 10.0 }, 20.0, 21.0)
    private val smaSetup = ScanSetup(columns = listOf(ScanColumn(1, "sma", mapOf("period" to 5.0))), timeframe = Timeframe.H1)

    /** "Now" while the last candle is still live: the one before it has just closed. */
    private fun liveNow(c: List<Candle>) = c.last().time + hour / 2

    @Test
    fun aCrossOnTheLastClosedCandleFiresOnceAsUp() {
        val scan = scanSymbol("X", crossUp, smaSetup, liveNow(crossUp))
        val s = scan.signals.single()
        assertEquals(SignalKind.Up, s.kind)
        assertEquals(crossUp[crossUp.size - 2].time, s.barTime)
        assertTrue("crosses above" in s.text, s.text)
    }

    @Test
    fun theLiveCandleNeverFires() {
        // the cross is on the live candle only; the closed one before is still flat
        val c = candles(*DoubleArray(30) { 10.0 }, 20.0)
        assertEquals(emptyList(), scanSymbol("X", c, smaSetup, liveNow(c)).signals)
    }

    @Test
    fun theRowShowsTheLiveCandle() {
        val row = scanSymbol("X", crossUp, smaSetup, liveNow(crossUp)).row
        assertEquals((10.0 * 3 + 20 + 21) / 5, row.values.getValue(1), 1e-9)
    }

    @Test
    fun aFilterThatStartsHoldingFiresAndGatesTheOthers() {
        val filter = ScanFilter(9, 1, "value", FilterOp.Above, 11.0)
        val setup = smaSetup.copy(filters = listOf(filter))
        val signals = scanSymbol("X", crossUp, setup, liveNow(crossUp)).signals
        assertEquals(setOf("c1:cross_up", "f9"), signals.map { it.source }.toSet())
        assertEquals("Above", signals.first { it.source == "f9" }.label)

        val blocking = smaSetup.copy(filters = listOf(ScanFilter(9, 1, "value", FilterOp.Below, 5.0)))
        val scan = scanSymbol("X", crossUp, blocking, liveNow(crossUp))
        assertEquals(emptyList(), scan.signals)
        assertEquals(false, scan.row.matches)
    }

    @Test
    fun missingValuesNeverMatchAFilter() {
        assertEquals(false, ScanFilter(1, 1, "value", FilterOp.Outside, 30.0, 70.0).matches(Double.NaN))
        assertTrue(ScanFilter(1, 1, "value", FilterOp.Outside, 30.0, 70.0).matches(75.0))
        assertTrue(ScanFilter(1, 1, "value", FilterOp.Between, 30.0, 70.0).matches(30.0))
    }

    @Test
    fun alertNamesMapToDirections() {
        assertEquals(SignalKind.Up, alertKind("cross_up"))
        assertEquals(SignalKind.Down, alertKind("below_lower"))
        assertEquals(SignalKind.Neutral, alertKind("spike"))
    }

    private fun signal(symbol: String, time: Long) = Signal(symbol, "t", SignalKind.Up, "Up", time, "c1:cross_up")

    @Test
    fun theFeedPostsEachSignalOnceNewestFirstEvenAfterItScrolledOff() {
        var feed = SignalFeed(capacity = 2).add(listOf(signal("A", 1), signal("B", 3)))
        feed = feed.add(listOf(signal("A", 1), signal("C", 2)))
        assertEquals(listOf("B", "C"), feed.signals.map { it.symbol })
        feed = feed.add(listOf(signal("A", 1)))
        assertEquals(listOf("B", "C"), feed.signals.map { it.symbol }, "A dropped off and must not return")
        assertEquals(emptyList(), feed.clear().add(listOf(signal("B", 3))).signals, "cleared signals stay seen")
    }

    @Test
    fun setupSurvivesJsonAndDropsWhatNoLongerExists() {
        val setup = ScanSetup(
            sources = listOf("Main", "Swing"),
            columns = listOf(ScanColumn(1, "rsi", mapOf("period" to 7.0)), ScanColumn(2, "macd", output = "hist")),
            filters = listOf(ScanFilter(3, 1, "value", FilterOp.Outside, 30.0, 70.0, enabled = false)),
            timeframe = Timeframe.D1,
            intervalMinutes = 15,
        )
        assertEquals(setup, ScanSetup.fromJson(setup.toJson()))
        val renamed = setup.toJson().replace("\"rsi\"", "\"gone\"")
        val read = assertNotNull(ScanSetup.fromJson(renamed))
        assertEquals(listOf(2L), read.columns.map { it.key })
        assertEquals(emptyList(), read.filters, "the filter on the dropped column goes too")
        assertNull(ScanSetup.fromJson("not json"))
    }

    @Test
    fun removingAColumnRemovesItsFiltersAndNewKeysAreFresh() {
        val setup = smaSetup.putFilter(ScanFilter(-1, 1, "value", FilterOp.Above, 1.0)).addColumn("rsi")
        assertEquals(listOf(1L, 3L), setup.columns.map { it.key })
        assertEquals(listOf(2L), setup.filters.map { it.key })
        assertEquals(emptyList(), setup.removeColumn(1).filters)
    }

    @Test
    fun symbolsComeFromSwitchedOnListsOnce() {
        val lists = Watchlists(
            listOf(
                Watchlist("Main", listOf(SymbolInfo("A"), SymbolInfo("B"))),
                Watchlist("Swing", listOf(SymbolInfo("B"), SymbolInfo("C"))),
                Watchlist("Off", listOf(SymbolInfo("D"))),
            ),
        )
        val setup = ScanSetup(sources = listOf("Main", "Swing", "Deleted"))
        assertEquals(listOf("A", "B", "C"), setup.symbols(lists))
        assertNull(setup.problem(lists))
        assertNotNull(ScanSetup(sources = emptyList()).problem(lists))
    }

    @Test
    fun sortingKeepsMissingValuesLast() {
        val rows = listOf(ScanRow("b", mapOf(1L to 2.0)), ScanRow("a", error = "No data"), ScanRow("c", mapOf(1L to 5.0)))
        val byValue = null.tap(SortKey.Column(1))
        assertEquals(listOf("c", "b", "a"), sortRows(rows, byValue) { Double.NaN }.map { it.symbol })
        assertEquals(listOf("b", "c", "a"), sortRows(rows, byValue.tap(SortKey.Column(1))) { Double.NaN }.map { it.symbol })
        assertEquals(listOf("a", "b", "c"), sortRows(rows, null.tap(SortKey.Symbol)) { 0.0 }.map { it.symbol })
    }

    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
    }

    private inner class FakeMarket : MarketData {
        override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> =
            if (symbol == "GONE") throw MarketDataException("no data") else crossUp
        override suspend fun quotes(symbols: List<String>) = emptyMap<String, Quote>()
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String) = emptyList<SymbolInfo>()
    }

    @Test
    fun aPassFillsRowsSkipsFailuresAndDoesNotRepostSignals() = runTest {
        val store = MapStore()
        val state = ScannerState(FakeMarket(), store)
        state.changeSetup(smaSetup)
        val now = { liveNow(crossUp) }
        state.scanOnce(listOf("A", "GONE", "B"), now)
        assertEquals(listOf("A", "GONE", "B"), state.rows.map { it.symbol })
        assertNotNull(state.rows[1].error)
        assertEquals(1, state.skipped)
        assertEquals(2, state.feed.signals.size)
        state.scanOnce(listOf("A", "GONE", "B"), now)
        assertEquals(2, state.feed.signals.size, "the same candle polled again")
        assertEquals(smaSetup, ScannerState(FakeMarket(), store).setup, "the setup is saved")
    }

    @Test
    fun cellsKeepAboutThreeSignificantDigits() {
        assertEquals("-130", formatCell(-130.4))
        assertEquals("59.4", formatCell(59.36))
        assertEquals("-5.11", formatCell(-5.111))
        assertEquals("-0.000312", formatCell(-0.000312))
        assertEquals("12.3k", formatCell(12_345.0))
        assertEquals("—", formatCell(Double.NaN))
    }
}
