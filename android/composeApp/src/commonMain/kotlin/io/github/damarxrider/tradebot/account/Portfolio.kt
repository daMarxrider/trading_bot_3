// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.Quote
import kotlin.math.abs
import kotlin.math.roundToLong

/*
 * Portfolio valuation, allocation and dividend metrics (desktop src/tradebot/portfolio.py), and the holdings files of
 * the brokers without a trading API (desktop brokers/stocks.py: Scalable Capital, Trade Republic).
 * Current dividend yield = forward annual dividend / price; annual (trailing) yield = paid in the last 12 months /
 * price; yield on cost = forward annual dividend / average purchase price.
 */

/** Assets worth one US dollar each (no euro stablecoin among them: those are priced as coins). */
val STABLECOINS = setOf("USDT", "USDC", "BUSD", "TUSD", "FDUSD", "DAI", "USD")

enum class AssetClass(val key: String, val label: String) { Crypto("crypto", "Crypto"), Stock("stock", "Stocks") }

/** What a holding is, for the allocation and the lists (#285, desktop `portfolio.KINDS`): key -> label. */
val KINDS = linkedMapOf("stock" to "Stocks", "etf" to "ETFs and funds", "crypto" to "Crypto")

/** The name of the cash line in the holdings and the allocation (#309). */
const val CASH = "Cash"

// fund-only issuers; Amundi, Invesco, WisdomTree, Franklin are listed companies too (their funds say ETF or UCITS)
private val FUND_WORDS = Regex(
    """\b(ETF|ETC|ETN|ETP|UCITS)\b|\((Acc|Dist)\)|\b(iShares|Vanguard|Xtrackers|SPDR|Lyxor|CoinShares|HANetf|Scalable MSCI)\b""",
    RegexOption.IGNORE_CASE,
)

/**
 * `stock`, `etf` (ETFs, ETCs and funds) or `crypto` (desktop `security_kind`): Yahoo's quote type when there is one,
 * else the name (Acc/Dist, UCITS, ETF/ETC/ETN, a fund issuer).
 */
fun securityKind(assetClass: AssetClass, quoteType: String = "", name: String = ""): String {
    val q = quoteType.uppercase()
    return when {
        assetClass == AssetClass.Crypto || q == "CRYPTOCURRENCY" -> "crypto"
        q == "ETF" || q == "MUTUALFUND" -> "etf"
        q == "EQUITY" -> "stock"
        FUND_WORDS.containsMatchIn(name) -> "etf"
        else -> "stock"
    }
}

/** `BTC/USDT`-style pairs are crypto, everything else a stock or ETF ticker (desktop `guess_asset_class`). */
fun guessAssetClass(symbol: String): AssetClass = if ('/' in symbol) AssetClass.Crypto else AssetClass.Stock

data class Position(val symbol: String, val quantity: Double, val avgCost: Double?, val assetClass: AssetClass, val broker: String = "", val isin: String = "")

data class DividendInfo(val forwardAnnual: Double = 0.0, val trailingAnnual: Double = 0.0)

data class Holding(
    val symbol: String,
    val quantity: Double,
    val price: Double,
    val avgCost: Double?,
    val dividends: DividendInfo,
    val assetClass: AssetClass,
    val broker: String = "",
    /** The day's change in percent, when the quote has one. */
    val changePercent: Double? = null,
    val isin: String = "",
    /** [KINDS]: stock, etf or crypto. */
    val kind: String = if (assetClass == AssetClass.Crypto) "crypto" else "stock",
    /** Where [price] came from ("Tradegate", "Yahoo"), "" when unknown (#273). */
    val source: String = "",
    /** Set when a second source's price differs by more than [DISAGREE]: what each said. */
    val disagree: String? = null,
) {
    val value: Double get() = quantity * price
    val cost: Double? get() = avgCost?.takeIf { it != 0.0 }?.let { quantity * it }
    val currentYield: Double get() = if (price != 0.0) dividends.forwardAnnual / price else 0.0
    val annualYield: Double get() = if (price != 0.0) dividends.trailingAnnual / price else 0.0
    val yieldOnCost: Double? get() = avgCost?.takeIf { it != 0.0 }?.let { dividends.forwardAnnual / it }
    val annualIncome: Double get() = quantity * dividends.forwardAnnual
}

