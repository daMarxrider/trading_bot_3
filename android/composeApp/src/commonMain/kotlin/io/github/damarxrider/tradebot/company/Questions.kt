// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.company

import io.github.damarxrider.tradebot.account.unitOf
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Bars stand (the last one stands out when [stress]), a pair lies, a line has its first and last day as [labels], targets the price so far and three [ends]. */
enum class ChartKind { Bars, Pair, Line, Targets }

data class MiniChart(
    val kind: ChartKind, val values: List<Double>, val labels: List<String>, val texts: List<String> = emptyList(),
    val ends: List<Double> = emptyList(), val stress: Boolean = true,
)

enum class SeriesUnit { Number, Dollars, Share, Ratio, HashRate }

/** A figure over the years, for an opened question; [weekly]: its points are averages of a week. */
data class Series(val name: String, val points: List<Point>, val unit: SeriesUnit = SeriesUnit.Number, val text: String = "", val weekly: Boolean = false) {
    fun say(v: Double): String = when (unit) {
        SeriesUnit.Dollars -> if (v == 0.0) "$0" else big(v, "USD")
        SeriesUnit.Share -> pct(v, 1)
        SeriesUnit.Ratio -> formatFixed(v, 2)
        SeriesUnit.HashRate -> { // TH/s
            val power = if (v >= 1) min(floor(log10(v) / 3).toInt(), 3) else 0
            formatFixed(v / 1000.0.pow(power), 0) + " " + listOf("TH/s", "PH/s", "EH/s", "ZH/s")[power]
        }
        SeriesUnit.Number -> count(v)
    }
}

/** [trend]: 1 or -1 when the answer is a rise or a fall; [group]: the heading it belongs under. */
data class Question(
    val id: String, val question: String, val answer: String, val text: String, val chart: MiniChart? = null,
    val details: List<Pair<String, String>> = emptyList(), val trend: Int = 0, val history: List<Series> = emptyList(), val group: String = "",
)

private const val NOT_KNOWN = "Not known"

private fun unknown(id: String, question: String, what: String, c: Company) =
    Question(id, question, NOT_KNOWN, "The source has no $what for this ${c.kind?.word ?: "company"}.")

private fun rows(vararg rows: Pair<String, String?>): List<Pair<String, String>> = rows.mapNotNull { (a, b) -> b?.let { a to it } }

private fun one(v: Double?) = v?.let { formatFixed(it, 1) }

// -- companies ------------------------------------------------------------------------------------

/** With no more business years than this, the answer says that it doesn't know more. */
private const val FEW = 5

/** The price/earnings ratio at the end of each profitable business year, for accounts in the price's currency only. */
fun priceEarnings(c: Company): List<Pair<String, Double>> {
    val (unit, divisor) = unitOf(c.currency)
    if (unit != c.books) return emptyList()
    return c.years.mapNotNull { y ->
        val price = c.prices.lastOrNull { it.first <= y.end && y.end.epochDay - it.first.epochDay <= 10 }?.second ?: y.price ?: return@mapNotNull null
        val profit = y.profit?.takeIf { it > 0 } ?: return@mapNotNull null
        val shares = y.shares?.takeIf { it != 0.0 } ?: return@mapNotNull null
        y.label to price / divisor * shares / profit
    }
}

private fun expensive(c: Company): Question {
    val q = "Is it expensive?"
    val pe = c.num("trailingPE")
    val ahead = c.num("forwardPE")
    val ps = c.num("priceToSalesTrailing12Months")
    val details = rows(
        "Price / earnings" to one(pe), "Price / expected earnings" to one(ahead), "Price / sales" to one(ps),
        "Price / book value" to one(c.num("priceToBook")), "Company value / EBITDA" to one(c.num("enterpriseToEbitda")),
    )
    if (pe != null && pe > 0) {
        val past = priceEarnings(c)
        val all = past + ("today" to pe)
        val text = "That is what the price buys at today's profit." +
            if (ahead != null && ahead > 0) " On next year's expected profit it is ${formatFixed(ahead, 0)}." else ""
        val chart = if (past.isEmpty()) null else MiniChart(ChartKind.Bars, all.map { it.second }, all.map { it.first }, all.map { formatFixed(it.second, 0) })
        return Question("expensive", q, "${formatFixed(pe, 0)} years of profit", text, chart, details)
    }
    if ((c.years.lastOrNull()?.profit ?: 1.0) <= 0 && ps != null && ps != 0.0) {
        return Question("expensive", q, "No profit to measure by", "It makes a loss, so the price can only be set against sales: it is ${formatFixed(ps, 1)} times those of a year.", null, details)
    }
    return unknown("expensive", q, "price/earnings ratio", c)
}

private fun growing(c: Company): Question {
    val q = "Is it growing?"
    val latest = c.num("revenueGrowth")
    val details = rows(
        "Sales, latest quarter against a year ago" to latest?.let { signed(it * 100) + "%" },
        "Profit, latest quarter against a year ago" to c.num("earningsGrowth")?.let { signed(it * 100) + "%" },
    ) + c.quarters.filter { it.expected != null && it.reported != null }.take(4).map {
        "Profit per share reported ${it.day.full}" to "${formatFixed(it.reported!!, 2)}, expected ${formatFixed(it.expected!!, 2)}"
    }
    val known = c.years.filter { it.sales != null && it.sales > 0 }
    val span = if (known.size < 2) 0 else known.last().end.year - known.first().end.year
    if (span == 0) return unknown("growing", q, "sales of past years", c)
    val rate = (known.last().sales!! / known.first().sales!!).pow(1.0 / span) - 1
    val flat = abs(rate) < 0.005
    var text = "Average change of ${if (c.financial) "income" else "sales"} since ${known.first().label}."
    if (known.size <= FEW) text += " Earlier years are not known."
    if (latest != null) text += " The latest quarter ${if (latest >= 0) "grew" else "shrank"} ${formatFixed(abs(latest) * 100, 0)}% on a year earlier."
    val shown = c.years.filter { it.sales != null && it.sales != 0.0 }
    return Question(
        "growing", q, if (flat) "Hardly at all" else "${formatFixed(abs(rate) * 100, 0)}% a year", text,
        MiniChart(ChartKind.Bars, shown.map { it.sales!! }, shown.map { it.label }, shown.map { big(it.sales!!, c.books) }), details, trendOf(rate, flat),
    )
}

