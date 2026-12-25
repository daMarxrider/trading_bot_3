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
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A loaded portfolio's values with stablecoins and a symbol at two brokers (#418). */
class PortfolioLoadTest {
    private class MapStore : KeyValueStore, SecretStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun keys() = map.keys.toSet()
        override fun remove(key: String) { map.remove(key) }
    }

    /** Every quote is 100 EUR; a euro is [dollars] dollars, or has no rate. */
    private class Market(val dollars: Double?) : MarketData {
        override suspend fun candles(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> = (1..40).mapNotNull { day ->
            val close = if (symbol == "EURUSD=X") dollars ?: return@mapNotNull null else 100.0 + 5 * sin(day * symbol.length.toDouble())
            Candle(day * 86_400_000L, close, close, close, close, 0.0)
        }
        override suspend fun quotes(symbols: List<String>) = symbols.associateWith { Quote(it, 100.0, 0.0, currency = "EUR") }
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String) = emptyList<SymbolInfo>()
    }

    private suspend fun loaded(dollars: Double?, scalable: String, republic: String = ""): PortfolioState {
        val store = MapStore()
        store.put("holdings.${ManualBroker.Scalable.id}", "symbol,quantity,avg_cost\n$scalable")
        if (republic.isNotEmpty()) store.put("holdings.${ManualBroker.TradeRepublic.id}", "symbol,quantity,avg_cost\n$republic")
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        return PortfolioState(Market(dollars), store, BrokerKeys(store, store), http, Journal(store)) { 41 * 86_400_000L }.also { it.load() }
    }

    @Test
    fun aStablecoinIsWorthADollarInThePortfolioCurrency() = runTest {
        val p = loaded(1.25, "USDT,10000,\nABC.DE,1,")
        assertEquals(8100.0, p.summary!!.totalValue, 1e-9) // 10,000 / 1.25 + 100
    }

    @Test
    fun aHoldingWithAPriceIsNotReportedMissing() = runTest {
        assertTrue(loaded(1.25, "USDT,10000,\nABC.DE,1,").missing.isEmpty())
    }

    @Test
    fun aStablecoinInADollarPortfolioIsWorthOne() = runTest {
        val (s, _) = buildPortfolio(listOf(Position("USDC", 50.0, null, AssetClass.Crypto)), price = { error("asked for the price of $it") })
        assertEquals(50.0, s.totalValue)
    }

    @Test
    fun anotherCoinIsNotWorthADollar() = runTest {
        val (s, _) = buildPortfolio(listOf(Position("SOL", 2.0, null, AssetClass.Crypto)), price = { 150.0 to null }, dollar = { 0.8 })
        assertEquals(300.0, s.totalValue)
    }

    @Test
    fun aStablecoinWithoutADollarRateIsNamedNotCounted() = runTest {
        val p = loaded(null, "USDT,10000,\nABC.DE,1,")
        assertEquals(100.0, p.summary!!.totalValue, 1e-9)
        assertEquals(mapOf("USDT" to "no EUR rate for USD"), p.missing)
    }

    @Test
    fun theRiskWeightsCountASymbolAtBothBrokers() = runTest {
        val p = loaded(1.25, "ABC.DE,1,\nLONGER.DE,1,", "ABC.DE,3,")
        p.analyse()
        assertEquals(mapOf("ABC.DE" to 0.8, "LONGER.DE" to 0.2), p.risk!!.associate { it.symbol to it.weight })
    }
}
