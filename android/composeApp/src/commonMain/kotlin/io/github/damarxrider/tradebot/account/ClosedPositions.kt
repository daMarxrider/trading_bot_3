// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Day

/**
 * What a position sold out long ago was entitled to in dividends (#322). Its share changes never change, so the
 * dividends of the ex-dates it was held for are final: computed once from Yahoo's dividend data, kept as `ents.<isin>`,
 * and the next refresh needs neither a request for that ticker nor the work again.
 *
 * Valid while the ISIN's share changes are the ones it was computed from ([fingerprint]); a later purchase or a corrected
 * import makes it compute again.
 */
object ClosedPositions {
    const val KEY = "ents."

    /** A position sold out this long ago has all its dividends published. */
    const val SETTLE_DAYS = 30

    /** The ISINs whose shares net to nothing, the last change at least [SETTLE_DAYS] before [today]. */
    fun closed(changes: List<ShareChange>, today: Day): Set<String> =
        changes.groupBy { it.isin }.filter { (_, c) ->
            c.sumOf { it.shares } < 1e-9 && c.maxOf { it.day }.epochDay <= today.epochDay - SETTLE_DAYS
        }.keys

    /** The ISIN's ticker and changes as text; any other change makes a kept result stale (a corrected ticker too). */
    fun fingerprint(changes: List<ShareChange>, isin: String, ticker: String): String =
        ticker + "#" + changes.filter { it.isin == isin }.sortedWith(compareBy({ it.day }, { it.shares }))
            .joinToString(";") { "${it.day}:${it.shares}" }

    fun read(store: KeyValueStore, changes: List<ShareChange>, isin: String, ticker: String): List<Entitlement>? {
        val text = store.get(KEY + isin) ?: return null
        return try {
            val lines = text.split('\n')
            if (lines[0] != fingerprint(changes, isin, ticker)) return null
            val (name, symbol, currency) = lines[1].split('|')
            lines[2].split(';').filter { it.isNotEmpty() }.map {
                val (day, shares, perShare) = it.split(',')
                Entitlement(Day.parse(day) ?: return null, isin, symbol, name, shares.toDouble(), perShare.toDouble(), currency)
            }
        } catch (e: RuntimeException) {
            null // unreadable: compute it again
        }
    }

    /** Keeps [ents], the ISIN's entitlements; nothing is kept when there are none (no data is not "no dividends"). */
    fun write(store: KeyValueStore, changes: List<ShareChange>, isin: String, ticker: String, ents: List<Entitlement>) {
        val first = ents.firstOrNull() ?: return
        store.put(
            KEY + isin,
            fingerprint(changes, isin, ticker) + "\n" + "${first.name}|${first.symbol}|${first.currency}" + "\n" +
                ents.joinToString(";") { "${it.day},${it.shares},${it.perShare}" },
        )
    }
}
