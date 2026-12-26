// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.start

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.getJson
import io.github.damarxrider.tradebot.screener.IndexUniverses
import io.ktor.client.HttpClient
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val YAHOO = "Yahoo Finance"
private const val BINANCE = "Binance"
private const val BATCH = 20 // the most symbols Yahoo answers in one request
private const val POINTS = 40
private const val MIN_COMPANY = 10e9

private val JsonElement?.obj: JsonObject? get() = this as? JsonObject
private val JsonElement?.arr: JsonArray get() = this as? JsonArray ?: JsonArray(emptyList())
private val JsonElement?.str: String? get() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
private val JsonElement?.num: Double? get() = str?.toDoubleOrNull()?.takeIf { it.isFinite() }

/** One symbol of Yahoo's quote list; null without a price (desktop `parse_quote`). */
fun parseQuote(result: JsonElement, name: String = ""): MarketQuote? {
    val symbol = result.obj?.get("symbol").str ?: return null
    val answer = result.obj?.get("response").arr.firstOrNull().obj ?: return null
    val meta = answer["meta"].obj ?: return null
    val price = meta["regularMarketPrice"].num?.takeIf { it > 0 } ?: return null
    val closes = answer["indicators"].obj?.get("quote").arr.firstOrNull().obj?.get("close").arr.map { it.num }
    val known = closes.filterNotNull().toMutableList()
    if (closes.isNotEmpty() && closes.last() == null) known += price // the running day's candle has no close yet
    else if (known.isNotEmpty()) known[known.lastIndex] = price
    val before = known.getOrNull(known.size - 2)?.takeIf { it != 0.0 }
    val hours = meta["currentTradingPeriod"].obj?.get("regular").obj
    return MarketQuote(
        symbol, name.ifEmpty { meta["shortName"].str ?: symbol }, price,
        meta["regularMarketChangePercent"].num?.div(100) ?: before?.let { price / it - 1 },
        ((hours?.get("start").num ?: 0.0) * 1000).toLong(), ((hours?.get("end").num ?: 0.0) * 1000).toLong(), known.takeLast(POINTS),
    )
}

/** What the Start page shows (#440, desktop `markets.fetch` and `load`), the last answer kept in [store]. */
class StartClient(private val http: HttpClient, private val store: KeyValueStore, private val now: () -> Long) {
    /**
     * New figures, else the last ones with [Overview.error] saying why. What one source could not say this time stays
     * as it was. Never throws; main-safe.
     */
    suspend fun load(): Overview = withContext(Dispatchers.Default) {
        val before = stored()
        try {
            val new = fetch()
            new.copy(quotes = before?.quotes.orEmpty() + new.quotes, movers = before?.movers.orEmpty() + new.movers).also { store.put(KEY, write(it)) }
        } catch (e: MarketDataException) {
            (before ?: Overview()).copy(error = e.message ?: "no answer")
        }
    }

    private suspend fun fetch(): Overview = coroutineScope {
        val names = PLACES.associate { it.symbol to it.name } + OTHERS + COINS.mapValues { it.value.first } + FUNDS
        val batches = names.keys.chunked(BATCH).map { batch -> async { runCatchingData { quotes(batch, names) } } }
        val companies = async { runCatchingData { companies() }.getOrDefault(emptyList()) }
        val coins = async { runCatchingData { coins() }.getOrDefault(emptyMap()) }
        val answers = batches.awaitAll()
        if (answers.all { it.isFailure }) throw answers.first().exceptionOrNull()!!
        val found = answers.flatMap { it.getOrDefault(emptyList()) }.associateBy { it.symbol }.toMutableMap()
        if (found.isEmpty()) throw MarketDataException("$YAHOO sent no quotes")
        val traded = coins.await()
        for ((symbol, coin) in COINS) { // a coin's price is the exchange's, as in the rest of the app
            val q = traded[coin.second] ?: continue
            found[symbol] = found[symbol]?.copy(price = q.price, change = q.change) ?: q.copy(symbol = symbol, name = coin.first)
        }
        val movers = mapOf(
            Movers.Stocks to companies.await(), Movers.Funds to pickMovers(FUNDS.keys.mapNotNull { found[it] }), Movers.Coins to pickMovers(traded.values),
        )
        Overview(found, movers.filterValues { it.isNotEmpty() }, now())
    }

    /** A source that is down, or whose answer changed, is only missing. */
    private suspend fun <T> runCatchingData(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: MarketDataException) {
        Result.failure(e)
    }

