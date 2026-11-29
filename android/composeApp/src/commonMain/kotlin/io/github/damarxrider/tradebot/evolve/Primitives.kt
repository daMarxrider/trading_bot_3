// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.backtest.causalOutputs
import io.github.damarxrider.tradebot.indicators.Indicator
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import io.github.damarxrider.tradebot.indicators.ema
import io.github.damarxrider.tradebot.indicators.rollingMax
import io.github.damarxrider.tradebot.indicators.rollingMin
import io.github.damarxrider.tradebot.indicators.rollingStd
import io.github.damarxrider.tradebot.indicators.shift
import io.github.damarxrider.tradebot.indicators.sma
import io.github.damarxrider.tradebot.indicators.wilder
import kotlin.math.abs

/*
 * The building blocks evolved rules are made of (desktop #83, src/tradebot/evolve/primitives.py): a strongly typed
 * primitive set. Every sub-rule has a unit and a primitive only accepts the units it makes sense for, so every tree is a
 * valid rule that means the same on every symbol: bool (conditions), price (compared with prices only), osc (0-100),
 * ratio (0.05 = 5 %), dist (an ATR-like distance), volume, money (price × volume), and an indicator's own unit.
 * Constants (windows, lags, levels, indicator parameters) are leaves with a search range.
 */

const val BOOL = "bool"
const val PRICE = "price"
const val OSC = "osc"
const val RATIO = "ratio"
const val DIST = "dist"
const val VOLUME = "volume"
const val MONEY = "money"

val WINDOW = ParamSpec("window", 20.0, 2.0, 200.0, "candles", integer = true)
val LAG = ParamSpec("lag", 1.0, 1.0, 20.0, "candles back", integer = true)
val MULT = ParamSpec("mult", 2.0, -6.0, 6.0, "multiple of the ATR")
val FRACTION = ParamSpec("fraction", 0.05, 0.005, 0.5, "fraction of the price (0.05 = 5 %)")
val HOLD = ParamSpec("hold", 10.0, 1.0, 250.0, "candles in the trade", integer = true)
val FACTOR = ParamSpec("factor", 1.0, -5.0, 5.0, "constant")
val LEVELS = mapOf(OSC to ParamSpec("level", 50.0, 0.0, 100.0, "level"), RATIO to ParamSpec("level", 0.0, -0.2, 0.2, "level"))
val SCRATCH_LEVELS = LEVELS + (RATIO to ParamSpec("level", 0.0, -1.0, 1.0, "level"))

/** A value while evaluating: a number (a constant), a series, or a condition per candle. */
sealed interface V {
    class Num(val v: Double) : V
    class Arr(val a: DoubleArray) : V
    class Bool(val b: BooleanArray) : V
}

fun V.arr(n: Int): DoubleArray = when (this) {
    is V.Arr -> a
    is V.Num -> DoubleArray(n) { v }
    is V.Bool -> DoubleArray(n) { if (b[it]) 1.0 else 0.0 }
}

fun V.bools(): BooleanArray = (this as V.Bool).b
fun V.num(): Double = (this as V.Num).v

/** The trade an exit rule looks at, cut to the candles from the entry on (position 0 = the entry candle). */
class Trade(close: DoubleArray, val start: Int) {
    val close: DoubleArray = close.copyOfRange(start, close.size)
    val entryPrice = close[start]
    val bars: DoubleArray = DoubleArray(this.close.size) { it.toDouble() }

    fun cut(v: V): V = when (v) {
        is V.Arr -> V.Arr(v.a.copyOfRange(start, v.a.size))
        is V.Bool -> V.Bool(v.b.copyOfRange(start, v.b.size))
        is V.Num -> v
    }

    fun stop(f: Double) = V.Bool(BooleanArray(close.size) { close[it] < entryPrice * (1 - f) })
    fun target(f: Double) = V.Bool(BooleanArray(close.size) { close[it] > entryPrice * (1 + f) })
    fun trail(f: Double): V.Bool {
        var peak = Double.NEGATIVE_INFINITY
        return V.Bool(BooleanArray(close.size) { peak = maxOf(peak, close[it]); close[it] < peak * (1 - f) })
    }
}

