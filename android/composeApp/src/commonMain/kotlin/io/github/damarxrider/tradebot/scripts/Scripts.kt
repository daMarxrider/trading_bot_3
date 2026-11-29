// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scripts

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.backtest.Strategies
import io.github.damarxrider.tradebot.backtest.Strategy
import io.github.damarxrider.tradebot.backtest.sampleOhlc
import io.github.damarxrider.tradebot.indicators.Category
import io.github.damarxrider.tradebot.indicators.Indicator
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import io.github.damarxrider.tradebot.indicators.Params
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/*
 * Scripts on the phone (desktop #115 and indicator / algorithm plugins): the same .py files, run by the phone's
 * Python-subset interpreter. A BaseIndicator subclass becomes an indicator (chart, scanner, alerts, rules); a
 * BaseAlgorithm subclass with `signals(self, o, p)` becomes a strategy (Backtest, Evolve's building blocks are
 * unaffected). Loading dry-runs every class on 500 sample candles, as the desktop's reload does, and reports the
 * first error with its line.
 */

const val DRY_RUN_BARS = 500

/** What a script defines once loaded, or why it failed. */
class LoadResult(val ok: Boolean, val message: String, val line: Int?, val indicators: List<Indicator>, val strategies: List<Strategy>)

private fun spec(name: String, p: PyParam) = ParamSpec(name, p.default, p.low, p.high, p.description, p.integer, p.share)

/** Arguments for compute: integers as ints, as the desktop passes them. */
private fun pyArgs(specs: List<ParamSpec>, values: (String) -> Double): Map<String, Any?> =
    specs.associate { s -> s.name to values(s.name).let { v -> if (s.integer) v.toLong() else v } }

/** A script's indicator class run by the interpreter it was loaded with. */
internal class ScriptIndicator(
    private val interp: Interpreter,
    private val cls: PyClass,
    id: String, description: String, category: Category, params: List<ParamSpec>, outputs: List<String>, overlay: Boolean,
    levels: List<Double>, alerts: Map<String, String>, hidden: List<String>, usesVolume: Boolean, labels: Map<String, Map<Int, String>>,
    marketData: List<String>,
) : Indicator(id, id, description, category, params, outputs, overlay, levels, alerts, hidden, usesVolume, labels, marketData = marketData) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val compute = interp.attr(cls, "compute", 0)
        val out = interp.call(compute, listOf(PyOhlc(o)), pyArgs(params) { p[it] }, 0)
        return outputsOf(out, outputs, o.size, id)
    }
}

/** The returned value as one array per output: a dict by name, or one array for a single output; scalars spread. */
internal fun outputsOf(out: Any?, outputs: List<String>, n: Int, id: String): Map<String, DoubleArray> {
    val map: Map<String, Any?> = when (out) {
        is PyDict -> out.map.entries.associate { str(it.key) to it.value }
        is PyArr -> if (outputs.size == 1) mapOf(outputs[0] to out) else throw ScriptError("$id: compute returned one array but declares ${outputs.size} outputs; return a dict", null)
        else -> throw ScriptError("$id: compute must return a dict of arrays, got ${typeName(out)}", null)
    }
    val missing = outputs.filter { it !in map }
    if (missing.isNotEmpty()) throw ScriptError("$id: compute didn't return ${missing.joinToString()} (declared in outputs)", null)
    return outputs.associateWith { name ->
        when (val v = map[name]) {
            is PyArr -> if (v.size == n) v.v.copyOf() else throw ScriptError("$id: output $name has ${v.size} values for $n candles", null)
            else -> if (isNum(v)) DoubleArray(n) { num(v, 0) } else throw ScriptError("$id: output $name is ${typeName(v)}, not an array", null)
        }
    }
}

/** A script's BaseAlgorithm: `signals(self, o, p)` gives the position per candle (0..1, as the desktop clips it). */
internal class ScriptStrategy(private val interp: Interpreter, private val cls: PyClass, id: String, description: String, params: List<ParamSpec>) :
    Strategy(id, id, description, params) {
    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray {
        val self = interp.call(cls, emptyList(), pyArgs(params) { p.getValue(it) }, 0) as PyObject
        val values = self.attrs["values"] as PyDict
        val signals = interp.attr(self, "signals", 0)
        return when (val r = interp.call(signals, listOf(PyOhlc(o), values), emptyMap(), 0)) {
            is PyArr -> if (r.size == o.size) r.v.copyOf() else throw ScriptError("$id: signals has ${r.size} values for ${o.size} candles", null)
            else -> if (isNum(r)) DoubleArray(o.size) { num(r, 0) } else throw ScriptError("$id: signals must return an array", null)
        }
    }
}

