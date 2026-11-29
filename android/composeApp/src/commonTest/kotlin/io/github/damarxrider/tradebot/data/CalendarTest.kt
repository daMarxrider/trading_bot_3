// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The economic calendar and the fundamentals formats against `resources/data/calendar.json` (desktop values). */
class CalendarTest {
    private val golden = parseJson(readTestResource("data/calendar.json")).obj()

    private fun events(key: String): List<Map<String, Any?>> = golden.getValue(key).list().map { it.obj() }

    private fun assertEvents(expected: List<Map<String, Any?>>, actual: List<EconEvent>) {
        assertEquals(expected.size, actual.size, "count")
        expected.zip(actual).forEach { (e, a) ->
            assertEquals((e["time"] as Double).toLong(), a.time, "time of ${e["title"]}")
            assertEquals(e["title"], a.title)
            assertEquals(e["country"], a.country)
            assertEquals(e["impact"], a.impact)
            assertEquals(e["kind"], a.kind)
            assertEquals(e["forecast"], a.forecast)
            assertEquals(e["previous"], a.previous)
            assertEquals(e["approx"], a.approx)
            assertEquals(e["describe"], a.describe())
        }
    }

    @Test
    fun releasesAreClassifiedAsOnTheDesktop() {
        golden.getValue("classify").obj().forEach { (title, kind) -> assertEquals(kind, Economic.classify(title), title) }
    }

    @Test
    fun jobsReportDaysMatchTheDesktopRule() {
        golden.getValue("jobs").obj().forEach { (month, day) ->
            val (y, m) = month.split('-').map { it.toInt() }
            assertEquals(day, Economic.jobsReportDay(y, m).toString(), month)
        }
    }

    @Test
    fun theScheduleOf2026MatchesTheDesktop() =
        assertEvents(events("scheduled_2026"), Economic.scheduled(Day(2026, 1, 1), Day(2026, 12, 31)))

    @Test
    fun theFeedParsesAsOnTheDesktop() {
        val feed = Json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), Json.parseToJsonElement(readTestResource("data/calendar.json")).jsonObject.getValue("feed"))
        assertEvents(events("parsed"), Economic.parseFeed(feed))
    }

    @Test
    fun aBrokenFeedGivesNoEvents() {
        assertTrue(Economic.parseFeed("<html>").isEmpty())
        assertTrue(Economic.parseFeed("{}").isEmpty())
    }

    @Test
    fun mergeKeepsTheFeedsEntryOverTheScheduledOneAndFiltersImpact() {
        val fomc = Economic.scheduled(Day(2026, 1, 28), Day(2026, 1, 28)).single()
        val fromFeed = EconEvent(fomc.time + 60_000, "Federal Funds Rate", "USD", "high", "rates")
        val minor = EconEvent(fomc.time + 3_600_000, "Retail Sales", "USD", "low", "other")
        val merged = Economic.merge(listOf(fromFeed, minor), fomc.time - 86_400_000, fomc.time + 86_400_000, "high")
        assertEquals(listOf(fromFeed), merged)
    }

    @Test
    fun theCalendarUsesItsCacheWithinTheHour() = runTest {
        // the cache alone (no network in the test): events read back, the schedule added
        val store = object : KeyValueStore {
            val map = mutableMapOf<String, String>()
            override fun get(key: String) = map[key]
            override fun put(key: String, value: String) { map[key] = value }
        }
        val cached = EconEvent(1_790_000_000_000, "CPI m/m", "USD", "high", "cpi", "0.3%", "0.2%")
        store.put(EconCalendar.KEY_EVENTS, """[{"time":"${cached.time}","title":"CPI m/m","country":"USD","impact":"high","kind":"cpi","forecast":"0.3%","previous":"0.2%"}]""")
        store.put(EconCalendar.KEY_FETCHED, "1790000000000")
        val calendar = EconCalendar(HttpClient(MockEngine { error("no fetch within the hour") }), store) { 1_790_000_000_000 + 60_000 }
        assertEquals(listOf(cached), calendar.load(cached.time - 1, cached.time + 1, "high"))
    }

    @Test
    fun aFailedFetchKeepsTheCache() = runTest {
        val store = object : KeyValueStore {
            val map = mutableMapOf<String, String>()
            override fun get(key: String) = map[key]
            override fun put(key: String, value: String) { map[key] = value }
        }
        val cached = EconEvent(1_790_000_000_000, "CPI m/m", "USD", "high", "cpi")
        store.put(EconCalendar.KEY_EVENTS, """[{"time":"${cached.time}","title":"CPI m/m","country":"USD","impact":"high","kind":"cpi","forecast":"","previous":""}]""")
        val down = HttpClient(MockEngine { respondError(HttpStatusCode.ServiceUnavailable) })
        val calendar = EconCalendar(down, store) { 1_800_000_000_000 } // over an hour since the last fetch
        assertEquals(listOf(cached), calendar.load(cached.time - 1, cached.time + 1, "high"))
        assertEquals(null, store.get(EconCalendar.KEY_FETCHED)) // not marked as fetched: the next load asks again
    }

    @Test
    fun numbersFormatLikePython() {
        golden.getValue("g").obj().forEach { (v, s) -> assertEquals(s, FundamentalsParser.formatG(v.toDouble()), "{:g} of $v") }
        golden.getValue("g4").obj().forEach { (v, s) -> assertEquals(s, FundamentalsParser.formatG(v.toDouble(), 4), "{:.4g} of $v") }
    }

    @Test
    fun fieldValuesFormatLikeTheDesktop() {
        val kinds = mapOf("pe" to "ratio", "profit_margin" to "pct", "revenue_growth" to "pct", "market_cap" to "money", "dividend_yield" to "pct")
        golden.getValue("values").list().forEach { row ->
            val (name, v, s) = row.list()
            assertEquals(s, FundamentalsParser.format(kinds.getValue(name as String), v as Double?), "$name $v")
        }
    }
}
