// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.brokers.BrokerKeys
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Reopening the Performance tab doesn't download the histories again while nothing changed (#324). */
class AnalysisReuseTest {
    private class MapStore : KeyValueStore, SecretStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun keys() = map.keys.toSet()
        override fun remove(key: String) { map.remove(key) }
    }

    private class Market : MarketData {
        var histories = 0
        override suspend fun candles(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> {
            histories++
            return (1..40).map { Candle(it * 86_400_000L, 10.0, 10.0, 10.0, 10.0 + it, 0.0) }
        }
        override suspend fun quotes(symbols: List<String>) = symbols.associateWith { Quote(it, 100.0, 0.0) }
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String) = emptyList<SymbolInfo>()
    }

    @Test
    fun aSecondAnalysisWithTheSameInputsAsksForNothingAndAChangedBenchmarkDoes() = runTest {
        val store = MapStore()
        val market = Market()
        var clock = 1_000_000L
        val journal = JournalState(Journal(store))
        journal.journal.record("ABC.DE", "buy", 2.0, 11.0, 5 * 86_400_000L, mode = "real")
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val portfolio = PortfolioState(market, store, BrokerKeys(store, store), http, journal.journal) { clock }
        portfolio.analyse()
        val first = market.histories
        assertTrue(first > 0)
        portfolio.analyse()
        assertEquals(first, market.histories, "nothing changed: the result stands")
        clock += PortfolioState.ANALYSIS_FRESH_MS + 1
        portfolio.analyse()
        assertTrue(market.histories > first, "after the freshness window it is analysed again")
        val before = market.histories
        portfolio.chooseBenchmark("QQQ")
        portfolio.analyse()
        assertTrue(market.histories > before, "another benchmark is another analysis")
    }
}
