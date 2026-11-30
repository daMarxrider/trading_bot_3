// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.FundamentalsParser
import io.github.damarxrider.tradebot.data.Snapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.math.round

/*
 * Dividends of the portfolio (#270), the desktop's src/tradebot/dividends.py: what was received (Scalable's
 * Distribution rows, gross, tax and net, by month, year or holding), the next dividend of a holding (announced, or
 * estimated from the gaps), and the company dates for the Calendar. DividendsTest checks it against goldens from
 * android/tools/dividend_goldens.py.
 */

/**
 * A stock's dividend per share as the desktop's `yf_dividends` has it: trailing = the dividends paid in the year up to
 * [today] (from the payment history), forward = Yahoo's dividend rate, else the trailing one (ETFs often have no rate).
 */
fun dividendInfo(snap: Snapshot, today: Day): DividendInfo {
    val yearAgo = if (today.month == 2 && today.day == 29) Day(today.year - 1, 2, 28) else Day(today.year - 1, today.month, today.day)
    val trailing = snap.events.filter { it.kind == "dividend" && it.day > yearAgo && it.day <= today }.sumOf { it.value ?: 0.0 }
    val forward = snap.fundamentals.dividendRate?.takeIf { it != 0.0 } ?: trailing
    return DividendInfo(forward, trailing)
}

/** Gaps (in days) used for the estimate of the next ex-date. */
const val GAPS_USED = 4

/** One cash distribution booked by the broker. */
data class Distribution(val day: Day, val isin: String, val name: String, val gross: Double, val tax: Double, val fee: Double, val currency: String) {
    val net: Double get() = gross - tax - fee
}

/** The distributions as stored: a JSON array of [day, isin, name, gross, tax, fee, currency]. */
fun writeDistributions(list: List<Distribution>): String = buildJsonArray {
    list.forEach { d ->
        add(buildJsonArray {
            add(JsonPrimitive(d.day.toString())); add(JsonPrimitive(d.isin)); add(JsonPrimitive(d.name))
            add(JsonPrimitive(d.gross)); add(JsonPrimitive(d.tax)); add(JsonPrimitive(d.fee)); add(JsonPrimitive(d.currency))
        })
    }
}.toString()

/** The stored distributions; none when nothing is stored or the text is unreadable. */
fun readDistributions(text: String?): List<Distribution> = if (text == null) emptyList() else runCatching {
    Json.parseToJsonElement(text).jsonArray.map { e ->
        val a = (e as JsonArray).map { it.jsonPrimitive.content }
        Distribution(Day.parse(a[0])!!, a[1], a[2], a[3].toDouble(), a[4].toDouble(), a[5].toDouble(), a[6])
    }
}.getOrDefault(emptyList())

/** A cash dividend or fund distribution; reinvestments (`Reinvestment_Distribution`) buy shares and aren't counted again. */
fun isDistribution(r: ScalableRow): Boolean = r.type.trim().lowercase() in setOf("distribution", "dividend")

/** The executed distributions of an export, oldest first; tax and fee count as positive costs whatever their sign. */
fun distributions(rows: List<ScalableRow>): List<Distribution> =
    rows.filter { it.status.trim().equals("Executed", ignoreCase = true) && isDistribution(it) && (it.amount ?: 0.0) != 0.0 }
        .map { Distribution(Day.ofMillis(it.time), it.isin, it.description, abs(it.amount!!), abs(it.tax ?: 0.0), abs(it.fee ?: 0.0), it.currency) }
        .sortedWith(compareBy({ it.day }, { it.name }))

/** The distributions of one month (`2024-03`), year (`2024`) or holding (its name), in one currency. */
data class Received(val key: String, val currency: String, val gross: Double, val tax: Double, val net: Double, val count: Int)

/** Distributions summed by `month`, `year` or `holding` (and currency); months and years oldest first, holdings by net, largest first. */
fun receivedBy(dists: List<Distribution>, by: String = "month"): List<Received> {
    val key: (Distribution) -> String = when (by) {
        "month" -> { d -> d.day.toString().take(7) }
        "year" -> { d -> d.day.year.toString() }
        "holding" -> { d -> d.name.ifEmpty { d.isin } }
        else -> throw IllegalArgumentException("group by month, year or holding, not '$by'")
    }
    val sums = LinkedHashMap<Pair<String, String>, DoubleArray>()
    for (d in dists) {
        val s = sums.getOrPut(key(d) to d.currency) { DoubleArray(4) }
        s[0] += d.gross
        s[1] += d.tax + d.fee
        s[2] += d.net
        s[3] += 1.0
    }
    val out = sums.map { (k, s) -> Received(k.first, k.second, s[0], s[1], s[2], s[3].toInt()) }
    return if (by == "holding") out.sortedWith(compareBy({ -it.net }, { it.key })) else out.sortedWith(compareBy({ it.key }, { it.currency }))
}

/** Net received from 1 January to [today], and in the same days of the year before (29 February counts as the 28th then). */
fun receivedSoFar(dists: List<Distribution>, today: Day): Pair<Double, Double> {
    val then = if (today.month == 2 && today.day == 29) Day(today.year - 1, 2, 28) else Day(today.year - 1, today.month, today.day)
    val now = dists.filter { it.day >= Day(today.year, 1, 1) && it.day <= today }.sumOf { it.net }
    val before = dists.filter { it.day >= Day(then.year, 1, 1) && it.day <= then }.sumOf { it.net }
    return now to before
}

