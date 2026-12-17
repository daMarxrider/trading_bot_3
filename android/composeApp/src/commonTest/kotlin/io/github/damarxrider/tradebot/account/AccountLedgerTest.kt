// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.pickByHistory
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The cash account and price fallbacks of the performance page (#309), on made-up data: the same cases as the desktop's tests/test_portfolio_account.py. */
class AccountLedgerTest {
    private val header = "date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;currency\n"
    private val millis = 86_400_000L

    private fun export(vararg lines: String) = parseScalable(header + lines.joinToString("\n") + "\n")

    private fun row(day: Int, kind: String, isin: String = "", shares: String = "", price: String = "", amount: String = "", fee: String = "0,00", tax: String = "0,00", status: String = "Executed"): String {
        val asset = if (isin.isNotEmpty() && kind in setOf("Buy", "Sell", "Security transfer", "Corporate action")) "Security" else "Cash"
        return "2025-01-${day.toString().padStart(2, '0')};10:00:00;$status;r$day;Some name;$asset;$kind;$isin;$shares;$price;$amount;$fee;$tax;EUR"
    }

    private fun dayMillis(day: Int) = Day(2025, 1, day).epochDay * millis + 12 * 3_600_000L

    private fun closes(vararg values: Double, from: Int = 1): Closes = values.mapIndexed { i, v -> dayMillis(from + i) to v }

    private fun fill(day: Int, sym: String, side: String, amount: Double, price: Double) = Fill(0, dayMillis(day), "live", "", "", sym, side, amount, price, 0.0)

    @Test
    fun aThinListingIsValuedAtItsTradePriceNotZeroUntilItsFirstClose() {
        val fills = listOf(fill(1, "THIN", "buy", 10.0, 100.0), fill(3, "THIN", "buy", 10.0, 100.0))
        val thin: Closes = listOf(dayMillis(10) to 100.0)
        val p = performance(fills, mapOf("THIN" to thin))!!
        assertEquals(1000.0, p.history.total.first(), 1e-9)
        assertEquals(1000.0, p.history.total.min(), 1e-9, "no dip")
        assertTrue(p.twr.all { abs(it) < 1e-9 }, "and no jump")
    }

    @Test
    fun aSymbolWithoutAnyPriceDataIsKeptAtItsLastTradePriceAndNamed() {
        val fills = listOf(fill(1, "NONE", "buy", 2.0, 50.0), fill(1, "A", "buy", 1.0, 100.0))
        val p = performance(fills, mapOf("A" to closes(100.0, 100.0, 100.0)))!!
        assertEquals(200.0, p.history.total.last(), 1e-9)
        assertEquals(listOf("NONE"), p.summary.tradePriced)
    }

    @Test
    fun aCloseOlderThanTheTradePriceDoesNotWin() {
        val fills = listOf(fill(1, "A", "buy", 1.0, 100.0), fill(8, "A", "buy", 1.0, 200.0))
        val p = performance(fills, mapOf("A" to closes(100.0, 100.0)))!!
        assertEquals(400.0, p.history.bySymbol.getValue("A").last(), 1e-9)
        assertTrue("A" in p.summary.tradePriced && "A" in p.summary.stale)
    }

    @Test
    fun aSaleKeptAsCashLeavesTheValueUnchanged() {
        val rows = export(
            row(1, "Deposit", amount = "1.000,00"),
            row(1, "Buy", "DE0000000001", "10", "100,00", "-1.000,00"),
            row(3, "Sell", "DE0000000001", "5", "100,00", "500,00"),
        )
        val a = accountInputs(ledgerEvents(rows), mapOf("DE0000000001" to "AAA"))
        val p = performance(a.fills, mapOf("AAA" to closes(100.0, 100.0, 100.0, 100.0, 100.0)), moves = a.moves, cash = a.cash)!!
        assertTrue(p.history.total.all { abs(it - 1000.0) < 1e-6 })
        assertEquals(500.0, p.history.cash!!.last(), 1e-9)
        assertEquals(1000.0, p.summary.invested, 1e-9, "the sale is not a withdrawal")
        assertTrue(p.twr.all { abs(it) < 1e-9 })
    }

    @Test
    fun depositsAndWithdrawalsAreTheOnlyFlows() {
        val rows = export(
            row(1, "Deposit", amount = "1.000,00"),
            row(1, "Buy", "DE0000000001", "10", "100,00", "-1.000,00"),
            row(2, "Deposit", amount = "500,00"),
            row(4, "Withdrawal", amount = "-200,00"),
        )
        val a = accountInputs(ledgerEvents(rows), mapOf("DE0000000001" to "AAA"))
        val p = performance(a.fills, mapOf("AAA" to closes(100.0, 100.0, 110.0, 110.0)), moves = a.moves, cash = a.cash)!!
        assertEquals(1300.0, p.summary.invested, 1e-9)
        assertEquals(1400.0, p.summary.value, 1e-9)
        assertEquals(100.0, p.summary.profit, 1e-9)
        assertEquals(1600.0 / 1500 - 1, p.twr.last(), 1e-9)
    }

    @Test
    fun theCashBalanceReconcilesWithFeesTaxesDistributionsAndInterest() {
        val rows = export(
            row(1, "Deposit", amount = "2.000,00"),
            row(2, "Buy", "DE0000000001", "10", "100,00", "-1.000,00", fee = "1,00"),
            row(3, "Sell", "DE0000000001", "4", "110,00", "440,00", fee = "1,00", tax = "5,00"),
            row(4, "Distribution", "DE0000000001", amount = "12,00", tax = "3,00"),
            row(5, "Interest", amount = "1,00", tax = "0,25"),
            row(6, "Taxes", amount = "-2,50"),
            row(7, "Fee", amount = "-4,99"),
            row(8, "Reinvestment_Distribution", "DE0000000001", "0,1", "100,00", "-10,00"),
            row(9, "Buy", "DE0000000001", "0", "0,00", "0,00", status = "Cancelled"),
        )
        assertEquals(2000 - 1001 + 434 + 12 + 0.75 - 2.5 - 4.99 - 10, ledgerEvents(rows).sumOf { it.cash }, 1e-9)
    }

    @Test
    fun aCustodyTransferOutAndBackInLeavesThePositionAlone() {
        val rows = export(
            row(1, "Deposit", amount = "1.000,00"),
            row(1, "Buy", "DE0000000001", "10", "100,00", "-1.000,00"),
            row(5, "Security transfer", "DE0000000001", "-10", "100,00", "1.000,00"),
            row(6, "Security transfer", "DE0000000001", "10", "100,00", "1.000,00"),
        )
        val events = ledgerEvents(rows)
        assertEquals(listOf("deposit", "buy"), events.map { it.kind }, "the pair cancels: no move, no flow, no cash")
        val a = accountInputs(events, mapOf("DE0000000001" to "AAA"))
        val p = performance(a.fills, mapOf("AAA" to closes(*DoubleArray(8) { 100.0 })), moves = a.moves, cash = a.cash)!!
        assertEquals(1000.0, p.history.total.min(), 1e-9, "not a day at zero")
    }

    @Test
    fun anUnpairedTransferInIsMoneyInKindAndACorporateActionAPlainMove() {
        val rows = export(
            row(2, "Security transfer", "DE0000000001", "4", "50,00", "200,00"),
            row(3, "Corporate action", "DE0000000002", "-4", "0,00", "0,00"),
            row(3, "Corporate action", "DE0000000003", "4", "0,00", "0,00"),
        )
        val ev = ledgerEvents(rows)
        val kinds = ev.map { Triple(it.kind, it.isin, it.cash) }
        assertTrue(Triple("deposit", "", 200.0) in kinds && Triple("buy", "DE0000000001", -200.0) in kinds)
        assertTrue(Triple("move", "DE0000000002", 0.0) in kinds && Triple("move", "DE0000000003", 0.0) in kinds)
        val a = accountInputs(ev, mapOf("DE0000000001" to "AAA"))
        assertEquals(listOf("DE0000000002", "DE0000000003"), a.moves.map { it.symbol }, "an ISIN without a ticker is its own symbol")
    }

    @Test
    fun aCorporateActionMovesTheQuantityWithoutCashOrFlow() {
        val fills = listOf(fill(1, "OLD", "buy", 4.0, 100.0))
        val moves = listOf(Move(dayMillis(3), "OLD", -4.0), Move(dayMillis(3), "NEW", 4.0))
        val cash = listOf(CashEntry(dayMillis(1) - 3_600_000L, 400.0, true), CashEntry(dayMillis(1), -400.0, false))
        val p = performance(fills, mapOf("OLD" to closes(100.0, 100.0), "NEW" to closes(100.0, 100.0, 100.0, 100.0, 100.0)), moves = moves, cash = cash)!!
        assertEquals(400.0, p.history.total.last(), 1e-9)
        assertEquals(0.0, p.history.bySymbol.getValue("OLD").last(), 1e-9)
        assertEquals(400.0, p.history.bySymbol.getValue("NEW").last(), 1e-9)
        assertEquals(400.0, p.summary.invested, 1e-9)
    }

    @Test
    fun withoutAnExportTheFlowsAreTheTradesAsBefore() {
        val p = performance(listOf(fill(1, "A", "buy", 1.0, 100.0)), mapOf("A" to closes(100.0, 110.0)))!!
        assertEquals(100.0, p.summary.invested, 1e-9)
        assertNull(p.summary.cash)
    }

    @Test
    fun theLedgerSurvivesStorage() {
        val ev = ledgerEvents(export(row(1, "Deposit", amount = "10,00"), row(2, "Buy", "DE0000000001", "1", "5,00", "-5,00", fee = "0,50")))
        assertEquals(ev, readLedger(writeLedger(ev)))
        assertEquals(emptyList(), readLedger("not json"))
    }

    @Test
    fun theListingWithTheHistoryWinsOverAThinOneWithAQuote() {
        val d = { y: Int, m: Int, day: Int -> Day(y, m, day).epochDay }
        val spans = mapOf(
            "ETP.DE" to (d(2023, 1, 2) to d(2025, 6, 2)), "ETP.MU" to (d(2025, 6, 2) to d(2025, 6, 2)),
            "NEW.DE" to (d(2025, 5, 1) to d(2025, 6, 2)), "NEW.F" to (d(2022, 1, 3) to d(2025, 6, 2)),
            "OLD.DE" to (d(2020, 1, 2) to d(2024, 1, 5)), "OLD.F" to (d(2020, 1, 2) to d(2025, 6, 2)),
        )
        assertEquals("ETP.DE", pickByHistory(listOf("ETP.MU", "ETP.DE"), d(2024, 3, 1), spans), "the quote alone does not make a listing")
        assertEquals("NEW.F", pickByHistory(listOf("NEW.DE", "NEW.F"), d(2024, 3, 1), spans), "Xetra starts after the first trade, Frankfurt covers it")
        assertEquals("OLD.F", pickByHistory(listOf("OLD.DE", "OLD.F"), d(2021, 3, 1), spans), "Xetra stopped in 2024: the current listing")
        assertEquals("ETP.MU", pickByHistory(listOf("ETP.MU"), d(2024, 1, 1), spans), "better than none")
        assertNull(pickByHistory(listOf("X.DE"), d(2024, 1, 1), spans))
    }

    // -- prices and their quality -------------------------------------------------------------------------------

    @Test
    fun penceArePoundsAndPoundsAreEuros() = kotlinx.coroutines.test.runTest {
        val pence = closes(1000.0, 1000.0)
        assertEquals(listOf(12.5, 12.5), toBase(pence, "GBp", closes(0.8, 0.8))!!.map { it.second })
        assertEquals(listOf(80.0), toBase(closes(100.0), "USD", closes(1.25))!!.map { it.second })
        assertNull(toBase(closes(100.0), "USD"), "no rate: not guessed")
        assertEquals(listOf(5.0), toBase(closes(5.0), "EUR")!!.map { it.second })
    }

    @Test
    fun aProductNamesItsCoinOnlyWhenUnambiguous() {
        assertEquals("BTC/EUR", underlyingCoin("CoinShares Physical Bitcoin"))
        assertEquals("ETH/EUR", underlyingCoin("21Shares Ethereum ETP"))
        assertNull(underlyingCoin("Physical Bitcoin and Ethereum ETP"))
        assertNull(underlyingCoin("Crypto Basket Index ETP"))
        assertNull(underlyingCoin("Bitcoin Miners ETF"))
        assertNull(underlyingCoin("Bitcoin Corp"))
    }

    @Test
    fun theEntitlementFollowsTheSlowDecayOfTheFee() {
        val days = 120
        val coin: Closes = (0 until days).map { dayMillis(1) + it * millis to 20000.0 + 50 * it }
        val truth = { i: Int -> 0.001 * (1 - 0.0005 * i) }
        val product: Closes = (0 until days).filter { it % 7 < 5 }.map { coin[it].first to coin[it].second * truth(it) }
        val ent = entitlementSeries(product, coin)
        assertEquals(days, ent.size)
        assertEquals(truth(days - 1), ent.values.last(), truth(days - 1) * 0.02)
        assertTrue(ent.values.last() < ent.values.toList()[40], "dated: it falls with the fee")
    }

    @Test
    fun theCoinPricesTheNightsAndTheEarlyDaysOfAProduct() {
        val coin = closes(100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 110.0)
        val prod = (closes(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.1)).filterIndexed { i, _ -> i != 7 && i != 8 }
        val by = priceByCoin(prod, coin)!!
        assertEquals(10, by.size, "every day of the coin")
        assertEquals(1.0, by[8].second, 1e-9)
        assertEquals(1.1, by[9].second, 1e-9)
        assertNull(priceByCoin(closes(1.0, 1.0), coin), "too little overlap")
    }

    @Test
    fun theSettingOffKeepsTheOwnPriceAndOnPricesByCoin() = kotlinx.coroutines.test.runTest {
        val coin = closes(*DoubleArray(10) { 100.0 })
        val prod = closes(*DoubleArray(5) { 1.0 })
        val names = mapOf("ETP" to "Some Physical Bitcoin ETP", "MIX" to "Physical Bitcoin Ethereum ETP")
        val off = PriceRules(names = names)
        assertEquals(5, off.apply("ETP", prod) { coin }!!.size)
        assertTrue(off.notes.isEmpty())
        val on = PriceRules(names = names, byCoin = true)
        assertEquals(10, on.apply("ETP", prod) { coin }!!.size)
        assertEquals("priced by BTC/EUR x entitlement", on.notes["ETP"])
        on.apply("MIX", prod) { coin }
        assertEquals("own price: its underlying is not unambiguous", on.notes["MIX"])
        on.apply("ETP", prod) { null }
        assertEquals("own price: no BTC/EUR history", on.notes["ETP"])
    }

    @Test
    fun aQuoteInACurrencyWithoutARateIsNotUsed() = kotlinx.coroutines.test.runTest {
        val rules = PriceRules(currencyOf = { "USD" })
        assertNull(rules.apply("X", closes(1.0, 2.0)) { null })
        assertTrue("USD" in rules.notes.getValue("X"))
    }

    @Test
    fun theQualityCheckNamesEachKindOfProblem() {
        val fills = listOf(fill(2, "OK", "buy", 1.0, 100.0), fill(2, "LATE", "buy", 1.0, 100.0), fill(2, "PENCE", "buy", 1.0, 5.0), fill(2, "NONE", "buy", 1.0, 10.0), fill(2, "GAP", "buy", 1.0, 100.0))
        val gap: Closes = (closes(100.0, 100.0, 100.0) + closes(100.0, 100.0, 100.0, from = 24))
        val closes = mapOf(
            "OK" to closes(*DoubleArray(30) { 100.0 }), "LATE" to closes(*DoubleArray(5) { 100.0 }, from = 20),
            "PENCE" to closes(*DoubleArray(30) { 500.0 }), "GAP" to gap,
        )
        val res = checkPrices(fills, closes, Day(2025, 1, 30).epochDay, mapOf("PENCE" to "GBp")).associateBy { it.symbol }
        assertTrue(res.getValue("OK").ok)
        assertTrue(res.getValue("LATE").issues.any { "starts 2025-01-20" in it })
        assertTrue(res.getValue("PENCE").issues.any { "off that day's close" in it } && res.getValue("PENCE").deviation!! > 0.9)
        assertTrue(res.getValue("PENCE").issues.any { "quoted in GBp" in it })
        assertTrue(res.getValue("NONE").issues.any { "no price history" in it })
        assertTrue(res.getValue("GAP").issues.any { "gap of 21 days" in it })
        assertTrue(res.getValue("GAP").issues.none { "stale" in it })
        assertNotNull(checkPrices(fills, closes, Day(2025, 1, 30).epochDay).last().takeIf { it.ok }, "problems come first")
    }

    @Test
    fun cashIsPartOfTheValueAndTheAllocation() {
        val h = Holding("AAA", 1.0, 300.0, null, DividendInfo(), AssetClass.Stock)
        val pf = PortfolioSummary(listOf(h), 100.0)
        assertEquals(400.0, pf.totalValue, 1e-9)
        assertEquals(0.25, pf.allocation().toMap().getValue(CASH), 1e-9)
        assertEquals(0.25, pf.allocation(true).toMap().getValue("cash"), 1e-9)
        assertEquals(300.0, PortfolioSummary(listOf(h)).totalValue, 1e-9, "no export: as before")
    }

    /** Closes scaled down by half until day 20, then at the real level: a history the provider adjusted without a split on record. */
    private fun recapitalised(): Closes = closes(*DoubleArray(30) { i -> if (i < 19) 5.0 + 0.01 * i else 10.0 + 0.01 * i })

    @Test
    fun aHistoryAdjustedByTheProviderIsMadeContinuousWithTheFills() {
        val close = recapitalised()
        val (out, note) = rebaseToFills(close, listOf(fill(3, "X", "buy", 1.0, 10.1), fill(5, "X", "buy", 1.0, 10.0), fill(25, "X", "sell", 1.0, 10.25)))
        assertEquals(10.0, out.first().second, 0.1)
        assertEquals(close.last().second, out.last().second, 1e-9, "the latest run is the reference")
        assertNotNull(note)
        assertTrue("2025-01-20" in note)
    }

    @Test
    fun fillsOffTheCloseWithoutABreakInTheClosesChangeNothing() {
        val close = closes(*DoubleArray(30) { 10.0 + 0.01 * it })
        val (out, note) = rebaseToFills(close, listOf(fill(3, "X", "buy", 1.0, 13.0), fill(25, "X", "sell", 1.0, 10.25)))
        assertNull(note)
        assertEquals(close, out)
    }

    @Test
    fun aBreakAgainstTheDirectionOfTheFillsIsNotUsed() {
        val close = closes(*DoubleArray(30) { if (it < 19) 10.0 else 5.0 })
        assertNull(rebaseToFills(close, listOf(fill(3, "X", "buy", 1.0, 20.0), fill(25, "X", "sell", 1.0, 5.0))).second)
    }

    @Test
    fun oneFillFarOffTheCloseBetweenFillsThatAgreeIsNoBreak() {
        // #387: the closes double on day 20 and the fills before and after sit on them; one fill in between at ten times the
        // close (a booking at a nominal or wrong price) must not rescale the history before the step
        val close = closes(*DoubleArray(30) { if (it < 19) 10.0 else 20.0 })
        val (out, note) = rebaseToFills(close, listOf(fill(3, "X", "buy", 1.0, 10.0), fill(10, "X", "buy", 1.0, 100.0), fill(25, "X", "sell", 1.0, 20.0)))
        assertNull(note)
        assertEquals(close, out)
    }

    /** Closes at half the real level until day 20 (a provider-adjusted history). */
    private fun halved(): Closes = closes(*DoubleArray(30) { if (it < 19) 5.0 else 10.0 })

    @Test
    fun aLoneFillFarOutsideBothNeighboursIsNoBreakEvenWhenTheyDiffer() {
        // #387, the real shape: buy at 2x the adjusted close, rights booked at ~1 % of it, sell on it: the rebase is x2, not the cents'
        val note = rebaseToFills(halved(), listOf(fill(3, "X", "buy", 1.0, 10.0), fill(10, "X", "sell", 1.0, 0.0375), fill(25, "X", "sell", 1.0, 10.0))).second
        assertNotNull(note)
        assertTrue("x2.0 " in note, note)
    }

    @Test
    fun aLoneLastFillFarOffIsNoBreak() {
        val close = halved()
        val (out, note) = rebaseToFills(close, listOf(fill(3, "X", "buy", 1.0, 10.0), fill(5, "X", "buy", 1.0, 10.0), fill(25, "X", "sell", 1.0, 0.075)))
        assertNull(note)
        assertEquals(close, out)
    }

    @Test
    fun aLoneFillBetweenItsNeighboursIsARealStep() {
        // two measures: a quarter, then half, then the real level; the middle fill is alone but lies between the others
        val close = closes(*DoubleArray(30) { if (it < 9) 2.5 else if (it < 19) 5.0 else 10.0 })
        val (out, note) = rebaseToFills(close, listOf(fill(3, "X", "buy", 1.0, 10.0), fill(15, "X", "buy", 1.0, 10.0), fill(25, "X", "sell", 1.0, 10.0)))
        assertNotNull(note)
        assertEquals(2, Regex("x2\\.0 ").findAll(note).count(), note)
        assertEquals(10.0, out.first().second, 1e-9)
    }

    @Test
    fun oneEarlyBuyAgainstAHistoryScaledSixTimesIsRebased() {
        // a real provider adjustment beyond 5x with one buy before it: the buy is no outlier (#387)
        val close = closes(*DoubleArray(30) { if (it < 19) 10.0 / 6 else 10.0 })
        val (out, note) = rebaseToFills(close, listOf(fill(3, "X", "buy", 1.0, 10.0), fill(25, "X", "sell", 1.0, 10.0)))
        assertNotNull(note)
        assertTrue("x6.0 " in note, note)
        assertEquals(10.0, out.first().second, 1e-9)
    }
}