private fun categoryOf(text: String, overlay: Boolean): Category =
    Category.entries.firstOrNull { it.key == text.lowercase() } ?: if (overlay) Category.Trend else Category.Oscillator

private fun strs(v: Any?): List<String> = when (v) { null -> emptyList(); is String -> listOf(v); else -> iterate(v, 0).map { str(it) } }

/** Runs [source] and builds its indicators and strategies (not registered yet); errors carry the line. */
fun loadScript(source: String, sample: Ohlc = sampleOhlc(DRY_RUN_BARS)): LoadResult {
    val interp = Interpreter(::scriptModule)
    return try {
        interp.run(parseScript(source))
        val classes = interp.globals.values.filterIsInstance<PyClass>().distinct()
        val inds = mutableListOf<Indicator>()
        val strats = mutableListOf<Strategy>()
        for (c in classes) {
            if (c.isA(BASE_INDICATOR)) {
                val line = 0
                val name = interp.attr(c, "name", line) as? String ?: throw ScriptError("${c.name} needs name = \"...\"", null)
                require(Regex("[a-z_][a-z0-9_]*").matches(name)) { "${c.name}: the name '$name' must be lower-case letters, digits and _" }
                if (Indicators.isBuiltIn(name)) throw ScriptError("${c.name}: '$name' is a built-in indicator; choose another name", null)
                val params = (interp.attr(c, "params", line) as PyDict).map.map { (k, v) -> spec(str(k), v as? PyParam ?: throw ScriptError("${c.name}: params['$k'] must be Param or IntParam", null)) }
                val overlay = truthy(interp.attr(c, "overlay", line), line)
                val outputs = strs(interp.attr(c, "outputs", line))
                val alerts = (interp.attr(c, "alerts", line) as PyDict).map.entries.associate { str(it.key) to str(it.value) }
                val labels = (interp.attr(c, "labels", line) as PyDict).map.entries.associate { (k, v) ->
                    str(k) to (v as PyDict).map.entries.associate { num(it.key, 0).toInt() to str(it.value) }
                }
                val ind = ScriptIndicator(
                    interp, c, name, str(interp.attr(c, "description", line)), categoryOf(str(interp.attr(c, "category", line)), overlay), params, outputs, overlay,
                    iterate(interp.attr(c, "levels", line), line).map { num(it, line) }, alerts, strs(interp.attr(c, "hidden", line)).filter { it !in alerts },
                    truthy(interp.attr(c, "uses_volume", line), line), labels, strs(interp.attr(c, "market_data", line)),
                )
                ind.compute(sample) // the dry run
                inds += ind
            } else if (c.isA(BASE_ALGORITHM)) {
                val name = interp.attr(c, "name", 0) as? String ?: throw ScriptError("${c.name} needs name = \"...\"", null)
                val params = (interp.attr(c, "params", 0) as PyDict).map.map { (k, v) -> spec(str(k), v as? PyParam ?: throw ScriptError("${c.name}: params['$k'] must be Param or IntParam", null)) }
                val s = ScriptStrategy(interp, c, name, str(interp.attr(c, "description", 0)), params)
                s.positions(sample)
                strats += s
            }
        }
        if (inds.isEmpty() && strats.isEmpty()) LoadResult(false, "The script defines no BaseIndicator or BaseAlgorithm class.", null, emptyList(), emptyList())
        else LoadResult(true, "Loaded " + (inds.map { it.id } + strats.map { it.id }).joinToString(), null, inds, strats)
    } catch (e: ScriptError) {
        LoadResult(false, e.message ?: "error", e.line, emptyList(), emptyList())
    } catch (e: IllegalArgumentException) {
        LoadResult(false, e.message ?: "error", null, emptyList(), emptyList())
    } catch (e: IllegalStateException) {
        LoadResult(false, e.message ?: "error", null, emptyList(), emptyList())
    } catch (e: IndexOutOfBoundsException) {
        LoadResult(false, "an index is out of range", null, emptyList(), emptyList())
    }
}

/** One saved script: its file name, source, whether it is on, and the result of the last load. */
class ScriptEntry(val file: String, val source: String, val enabled: Boolean, var result: LoadResult? = null)

/**
 * The script library, kept under `scripts`: file name -> source and on/off. Enabled scripts are loaded and their
 * indicators and strategies registered; a script that fails keeps its error and registers nothing.
 */
class ScriptStore(private val store: KeyValueStore) {
    var entries: List<ScriptEntry> = read()
        private set
    private val registered = HashMap<String, Pair<List<String>, List<String>>>()

