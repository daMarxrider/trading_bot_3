// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.SymbolInfo
import kotlin.math.abs

/*
 * CSV files shared to the app or picked in Portfolio (#269): which kind a file is, and Scalable Capital's transaction
 * export turned into holdings and journal fills.
 *
 * Scalable's export (web broker, Transactions, Export CSV) is semicolon-separated with the header
 * date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;currency, ISO dates,
 * comma decimals with dot thousands ("-5.743,51"), only "Executed" rows booked; `shares` is positive and the `type`
 * (Buy, Savings plan, Sell, Distribution, Deposit, Withdrawal, Taxes, ...) says the direction; `amount` is signed and
 * gross (fee and tax in their own columns).
 */

enum class CsvKind(val label: String) {
    ScalableTransactions("Scalable Capital transactions"),
    Holdings("Holdings file"),
    JournalTrades("tradebot journal export"),
    Unknown("Unknown CSV"),
}

private fun delimiterOf(text: String): Char {
    val header = text.removePrefix("﻿").lineSequence().firstOrNull().orEmpty()
    return if (header.count { it == ';' } > header.count { it == ',' }) ';' else ','
}

/** The kind of a CSV by its header, and the header's column names (lower case, trimmed). */
fun detectCsv(text: String): Pair<CsvKind, List<String>> {
    val rows = parseCsv(text.removePrefix("﻿"), delimiterOf(text))
    val cols = rows.firstOrNull().orEmpty().map { it.trim().lowercase() }
    val kind = when {
        listOf("isin", "shares", "type", "status", "amount").all { it in cols } -> CsvKind.ScalableTransactions
        listOf("time", "symbol", "side", "amount", "price").all { it in cols } -> CsvKind.JournalTrades
        "symbol" in cols && "quantity" in cols -> CsvKind.Holdings
        else -> CsvKind.Unknown
    }
    return kind to cols
}

/** "5.743,51" and "-74,989475" (comma decimals, dot thousands) or "74.98" (dot decimals); null when empty. */
fun europeanNumber(text: String): Double? {
    val t = text.trim().replace(" ", "").replace(" ", "")
    if (t.isEmpty()) return null
    val normal = if (',' in t) t.replace(".", "").replace(',', '.') else t
    return normal.toDoubleOrNull()
}

data class ScalableRow(
    val line: Int,
    /** Epoch milliseconds (the export's local date and time, read as UTC). */
    val time: Long,
    val status: String,
    val reference: String,
    val description: String,
    val assetType: String,
    val type: String,
    val isin: String,
    val shares: Double?,
    val price: Double?,
    val amount: Double?,
    val fee: Double?,
    val tax: Double?,
    val currency: String,
)

/** What a row does to a position. */
enum class Effect { Buy, Sell, TransferIn, TransferOut, None, Unknown }

fun effectOf(r: ScalableRow): Effect {
    val t = r.type.trim().lowercase()
    return when {
        r.isin.isEmpty() -> Effect.None // cash: deposits, withdrawals, interest
        t in setOf("distribution", "taxes", "tax", "fee", "fees", "interest", "dividend", "deposit", "withdrawal") -> Effect.None
        "sell" in t || "verkauf" in t -> Effect.Sell
        "buy" in t || "savings plan" in t || "sparplan" in t || "kauf" in t || "staking" in t -> Effect.Buy
        "transfer" in t || "übertrag" in t -> if ((r.shares ?: 0.0) < 0 || (r.amount ?: 0.0) > 0) Effect.TransferOut else Effect.TransferIn
        else -> Effect.Unknown // corporate actions and anything new: listed for the user, not guessed
    }
}

/** Reads Scalable's export; a row that can't be read throws naming its line. */
fun parseScalable(text: String): List<ScalableRow> {
    val rows = parseCsv(text.removePrefix("﻿"), delimiterOf(text))
    require(rows.isNotEmpty()) { "The file is empty." }
    val head = rows[0].map { it.trim().lowercase() }
    fun col(r: List<String>, name: String) = head.indexOf(name).let { if (it < 0 || it >= r.size) "" else r[it].trim() }
    return rows.drop(1).mapIndexed { i, r ->
        val line = i + 2
        val date = col(r, "date")
        val clock = col(r, "time").ifEmpty { "00:00:00" }
        val time = runCatching { parseIsoTime("${date}T$clock") }.getOrElse {
            runCatching { // 31.01.2024 as a fallback
                val (d, m, y) = date.split('.')
                parseIsoTime("$y-${m.padStart(2, '0')}-${d.padStart(2, '0')}T$clock")
            }.getOrElse { throw IllegalArgumentException("Line $line: '$date $clock' is not a date.") }
        }
        fun num(name: String): Double? = col(r, name).let { s ->
            if (s.isEmpty()) null else europeanNumber(s) ?: throw IllegalArgumentException("Line $line: $name '$s' is not a number.")
        }
        ScalableRow(
            line, time, col(r, "status"), col(r, "reference"), col(r, "description"), col(r, "assettype"), col(r, "type"),
            col(r, "isin").uppercase(), num("shares")?.let { abs(it) }, num("price"), num("amount"), num("fee"), num("tax"), col(r, "currency"),
        )
    }
}

