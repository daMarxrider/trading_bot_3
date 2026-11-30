// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The rebuild and the realised gains against the desktop's `ledger` on the same exports (android/tools/ledger_goldens.py). */
class LedgerTest {
    private val golden = parseJson(readTestResource("account/ledger.json")).obj()

    @Test
    fun holdingsAndRealisationsMatchTheDesktop() {
        for ((name, g) in golden) {
            val o = g.obj()
            val s = ScalableImport(parseScalable(o["csv"] as String))
            val want = o["holdings"].list().map { it.list() }
            assertEquals(want.map { it[0] }, s.holdings.map { it.isin }, name)
            want.zip(s.holdings).forEach { (w, h) ->
                assertEquals(w[1] as Double, h.quantity, 1e-9, "$name ${h.isin}")
                val cost = w[2] as Double?
                if (cost == null) assertNull(h.avgCost) else assertEquals(cost, h.avgCost!!, 1e-9, "$name ${h.isin}")
            }
            val sales = o["realisations"].list().map { it.list() }
            assertEquals(sales.map { listOf(it[0], it[1]) }, s.realisations.map { listOf(it.day.toString(), it.isin) }, name)
            sales.zip(s.realisations).forEach { (w, x) ->
                listOf(w[2] to x.shares, w[3] to x.proceeds, w[4] to x.cost).forEach { (a, b) -> assertEquals(a as Double, b, 1e-9, "$name ${x.isin}") }
            }
            assertEquals(o["realised"] as Double, s.realisations.sumOf { it.gain }, 1e-9, name)
        }
    }

    @Test
    fun theTotalReturnAddsOpenSoldAndDividendsAndTheRealisationsStore() {
        val s = ScalableImport(parseScalable(golden.getValue("export").obj()["csv"] as String))
        val tr = totalReturn(listOf(1500.0 to 1405.0, 80.0 to 75.0), s.realisations, 56.78)
        assertEquals(95.0 + 5.0, tr.unrealised, 1e-9)
        assertEquals(tr.unrealised + s.realisations.sumOf { it.gain } + 56.78, tr.total, 1e-9)
        assertEquals(s.realisations, readRealisations(writeRealisations(s.realisations)))
        assertEquals(emptyList(), readRealisations("not json"))
        assertEquals(listOf("+7,298", "−1,204", "+0"), listOf(7297.97, -1204.4, 0.0).map { signed0(it) })
    }
}