    private suspend fun quotes(batch: List<String>, names: Map<String, String>): List<MarketQuote> {
        val symbols = batch.joinToString(",").encodeURLParameter()
        val answer = http.getJson(YAHOO, Url("https://query1.finance.yahoo.com/v7/finance/spark?symbols=$symbols&range=3mo&interval=1d"))
        return answer.obj?.get("spark").obj?.get("result").arr.mapNotNull { parseQuote(it, names[it.obj?.get("symbol").str].orEmpty()) }
    }

    /** US-listed companies worth over 10 billion dollars that moved most. */
    private suspend fun companies(): List<MarketQuote> = coroutineScope {
        listOf("day_gainers", "day_losers").map { kind ->
            async { http.getJson(YAHOO, Url("https://query1.finance.yahoo.com/v1/finance/screener/predefined/saved?scrIds=$kind&count=100")) }
        }.awaitAll().flatMap { it.obj?.get("finance").obj?.get("result").arr.firstOrNull().obj?.get("quotes").arr }.mapNotNull { row ->
            val o = row.obj ?: return@mapNotNull null
            val symbol = o["symbol"].str ?: return@mapNotNull null
            val price = o["regularMarketPrice"].num?.takeIf { it > 0 } ?: return@mapNotNull null
            val change = o["regularMarketChangePercent"].num ?: return@mapNotNull null
            if ((o["marketCap"].num ?: 0.0) < MIN_COMPANY) null else MarketQuote(symbol, (o["shortName"].str ?: symbol).trim(), price, change / 100)
        }.let(::pickMovers)
    }

    /** The largest coins with the change over 24 hours, as the phone's other pages have it. */
    private suspend fun coins(): Map<String, MarketQuote> {
        val pairs = (COINS.values.map { it.second } + IndexUniverses.first { it.id == "crypto_top" }.symbols).distinct().associateBy { it.replace("/", "") }
        val asked = pairs.keys.joinToString(",", "[", "]") { "\"$it\"" }.encodeURLParameter()
        return http.getJson(BINANCE, Url("https://api.binance.com/api/v3/ticker/24hr?symbols=$asked")).arr.mapNotNull { row ->
            val o = row.obj ?: return@mapNotNull null
            val pair = pairs[o["symbol"].str] ?: return@mapNotNull null
            val price = o["lastPrice"].num?.takeIf { it > 0 } ?: return@mapNotNull null
            MarketQuote(pair, pair.substringBefore('/'), price, o["priceChangePercent"].num?.div(100))
        }.associateBy { it.symbol }
    }

    /** The last answer, null when there is none this version can read. */
    fun stored(): Overview? = try {
        store.get(KEY)?.let { read(it) }
    } catch (e: IllegalArgumentException) { // malformed JSON or another version's fields
        null
    } catch (e: NoSuchElementException) {
        null
    }

    companion object {
        const val KEY = "start.overview"

        private fun write(q: MarketQuote) = buildJsonObject {
            put("symbol", q.symbol); put("name", q.name); put("price", q.price); put("change", q.change)
            put("opens", q.opens); put("closes", q.closes); put("points", JsonArray(q.points.map { JsonPrimitive(it) }))
        }

        internal fun write(o: Overview): String = buildJsonObject {
            put("fetched", o.fetched)
            put("quotes", JsonArray(o.quotes.values.map(::write)))
            put("movers", JsonObject(o.movers.entries.associate { (k, v) -> k.name to JsonArray(v.map(::write)) }))
        }.toString()

        private fun quote(e: JsonElement): MarketQuote = e.jsonObject.let { o ->
            fun long(key: String) = o.getValue(key).jsonPrimitive.content.toLong()
            MarketQuote(
                o.getValue("symbol").jsonPrimitive.content, o.getValue("name").jsonPrimitive.content, o.getValue("price").jsonPrimitive.content.toDouble(),
                o["change"].num, long("opens"), long("closes"), o.getValue("points").jsonArray.mapNotNull { it.num },
            )
        }

        internal fun read(text: String): Overview = Json.parseToJsonElement(text).jsonObject.let { o ->
            Overview(
                o.getValue("quotes").jsonArray.map(::quote).associateBy { it.symbol },
                o.getValue("movers").jsonObject.entries.associate { (k, v) -> Movers.valueOf(k) to v.jsonArray.map(::quote) },
                o.getValue("fetched").jsonPrimitive.content.toLong(),
            )
        }
    }
}
