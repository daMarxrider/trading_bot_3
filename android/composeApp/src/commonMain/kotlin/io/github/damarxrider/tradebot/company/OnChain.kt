// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.company

import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.MarketExtras
import io.github.damarxrider.tradebot.data.getJson
import io.ktor.client.HttpClient
import io.ktor.http.Url
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs

private const val SAME_PRICE = 0.15
private const val STALE_DAYS = 60
private const val WEEK_DAYS = 4
private const val LLAMA = "https://api.llama.fi"
private const val DAY_MILLIS = 86_400_000.0

private val METRICS = mapOf(
    "wallets" to "AdrActCnt", "transactions" to "TxCnt", "transfers" to "TxTfrCnt", "holders" to "AdrBalCnt", "paid" to "CapMVRVCur",
    "hash_rate" to "HashRate", "volume" to "volume_reported_spot_usd_1d",
)
private val EXTRA = listOf("PriceUSD", "FeeTotNtv", "FlowInExUSD", "FlowOutExUSD", "SplyExNtv", "SplyCur")

/** Where Coin Metrics has the chain's figures under another name. */
private val CM_NAMES = mapOf("AVAX" to "avaxc")
private val OWNER_IDS = mapOf(
    "BTC" to "bitcoin", "ETH" to "ethereum", "SOL" to "solana", "XRP" to "ripple", "BNB" to "binancecoin", "DOGE" to "dogecoin", "SUI" to "sui",
    "LINK" to "chainlink", "LTC" to "litecoin", "ADA" to "cardano", "TRX" to "tron", "AVAX" to "avalanche-2", "HYPE" to "hyperliquid",
)

/** A coin wrapped for another chain -> the coin itself: its network is always the native one. */
private val WRAPPED = mapOf("WBTC" to "BTC", "CBBTC" to "BTC", "WETH" to "ETH", "WSOL" to "SOL", "WBNB" to "BNB", "WAVAX" to "AVAX")

fun nativeCoin(coin: String): String = coin.uppercase().let { WRAPPED[it] ?: it }

/** The average of each week, dated by its Monday; weeks with less than four days of figures are left out. */
fun weekly(points: List<Pair<Day, Double?>>): List<Point> = points.filter { it.second != null }
    .groupBy({ it.first.plusDays(-it.first.weekday) }, { it.second!! }).filterValues { it.size >= WEEK_DAYS }
    .map { (day, values) -> day to values.average() }.sortedBy { it.first }

private val JsonElement?.obj: JsonObject? get() = this as? JsonObject
private val JsonElement?.arr: JsonArray get() = this as? JsonArray ?: JsonArray(emptyList())
private val JsonElement?.str: String? get() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
private val JsonElement?.num: Double? get() = str?.toDoubleOrNull()?.takeIf { it.isFinite() }
private fun seconds(e: JsonElement?): Day? = e.num?.let { Day.ofMillis((it * 1000).toLong()) }

/**
 * A coin's network and market over the years (desktop `tradebot.onchain`), every series as weekly averages. What is
 * traded on exchanges (added up over them) and what moves on the chain never mix, and the chain is always the coin's
 * own. A source that fails or doesn't know the coin leaves its series out; a source's coin is only taken at the same
 * price, as two coins can share a ticker.
 */
class OnChain(private val http: HttpClient) {
    private suspend fun get(url: String): JsonElement = http.getJson("On-chain", Url(url))

    private suspend fun <T> quietly(fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        fallback
    }

    private fun fits(there: Double?, price: Double?) = there != null && there > 0 && price != null && price > 0 && abs(there / price - 1) <= SAME_PRICE

    internal suspend fun coinMetrics(coin: String, price: Double?): Map<String, List<Point>> {
        suspend fun rows(asset: String): List<JsonObject> = get(
            "${MarketExtras.COINMETRICS_URL}?assets=${asset.lowercase()}&metrics=${(METRICS.values + EXTRA).joinToString(",")}&frequency=1d&page_size=10000" +
                "&ignore_unsupported_errors=true&ignore_forbidden_errors=true",
        ).obj?.get("data").arr.mapNotNull { it.obj }

        val data = rows(coin)
        if (!fits(data.asReversed().firstNotNullOfOrNull { it["PriceUSD"].num }, price)) return emptyMap()
        val own = CM_NAMES[coin]?.takeIf { "AdrActCnt" !in data.last() }?.let { name -> rows(name).associateBy { it["time"].str } }.orEmpty()
        val days = data.mapNotNull { r ->
            Day.parse(r["time"].str.orEmpty())?.let { d -> d to { key: String -> r[key].num ?: own[r["time"].str]?.get(key).num } }
        }
        fun series(value: ((String) -> Double?) -> Double?) = weekly(days.map { (d, f) -> d to value(f) })
        return METRICS.mapValues { (_, metric) -> series { it(metric) } } + mapOf(
            "fees" to series { f -> f("FeeTotNtv")?.let { a -> f("PriceUSD")?.let { a * it } } },
            "to_exchanges" to series { f -> f("FlowInExUSD")?.let { a -> f("FlowOutExUSD")?.let { a - it } } },
            "on_exchanges" to series { f -> f("SplyExNtv")?.let { a -> f("SplyCur")?.takeIf { it > 0 }?.let { a / it } } },
        )
    }

