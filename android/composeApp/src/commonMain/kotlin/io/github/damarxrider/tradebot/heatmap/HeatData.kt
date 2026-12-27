// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.heatmap

import io.github.damarxrider.tradebot.account.unitOf
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.screener.IndexUniverses
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs

/*
 * What the Heat map page (#452) shows, by the rules of the desktop's `tradebot/heatmap.py`: the same functions under the
 * same names, checked against it with golden values (android/tools/heatmap_goldens.py).
 */

/** Desktop `heatmap.COUNTRIES`. */
val COUNTRIES = linkedMapOf(
    "us" to "USA", "de" to "Germany", "gb" to "UK", "fr" to "France", "jp" to "Japan", "cn" to "China", "in" to "India", "hk" to "Hong Kong",
    "ca" to "Canada", "ch" to "Switzerland", "kr" to "South Korea", "tw" to "Taiwan", "au" to "Australia", "nl" to "Netherlands", "br" to "Brazil",
    "sa" to "Saudi Arabia", "se" to "Sweden", "dk" to "Denmark", "es" to "Spain", "it" to "Italy", "sg" to "Singapore", "no" to "Norway",
    "be" to "Belgium", "fi" to "Finland", "mx" to "Mexico",
)

/** Yahoo's codes of each country's main exchange. */
internal val EXCHANGES = linkedMapOf(
    "us" to "NMS NYQ BTS", "de" to "GER", "gb" to "LSE", "fr" to "PAR", "jp" to "JPX", "cn" to "SHH SHZ", "in" to "NSI", "hk" to "HKG", "ca" to "TOR",
    "ch" to "EBS", "kr" to "KSC KOE", "tw" to "TAI TWO", "au" to "ASX", "nl" to "AMS", "br" to "SAO", "sa" to "SAU", "se" to "STO", "dk" to "CPH",
    "es" to "MCE", "it" to "MIL", "sg" to "SES", "no" to "OSL", "be" to "BRU", "fi" to "HEL", "mx" to "MEX",
)

/** Yahoo's sector keys and what the app calls them. */
val SECTORS = linkedMapOf(
    "technology" to "Technology", "financial_services" to "Finance", "industrials" to "Industry", "communication_services" to "Media",
    "consumer_cyclical" to "Consumer", "healthcare" to "Health", "energy" to "Energy", "consumer_defensive" to "Staples",
    "basic_materials" to "Materials", "utilities" to "Utilities", "realestate" to "Real estate",
)

/** The kinds of ETFs. */
val ETF_KINDS = linkedMapOf(
    "stocks" to "Stocks", "bonds" to "Bonds", "commodities" to "Commodities", "property" to "Property", "mixed" to "Mixed", "crypto" to "Crypto",
)

/** Morningstar's categories as Yahoo's screener knows them (December 2026). */
internal val ETF_CATEGORIES: Map<String, List<String>> = linkedMapOf(
    "stocks" to (
        "Large Blend|Large Growth|Large Value|Mid-Cap Blend|Mid-Cap Growth|Mid-Cap Value|Small Blend|Small Growth|Small Value|" +
        "Foreign Large Blend|Foreign Large Growth|Foreign Large Value|Foreign Small/Mid Blend|Foreign Small/Mid Growth|" +
        "Foreign Small/Mid Value|Global Large-Stock Blend|Global Large-Stock Growth|Global Large-Stock Value|Global Small/Mid Stock|" +
        "Diversified Emerging Markets|Europe Stock|Japan Stock|India Equity|Focused Region|Technology|Financial|Health|Industrials|" +
        "Communications|Consumer Cyclical|Consumer Defensive|Utilities|Equity Energy|Energy Limited Partnership|" +
        "Equity Precious Metals|Natural Resources|Infrastructure|Miscellaneous Sector|Equity Digital Assets|Derivative Income|" +
        "Defined Outcome|Equity Hedged|Long-Short Equity|Equity Market Neutral").split('|'),
    "bonds" to (
        "Bank Loan|Convertibles|Corporate Bond|Emerging Markets Bond|Emerging-Markets Local-Currency Bond|Global Bond|" +
        "Global Bond-USD Hedged|Government Mortgage-Backed Bond|High Yield Bond|High Yield Muni|Inflation-Protected Bond|" +
        "Intermediate Core Bond|Intermediate Core-Plus Bond|Intermediate Government|Long Government|Long-Term Bond|" +
        "Miscellaneous Fixed Income|Money Market-Taxable|Multisector Bond|Muni California Intermediate|Muni California Long|" +
        "Muni Massachusetts|Muni Minnesota|Muni National Intermediate|Muni National Long|Muni National Short|Muni New Jersey|" +
        "Muni New York Intermediate|Muni New York Long|Muni Ohio|Muni Pennsylvania|Muni Single State Short|Muni Target Maturity|" +
        "Nontraditional Bond|Preferred Stock|Prime Money Market|Securitized Bond - Diversified|Securitized Bond - Focused|" +
        "Short Government|Short-Term Bond|Short-Term Inflation-Protected Bond|Target Maturity|Ultrashort Bond").split('|'),
    "commodities" to (
        "Commodities Broad Basket|Commodities Focused").split('|'),
    "property" to (
        "Real Estate|Global Real Estate").split('|'),
    "mixed" to (
        "Aggressive Allocation|Moderately Aggressive Allocation|Moderate Allocation|Moderately Conservative Allocation|" +
        "Conservative Allocation|Global Moderately Aggressive Allocation|Global Moderate Allocation|" +
        "Global Moderately Conservative Allocation|Global Conservative Allocation|Tactical Allocation|Target-Date 2030|" +
        "Target-Date 2035|Target-Date 2040|Target-Date 2045|Target-Date 2050|Target-Date 2055|Target-Date Retirement|Multistrategy|" +
        "Event Driven|Systematic Trend|Macro Trading|Relative Value Arbitrage").split('|'),
    "crypto" to (
        "Digital Assets").split('|'),
)

