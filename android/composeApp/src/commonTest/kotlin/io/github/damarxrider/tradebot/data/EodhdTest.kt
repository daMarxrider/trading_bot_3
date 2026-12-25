// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.account.choosePrice
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ISIN = "IE00B5BMR087"

/** Ten made-up days from Monday 2026-03-02. */
private val DAYS = (0 until 10).joinToString(",", "[", "]") { i ->
    val d = Day(2026, 3, 2).plusDays(i)
    """{"date":"$d","open":${10 + i},"high":${11 + i},"low":${9 + i},"close":${10.5 + i},"volume":100}"""
}

private const val CHART = """{"chart":{"result":[{"meta":{"currency":"EUR","regularMarketPrice":12.5,"chartPreviousClose":10.5},
  "timestamp":[1700000000,1700086400],"indicators":{"quote":[{"open":[10.0,12.0],"high":[11.0,13.0],"low":[9.0,11.5],
  "close":[10.5,12.5],"volume":[100,200]}]}}],"error":null}}"""

/** OpenFIGI's listings of [ISIN]: the US line first, as it answers; the app wants Xetra's. */
private const val FIGI = """[{"data":[{"exchCode":"US","ticker":"XYZ","name":"XYZ INC","securityType":"Common Stock"},
  {"exchCode":"GY","ticker":"XYZ","name":"XYZ INC","securityType":"Common Stock"}]}]"""

private const val YAHOO_FAILS = """{"chart":{"result":null,"error":{"code":"Not Found","description":"No data found, symbol may be delisted"}}}"""

/** Answers by path fragment, records the paths asked for; Yahoo's chart always fails. */
private class Api(private val routes: Map<String, String>) {
    val asked = mutableListOf<String>()
    val client = HttpClient(MockEngine { request ->
        val url = request.url.toString()
        asked += request.url.encodedPath
        val body = routes.entries.firstOrNull { url.contains(it.key) }?.value
        when {
            body != null -> respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            "/v8/finance/chart" in url -> respond(YAHOO_FAILS, HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "application/json"))
            else -> respond("{}", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "application/json"))
        }
    })
}

class EodhdTest {
    @Test
    fun yahooSymbolsMapToEodhdListings() {
        assertEquals("AAPL.US", EodhdClient.mapSymbol("AAPL"))
        assertEquals("SAP.XETRA", EodhdClient.mapSymbol("SAP.DE"))
        assertEquals("SHEL.LSE", EodhdClient.mapSymbol("SHEL.L"))
        assertNull(EodhdClient.mapSymbol("BTC/USDT"))
        assertNull(EodhdClient.mapSymbol("^GSPC"))
        assertNull(EodhdClient.mapSymbol("EURUSD=X"))
        assertNull(EodhdClient.mapSymbol("7203.T"), "an exchange EODHD's map doesn't name")
    }

    @Test
    fun anIsinTakesItsBestEuroListing() {
        val json = Json.parseToJsonElement(
            """[{"Code":"XYZ","Exchange":"LSE","Currency":"GBX"},{"Code":"XYZ1","Exchange":"F","Currency":"EUR"},{"Code":"XYZ2","Exchange":"XETRA","Currency":"EUR"}]""",
        )
        assertEquals("XYZ2.XETRA", EodhdClient.euroListing(json))
        assertNull(EodhdClient.euroListing(Json.parseToJsonElement("""[{"Code":"XYZ","Exchange":"US","Currency":"USD"}]""")))
    }

    @Test
    fun weeksStartOnTheLocalMonday() {
        val days = EodhdClient.parseCandles(Json.parseToJsonElement(DAYS), "Europe/Berlin")
        assertEquals(zonedMillis(Day(2026, 3, 2), 0, 0, "Europe/Berlin"), days.first().time, "the exchange's midnight, as Yahoo's")
        val weeks = EodhdClient.weeks(days, "Europe/Berlin")
        assertEquals(listOf(Day(2026, 3, 2), Day(2026, 3, 9)).map { zonedMillis(it, 0, 0, "Europe/Berlin") }, weeks.map { it.time })
        assertEquals(10.0 to 16.5, weeks[0].open to weeks[0].close)
        assertEquals(700.0, weeks[0].volume)
    }

    @Test
    fun withAKeyEodhdStepsInWhereYahooFails() = runTest {
        val api = Api(mapOf("/api/eod/SAP.XETRA" to DAYS))
        val market = PublicMarketData(BinanceClient(api.client), YahooClient(api.client), eodhd = EodhdClient(api.client, { "k" }))
        val bars = market.history("SAP.DE", Timeframe.D1, 5)
        assertEquals(5, bars.size)
        assertEquals(19.5, bars.last().close)
        val quote = market.quotes(listOf("SAP.DE")).getValue("SAP.DE")
        assertEquals(Triple(19.5, "EODHD", "EUR"), Triple(quote.price, quote.source, quote.currency))
        assertEquals(100.0 * (19.5 / 18.5 - 1), quote.changePercent, 1e-9)
    }

