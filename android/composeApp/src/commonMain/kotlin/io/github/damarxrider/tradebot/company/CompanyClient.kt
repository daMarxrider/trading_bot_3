// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.company

import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.getJson
import io.github.damarxrider.tradebot.news.yahooSymbol
import io.ktor.client.HttpClient
import io.ktor.http.URLBuilder
import io.ktor.http.appendPathSegments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlin.math.abs

private const val SOURCE = "Yahoo Finance"
private const val SHORT = 3_600_000L
private const val LONG = 12 * 3_600_000L

/** Two prices of one coin differ less than this. */
internal const val SAME_PRICE = 0.15
const val NOT_HERE = "This page shows companies, funds and coins. Ratios, indices, futures and currencies have no such figures."

/** A year's figure -> Yahoo's rows, the first one it has (desktop `ACCOUNTS`). */
private val ACCOUNTS = mapOf(
    "sales" to listOf("OperatingRevenue", "TotalRevenue"), "cost" to listOf("CostOfRevenue"), "gross" to listOf("GrossProfit"),
    "research" to listOf("ResearchAndDevelopment"), "selling" to listOf("SellingGeneralAndAdministration"), "operating" to listOf("OperatingIncome"),
    "tax" to listOf("TaxProvision"), "minority" to listOf("MinorityInterests"), "profit" to listOf("NetIncome"),
    "dividends" to listOf("CashDividendsPaid"), "buybacks" to listOf("RepurchaseOfCapitalStock"), "shares" to listOf("OrdinarySharesNumber"),
)
private val OTHERS = mapOf("US stocks" to "^GSPC", "Gold" to "GC=F", "Bitcoin" to "BTC-USD", "US government bonds" to "TLT", RATE to "^TNX")

private val JsonElement?.obj: JsonObject? get() = this as? JsonObject
private val JsonElement?.arr: JsonArray get() = this as? JsonArray ?: JsonArray(emptyList())
private val JsonElement?.str: String? get() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

/** Yahoo's `{"raw": 1.2, "fmt": "1.20"}` or a plain value. */
private val JsonElement?.plain: JsonPrimitive? get() = if (this is JsonObject) this["raw"].plain else (this as? JsonPrimitive)?.takeIf { it !is JsonNull }
private val JsonElement?.num: Double? get() = plain?.content?.toDoubleOrNull()?.takeIf { it.isFinite() }

private fun row(day: Day, vararg values: Double?) = buildJsonArray {
    add(JsonPrimitive(day.toString()))
    values.forEach { add(it?.let(::JsonPrimitive) ?: JsonNull) }
}

internal class DayPrice(val day: Day, val close: Double, val total: Double, val dividend: Double?)

/**
 * The company, fund or coin behind a symbol (desktop `company.load` and `load_more`). Yahoo's answers are put into the
 * desktop's raw form and read by [parseCompany]. Kept in memory while the app runs, the price side for an hour, the rest
 * for half a day. [priceOf]: a coin's price on the exchanges, which tells it from its namesakes at Yahoo.
 */
