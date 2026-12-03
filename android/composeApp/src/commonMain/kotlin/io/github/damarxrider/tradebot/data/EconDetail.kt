// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

/** An official monthly series: [how] is "level" (the figure), "mom" / "yoy" (percent change) or "diff" (thousands). */
data class EconSeries(val source: String, val code: String, val how: String) {
    val unit: String get() = if (how == "diff") "K" else "%"
}

/** The series: code -> ("2026-10" -> value). */
typealias EconValues = Map<String, Map<String, Double>>

data class EconRelease(val month: String, val time: Long?, val actual: String, val forecast: String, val diff: Double?)

data class EconMove(val time: Long, val hour: Double?, val day: Double?)

/**
 * What a calendar event's detail shows (#266); the desktop's `econ_detail.py`, rules and texts (golden tests,
 * `android/tools/econ_goldens.py`). Actual values: the US Bureau of Labor Statistics and Eurostat, by month, later
 * revisions included.
 */
object EconDetail {
    val SOURCE_NAMES = mapOf("bls" to "US Bureau of Labor Statistics", "eurostat" to "Eurostat")

    private const val MARKETS_US = "Usually moves the dollar, US index futures, gold and large crypto pairs within minutes."
    private const val MARKETS_EU = "Usually moves the euro, European index futures and bond yields."
    private const val MARKETS = "Usually moves the currency it is about, and that country's indices and bond yields."

    private val ABOUT = listOf(
        Regex("adp ") to
            "A private payroll firm's estimate of the jobs US companies added last month, out before the official jobs report.",
        Regex("non-?farm") to
            "How many jobs US employers outside farming added or cut last month. A strong number points to a firm economy and makes rate cuts less likely.",
        Regex("unemployment claims|jobless claims") to
            "How many people filed for unemployment benefits for the first time last week. Rising claims point to a cooling job market.",
        Regex("unemployment rate") to
            "The share of people who want work and have none. A rise points to a weakening economy.",
        Regex("average (hourly )?earnings") to
            "How much pay per hour changed. Fast pay growth can keep inflation up.",
        Regex("core pce|pce price") to
            "The price index the US central bank targets. Core leaves out food and energy.",
        Regex("core cpi") to
            "How consumer prices changed without food and energy: the steadier measure of inflation.",
        Regex("cpi|consumer price|inflation rate") to
            "How consumer prices changed. Higher inflation than expected makes higher interest rates more likely.",
        Regex("ppi|producer price") to
            "How the prices producers charge changed, an early sign of consumer inflation.",
        Regex("fomc|federal funds") to
            "The US central bank's interest rate decision and what it says about the next ones.",
        Regex("interest rate|rate decision|rate statement|monetary policy|refinancing|cash rate|bank rate") to
            "A central bank's decision on its interest rate and what it says about the next ones.",
        Regex("gdp") to
            "How much the economy grew or shrank: the broadest measure of activity.",
        Regex("pmi") to
            "A survey of purchasing managers. Above 50 means activity grew, below 50 that it shrank.",
        Regex("retail sales") to
            "How much shops sold: the pulse of consumer spending.",
    )

    private val TOPIC = listOf(
        "rates" to Regex("interest rate|rate decision|rate statement|monetary policy|fomc|federal funds|refinancing|cash rate|bank rate"),
        "inflation" to Regex("cpi|consumer price|inflation|ppi|producer price|pce"),
        "jobs" to Regex("non-?farm|unemployment|employment|payroll|adp |earnings|claimant|jobless"),
        "growth" to Regex("gdp|pmi|retail sales|industrial production|manufacturing|durable goods|trade balance"),
    )