/** A from-scratch formula divided a non-zero value by zero (or overflowed): the program is rejected. */
class Undefined(message: String) : ArithmeticException(message)

/**
 * One function of the rule language. [args] holds a unit (String) for every sub-rule and a [ParamSpec] for every
 * constant; [kind]: "op" (the argument values), "data" (the candles and constants), "state" (the open trade and
 * constants), "indicator" (output [indicator].second of indicator [indicator].first), "module" (the tree [body]).
 */
class Primitive(
    val name: String,
    val ret: String,
    val args: List<Any>,
    val fn: ((List<V>, Int) -> V)?,
    val text: String,
    val kind: String = "op",
    val weight: Double = 1.0,
    val prec: Int = 9,
    val indicator: Triple<String, String, List<String>>? = null,
    val tf: String? = null,
    val dataFn: ((Ohlc, List<V>) -> V)? = null,
    val stateFn: ((Trade, List<V>) -> V)? = null,
    val body: Node? = null,
    val slots: List<List<List<Int>>> = emptyList(),
) {
    val family: String get() = name.substringBefore(':')
    val subrules: List<Int> get() = args.indices.filter { args[it] is String }
    val terminal: Boolean get() = subrules.isEmpty()

    fun withWeight(w: Double) = Primitive(name, ret, args, fn, text, kind, w, prec, indicator, tf, dataFn, stateFn, body, slots)
    override fun toString() = name
}

val COMMUTATIVE = setOf("and", "or", "max", "min", "mid", "add", "mul")
val COMPARISONS = setOf("gt", "lt", "crosses_above", "crosses_below")
val LEVEL_COMPARISONS = setOf("above", "below", "crosses_above_level", "crosses_below_level")

// -- series helpers (desktop core.ops and evolve.runtime) -------------------------------------------------------
private fun n(args: List<V>) = args.firstOrNull { it !is V.Num }?.let { (it as? V.Arr)?.a?.size ?: (it as V.Bool).b.size } ?: 0
private fun map2(a: DoubleArray, b: DoubleArray, f: (Double, Double) -> Double) = DoubleArray(a.size) { f(a[it], b[it]) }
private fun cmp(a: DoubleArray, b: DoubleArray, f: (Double, Double) -> Boolean) = V.Bool(BooleanArray(a.size) { f(a[it], b[it]) })

fun crossAbove(a: DoubleArray, b: DoubleArray): V.Bool {
    val pa = shift(a, 1)
    val pb = shift(b, 1)
    return V.Bool(BooleanArray(a.size) { a[it] > b[it] && pa[it] <= pb[it] })
}

fun crossBelow(a: DoubleArray, b: DoubleArray): V.Bool {
    val pa = shift(a, 1)
    val pb = shift(b, 1)
    return V.Bool(BooleanArray(a.size) { a[it] < b[it] && pa[it] >= pb[it] })
}

private fun where(c: BooleanArray, a: V, b: V, n: Int): V =
    if (a is V.Bool && b is V.Bool) V.Bool(BooleanArray(n) { if (c[it]) a.b[it] else b.b[it] })
    else { val x = a.arr(n); val y = b.arr(n); V.Arr(DoubleArray(n) { if (c[it]) x[it] else y[it] }) }

/** a / b with NaN where b is 0 (the desktop's `rt.div`). */
fun div(a: DoubleArray, b: DoubleArray) = DoubleArray(a.size) { if (b[it] == 0.0) Double.NaN else a[it] / b[it] }

/** [div] while evolving: x / 0 with x != 0 rejects the program; 0 / 0 is a gap. */
fun divChecked(a: DoubleArray, b: DoubleArray): DoubleArray {
    for (i in a.indices) if (b[i] == 0.0 && a[i] != 0.0 && !a[i].isNaN()) throw Undefined("division by zero")
    return finite(div(a, b))
}

fun finite(x: DoubleArray): DoubleArray {
    if (x.any { it.isInfinite() }) throw Undefined("overflow")
    return x
}

private fun win(v: V) = v.num().toInt()