private fun trendOf(v: Double, flat: Boolean) = if (flat) 0 else if (v > 0) 1 else -1

private fun earning(c: Company): Question {
    val q = "Does it earn well?"
    val known = c.years.filter { it.sales != null && it.sales > 0 && it.profit != null }
    val last = known.lastOrNull() ?: return unknown("earning", q, "accounts", c)
    val s = sign(c.books)
    val margins = known.map { it.profit!! / it.sales!! }
    fun left(v: Double) = if (s.isNotEmpty()) s + formatFixed(v * 100, 0) else "${formatFixed(v * 100, 0)} ${c.books}"
    fun margin(key: String) = c.num(key)?.takeIf { it != 0.0 }?.let { pct(it) }
    val details = rows(
        "Gross margin" to margin("grossMargins"), "Operating margin" to margin("operatingMargins"), "Profit margin, last four quarters" to margin("profitMargins"),
        "Return on equity" to c.num("returnOnEquity")?.let { pct(it) }, "Free cash flow" to c.num("freeCashflow")?.let { big(it, c.books) },
    )
    val chart = MiniChart(ChartKind.Bars, margins, known.map { it.label }, margins.map { pct(it) })
    val profit = last.profit!!
    if (profit <= 0) return Question("earning", q, "It makes a loss", "In ${last.label} it lost ${big(-profit, c.books)} on sales of ${big(last.sales!!, c.books)}.", chart, details)
    var text = "What was left of ${if (c.financial) "its income" else "sales"} as profit in ${last.label}"
    if (known.size > 1) {
        val before = margins[margins.size - 2]
        val year = known[known.size - 2].label
        text += if (before > 0) ", after ${left(before)} in $year" else ", after a loss in $year"
    }
    return Question("earning", q, "${left(margins.last())} of every ${if (s.isNotEmpty()) s + "100" else "100 " + c.books}", "$text.", chart, details)
}

private fun debt(c: Company): Question {
    val q = "Could debt become a problem?"
    if (c.financial) return Question("debt", q, "Not comparable", "Banks and insurers work with borrowed money, so cash against debt says little about them.")
    val cash = c.num("totalCash")
    val debt = c.num("totalDebt")
    val free = c.num("freeCashflow")
    if (cash == null || debt == null) return unknown("debt", q, "cash and debt", c)
    val chart = MiniChart(ChartKind.Pair, listOf(cash, debt), listOf("Cash", "Debt"), listOf(big(cash, c.books), big(debt, c.books)))
    val details = rows(
        "Cash" to big(cash, c.books), "Debt" to big(debt, c.books), "Debt less cash" to big(debt - cash, c.books), "Free cash flow" to free?.let { big(it, c.books) },
    )
    val text = "${big(cash, c.books)} in cash against ${big(debt, c.books)} of debt."
    if (cash >= debt) {
        val burning = if (free != null && free < 0) " But it spends more than it takes in: ${big(-free, c.books)} in the last four quarters." else ""
        return Question("debt", q, "More cash than debt", text + burning, chart, details)
    }
    if (free != null && free > 0) {
        val years = (debt - cash) / free
        val n = formatFixed(years, 0)
        return Question(
            "debt", q, if (years < 1) "Repaid within a year" else "$n year${if (n == "1") "" else "s"} to repay",
            "$text That is how long it would take with all the money it has left over each year.", chart, details,
        )
    }
    return Question("debt", q, "More debt than cash", text + if (free != null) " It has no money left over to repay it from." else "", chart, details)
}

private fun perYear(dividends: List<Point>): Map<Int, Double> = dividends.groupBy({ it.first.year }, { it.second }).mapValues { it.value.sum() }

private fun paying(c: Company, today: Day): Question {
    val q = "What does it pay you?"
    val rate = c.num("dividendRate")
    val price = c.num("regularMarketPrice")?.takeIf { it != 0.0 }
    val payout = c.num("payoutRatio")
    val per = perYear(c.dividends)
    val whole = per.entries.filter { it.key < today.year }.sortedBy { it.key }.takeLast(4).map { it.key.toString() to it.value }
    if (rate == null || rate == 0.0) {
        val last = c.dividends.lastOrNull()
        if (last != null && last.first.year >= today.year - 1) {
            return Question("paying", q, "${perShare(last.second, c.currency)} a share last time", "Paid on ${last.first.full}. What comes next isn't known.")
        }
        return Question("paying", q, "Nothing at present", "It pays no dividend.")
    }
    val ahead = rate * unitOf(c.currency).second // Yahoo gives the yearly rate in pounds where the price is in pence (#418)
    var text = "Expected over the next year" + (if (price != null) ", a yield of ${pct(ahead / price, 1)}" else "") + "."
    if (payout != null && payout > 0) text += " It pays out ${pct(payout)} of its profit."
    val all = whole + ("expected" to ahead)
    return Question(
        "paying", q, "${perShare(ahead, c.currency)} a share", text,
        if (whole.isEmpty()) null else MiniChart(ChartKind.Bars, all.map { it.second }, all.map { it.first }, all.map { perShare(it.second, c.currency) }),
        rows("Yield" to price?.let { pct(ahead / it, 2) }, "Share of profit paid out" to payout?.let { pct(it) }) +
            c.dividends.takeLast(4).reversed().map { (d, v) -> "Last payments, ${d.full}" to perShare(v, c.currency) },
    )
}