data class NextDividend(val exDay: Day, val payDay: Day?, val perShare: Double?, val estimated: Boolean)

private fun paid(snap: Snapshot): List<Pair<Day, Double>> =
    snap.events.filter { it.kind == "dividend" && it.value != null && it.value != 0.0 }.map { it.day to it.value!! }
        .sortedWith(compareBy({ it.first }, { it.second }))

/** Python's `statistics.median`. */
private fun median(v: List<Int>): Double {
    val s = v.sorted()
    return if (s.size % 2 == 1) s[s.size / 2].toDouble() else (s[s.size / 2 - 1] + s[s.size / 2]) / 2.0
}

private fun gap(paid: List<Pair<Day, Double>>): Double? {
    val days = paid.takeLast(GAPS_USED + 1).map { it.first }
    val gaps = days.zipWithNext { a, b -> (b.epochDay - a.epochDay).toInt() }.filter { it > 0 }
    return if (gaps.isEmpty()) null else median(gaps)
}

/**
 * The next dividend of a stock: the next ex-date Yahoo announces (with the payment date when it has one), else the last
 * ex-date plus the median gap of the last four, marked estimated; none for a payer whose last dividend is more than two
 * gaps (plus a month) old. The amount per share is the announced one, else the last one paid.
 */
fun nextDividend(snap: Snapshot, today: Day): NextDividend? {
    val before = paid(snap).filter { it.first < today }
    val lastValue = before.lastOrNull()?.second
    snap.nextEvent("dividend", today)?.let { known ->
        val pay = snap.dividendPay?.takeIf { it >= known.day }
        return NextDividend(known.day, pay, known.value?.takeIf { it != 0.0 } ?: lastValue, false)
    }
    val g = gap(before) ?: return null
    val last = before.last().first
    if (today.epochDay - last.epochDay > 2 * g + 30) return null
    val step = round(g).toInt() // half to even, as Python's round()
    var next = last.plusDays(step)
    while (next < today) next = next.plusDays(step)
    return NextDividend(next, null, lastValue, true)
}

data class Upcoming(val symbol: String, val shares: Double, val currency: String, val next: NextDividend) {
    /** Expected payment: shares × the amount per share. */
    val amount: Double? get() = next.perShare?.takeIf { it != 0.0 }?.let { shares * it }
}

/** The next dividend of each (symbol, shares) holding within [days], soonest first. */
fun upcoming(holdings: List<Pair<String, Double>>, snaps: Map<String, Snapshot>, today: Day, days: Int = 365): List<Upcoming> =
    holdings.mapNotNull { (symbol, shares) ->
        val snap = snaps[symbol] ?: return@mapNotNull null
        val n = nextDividend(snap, today) ?: return@mapNotNull null
        if (n.exDay.epochDay - today.epochDay <= days) Upcoming(symbol, shares, snap.fundamentals.currency, n) else null
    }.sortedWith(compareBy({ it.next.exDay }, { it.symbol }))

/** A Calendar row: an ex-dividend date (`ex`), a payment date (`pay`) or an earnings date (`earnings`). */
data class CompanyDate(
    val day: Day,
    val symbol: String,
    val kind: String,
    val perShare: Double? = null,
    val currency: String = "",
    val estimated: Boolean = false,
) {
    val label: String
        get() {
            if (kind == "earnings") return "Earnings"
            val what = if (kind == "ex") "Ex-dividend" else "Dividend paid"
            val amount = perShare?.takeIf { it != 0.0 }?.let { " ${FundamentalsParser.formatG(it, 4)} $currency".trimEnd() }.orEmpty()
            return what + amount + if (estimated) " (estimated)" else ""
        }
}

/** The order of one symbol's rows on a day. */
val KIND_ORDER = listOf("earnings", "ex", "pay")

private fun dividendRows(symbol: String, snap: Snapshot, start: Day, end: Day, today: Day): Set<CompanyDate> {
    val cur = snap.fundamentals.currency
    val rows = mutableSetOf<CompanyDate>()
    val next = nextDividend(snap, today)
    for (e in snap.events) {
        if (e.kind != "dividend" || e.day < start || e.day > end) continue
        // an announced date without its amount gets the one nextDividend expects
        val per = e.value?.takeIf { it != 0.0 } ?: next?.takeIf { it.exDay == e.day }?.perShare
        rows += CompanyDate(e.day, symbol, "ex", per, cur)
    }
    if (next != null && next.estimated && next.exDay >= start && next.exDay <= end) rows += CompanyDate(next.exDay, symbol, "ex", next.perShare, cur, true)
    val pay = next?.payDay
    if (pay != null && pay >= start && pay <= end) rows += CompanyDate(pay, symbol, "pay", next.perShare, cur)
    return rows
}

/** The company dates of [snaps] from [start] to [end] (both included), of the [kinds] `dividends` and `earnings`. */
fun calendarRows(snaps: Map<String, Snapshot>, start: Day, end: Day, today: Day, kinds: Set<String> = setOf("dividends")): List<CompanyDate> {
    val rows = mutableSetOf<CompanyDate>()
    for ((symbol, snap) in snaps) {
        if ("dividends" in kinds) rows += dividendRows(symbol, snap, start, end, today)
        if ("earnings" in kinds) snap.events.filter { it.kind == "earnings" && it.day >= start && it.day <= end }.forEach { rows += CompanyDate(it.day, symbol, "earnings") }
    }
    return rows.sortedWith(compareBy({ it.day }, { it.symbol }, { KIND_ORDER.indexOf(it.kind) }))
}
