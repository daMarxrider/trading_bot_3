// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.Day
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
    Trades("Trades file"),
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
        listOf("date", "symbol", "quantity").all { it in cols } -> CsvKind.Trades
        "symbol" in cols && "quantity" in cols -> CsvKind.Holdings
        else -> CsvKind.Unknown
    }
    return kind to cols
}

/**
 * A trades file (desktop `read_trades`, #277): date,symbol,quantity with an ISO date (2024-01-10) and the quantity
 * negative for a sale, as share changes keyed by the symbol (its own ticker), oldest first. Other columns (a price, a
 * note) are ignored and rows without a date, symbol or quantity skipped; a bad date or number throws
 * IllegalArgumentException naming the line.
 */
fun parseTrades(text: String): List<ShareChange> {
    val rows = parseCsv(text.removePrefix("\uFEFF"), delimiterOf(text))
    val head = rows.firstOrNull().orEmpty().map { it.trim().lowercase() }
    val (iDate, iSymbol, iQty) = listOf("date", "symbol", "quantity").map { head.indexOf(it) }
    require(iDate >= 0 && iSymbol >= 0 && iQty >= 0) { "A trades file needs the columns date, symbol and quantity." }
    return rows.drop(1).mapIndexedNotNull { i, r ->
        val cell = { at: Int -> r.getOrNull(at)?.trim().orEmpty() }
        val (date, symbol, qty) = Triple(cell(iDate), cell(iSymbol), cell(iQty))
        if (date.isEmpty() || symbol.isEmpty() || qty.isEmpty()) return@mapIndexedNotNull null
        val day = Day.parse(date)?.takeIf { date.length == 10 }
            ?: throw IllegalArgumentException("Line ${i + 2}: the date '$date' isn't a date like 2024-01-10.")
        val shares = qty.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: throw IllegalArgumentException("Line ${i + 2}: the quantity '$qty' isn't a number (use a dot as the decimal point).")
        ShareChange(day, symbol, symbol, shares)
    }.sortedBy { it.day }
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
        // reinvested distributions buy (often fractional) shares like a buy
        "buy" in t || "savings plan" in t || "sparplan" in t || "kauf" in t || "staking" in t || "reinvest" in t -> Effect.Buy
        // transfers (a custody move: all out, all back in) and corporate actions (conversions, exchanges, spin-offs)
        // carry the sign in `shares`: negative goes out, positive comes in
        "transfer" in t || "übertrag" in t || "corporate" in t || "kapitalmaßnahme" in t ->
            if ((r.shares ?: 0.0) < 0) Effect.TransferOut else Effect.TransferIn
        else -> Effect.Unknown // anything new: listed for the user, not guessed
    }
}

/** "3.150" (German thousands, no decimals) and "-1,54321" when [german], else dot decimals. */
fun scalableNumber(text: String, german: Boolean): Double? {
    val t = text.trim().replace("\u00A0", "").replace(" ", "")
    if (t.isEmpty()) return null
    return (if (german) t.replace(".", "").replace(',', '.') else t.replace(",", "")).toDoubleOrNull()
}

private val NUMBER_COLUMNS = listOf("shares", "price", "amount", "fee", "tax")

/**
 * Reads Scalable's export; a row that can't be read throws naming its line. Numbers are German throughout a file
 * that writes any decimal comma ("3.150" is then three thousand, not three), as Scalable's export does. `shares` keeps
 * its sign: transfers and corporate actions are negative going out.
 */
fun parseScalable(text: String): List<ScalableRow> {
    val rows = parseCsv(text.removePrefix("﻿"), delimiterOf(text))
    require(rows.isNotEmpty()) { "The file is empty." }
    val head = rows[0].map { it.trim().lowercase() }
    fun col(r: List<String>, name: String) = head.indexOf(name).let { if (it < 0 || it >= r.size) "" else r[it].trim() }
    val german = rows.drop(1).any { r -> NUMBER_COLUMNS.any { ',' in col(r, it) } }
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
            if (s.isEmpty()) null else scalableNumber(s, german) ?: throw IllegalArgumentException("Line $line: $name '$s' is not a number.")
        }
        ScalableRow(
            line, time, col(r, "status"), col(r, "reference"), col(r, "description"), col(r, "assettype"), col(r, "type"),
            col(r, "isin").uppercase(), num("shares"), num("price"), num("amount"), num("fee"), num("tax"), col(r, "currency"),
        )
    }
}

/** A sale: shares sold, proceeds after the fee, and the moving-average cost they leave with (desktop `ledger.Realisation`, #282). */
data class Realisation(val day: io.github.damarxrider.tradebot.data.Day, val isin: String, val name: String, val shares: Double, val proceeds: Double, val cost: Double) {
    val gain: Double get() = proceeds - cost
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
    /** The first executed row of every ISIN (epoch millis): the day its listing's history has to reach back to (#309). */
    val firstTrades: Map<String, Long> = executed.filter { it.isin.isNotEmpty() }.groupBy { it.isin }.mapValues { (_, rs) -> rs.minOf { it.time } }
    val firstTime: Long? = executed.minOfOrNull { it.time }
    val lastTime: Long? = executed.maxOfOrNull { it.time }

