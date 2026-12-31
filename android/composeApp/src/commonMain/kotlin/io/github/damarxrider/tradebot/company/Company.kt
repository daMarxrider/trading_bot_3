// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.company

import io.github.damarxrider.tradebot.account.shortCompanyName
import io.github.damarxrider.tradebot.account.unitOf
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.isCrypto
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * One company, fund or coin (#435), as the desktop's `tradebot.company`: a flow ([flowOf]) and plain questions with
 * their answers ([questions]). It is read from the same raw form as there ([parseCompany]), so `company.json` holds
 * both to the same answers. A figure the source doesn't have is null and left out, never 0.
 */
data class Company(
    val symbol: String,
    val info: Map<String, String> = emptyMap(),
    val years: List<Year> = emptyList(),
    /** Daily closes, split-adjusted; [total] is the same with dividends reinvested. */
    val prices: List<Point> = emptyList(),
    val total: List<Point> = emptyList(),
    val dividends: List<Point> = emptyList(),
    val quarters: List<Quarter> = emptyList(),
    val holdings: List<Holding> = emptyList(),
    val classes: Map<String, Double> = emptyMap(),
    val sectors: Map<String, Double> = emptyMap(),
    val ratings: Map<String, Double> = emptyMap(),
    val averages: Map<String, Double> = emptyMap(),
    /** What takes longer ([withMore]): a coin's network and owners, and the prices to compare with. */
    val network: Map<String, List<Point>> = emptyMap(),
    val owners: Owners? = null,
    val others: Map<String, List<Point>> = emptyMap(),
    /** The years before this one are from the SEC (#445), "": none are. */
    val older: String = "",
    val error: String = "",
) {
    fun num(key: String): Double? = info[key]?.toDoubleOrNull()?.takeIf { it.isFinite() }

    fun text(key: String): String = info[key].orEmpty()

    val kind: Kind?
        get() {
            val kind = when (text("quoteType").uppercase()) {
                "EQUITY" -> Kind.Company
                "ETF", "MUTUALFUND" -> Kind.Fund
                "CRYPTOCURRENCY" -> Kind.Coin
                else -> null
            }
            // Yahoo calls a gold or commodity note a stock, but it has neither accounts nor a sector
            return if (kind == Kind.Company && years.isEmpty() && text("sector").isEmpty()) Kind.Fund else kind
        }

    val name: String
        get() = listOf(if (kind == Kind.Coin) text("name") else "", text("longName"), text("shortName"), symbol).first { it.isNotEmpty() }

    /** A bank or insurer: its accounts have no cost of sales, and borrowing is its business. */
    val financial: Boolean get() = text("sector") == "Financial Services"

    /** The price's currency as quoted, `GBp` for pence. */
    val currency: String get() = text("currency")

    /** The currency of the accounts. */
    val books: String get() = text("financialCurrency").ifEmpty { unitOf(currency).first }

    fun nextResults(today: Day): Day? = quarters.filter { it.reported == null && it.day >= today }.minOfOrNull { it.day }
}

enum class Kind(val word: String) { Company("company"), Fund("fund"), Coin("coin") }

typealias Point = Pair<Day, Double>

data class Year(
    val end: Day, val sales: Double? = null, val cost: Double? = null, val gross: Double? = null, val research: Double? = null,
    val selling: Double? = null, val operating: Double? = null, val tax: Double? = null, val minority: Double? = null, val profit: Double? = null,
    val dividends: Double? = null, val buybacks: Double? = null, val shares: Double? = null,
    /** The year's last close, for a year the daily prices don't reach. */
    val price: Double? = null,
) {
    val label: String get() = end.year.toString()
}

data class Quarter(val day: Day, val expected: Double?, val reported: Double?)

data class Holding(val symbol: String, val name: String, val share: Double)

data class Owners(val coins: Double?, val count: Int, val companies: List<Owner>)

data class Owner(val name: String, val country: String, val coins: Double, val share: Double)

internal const val SLIVER = 0.003

/** Sales this many times cost and gross profit together are those before rebates (Novo Nordisk's at Yahoo). */
private const val INFLATED = 1.5
internal const val RATE = "US interest rate"

/** A stock, a fund or a crypto pair, going by the symbol; not a ratio, an index, a future or a currency. */
fun companySupported(symbol: String): Boolean =
    symbol.isNotEmpty() && ':' !in symbol && '=' !in symbol && !symbol.startsWith("^") && (!isCrypto(symbol) || symbol.count { it == '/' } == 1)

// -- reading ------------------------------------------------------------------------------------

private val JsonElement?.obj: JsonObject? get() = this as? JsonObject
private val JsonElement?.arr: JsonArray get() = this as? JsonArray ?: JsonArray(emptyList())
private val JsonElement?.str: String get() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()
private val JsonElement?.num: Double? get() = str.toDoubleOrNull()?.takeIf { it.isFinite() }

private fun points(rows: JsonElement?, value: Int = 1): List<Point> =
    rows.arr.mapNotNull { r -> Day.parse(r.arr.getOrNull(0).str)?.let { d -> r.arr.getOrNull(value).num?.let { d to it } } }

/** The raw form of the desktop's `fetch_raw` as a [Company]; years without sales and profit are left out. */
fun parseCompany(symbol: String, raw: JsonObject): Company {
    val years = parseYears(raw["years"].obj.orEmpty())
    val fund = raw["fund"].obj
    fun shares(part: String) = fund?.get(part).obj.orEmpty().mapNotNull { (k, v) -> v.num?.takeIf { it > 0 }?.let { k to it } }.toMap()
    return Company(
        symbol,
        raw["info"].obj.orEmpty().mapValues { it.value.str }.filterValues { it.isNotEmpty() },
        years, points(raw["prices"]), points(raw["prices"], 2), points(raw["dividends"]),
        raw["quarters"].arr.mapNotNull { r -> Day.parse(r.arr.getOrNull(0).str)?.let { Quarter(it, r.arr.getOrNull(1).num, r.arr.getOrNull(2).num) } }
            .sortedByDescending { it.day },
        fund?.get("holdings").arr.mapNotNull { r ->
            r.arr.getOrNull(2).num?.takeIf { it > 0 }?.let { Holding(r.arr[0].str, shortCompanyName(r.arr[1].str), it) }
        },
        shares("classes"), shares("sectors"), shares("ratings"), shares("averages"),
    )
}

/** [raw]: the year's end -> its figures, money spent negative. */
internal fun parseYears(raw: Map<String, JsonElement>): List<Year> =
    raw.entries.sortedBy { it.key }.mapNotNull { (end, row) ->
        val f = row.obj ?: return@mapNotNull null
        fun spent(key: String) = f[key].num?.let { if (it == 0.0) 0.0 else -it } // money spent is negative there
        val cost = f["cost"].num
        val gross = f["gross"].num
        val sales = f["sales"].num
        val whole = if (cost != null && gross != null) cost + gross else null
        val y = Year(
            Day.parse(end) ?: return@mapNotNull null, if (whole != null && (sales == null || (whole > 0 && whole * INFLATED < sales))) whole else sales, cost, gross,
            f["research"].num, f["selling"].num, f["operating"].num, f["tax"].num, f["minority"].num, f["profit"].num,
            spent("dividends"), spent("buybacks"), f["shares"].num, f["price"].num,
        )
        y.takeIf { it.sales != null || it.profit != null }
    }

/** With business years from before the known ones. */
internal fun Company.withOlder(found: List<Year>): Company {
    val first = years.firstOrNull() ?: return this
    val before = found.filter { it.end < first.end }
    return if (before.isEmpty()) this else copy(years = before + years, older = older.ifEmpty { first.label })
}

/** With the raw form of the desktop's `fetch_more`. */
fun Company.withMore(raw: JsonObject): Company {
    fun series(part: String) = raw[part].obj.orEmpty().mapValues { points(it.value) }.filterValues { it.isNotEmpty() }
    val o = raw["owners"].obj
    val companies = o?.get("companies").arr.mapNotNull { r ->
        r.arr.getOrNull(2).num?.let { Owner(r.arr[0].str, r.arr[1].str, it, r.arr.getOrNull(3).num ?: 0.0) }
    }
    return copy(
        network = series("network"), others = series("others"),
        owners = if (companies.isEmpty()) null else Owners(o?.get("coins").num, o?.get("count").num?.toInt() ?: companies.size, companies),
    )
}

// -- how figures read ----------------------------------------------------------------------------

private val SIGNS = mapOf("EUR" to "€", "USD" to "$", "GBP" to "£", "JPY" to "¥")
private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")

internal fun sign(currency: String): String = SIGNS[currency].orEmpty()

/** `€36.8 bn`, `€850 m`, `3,809 bn TWD`. */
fun big(v: Double, currency: String): String {
    val a = abs(v)
    val (n, unit) = if (a >= 9.5e8) a / 1e9 to " bn" else if (a >= 1e5) a / 1e6 to " m" else a to ""
    val text = formatFixed(n, if (unit.isEmpty()) 0 else if (n < 0.995) 2 else if (n >= (if (unit == " bn") 1000 else 100)) 0 else 1)
    val minus = if (v < 0) "-" else ""
    val s = sign(currency)
    return if (s.isNotEmpty()) "$minus$s$text$unit" else "$minus$text$unit $currency".trimEnd()
}

/** A number of coins: `20.1 m`. */
fun count(v: Double): String = if (v >= 1e6) big(v, "") else formatFixed(v, 0)

/** A price or dividend per share; pence keep their p. */
fun perShare(v: Double, currency: String, digits: Int = 2): String {
    if (currency == "GBp") return formatFixed(v, if (abs(v) >= 100) 0 else 1) + "p"
    val s = sign(currency)
    return if (s.isNotEmpty()) s + formatFixed(v, digits) else "${formatFixed(v, digits)} $currency".trimEnd()
}

/** Enough decimals to tell a cheap coin's price: 2 from one up, else to four figures. */
fun priceDigits(price: Double): Int {
    if (price >= 1 || price <= 0) return 2
    var p = price
    for (d in 1..9) {
        p *= 10
        if (d >= 2 && p >= 1000) return d
    }
    return 9
}

internal fun pct(v: Double, digits: Int = 0): String = formatFixed(v * 100, digits) + "%"

/** With its sign, `+12%`. */
internal fun signed(v: Double, digits: Int = 0): String = formatFixed(v, digits).let { if (it.startsWith("-")) it else "+$it" }

internal val Day.monthYear: String get() = "${MONTHS[month - 1]} $year"
internal val Day.shortMonthYear: String get() = "${MONTHS[month - 1].take(3)} $year"
internal val Day.full: String get() = "${day.toString().padStart(2, '0')} ${MONTHS[month - 1].take(3)} $year"

// -- the flow ------------------------------------------------------------------------------------

enum class NodeKind { Money, Cost, Paid, Extra }

data class Node(val id: String, val label: String, val value: Double, val kind: NodeKind, val column: Int)

/** [links]: from, to, how much. */
class Flow(first: Node) {
    val nodes = mutableListOf(first)
    val links = mutableListOf<Triple<String, String, Double>>()

    /** Divides [source] into [parts]; when they are more than it has, the rest comes in through an extra bar named by [gap]. */
    internal fun split(source: String, column: Int, all: List<Node>, gap: Pair<String, String> = "" to "") {
        val small = nodes[0].value * SLIVER
        val parts = all.filter { it.value > if (it.id == "other" || it.id == "interest") small else 0.0 }
        val have = nodes.first { it.id == source }.value
        val need = parts.sumOf { it.value }
        nodes += parts.map { it.copy(column = column + 1) }
        val missing = if (need - have > small) need - have else 0.0
        if (missing > 0) nodes.add(nodes.indexOfFirst { it.id == source } + 1, Node(gap.first, gap.second, missing, NodeKind.Extra, column))
        var left = have
        for (p in parts) {
            val own = min(p.value, left)
            left -= own
            if (own > need * 1e-9) links += Triple(source, p.id, own)
            if (missing > 0 && p.value - own > need * 1e-9) links += Triple(gap.first, p.id, p.value - own)
        }
    }
}

private fun money(id: String, label: String, v: Double) = Node(id, label, v, NodeKind.Money, 0)
private fun cost(id: String, label: String, v: Double) = Node(id, label, v, NodeKind.Cost, 0)
private fun paid(id: String, label: String, v: Double) = Node(id, label, v, NodeKind.Paid, 0)

/** Where the year's sales went, or null without sales or profit (desktop `money_flow`). */
fun moneyFlow(y: Year, financial: Boolean = false): Flow? {
    val sales = y.sales?.takeIf { it > 0 } ?: return null
    val profit = y.profit ?: return null
    val flow = Flow(money("sales", if (financial) "Income" else "Sales", sales))
    val selling = max(y.selling ?: 0.0, 0.0)
    val research = max(y.research ?: 0.0, 0.0)
    val tax = y.tax ?: 0.0
    val others = if (profit > 0) max(-(y.minority ?: 0.0), 0.0) else 0.0
    val operating = y.operating
    val column: Int
    if (y.cost != null && operating != null && operating > 0 && profit > 0 && sales - y.cost > 0) {
        val after = sales - y.cost
        flow.split("sales", 0, listOf(money("after", "After delivery", after), cost("cost", "Cost of delivery", y.cost)))
        flow.split(
            "after", 1,
            listOf(
                money("operating", "Operating profit", operating), cost("selling", "Selling and administration", selling),
                cost("research", "Research", research), cost("other", "Other costs", after - selling - research - operating),
            ),
            "income" to "Other income",
        )
        flow.split(
            "operating", 2,
            listOf(
                money("profit", "Profit", profit), cost("tax", "Tax", tax), cost("others", "Other owners' share", others),
                cost("interest", "Interest and other", operating - profit - max(tax, 0.0) - others),
            ),
            "financial" to if (tax < 0) "Tax refund and other income" else "Other income",
        )
        column = 3
    } else {
        val direct = max(y.cost ?: 0.0, 0.0)
        flow.split(
            "sales", 0,
            listOf(
                money("profit", "Profit", profit), cost("cost", "Cost of delivery", direct),
                cost("selling", if (direct > 0) "Selling and administration" else "Administration", selling), cost("research", "Research", research),
                cost("other", "Other costs", sales - profit - direct - selling - research - max(tax, 0.0) - others),
                cost("tax", "Tax", tax), cost("others", "Other owners' share", others),
            ),
            if (profit < 0) "loss" to "Loss" else "income" to "Other income",
        )
        column = 1
    }
    if (profit > 0 && (y.dividends != null || y.buybacks != null)) {
        val dividends = max(y.dividends ?: 0.0, 0.0)
        val back = max(y.buybacks ?: 0.0, 0.0)
        flow.split(
            "profit", column,
            listOf(paid("dividends", "Dividends", dividends), paid("buybacks", "Own shares bought back", back), money("kept", "Kept in the company", profit - dividends - back)),
            "reserves" to "From reserves",
        )
    }
    return flow
}

private val SECTORS = mapOf(
    "realestate" to "Real estate", "consumer_cyclical" to "Consumer goods, cyclical", "basic_materials" to "Materials",
    "consumer_defensive" to "Everyday goods", "technology" to "Technology", "communication_services" to "Communication",
    "financial_services" to "Finance", "utilities" to "Utilities", "industrials" to "Industry", "energy" to "Energy", "healthcare" to "Health",
)
private val RATINGS = mapOf(
    "aaa" to "Rated AAA", "aa" to "Rated AA", "a" to "Rated A", "bbb" to "Rated BBB", "bb" to "Rated BB", "b" to "Rated B",
    "below_b" to "Rated below B", "other" to "Not rated",
)
private val CLASSES = mapOf(
    "stockPosition" to "Stocks", "bondPosition" to "Bonds", "cashPosition" to "Cash", "preferredPosition" to "Preferred shares",
    "convertiblePosition" to "Convertible bonds", "otherPosition" to "Other",
)

/** What a fund holds, as shares of it: stocks, bonds and cash, then the stocks' sectors and the bonds' ratings. */
fun fundFlow(c: Company): Flow? {
    val classes = c.classes.filterValues { it >= 0.0005 }.ifEmpty { if (c.sectors.isEmpty()) return null else mapOf("stockPosition" to 1.0) }
    val flow = Flow(money("fund", "The fund", classes.values.sum()))
    flow.split(
        "fund", 0,
        classes.entries.sortedByDescending { it.value }.map { (k, v) ->
            Node(k, CLASSES[k] ?: "Other", v, if (k == "bondPosition") NodeKind.Paid else if (k == "cashPosition" || k == "otherPosition") NodeKind.Cost else NodeKind.Money, 0)
        },
    )
    for ((source, parts, names) in listOf(Triple("stockPosition", c.sectors, SECTORS), Triple("bondPosition", c.ratings, RATINGS))) {
        val known = parts.filter { it.value > 0 && it.key in names }
        val have = classes[source] ?: continue
        if (known.isEmpty()) continue
        val whole = max(known.values.sum(), 1.0)
        val kind = if (source == "bondPosition") NodeKind.Paid else NodeKind.Money
        val shown = known.entries.sortedByDescending { it.value }.map { (k, v) -> Node(k, names.getValue(k), v / whole * have, kind, 0) }.filter { it.value >= 0.02 }
        val rest = have - shown.sumOf { it.value }
        flow.split(source, 1, if (rest > SLIVER) shown + cost("$source-rest", "Others", rest) else shown)
    }
    return flow
}

/** How many coins there are, against how many there can ever be. */
fun coinFlow(c: Company): Flow? {
    val out = c.num("circulatingSupply") ?: 0.0
    val made = max(c.num("totalSupply") ?: 0.0, out)
    val most = c.num("maxSupply") ?: 0.0
    if (made == 0.0 || out == 0.0) return null
    val whole = max(most, made)
    val flow = Flow(money("all", if (most > 0) "Most there can be" else "Coins made so far", whole))
    val limited = most > 0 && whole - made > whole * SLIVER
    if (limited) flow.split("all", 0, listOf(money("made", "Made so far", made), cost("future", "Still to come", whole - made)))
    val parts = listOf(paid("out", "In circulation", out)) + if (made - out > made * SLIVER) listOf(cost("held", "Held back", made - out)) else emptyList()
    flow.split(if (limited) "made" else "all", if (limited) 1 else 0, parts)
    return flow
}

fun flowOf(c: Company, year: Year?): Flow? = when (c.kind) {
    Kind.Fund -> fundFlow(c)
    Kind.Coin -> coinFlow(c)
    else -> year?.let { moneyFlow(it, c.financial) }
}