// -- the primitive families ---------------------------------------------------------------------------------
private fun generic(u: String, level: ParamSpec?, scratch: Boolean = false): List<Primitive> {
    val out = mutableListOf<Primitive>()
    if (scratch) out += Primitive("wilder:$u", u, listOf(u, WINDOW), { a, n -> V.Arr(wilder(a[0].arr(n), win(a[1]))) }, "wilder({0}, {1})", weight = 0.5)
    out += listOf(
        Primitive("sma:$u", u, listOf(u, WINDOW), { a, n -> V.Arr(sma(a[0].arr(n), win(a[1]))) }, "sma({0}, {1})", weight = 0.5),
        Primitive("ema:$u", u, listOf(u, WINDOW), { a, n -> V.Arr(ema(a[0].arr(n), win(a[1]))) }, "ema({0}, {1})", weight = 0.5),
        Primitive("highest:$u", u, listOf(u, WINDOW), { a, n -> V.Arr(rollingMax(a[0].arr(n), win(a[1]))) }, "highest({0}, {1})", weight = 0.35),
        Primitive("lowest:$u", u, listOf(u, WINDOW), { a, n -> V.Arr(rollingMin(a[0].arr(n), win(a[1]))) }, "lowest({0}, {1})", weight = 0.35),
        Primitive("shift:$u", u, listOf(u, LAG), { a, n -> V.Arr(shift(a[0].arr(n), win(a[1]))) }, "shift({0}, {1})", weight = 0.3),
        Primitive("max:$u", u, listOf(u, u), { a, n -> V.Arr(map2(a[0].arr(n), a[1].arr(n)) { x, y -> if (x.isNaN() || y.isNaN()) Double.NaN else maxOf(x, y) }) }, "max({0}, {1})", weight = 0.15),
        Primitive("min:$u", u, listOf(u, u), { a, n -> V.Arr(map2(a[0].arr(n), a[1].arr(n)) { x, y -> if (x.isNaN() || y.isNaN()) Double.NaN else minOf(x, y) }) }, "min({0}, {1})", weight = 0.15),
        Primitive("if_else:$u", u, listOf(BOOL, u, u), { a, n -> where(a[0].bools(), a[1], a[2], n) }, "if_else({0}, {1}, {2})", weight = 0.1),
        Primitive("gt:$u", BOOL, listOf(u, u), { a, n -> cmp(a[0].arr(n), a[1].arr(n)) { x, y -> x > y } }, "{0} > {1}", prec = 4),
        Primitive("lt:$u", BOOL, listOf(u, u), { a, n -> cmp(a[0].arr(n), a[1].arr(n)) { x, y -> x < y } }, "{0} < {1}", prec = 4),
        Primitive("crosses_above:$u", BOOL, listOf(u, u), { a, n -> crossAbove(a[0].arr(n), a[1].arr(n)) }, "crosses_above({0}, {1})"),
        Primitive("crosses_below:$u", BOOL, listOf(u, u), { a, n -> crossBelow(a[0].arr(n), a[1].arr(n)) }, "crosses_below({0}, {1})"),
    )
    if (level != null) {
        out += listOf(
            Primitive("above:$u", BOOL, listOf(u, level), { a, n -> cmp(a[0].arr(n), a[1].arr(n)) { x, y -> x > y } }, "{0} > {1}", prec = 4),
            Primitive("below:$u", BOOL, listOf(u, level), { a, n -> cmp(a[0].arr(n), a[1].arr(n)) { x, y -> x < y } }, "{0} < {1}", prec = 4),
            Primitive("crosses_above_level:$u", BOOL, listOf(u, level), { a, n ->
                val x = a[0].arr(n); val lv = a[1].num(); val p = shift(x, 1)
                V.Bool(BooleanArray(n) { x[it] > lv && p[it] <= lv })
            }, "crosses_above({0}, {1})"),
            Primitive("crosses_below_level:$u", BOOL, listOf(u, level), { a, n ->
                val x = a[0].arr(n); val lv = a[1].num(); val p = shift(x, 1)
                V.Bool(BooleanArray(n) { x[it] < lv && p[it] >= lv })
            }, "crosses_below({0}, {1})"),
        )
    }
    return out
}

