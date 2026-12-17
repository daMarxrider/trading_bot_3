// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import kotlin.math.abs
import kotlin.math.max

/** A new ISIN line's old ISIN is written out at most this many days from the new one's arrival (desktop `NEW_LINE_DAYS`). */
internal const val NEW_LINE_DAYS = 5L

private val LEGAL_FORMS = setOf("ag", "se", "sa", "nv", "plc", "inc", "corp", "ltd", "co", "kgaa")

/** A security's name without case, dots and its legal form: `BAYWA AG` and `BayWa` match (desktop `_name_key`). */
internal fun nameKey(name: String): String {
    val words = name.lowercase().replace('.', ' ').replace(',', ' ').split(' ').filter { it.isNotEmpty() }.toMutableList()
    while (words.isNotEmpty() && words.last() in LEGAL_FORMS) words.removeAt(words.size - 1)
    return words.joinToString(" ")
}

/**
 * The ISINs that are one security across corporate actions (#314; desktop `ledger.isin_relations`): ISIN -> the others, both
 * ways. Two cases: one ISIN goes out and another comes in on the same day for the same number of shares (an exchange, a
 * conversion); or an ISIN comes in alone with the name of another ISIN that a corporate action writes out within a few days, all
 * of it and as many shares, with nothing traded between (a new ISIN line, its two halves booked on different days). Splits and
 * mergers (other numbers) are left out: the shares of the two would not be the same position. An ISIN that comes in alone while
 * the other one stays is something given on top, such as subscription rights (#387): priced as the shares, their sale for cents
 * would be a fill of the shares at about 1 % of the close and rescale the shares' history. A write-out on a day that brings any
 * ISIN in counts as an exchange of its own: strict on purpose, a genuine new line written out on the day of an unrelated corporate
 * action stays unlinked (and its ISIN is valued at its trade price), the cheap mistake.
 */
fun isinRelations(rows: List<ScalableRow>): Map<String, List<String>> {
    val executed = rows.filter { it.status.equals("Executed", ignoreCase = true) && it.isin.isNotEmpty() && (it.shares ?: 0.0) != 0.0 }
    val out = LinkedHashMap<String, MutableList<String>>()
    fun link(a: String, b: String) {
        if (a == b) return
        val la = out.getOrPut(a) { mutableListOf() }
        if (b !in la) {
            la += b
            out.getOrPut(b) { mutableListOf() } += a
        }
    }
    fun same(a: Double, b: Double) = abs(a - b) <= 1e-6 * max(max(abs(a), abs(b)), 1.0)
    fun signed(r: ScalableRow): Double {
        val q = abs(r.shares ?: 0.0)
        return when (effectOf(r)) {
            Effect.Buy, Effect.TransferIn -> q
            Effect.Sell, Effect.TransferOut -> -q
            else -> 0.0
        }
    }
    fun isCorporate(r: ScalableRow) = r.type.contains("corporate", ignoreCase = true) || r.type.contains("kapitalma", ignoreCase = true)
    // a corporate action takes q shares of this ISIN out within NEW_LINE_DAYS of day, all it held then, with no buy or sell of
    // it between day and that write-out (desktop `_written_out`); a write-out on a day that brings an ISIN in is an exchange of its own
    fun writtenOut(rows: List<ScalableRow>, day: Long, q: Double, incoming: Set<Long>): Boolean {
        val outDays = rows.filter { isCorporate(it) && abs(it.time / 86_400_000L - day) <= NEW_LINE_DAYS && it.time / 86_400_000L !in incoming }
            .groupBy { it.time / 86_400_000L }.mapValues { (_, rs) -> rs.sumOf { it.shares ?: 0.0 } }
        return outDays.any { (d, n) ->
            val held = rows.filter { it.time / 86_400_000L < d }.sumOf { signed(it) }
            val traded = rows.any { (effectOf(it) == Effect.Buy || effectOf(it) == Effect.Sell) && it.time / 86_400_000L in minOf(d, day)..maxOf(d, day) }
            n < -1e-9 && same(-n, q) && same(held, q) && !traded
        }
    }
    val holders = executed.groupBy { it.isin }
    val corporate = executed.filter { isCorporate(it) }
    val byDay = corporate.groupBy { it.time / 86_400_000L }.toSortedMap()
    val incoming = byDay.filterValues { rs -> rs.any { (it.shares ?: 0.0) > 0 } }.keys
    for ((day, dayRows) in byDay) {
        val shares = dayRows.groupBy { it.isin }.mapValues { (_, rs) -> rs.sumOf { it.shares ?: 0.0 } }
        val gone = shares.filterValues { it < -1e-9 }.mapValues { -it.value }
        val came = shares.filterValues { it > 1e-9 }
        if (gone.size == 1 && came.size == 1 && same(gone.values.first(), came.values.first())) {
            link(gone.keys.first(), came.keys.first())
        } else if (gone.isEmpty()) {
            for ((isin, q) in came) {
                val name = nameKey(dayRows.first { it.isin == isin }.description)
                for ((other, otherRows) in holders) {
                    if (other == isin || nameKey(otherRows.first().description) != name) continue
                    if (writtenOut(otherRows, day, q, incoming)) link(isin, other)
                }
            }
        }
    }
    return out
}

