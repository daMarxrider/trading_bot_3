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
import kotlin.test.assertTrue

/** The report's drawdown, statistics, regime table and exports against the desktop (backtest/golden.json "report"). */
class ReportTest {
    private val golden = parseJson(readTestResource("backtest/golden.json")).obj()
    private val o: Ohlc = golden["candles"].obj().let { c ->
        Ohlc(c["open"].doubles(), c["high"].doubles(), c["low"].doubles(), c["close"].doubles(), c["time"].doubles(), c["volume"].doubles())
    }
    private val fee = golden["fee"] as Double
    private val slippage = golden["slippage"] as Double

    private fun near(want: Any?, got: Double, what: String) = assertSeries(doubleArrayOf(want as Double), doubleArrayOf(got), what, 1e-9)

    @Test
    fun reportNumbersMatchTheDesktop() {
        for (c in golden["report"].list().map { it.obj() }) {
            val name = c["name"] as String
            val direction = Direction.entries.first { it.key == c["direction"] }
            val res = backtest(o, Strategies[name], emptyMap(), TradeOptions(direction), fee, 10_000.0, slippage)
            assertSeries(c["drawdown"].doubles(), drawdownSeries(res.equity), "$name drawdown", 1e-12)
            val s = c["stats"].obj()
            val got = reportStats(res.equity, o.time!!, res.trades)
            near(s["expectancy"], got.expectancy, "$name expectancy")
            near(s["avg_win"], got.avgWin, "$name avg win")
            near(s["avg_loss"], got.avgLoss, "$name avg loss")
            near(s["longest_losing_streak"], got.longestLosingStreak.toDouble(), "$name streak")
            near(s["time_under_water"], got.timeUnderWater, "$name time under water")
            near(s["longest_under_water_days"], got.longestUnderWaterDays, "$name longest under water")
            near(s["avg_holding_days"], got.avgHoldingDays, "$name holding days")
            val rows = regimeTable(o, res)
            val want = c["regimes"].list().map { it.obj() }
            assertEquals(want.map { it["regime"] }, rows.map { it.regime })
            for ((w, r) in want.zip(rows)) {
                near(w["bars"], r.bars.toDouble(), "$name ${r.regime} bars")
                near(w["share"], r.share, "$name ${r.regime} share")
                near(w["return"], r.ret, "$name ${r.regime} return")
                near(w["mean_return"], r.meanReturn, "$name ${r.regime} mean")
                near(w["sharpe"], r.sharpe, "$name ${r.regime} sharpe")
                near(w["exposure"], r.exposure, "$name ${r.regime} exposure")
                near(w["trades"], r.trades.toDouble(), "$name ${r.regime} trades")
                near(w["win_rate"], r.winRate, "$name ${r.regime} win rate")
            }
            val csv = tradesCsv(res, o.time!!).trimEnd().lines()
            assertEquals((c["csv_rows"] as Double).toInt(), csv.size, "$name csv rows")
            val desktop = c["csv_lines"].list().map { it as String }
            assertEquals(desktop[0], csv[0])
            for ((d, m) in desktop.drop(1).zip(csv.drop(1))) { // the same side, return and days held; dates as dates
                val dc = d.split(',')
                val mc = m.split(',')
                assertTrue(mc[0].startsWith(dc[0]) && mc[1].startsWith(dc[1]), "$m vs $d")
                assertEquals(dc[2], mc[2])
                near(dc[3].toDouble(), mc[3].toDouble(), "$name csv return")
                near(dc[4].toDouble(), mc[4].toDouble(), "$name csv days")
            }
        }
    }

    @Test
    fun theHtmlReportIsSelfContained() {
        val res = backtest(o, SmaCross, emptyMap(), TradeOptions(), fee, 10_000.0, slippage)
        val html = htmlReport(res, o, "SMA cross <BTC>", regimeTable(o, res))
        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue("SMA cross &lt;BTC&gt;" in html) // escaped
        assertTrue("<polyline" in html && "<polygon" in html)
        assertTrue("By market regime" in html && "Trades (${res.trades.size})" in html)
        assertTrue("http" !in html.substringAfter("<body>")) // nothing loaded from elsewhere
    }
}
