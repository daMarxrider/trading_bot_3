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
     * The newest few candles, the forming one last, never cached: after its first load the chart merges them into
     * what it shows ([mergeLatest]) on every refresh (#360). Binance answers with three candles, Yahoo with a few
     * days; the default is [candles].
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
 * [shown] with [latest] merged in (desktop `merge_candle`, for whole candles), by the bar each candle belongs to
 * (#360): a candle of one of the last two bars replaces it, a newer one is appended; older ones (from before the last
 * full load) change nothing. A candle belongs to a bar at the same time, on the same day (1D) or week (1W), or, after
 * the last bar's start, within its [timeframe] (a forming bar stamped with its last trade, or a source that stamps
 * days at midnight where the other stamps the open); a replaced bar keeps the earlier of the two times. Returns
 * [shown] itself when nothing changed, so a refresh that brings nothing new recomputes nothing on the chart.
 */
fun mergeLatest(shown: List<Candle>, latest: List<Candle>, timeframe: Timeframe): List<Candle> {
    if (shown.isEmpty()) return latest
    val out = shown.toMutableList()
    var changed = false
    fun set(i: Int, c: Candle) {
        val merged = c.copy(time = minOf(out[i].time, c.time))
        if (out[i] != merged) {
            out[i] = merged
            changed = true
        }
    }
    for (c in latest.sortedBy { it.time }) {
        val last = out.last()
        val same = (out.lastIndex downTo maxOf(0, out.lastIndex - 1)).firstOrNull { sameBar(out[it].time, c.time, timeframe) }
        when {
            same != null -> set(same, c)
            c.time > last.time && c.time < last.time + timeframe.millis -> set(out.lastIndex, c)
            c.time > last.time -> {
                out += c
                changed = true
            }
        }
    }
    return if (changed) out else shown
}

/**
 * Whether [latest] reaches back to [shown]'s last bar, so merging leaves no hole (#360): false after the app was in
 * the background or refreshes failed for longer than [latest] spans; then the whole history has to be loaded again.
 * Days and weeks stamped at another time of day count as a hole too: one source stamps the exchange's midnight
 * (EODHD), the other the open (Yahoo), and east of UTC the same day then falls on two UTC dates, so merging the two
 * would mix them up. So does the hour moving when summer time starts or ends: one full load puts it right.
 */
fun overlaps(shown: List<Candle>, latest: List<Candle>, timeframe: Timeframe): Boolean {
    if (shown.isEmpty() || latest.isEmpty()) return true
    if (latest.minOf { it.time } > shown.last().time + timeframe.millis) return false
    if (timeframe != Timeframe.D1 && timeframe != Timeframe.W1) return true
    return latest.maxBy { it.time }.time.mod(DAY_MS) == shown.last().time.mod(DAY_MS)
}

/** Same time, or the same UTC day (1D) or Monday-based week (1W). */
private fun sameBar(a: Long, b: Long, timeframe: Timeframe): Boolean = a == b || when (timeframe) {
    Timeframe.D1 -> a.floorDiv(DAY_MS) == b.floorDiv(DAY_MS)
    Timeframe.W1 -> (a.floorDiv(DAY_MS) + 3).floorDiv(7L) == (b.floorDiv(DAY_MS) + 3).floorDiv(7L) // day 0 was a Thursday
    else -> false
}

private const val DAY_MS = 86_400_000L
