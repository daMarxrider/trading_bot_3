// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PortfolioTest {
    private val golden = parseJson(readTestResource("account/portfolio.json")).obj()
    private val closes: Map<String, Closes> = golden["closes"].obj().mapValues { (_, v) -> v.list().map { p -> p.list().let { (it[0] as Double).toLong() to it[1] as Double } } }
    private val bench: Closes = golden["bench"].list().map { p -> p.list().let { (it[0] as Double).toLong() to it[1] as Double } }
    private val fills = golden["fills"].list().map { it.obj() }.map { f ->
        Fill((f["id"] as Double).toInt(), parseIsoTime(f["time"] as String), f["mode"] as String, "", "", f["symbol"] as String, f["side"] as String, f["amount"] as Double, f["price"] as Double, f["fee"] as Double)
    }

    @Test
    fun theRebaseToTheFillsMatchesTheDesktop() {
        // #309, #387: a provider-adjusted history, a lone fill far off the close between fills that agree, and both together
        for ((name, case) in golden["rebase"].obj()) {
            val c = case.obj()
            fun pairs(key: String): Closes = c[key].list().map { p -> p.list().let { (it[0] as Double).toLong() to it[1] as Double } }
            val caseFills = c["fills"].list().map { it.obj() }.map { f ->
                Fill(0, parseIsoTime(f["time"] as String), "live", "", "", f["symbol"] as String, "buy", 1.0, f["price"] as Double, 0.0)
            }
            val (out, note) = rebaseToFills(pairs("close"), caseFills)
            val want = c["note"] as String?
            if (want == null) assertNull(note, name) else assertTrue(note != null && want.substringBefore(" scaled") == note.substringBefore(" scaled"), "$name: $note")
            pairs("out").forEachIndexed { i, (t, v) ->
                assertEquals(t, out[i].first, "$name time[$i]")
                assertEquals(v, out[i].second, 1e-9, "$name out[$i]")
            }
        }
    }

    @Test
    fun performanceMatchesTheDesktop() {
        val p = performance(fills, closes, bench)!!
        val e = golden["perf"].obj()
        assertEquals(e["days"].list().map { (it as Double).toLong() }, p.history.days)
        e["total"].list().forEachIndexed { i, v -> assertEquals(v as Double, p.history.total[i], 1e-6, "total[$i]") }
        e["twr"].list().forEachIndexed { i, v -> assertEquals(v as Double, p.twr[i], 1e-9, "twr[$i]") }
        assertEquals(e["bench"].list().map { (it.list()[0] as Double).toLong() }, p.bench.map { it.first })
        e["bench"].list().forEachIndexed { i, v -> assertEquals(v.list()[1] as Double, p.bench[i].second, 1e-9) }
        val s = e["summary"].obj()
        val got = p.summary
        listOf("value" to got.value, "invested" to got.invested, "profit" to got.profit, "twr" to got.twr, "mwr" to got.mwr, "mwr_annual" to got.mwrAnnual, "benchmark" to got.benchmark, "excess" to got.excess)
            .forEach { (k, v) -> assertEquals(s[k] as Double, v!!, 1e-6, k) }
    }

    @Test
    fun theSameMoneyInTheBenchmarkMatchesTheDesktopForEveryPeriod() {
        val periods = golden["periods"].obj()
        val end = performance(fills, closes, bench)!!.history.days.last()
        for (name in listOf("1m", "3m", "ytd", "1y", "all")) {
            val e = periods[name].obj()
            val start = periodStart(name, end)
            assertEquals((e["start"] as Double?)?.toLong(), start, "$name start")
            val p = performance(fills, closes, bench, start)!!
            assertEquals(e["days"].list().map { (it as Double).toLong() }, p.history.days, "$name days")
            e["shadow"].list().forEachIndexed { i, v -> assertEquals(v as Double, p.shadow[i], 1e-6, "$name shadow[$i]") }
            val s = e["summary"].obj()
            val got = p.summary
            listOf(
                "value" to got.value, "invested" to got.invested, "twr" to got.twr, "mwr" to got.mwr, "mwr_annual" to got.mwrAnnual,
                "shadow" to got.shadow, "shadow_mwr" to got.shadowMwr, "shadow_mwr_annual" to got.shadowMwrAnnual,
                "ahead" to got.ahead, "ahead_pp" to got.aheadPp,
            ).forEach { (k, v) ->
                val want = s[k] as Double?
                if (want == null) assertNull(v, "$name $k") else assertEquals(want, v!!, 1e-6, "$name $k")
            }
        }
        assertFailsWith<IllegalArgumentException> { periodStart("2w", end) }
    }

    @Test
    fun aWithdrawalLargerThanTheShadowEmptiesIt() {
        val day = 20_000L
        val close: Closes = listOf(day to 10.0, day + 1 to 10.0, day + 2 to 20.0).map { (d, c) -> d * 86_400_000L to c }
        val got = shadowBenchmark(mapOf(day to 100.0, day + 1 to -500.0, day + 2 to 100.0), close, listOf(day, day + 1, day + 2))
        assertEquals(listOf(100.0, 0.0, 100.0), got.toList())
    }

    @Test
    fun correlationRiskAndRebalancingMatchTheDesktop() {
        val (names, m) = correlationOf(closes)
        val e = golden["corr"].obj()
        val en = e["names"].list().map { it as String }
        for ((a, na) in en.withIndex()) for ((b, nb) in en.withIndex()) {
            assertEquals(e["matrix"].list()[a].list()[b] as Double, m[names.indexOf(na)][names.indexOf(nb)], 1e-9)
        }
        val risk = riskContributions(closes, mapOf("BTC/USDT" to 0.5, "AAPL" to 0.3, "ETH/USDT" to 0.2)).associateBy { it.symbol }
        golden["risk"].list().map { it.list() }.forEach { r ->
            val got = risk.getValue(r[0] as String)
            assertEquals(r[1] as Double, got.weight, 1e-12)
            assertEquals(r[2] as Double, got.volatility, 1e-9)
            assertEquals(r[3] as Double, got.riskShare, 1e-9)
        }
        val targets = parseTargets("BTC/USDT=40; AAPL:30, MSFT=30%")
        golden["targets"].obj().forEach { (k, v) -> assertEquals(v as Double, targets.getValue(k), 1e-12) }
        val rows = rebalance(mapOf("BTC/USDT" to 6000.0, "AAPL" to 3000.0, "ETH/USDT" to 1000.0), mapOf("BTC/USDT" to 95000.0, "AAPL" to 230.0, "ETH/USDT" to 3500.0, "MSFT" to 410.0), targets, 0.02).associateBy { it.symbol }
        golden["rebalance"].list().map { it.list() }.forEach { r ->
            val got = rows.getValue(r[0] as String)
            listOf(r[1] to got.value, r[2] to got.weight, r[3] to got.target, r[4] to got.tradeValue, r[5] to got.quantity)
                .forEach { (want, have) -> assertEquals(want as Double, have, 1e-9, "${r[0]}") }
            assertEquals(r[6], got.action)
        }
        assertFailsWith<IllegalArgumentException> { parseTargets("AAPL=1, AAPL=2") }
        assertFailsWith<IllegalArgumentException> { parseTargets("AAPL") }
        assertFailsWith<IllegalArgumentException> { parseTargets("AAPL=-1") }
    }

    @Test
    fun theSummaryMatchesTheDesktop() = runTest {
        val positions = listOf(
            Position("BTC", 0.5, 60000.0, AssetClass.Crypto), Position("USDT", 1200.0, null, AssetClass.Crypto),
            Position("AAPL", 10.0, 150.0, AssetClass.Stock), Position("KO", 20.0, null, AssetClass.Stock), Position("GONE", 1.0, 1.0, AssetClass.Stock),
        )
        val prices = mapOf("BTC/USDT" to 95000.0, "AAPL" to 230.0, "KO" to 62.0)
        val divs = mapOf("AAPL" to DividendInfo(1.04, 1.0), "KO" to DividendInfo(2.04, 1.98))
        val (s, missing) = buildPortfolio(positions, { sym -> (prices[sym] ?: throw IllegalStateException("no price for $sym")) to null }, { divs[it] ?: DividendInfo() })
        assertEquals(setOf("GONE"), missing.keys)
        val e = golden["summary"].obj()
        assertEquals(e["total"] as Double, s.totalValue, 1e-9)
        assertEquals(e["income"] as Double, s.annualIncome, 1e-9)
        assertEquals(e["current_yield"] as Double, s.currentYield, 1e-12)
        assertEquals(e["annual_yield"] as Double, s.annualYield, 1e-12)
        assertEquals(e["yoc"] as Double, s.yieldOnCost!!, 1e-12)
        assertEquals(e["by_symbol"].obj().keys.toList(), s.allocation().map { it.first }) // largest first
        e["by_symbol"].obj().forEach { (k, v) -> assertEquals(v as Double, s.allocation().toMap().getValue(k), 1e-12) }
        e["by_class"].obj().forEach { (k, v) -> assertEquals(v as Double, s.allocation(byClass = true).toMap().getValue(k), 1e-12) }
        e["holdings"].list().map { it.list() }.zip(s.holdings).forEach { (r, h) ->
            assertEquals(r[0], h.symbol)
            assertEquals(listOf(r[1], r[2], r[3], r[5]).map { it as Double }, listOf(h.value, h.currentYield, h.annualYield, h.annualIncome))
            if (r[4] == null) assertNull(h.yieldOnCost) else assertEquals(r[4] as Double, h.yieldOnCost!!, 1e-12)
        }
    }

    @Test
    fun holdingsFilesParseAsOnTheDesktop() {
        golden["holdings_csv"].obj().forEach { (name, c) ->
            val case = c.obj()
            val text = case["text"] as String
            if (case["error"] != null) {
                val err = assertFailsWith<IllegalArgumentException>(name) { parseHoldings(text) }
                // the desktop names the file first ("FILE, line 2: ..." / "FILE: needs ..."); the phone has no path
                assertEquals((case["error"] as String).removePrefix("FILE, ").removePrefix("FILE: ").lowercase(), err.message!!.lowercase(), name)
            } else {
                val got = parseHoldings(text)
                assertEquals(case["positions"].list().map { it.list() }, got.map { listOf(it.symbol, it.quantity, it.avgCost, it.assetClass.key) }, name)
            }
        }
    }

    @Test
    fun theDayChangeComesFromTheQuotes() {
        val s = PortfolioSummary(listOf(Holding("A", 1.0, 110.0, null, DividendInfo(), AssetClass.Stock, changePercent = 10.0), Holding("B", 1.0, 50.0, null, DividendInfo(), AssetClass.Stock)))
        assertEquals(10.0, s.dayChange, 1e-9)
        assertTrue(s.allocation().first().first == "A")
    }
}