/** Daily bets with borrowed money or against a price: never shown. */
internal val ETF_BETS = listOf(
    "Trading--Leveraged Equity", "Trading--Inverse Equity", "Trading--Leveraged Commodities", "Trading--Inverse Commodities", "Trading--Leveraged Debt",
    "Trading--Inverse Debt", "Trading--Miscellaneous",
)

/** Known by another name than the exchange's, where the ticker is only a number. */
internal val LABELS = linkedMapOf(
    "2222.SR" to "Aramco", "2330.TW" to "TSMC", "005930.KS" to "Samsung", "000660.KS" to "SK hynix", "601398.SS" to "ICBC", "601939.SS" to "CCB",
    "0939.HK" to "CCB", "1398.HK" to "ICBC", "0700.HK" to "Tencent", "601857.SS" to "PetroChina", "600941.SS" to "China Mobile",
    "0941.HK" to "China Mobile", "601988.SS" to "Bank of China", "3988.HK" to "Bank of China", "601288.SS" to "AgBank", "1288.HK" to "AgBank",
    "7203.T" to "Toyota", "8306.T" to "MUFG", "9988.HK" to "Alibaba", "2454.TW" to "MediaTek", "2317.TW" to "Foxconn", "6758.T" to "Sony",
    "9984.T" to "SoftBank", "6501.T" to "Hitachi", "300750.SZ" to "CATL", "600519.SS" to "Moutai",
)

internal val ETF_EXCHANGES = listOf("PCX", "NMS", "NGM", "BTS", "NYQ")
internal val CURRENCY_OF = mapOf(
    "us" to "USD", "gb" to "GBP", "jp" to "JPY", "cn" to "CNY", "in" to "INR", "hk" to "HKD", "ca" to "CAD", "ch" to "CHF", "kr" to "KRW", "tw" to "TWD",
    "au" to "AUD", "br" to "BRL", "sa" to "SAR", "se" to "SEK", "dk" to "DKK", "sg" to "SGD", "no" to "NOK", "mx" to "MXN",
) // the others: euros
internal val CURRENCIES = (CURRENCY_OF.values + "EUR").distinct().sorted() - "USD"
internal val INDEX_COUNTRY = mapOf("sp500" to "us", "nasdaq100" to "us", "dow30" to "us", "dax40" to "de", "ftse100" to "gb")

/** The change that gets the full colour, in percent; a coin moves about twice as much. */
internal val FULL = mapOf("1d" to 3, "pre" to 3, "post" to 3, "gap" to 3, "1w" to 5, "1m" to 10, "3m" to 20, "6m" to 30, "ytd" to 50, "1y" to 50)
val PERIODS = listOf("1w", "1m", "3m", "6m", "ytd", "1y")
const val RATIO = "rvol" // a multiple of the usual, not a change
private const val HOME_SHARE = 0.05
private const val UNTRADED = 1e-6
private const val STOPPED = 10 * 86_400.0
internal const val WORTH_ASKING = 2e6
private val LEGAL = "the co company corp corporation inc ltd limited plc holding holdings group and kk co.,ltd (publ) s.a".split(" ").toSet()