    private val SERIES = mapOf(
        ("USD" to "non-farm employment change") to EconSeries("bls", "CES0000000001", "diff"),
        ("USD" to "unemployment rate") to EconSeries("bls", "LNS14000000", "level"),
        ("USD" to "average hourly earnings m/m") to EconSeries("bls", "CES0500000003", "mom"),
        ("USD" to "cpi m/m") to EconSeries("bls", "CUSR0000SA0", "mom"),
        ("USD" to "core cpi m/m") to EconSeries("bls", "CUSR0000SA0L1E", "mom"),
        ("USD" to "cpi y/y") to EconSeries("bls", "CUUR0000SA0", "yoy"),
        ("USD" to "ppi m/m") to EconSeries("bls", "WPSFD4", "mom"),
        ("USD" to "core ppi m/m") to EconSeries("bls", "WPSFD49104", "mom"),
        ("EUR" to "cpi y/y") to EconSeries("eurostat", "TOTAL", "level"),
        ("EUR" to "cpi flash estimate y/y") to EconSeries("eurostat", "TOTAL", "level"),
        ("EUR" to "core cpi y/y") to EconSeries("eurostat", "TOT_X_NRG_FOOD", "level"),
        ("EUR" to "core cpi flash estimate y/y") to EconSeries("eurostat", "TOT_X_NRG_FOOD", "level"),
        ("EUR" to "final cpi y/y") to EconSeries("eurostat", "TOTAL", "level"),
        ("EUR" to "final cpi flash estimate y/y") to EconSeries("eurostat", "TOTAL", "level"),
        ("EUR" to "final core cpi y/y") to EconSeries("eurostat", "TOT_X_NRG_FOOD", "level"),
        ("EUR" to "final core cpi flash estimate y/y") to EconSeries("eurostat", "TOT_X_NRG_FOOD", "level"),
    )

    val BLS_CODES = SERIES.values.filter { it.source == "bls" }.map { it.code }.distinct().sorted()
    val EUROSTAT_CODES = SERIES.values.filter { it.source == "eurostat" }.map { it.code }.distinct().sorted()

    fun topic(title: String): String {
        val t = title.lowercase()
        return TOPIC.firstOrNull { it.second.containsMatchIn(t) }?.first ?: "other"
    }

    /** What it is ("" when unexplained) and what it usually moves. */
    fun about(title: String, country: String): Pair<String, String> {
        val t = title.lowercase()
        val what = ABOUT.firstOrNull { it.first.containsMatchIn(t) }?.second.orEmpty()
        return what to when (country) { "USD" -> MARKETS_US; "EUR" -> MARKETS_EU; else -> MARKETS }
    }

    fun seriesFor(e: EconEvent): EconSeries? = SERIES[e.country to e.title.trim().lowercase()]

    private fun month(time: Long): String = Day.ofMillis(time).toString().take(7)

    private fun shift(month: String, by: Int): String {
        val m = month.take(4).toInt() * 12 + month.substring(5, 7).toInt() - 1 + by
        return "${m / 12}-${(m % 12 + 1).toString().padStart(2, '0')}"
    }

    /** The month a release reports: the one before it; Eurostat's flash comes out at the end of its own month. */
    fun referenceMonth(e: EconEvent): String {
        val own = month(e.time)
        return if (e.country == "EUR" && Day.ofMillis(e.time).day >= 25) own else shift(own, -1)
    }

    private fun round1(v: Double): Double = (v * 10).roundToLong() / 10.0

    fun monthValue(series: EconSeries, values: EconValues, month: String): Double? {
        val got = values[series.code].orEmpty()
        val now = got[month] ?: return null
        if (series.how == "level") return round1(now)
        val before = got[shift(month, if (series.how == "yoy") -12 else -1)]
        if (before == null || before == 0.0) return null
        return if (series.how == "diff") (now - before).roundToLong().toDouble() else round1((now / before - 1) * 100)
    }

    fun actual(e: EconEvent, values: EconValues, now: Long): Double? {
        val series = seriesFor(e)
        if (series == null || e.time > now) return null
        return monthValue(series, values, referenceMonth(e))
    }

    private fun fixed1(v: Double): String {
        val tenths = abs(v * 10).roundToLong()
        return (if (v < 0 && tenths != 0L) "-" else "") + "${tenths / 10}.${tenths % 10}"
    }

    fun text(value: Double?, unit: String): String = when {
        value == null -> "—"
        unit == "K" -> "${value.roundToLong()}K"
        else -> fixed1(value) + unit
    }

    private val NUMBER = Regex("""^\s*(-?\d+(?:\.\d+)?)\s*([%KMBT]?)\s*$""")

    fun parseNumber(raw: String): Pair<Double, String>? = NUMBER.find(raw)?.let { it.groupValues[1].toDouble() to it.groupValues[2] }

    fun surprise(value: Double?, forecast: String, unit: String): Double? {
        val parsed = parseNumber(forecast)
        if (value == null || parsed == null || parsed.second != unit) return null
        return round1(value - parsed.first)
    }

    fun surpriseText(diff: Double?, unit: String): String {
        if (diff == null) return "—"
        val sign = if (diff > 0) "+" else if (diff < 0) "−" else "±"
        return sign + text(abs(diff), unit)
    }

    private fun same(a: EconEvent, b: EconEvent) = a.country == b.country && a.title.trim().equals(b.title.trim(), ignoreCase = true)

