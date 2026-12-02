// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.KeyValueStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SettledClosesTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun keys() = map.keys.toSet()
        override fun remove(key: String) { map.remove(key) }
    }

    private val day = SettledCloses.DAY_MS
    private val now = 100 * day + 3_600_000L

    private fun bar(d: Int, close: Double) = Candle(d * day, close, close, close, close, 0.0)

    /** Serves [bars] as the full history and, for a top-up, the bars of the last `days`; counts what was asked. */
    private class Market(var bars: List<Candle>, val today: Long) : MarketData {
        val asked = mutableListOf<String>()
        override suspend fun candles(symbol: String, timeframe: Timeframe) = bars
        override suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> { asked += "history"; return this.bars }
        override suspend fun recent(symbol: String, days: Int): List<Candle> { asked += "recent $days"; return bars.filter { it.time >= today - days * SettledCloses.DAY_MS } }
        override suspend fun quotes(symbols: List<String>) = emptyMap<String, Quote>()
        override suspend fun orderBook(symbol: String, levels: Int) = throw DepthUnavailableException(symbol)
        override suspend fun search(query: String) = emptyList<SymbolInfo>()
    }

    @Test
    fun theSecondLoadAsksOnlyForTheDaysSinceTheLastKeptOne() = runTest {
        val store = MapStore()
        val cache = SettledCloses(store) { now }
        val market = Market((1..99).map { bar(it, 10.0 + it) }, now)
        assertEquals(99, cache.load("ABC.F", 1500, market).size)
        assertEquals(listOf("history"), market.asked)
        market.bars = market.bars + bar(100, 200.0)
        val second = cache.load("ABC.F", 1500, market).also { market.asked.clear() }.let { cache.load("ABC.F", 1500, market) }
        assertEquals(100, second.size)
        assertEquals(1, market.asked.size)
        assertEquals(true, market.asked.single().startsWith("recent"), "no full download: ${market.asked}")
    }

    @Test
    fun nothingIsWrittenWhenNoDayHasSettled() = runTest {
        val store = object : KeyValueStore {
            val map = mutableMapOf<String, String>()
            var puts = 0
            override fun get(key: String) = map[key]
            override fun put(key: String, value: String) { puts++; map[key] = value }
        }
        val cache = SettledCloses(store) { now }
        val market = Market((1..99).map { bar(it, 10.0 + it) }, now)
        cache.load("ABC.F", 1500, market)
        cache.load("ABC.F", 1500, market)
        assertEquals(1, store.puts, "the second load found no newly settled day")
    }

    @Test
    fun aDayTooYoungToBeFinalIsNotKept() = runTest {
        val store = MapStore()
        val market = Market(listOf(bar(98, 1.0), bar(99, 2.0), bar(100, 3.0)), now)
        SettledCloses(store) { now }.load("ABC.F", 1500, market)
        val kept = store.get("hist.ABC.F").orEmpty().split(';').map { it.substringBefore(',').toLong() / 86_400L }
        assertEquals(listOf(98L), kept, "only days two or more old are settled")
    }

    @Test
    fun aRestatedHistoryAfterASplitIsLoadedInFull() = runTest {
        val store = MapStore()
        val cache = SettledCloses(store) { now }
        val market = Market((1..99).map { bar(it, 100.0) }, now)
        cache.load("ABC.F", 1500, market)
        market.bars = (1..99).map { bar(it, 50.0) } // a 2:1 split halves the old closes
        market.asked.clear()
        val out = cache.load("ABC.F", 1500, market)
        assertEquals(listOf(true, false), listOf("history" in market.asked, out.any { it.second == 100.0 }))
    }

    @Test
    fun namesAreKeptFor30DaysAndAMissIsNotKept() = runTest {
        val store = MapStore()
        var time = 1_000L
        var calls = 0
        val lookup = persistedNames(store, { time }) { s -> calls++; if (s == "XNAS.F") "Example ETF" else null }
        assertEquals("Example ETF", lookup("XNAS.F"))
        assertEquals("Example ETF", lookup("XNAS.F"))
        assertEquals(1, calls)
        assertNull(lookup("NOPE.F"))
        assertNull(store.get("name.NOPE.F"))
        time += NAME_MAX_AGE_MS + 1
        lookup("XNAS.F")
        assertEquals(3, calls, "a name older than 30 days is looked up again")
    }
}