    private fun read(): List<ScriptEntry> = runCatching {
        Json.parseToJsonElement(store.get(KEY) ?: return emptyList()).jsonObject.map { (file, v) ->
            val o = v.jsonObject
            ScriptEntry(file, o.getValue("source").jsonPrimitive.content, o["enabled"]?.jsonPrimitive?.content != "false")
        }
    }.getOrDefault(emptyList())

    private fun write() {
        store.put(KEY, JsonObject(entries.associate { e -> e.file to JsonObject(mapOf("source" to JsonPrimitive(e.source), "enabled" to JsonPrimitive(e.enabled))) }).toString())
    }

    private fun unload(file: String) {
        registered.remove(file)?.let { (inds, strats) ->
            inds.forEach { Indicators.unregister(it) }
            strats.forEach { Strategies.unregister(it) }
        }
    }

    /** Loads an entry and registers what it defines (after taking back what it registered before). */
    private fun load(e: ScriptEntry) {
        unload(e.file)
        if (!e.enabled) { e.result = null; return }
        val r = loadScript(e.source)
        val clash = r.indicators.map { it.id }.firstOrNull { id -> registered.any { (f, ids) -> f != e.file && id in ids.first } }
            ?: r.strategies.map { it.id }.firstOrNull { id -> Strategies.find(id)?.let { it !is ScriptStrategy } == true || registered.any { (f, ids) -> f != e.file && id in ids.second } }
        e.result = if (clash != null) LoadResult(false, "'$clash' is already defined elsewhere; give it another name", null, emptyList(), emptyList()) else r
        val ok = e.result!!
        if (ok.ok) {
            ok.indicators.forEach { Indicators.register(it) }
            ok.strategies.forEach { Strategies.register(it) }
            registered[e.file] = ok.indicators.map { it.id } to ok.strategies.map { it.id }
        }
    }

    fun loadAll() = entries.forEach { load(it) }

    /** Saves (adds or replaces) a script and reloads it; returns the load result. */
    fun save(file: String, source: String, enabled: Boolean = true): LoadResult? {
        require(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*\\.py").matches(file)) { "A script file name ends in .py and uses letters, digits, _ - and ." }
        val e = ScriptEntry(file, source, enabled)
        entries = entries.filter { it.file != file } + e
        write()
        load(e)
        return e.result
    }

    fun setEnabled(file: String, on: Boolean) {
        val e = entries.firstOrNull { it.file == file } ?: return
        save(file, e.source, on)
    }

    fun delete(file: String) {
        unload(file)
        entries = entries.filter { it.file != file }
        write()
    }

    /** A file name not used yet: base.py, base_2.py, … */
    fun freeName(base: String): String {
        var name = "$base.py"
        var k = 1
        while (entries.any { it.file == name }) name = "${base}_${++k}.py"
        return name
    }

    companion object {
        const val KEY = "scripts"
        private var loaded = false

        /** Loads the scripts once per process (the background alert check runs without the app's UI). */
        fun ensureLoaded(store: KeyValueStore) {
            if (loaded || Indicators.all.size > Indicators.builtIn.size) return
            loaded = true
            ScriptStore(store).loadAll()
        }

        /** The desktop's new-script template (src/tradebot/scripts.py), for the phone. */
        fun template(stem: String): String {
            val cls = stem.split('_').joinToString("") { it.replaceFirstChar { c -> c.uppercase() } }
            return """
                |""${'"'}My indicator for the Scanner and the chart.
                |
                |How indicators work: see the docstring at the top of tradebot/indicators/base.py
                |(params, outputs, levels, labels, hidden, styles, units and alerts).
                |Save to check and load it; the same file works in the desktop app.
                |""${'"'}
                |
                |from tradebot.core import ops
                |from tradebot.core.registry import IntParam
                |from tradebot.indicators.base import BaseIndicator
                |
                |
                |class $cls(BaseIndicator):
                |    name = "$stem"  # what the picker lists; a new name registers a new indicator
                |    description = "Close against its moving average"
                |    params = {"period": IntParam(20, 2, 200)}  # numeric inputs, shown in the settings dialog
                |    outputs = ("average", "above")  # the arrays compute() returns
                |    alerts = {"above": "Close is above the average"}  # outputs that are true/false conditions
                |
                |    @classmethod
                |    def compute(cls, o, period):
                |        # o.open, o.high, o.low, o.close are arrays; only use values of this bar and earlier ones
                |        average = ops.sma(o.close, period)
                |        return {"average": average, "above": ops.flag(o.close > average, average)}  # NaN while warming up
                |""".trimMargin()
        }
    }
}
