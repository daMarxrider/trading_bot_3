// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.company

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Yahoo's and the on-chain sources' answers become the page's [Company] (#435), offline. */
class CompanyClientTest {
    private val monday = Day(2026, 12, 14)
    private val now = Day(2026, 12, 26).epochDay * 86_400_000L
    private fun stamp(day: Day) = day.epochDay * 86_400
    private val week = List(7) { monday.plusDays(it) }

    /** The answers by a part of the address, first match wins; what is not there is HTTP 500. */
    private inner class Web(vararg answers: Pair<String, String>) {
        var answers = answers.toList()
        val asked = mutableListOf<String>()
        private val lock = Mutex() // several requests come at once
        var clock = now
        private val http = HttpClient(MockEngine { request ->
            val url = request.url.toString()
            lock.withLock { asked += url }
            when {
                url.contains("fc.yahoo.com") -> respond("", headers = headersOf(HttpHeaders.SetCookie, "A=1; path=/"))
                url.contains("getcrumb") -> respond("crumb")
                else -> this@Web.answers.firstOrNull { it.first in url }?.let { respond(it.second) } ?: respond("", HttpStatusCode.InternalServerError)
            }
        })
        val chain = OnChain(http)
        fun client(price: Double? = null) = CompanyClient(http, FundamentalsClient(http, object : KeyValueStore {
            override fun get(key: String): String? = null
            override fun put(key: String, value: String) = Unit
        }, { clock }), { clock }) { price }
    }

    private fun summary(modules: String) = """{"quoteSummary": {"result": [{$modules}]}}"""
    private fun quote(fields: String) = """{"quoteResponse": {"result": [{$fields}]}}"""
    private val stock = """"price": {"quoteType": "EQUITY", "longName": "Example AG", "currency": "EUR", "regularMarketPrice": {"raw": 48.0}, "regularMarketChangePercent": {"raw": 0.012}},
        "assetProfile": {"sector": "Technology", "startDate": "2010-07-13"}, "summaryDetail": {"trailingPE": {"raw": 20.0}, "forwardPE": {}},
        "earnings": {"earningsChart": {"quarterly": [{"reportedDate": {"raw": ${stamp(Day(2026, 10, 20))}}, "estimate": {"raw": 1.4}, "actual": {"raw": 1.6}}]}},
        "calendarEvents": {"earnings": {"earningsDate": [{"raw": ${stamp(Day(2027, 1, 28))}}], "earningsAverage": {"raw": 1.5}}}"""
    private val accounts = """{"timeseries": {"result": [
        {"annualTotalRevenue": [{"asOfDate": "2025-12-31", "reportedValue": {"raw": 100.0}}, null]},
        {"annualNetIncome": [{"asOfDate": "2025-12-31", "reportedValue": {"raw": 24.0}}]},
        {"annualCashDividendsPaid": [{"asOfDate": "2025-12-31", "reportedValue": {"raw": -8.0}}]}]}}"""
    private val chart = """{"chart": {"result": [{"meta": {"gmtoffset": 3600}, "timestamp": [${stamp(monday) - 3600}, ${stamp(monday) + 82_800}],
        "events": {"dividends": {"1": {"date": ${stamp(monday) + 82_800}, "amount": 0.5}}},
        "indicators": {"quote": [{"close": [47.0, 48.0]}], "adjclose": [{"adjclose": [46.5, 48.0]}]}}]}}"""

    @Test
    fun aCompanyFromYahoosAnswers() = runTest {
        val c = Web("quoteSummary" to summary(stock), "v7/finance/quote" to quote("\"regularMarketChangePercent\": 1.25, \"netExpenseRatio\": 0.2"), "timeseries" to accounts, "chart" to chart).client().load("EX.DE")
        assertEquals(Kind.Company to "Example AG", c.kind to c.name)
        assertEquals(Triple(100.0, 24.0, 8.0), c.years.single().run { Triple(sales, profit, dividends) })
        assertEquals(listOf(monday to 47.0, monday.plusDays(1) to 48.0), c.prices)
        assertEquals(listOf(monday to 46.5, monday.plusDays(1) to 48.0), c.total)
        assertEquals(listOf(monday.plusDays(1) to 0.5), c.dividends)
        assertEquals(Quarter(Day(2026, 10, 20), 1.4, 1.6), c.quarters.last())
        assertEquals(Day(2027, 1, 28), c.nextResults(Day(2026, 12, 26)))
        assertEquals(listOf(1.25, 0.2, null), listOf("regularMarketChangePercent", "netExpenseRatio", "forwardPE").map { c.num(it) })
    }

