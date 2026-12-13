// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.http.Url
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Economic calendar (desktop #167, src/tradebot/economic.py): CPI, rate decisions, jobs data and other releases.
 * Sources need no key: Forex Factory's free weekly feed, plus the Fed's FOMC decision days of 2026 and the rule for
 * the US jobs report, which reach further ahead (marked [approx]). The feed only serves this week, so every fetch is
 * merged into a cache that grows with use. Nothing here throws: a source that is down is skipped.
 */
data class EconEvent(
    /** UTC, epoch milliseconds. */
    val time: Long,
    val title: String,
    val country: String = "",
    val impact: String = "high",
    val kind: String = "other",
    val forecast: String = "",
    val previous: String = "",
    val approx: Boolean = false,
) {
    val key: Triple<Long, String, String> get() = Triple(time, title, country)

    /** "USD CPI m/m (forecast 0.3% · previous 0.2%)", as on desktop. */
    fun describe(): String {
        val extra = listOfNotNull(forecast.takeIf { it.isNotEmpty() }?.let { "forecast $it" }, previous.takeIf { it.isNotEmpty() }?.let { "previous $it" })
            .joinToString(" · ")
        return "$country $title" + if (extra.isNotEmpty()) " ($extra)" else ""
    }
}

object Economic {
    const val FEED_URL = "https://nfs.faireconomy.media/ff_calendar_thisweek.json"
    const val CACHE_MILLIS = 3_600_000L
    /** The kinds that get their own chart letter, most important first. */
    val KINDS = listOf("rates", "cpi", "jobs", "other")
    val IMPACTS = listOf("low", "medium", "high")
    val LETTERS = mapOf("rates" to "R", "cpi" to "C", "jobs" to "J", "other" to "!")
    private const val NEW_YORK = "America/New_York"

    /** FOMC decision days of 2026 (the second day of each meeting, 14:00 New York). */
    val FOMC_2026 = listOf(
        Day(2026, 1, 28), Day(2026, 3, 18), Day(2026, 4, 29), Day(2026, 6, 17),
        Day(2026, 7, 29), Day(2026, 9, 16), Day(2026, 10, 28), Day(2026, 12, 9),
    )

    /** The kind of a release from its title: rates, cpi, jobs or other. */
    fun classify(title: String): String {
        val t = title.lowercase()
        return when {
            listOf("interest rate", "fomc", "federal funds", "rate decision", "rate statement", "monetary policy",
                "main refinancing", "cash rate", "bank rate").any { it in t } -> "rates"
            "cpi" in t || "consumer price" in t || "inflation rate" in t -> "cpi"
            listOf("non-farm", "nonfarm", "unemployment rate", "employment change", "payroll", "adp ").any { it in t } -> "jobs"
            else -> "other"
        }
    }

    /** The events of a Forex Factory feed (a JSON list); rows without a date or impact (holidays) are skipped. */
    fun parseFeed(text: String): List<EconEvent> {
        val rows = runCatching { Json.parseToJsonElement(text).jsonArray }.getOrNull() ?: return emptyList()
        return rows.mapNotNull { row ->
            runCatching {
                val o = row.jsonObject
                val impact = o["impact"]?.jsonPrimitive?.content.orEmpty().trim().lowercase().takeIf { it in IMPACTS } ?: return@mapNotNull null
                val title = o.getValue("title").jsonPrimitive.content.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val time = parseIsoTime(o.getValue("date").jsonPrimitive.content)
                fun s(k: String) = o[k]?.let { (it as? JsonPrimitive)?.content }.orEmpty().takeIf { it != "null" }.orEmpty()
                EconEvent(time, title, s("country"), impact, classify(title), s("forecast"), s("previous"))
            }.getOrNull()
        }
    }

    /** "2026-11-29T05:15:00-05:00" (or "Z", or no zone = UTC) as epoch milliseconds. */
    internal fun parseIsoTime(s: String): Long {
        val m = Regex("""^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?(?:\.\d+)?(Z|[+-]\d\d:\d\d)?$""").find(s.trim())
            ?: throw IllegalArgumentException("not an ISO time: $s")
        val g = m.groupValues
        val day = Day(g[1].toInt(), g[2].toInt(), g[3].toInt())
        val utc = day.epochDay * 86_400_000L + g[4].toInt() * 3_600_000L + g[5].toInt() * 60_000L + (g[6].toIntOrNull() ?: 0) * 1000L
        val offset = g[7].ifEmpty { "Z" }
        if (offset == "Z") return utc
        val sign = if (offset[0] == '-') -1 else 1
        val minutes = offset.substring(1, 3).toInt() * 60 + offset.substring(4, 6).toInt()
        return utc - sign * minutes * 60_000L
    }

    /** US employment report of [month]: the third Friday after the week (Sunday to Saturday) that holds the 12th. */
    fun jobsReportDay(year: Int, month: Int): Day {
        val twelfth = Day(year, month, 12)
        val saturday = twelfth.plusDays(((5 - twelfth.weekday) % 7 + 7) % 7) // the week's Saturday
        val day = saturday.plusDays(20)
        return if (day.month == 1 && day.day == 1) day.plusDays(7) else day // not on New Year's Day
    }

    private fun atNewYork(day: Day, hour: Int, minute: Int = 0): Long = zonedMillis(day, hour, minute, NEW_YORK)

    /** FOMC decisions (2026) and US jobs reports between [start] and [end] (inclusive), from the rules. */
    fun scheduled(start: Day, end: Day): List<EconEvent> {
        val out = FOMC_2026.filter { it in start..end }
            .map { EconEvent(atNewYork(it, 14), "FOMC Federal Funds Rate decision", "USD", "high", "rates", approx = true) }
            .toMutableList()
        var (y, m) = if (start.month == 1) (start.year - 1) to 12 else start.year to (start.month - 1)
        while (y < end.year || (y == end.year && m <= end.month)) {
            val d = jobsReportDay(y, m)
            if (d in start..end) out += EconEvent(atNewYork(d, 8, 30), "Non-Farm Employment Change", "USD", "high", "jobs", approx = true)
            if (m == 12) { y += 1; m = 1 } else m += 1
        }
        return out
    }

    /**
     * Cached events merged with the schedule from [from] to [to] (epoch ms), at least [minImpact], oldest first.
     * The feed's own entry of a kind on a day replaces the schedule's.
     */
    fun merge(cached: List<EconEvent>, from: Long, to: Long, minImpact: String = "low"): List<EconEvent> {
        val startDay = Day.ofMillis(from)
        val endDay = Day.ofMillis(to)
        val merged = cached.toMutableList()
        for (s in scheduled(startDay, endDay)) {
            val replaced = cached.any { e -> e.kind == s.kind && e.country == s.country && kotlin.math.abs(e.time - s.time) < 86_400_000L && !e.approx }
            if (!replaced) merged += s
        }
        val rank = IMPACTS.indexOf(minImpact)
        return merged.filter { it.time in from..to && IMPACTS.indexOf(it.impact) >= rank }.sortedWith(compareBy({ it.time }, { it.title }))
    }
}

/**
 * The calendar with its cache in [store] (`econ.events`, `econ.fetched`): the feed is asked at most once an hour,
 * new weeks merge into the old ones; a failed fetch leaves the cache and the schedule.
 */
class EconCalendar(private val http: HttpClient, private val store: KeyValueStore, private val now: () -> Long) {
    private fun read(): List<EconEvent> = runCatching {
        Json.parseToJsonElement(store.get(KEY_EVENTS) ?: return emptyList()).jsonArray.map {
            val o = it.jsonObject
            fun s(k: String) = o[k]?.jsonPrimitive?.content.orEmpty()
            EconEvent(s("time").toLong(), s("title"), s("country"), s("impact"), s("kind"), s("forecast"), s("previous"))
        }
    }.getOrDefault(emptyList())

    private fun write(events: List<EconEvent>) {
        store.put(KEY_EVENTS, JsonArray(events.map { e ->
            buildJsonObject {
                put("time", e.time.toString()); put("title", e.title); put("country", e.country); put("impact", e.impact)
                put("kind", e.kind); put("forecast", e.forecast); put("previous", e.previous)
            }
        }).toString())
        store.put(KEY_FETCHED, now().toString())
    }

    /** Every feed event of the weeks the app has seen (no network). */
    fun stored(): List<EconEvent> = read()

    /** The events between [from] and [to]; main-safe (#359): the stored events and the feed are parsed off the main thread. */
    suspend fun load(from: Long, to: Long, minImpact: String = "high"): List<EconEvent> = withContext(Dispatchers.Default) {
        var cached = read()
        val fetched = store.get(KEY_FETCHED)?.toLongOrNull() ?: 0L
        if (now() - fetched >= Economic.CACHE_MILLIS) {
            try {
                val fresh = Economic.parseFeed(http.getJson(SOURCE, Url(Economic.FEED_URL)).toString())
                if (fresh.isNotEmpty()) {
                    cached = (cached.associateBy { it.key } + fresh.associateBy { it.key }).values.sortedBy { it.time }
                    write(cached)
                }
            } catch (e: MarketDataException) {
                // offline or the feed changed: the cache and the schedule remain
            }
        }
        Economic.merge(cached, from, to, minImpact)
    }

    companion object {
        const val SOURCE = "Economic calendar"
        const val KEY_EVENTS = "econ.events"
        const val KEY_FETCHED = "econ.fetched"
    }
}
