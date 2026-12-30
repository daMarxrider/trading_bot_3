// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.ktor.client.HttpClient
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Yahoo Finance's public chart and search endpoints, the desktop's source for stocks, ETFs, indices, forex and the
 * crypto fallback (yfinance, and `yahoo_search_http` in src/tradebot/symbols.py). Methods take app symbols and map
 * crypto pairs to Yahoo's spelling; failures throw [MarketDataException].
 */
class YahooClient(
    private val http: HttpClient,
    private val chartUrl: String = "https://query1.finance.yahoo.com",
    private val searchUrl: String = "https://query2.finance.yahoo.com",
    private val now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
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
        val offset = meta?.get("gmtoffset").long()?.times(1000) // none: count spans as before
        val sundayOpens = (meta?.get("instrumentType") as? JsonPrimitive)?.contentOrNull in SUNDAY_OPENS
        val whole = if (live) foldLiveRow(bars, span, offset, sundayOpens) else bars
        return if (timeframe == Timeframe.H4) resample(whole, timeframe.millis) else whole
    }

    /**
     * Last price against the previous session's close, from the chart endpoint's metadata (the quote API wants a cookie).
     * For some listings (Frankfurt ETFs) that metadata stopped years ago while the candles go on (#413): older than
     * [FROZEN_MS], the price comes from the daily candles. When those end no later, the quote is marked [Quote.old].
     */
    suspend fun quote(symbol: String): Quote {
        val meta = chart(symbol, "1d", "1d")["meta"]?.obj
        val price = meta?.get("regularMarketPrice").num()
        val previous = meta?.get("chartPreviousClose").num() ?: meta?.get("previousClose").num()
        if (price == null) throw MarketDataException("$SOURCE: no quote for $symbol")
        val change = if (previous != null && previous > 0) (price / previous - 1) * 100 else Double.NaN
        val quote = Quote(symbol, price, change, source = SOURCE, currency = meta?.str("currency").orEmpty())
        val traded = meta?.get("regularMarketTime").long()?.times(1000) ?: return quote
        if (now() - traded <= FROZEN_MS) return quote
        val bars = try {
            candles(symbol, Timeframe.D1, "1mo")
        } catch (e: MarketDataException) {
            emptyList() // no trade in a month, or a failed request: the metadata's price is all there is
        }
        val last = bars.lastOrNull()?.takeIf { it.time > traded } ?: return quote.copy(old = true)
        val before = bars.getOrNull(bars.size - 2)?.close?.takeIf { it > 0 }
        return quote.copy(
            price = last.close,
            changePercent = if (before != null) (last.close / before - 1) * 100 else Double.NaN,
            old = now() - last.time > FROZEN_MS,
        )
    }

    suspend fun search(query: String, limit: Int = 12): List<SymbolInfo> {
        val url = URLBuilder(searchUrl).apply {
            appendPathSegments("v1", "finance", "search")
            parameters.append("q", query)
            parameters.append("quotesCount", "$limit")
            parameters.append("newsCount", "0")
            parameters.append("enableFuzzyQuery", "${canBeMisspelled(query)}")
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

    /**
     * The listing [symbol] from its chart's metadata; null when Yahoo has no chart for it. The search leaves many
     * listings out (Frankfurt's ETFs, `XNAS.F`), the chart knows every symbol that has prices (#428).
     */
    suspend fun listing(symbol: String): SymbolInfo? {
        val meta = try {
            chart(symbol, "1d", "1d")["meta"]?.obj ?: return null
        } catch (e: MarketDataException) {
            return null
        }
        val name = meta.str("longName")?.takeIf { it.isNotBlank() } ?: meta.str("shortName").orEmpty()
        return SymbolInfo(symbol, name, meta.str("fullExchangeName").orEmpty(), CATEGORIES[meta.str("instrumentType")] ?: return null)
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

        /** A last trade longer ago than this is no current price; exchanges close for up to five days in a row (Easter, Christmas). */
        const val FROZEN_MS = 6 * 86_400_000L

        private val CATEGORIES = mapOf(
            "EQUITY" to SymbolCategory.Stocks,
            "MUTUALFUND" to SymbolCategory.Stocks,
            "ETF" to SymbolCategory.Etfs,
            "INDEX" to SymbolCategory.Indices,
            "CURRENCY" to SymbolCategory.Forex,
            "CRYPTOCURRENCY" to SymbolCategory.Crypto,
            "FUTURE" to SymbolCategory.Futures,
        )
        /** Markets that open on Sunday evening for Monday's session, whose live row then starts a new week. */
        private val SUNDAY_OPENS = setOf("FUTURE", "CURRENCY")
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
 * Daily bars go by the exchange's day instead ([exchangeOffset], Yahoo's `gmtoffset`; without it the spans are
 * counted): counting whole days from the previous bar dates a row a day early when the stamps' hour moved (a change to
 * or from summer time) or when the row comes before the bar's stamp (forex and futures trade from Sunday evening for
 * Monday's bar). So a row on a Saturday or Sunday, exchange time, after a Friday bar belongs to Monday's bar, unless
 * the market has weekend bars (crypto); after a Thursday bar a Sunday is a trading day of its own (Riyadh), except where
 * the market opens on Sunday evening for Monday ([sundayOpens]: futures, forex) and the Friday was a holiday (#369).
 *
 * Weekly bars do the same for [sundayOpens]: such a
 * row starts the new week instead of joining the last one. Elsewhere a Sunday belongs to the week that ends with it.
 *
 * The volume of a folded row is the bar's: Yahoo's week row already counts the live day's volume (seen 2026-12-14:
 * AAPL's week row was the sum of its five days, the live row that Friday's alone).
 */
internal fun foldLiveRow(bars: List<Candle>, span: Long, exchangeOffset: Long? = null, sundayOpens: Boolean = false): List<Candle> {
    if (bars.size < 2) return bars
    val live = bars.last()
    val prev = bars[bars.lastIndex - 1]
    val spansLater = when {
        exchangeOffset == null -> null
        span == Timeframe.D1.millis -> exchangeDaysAfter(bars, exchangeOffset, sundayOpens)
        span == Timeframe.W1.millis && sundayOpens -> exchangeWeeksAfter(prev.time, live.time, exchangeOffset)
        else -> null
    }
    val folds = spansLater?.let { it <= 0 } ?: (live.time < prev.time + span)
    if (folds) {
        val whole = prev.copy(high = maxOf(prev.high, live.high), low = minOf(prev.low, live.low), close = live.close, volume = maxOf(prev.volume, live.volume))
        return bars.dropLast(2) + whole
    }
    val time = if (spansLater != null) prev.time + spansLater * span else prev.time + (live.time - prev.time) / span * span
    return bars.dropLast(1) + live.copy(time = time)
}

private fun exchangeDay(t: Long, offset: Long) = (t + offset).floorDiv(Timeframe.D1.millis)

/** The exchange day of a whole bar, stamped with the day's start: read at its noon, as [offset] is today's and a stamp from before
 * the clocks went back would otherwise read as 23:00 the day before (#369). */
private fun barDay(t: Long, offset: Long) = exchangeDay(t + Timeframe.D1.millis / 2, offset)

/** 0 Monday … 6 Sunday (day 0 was a Thursday). */
private fun weekday(day: Long) = (day + 3).mod(7L)

/** How many exchange days the live (last) row's bar comes after the bar before it. */
private fun exchangeDaysAfter(bars: List<Candle>, offset: Long, sundayOpens: Boolean): Long {
    val trades7Days = bars.dropLast(1).takeLast(10).any { weekday(barDay(it.time, offset)) >= 5 }
    val prevDay = barDay(bars[bars.lastIndex - 1].time, offset)
    var target = exchangeDay(bars.last().time, offset)
    if (sundayOpens || !trades7Days && weekday(prevDay) == 4L) while (weekday(target) >= 5) target++
    return target - prevDay
}

/** How many weeks the live row's bar comes after [prev]'s, a Saturday or Sunday counting toward the next Monday. */
private fun exchangeWeeksAfter(prev: Long, live: Long, offset: Long): Long {
    fun monday(day: Long) = day - weekday(day)
    val liveDay = exchangeDay(live, offset).let { if (weekday(it) >= 5) it + 7 - weekday(it) else it }
    return (monday(liveDay) - monday(barDay(prev, offset))) / 7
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
