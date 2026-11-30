// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.assertSeries
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BasketTest {
    private val golden = parseJson(readTestResource("backtest/basket.json")).obj()
    private val frames: Map<String, Ohlc> = golden["frames"].obj().mapValues { (_, f) ->
        val c = f.obj()
        Ohlc(c["open"].doubles(), c["high"].doubles(), c["low"].doubles(), c["close"].doubles(), c["time"].doubles(), c["volume"].doubles())
    }

    @Test
    fun everyAllocationAndRebalanceRuleMatchesTheDesktop() {
        for (case in golden["cases"].list().map { it.obj() }) {
            val what = "${case["algo"]} max=${case["max"]} ${case["allocation"]} ${case["rebalance"]}"
            val r = basketBacktest(
                frames, Strategies[case["algo"] as String], Strategies[case["algo"] as String].params.associate { it.name to it.default },
                (case["max"] as Double?)?.toInt(), Allocation.entries.first { it.key == case["allocation"] },
                Rebalance.entries.first { it.key == case["rebalance"] }, fee = 0.001, slippage = 0.0005,
            )
            assertSeries(case["time"].doubles(), r.run.time, "$what time")
            assertSeries(case["returns"].doubles(), r.run.returns, "$what returns", 1e-7)
            case["weights"].list().forEachIndexed { t, row -> assertSeries(row.doubles(), r.run.weights[t], "$what weights[$t]", 1e-7) }
            assertSeries(case["contribution"].doubles(), r.run.contribution, "$what contribution", 1e-6)
            assertSeries(case["bench_returns"].doubles(), r.benchmark.returns, "$what basket", 1e-7)
            assertEquals(case["xirr"] as Double, r.run.xirr, 1e-6, what)
            assertEquals(case["bench_xirr"] as Double, r.benchmark.xirr, 1e-6, what)
            val trades = case["trades"].list().map { it.list() }
            assertEquals(trades.map { listOf(it[0], (it[1] as Double).toInt(), (it[2] as Double).toInt()) }, r.run.trades.map { listOf(it.symbol, it.trade.entry, it.trade.exit) }, what)
            trades.zip(r.run.trades).forEach { (e, a) -> assertEquals(e[3] as Double, a.trade.ret, 1e-7, what) }
            val m = case["metrics"].obj()
            assertEquals(m["sharpe"] as Double, r.run.metrics.sharpe, 1e-6, "$what sharpe")
            assertEquals(m["max_drawdown"] as Double, r.run.metrics.maxDrawdown, 1e-7, "$what drawdown")
            assertEquals(m["avg_positions"] as Double, r.run.avgPositions, 1e-9, "$what positions")
        }
    }

    @Test
    fun contributionsAddUpToTheAccountsProfit() {
        val r = basketBacktest(frames, SmaCross, SmaCross.params.associate { it.name to it.default }, 2, Allocation.Volatility, Rebalance.Month)
        assertEquals(r.run.equity.last() - 10_000.0, r.run.contribution.sum(), 1e-6)
        assertTrue(r.run.weights.all { row -> row.sumOf { abs(it) } <= 1 + 1e-9 }, "no leverage")
        assertTrue(r.run.weights.all { row -> row.count { abs(it) > 1e-9 } <= 2 }, "at most two positions")
    }

    @Test
    fun theCorrelationMatrixIsSymmetricWithOnesOnTheDiagonal() {
        val c = basketBacktest(frames, SmaCross).correlation()
        for (a in c.indices) {
            assertEquals(1.0, c[a][a], 1e-12)
            for (b in c.indices) assertEquals(c[a][b], c[b][a], 1e-12)
        }
    }

    @Test
    fun rebalanceDaysFollowTheCalendar() {
        val day = 86_400.0
        val t = DoubleArray(40) { 1_577_836_800.0 + it * day } // 2020-01-01 (a Wednesday) on
        assertEquals(listOf(5, 12, 19, 26, 33), rebalanceDays(t, Rebalance.Week).withIndex().filter { it.value }.map { it.index }) // Mondays
        assertEquals(listOf(31), rebalanceDays(t, Rebalance.Month).withIndex().filter { it.value }.map { it.index })
        assertTrue(rebalanceDays(t, Rebalance.None).none { it })
        assertEquals(39, rebalanceDays(t, Rebalance.Candle).count { it })
    }

    @Test
    fun legsThatMoveTogetherAreNamedInTheWarning() {
        val c = arrayOf(doubleArrayOf(1.0, 0.82, 0.74, 0.3), doubleArrayOf(0.82, 1.0, 0.79, 0.2), doubleArrayOf(0.74, 0.79, 1.0, 0.1), doubleArrayOf(0.3, 0.2, 0.1, 1.0))
        assertEquals("BTC, ETH and SOL move together (0.74–0.82): the basket is less diversified than it looks.", correlationWarning(listOf("BTC/USDT", "ETH/USDT", "SOL/USDT", "MSFT"), c))
        assertEquals(null, correlationWarning(listOf("A", "B"), arrayOf(doubleArrayOf(1.0, 0.5), doubleArrayOf(0.5, 1.0))))
    }

    @Test
    fun historiesThatDontOverlapSaySo() {
        val a = frames.getValue("A")
        val late = Ohlc(a.open, a.high, a.low, a.close, DoubleArray(a.size) { a.time!![it] + 1e9 }, a.volume)
        assertFailsWith<IllegalArgumentException> { basketBacktest(mapOf("A" to a, "L" to late), SmaCross) }
    }
}
