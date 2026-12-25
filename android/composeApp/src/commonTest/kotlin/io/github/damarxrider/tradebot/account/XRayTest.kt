// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import androidx.compose.ui.graphics.luminance
import io.github.damarxrider.tradebot.data.Fund
import io.github.damarxrider.tradebot.data.FundHolding
import io.github.damarxrider.tradebot.theme.GraphiteColors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The companies inside a made-up portfolio's funds (#421; desktop tests/test_xray.py). */
class XRayTest {
    private fun near(a: Double, b: Double) = assertTrue(abs(a - b) < 1e-9, "$a != $b")

    private fun held(symbol: String, value: Double, kind: String, broker: String = "one") =
        Holding(symbol, 1.0, value, null, DividendInfo(), if (kind == "crypto") AssetClass.Crypto else AssetClass.Stock, broker, kind = kind)

    private fun fund(symbol: String, vararg h: Triple<String, String, Double>) = Fund(symbol, h.map { FundHolding(it.first, it.second, it.third) })

    private val world = fund("WORLD", Triple("AAPL", "Apple Inc", 0.05), Triple("MSFT", "Microsoft Corp", 0.04))
    private val tech = fund("TECH", Triple("AAPL", "Apple Inc.", 0.10), Triple("NVDA", "NVIDIA Corp", 0.08))
    private val energy = fund("OIL", Triple("SHEL.L", "Shell PLC", 0.20))
    private val holdings = listOf(held("WORLD", 1000.0, "etf"), held("TECH", 500.0, "etf"), held("AAPL", 100.0, "stock"))
    private val names = { s: String -> if (s == "AAPL") "Apple Inc." else "" }
    private val made = xray(holdings, mapOf("WORLD" to world, "TECH" to tech), names)

    @Test
    fun aCompanyAddsUpAcrossFundsAndTheDirectHolding() {
        val apple = made.companies.first()
        assertEquals("Apple", apple.name)
        assertEquals(mapOf("WORLD" to 50.0, "TECH" to 50.0, "AAPL" to 100.0), apple.parts)
    }

    @Test
    fun theSeenShareCountsOnlyListedHoldings() = near(made.seen, (200.0 + 40.0 + 40.0) / 1600.0) // Apple, Microsoft, NVIDIA

    @Test
    fun overlapIsTheSumOfTheSmallerWeights() = near(made.overlap("WORLD", "TECH"), 0.05)

    @Test
    fun fundsWithoutACommonCompanyDoNotOverlap() {
        val x = xray(listOf(held("WORLD", 1.0, "etf"), held("OIL", 1.0, "etf")), mapOf("WORLD" to world, "OIL" to energy))
        near(x.overlap("WORLD", "OIL"), 0.0)
        assertEquals(emptyList(), x.shared("WORLD", "OIL"))
    }

    @Test
    fun cryptoAndEmptyPositionsAreLeftOut() {
        val x = xray(holdings + held("BTC", 900.0, "crypto") + held("GONE", 0.0, "stock"), mapOf("WORLD" to world, "TECH" to tech), names)
        near(x.total, 1600.0)
        assertEquals(listOf("WORLD", "TECH", "AAPL"), x.sources.map { it.symbol })
    }

    @Test
    fun theSameFundAtTwoBrokersIsOneSource() {
        val x = xray(listOf(held("WORLD", 600.0, "etf"), held("WORLD", 400.0, "etf", "two")), mapOf("WORLD" to world))
        near(x.sources.single().value, 1000.0)
    }

    @Test
    fun aFailedFundIsMarkedAndAnUnlistedOneIsNot() {
        val x = xray(listOf(held("WORLD", 1.0, "etf"), held("GOLD", 1.0, "etf")), mapOf("WORLD" to null, "GOLD" to Fund("GOLD", emptyList())))
        assertEquals(mapOf("WORLD" to true, "GOLD" to false), x.sources.associate { it.symbol to it.failed })
        near(x.seen, 0.0)
    }

    @Test
    fun anEmptyPortfolioHasNothingToSee() {
        val x = xray(emptyList(), emptyMap())
        near(x.seen, 0.0)
        assertNull(x.closestPair())
        assertEquals(0, flowPlan(x, 100f, 10f, 10f, 2f).right.size)
    }

    @Test
    fun theClosestPairSharesTheMost() {
        val x = xray(
            listOf(held("OIL", 900.0, "etf"), held("WORLD", 500.0, "etf"), held("TECH", 100.0, "etf")),
            mapOf("OIL" to energy, "WORLD" to world, "TECH" to tech),
        )
        assertEquals("WORLD" to "TECH", x.closestPair())
    }

    @Test
    fun namesOfOneCompanyMeet() {
        assertEquals(companyKey("Apple Inc"), companyKey("Apple Inc."))
        assertEquals(companyKey("Alphabet Inc Class A"), companyKey("Alphabet Inc. Class C"))
        assertEquals("Eli Lilly", shortCompanyName("Eli Lilly and Co"))
        assertEquals("Coca-Cola", shortCompanyName("The Coca-Cola Company"))
    }

    @Test
    fun namesOfDifferentCompaniesStayApart() {
        assertNotEquals(companyKey("Bank of America Corp"), companyKey("Bank of Nova Scotia"))
        assertEquals("Thermo Fisher Scientific", shortCompanyName("Thermo Fisher Scientific Inc"))
        assertEquals("Company", shortCompanyName("Company")) // never shortened to nothing
    }

    @Test
    fun ribbonsCarryAllTheMoneyAndFitTheirBars() {
        val p = flowPlan(made, 400f, 30f, 20f, 6f)
        near(p.ribbons.sumOf { it.value }, 1600.0)
        near(p.right.sumOf { it.value }, 1600.0)
        p.left.forEachIndexed { i, n -> assertTrue(abs(p.ribbons.filter { it.from == i }.sumOf { it.thickness.toDouble() } - n.bar) < 0.01) }
        assertEquals("Unknown", p.right.last().name)
        assertTrue(p.right.last().faint)
    }

    @Test
    fun rowsNeverMeetAndStayInsideThePlan() {
        val p = flowPlan(made, 400f, 30f, 20f, 6f)
        for (side in listOf(p.left, p.right)) {
            side.zipWithNext { a, b -> assertTrue(b.top >= a.top + a.row + 5.9f) }
            assertTrue(side.last().let { it.top + it.row } <= p.height + 0.1f)
        }
    }

    @Test
    fun aPlanTooLowForItsLabelsGrows() = assertTrue(flowPlan(made, 10f, 30f, 20f, 6f).height > 100f) // three rows of 30 and gaps

    @Test
    fun manyHoldingsShareOneRow() {
        val x = xray((1..9).map { held("S$it", 100.0 - it, "stock") }, emptyMap())
        val p = flowPlan(x, 400f, 30f, 20f, 6f)
        assertEquals(listOf("S1", "S2", "S3", "S4", "S5", "4 smaller"), p.left.map { it.name })
        assertEquals("1 other", p.right.last().name)
    }

    @Test
    fun overlapInkIsReadableAtEveryStrength() {
        for (s in listOf(0.0, 0.05, 0.3, 0.6, 1.0)) {
            val (fill, ink) = overlapColours(GraphiteColors, s)
            val (a, b) = fill.luminance() to ink.luminance()
            assertTrue((max(a, b) + 0.05) / (min(a, b) + 0.05) >= 4.5, "share $s")
        }
    }
}
