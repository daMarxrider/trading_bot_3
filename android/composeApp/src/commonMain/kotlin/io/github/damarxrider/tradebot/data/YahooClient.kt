// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.ktor.client.HttpClient
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import kotlinx.serialization.json.JsonObject

/**
 * Yahoo Finance's public chart and search endpoints, the desktop's source for stocks, ETFs, indices, forex and the
 * crypto fallback (yfinance, and `yahoo_search_http` in src/tradebot/symbols.py). Methods take app symbols and map
 * crypto pairs to Yahoo's spelling; failures throw [MarketDataException].
 */
class YahooClient(
    private val http: HttpClient,
    private val chartUrl: String = "https://query1.finance.yahoo.com",
    private val searchUrl: String = "https://query2.finance.yahoo.com",
) {
    /** Candles of [timeframe] over its usual range, or over [range] (e.g. "max" for a long backtest). */
    suspend fun candles(symbol: String, timeframe: Timeframe, range: String = timeframe.yahooRange): List<Candle> {
        val result = chart(symbol, timeframe.yahooInterval, range)
        val times = result["timestamp"]?.arr.orEmpty()
        val q = result["indicators"]?.obj?.get("quote")?.arr?.firstOrNull()?.obj
        val open = q?.get("open")?.arr
        val high = q?.get("high")?.arr
        val low = q?.get("low")?.arr
        val close = q?.get("close")?.arr
        val volume = q?.get("volume")?.arr
        // Yahoo leaves gaps (halts, the still-forming bar) as nulls; those bars are skipped.
        val bars = times.indices.mapNotNull { i ->
            Candle(
                time = (times[i].long() ?: return@mapNotNull null) * 1000,
                open = open?.getOrNull(i).num() ?: return@mapNotNull null,
                high = high?.getOrNull(i).num() ?: return@mapNotNull null,
                low = low?.getOrNull(i).num() ?: return@mapNotNull null,
                close = close?.getOrNull(i).num() ?: return@mapNotNull null,
                volume = volume?.getOrNull(i).num() ?: 0.0,
            )
        }
        if (bars.isEmpty()) throw MarketDataException("$SOURCE: no candles for $symbol")
        val meta = result["meta"]?.obj
        val lastTrade = meta?.get("regularMarketTime").long()?.times(1000)
        val live = bars.last().time.let { it == lastTrade || it % 60_000L != 0L }
        val span = if (timeframe == Timeframe.H4) Timeframe.H1.millis else timeframe.millis // H4 is built from hours
        // the forming bar is stamped with its last trade, not its start (#360): fold it into the bar it belongs to
        val whole = if (live) foldLiveRow(bars, span, meta?.get("gmtoffset").long()?.times(1000) ?: 0L) else bars
        return if (timeframe == Timeframe.H4) resample(whole, timeframe.millis) else whole
    }

    /** Last price against the previous session's close, from the chart endpoint's metadata (the quote API wants a cookie). */
    suspend fun quote(symbol: String): Quote {
        val meta = chart(symbol, "1d", "1d")["meta"]?.obj
        val price = meta?.get("regularMarketPrice").num()
        val previous = meta?.get("chartPreviousClose").num() ?: meta?.get("previousClose").num()
        if (price == null) throw MarketDataException("$SOURCE: no quote for $symbol")
        val change = if (previous != null && previous > 0) (price / previous - 1) * 100 else Double.NaN
        return Quote(symbol, price, change, source = "Yahoo", currency = meta?.str("currency").orEmpty())
    }

    suspend fun search(query: String, limit: Int = 12): List<SymbolInfo> {
        val url = URLBuilder(searchUrl).apply {
            appendPathSegments("v1", "finance", "search")
            parameters.append("q", query)
            parameters.append("quotesCount", "$limit")
            parameters.append("newsCount", "0")
        }.build()
        val quotes = http.getJson(SOURCE, url).obj?.get("quotes")?.arr.orEmpty()
        return quotes.mapNotNull { element ->
            val q = element.obj ?: return@mapNotNull null
            val category = CATEGORIES[q.str("quoteType")] ?: return@mapNotNull null // options and the like
            val raw = q.str("symbol") ?: return@mapNotNull null
            val symbol = if (category == SymbolCategory.Crypto) raw.replace('-', '/') else raw // "SOL-USD" -> "SOL/USD"
            SymbolInfo(symbol, q.str("longname") ?: q.str("shortname").orEmpty(), q.str("exchDisp").orEmpty(), category)
        }
    }

    /** The long name, else the short one, in the chart's metadata; null when Yahoo has no chart for [symbol]. */
    suspend fun name(symbol: String): String? {
        val meta = try {
            chart(symbol, "1d", "1d")["meta"]?.obj
        } catch (e: MarketDataException) {
            return null
        }
        return meta?.str("longName")?.takeIf { it.isNotBlank() } ?: meta?.str("shortName")?.takeIf { it.isNotBlank() }
    }

    /** Whether [symbol] paid a dividend in the last year (chart events); null when Yahoo has no chart for it. */
    suspend fun paidDividends(symbol: String): Boolean? {
        val url: Url = URLBuilder(chartUrl).apply {
            appendPathSegments("v8", "finance", "chart", yahooSymbol(symbol))
            parameters.append("interval", "1mo")
            parameters.append("range", "1y")
            parameters.append("events", "div")
        }.build()
        val result = http.getJson(SOURCE, url).obj?.get("chart")?.obj?.get("result")?.arr?.firstOrNull()?.obj ?: return null
        val dividends = result["events"]?.obj?.get("dividends")?.obj
        return dividends != null && dividends.isNotEmpty()
    }

    private suspend fun chart(symbol: String, interval: String, range: String): JsonObject {
        val url: Url = URLBuilder(chartUrl).apply {
            appendPathSegments("v8", "finance", "chart", yahooSymbol(symbol))
            parameters.append("interval", interval)
            if (range == "max") {
                // range=max makes Yahoo coarsen daily and weekly bars to 3 months; an explicit span keeps the interval
                parameters.append("period1", "0")
                parameters.append("period2", "9999999999")
            } else {
                parameters.append("range", range)
            }
            parameters.append("includePrePost", "false")
        }.build()
        val chart = http.getJson(SOURCE, url).obj?.get("chart")?.obj
        return chart?.get("result")?.arr?.firstOrNull()?.obj
            ?: throw MarketDataException("$SOURCE: no data for $symbol")
    }

    companion object {
        const val SOURCE = "Yahoo"

        private val CATEGORIES = mapOf(
            "EQUITY" to SymbolCategory.Stocks,
            "MUTUALFUND" to SymbolCategory.Stocks,
            "ETF" to SymbolCategory.Etfs,
            "INDEX" to SymbolCategory.Indices,
            "CURRENCY" to SymbolCategory.Forex,
            "CRYPTOCURRENCY" to SymbolCategory.Crypto,
            "FUTURE" to SymbolCategory.Futures,
        )
        private val STABLECOINS = setOf("USDT", "USDC", "BUSD", "TUSD", "FDUSD")

        /** As the desktop's YFinanceProvider.map_symbol: "BTC/USDT" -> "BTC-USD" (stablecoins priced as USD). */
        fun yahooSymbol(symbol: String): String {
            if (!isCrypto(symbol)) return symbol
            val (base, quote) = symbol.split('/', limit = 2)
            return "$base-${if (quote in STABLECOINS) "USD" else quote}"
        }
    }
}

