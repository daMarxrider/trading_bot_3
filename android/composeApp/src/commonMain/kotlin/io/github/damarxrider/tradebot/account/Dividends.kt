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
import kotlin.math.pow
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
data class Distribution(val day: Day, val isin: String, val name: String, val paid: Double, val tax: Double, val fee: Double, val currency: String) {
    /** What reached the account: the booked amount, tax already taken out; the cash ledger counts the same figure. */
    val net: Double get() = paid

    /** Before the tax and fee that were taken out. */
    val gross: Double get() = paid + tax + fee
}

/** The distributions as stored: a JSON array of [day, isin, name, paid, tax, fee, currency]. */
fun writeDistributions(list: List<Distribution>): String = buildJsonArray {
    list.forEach { d ->
        add(buildJsonArray {
            add(JsonPrimitive(d.day.toString())); add(JsonPrimitive(d.isin)); add(JsonPrimitive(d.name))
            add(JsonPrimitive(d.paid)); add(JsonPrimitive(d.tax)); add(JsonPrimitive(d.fee)); add(JsonPrimitive(d.currency))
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

/** The realisations as stored: a JSON array of [day, isin, name, shares, proceeds, cost] (#282). */
fun writeRealisations(list: List<Realisation>): String = buildJsonArray {
    list.forEach { x ->
        add(buildJsonArray {
            add(JsonPrimitive(x.day.toString())); add(JsonPrimitive(x.isin)); add(JsonPrimitive(x.name))
            add(JsonPrimitive(x.shares)); add(JsonPrimitive(x.proceeds)); add(JsonPrimitive(x.cost))
        })
    }
}.toString()

/** The stored realisations; none when nothing is stored or the text is unreadable. */
fun readRealisations(text: String?): List<Realisation> = if (text == null) emptyList() else runCatching {
    Json.parseToJsonElement(text).jsonArray.map { e ->
        val a = (e as JsonArray).map { it.jsonPrimitive.content }
        Realisation(Day.parse(a[0])!!, a[1], a[2], a[3].toDouble(), a[4].toDouble(), a[5].toDouble())
    }
}.getOrDefault(emptyList())

/** Return since purchase (#282, desktop `ledger.TotalReturn`): the current gain, what sales realised, dividends after tax. */
data class TotalReturn(val unrealised: Double, val realised: Double, val dividends: Double) {
    val total: Double get() = unrealised + realised + dividends
}

/** [positions]: (value, cost) of each current holding whose cost is known. */
fun totalReturn(positions: List<Pair<Double, Double>>, realisations: List<Realisation>, dividendsNet: Double): TotalReturn =
    TotalReturn(positions.sumOf { it.first - it.second }, realisations.sumOf { it.gain }, dividendsNet)

/** The share changes as stored: a JSON array of [day, isin, name, shares]. */
fun writeShareChanges(list: List<ShareChange>): String = buildJsonArray {
    list.forEach { c ->
        add(buildJsonArray { add(JsonPrimitive(c.day.toString())); add(JsonPrimitive(c.isin)); add(JsonPrimitive(c.name)); add(JsonPrimitive(c.shares)) })
    }
}.toString()

/** The stored share changes; none when nothing is stored or the text is unreadable. */
fun readShareChanges(text: String?): List<ShareChange> = if (text == null) emptyList() else runCatching {
    Json.parseToJsonElement(text).jsonArray.map { e ->
        val a = (e as JsonArray).map { it.jsonPrimitive.content }
        ShareChange(Day.parse(a[0])!!, a[1], a[2], a[3].toDouble())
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

// -- history: what the shares held on each ex-date were entitled to (desktop dividends.py, #270) ------------------

/** Shares of a security bought (+) or sold (-), moved in or out, on a day. */
data class ShareChange(val day: Day, val isin: String, val name: String, val shares: Double)

/**
 * The journal as a dated source (desktop `journal_changes`, #277): live fills of stocks as share changes keyed by
 * their symbol, which is its own ticker. Paper and dry-run fills aren't owned shares, and crypto pairs pay nothing.
 */
fun journalChanges(fills: List<Fill>): List<ShareChange> = fills
    .filter { it.mode == "live" && it.symbol.isNotBlank() && '/' !in it.symbol }
    .map { f -> ShareChange(Day.ofMillis(f.time), f.symbol, f.symbol, if (f.side == "buy") f.amount else -f.amount) }
    .sortedBy { it.day }

/** The dated share changes of an export's executed rows, oldest first: every security ever held, sold ones too. */
fun shareChanges(rows: List<ScalableRow>): List<ShareChange> = rows.mapNotNull { r ->
    if (!r.status.trim().equals("Executed", ignoreCase = true) || (r.shares ?: 0.0) == 0.0) return@mapNotNull null
    val sign = when (effectOf(r)) {
        Effect.Buy, Effect.TransferIn -> 1.0
        Effect.Sell, Effect.TransferOut -> -1.0
        else -> return@mapNotNull null
    }
    ShareChange(Day.ofMillis(r.time), r.isin, r.description, sign * abs(r.shares!!))
}.sortedWith(compareBy({ it.day }, { it.isin }))

/** Shares of [isin] held at the close before [exDay]: those that get its dividend. */
fun sharesOn(changes: List<ShareChange>, isin: String, exDay: Day): Double =
    maxOf(0.0, changes.filter { it.isin == isin && it.day < exDay }.sumOf { it.shares })

/** A dividend the shares held on its ex-date were entitled to (gross, before tax). */
data class Entitlement(val day: Day, val isin: String, val symbol: String, val name: String, val shares: Double, val perShare: Double, val currency: String) {
    val amount: Double get() = shares * perShare
}

/** Every past dividend of every security in [changes] while it was held; [tickers] maps ISIN to the symbol of [snaps]. */
fun entitlements(changes: List<ShareChange>, tickers: Map<String, String>, snaps: Map<String, Snapshot>, today: Day): List<Entitlement> {
    val names = LinkedHashMap<String, String>()
    changes.forEach { names[it.isin] = it.name }
    val out = mutableListOf<Entitlement>()
    for ((isin, name) in names) {
        val snap = snaps[tickers[isin].orEmpty()] ?: continue
        for ((day, value) in paid(snap)) {
            if (day > today) continue
            val q = sharesOn(changes, isin, day)
            if (q > 1e-9) out += Entitlement(day, isin, snap.symbol, name, q, value, snap.fundamentals.currency)
        }
    }
    return out.sortedWith(compareBy({ it.day }, { it.symbol }))
}

/** Names of the securities whose dividends can't be looked up (no ticker or no data). */
fun unresolved(changes: List<ShareChange>, tickers: Map<String, String>, snaps: Map<String, Snapshot>): List<String> =
    changes.filter { tickers[it.isin].orEmpty() !in snaps }.map { it.name.ifEmpty { it.isin } }.distinct().sorted()

/** A year of the history: entitled by the shares held, and what the broker paid. */
data class YearRow(val year: Int, val entitled: Double, val receivedGross: Double, val receivedNet: Double)

/** Entitled and received per calendar year, oldest first (summed over currencies). */
fun history(ents: List<Entitlement>, dists: List<Distribution>): List<YearRow> {
    val years = sortedMapOf<Int, DoubleArray>()
    ents.forEach { years.getOrPut(it.day.year) { DoubleArray(3) }[0] += it.amount }
    dists.forEach { d -> years.getOrPut(d.day.year) { DoubleArray(3) }.let { it[1] += d.gross; it[2] += d.net } }
    return years.map { (y, v) -> YearRow(y, v[0], v[1], v[2]) }
}

// -- growth and projection --------------------------------------------------------------------------------------

/** The periods (years) the average growth is given for. */
val PERIODS = listOf(5, 10, 15)

/** Dividend per share by calendar year, from the first payment to the last complete year; a year without one is 0. */
fun annualDps(snap: Snapshot, today: Day): Map<Int, Double> {
    val paid = paid(snap).filter { it.first.year < today.year }
    if (paid.isEmpty()) return emptyMap()
    val out = sortedMapOf<Int, Double>()
    for (y in paid.first().first.year until today.year) out[y] = 0.0
    paid.forEach { (d, v) -> out[d.year] = out.getValue(d.year) + v }
    return out
}

/** Average yearly growth (CAGR) over the last [years] complete years; null when shorter or either end is 0. */
fun growthRate(dps: Map<Int, Double>, years: Int): Double? {
    if (dps.isEmpty()) return null
    val last = dps.keys.max()
    val a = dps[last - years] ?: return null
    val b = dps.getValue(last)
    if (a <= 0 || b <= 0) return null
    return (b / a).pow(1.0 / years) - 1
}

data class Growth(val symbol: String, val dps: Map<Int, Double>, val rates: Map<Int, Double?>) {
    /** Each year's growth against the year before (null after a year without a payment). */
    val yearly: Map<Int, Double?>
        get() = dps.filterKeys { (it - 1) in dps }.mapValues { (y, v) -> dps.getValue(y - 1).takeIf { it != 0.0 }?.let { v / it - 1 } }
}

fun growth(snap: Snapshot, today: Day): Growth {
    val dps = annualDps(snap, today)
    return Growth(snap.symbol, dps, PERIODS.associateWith { growthRate(dps, it) })
}

/** The portfolio's average growth over [period] years: the holdings' rates weighted by [weights] (income per year). */
fun averageGrowth(growths: Collection<Growth>, weights: Map<String, Double>, period: Int): Double? {
    val pairs = growths.mapNotNull { g -> g.rates[period]?.let { r -> (weights[g.symbol] ?: 0.0).takeIf { it > 0 }?.let { r to it } } }
    val total = pairs.sumOf { it.second }
    return if (total != 0.0) pairs.sumOf { it.first * it.second } / total else null
}

data class ProjectedYear(val year: Int, val total: Double, val bySymbol: Map<String, Double>)

/**
 * The current holdings' dividends for the next [years] calendar years, each holding's income per year growing at its
 * own average over [period] years; one with less history at the portfolio's average (named second), or flat when no
 * holding has a rate.
 */
fun projection(income: Map<String, Double>, growths: Map<String, Growth>, period: Int, years: Int, today: Day): Pair<List<ProjectedYear>, List<String>> {
    val avg = averageGrowth(growths.values, income, period) ?: 0.0
    val assumed = income.keys.filter { growths[it]?.rates?.get(period) == null }.sorted()
    val rate = income.keys.associateWith { if (it in assumed) avg else growths.getValue(it).rates.getValue(period)!! }
    val out = (0 until years).map { k ->
        val by = income.mapValues { (s, v) -> v * (1 + rate.getValue(s)).pow(k) }
        ProjectedYear(today.year + 1 + k, by.values.sum(), by)
    }
    return out to assumed
}

/**
 * Amounts in the portfolio currency [base] (#347; desktop `dividends.in_currency`), each at its own day's rate: a payout at its pay
 * day, an entitlement at its ex-date, a sale at its day, what is still to come at the latest rate. [rates] holds a unit's daily
 * units per [base] unit, by epoch day, fetched once by [AccountState.load] so the screens convert without waiting. One without a
 * rate keeps its own currency, which the screen then names, rather than a guessed amount. Growth stays in the listing's currency.
 */
class Money(val base: String, private val rates: Map<String, Map<Long, Double>>) {
    fun amount(value: Double?, currency: String, day: Day? = null): Double? {
        if (value == null || currency.isEmpty()) return value
        val (unit, divisor) = unitOf(currency)
        if (unit == base) return value / divisor
        val r = rates[unit]?.takeIf { it.isNotEmpty() } ?: return null
        val at = if (day == null) r.entries.last().value else (r.entries.lastOrNull { it.key <= day.epochDay.toLong() } ?: r.entries.first()).value
        return value / divisor / at
    }

    fun distributions(list: List<Distribution>): List<Distribution> = list.map { d ->
        val paid = amount(d.paid, d.currency, d.day)
        val tax = amount(d.tax, d.currency, d.day)
        val fee = amount(d.fee, d.currency, d.day)
        if (paid == null || tax == null || fee == null) d else d.copy(paid = paid, tax = tax, fee = fee, currency = base)
    }

    fun entitlements(list: List<Entitlement>): List<Entitlement> = list.map { e ->
        amount(e.perShare, e.currency, e.day)?.let { e.copy(perShare = it, currency = base) } ?: e
    }

    fun upcoming(list: List<Upcoming>): List<Upcoming> = list.map { u ->
        val per = u.next.perShare ?: return@map u.copy(currency = base)
        amount(per, u.currency)?.let { u.copy(next = u.next.copy(perShare = it), currency = base) } ?: u
    }

    /** Realised sales, booked in the broker account's [currency]. */
    fun realisations(list: List<Realisation>, currency: String = BASE_CURRENCY): List<Realisation> = list.map { r ->
        val proceeds = amount(r.proceeds, currency, r.day)
        val cost = amount(r.cost, currency, r.day)
        if (proceeds == null || cost == null) r else r.copy(proceeds = proceeds, cost = cost)
    }
}
