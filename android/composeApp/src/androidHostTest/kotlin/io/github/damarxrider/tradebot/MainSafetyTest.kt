// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import io.github.damarxrider.tradebot.account.Journal
import io.github.damarxrider.tradebot.account.Period
import io.github.damarxrider.tradebot.account.PortfolioState
import io.github.damarxrider.tradebot.brokers.BrokerKeys
import io.github.damarxrider.tradebot.data.CachedMarketData
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import java.lang.management.ManagementFactory
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SettledCloses
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** The data layer's work doesn't run on the thread that calls it, the main thread in the app (#359). */
class MainSafetyTest {
    private val main = Executors.newSingleThreadExecutor { Thread(it, MAIN) }
    private val mainDispatcher = main.asCoroutineDispatcher()

    @AfterTest
    fun stop() = main.shutdown()

    /** Records the threads it is called on. */
    private class Recording : MarketData {
        val threads = ConcurrentHashMap.newKeySet<String>()
        private fun here() = threads.add(Thread.currentThread().name)
        override suspend fun candles(symbol: String, timeframe: Timeframe) = listOf(Candle(0, 1.0, 1.0, 1.0, 1.0, 0.0)).also { here() }
        override suspend fun latest(symbol: String, timeframe: Timeframe) = candles(symbol, timeframe)
        override suspend fun history(symbol: String, timeframe: Timeframe, bars: Int) =
            (0 until bars).map { Candle(it * 86_400_000L, 1.0, 1.0, 1.0, 1.0, 0.0) }.also { here() }
        override suspend fun quotes(symbols: List<String>) = symbols.associateWith { Quote(it, 1.0, 0.0) }.also { here() }
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList()).also { here() }
        override suspend fun search(query: String) = emptyList<SymbolInfo>().also { here() }
    }

    @Test
    fun marketDataWorksOffTheCallersThread() = runBlocking {
        val delegate = Recording()
        val market = CachedMarketData(delegate)
        withContext(mainDispatcher) {
            market.candles("AAPL", Timeframe.D1)
            market.latest("AAPL", Timeframe.D1)
            market.history("AAPL", Timeframe.D1, 10)
            market.quotes(listOf("AAPL"))
            market.search("apple")
        }
        assertTrue(delegate.threads.isNotEmpty())
        assertTrue(MAIN !in delegate.threads, "ran on ${delegate.threads}")
    }

    @Test
    fun keptClosesAreReadOffTheCallersThread() = runBlocking {
        val readers = ConcurrentHashMap.newKeySet<String>()
        val store = object : KeyValueStore {
            val map = ConcurrentHashMap<String, String>()
            override fun get(key: String) = map[key].also { readers.add(Thread.currentThread().name) }
            override fun put(key: String, value: String) { map[key] = value }
            override fun keys() = map.keys.toSet()
            override fun remove(key: String) { map.remove(key) }
        }
        store.put(SettledCloses.KEY + "AAPL", "86400,1.0;172800,1.0")
        withContext(mainDispatcher) { SettledCloses(store) { 10 * 86_400_000L }.load("AAPL", 10, CachedMarketData(Recording())) }
        assertTrue(readers.isNotEmpty())
        assertTrue(MAIN !in readers, "read on $readers")
    }

    @Test
    fun aStoredSnapshotIsReadOffTheCallersThread() = runBlocking {
        val readers = ConcurrentHashMap.newKeySet<String>()
        val store = object : KeyValueStore {
            override fun get(key: String) = null.also { if (key.startsWith(FundamentalsClient.KEY)) readers.add(Thread.currentThread().name) }
            override fun put(key: String, value: String) {}
            override fun keys() = emptySet<String>()
            override fun remove(key: String) {}
        }
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        withContext(mainDispatcher) { FundamentalsClient(http, store, { 0L }).load("AAPL") }
        assertTrue(readers.isNotEmpty())
        assertTrue(MAIN !in readers, "read on $readers")
    }

    /** A portfolio of 40 symbols over 2,000 days and 800 fills, analysed once. */
    private fun bigPortfolio(): PortfolioState {
        val day = 86_400_000L
        val start = 1_500_000_000_000L
        val market = object : MarketData {
            override suspend fun candles(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
            override suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> {
                val h = symbol.hashCode() % 7
                return (0 until 2000).map { Candle(start + it * day, 0.0, 0.0, 0.0, 50.0 + h + it * 0.02 + (it % 13) * 0.3, 0.0) }
            }
            override suspend fun quotes(symbols: List<String>) = symbols.associateWith { Quote(it, 100.0, 0.0) }
            override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
            override suspend fun search(query: String) = emptyList<SymbolInfo>()
        }
        val store = MemoryStore()
        val journal = Journal(store)
        repeat(800) { i -> journal.record("S${i % 40}.DE", if (i % 5 == 4) "sell" else "buy", 1.0, 60.0, start + (i * 2 + 10) * day, mode = "real") }
        var clock = 1_000_000L
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        return PortfolioState(market, store, BrokerKeys(store, store), http, journal) { clock.also { clock += PortfolioState.ANALYSIS_FRESH_MS + 1 } }
    }

    /** The share of the process's CPU time that [block] spent on the stand-in main thread. */
    private fun mainShare(block: suspend () -> Unit): Double = runBlocking {
        val threads = ManagementFactory.getThreadMXBean()
        val process = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        withContext(mainDispatcher) {
            val id = Thread.currentThread().id
            val main0 = threads.getThreadCpuTime(id)
            val all0 = process.processCpuTime
            block()
            (threads.getThreadCpuTime(id) - main0).toDouble() / (process.processCpuTime - all0)
        }
    }

    @Test
    fun thePortfolioIsValuedOffTheCallersThread() {
        // before #359 the caller did nearly all of it (130 ms of the analysis on the JVM); now a few per cent
        val portfolio = bigPortfolio()
        runBlocking { withContext(mainDispatcher) { portfolio.analyse() } } // warm up
        val analyse = mainShare { portfolio.analyse() }
        val period = mainShare { portfolio.performanceFor(Period.Y1) }
        assertTrue(analyse < 0.5, "analyse() spent ${(analyse * 100).toInt()} % of its CPU on the caller's thread")
        assertTrue(period < 0.5, "performanceFor spent ${(period * 100).toInt()} % of its CPU on the caller's thread")
    }

    private class MemoryStore : KeyValueStore, SecretStore {
        val map = ConcurrentHashMap<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun keys() = map.keys.toSet()
        override fun remove(key: String) { map.remove(key) }
    }

    private companion object {
        const val MAIN = "fake-main"
    }
}