private fun analysts(c: Company): Question {
    val q = "What do analysts expect?"
    val mean = c.num("targetMeanPrice")?.takeIf { it != 0.0 } ?: return unknown("analysts", q, "price targets", c)
    val low = c.num("targetLowPrice")
    val high = c.num("targetHighPrice")
    val n = c.num("numberOfAnalystOpinions")?.toInt() ?: 0
    val digits = if (mean < 20) 2 else 0
    val ends = listOf(low ?: mean, mean, high ?: mean)
    return Question(
        "analysts", q, "${perShare(mean, c.currency, digits)} on average",
        (if (n > 0) "$n price target${if (n == 1) "" else "s"}" else "Price targets") + " for the next 12 months. Such targets are often wrong.",
        if (c.prices.size < 2) null else MiniChart(
            ChartKind.Targets, c.prices.takeLast(520).filterIndexed { i, _ -> i % 5 == 0 }.map { it.second }, listOf("lowest", "average", "highest"),
            ends.map { perShare(it, c.currency, digits) }, ends,
        ),
        rows(
            "Lowest target" to low?.let { perShare(it, c.currency) }, "Average target" to perShare(mean, c.currency), "Highest target" to high?.let { perShare(it, c.currency) },
            "Average against today's price" to c.num("regularMarketPrice")?.takeIf { it != 0.0 }?.let { signed((mean / it - 1) * 100) + "%" },
        ),
    )
}

// -- how a fund or coin moves ----------------------------------------------------------------------

private fun every5(points: List<Point>) = points.filterIndexed { i, _ -> i % 5 == 0 }

/** The change over each calendar year known from its start to its end, and over this one so far. */
fun yearlyChanges(c: Company): List<Pair<String, Double>> {
    val closes = c.total.associate { it.first.year to it.second } // the last one of a year stays
    return closes.keys.sorted().mapNotNull { y -> closes[y - 1]?.takeIf { it != 0.0 }?.let { y.toString() to closes.getValue(y) / it - 1 } }
}

private fun done(c: Company): Question {
    val q = "How has it done?"
    val last = c.total.lastOrNull()
    val start = last?.let { l -> c.total.first { l.first.epochDay - it.first.epochDay <= 5 * 365.25 } }
    val days = if (last == null || start == null) 0L else last.first.epochDay - start.first.epochDay
    if (last == null || start == null || start.second <= 0 || days < 360) return unknown("done", q, "year of prices", c)
    val rate = (last.second / start.second).pow(365.25 / days) - 1
    val years = yearlyChanges(c).takeLast(6)
    val flat = abs(rate) < 0.005
    val paid = if (c.kind == Kind.Fund) ", dividends included" else ""
    val first = c.total.first()
    return Question(
        "done", q, if (flat) "Hardly moved" else "${formatFixed(abs(rate) * 100, 0)}% a year",
        "Average change a year since ${start.first.monthYear}$paid. The past says little about the years to come.",
        if (years.isEmpty()) null else MiniChart(ChartKind.Bars, years.map { it.second }, years.map { it.first }, years.map { signed(it.second * 100) + "%" }),
        years.reversed().map { it.first to signed(it.second * 100, 1) + "%" }, trendOf(rate, flat),
        listOf(Series("What 100 became", every5(c.total.map { it.first to it.second / first.second * 100 }), text = "100 put in in ${first.first.monthYear}$paid.")),
    )
}

private fun falling(c: Company): Question {
    val q = "How far can it fall?"
    var high: Point? = null
    var worst: Triple<Double, Point, Day>? = null // how much, the high, the day of the low
    val below = c.total.map { p ->
        val h = high
        if (h == null || p.second >= h.second) high = p
        else (p.second / h.second - 1).let { fall -> if (worst.let { it == null || fall < it.first }) worst = Triple(fall, h, p.first) }
        p.first to p.second / high!!.second - 1
    }
    val (share, top, low) = worst ?: return unknown("falling", q, "year of prices", c)
    if (c.total.size < 250) return unknown("falling", q, "year of prices", c)
    val back = c.total.firstOrNull { it.first > low && it.second >= top.second }?.first
    val first = c.total.first().first
    val most = c.prices.maxOf { it.second }
    return Question(
        "falling", q, "By ${formatFixed(abs(share) * 100, 0)}%",
        "The largest fall since ${first.year}, from ${top.first.monthYear} to ${low.monthYear}." +
            if (back != null) " It was back at the old high in ${back.monthYear}." else " It has not been back at the old high since.",
        MiniChart(ChartKind.Line, every5(c.total).map { it.second }, listOf(first.year.toString(), c.total.last().first.year.toString())),
        listOf("Highest close since ${c.prices.first().first.year}" to perShare(most, c.currency), "Now, against that" to signed((c.prices.last().second / most - 1) * 100) + "%"),
        history = listOf(Series("Below the high", every5(below), SeriesUnit.Share, "How far it was below its highest value until then.")),
    )
}

