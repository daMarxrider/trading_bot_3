// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import kotlin.math.abs

/*
 * Portfolio valuation, allocation and dividend metrics (desktop src/tradebot/portfolio.py), and the holdings files of
 * the brokers without a trading API (desktop brokers/stocks.py: Scalable Capital, Trade Republic).
 * Current dividend yield = forward annual dividend / price; annual (trailing) yield = paid in the last 12 months /
 * price; yield on cost = forward annual dividend / average purchase price.
 */

val STABLECOINS = setOf("USDT", "USDC", "BUSD", "TUSD", "FDUSD", "DAI", "USD")

enum class AssetClass(val key: String, val label: String) { Crypto("crypto", "Crypto"), Stock("stock", "Stocks") }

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
) {
    val value: Double get() = quantity * price
    val cost: Double? get() = avgCost?.takeIf { it != 0.0 }?.let { quantity * it }
    val currentYield: Double get() = if (price != 0.0) dividends.forwardAnnual / price else 0.0
    val annualYield: Double get() = if (price != 0.0) dividends.trailingAnnual / price else 0.0
    val yieldOnCost: Double? get() = avgCost?.takeIf { it != 0.0 }?.let { dividends.forwardAnnual / it }
    val annualIncome: Double get() = quantity * dividends.forwardAnnual
}

class PortfolioSummary(val holdings: List<Holding>) {
    val totalValue: Double get() = holdings.sumOf { it.value }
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
        val groups = if (byClass) holdings.groupBy { it.assetClass.key }.mapValues { (_, hs) -> hs.sumOf { it.value } }
        else LinkedHashMap<String, Double>().also { m -> holdings.forEach { m[it.symbol] = (m[it.symbol] ?: 0.0) + it.value } }
        val total = groups.values.sum()
        return if (total != 0.0) groups.map { it.key to it.value / total }.sortedByDescending { it.second } else groups.toList()
    }
}

/** Exchange balances report bare assets (`BTC`); price them against USDT (desktop `price_symbol`). */
fun priceSymbol(p: Position): String = if (p.assetClass == AssetClass.Crypto && '/' !in p.symbol) "${p.symbol}/USDT" else p.symbol

/**
 * Holdings with their prices and dividends (desktop `build_portfolio`): stablecoins count 1.0; a position whose price
 * can't be had is left out and named in the second value; dividends only for stocks, zeros when unknown.
 */
suspend fun buildPortfolio(
    positions: List<Position>,
    price: suspend (String) -> Pair<Double, Double?>,
    dividends: suspend (String) -> DividendInfo = { DividendInfo() },
): Pair<PortfolioSummary, Map<String, String>> {
    val holdings = mutableListOf<Holding>()
    val missing = LinkedHashMap<String, String>()
    for (pos in positions) {
        val sym = priceSymbol(pos)
        val (px, change) = if (pos.symbol in STABLECOINS) 1.0 to null else try {
            price(sym)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            missing[sym] = e.message ?: "no price"
            continue
        }
        val div = if (pos.assetClass == AssetClass.Stock) runCatching { dividends(pos.symbol) }.getOrDefault(DividendInfo()) else DividendInfo()
        holdings += Holding(pos.symbol, pos.quantity, px, pos.avgCost, div, pos.assetClass, pos.broker, change, pos.isin)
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