    /** When this release came out before, newest first: the weeks the app has seen, and the jobs rule and Fed dates. */
    fun pastTimes(e: EconEvent, stored: List<EconEvent>, now: Long, limit: Int = 6): List<Long> {
        val times = stored.filter { same(it, e) && it.time < now }.map { it.time }.toMutableSet()
        val code = seriesFor(e)?.code.orEmpty()
        val kind = when {
            e.country == "USD" && (code.startsWith("CES") || code.startsWith("LNS")) -> "jobs"
            e.country == "USD" && Regex("fomc|federal funds").containsMatchIn(e.title.lowercase()) -> "rates"
            else -> ""
        }
        if (kind.isNotEmpty()) {
            var since = Day.ofMillis(now - 31L * limit * DAY_MS)
            if (kind == "rates" && since < Economic.FOMC_2026.first()) since = Economic.FOMC_2026.first()
            for (s in Economic.scheduled(since, Day.ofMillis(now))) {
                val day = Day.ofMillis(s.time).epochDay
                val known = times.any { abs(Day.ofMillis(it).epochDay - day) <= 7 }
                if (s.kind == kind && s.time < now && !known) times += s.time
            }
        }
        return times.sortedDescending().take(limit)
    }

    /** The releases before this one, newest first (see the desktop's `history`). */
    fun history(e: EconEvent, stored: List<EconEvent>, values: EconValues, now: Long, limit: Int = 4): List<EconRelease> {
        val series = seriesFor(e)
        val seen = stored.filter { same(it, e) && it.time < now && it.time != e.time }.associateBy { referenceMonth(it) }
        if (series == null) {
            return seen.values.sortedByDescending { it.time }.take(limit)
                .map { EconRelease(referenceMonth(it), it.time, "—", it.forecast.ifEmpty { "—" }, null) }
        }
        val ruled = pastTimes(e, stored, now, limit + 2).associateBy { referenceMonth(e.copy(time = it)) }
        val current = referenceMonth(e)
        return values[series.code].orEmpty().keys.filter { it < current && monthValue(series, values, it) != null }
            .sortedDescending().take(limit).map { m ->
                val known = seen[m]
                val value = monthValue(series, values, m)
                val forecast = known?.forecast.orEmpty()
                EconRelease(m, known?.time ?: ruled[m], text(value, series.unit), forecast.ifEmpty { "—" }, surprise(value, forecast, series.unit))
            }
    }

    private const val HOUR_MS = 3_600_000L
    private const val DAY_MS = 86_400_000L

    /** A market closed at the release is measured at its next candle, if that comes within this. */
    private const val CLOSED_FOR = 4 * DAY_MS

    /** How [candles] (hourly, oldest first) moved after each release; one without candles around it is left out. */
    fun moves(times: List<Long>, candles: List<Candle>): List<EconMove> = times.mapNotNull { t ->
        val at = floor(t.toDouble() / HOUR_MS).toLong() * HOUR_MS
        val first = candles.firstOrNull { it.time >= at } ?: return@mapNotNull null
        if (first.time > at + CLOSED_FOR) return@mapNotNull null
        val base = if (first.time - at < HOUR_MS) {
            first.open
        } else {
            candles.lastOrNull { it.time <= at && it.time >= at - CLOSED_FOR }?.close ?: return@mapNotNull null
        }
        fun change(hours: Int): Double? {
            val end = first.time + (hours - 1) * HOUR_MS
            if (base <= 0 || candles.last().time < end) return null
            return (candles.last { it.time <= end }.close / base - 1) * 100
        }
        EconMove(t, change(1), change(24))
    }

    /** The mean size of the moves after an hour and after a day. */
    fun typical(rows: List<EconMove>): Pair<Double?, Double?> {
        fun mean(values: List<Double?>) = values.filterNotNull().map { abs(it) }.takeIf { it.isNotEmpty() }?.average()
        return mean(rows.map { it.hour }) to mean(rows.map { it.day })
    }

    /** A move with one decimal, "+0.4%"; one that rounds to nothing is "0.0%". */
    fun percent(v: Double?): String = if (v == null) "—" else (if (v > 0 && fixed1(v) != "0.0") "+" else "") + fixed1(v) + "%"

    fun countdown(time: Long, now: Long): String {
        val left = (time - now).floorDiv(60_000L)
        return when {
            left < 0 -> "released"
            left < 60 -> "in $left min"
            left < 48 * 60 -> "in ${left / 60} h ${(left % 60).toString().padStart(2, '0')} min"
            else -> "in ${left / (24 * 60)} days"
        }
    }