class PortfolioSummary(val holdings: List<Holding>, val cash: Double = 0.0) {
    /** The holdings and the [cash] on the account: money from sold securities and deposits, from the transaction export (#309). */
    val totalValue: Double get() = holdings.sumOf { it.value } + cash
    val annualIncome: Double get() = holdings.sumOf { it.annualIncome }
    val currentYield: Double get() = if (totalValue != 0.0) annualIncome / totalValue else 0.0
    val annualYield: Double get() = if (totalValue != 0.0) holdings.sumOf { it.quantity * it.dividends.trailingAnnual } / totalValue else 0.0
    val yieldOnCost: Double?
        get() {
            val withCost = holdings.filter { it.cost != null }
            val cost = withCost.sumOf { it.cost!! }
            return if (cost != 0.0) withCost.sumOf { it.annualIncome } / cost else null
        }

    /** The day's change in money of the holdings that have one. */
    val dayChange: Double get() = holdings.sumOf { h -> h.changePercent?.let { c -> h.value - h.value / (1 + c / 100) } ?: 0.0 }

    /** Weights by holding or by asset class, largest first (desktop `allocation`). */
    fun allocation(byClass: Boolean = false): List<Pair<String, Double>> {
        val groups = if (byClass) holdings.groupBy { it.kind }.mapValues { (_, hs) -> hs.sumOf { it.value } }.toMutableMap() // #285
        else LinkedHashMap<String, Double>().also { m -> holdings.forEach { m[it.symbol] = (m[it.symbol] ?: 0.0) + it.value } }
        if (cash > 0) groups[if (byClass) "cash" else CASH] = cash
        val total = groups.values.sum()
        return if (total != 0.0) groups.map { it.key to it.value / total }.sortedByDescending { it.second } else groups.toList()
    }
}

/** Relative difference of two sources' prices for one security above which the portfolio says so (desktop `DISAGREE`). */
const val DISAGREE = 0.02

/** The price a holding takes when [byIsin] and [byTicker] may both quote it, and whether they disagree. */
class PriceChoice(val quote: Quote, val disagree: String?)

/**
 * Of two quotes for one security (#273), the one in [currency] (the position's: euros where the broker books by ISIN),
 * [byIsin] first on a tie; flagged when both are in that currency and differ by more than [DISAGREE]. A quote of
 * unknown currency is never compared: a gap could be an exchange rate. Nor is an old quote (#413): it only counts when
 * there is no other.
 */
fun choosePrice(byIsin: Quote?, byTicker: Quote?, currency: String = BASE_CURRENCY): PriceChoice? {
    val quotes = listOfNotNull(byIsin, byTicker).let { all -> all.filterNot { it.old }.ifEmpty { all } }
    val chosen = quotes.firstOrNull { it.currency.equals(currency, ignoreCase = true) } ?: quotes.firstOrNull() ?: return null
    val other = quotes.firstOrNull { it !== chosen }
    val comparable = other != null && quotes.all { it.currency.equals(currency, ignoreCase = true) } && chosen.price > 0 && other.price > 0
    val gap = if (comparable) abs(other!!.price / chosen.price - 1) else 0.0
    val note = if (gap > DISAGREE) "${chosen.source} ${formatPrice(chosen.price)} vs ${other!!.source} ${formatPrice(other.price)}, ${formatPercent(gap)} apart" else null
    return PriceChoice(chosen, note)
}

private fun formatPrice(p: Double): String = ((p * 100).roundToLong() / 100.0).toString().let { if ('.' in it && it.substringAfter('.').length == 1) it + "0" else it }

private fun formatPercent(f: Double): String = "${(f * 1000).roundToLong() / 10.0}%"

/** Exchange balances report bare assets (`BTC`); price them against USDT (desktop `price_symbol`). */
fun priceSymbol(p: Position): String = if (p.assetClass == AssetClass.Crypto && '/' !in p.symbol) "${p.symbol}/USDT" else p.symbol