    @Test
    fun withoutAKeyYahoosErrorStands() = runTest {
        val api = Api(mapOf("/api/eod/SAP.XETRA" to DAYS))
        val market = PublicMarketData(BinanceClient(api.client), YahooClient(api.client), eodhd = EodhdClient(api.client, { null }))
        assertFailsWith<MarketDataException> { market.history("SAP.DE", Timeframe.D1, 5) }
        assertTrue(api.asked.none { it.startsWith("/api/") }, "EODHD isn't asked without a key")
    }

    @Test
    fun anIsinIsAskedOfYahooByItsXetraListingWithoutAKey() = runTest {
        val api = Api(mapOf("openfigi" to FIGI, "/v8/finance/chart/XYZ.DE" to CHART))
        val market = PublicMarketData(BinanceClient(api.client), YahooClient(api.client), figi = OpenFigiClient(api.client), eodhd = EodhdClient(api.client, { null }))
        assertEquals(listOf(10.5, 12.5), market.candles(ISIN, Timeframe.D1).map { it.close })
        val quote = market.quotes(listOf(ISIN)).getValue(ISIN)
        assertEquals(Triple(12.5, "Yahoo", "EUR"), Triple(quote.price, quote.source, quote.currency))
        assertEquals(1, api.asked.count { "mapping" in it }, "the listing is looked up once")
    }

    @Test
    fun anIsinOpenFigiCantPlaceGoesToEodhd() = runTest {
        val api = Api(mapOf("/api/search/$ISIN" to """[{"Code":"XYZ","Exchange":"XETRA","Currency":"EUR"}]""", "/api/eod/XYZ.XETRA" to DAYS))
        val market = PublicMarketData(BinanceClient(api.client), YahooClient(api.client), eodhd = EodhdClient(api.client, { "k" }))
        assertEquals(10, market.candles(ISIN, Timeframe.D1).size)
        market.candles(ISIN, Timeframe.W1)
        assertTrue(api.asked.none { "chart" in it }, "no Yahoo symbol to ask for without OpenFIGI")
        assertEquals(1, api.asked.count { it == "/api/search/$ISIN" }, "the listing is looked up once")
        assertFailsWith<MarketDataException> { market.candles(ISIN, Timeframe.H1) }
    }

    @Test
    fun theQuoteInThePositionsCurrencyWinsAndAGapIsFlagged() {
        val tradegate = Quote(ISIN, 100.0, 0.5, "Tradegate", "EUR")
        assertEquals("Tradegate", choosePrice(tradegate, Quote("X.DE", 100.5, 0.4, "Yahoo", "EUR"))!!.quote.source)
        assertNull(choosePrice(tradegate, Quote("X.DE", 100.5, 0.4, "Yahoo", "EUR"))!!.disagree, "0.5% apart is the same price")
        val far = choosePrice(tradegate, Quote("X.DE", 106.4, 0.4, "Yahoo", "EUR"))!!
        assertEquals("Tradegate 100.00 vs Yahoo 106.40, 6.4% apart", far.disagree)
        val usd = choosePrice(null, Quote("X", 120.0, 0.0, "Yahoo", "USD"))!!
        assertEquals("Yahoo" to null, usd.quote.source to usd.disagree)
        // a dollar line isn't compared with the euro one: the gap would be the exchange rate
        assertNull(choosePrice(tradegate, Quote("X", 120.0, 0.0, "Yahoo", "USD"))!!.disagree)
        assertEquals("Yahoo", choosePrice(Quote(ISIN, 1.0, 0.0, "Tradegate", "USD"), Quote("X.DE", 1.0, 0.0, "Yahoo", "EUR"))!!.quote.source)
        assertNull(choosePrice(null, null))
        // an old quote is neither compared nor preferred, and used only when it is all there is (#413)
        val old = Quote("X.F", 60.0, 0.0, "Yahoo", "EUR", old = true)
        assertEquals("Tradegate" to null, choosePrice(tradegate, old)!!.let { it.quote.source to it.disagree })
        assertEquals("Yahoo", choosePrice(tradegate.copy(old = true), Quote("X", 60.0, 0.0, "Yahoo", "USD"))!!.quote.source)
        assertEquals(60.0, choosePrice(null, old)!!.quote.price)
    }
}
