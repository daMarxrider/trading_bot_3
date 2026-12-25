// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.account.Distribution
import io.github.damarxrider.tradebot.account.LedgerEvent
import io.github.damarxrider.tradebot.account.PortfolioState
import io.github.damarxrider.tradebot.account.Realisation
import io.github.damarxrider.tradebot.account.ScalableImport
import io.github.damarxrider.tradebot.account.ShareChange
import io.github.damarxrider.tradebot.account.distributions
import io.github.damarxrider.tradebot.account.ledgerEvents
import io.github.damarxrider.tradebot.account.parseScalable
import io.github.damarxrider.tradebot.account.parseTrades
import io.github.damarxrider.tradebot.account.pyFloat
import io.github.damarxrider.tradebot.account.readDistributions
import io.github.damarxrider.tradebot.account.readLedger
import io.github.damarxrider.tradebot.account.readRealisations
import io.github.damarxrider.tradebot.account.readShareChanges
import io.github.damarxrider.tradebot.account.shareChanges
import io.github.damarxrider.tradebot.data.Day
import kotlin.math.abs
import kotlin.math.max

/*
 * Broker documents rebuilt from what an import kept (#407), the desktop's `rebuilt_export` and `rebuilt_trades` in
 * src/tradebot/sync.py. A phone that imported Scalable's export or a trades file before it kept the file for a sync
 * (v2.46.0) still has the parsed data, and sends a file rebuilt from it, so the computer gets the same history with no
 * change to the sync. The bytes are the desktop's (android/tools/sync_goldens.py), and the phone sends a rebuilt file
 * only when its own parser reads back what it was rebuilt from.
 */

/** The columns of Scalable's transaction export, as a rebuilt one writes them. */
const val SCALABLE_HEADER = "date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;currency"

/** The extra last column that marks an export as rebuilt (desktop `REBUILT`); every parser reads the columns by name and passes over it. */
private const val REBUILT = "rebuilt"

/** True for an export a phone rebuilt, not one from Scalable (desktop `is_rebuilt`). */
fun isRebuilt(text: String): Boolean = text.substringBefore('\n').trimEnd('\r') == "$SCALABLE_HEADER;$REBUILT"

/** A CSV cell: a number as Python writes it, null empty, text quoted when it must be. */
private fun cell(v: Any?, delimiter: Char = ';'): String = when (v) {
    null -> ""
    is Double -> pyFloat(v)
    else -> v.toString().let { t ->
        if (t.any { it == delimiter || it == '"' || it == '\n' || it == '\r' }) "\"" + t.replace("\"", "\"\"") + "\"" else t
    }
}

private fun <T> MutableList<T>.pop(match: (T) -> Boolean): T? = indexOfFirst(match).let { if (it < 0) null else removeAt(it) }

/** A valued custody transfer as the ledger books it: a deposit and a buy (a withdrawal and a sale) at one time, the flow nameless, the trade without a fee and of the flow's value. */
private fun isTransfer(flow: LedgerEvent, trade: LedgerEvent?): Boolean =
    (flow.kind == "deposit" || flow.kind == "withdrawal") && flow.name.isEmpty() && trade != null &&
        trade.kind == (if (flow.kind == "deposit") "buy" else "sell") && trade.time == flow.time && trade.isin.isNotEmpty() &&
        trade.fee == 0.0 && trade.cash == -flow.cash

private class Row(
    val time: Long, val name: String, val asset: String, val type: String, val isin: String,
    val shares: Double? = null, val price: Double? = null, val amount: Double? = null, val fee: Double? = null, val tax: Double? = null,
    val currency: String,
)

private fun title(kind: String) = kind.replaceFirstChar { it.uppercase() }

/** The rows of [rebuiltExport]: what an event doesn't say comes from the distributions and realisations, each used once, and the share changes left unexplained. */
private class Rebuild(dists: List<Distribution>, sales: List<Realisation>, changes: List<ShareChange>, val currency: String) {
    val dists = dists.toMutableList()
    val sales = sales.toMutableList()
    val left = changes.toMutableList()

