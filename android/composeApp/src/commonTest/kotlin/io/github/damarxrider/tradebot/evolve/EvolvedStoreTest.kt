// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.backtest.Strategies
import io.github.damarxrider.tradebot.backtest.sampleOhlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EvolvedStoreTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }

    @Test
    fun aSavedRuleIsAStrategyAndSurvivesARestart() {
        val ps = PrimitiveSet.default()
        val sma = ps["sma.value:price"]
        val p = Program(
            Node(ps["crosses_above:price"], listOf(Node(ps["close"]), Node(sma, listOf(const(sma.args[0] as ParamSpec, 30.0))))),
            Node(ps["or"], listOf(Node(ps["stop"], listOf(const(FRACTION, 0.05))), Node(ps["held"], listOf(const(HOLD, 20.0))))),
        )
        val store = MapStore()
        try {
            EvolvedStore(store).save("my_rule", p, scratch = false, description = "")
            Strategies.unregister("my_rule")
            assertEquals(listOf("my_rule"), EvolvedStore(store).loadAll())
            val s = Strategies["my_rule"] as EvolvedStrategy
            assertEquals(p.key, s.program.key)
            val o = sampleOhlc(300)
            assertEquals(Evaluator(o).positions(p).toList(), s.positions(o).toList())
            assertTrue(s.studies(emptyMap()).any { it.first.id == "sma" && it.second["period"] == 30.0 })
            assertFailsWith<IllegalArgumentException> { EvolvedStore(store).save("sma_cross", p, false, "") }
            assertFailsWith<IllegalArgumentException> { EvolvedStore(store).save("Bad", p, false, "") }
        } finally {
            Strategies.unregister("my_rule")
        }
    }
}
