// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A fund's largest holdings from Yahoo (#421), kept a week. */
class FundHoldingsTest {
    private val day = 24 * 3_600_000L
    private val apple = """{"symbol": "AAPL", "holdingName": "Apple Inc", "holdingPercent": {"raw": 0.05}}"""

    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }

    private inner class Yahoo(var status: HttpStatusCode = HttpStatusCode.OK, var holdings: String = apple) {
        var asked = 0
        var clock = 100 * day
        val client = FundamentalsClient(HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("getcrumb") -> respond("crumb")
                "quoteSummary" in path -> {
                    asked++
                    respond("""{"quoteSummary": {"result": [{"topHoldings": {"holdings": [$holdings]}}]}}""", status)
                }
                else -> respond("", headers = headersOf(HttpHeaders.SetCookie, "A=1; path=/"))
            }
        }), MapStore(), { clock })
    }

    @Test
    fun aFundListsItsLargestHoldings() = runTest {
        assertEquals(listOf(FundHolding("AAPL", "Apple Inc", 0.05)), Yahoo().client.fund("WORLD")?.holdings)
    }

    @Test
    fun entriesWithoutAWeightOrANameAreSkipped() = runTest {
        val bad = """{"symbol": "X", "holdingName": "No weight"}, {"holdingPercent": {"raw": 0.1}}, {"symbol": "Y", "holdingPercent": {"raw": 0}}"""
        assertEquals(listOf("AAPL"), Yahoo(holdings = "$bad, $apple").client.fund("WORLD")?.holdings?.map { it.symbol })
    }

    @Test
    fun aFundYahooListsNothingForIsEmptyNotFailed() = runTest {
        assertEquals(emptyList(), Yahoo(HttpStatusCode.NotFound).client.fund("GOLD")?.holdings)
    }

    @Test
    fun aFailedRequestWithoutKeptHoldingsIsNull() = runTest {
        assertNull(Yahoo(HttpStatusCode.InternalServerError).client.fund("WORLD"))
    }

    @Test
    fun holdingsAreAskedForAgainOnlyAfterAWeek() = runTest {
        val y = Yahoo()
        y.client.fund("WORLD")
        y.clock += 6 * day
        y.client.fund("WORLD")
        assertEquals(1, y.asked)
        y.clock += 2 * day
        y.client.fund("WORLD")
        assertEquals(2, y.asked)
    }

    @Test
    fun oldHoldingsAreBetterThanNoneWhenYahooFails() = runTest {
        val y = Yahoo()
        y.client.fund("WORLD")
        y.clock += 30 * day
        y.status = HttpStatusCode.InternalServerError
        assertEquals(listOf("AAPL"), y.client.fund("WORLD")?.holdings?.map { it.symbol })
    }
}