    private fun explained(ev: LedgerEvent) {
        val day = Day.ofMillis(ev.time)
        left.pop { it.day == day && it.isin == ev.isin && it.name == ev.name && it.shares == ev.shares }
    }

    /** The shares of the transfer or corporate action behind [ev]: the event's, or more when the opposite transfer cancelled a part of it (the share change has them all). */
    private fun moved(ev: LedgerEvent): Double {
        val day = Day.ofMillis(ev.time)
        val change = left.filter { it.day == day && it.isin == ev.isin && it.name == ev.name && it.shares * ev.shares > 0 && abs(it.shares) >= abs(ev.shares) }
            .minByOrNull { abs(it.shares) } ?: return ev.shares
        left.remove(change)
        return change.shares
    }

    fun transfer(flow: LedgerEvent, trade: LedgerEvent): Row {
        val shares = moved(trade)
        return Row(flow.time, trade.name, "Security", "Transfer", trade.isin, shares, trade.price, flow.cash * shares / trade.shares, currency = currency)
    }

    /**
     * The realisation of a sale: of that day's of the security, one of as many shares before one of fewer (more sold than
     * held), then the nearest to the sale's price (an order filled in parts books several at one time).
     */
    private fun sale(ev: LedgerEvent, shares: Double): Realisation? {
        val day = Day.ofMillis(ev.time)
        val worth = (ev.price ?: 0.0) * shares - ev.fee
        return sales.filter { it.day == day && it.isin == ev.isin && it.name == ev.name && it.shares <= shares * (1 + 1e-9) }
            .minWithOrNull(compareBy({ it.shares < shares * (1 - 1e-9) }, { abs(it.proceeds * shares / it.shares - worth) }))
            ?.also { sales.remove(it) }
    }

    private fun income(ev: LedgerEvent): Row {
        val day = Day.ofMillis(ev.time)
        val d = dists.pop { it.day == day && it.isin == ev.isin && it.name == ev.name && it.paid == ev.cash }
        if (d == null && ev.isin.isEmpty()) { // below zero: more tax than interest
            return Row(ev.time, ev.name, "Cash", "Interest", "", amount = max(ev.cash, 0.0), tax = if (ev.cash < 0) -ev.cash else null, currency = currency)
        }
        return Row(ev.time, ev.name, "Cash", "Distribution", ev.isin, amount = ev.cash, fee = d?.fee, tax = d?.tax, currency = d?.currency ?: currency)
    }

    private fun trade(ev: LedgerEvent): Row {
        explained(ev)
        val shares = abs(ev.shares)
        val amount: Double
        val tax: Double
        if (ev.kind == "buy") {
            val paid = -ev.cash - ev.fee
            tax = 0.0
            amount = -paid
        } else {
            val s = sale(ev, shares)
            val paid = if (s != null) s.proceeds * shares / s.shares + ev.fee else ev.cash + ev.fee
            tax = paid - ev.fee - ev.cash
            amount = paid
        }
        return Row(ev.time, ev.name, "Security", title(ev.kind), ev.isin, shares, ev.price, amount, ev.fee, tax, currency)
    }

    fun row(ev: LedgerEvent): Row? = when (ev.kind) {
        "deposit", "withdrawal" -> Row(ev.time, ev.name, "Cash", title(ev.kind), "", amount = ev.cash, currency = currency)
        "income" -> income(ev)
        "cost" -> Row(ev.time, ev.name, "Cash", "Taxes", ev.isin, amount = ev.cash, currency = currency)
        "buy", "sell" -> trade(ev)
        "move" -> {
            val shares = moved(ev)
            val type = if (shares == ev.shares) "Corporate action" else "Transfer" // only transfers cancel
            Row(ev.time, ev.name, "Security", type, ev.isin, shares, ev.price, currency = currency)
        }
        else -> null
    }