/** [isin] and the ISINs of the same security by corporate actions (transitively), itself first, then in the order found. */
fun relatedGroup(isin: String, related: Map<String, List<String>>): List<String> {
    val group = mutableListOf(isin)
    val queue = ArrayDeque(listOf(isin))
    while (queue.isNotEmpty()) {
        for (other in related[queue.removeFirst()].orEmpty()) {
            if (other !in group) {
                group += other
                queue.addLast(other)
            }
        }
    }
    return group
}

/**
 * The ISINs the rule before v5 (#314) took for a new ISIN line of another one and the current rules don't (#387): an ISIN that
 * came in alone by a corporate action under the name of another ISIN holding as many shares, such as subscription rights. A pick
 * remembered for one of them before v5 may be the other ISIN's ticker, whichever venue or spelling either carries now.
 */
fun formerlyBorrowed(rows: List<ScalableRow>, related: Map<String, List<String>>): Set<String> {
    val executed = rows.filter { it.status.equals("Executed", ignoreCase = true) && it.isin.isNotEmpty() && (it.shares ?: 0.0) != 0.0 }
    val holders = executed.groupBy { it.isin }
    val corporate = executed.filter { it.type.contains("corporate", ignoreCase = true) || it.type.contains("kapitalma", ignoreCase = true) }
    fun signed(r: ScalableRow): Double {
        val q = abs(r.shares ?: 0.0)
        return when (effectOf(r)) {
            Effect.Buy, Effect.TransferIn -> q
            Effect.Sell, Effect.TransferOut -> -q
            else -> 0.0
        }
    }
    val out = mutableSetOf<String>()
    for ((day, dayRows) in corporate.groupBy { it.time / 86_400_000L }) {
        val shares = dayRows.groupBy { it.isin }.mapValues { (_, rs) -> rs.sumOf { it.shares ?: 0.0 } }
        if (shares.values.any { it < -1e-9 }) continue
        for ((isin, q) in shares.filterValues { it > 1e-9 }) {
            val name = nameKey(dayRows.first { it.isin == isin }.description)
            for ((other, otherRows) in holders) {
                if (other == isin || nameKey(otherRows.first().description) != name || other in related[isin].orEmpty()) continue
                val held = otherRows.filter { it.time / 86_400_000L < day }.sumOf { signed(it) }
                if (abs(held - q) <= 1e-6 * max(max(abs(held), abs(q)), 1.0)) out += isin
            }
        }
    }
    return out
}

/**
 * The remembered ticker of [isin] ([stored], ISIN -> remembered ticker) that may stay a candidate when a pick made before v5 is
 * judged again (#387), or null: none for an ISIN in [borrowed] ([formerlyBorrowed]); a ticker the user typed for any other stays.
 */
fun rememberedCandidate(isin: String, stored: Map<String, String>, borrowed: Set<String>): String? =
    if (isin in borrowed) null else stored[isin]?.trim()?.takeIf { it.isNotEmpty() }

/** What an import keeps for an ISIN it looked up (#387): [ticker] ("" forgets it) and whether it is [settled] by the current rules
 *  (marked `isin.v5.`, not looked up again). */
data class KeptTicker(val ticker: String, val settled: Boolean)

/**
 * The ticker to keep for [isin], a pick made before v5 judged again, after a lookup that [found] a ticker ("" when nothing: no
 * listing, or a source failed). What was found is settled. Otherwise the remembered pick ([rememberedCandidate]) stays, unsettled so
 * it is looked up again: a failed lookup decides nothing. One for an ISIN in [borrowed] is forgotten: decided by the bookings, not by
 * the network or the other ISIN's ticker.
 */
fun keptTicker(isin: String, found: String, stored: Map<String, String>, borrowed: Set<String>): KeptTicker =
    if (found.isNotBlank()) KeptTicker(found, true) else KeptTicker(rememberedCandidate(isin, stored, borrowed).orEmpty(), false)
