// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.assertSeries
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Direction, sizing, margin, the earnings blackout and event-flat rule against the desktop (backtest/golden.json). */
class TradeOptionsTest {
    private val golden = parseJson(readTestResource("backtest/golden.json")).obj()
    private val fee = golden["fee"] as Double
    private val slippage = golden["slippage"] as Double
    private val capital = golden["capital"] as Double
    private val o: Ohlc = golden["candles"].obj().let { c ->
        Ohlc(c["open"].doubles(), c["high"].doubles(), c["low"].doubles(), c["close"].doubles(), c["time"].doubles(), c["volume"].doubles())
    }
    private val masks = golden["masks"].obj()

    @Test
    fun everyOptionCaseMatchesTheDesktop() {
        val cases = golden["options"].list().map { it.obj() }
        assertTrue(cases.size >= 14)
        for (case in cases) {
            val name = case["name"] as String
            val strategy = Strategies.find(name)!!
            val params = case["params"].obj().mapValues { it.value as Double }
            val direction = Direction.entries.first { it.key == case["direction"] }
            val sizing = SizingModel.of(case["sizing"] as String?)
            val m = case["margin"]?.obj()
            val margin = m?.let { Margin((it["leverage"] as Double?) ?: 1.0, (it["maintenance"] as Double?) ?: 0.005, (it["borrow"] as Double?) ?: 0.0, (it["funding"] as Double?) ?: 0.0) }
            val options = TradeOptions(
                direction, sizing, case["sizing_params"].obj().mapValues { it.value as Double }, margin,
                earningsDays = if (case["blackout"] == true) (masks["days"] as Double).toInt() else 0,
                earnings = masks["earnings"].list().map { Day.parse(it as String)!! },
                flatHours = if (case["flat"] == true) masks["hours"] as Double else 0.0,
                events = masks["events"].list().map { (it as Double).toLong() },
            )
            val what = "$name ${case["direction"]} ${case["sizing"]} ${case["margin"]} blackout=${case["blackout"]} flat=${case["flat"]}"
            val res = backtest(o, strategy, params, options, fee, capital, slippage)
            assertSeries(case["positions"].doubles(), res.positions, "$what positions", 1e-12)
            assertSeries(case["returns"].doubles(), res.returns, "$what returns", 1e-10)
            assertSeries(case["equity"].doubles(), res.equity, "$what equity", 1e-8)
            val trades = case["trades"].list().map { it.obj() }
            assertEquals(trades.map { Triple((it["entry"] as Double).toInt(), (it["exit"] as Double).toInt(), it["long"]) }, res.trades.map { Triple(it.entry, it.exit, it.long) }, "$what trades")
            val liq: List<Any?>? = case["liquidations"]?.list()
            if (liq == null) assertTrue(res.liquidations == null, "$what liquidations") else assertEquals<List<Any?>?>(liq, res.liquidations?.toList(), "$what liquidations")
        }
    }

    @Test
    fun theMasksMatchTheDesktop() {
        val time = o.time!!
        assertEquals(masks["blackout"].list(), blackoutMask(time, masks["earnings"].list().map { Day.parse(it as String)!! }, 5).toList())
        assertEquals(masks["flat"].list(), flatMask(time, masks["events"].list().map { (it as Double).toLong() }, 30.0).toList())
    }

    @Test
    fun theBlackoutBlocksEntriesButKeepsAnOpenPosition() {
        val pos = doubleArrayOf(0.0, 1.0, 1.0, 0.0, 1.0, -1.0, -1.0)
        val block = booleanArrayOf(false, false, true, false, true, true, false)
        assertEquals(listOf(0.0, 1.0, 1.0, 0.0, 0.0, 0.0, -1.0), applyBlackout(pos, block).toList())
    }

    @Test
    fun marginSettingsAreCheckedAsOnTheDesktop() {
        assertFailsWith<IllegalArgumentException> { Margin(leverage = 200.0) }
        assertFailsWith<IllegalArgumentException> { Margin(leverage = 10.0, maintenance = 0.2) }
        assertFailsWith<IllegalArgumentException> { Margin(borrow = -0.01) }
        assertTrue(Margin().plain)
        assertTrue(needsMargin(doubleArrayOf(0.0, -0.5), null))
    }
}