    /** Transfers cancelled by their counterpart: only their day is known. At its start, or when [late] the outgoing ones at its end, after the day's trades. */
    fun unexplained(late: Boolean): List<Row> = left.map { Row(it.day.epochDay * 86_400_000L + if (late && it.shares < 0) 86_399_000L else 0L, it.name, "Security", "Transfer", it.isin, it.shares, currency = currency) }
}

/**
 * Scalable's transaction export rebuilt from what an import kept; null when it wouldn't read back the same ([readsBack]): one row per event, oldest first. A buy's tax is taken
 * as nil, a sale's from its realisation, a distribution's tax, fee and currency from the distribution; a deposit right
 * before a buy (a withdrawal right before a sale) of the same value is one valued custody transfer, a move a corporate
 * action. A transfer partly cancelled by its counterpart has the share change's shares. The share changes no event
 * explains are transfers cancelled by their counterpart, booked at the start of their day; when that doesn't read back, the
 * outgoing ones at its end.
 */
fun rebuiltExport(events: List<LedgerEvent>, dists: List<Distribution>, sales: List<Realisation>, changes: List<ShareChange>, currency: String = "EUR"): String? =
    listOf(false, true).firstNotNullOfOrNull { late ->
        rebuild(events, dists, sales, changes, currency, late).takeIf { readsBack(it, events, dists, sales, changes) }
    }

private fun rebuild(events: List<LedgerEvent>, dists: List<Distribution>, sales: List<Realisation>, changes: List<ShareChange>, currency: String, late: Boolean): String {
    val build = Rebuild(dists, sales, changes, currency)
    val rows = mutableListOf<Row>()
    var i = 0
    while (i < events.size) {
        val ev = events[i]
        val next = events.getOrNull(i + 1)
        if (isTransfer(ev, next)) {
            rows += build.transfer(ev, next!!)
            i += 2
            continue
        }
        build.row(ev)?.let { rows += it }
        i++
    }
    val lines = mutableListOf("$SCALABLE_HEADER;$REBUILT")
    for (r in (build.unexplained(late) + rows).sortedBy { it.time }) {
        val secs = r.time.mod(86_400_000L) / 1000
        val clock = listOf(secs / 3600, secs / 60 % 60, secs % 60).joinToString(":") { it.toString().padStart(2, '0') }
        lines += listOf(Day.ofMillis(r.time).toString(), clock, "Executed", "", r.name, r.asset, r.type, r.isin, r.shares, r.price, r.amount, r.fee, r.tax, r.currency, "1")
            .joinToString(";") { cell(it) }
    }
    return lines.joinToString("\n", postfix = "\n")
}

/** A trades file rebuilt from the share changes an import kept: date,symbol,quantity, oldest first. */
fun rebuiltTrades(changes: List<ShareChange>): String =
    "date,symbol,quantity\n" + changes.joinToString("") { "${it.day},${cell(it.isin, ',')},${pyFloat(it.shares)}\n" }

private fun near(a: Double, b: Double) = abs(a - b) <= 1e-9 * max(1.0, max(abs(a), abs(b)))

/** Two lists of rows the same, numbers to nine significant digits (a rebuilt amount can differ in its last bits). */
private fun same(a: List<List<Any?>>, b: List<List<Any?>>): Boolean = a.size == b.size && a.zip(b).all { (x, y) ->
    x.size == y.size && x.zip(y).all { (p, q) -> if (p is Double && q is Double) near(p, q) else p == q }
}

/**
 * True when the phone's parser turns [text] into the same ledger, distributions, realisations and share changes, and into
 * holdings of as many shares as the changes add up to (desktop `reads_back`). The
 * order of one day's distributions and changes says nothing (it is the file's: newest first in Scalable's, oldest first in
 * a rebuilt one). A sale's cost may be half a cent off: a corporate action's comes from its price, not its booked amount.
 *
 * What an import didn't keep can't be compared: the average cost of what is still held (a buy's own tax counts as cost
 * here), and whether shares that moved without a value were a corporate action or a custody transfer. The rebuilt row says
 * corporate action, so `isinRelations` may link two ISINs whose transfers without a value crossed on one day. Hence
 * [REBUILT]: a phone keeps its own holdings against such a file.
 */