/**
 * Holdings with their prices and dividends (desktop `build_portfolio`): a stablecoin is worth [dollar]; a position whose price
 * can't be had is left out and named in the second value; dividends only for stocks, zeros when unknown.
 */
suspend fun buildPortfolio(
    positions: List<Position>,
    price: suspend (String) -> Pair<Double, Double?>,
    dividends: suspend (String) -> DividendInfo = { DividendInfo() },
    describe: (suspend (String) -> Pair<String, String>)? = null,
    /** A price symbol's source and, if sources disagree, what each said (#273). */
    origin: (String) -> Pair<String, String?> = { "" to null },
    /** One US dollar in the currency of the prices (#418); throws without a rate. */
    dollar: suspend () -> Double = { 1.0 },
): Pair<PortfolioSummary, Map<String, String>> {
    val holdings = mutableListOf<Holding>()
    val missing = LinkedHashMap<String, String>()
    for (pos in positions) {
        val sym = priceSymbol(pos)
        val stable = pos.symbol in STABLECOINS
        val (px, change) = try {
            if (stable) dollar() to null else price(sym)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            missing[if (stable) pos.symbol else sym] = e.message ?: "no price"
            continue
        }
        val div = if (pos.assetClass == AssetClass.Stock) runCatching { dividends(pos.symbol) }.getOrDefault(DividendInfo()) else DividendInfo()
        // (quote type, name) tells ETFs from stocks (#285); without it a stock holding counts as a stock
        val (quoteType, name) = if (describe != null && pos.assetClass == AssetClass.Stock) runCatching { describe(pos.symbol) }.getOrDefault("" to "") else "" to ""
        val (source, disagree) = if (stable) "" to null else origin(sym)
        holdings += Holding(pos.symbol, pos.quantity, px, pos.avgCost, div, pos.assetClass, pos.broker, change, pos.isin, securityKind(pos.assetClass, quoteType, name), source, disagree)
    }
    return PortfolioSummary(holdings) to missing
}

/**
 * A holdings file (desktop `HoldingsFileBroker.get_positions`): `symbol,quantity[,avg_cost]` in any case, comma or
 * semicolon separated, UTF-8 with or without a BOM; rows without a symbol or quantity are skipped; a file without
 * those columns or with a value that isn't a number throws, naming the line.
 */
fun parseHoldings(text: String, broker: String = ""): List<Position> {
    val body = text.removePrefix("﻿")
    val header = body.lineSequence().firstOrNull().orEmpty()
    val delimiter = if (header.count { it == ';' } > header.count { it == ',' }) ';' else ','
    val rows = parseCsv(body, delimiter)
    if (rows.isEmpty()) return emptyList()
    val columns = rows[0].map { it.trim().lowercase() }
    if (!(columns.contains("symbol") && columns.contains("quantity"))) {
        throw IllegalArgumentException(
            "Needs the columns symbol and quantity (optional avg_cost); found ${columns.filter { it.isNotEmpty() }.sorted().joinToString().ifEmpty { "none" }}",
        )
    }
    fun number(text: String, column: String, line: Int): Double =
        text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw IllegalArgumentException("Line $line: $column '$text' is not a number (use a dot as the decimal point)")
    return rows.drop(1).mapIndexedNotNull { i, r ->
        val row = columns.zip(r.map { it.trim() } + List(maxOf(0, columns.size - r.size)) { "" }).toMap()
        val symbol = row["symbol"].orEmpty()
        val qty = row["quantity"].orEmpty()
        if (symbol.isEmpty() || qty.isEmpty()) return@mapIndexedNotNull null
        val cost = row["avg_cost"].orEmpty()
        Position(symbol, number(qty, "quantity", i + 2), if (cost.isNotEmpty()) number(cost, "avg_cost", i + 2) else null, guessAssetClass(symbol), broker, row["isin"].orEmpty().uppercase())
    }
}

/** A holding's weight drift, kept for the UI: true when [a] and [b] differ by more than [eps]. */
internal fun differs(a: Double, b: Double, eps: Double = 1e-12) = abs(a - b) > eps
