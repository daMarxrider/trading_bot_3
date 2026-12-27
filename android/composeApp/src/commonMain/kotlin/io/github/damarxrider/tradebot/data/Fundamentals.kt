// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.account.unitOf
import io.github.damarxrider.tradebot.ui.formatFixed
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.appendPathSegments
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** Valuation, margins, growth and dividend yield of a stock (desktop `fundamentals.Fundamentals`); null = unknown. */
data class Fundamentals(
    val name: String = "",
    val sector: String = "",
    val currency: String = "",
    val pe: Double? = null,
    val forwardPe: Double? = null,
    val ps: Double? = null,
    val profitMargin: Double? = null,
    val operatingMargin: Double? = null,
    val revenueGrowth: Double? = null,
    val earningsGrowth: Double? = null,
    /** Fraction of the price per year (0.02 = 2 %). */
    val dividendYield: Double? = null,
    val marketCap: Double? = null,
    /** Expected dividend per share over the next year (desktop `DividendInfo.forward_annual`), in the price's unit: pence for London. */
    val dividendRate: Double? = null,
    /** Paid per share during the last 12 months (`DividendInfo.trailing_annual`). */
    val trailingDividendRate: Double? = null,
    /** Yahoo's quote type: EQUITY, ETF, MUTUALFUND, CRYPTOCURRENCY, ... (desktop `Fundamentals.quote_type`, #285). */
    val quoteType: String = "",
) {
    /** (label, value, kind) of the shown fields in the desktop's order; kind is ratio, pct or money. */
    val fields: List<Triple<String, Double?, String>>
        get() = listOf(
            Triple("P/E", pe, "ratio"), Triple("Forward P/E", forwardPe, "ratio"), Triple("P/S", ps, "ratio"),
            Triple("Profit margin", profitMargin, "pct"), Triple("Operating margin", operatingMargin, "pct"),
            Triple("Revenue growth", revenueGrowth, "pct"), Triple("Earnings growth", earningsGrowth, "pct"),
            Triple("Dividend yield", dividendYield, "pct"), Triple("Market cap", marketCap, "money"),
        )

    val hasData: Boolean get() = fields.any { it.second != null }
}

/** One of a fund's largest holdings; [weight] is a fraction of the fund. */
data class FundHolding(val symbol: String, val name: String, val weight: Double)

/** A fund's largest holdings, as Yahoo lists them (usually ten; desktop `xray.Fund`, #421). */
data class Fund(val symbol: String, val holdings: List<FundHolding>, val fetched: Long = 0)

internal fun writeFund(f: Fund): String = buildJsonObject {
    put("t", f.fetched.toString())
    put("h", buildJsonArray { f.holdings.forEach { h -> add(buildJsonArray { add(JsonPrimitive(h.symbol)); add(JsonPrimitive(h.name)); add(JsonPrimitive(h.weight)) }) } })
}.toString()

internal fun readFund(symbol: String, text: String): Fund? = runCatching {
    val o = Json.parseToJsonElement(text).jsonObject
    Fund(symbol, o.getValue("h").jsonArray.map { val a = it.jsonArray; FundHolding(a[0].jsonPrimitive.content, a[1].jsonPrimitive.content, a[2].jsonPrimitive.content.toDouble()) },
        o.getValue("t").jsonPrimitive.content.toLong())
}.getOrNull()

/** An earnings, split or ex-dividend date (desktop `fundamentals.Event`). */
data class CorporateEvent(val day: Day, val kind: String, val label: String, val value: Double? = null)

/** What is known about [symbol]: fundamentals and events, when fetched, or why there is nothing ([error]). */
data class Snapshot(
    val symbol: String,
    val fundamentals: Fundamentals = Fundamentals(),
    val events: List<CorporateEvent> = emptyList(),
    val fetched: Long = 0,
    val error: String = "",
    /** Payment date of the next dividend, when Yahoo has it (desktop `Snapshot.dividend_pay`, #270). */
    val dividendPay: Day? = null,
) {
    fun nextEarnings(today: Day): Day? = events.filter { it.kind == "earnings" && it.day >= today }.minOfOrNull { it.day }

    /** The first event of [kind] on or after [today] (desktop `Snapshot.next_event`). */
    fun nextEvent(kind: String, today: Day): CorporateEvent? =
        events.filter { it.kind == kind && it.day >= today }.minWithOrNull(compareBy({ it.day }, { it.label }))
    val earnings: List<Day> get() = events.filter { it.kind == "earnings" }.map { it.day }
}