    private val years = """{"timeseries": {"result": [
        {"annualTotalRevenue": [{"asOfDate": "2024-12-31", "reportedValue": {"raw": 80.0}}, {"asOfDate": "2025-12-31", "reportedValue": {"raw": 100.0}}]},
        {"annualNetIncome": [{"asOfDate": "2024-12-31", "reportedValue": {"raw": 20.0}}, {"asOfDate": "2025-12-31", "reportedValue": {"raw": 24.0}}]}]}}"""
    private fun fact(vararg values: Pair<Int, Int>) = values.joinToString(prefix = "{\"units\": {\"EUR\": [", postfix = "]}}") { (y, v) ->
        """{"start": "$y-01-01", "end": "$y-12-31", "val": $v, "form": "20-F", "filed": "${y + 1}-02-20"}"""
    }

    @Test
    fun aCompanysOlderYearsComeFromTheSecWithThePriceAtTheirEnd() = runTest {
        val months = """{"chart": {"result": [{"meta": {"gmtoffset": 3600}, "timestamp": [${stamp(Day(2023, 12, 1)) - 3600}], "indicators": {"quote": [{"close": [33.0]}]}}]}}"""
        val web = Web(
            "quoteSummary" to summary(stock), "timeseries" to years, "interval=1mo" to months, "company_tickers" to """{"0": {"cik_str": 7, "ticker": "EXA", "title": "EXAMPLE AG"}}""",
            "CIK0000000007" to """{"facts": {"ifrs-full": {"Revenue": ${fact(2022 to 50, 2023 to 64, 2024 to 80, 2025 to 100)}, "ProfitLoss": ${fact(2023 to 16, 2024 to 20, 2025 to 24)}}}}""",
        )
        val client = web.client()
        val c = client.loadMore(client.load("EX.DE"))
        assertEquals(listOf(50.0, 64.0, 80.0, 100.0), c.years.map { it.sales })
        assertEquals("2024" to 33.0, c.older to c.years[1].price)
        val asked = web.asked.size
        assertEquals(c.years, client.loadMore(client.load("EX.DE")).years)
        assertEquals(asked, web.asked.size)
    }

    @Test
    fun withoutTheSecTheKnownYearsStay() = runTest {
        val client = Web("quoteSummary" to summary(stock), "timeseries" to years).client()
        val c = client.loadMore(client.load("EX.DE"))
        assertEquals(listOf("2024", "2025") to "", c.years.map { it.label } to c.older)
    }

    @Test
    fun withoutTheQuoteTheDaysChangeIsStillInPercent() = runTest {
        val c = Web("quoteSummary" to summary(stock)).client().load("EX.DE")
        assertEquals(1.2, c.num("regularMarketChangePercent")!!, 1e-9)
        assertTrue(c.years.isEmpty() && c.prices.isEmpty())
    }

    @Test
    fun aFundsRatiosAreTurnedTheRightWayUp() = runTest {
        val fund = """"price": {"quoteType": "ETF", "currency": "USD"}, "topHoldings": {"maxAge": 1, "stockPosition": {"raw": 0.99}, "cashPosition": {"raw": 0.01},
            "holdings": [{"symbol": "AAPL", "holdingName": "Apple Inc", "holdingPercent": {"raw": 0.08}}], "sectorWeightings": [{"technology": {"raw": 0.36}}, {"energy": {"raw": 0.04}}],
            "bondRatings": [{"aaa": {"raw": 0.0}}], "equityHoldings": {"priceToEarnings": {"raw": 0.05}, "priceToBook": {"raw": 0.0}, "priceToEarningsCat": {}}}"""
        val c = Web("quoteSummary" to summary(fund)).client().load("FUND")
        assertEquals(mapOf("stockPosition" to 0.99, "cashPosition" to 0.01), c.classes)
        assertEquals(mapOf("technology" to 0.36, "energy" to 0.04), c.sectors)
        assertEquals(mapOf("earnings" to 20.0), c.averages)
        assertEquals(listOf(Holding("AAPL", "Apple", 0.08)), c.holdings)
    }