private fun field(name: String, unit: String = PRICE) = Primitive(name, unit, emptyList(), null, name, kind = "data", dataFn = { o, _ ->
    V.Arr(when (name) { "open" -> o.open; "high" -> o.high; "low" -> o.low; "close" -> o.close; else -> o.volume })
})

private fun change(x: DoubleArray, k: Int): DoubleArray = shift(x, k).let { p -> DoubleArray(x.size) { x[it] / p[it] - 1 } }

private fun core(units: Set<String>): List<Primitive> {
    val out = mutableListOf<Primitive>()
    out += listOf("open", "high", "low", "close").map { field(it) } + field("volume", VOLUME)
    out += listOf(
        Primitive("always", BOOL, emptyList(), null, "always", kind = "data", weight = 0.0, dataFn = { o, _ -> V.Bool(BooleanArray(o.size) { true }) }),
        Primitive("never", BOOL, emptyList(), null, "never", kind = "data", weight = 0.0, dataFn = { o, _ -> V.Bool(BooleanArray(o.size)) }),
        Primitive("and", BOOL, listOf(BOOL, BOOL), { a, _ -> val x = a[0].bools(); val y = a[1].bools(); V.Bool(BooleanArray(x.size) { x[it] && y[it] }) }, "{0} and {1}", weight = 1.5, prec = 2),
        Primitive("or", BOOL, listOf(BOOL, BOOL), { a, _ -> val x = a[0].bools(); val y = a[1].bools(); V.Bool(BooleanArray(x.size) { x[it] || y[it] }) }, "{0} or {1}", weight = 1.2, prec = 1),
        Primitive("not", BOOL, listOf(BOOL), { a, _ -> val x = a[0].bools(); V.Bool(BooleanArray(x.size) { !x[it] }) }, "not {0}", weight = 0.4, prec = 3),
        Primitive("if_else:bool", BOOL, listOf(BOOL, BOOL, BOOL), { a, n -> where(a[0].bools(), a[1], a[2], n) }, "if_else({0}, {1}, {2})", weight = 0.1),
        Primitive("held", BOOL, listOf(HOLD), null, "bars_in_trade >= {0}", kind = "state", weight = 0.4, prec = 4,
            stateFn = { t, a -> V.Bool(BooleanArray(t.bars.size) { t.bars[it] >= a[0].num() }) }),
        Primitive("stop", BOOL, listOf(FRACTION), null, "stop_loss({0})", kind = "state", weight = 0.4, stateFn = { t, a -> t.stop(a[0].num()) }),
        Primitive("target", BOOL, listOf(FRACTION), null, "take_profit({0})", kind = "state", weight = 0.3, stateFn = { t, a -> t.target(a[0].num()) }),
        Primitive("trail", BOOL, listOf(FRACTION), null, "trailing_stop({0})", kind = "state", weight = 0.4, stateFn = { t, a -> t.trail(a[0].num()) }),
        Primitive("mid:price", PRICE, listOf(PRICE, PRICE), { a, n -> V.Arr(map2(a[0].arr(n), a[1].arr(n)) { x, y -> (x + y) / 2 }) }, "mid({0}, {1})", weight = 0.15),
        Primitive("change:ratio", RATIO, listOf(PRICE, WINDOW), { a, n -> V.Arr(change(a[0].arr(n), win(a[1]))) }, "change({0}, {1})"),
        Primitive("gap:ratio", RATIO, listOf(PRICE, PRICE), { a, n -> V.Arr(map2(a[0].arr(n), a[1].arr(n)) { x, y -> x / y - 1 }) }, "gap({0}, {1})"),
        Primitive("volatility:ratio", RATIO, listOf(WINDOW), null, "volatility({0})", kind = "data", weight = 0.5,
            dataFn = { o, a -> V.Arr(rollingStd(change(o.close, 1), win(a[0]))) }),
        Primitive("add:ratio", RATIO, listOf(RATIO, RATIO), { a, n -> V.Arr(map2(a[0].arr(n), a[1].arr(n)) { x, y -> x + y }) }, "{0} + {1}", weight = 0.15, prec = 5),
        Primitive("sub:ratio", RATIO, listOf(RATIO, RATIO), { a, n -> V.Arr(map2(a[0].arr(n), a[1].arr(n)) { x, y -> x - y }) }, "{0} - {1}", weight = 0.15, prec = 5),
        Primitive("abs:ratio", RATIO, listOf(RATIO), { a, n -> V.Arr(a[0].arr(n).let { x -> DoubleArray(x.size) { abs(x[it]) } }) }, "abs({0})", weight = 0.15),
    )
    if (DIST in units) out += Primitive("offset:price", PRICE, listOf(PRICE, DIST, MULT), { a, n ->
        val p = a[0].arr(n); val d = a[1].arr(n); val k = a[2].num(); V.Arr(DoubleArray(n) { p[it] + k * d[it] })
    }, "{0} + {2} * {1}", weight = 0.4, prec = 5)
    out += Primitive("gap:volume", RATIO, listOf(VOLUME, VOLUME), { a, n -> V.Arr(div(a[0].arr(n), a[1].arr(n)).let { r -> DoubleArray(r.size) { r[it] - 1 } }) }, "gap({0}, {1})", weight = 0.4)
    return out
}

