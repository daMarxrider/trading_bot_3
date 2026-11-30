// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * The desktop's provider order (src/tradebot/data/engine.py): crypto from Binance first and Yahoo as the fallback
 * (a pair Binance lacks, or Binance blocked in the user's country), everything else from Yahoo.
 */
class PublicMarketData(
    private val binance: BinanceClient,
    private val yahoo: YahooClient,
    clock: () -> Long = monotonicClock(),
) : MarketData {
    /** Binance's pair list is ~150 kB, so search keeps it for a while instead of fetching it per keystroke. */
    private val pairs = TtlCache<Unit, List<SymbolInfo>>(PAIRS_TTL_MS, clock)

    override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> =
        cryptoFirst(symbol) { crypto -> if (crypto) binance.candles(symbol, timeframe) else yahoo.candles(symbol, timeframe) }

    override suspend fun latest(symbol: String, timeframe: Timeframe): List<Candle> =
        cryptoFirst(symbol) { crypto -> if (crypto) binance.candles(symbol, timeframe, limit = 3) else yahoo.candles(symbol, timeframe) }

    override suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> = cryptoFirst(symbol) { crypto ->
        when {
            crypto -> binance.history(symbol, timeframe, bars)
            // daily and weekly bars go back to the listing; intraday ranges are capped by Yahoo itself
            timeframe == Timeframe.D1 || timeframe == Timeframe.W1 -> yahoo.candles(symbol, timeframe, "max").takeLast(bars)
            else -> yahoo.candles(symbol, timeframe)
        }
    }

    override suspend fun quotes(symbols: List<String>): Map<String, Quote> = coroutineScope {
        val results = symbols.distinct().map { symbol ->
            async {
                try {
                    Result.success(cryptoFirst(symbol) { crypto -> if (crypto) binance.quote(symbol) else yahoo.quote(symbol) })
                } catch (e: MarketDataException) {
                    Result.failure(e)
                }
            }
        }.awaitAll()
        val found = results.mapNotNull { it.getOrNull() }.associateBy { it.symbol }
        if (found.isEmpty() && results.isNotEmpty()) throw results.first().exceptionOrNull()!!
        found
    }

    override suspend fun orderBook(symbol: String, levels: Int): OrderBook {
        if (!isCrypto(symbol)) throw DepthUnavailableException(symbol)
        return binance.orderBook(symbol, levels)
    }

    override suspend fun search(query: String): List<SymbolInfo> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return coroutineScope {
            val crypto = async { attempt { pairs.getOrLoad(Unit) { binance.pairs() } } }
            val other = async { attempt { yahoo.search(q) } }
            val (pairList, pairError) = crypto.await()
            val (yahooList, yahooError) = other.await()
            if (pairList == null && yahooList == null) {
                throw MarketDataException("Search failed. ${pairError?.message}; ${yahooError?.message}")
            }
            mergeSearch(q, pairList.orEmpty(), yahooList.orEmpty())
        }
    }

    /**
     * Runs [fetch] with `crypto = true` for a pair and, if Binance fails, once more with `crypto = false` so Yahoo
     * answers; both messages end up in the error if neither can.
     */
    private suspend fun <T> cryptoFirst(symbol: String, fetch: suspend (crypto: Boolean) -> T): T {
        if (!isCrypto(symbol)) return fetch(false)
        return try {
            fetch(true)
        } catch (first: MarketDataException) {
            try {
                fetch(false)
            } catch (second: MarketDataException) {
                throw MarketDataException("$symbol: ${first.message}; ${second.message}", second)
            }
        }
    }

    private suspend fun <T> attempt(block: suspend () -> T): Pair<T?, MarketDataException?> = try {
        block() to null
    } catch (e: CancellationException) {
        throw e
    } catch (e: MarketDataException) {
        null to e
    }

    companion object {
        const val PAIRS_TTL_MS = 30 * 60_000L
        const val MAX_RESULTS = 30
    }
}

/**
 * Exchange pairs before Yahoo (so "sol" offers the tradable SOL/USDT ahead of Yahoo's SOL/USD), ranked as the
 * desktop's `symbols.rank`. Binance pairs borrow the coin's name from Yahoo's crypto results ("Solana USD" ->
 * "Solana"), since the pair list has none.
 */
/** An ISIN: two letters, nine letters or digits, a check digit (IE00B5BMR087). */
fun isIsin(query: String): Boolean = Regex("[A-Z]{2}[A-Z0-9]{9}[0-9]").matches(query.trim().uppercase())

fun mergeSearch(query: String, pairs: List<SymbolInfo>, yahoo: List<SymbolInfo>): List<SymbolInfo> {
    // Yahoo matches an ISIN itself; the listings' symbols and names don't contain it, so the text ranking would drop them
    if (isIsin(query)) return yahoo.distinctBy { it.symbol }.take(PublicMarketData.MAX_RESULTS)
    val coinNames = yahoo.filter { it.category == SymbolCategory.Crypto && it.name.isNotBlank() }
        .associate { it.symbol.substringBefore('/') to it.name.substringBeforeLast(' ').ifBlank { it.name } }
    val named = pairs.map { p -> coinNames[p.symbol.substringBefore('/')]?.let { p.copy(name = it) } ?: p }
    val seen = HashSet<String>()
    return (named + yahoo)
        .mapIndexedNotNull { i, m -> rank(query, m)?.let { Triple(it, i, m) } }
        .sortedWith(compareBy({ it.first }, { it.second }))
        .map { it.third }
        .filter { seen.add(it.symbol) }
        .take(PublicMarketData.MAX_RESULTS)
}

/** Lower is better, null = no match: exact symbol < symbol prefix < name word prefix < contains. */
fun rank(query: String, match: SymbolInfo): Int? {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return null
    val symbol = match.symbol.lowercase()
    val name = match.name.lowercase()
    val base = symbol.substringBefore('/').substringBefore('.').substringBefore('-') // "sol" -> SOL/USDT, "sap" -> SAP.DE
    val compact = symbol.replace("/", "") // "btcusdt" finds BTC/USDT
    return when {
        q == symbol || q == base || q == compact -> 0
        symbol.startsWith(q) || compact.startsWith(q) -> 1
        name.startsWith(q) || name.split(' ').any { it.startsWith(q) } -> 2
        q in symbol || q in name -> 3
        else -> null
    }
}