    @Test
    fun anAnswerIsKeptForAnHourAndAnOlderOneBeatsNone() = runTest {
        val web = Web("quoteSummary" to summary(stock))
        val client = web.client()
        client.load("EX.DE")
        web.answers = emptyList()
        assertEquals("", client.load("EX.DE").error)
        web.clock += 3_700_000
        client.load("EX.DE").let { assertTrue(it.name == "Example AG" && it.error.isNotEmpty()) }
    }

    @Test
    fun aSymbolWithoutAPageAFailureAndAnUnknownOneSayWhy() = runTest {
        assertEquals(NOT_HERE, Web().client().load("^GSPC").error)
        assertTrue("HTTP 500" in Web().client().load("EX.DE").error)
        val index = Web("quoteSummary" to summary("\"price\": {\"quoteType\": \"CURRENCY\"}")).client().load("EX")
        assertEquals(null to NOT_HERE, index.kind to index.error)
    }

    private val coin = "\"price\": {\"quoteType\": \"CRYPTOCURRENCY\", \"currency\": \"USD\", \"regularMarketPrice\": {\"raw\": 0.11}}"

    @Test
    fun aNamesakeCoinIsPassedOverForTheRightOne() = runTest {
        val web = Web(
            "symbols=ARB-USD" to quote("\"regularMarketPrice\": 0.0004"), "symbols=ARB11841-USD" to quote("\"regularMarketPrice\": 0.108"),
            "search" to """{"quotes": [{"symbol": "ARB-USD"}, {"symbol": "ARBX-USD"}, {"symbol": "ARB11841-USD"}]}""", "quoteSummary/ARB11841-USD" to summary(coin),
        )
        assertEquals(Kind.Coin, web.client(0.1082).load("ARB/USDT").kind)
    }

    @Test
    fun noCoinRatherThanAWrongOne() = runTest {
        val c = Web("symbols=ARB-USD" to quote("\"regularMarketPrice\": 0.0004"), "search" to "{}", "quoteSummary" to summary(coin)).client(0.1082).load("ARB/USDT")
        assertTrue(c.kind == null && "ARB" in c.error)
    }

    // -- on the chain --------------------------------------------------------------------------------

