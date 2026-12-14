// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.data.BinanceClient
import io.github.damarxrider.tradebot.data.CachedMarketData
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.PublicMarketData
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.data.YahooClient
import io.github.damarxrider.tradebot.data.mergeLatest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

private const val HOUR = 3_600_000L

/** A Monday, 00:00 UTC: whole hours, days and weeks line up with it. */
private const val START = 1_699_833_600_000L

private fun bar(i: Int, close: Double = 100.0 + i, step: Long = HOUR) = Candle(START + i * step, close, close + 1, close - 1, close, 10.0)

/**
 * Answers [MarketData.candles] with [history] and [MarketData.latest] with the last two bars of [now]; counts both
 * (and every full load as "symbol timeframe" in [asked]). While [failing] every call throws.
 */
private class CountingMarket(var history: Map<String, List<Candle>>, var now: Map<String, List<Candle>> = history) : MarketData {
    val full = mutableListOf<String>()
    val latest = mutableListOf<String>()
    val asked = mutableListOf<String>()
    var failing = false

    override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> {
        if (failing) throw MarketDataException("offline")
        asked += "$symbol ${timeframe.label}"
        return history.getValue(symbol).also { full += symbol }
    }
    override suspend fun latest(symbol: String, timeframe: Timeframe): List<Candle> {
        if (failing) throw MarketDataException("offline")
        return now.getValue(symbol).takeLast(2).also { latest += symbol }
    }
    override suspend fun quotes(symbols: List<String>): Map<String, Quote> = emptyMap()
    override suspend fun orderBook(symbol: String, levels: Int): OrderBook = error("unused")
    override suspend fun search(query: String): List<SymbolInfo> = emptyList()
}

/** Runs [block] for [millis] of virtual time, then cancels it. */
private fun TestScope.runFor(millis: Long, block: suspend () -> Unit) {
    val job = launch { block() }
    advanceTimeBy(millis)
    runCurrent()
    job.cancel()
}

/** A Yahoo chart answer with [bars]. */
private fun yahooJson(bars: List<Candle>): String {
    fun col(f: (Candle) -> Double) = bars.joinToString(",") { f(it).toString() }
    return """{"chart":{"result":[{"meta":{},"timestamp":[${bars.joinToString(",") { (it.time / 1000).toString() }}],
        "indicators":{"quote":[{"open":[${col { it.open }}],"high":[${col { it.high }}],"low":[${col { it.low }}],
        "close":[${col { it.close }}],"volume":[${col { it.volume }}]}]}}],"error":null}}"""
}

class CandleFeedTest {
    @Test
    fun aStockChartDownloadsItsHistoryOnceThenOnlyTheLastDays() = runTest {
        // the app's real stack over a fake Yahoo: 60 s of an hourly chart outside Live mode (#360)
        val history = (0 until 1000).map { bar(it) }
        val ranges = mutableListOf<String?>()
        val engine = MockEngine(
            MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler) // requests run in virtual time
                addHandler { request ->
                    val range = request.url.parameters["range"]
                    ranges += range
                    respond(yahooJson(if (range == "5d") history.takeLast(5) else history), headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            },
        )
        val http = HttpClient(engine)
        val market = CachedMarketData(PublicMarketData(BinanceClient(http), YahooClient(http)), clock = { testScheduler.currentTime }, work = EmptyCoroutineContext)
        var shown = emptyList<Candle>()
        var shows = 0
        runFor(60_000) {
            followCandles(market, "AAPL", Timeframe.H1, null, null, live = false, initial = emptyList(), show = { shown = it; shows++ }, fail = {})
        }
        assertEquals(listOf<String?>("6mo", "5d", "5d", "5d"), ranges) // one full download at 0 s, then the newest bars at 20, 40 and 60 s
        assertEquals(history, shown)
        assertEquals(1, shows) // nothing new came, so the chart wasn't handed a new list
    }