// -- from scratch (#100) ----------------------------------------------------------------------------------
private val DIMENSION = mapOf(PRICE to Triple(1, 0, true), DIST to Triple(1, 0, false), RATIO to Triple(0, 0, false), VOLUME to Triple(0, 1, false), MONEY to Triple(1, 1, false))
private val ARITH = linkedMapOf("add" to "+", "sub" to "-", "mul" to "*", "div" to "/")

/** The unit of a op b by dimensional analysis (prices are points, distances differences), or null (desktop `arith_unit`). */
fun arithUnit(op: String, a: String, b: String): String? {
    val (pa, va, la) = DIMENSION[a] ?: return null
    val (pb, vb, lb) = DIMENSION[b] ?: return null
    if (op !in ARITH) return null
    val power: Int
    val volume: Int
    val level: Boolean
    when (op) {
        "add", "sub" -> {
            if (pa != pb || va != vb || (la && lb && op == "add") || (lb && !la)) return null
            power = pa
            volume = va
            level = if (op == "add") la || lb else la && !lb
        }
        "mul" -> {
            power = pa + pb
            volume = va + vb
            level = (la || lb) && !(va != 0 || vb != 0)
            if (la && lb || volume > 1) return null
        }
        else -> {
            power = pa - pb
            volume = va - vb
            level = la && !lb || (power == 1 && volume == 0 && va > 0)
        }
    }
    return mapOf(Triple(0, 0, false) to RATIO, Triple(1, 0, true) to PRICE, Triple(1, 0, false) to DIST, Triple(0, 1, false) to VOLUME, Triple(1, 1, false) to MONEY)[Triple(power, volume, level)]
}

private fun arithmetic(): List<Primitive> {
    val order = listOf(PRICE, DIST, RATIO, VOLUME, MONEY)
    val out = mutableListOf<Primitive>()
    for ((op, sign) in ARITH) for (a in order) for (b in order) {
        if ((op == "add" || op == "mul") && order.indexOf(b) < order.indexOf(a)) continue
        val ret = arithUnit(op, a, b) ?: continue
        val f: (List<V>, Int) -> V = when (op) {
            "add" -> { x, n -> V.Arr(map2(x[0].arr(n), x[1].arr(n)) { p, q -> p + q }) }
            "sub" -> { x, n -> V.Arr(map2(x[0].arr(n), x[1].arr(n)) { p, q -> p - q }) }
            "mul" -> { x, n -> V.Arr(finite(map2(x[0].arr(n), x[1].arr(n)) { p, q -> p * q })) }
            else -> { x, n -> V.Arr(divChecked(x[0].arr(n), x[1].arr(n))) }
        }
        out += Primitive("$op:$a,$b", ret, listOf(a, b), f, "{0} $sign {1}", weight = 0.3, prec = if (op == "add" || op == "sub") 5 else 6)
    }
    return out
}