enum class HeatKind(val label: String) { Stocks("Stocks"), Etfs("ETFs"), Coins("Coins") }

enum class HeatSize(val label: String) { Cap("Market value"), Volume("Volume, 1 day"), Money("Money traded, 1 day"), Same("All the same") }

/** What the colour can say, by the desktop's keys. */
val COLOURS = linkedMapOf(
    "1d" to "1 day", "1w" to "1 week", "1m" to "1 month", "3m" to "3 months", "6m" to "6 months", "ytd" to "This year", "1y" to "1 year",
    "pre" to "Before the open", "post" to "After the close", RATIO to "Volume against usual", "gap" to "Gap at the open",
)

/** Those with a source for [kind]. A coin's 3 and 6 months and year to date would take a request for every coin. */
fun colours(kind: HeatKind): Map<String, String> = if (kind == HeatKind.Coins) COLOURS.filterKeys { it in listOf("1d", "1w", "1m", "1y") } else COLOURS

/** What the tiles are grouped by; coins are not. */
fun groups(kind: HeatKind): Map<String, String> = when (kind) {
    HeatKind.Stocks -> SECTORS
    HeatKind.Etfs -> ETF_KINDS
    HeatKind.Coins -> emptyMap()
}

/** Key ("world", "index:sp500", "country:de") -> name. */
val INDICES: Map<String, String> = INDEX_COUNTRY.keys.associate { k -> "index:$k" to IndexUniverses.first { it.id == k }.title }
val SHOWS: Map<String, String> = mapOf("world" to "Whole world") + INDICES + COUNTRIES.entries.associate { (k, v) -> "country:$k" to v }

/** A company, ETF or coin. [cap], [money]: dollars; [figures]: key of [COLOURS] to a share (0.012 is +1.2%), for [RATIO] a multiple. */
data class HeatTile(
    val symbol: String, val name: String, val label: String, val group: String, val country: String,
    val cap: Double?, val volume: Double?, val money: Double?, val figures: Map<String, Double?>,
)

/** [tiles] largest first; [note]: what is missing or old; [caption]: which part of all there is this is. */
data class Heat(val tiles: List<HeatTile>, val stamp: Long, val note: String = "", val caption: String = "")

data class HeatSector(val key: String, val label: String, val cap: Double, val change: Double?)

// -- one listing ----------------------------------------------------------------------------------------------------
private fun JsonObject.number(key: String): Double? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.toDoubleOrNull()?.takeIf { it.isFinite() }
private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()
private fun JsonObject.share(key: String): Double? = number(key)?.div(100)
internal fun over(a: Double?, b: Double?): Double? = if (a != null && b != null && b != 0.0) a / b else null
private fun JsonObject.symbol() = text("symbol")

/** The ticker, or a short name where the ticker says nothing: `6857.T` -> `Advantest`. */
internal fun label(symbol: String, name: String, country: String): String {
    LABELS[symbol]?.let { return it }
    val ticker = if (country == "us") symbol else symbol.substringBeforeLast('.')
    if (ticker.firstOrNull()?.isDigit() != true) return ticker
    val words = name.split(Regex("\\s+")).map { it.trim(',', '.', '(', ')') }.filter { it.isNotEmpty() && it.lowercase() !in LEGAL }
    return words.take(if (words.getOrNull(1) in listOf("of", "&")) 3 else 2).joinToString(" ").removeSuffix(" &").ifEmpty { ticker }
}

/** A row of the screener in dollars; null without a value or a known currency. Values are in the currency itself where prices are in its hundredth. */
internal fun tile(row: JsonObject, group: String, country: String, rates: Map<String, Double>, etf: Boolean = false): HeatTile? {
    val (currency, divisor) = unitOf(row.text("currency"))
    val rate = rates[currency] ?: return null
    val cap = row.number(if (etf) "netAssets" else "marketCap")?.takeIf { it > 0 } ?: return null
    val symbol = row.symbol().ifEmpty { return null }
    val price = row.number("regularMarketPrice")
    val volume = row.number("regularMarketVolume")?.takeIf { it != 0.0 } // 0: not told
    val opened = over(row.number("regularMarketOpen"), row.number("regularMarketPreviousClose"))?.takeIf { it != 0.0 }
    val name = listOf("displayName", "longName", "shortName", "symbol").map { row.text(it) }.first { it.isNotEmpty() }.trim().replace(Regex("\\s+"), " ")
    return HeatTile(
        symbol, name, label(symbol, name, country), group, country, cap * rate, volume, if (price != null && volume != null) price / divisor * rate * volume else null,
        mapOf("1d" to row.share("regularMarketChangePercent"), "pre" to row.share("preMarketChangePercent"), "post" to row.share("postMarketChangePercent"),
            RATIO to over(volume, row.number("averageDailyVolume3Month")), "gap" to opened?.minus(1)),
    )
}

