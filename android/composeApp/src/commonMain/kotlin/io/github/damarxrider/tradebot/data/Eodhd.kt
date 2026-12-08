// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.SecretStore
import io.ktor.client.HttpClient
import io.ktor.http.URLBuilder
import io.ktor.http.appendPathSegments
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement

/**
 * EODHD, the desktop's `EODHDProvider` (src/tradebot/data/providers.py, #273): end-of-day candles with the user's own
 * key, a second source for stocks and ETFs when Yahoo fails, and the only one for a security known just by its ISIN
 * (a broker position without a ticker), which takes a euro listing, Xetra first. The free key allows 20 requests a
 * day and serves days only, so weeks are built from days and there are no intraday bars.
 */
class EodhdClient(
    private val http: HttpClient,
    private val key: () -> String?,
    private val base: String = "https://eodhd.com/api",
) {
    private val listings = HashMap<String, String?>() // ISIN -> code, for the session: a search costs a request
    private val lock = Mutex()

    val enabled: Boolean get() = !key().isNullOrBlank()

    /** Whether EODHD can serve [timeframe] (days and weeks). */
    fun serves(timeframe: Timeframe): Boolean = enabled && (timeframe == Timeframe.D1 || timeframe == Timeframe.W1)

    /** Daily or weekly candles of the last [days] calendar days, oldest first. */
    suspend fun candles(symbol: String, timeframe: Timeframe, days: Int, today: Day = Day.ofMillis(kotlin.time.Clock.System.now().toEpochMilliseconds())): List<Candle> {
        val code = code(symbol) ?: throw MarketDataException("$SOURCE: no listing for $symbol")
        val from = today.plusDays(-days)
        val json = get("eod/$code", "from" to from.toString(), "to" to today.toString())
        val bars = parseCandles(json, zoneOf(code))
        if (bars.isEmpty()) throw MarketDataException("$SOURCE: no candles for $symbol")
        return if (timeframe == Timeframe.W1) weeks(bars, zoneOf(code)) else bars
    }

    /** The last close against the one before, from the last days' candles (the free key has no live quotes). */
    suspend fun quote(symbol: String): Quote {
        val code = code(symbol) ?: throw MarketDataException("$SOURCE: no listing for $symbol")
        val bars = candles(symbol, Timeframe.D1, 10)
        val last = bars.last().close
        val change = bars.getOrNull(bars.size - 2)?.close?.takeIf { it > 0 }?.let { (last / it - 1) * 100 } ?: Double.NaN
        return Quote(symbol, last, change, source = SOURCE, currency = if (isIsin(symbol) || code.substringAfterLast('.') in EURO_EXCHANGES) "EUR" else "")
    }

    /** The EODHD listing of an app symbol, null where EODHD has none (see [mapSymbol]); an ISIN is searched once. */
    suspend fun code(symbol: String): String? {
        if (!isIsin(symbol)) return mapSymbol(symbol)
        lock.withLock { if (symbol in listings) return listings[symbol] }
        val found = euroListing(get("search/$symbol"))
        lock.withLock { listings[symbol] = found }
        return found
    }

    private suspend fun get(path: String, vararg params: Pair<String, String>): JsonElement {
        val token = key() ?: throw MarketDataException("$SOURCE: no API key")
        val url = URLBuilder(base).apply {
            appendPathSegments(path.split('/'))
            parameters.append("api_token", token)
            parameters.append("fmt", "json")
            params.forEach { (k, v) -> parameters.append(k, v) }
        }.build()
        return http.getJson(SOURCE, url)
    }

    companion object {
        const val SOURCE = "EODHD"

        /** Yahoo suffix -> EODHD exchange (the desktop's `EXCHANGES`); a plain ticker is a US one. */
        val EXCHANGES = mapOf(
            "DE" to "XETRA", "F" to "F", "SG" to "STU", "MU" to "MU", "DU" to "DU", "BE" to "BE", "HM" to "HM",
            "HA" to "HA", "PA" to "PA", "AS" to "AS", "MI" to "MI", "BR" to "BR", "MC" to "MC", "LS" to "LS",
            "VI" to "VI", "HE" to "HE", "IR" to "IR", "L" to "LSE", "SW" to "SW", "TO" to "TO",
        )

        /** Euro venues for an ISIN, best first: Xetra, the other German ones, then the EU. */
        val EURO_EXCHANGES = listOf("XETRA", "F", "STU", "MU", "DU", "BE", "HM", "HA", "PA", "AS", "MI", "BR", "MC", "LS", "VI", "HE", "IR")

        private val ZONES = mapOf(
            "US" to "America/New_York", "LSE" to "Europe/London", "SW" to "Europe/Zurich", "TO" to "America/Toronto",
            "PA" to "Europe/Paris", "AS" to "Europe/Amsterdam", "MI" to "Europe/Rome", "BR" to "Europe/Brussels",
            "MC" to "Europe/Madrid", "LS" to "Europe/Lisbon", "VI" to "Europe/Vienna", "HE" to "Europe/Helsinki",
            "IR" to "Europe/Dublin",
        )

        /** A day's candle starts at the exchange's midnight, as Yahoo's and the desktop's do. */
        fun zoneOf(code: String): String = ZONES[code.substringAfterLast('.')] ?: "Europe/Berlin"

        /** `SAP.DE` -> `SAP.XETRA`, `AAPL` -> `AAPL.US`; null for crypto, indices, currencies and unknown exchanges. */
        fun mapSymbol(symbol: String): String? {
            if (isCrypto(symbol) || symbol.startsWith("^") || '=' in symbol) return null
            if ('.' !in symbol) return "$symbol.US"
            val exchange = EXCHANGES[symbol.substringAfterLast('.').uppercase()] ?: return null
            return symbol.substringBeforeLast('.') + "." + exchange
        }

        /** The best euro listing among search results (`[{"Code", "Exchange", "Currency"}]`). */
        fun euroListing(json: JsonElement): String? {
            val euro = json.arr.orEmpty().mapNotNull { it.obj }
                .filter { it.str("Currency")?.uppercase() == "EUR" && !it.str("Code").isNullOrEmpty() }
                .associate { it.str("Exchange") to it.str("Code")!! }
            return EURO_EXCHANGES.firstNotNullOfOrNull { ex -> euro[ex]?.let { "$it.$ex" } }
        }

        fun parseCandles(json: JsonElement, zone: String): List<Candle> = json.arr.orEmpty().mapNotNull { e ->
            val o = e.obj ?: return@mapNotNull null
            val day = o.str("date")?.let { Day.parse(it) } ?: return@mapNotNull null
            Candle(
                time = zonedMillis(day, 0, 0, zone),
                open = o["open"].num() ?: return@mapNotNull null,
                high = o["high"].num() ?: return@mapNotNull null,
                low = o["low"].num() ?: return@mapNotNull null,
                close = o["close"].num() ?: return@mapNotNull null,
                volume = o["volume"].num() ?: 0.0,
            )
        }.sortedBy { it.time }

        /** Days into weeks from the local Monday. */
        fun weeks(days: List<Candle>, zone: String): List<Candle> = days.groupBy { c ->
            val day = Day.ofMillis(c.time + 12 * 3_600_000L) // midday: the local date whatever the zone's offset
            day.plusDays(-day.weekday)
        }.map { (monday, group) ->
            Candle(zonedMillis(monday, 0, 0, zone), group.first().open, group.maxOf { it.high }, group.minOf { it.low }, group.last().close, group.sumOf { it.volume })
        }
    }
}

/** API keys of the data sources (not the brokers'), in the Android Keystore. */
class DataKeys(private val secrets: SecretStore) {
    var eodhd: String?
        get() = secrets.get(EODHD)?.takeIf { it.isNotBlank() }
        set(value) = if (value.isNullOrBlank()) secrets.remove(EODHD) else secrets.put(EODHD, value.trim())

    private companion object {
        const val EODHD = "data.eodhd.api_key"
    }
}