private fun scratchCore(): List<Primitive> {
    val c = core(emptySet()).associateBy { it.name }
    val keep = listOf("open", "high", "low", "close", "volume", "always", "never", "and", "or", "not", "if_else:bool", "held", "stop", "target", "trail", "mid:price")
    val out = keep.map { c.getValue(it) }.toMutableList()
    out += listOf(
        Primitive("const:ratio", RATIO, listOf(FACTOR), null, "{0}", kind = "data", weight = 0.6, dataFn = { o, a -> V.Arr(DoubleArray(o.size) { a[0].num() }) }),
        Primitive("pct:osc", OSC, listOf(RATIO), { a, n -> V.Arr(a[0].arr(n).let { x -> DoubleArray(n) { 100 * x[it] } }) }, "100 * {0}", weight = 0.4, prec = 6),
        Primitive("squash:osc", OSC, listOf(RATIO), { a, n -> V.Arr(a[0].arr(n).let { x -> DoubleArray(n) { 100 * x[it] / (1 + abs(x[it])) } }) }, "squash({0})", weight = 0.3),
    )
    out += arithmetic()
    for (u in listOf(PRICE, DIST, RATIO, VOLUME, MONEY)) {
        val spread = if (u == PRICE) DIST else u
        out += Primitive("diff:$u", spread, listOf(u, LAG), { a, n -> val x = a[0].arr(n); val p = shift(x, win(a[1])); V.Arr(DoubleArray(n) { x[it] - p[it] }) }, "diff({0}, {1})", weight = 0.5)
        out += Primitive("rolling_std:$u", spread, listOf(u, WINDOW), { a, n -> V.Arr(rollingStd(a[0].arr(n), win(a[1]))) }, "rolling_std({0}, {1})", weight = 0.3)
        if (u != PRICE) {
            out += Primitive("rolling_sum:$u", u, listOf(u, WINDOW), { a, n -> val w = win(a[1]); V.Arr(sma(a[0].arr(n), w).let { s -> DoubleArray(n) { s[it] * w } }) }, "rolling_sum({0}, {1})", weight = 0.3)
            out += Primitive("pos:$u", u, listOf(u), { a, n -> V.Arr(a[0].arr(n).let { x -> DoubleArray(n) { if (x[it] < 0) 0.0 else x[it] } }) }, "pos({0})", weight = 0.4)
            out += Primitive("neg:$u", u, listOf(u), { a, n -> V.Arr(a[0].arr(n).let { x -> DoubleArray(n) { if (x[it] > 0) 0.0 else -x[it] } }) }, "neg({0})", weight = 0.4)
            out += Primitive("abs:$u", u, listOf(u), { a, n -> V.Arr(a[0].arr(n).let { x -> DoubleArray(n) { abs(x[it]) } }) }, "abs({0})", weight = 0.3)
        }
    }
    return out
}

/** A module [name] standing for [body]; parameter i fills the constants at [slots] i (desktop `module_primitive`). */
fun modulePrimitive(name: String, body: Node, slots: List<List<List<Int>>>, specs: List<ParamSpec>): Primitive {
    val args = specs.indices.joinToString(", ") { "{$it}" }
    return Primitive(name, body.unit!!, specs, null, if (specs.isNotEmpty()) "$name($args)" else name, kind = "module", body = body, slots = slots)
}

// -- indicators ---------------------------------------------------------------------------------------
/**
 * What an indicator output measures for the rules (desktop `output_unit` over its declared `units`), copied from the
 * desktop so the two agree (EvolveGoldenTest checks it); null = not usable in rules.
 */