/**
 * [bars] whose last row is Yahoo's live row, stamped with the last trade's time (23:30:45 on an hourly chart, a
 * Friday 21:00:01 row after a weekly bar), made a whole bar of [span] (#360): within the previous bar's span it is
 * folded into that bar, else it gets the start of its own bar, counted in spans from the previous one.
 *
 * Daily bars go by the exchange's day instead ([exchangeOffset], Yahoo's `gmtoffset`): counting whole days from the
 * previous bar dates a row a day early when the stamps' hour moved (a change to or from summer time) or when the row
 * comes before the bar's stamp (forex and futures trade from Sunday evening for Monday's bar). A row on a Saturday or
 * Sunday, exchange time, belongs to Monday's bar unless the market has weekend bars (crypto).
 *
 * The volume of a folded row is the bar's: Yahoo's week row already counts the live day's volume (seen 2026-12-14:
 * AAPL's week row was the sum of its five days, the live row that Friday's alone).
 */
internal fun foldLiveRow(bars: List<Candle>, span: Long, exchangeOffset: Long? = null): List<Candle> {
    if (bars.size < 2) return bars
    val live = bars.last()
    val prev = bars[bars.lastIndex - 1]
    val daysLater = if (span == Timeframe.D1.millis && exchangeOffset != null) exchangeDaysAfter(bars, exchangeOffset) else null
    val folds = daysLater?.let { it <= 0 } ?: (live.time < prev.time + span)
    if (folds) {
        val whole = prev.copy(high = maxOf(prev.high, live.high), low = minOf(prev.low, live.low), close = live.close, volume = maxOf(prev.volume, live.volume))
        return bars.dropLast(2) + whole
    }
    val time = if (daysLater != null) prev.time + daysLater * span else prev.time + (live.time - prev.time) / span * span
    return bars.dropLast(1) + live.copy(time = time)
}

/** How many exchange days the live (last) row's bar comes after the bar before it. */
private fun exchangeDaysAfter(bars: List<Candle>, offset: Long): Long {
    fun day(t: Long) = (t + offset).floorDiv(Timeframe.D1.millis)
    fun weekend(day: Long) = (day + 3).mod(7L) >= 5 // day 0 was a Thursday
    val trades7Days = bars.dropLast(1).takeLast(10).any { weekend(day(it.time)) }
    var target = day(bars.last().time)
    if (!trades7Days) while (weekend(target)) target++
    return target - day(bars[bars.lastIndex - 1].time)
}

/** Merges [bars] into buckets of [millis] aligned to the epoch (UTC), e.g. 60m bars into 4h candles. */
fun resample(bars: List<Candle>, millis: Long): List<Candle> {
    val out = ArrayList<Candle>()
    for (bar in bars) {
        val bucket = bar.time - bar.time.mod(millis)
        val last = out.lastOrNull()
        if (last != null && last.time == bucket) {
            out[out.lastIndex] = last.copy(
                high = maxOf(last.high, bar.high),
                low = minOf(last.low, bar.low),
                close = bar.close,
                volume = last.volume + bar.volume,
            )
        } else {
            out += bar.copy(time = bucket)
        }
    }
    return out
}