// -- companies ------------------------------------------------------------------------------------------------------
/** [company]: the same for every listing of a company; [board]: Yahoo's id of it; [trading]: dollars on a usual day. */
internal class Listing(val tile: HeatTile, val company: String, val board: String, val trading: Double)

private fun usual(row: JsonObject, rates: Map<String, Double>): Double {
    val (currency, divisor) = unitOf(row.text("currency"))
    val volume = row.number("averageDailyVolume3Month")?.takeIf { it != 0.0 } ?: row.number("regularMarketVolume") ?: 0.0
    return volume * (row.number("regularMarketPrice") ?: 0.0) / divisor * (rates[currency] ?: 0.0)
}

private val FOREIGN_LINE = Regex("""0\w{3}\.L""")
private val RECEIPT = Regex("""\b[A-Z]?DRS?\b""")

/** Those whose market value is missing and worth working out from the number of shares, which [known] doesn't have. */
internal fun withoutValue(found: Map<Pair<String, String>, List<JsonObject>>, rates: Map<String, Double>, known: Set<String>): List<String> =
    found.filterKeys { it.first != "us" }.values.flatten().filter {
        (it.number("marketCap") ?: 0.0) == 0.0 && it.text("longName").isNotEmpty() && !FOREIGN_LINE.matches(it.symbol()) && it.symbol() !in known &&
            !RECEIPT.containsMatchIn(it.text("shortName")) && usual(it, rates) >= WORTH_ASKING
    }.map { it.symbol() }.distinct()

/** The rows of every (country, sector) without foreign lines and shares that are no longer traded. */
internal fun listings(found: Map<Pair<String, String>, List<JsonObject>>, rates: Map<String, Double>, shares: Map<String, Double?>): List<Listing> {
    val newest = found.values.maxOfOrNull { rows -> rows.maxOfOrNull { it.number("regularMarketTime") ?: 0.0 } ?: 0.0 } ?: 0.0
    val byBoard = HashMap<String, String>()
    val byName = HashMap<String, String>()
    return found.entries.sortedWith(compareBy({ it.key.first }, { it.key.second })).flatMap { (key, rows) ->
        rows.mapNotNull { row ->
            if (FOREIGN_LINE.matches(row.symbol()) || (row.number("regularMarketTime") ?: 0.0) < newest - STOPPED) return@mapNotNull null
            val number = shares[row.symbol()]
            val valued = if ((row.number("marketCap") ?: 0.0) == 0.0 && number != null) {
                JsonObject(row + ("marketCap" to JsonPrimitive(number * (row.number("regularMarketPrice") ?: 0.0) / unitOf(row.text("currency")).second)))
            } else row
            val t = tile(valued, key.second, key.first, rates) ?: return@mapNotNull null
            val name = row.text("longName").ifEmpty { t.name }.lowercase()
            val board = row.text("messageBoardId").ifEmpty { name }
            val company = byBoard[board] ?: byName[name] ?: board
            Listing(t, byBoard.getOrPut(board) { byName.getOrPut(name) { company } }, board, usual(row, rates))
        }
    }
}

/**
 * Each company once, with the share class that is traded most, and where those listed in several countries are at home:
 * as in [homes], else outside the US when at least a twentieth of the busiest listing's trading happens there, else where
 * it is traded most.
 */