val OUTPUT_UNITS: Map<String, Map<String, String>> = mapOf(
    "active_addresses" to mapOf("value" to "addresses"), "adx" to mapOf("adx" to OSC, "plus_di" to OSC, "minus_di" to OSC),
    "atr" to mapOf("value" to DIST), "avwap" to mapOf("value" to PRICE), "bbands" to mapOf("upper" to PRICE, "middle" to PRICE, "lower" to PRICE),
    "cci" to mapOf("value" to "cci"), "donchian" to mapOf("upper" to PRICE, "lower" to PRICE), "ema" to mapOf("value" to PRICE),
    "exchange_netflow" to mapOf("value" to "USD"), "fear_greed" to mapOf("value" to OSC), "funding" to mapOf("value" to "funding"),
    "halving" to mapOf("days" to "halving", "days_to_next" to "halving"),
    "ichimoku" to mapOf("conversion" to PRICE, "base" to PRICE, "span_a" to PRICE, "span_b" to PRICE),
    "keltner" to mapOf("upper" to PRICE, "middle" to PRICE, "lower" to PRICE), "ma_cross" to mapOf("fast" to PRICE, "slow" to PRICE),
    "macd" to mapOf("macd" to "macd", "signal" to "macd", "hist" to "macd"), "mfi" to mapOf("value" to OSC), "momentum" to mapOf("value" to DIST),
    "mvrv" to mapOf("value" to OSC), "news_sentiment" to mapOf("value" to "news_sentiment"), "obv" to mapOf("value" to VOLUME, "sma" to VOLUME),
    "oi_change" to mapOf("value" to "oi_change"), "open_interest" to mapOf("value" to "open_interest"),
    "pivots" to mapOf("p" to PRICE, "r1" to PRICE, "r2" to PRICE, "s1" to PRICE, "s2" to PRICE), "psar" to mapOf("up" to PRICE, "down" to PRICE, "trend" to "direction"),
    "regime" to mapOf("trend" to "regime", "volatility" to "regime"), "roc" to mapOf("value" to "percent"), "rsi" to mapOf("value" to OSC),
    "sma" to mapOf("value" to PRICE), "ssw" to mapOf("fast" to "ssw", "slow" to "ssw", "lower" to "ssw", "first_drop" to "ssw", "ath" to "ssw"),
    "stoch" to mapOf("k" to OSC, "d" to OSC), "supertrend" to mapOf("up" to PRICE, "down" to PRICE, "direction" to "direction"),
    "support_resistance" to mapOf("support" to PRICE, "resistance" to PRICE), "volume" to mapOf("volume" to VOLUME, "sma" to VOLUME),
    "volume_profile" to mapOf("poc" to PRICE, "vah" to PRICE, "val" to PRICE), "volume_ratio" to mapOf("value" to RATIO), "vwap" to mapOf("value" to PRICE),
    "williams_r" to mapOf("value" to "willr"),
)

/** (indicator, output, unit) of every usable output of [names] (default: all but the crypto market data ones). */
fun indicatorOutputs(names: List<String>? = null): List<Triple<Indicator, String, String>> {
    val inds = names?.map { Indicators[it] } ?: Indicators.all.filter { it.marketData.isEmpty() }
    return inds.flatMap { ind -> OUTPUT_UNITS[ind.id].orEmpty().filterKeys { it in causalOutputs(ind) }.map { (o, u) -> Triple(ind, o, u) } }
}

private fun indicatorPrim(ind: Indicator, output: String, unit: String, tf: String? = null): Primitive {
    val keys = ind.params.map { it.name }
    val args = (keys.indices.map { "{$it}" } + listOfNotNull(tf?.let { "tf=$it" })).joinToString(", ")
    val call = if (args.isNotEmpty()) "${ind.id}($args)" else ind.id
    val text = if (ind.plotOutputs == listOf("value")) call else "$call.$output"
    val name = if (tf != null) "${ind.id}.$output@$tf:$unit" else "${ind.id}.$output:$unit"
    return Primitive(name, unit, ind.params, null, text, kind = "indicator", indicator = Triple(ind.id, output, keys), tf = tf)
}

private fun levelOf(unit: String, ind: Indicator?): ParamSpec? {
    LEVELS[unit]?.let { return it }
    if (ind != null && ind.levels.isNotEmpty()) {
        val lo = ind.levels.min()
        val hi = ind.levels.max()
        return ParamSpec("level", (lo + hi) / 2, lo, hi, "level")
    }
    return null
}