object FundamentalsParser {
    val KINDS = listOf("earnings", "split", "dividend")
    val LETTERS = mapOf("earnings" to "E", "split" to "S", "dividend" to "D")

    /** Fundamentals exist for stocks only: not crypto pairs, ratio symbols ("KO:PEP") or indices. */
    fun supported(symbol: String): Boolean = symbol.isNotEmpty() && '/' !in symbol && ':' !in symbol && !symbol.startsWith("^")

    private fun JsonElement?.raw(): Double? = when (this) {
        null, JsonNull -> null
        is JsonObject -> this["raw"].raw()
        is JsonPrimitive -> content.toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    private fun JsonObject.module(name: String): JsonObject? = this[name] as? JsonObject

    private fun JsonObject.text(module: String, key: String): String? =
        (module(module)?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

    /** quoteSummary's result (modules price, summaryDetail, financialData, defaultKeyStatistics, assetProfile). */
    fun parseFundamentals(r: JsonObject): Fundamentals {
        val sd = r.module("summaryDetail")
        val fd = r.module("financialData")
        val ks = r.module("defaultKeyStatistics")
        val pr = r.module("price")
        val price = fd?.get("currentPrice").raw() ?: pr?.get("regularMarketPrice").raw() ?: sd?.get("previousClose").raw()
        // Yahoo's rates are in a main unit where the price is in pence (#418): dividendRate in the listing's currency, the
        // trailing rate (and the yield made from it) in the currency of the accounts, no use when that is another one
        val currency = r.text("price", "currency").orEmpty()
        val (unit, divisor) = unitOf(currency)
        val same = (r.text("financialData", "financialCurrency") ?: unit).uppercase() == unit
        val trailing = sd?.get("trailingAnnualDividendRate").raw()?.takeIf { same }?.times(divisor)
        val rate = sd?.get("dividendRate").raw()?.takeIf { it != 0.0 }?.times(divisor) ?: trailing?.takeIf { it != 0.0 }
        val dy = if (rate != null && price != null && price != 0.0) rate / price
        else sd?.get("trailingAnnualDividendYield").raw()?.takeIf { same }?.times(divisor)
        val pe = sd?.get("trailingPE").raw()
        return Fundamentals(
            name = r.text("price", "longName") ?: r.text("price", "shortName").orEmpty(),
            sector = r.text("assetProfile", "sector").orEmpty(),
            currency = currency,
            pe = pe?.takeIf { it > 0 }, // a loss-making company has no meaningful P/E
            forwardPe = sd?.get("forwardPE").raw() ?: ks?.get("forwardPE").raw(),
            ps = sd?.get("priceToSalesTrailing12Months").raw(),
            profitMargin = fd?.get("profitMargins").raw() ?: ks?.get("profitMargins").raw(),
            operatingMargin = fd?.get("operatingMargins").raw(),
            revenueGrowth = fd?.get("revenueGrowth").raw(),
            earningsGrowth = fd?.get("earningsGrowth").raw(),
            dividendYield = dy,
            marketCap = sd?.get("marketCap").raw() ?: pr?.get("marketCap").raw(),
            dividendRate = rate,
            trailingDividendRate = trailing,
            quoteType = r.text("price", "quoteType").orEmpty(),
        )
    }

    /** Earnings (reported and next) and the next ex-dividend date from quoteSummary (modules earnings, calendarEvents). */
    fun parseSummaryEvents(r: JsonObject): List<CorporateEvent> {
        val out = mutableSetOf<CorporateEvent>()
        val quarterly = (r.module("earnings")?.module("earningsChart")?.get("quarterly") as? JsonArray).orEmpty()
        for (q in quarterly) (q as? JsonObject)?.get("reportedDate").raw()?.let { out += CorporateEvent(dayOf(it), "earnings", "Earnings") }
        val cal = r.module("calendarEvents")
        (cal?.module("earnings")?.get("earningsDate") as? JsonArray).orEmpty().forEach { e ->
            e.raw()?.let { out += CorporateEvent(dayOf(it), "earnings", "Earnings") }
        }
        cal?.get("exDividendDate").raw()?.let { out += CorporateEvent(dayOf(it), "dividend", "Ex-dividend") }
        return out.toList()
    }

    /** The next dividend's payment date from quoteSummary's calendarEvents (Yahoo's `dividendDate`). */
    fun parseDividendPay(r: JsonObject): Day? = r.module("calendarEvents")?.get("dividendDate").raw()?.let { dayOf(it) }

    /** A fund's largest holdings from quoteSummary's module topHoldings; empty without them. */
    fun parseHoldings(r: JsonObject?): List<FundHolding> =
        (r?.module("topHoldings")?.get("holdings") as? JsonArray).orEmpty().mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val weight = o["holdingPercent"].raw()?.takeIf { it > 0 && it <= 1 } ?: return@mapNotNull null
            fun text(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            val symbol = text("symbol")
            val name = text("holdingName")
            if (symbol.isEmpty() && name.isEmpty()) null else FundHolding(symbol, name, weight)
        }

    /** Splits and dividends from the chart endpoint's `events` (events=div,splits). */
    fun parseChartEvents(events: JsonObject?): List<CorporateEvent> {
        val out = mutableListOf<CorporateEvent>()
        (events?.get("splits") as? JsonObject)?.values?.forEach { e ->
            val o = e as? JsonObject ?: return@forEach
            val num = o["numerator"].raw()
            val den = o["denominator"].raw()
            val date = o["date"].raw() ?: return@forEach
            if (num == null || den == null || num == 0.0 || den == 0.0) return@forEach
            val v = num / den
            out += CorporateEvent(dayOf(date), "split", if (v >= 1) "Split ${formatG(v)}:1" else "Reverse split 1:${formatG(1 / v)}", v)
        }
        (events?.get("dividends") as? JsonObject)?.values?.forEach { e ->
            val o = e as? JsonObject ?: return@forEach
            val v = o["amount"].raw()?.takeIf { it != 0.0 } ?: return@forEach
            val date = o["date"].raw() ?: return@forEach
            out += CorporateEvent(dayOf(date), "dividend", "Ex-dividend ${formatG(v, 4)}", v)
        }
        return out
    }

    /**
     * All events, one per (day, kind, label) and sorted, as the desktop's `parse_events`: an ex-dividend date with a
     * known amount drops the bare "Ex-dividend" of the same day.
     */
    fun combine(summary: List<CorporateEvent>, chart: List<CorporateEvent>): List<CorporateEvent> {
        val withAmount = chart.filter { it.kind == "dividend" }.map { it.day }.toSet()
        return (chart + summary.filterNot { it.kind == "dividend" && it.label == "Ex-dividend" && it.day in withAmount })
            .distinctBy { Triple(it.day, it.kind, it.label) }
            .sortedWith(compareBy({ it.day }, { KINDS.indexOf(it.kind) }, { it.label }))
    }

    private fun dayOf(epochSeconds: Double): Day = Day.ofMillis((epochSeconds * 1000).toLong())

    /**
     * Python's `{v:g}` / `{v:.4g}`: [digits] significant digits without trailing zeros, in exponent form
     * ("1.235e+04") when the exponent is below -4 or at least [digits], as Python does.
     */
    fun formatG(v: Double, digits: Int = 6): String {
        if (v == 0.0 || !v.isFinite()) return if (v == 0.0) "0" else v.toString()
        var exp = floor(log10(abs(v))).toInt()
        val scaled = kotlin.math.round(v / 10.0.pow(exp - digits + 1)) // the significant digits as an integer
        if (abs(scaled) >= 10.0.pow(digits)) exp += 1 // rounding carried into another digit (9.9999 -> 10)
        fun trim(s: String) = if ('.' in s) s.trimEnd('0').trimEnd('.') else s
        if (exp < -4 || exp >= digits) {
            val mantissa = v / 10.0.pow(exp)
            val m = trim(plain(mantissa, digits - 1))
            return m + "e" + (if (exp < 0) "-" else "+") + abs(exp).toString().padStart(2, '0')
        }
        return trim(plain(v, (digits - 1 - exp).coerceIn(0, 15)))
    }

    /** [v] with [decimals] decimals, no thousands separators (Python's "f" format for the magnitudes `g` uses). */
    private fun plain(v: Double, decimals: Int): String {
        val scaled = kotlin.math.round(abs(v) * 10.0.pow(decimals)).toLong()
        val digits = scaled.toString().padStart(decimals + 1, '0')
        val whole = digits.dropLast(decimals)
        val frac = digits.takeLast(decimals)
        return (if (v < 0 && scaled != 0L) "-" else "") + whole + if (decimals > 0) ".$frac" else ""
    }

    /** "21.4", "12.3%", "2,950.1B": a field's value as the desktop's `format_value`. */
    fun format(kind: String, v: Double?): String = when {
        v == null || !v.isFinite() -> "–"
        kind == "pct" -> formatFixed(v * 100, 1) + "%"
        kind == "money" -> if (abs(v) >= 1e8) formatFixed(v / 1e9, 1) + "B" else formatFixed(v / 1e6, 1) + "M"
        else -> formatFixed(v, 1)
    }
}

private const val REFUSED_MS = 5_000L

/**
 * Yahoo's quoteSummary needs a cookie and a "crumb" (the chart endpoint doesn't): one session per app run, renewed
 * once when Yahoo refuses it. Snapshots are kept a day in [store] (`fund.<symbol>`), as the desktop's disk cache.
 */
class FundamentalsClient(
    private val http: HttpClient,
    private val store: KeyValueStore,
    private val now: () -> Long,
    private val baseUrl: String = "https://query1.finance.yahoo.com",
    private val cookieUrl: String = "https://fc.yahoo.com",
) {
    private val lock = Mutex()
    private var session: Pair<String, String>? = null // cookie header, crumb

    private var refused: Pair<Long, MarketDataException>? = null // when no session could be had, and why

    /** The session, a new one when Yahoo refused the [old] one. Many ask at once (#452): one opens it, or fails, for all. */
    private suspend fun session(old: Pair<String, String>? = null): Pair<String, String> = lock.withLock {
        session?.let { if (it !== old) return it }
        refused?.let { (at, why) -> if (now() - at in 0 until REFUSED_MS) throw why }
        try {
            open().also { session = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val why = e as? MarketDataException ?: MarketDataException("$SOURCE: ${e.message ?: e::class.simpleName}", e)
            refused = now() to why
            throw why
        }
    }

    private suspend fun open(): Pair<String, String> {
        val cookies = http.get(cookieUrl).headers.getAll(HttpHeaders.SetCookie).orEmpty()
        val cookie = cookies.joinToString("; ") { it.substringBefore(';') }
        if (cookie.isEmpty()) throw MarketDataException("$SOURCE: no session cookie")
        val response = http.get("$baseUrl/v1/test/getcrumb") { header(HttpHeaders.Cookie, cookie) }
        val crumb = response.bodyAsText().trim()
        if (!response.status.isSuccess() || crumb.isEmpty() || crumb.startsWith("{") || crumb.length > 64) {
            throw MarketDataException("$SOURCE: no crumb (HTTP ${response.status.value})")
        }
        return cookie to crumb
    }

    /** quoteSummary's answer for [modules]; null when Yahoo has none of them for [symbol] (its 404), a throw when it fails. */
    internal suspend fun summary(symbol: String, modules: String): JsonObject? = signed(symbol, "quoteSummary") {
        appendPathSegments("v10", "finance", "quoteSummary", symbol)
        parameters.append("modules", modules)
    }

    /** The quote's fields, some of which quoteSummary doesn't have (a fund's fee); null when Yahoo doesn't know [symbol]. */
    internal suspend fun quoteFields(symbol: String): JsonObject? = signed(symbol, "quoteResponse") {
        appendPathSegments("v7", "finance", "quote")
        parameters.append("symbols", symbol)
    }

    /** The answer of Yahoo's screener to [question]: `quotes`, and `total`, how many there are. */
    internal suspend fun screen(question: String): JsonObject = signed("the screener", "finance", question) {
        appendPathSegments("v1", "finance", "screener")
        listOf("formatted" to "false", "lang" to "en-US", "region" to "US").forEach { (k, v) -> parameters.append(k, v) }
    } ?: throw MarketDataException("$SOURCE: HTTP 404 for the screener")

    /** The first result of [answer] from an address that needs the session, [question] posted to it if there is one; null for a 404. */
    private suspend fun signed(symbol: String, answer: String, question: String? = null, address: URLBuilder.() -> Unit): JsonObject? {
        var used: Pair<String, String>? = null
        for (attempt in 0..1) {
            val (cookie, crumb) = session(used).also { used = it }
            val url = URLBuilder(baseUrl).apply {
                address()
                parameters.append("crumb", crumb)
            }.build()
            val response = try {
                if (question == null) http.get(url) { header(HttpHeaders.Cookie, cookie) } else http.post(url) {
                    header(HttpHeaders.Cookie, cookie)
                    contentType(ContentType.Application.Json)
                    setBody(question)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw MarketDataException("$SOURCE: ${e.message ?: e::class.simpleName}", e)
            }
            if (response.status.value == 401 && attempt == 0) continue // the crumb expired
            val text = response.bodyAsText()
            if (response.status.value == 404) return null
            if (!response.status.isSuccess()) throw MarketDataException("$SOURCE: HTTP ${response.status.value} for $symbol")
            return runCatching { Json.parseToJsonElement(text).jsonObject[answer]!!.jsonObject["result"]!!.jsonArray[0].jsonObject }
                .getOrElse { throw MarketDataException("$SOURCE: no data for $symbol") }
        }
        throw MarketDataException("$SOURCE: refused")
    }

    private suspend fun chartEvents(symbol: String): JsonObject? {
        val url = URLBuilder(baseUrl).apply {
            appendPathSegments("v8", "finance", "chart", symbol)
            parameters.append("interval", "1mo")
            // explicit dates, not range=max: for a long history Yahoo answers range=max with 3-month bars and drops
            // the dividends after 2004 (KO: 169 events, none 2005-2025); 1950 to now gives them all (#270)
            parameters.append("period1", "-631152000")
            parameters.append("period2", (now() / 1000).toString())
            parameters.append("events", "div,splits")
        }.build()
        return http.getJson(SOURCE, url).obj?.get("chart")?.obj?.get("result")?.arr?.firstOrNull()?.obj?.get("events")?.obj
    }

    /**
     * The snapshot of [symbol], from the day-old cache or fetched; never throws ([Snapshot.error] says why it's empty).
     * Main-safe (#359): the stored snapshot and the answers are read and parsed on [Dispatchers.Default].
     */
    suspend fun load(symbol: String, refresh: Boolean = false): Snapshot = withContext(Dispatchers.Default) { loadHere(symbol, refresh) }

    private suspend fun loadHere(symbol: String, refresh: Boolean): Snapshot {
        if (!FundamentalsParser.supported(symbol)) return Snapshot(symbol, error = "No fundamentals for crypto, indices or ratios")
        if (!refresh) read(symbol)?.takeIf { now() - it.fetched < CACHE_MILLIS }?.let { return it }
        return try {
            val r = summary(symbol, "price,summaryDetail,financialData,defaultKeyStatistics,assetProfile,calendarEvents,earnings")
                ?: throw MarketDataException("$SOURCE: HTTP 404 for $symbol")
            val chart = runCatching { chartEvents(symbol) }.getOrNull()
            val snap = Snapshot(
                symbol,
                FundamentalsParser.parseFundamentals(r),
                FundamentalsParser.combine(FundamentalsParser.parseSummaryEvents(r), FundamentalsParser.parseChartEvents(chart)),
                now(),
                dividendPay = FundamentalsParser.parseDividendPay(r),
            )
            write(snap)
            snap
        } catch (e: MarketDataException) {
            read(symbol)?.copy(error = e.message.orEmpty()) ?: Snapshot(symbol, error = e.message.orEmpty())
        }
    }

    /**
     * The largest holdings of a fund (desktop `xray.load`, #421), kept a week; empty for one Yahoo lists none for. When
     * Yahoo can't be reached, the kept ones however old, else null. Never throws; main-safe.
     */
    suspend fun fund(symbol: String): Fund? = withContext(Dispatchers.Default) {
        val kept = store.get(FUND_KEY + symbol)?.let { readFund(symbol, it) }
        if (kept != null && now() - kept.fetched < FUND_MILLIS) return@withContext kept
        try {
            Fund(symbol, FundamentalsParser.parseHoldings(summary(symbol, "topHoldings")), now()).also { store.put(FUND_KEY + symbol, writeFund(it)) }
        } catch (e: MarketDataException) {
            kept
        }
    }

    private fun read(symbol: String): Snapshot? = runCatching {
        val o = Json.parseToJsonElement(store.get(KEY + symbol) ?: return null).jsonObject
        val f = o.getValue("f").jsonObject
        fun n(k: String) = (f[k] as? JsonPrimitive)?.content?.toDoubleOrNull()
        fun s(k: String) = (f[k] as? JsonPrimitive)?.content.orEmpty()
        // before version 2 the dividend figures of a pence listing were 100 times too small (#418): unknown until fetched again
        val wrong = (o["v"] as? JsonPrimitive)?.content?.toIntOrNull().let { it == null || it < CACHE_VERSION } && unitOf(s("currency")).second != 1.0
        fun dividend(k: String) = if (wrong) null else n(k)
        Snapshot(
            symbol,
            Fundamentals(s("name"), s("sector"), s("currency"), n("pe"), n("forwardPe"), n("ps"), n("profitMargin"), n("operatingMargin"),
                n("revenueGrowth"), n("earningsGrowth"), dividend("dividendYield"), n("marketCap"),
                dividend("dividendRate"), dividend("trailingDividendRate"), s("quoteType")),
            o.getValue("e").jsonArray.map {
                val a = it.jsonArray
                CorporateEvent(Day.parse(a[0].jsonPrimitive.content)!!, a[1].jsonPrimitive.content, a[2].jsonPrimitive.content, a[3].jsonPrimitive.content.toDoubleOrNull())
            },
            if (wrong) 0L else o.getValue("t").jsonPrimitive.content.toLong(),
            dividendPay = (o["p"] as? JsonPrimitive)?.content?.let { Day.parse(it) },
        )
    }.getOrNull()

    private fun write(s: Snapshot) {
        val f = s.fundamentals
        store.put(KEY + s.symbol, buildJsonObject {
            put("v", CACHE_VERSION)
            put("f", buildJsonObject {
                put("name", f.name); put("sector", f.sector); put("currency", f.currency); put("quoteType", f.quoteType)
                listOf("pe" to f.pe, "forwardPe" to f.forwardPe, "ps" to f.ps, "profitMargin" to f.profitMargin,
                    "operatingMargin" to f.operatingMargin, "revenueGrowth" to f.revenueGrowth, "earningsGrowth" to f.earningsGrowth,
                    "dividendYield" to f.dividendYield, "marketCap" to f.marketCap,
                    "dividendRate" to f.dividendRate, "trailingDividendRate" to f.trailingDividendRate).forEach { (k, v) -> if (v != null) put(k, v) }
            })
            put("e", buildJsonArray { s.events.forEach { e -> add(buildJsonArray { add(JsonPrimitive(e.day.toString())); add(JsonPrimitive(e.kind)); add(JsonPrimitive(e.label)); add(JsonPrimitive(e.value?.toString() ?: "")) }) } })
            put("t", s.fetched.toString())
            s.dividendPay?.let { put("p", it.toString()) }
        }.toString())
    }

    companion object {
        const val SOURCE = "Yahoo fundamentals"
        const val KEY = "fund."
        const val FUND_KEY = "fund.holdings:" // no symbol has a colon here, so a snapshot's key never meets it
        const val FUND_MILLIS = 7 * 24 * 3_600_000L
        const val CACHE_VERSION = 2
        const val CACHE_MILLIS = 24 * 3_600_000L
    }
}