    fun nextHigh(events: List<EconEvent>, now: Long): EconEvent? = events.filter { it.impact == "high" && it.time >= now }.minByOrNull { it.time }

    fun parseBls(payload: JsonObject): EconValues = buildMap {
        val period = Regex("""^M(0\d|1[0-2])$""")
        for (s in payload["Results"]?.obj?.get("series")?.arr.orEmpty()) {
            val o = s.obj ?: continue
            val rows = o["data"]?.arr.orEmpty().mapNotNull { r ->
                val d = r.obj ?: return@mapNotNull null
                val p = d.str("period")?.takeIf { period.matches(it) } ?: return@mapNotNull null
                val v = d.str("value")?.toDoubleOrNull() ?: return@mapNotNull null
                "${d.str("year")}-${p.drop(1)}" to v
            }.toMap()
            if (rows.isNotEmpty()) put(o.str("seriesID").orEmpty(), rows)
        }
    }

    fun parseEurostat(payload: JsonObject): Map<String, Double> {
        val index = payload["dimension"]?.obj?.get("time")?.obj?.get("category")?.obj?.get("index")?.obj ?: return emptyMap()
        val values = payload["value"]?.obj ?: return emptyMap()
        return index.entries.mapNotNull { (month, i) -> values[(i as JsonPrimitive).content].num()?.let { month to it } }.toMap()
    }
}

/**
 * The official series with their cache in [store] (`econ.actuals`): used for six hours, asked again after half an hour
 * while a release of the last days is missing. A source that fails keeps what it said before.
 */
class EconActuals(
    private val http: HttpClient,
    private val store: KeyValueStore,
    private val now: () -> Long,
    private val blsUrl: String = "https://api.bls.gov/publicAPI/v1/timeseries/data/",
    private val eurostatUrl: String =
        "https://ec.europa.eu/eurostat/api/dissemination/statistics/1.0/data/prc_hicp_minr?geo=EA&unit=RCH_A&lastTimePeriod=36&coicop18=",
) {
    suspend fun load(events: List<EconEvent>): EconValues {
        val (kept, fetched) = read()
        val t = now()
        val overdue = events.any {
            EconDetail.seriesFor(it) != null && it.time in (t - 3 * 86_400_000L)..t && EconDetail.actual(it, kept, t) == null
        }
        val age = t - fetched
        if (age < RETRY_MS || (age < FRESH_MS && !overdue)) return kept
        val values = kept + fetch()
        store.put(KEY, buildJsonObject {
            put("fetched", t)
            put("values", JsonObject(values.mapValues { (_, rows) -> JsonObject(rows.mapValues { JsonPrimitive(it.value) }) }))
        }.toString())
        return values
    }

    private fun read(): Pair<EconValues, Long> = runCatching {
        val o = Json.parseToJsonElement(store.get(KEY)!!).obj!!
        val values = o["values"]!!.obj!!.mapValues { (_, rows) -> rows.obj!!.mapValues { it.value.num()!! } }
        values to o["fetched"].long()!!
    }.getOrDefault(emptyMap<String, Map<String, Double>>() to 0L)

    private suspend fun fetch(): EconValues {
        val out = mutableMapOf<String, Map<String, Double>>()
        attempt("BLS") {
            val response = http.post(blsUrl) {
                contentType(ContentType.Application.Json)
                setBody(JsonObject(mapOf("seriesid" to JsonArray(EconDetail.BLS_CODES.map { JsonPrimitive(it) }))).toString())
            }
            if (response.status.isSuccess()) {
                Json.parseToJsonElement(response.bodyAsText()).obj?.let { out.putAll(EconDetail.parseBls(it)) }
            }
        }
        for (code in EconDetail.EUROSTAT_CODES) {
            attempt("Eurostat $code") {
                val response = http.get(eurostatUrl + code)
                if (response.status.isSuccess()) {
                    val rows = Json.parseToJsonElement(response.bodyAsText()).obj?.let { EconDetail.parseEurostat(it) }.orEmpty()
                    if (rows.isNotEmpty()) out[code] = rows
                }
            }
        }
        return out
    }

    /** Offline, over a daily limit or a changed format: that source has no news; the others still count. */
    private inline fun attempt(source: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("$source unavailable: ${e.message}")
        }
    }

    companion object {
        const val KEY = "econ.actuals"
        const val FRESH_MS = 6 * 3_600_000L
        const val RETRY_MS = 1_800_000L
    }
}
