// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.brokers.BrokerClient
import io.github.damarxrider.tradebot.brokers.BrokerException
import io.github.damarxrider.tradebot.brokers.BrokerKeys
import io.github.damarxrider.tradebot.brokers.BrokerKind
import io.github.damarxrider.tradebot.brokers.Credentials
import io.github.damarxrider.tradebot.brokers.MarketRules
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.wallets.MapStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The order ticket never works with another pair's rules or price (#417). The exchange is a mock. */
class OrderStateTest {
    private val prices = mutableMapOf<String, suspend () -> Double>("BTC/USDT" to { 100_000.0 }, "ETH/USDT" to { 3000.0 })
    private val frozen = mutableSetOf<String>()
    private val orders = mutableListOf<String>()

    private val market = object : MarketData {
        override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> = emptyList()
        override suspend fun quotes(symbols: List<String>): Map<String, Quote> = symbols.associateWith { Quote(it, prices.getValue(it)(), 0.0, old = it in frozen) }
        override suspend fun orderBook(symbol: String, levels: Int): OrderBook = throw MarketDataException("none")
        override suspend fun search(query: String): List<SymbolInfo> = emptyList()
    }

    private val http = HttpClient(MockEngine { req ->
        val body = when {
            "symbols" in req.url.encodedPath -> """{"result":true,"data":{"symbols":[{"basePrecision":6,"quotePrecision":2,"minAmount":"5","minTradeSize":"0.0001"}]}}"""
            req.method == HttpMethod.Post -> { orders += (req.body as TextContent).text; """{"result":true,"data":{"orderId":7}}""" }
            else -> """{"result":true,"data":{"filledSize":"1","filledAmount":"3000","fee":"0","feeCoin":"USDT","status":"CLOSED"}}"""
        }
        respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
    })

    private val pionex = Credentials(BrokerKind.Pionex, BrokerKind.Pionex.fields.associate { it.key to "k" }, false, 0)

    private fun failingQuote(symbol: String) {
        prices[symbol] = { throw MarketDataException("no quote") }
    }

    /** A Pionex ticket to buy 1 BTC at market. */
    private fun ticket(): OrderState {
        val store = MapStore()
        val keys = BrokerKeys(store, store)
        keys.save(BrokerKind.Pionex, pionex.values, false, 0)
        return OrderState(keys, http, market, Journal(store)) { 1_700_000_000_000 }.apply {
            start("BTC/USDT")
            amountText = "1"
        }
    }

    @Test
    fun preparingAPairLoadsItsRulesAndPrice() = runTest {
        val t = ticket()
        t.prepare()
        assertEquals("BTC/USDT", t.rules?.symbol)
        assertEquals(100_000.0, t.lastPrice)
    }

    @Test
    fun aFailedQuoteDoesNotKeepThePreviousPairsPrice() = runTest {
        failingQuote("ETH/USDT")
        val t = ticket()
        t.prepare()
        t.symbol = "ETH/USDT"
        t.prepare()
        assertNull(t.lastPrice)
        assertEquals("ETH/USDT", t.rules?.symbol)
    }

    @Test
    fun aMarketBuyAfterAFailedQuoteIsNotSent() = runTest {
        failingQuote("ETH/USDT")
        val t = ticket()
        t.prepare()
        t.symbol = "ETH/USDT"
        t.prepare()
        t.place()
        assertEquals(emptyList(), orders)
        assertEquals(
            "Pionex needs the current price of ETH/USDT for a market buy, and it couldn't be loaded. Open the ticket again, or use a limit order.",
            t.error,
        )
    }

    @Test
    fun aQuoteFromDaysAgoIsNotAPriceToBuyWith() = runTest {
        frozen += "BTC/USDT"
        val t = ticket()
        t.prepare()
        t.place()
        assertNull(t.lastPrice)
        assertEquals(emptyList(), orders)
    }

    @Test
    fun aMarketBuySpendsTheAmountAtThisPairsPrice() = runTest {
        val t = ticket()
        t.prepare()
        t.symbol = "ETH/USDT"
        t.prepare()
        t.place()
        assertEquals(
            """{"symbol":"ETH_USDT","side":"BUY","type":"MARKET","clientOrderId":"tb1700000000000","amount":"3000.00"}""",
            orders.single(),
        )
    }

    @Test
    fun aLimitBuyIsAllowedWithoutALastPrice() = runTest {
        failingQuote("BTC/USDT")
        val t = ticket()
        t.prepare()
        t.type = "limit"
        t.priceText = "90000"
        assertEquals(1.0 to 90_000.0, t.check())
    }

    @Test
    fun aMarketSellIsAllowedWithoutALastPrice() = runTest {
        failingQuote("BTC/USDT")
        val t = ticket()
        t.prepare()
        t.side = "sell"
        assertEquals(1.0 to null, t.check())
    }

    @Test
    fun aSlowQuoteOfTheEarlierPairDoesNotReplaceTheCurrentPrice() = runTest {
        val asked = CompletableDeferred<Unit>()
        val slow = CompletableDeferred<Double>()
        prices["BTC/USDT"] = { asked.complete(Unit); slow.await() }
        val t = ticket()
        val first = launch { t.prepare() }
        asked.await()
        t.symbol = "ETH/USDT"
        t.prepare()
        slow.complete(100_000.0)
        first.join()
        assertEquals(3000.0, t.lastPrice)
    }

    @Test
    fun aSlowQuoteOfTheCurrentPairIsUsed() = runTest {
        val asked = CompletableDeferred<Unit>()
        val slow = CompletableDeferred<Double>()
        prices["BTC/USDT"] = { asked.complete(Unit); slow.await() }
        val t = ticket()
        val first = launch { t.prepare() }
        asked.await()
        slow.complete(99_000.0)
        first.join()
        assertEquals(99_000.0, t.lastPrice)
    }

    @Test
    fun aPairJustPickedCannotBeOrderedWithTheOldRules() = runTest {
        val t = ticket()
        t.prepare()
        t.symbol = "ETH/USDT" // prepare() has not run yet
        t.place()
        assertEquals(emptyList(), orders)
    }

    @Test
    fun theClientRefusesAPionexMarketBuyWithoutAPrice() = runTest {
        val eth = MarketRules("ETH/USDT", "ETH", "USDT", 0.0001, 0.0001, 0.01, 5.0)
        val e = assertFailsWith<BrokerException> { BrokerClient(http, pionex) { 0 }.placeOrder(eth, "buy", "market", 1.0, null, 0.0, "x") }
        assertTrue(e.message!!.startsWith("Pionex needs the current price of ETH/USDT"), e.message)
        assertEquals(emptyList(), orders)
    }
}
