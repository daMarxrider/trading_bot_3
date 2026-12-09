// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent

/**
 * Market data fetched on the phone itself: public sources, plus EODHD with the user's own key (#273). Every call may
 * throw [MarketDataException].
 */
interface MarketData {
    /** Recent candles of [symbol], oldest first. */
    suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle>

    /**
     * Up to [bars] candles, oldest first, for long backtests: more than [candles] where the source allows (Binance
     * pages back; Yahoo's daily and weekly bars go back to the listing). The default is [candles].
     */
    suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> = candles(symbol, timeframe)

    /**
     * The newest few candles, the forming one last, never cached: the chart's Live mode merges them into what it
     * shows ([mergeLatest]). Binance answers with three candles; the default (Yahoo) is [candles].
     */
    suspend fun latest(symbol: String, timeframe: Timeframe): List<Candle> = candles(symbol, timeframe)

    /** Quotes by symbol; symbols no source knows are left out. Throws only if every lookup failed. */
    suspend fun quotes(symbols: List<String>): Map<String, Quote>

    /** The order book; crypto only, stocks throw [DepthUnavailableException]. */
    suspend fun orderBook(symbol: String, levels: Int = 20): OrderBook

    /** Symbols matching [query], best match first. */
    suspend fun search(query: String): List<SymbolInfo>

    /**
     * The name of a listing from its chart's metadata, `null` when unknown. Yahoo's search leaves many listings out
     * (Frankfurt `.F` ETFs, for one), the chart knows every symbol that has prices (#320).
     */
    suspend fun name(symbol: String): String? = null

    /** Daily candles of roughly the last [days] calendar days, oldest first (more may come); for topping up a kept history. */
    suspend fun recent(symbol: String, days: Int): List<Candle> = history(symbol, Timeframe.D1, days)
}

/** Order books are public for crypto exchanges only; Yahoo has none for stocks. */
class DepthUnavailableException(symbol: String) : Exception("No public order book for $symbol")

/** The HTTP client the app uses: a browser user agent (Yahoo turns away library defaults) and a 15 s timeout. */
fun createHttpClient(): HttpClient = HttpClient {
    install(UserAgent) { agent = "Mozilla/5.0" }
    install(HttpTimeout) {
        requestTimeoutMillis = 15_000
        connectTimeoutMillis = 10_000
    }
}

/** The app's market data: the public sources behind an in-memory cache. */
fun createMarketData(http: HttpClient, eodhdKey: () -> String? = { null }): MarketData =
    CachedMarketData(PublicMarketData(BinanceClient(http), YahooClient(http), figi = OpenFigiClient(http), eodhd = EodhdClient(http, eodhdKey)))

/**
 * [shown] with [latest] merged in (desktop `merge_candle`, for whole candles): a candle at a time already shown
 * replaces it, a newer one is appended; older ones (from before the last full load) change nothing.
 */
fun mergeLatest(shown: List<Candle>, latest: List<Candle>): List<Candle> {
    if (shown.isEmpty()) return latest
    val out = shown.toMutableList()
    for (c in latest.sortedBy { it.time }) {
        val last = out.last().time
        when {
            c.time > last -> out += c
            c.time == last -> out[out.lastIndex] = c
            out.size >= 2 && c.time == out[out.lastIndex - 1].time -> out[out.lastIndex - 1] = c // the candle that just closed
        }
    }
    return out
}
