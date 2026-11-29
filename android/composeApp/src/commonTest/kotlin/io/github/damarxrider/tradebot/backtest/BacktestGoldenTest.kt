// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.assertSeries
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.test.Test
import kotlin.test.assertEquals

/** Every built-in strategy and both baselines against the desktop backtester (`android/tools/backtest_goldens.py`). */
class BacktestGoldenTest {
    private val golden = parseJson(readTestResource("backtest/golden.json")).obj()
    private val fee = golden["fee"] as Double
    private val slippage = golden["slippage"] as Double
    private val capital = golden["capital"] as Double
    private val o: Ohlc = golden["candles"].obj().let { c ->
        Ohlc(c["open"].doubles(), c["high"].doubles(), c["low"].doubles(), c["close"].doubles(), c["time"].doubles(), c["volume"].doubles())
    }

    private fun number(v: Any?): Double = when (v) {
        null -> Double.NaN
        "inf" -> Double.POSITIVE_INFINITY
        "-inf" -> Double.NEGATIVE_INFINITY
        else -> v as Double
    }

    private fun check(want: Map<String, Any?>, got: BacktestResult, what: String) {
        assertSeries(want["positions"].doubles(), got.positions, "$what positions", 0.0)
        assertSeries(want["returns"].doubles(), got.returns, "$what returns", 1e-10)
        assertSeries(want["equity"].doubles(), got.equity, "$what equity", 1e-9)
        val trades = want["trades"].list().map { it.obj() }
        assertEquals(trades.map { (it["entry"] as Double).toInt() to (it["exit"] as Double).toInt() }, got.trades.map { it.entry to it.exit }, "$what trades")
        assertSeries(trades.map { it["return"] as Double }.toDoubleArray(), got.trades.map { it.ret }.toDoubleArray(), "$what trade returns", 1e-9)
        val m = want["metrics"].obj()
        val g = got.metrics
        val keys = listOf("total_return", "cagr", "sharpe", "sortino", "max_drawdown", "trades", "win_rate", "profit_factor", "exposure")
        val mine = doubleArrayOf(g.totalReturn, g.cagr, g.sharpe, g.sortino, g.maxDrawdown, g.trades.toDouble(), g.winRate, g.profitFactor, g.exposure)
        keys.forEachIndexed { i, k ->
            val w = number(m[k])
            if (w.isInfinite() || mine[i].isInfinite()) assertEquals(w, mine[i], "$what $k") else assertSeries(doubleArrayOf(w), doubleArrayOf(mine[i]), "$what $k", 1e-9)
        }
        assertSeries(doubleArrayOf(number(want["xirr"])), doubleArrayOf(got.xirr), "$what xirr", 1e-9)
    }

    @Test
    fun everyStrategyMatchesTheDesktop() {
        val cases = golden["strategies"].list().map { it.obj() }
        // elliott_wave and the pool have their own desktop goldens in ComboTest (combos.json)
        val elsewhere = setOf("elliott_wave", "pool")
        assertEquals(Strategies.builtIn.map { it.id }.toSet() - elsewhere, cases.map { it["name"] }.toSet(), "every phone strategy is checked")
        for (c in cases) {
            val strategy = Strategies[c["name"] as String]
            val params = c["params"].obj().mapValues { it.value as Double }
            check(c, backtest(o, strategy, params, fee, capital, slippage), "${strategy.id} $params")
        }
    }

    @Test
    fun baselinesMatchTheDesktop() {
        check(golden["buy_hold"].obj(), buyAndHold(o, fee, capital, slippage), "buy & hold")
        val monthly = golden["monthly"].obj()
        val got = monthlyInvesting(o, fee, capital, slippage = slippage)
        check(monthly, got, "monthly")
        assertEquals(monthly["amount"] as Double, got.params.getValue("amount"), 1e-9)
        assertEquals(golden["month_starts"].list(), monthStarts(o.time!!).toList())
    }
}
