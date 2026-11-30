// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.CorporateEvent
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.Fundamentals
import io.github.damarxrider.tradebot.data.Snapshot
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The dividends against the desktop's answers for the same export and snapshots (android/tools/dividend_goldens.py). */
class DividendsTest {
    private val golden = parseJson(readTestResource("account/dividends.json")).obj()
    private val dists = distributions(parseScalable(golden["export"] as String))

    private fun d(s: String) = Day.parse(s)!!
    private fun ev(day: String, v: Double?, kind: String = "dividend") = CorporateEvent(d(day), kind, "", v)

    /** The snapshots of dividend_goldens.py's `snapshots()`. */
    private val snaps: Map<String, Snapshot> by lazy {
        val quarterly = listOf(ev("2024-02-09", 0.24), ev("2024-05-10", 0.25), ev("2024-08-12", 0.25), ev("2024-11-08", 0.25))
        fun snap(s: String, cur: String, events: List<CorporateEvent>, pay: Day? = null) = Snapshot(s, Fundamentals(currency = cur), events, dividendPay = pay)
        linkedMapOf(
            "QTR" to snap("QTR", "USD", quarterly + listOf(ev("2024-10-30", null, "earnings"), ev("2025-01-29", null, "earnings"))),
            "ANN" to snap("ANN", "USD", quarterly + listOf(ev("2025-02-07", 0.25), ev("2025-05-09", null)), d("2025-05-15")),
            "OLDPAY" to snap("OLDPAY", "EUR", quarterly + listOf(ev("2025-03-10", 0.26)), d("2025-02-14")),
            "MONTHLY" to snap("MONTHLY", "USD", (6..12).map { ev("2024-${it.toString().padStart(2, '0')}-28", 0.2685) } + listOf(ev("2025-01-30", 0.2685), ev("2025-02-27", 0.2685))),
            "ONCE" to snap("ONCE", "EUR", listOf(ev("2024-11-08", 0.25))),
            "NONE" to snap("NONE", "EUR", emptyList()),
            "TIE" to snap("TIE", "EUR", listOf(ev("2024-01-01", 1.0), ev("2024-01-31", 1.0), ev("2024-03-01", 1.0), ev("2024-03-31", 1.0))),
            "HALF" to snap("HALF", "EUR", listOf(ev("2024-01-01", 2.0), ev("2024-04-01", 2.0), ev("2024-07-01", 2.0), ev("2024-09-30", 2.0), ev("2024-12-31", 2.0))),
        )
    }

    private fun num(v: Any?): Double? = v as Double?

    @Test
    fun theDistributionsOfTheExportMatchTheDesktop() {
        val want = golden["distributions"].list().map { it.list() }
        assertEquals(want.size, dists.size)
        want.zip(dists).forEach { (w, g) ->
            assertEquals(listOf(w[0], w[1], w[2], w[6]), listOf(g.day.toString(), g.isin, g.name, g.currency))
            listOf(w[3] to g.gross, w[4] to g.tax, w[5] to g.fee, w[7] to g.net).forEach { (a, b) -> assertEquals(a as Double, b, 1e-9) }
        }
    }

    @Test
    fun theDividendRateFallsBackToTheLastYearsPaymentsAsOnTheDesktop() {
        val etf = snaps.getValue("QTR") // no rate from Yahoo: paid 0.24 + 0.25 + 0.25 + 0.25 in the year to 2024-12-31
        assertEquals(DividendInfo(0.99, 0.99), dividendInfo(etf, d("2024-12-31")).let { DividendInfo(round9(it.forwardAnnual), round9(it.trailingAnnual)) })
        assertEquals(0.75, dividendInfo(etf, d("2025-02-09")).trailingAnnual, 1e-12, "a year to the day: 9 Feb 2024 is out")
        val rated = etf.copy(fundamentals = Fundamentals(currency = "USD", dividendRate = 1.04))
        assertEquals(1.04, dividendInfo(rated, d("2024-12-31")).forwardAnnual, "Yahoo's rate when it has one")
    }

    private fun round9(v: Double) = kotlin.math.round(v * 1e9) / 1e9

    @Test
    fun storedDistributionsComeBackAsTheyWere() {
        assertEquals(dists, readDistributions(writeDistributions(dists)))
        assertEquals(emptyList(), readDistributions(null))
        assertEquals(emptyList(), readDistributions("not json"), "an unreadable store is no dividends, not a crash")
    }

    @Test
    fun receivedByMonthYearAndHoldingMatchesTheDesktop() {
        for ((by, rows) in golden["received"].obj()) {
            val got = receivedBy(dists, by)
            val want = rows.list().map { it.list() }
            assertEquals(want.map { listOf(it[0], it[1], (it[5] as Double).toInt()) }, got.map { listOf(it.key, it.currency, it.count) }, by)
            want.zip(got).forEach { (w, g) -> listOf(w[2] to g.gross, w[3] to g.tax, w[4] to g.net).forEach { (a, b) -> assertEquals(a as Double, b, 1e-9, by) } }
        }
        assertFailsWith<IllegalArgumentException> { receivedBy(dists, "week") }
    }

    @Test
    fun receivedSoFarMatchesTheDesktop() {
        for ((day, pair) in golden["so_far"].obj()) {
            val (now, before) = receivedSoFar(dists, d(day))
            assertEquals(pair.list()[0] as Double, now, 1e-9, day)
            assertEquals(pair.list()[1] as Double, before, 1e-9, day)
        }
    }

    @Test
    fun theNextDividendMatchesTheDesktop() {
        for ((day, bySymbol) in golden["next"].obj()) {
            for ((symbol, want) in bySymbol.obj()) {
                val got = nextDividend(snaps.getValue(symbol), d(day))
                if (want == null) {
                    assertNull(got, "$symbol on $day")
                    continue
                }
                val w = want.list()
                assertEquals(listOf(w[0], w[1], w[3]), listOf(got!!.exDay.toString(), got.payDay?.toString(), got.estimated), "$symbol on $day")
                assertEquals(num(w[2]), got.perShare, "$symbol on $day")
            }
        }
    }

    @Test
    fun upcomingMatchesTheDesktop() {
        val got = upcoming(snaps.keys.map { it to 10.0 }, snaps, d("2025-03-01"), days = 120)
        val want = golden["upcoming"].list().map { it.list() }
        assertEquals(want.map { listOf(it[0], it[2], it[4], it[7]) }, got.map { listOf(it.symbol, it.currency, it.next.exDay.toString(), it.next.estimated) })
        want.zip(got).forEach { (w, g) ->
            val amount = num(w[3])
            if (amount == null) assertNull(g.amount, g.symbol) else assertEquals(amount, g.amount!!, 1e-9, g.symbol)
        }
    }

    @Test
    fun theCalendarRowsMatchTheDesktop() {
        val got = calendarRows(snaps, d("2024-10-01"), d("2025-06-30"), d("2025-03-01"), setOf("dividends", "earnings"))
        val want = golden["calendar"].list().map { it.list() }
        assertEquals(
            want.map { listOf(it[0], it[1], it[2], it[4], it[5], it[6]) },
            got.map { listOf(it.day.toString(), it.symbol, it.kind, it.currency, it.estimated, it.label) },
        )
        want.zip(got).forEach { (w, g) -> assertEquals(num(w[3]), g.perShare) }
        assertEquals(listOf("earnings"), calendarRows(snaps, d("2024-10-01"), d("2025-06-30"), d("2025-03-01"), setOf("earnings")).map { it.kind }.distinct())
    }
}
