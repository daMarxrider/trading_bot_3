// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.brokers.BrokerKeys
import io.github.damarxrider.tradebot.brokers.BrokerKind
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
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
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An order the exchange didn't answer to is looked up, never sent a second time blindly (#425). The exchange is a mock. */
class UnansweredOrderTest {
    private var clock = 1_700_000_000_000
    private var sent = 0
    private var answer: () -> Pair<HttpStatusCode, String> = { throw IllegalStateException("timeout") }
    private var found: (Map<String, String>) -> Pair<HttpStatusCode, String> = { throw IllegalStateException("offline") }
    private val journal = Journal(MapStore())

    private val market = object : MarketData {
        override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> = emptyList()
        override suspend fun quotes(symbols: List<String>) = symbols.associateWith { Quote(it, 100.0, 0.0) }
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String): List<SymbolInfo> = emptyList()
    }

    private val http = HttpClient(MockEngine { req ->
        val path = req.url.encodedPath
        val (status, body) = when {
            "exchangeInfo" in path -> HttpStatusCode.OK to """{"symbols":[{"filters":[]}]}"""
            "/symbols" in path -> HttpStatusCode.OK to """{"code":"200000","result":true,"data":{"baseIncrement":"0.001","symbols":[{"basePrecision":3,"quotePrecision":2}]}}"""
            req.method == HttpMethod.Post -> { sent++; answer() }
            else -> found(req.url.parameters.entries().associate { it.key to it.value.first() })
        }
        respond(body, status, headersOf("Content-Type", "application/json"))
    })

    private suspend fun ticket(kind: BrokerKind): OrderState {
        val store = MapStore()
        val keys = BrokerKeys(store, store)
        keys.save(kind, kind.fields.associate { it.key to "k" }, false, 0)
        return OrderState(keys, http, market, journal) { clock }.apply {
            start("BTC/USDT")
            prepare()
            amountText = "1"
        }
    }

    private val noOrder = HttpStatusCode.BadRequest to """{"code":-2013,"msg":"Order does not exist."}"""
    private val filled = HttpStatusCode.OK to """{"orderId":7,"status":"FILLED","executedQty":"1","cummulativeQuoteQty":"99"}"""

    @Test
    fun aRetryAfterATimeoutBooksTheOrderThatArrivedInsteadOfSendingAnother() = runTest {
        found = { asked ->
            if ("orderId" in asked) HttpStatusCode.OK to "[]" // its trades, for the fees
            else { assertEquals("tb1700000000000", asked["origClientOrderId"]); filled }
        }
        val t = ticket(BrokerKind.Binance)
        t.place()
        assertTrue(t.checking && "may have gone through" in t.error!!, t.error)
        assertEquals(0, journal.fills.size)
        t.place()
        assertEquals(1, sent)
        assertEquals(listOf(Triple("BTC/USDT", 1.0, 99.0)), journal.fills.map { Triple(it.symbol, it.amount, it.price) })
        assertFalse(t.checking)
    }

    @Test
    fun anOrderThatNeverArrivedCanBeSentAgainOnceItCannotArriveAnyMore() = runTest {
        found = { noOrder }
        val t = ticket(BrokerKind.Binance)
        t.place()
        clock += 5_000
        t.place()
        assertTrue(t.checking, "five seconds later it could still arrive")
        clock += 30_000
        t.place()
        assertFalse(t.checking)
        assertEquals("Binance never got the order, so nothing was bought or sold. You can send it again.", t.error)
        assertEquals(1, sent)
        answer = { filled }
        t.place()
        assertEquals(2 to 1, sent to journal.fills.size)
    }

    @Test
    fun aFailedLookupKeepsTheOrderUnanswered() = runTest {
        val t = ticket(BrokerKind.Binance)
        t.place()
        clock += 60_000
        t.place()
        assertTrue(t.checking)
        assertEquals(1, sent)
    }

    @Test
    fun anotherTicketStillChecksTheOldOrderFirst() = runTest {
        found = { filled }
        val t = ticket(BrokerKind.Binance)
        t.place()
        t.start("ETH/USDT")
        t.prepare()
        assertTrue("BTC/USDT" in t.error!!, t.error)
        t.place()
        assertEquals("BTC/USDT", journal.fills.single().symbol)
        assertEquals(1, sent)
    }

    @Test
    fun aRefusedOrderIsNotKept() = runTest {
        answer = { HttpStatusCode.BadRequest to """{"code":-2010,"msg":"insufficient balance"}""" }
        val t = ticket(BrokerKind.Binance)
        t.place()
        assertFalse(t.checking)
        assertEquals("Binance: insufficient balance", t.error)
        t.place()
        assertEquals(2, sent)
    }

    @Test
    fun binancesUnknownStatusIsUnanswered() = runTest {
        answer = { HttpStatusCode.BadRequest to """{"code":-1007,"msg":"Timeout waiting for response from backend server."}""" }
        val t = ticket(BrokerKind.Binance)
        t.place()
        assertTrue(t.checking)
    }

    @Test
    fun aKuCoinOrderIsFoundAmongTheFinishedOnes() = runTest {
        found = {
            val items = if (it["status"] == "done") """{"id":"k1","clientOid":"other","dealSize":"9"},{"id":"k2","clientOid":"tb1700000000000","isActive":false,"dealSize":"1","dealFunds":"98"}""" else ""
            HttpStatusCode.OK to """{"code":"200000","data":{"items":[$items]}}"""
        }
        val t = ticket(BrokerKind.KuCoin)
        t.place()
        t.place()
        assertEquals("k2" to 98.0, t.placed?.id to t.placed?.averagePrice)
        assertEquals(1, sent)
    }

    @Test
    fun aPionexOrderThatDoesNotExistIsRecognised() = runTest {
        found = { HttpStatusCode.OK to """{"result":false,"code":"TRADE_ORDER_NOT_FOUND","message":"order not found"}""" }
        val t = ticket(BrokerKind.Pionex)
        t.place()
        clock += 60_000
        t.place()
        assertFalse(t.checking)
        assertNull(t.placed)
    }

    @Test
    fun anOrderThatEndedUnfilledIsNotBooked() = runTest {
        found = { HttpStatusCode.OK to """{"orderId":7,"status":"EXPIRED","executedQty":"0","cummulativeQuoteQty":"0"}""" }
        val t = ticket(BrokerKind.Binance)
        t.place()
        t.place()
        assertFalse(t.checking)
        assertEquals(0, journal.fills.size)
    }
}
