// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.news.NewsRepository
import io.github.damarxrider.tradebot.news.Sentiment
import io.ktor.client.HttpClient
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/**
 * Crypto market data for the indicators that read it (desktop #166 / #167, src/tradebot/data/market.py): funding rate
 * and open interest of the USDT perpetual (Binance futures), the Fear & Greed index (alternative.me), MVRV, active
 * addresses and exchange net flow (Coin Metrics' free community API), and the hourly tone of the symbol's headlines.
 * Every column is lined up with the candles without look-ahead ([align]).
 */
class MarketExtras(
    private val http: HttpClient,
    private val news: NewsRepository?,
    clock: () -> Long = monotonicClock(),
    private val futuresUrl: String = "https://fapi.binance.com",
    /** Keeps the long histories (funding, Fear & Greed, on-chain) across starts, as the desktop's `market/` cache (#324). */
    private val store: KeyValueStore? = null,
    private val wallClock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    /** One column: how stale a value may get and when a value stamped t becomes known (t + lag). */
    data class Source(val maxAge: Long, val lag: Long, val cryptoOnly: Boolean = true)

    private val cache = TtlCache<String, List<Pair<Long, Double>>>(FRESH_MS, clock, maxEntries = 64)

    /**
     * The [columns] for [candles] of [symbol]: aligned arrays, and why the missing ones are missing. Main-safe (#359):
     * parsing and lining up the series run on [Dispatchers.Default].
     */
    suspend fun attach(symbol: String, candles: List<Candle>, columns: Set<String>): Pair<Map<String, DoubleArray>, Map<String, String>> =
        withContext(Dispatchers.Default) { attachHere(symbol, candles, columns) }

    private suspend fun attachHere(symbol: String, candles: List<Candle>, columns: Set<String>): Pair<Map<String, DoubleArray>, Map<String, String>> {
        val out = mutableMapOf<String, DoubleArray>()
        val errors = mutableMapOf<String, String>()
        if (candles.size < 2) return out to errors
        val step = candles.zipWithNext { a, b -> b.time - a.time }.sorted()[(candles.size - 1) / 2]
        val times = LongArray(candles.size) { candles[it].time }
        for (column in columns) {
            val src = SOURCES[column] ?: continue
            if (src.cryptoOnly && !isCrypto(symbol)) {
                errors[column] = "$symbol is not a crypto pair"
                continue
            }
            try {
                val bucket = if (column == "open_interest") oiBucket(step) else null
                val start = times.first() - 2 * src.maxAge
                val end = times.last() + step
                val key = "$column|${if (column == "fear_greed") "all" else symbol}|${bucket?.first.orEmpty()}"
                val values = cache.getOrLoad(key) { kept(key, column, symbol, start, end, bucket?.first) }
                val lag = bucket?.second ?: src.lag // an open interest bucket is known when it ends
                out[column] = align(values, times, lag, src.maxAge)
            } catch (e: MarketDataException) {
                errors[column] = e.message.orEmpty()
            }
        }
        return out to errors
    }

    /** A series as kept in the store: from when it was asked for, when it was last topped up, and the values. */
    private class Series(val from: Long, val fetched: Long, val rows: List<Pair<Long, Double>>)

    /**
     * [download], topping up the kept series when [column] has a history whose past doesn't change: only the days since
     * its last value are asked for, at most once an hour. Everything else is downloaded as before.
     */
    private suspend fun kept(key: String, column: String, symbol: String, start: Long, end: Long, bucket: String?): List<Pair<Long, Double>> {
        val st = store
        if (st == null || column in UNKEPT) return download(column, symbol, start, end, bucket)
        val now = wallClock()
        val old = read(st, key)?.takeIf { it.from <= start }
        if (old != null && now - old.fetched < KEPT_FRESH_MS) return old.rows
        val fresh = download(column, symbol, old?.rows?.last()?.first ?: start, maxOf(end, now), bucket)
        val rows = if (old == null) fresh else (old.rows.toMap() + fresh.toMap()).toList().sortedBy { it.first }
        // the Fear & Greed index always comes whole, so it covers any start
        val from = if (column == "fear_greed") Long.MIN_VALUE else old?.from ?: start
        st.put(KEY + key, "$from;$now;" + rows.joinToString(";") { "${it.first},${it.second}" })
        return rows
    }

    private fun read(st: KeyValueStore, key: String): Series? = try {
        st.get(KEY + key)?.split(';')?.let { parts ->
            val rows = parts.drop(2).map { p -> p.substringBefore(',').toLong() to p.substringAfter(',').toDouble() }
            if (rows.isEmpty()) null else Series(parts[0].toLong(), parts[1].toLong(), rows)
        }
    } catch (e: RuntimeException) {
        null // unreadable: download it again
    }

    private suspend fun download(column: String, symbol: String, start: Long, end: Long, bucket: String?): List<Pair<Long, Double>> = when (column) {
        "funding_rate" -> funding(symbol, start, end)
        "open_interest" -> openInterest(symbol, bucket!!, start, end)
        "fear_greed" -> fearGreed()
        "news_sentiment" -> sentiment(symbol)
        else -> onchain(column, symbol, start, end)
    }

    /** "BTC/USDT" → "BTCUSDT", the USDT perpetual; other quotes have none on Binance futures. */
    private fun perpetual(symbol: String): String {
        val (base, quote) = symbol.split('/', limit = 2)
        if (quote != "USDT") throw MarketDataException("$SOURCE: no USDT perpetual for $symbol")
        return base + quote
    }

    private suspend fun funding(symbol: String, start: Long, end: Long): List<Pair<Long, Double>> {
        val rows = sortedMapOf<Long, Double>()
        var since = start
        var pages = 0
        while (pages++ < 50) {
            val url = URLBuilder(futuresUrl).apply {
                appendPathSegments("fapi", "v1", "fundingRate")
                parameters.append("symbol", perpetual(symbol))
                parameters.append("startTime", "$since")
                parameters.append("endTime", "$end")
                parameters.append("limit", "1000")
            }.build()
            val page = http.getJson(SOURCE, url).arr.orEmpty().mapNotNull { r ->
                val o = r.obj ?: return@mapNotNull null
                val t = o["fundingTime"].long() ?: return@mapNotNull null
                val v = o["fundingRate"].num() ?: return@mapNotNull null
                t to v
            }
            page.forEach { (t, v) -> if (t <= end) rows[t] = v }
            val next = (page.lastOrNull()?.first ?: break) + 1
            if (next <= since || page.size < 1000) break
            since = next
        }
        if (rows.isEmpty()) throw MarketDataException("$SOURCE: no funding history for $symbol")
        return rows.toList()
    }

    private suspend fun openInterest(symbol: String, period: String, start: Long, end: Long): List<Pair<Long, Double>> {
        val rows = sortedMapOf<Long, Double>()
        var since = maxOf(start, end - OI_REACH_MS) // Binance serves 30 days of open interest history
        var pages = 0
        while (pages++ < 50) {
            val url = URLBuilder(futuresUrl).apply {
                appendPathSegments("futures", "data", "openInterestHist")
                parameters.append("symbol", perpetual(symbol))
                parameters.append("period", period)
                parameters.append("startTime", "$since")
                parameters.append("endTime", "$end")
                parameters.append("limit", "500")
            }.build()
            val page = http.getJson(SOURCE, url).arr.orEmpty().mapNotNull { r ->
                val o = r.obj ?: return@mapNotNull null
                val t = o["timestamp"].long() ?: return@mapNotNull null
                val v = o["sumOpenInterestValue"].num() ?: o["sumOpenInterest"].num() ?: return@mapNotNull null
                t to v
            }
            page.forEach { (t, v) -> if (t <= end) rows[t] = v }
            val next = (page.lastOrNull()?.first ?: break) + 1
            if (next <= since || page.size < 500) break
            since = next
        }
        if (rows.isEmpty()) throw MarketDataException("$SOURCE: no open interest for $symbol")
        return rows.toList()
    }

    private suspend fun fearGreed(): List<Pair<Long, Double>> {
        val data = http.getJson("Fear & Greed", Url(FEAR_GREED_URL)).obj?.get("data")?.arr.orEmpty()
        val rows = data.mapNotNull { d ->
            val o = d.obj ?: return@mapNotNull null
            val t = o["timestamp"].num()?.toLong() ?: return@mapNotNull null
            val v = o["value"].num() ?: return@mapNotNull null
            t * 1000 to v
        }.sortedBy { it.first }
        if (rows.isEmpty()) throw MarketDataException("Fear & Greed: the index returned no data")
        return rows.distinctBy { it.first }
    }

    private suspend fun onchain(column: String, symbol: String, start: Long, end: Long): List<Pair<Long, Double>> {
        val metrics = COINMETRICS.getValue(column)
        val asset = symbol.substringBefore('/').lowercase()
        var url: Url? = URLBuilder(COINMETRICS_URL).apply {
            parameters.append("assets", asset)
            parameters.append("metrics", metrics.joinToString(","))
            parameters.append("frequency", "1d")
            parameters.append("page_size", "10000")
            parameters.append("start_time", Day.ofMillis(start).toString())
            parameters.append("end_time", Day.ofMillis(end).toString())
        }.build()
        val rows = mutableListOf<Pair<Long, Double>>()
        var pages = 0
        while (pages++ < 50) {
            val body = http.getJson("Coin Metrics", url ?: break).obj ?: break
            body["error"]?.obj?.let { throw MarketDataException("Coin Metrics: ${it.str("message") ?: it}") }
            for (row in body["data"]?.arr.orEmpty()) {
                val o = row.obj ?: continue
                val values = metrics.map { o[it].num() }
                if (values.any { it == null }) continue
                val day = Day.parse(o.str("time") ?: continue) ?: continue
                rows += day.epochDay * 86_400_000L to values.first()!! - values.drop(1).sumOf { it!! }
            }
            url = body.str("next_page_url")?.let { Url(it) }
        }
        if (rows.isEmpty()) throw MarketDataException("Coin Metrics: no $column data for ${asset.uppercase()} (it covers the major coins)")
        return rows.sortedBy { it.first }
    }

    /** Hourly mean tone of the symbol's latest headlines; the oldest hour is dropped (the feed may have cut it). */
    private suspend fun sentiment(symbol: String): List<Pair<Long, Double>> {
        val repo = news ?: throw MarketDataException("News: unavailable")
        val items = repo.fetch(listOf(symbol), 200).items
        val hours = Sentiment.hourly(items.map { it.published.toEpochMilliseconds() to Sentiment.scoreItem(it.title, it.summary) })
        if (hours.isEmpty()) throw MarketDataException("News: no recent headlines for $symbol")
        return if (hours.size > 1) hours.drop(1) else hours
    }

    companion object {
        const val SOURCE = "Binance futures"
        const val FEAR_GREED_URL = "https://api.alternative.me/fng/?limit=0&format=json"
        const val COINMETRICS_URL = "https://community-api.coinmetrics.io/v4/timeseries/asset-metrics"
        const val KEY = "extra."
        const val KEPT_FRESH_MS = 3_600_000L

        /** Open interest reaches back 30 days only and headlines change by the minute: not kept. */
        private val UNKEPT = setOf("open_interest", "news_sentiment")
        const val FRESH_MS = 300_000L
        private const val HOUR = 3_600_000L
        private const val DAY = 24 * HOUR
        private const val OI_REACH_MS = 29 * DAY

        val SOURCES: Map<String, Source> = mapOf(
            "funding_rate" to Source(2 * DAY, 0),
            "open_interest" to Source(2 * DAY, 0),
            "fear_greed" to Source(3 * DAY, 0),
            "mvrv" to Source(4 * DAY, DAY),
            "active_addresses" to Source(4 * DAY, DAY),
            "news_sentiment" to Source(3 * DAY, HOUR, cryptoOnly = false),
            "exchange_netflow" to Source(4 * DAY, DAY),
        )
        private val COINMETRICS = mapOf(
            "mvrv" to listOf("CapMVRVCur"), "active_addresses" to listOf("AdrActCnt"),
            "exchange_netflow" to listOf("FlowInExUSD", "FlowOutExUSD"),
        )
        private val OI_BUCKETS = listOf(
            "5m" to 5 * 60_000L, "15m" to 15 * 60_000L, "30m" to 30 * 60_000L, "1h" to HOUR, "2h" to 2 * HOUR,
            "4h" to 4 * HOUR, "6h" to 6 * HOUR, "12h" to 12 * HOUR, "1d" to DAY,
        )

        /** The open interest bucket for candles [step] long: the longest that isn't longer than a candle. */
        fun oiBucket(step: Long): Pair<String, Long> = OI_BUCKETS.lastOrNull { it.second <= step } ?: OI_BUCKETS.first()
    }
}

/**
 * [values] (time, value; any order) per candle of [times] without look-ahead (desktop `align`): candle t gets the
 * last value stamped at or before t - [lag], NaN when there is none yet or it is older than [maxAge].
 */
fun align(values: List<Pair<Long, Double>>, times: LongArray, lag: Long, maxAge: Long?): DoubleArray {
    val out = DoubleArray(times.size) { Double.NaN }
    if (values.isEmpty()) return out
    val known = values.map { (t, v) -> t + lag to v }.sortedBy { it.first }
    var j = -1
    for (i in times.indices) {
        while (j + 1 < known.size && known[j + 1].first <= times[i]) j++
        if (j < 0) continue
        if (maxAge != null && times[i] - known[j].first > maxAge) continue
        out[i] = known[j].second
    }
    return out
}
