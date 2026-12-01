// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.pairs

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.golden
import io.github.damarxrider.tradebot.indicators.obj
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PairsStateTest {
    private val day = 86_400_000L

    private fun candle(time: Long, close: Double) = Candle(time, close, close, close, close, 1.0)

    @Test
    fun legsAlignByUtcDayNotByTimestamp() {
        // crypto opens at midnight, a US stock at 14:30 UTC; Saturday exists only for crypto
        val crypto = (0L..6L).map { candle(it * day, 100.0 + it) }
        val stock = (0L..4L).map { candle(it * day + 52_200_000L, 50.0 + it) }
        val (times, closes) = alignCandles(mapOf("BTC" to crypto, "SPY" to stock))
        assertEquals((0L..4L).map { it * day }, times.toList())
        assertEquals(listOf(100.0, 101.0, 102.0, 103.0, 104.0), closes.getValue("BTC").toList())
        assertEquals(listOf(50.0, 51.0, 52.0, 53.0, 54.0), closes.getValue("SPY").toList())
    }

    /** The golden search universe as daily candles; GONE has no data. */
    private inner class FakeMarket : MarketData {
        val closes = golden["pairs"].obj()["search"].obj()["closes"].obj().mapValues { it.value.doubles() }

        /** What the analysis asked for: (symbol, timeframe, bars). */
        val asked = mutableListOf<Triple<String, Timeframe, Int>>()

        override suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> {
            asked += Triple(symbol, timeframe, bars)
            return candles(symbol, timeframe)
        }

        override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> {
            val c = closes[symbol] ?: throw MarketDataException("no data for $symbol")
            return c.indices.filter { !c[it].isNaN() }.map { candle(it * day, c[it]) }
        }

        override suspend fun quotes(symbols: List<String>) = emptyMap<String, Quote>()
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String) = emptyList<SymbolInfo>()
    }

    @Test
    fun searchFindsThePlantedPairsAndListsSymbolsWithoutData() = runTest {
        val state = PairsState(FakeMarket())
        state.universe = PairUniverse("Test", listOf("KO", "PEP", "V", "MA", "DRIFT", "WALK1", "WALK2", "GONE"))
        state.search()
        assertEquals(listOf("GONE"), state.missing)
        assertEquals(setOf("KO/PEP", "V/MA"), state.shown.map { "${it.a}/${it.b}" }.toSet())
        state.onlyWide = true
        assertEquals(listOf("KO/PEP"), state.shown.map { "${it.a}/${it.b}" }, "only KO/PEP's gap is beyond ±2 now")
    }

    @Test
    fun aSearchWithOneSymbolSaysWhy() = runTest {
        val state = PairsState(FakeMarket())
        state.universe = PairUniverse("Test", listOf("KO", "GONE"))
        state.search()
        assertNull(state.scan)
        assertTrue(state.searchError!!.contains("two symbols"))
    }

    @Test
    fun analysisFillsTheReportOrSaysWhatFailed() = runTest {
        val state = PairsState(FakeMarket())
        state.open("KO", "PEP")
        state.analyse()
        val r = assertNotNull(state.report)
        assertEquals(799, r.legs.times.size, "one day missing on PEP")
        assertTrue(assertNotNull(r.cointegration).passed)
        assertTrue(!r.zNow.isNaN())

        state.open("KO", "GONE")
        state.analyse()
        assertNull(state.report)
        assertEquals("no data for GONE", state.analysisError)
    }

    @Test
    fun intradayLegsAlignByTheirHourNotByTheirExactTime() {
        val hour = 3_600_000L
        // crypto opens on the hour, a US stock's hourly candles open at :30; the stock lacks the hour at 2
        val crypto = (0L..4L).map { candle(it * hour, 100.0 + it) }
        val stock = listOf(0L, 1L, 3L, 4L).map { candle(it * hour + 30 * 60_000L, 50.0 + it) }
        val (times, closes) = alignCandles(mapOf("BTC" to crypto, "SPY" to stock), Timeframe.H1)
        assertEquals(listOf(0L, 1L, 3L, 4L).map { it * hour }, times.toList())
        assertEquals(listOf(100.0, 101.0, 103.0, 104.0), closes.getValue("BTC").toList())
        assertEquals(listOf(50.0, 51.0, 53.0, 54.0), closes.getValue("SPY").toList())
    }

    @Test
    fun theAnalysisLoadsTheChosenTimeframeAndNumberOfCandles() = runTest {
        val market = FakeMarket()
        val state = PairsState(market)
        state.settings = state.settings.copy(timeframe = Timeframe.W1, bars = 400)
        state.open("KO", "PEP")
        state.analyse()
        assertEquals(setOf("KO", "PEP"), market.asked.map { it.first }.toSet())
        assertTrue(market.asked.all { it.second == Timeframe.W1 && it.third == 400 })
        assertEquals("candles", assertNotNull(state.report).settings.unit)
    }

    @Test
    fun defaultsMatchTheDesktopPage() {
        assertEquals(Timeframe.D1, PairSettings().timeframe)
        assertEquals(750, PairSettings().bars)
        assertEquals("days", PairSettings().unit)
    }

    @Test
    fun legsStartAsTheWatchlistsFirstTwoSymbolsElseKoPep() {
        val seeded = PairsState(FakeMarket(), listOf("AAPL", "MSFT", "NVDA"))
        assertEquals("AAPL" to "MSFT", seeded.legA to seeded.legB)
        val one = PairsState(FakeMarket(), listOf("AAPL"))
        assertEquals("AAPL" to "PEP", one.legA to one.legB)
        val none = PairsState(FakeMarket())
        assertEquals("KO" to "PEP", none.legA to none.legB)
    }

    @Test
    fun signedNumbersUseARealMinus() {
        assertEquals("−2.14", signed(-2.14, 2))
        assertEquals("+0.50", signed(0.5, 2))
        assertEquals("< 0.001", formatP(0.0004))
    }
}
