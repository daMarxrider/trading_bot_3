// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val KLINES = """[
  [1700000000000,"100.0","110.0","95.0","105.0","12.5",1700003599999,"0",1,"0","0","0"],
  [1700003600000,"105.0","106.0","101.0","102.0","3",1700007199999,"0",1,"0","0","0"]
]"""

private const val YAHOO_CHART = """{"chart":{"result":[{
  "meta":{"regularMarketPrice":228.14,"chartPreviousClose":228.85},
  "timestamp":[1700000000,1700086400,1700172800],
  "indicators":{"quote":[{"open":[10.0,null,12.0],"high":[11.0,null,13.0],"low":[9.0,null,11.5],
    "close":[10.5,null,12.5],"volume":[100,null,null]}]}}],"error":null}}"""

/** A Yahoo chart answer of [times] (seconds), the last of them the live row; [meta] is extra meta fields. */
private fun yahooRows(meta: String, vararg times: Long): String {
    val ones = times.joinToString(",") { "1.0" }
    return """{"chart":{"result":[{"meta":{$meta"regularMarketTime":${times.last()}},"timestamp":[${times.joinToString(",")}],
      "indicators":{"quote":[{"open":[$ones],"high":[$ones],"low":[$ones],"close":[$ones],"volume":[$ones]}]}}],"error":null}}"""
}

/** Records every request and answers from [routes] by the first matching path fragment; unknown paths get 404. */
private class FakeApi(vararg routes: Pair<String, Pair<HttpStatusCode, String>>) {
    val requests = mutableListOf<HttpRequestData>()
    private val lock = Mutex() // a search asks two servers at once, from different threads
    private val table = routes.toList()
    val client = HttpClient(MockEngine { request -> answer(request) })

    private suspend fun MockRequestHandleScope.answer(request: HttpRequestData): HttpResponseData {
        lock.withLock { requests += request }
        val url = request.url.toString()
        val (status, body) = table.firstOrNull { url.contains(it.first) }?.second ?: (HttpStatusCode.NotFound to "{}")
        return respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
    }

    fun paths() = requests.map { it.url.encodedPath }
}

class BinanceClientTest {
    @Test
    fun candlesParseKlinesFromStringPrices() = runTest {
        val api = FakeApi("klines" to (HttpStatusCode.OK to KLINES))
        val candles = BinanceClient(api.client).candles("BTC/USDT", Timeframe.H1)
        assertEquals(Candle(1700000000000, 100.0, 110.0, 95.0, 105.0, 12.5), candles[0])
        assertEquals(2, candles.size)
        val url = api.requests.single().url
        assertEquals("/api/v3/klines", url.encodedPath)
        assertEquals("BTCUSDT", url.parameters["symbol"])
        assertEquals("1h", url.parameters["interval"])
    }

    @Test
    fun quoteIsTheChangeAgainstThe24hOpen() = runTest {
        val api = FakeApi("ticker/24hr" to (HttpStatusCode.OK to """{"symbol":"ETHUSDT","openPrice":"200","lastPrice":"210"}"""))
        val quote = BinanceClient(api.client).quote("ETH/USDT")
        assertEquals(210.0, quote.price)
        assertEquals(5.0, quote.changePercent, 1e-9)
    }

    @Test
    fun orderBookKeepsBestLevelsFirst() = runTest {
        val api = FakeApi("depth" to (HttpStatusCode.OK to """{"bids":[["64218.0","0.5"],["64214.5","1.2"]],"asks":[["64219.0","0.3"]]}"""))
        val book = BinanceClient(api.client).orderBook("BTC/USDT", 3)
        assertEquals(BookLevel(64218.0, 0.5), book.bids.first())
        assertEquals(1.7, book.bidTotal, 1e-9)
        assertEquals(1.0, book.spread, 1e-9)
        assertEquals("5", api.requests.single().url.parameters["limit"]) // 3 rounds up to a limit Binance accepts
    }

    @Test
    fun pairsSplitBaseAndQuoteAndDropOtherQuotes() = runTest {
        val api = FakeApi(
            "ticker/price" to (HttpStatusCode.OK to """[{"symbol":"SOLUSDT","price":"1"},{"symbol":"SOLBTC","price":"1"},{"symbol":"SOLTRY","price":"1"},{"symbol":"USDT","price":"1"}]"""),
        )
        assertEquals(listOf("SOL/USDT", "SOL/BTC"), BinanceClient(api.client).pairs().map { it.symbol })
    }

    @Test
    fun httpErrorCarriesBinancesMessage() = runTest {
        val api = FakeApi("klines" to (HttpStatusCode.BadRequest to """{"code":-1121,"msg":"Invalid symbol."}"""))
        val error = assertFailsWith<MarketDataException> { BinanceClient(api.client).candles("NOPE/USDT", Timeframe.D1) }
        assertEquals("Binance: HTTP 400 (Invalid symbol.)", error.message)
    }
}

private const val NOW = 1_798_200_000_000L

class YahooClientTest {
    @Test
    fun candlesSkipBarsWithGapsAndConvertSecondsToMillis() = runTest {
        val api = FakeApi("chart" to (HttpStatusCode.OK to YAHOO_CHART))
        val candles = YahooClient(api.client).candles("AAPL", Timeframe.D1)
        assertEquals(listOf(1700000000000L, 1700172800000L), candles.map { it.time })
        assertEquals(0.0, candles[1].volume) // missing volume is zero, not a dropped bar
        val url = api.requests.single().url
        assertEquals("/v8/finance/chart/AAPL", url.encodedPath)
        assertEquals("1d", url.parameters["interval"])
    }

    @Test
    fun aFuturesWeekStartsOnSundayEveningNewYork() = runTest {
        // GC=F, 1wk (seen 2026-12-14): weeks stamped Monday 05:00 UTC, the live row Monday 00:23 UTC = Sunday evening
        val chart = { type: String -> yahooRows("\"instrumentType\":\"$type\",\"gmtoffset\":-18000,", 1796619600, 1797207795) }
        val futures = YahooClient(FakeApi("chart" to (HttpStatusCode.OK to chart("FUTURE"))).client).candles("GC=F", Timeframe.W1)
        assertEquals(listOf(1796619600_000L, 1797224400_000L), futures.map { it.time })
        // elsewhere a Sunday row stays in the week that ends with it
        val stock = YahooClient(FakeApi("chart" to (HttpStatusCode.OK to chart("EQUITY"))).client).candles("X", Timeframe.W1)
        assertEquals(listOf(1796619600_000L), stock.map { it.time })
    }

    @Test
    fun withoutAnExchangeOffsetTheLiveRowCountsDays() = runTest {
        // no gmtoffset: whole days from the previous bar, not exchange days at UTC
        val chart = yahooRows("", 1796860800, 1796947200, 1797205140)
        val candles = YahooClient(FakeApi("chart" to (HttpStatusCode.OK to chart)).client).candles("EURUSD=X", Timeframe.D1)
        assertEquals(1797120000_000L, candles.last().time) // Sunday, counted; at offset 0 it would be Monday
    }

    @Test
    fun theWholeHistoryAsksForASpanSoBarsStayDaily() = runTest {
        // range=max makes Yahoo coarsen daily bars to 3 months (seen 2026-11-29), which broke stock backtests and the portfolio
        val api = FakeApi("chart" to (HttpStatusCode.OK to YAHOO_CHART))
        YahooClient(api.client).candles("AAPL", Timeframe.D1, "max")
        val p = api.requests.single().url.parameters
        assertEquals(null, p["range"])
        assertEquals("0", p["period1"])
        assertEquals("1d", p["interval"])
        YahooClient(api.client).candles("AAPL", Timeframe.D1, "5y")
        assertEquals("5y", api.requests.last().url.parameters["range"])
    }

    @Test
    fun cryptoPairsUseYahoosSpelling() = runTest {
        val api = FakeApi("chart" to (HttpStatusCode.OK to YAHOO_CHART))
        YahooClient(api.client).candles("BTC/USDT", Timeframe.D1)
        assertEquals("/v8/finance/chart/BTC-USD", api.paths().single())
        assertEquals("SOL-EUR", YahooClient.yahooSymbol("SOL/EUR"))
        assertEquals("SAP.DE", YahooClient.yahooSymbol("SAP.DE"))
    }

    @Test
    fun quoteComparesWithThePreviousClose() = runTest {
        val api = FakeApi("chart" to (HttpStatusCode.OK to YAHOO_CHART))
        val quote = YahooClient(api.client).quote("AAPL")
        assertEquals(228.14, quote.price)
        assertEquals((228.14 / 228.85 - 1) * 100, quote.changePercent, 1e-9)
    }

    /** A chart whose metadata is [metaAge] days old at [NOW] and whose two last daily bars closed at 100 and 110, the newest [barAge] days old. */
    private fun frozen(metaAge: Int, barAge: Int): YahooClient {
        fun ago(days: Int) = NOW / 1000 - days * 86_400L
        val chart = """{"chart":{"result":[{"meta":{"currency":"EUR","regularMarketPrice":50.0,"chartPreviousClose":40.0,"regularMarketTime":${ago(metaAge)}},
          "timestamp":[${ago(barAge + 1)},${ago(barAge)}],
          "indicators":{"quote":[{"open":[1,1],"high":[1,1],"low":[1,1],"close":[100.0,110.0],"volume":[1,1]}]}}],"error":null}}"""
        return YahooClient(FakeApi("chart" to (HttpStatusCode.OK to chart)).client, now = { NOW })
    }

    @Test
    fun frozenMetadataGivesWayToTheCandles() = runTest { // #413: VGWL.F's metadata stopped on 2023-06-30
        val quote = frozen(metaAge = 1200, barAge = 2).quote("VGWL.F")
        assertEquals(110.0, quote.price)
        assertEquals(10.0, quote.changePercent, 1e-9)
        assertEquals("EUR", quote.currency)
        assertFalse(quote.old)
    }

    @Test
    fun aQuoteFromBeforeALongWeekendIsCurrent() = runTest {
        val quote = frozen(metaAge = 5, barAge = 5).quote("SAP.DE")
        assertEquals(50.0, quote.price)
        assertFalse(quote.old)
    }

    @Test
    fun aListingWithoutRecentTradesIsMarkedOld() = runTest {
        val dead = frozen(metaAge = 1200, barAge = 1200).quote("DEAD.F")
        assertEquals(50.0 to true, dead.price to dead.old)
        val thin = frozen(metaAge = 1200, barAge = 20).quote("THIN.F")
        assertEquals(110.0 to true, thin.price to thin.old)
    }

    @Test
    fun searchMapsTypesAndSkipsOptions() = runTest {
        val body = """{"quotes":[
          {"symbol":"SOL-USD","shortname":"Solana USD","quoteType":"CRYPTOCURRENCY","exchDisp":"CCC"},
          {"symbol":"SPY","longname":"SPDR S&P 500","quoteType":"ETF","exchDisp":"NYSEArca"},
          {"symbol":"SPY250117C00500000","quoteType":"OPTION"}]}"""
        val api = FakeApi("search" to (HttpStatusCode.OK to body))
        val found = YahooClient(api.client).search("s")
        assertEquals(listOf(SymbolInfo("SOL/USD", "Solana USD", "CCC", SymbolCategory.Crypto), SymbolInfo("SPY", "SPDR S&P 500", "NYSEArca", SymbolCategory.Etfs)), found)
    }

    @Test
    fun fourHourCandlesAreBuiltFromHourlyBars() {
        val h = 3_600_000L
        val bars = (0 until 6).map { i -> Candle(i * h, 10.0 + i, 20.0 + i, 5.0 - i, 11.0 + i, 1.0) }
        val out = resample(bars, 4 * h)
        assertEquals(listOf(0L, 4 * h), out.map { it.time })
        assertEquals(Candle(0, 10.0, 23.0, 2.0, 14.0, 4.0), out[0])
        assertEquals(Candle(4 * h, 14.0, 25.0, 0.0, 16.0, 2.0), out[1])
    }
}

class PublicMarketDataTest {
    private fun market(api: FakeApi) = PublicMarketData(BinanceClient(api.client), YahooClient(api.client))

    @Test
    fun cryptoComesFromBinance() = runTest {
        val api = FakeApi("klines" to (HttpStatusCode.OK to KLINES), "chart" to (HttpStatusCode.OK to YAHOO_CHART))
        market(api).candles("BTC/USDT", Timeframe.H1)
        assertEquals(listOf("/api/v3/klines"), api.paths())
    }

    @Test
    fun cryptoFallsBackToYahooWhenBinanceRefuses() = runTest {
        val api = FakeApi("klines" to (HttpStatusCode.fromValue(451) to "{}"), "chart" to (HttpStatusCode.OK to YAHOO_CHART))
        val candles = market(api).candles("BTC/USDT", Timeframe.D1)
        assertEquals(2, candles.size)
        assertEquals(listOf("/api/v3/klines", "/v8/finance/chart/BTC-USD"), api.paths())
    }

    @Test
    fun bothFailuresAreReported() = runTest {
        val api = FakeApi()
        val error = assertFailsWith<MarketDataException> { market(api).candles("BTC/USDT", Timeframe.D1) }
        assertTrue("Binance" in error.message!! && "Yahoo" in error.message!!, error.message)
    }

    @Test
    fun stocksComeFromYahooAndHaveNoOrderBook() = runTest {
        val api = FakeApi("chart" to (HttpStatusCode.OK to YAHOO_CHART))
        market(api).candles("AAPL", Timeframe.D1)
        assertEquals(listOf("/v8/finance/chart/AAPL"), api.paths())
        assertFailsWith<DepthUnavailableException> { market(api).orderBook("AAPL") }
    }

    @Test
    fun quotesLeaveOutSymbolsNoSourceKnows() = runTest {
        val api = FakeApi(
            "ticker/24hr" to (HttpStatusCode.OK to """{"openPrice":"100","lastPrice":"101"}"""),
            "chart/AAPL" to (HttpStatusCode.OK to YAHOO_CHART),
        )
        val quotes = market(api).quotes(listOf("BTC/USDT", "AAPL", "NOPE"))
        assertEquals(setOf("BTC/USDT", "AAPL"), quotes.keys)
    }

    @Test
    fun quotesThrowWhenNothingAnswers() = runTest {
        assertFailsWith<MarketDataException> { market(FakeApi()).quotes(listOf("AAPL")) }
    }

    @Test
    fun searchPutsExchangePairsFirstAndNamesThemFromYahoo() = runTest {
        val api = FakeApi(
            "ticker/price" to (HttpStatusCode.OK to """[{"symbol":"SOLUSDT"},{"symbol":"BTCUSDT"}]"""),
            "search" to (HttpStatusCode.OK to """{"quotes":[{"symbol":"SOL-USD","shortname":"Solana USD","quoteType":"CRYPTOCURRENCY"}]}"""),
        )
        val found = market(api).search("sol")
        assertEquals(listOf("SOL/USDT", "SOL/USD"), found.map { it.symbol })
        assertEquals("Solana", found[0].name)
    }

    @Test
    fun searchStillAnswersWhenYahooIsDown() = runTest {
        val api = FakeApi("ticker/price" to (HttpStatusCode.OK to """[{"symbol":"SOLUSDT"}]"""))
        assertEquals(listOf("SOL/USDT"), market(api).search("sol").map { it.symbol })
    }

    private val noPairs = "ticker/price" to (HttpStatusCode.OK to "[]")
    private val nothing = "search" to (HttpStatusCode.OK to """{"quotes":[]}""")
    private val frankfurt = "chart/XNAS.F" to
        (HttpStatusCode.OK to """{"chart":{"result":[{"meta":{"symbol":"XNAS.F","longName":"Xtrackers NASDAQ 100","fullExchangeName":"Frankfurt","instrumentType":"ETF"}}]}}""")

    @Test
    fun aFullTickerTheSearchLacksIsFoundThroughItsChart() = runTest {
        val found = market(FakeApi(noPairs, nothing, frankfurt)).search(" xnas.f ")
        assertEquals(listOf("XNAS.F" to SymbolCategory.Etfs), found.map { it.symbol to it.category })
        assertEquals("Xtrackers NASDAQ 100" to "Frankfurt", found.single().name to found.single().exchange)
    }

    @Test
    fun aTickerWithoutAChartFindsNothing() = runTest {
        assertEquals(emptyList(), market(FakeApi(noPairs, nothing)).search("NOPE.F"))
    }

    @Test
    fun noChartIsAskedWhenTheSearchKnowsTheTickerOrItHasNoExchange() = runTest {
        val known = "search" to (HttpStatusCode.OK to """{"quotes":[{"symbol":"SAP.DE","shortname":"SAP SE","quoteType":"EQUITY"}]}""")
        val api = FakeApi(noPairs, known)
        assertEquals(listOf("SAP.DE"), market(api).search("SAP.DE").map { it.symbol })
        market(api).search("SAP")
        assertEquals(0, api.paths().count { "chart" in it })
    }

    @Test
    fun ownSymbolsComeFirstAndKeepWhatTheSearchSays() {
        val own = listOf(SymbolInfo("XNAS.F", "Xtrackers NASDAQ 100"), SymbolInfo("XNAS.DE"), SymbolInfo("KO", "Coca-Cola"))
        val found = listOf(SymbolInfo("XNAS.L", "Xtrackers", "LSE"), SymbolInfo("XNAS.DE", "Xtr NASDAQ", "GER"))
        assertEquals(listOf("XNAS.F", "XNAS.DE", "XNAS.L"), withOwn("xnas", own, found).map { it.symbol })
        assertEquals("GER", withOwn("xnas", own, found)[1].exchange)
        assertEquals(listOf("XNAS.F"), withOwn("nasdaq 100", own, emptyList()).map { it.symbol })
    }

    @Test
    fun ownSymbolsThatDoNotMatchStayOut() {
        assertEquals(emptyList(), withOwn("tesla", listOf(SymbolInfo("KO", "Coca-Cola")), emptyList()))
    }

    @Test
    fun pairListIsFetchedOnceForSeveralSearches() = runTest {
        val api = FakeApi("ticker/price" to (HttpStatusCode.OK to """[{"symbol":"SOLUSDT"}]"""), "search" to (HttpStatusCode.OK to """{"quotes":[]}"""))
        val m = market(api)
        m.search("s")
        m.search("so")
        assertEquals(1, api.paths().count { it.endsWith("ticker/price") })
    }

    @Test
    fun rankPrefersExactThenPrefixThenName() {
        assertEquals(0, rank("sol", SymbolInfo("SOL/USDT")))
        assertEquals(0, rank("btcusdt", SymbolInfo("BTC/USDT")))
        assertEquals(1, rank("so", SymbolInfo("SOLV/USDT")))
        assertEquals(2, rank("apple", SymbolInfo("AAPL", "Apple Inc.")))
        assertEquals(null, rank("zzz", SymbolInfo("AAPL", "Apple Inc.")))
    }

    @Test
    fun aNameATypoAwayIsNear() { // the desktop's cases (tests/test_symbols.py)
        val typed = listOf(
            "xiami" to "XIAOMI-W", "xaomi" to "Xiaomi Corp.", "xiaommi" to "Xiaomi Corp.", "microsft" to "Microsoft Corporation",
            "nvida" to "NVIDIA Corporation", "amazn" to "Amazon.com, Inc.", "volkswagn" to "VOLKSWAGEN AG", "siemns" to "Siemens AG",
            "aplpe" to "Apple Inc.", "deutsche bnk" to "Deutsche Bank AG", "bnak" to "Deutsche Bank AG",
        )
        for ((query, name) in typed) assertTrue(near(query, SymbolInfo("X", name)), "$query / $name")
        val other = listOf(
            "xiami" to "XIAO-I Corporation", "tesla" to "Texas Instruments", "for" to "Fox Corp.",
            "US0378331006" to "US0378331005", "865986" to "865985", "sola" to "SOL / USDT", "apple" to "",
        )
        for ((query, name) in other) assertTrue(!near(query, SymbolInfo("X", name)), "$query / $name")
    }

    private fun quote(symbol: String, name: String) = """{"symbol":"$symbol","shortname":"$name","quoteType":"EQUITY"}"""
    private fun answer(q: String, vararg quotes: String) = "q=$q&" to (HttpStatusCode.OK to """{"quotes":[${quotes.joinToString(",")}]}""")
    private val warrant = quote("66316.HK", "SG#XIAMIRC2705E")

    @Test
    fun aMisspelledNameYahooMissesIsFoundByItsFirstLetters() = runTest {
        val api = FakeApi(noPairs, answer("xiami", warrant), answer("xia", quote("AIXI", "XIAO-I Corporation"), quote("1810.HK", "XIAOMI-W")))
        assertEquals(listOf("1810.HK", "66316.HK"), market(api).search("xiami").map { it.symbol })
    }

    @Test
    fun theWellKnownNameATypoIsMeantFor() {
        val typed = listOf(
            "ntflix" to "netflix", "tsela" to "tesla", "seimens" to "siemens", "allainz" to "allianz", "plantir" to "palantir",
            "rehinmetall" to "rheinmetall", "porshe" to "porsche", "nestel" to "nestle", "deutsche bnak" to "deutsche bank",
            "gogle" to "google", "faceboko" to "facebook",
            "tesla" to "", "sieme" to "", "bank" to "", "qwertzu" to "", "tsl" to "", "865985" to "",
        )
        for ((query, name) in typed) assertEquals(name, meant(query), query)
    }

    @Test
    fun aTypoInTheFirstLettersFindsTheCompanyAheadOfFundsOnItsTicker() = runTest {
        val api = FakeApi(noPairs, answer("tsela", quote("TSLL", "Direxion Daily TSLA Bull 2X")), answer("tesla", quote("TSLA", "Tesla, Inc.")))
        assertEquals(listOf("TSLA", "TSLL"), market(api).search("tsela").map { it.symbol })
    }

    @Test
    fun aBrandFindsTheCompanyBehindItFirst() = runTest {
        for (query in listOf("google", "Gogle")) {
            val api = FakeApi(noPairs, answer(query, quote("AVA", "AVA GOOGLE TRACKER")), answer("alphabet", quote("GOOGL", "Alphabet Inc.")))
            assertEquals(listOf("GOOGL" to "Google", "AVA" to ""), market(api).search(query).map { it.symbol to it.via })
        }
    }

    @Test
    fun aPairWithASimilarTickerDoesNotStandInForTheCompany() = runTest {
        val pairs = "ticker/price" to (HttpStatusCode.OK to """[{"symbol":"XIAOMIBUSDT"}]""")
        val api = FakeApi(pairs, answer("xiami", warrant), answer("xia", quote("1810.HK", "XIAOMI-W")))
        assertEquals(listOf("1810.HK", "66316.HK"), market(api).search("xiami").map { it.symbol })
    }

    @Test
    fun aFailedSecondLookupKeepsTheFirstAnswer() = runTest {
        assertEquals(listOf("66316.HK"), market(FakeApi(noPairs, answer("xiami", warrant))).search("xiami").map { it.symbol })
    }

    @Test
    fun yahoosFuzzyAnswerIsKeptAndNeedsNoSecondLookup() = runTest {
        val api = FakeApi(noPairs, answer("microsft", quote("AAPL", "Apple Inc."), quote("MSFT", "Microsoft Corporation")))
        assertEquals(listOf("MSFT"), market(api).search("microsft").map { it.symbol })
        assertEquals(listOf("true"), api.requests.mapNotNull { it.url.parameters["enableFuzzyQuery"] })
    }

    @Test
    fun aNameSpelledRightGetsNoGuesses() = runTest {
        val api = FakeApi(noPairs, answer("ford", quote("FRK", "Fork Inc."), quote("F", "Ford Motor Company")))
        assertEquals(listOf("F"), market(api).search("ford").map { it.symbol })
        assertEquals(1, api.paths().count { "search" in it })
    }

    @Test
    fun identifiersAndTickersAreNeverGuessed() = runTest {
        for (query in listOf("US0378331005", "865985", "NOPE.F", "xyz")) {
            val api = FakeApi(noPairs, nothing)
            market(api).search(query)
            assertEquals(listOf("false"), api.requests.mapNotNull { it.url.parameters["enableFuzzyQuery"] }, query)
        }
    }

    @Test
    fun ownSymbolsATypoAwayAreOfferedWhenNothingElseMatches() {
        val own = listOf(SymbolInfo("KO", "Coca-Cola"), SymbolInfo("1810.HK", "Xiaomi Corp."))
        assertEquals(listOf("1810.HK"), withOwn("xaomi", own, emptyList()).map { it.symbol })
        val ford = SymbolInfo("F", "Ford Motor Company")
        assertEquals(listOf("F"), withOwn("ford", listOf(SymbolInfo("FRK", "Fork Inc.")), listOf(ford)).map { it.symbol })
    }
}

class CachedMarketDataTest {
    private class CountingMarket : MarketData {
        var candleCalls = 0
        val quoteCalls = mutableListOf<List<String>>()
        override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> {
            candleCalls++
            return listOf(Candle(0, 1.0, 1.0, 1.0, 1.0, 1.0))
        }
        override suspend fun quotes(symbols: List<String>): Map<String, Quote> {
            quoteCalls += symbols
            return symbols.associateWith { Quote(it, 1.0, 0.0) }
        }
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String) = emptyList<SymbolInfo>()
    }

    @Test
    fun candlesAreReusedUntilTheyExpire() = runTest {
        var now = 0L
        val inner = CountingMarket()
        val cached = CachedMarketData(inner) { now }
        cached.candles("BTC/USDT", Timeframe.H1)
        now = CachedMarketData.CANDLES_TTL_MS - 1
        cached.candles("BTC/USDT", Timeframe.H1)
        assertEquals(1, inner.candleCalls)
        cached.candles("BTC/USDT", Timeframe.D1) // another timeframe is another entry
        assertEquals(2, inner.candleCalls)
        now += CachedMarketData.CANDLES_TTL_MS
        cached.candles("BTC/USDT", Timeframe.H1)
        assertEquals(3, inner.candleCalls)
    }

    @Test
    fun aLongHistoryIsReusedForAWhileAndAnotherLengthIsAnotherEntry() = runTest {
        var now = 0L
        val inner = CountingMarket()
        val cached = CachedMarketData(inner) { now }
        cached.history("ABC", Timeframe.D1, 4000)
        cached.history("ABC", Timeframe.D1, 4000)
        assertEquals(1, inner.candleCalls)
        cached.history("ABC", Timeframe.D1, 500)
        assertEquals(2, inner.candleCalls)
        now = CachedMarketData.HISTORY_TTL_MS
        cached.history("ABC", Timeframe.D1, 4000)
        assertEquals(3, inner.candleCalls)
    }

    @Test
    fun onlyQuotesThatAreNotFreshAreFetched() = runTest {
        val inner = CountingMarket()
        val cached = CachedMarketData(inner) { 0L }
        cached.quotes(listOf("A", "B"))
        val all = cached.quotes(listOf("A", "B", "C"))
        assertEquals(listOf(listOf("A", "B"), listOf("C")), inner.quoteCalls)
        assertEquals(setOf("A", "B", "C"), all.keys)
    }

    @Test
    fun cacheDropsTheOldestEntryWhenFull() = runTest {
        val cache = TtlCache<Int, String>(1000, { 0L }, maxEntries = 2)
        cache.put(1, "a"); cache.put(2, "b"); cache.put(3, "c")
        assertEquals(null, cache.get(1))
        assertEquals("c", cache.get(3))
    }
}

class BinanceHistoryTest {
    private val hour = 3_600_000L

    /** A pair listed at candle 0 with [total] hourly candles; each request returns up to `limit` before `endTime`. */
    private fun pagedApi(total: Int): Pair<HttpClient, MutableList<String?>> {
        val ends = mutableListOf<String?>()
        val client = HttpClient(MockEngine { request ->
            val end = request.url.parameters["endTime"]
            ends += end
            val limit = request.url.parameters["limit"]!!.toInt()
            val last = end?.let { (it.toLong() / hour).toInt() } ?: (total - 1)
            val first = maxOf(0, last - limit + 1)
            val rows = (first..last).joinToString(",") { i -> """[${i * hour},"1","1","1","${i + 1}","1",0,"0",1,"0","0","0"]""" }
            respond("[$rows]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        return client to ends
    }

    @Test
    fun historyPagesBackUntilEnoughBars() = runTest {
        val (client, ends) = pagedApi(total = 2_500)
        val bars = BinanceClient(client).history("BTC/USDT", Timeframe.H1, 2_200)
        assertEquals(2_200, bars.size)
        assertEquals((300L until 2_500L).map { it * hour }, bars.map { it.time }, "oldest first, no gaps or duplicates")
        assertEquals(3, ends.size)
        assertEquals(null, ends[0])
    }

    @Test
    fun historyStopsWhereThePairWasListed() = runTest {
        val (client, ends) = pagedApi(total = 1_200)
        val bars = BinanceClient(client).history("BTC/USDT", Timeframe.H1, 5_000)
        assertEquals(1_200, bars.size)
        assertTrue(ends.size <= 3)
    }
}
