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
        return if (timeframe == Timeframe.H4) resample(bars, timeframe.millis) else bars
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