internal fun oneEach(listings: List<Listing>, homes: Map<String, String>): Pair<List<HeatTile>, Map<String, String>> {
    val found = HashMap<String, String>()
    val tiles = listings.groupBy { it.company }.values.mapNotNull { each ->
        val its = each.sortedByDescending { it.trading }
        var best: Listing? = its.first()
        val home = its.firstNotNullOfOrNull { homes[it.board] }
        if (home != null) {
            best = its.firstOrNull { it.tile.country == home }
        } else {
            its.firstOrNull { it.tile.country != "us" }?.let { if (it.trading >= HOME_SHARE * its.first().trading) best = it }
            if (its.distinctBy { it.tile.country }.size > 1) its.forEach { found[it.board] = best!!.tile.country }
        }
        best?.takeIf { it.trading >= UNTRADED * it.tile.cap!! }?.tile
    }
    return tiles.sortedByDescending { it.cap } to found
}

/** [HOMES] by Yahoo's id. */
internal val KNOWN_HOMES: Map<String, String> by lazy { HOMES.flatMap { (country, ids) -> ids.split(' ').map { "finmb_$it" to country } }.toMap() }

// -- changes over a week and longer ---------------------------------------------------------------------------------
private fun monthsBefore(day: Day, months: Int): Day {
    val at = day.year * 12 + day.month - 1 - months
    val year = at.floorDiv(12)
    val month = at.mod(12) + 1
    val last = (if (month == 12) Day(year + 1, 1, 1) else Day(year, month + 1, 1)).plusDays(-1)
    return Day(year, month, minOf(day.day, last.day))
}

/**
 * The change to [price] since the last close on or before the day a week, a month, ... ago. [closes] are oldest first;
 * [before] is the close just before the first of them. Null where the history doesn't go back that far.
 */
internal fun periodChanges(closes: List<Pair<Day, Double>>, price: Double?, before: Double? = null): Map<String, Double?> {
    if (closes.isEmpty() || price == null || price == 0.0) return PERIODS.associateWith { null }
    val day = closes.last().first
    val since = mapOf("1w" to day.plusDays(-7), "1m" to monthsBefore(day, 1), "3m" to monthsBefore(day, 3), "6m" to monthsBefore(day, 6),
        "ytd" to Day(day.year - 1, 12, 31), "1y" to monthsBefore(day, 12))
    return PERIODS.associateWith { p ->
        val from = since.getValue(p)
        val base = closes.lastOrNull { it.first <= from }?.second ?: before?.takeIf { closes.first().first <= from.plusDays(7) } // that day had no trading
        base?.takeIf { it != 0.0 }?.let { price / it - 1 }
    }
}

// -- reading a map --------------------------------------------------------------------------------------------------
/** The average of [tiles]' [figure], each counted by its market value. */
internal fun mean(tiles: List<HeatTile>, figure: (HeatTile) -> Double?): Double? {
    val known = tiles.mapNotNull { t -> figure(t)?.let { v -> t.cap?.takeIf { it > 0 }?.let { v to it } } }
    return if (known.isEmpty()) null else known.sumOf { it.first * it.second } / known.sumOf { it.second }
}

/** The world's sectors by market value, with their change on the day (desktop `_sectors`). */
fun sectorsOf(heat: Heat?): List<HeatSector> = SECTORS.mapNotNull { (key, label) ->
    val its = heat?.tiles.orEmpty().filter { it.group == key }
    if (its.isEmpty()) null else HeatSector(key, label, its.sumOf { it.cap ?: 0.0 }, mean(its) { it.figures["1d"] })
}.sortedByDescending { it.cap }

private fun rounded(value: Double) = formatFixed(abs(value) * 100, 1)

/** 1 up, -1 down, 0 neither: what the triangle says. */
fun direction(value: Double?, colour: String): Int = when {
    value == null || colour == RATIO || rounded(value).none { it in '1'..'9' } -> 0
    value > 0 -> 1
    else -> -1
}

fun figureText(value: Double?, colour: String): String = when {
    value == null -> "no figure"
    colour == RATIO -> formatFixed(value, 1) + "×"
    else -> when (direction(value, colour)) { 1 -> "+"; -1 -> "−"; else -> "" } + rounded(value) + "%"
}

fun moneyText(dollars: Double?): String {
    if (dollars == null) return "–"
    for ((size, unit) in listOf(1e12 to "tn", 1e9 to "bn", 1e6 to "m")) if (dollars >= size) return formatFixed(dollars / size, if (dollars / size < 10) 1 else 0) + " " + unit
    return formatFixed(dollars, 0)
}

internal fun listed(names: List<String>, most: Int = 4): String = when {
    names.size > most -> "${names.take(most).joinToString()} and ${names.size - most} more"
    names.size > 1 -> names.dropLast(1).joinToString() + " and " + names.last()
    else -> names.firstOrNull().orEmpty()
}