class CompanyClient(
    private val http: HttpClient,
    private val fundamentals: FundamentalsClient,
    private val now: () -> Long,
    private val priceOf: suspend (String) -> Double?,
) {
    private class Kept<T>(val value: T, val at: Long)

    private val companies = mutableMapOf<String, Kept<Company>>()
    private val more = mutableMapOf<String, Kept<Company>>()
    private val chain = OnChain(http)

    /** Never throws: [Company.error] says why there is nothing, or why an older one could not be renewed. Main-safe. */
    suspend fun load(symbol: String, refresh: Boolean = false): Company {
        if (!companySupported(symbol)) return Company(symbol, error = NOT_HERE)
        val kept = companies[symbol]
        if (kept != null && !refresh && now() - kept.at < SHORT) return kept.value
        return try {
            val c = withContext(Dispatchers.Default) { fetch(symbol) }
            when {
                c.kind != null -> c.also { companies[symbol] = Kept(it, now()) }
                kept != null -> kept.value
                '/' in symbol -> c.copy(error = "$SOURCE has no ${symbol.substringBefore('/')} at the price the exchanges give.")
                else -> c.copy(error = if (c.text("quoteType").isNotEmpty()) NOT_HERE else "$SOURCE doesn't know this symbol.")
            }
        } catch (e: MarketDataException) {
            kept?.value?.copy(error = e.message.orEmpty()) ?: Company(symbol, error = e.message.orEmpty())
        }
    }

    /** [c] with what takes longer: a coin's network, and for a fund too the prices to compare with. Never throws. */
    suspend fun loadMore(c: Company): Company {
        if (c.kind != Kind.Fund && c.kind != Kind.Coin) return c
        val kept = more[c.symbol]?.takeIf { now() - it.at < LONG }?.value
        val found = kept ?: withContext(Dispatchers.Default) {
            coroutineScope {
                val coin = c.symbol.substringBefore('/').takeIf { c.kind == Kind.Coin }
                val others = OTHERS.map { (name, ticker) -> async { name to prices(ticker, 3).map { it.day to it.close } } }
                val network = async { coin?.let { chain.network(it, c.num("regularMarketPrice"), Day.ofMillis(now())) }.orEmpty() }
                val owners = async { coin?.let { chain.owners(it) } }
                Company(c.symbol, others = others.awaitAll().filter { it.second.isNotEmpty() }.toMap(), network = network.await(), owners = owners.await())
            }
        }
        if (kept == null && (found.others.isNotEmpty() || found.network.isNotEmpty())) more[c.symbol] = Kept(found, now())
        return c.copy(others = found.others, network = found.network, owners = found.owners)
    }

    private suspend fun fetch(symbol: String): Company = coroutineScope {
        val ticker = if ('/' in symbol) coinTicker(symbol) ?: return@coroutineScope Company(symbol) else symbol
        val summary = async { fundamentals.summary(ticker, "price,summaryDetail,financialData,defaultKeyStatistics,assetProfile,topHoldings,earnings,earningsHistory,calendarEvents") }
        val quote = async { quietly { fundamentals.quoteFields(ticker) } }
        val history = async { prices(ticker, 6) }
        val accounts = async { if ('/' in symbol) JsonObject(emptyMap()) else quietly { accounts(ticker) } ?: JsonObject(emptyMap()) }
        val s = summary.await() ?: return@coroutineScope Company(symbol)
        parseCompany(symbol, rawForm(s, quote.await(), accounts.await(), history.await()))
    }

    private suspend fun <T> quietly(block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Yahoo's ticker for a coin at the exchanges' price, else one of its namesakes (`ARB11841-USD`); null when none fits. */
    private suspend fun coinTicker(symbol: String): String? {
        val first = yahooSymbol(symbol)
        val price = quietly { priceOf(symbol) } ?: return first
        suspend fun fits(ticker: String): Boolean {
            val there = quietly { fundamentals.quoteFields(ticker) }?.get("regularMarketPrice").num ?: return false
            return there > 0 && abs(there / price - 1) <= SAME_PRICE
        }
        if (fits(first)) return first
        val base = first.substringBefore('-')
        val quote = first.substringAfter('-')
        val pattern = Regex(Regex.escape(base) + "\\d+-" + Regex.escape(quote))
        val names = listOf(first, base).flatMap { query ->
            val url = URLBuilder("https://query1.finance.yahoo.com").apply {
                appendPathSegments("v1", "finance", "search")
                parameters.append("q", query)
                parameters.append("quotesCount", "20")
                parameters.append("newsCount", "0")
            }.build()
            quietly { http.getJson(SOURCE, url) }.obj?.get("quotes").arr.mapNotNull { it.obj?.get("symbol").str }
        }
        return names.distinct().filter { pattern.matches(it) }.firstOrNull { fits(it) }
    }

    /** Daily closes over [years]; empty when they can't be loaded, as the rest is still useful. */
    private suspend fun prices(ticker: String, years: Int): List<DayPrice> = quietly {
        val end = now() / 1000
        val url = URLBuilder("https://query1.finance.yahoo.com").apply {
            appendPathSegments("v8", "finance", "chart", ticker)
            parameters.append("interval", "1d")
            parameters.append("period1", (end - years * 31_557_600L).toString())
            parameters.append("period2", end.toString())
            parameters.append("events", "div")
        }.build()
        val r = http.getJson(SOURCE, url).obj?.get("chart").obj?.get("result").arr.firstOrNull().obj
        val offset = r?.get("meta").obj?.get("gmtoffset").num ?: 0.0
        fun day(stamp: Double) = Day.ofMillis(((stamp + offset) * 1000).toLong())
        val indicators = r?.get("indicators").obj
        val close = indicators?.get("quote").arr.firstOrNull().obj?.get("close").arr
        val total = indicators?.get("adjclose").arr.firstOrNull().obj?.get("adjclose").arr
        val paid = r?.get("events").obj?.get("dividends").obj.orEmpty().values.mapNotNull { d -> d.obj?.get("date").num?.let { day(it) to d.obj?.get("amount").num } }.toMap()
        r?.get("timestamp").arr.mapIndexedNotNull { i, t ->
            val c = close.getOrNull(i).num ?: return@mapIndexedNotNull null
            val d = day(t.num ?: return@mapIndexedNotNull null)
            DayPrice(d, c, total.getOrNull(i).num ?: c, paid[d])
        }
    }.orEmpty()

    private suspend fun accounts(ticker: String): JsonObject {
        val url = URLBuilder("https://query2.finance.yahoo.com").apply {
            appendPathSegments("ws", "fundamentals-timeseries", "v1", "finance", "timeseries", ticker)
            parameters.append("symbol", ticker)
            parameters.append("type", ACCOUNTS.values.flatten().joinToString(",") { "annual$it" })
            parameters.append("period1", "1483142400")
            parameters.append("period2", (now() / 1000).toString())
        }.build()
        return http.getJson(SOURCE, url).obj ?: JsonObject(emptyMap())
    }

    companion object {
        /** Yahoo's answers in the desktop's raw form. */
        internal fun rawForm(summary: JsonObject, quote: JsonObject?, accounts: JsonObject, prices: List<DayPrice>): JsonObject {
            val info = LinkedHashMap<String, JsonElement>()
            for (module in listOf("price", "summaryDetail", "financialData", "defaultKeyStatistics", "assetProfile")) {
                summary[module].obj?.forEach { (k, v) -> v.plain?.let { if (k !in info && !(k == "startDate" && it.num == null)) info[k] = it } }
            }
            info["regularMarketChangePercent"].num?.let { info["regularMarketChangePercent"] = JsonPrimitive(it * 100) } // a share here, percent in the quote
            quote?.forEach { (k, v) -> if (k !in info || k == "regularMarketPrice" || k == "regularMarketChangePercent") v.plain?.let { info[k] = it } }
            val rows = accounts["timeseries"].obj?.get("result").arr.mapNotNull { it.obj }.flatMap { r -> r.entries.filter { it.key.startsWith("annual") } }
                .associate { (k, v) -> k.removePrefix("annual") to v.arr }
            val years = LinkedHashMap<String, LinkedHashMap<String, JsonElement>>()
            for ((key, names) in ACCOUNTS) {
                val found = names.firstNotNullOfOrNull { n -> rows[n]?.takeIf { it.isNotEmpty() } }.orEmpty()
                for (v in found) {
                    val end = v.obj?.get("asOfDate").str ?: continue
                    v.obj?.get("reportedValue").plain?.let { years.getOrPut(end) { LinkedHashMap() }[key] = it }
                }
            }
            return buildJsonObject {
                put("info", JsonObject(info))
                put("years", JsonObject(years.mapValues { JsonObject(it.value) }))
                put("quarters", buildJsonArray {
                    // when a quarter was reported is only here, not in the longer earningsHistory
                    val reported = summary["earnings"].obj?.get("earningsChart").obj?.get("quarterly").arr.mapNotNull { it.obj }
                        .mapNotNull { q -> q["reportedDate"].num?.let { row(Day.ofMillis((it * 1000).toLong()), q["estimate"].num, q["actual"].num) } }
                    reported.forEach { add(it) }
                    if (reported.isEmpty()) summary["earningsHistory"].obj?.get("history").arr.mapNotNull { it.obj }.forEach { q ->
                        q["quarter"].num?.let { add(row(Day.ofMillis((it * 1000).toLong()), q["epsEstimate"].num, q["epsActual"].num)) }
                    }
                    val next = summary["calendarEvents"].obj?.get("earnings").obj
                    next?.get("earningsDate").arr.firstOrNull().num?.let { add(row(Day.ofMillis((it * 1000).toLong()), next?.get("earningsAverage").num, null)) }
                })
                summary["topHoldings"].obj?.let { put("fund", fundForm(it)) }
                put("prices", JsonArray(prices.map { row(it.day, it.close, it.total) }))
                put("dividends", JsonArray(prices.filter { (it.dividend ?: 0.0) > 0 }.map { row(it.day, it.dividend) }))
            }
        }

        private fun fundForm(top: JsonObject): JsonObject {
            /** `[{"technology": {"raw": 0.36}}, …]` */
            fun shares(key: String) = JsonObject(top[key].arr.flatMap { it.obj.orEmpty().entries }.mapNotNull { (k, v) -> v.plain?.let { k to it } }.toMap())
            val equity = top["equityHoldings"].obj
            val averages = listOf("priceToEarnings" to "earnings", "priceToBook" to "book", "priceToSales" to "sales", "priceToCashflow" to "cashflow")
                .flatMap { (from, to) -> listOf(from to to, "${from}Cat" to "category $to") }
                // Yahoo gives these ratios upside down, 0.045 for a price/earnings of 22
                .mapNotNull { (from, to) -> equity?.get(from).num?.takeIf { it != 0.0 }?.let { to to JsonPrimitive(if (it < 1) 1 / it else it) } }
            return buildJsonObject {
                put("classes", JsonObject(top.filterKeys { it.endsWith("Position") }.mapNotNull { (k, v) -> v.plain?.let { k to it } }.toMap()))
                put("sectors", shares("sectorWeightings"))
                put("ratings", shares("bondRatings"))
                put("averages", JsonObject(averages.toMap()))
                put("holdings", buildJsonArray {
                    top["holdings"].arr.mapNotNull { it.obj }.forEach { h ->
                        val share = h["holdingPercent"].plain ?: return@forEach
                        add(JsonArray(listOf(JsonPrimitive(h["symbol"].str.orEmpty()), JsonPrimitive(h["holdingName"].str.orEmpty()), share)))
                    }
                })
            }
        }
    }
}
