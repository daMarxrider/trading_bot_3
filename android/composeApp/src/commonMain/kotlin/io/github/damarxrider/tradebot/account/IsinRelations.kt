// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import kotlin.math.abs
import kotlin.math.max

/**
 * The ISINs that are one security across corporate actions (#314; desktop `ledger.isin_relations`): ISIN -> the others, both
 * ways. Two cases: one ISIN goes out and another comes in on the same day for the same number of shares (an exchange, a
 * conversion); or an ISIN comes in alone with the name of another ISIN that held as many shares at the time and has no rows
 * after that day (a new ISIN line). Splits and mergers (other numbers) are left out: the shares of the two would not be the
 * same position. An ISIN that comes in alone while the other is still traded afterwards came on top, such as subscription
 * rights (#387): priced as the shares, their sale for cents would be a fill of the shares at about 1 % of the close and
 * rescale the shares' history.
 */
private val LEGAL_FORMS = setOf("ag", "se", "sa", "nv", "plc", "inc", "corp", "ltd", "co", "kgaa")

/** A security's name without case, dots and its legal form: `BAYWA AG` and `BayWa` match (desktop `_name_key`). */
internal fun nameKey(name: String): String {
    val words = name.lowercase().replace('.', ' ').replace(',', ' ').split(' ').filter { it.isNotEmpty() }.toMutableList()
    while (words.isNotEmpty() && words.last() in LEGAL_FORMS) words.removeAt(words.size - 1)
    return words.joinToString(" ")
}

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
    val holders = executed.groupBy { it.isin }
    val corporate = executed.filter { it.type.contains("corporate", ignoreCase = true) || it.type.contains("kapitalma", ignoreCase = true) }
    for ((day, dayRows) in corporate.groupBy { it.time / 86_400_000L }.toSortedMap()) {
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
                    val held = otherRows.filter { it.time / 86_400_000L < day }.sumOf { signed(it) }
                    val livesOn = otherRows.any { it.time / 86_400_000L > day } // still traded: not replaced
                    if (!livesOn && same(held, q)) link(isin, other)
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
