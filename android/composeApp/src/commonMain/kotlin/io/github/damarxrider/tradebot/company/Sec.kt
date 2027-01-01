// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.company

import io.github.damarxrider.tradebot.data.Day
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.abs
import kotlin.math.max

/*
 * A company's older business years from the US regulator (#445), as the desktop's `tradebot.sec`: Yahoo has the last four
 * or five, the SEC's company facts go back to about 2009. A name there counts only when its figures are Yahoo's in the
 * years both have, which also shows whether it is the right company. `company.json` holds both apps to the same answers.
 */

internal const val SEC = "SEC"
internal const val SEC_AGENT = "tradebot (open-source trading app)" // it turns away clients that pose as a browser
internal const val SEC_TICKERS = "https://www.sec.gov/files/company_tickers.json"
internal fun secFacts(number: Int) = "https://data.sec.gov/api/xbrl/companyfacts/CIK${number.toString().padStart(10, '0')}.json"

private const val YEARS = 10
private const val SAME = 0.02
private const val RESTATED = 0.10

/** A year's figure -> the names it goes by, US rules first, then the international ones. */
private val NAMES = mapOf(
    "sales" to listOf(
        "RevenueFromContractWithCustomerExcludingAssessedTax", "Revenues", "RevenuesNetOfInterestExpense",
        "RevenueFromContractWithCustomerIncludingAssessedTax", "SalesRevenueNet", "SalesRevenueGoodsNet",
        "SalesRevenueServicesNet", "Revenue", "RevenueFromContractsWithCustomers", "RevenueFromSaleOfGoods",
    ),
    "cost" to listOf("CostOfRevenue", "CostOfGoodsAndServicesSold", "CostOfGoodsSold", "CostOfSales"),
    "gross" to listOf("GrossProfit"),
    "research" to listOf("ResearchAndDevelopmentExpense", "ResearchAndDevelopmentExpenseExcludingAcquiredInProcessCost"),
    "selling" to listOf("SellingGeneralAndAdministrativeExpense"),
    "operating" to listOf("OperatingIncomeLoss", "ProfitLossFromOperatingActivities"),
    "tax" to listOf("IncomeTaxExpenseBenefit", "IncomeTaxExpenseContinuingOperations"),
    "minority" to listOf("NetIncomeLossAttributableToNoncontrollingInterest", "ProfitLossAttributableToNoncontrollingInterests"),
    "profit" to listOf("NetIncomeLoss", "ProfitLoss", "ProfitLossAttributableToOwnersOfParent"),
    "dividends" to listOf("PaymentsOfDividends", "PaymentsOfDividendsCommonStock", "DividendsPaidClassifiedAsFinancingActivities"),
    "buybacks" to listOf("PaymentsForRepurchaseOfCommonStock", "PaymentsToAcquireOrRedeemEntitysShares"),
    "shares" to listOf("CommonStockSharesOutstanding", "WeightedAverageNumberOfDilutedSharesOutstanding", "AdjustedWeightedAverageShares"),
)
private val KEYS = NAMES.flatMap { (key, names) -> names.map { it to key } }.toMap()

/** Positive there, negative at Yahoo. */
private val SPENT = setOf("minority", "dividends", "buybacks")
private val REPORTS = listOf("10-K", "20-F", "40-F")

/** A company that got a new number when it was reorganised -> the numbers its older reports are under. */
internal val EARLIER = mapOf(
    2012383 to listOf(1364742), 1652044 to listOf(1288776), 1744489 to listOf(1001039), 1739940 to listOf(701221), 1613103 to listOf(64670),
    1730168 to listOf(1649338), 1841666 to listOf(6769), 1551182 to listOf(31277),
)
private val FORMS = setOf(
    "inc", "incorporated", "corp", "corporation", "co", "company", "ltd", "limited", "plc", "ag", "se", "sa", "nv", "ab", "asa",
    "a", "s", "n", "v", "the", "holding", "holdings", "group", "adr", "de", "new", "and",
)

internal class Fact(val end: Day, val value: Double, val filed: Day)
internal class SecTicker(val number: Int, val ticker: String, val name: String)

private val JsonElement?.obj: JsonObject? get() = this as? JsonObject
private val JsonElement?.arr: JsonArray get() = this as? JsonArray ?: JsonArray(emptyList())
private val JsonElement?.text: String get() = (this as? JsonPrimitive)?.contentOrNull.orEmpty()

internal fun secTickers(raw: JsonElement): List<SecTicker> = raw.obj.orEmpty().values.mapNotNull { r ->
    val o = r.obj
    o?.get("cik_str").text.toIntOrNull()?.let { SecTicker(it, o?.get("ticker").text, o?.get("title").text) }
}

internal fun plainName(name: String): String =
    name.lowercase().replace("'", "").split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() && it !in FORMS }.joinToString(" ")

