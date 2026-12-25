// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.indicators.readTestResource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Parsing Yahoo's quoteSummary and chart events (fixtures: trimmed real AAPL responses of 2026-11-29). */
class FundamentalsTest {
    private val summaryText = readTestResource("data/aapl_summary.json")
    private val chartText = readTestResource("data/aapl_chart.json")
    private val summary = Json.parseToJsonElement(summaryText).jsonObject.getValue("quoteSummary").jsonObject.getValue("result").jsonArray[0].jsonObject
    private val chartEvents = Json.parseToJsonElement(chartText).jsonObject.getValue("chart").jsonObject.getValue("result").jsonArray[0].jsonObject.getValue("events").jsonObject

    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }

    @Test
    fun fundamentalsFollowTheDesktopRules() {
        val f = FundamentalsParser.parseFundamentals(summary)
        assertEquals("Apple Inc.", f.name)
        assertEquals("Technology", f.sector)
        assertEquals("USD", f.currency)
        assertEquals(39.61768, f.pe)
        assertEquals(33.91177, f.forwardPe)
        assertEquals(10.881368, f.ps)
        assertEquals(0.27604, f.profitMargin)
        assertEquals(0.117, f.revenueGrowth)
        assertEquals(1.08 / 358.54, f.dividendYield) // dividend rate over the current price, as parse_info
        assertEquals(5_210_368_901_120.0, f.marketCap)
    }

    @Test
    fun aLossMakingCompanyHasNoPe() {
        val loss = Json.parseToJsonElement("""{"summaryDetail": {"trailingPE": {"raw": -12.0}}}""").jsonObject
        assertEquals(null, FundamentalsParser.parseFundamentals(loss).pe)
        assertFalse(FundamentalsParser.parseFundamentals(Json.parseToJsonElement("{}").jsonObject).hasData)
    }

    @Test
    fun eventsCombineEarningsSplitsAndDividends() {
        val events = FundamentalsParser.combine(FundamentalsParser.parseSummaryEvents(summary), FundamentalsParser.parseChartEvents(chartEvents))
        val earnings = events.filter { it.kind == "earnings" }.map { it.day.toString() }
        assertEquals(listOf("2026-01-29", "2026-04-30", "2026-07-30", "2026-11-02", "2027-01-28"), earnings)
        val splits = events.filter { it.kind == "split" }
        assertEquals(listOf("Split 2:1", "Split 2:1", "Split 2:1", "Split 7:1", "Split 4:1"), splits.map { it.label })
        assertEquals("2020-08-31", splits.last().day.toString())
        val dividends = events.filter { it.kind == "dividend" }
        // the summary's ex-dividend date (2026-11-12) has passed, so the chart lists it with its amount: listed once
        assertEquals(93, dividends.size)
        assertEquals(listOf("Ex-dividend 0.27"), dividends.filter { it.day.toString() == "2026-11-12" }.map { it.label })
        assertTrue(events.zipWithNext().all { (a, b) -> a.day <= b.day })
    }

    @Test
    fun anExDividendDayWithAKnownAmountIsListedOnce() {
        val day = Day(2026, 5, 11)
        val summaryOnly = listOf(CorporateEvent(day, "dividend", "Ex-dividend"))
        val chart = listOf(CorporateEvent(day, "dividend", "Ex-dividend 0.26", 0.26))
        assertEquals(chart, FundamentalsParser.combine(summaryOnly, chart))
    }

    @Test
    fun reverseSplitsAreLabelledAsOnTheDesktop() {
        val events = Json.parseToJsonElement("""{"splits": {"1": {"date": 1600000000, "numerator": 1, "denominator": 10}}}""").jsonObject
        assertEquals("Reverse split 1:10", FundamentalsParser.parseChartEvents(events).single().label)
    }

    @Test
    fun cryptoAndIndicesHaveNoFundamentals() {
        assertFalse(FundamentalsParser.supported("BTC/USDT"))
        assertFalse(FundamentalsParser.supported("KO:PEP"))
        assertFalse(FundamentalsParser.supported("^GSPC"))
        assertTrue(FundamentalsParser.supported("SAP.DE"))
    }

    @Test
    fun theClientGetsACrumbThenCachesTheSnapshotForADay() = runTest {
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            when {
                request.url.host == "fc.yahoo.com" -> respond("", HttpStatusCode.NotFound, headersOf(HttpHeaders.SetCookie, "A3=abc; Domain=.yahoo.com; Path=/"))
                request.url.encodedPath.endsWith("getcrumb") -> {
                    assertEquals("A3=abc", request.headers[HttpHeaders.Cookie])
                    respond("crumb123")
                }
                "quoteSummary" in request.url.encodedPath -> {
                    assertEquals("crumb123", request.url.parameters["crumb"])
                    respond(summaryText, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
                else -> respond(chartText, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val store = MapStore()
        var now = 1_800_000_000_000L
        val client = FundamentalsClient(HttpClient(engine), store, { now })
        val first = client.load("AAPL")
        assertEquals("", first.error)
        assertEquals("Apple Inc.", first.fundamentals.name)
        assertEquals(4, calls)
        now += 3_600_000
        val cached = client.load("AAPL")
        assertEquals(4, calls) // from the cache
        assertEquals(first.fundamentals, cached.fundamentals)
        assertEquals(first.events, cached.events)
        now += FundamentalsClient.CACHE_MILLIS
        client.load("AAPL")
        assertEquals(6, calls) // a day on: fetched again, the session reused
    }

    @Test
    fun aFailedFetchSaysWhyAndKeepsAnOldSnapshot() = runTest {
        val down = HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        val snap = FundamentalsClient(down, MapStore(), { 0L }).load("AAPL")
        assertTrue(snap.error.isNotEmpty())
        assertFalse(snap.fundamentals.hasData)
    }

    /** Yahoo's figures of 2026-12-25: `dividendRate` in the listing's main unit, the trailing rate in the accounts' currency (#418). */
    private fun quoted(currency: String, accounts: String, price: Double, rate: Double?, trailing: Double, trailingYield: Double) = Json.parseToJsonElement(
        """{"price": {"currency": "$currency", "longName": "X"}, "financialData": {"currentPrice": {"raw": $price}, "financialCurrency": "$accounts"},
            "summaryDetail": {"trailingPE": {"raw": 13.9}, ${if (rate == null) "" else """"dividendRate": {"raw": $rate},"""}
            "trailingAnnualDividendRate": {"raw": $trailing}, "trailingAnnualDividendYield": {"raw": $trailingYield}}}""",
    ).jsonObject

    private fun assertDividend(rate: Double, share: Double, summary: kotlinx.serialization.json.JsonObject) {
        val f = FundamentalsParser.parseFundamentals(summary)
        assertEquals(rate, f.dividendRate!!, 1e-9)
        assertEquals(share, f.dividendYield!!, 5e-5)
    }

    @Test
    fun aLondonDividendIsInPence() = assertDividend(156.0, 0.0305, quoted("GBp", "EUR", 5111.0, 1.56, 1.886, 0.0003679)) // ULVR.L

    @Test
    fun aJohannesburgDividendIsInCents() = assertDividend(648.0, 0.0088, quoted("ZAc", "USD", 73551.0, 6.48, 0.0, 0.0)) // NPN.JO

    @Test
    fun aTelAvivDividendIsInAgorot() = assertDividend(290.0, 0.0383, quoted("ILA", "ILS", 7580.0, 2.9, 2.89, 0.000385)) // POLI.TA

    @Test
    fun aDollarDividendIsNotScaled() = assertDividend(2.0, 0.02, quoted("USD", "USD", 100.0, 2.0, 1.9, 0.019))

    @Test
    fun aEuroDividendIsNotScaled() = assertDividend(13.0, 0.026, quoted("EUR", "EUR", 500.0, 13.0, 13.0, 0.026))

    @Test
    fun aListingInWholePoundsIsNotScaled() = assertDividend(2.0, 0.02, quoted("GBP", "GBP", 100.0, 2.0, 1.9, 0.019))

    @Test
    fun theTrailingRateStandsInForAMissingOneInTheSameCurrency() =
        assertDividend(289.0, 0.0381, quoted("ILA", "ILS", 7580.0, null, 2.89, 0.000385))

    @Test
    fun aTrailingRateInAnotherCurrencyIsNotUsed() {
        val f = FundamentalsParser.parseFundamentals(quoted("GBp", "EUR", 5111.0, null, 1.886, 0.0003679)) // euros against pence
        assertEquals(listOf(null, null, null), listOf(f.dividendRate, f.trailingDividendRate, f.dividendYield))
    }

    /** A snapshot of an hour ago as it was stored before the fix, read while Yahoo is down. */
    private suspend fun cachedBeforeTheFix(currency: String): Snapshot {
        val store = MapStore()
        store.put(FundamentalsClient.KEY + "X", """{"f":{"name":"X","sector":"","currency":"$currency","quoteType":"EQUITY","pe":13.9,"dividendYield":0.000305,"dividendRate":1.56,"trailingDividendRate":1.886},"e":[],"t":"1799996400000"}""")
        return FundamentalsClient(HttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) }), store, { 1_800_000_000_000L }).load("X")
    }

    @Test
    fun aPenceDividendCachedBeforeTheFixIsUnknownAndAskedForAgain() = runTest {
        val s = cachedBeforeTheFix("GBp")
        assertTrue(s.error.isNotEmpty(), "Yahoo was not asked")
        assertEquals(listOf(null, null, null), s.fundamentals.let { listOf(it.dividendRate, it.trailingDividendRate, it.dividendYield) })
    }

    @Test
    fun theOtherFiguresOfAnOldPenceSnapshotAreKept() = runTest { assertEquals(13.9, cachedBeforeTheFix("GBp").fundamentals.pe) }

    @Test
    fun aDollarDividendCachedBeforeTheFixIsStillUsed() = runTest {
        val s = cachedBeforeTheFix("USD")
        assertEquals("" to 1.56, s.error to s.fundamentals.dividendRate)
    }

    @Test
    fun aPenceDividendCachedNowIsNotFetchedAgain() = runTest {
        val pence = """{"quoteSummary":{"result":[${quoted("GBp", "EUR", 5111.0, 1.56, 1.886, 0.0003679)}]}}"""
        var summaries = 0
        val http = HttpClient(MockEngine { request ->
            when {
                request.url.host == "fc.yahoo.com" -> respond("", headers = headersOf(HttpHeaders.SetCookie, "A3=abc"))
                request.url.encodedPath.endsWith("getcrumb") -> respond("crumb")
                "quoteSummary" in request.url.encodedPath -> { summaries++; respond(pence) }
                else -> respond("{}")
            }
        })
        val client = FundamentalsClient(http, MapStore(), { 1000L })
        client.load("ULVR.L")
        assertEquals(156.0, client.load("ULVR.L").fundamentals.dividendRate!!, 1e-9)
        assertEquals(1, summaries)
    }
}