/** The standard deviation of the daily change over [days] days, once a week. */
fun swings(c: Company, days: Int = 90): List<Point> {
    val moves = c.total.zipWithNext().filter { (a, b) -> a.second > 0 && b.second > 0 }.map { (a, b) -> b.first to ln(b.second / a.second) }
    return (days..moves.size).filter { (moves.size - it) % 5 == 0 }.map { end ->
        val part = moves.subList(end - days, end).map { it.second }
        val mean = part.sum() / days
        moves[end - 1].first to sqrt(part.sumOf { (it - mean) * (it - mean) } / (days - 1))
    }
}

private fun swinging(c: Company): Question {
    val q = "How much does it swing?"
    val found = swings(c).ifEmpty { return unknown("swinging", q, "daily prices", c) }
    val now = found.last().second
    val usual = found.map { it.second }.sorted()[found.size / 2]
    val moves = c.prices.zipWithNext().filter { it.first.second > 0 }.map { (a, b) -> b.first to b.second / a.second - 1 }
    val worst = moves.minBy { it.second }
    val best = moves.maxBy { it.second }
    return Question(
        "swinging", q, "${pct(now, 1)} a day",
        "How far a usual day takes it up or down, over the last 90 days" +
            if (now < usual * 0.8) ", calmer than it usually is." else if (now > usual * 1.25) ", more than it usually is." else ", about as always.",
        MiniChart(ChartKind.Line, found.map { it.second }, listOf(found.first().first.year.toString(), found.last().first.year.toString())),
        listOf(
            "Usual since ${found.first().first.year}" to pct(usual, 1), "Volatility, scaled to a year" to pct(now * sqrt(if (c.kind == Kind.Coin) 365.0 else 252.0)),
            "Worst day, ${worst.first.full}" to signed(worst.second * 100, 1) + "%", "Best day, ${best.first.full}" to signed(best.second * 100, 1) + "%",
        ),
        history = listOf(Series("Usual daily move", found, SeriesUnit.Share, "Over the 90 days before.")),
    )
}

/** The weekly changes of the fund or coin (as a logarithm) beside those of [points] over the last [weeks] weeks both have. */
private fun paired(c: Company, points: List<Point>, weeks: Int, change: (Double, Double) -> Double): Pair<List<Double>, List<Double>> {
    fun closes(series: List<Point>) = series.filter { it.second > 0 }.associate { it.first.epochDay - it.first.weekday to it.second }
    val own = closes(c.total)
    val other = closes(points)
    val pairs = own.keys.intersect(other.keys).sorted().takeLast(weeks + 1).zipWithNext().filter { (a, b) -> b - a == 7L }
    return pairs.map { (a, b) -> ln(own.getValue(b) / own.getValue(a)) } to pairs.map { (a, b) -> change(other.getValue(b), other.getValue(a)) }
}

private class Fit(a: List<Double>, b: List<Double>) {
    private val ma = a.average()
    private val mb = b.average()
    private val shared = a.indices.sumOf { (a[it] - ma) * (b[it] - mb) }
    private val other = b.sumOf { (it - mb) * (it - mb) }
    private val spread = sqrt(a.sumOf { (it - ma) * (it - ma) } * other)
    val correlation = if (spread > 0) shared / spread else null
    val slope = shared / other
}

/** The correlation of the weekly changes with each of the others: 1 moves alike, 0 has nothing to do with it. */
fun together(c: Company, weeks: Int = 104): Map<String, Double> = c.others.filterKeys { it != RATE }.mapNotNull { (name, points) ->
    val (a, b) = paired(c, points, weeks) { now, before -> ln(now / before) }
    if (a.size < 26) null else Fit(a, b).correlation?.let { name to it }
}.toMap()

private fun movesWith(c: Company): Question {
    val q = "What does it move with?"
    val found = together(c).filterKeys { it != "Bitcoin" || c.kind != Kind.Coin || c.symbol.substringBefore('/').uppercase() != "BTC" }
    val (name, best) = found.entries.maxByOrNull { abs(it.value) } ?: return unknown("with", q, "prices to compare it with", c)
    return Question(
        "with", q, if (abs(best) < 0.4) "Nothing much" else if (best < 0) "Against " + (if (name == "Gold") "gold" else name) else name,
        "Its weekly changes over the last two years against others': 1 is always the same way, 0 has nothing to do with each other, " +
            "-1 always the opposite. Things that move apart make a portfolio calmer.",
        MiniChart(
            ChartKind.Bars, found.values.toList(), found.keys.map { mapOf("US stocks" to "Stocks", "US government bonds" to "Bonds")[it] ?: it },
            found.values.map { formatFixed(it, 2) }, stress = false,
        ),
        found.map { (n, v) -> n to signed(v, 2) },
    )
}

// -- funds ------------------------------------------------------------------------------------------

private fun holding(c: Company): Question {
    val q = "What is in it?"
    if (c.holdings.isEmpty()) return unknown("holding", q, "list of holdings", c)
    val first = c.holdings.take(4)
    val n = c.holdings.size
    return Question(
        "holding", q, "${pct(c.holdings.sumOf { it.share })} in ${if (n == 1) "one holding" else "the $n largest"}",
        "The source lists only a fund's largest holdings. The higher their share, the more hangs on a few names.",
        MiniChart(ChartKind.Pair, first.map { it.share }, first.map { it.name }, first.map { pct(it.share, 1) }), c.holdings.map { it.name to pct(it.share, 1) },
    )
}

