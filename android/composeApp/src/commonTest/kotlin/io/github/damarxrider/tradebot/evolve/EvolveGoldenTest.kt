// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import io.github.damarxrider.tradebot.indicators.assertSeries
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.test.Test
import kotlin.test.assertEquals

/** Rules built from fixed trees against the desktop's evolve package (resources/evolve/golden.json). */
class EvolveGoldenTest {
    private val golden = parseJson(readTestResource("evolve/golden.json")).obj()
    private val candles = parseJson(readTestResource("backtest/golden.json")).obj()["candles"].obj().let { c ->
        Ohlc(c["open"].doubles(), c["high"].doubles(), c["low"].doubles(), c["close"].doubles(), c["time"].doubles(), c["volume"].doubles())
    }
    private val sets = mapOf("default" to PrimitiveSet.default(), "scratch" to PrimitiveSet.fromScratch())

    private fun build(ps: PrimitiveSet, spec: List<Any?>): Node {
        val prim = ps[spec[0] as String]
        val rest = spec.drop(1).toMutableList()
        val args = prim.args.map { a ->
            val v = rest.removeAt(0)
            @Suppress("UNCHECKED_CAST")
            if (a is String) build(ps, v as List<Any?>) else const(a as ParamSpec, (v as Number).toDouble())
        }
        return Node(prim, args)
    }

    @Test
    fun fixedRulesReadAndTradeAsOnTheDesktop() {
        for (c in golden["cases"].list().map { it.obj() }) {
            val ps = sets.getValue(c["set"] as String)
            @Suppress("UNCHECKED_CAST")
            val prog = Program(simplifyTree(build(ps, c["entry"] as List<Any?>), ps), simplifyTree(build(ps, c["exit"] as List<Any?>), ps))
            val text = c["text"].obj()
            assertEquals(text["entry"], prog.entry.toString(), "entry text")
            assertEquals(text["exit"], prog.exit.toString(), "exit text")
            assertEquals(c["key"], prog.key, "key")
            assertSeries(c["positions"].doubles(), Evaluator(candles).positions(prog), "positions of ${text["entry"]}", 0.0)
        }
    }

    @Test
    fun indicatorOutputsHaveTheDesktopsUnits() {
        val mine = indicatorOutputs().groupBy({ it.first.id }, { it.second to it.third }).mapValues { it.value.toMap() }
        val desktop = golden["units"].obj().mapValues { (_, v) -> v.obj().mapValues { it.value as String } }.filterValues { it.isNotEmpty() }
        assertEquals(desktop, mine)
    }

    @Test
    fun arithmeticUnitsFollowTheDesktopsDimensionalAnalysis() {
        for ((k, unit) in golden["arith"].obj()) {
            val (op, pair) = k.split(':')
            val (a, b) = pair.split(',')
            assertEquals(unit, arithUnit(op, a, b), k)
        }
    }

    @Test
    fun theSetsHoldTheDesktopsPrimitives() {
        val counts = golden["counts"].obj()
        assertEquals((counts["default"] as Double).toInt(), sets.getValue("default").primitives.size)
        assertEquals((counts["scratch"] as Double).toInt(), sets.getValue("scratch").primitives.size)
    }
}
