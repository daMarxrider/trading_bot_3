// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.ktor.client.HttpClient
import io.ktor.http.URLBuilder
import io.ktor.http.appendPathSegments

/**
 * Binance spot's public REST API, the desktop's first crypto source (ccxt "binance", src/tradebot/data/engine.py).
 * No key needed; every method throws [MarketDataException] on failure.
 */
class BinanceClient(private val http: HttpClient, private val baseUrl: String = "https://api.binance.com") {

    /** The last [limit] candles (max 1000) opening before [endTime] (ms; null = up to now), oldest first. */
    suspend fun candles(symbol: String, timeframe: Timeframe, limit: Int = 1000, endTime: Long? = null): List<Candle> {
        val params = listOfNotNull(
            "symbol" to market(symbol), "interval" to timeframe.binance, "limit" to "$limit",
            endTime?.let { "endTime" to "$it" },
        )
        val json = http.getJson(SOURCE, url("klines", *params.toTypedArray()))
        val rows = json.arr ?: throw MarketDataException("$SOURCE: unexpected candle data for $symbol")
        // [openTime, "open", "high", "low", "close", "volume", closeTime, ...]
        val candles = rows.mapNotNull { row ->
            val r = row.arr ?: return@mapNotNull null
            if (r.size < 6) return@mapNotNull null
            Candle(
                time = r[0].long() ?: return@mapNotNull null,
                open = r[1].num() ?: return@mapNotNull null,
                high = r[2].num() ?: return@mapNotNull null,
                low = r[3].num() ?: return@mapNotNull null,
                close = r[4].num() ?: return@mapNotNull null,
                volume = r[5].num() ?: 0.0,
            )
        }
        if (candles.isEmpty()) throw MarketDataException("$SOURCE: no candles for $symbol")
        return candles
    }

    /**
     * Up to [bars] candles, oldest first, paged back 1000 at a time (the desktop does the same for long
     * backtests). Stops early where the pair's history begins.
     */
    suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> {
        var out = candles(symbol, timeframe)
        while (out.size < bars) {
            val older = try {
                candles(symbol, timeframe, minOf(1000, bars - out.size), endTime = out.first().time - 1)
            } catch (e: MarketDataException) {
                break // no candles before the listing
            }
            val fresh = older.filter { it.time < out.first().time }
            if (fresh.isEmpty()) break
            out = fresh + out
        }
        return out
    }

    /** 24 h change from the rolling ticker (`type=MINI` has open and last price, the smallest payload). */
    suspend fun quote(symbol: String): Quote {
        val json = http.getJson(SOURCE, url("ticker/24hr", "symbol" to market(symbol), "type" to "MINI")).obj
        val last = json?.get("lastPrice").num()
        val open = json?.get("openPrice").num()
        if (last == null || open == null) throw MarketDataException("$SOURCE: no quote for $symbol")
        return Quote(symbol, last, if (open > 0) (last / open - 1) * 100 else Double.NaN, source = "Binance")
    }

    suspend fun orderBook(symbol: String, levels: Int): OrderBook {
        val json = http.getJson(SOURCE, url("depth", "symbol" to market(symbol), "limit" to "${bookLimit(levels)}")).obj
            ?: throw MarketDataException("$SOURCE: unexpected order book for $symbol")
        fun side(key: String) = json[key]?.arr.orEmpty().mapNotNull { level ->
            val l = level.arr ?: return@mapNotNull null
            BookLevel(l.getOrNull(0).num() ?: return@mapNotNull null, l.getOrNull(1).num() ?: return@mapNotNull null)
        }.take(levels)
        return OrderBook(symbol, side("bids"), side("asks"))
    }

    /**
     * Every spot pair quoted in one of [PAIR_QUOTES], as the app spells it ("SOLUSDT" -> "SOL/USDT"). One request
     * for the price list (much smaller than exchangeInfo); the caller caches it.
     */
    suspend fun pairs(): List<SymbolInfo> {
        val rows = http.getJson(SOURCE, url("ticker/price")).arr
            ?: throw MarketDataException("$SOURCE: unexpected symbol list")
        return rows.mapNotNull { row ->
            val market = row.obj?.str("symbol") ?: return@mapNotNull null
            val quote = PAIR_QUOTES.firstOrNull { market.endsWith(it) && market.length > it.length } ?: return@mapNotNull null
            val base = market.removeSuffix(quote)
            SymbolInfo("$base/$quote", "$base / $quote", "Binance", SymbolCategory.Crypto)
        }
    }

    private fun url(endpoint: String, vararg params: Pair<String, String>) = URLBuilder(baseUrl).apply {
        appendPathSegments("api", "v3")
        appendPathSegments(endpoint.split('/'))
        params.forEach { (k, v) -> parameters.append(k, v) }
    }.build()

    companion object {
        const val SOURCE = "Binance"

        /** Quote currencies offered in search, most common first (the desktop's CRYPTO_QUOTES, minus USD). */
        val PAIR_QUOTES = listOf("USDT", "USDC", "FDUSD", "EUR", "BTC", "ETH")

        /** "BTC/USDT" -> "BTCUSDT". */
        fun market(symbol: String): String = symbol.replace("/", "").uppercase()

        /** Binance only accepts these depth limits. */
        fun bookLimit(levels: Int): Int = listOf(5, 10, 20, 50, 100, 500, 1000, 5000).firstOrNull { it >= levels } ?: 5000
    }
}