fun readsBack(text: String, events: List<LedgerEvent>, dists: List<Distribution>, sales: List<Realisation>, changes: List<ShareChange>): Boolean {
    val rows = try {
        parseScalable(text)
    } catch (e: IllegalArgumentException) {
        return false
    }
    fun ev(l: List<LedgerEvent>) = l.map { listOf(it.time, it.kind, it.cash, it.external, it.isin, it.name, it.shares, it.price, it.fee) }
    fun di(l: List<Distribution>) = l.sortedWith(compareBy({ it.day }, { it.isin }, { it.name }, { it.paid }, { it.tax }, { it.fee })).map { listOf(it.day, it.isin, it.name, it.paid, it.tax, it.fee, it.currency) }
    fun re(l: List<Realisation>) = l.map { listOf(it.day, it.isin, it.name, it.shares, it.proceeds) }
    fun ch(l: List<ShareChange>) = l.sortedWith(compareBy({ it.day }, { it.isin }, { it.name }, { it.shares })).map { listOf(it.day, it.isin, it.name, it.shares) }
    val import = ScalableImport(rows)
    val realised = import.realisations
    val held = import.holdings.associate { it.isin to it.quantity }
    val net = changes.groupBy { it.isin }.mapValues { (_, l) -> l.sumOf { it.shares } }
    return same(ev(ledgerEvents(rows)), ev(events)) && same(di(distributions(rows)), di(dists)) &&
        same(re(realised), re(sales)) && realised.zip(sales).all { (a, b) -> abs(a.cost - b.cost) <= 0.005 } &&
        same(ch(shareChanges(rows)), ch(changes)) && (held.keys + net.keys).all { near(held[it] ?: 0.0, max(net[it] ?: 0.0, 0.0)) } // sold more than bought: none
}

/** True when an import left parsed Scalable data here (whether or not its export was kept); an export with nothing in it left empty lists. */
fun hasScalableImport(store: KeyValueStore): Boolean =
    listOf(PortfolioState.KEY_LEDGER, PortfolioState.KEY_DISTRIBUTIONS, PortfolioState.KEY_CHANGES).any { store.get(it).let { v -> !v.isNullOrBlank() && v != "[]" } }

private var memo: Pair<List<String?>, String?>? = null

/**
 * The transactions or trades file rebuilt from what an import kept here; null without that data, for another kind, or
 * when the rebuild doesn't read back the same (the export is then needed again, [scalableExportMissing]).
 */
fun rebuiltDocument(store: KeyValueStore, broker: String, kind: String): String? {
    if (kind == "trades") {
        val changes = readShareChanges(store.get(PortfolioState.KEY_TRADES + broker)).takeIf { it.isNotEmpty() } ?: return null
        val text = rebuiltTrades(changes)
        return text.takeIf { runCatching { parseTrades(it) }.getOrNull() == changes }
    }
    if (broker != "scalable" || kind != "transactions") return null
    val raw = listOf(PortfolioState.KEY_LEDGER, PortfolioState.KEY_DISTRIBUTIONS, PortfolioState.KEY_REALISED, PortfolioState.KEY_CHANGES).map { store.get(it) }
    memo?.let { (k, v) -> if (k == raw) return v } // the Sync Devices screen asks on every recomposition
    val events = readLedger(raw[0])
    val dists = readDistributions(raw[1])
    val sales = readRealisations(raw[2])
    val changes = readShareChanges(raw[3])
    val text = if (events.isEmpty() && dists.isEmpty() && changes.isEmpty()) null
    else rebuiltExport(events, dists, sales, changes)
    memo = raw to text
    return text
}
