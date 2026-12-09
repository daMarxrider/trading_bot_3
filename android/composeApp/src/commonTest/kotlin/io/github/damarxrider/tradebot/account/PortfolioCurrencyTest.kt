// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.Day
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The portfolio currency (#347; desktop tests/test_portfolio_prices.py and test_dividends.py). */
class PortfolioCurrencyTest {
    private val millis = 86_400_000L
    private fun dayMillis(day: Int, month: Int = 1) = Day(2025, month, day).epochDay * millis + 12 * 3_600_000L
    private fun flat(value: Double, days: Int = 40): Closes = (0 until days).map { Day(2024, 12, 1).plusDays(it).epochDay * millis to value }
    private fun near(a: Double?, b: Double) = assertTrue(a != null && abs(a - b) < 1e-9, "$a != $b")

    /** Yahoo's `USD<code>=X`: units of the code per dollar. */
    private fun usdRules(vararg perDollar: Pair<String, Double>, currencyOf: String = "JPY") =
        PriceRules(currencyOf = { currencyOf }, fx = { unit -> perDollar.toMap()[unit]?.let { flat(it) } }, base = "USD")

    @Test
    fun everythingIsConvertedIntoTheChosenCurrency() = kotlinx.coroutines.test.runTest {
        val rules = usdRules("EUR" to 0.8, "JPY" to 150.0)
        val close = rules.apply("XYZ.T", flat(3000.0, 5), { null })!!
        close.forEach { near(it.second, 20.0) } // yen close in dollars
        val f = rules.fills(listOf(Fill(0, dayMillis(2), "live", "scalable", "", "XYZ.T", "buy", 1.0, 16.0, 0.8))).single()
        near(f.price, 20.0) // booked in euros, now dollars
        near(f.fee, 1.0)
        near(rules.cash(listOf(CashEntry(dayMillis(2), 80.0, true)))!!.single().amount, 100.0)
        near(rules.amount(4.0, "USDT"), 4.0)
        assertEquals("EUR", rules.bookedIn("wallet:ETH"))
        assertEquals("EUR", rules.quoteOf("wallet:ETH"))
    }

    @Test
    fun aPairAndItsFillsAreConvertedFromItsQuote() = kotlinx.coroutines.test.runTest {
        val rules = PriceRules(currencyOf = { error("asked for the currency of $it") }, fx = { if (it == "USD") flat(1.25) else null })
        rules.apply("BTC/USDT", flat(60000.0, 5), { null })!!.forEach { near(it.second, 48000.0) }
        near(rules.fills(listOf(Fill(0, dayMillis(2), "live", "binance", "", "BTC/USDT", "buy", 1.0, 60000.0, 0.0))).single().price, 48000.0)
    }

    @Test
    fun anAmountWithoutARateIsNotGuessed() = kotlinx.coroutines.test.runTest {
        val rules = PriceRules(base = "USD")
        assertNull(rules.amount(10.0, "EUR"))
        val f = Fill(0, dayMillis(2), "live", "scalable", "", "X", "buy", 1.0, 10.0, 0.0)
        assertSame(f, rules.fills(listOf(f)).single())
        assertTrue("no exchange rate" in rules.notes.getValue("X"))
    }

    @Test
    fun dividendsAndSalesAreConvertedAtTheirOwnDates() {
        // EUR per dollar: 0.5 from January, 0.8 from June
        val rate = mapOf(Day(2025, 1, 1).epochDay to 0.5, Day(2025, 6, 1).epochDay to 0.8)
        val money = Money("USD", mapOf("EUR" to rate))
        val paid = money.distributions(listOf(Distribution(Day(2025, 2, 1), "IE0001", "Fund", 8.0, 2.0, 0.0, "EUR"))).single()
        assertEquals(Triple(16.0, 4.0, "USD"), Triple(paid.paid, paid.tax, paid.currency)) // February's rate
        val ent = money.entitlements(listOf(Entitlement(Day(2025, 7, 1), "IE0001", "F", "Fund", 10.0, 0.8, "EUR"))).single()
        near(ent.amount, 10.0) // July's rate
        val soon = money.upcoming(listOf(Upcoming("F", 10.0, "EUR", NextDividend(Day(2025, 8, 1), null, 0.4, true)))).single()
        near(soon.amount, 5.0)
        assertNull(money.upcoming(listOf(Upcoming("G", 5.0, "EUR", NextDividend(Day(2025, 8, 1), null, null, true)))).single().amount)
        val yen = Distribution(Day(2025, 2, 1), "JP0001", "Yen Co", 100.0, 0.0, 0.0, "JPY")
        assertSame(yen, money.distributions(listOf(yen)).single()) // no rate: as booked
        val sale = money.realisations(listOf(Realisation(Day(2025, 2, 1), "IE0001", "Fund", 1.0, 40.0, 30.0))).single()
        assertEquals(80.0 to 60.0, sale.proceeds to sale.cost)
    }
}
