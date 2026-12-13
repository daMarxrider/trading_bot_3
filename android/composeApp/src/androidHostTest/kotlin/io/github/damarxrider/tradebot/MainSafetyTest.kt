// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import io.github.damarxrider.tradebot.data.CachedMarketData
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

    private companion object {
        const val MAIN = "fake-main"
    }
}
