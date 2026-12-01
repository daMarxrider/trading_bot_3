// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlin.math.abs

/*
 * The account as dated events (#309; desktop `ledger.LedgerEvent`, `ledger_events`, `account_inputs`): what the performance
 * page rebuilds the value from. The booking rules are CsvImport's `effectOf`; the Python port is tested on the same cases.
 */

/**
 * One dated change of the account. [kind]: `buy` and `sell` ([shares] signed, [price] and [fee] of the trade), `move` (shares
 * in or out with no cash: a corporate action), `deposit` and `withdrawal` (external money, [external]), `income`
 * (distributions, interest) and `cost` (fees, taxes). [cash] is the change of the cash balance.
 */
data class LedgerEvent(
    val time: Long,
    val kind: String,
    val cash: Double = 0.0,
    val external: Boolean = false,
    val isin: String = "",
    val name: String = "",
    val shares: Double = 0.0,
    val price: Double? = null,
    val fee: Double = 0.0,
)

private fun isCorporate(r: ScalableRow) = r.type.contains("corporate", ignoreCase = true) || r.type.contains("kapitalma", ignoreCase = true)

/** What a security row is worth: its booked amount, else shares x price (0 when neither). */
private fun rowValue(r: ScalableRow, shares: Double): Double =
    if ((r.amount ?: 0.0) != 0.0) abs(r.amount!!) else if ((r.price ?: 0.0) != 0.0) abs(r.price!! * shares) else 0.0

/**
 * The part of every custody transfer (not corporate actions) cancelled by the opposite transfer of the same ISIN: out one day
 * and back in the next leaves the position as it was. Line -> shares matched; outgoing lines wait in a queue, oldest first.
 */
private fun custodyMatched(rows: List<ScalableRow>): Map<Int, Double> {
    val matched = HashMap<Int, Double>()
    val queue = HashMap<String, MutableList<Pair<Int, DoubleArray>>>()
    val ordered = rows.sortedWith(
        compareBy({ it.time }, { effectOf(it).let { e -> if (e == Effect.TransferOut || e == Effect.Sell) 0 else 1 } }, { -it.line }),
    )
    for (r in ordered) {
        val e = effectOf(r)
        if (isCorporate(r) || (e != Effect.TransferIn && e != Effect.TransferOut) || (r.shares ?: 0.0) == 0.0) continue
        var q = abs(r.shares!!)
        if (e == Effect.TransferOut) {
            queue.getOrPut(r.isin) { mutableListOf() } += r.line to doubleArrayOf(q)
            continue
        }
        for ((line, left) in queue[r.isin].orEmpty()) {
            val take = minOf(q, left[0])
            left[0] -= take
            q -= take
            matched[line] = (matched[line] ?: 0.0) + take
            matched[r.line] = (matched[r.line] ?: 0.0) + take
            if (q <= 1e-9) break
        }
    }
    return matched
}

private fun securityEvents(r: ScalableRow, e: Effect, cancelled: Double): List<LedgerEvent> {
    val shares = abs(r.shares ?: 0.0)
    val fee = abs(r.fee ?: 0.0)
    val tax = r.tax ?: 0.0 // a negative tax is a refund
    if (e == Effect.Buy || e == Effect.Sell) {
        val sign = if (e == Effect.Buy) 1 else -1
        val paid = rowValue(r, shares)
        val price = r.price?.takeIf { it != 0.0 } ?: if (shares != 0.0) paid / shares else null
        return listOf(LedgerEvent(r.time, if (sign > 0) "buy" else "sell", -sign * paid - fee - tax, false, r.isin, r.description, sign * shares, price, fee))
    }
    val sign = if (e == Effect.TransferIn) 1 else -1
    val rest = shares - cancelled
    if (rest <= 1e-9) return emptyList()
    val price = r.price?.takeIf { it != 0.0 }
    if (isCorporate(r) || rowValue(r, shares) == 0.0) return listOf(LedgerEvent(r.time, "move", 0.0, false, r.isin, r.description, sign * rest, price))
    // a custody transfer without its counterpart is the position coming in or going out of the account: money in kind, so a
    // flow (a deposit and a buy at its booked value, or the reverse)
    val worth = rowValue(r, shares) * rest / shares
    val trade = LedgerEvent(r.time, if (sign > 0) "buy" else "sell", -sign * worth, false, r.isin, r.description, sign * rest, price ?: (worth / rest))
    val flow = LedgerEvent(r.time, if (sign > 0) "deposit" else "withdrawal", sign * worth, true)
    return listOf(flow, trade)
}

/**
 * A cash row. `amount` is signed; a deposit or withdrawal is external money; interest pays its tax out of the amount, a
 * distribution's amount is already what was paid out (a reinvestment buys exactly that), which is how the end balance meets
 * the broker's.
 */
