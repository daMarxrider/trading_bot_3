// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.company

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame

/** The chart and the Company page show the same symbol (#449), offline. */
class CompanyStateTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
    }

    private object NoMarket : MarketData {
        override suspend fun candles(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun quotes(symbols: List<String>) = emptyMap<String, Quote>()
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String) = emptyList<SymbolInfo>()
    }

    private val store = MapStore()
    private val markets = MarketsState(NoMarket, store).also { it.chart(SymbolInfo("EX.DE")) }
    private val http = HttpClient(MockEngine { respond("", HttpStatusCode.InternalServerError) })
    private val state = CompanyState(CompanyClient(http, FundamentalsClient(http, MapStore(), { 0L }), { 0L }) { null })

    /** The page is opened, or the chart's symbol changes while it is. */
    private fun look() = state.follow(markets.symbol.symbol)

    @Test
    fun theChartsSymbolShowsOnThePage() {
        look()
        assertEquals("EX.DE", state.symbol)
        markets.chart(SymbolInfo("FUND.DE"))
        look()
        assertEquals("FUND.DE", state.symbol)
    }

    @Test
    fun aPickIsTheChartsSymbolTooAndSurvivesARestart() {
        look()
        state.open(SymbolInfo("FUND.DE", "Example Fund"), markets)
        assertEquals("FUND.DE" to SymbolInfo("FUND.DE", "Example Fund"), state.symbol to markets.symbol)
        look()
        assertEquals("FUND.DE", state.symbol)
        assertEquals("FUND.DE", MarketsState(NoMarket, store).symbol.symbol)
    }

    @Test
    fun aChartWithoutAPageKeepsItsSymbolAndSoDoesThePage() {
        look()
        for (charted in listOf("KO:PEP", "EURUSD=X", "^GSPC")) {
            markets.chart(SymbolInfo(charted))
            look()
            assertEquals("EX.DE" to charted, state.symbol to markets.symbol.symbol)
        }
    }

    @Test
    fun aPickWithoutAPageLeavesTheChart() {
        look()
        state.open(SymbolInfo("^GSPC"), markets)
        assertEquals("^GSPC" to "EX.DE", state.symbol to markets.symbol.symbol)
        look()
        assertEquals("EX.DE", state.symbol)
    }

    @Test
    fun lookingAgainKeepsWhatIsLoaded() = runTest {
        look()
        state.load()
        val loaded = assertNotNull(state.company)
        look()
        state.open(SymbolInfo("EX.DE"), markets) // from the chart's Info sheet
        assertSame(loaded, state.company)
    }

    @Test
    fun openingTheChartedSymbolKeepsTheTimeTheChartIsAt() {
        markets.chartRelease(1_000L, 2_000L)
        state.open(SymbolInfo("EX.DE"), markets)
        assertEquals(1_000L, markets.focusTime)
    }
}
