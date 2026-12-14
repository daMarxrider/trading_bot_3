// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.KeyValueStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Daily closes that can no longer change, kept in the store (`hist.<symbol>`, #322): a position sold out a year ago
 * needs the days up to its sale, and those days are final. The next load asks only for the days since the last kept
 * one ([MarketData.recent]) and keeps the settled ones again, instead of downloading the whole history every time.
 *
 * A day counts as settled once it is [SETTLED_MS] old, whatever the exchange's time zone. A split or another
 * restatement changes old closes: when the overlap of the fresh days disagrees with what is kept, the kept history is
 * dropped and loaded in full.
 */
class SettledCloses(private val store: KeyValueStore, private val now: () -> Long) {
    private val disk = Mutex()

    /** [block] on the IO dispatcher, one at a time: callers load several symbols in parallel. */
    private suspend fun <T> onDisk(block: () -> T): T = disk.withLock { withContext(Dispatchers.IO) { block() } }

    /**
     * The closes of [symbol], oldest first, at most [bars]; throws what [market] throws when nothing can be loaded. The
     * kept closes are read, parsed, merged and written off the main thread (#359): thousands of days each.
     */
    suspend fun load(symbol: String, bars: Int, market: MarketData): List<Pair<Long, Double>> =
        withContext(Dispatchers.Default) { loadHere(symbol, bars, market) }

    private suspend fun loadHere(symbol: String, bars: Int, market: MarketData): List<Pair<Long, Double>> {
        val kept = onDisk { read(symbol) }
        if (kept.isEmpty()) return loadAll(symbol, bars, market)
        val days = ((now() - kept.last().first) / DAY_MS).toInt() + OVERLAP_DAYS
        val recent = market.recent(symbol, days).map { it.time to it.close }
        val byTime = kept.toMap()
        val overlap = recent.filter { it.first in byTime }
        val restated = overlap.any { (t, c) -> abs(c / byTime.getValue(t) - 1) > TOLERANCE }
        if (overlap.isEmpty() || restated) return loadAll(symbol, bars, market)
        val merged = (kept + recent.filter { it.first > kept.last().first }).takeLast(bars)
        onDisk { write(symbol, merged, kept) }
        return merged
    }

    private suspend fun loadAll(symbol: String, bars: Int, market: MarketData): List<Pair<Long, Double>> {
        val all = market.history(symbol, Timeframe.D1, bars).map { it.time to it.close }
        onDisk { write(symbol, all, emptyList()) }
        return all
    }

    /** Writes only when a day has settled since [kept]: the whole value is rewritten, and so is the preferences file. */
    private fun write(symbol: String, closes: List<Pair<Long, Double>>, kept: List<Pair<Long, Double>>) {
        val settled = closes.filter { it.first < now() - SETTLED_MS }
        val grown = settled.lastOrNull()?.first?.let { it > (kept.lastOrNull()?.first ?: Long.MIN_VALUE) } ?: false
        if (grown) store.put(KEY + symbol, settled.joinToString(";") { "${it.first / 1000},${it.second}" })
    }

    private fun read(symbol: String): List<Pair<Long, Double>> = try {
        store.get(KEY + symbol)?.split(';')?.filter { it.isNotEmpty() }?.map {
            val (t, c) = it.split(',')
            t.toLong() * 1000 to c.toDouble()
        }.orEmpty()
    } catch (e: RuntimeException) {
        emptyList() // unreadable: load it again
    }

    companion object {
        const val KEY = "hist."
        const val DAY_MS = 86_400_000L
        const val SETTLED_MS = 2 * DAY_MS
        const val OVERLAP_DAYS = 7
        const val TOLERANCE = 0.002
    }
}

/**
 * [lookup] with the found names kept in the store (`name.<symbol>`, 30 days: a product's name rarely changes), as the
 * desktop's `names.json`; a name nobody found is asked again next time (#322).
 */
fun persistedNames(store: KeyValueStore, now: () -> Long, lookup: suspend (String) -> String?): suspend (String) -> String? = { symbol ->
    val kept = store.get(NAME_KEY + symbol)?.let { it.substringBefore('|').toLongOrNull()?.to(it.substringAfter('|')) }
    if (kept != null && now() - kept.first <= NAME_MAX_AGE_MS && kept.second.isNotBlank()) {
        kept.second
    } else {
        lookup(symbol)?.also { store.put(NAME_KEY + symbol, "${now()}|$it") }
    }
}

const val NAME_KEY = "name."
const val NAME_MAX_AGE_MS = 30 * 86_400_000L