private fun cashEvent(r: ScalableRow): LedgerEvent? {
    val amount = r.amount ?: 0.0
    return when (r.type.trim().lowercase()) {
        "deposit" -> LedgerEvent(r.time, "deposit", abs(amount), true, name = r.description)
        "withdrawal" -> LedgerEvent(r.time, "withdrawal", -abs(amount), true, name = r.description)
        "distribution", "dividend" -> LedgerEvent(r.time, "income", abs(amount), false, r.isin, r.description)
        "interest" -> LedgerEvent(r.time, "income", abs(amount) - (r.tax ?: 0.0), false, name = r.description)
        "taxes", "tax", "fee", "fees" -> LedgerEvent(r.time, "cost", amount, false, r.isin, r.description)
        else -> null
    }
}

/**
 * The executed rows as dated events, oldest first: trades with their cash, the cash account's other rows, and the quantity
 * moves of corporate actions and unpaired custody transfers.
 */
fun ledgerEvents(rows: List<ScalableRow>): List<LedgerEvent> {
    val executed = rows.filter { it.status.trim().equals("Executed", ignoreCase = true) }
    val cancelled = custodyMatched(executed)
    val out = mutableListOf<LedgerEvent>()
    for (r in executed) {
        val e = effectOf(r)
        when {
            e == Effect.Unknown -> Unit
            e == Effect.None -> cashEvent(r)?.takeIf { it.cash != 0.0 }?.let { out += it }
            (r.shares ?: 0.0) != 0.0 -> out += securityEvents(r, e, cancelled[r.line] ?: 0.0)
        }
    }
    return out.sortedBy { it.time }
}

/** A quantity change with no cash (a corporate action, an unpaired transfer without a value), by symbol. */
data class Move(val time: Long, val symbol: String, val amount: Double)

/** One change of the cash balance; [external] ones (deposits, withdrawals) are the performance's flows. */
data class CashEntry(val time: Long, val amount: Double, val external: Boolean)

/** The analysis' inputs from an export: trades, quantity moves and the cash account (desktop `account_inputs`). */
class AccountInputs(val fills: List<Fill>, val moves: List<Move>, val cash: List<CashEntry>) {
    val isEmpty: Boolean get() = fills.isEmpty() && moves.isEmpty() && cash.isEmpty()
}

/** [events] as inputs; a security's symbol is its ticker in [tickers], else its ISIN (priced at its trade prices). */
fun accountInputs(events: List<LedgerEvent>, tickers: Map<String, String> = emptyMap()): AccountInputs {
    val fills = mutableListOf<Fill>()
    val moves = mutableListOf<Move>()
    val cash = mutableListOf<CashEntry>()
    for (ev in events) {
        val sym = tickers[ev.isin]?.takeIf { it.isNotBlank() } ?: ev.isin
        val price = ev.price
        if ((ev.kind == "buy" || ev.kind == "sell") && price != null && price != 0.0) {
            fills += Fill(0, ev.time, "live", "scalable", "", sym, ev.kind, abs(ev.shares), price, ev.fee)
        } else if (ev.kind == "buy" || ev.kind == "sell" || ev.kind == "move") {
            moves += Move(ev.time, sym, ev.shares)
        }
        if (ev.cash != 0.0) cash += CashEntry(ev.time, ev.cash, ev.external)
    }
    return AccountInputs(fills, moves, cash)
}

/** The events as stored: a JSON array of [time, kind, cash, external, isin, name, shares, price or null, fee]. */
fun writeLedger(list: List<LedgerEvent>): String = buildJsonArray {
    list.forEach { e ->
        add(
            buildJsonArray {
                add(JsonPrimitive(e.time)); add(JsonPrimitive(e.kind)); add(JsonPrimitive(e.cash)); add(JsonPrimitive(e.external))
                add(JsonPrimitive(e.isin)); add(JsonPrimitive(e.name)); add(JsonPrimitive(e.shares))
                add(e.price?.let { JsonPrimitive(it) } ?: JsonNull); add(JsonPrimitive(e.fee))
            },
        )
    }
}.toString()

/** The stored events; none when nothing is stored or the text is unreadable. */
fun readLedger(text: String?): List<LedgerEvent> = if (text == null) emptyList() else runCatching {
    (Json.parseToJsonElement(text) as JsonArray).map { el ->
        val a = el as JsonArray
        fun p(i: Int) = (a[i] as JsonPrimitive).content
        LedgerEvent(
            p(0).toLong(), p(1), p(2).toDouble(), p(3).toBoolean(), p(4), p(5), p(6).toDouble(),
            if (a[7] is JsonNull) null else p(7).toDouble(), p(8).toDouble(),
        )
    }
}.getOrDefault(emptyList())