private fun valued(c: Company): Question {
    val q = "Are its companies expensive?"
    val a = c.averages
    val pe = a["earnings"]
    if (pe == null || (c.classes["stockPosition"] ?: if (c.classes.isEmpty()) 1.0 else 0.0) < 0.5) return unknown("valued", q, "price/earnings ratio", c)
    val names = listOf("Price / earnings" to "earnings", "Price / book value" to "book", "Price / sales" to "sales", "Price / cash flow" to "cashflow")
    return Question(
        "valued", q, "${formatFixed(pe, 0)} years of profit",
        "The average price of the companies in it, measured by what they earn in a year. Quickly growing ones cost more.", null,
        names.mapNotNull { (n, k) -> a[k]?.let { n to formatFixed(it, 1) } } + names.mapNotNull { (n, k) -> a["category $k"]?.let { "$n, funds of its kind" to formatFixed(it, 1) } },
    )
}

/** From how the fund moved with the interest rate: the duration the source has is far off. */
private fun bonds(c: Company): Question {
    val q = "What if interest rates rise?"
    val points = c.others[RATE].orEmpty()
    val (a, b) = paired(c, points, 104) { now, before -> now - before }
    if ((c.classes["bondPosition"] ?: 0.0) < 0.5 || c.currency != "USD" || a.size < 26) return unknown("bonds", q, "way to tell", c)
    val fit = Fit(a, b)
    if (abs(fit.correlation ?: 0.0) < 0.5) return Question("bonds", q, "Little changes", "Its price has hardly followed the US interest rate over the last two years.")
    return Question(
        "bonds", q, "About ${formatFixed(abs(fit.slope) * 100, 0)}% ${if (fit.slope < 0) "down" else "up"}",
        "For a rise of the ten-year US interest rate by one percentage point, going by its weekly moves over the last two years. A fall of the rate does the opposite.",
        null, listOf("US interest rate, ten years" to formatFixed(points.last().second, 2) + "%"),
    )
}

private fun cost(c: Company): Question {
    val q = "What does it cost?"
    val fee = c.num("netExpenseRatio") ?: return unknown("cost", q, "yearly fee", c)
    val unit = unitOf(c.currency).first
    return Question(
        "cost", q, "${perShare(fee * 10, unit)} a year", "For every ${perShare(1000.0, unit, 0)} in it (${formatFixed(fee, 2)}% a year), taken out of the fund's value bit by bit.",
        null, listOf("Yearly fee" to formatFixed(fee, 2) + "%", "Given up to it over 20 years" to pct(1 - (1 - fee / 100).pow(20), 1)),
    )
}

private fun fair(c: Company): Question {
    val q = "Is its price fair?"
    val nav = c.num("navPrice")?.takeIf { it != 0.0 }
    val price = c.num("regularMarketPrice")?.takeIf { it != 0.0 }
    val before = c.num("previousClose")?.takeIf { it != 0.0 }
    // outside the US Yahoo gives the value in the fund's own currency without naming it
    if (nav == null || price == null || c.currency != "USD" || "." in c.symbol) return unknown("fair", q, "value of what it holds", c)
    // the source doesn't date the value: today's or the last close's, so the nearer price is the one to compare
    val gap = listOfNotNull(price, before).map { it / nav - 1 }.minBy { abs(it) }
    return Question(
        "fair", q, if (abs(gap) < 0.001) "Yes, as good as exact" else "${formatFixed(abs(gap) * 100, 1)}% too ${if (gap > 0) "much" else "little"}",
        "Its price against the value of what it holds. A wide gap makes you pay more than it is worth, or less.", null,
        rows(
            "Value of what it holds, a share" to perShare(nav, c.currency), "Price now" to perShare(price, c.currency),
            "Close before" to before?.let { perShare(it, c.currency) }, "Smaller gap of the two" to signed(gap * 100, 2) + "%",
        ),
    )
}

private fun fundTrade(c: Company): Question {
    val q = "Is it easy to sell?"
    val bid = c.num("bid") ?: 0.0
    val ask = c.num("ask") ?: 0.0
    val (unit, divisor) = unitOf(c.currency)
    val price = c.num("regularMarketPrice") ?: 0.0
    val volume = c.num("averageVolume")
    val traded = if (price > 0 && volume != null && volume > 0) price / divisor * volume else null
    val details = rows(
        "Shares traded a day, on average" to volume?.let { count(it) }, "Worth" to traded?.let { big(it, unit) },
        "Buyers offer" to bid.takeIf { it > 0 }?.let { perShare(it, c.currency) }, "Sellers want" to ask.takeIf { it > 0 }?.let { perShare(it, c.currency) },
    )
    // at night the source has no offers, or leftovers far apart
    if (bid > 0 && price > 0 && bid <= ask && ask / bid - 1 < 0.05 && abs(bid / price - 1) < 0.02) {
        return Question(
            "trade", q, "${perShare((ask - bid) / ((ask + bid) / 2) * 1000, unit)} per ${perShare(1000.0, unit, 0)}",
            "What buying and selling at once loses to the gap between the two prices, before your broker's fee. The gap is wider when the fund's own market is closed.",
            null, details,
        )
    }
    if (traded == null) return unknown("trade", q, "trading volume", c)
    return Question("trade", q, "${big(traded, unit)} a day", "Traded on this exchange on an average day. The more is traded, the closer the buying and the selling price.", null, details)
}