    private fun metrics(price: String?, fields: String = "", days: List<Day> = week) =
        "{\"data\": [${days.joinToString { "{\"time\": \"${it}T00:00:00.000000000Z\", \"PriceUSD\": ${price?.let { p -> "\"$p\"" }}$fields}" }}]}"

    @Test
    fun aWeekIsTheAverageOfItsDaysAndTheRunningWeekIsLeftOut() {
        assertEquals(listOf(monday to 3.0), weekly(week.mapIndexed { i, d -> d to i.toDouble() } + (monday.plusDays(7) to 100.0)))
        assertEquals(listOf(monday to 10.0), weekly(week.mapIndexed { i, d -> d to if (i < 4) 10.0 else null }))
    }

    @Test
    fun theNetworkOfACoinAndItsNamesakes() = runTest {
        val web = Web("assets=btc&" to metrics("50000", """, "AdrActCnt": "600000", "FeeTotNtv": "2", "SplyExNtv": "3", "SplyCur": "20", "FlowInExUSD": "5", "FlowOutExUSD": "7""""))
        val found = web.chain.coinMetrics("BTC", 50100.0).filterValues { it.isNotEmpty() }.mapValues { it.value.single().second }
        assertEquals(mapOf("wallets" to 600000.0, "fees" to 100000.0, "to_exchanges" to -2.0, "on_exchanges" to 0.15), found)
        for (price in listOf(30000.0, null)) assertEquals(emptyMap(), web.chain.coinMetrics("BTC", price))
    }

    @Test
    fun aChainKnownUnderAnotherName() = runTest {
        val web = Web("assets=avax&" to metrics("6"), "assets=avaxc&" to metrics(null, ", \"AdrActCnt\": \"36000\""))
        assertEquals(listOf(monday to 36000.0), web.chain.coinMetrics("AVAX", 6.0)["wallets"])
    }

    private val chains = """[{"name": "Ethereum", "tokenSymbol": "ETH", "gecko_id": "ethereum", "tvl": 33e9}, {"name": "Copy", "tokenSymbol": "ETH", "gecko_id": "copy", "tvl": 2e9}]"""

    @Test
    fun aCoinsChainIsItsOwnNotOneItIsTradedOn() = runTest {
        val web = Web(
            "/v2/chains" to chains, "coingecko:ethereum" to """{"coins": {"coingecko:ethereum": {"price": 1600}}}""",
            "overview/dexs/Ethereum" to """{"totalDataChart": [${week.joinToString { "[${stamp(it)}, 1000000000]" }}]}""",
        )
        assertEquals(mapOf("chain_trades" to listOf(monday to 1e9)), web.chain.chain("ETH", 1590.0).filterValues { it.isNotEmpty() })
        assertTrue(web.asked.none { "Copy" in it || "Solana" in it })
        assertEquals(emptyMap(), web.chain.chain("ETH", 3.0))
        assertEquals(emptyMap(), web.chain.chain("PEPE", 1.0))
    }

    @Test
    fun aWrappedCoinShowsTheNetworkOfTheCoinItselfAndOldFiguresAreLeftOut() = runTest {
        val chain = Web("assets=btc&" to metrics("50000", ", \"AdrActCnt\": \"600000\"")).chain
        assertEquals(setOf("wallets"), chain.network("WBTC", 50000.0, Day(2026, 12, 26)).keys)
        assertEquals(emptySet(), chain.network("WBTC", 50000.0, Day(2027, 4, 26)).keys)
    }

    @Test
    fun fundingIsScaledToAYearAlsoForCoinsQuotedByTheThousand() = runTest {
        val rates = List(30) { "{\"fundingTime\": ${(stamp(monday.plusDays(-1)) + it * 28_800) * 1000}, \"fundingRate\": \"0.0001\"}" }.joinToString(prefix = "[", postfix = "]")
        val found = Web("symbol=1000PEPEUSDT" to rates).chain.funding("PEPE").getValue("funding").first()
        assertTrue(found.first == monday && abs(found.second - 0.1095) < 1e-9) // 0.01 % three times a day, 365 days
        assertEquals(emptyMap(), Web().chain.funding("NOPE"))
    }

    @Test
    fun theCompaniesThatHoldACoin() = runTest {
        val web = Web("public_treasury/bitcoin" to """{"total_holdings": 900000, "companies": [{"name": "Big Corp", "country": "US", "total_holdings": 900000, "percentage_of_total_supply": 4.5}, {"name": ""}]}""")
        assertEquals(Owners(900000.0, 1, listOf(Owner("Big Corp", "US", 900000.0, 0.045))), web.chain.owners("BTC"))
        assertEquals(null, web.chain.owners("PEPE"))
    }

    @Test
    fun whatTakesLongerIsAddedAndACompanyHasNone() = runTest {
        val web = Web("assets=btc&" to metrics("50000", ", \"AdrActCnt\": \"600000\""), "chart/GC" to chart)
        val c = web.client().loadMore(Company("BTC/USDT", mapOf("quoteType" to "CRYPTOCURRENCY", "regularMarketPrice" to "50000")))
        assertNotNull(c.network["wallets"])
        assertEquals(setOf("Gold"), c.others.keys)
        val company = Company("EX.DE", mapOf("quoteType" to "EQUITY", "sector" to "Technology"))
        assertEquals(company, web.client().loadMore(company))
    }
}