    @Test
    fun yahoosLiveRowStampedWithTheLastTradeBecomesItsBar() = runTest {
        // Yahoo stamps the forming bar with its last trade (23:30:45, then 23:31:10): each refresh must update that
        // one bar, and once it closes the next one starts, without a stray candle in between
        var rows = emptyList<Candle>()
        val engine = MockEngine(
            MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { respond(yahooJson(rows), headers = headersOf(HttpHeaders.ContentType, "application/json")) }
            },
        )
        val http = HttpClient(engine)
        val market = CachedMarketData(PublicMarketData(BinanceClient(http), YahooClient(http)), clock = { testScheduler.currentTime }, work = EmptyCoroutineContext)
        val closed = (0 until 100).map { bar(it) }
        fun live(i: Int, offset: Long, close: Double) = bar(i, close).copy(time = START + i * HOUR + offset)
        rows = closed + live(100, 30 * 60_000L + 45_000L, close = 1.0)
        var shown = emptyList<Candle>()
        val job = launch {
            followCandles(market, "GC=F", Timeframe.H1, null, null, live = false, initial = emptyList(), show = { shown = it }, fail = {})
        }
        runCurrent()
        assertEquals(bar(100, 1.0), shown.last())
        rows = closed.takeLast(5) + live(100, 31 * 60_000L + 10_000L, close = 2.0)
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(101, shown.size)
        assertEquals(bar(100, 2.0), shown.last())
        rows = closed.takeLast(4) + bar(100, 3.0) + live(101, 5_000L, close = 4.0)
        advanceTimeBy(20_000)
        runCurrent()
        job.cancel()
        assertEquals((0..101).map { START + it * HOUR }, shown.map { it.time })
        assertEquals(listOf(3.0, 4.0), shown.takeLast(2).map { it.close })
    }

    @Test
    fun aWeeklyLiveRowOnFridayUpdatesTheWeek() {
        val weeks = (0 until 10).map { bar(it, step = 7 * 24 * HOUR) }
        val friday = bar(9, close = 50.0).copy(time = weeks.last().time + 4 * 24 * HOUR + 21 * HOUR + 1_000L)
        val merged = mergeLatest(weeks, listOf(friday), Timeframe.W1)
        assertEquals(weeks.map { it.time }, merged.map { it.time })
        assertEquals(50.0, merged.last().close)
    }

    @Test
    fun aDayStampedAtMidnightUpdatesTheSameDayStampedAtTheOpen() {
        // EODHD stamps days at 00:00, Yahoo at the open (13:30 UTC for New York)
        val days = (0 until 10).map { bar(it, step = 24 * HOUR).let { c -> c.copy(time = c.time + 13 * HOUR + 30 * 60_000L) } }
        val midnight = bar(9, close = 77.0, step = 24 * HOUR)
        val merged = mergeLatest(days, listOf(midnight), Timeframe.D1)
        assertEquals(10, merged.size)
        assertEquals(77.0, merged.last().close)
    }

    @Test
    fun newestBarsThatDontReachBackLoadTheWholeHistoryAgain() = runTest {
        // the screen was off for longer than the newest bars span: merging would leave a hole that never heals
        val history = (0 until 50).map { bar(it) }
        val market = CountingMarket(mapOf("BTC/USDT" to history))
        var shown = emptyList<Candle>()
        val job = launch {
            followCandles(market, "BTC/USDT", Timeframe.H1, null, null, live = false, initial = emptyList(), show = { shown = it }, fail = {})
        }
        runCurrent()
        val later = history + (50 until 63).map { bar(it) }
        market.history = mapOf("BTC/USDT" to later)
        market.now = mapOf("BTC/USDT" to later) // latest: bars 61 and 62 only
        advanceTimeBy(20_000)
        runCurrent()
        job.cancel()
        assertEquals(listOf("BTC/USDT", "BTC/USDT"), market.full)
        assertEquals(later, shown)
    }

    @Test
    fun daysFromASourceStampingAnotherHourLoadTheWholeHistory() = runTest {
        // Xetra: the history from Yahoo (08:00 UTC, the open), the newest days from EODHD (23:00 UTC the day before)
        val yahoo = (0 until 30).map { bar(it, step = 24 * HOUR).let { c -> c.copy(time = c.time + 8 * HOUR) } }
        val eodhd = (0 until 31).map { bar(it, step = 24 * HOUR).let { c -> c.copy(time = c.time - HOUR) } }
        val market = CountingMarket(mapOf("SAP.DE" to yahoo), now = mapOf("SAP.DE" to eodhd))
        var shown = emptyList<Candle>()
        val job = launch {
            followCandles(market, "SAP.DE", Timeframe.D1, null, null, live = false, initial = emptyList(), show = { shown = it }, fail = {})
        }
        runCurrent()
        market.history = mapOf("SAP.DE" to eodhd)
        advanceTimeBy(2 * 60_000L)
        runCurrent()
        job.cancel()
        assertEquals(eodhd, shown) // loaded again in full, not days of both stamps mixed
        assertEquals(2, market.full.size)
    }

    @Test
    fun comparedSymbolsReloadAfterAHoleToo() = runTest {
        val x = (0 until 20).map { bar(it) }
        val market = CountingMarket(mapOf("X" to x))
        var shown = emptyMap<String, List<Candle>>()
        val job = launch { followCompared(market, listOf("X"), Timeframe.H1, initial = emptyMap(), show = { got, _ -> shown = got }) }
        runCurrent()
        val later = x + (20 until 30).map { bar(it) }
        market.history = mapOf("X" to later)
        market.now = mapOf("X" to later)
        advanceTimeBy(20_000)
        runCurrent()
        job.cancel()
        assertEquals(listOf("X", "X"), market.full)
        assertEquals(later, shown["X"])
    }

    @Test
    fun aFailedFirstLoadIsRetriedSoonAndRecovers() = runTest {
        // a daily chart refreshes every 2 min, but one that shows nothing yet tries again after 20 s
        val days = (0 until 30).map { bar(it, step = 24 * HOUR) }
        val market = CountingMarket(mapOf("SAP.DE" to days)).apply { failing = true }
        val errors = mutableListOf<String?>()
        var shown = emptyList<Candle>()
        val job = launch {
            followCandles(market, "SAP.DE", Timeframe.D1, null, null, live = false, initial = emptyList(), show = { shown = it }, fail = { errors += it })
        }
        runCurrent()
        assertEquals(listOf<String?>("offline"), errors)
        market.failing = false
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(days, shown)
        assertEquals(null, errors.last())
        advanceTimeBy(60_000)
        runCurrent()
        job.cancel()
        assertEquals(0, market.latest.size) // back to the daily pace: the next refresh is 2 min after the recovery
    }

    @Test
    fun aFailedRefreshKeepsTheCandlesAndTheNextOneCatchesUp() = runTest {
        val history = (0 until 50).map { bar(it) }
        val market = CountingMarket(mapOf("AAPL" to history))
        val errors = mutableListOf<String?>()
        var shown = emptyList<Candle>()
        val job = launch {
            followCandles(market, "AAPL", Timeframe.H1, null, null, live = false, initial = emptyList(), show = { shown = it }, fail = { errors += it })
        }
        runCurrent()
        market.failing = true
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(history, shown)
        assertEquals("offline", errors.last())
        market.failing = false
        market.now = mapOf("AAPL" to history + bar(50))
        advanceTimeBy(20_000)
        runCurrent()
        job.cancel()
        assertEquals(history + bar(50), shown)
        assertEquals(null, errors.last())
        assertEquals(1, market.full.size)
    }

    @Test
    fun aRatioWithoutCommonTimesSaysSoAndLoadsAgain() = runTest {
        val a = (0 until 10).map { bar(it) }
        val b = (20 until 30).map { bar(it) }
        val market = CountingMarket(mapOf("A" to a, "B" to b))
        val errors = mutableListOf<String?>()
        runFor(20_000) {
            followCandles(market, "A", Timeframe.H1, "B", null, live = false, initial = emptyList(), show = {}, fail = { errors += it })
        }
        assertEquals(listOf<String?>("A and B have no candle times in common", "A and B have no candle times in common"), errors)
        assertEquals(4, market.full.size) // both legs in full each time: nothing usable was kept
        assertEquals(0, market.latest.size)
    }

    @Test
    fun anotherSymbolOrTimeframeStartsWithAFullLoad() = runTest {
        // the chart restarts the feed with nothing shown when the symbol or the timeframe changes
        val market = CountingMarket(mapOf("A" to (0 until 10).map { bar(it) }, "B" to (0 until 10).map { bar(it) }))
        for ((s, tf) in listOf("A" to Timeframe.H1, "B" to Timeframe.H1, "B" to Timeframe.D1)) {
            runFor(0) { followCandles(market, s, tf, null, null, live = false, initial = emptyList(), show = {}, fail = {}) }
        }
        assertEquals(listOf("A 1h", "B 1h", "B 1D"), market.asked)
        assertEquals(0, market.latest.size)
    }

    @Test
    fun latestAsksYahooForAShortRange() {
        assertEquals("5d", PublicMarketData.latestRange(Timeframe.D1))
        assertEquals("5d", PublicMarketData.latestRange(Timeframe.H4))
        assertEquals("1d", PublicMarketData.latestRange(Timeframe.M1))
        assertEquals("1mo", PublicMarketData.latestRange(Timeframe.W1))
    }

    @Test
    fun aNewOrChangedBarIsMergedAndShown() = runTest {
        val history = (0 until 50).map { bar(it) }
        val market = CountingMarket(mapOf("AAPL" to history))
        val seen = mutableListOf<List<Candle>>()
        val job = launch {
            followCandles(market, "AAPL", Timeframe.H1, null, null, live = false, initial = emptyList(), show = { seen += it }, fail = {})
        }
        runCurrent()
        market.now = mapOf("AAPL" to history.dropLast(1) + bar(49, close = 120.0) + bar(50))
        advanceTimeBy(20_000)
        runCurrent()
        job.cancel()
        assertEquals(2, seen.size)
        assertEquals(history.dropLast(1) + bar(49, close = 120.0) + bar(50), seen.last())
        assertEquals(listOf("AAPL"), market.full)
    }

    @Test
    fun whatTheChartAlreadyShowsIsNotDownloadedAgain() = runTest {
        // switching Live mode on keeps the candles: the restarted feed only asks for the newest
        val history = (0 until 50).map { bar(it) }
        val market = CountingMarket(mapOf("BTC/USDT" to history))
        runFor(9_000) {
            followCandles(market, "BTC/USDT", Timeframe.H1, null, null, live = true, initial = history, show = {}, fail = {})
        }
        assertEquals(emptyList<String>(), market.full)
        assertEquals(4, market.latest.size) // 0, 3, 6 and 9 s
    }

    @Test
    fun aDailyChartRefreshesEveryTwoMinutes() = runTest {
        val days = (0 until 300).map { bar(it, step = 86_400_000L) }
        val market = CountingMarket(mapOf("SAP.DE" to days))
        runFor(10 * 60_000) {
            followCandles(market, "SAP.DE", Timeframe.D1, null, null, live = false, initial = emptyList(), show = {}, fail = {})
        }
        assertEquals(1, market.full.size)
        assertEquals(5, market.latest.size)
    }

    @Test
    fun aRatioChartMergesTheNewestBarsOfBothLegs() = runTest {
        val a = (0 until 30).map { bar(it, close = 200.0) }
        val b = (0 until 30).map { bar(it, close = 100.0) }
        val market = CountingMarket(mapOf("A" to a, "B" to b))
        val seen = mutableListOf<List<Candle>>()
        val job = launch {
            followCandles(market, "A", Timeframe.H1, "B", null, live = false, initial = emptyList(), show = { seen += it }, fail = {})
        }
        runCurrent()
        market.now = mapOf("A" to a + bar(30, close = 300.0), "B" to b + bar(30, close = 100.0))
        advanceTimeBy(40_000)
        runCurrent()
        job.cancel()
        assertEquals(listOf("A", "B"), market.full.sorted())
        assertEquals(4, market.latest.size) // both legs at 20 and 40 s
        assertEquals(31, seen.last().size)
        assertEquals(3.0, seen.last().last().close)
        assertEquals(2, seen.size) // the unchanged refresh at 40 s showed nothing new
    }

    @Test
    fun comparedSymbolsAreDownloadedOnceThenMerged() = runTest {
        val x = (0 until 20).map { bar(it) }
        val market = CountingMarket(mapOf("X" to x, "Y" to x))
        var shown = emptyMap<String, List<Candle>>()
        runFor(60_000) {
            followCompared(market, listOf("X", "Y"), Timeframe.H1, initial = emptyMap(), show = { got, _ -> shown = got })
        }
        assertEquals(listOf("X", "Y"), market.full.sorted())
        assertEquals(6, market.latest.size)
        assertEquals(mapOf("X" to x, "Y" to x), shown)
    }

    @Test
    fun mergingNothingNewKeepsTheSameList() {
        val shown = (0 until 10).map { bar(it) }
        assertSame(shown, mergeLatest(shown, shown.takeLast(2), Timeframe.H1))
    }
}