/** One position rebuilt from the trades: quantity and average cost per share (fees included), by moving average. */
data class RebuiltHolding(val isin: String, val name: String, val assetType: String, val quantity: Double, val avgCost: Double?, val currency: String)

class ScalableImport(val rows: List<ScalableRow>) {
    val executed: List<ScalableRow> = rows.filter { it.status.equals("Executed", ignoreCase = true) }
    /** Rows not executed (pending, cancelled, expired, rejected): they change nothing. */
    val notExecuted: Int = rows.size - executed.size
    /** Executed rows with a security whose effect isn't known (corporate actions and new types): listed, not guessed. */
    val unknown: List<ScalableRow> = executed.filter { effectOf(it) == Effect.Unknown }
    /** The executed buys and sells, oldest first: the journal's fills. */
    val trades: List<ScalableRow> = executed.filter { effectOf(it) == Effect.Buy || effectOf(it) == Effect.Sell }.sortedWith(compareBy({ it.time }, { -it.line }))
    val firstTime: Long? = executed.minOfOrNull { it.time }
    val lastTime: Long? = executed.maxOfOrNull { it.time }

    val holdings: List<RebuiltHolding> by lazy {
        class Acc(val name: String, val assetType: String, val currency: String) {
            var qty = 0.0
            var cost = 0.0
            var costKnown = true
        }
        val acc = LinkedHashMap<String, Acc>()
        // the export lists the newest first; within one timestamp the file's later line is the earlier booking
        for (r in executed.sortedWith(compareBy({ it.time }, { -it.line }))) {
            val e = effectOf(r)
            if (e == Effect.None || e == Effect.Unknown) continue
            val shares = r.shares ?: continue
            val a = acc.getOrPut(r.isin) { Acc(r.description, r.assetType, r.currency) }
            when (e) {
                Effect.Buy, Effect.TransferIn -> {
                    val paid = r.amount?.let { abs(it) } ?: r.price?.let { it * shares }
                    if (paid == null) a.costKnown = false else a.cost += paid + (r.fee?.let { abs(it) } ?: 0.0)
                    a.qty += shares
                }
                Effect.Sell, Effect.TransferOut -> {
                    val avg = if (a.qty > 0) a.cost / a.qty else 0.0
                    val q = minOf(shares, a.qty)
                    a.cost -= avg * q
                    a.qty -= q
                }
                else -> Unit
            }
            if (a.qty <= 1e-9) { a.qty = 0.0; a.cost = 0.0; a.costKnown = true }
        }
        acc.filterValues { it.qty > 1e-9 }.map { (isin, a) ->
            RebuiltHolding(isin, a.name, a.assetType, a.qty, if (a.costKnown && a.qty > 0) a.cost / a.qty else null, a.currency)
        }.sortedBy { it.name.lowercase() }
    }
}

/** Yahoo suffixes of exchanges that quote in euros, best first (Xetra, then the other EU venues). */
private val EUR_SUFFIXES = listOf(".DE", ".F", ".SG", ".MU", ".DU", ".BE", ".HM", ".HA", ".MI", ".AS", ".PA", ".BR", ".MC", ".LS", ".VI", ".HE", ".IR")

/** The listing to price an ISIN with: a euro listing (Xetra first) if Yahoo has one, else its first result. */
fun pickListing(results: List<SymbolInfo>): String? {
    if (results.isEmpty()) return null
    for (suffix in EUR_SUFFIXES) results.firstOrNull { it.symbol.uppercase().endsWith(suffix) }?.let { return it.symbol }
    return results.first().symbol
}

/** Scalable's crypto pseudo-ISINs (XF000BTC0017) name the coin; priced against the euro. */
fun cryptoTicker(isin: String): String? =
    if (isin.length == 12 && isin.startsWith("XF000")) isin.substring(5, 8).trimEnd('0') + "/EUR" else null

/** Plain decimals for a holdings file (no exponent): 3.505, 0.127, 12. */
fun plainNumber(v: Double): String {
    val s = pyFloat(v)
    return if ('e' in s) io.github.damarxrider.tradebot.ui.formatFixed(v, 10).replace(",", "").trimEnd('0').trimEnd('.') else s.removeSuffix(".0")
}

/** The rebuilt positions as a holdings file (symbol;quantity;avg_cost), with [tickers] by ISIN; unmapped ones left out. */
fun holdingsFile(holdings: List<RebuiltHolding>, tickers: Map<String, String>): String =
    (listOf("symbol;quantity;avg_cost") + holdings.mapNotNull { h ->
        val t = tickers[h.isin]?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        "$t;${plainNumber(h.quantity)};${h.avgCost?.let { plainNumber(kotlin.math.round(it * 1e6) / 1e6) }.orEmpty()}"
    }).joinToString("\n", postfix = "\n")
