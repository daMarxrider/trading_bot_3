// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.brokers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OrdersTest {
    private fun client(kind: BrokerKind, answer: (HttpRequestData) -> String, seen: MutableList<HttpRequestData>): BrokerClient {
        val engine = MockEngine { req ->
            seen += req
            respond(answer(req), HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        return BrokerClient(HttpClient(engine), Credentials(kind, kind.fields.associate { it.key to "${it.key}-v" }, false, 0), clock = { 1_700_000_000_000 })
    }

    private val btc = MarketRules("BTC/USDT", "BTC", "USDT", step = 0.00001, minAmount = 0.00001, tick = 0.01, minNotional = 5.0)

    @Test
    fun amountsRoundDownToTheLotAndPricesToTheTick() {
        assertEquals(0.01234, btc.roundAmount(0.012349), 1e-12)
        assertEquals(64321.13, btc.roundPrice(64321.126), 1e-9)
        assertEquals("0.01234", plainDecimal(0.01234, 0.00001))
        assertEquals("64321.10", plainDecimal(64321.1, 0.01))
        assertEquals("5", plainDecimal(5.0, 1.0))
        assertEquals("0.00000100", plainDecimal(1e-6, 1e-8))
        assertEquals("The amount rounds to 0 at this market's lot size (0.00001 BTC).", btc.check(btc.roundAmount(0.000004), 60000.0))
        assertEquals("The smallest order here is worth 5.00 USDT.", btc.check(0.00005, 60000.0))
        assertNull(btc.check(0.001, 60000.0))
        assertEquals("BTC" to "USDT", splitSymbol("btc/usdt"))
        assertFailsWith<IllegalArgumentException> { splitSymbol("AAPL") }
    }

    @Test
    fun binanceOrdersAreSignedPostsWithTheFeeInTheQuote() = runTest {
        val seen = mutableListOf<HttpRequestData>()
        val c = client(BrokerKind.Binance, {
            """{"orderId":42,"status":"FILLED","executedQty":"0.01234","cummulativeQuoteQty":"740.4","fills":[{"price":"60000","qty":"0.01","commission":"0.00001","commissionAsset":"BTC"},{"price":"60020","qty":"0.00234","commission":"0.14","commissionAsset":"USDT"}]}"""
        }, seen)
        val o = c.placeOrder(btc, "buy", "market", 0.012349, null, 60000.0, "tb-1")
        assertEquals("42", o.id)
        assertEquals("filled", o.status)
        assertEquals(0.01234, o.filled, 1e-12)
        assertEquals(740.4 / 0.01234, o.averagePrice!!, 1e-9)
        assertEquals(0.00001 * 60000 + 0.14, o.fee, 1e-9)
        val req = seen.single()
        assertEquals(HttpMethod.Post, req.method)
        val query = req.url.encodedQuery
        assertTrue(query.startsWith("symbol=BTCUSDT&side=BUY&type=MARKET&quantity=0.01234&newClientOrderId=tb-1&newOrderRespType=FULL&recvWindow=5000&timestamp=1700000000000&signature="), query)
        assertEquals(binanceSignature("secret-v", query.substringBefore("&signature=")), query.substringAfter("signature="))
    }

    @Test
    fun kucoinOrdersPostJsonAndReadTheFill() = runTest {
        val seen = mutableListOf<HttpRequestData>()
        val c = client(BrokerKind.KuCoin, { req ->
            if (req.method == HttpMethod.Post) """{"code":"200000","data":{"orderId":"abc"}}"""
            else """{"code":"200000","data":{"dealSize":"0.5","dealFunds":"1500","fee":"1.5","feeCurrency":"USDT","isActive":false}}"""
        }, seen)
        val eth = MarketRules("ETH/USDT", "ETH", "USDT", 0.0001, 0.0001, 0.01, 0.1)
        val o = c.placeOrder(eth, "sell", "limit", 0.5, 3000.004, 3000.0, "tb-2")
        assertEquals(PlacedOrder("abc", "filled", 0.5, 0.5, 3000.0, 1.5), o)
        val body = (seen[0].body as TextContent).text
        assertEquals("""{"clientOid":"tb-2","side":"sell","symbol":"ETH-USDT","type":"limit","size":"0.5000","price":"3000.00"}""", body)
        assertEquals(kucoinSignature("secret-v", 1_700_000_000_000, "POST", "/api/v1/orders", body), seen[0].headers["KC-API-SIGN"])
        assertEquals("/api/v1/orders/abc", seen[1].url.encodedPath)
    }

    @Test
    fun pionexBuysAtMarketForAQuoteAmount() = runTest {
        val seen = mutableListOf<HttpRequestData>()
        val c = client(BrokerKind.Pionex, { req ->
            if (req.method == HttpMethod.Post) """{"result":true,"data":{"orderId":7}}"""
            else """{"result":true,"data":{"filledSize":"0.01","filledAmount":"600","fee":"0.6","feeCoin":"USDT","status":"CLOSED"}}"""
        }, seen)
        val o = c.placeOrder(btc, "buy", "market", 0.01, null, 60000.0, "tb-3")
        assertEquals(PlacedOrder("7", "closed", 0.01, 0.01, 60000.0, 0.6), o)
        assertEquals("""{"symbol":"BTC_USDT","side":"BUY","type":"MARKET","clientOrderId":"tb-3","amount":"600.00"}""", (seen[0].body as TextContent).text)
    }

    @Test
    fun tooSmallOrdersNeverReachTheExchange() = runTest {
        val seen = mutableListOf<HttpRequestData>()
        val c = client(BrokerKind.Binance, { "{}" }, seen)
        assertFailsWith<BrokerException> { c.placeOrder(btc, "buy", "market", 0.00005, null, 60000.0, "x") }
        assertTrue(seen.isEmpty())
    }

    /** The booked fee of a 0.01 BTC order for 600 USDT whose exchange charged [fee] in [coin]. */
    private suspend fun bookedFee(kind: BrokerKind, fee: String, coin: String): Double = client(kind, { req ->
        if (req.method == HttpMethod.Post) """{"code":"200000","result":true,"data":{"orderId":"7"}}"""
        else """{"code":"200000","result":true,"data":{"dealSize":"0.01","dealFunds":"600","filledSize":"0.01","filledAmount":"600","fee":"$fee","feeCurrency":"$coin","feeCoin":"$coin","isActive":false}}"""
    }, mutableListOf()).placeOrder(btc, "buy", "market", 0.01, null, 60000.0, "tb-4").fee

    @Test
    fun aFeeTakenInTheCoinBoughtIsBookedAtItsPrice() = runTest {
        // 0.00001 BTC at 600 / 0.01 = 60000 USDT
        assertEquals(0.6, bookedFee(BrokerKind.KuCoin, "0.00001", "BTC"), 1e-9)
        assertEquals(0.6, bookedFee(BrokerKind.Pionex, "0.00001", "BTC"), 1e-9)
    }

    @Test
    fun aFeeInAThirdCoinIsNotTakenForTheQuote() = runTest {
        assertEquals(0.0, bookedFee(BrokerKind.KuCoin, "0.05", "KCS"))
    }

    private suspend fun lookedUp(kind: BrokerKind, answer: (HttpRequestData) -> String) =
        client(kind, answer, mutableListOf()).findOrder(btc, "tb-5", 1_700_000_000_000, 0.01, null)!!

    @Test
    fun aBinanceOrderLookedUpCarriesTheFeesOfItsTrades() = runTest {
        val order = """{"orderId":42,"status":"FILLED","executedQty":"0.01","cummulativeQuoteQty":"600"}"""
        val found = lookedUp(BrokerKind.Binance) { req ->
            if (!req.url.encodedPath.endsWith("/myTrades")) order
            else {
                assertEquals("42", req.url.parameters["orderId"])
                """[{"price":"60000","commission":"0.000005","commissionAsset":"BTC"},{"price":"60000","commission":"0.3","commissionAsset":"USDT"}]"""
            }
        }
        assertEquals(0.6, found.fee, 1e-9)
    }

    @Test
    fun aBinanceOrderIsStillFoundWhenItsTradesCannotBeRead() = runTest {
        val found = lookedUp(BrokerKind.Binance) { req ->
            if (req.url.encodedPath.endsWith("/myTrades")) """{"code":-1003,"msg":"Too many requests."}"""
            else """{"orderId":42,"status":"FILLED","executedQty":"0.01","cummulativeQuoteQty":"600"}"""
        }
        assertEquals("42" to 0.0, found.id to found.fee)
    }

    @Test
    fun anOrderLookedUpWithoutAFillHasNoFee() = runTest {
        val found = lookedUp(BrokerKind.Pionex) { """{"result":true,"data":{"orderId":"7","filledSize":"0","filledAmount":"0","fee":"0","feeCoin":"BTC","status":"OPEN"}}""" }
        assertEquals(0.0 to 0.0, found.filled to found.fee)
    }
}
