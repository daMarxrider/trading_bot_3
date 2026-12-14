// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/** Milliseconds from an arbitrary start; only differences matter. */
fun monotonicClock(): () -> Long {
    val start = TimeSource.Monotonic.markNow()
    return { start.elapsedNow().inWholeMilliseconds }
}

/**
 * A small in-memory cache whose entries expire [ttlMillis] after they were stored; the oldest entries go first once
 * there are more than [maxEntries]. Failed loads are not cached.
 */
class TtlCache<K, V>(private val ttlMillis: Long, private val clock: () -> Long, private val maxEntries: Int = 256) {
    private val mutex = Mutex()
    private val entries = LinkedHashMap<K, Pair<Long, V>>()

    suspend fun get(key: K): V? = mutex.withLock {
        val (stored, value) = entries[key] ?: return@withLock null
        if (clock() - stored < ttlMillis) value else null.also { entries.remove(key) }
    }

    suspend fun put(key: K, value: V): Unit = mutex.withLock {
        entries.remove(key)
        entries[key] = clock() to value
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
    }

    suspend fun clear(): Unit = mutex.withLock { entries.clear() }

    /** The cached value, or [load]'s result (stored). Loads run outside the lock, so two callers may both load. */
    suspend fun getOrLoad(key: K, load: suspend () -> V): V = get(key) ?: load().also { put(key, it) }
}

/**
 * Keeps answers of [delegate] for a short while, so switching tabs or symbols back and forth doesn't refetch. Main-safe
 * (#359): [delegate] runs on [work], so parsing the JSON and building the candles never happens on the caller's (main)
 * thread; tests pass their own dispatcher to keep virtual time.
 */
class CachedMarketData(
    private val delegate: MarketData,
    private val work: CoroutineContext = Dispatchers.Default,
    clock: () -> Long = monotonicClock(),
) : MarketData {
    private val candles = TtlCache<Pair<String, Timeframe>, List<Candle>>(CANDLES_TTL_MS, clock, maxEntries = 32)
    private val histories = TtlCache<Triple<String, Timeframe, Int>, List<Candle>>(HISTORY_TTL_MS, clock, maxEntries = 12)
    private val quotes = TtlCache<String, Quote>(QUOTES_TTL_MS, clock)
    private val books = TtlCache<String, OrderBook>(BOOK_TTL_MS, clock, maxEntries = 8)
    private val searches = TtlCache<String, List<SymbolInfo>>(SEARCH_TTL_MS, clock, maxEntries = 64)

    /** Forgets every cached answer (Settings → Cached data). */
    suspend fun clear() {
        candles.clear()
        histories.clear()
        quotes.clear()
        books.clear()
        searches.clear()
    }

    /**
     * Candles and histories are fetched to the end even when the page that asked is left (#331), so they are there on
     * return instead of being downloaded again; the HTTP timeouts bound how long that takes.
     */
    override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> =
        withContext(NonCancellable + work) { candles.getOrLoad(symbol to timeframe) { delegate.candles(symbol, timeframe) } }

    /** Never cached: Live mode wants the market now. */
    override suspend fun latest(symbol: String, timeframe: Timeframe): List<Candle> = withContext(work) { delegate.latest(symbol, timeframe) }

    /**
     * Kept for [HISTORY_TTL_MS] and only a dozen of them: running a backtest, an evolve or a basket again on the same
     * symbols (changing a parameter) doesn't download thousands of bars again (#324).
     */
    override suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> =
        withContext(NonCancellable + work) { histories.getOrLoad(Triple(symbol, timeframe, bars)) { delegate.history(symbol, timeframe, bars) } }

    /** Only the symbols without a fresh quote go to [delegate]. */
    override suspend fun quotes(symbols: List<String>): Map<String, Quote> {
        val wanted = symbols.distinct()
        val cached = wanted.mapNotNull { quotes.get(it) }.associateBy { it.symbol }
        val missing = wanted.filter { it !in cached }
        if (missing.isEmpty()) return cached
        val fetched = try {
            withContext(work) { delegate.quotes(missing) }
        } catch (e: MarketDataException) {
            if (cached.isEmpty()) throw e
            emptyMap() // some quotes are still fresh; the caller sees the rest as missing
        }
        fetched.values.forEach { quotes.put(it.symbol, it) }
        return cached + fetched
    }

    override suspend fun orderBook(symbol: String, levels: Int): OrderBook =
        books.getOrLoad("$symbol@$levels") { withContext(work) { delegate.orderBook(symbol, levels) } }

    override suspend fun search(query: String): List<SymbolInfo> {
        val key = query.trim().lowercase()
        return searches.getOrLoad(key) { withContext(work) { delegate.search(query) } }
    }

    override suspend fun recent(symbol: String, days: Int): List<Candle> = withContext(work) { delegate.recent(symbol, days) }

    override suspend fun name(symbol: String): String? = withContext(work) { delegate.name(symbol) }

    companion object {
        const val CANDLES_TTL_MS = 20_000L
        const val HISTORY_TTL_MS = 10 * 60_000L
        const val QUOTES_TTL_MS = 8_000L
        const val BOOK_TTL_MS = 2_000L
        const val SEARCH_TTL_MS = 5 * 60_000L
    }
}