private fun size(c: Company): Question {
    val q = "How big is it?"
    val began = listOfNotNull(c.num("fundInceptionDate"), c.num("firstTradeDateMilliseconds")?.div(1000)).filter { it != 0.0 }.minOrNull()
    val details = rows(
        "Run by" to c.text("fundFamily").ifEmpty { null }, "Kind" to c.text("category").ifEmpty { null }, "Traded since" to began?.let { Day.ofMillis((it * 1000).toLong()).full },
    )
    val size = c.num("totalAssets")?.takeIf { it != 0.0 } ?: return Question("size", q, NOT_KNOWN, "The source has no size for this fund.", null, details)
    val us = c.currency == "USD"
    return Question(
        "size", q, big(size, if (us) "USD" else ""),
        (if (us) "Money in the fund." else "Money in the fund, in a currency the source doesn't name.") + " Small funds, below about 100 million, are closed more often.", null, details,
    )
}

private fun fundPaying(c: Company, today: Day): Question {
    val q = "What does it pay you?"
    val price = c.num("regularMarketPrice")?.takeIf { it != 0.0 }
    if (c.prices.isEmpty()) return unknown("paying", q, "payments", c)
    val recent = c.dividends.filter { today.epochDay - it.first.epochDay <= 365 }
    if (recent.isEmpty()) return Question("paying", q, "Nothing", "It paid nothing out in the last 12 months. Many funds keep their income and invest it again.")
    val paid = recent.sumOf { it.second }
    val all = perYear(c.dividends).entries.filter { it.key < today.year }.sortedBy { it.key }.takeLast(4).map { it.key.toString() to it.value } + ("last 12 m." to paid)
    return Question(
        "paying", q, "${perShare(paid, c.currency)} a share", "Paid in the last 12 months" + if (price != null) ", a yield of ${pct(paid / price, 1)}." else ".",
        MiniChart(ChartKind.Bars, all.map { it.second }, all.map { it.first }, all.map { perShare(it.second, c.currency) }),
        c.dividends.takeLast(6).reversed().map { (d, v) -> "Paid ${d.full}" to perShare(v, c.currency) },
    )
}

// -- coins ------------------------------------------------------------------------------------------

private fun coinSize(c: Company): Question {
    val q = "How big is it?"
    val cap = c.num("marketCap")?.takeIf { it != 0.0 } ?: return unknown("size", q, "market value", c)
    return Question(
        "size", q, big(cap, c.currency), "All coins in circulation at today's price.", null,
        rows(
            "Market value" to big(cap, c.currency), "Listed since" to c.num("startDate")?.takeIf { it != 0.0 }?.let { Day.ofMillis((it * 1000).toLong()).monthYear },
            "Website" to c.text("website").ifEmpty { null },
        ),
    )
}

private fun supply(c: Company): Question {
    val q = "Can more coins be made?"
    val out = c.num("circulatingSupply") ?: 0.0
    val made = max(c.num("totalSupply") ?: 0.0, out)
    val most = c.num("maxSupply") ?: 0.0
    if (made == 0.0) return unknown("supply", q, "number of coins", c)
    val details = rows(
        "In circulation" to if (out > 0) count(out) else null, "Made so far" to count(made), "Most there can be" to if (most > 0) count(most) else null,
    )
    if (most == 0.0) return Question("supply", q, "No fixed limit", "The source names no highest number. New coins make each one a smaller part of the whole.", null, details)
    val more = max(most / made - 1, 0.0)
    return Question(
        "supply", q, if (more < 0.001) "No, all are made" else "At most ${pct(more, if (more >= 0.1) 0 else 1)} more", "New coins make each one a smaller part of the whole.",
        MiniChart(ChartKind.Pair, listOf(made, most), listOf("So far", "Limit"), listOf(count(made), count(most))), details,
    )
}

private fun owned(c: Company): Question? {
    val o = c.owners ?: return null
    val made = c.num("circulatingSupply") ?: 0.0
    val coins = o.coins ?: 0.0
    val first = o.companies.take(4)
    return Question(
        "owned", "Which companies hold it?", if (made > 0 && coins > 0) "${pct(coins / made, 1)} of all coins" else "${o.count} known",
        (if (o.count == 1) "One listed company is" else "${o.count} listed companies are") + " known to hold it. Those that borrowed to buy may have to sell when the price falls.",
        MiniChart(ChartKind.Pair, first.map { it.coins }, first.map { it.name }, first.map { count(it.coins) }),
        o.companies.take(10).map { (if (it.country.isEmpty()) it.name else "${it.name} (${it.country})") to count(it.coins) + if (it.share > 0) ", ${pct(it.share, 2)}" else "" },
    )
}

private class Metric(val name: String, val unit: SeriesUnit, val text: String)

private val NETWORK = mapOf(
    "wallets" to Metric("Active wallets", SeriesUnit.Number, "Addresses that sent or got something, a day. One person can have many, and an exchange has one for thousands."),
    "transactions" to Metric("Transactions", SeriesUnit.Number, "Transactions a day."),
    "transfers" to Metric("Transfers", SeriesUnit.Number, "Transfers of the coin a day. One transaction can hold several."),
    "holders" to Metric("Wallets with coins", SeriesUnit.Number, "Addresses that hold any of the coin. One person can have many."),
    "moved" to Metric("Moved on the chain", SeriesUnit.Dollars, "Sent from one owner to another a day, an estimate that leaves out change."),
    "chain_trades" to Metric("Traded on the chain", SeriesUnit.Dollars, "Swapped a day in the apps on the coin's own chain, all coins there."),
    "stablecoins" to Metric("Stablecoins", SeriesUnit.Dollars, "Dollars and other money that live as tokens on the chain."),
    "deposits" to Metric("Held in its apps", SeriesUnit.Dollars, "Money lent, pooled or staked in the apps on the chain."),
    "fees" to Metric("Fees", SeriesUnit.Dollars, "What the users of the network pay a day."),
    "chain_fees" to Metric("Fees", SeriesUnit.Dollars, "What the users of the network pay a day."),
    "paid" to Metric("Price / what was paid", SeriesUnit.Ratio, "The market value against the price each coin last moved at (MVRV). Above 1 the average holder is in profit."),
    "to_exchanges" to Metric("Net flow to exchanges", SeriesUnit.Dollars, "Coins sent to exchanges less those taken off them, a day. Moves between an exchange's own wallets can be in it."),
    "on_exchanges" to Metric("On exchanges", SeriesUnit.Share, "The part of all coins that lies on exchanges."),
    "volume" to Metric("Traded on exchanges", SeriesUnit.Dollars, "Added up over the exchanges the source counts, a day; what is traded on the chain is not in it. Some exchanges report too much."),
    "hash_rate" to Metric("Computing power", SeriesUnit.HashRate, "What the miners put into securing the network."),
    "funding" to Metric("Cost of a bet on a rise", SeriesUnit.Share, "Paid a year by those who bet on a rise with borrowed money, to those who bet on a fall. Below 0 it is the other way round."),
    "mood" to Metric("Fear and greed", SeriesUnit.Number, "The mood of the whole crypto market: 0 is extreme fear, 100 extreme greed."),
)