/** The companies [symbol] can be at the SEC, the likeliest first: by its ticker, and by [name] for one listed elsewhere. */
internal fun secNumbers(symbol: String, name: String, tickers: List<SecTicker>): List<Int> {
    val plain = plainName(name)
    val same = if (plain.isEmpty()) emptyList() else tickers.filter { plainName(it.name) == plain }.map { it.number }
    val listed = tickers.filter { it.ticker == symbol.substringBefore('.').uppercase() }.map { it.number }
    // SAN.PA is Sanofi and SAN Santander: with an exchange's ending the name says more than the ticker
    return (if ('.' in symbol) same + listed else listed + same).distinct().take(3)
}

/** Every name's yearly figures in [currency] as last reported, from the SEC's company facts. */
internal fun secYearly(raw: JsonElement, currency: String): Map<String, List<Fact>> {
    val out = LinkedHashMap<String, List<Fact>>()
    for (rules in listOf("us-gaap", "ifrs-full")) {
        for ((name, fact) in raw.obj?.get("facts").obj?.get(rules).obj.orEmpty()) {
            val key = KEYS[name] ?: continue
            val latest = HashMap<Day, Fact>()
            for (row in fact.obj?.get("units").obj?.get(if (key == "shares") "shares" else currency).arr) {
                val r = row.obj ?: continue
                if (REPORTS.none { r["form"].text.startsWith(it) }) continue
                val end = Day.parse(r["end"].text) ?: continue
                val filed = Day.parse(r["filed"].text) ?: continue
                val value = (r["val"] as? JsonPrimitive)?.doubleOrNull ?: continue
                // a quarter, or several years added up
                if ("start" in r && (end.epochDay - (Day.parse(r["start"].text) ?: continue).epochDay) !in 340..380) continue
                if (latest[end].let { it == null || filed >= it.filed }) latest[end] = Fact(end, value, filed)
            }
            if (latest.isNotEmpty()) out[name] = latest.values.sortedBy { it.end }
        }
    }
    return out
}

internal fun lastDay(year: Int, month: Int): Day = (if (month == 12) Day(year + 1, 1, 1) else Day(year, month + 1, 1)).plusDays(-1)

/** The end of [month] within ten days of [day], as Yahoo names a business year of whole weeks; null when it ended at another time. */
private fun monthEnd(day: Day, month: Int): Day? = (day.year - 1..day.year + 1).map { lastDay(it, month) }.firstOrNull { abs(it.epochDay - day.epochDay) <= 10 }

private fun close(a: Double, b: Double, by: Double) = abs(a - b) <= by * max(abs(a), abs(b))

/** One figure over the years from the names it goes by: those with [known]'s figures count, then those that agree with what counts already. */
private fun seriesOf(facts: List<Map<Day, Double>>, known: Map<Day, Double>): Map<Day, Double> {
    var out = emptyMap<Day, Double>()
    val rest = mutableListOf<Map<Day, Double>>()
    for (fact in facts) {
        val shared = known.keys.filter { it in fact }
        val right = shared.count { close(fact.getValue(it), known.getValue(it), SAME) }
        if (right > 0 && right >= minOf(2, known.size) && shared.size - right <= (if (right >= 3) 1 else 0)) {
            out = fact + out
        } else if (shared.isEmpty()) {
            rest += fact
        }
    }
    for (fact in rest) {
        val shared = out.keys.filter { it in fact }
        if (shared.any { close(fact.getValue(it), out.getValue(it), SAME) } && shared.all { close(fact.getValue(it), out.getValue(it), RESTATED) }) out = fact + out
    }
    return out
}

/**
 * The business years before [years] (the desktop's raw form), without a gap; empty when the reports aren't this company's.
 * [splits]: day and ratio, as the shares of an old report are counted as they were then.
 */
internal fun olderYears(years: Map<Day, Map<String, Double>>, reports: List<Map<String, List<Fact>>>, splits: List<Pair<Day, Double>> = emptyList()): Map<Day, Map<String, Double>> {
    val ends = years.filter { "sales" in it.value }.keys.sorted()
    if (ends.isEmpty()) return emptyMap()
    val month = ends.last().month
    val found = NAMES.mapValues { (key, names) ->
        val facts = reports.flatMap { report ->
            names.mapNotNull { name ->
                report[name]?.mapNotNull { f ->
                    var v = f.value
                    if (key == "shares") splits.forEach { (day, ratio) -> if (day > f.filed) v *= ratio }
                    monthEnd(f.end, month)?.let { it to if (key in SPENT && v != 0.0) -v else v }
                }?.toMap()?.takeIf { it.isNotEmpty() }
            }
        }
        seriesOf(facts, years.mapNotNull { (end, row) -> row[key]?.let { end to it } }.toMap())
    }
    // the sales must be this company's, and so must the profit: two that are alike in one are not in both
    val sales = found.getValue("sales")
    if (sales.isEmpty() || found.getValue("profit").isEmpty()) return emptyMap()
    return (1..YEARS).map { lastDay(ends.first().year - it, month) }
        .takeWhile { it.year >= ends.last().year - YEARS && it in sales }
        .associateWith { end -> found.mapNotNull { (key, series) -> series[end]?.let { key to it } }.toMap() }
}
