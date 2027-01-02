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
import kotlin.math.pow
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

    // -- history, growth, projection (#270) --------------------------------------------------------------------

    private val changes by lazy { shareChanges(parseScalable(golden["trades"] as String)) }

    private fun yearly(first: Int, values: List<Double>, symbol: String, cur: String = "USD") =
        Snapshot(symbol, Fundamentals(currency = cur), values.mapIndexedNotNull { i, v -> if (v == 0.0) null else ev("${first + i}-06-01", v) })

    @Test
    fun theShareChangesAndSharesHeldMatchTheDesktop() {
        val want = golden["changes"].list().map { it.list() }
        assertEquals(want.map { listOf(it[0], it[1], it[2], it[3]) }, changes.map { listOf(it.day.toString(), it.isin, it.name, it.shares) })
        golden["shares_on"].list().map { it.list() }.forEach { (isin, day, q) ->
            assertEquals(q as Double, sharesOn(changes, isin as String, d(day as String)), 1e-12, "$isin on $day")
        }
    }

    @Test
    fun entitlementsAndTheHistoryMatchTheDesktop() {
        val snaps = mapOf("ACME" to snaps.getValue("QTR"), "FUND" to yearly(2020, listOf(0.5, 0.6, 0.7, 0.8, 0.9), "FUND", "EUR"))
        val tickers = mapOf("US0000000001" to "ACME", "IE0000000002" to "FUND")
        val ents = entitlements(changes, tickers, snaps, d("2025-03-01"))
        val want = golden["entitlements"].list().map { it.list() }
        assertEquals(want.map { listOf(it[0], it[1], it[2], it[3], it[6]) }, ents.map { listOf(it.day.toString(), it.isin, it.symbol, it.name, it.currency) })
        want.zip(ents).forEach { (w, e) -> listOf(w[4] to e.shares, w[5] to e.perShare, w[7] to e.amount).forEach { (a, b) -> assertEquals(a as Double, b, 1e-9) } }
        assertEquals(golden["unresolved"].list(), unresolved(changes, tickers, snaps))
        val rows = history(ents, dists)
        val wantRows = golden["history"].list().map { it.list() }
        assertEquals(wantRows.map { (it[0] as Double).toInt() }, rows.map { it.year })
        wantRows.zip(rows).forEach { (w, r) -> listOf(w[1] to r.entitled, w[2] to r.receivedGross, w[3] to r.receivedNet).forEach { (a, b) -> assertEquals(a as Double, b, 1e-9) } }
    }

    @Test
    fun theSinglePaymentsMatchTheDesktop() { // #462
        val g = golden["payments"].obj()
        val today = d(g["today"] as String)
        val snaps = g["snapshots"].obj().mapValues { (s, v) ->
            val (name, events, pay) = v.list()
            Snapshot(s, Fundamentals(name = name as String, currency = "EUR"), events.list().map { it.list() }.map { ev(it[0] as String, it[1] as Double) }, dividendPay = (pay as String?)?.let(::d))
        }
        val dists = g["dists"].list().map { it.list() }.map { Distribution(d(it[0] as String), it[1] as String, it[2] as String, it[3] as Double, it[4] as Double, it[5] as Double, it[6] as String) }
        val ents = g["ents"].list().map { it.list() }.map { Entitlement(d(it[0] as String), it[1] as String, it[2] as String, it[3] as String, it[4] as Double, it[5] as Double, it[6] as String) }
        val held = g["held"].list().map { it.list() }.map { (it[0] as String) to (it[1] as Double) }
        fun same(want: Any?, got: List<Payment>, what: String) {
            val rows = want.list().map { it.list() }
            assertEquals(rows.map { listOf(it[0], it[1], it[2], it[5], it[8]) }, got.map { listOf(it.day.toString(), it.key, it.name, it.currency, it.expected) }, what)
            rows.zip(got).forEach { (w, p) -> listOf(w[3] to p.gross, w[4] to p.net, w[6] to p.shares, w[7] to p.perShare).forEach { (a, b) -> near(a, b, "$what ${p.key} ${p.day}") } }
        }
        val paid = receivedPayments(dists, g["tickers"].obj().mapValues { it.value as String }, ents)
        same(g["received"], paid, "received")
        val due = expectedPayments(held, snaps, paid, today)
        same(g["expected"], due, "expected")
        same(g["expected_ex"], expectedPayments(held, snaps, emptyList(), today, byExDate = true), "expected by ex-date")
        val all = paid + due
        for ((year, gross, rows) in g["payers"].list().map { it.list() }) {
            val got = payers(all, (year as Double?)?.toInt(), today, gross as Boolean)
            val want = rows.list().map { it.list() }
            assertEquals(want.map { listOf(it[0], it[1], (it[2] as Double).toInt()) }, got.map { listOf(it.key, it.name, it.count) }, "payers $year")
            want.zip(got).forEach { (w, h) -> listOf(w[3] to h.gross, w[4] to h.net, w[5] to h.expected, w[6] to h.before).forEach { (a, b) -> near(a, b, "payers $year ${h.key}") } }
        }
        for ((year, bars) in g["bars"].list().map { it.list() }) {
            val got = barParts(all, (year as Double?)?.toInt())
            val want = bars.list().map { it.list() }
            assertEquals(want.map { (it[0] as Double).toInt() to it[1].obj().keys.toList() }, got.map { it.first to it.second.keys.toList() }, "bars $year")
            want.zip(got).forEach { (w, b) -> w[1].obj().forEach { (k, v) -> near(v.list()[0], b.second.getValue(k).first, "bar $k"); near(v.list()[1], b.second.getValue(k).second, "bar $k due") } }
        }
        g["before"].list().map { it.list() }.forEach { (y, v) -> near(v, paidBefore(all, (y as Double).toInt(), today), "before $y") }
    }

    @Test
    fun paymentsAreConvertedAtTheirOwnDaysRateAndStayAsTheyAreWithoutOne() {
        val money = Money("EUR", mapOf("USD" to mapOf(d("2024-01-01").epochDay.toLong() to 2.0, d("2024-06-01").epochDay.toLong() to 4.0)))
        fun p(day: String, cur: String) = Payment(d(day), "A", "", 8.0, 4.0, cur, 2.0, 4.0)
        val got = money.payments(listOf(p("2024-02-01", "USD"), p("2024-12-01", "USD"), p("2024-02-01", "XYZ")), d("2024-07-01"))
        assertEquals(listOf(4.0, 2.0, 8.0), got.map { it.gross })
        assertEquals(listOf("EUR", "EUR", "XYZ"), got.map { it.currency })
        assertEquals(2.0, got[0].perShare)
    }

    private val growths by lazy {
        val today = d("2026-11-30")
        mapOf(
            "G" to growth(yearly(2008, (0 until 19).map { 1.07.pow(it) }, "G"), today),
            "CUT" to growth(yearly(2015, listOf(1.0, 1.1, 1.2, 0.0, 1.0, 1.1, 1.2, 1.3, 1.4, 1.5, 1.6), "CUT"), today),
            "SHORT" to growth(yearly(2021, listOf(2.0, 2.1, 2.2, 2.3, 2.4), "SHORT"), today),
        )
    }

    private fun near(want: Any?, got: Double?, what: String) =
        if (want == null) assertNull(got, what) else assertEquals(want as Double, got!!, 1e-9, what)

    @Test
    fun growthMatchesTheDesktop() {
        for ((symbol, w) in golden["growth"].obj()) {
            val g = growths.getValue(symbol)
            val o = w.obj()
            assertEquals(o["dps"].obj().keys.map { it.toInt() }, g.dps.keys.toList(), symbol)
            o["dps"].obj().forEach { (y, v) -> near(v, g.dps[y.toInt()], "$symbol dps $y") }
            o["rates"].obj().forEach { (n, v) -> near(v, g.rates[n.toInt()], "$symbol rate $n") }
            assertEquals(o["yearly"].obj().keys.map { it.toInt() }, g.yearly.keys.toList(), symbol)
            o["yearly"].obj().forEach { (y, v) -> near(v, g.yearly[y.toInt()], "$symbol yearly $y") }
        }
    }

    @Test
    fun theAverageAndTheProjectionMatchTheDesktop() {
        val income = mapOf("G" to 300.0, "CUT" to 100.0, "SHORT" to 50.0, "NONE" to 20.0)
        golden["average"].obj().forEach { (n, v) -> near(v, averageGrowth(growths.values, income, n.toInt()), "average $n") }
        for ((n, w) in golden["projection"].obj()) {
            val (years, assumed) = projection(income, growths, n.toInt(), 5, d("2026-11-30"))
            assertEquals(w.obj()["assumed"].list(), assumed, "assumed $n")
            w.obj()["years"].list().map { it.list() }.zip(years).forEach { (wy, y) ->
                assertEquals((wy[0] as Double).toInt(), y.year)
                near(wy[1], y.total, "total ${y.year} ($n)")
                wy[2].obj().forEach { (s, v) -> near(v, y.bySymbol.getValue(s), "$s ${y.year} ($n)") }
            }
        }
    }

    @Test
    fun theJournalsLiveStockFillsAreADatedSource() {
        // the desktop's test_the_journals_live_stock_fills_are_a_dated_source (#277)
        fun fill(day: String, symbol: String, side: String, amount: Double, mode: String = "live") =
            Fill(0, Day.parse(day)!!.epochDay.toLong() * 86_400_000L + 15 * 3_600_000L, mode, "", "", symbol, side, amount, 0.0, 0.0)
        val fills = listOf(
            fill("2024-03-01", "KO", "buy", 10.0), fill("2024-01-05", "KO", "buy", 5.0), fill("2024-06-01", "KO", "sell", 4.0),
            fill("2024-02-01", "PEP", "buy", 9.0, "paper"), fill("2024-02-01", "BTC/USDT", "buy", 1.0),
        )
        val changes = journalChanges(fills)
        assertEquals(
            listOf(Triple("2024-01-05", "KO", 5.0), Triple("2024-03-01", "KO", 10.0), Triple("2024-06-01", "KO", -4.0)),
            changes.map { Triple(it.day.toString(), it.isin, it.shares) },
        )
        // an import puts a broker's trades into the journal as well: they count once
        val imported = fills.map { it.copy(broker = "scalable") }
        assertEquals(emptyList(), journalChanges(imported, setOf("scalable")))
        assertEquals(3, journalChanges(imported, setOf("traderepublic")).size)
    }
}