private fun series(c: Company, vararg names: String): List<Series> = names.mapNotNull { n ->
    c.network[n]?.takeIf { it.size > 1 }?.let { NETWORK.getValue(n).run { Series(name, it, unit, text, weekly = true) } }
}

private fun earlier(points: List<Point>, weeks: Int): Double? = points.last().first.epochDay.let { end -> points.lastOrNull { end - it.first.epochDay >= weeks * 7 }?.second }

private fun changeOfYear(points: List<Point>): Double? = earlier(points, 52)?.takeIf { it > 0 }?.let { points.last().second / it - 1 }

private fun mini(points: List<Point>): MiniChart? = points.takeLast(104).takeIf { it.size > 1 }
    ?.let { p -> MiniChart(ChartKind.Line, p.map { it.second }, listOf(p.first().first.shortMonthYear, p.last().first.shortMonthYear)) }

/** The last week of each series with its change over a year. */
private fun weekRows(found: List<Series>): List<Pair<String, String>> {
    if (found.isEmpty()) return emptyList()
    return found.map { s ->
        val last = s.points.last().second
        val change = if (s.unit in listOf(SeriesUnit.Number, SeriesUnit.Dollars, SeriesUnit.HashRate) && last > 0) changeOfYear(s.points) else null
        s.name to s.say(last) + if (change != null) " (${signed(change * 100)}% in a year)" else ""
    } + ("Week from" to found[0].points.last().first.full)
}

private fun yearText(points: List<Point>, same: String, less: String): String {
    val change = changeOfYear(points) ?: return ""
    return if (abs(change) < 0.05) "About as $same as a year ago." else "${formatFixed(abs(change) * 100, 0)}% ${if (change > 0) "more" else less} than a year ago."
}

private fun used(c: Company): Question? {
    val found = series(c, "wallets", "transactions", "transfers", "holders")
    val first = found.firstOrNull() ?: return null
    val change = changeOfYear(first.points)
    return Question(
        "used", "Is it being used?", "${first.say(first.points.last().second)} ${first.name.lowercase()} a day",
        "${yearText(first.points, "many", "fewer")} ${first.text}".trim(), mini(first.points), weekRows(found),
        if (change == null) 0 else trendOf(change, abs(change) < 0.05), found,
    )
}

private fun moved(c: Company): Question? {
    val found = series(c, "moved", "chain_trades", "stablecoins", "deposits")
    val first = found.firstOrNull() ?: return null
    val daily = first.name == "Moved on the chain" || first.name == "Traded on the chain"
    return Question(
        "moved", "How much money is on its network?", first.say(first.points.last().second) + if (daily) " a day" else "",
        "${first.name}. ${first.text} ${yearText(first.points, "much", "less")}".trim(), mini(first.points), weekRows(found), 0, found,
    )
}

private fun fees(c: Company): Question? {
    val found = series(c, "fees").ifEmpty { series(c, "chain_fees") }
    val points = found.firstOrNull()?.points ?: return null
    val year = points.takeLast(52).map { it.second }.average() * 365
    val cap = c.num("marketCap")
    val hashes = series(c, "hash_rate")
    return Question(
        "fees", "What do people pay to use it?", "${big(points.last().second, "USD")} a day",
        "The fees of its network. They show what using it is worth to people, and can pay those who keep it running.", mini(points),
        rows(
            "In a year, at the last year's average" to big(year, "USD"),
            "Market value / fees of a year" to if (cap != null && c.currency in listOf("USD", "") && year > 0) formatFixed(cap / year, 0) else null,
        ) + weekRows(hashes),
        0, found + hashes,
    )
}

private fun inProfit(c: Company): Question? {
    val found = series(c, "paid")
    val points = found.firstOrNull()?.points ?: return null
    val now = points.last().second
    val even = abs(now - 1) < 0.03
    val values = points.map { it.second }
    return Question(
        "in_profit", "Are its holders in profit?", if (even) "About even" else "${formatFixed(abs(now - 1) * 100, 0)}% ${if (now > 1) "up" else "down"}",
        "The average holder, going by the price each coin last moved at. Many in deep profit can mean many who want to sell.", mini(points),
        listOf(
            "Price / what was paid" to formatFixed(now, 2), "Weeks that were lower" to pct(values.count { it < now }.toDouble() / values.size),
            "Highest since ${points.first().first.year}" to formatFixed(values.max(), 2), "Lowest" to formatFixed(values.min(), 2),
        ),
        trendOf(now - 1, even), found,
    )
}