    private suspend fun bitcoinMoved(): Map<String, List<Point>> {
        val got = get("https://api.blockchain.info/charts/estimated-transaction-volume-usd?timespan=all&format=json&sampled=false").obj
        return mapOf("moved" to weekly(got?.get("values").arr.mapNotNull { p -> seconds(p.obj?.get("x"))?.let { it to p.obj?.get("y").num } }))
    }

    /** The figures of the chain that uses [coin] for its fees; the one with the most money when several do. */
    internal suspend fun chain(coin: String, price: Double?): Map<String, List<Point>> = coroutineScope {
        val chain = get("$LLAMA/v2/chains").arr.mapNotNull { it.obj }
            .filter { it["tokenSymbol"].str == coin && it["gecko_id"].str != null && (it["tvl"].num ?: 0.0) > 1e6 }.maxByOrNull { it["tvl"].num!! }
            ?: return@coroutineScope emptyMap()
        val there = get("https://coins.llama.fi/prices/current/coingecko:${chain["gecko_id"].str}").obj?.get("coins").obj?.values?.firstOrNull().obj?.get("price").num
        if (!fits(there, price)) return@coroutineScope emptyMap()
        val name = chain["name"].str.orEmpty()
        val path = name.encodeURLPathPart()
        suspend fun total(url: String) = weekly(get(url).obj?.get("totalDataChart").arr.mapNotNull { r -> seconds(r.arr.getOrNull(0))?.let { it to r.arr.getOrNull(1).num } })
        listOf<Pair<String, suspend () -> List<Point>>>(
            "deposits" to { weekly(get("$LLAMA/v2/historicalChainTvl/$path").arr.mapNotNull { r -> seconds(r.obj?.get("date"))?.let { it to r.obj?.get("tvl").num } }) },
            "chain_trades" to { total("$LLAMA/overview/dexs/$path?excludeTotalDataChartBreakdown=true") },
            "chain_fees" to { total("$LLAMA/summary/fees/${name.lowercase().replace(' ', '-').encodeURLPathPart()}?dataType=dailyFees") },
            "stablecoins" to {
                weekly(get("https://stablecoins.llama.fi/stablecoincharts/$path").arr.mapNotNull { r ->
                    seconds(r.obj?.get("date"))?.let { d -> d to r.obj?.get("totalCirculatingUSD").obj.orEmpty().values.sumOf { it.num ?: 0.0 } }
                })
            },
        ).map { (key, block) -> async { key to quietly(emptyList()) { block() } } }.awaitAll().toMap()
    }

    /** What a bet on a rise with borrowed money costs (below 0: earns), as a share of the bet a year. */
    internal suspend fun funding(coin: String): Map<String, List<Point>> {
        for (symbol in listOf("${coin}USDT", "1000${coin}USDT")) {
            val rates = quietly(JsonArray(emptyList())) { get("https://fapi.binance.com/fapi/v1/fundingRate?symbol=$symbol&limit=1000").arr }
            if (rates.size < 2) continue
            val days = rates.mapNotNull { it.obj }.groupBy({ (it["fundingTime"].num!! / DAY_MILLIS).toLong() }, { it["fundingRate"].num ?: 0.0 })
            // the first and the last day are cut short
            return mapOf("funding" to weekly(days.keys.sorted().drop(1).dropLast(1).map { Day.ofEpochDay(it) to days.getValue(it).sum() * 365 }))
        }
        return emptyMap()
    }

    private suspend fun mood(): Map<String, List<Point>> =
        mapOf("mood" to weekly(get(MarketExtras.FEAR_GREED_URL).obj?.get("data").arr.mapNotNull { d -> seconds(d.obj?.get("timestamp"))?.let { it to d.obj?.get("value").num } }))

    /** All series of [coin] (`BTC`) by name, those that go on until now. */
    suspend fun network(coin: String, price: Double?, today: Day): Map<String, List<Point>> = coroutineScope {
        val own = nativeCoin(coin)
        listOf<suspend () -> Map<String, List<Point>>>(
            { coinMetrics(own, price) },
            // Bitcoin isn't made for apps: hardly anything is traded on its chain, but the dollars sent are known
            { if (own == "BTC") bitcoinMoved() else chain(own, price) },
            { funding(own) },
            { mood() },
        ).map { async { quietly(emptyMap()) { it() } } }.awaitAll().fold(emptyMap<String, List<Point>>()) { a, b -> a + b }
            .filterValues { it.isNotEmpty() && today.epochDay - it.last().first.epochDay <= STALE_DAYS }
    }

    /** The companies known to hold the coin. */
    suspend fun owners(coin: String): Owners? = quietly(null) {
        val id = OWNER_IDS[nativeCoin(coin)] ?: return@quietly null
        val got = get("https://api.coingecko.com/api/v3/companies/public_treasury/$id").obj
        val found = got?.get("companies").arr.mapNotNull { it.obj }.mapNotNull { r ->
            val name = r["name"].str?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            r["total_holdings"].num?.takeIf { it > 0 }?.let { Owner(name, r["country"].str.orEmpty(), it, (r["percentage_of_total_supply"].num ?: 0.0) / 100) }
        }
        if (found.isEmpty()) null else Owners(got?.get("total_holdings").num, found.size, found.take(20))
    }
}
