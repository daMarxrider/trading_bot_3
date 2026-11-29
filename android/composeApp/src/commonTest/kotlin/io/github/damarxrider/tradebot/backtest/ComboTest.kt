// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.KeyValueStore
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

/** Combos, the pool and elliott_wave against the desktop (resources/backtest/combos.json). */
class ComboTest {
    private val golden = parseJson(readTestResource("backtest/combos.json")).obj()

    private fun ohlc(key: String): Ohlc = golden[key].obj().let { c ->
        Ohlc(c["open"].doubles(), c["high"].doubles(), c["low"].doubles(), c["close"].doubles(), c["time"].doubles(), c["volume"].doubles())
    }

    private val daily = ohlc("daily")
    private val hourly = ohlc("hourly")

    @Test
    fun everyComboMatchesTheDesktop() {
        val cases = golden["combos"].list().map { it.obj() }
        assertTrue(cases.size >= 17)
        for (c in cases) {
            val what = "${c["entry"]} || ${c["exit"]} (${c["fills"]})"
            val params = c["params"].obj().mapValues { it.value as Double }
            val combo = Combo.build(c["entry"] as String, c["exit"] as String, c["fills"] as String)
            val space = c["space"].list().map { it.obj() }
            assertEquals(space.map { it["name"] }, combo.params.map { it.name }, "$what parameter names")
            for ((spec, want) in combo.params.zip(space)) {
                assertEquals(want["default"], spec.default, "$what ${spec.name} default")
                assertEquals(want["low"], spec.low, "$what ${spec.name} low")
                assertEquals(want["high"], spec.high, "$what ${spec.name} high")
                assertEquals(want["integer"], spec.integer, "$what ${spec.name} integer")
            }
            val o = if (c["hourly"] == true) hourly else daily
            val (pos, fills) = combo.execute(o, combo.resolve(params))
            assertSeries(c["positions"].doubles(), pos, "$what positions", 1e-12)
            if (c["adjust"] == null) {
                assertTrue(fills == null, "$what has no fills")
            } else {
                assertSeries(c["adjust"].doubles(), fills!!.adjust, "$what adjust", 1e-10)
                assertSeries(c["turnover"].doubles(), fills.turnover, "$what turnover", 1e-12)
            }
        }
    }

    @Test
    fun badRulesFailWithTheDesktopsMessage() {
        for (e in golden["errors"].list().map { it.obj() }) {
            val error = e["error"] as String?
            if (error == null) {
                Combo.build(e["entry"] as String, e["exit"] as String)
            } else {
                val thrown = assertFailsWith<IllegalArgumentException>("${e["entry"]}") { Combo.build(e["entry"] as String, e["exit"] as String) }
                assertEquals(error.replace("'", "'"), thrown.message, "${e["entry"]} / ${e["exit"]}")
            }
        }
    }

    @Test
    fun theBuilderSplitsAndJoinsRulesAsOnTheDesktop() {
        for (row in golden["terms"].list().map { it.list() }) {
            val (terms, risk) = ruleTerms(row[0] as String)
            assertEquals(row[1], terms, "terms of ${row[0]}")
            assertEquals(row[2], risk, "risk of ${row[0]}")
        }
        for (row in golden["combine"].list().map { it.list() }) {
            @Suppress("UNCHECKED_CAST")
            assertEquals(row[4], combineRule(row[0] as List<String>, row[1] as String, row[2] as List<String>, row[3] as Double))
        }
    }

    @Test
    fun thePoolMatchesTheDesktop() {
        val g = golden["pool"].obj()
        @Suppress("UNCHECKED_CAST")
        val pool = PoolEnsemble(g["members"] as List<String>, (g["min"] as Double).toInt(), (g["max"] as Double).toInt())
        for (c in g["cases"].list().map { it.obj() }) {
            val p = pool.resolve() + c["use"].obj().mapValues { it.value as Double }
            val canon = pool.canonical(p)
            assertEquals(c["canonical"].obj().mapValues { it.value as Double }, canon, "canonical of ${c["use"]}")
            assertEquals(c["active"], pool.active(canon), "active of ${c["use"]}")
            assertSeries(c["positions"].doubles(), pool.positions(daily, canon), "pool ${c["use"]}", 1e-12)
            assertEquals(c["complexity"] as Double, pool.complexity(canon), 1e-12)
        }
    }

    @Test
    fun elliottWaveMatchesTheDesktop() {
        for (c in golden["elliott_wave"].list().map { it.obj() }) {
            val params = c["params"].obj().mapValues { it.value as Double }
            assertSeries(c["positions"].doubles(), ElliottWaveTrader.positions(daily, params), "elliott_wave $params", 0.0)
        }
    }

    @Test
    fun savedCombosAreStrategiesAndSurviveARestart() {
        val store = object : KeyValueStore {
            val map = mutableMapOf<String, String>()
            override fun get(key: String) = map[key]
            override fun put(key: String, value: String) { map[key] = value }
        }
        try {
            ComboStore(store).save("trend_dip", "rsi_threshold & close > sma(200)", "rsi_threshold | stop_pct(10)", "close", params = mapOf("sma.period" to 150.0))
            assertEquals(150.0, Strategies["trend_dip"].params.first { it.name == "sma.period" }.default)
            ComboStore(store).save("uses_it", "trend_dip & macd_cross", "", "close") // a saved combo inside another
            Strategies.unregister("trend_dip")
            Strategies.unregister("uses_it")
            assertEquals(listOf("trend_dip", "uses_it"), ComboStore(store).loadAll().sorted())
            assertFailsWith<IllegalArgumentException> { ComboStore(store).save("sma_cross", "rsi_threshold", "", "close") }
            assertFailsWith<IllegalArgumentException> { ComboStore(store).save("Bad Name", "rsi_threshold", "", "close") }
            assertTrue(ComboStore(store).delete("uses_it"))
            assertEquals(null, Strategies.find("uses_it"))
        } finally {
            Strategies.unregister("trend_dip")
            Strategies.unregister("uses_it")
        }
    }
}