private fun minDepths(prims: List<Primitive>): Map<String, Int> {
    val unitDepth = HashMap<String, Int>()
    val primDepth = HashMap<String, Int>()
    var changed = true
    while (changed) {
        changed = false
        for (p in prims) {
            val subs = p.subrules.map { p.args[it] as String }
            if (subs.all { it in unitDepth }) {
                val d = 1 + (subs.maxOfOrNull { unitDepth.getValue(it) } ?: 0)
                if (d < (primDepth[p.name] ?: Int.MAX_VALUE)) {
                    primDepth[p.name] = d
                    changed = true
                }
                if (p.weight > 0 && d < (unitDepth[p.ret] ?: Int.MAX_VALUE)) {
                    unitDepth[p.ret] = d
                    changed = true
                }
            }
        }
    }
    return primDepth
}

/** The primitives of one search, by name and by unit, with the depth each needs (desktop `PrimitiveSet`). */
class PrimitiveSet(all: List<Primitive>, val state: Boolean = true, val scratch: Boolean = false) {
    private val usable = all.filter { state || it.kind != "state" }
    val minDepth = minDepths(usable)
    val entryDepth = minDepths(usable.filter { it.kind != "state" })
    val primitives = usable.filter { it.name in minDepth }
    val byName = primitives.associateBy { it.name }
    private val byRet = primitives.groupBy { it.ret }

    operator fun get(name: String): Primitive = byName.getValue(name)
    operator fun contains(name: String) = name in byName

    fun candidates(unit: String, depth: Int, inExit: Boolean): List<Primitive> {
        val table = if (inExit) minDepth else entryDepth
        return byRet[unit].orEmpty().filter { it.weight > 0 && (table[it.name] ?: (depth + 1)) <= depth }
    }

    fun sameSignature(p: Primitive): List<Primitive> =
        byRet[p.ret].orEmpty().filter { it !== p && it.weight > 0 && it.kind == p.kind && it.args == p.args && it.name in minDepth }

    val modules: List<Primitive> get() = primitives.filter { it.kind == "module" }

    fun withModules(mods: List<Primitive>): PrimitiveSet {
        val base = primitives.filter { it.kind != "module" } + modules + mods
        val ms = base.filter { it.kind == "module" }
        val perUnit = ms.groupingBy { it.ret }.eachCount()
        return PrimitiveSet(base.map { if (it.kind == "module") it.withWeight(2.0 / perUnit.getValue(it.ret)) else it }, state, scratch)
    }

    companion object {
        /** Candles, logic and arithmetic, plus every usable indicator output, also on each higher timeframe. */
        fun default(indicators: List<String>? = null, state: Boolean = true, timeframes: List<String> = emptyList()): PrimitiveSet {
            val found = indicatorOutputs(indicators)
            val units = setOf(PRICE, OSC, RATIO, VOLUME) + found.map { it.third }
            var prims = core(units)
            val owner = found.filter { it.third !in setOf(PRICE, OSC, RATIO, DIST, VOLUME, MONEY) }.associate { it.third to it.first }
            for (unit in units.sorted()) prims = prims + generic(unit, levelOf(unit, owner[unit]))
            val indPrims = (listOf<String?>(null) + timeframes.distinct()).flatMap { tf -> found.map { (c, o, u) -> indicatorPrim(c, o, u, tf) } }
            val perUnit = indPrims.groupingBy { it.ret }.eachCount()
            val weighted = indPrims.map { it.withWeight(2.0 / perUnit.getValue(it.ret)) }
            val comparisons = prims.count { it.family in COMPARISONS + LEVEL_COMPARISONS }
            prims = prims.map { if (it.family in COMPARISONS + LEVEL_COMPARISONS) it.withWeight(6.0 / comparisons) else it }
            return PrimitiveSet(prims + weighted, state)
        }

        /** No ready-made indicators: candles, logic, constants and unit-checked low-level maths (#100). */
        fun fromScratch(state: Boolean = true): PrimitiveSet {
            var prims = scratchCore()
            for (unit in listOf(PRICE, DIST, RATIO, OSC, VOLUME, MONEY)) prims = prims + generic(unit, SCRATCH_LEVELS[unit], scratch = true)
            val comparisons = prims.count { it.family in COMPARISONS + LEVEL_COMPARISONS }
            prims = prims.map { if (it.family in COMPARISONS + LEVEL_COMPARISONS) it.withWeight(6.0 / comparisons) else it }
            return PrimitiveSet(prims, state, scratch = true)
        }
    }
}
