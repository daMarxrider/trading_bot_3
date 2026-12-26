// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.start

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.account.AssetClass
import io.github.damarxrider.tradebot.account.DividendInfo
import io.github.damarxrider.tradebot.account.Holding
import io.github.damarxrider.tradebot.account.PortfolioSummary
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where the Start page's figures come from and how they are kept (#440), offline. */
class StartClientTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private val store = MapStore()
    private var clock = 1_000_000_000L
    private var down: (String) -> Boolean = { false }
    private var requests = 0
    private val lock = Mutex() // several requests come at once

    /** Every symbol asked for costs 110 after 100, but those in [unknown]. */
    private var unknown = setOf("^BVSP")
    private val http = HttpClient(MockEngine { request ->
        val url = request.url.toString()
        lock.withLock { requests++ }
        val p = request.url.parameters
        if (down(url)) respond("", HttpStatusCode.InternalServerError) else respond(
            when {
                "spark" in url -> {
                    val asked = p["symbols"]!!.split(",")
                    assertTrue(asked.size <= 20, "more is refused")
                    asked.filter { it !in unknown }.joinToString(",", """{"spark": {"result": [""", "]}}") {
                        """{"symbol": "$it", "response": [{"meta": {"regularMarketPrice": 110, "regularMarketChangePercent": 10}, "indicators": {"quote": [{"close": [100, 110]}]}}]}"""
                    }
                }
                "saved" in url -> """{"finance": {"result": [{"quotes": [
                    {"symbol": "BIG", "shortName": "Big Corp ", "regularMarketPrice": 5, "regularMarketChangePercent": ${if ("gainers" in url) 4 else -4}, "marketCap": 2e10},
                    {"symbol": "TINY", "regularMarketPrice": 5, "regularMarketChangePercent": 90, "marketCap": 9e8}, {"symbol": "NOCAP", "regularMarketPrice": 5, "regularMarketChangePercent": 50}]}]}}"""
                // the 24 hours of the phone's other quotes: the watchlist on the same page must not disagree
                "ticker/24hr" in url -> """[{"symbol": "BTCUSDT", "lastPrice": "50000.0", "priceChangePercent": "3.0"}, {"symbol": "ADAUSDT", "lastPrice": "0.5", "priceChangePercent": "-2.0"}, {"symbol": "JUNKUSDT", "lastPrice": "1", "priceChangePercent": "80"}]"""
                else -> error("unexpected request: $url")
            },
        )
    })
    private val client = StartClient(http, store) { clock }

    @Test
    fun everythingFromTheSources() = runTest {
        val o = client.load()
        assertEquals("", o.error)
        assertEquals(PLACES.size - 1, o.places().size) // one symbol the source doesn't know
        assertEquals("Stock prices rose everywhere", headline(o))
        assertEquals(listOf("BIG" to 0.04, "BIG" to -0.04), o.movers.getValue(Movers.Stocks).map { it.symbol to it.change })
        assertEquals("Big Corp", o.movers.getValue(Movers.Stocks).first().name)
        assertEquals(listOf("BTC/USDT", "ADA/USDT"), o.movers.getValue(Movers.Coins).map { it.symbol })
    }

    @Test
    fun aCoinHasThePriceOfTheExchangeAndTheLineOfTheOtherSource() = runTest {
        val o = client.load()
        val btc = o.quotes.getValue("BTC-USD")
        assertEquals(MarketQuote("BTC-USD", "Bitcoin", 50000.0, 0.03, points = listOf(100.0, 110.0)), btc)
        assertEquals("BTC/USDT", btc.charted)
        assertEquals(110.0, o.quotes.getValue("ETH-USD").price) // not in the exchange's answer: the other source's stays
    }

    @Test
    fun aBrokenListOfMoversLeavesThePrices() = runTest {
        down = { "spark" !in it }
        val o = client.load()
        assertEquals(setOf(Movers.Funds), o.movers.keys)
        assertEquals("" to PLACES.size - 1, o.error to o.places().size)
    }

    @Test
    fun oneFailedBatchDoesNotTakeTheOthersWithIt() = runTest {
        down = { "spark" in it && "GSPC" in it }
        val o = client.load()
        assertEquals("", o.error)
        assertTrue("^GSPC" !in o.quotes && "SLV" in o.quotes)
    }

    @Test
    fun offlineTheLastFiguresStayAndSayWhy() = runTest {
        val first = client.load()
        clock += 1000
        down = { true }
        val later = StartClient(http, store) { clock }.load()
        assertEquals(first.quotes to first.fetched, later.quotes to later.fetched)
        assertEquals(first.movers, later.movers)
        assertTrue("500" in later.error, later.error)
    }

    @Test
    fun offlineTheFirstTimeThereIsOnlyTheReason() = runTest {
        down = { true }
        val o = client.load()
        assertTrue(o.quotes.isEmpty() && o.error.isNotEmpty())
        assertNull(client.stored()) // nothing worth keeping
    }

    @Test
    fun whatASourceLeftOutStaysFromBefore() = runTest {
        client.load()
        unknown = setOf("^GSPC")
        val o = client.load()
        assertTrue("^GSPC" in o.quotes && "^BVSP" in o.quotes)
    }

    @Test
    fun anUnreadableKeptAnswerIsIgnored() {
        for (text in listOf("", "[]", "{}", "not json", """{"fetched": 1, "quotes": [{}], "movers": {}}""", """{"fetched": 1, "quotes": [], "movers": {"Bonds": []}}""")) {
            store.put(StartClient.KEY, text)
            assertNull(client.stored(), text)
        }
    }

    @Test
    fun thePageAsksAgainOnlyAfterTwoMinutes() = runTest {
        val state = StartState(client, store) { clock }
        state.refresh()
        val asked = requests
        clock += 60_000
        state.refresh()
        assertEquals(asked, requests)
        clock += 61_000
        state.refresh()
        assertTrue(requests > asked)
    }

    private fun holding(value: Double, change: Double?) = Holding("A", 1.0, value, null, DividendInfo(), AssetClass.Stock, changePercent = change)

    @Test
    fun thePortfoliosWorthIsThereAgainAfterARestart() {
        StartState(client, store) { clock }.follow(PortfolioSummary(listOf(holding(110.0, 10.0))), "EUR")
        val again = StartState(client, store) { clock }.worth!!
        assertEquals(110.0 to "EUR", again.value to again.currency)
        assertEquals(10.0, again.percent!!, 1e-9)
    }

    @Test
    fun anEmptiedPortfolioLeavesThePage() {
        val state = StartState(client, store) { clock }
        state.follow(PortfolioSummary(listOf(holding(110.0, null))), "EUR")
        assertNull(state.worth!!.percent)
        state.follow(PortfolioSummary(emptyList()), "EUR")
        assertNull(state.worth)
        assertNull(StartState(client, store) { clock }.worth)
        assertNull(StartState.readWorth("broken"))
    }
}