/** From the coins that lie there, not from the daily flows, which add up to far more until they are corrected. */
private fun onExchanges(c: Company): Question? {
    val found = series(c, "on_exchanges", "to_exchanges")
    val points = found.firstOrNull()?.takeIf { it.unit == SeriesUnit.Share }?.points ?: return null
    val now = points.last().second
    val made = c.num("circulatingSupply") ?: 0.0
    val details = listOf("A month ago" to 4, "A year ago" to 52).mapNotNull { (name, weeks) ->
        earlier(points, weeks)?.let { then ->
            val coins = abs(now - then) * made
            name to pct(then, 1) + if (made > 0 && abs(now - then) >= 0.0005) ", ${count(threeFigures(coins))} coins ${if (then < now) "fewer" else "more"}" else ""
        }
    }
    return Question(
        "on_exchanges", "How many coins lie on exchanges?", "${pct(now, 1)} of all",
        "Coins go to an exchange mostly to be sold, and leave it to be kept. The last weeks can still be corrected by the source.",
        mini(points), details + ("Week from" to points.last().first.full), 0, found,
    )
}

private fun threeFigures(v: Double): Double {
    val unit = 10.0.pow(floor(log10(v)) - 2)
    return floor(v / unit + 0.5) * unit
}

private fun bets(c: Company): Question? {
    val found = series(c, "funding", "mood")
    val first = found.firstOrNull() ?: return null
    val mood = c.network["mood"]?.lastOrNull()?.second
    val word = mood?.let { m -> listOf(25 to "extreme fear", 45 to "fear", 55 to "neutral", 75 to "greed").firstOrNull { m < it.first }?.second ?: "extreme greed" }
    val moodRow = rows("Mood of the crypto market" to mood?.let { "${formatFixed(it, 0)} of 100, $word" })
    val q = "What do traders bet on?"
    if (first.unit != SeriesUnit.Share) return Question("bets", q, "${formatFixed(mood!!, 0)} of 100: $word", first.text, mini(first.points), moodRow, 0, found)
    val rate = first.points.last().second
    return Question(
        // without a lean the rate rests at 0.01% every 8 hours, 11% a year: that much is no bet on a rise
        "bets", q, if (rate < -0.02) "On a fall" else if (rate > 0.13) "On a rise" else "Neither way",
        "Those with borrowed money, on Binance. The side with more bets pays the other; about 11% a year for a rise is normal. When nearly all bet one way, prices can turn sharply.",
        mini(first.points), listOf((if (rate >= 0) "A bet on a rise costs, a year" else "A bet on a rise earns, a year") to pct(abs(rate), 1)) + moodRow, 0, found,
    )
}

private fun coinTrade(c: Company): Question {
    val q = "Is it easy to sell?"
    val volume = c.num("volume24Hr")?.takeIf { it != 0.0 } ?: return unknown("trade", q, "trading volume", c)
    val cap = c.num("marketCap")?.takeIf { it != 0.0 }
    val history = series(c, "volume")
    return Question(
        "trade", q, "${big(volume, c.currency)} a day",
        "Traded in the last 24 hours, added up over the exchanges" + (if (cap != null) ", ${pct(volume / cap, 1)} of all coins in circulation." else ".") +
            " The more is traded, the less a sale of yours moves the price.",
        null, weekRows(history), 0, history,
    )
}

private val COIN_PAYING = Question(
    "paying", "What does it pay you?", "Nothing by itself",
    "A coin earns no profit, so there is no dividend, and no profit to measure its price by. Some coins can be lent or staked for a reward, at a risk.",
)

/**
 * The questions in their order, under a heading each for a fund and a coin. One that needs figures which only some coins
 * have is left out without them.
 */
fun questions(c: Company, today: Day): List<Question> = when (c.kind) {
    Kind.Fund -> listOf(
        "What you buy" to listOf(holding(c), valued(c), bonds(c), size(c)),
        "What it costs you" to listOf(cost(c), fair(c), fundTrade(c)),
        "How it moves" to listOf(done(c), falling(c), swinging(c), movesWith(c), fundPaying(c, today)),
    )
    Kind.Coin -> listOf(
        "The coin" to listOf(coinSize(c), supply(c), owned(c), COIN_PAYING),
        "Its network" to listOf(used(c), moved(c), fees(c), inProfit(c), onExchanges(c)),
        "Its market" to listOf(done(c), falling(c), swinging(c), movesWith(c), coinTrade(c), bets(c)),
    )
    else -> listOf("" to listOf(expensive(c), growing(c), earning(c), debt(c), paying(c, today), analysts(c)))
}.flatMap { (group, found) -> found.mapNotNull { it?.copy(group = group) } }

/** What the page shows: of a fund or coin only what is known, as a gold note has no fee, holdings or size. */
fun shownQuestions(c: Company, today: Day): List<Question> {
    val all = questions(c, today)
    return if (c.kind == Kind.Company) all else all.filter { it.answer != NOT_KNOWN }.ifEmpty { all }
}

/** Round values from at or below [lo] to at or above [hi], about [parts] steps of them. */
fun roundMarks(lo: Double, hi: Double, parts: Int = 4): List<Double> {
    val rough = (hi - lo) / parts
    val unit = 10.0.pow(floor(log10(rough)))
    val step = listOf(1.0, 2.0, 2.5, 5.0, 10.0).map { it * unit }.first { it >= rough * 0.999 }
    return (floor(lo / step + 1e-9).toLong()..ceil(hi / step - 1e-9).toLong()).map { it * step }
}
