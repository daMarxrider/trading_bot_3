// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scripts

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * What scripts can import on the phone: tradebot.core.ops (the desktop's functions, same NaN handling), the parts of
 * numpy and math indicator code uses, the registry's Param / IntParam, BaseIndicator / BaseAlgorithm / Style /
 * INDICATORS, and the built-in indicator classes by their desktop names.
 */

private fun n(v: Any?, line: Int) = num(v, line)

private fun arr(v: Any?, line: Int): PyArr = v as? PyArr ?: err("expected an array, got ${typeName(v)}", line)

/** Applies [f] elementwise to an array, or to a scalar. */
private fun map1(v: Any?, line: Int, f: (Double) -> Double): Any? = if (v is PyArr) PyArr(DoubleArray(v.size) { f(v.v[it]) }) else f(n(v, line))

private fun map2(a: Any?, b: Any?, line: Int, f: (Double, Double) -> Double): Any? {
    if (a !is PyArr && b !is PyArr) return f(n(a, line), n(b, line))
    val len = lengthOf(a, b)
    val x = arrOf(a, len, line)
    val y = arrOf(b, len, line)
    return PyArr(DoubleArray(len) { f(x[it], y[it]) })
}

private fun boolArr(v: Any?, len: Int, line: Int): DoubleArray = when (v) {
    is PyArr -> if (v.size == len) v.v else err("arrays of different lengths", line)
    is Boolean -> DoubleArray(len) { if (v) 1.0 else 0.0 }
    else -> DoubleArray(len) { if (n(v, line) != 0.0) 1.0 else 0.0 }
}

private fun where(cond: Any?, a: Any?, b: Any?, line: Int): Any? {
    val len = lengthOf(cond, a, b)
    if (len < 0) return if (truthy(cond, line)) a else b
    val c = boolArr(cond, len, line)
    val x = arrOf(a, len, line)
    val y = arrOf(b, len, line)
    val bool = ((a as? PyArr)?.bool ?: (a is Boolean)) && ((b as? PyArr)?.bool ?: (b is Boolean))
    return PyArr(DoubleArray(len) { if (c[it] != 0.0) x[it] else y[it] }, bool)
}

// -- tradebot.core.ops, as the desktop computes them ---------------------------------------------------------------

internal object Ops {
    fun shift(x: DoubleArray, k: Int, fill: Double = Double.NaN): DoubleArray {
        if (k == 0) return x
        val t = x.size
        val a = min(abs(k), t)
        return DoubleArray(t) { i -> if (k > 0) (if (i < a) fill else x[i - a]) else (if (i >= t - a) fill else x[i + a]) }
    }

    fun cumsum(x: DoubleArray): DoubleArray { var s = 0.0; return DoubleArray(x.size) { s += x[it]; s } }

    fun windowSum(x: DoubleArray, k: Int): DoubleArray {
        val cs = cumsum(x)
        val prev = shift(cs, k, 0.0)
        return DoubleArray(x.size) { if (it < k - 1) Double.NaN else cs[it] - prev[it] }
    }

    fun sma(x: DoubleArray, k: Int): DoubleArray {
        val total = windowSum(DoubleArray(x.size) { if (x[it].isNaN()) 0.0 else x[it] }, k)
        val count = windowSum(DoubleArray(x.size) { if (x[it].isNaN()) 0.0 else 1.0 }, k)
        return DoubleArray(x.size) { if (count[it] == k.toDouble()) total[it] / k else Double.NaN }
    }

    fun rollingStd(x: DoubleArray, k: Int): DoubleArray {
        val mean = sma(x, k)
        val sq = sma(DoubleArray(x.size) { x[it] * x[it] }, k)
        return DoubleArray(x.size) { sqrt(max(sq[it] - mean[it] * mean[it], 0.0)).let { v -> if (mean[it].isNaN() || sq[it].isNaN()) Double.NaN else v } }
    }

    fun rolling(x: DoubleArray, k: Int, isMax: Boolean): DoubleArray {
        if (x.size < k) return DoubleArray(x.size) { Double.NaN }
        return DoubleArray(x.size) { i ->
            if (i < k - 1) Double.NaN else {
                var r = x[i - k + 1]
                var nan = r.isNaN()
                for (j in i - k + 2..i) { val v = x[j]; if (v.isNaN()) nan = true else if (if (isMax) v > r else v < r) r = v }
                if (nan) Double.NaN else r
            }
        }
    }

    /** adjust=False, seeded at the first non-NaN value; a NaN inside keeps the last state (the desktop's loop path). */
    fun ewm(x: DoubleArray, alpha: Double): DoubleArray {
        var state = Double.NaN
        var started = false
        return DoubleArray(x.size) { t ->
            val xt = x[t]
            if (!started) {
                if (!xt.isNaN()) { started = true; state = xt }
                state
            } else {
                state = if (state.isNaN()) xt else if (xt.isNaN()) state else alpha * xt + (1 - alpha) * state
                state
            }
        }
    }

    fun latch(enter: DoubleArray, exit: DoubleArray): DoubleArray {
        var state = 0.0
        return DoubleArray(enter.size) { i ->
            if (exit[i] != 0.0) state = 0.0 else if (enter[i] != 0.0) state = 1.0
            state
        }
    }

    fun cumsumSince(x: DoubleArray, start: DoubleArray): DoubleArray {
        val cs = cumsum(x)
        var last = 0
        return DoubleArray(x.size) { i ->
            if (start[i] != 0.0) last = i
            if (last > 0) cs[i] - (cs[last] - x[last]) else cs[i]
        }
    }
}

private fun intArg(v: Any?, line: Int): Int = toInt(v, line).toInt()

private fun opsModule(): PyModule {
    val m = LinkedHashMap<String, Any?>()
    m["where"] = PyCallable { a, _, l -> where(a[0], a[1], a[2], l) }
    m["isnan"] = PyCallable { a, _, l -> val v = a[0]; if (v is PyArr) PyArr(DoubleArray(v.size) { if (v.v[it].isNaN()) 1.0 else 0.0 }, true) else n(v, l).isNaN() }
    m["nan_to_num"] = PyCallable { a, kw, l -> val fill = n(kw["value"] ?: a.getOrNull(1) ?: 0.0, l); map1(a[0], l) { if (it.isNaN()) fill else it } }
    m["abs_"] = PyCallable { a, _, l -> map1(a[0], l) { abs(it) } }
    m["maximum"] = PyCallable { a, _, l -> map2(a[0], a[1], l) { x, y -> if (x.isNaN() || y.isNaN()) Double.NaN else max(x, y) } }
    m["minimum"] = PyCallable { a, _, l -> map2(a[0], a[1], l) { x, y -> if (x.isNaN() || y.isNaN()) Double.NaN else min(x, y) } }
    m["cumsum"] = PyCallable { a, _, l -> PyArr(Ops.cumsum(arr(a[0], l).v)) }
    m["cumprod"] = PyCallable { a, _, l -> var p = 1.0; val x = arr(a[0], l).v; PyArr(DoubleArray(x.size) { p *= x[it]; p }) }
    m["cummax"] = PyCallable { a, _, l -> var p = Double.NEGATIVE_INFINITY; val x = arr(a[0], l).v; PyArr(DoubleArray(x.size) { if (x[it].isNaN() || p.isNaN()) p = Double.NaN else p = max(p, x[it]); p }) }
    m["cumsum_since"] = PyCallable { a, _, l -> val x = arr(a[0], l); PyArr(Ops.cumsumSince(x.v, boolArr(a[1], x.size, l))) }
    m["shift"] = PyCallable { a, kw, l -> PyArr(Ops.shift(arr(a[0], l).v, intArg(a.getOrNull(1) ?: kw["n"] ?: 1L, l), n(a.getOrNull(2) ?: kw["fill"] ?: Double.NaN, l)), (a[0] as PyArr).bool && (a.getOrNull(2) ?: kw["fill"]) is Boolean) }
    m["window_sum"] = PyCallable { a, _, l -> PyArr(Ops.windowSum(arr(a[0], l).v, intArg(a[1], l))) }
    m["sma"] = PyCallable { a, _, l -> PyArr(Ops.sma(arr(a[0], l).v, intArg(a[1], l))) }
    m["rolling_std"] = PyCallable { a, _, l -> PyArr(Ops.rollingStd(arr(a[0], l).v, intArg(a[1], l))) }
    m["rolling_max"] = PyCallable { a, _, l -> PyArr(Ops.rolling(arr(a[0], l).v, intArg(a[1], l), true)) }
    m["rolling_min"] = PyCallable { a, _, l -> PyArr(Ops.rolling(arr(a[0], l).v, intArg(a[1], l), false)) }
    m["ewm"] = PyCallable { a, _, l -> PyArr(Ops.ewm(arr(a[0], l).v, n(a[1], l))) }
    m["ema"] = PyCallable { a, _, l -> PyArr(Ops.ewm(arr(a[0], l).v, 2.0 / (intArg(a[1], l) + 1))) }
    m["wilder"] = PyCallable { a, _, l -> PyArr(Ops.ewm(arr(a[0], l).v, 1.0 / intArg(a[1], l))) }
    m["latch"] = PyCallable { a, _, l ->
        val len = lengthOf(a[0], a[1])
        PyArr(Ops.latch(boolArr(a[0], len, l), boolArr(a[1], len, l)))
    }
    m["cross_above"] = PyCallable { a, _, l ->
        val len = lengthOf(a[0], a[1]); val x = arrOf(a[0], len, l); val y = arrOf(a[1], len, l)
        val px = Ops.shift(x, 1); val py = Ops.shift(y, 1)
        PyArr(DoubleArray(len) { if (x[it] > y[it] && px[it] <= py[it]) 1.0 else 0.0 }, true)
    }
    m["cross_below"] = PyCallable { a, _, l ->
        val len = lengthOf(a[0], a[1]); val x = arrOf(a[0], len, l); val y = arrOf(a[1], len, l)
        val px = Ops.shift(x, 1); val py = Ops.shift(y, 1)
        PyArr(DoubleArray(len) { if (x[it] < y[it] && px[it] >= py[it]) 1.0 else 0.0 }, true)
    }
    m["flag"] = PyCallable { a, _, l ->
        val len = lengthOf(*a.toTypedArray())
        val c = boolArr(a[0], len, l)
        val ins = a.drop(1).map { arrOf(it, len, l) }
        PyArr(DoubleArray(len) { i -> if (ins.any { it[i].isNaN() }) Double.NaN else if (c[i] != 0.0) 1.0 else 0.0 })
    }
    m["full"] = PyCallable { a, _, l -> PyArr(DoubleArray(shapeLen(a[0], l)) { n(a[1], l) }) }
    m["concat"] = PyCallable { a, _, l -> PyArr(iterate(a[0], l).flatMap { arr(it, l).v.toList() }.toDoubleArray()) }
    m["asarray"] = PyCallable { a, _, l -> toArray(a[0], l) }
    return PyModule("ops", m)
}

private fun shapeLen(v: Any?, line: Int): Int = when (v) {
    is PyTuple -> intArg(v.items.single(), line)
    else -> intArg(v, line)
}

private fun toArray(v: Any?, line: Int): PyArr = when (v) {
    is PyArr -> PyArr(v.v.copyOf(), v.bool)
    is PyList, is PyTuple -> {
        val items = iterate(v, line)
        PyArr(DoubleArray(items.size) { n(items[it] ?: Double.NaN, line) }, items.isNotEmpty() && items.all { it is Boolean })
    }
    else -> err("can't make an array of ${typeName(v)}", line)
}

private fun reduce(v: Any?, line: Int, nanAware: Boolean, f: (List<Double>) -> Double): Any? {
    val xs = when (v) { is PyArr -> v.v.toList(); else -> iterate(v, line).map { n(it, line) } }
    val use = if (nanAware) xs.filter { !it.isNaN() } else xs
    return if (!nanAware && xs.any { it.isNaN() }) Double.NaN else f(use)
}

private fun numpyModule(): PyModule {
    val m = LinkedHashMap<String, Any?>()
    m["nan"] = Double.NaN
    m["NaN"] = Double.NaN
    m["inf"] = Double.POSITIVE_INFINITY
    m["pi"] = kotlin.math.PI
    m["e"] = kotlin.math.E
    m["float64"] = FLOAT_TYPE
    m["float32"] = FLOAT_TYPE
    m["bool_"] = BOOL_TYPE
    m["where"] = PyCallable { a, _, l -> where(a[0], a[1], a[2], l) }
    for ((name, f) in listOf<Pair<String, (Double) -> Double>>(
        "abs" to { abs(it) }, "fabs" to { abs(it) }, "sqrt" to { sqrt(it) }, "log" to { kotlin.math.ln(it) }, "log10" to { kotlin.math.log10(it) },
        "log2" to { kotlin.math.log2(it) }, "log1p" to { kotlin.math.ln1p(it) }, "exp" to { kotlin.math.exp(it) }, "expm1" to { kotlin.math.expm1(it) },
        "sign" to { if (it.isNaN()) it else kotlin.math.sign(it) }, "floor" to { floor(it) }, "ceil" to { kotlin.math.ceil(it) },
        "tanh" to { kotlin.math.tanh(it) }, "sin" to { kotlin.math.sin(it) }, "cos" to { kotlin.math.cos(it) }, "arctan" to { kotlin.math.atan(it) },
        "square" to { it * it },
    )) m[name] = PyCallable { a, _, l -> map1(a[0], l, f) }
    m["round"] = PyCallable { a, kw, l -> val d = intArg(a.getOrNull(1) ?: kw["decimals"] ?: 0L, l); val s = 10.0.pow(d.toDouble()); map1(a[0], l) { kotlin.math.round(it * s) / s } }
    m["maximum"] = PyCallable { a, _, l -> map2(a[0], a[1], l) { x, y -> if (x.isNaN() || y.isNaN()) Double.NaN else max(x, y) } }
    m["minimum"] = PyCallable { a, _, l -> map2(a[0], a[1], l) { x, y -> if (x.isNaN() || y.isNaN()) Double.NaN else min(x, y) } }
    m["fmax"] = PyCallable { a, _, l -> map2(a[0], a[1], l) { x, y -> if (x.isNaN()) y else if (y.isNaN()) x else max(x, y) } }
    m["fmin"] = PyCallable { a, _, l -> map2(a[0], a[1], l) { x, y -> if (x.isNaN()) y else if (y.isNaN()) x else min(x, y) } }
    m["power"] = PyCallable { a, _, l -> map2(a[0], a[1], l) { x, y -> x.pow(y) } }
    m["clip"] = PyCallable { a, _, l -> val lo = a[1]?.let { n(it, l) } ?: Double.NEGATIVE_INFINITY; val hi = a[2]?.let { n(it, l) } ?: Double.POSITIVE_INFINITY; map1(a[0], l) { if (it.isNaN()) it else min(max(it, lo), hi) } }
    m["isnan"] = PyCallable { a, _, l -> val v = a[0]; if (v is PyArr) PyArr(DoubleArray(v.size) { if (v.v[it].isNaN()) 1.0 else 0.0 }, true) else n(v, l).isNaN() }
    m["isfinite"] = PyCallable { a, _, l -> val v = a[0]; if (v is PyArr) PyArr(DoubleArray(v.size) { if (v.v[it].isFinite()) 1.0 else 0.0 }, true) else n(v, l).isFinite() }
    m["nan_to_num"] = PyCallable { a, kw, l -> val fill = n(kw["nan"] ?: a.getOrNull(1) ?: 0.0, l); map1(a[0], l) { if (it.isNaN()) fill else it } }
    m["logical_and"] = PyCallable { a, _, l -> binop("&", a[0], a[1], l) }
    m["logical_or"] = PyCallable { a, _, l -> binop("|", a[0], a[1], l) }
    m["logical_not"] = PyCallable { a, _, l -> val x = arr(a[0], l); PyArr(DoubleArray(x.size) { if (x.v[it] != 0.0) 0.0 else 1.0 }, true) }
    m["zeros"] = PyCallable { a, _, l -> PyArr(DoubleArray(shapeLen(a[0], l))) }
    m["ones"] = PyCallable { a, _, l -> PyArr(DoubleArray(shapeLen(a[0], l)) { 1.0 }) }
    m["empty"] = PyCallable { a, _, l -> PyArr(DoubleArray(shapeLen(a[0], l)) { Double.NaN }) }
    m["full"] = PyCallable { a, _, l -> PyArr(DoubleArray(shapeLen(a[0], l)) { n(a[1], l) }) }
    m["zeros_like"] = PyCallable { a, _, l -> PyArr(DoubleArray(arr(a[0], l).size)) }
    m["ones_like"] = PyCallable { a, _, l -> PyArr(DoubleArray(arr(a[0], l).size) { 1.0 }) }
    m["empty_like"] = PyCallable { a, _, l -> PyArr(DoubleArray(arr(a[0], l).size) { Double.NaN }) }
    m["full_like"] = PyCallable { a, _, l -> PyArr(DoubleArray(arr(a[0], l).size) { n(a[1], l) }) }
    m["arange"] = PyCallable { a, _, l ->
        val (s, e, st) = when (a.size) { 1 -> Triple(0.0, n(a[0], l), 1.0); 2 -> Triple(n(a[0], l), n(a[1], l), 1.0); else -> Triple(n(a[0], l), n(a[1], l), n(a[2], l)) }
        val cnt = maxOf(0, kotlin.math.ceil((e - s) / st).toInt())
        PyArr(DoubleArray(cnt) { s + it * st })
    }
    m["array"] = PyCallable { a, _, l -> toArray(a[0], l) }
    m["asarray"] = PyCallable { a, _, l -> toArray(a[0], l) }
    m["cumsum"] = PyCallable { a, _, l -> PyArr(Ops.cumsum(arr(a[0], l).v)) }
    m["cumprod"] = PyCallable { a, _, l -> var p = 1.0; val x = arr(a[0], l).v; PyArr(DoubleArray(x.size) { p *= x[it]; p }) }
    m["sum"] = PyCallable { a, _, l -> reduce(a[0], l, false) { it.sum() } }
    m["nansum"] = PyCallable { a, _, l -> reduce(a[0], l, true) { it.sum() } }
    m["mean"] = PyCallable { a, _, l -> reduce(a[0], l, false) { it.average() } }
    m["nanmean"] = PyCallable { a, _, l -> reduce(a[0], l, true) { if (it.isEmpty()) Double.NaN else it.average() } }
    m["max"] = PyCallable { a, _, l -> reduce(a[0], l, false) { it.max() } }
    m["min"] = PyCallable { a, _, l -> reduce(a[0], l, false) { it.min() } }
    m["nanmax"] = PyCallable { a, _, l -> reduce(a[0], l, true) { it.maxOrNull() ?: Double.NaN } }
    m["nanmin"] = PyCallable { a, _, l -> reduce(a[0], l, true) { it.minOrNull() ?: Double.NaN } }
    m["std"] = PyCallable { a, kw, l -> val dd = intArg(kw["ddof"] ?: 0L, l); reduce(a[0], l, false) { xs -> val mu = xs.average(); sqrt(xs.sumOf { (it - mu) * (it - mu) } / (xs.size - dd)) } }
    m["nanstd"] = PyCallable { a, kw, l -> val dd = intArg(kw["ddof"] ?: 0L, l); reduce(a[0], l, true) { xs -> val mu = xs.average(); sqrt(xs.sumOf { (it - mu) * (it - mu) } / (xs.size - dd)) } }
    m["median"] = PyCallable { a, _, l -> reduce(a[0], l, false) { xs -> val s = xs.sorted(); if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 } }
    m["any"] = PyCallable { a, _, l -> iterate(a[0], l).any { truthy(it, l) } }
    m["all"] = PyCallable { a, _, l -> iterate(a[0], l).all { truthy(it, l) } }
    m["diff"] = PyCallable { a, kw, l ->
        val x = arr(a[0], l).v
        val pre = kw["prepend"]
        if (pre != null) { val p0 = n(pre, l); PyArr(DoubleArray(x.size) { if (it == 0) x[0] - p0 else x[it] - x[it - 1] }) }
        else PyArr(DoubleArray(maxOf(0, x.size - 1)) { x[it + 1] - x[it] })
    }
    m["concatenate"] = PyCallable { a, _, l -> PyArr(iterate(a[0], l).flatMap { toArray(it, l).v.toList() }.toDoubleArray()) }
    m["roll"] = PyCallable { a, _, l -> val x = arr(a[0], l).v; val k = intArg(a[1], l); val sz = x.size; PyArr(DoubleArray(sz) { x[((it - k) % sz + sz) % sz] }) }
    return PyModule("numpy", m)
}


internal val FLOAT_TYPE = Marker("float")

private fun mathModule(): PyModule = PyModule("math", linkedMapOf(
    "pi" to kotlin.math.PI, "e" to kotlin.math.E, "inf" to Double.POSITIVE_INFINITY, "nan" to Double.NaN,
    "sqrt" to PyCallable { a, _, l -> val x = n(a[0], l); if (x < 0) err("math domain error", l) else sqrt(x) },
    "log" to PyCallable { a, _, l -> val x = n(a[0], l); if (x <= 0) err("math domain error", l) else if (a.size > 1) kotlin.math.ln(x) / kotlin.math.ln(n(a[1], l)) else kotlin.math.ln(x) },
    "log10" to PyCallable { a, _, l -> kotlin.math.log10(n(a[0], l)) },
    "exp" to PyCallable { a, _, l -> kotlin.math.exp(n(a[0], l)) },
    "floor" to PyCallable { a, _, l -> floor(n(a[0], l)).toLong() },
    "ceil" to PyCallable { a, _, l -> kotlin.math.ceil(n(a[0], l)).toLong() },
    "fabs" to PyCallable { a, _, l -> abs(n(a[0], l)) },
    "isnan" to PyCallable { a, _, l -> n(a[0], l).isNaN() },
    "isfinite" to PyCallable { a, _, l -> n(a[0], l).isFinite() },
    "tanh" to PyCallable { a, _, l -> kotlin.math.tanh(n(a[0], l)) },
))

private fun paramCtor(integer: Boolean?) = PyCallable { a, kw, l ->
    val d = a.getOrNull(0) ?: kw["default"] ?: err("Param needs a default", l)
    PyParam(
        n(d, l), n(a.getOrNull(1) ?: kw["low"] ?: d, l), n(a.getOrNull(2) ?: kw["high"] ?: d, l),
        (a.getOrNull(3) ?: kw["description"])?.let { str(it) }.orEmpty(),
        integer ?: (kw["integer"] as? Boolean ?: false), kw["share"] as? Boolean ?: false,
    )
}

/** Resolves an import to what the phone provides; anything else is an error naming the module. */
internal fun scriptModule(name: String, line: Int): PyModule {
    val indicatorClasses: Map<String, Any?> = DESKTOP_CLASSES.mapValues { BuiltinIndicator(it.value) }
    val ops = opsModule()
    return when (name) {
        "tradebot.core.ops" -> ops
        "tradebot.core" -> PyModule("tradebot.core", linkedMapOf("ops" to ops))
        "tradebot" -> PyModule("tradebot", linkedMapOf())
        "tradebot.core.registry" -> PyModule(name, linkedMapOf("Param" to paramCtor(null), "IntParam" to paramCtor(true), "FloatParam" to paramCtor(false)))
        "tradebot.indicators.base" -> PyModule(name, linkedMapOf("BaseIndicator" to BASE_INDICATOR, "INDICATORS" to BuiltinIndicatorsRegistry, "Style" to PyCallable { _, _, _ -> null }, "is_screenable" to PyCallable { _, _, _ -> true }))
        "tradebot.algorithms.base" -> PyModule(name, linkedMapOf("BaseAlgorithm" to BASE_ALGORITHM))
        "numpy" -> numpyModule()
        "math" -> mathModule()
        "__future__", "typing", "dataclasses", "functools" -> PyModule(name, linkedMapOf("annotations" to null, "ClassVar" to null, "lru_cache" to null, "cache" to null))
        else -> when {
            name.startsWith("tradebot.indicators") -> PyModule(name, LinkedHashMap(indicatorClasses))
            else -> err("the module '$name' isn't available on the phone (scripts may use tradebot.core.ops, numpy, math and the built-in indicators)", line)
        }
    }
}

internal val BUILTINS: Map<String, Any?> = linkedMapOf(
    "len" to PyCallable { a, _, l -> when (val v = a[0]) { is PyArr -> v.size.toLong(); is PyOhlc -> v.o.size.toLong(); is String -> v.length.toLong(); else -> iterate(v, l).size.toLong() } },
    "range" to PyCallable { a, _, l ->
        val (s, e, st) = when (a.size) { 1 -> Triple(0L, toInt(a[0], l), 1L); 2 -> Triple(toInt(a[0], l), toInt(a[1], l), 1L); else -> Triple(toInt(a[0], l), toInt(a[1], l), toInt(a[2], l)) }
        if (st == 0L) err("range() step must not be zero", l)
        PyList((if (st > 0) (s until e step st) else (s downTo e + 1 step -st)).map { it as Any? }.toMutableList())
    },
    "abs" to PyCallable { a, _, l -> when (val v = a[0]) { is Long -> abs(v); is PyArr -> PyArr(DoubleArray(v.size) { abs(v.v[it]) }); else -> abs(n(v, l)) } },
    "min" to PyCallable { a, kw, l -> val xs = if (a.size == 1) iterate(a[0], l) else a; xs.minWithOrNull { x, y -> if (truthy(compare("<", x, y, l), l)) -1 else if (truthy(compare(">", x, y, l), l)) 1 else 0 } ?: kw["default"] ?: err("min() of nothing", l) },
    "max" to PyCallable { a, kw, l -> val xs = if (a.size == 1) iterate(a[0], l) else a; xs.maxWithOrNull { x, y -> if (truthy(compare("<", x, y, l), l)) -1 else if (truthy(compare(">", x, y, l), l)) 1 else 0 } ?: kw["default"] ?: err("max() of nothing", l) },
    "sum" to PyCallable { a, _, l -> iterate(a[0], l).fold(a.getOrNull(1) ?: 0L) { acc: Any?, x -> binop("+", acc, x, l) } },
    "int" to PyCallable { a, _, l -> when (val v = a.getOrNull(0) ?: 0L) { is String -> v.trim().toLongOrNull() ?: err("int() can't read '$v'", l); is Double -> if (v.isFinite()) v.toLong() else err("can't convert $v to int", l); else -> toInt(v, l) } },
    "float" to PyCallable { a, _, l -> when (val v = a.getOrNull(0) ?: 0.0) { is String -> when (v.trim().lowercase()) { "nan" -> Double.NaN; "inf", "+inf" -> Double.POSITIVE_INFINITY; "-inf" -> Double.NEGATIVE_INFINITY; else -> v.trim().toDoubleOrNull() ?: err("float() can't read '$v'", l) }; else -> n(v, l) } },
    "bool" to PyCallable { a, _, l -> truthy(a.getOrNull(0), l) },
    "str" to PyCallable { a, _, _ -> str(a.getOrNull(0) ?: "") },
    "round" to PyCallable { a, _, l ->
        val x = n(a[0], l)
        if (a.size < 2 || a[1] == null) kotlin.math.round(x).toLong() else { val s = 10.0.pow(toInt(a[1], l).toDouble()); kotlin.math.round(x * s) / s }
    },
    "list" to PyCallable { a, _, l -> PyList(if (a.isEmpty()) mutableListOf() else iterate(a[0], l).toMutableList()) },
    "tuple" to PyCallable { a, _, l -> PyTuple(if (a.isEmpty()) emptyList() else iterate(a[0], l)) },
    "dict" to PyCallable { a, kw, l -> PyDict(LinkedHashMap<Any?, Any?>().also { d -> (a.getOrNull(0) as? PyDict)?.let { d.putAll(it.map) }; kw.forEach { (k, v) -> d[k] = v } }) },
    "enumerate" to PyCallable { a, kw, l -> val s = toInt(a.getOrNull(1) ?: kw["start"] ?: 0L, l); PyList(iterate(a[0], l).mapIndexed { i, v -> PyTuple(listOf(s + i, v)) as Any? }.toMutableList()) },
    "zip" to PyCallable { a, _, l -> val ls = a.map { iterate(it, l) }; PyList((0 until (ls.minOfOrNull { it.size } ?: 0)).map { i -> PyTuple(ls.map { it[i] }) as Any? }.toMutableList()) },
    "sorted" to PyCallable { a, kw, l -> PyList(iterate(a[0], l).sortedWith { x, y -> if (truthy(compare("<", x, y, l), l)) -1 else if (truthy(compare(">", x, y, l), l)) 1 else 0 }.let { if (kw["reverse"] == true) it.reversed() else it }.toMutableList()) },
    "reversed" to PyCallable { a, _, l -> PyList(iterate(a[0], l).reversed().toMutableList()) },
    "any" to PyCallable { a, _, l -> iterate(a[0], l).any { truthy(it, l) } },
    "all" to PyCallable { a, _, l -> iterate(a[0], l).all { truthy(it, l) } },
    "isinstance" to PyCallable { a, _, l -> val t = a[1]; when { t === FLOAT_TYPE -> a[0] is Double; t === BOOL_TYPE -> a[0] is Boolean; else -> false } },
    "print" to PyCallable { _, _, _ -> null },
    "ValueError" to PyCallable { a, _, _ -> PyObject(PyClass("ValueError", emptyList(), linkedMapOf()), linkedMapOf("message" to a.getOrNull(0))) },
    "classmethod" to PyCallable { a, _, _ -> ClassMethod(a[0] as PyFunction) },
    "staticmethod" to PyCallable { a, _, _ -> StaticMethod(a[0] as PyFunction) },
    "object" to Marker("object"),
    "NotImplementedError" to PyCallable { a, _, _ -> PyObject(PyClass("NotImplementedError", emptyList(), linkedMapOf()), linkedMapOf("message" to a.getOrNull(0))) },
)