    val holdings: List<RebuiltHolding> get() = rebuilt.first

    /** What each sale realised, oldest first: proceeds after the fee minus the average cost of the shares sold. */
    val realisations: List<Realisation> get() = rebuilt.second

    private val rebuilt: Pair<List<RebuiltHolding>, List<Realisation>> by lazy {
        val sales = mutableListOf<Realisation>()
        class Acc(val name: String, val assetType: String, val currency: String) {
            var qty = 0.0
            var cost = 0.0
            var costKnown = true
        }
        val acc = LinkedHashMap<String, Acc>()
        // shares and cost moved out by a transfer, waiting to come back (same ISIN): the cost carries over
        val awayByIsin = HashMap<String, Pair<Double, Double>>()
        // cost moved out by a corporate action on a day (one share class converted into another): that day's incoming line takes it
        val awayByDay = HashMap<Long, Double>()
        fun day(t: Long) = t / 86_400_000L
        fun outgoing(r: ScalableRow) = effectOf(r).let { it == Effect.TransferOut || it == Effect.Sell }
        // oldest first; at one timestamp outgoing before incoming, then the file's later line (the earlier booking)
        for (r in executed.sortedWith(compareBy({ it.time }, { if (outgoing(it)) 0 else 1 }, { -it.line }))) {
            val e = effectOf(r)
            if (e == Effect.None || e == Effect.Unknown) continue
            val shares = abs(r.shares ?: continue)
            val a = acc.getOrPut(r.isin) { Acc(r.description, r.assetType, r.currency) }
            val corporate = r.type.contains("corporate", ignoreCase = true) || r.type.contains("kapitalma", ignoreCase = true)
            when (e) {
                Effect.Buy -> {
                    val paid = r.amount?.let { abs(it) } ?: r.price?.let { it * shares }
                    if (paid == null) a.costKnown = false else a.cost += paid + (r.fee?.let { abs(it) } ?: 0.0)
                    a.qty += shares
                }
                Effect.TransferIn -> {
                    val away = awayByIsin[r.isin]
                    val carried = awayByDay[day(r.time)]
                    when {
                        away != null && away.first > 1e-9 -> { // back after a transfer out: the original cost
                            val q = minOf(shares, away.first)
                            val c = away.second * q / away.first
                            awayByIsin[r.isin] = (away.first - q) to (away.second - c)
                            a.cost += c
                        }
                        corporate && carried != null && carried > 0 -> { // a conversion or exchange: the outgoing line's cost
                            a.cost += carried
                            awayByDay.remove(day(r.time))
                        }
                        else -> a.cost += r.amount?.let { abs(it) } ?: r.price?.let { it * shares } ?: 0.0 // spin-offs: as booked (often 0)
                    }
                    a.qty += shares
                }
                Effect.Sell, Effect.TransferOut -> {
                    val avg = if (a.qty > 0) a.cost / a.qty else 0.0
                    val q = minOf(shares, a.qty)
                    if (e == Effect.Sell && q > 0) {
                        val proceeds = (abs(r.amount ?: 0.0) - abs(r.fee ?: 0.0)) * q / shares
                        sales += Realisation(io.github.damarxrider.tradebot.data.Day.ofMillis(r.time), r.isin, r.description, q, proceeds, avg * q)
                    }
                    a.cost -= avg * q
                    a.qty -= q
                    if (e == Effect.TransferOut) {
                        if (corporate) awayByDay[day(r.time)] = (awayByDay[day(r.time)] ?: 0.0) + avg * q
                        else awayByIsin[r.isin] = (awayByIsin[r.isin] ?: (0.0 to 0.0)).let { (n, c) -> (n + q) to (c + avg * q) }
                    }
                }
                else -> Unit
            }
            if (a.qty <= 1e-9) { a.qty = 0.0; a.cost = 0.0; a.costKnown = true }
        }
        acc.filterValues { it.qty > 1e-9 }.map { (isin, a) ->
            RebuiltHolding(isin, a.name, a.assetType, a.qty, if (a.costKnown && a.qty > 0) a.cost / a.qty else null, a.currency)
        }.sortedBy { it.name.lowercase() } to sales.toList()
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

/**
 * The rebuilt positions as a holdings file (symbol;quantity;avg_cost;isin). The symbol is the ticker from [tickers];
 * without one it is the ISIN itself, priced by ISIN (Tradegate) and shown without a chart.
 */
fun holdingsFile(holdings: List<RebuiltHolding>, tickers: Map<String, String>): String =
    (listOf("symbol;quantity;avg_cost;isin") + holdings.map { h ->
        val t = tickers[h.isin]?.trim()?.takeIf { it.isNotEmpty() } ?: h.isin
        "$t;${plainNumber(h.quantity)};${h.avgCost?.let { plainNumber(kotlin.math.round(it * 1e6) / 1e6) }.orEmpty()};${h.isin}"
    }).joinToString("\n", postfix = "\n")
