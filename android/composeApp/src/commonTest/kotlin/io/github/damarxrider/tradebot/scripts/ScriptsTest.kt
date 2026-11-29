// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scripts

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.backtest.Strategies
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.assertSeries
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScriptsTest {
    private val golden = parseJson(readTestResource("scripts/golden.json")).obj()
    private val o: Ohlc = golden["candles"].obj().let { c -> Ohlc(c["open"].doubles(), c["high"].doubles(), c["low"].doubles(), c["close"].doubles(), null, c["volume"].doubles()) }
    private val sources = golden["sources"].obj().mapValues { it.value as String }

    @Test
    fun desktopScriptsComputeWhatTheDesktopComputes() {
        val loaded = sources.mapValues { (file, src) -> loadScript(src, o).also { assertTrue(it.ok, "$file: ${it.message}") } }
        for (case in golden["cases"].list().map { it.obj() }) {
            val r = loaded.getValue(case["file"] as String)
            val params = case["params"].obj().mapValues { (it.value as Double) }
            val what = "${case["file"]} ${case["name"]} $params"
            if (case["kind"] == "indicator") {
                val ind = r.indicators.single { it.id == case["name"] }
                val out = ind.compute(o, params)
                case["outputs"].obj().forEach { (k, v) -> assertSeries(v.doubles(), out.getValue(k), "$what $k", 1e-9) }
            } else {
                val s = r.strategies.single { it.id == case["name"] }
                val want = case["signals"].doubles().map { if (it.isNaN()) 0.0 else it.coerceIn(0.0, 1.0) }
                assertEquals(want, s.positions(o, params).toList(), what)
            }
        }
    }

    private fun failure(src: String): Pair<String, Int?> = loadScript(src, o).let { assertFalse(it.ok); it.message to it.line }

    @Test
    fun errorsNameTheLine() {
        val base = sources.getValue("template.py")
        val line = base.lines().indexOfFirst { "average = ops.sma(o.close, period)" in it } + 1
        assertEquals("Line $line: name 'kc' is not defined" to line, failure(base.replace("average = ops.sma(o.close, period)", "average = ops.sma(kc, period)")))
        assertEquals("my_indicator: compute didn't return average (declared in outputs)", failure(base.replace("return {\"average\"", "return {\"averag\"")).first)
        assertTrue(failure("import pandas as pd\n").first.startsWith("Line 1: the module 'pandas' isn't available on the phone"))
        assertTrue(failure("x = [i for i in range(3)]\n").first.contains("comprehensions are not supported"))
        assertTrue(failure("def f(:\n  pass\n").first.startsWith("Line 1:"))
        assertEquals("The script defines no BaseIndicator or BaseAlgorithm class.", failure("x = 1\n").first)
        val clash = base.replace("name = \"my_indicator\"", "name = \"rsi\"")
        assertTrue(failure(clash).first.contains("'rsi' is a built-in indicator"))
        assertTrue(failure("while True:\n    pass\n").first.contains("runs too long"))
    }

    @Test
    fun pythonSemanticsHold() {
        fun eval(expr: String): Any? {
            val i = Interpreter(::scriptModule)
            i.run(parseScript("import numpy as np\nfrom tradebot.core import ops\nr = $expr\n"))
            return i.globals["r"]
        }
        assertEquals(-4L, eval("-7 // 2"))
        assertEquals(1L, eval("-7 % 2"))
        assertEquals(3.5, eval("7 / 2"))
        assertEquals(true, eval("1 < 2 < 3"))
        assertEquals(false, eval("1 < 3 < 2"))
        assertEquals(1024L, eval("2 ** 10"))
        assertEquals("ab", eval("'a' + \"b\""))
        assertEquals(2L, eval("max(1, 2)"))
        assertEquals(3L, eval("len([1, 2, 3])"))
        assertEquals(2L, eval("round(2.5)")) // half to even, as Python
        assertEquals(true, eval("np.isnan(np.nan)"))
        val arr = eval("np.where(np.array([1.0, np.nan, 3.0]) > 1, 1.0, 0.0)") as PyArr
        assertEquals(listOf(0.0, 0.0, 1.0), arr.v.toList()) // NaN compares false
        val mask = eval("~(np.array([1.0, 2.0]) > 1) | (np.array([1.0, 2.0]) > 5)") as PyArr
        assertEquals(listOf(1.0, 0.0), mask.v.toList())
        assertNull(eval("None"))
    }

    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }

    @Test
    fun theLibraryRegistersAndUnregisters() {
        val store = MapStore()
        val lib = ScriptStore(store)
        try {
            assertTrue(lib.save("kitchen.py", sources.getValue("kitchen.py"))!!.ok)
            assertTrue(Indicators.find("kitchen") != null && Strategies.find("kitchen_trend") != null)
            lib.setEnabled("kitchen.py", false)
            assertNull(Indicators.find("kitchen"))
            assertNull(Strategies.find("kitchen_trend"))
            lib.setEnabled("kitchen.py", true)
            val again = ScriptStore(store).also { it.loadAll() }
            assertEquals(listOf("kitchen.py"), again.entries.map { it.file })
            assertEquals("my_indicator_2.py", lib.freeName("my_indicator").let { lib.save(it, ScriptStore.template("my_indicator")); lib.freeName("my_indicator") })
            assertTrue(lib.entries.first { it.file == "my_indicator.py" }.result!!.ok, ScriptStore.template("my_indicator"))
            lib.delete("kitchen.py")
            assertNull(Indicators.find("kitchen"))
        } finally {
            lib.entries.forEach { lib.delete(it.file) }
        }
    }
}
