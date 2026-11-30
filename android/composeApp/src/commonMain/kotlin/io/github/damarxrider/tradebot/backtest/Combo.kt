// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Atr
import io.github.damarxrider.tradebot.indicators.Indicator
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/*
 * Strategy combinator (desktop #22, src/tradebot/algorithms/combo.py), ported line by line: a strategy built from
 * other strategies and indicator conditions, without code. An entry and an exit rule, each a small expression:
 *
 *     elliott_wave & close > sma(200)
 *     macd_cross | stop_atr(2)
 *     weighted(rsi_threshold:0.5, macd_cross:0.3, sma_cross:0.2) >= 0.6
 *
 * Strategies stand for their signal (in the exit rule: their exit); indicators are compared (close > sma(200)),
 * an indicator name alone is its pool rule, an alert output alone is true on its bars; & | ! and brackets; vote()
 * and weighted() groups; risk exits in the exit rule (stop_pct, stop_atr, take_profit[_atr] with scale-outs,
 * trail_pct, trail_atr, max_hold); a limit entry in the entry rule (limit_pct, limit_atr); tf= for a higher
 * timeframe. Every number in a call is a tunable parameter namespaced by its member (sma.period, stop_atr.mult).
 * Entries and exits are latched; the exit wins a candle with both; a condition still warming up is neither true
 * nor false. fills = "close" fills stops / take-profits / limits at the close, "intrabar" against the high / low.
 */

val PRICES = listOf("open", "high", "low", "close", "typical")
private const val SIZE_HELP = "Share of the position (as bought) this take-profit sells; less than 1 scales out in steps, e.g. take_profit(5, 0.5) | take_profit(10)."

/** Risk exits: name → parameters, the first one is what a single argument sets. */
val RISK: Map<String, List<ParamSpec>> = linkedMapOf(
    "stop_pct" to listOf(ParamSpec("pct", 5.0, 0.5, 50.0, "Stop-loss: sell when the price is this many percent below the entry price.")),
    "stop_atr" to listOf(
        ParamSpec("mult", 2.0, 0.5, 10.0, "Stop-loss: sell when the price is this many ATRs below the entry price (ATR at the entry)."),
        ParamSpec("period", 14.0, 2.0, 100.0, "Candles the ATR (average true range) is measured over.", integer = true),
    ),
    "take_profit" to listOf(
        ParamSpec("pct", 10.0, 0.5, 200.0, "Take-profit: sell when the price is this many percent above the entry price."),
        ParamSpec("size", 1.0, 0.05, 1.0, SIZE_HELP, share = true),
    ),
    "take_profit_atr" to listOf(
        ParamSpec("mult", 3.0, 0.5, 20.0, "Take-profit: sell when the price is this many ATRs above the entry price (ATR at the entry)."),
        ParamSpec("period", 14.0, 2.0, 100.0, "Candles the ATR (average true range) is measured over.", integer = true),
        ParamSpec("size", 1.0, 0.05, 1.0, SIZE_HELP, share = true),
    ),
    "trail_pct" to listOf(ParamSpec("pct", 5.0, 0.5, 50.0, "Trailing stop: sell when the price is this many percent below the highest close since the entry.")),
    "trail_atr" to listOf(
        ParamSpec("mult", 3.0, 0.5, 10.0, "Trailing stop: sell when the price is this many ATRs below the highest close since the entry."),
        ParamSpec("period", 14.0, 2.0, 100.0, "Candles the ATR (average true range) is measured over.", integer = true),
    ),
    "max_hold" to listOf(ParamSpec("bars", 20.0, 1.0, 1000.0, "Sell after holding this many candles.", integer = true)),
)
val STOPS = setOf("stop_pct", "stop_atr", "trail_pct", "trail_atr")
val TAKE_PROFITS = setOf("take_profit", "take_profit_atr")

/** Limit entries (entry rule only, joined with &): buy below the close of the candle the rule holds on. */
val LIMITS: Map<String, List<ParamSpec>> = linkedMapOf(
    "limit_pct" to listOf(ParamSpec("pct", 1.0, 0.0, 20.0, "Limit entry: when the entry rule holds, place a buy order this many percent below the close, for the next candle.")),
    "limit_atr" to listOf(
        ParamSpec("mult", 0.5, 0.0, 5.0, "Limit entry: when the entry rule holds, place a buy order this many ATRs below the close, for the next candle."),
        ParamSpec("period", 14.0, 2.0, 100.0, "Candles the ATR (average true range) is measured over.", integer = true),
    ),
)
val FILLS = listOf("close", "intrabar")
val GROUPS = listOf("vote", "weighted")
private val WORDS = mapOf("and" to "&", "or" to "|", "not" to "!")
private val CMP = setOf(">", "<", ">=", "<=", "==", "!=")

// -- parsing ------------------------------------------------------------------------------------------
private val TOKEN = Regex("""\s*(?:(\d+(?:mo|[mhdw])(?!\w))|(\d+\.?\d*(?:[eE][-+]?\d+)?|\.\d+)|([A-Za-z_]\w*)|(>=|<=|==|!=|&&|\|\||[-+*/<>!~&|(),:.=]))""")
private val NUMBER = Regex("""\d+\.?\d*(?:[eE][-+]?\d+)?|\.\d+""")
private val NAME_RE = Regex("""[A-Za-z_]\w*""")

fun tokenize(text: String): List<String> {
    val out = mutableListOf<String>()
    val t = text.trimEnd()
    var i = 0
    while (i < t.length) {
        val m = TOKEN.matchAt(t, i) ?: throw IllegalArgumentException("can't read '${t.substring(i).trim()}'")
        val g = m.groups
        var tok = g[1]?.value ?: g[2]?.value ?: g[3]?.value ?: g[4]!!.value
        tok = mapOf("&&" to "&", "||" to "|", "~" to "!")[tok] ?: tok
        if (g[3] != null && tok.lowercase() in WORDS) tok = WORDS.getValue(tok.lowercase())
        out += tok
        i = m.range.last + 1
    }
    return out
}

/** A parsed expression node before its names are resolved. kind: num, name, call, attr, op, not, neg, cmp, arith, tf. */
class Ast(
    val kind: String,
    val value: Any? = null,
    val args: MutableList<Ast> = mutableListOf(),
    val kwargs: LinkedHashMap<String, Ast> = LinkedHashMap(),
    val weights: MutableList<Double?> = mutableListOf(),
) {
    val name: String get() = value as String
    val number: Double get() = value as Double
}

private class Parser(val text: String) {
    val toks = tokenize(text)
    var i = 0

    fun peek(): String? = toks.getOrNull(i)

    fun take(expected: String? = null): String {
        val tok = peek()
        if (tok == null || (expected != null && tok != expected)) {
            throw IllegalArgumentException("expected '${expected ?: "more"}' in '$text'" + (tok?.let { ", got '$it'" } ?: ""))
        }
        i++
        return tok
    }

    fun parse(): Ast {
        require(toks.isNotEmpty()) { "empty rule" }
        val node = or()
        if (peek() != null) throw IllegalArgumentException("unexpected '${peek()}' in '$text'")
        return node
    }

    private fun chain(op: String, sub: () -> Ast): Ast {
        val items = mutableListOf(sub())
        while (peek() == op) {
            take()
            items += sub()
        }
        return if (items.size == 1) items[0] else Ast("op", op, items)
    }

    fun or(): Ast = chain("|", ::and)
    private fun and(): Ast = chain("&", ::not)
    private fun not(): Ast {
        if (peek() == "!") {
            take()
            return Ast("not", args = mutableListOf(not()))
        }
        return cmp()
    }

    private fun cmp(): Ast {
        val left = sum()
        if (peek() in CMP) {
            val op = take()
            return Ast("cmp", op, mutableListOf(left, sum()))
        }
        return left
    }

    private fun sum(): Ast {
        var node = prod()
        while (peek() == "+" || peek() == "-") node = Ast("arith", take(), mutableListOf(node, prod()))
        return node
    }

    private fun prod(): Ast {
        var node = unary()
        while (peek() == "*" || peek() == "/") node = Ast("arith", take(), mutableListOf(node, unary()))
        return node
    }

    fun unary(): Ast {
        if (peek() == "-") {
            take()
            val inner = unary()
            return if (inner.kind == "num") Ast("num", -inner.number) else Ast("neg", args = mutableListOf(inner))
        }
        return atom()
    }

    private fun atom(): Ast {
        val tok = take()
        if (tok == "(") {
            val node = or()
            take(")")
            return node
        }
        if (NUMBER.matches(tok)) return Ast("num", tok.toDouble())
        if (!NAME_RE.matches(tok)) throw IllegalArgumentException("unexpected '$tok' in '$text'")
        var node = Ast("name", tok)
        if (peek() == "(") node = call(tok)
        if (peek() == ".") {
            take()
            val out = take()
            if (!NAME_RE.matches(out)) throw IllegalArgumentException("expected an output name after '$tok'.")
            node = Ast("attr", out, mutableListOf(node))
        }
        return node
    }

    private fun call(name: String): Ast {
        take("(")
        val node = Ast("call", name)
        while (peek() != ")") {
            if (peek() != null && i + 1 < toks.size && toks[i + 1] == "=" && NAME_RE.matches(peek()!!)) {
                val key = take()
                take("=")
                if (key == "tf") { // a timeframe: 1d, 4h, 1w, 1mo
                    val tf = take()
                    if (!Regex("""\d+(?:mo|[mhdw])""").matches(tf)) throw IllegalArgumentException("tf= takes a timeframe such as 4h, 1d or 1w in $name(...), not '$tf'")
                    node.kwargs[key] = Ast("tf", tf)
                } else {
                    node.kwargs[key] = or()
                }
            } else {
                if (node.kwargs.isNotEmpty()) throw IllegalArgumentException("positional argument after keyword in $name(...)")
                node.args += or()
                var weight: Double? = null
                if (peek() == ":") {
                    take()
                    val w = unary()
                    if (w.kind != "num") throw IllegalArgumentException("a weight must be a number in $name(...)")
                    weight = w.number
                }
                node.weights += weight
            }
            if (peek() != ")") take(",")
        }
        take(")")
        return node
    }
}

/** The expression tree of a rule; IllegalArgumentException with a readable message. */
fun parseRule(text: String): Ast = Parser(text).parse()

// -- compiled nodes -----------------------------------------------------------------------------------
private typealias Truth = Pair<BooleanArray, BooleanArray>

/** One evaluation: the candles, the parameters and the members computed so far. */
private class Eval(val combo: Combo, val o: Ohlc, val p: Map<String, Double>) {
    val cache = HashMap<String, Any>()

    fun higher(tf: String): Higher = cache.getOrPut("_tf:$tf") { Higher(o, tf) } as Higher

    fun constant(v: Double) = DoubleArray(o.size) { v }
}

private abstract class Node {
    open fun value(ev: Eval): DoubleArray = throw IllegalArgumentException("$this is a condition, not a number: compare numbers, e.g. close > sma(200)")
    open fun truth(ev: Eval): Truth = throw IllegalArgumentException("$this is a number, not a condition: compare it, e.g. $this > 0")
}

private class Num(val v: Double) : Node() {
    override fun value(ev: Eval) = ev.constant(v)
    override fun toString() = io.github.damarxrider.tradebot.data.FundamentalsParser.formatG(v)
}

private class PriceNode(val name: String) : Node() {
    override fun value(ev: Eval): DoubleArray = when (name) {
        "open" -> ev.o.open
        "high" -> ev.o.high
        "low" -> ev.o.low
        "close" -> ev.o.close
        else -> ev.o.typical
    }

    override fun toString() = name
}

private abstract class Member(val key: String, val space: List<ParamSpec>, val source: String) : Node() {
    fun params(ev: Eval): Map<String, Double> = space.associate { it.name to ev.p.getValue("$key.${it.name}") }
}

private class StrategyMember(key: String, space: List<ParamSpec>, source: String, val algo: Strategy, val exitSide: Boolean, val tf: String?) :
    Member(key, space, source) {
    override fun value(ev: Eval): DoubleArray = ev.cache.getOrPut(key) {
        val mp = space.associate { it.name to (ev.p["$key.${it.name}"] ?: it.default) }
        if (tf != null) ev.higher(tf).let { h -> h.lineUp(algo.positions(h.candles, mp)).map { if (it.isNaN()) 0.0 else it }.toDoubleArray() }
        else algo.positions(ev.o, mp)
    } as DoubleArray

    override fun truth(ev: Eval): Truth {
        val v = value(ev)
        val held = BooleanArray(v.size) { v[it] > 0.5 }
        val notHeld = BooleanArray(v.size) { !held[it] }
        return if (exitSide) notHeld to held else held to notHeld
    }

    override fun toString() = key
}

private class IndicatorMember(key: String, space: List<ParamSpec>, source: String, val ind: Indicator, val output: String, val alert: Boolean, val tf: String?) :
    Member(key, space, source) {
    @Suppress("UNCHECKED_CAST")
    override fun value(ev: Eval): DoubleArray = (ev.cache.getOrPut(key) {
        if (tf != null) ev.higher(tf).let { h -> h.lineUp(ind.compute(h.candles, params(ev))) } else ind.compute(ev.o, params(ev))
    } as Map<String, DoubleArray>).getValue(output)

    override fun truth(ev: Eval): Truth {
        if (!alert) return super.truth(ev)
        val x = value(ev)
        return BooleanArray(x.size) { !x[it].isNaN() && x[it] > 0.5 } to BooleanArray(x.size) { !x[it].isNaN() && !(x[it] > 0.5) }
    }

    override fun toString() = "$key.$output"
}

private class RuleMember(key: String, space: List<ParamSpec>, source: String, val rule: IndicatorRule, val tf: String?) : Member(key, space, source) {
    override fun truth(ev: Eval): Truth {
        if (tf != null) {
            val h = ev.higher(tf)
            val held = rule.condition(h.candles, params(ev))
            val x = h.lineUp(DoubleArray(held.size) { if (held[it]) 1.0 else 0.0 })
            return BooleanArray(x.size) { !x[it].isNaN() && x[it] > 0.5 } to BooleanArray(x.size) { !x[it].isNaN() && !(x[it] > 0.5) }
        }
        val held = rule.condition(ev.o, params(ev))
        return held to BooleanArray(held.size) { !held[it] }
    }

    override fun toString() = key
}

private class Compare(val op: String, val a: Node, val b: Node) : Node() {
    override fun truth(ev: Eval): Truth {
        val x = a.value(ev)
        val y = b.value(ev)
        val n = x.size
        val held = BooleanArray(n) {
            when (op) {
                ">" -> x[it] > y[it]
                "<" -> x[it] < y[it]
                ">=" -> x[it] >= y[it]
                "<=" -> x[it] <= y[it]
                "==" -> x[it] == y[it]
                else -> x[it] != y[it]
            }
        }
        val known = BooleanArray(n) { !x[it].isNaN() && !y[it].isNaN() }
        return BooleanArray(n) { known[it] && held[it] } to BooleanArray(n) { known[it] && !held[it] }
    }

    override fun toString() = "$a $op $b"
}

private class Arith(val op: String, val a: Node, val b: Node) : Node() {
    override fun value(ev: Eval): DoubleArray {
        val x = a.value(ev)
        val y = b.value(ev)
        return DoubleArray(x.size) {
            when (op) {
                "+" -> x[it] + y[it]
                "-" -> x[it] - y[it]
                "*" -> x[it] * y[it]
                else -> x[it] / y[it]
            }
        }
    }

    override fun toString() = "($a $op $b)"
}

private class NotNode(val a: Node) : Node() {
    override fun truth(ev: Eval): Truth = a.truth(ev).let { (t, f) -> f to t }
    override fun toString() = "!$a"
}

private class Logic(val op: String, val items: List<Node>) : Node() {
    override fun truth(ev: Eval): Truth {
        var (t, f) = items[0].truth(ev)
        for (item in items.drop(1)) {
            val (ti, fi) = item.truth(ev)
            val (a, b) = t to f
            t = BooleanArray(a.size) { if (op == "&") a[it] && ti[it] else a[it] || ti[it] }
            f = BooleanArray(b.size) { if (op == "&") b[it] || fi[it] else b[it] && fi[it] } // Kleene: unknown stays unknown
        }
        return t to f
    }

    override fun toString() = "(" + items.joinToString(" $op ") + ")"
}

private class Group(val kind: String, val items: List<Node>, val weights: List<String>?, val threshold: String, val strict: Boolean) : Node() {
    override fun value(ev: Eval): DoubleArray {
        var total = 0.0
        val score = DoubleArray(ev.o.size)
        items.forEachIndexed { i, item ->
            val w = weights?.get(i)?.let { ev.p.getValue(it) } ?: 1.0
            val held = item.truth(ev).first
            for (t in score.indices) if (held[t]) score[t] += w
            total += w
        }
        return DoubleArray(score.size) { if (weights != null) score[it] / (total + 1e-12) else score[it] / total }
    }

    override fun truth(ev: Eval): Truth {
        val share = value(ev)
        val thr = ev.p.getValue(threshold)
        val held = BooleanArray(share.size) { if (strict) share[it] > thr else share[it] >= thr - 1e-9 }
        return held to BooleanArray(held.size) { !held[it] }
    }

    override fun toString() = "$kind(...)"
}

private class EntryRef : Node() {
    override fun truth(ev: Eval): Truth = ev.combo.entryTruth(ev)
    override fun toString() = "entry"
}

/** A risk exit or limit entry of a combo: [key] namespaces its parameters, [params] their names. */
class Risk(val key: String, val kind: String, val params: List<String>)

/** Outputs of [ind] whose first values don't change when later candles arrive (desktop `causal_outputs`). */
private val causalCache = HashMap<String, Set<String>>()

fun causalOutputs(ind: Indicator): Set<String> = causalCache.getOrPut(ind.id) {
    val full = sampleOhlc(400, 86_400.0, 7)
    val part = 250
    runCatching {
        val a = ind.compute(full)
        val b = ind.compute(Optimizer.slice(full, 0, part))
        ind.outputs.filter { k ->
            val x = a.getValue(k)
            val y = b.getValue(k)
            (0 until part).all { i ->
                val u = x[i]
                val v = y[i]
                (u.isNaN() && v.isNaN()) || (!u.isNaN() && !v.isNaN() && abs(u - v) <= 1e-9 + 1e-7 * abs(v))
            }
        }.toSet()
    }.getOrDefault(emptySet())
}

/** Seeded random-walk candles for dry runs and checks. */
fun sampleOhlc(n: Int = 300, stepSeconds: Double = 86_400.0, seed: Int = 22): Ohlc {
    val rng = Random(seed)
    var c = 100.0
    val close = DoubleArray(n) { c *= exp((rng.nextDouble() - 0.5) * 0.04); c }
    val open = DoubleArray(n) { if (it == 0) close[0] else close[it - 1] }
    val high = DoubleArray(n) { max(open[it], close[it]) * (1 + rng.nextDouble() * 0.01) }
    val low = DoubleArray(n) { min(open[it], close[it]) * (1 - rng.nextDouble() * 0.01) }
    return Ohlc(open, high, low, close, DoubleArray(n) { 1_600_000_000.0 + it * stepSeconds }, DoubleArray(n) { 1000.0 + rng.nextDouble() * 500 })
}

// -- the strategy -------------------------------------------------------------------------------------
/** Names of the saved combos being built, against a combo that contains itself. */
private val building = ArrayDeque<String>()

/**
 * A combo with [entry] and [exit] rules (empty exit: exit when the entry rule stops holding) and a fill model. A
 * saved combo is registered under its [id] (see [ComboStore]); a custom one is "combo". [defaults] are saved
 * parameter values that replace the call's numbers as defaults.
 */
class Combo private constructor(
    id: String,
    displayName: String,
    description: String,
    val entry: String,
    val exit: String,
    val fills: String,
    private val built: Built,
) : Strategy(id, displayName, description, built.space, searchable = true) {
    internal class Built(
        val entry: Any,
        val exit: Any?,
        val risks: List<Risk>,
        val limit: Risk?,
        val space: List<ParamSpec>,
        val timeframes: Set<String>,
    )

    private val entryNode = built.entry as Node
    private val exitNode = built.exit as Node?
    val risks: List<Risk> get() = built.risks
    val limit: Risk? get() = built.limit

    /** The higher timeframes the rules use (tf=). */
    val timeframes: Set<String> get() = built.timeframes

    internal fun entryTruth(ev: Any): Truth {
        ev as Eval
        @Suppress("UNCHECKED_CAST")
        return ev.cache.getOrPut("_entry") { entryNode.truth(ev) } as Truth
    }

    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray = execute(o, p).first

    public override fun execute(o: Ohlc, p: Map<String, Double>): Pair<DoubleArray, Fills?> {
        val ev = Eval(this, o, p)
        val enter = entryTruth(ev).first
        val leave = exitNode?.truth(ev)?.first ?: BooleanArray(o.size)
        if (risks.isEmpty() && limit == null) return latch(enter, leave) to null // every fill at the close
        return withRisk(o, p, enter, leave)
    }

    private class Term(val kind: String, val vals: Map<String, Double>, val atr: DoubleArray?) {
        var entryAtr = Double.NaN
        val first: Double get() = vals.values.first()
        val size: Double get() = vals["size"] ?: 1.0
    }

    /** The latch with risk exits and limit entries, walking the candles (see the file header and the desktop's `_with_risk`). */
    private fun withRisk(o: Ohlc, p: Map<String, Double>, enter: BooleanArray, leave: BooleanArray): Pair<DoubleArray, Fills?> {
        val intrabar = fills == "intrabar"
        val n = o.size
        val close = o.close
        val atrs = HashMap<Int, DoubleArray>()
        val terms = (risks + listOfNotNull(limit)).map { r ->
            val vals = r.params.associateWith { p.getValue("${r.key}.$it") }
            Term(r.kind, vals, vals["period"]?.let { per -> atrs.getOrPut(per.toInt()) { Atr.line(o, per.toInt()) } })
        }
        val stops = terms.filter { it.kind in STOPS }
        val tps = terms.filter { it.kind in TAKE_PROFITS }
        val maxHolds = terms.filter { it.kind == "max_hold" }
        val limitTerm = if (limit != null) terms.last() else null
        var pos = 0.0
        var entryPx = 0.0
        var peak = 0.0
        var held = 0.0
        val tpDone = BooleanArray(tps.size)
        var order = false
        var orderPx = Double.NaN
        val out = DoubleArray(n)
        val adjust = if (intrabar) DoubleArray(n) else null
        val extra = if (intrabar) DoubleArray(n) else null
        var prevC = close[0]

        fun stopLevel(t: Int, px: Double, top: Double): Double {
            var lvl = Double.NEGATIVE_INFINITY
            for (term in stops) {
                val v = term.first
                val cand = when (term.kind) {
                    "stop_pct" -> px * (1 - v / 100)
                    "stop_atr" -> px - v * term.entryAtr
                    "trail_pct" -> top * (1 - v / 100)
                    else -> top - v * term.atr!![t]
                }
                if (!cand.isNaN()) lvl = max(lvl, cand) // fmax: NaN loses
            }
            return lvl
        }

        fun tpLevel(term: Term): Double = if (term.kind == "take_profit") entryPx * (1 + term.first / 100) else entryPx + term.first * term.entryAtr

        for (t in 0 until n) {
            val c = close[t]
            val was = pos > 0 // in at the previous close
            var cur = pos
            var g = 1.0
            var curPx = prevC
            var turn = 0.0
            fun leg(mask: Boolean, px: Double, new: Double) {
                if (!mask) return
                g *= 1 + cur * (px / curPx - 1)
                turn += abs(new - cur)
                cur = new
                curPx = px
            }
            if (was) {
                held += 1
                if (intrabar) { // the levels are known at the previous close
                    val o0 = o.open[t]
                    val h = o.high[t]
                    val lo = o.low[t]
                    val lvl = stopLevel(t - 1, entryPx, peak)
                    val levels = tps.map { tpLevel(it) }
                    val ranks = levels.indices.sortedBy { levels[it] } // lowest take-profit first
                    fun takeProfits(whenOk: Boolean, atOpen: Boolean) {
                        if (!whenOk) return
                        for (k in ranks) {
                            val pick = !tpDone[k] && cur > 0 && (if (atOpen) o0 >= levels[k] else h >= levels[k])
                            leg(pick, max(o0, levels[k]), max(cur - tps[k].size, 0.0))
                            if (pick) tpDone[k] = true
                        }
                    }
                    takeProfits(o0 > lvl, atOpen = true) // opens above a take-profit: sold at the open
                    val hit = cur > 0 && lo <= lvl // a stop inside the candle comes before any take-profit
                    leg(hit, min(o0, lvl), 0.0) // opens below the stop: sold at the open
                    takeProfits(!hit, atOpen = false)
                }
                peak = max(peak, c)
                var full = leave[t]
                for (term in maxHolds) if (held >= term.first) full = true
                if (!intrabar) { // every level against the close (the levels as of this close)
                    if (c <= stopLevel(t, entryPx, peak)) full = true
                    tps.forEachIndexed { k, term ->
                        val pick = !full && !tpDone[k] && c >= tpLevel(term)
                        if (pick) {
                            cur = max(cur - term.size, 0.0)
                            tpDone[k] = true
                            if (cur <= 0) full = true
                        }
                    }
                    if (full) cur = 0.0
                } else {
                    leg(full && cur > 0, c, 0.0)
                }
            }
            // entries: only from flat at the previous close (no re-entry on a candle with an exit)
            val flat = !was
            val started: Boolean
            val fillPx: Double
            if (limitTerm == null) {
                started = flat && enter[t] && !leave[t]
                fillPx = c
                if (intrabar) leg(started, c, 1.0)
            } else if (intrabar) {
                started = flat && order && o.low[t] <= orderPx
                fillPx = min(o.open[t], orderPx) // opens below the limit: filled at the open
                leg(started, fillPx, 1.0)
            } else {
                started = flat && order && !leave[t] && c <= orderPx
                fillPx = c
            }
            if (started) {
                entryPx = fillPx
                peak = if (limitTerm != null) max(fillPx, c) else c
                held = 0.0
                val at = if (limitTerm == null) t else max(t - 1, 0) // a limit order's ATR: at the candle it was placed on
                for (term in terms) if (term.atr != null) term.entryAtr = term.atr[at]
                tpDone.fill(false)
                if (limitTerm == null) {
                    cur = 1.0
                } else if (intrabar) { // the rest of the candle the limit filled on
                    val lvl = stopLevel(at, entryPx, entryPx)
                    val hit = o.low[t] <= lvl
                    leg(hit, lvl, 0.0)
                    tps.forEachIndexed { k, term ->
                        val tp = tpLevel(term)
                        val pick = !hit && !tpDone[k] && cur > 0 && c >= tp
                        leg(pick, tp, max(cur - term.size, 0.0))
                        if (pick) tpDone[k] = true
                    }
                    leg(cur > 0 && leave[t], c, 0.0)
                } else {
                    cur = 1.0
                }
            }
            if (intrabar) {
                g *= 1 + cur * (c / curPx - 1)
                adjust!![t] = (g - 1) - pos * (c / prevC - 1)
                extra!![t] = turn - abs(cur - pos)
            }
            if (limitTerm != null) { // the limit buy for the next candle
                val v = limitTerm.first
                order = cur <= 0 && enter[t] && !leave[t]
                orderPx = if (limitTerm.kind == "limit_pct") c * (1 - v / 100) else c - v * limitTerm.atr!![t]
                order = order && !orderPx.isNaN()
            }
            pos = cur
            prevC = c
            out[t] = pos
        }
        return out to if (intrabar) Fills(adjust!!, extra!!) else null
    }

    override fun studies(p: Map<String, Double>): List<Pair<Indicator, Map<String, Double>>> = emptyList()

    /** The rules as saved. */
    val spec: Map<String, String> get() = mapOf("entry" to entry, "exit" to exit, "fills" to fills)

    companion object {
        /**
         * A combo of [entry] / [exit] / [fills]; IllegalArgumentException with a readable message for a bad rule. It is
         * dry-run once so a misused block fails now. [id] "combo" is the custom one; saved combos have their name.
         */
        fun build(
            entry: String,
            exit: String = "",
            fills: String = "close",
            id: String = "combo",
            description: String? = null,
            defaults: Map<String, Double> = emptyMap(),
        ): Combo {
            val f = fills.trim().lowercase().ifEmpty { "close" }
            require(f in FILLS) { "fills must be one of ${FILLS.joinToString()}, not '$fills'" }
            require(id == "combo" || id !in building) { "combo '$id' contains itself: ${(building + id).joinToString(" -> ")}" }
            building.addLast(id)
            val compiler = try {
                Compiler().also { it.build(entry.trim(), exit.trim()) }
            } finally {
                building.removeLast()
            }
            val space = compiler.space.map { (k, s) ->
                val d = defaults[k]
                ParamSpec(k, if (d != null) clip(s, d) else s.default, s.low, s.high, s.description, s.integer, s.share)
            }
            val desc = description ?: ("Combo: enter on $entry" + if (exit.isNotBlank()) ", exit on $exit" else "")
            val built = Built(compiler.entryNode!!, compiler.exitNode, compiler.risks, compiler.limit, space, compiler.timeframes)
            val combo = Combo(id, if (id == "combo") "Combo (your rules)" else id, desc, entry.trim(), exit.trim(), f, built)
            // a dry run, so a misused block fails now with a clear message (1m candles: any tf= fits)
            combo.execute(sampleOhlc(300, if (combo.timeframes.isNotEmpty()) 60.0 else 86_400.0), combo.resolve())
            return combo
        }

        private fun clip(s: ParamSpec, v: Double): Double = v.coerceIn(s.low, s.high).let { if (s.integer) kotlin.math.round(it) else it }
    }

    /** Turns the parsed rules into nodes, collecting the parameter space (the desktop's `_compile` and friends). */
    private class Compiler {
        val space = LinkedHashMap<String, ParamSpec>()
        private val keys = LinkedHashMap<String, String>()
        private var groups = 0
        val members = mutableListOf<Member>()
        val risks = mutableListOf<Risk>()
        var limit: Risk? = null
        var entryNode: Node? = null
        var exitNode: Node? = null
        val timeframes: Set<String> get() = members.mapNotNull { (it as? StrategyMember)?.tf ?: (it as? IndicatorMember)?.tf ?: (it as? RuleMember)?.tf }.toSet()

        fun build(entry: String, exit: String) {
            entryNode = compileEntry(parseRule(entry))
            exitNode = if (exit.isNotEmpty()) compileExit(parseRule(exit)) else NotNode(EntryRef())
        }

        private fun compileEntry(ast: Ast): Node {
            val terms = if (ast.kind == "op" && ast.value == "&") ast.args else listOf(ast)
            val rest = mutableListOf<Ast>()
            for (term in terms) {
                if ((term.kind == "call" || term.kind == "name") && term.name in LIMITS) {
                    require(limit == null) { "only one limit entry (limit_pct, limit_atr) per entry rule" }
                    val (key, _) = member("risk", LIMITS.getValue(term.name), term, "limit entry")
                    limit = Risk(key, term.name, LIMITS.getValue(term.name).map { it.name })
                } else {
                    rest += term
                }
            }
            require(rest.isNotEmpty()) { "a limit entry needs a condition to buy on, e.g. rsi(14) < 30 & limit_pct(1)" }
            return compile(if (rest.size == 1) rest[0] else Ast("op", "&", rest.toMutableList()), exitRule = false)
        }

        private fun compileExit(ast: Ast): Node? {
            val terms = if (ast.kind == "op" && ast.value == "|") ast.args else listOf(ast)
            val rest = mutableListOf<Ast>()
            for (term in terms) {
                if ((term.kind == "call" || term.kind == "name") && term.name in RISK) risks += risk(term) else rest += term
            }
            if (rest.isEmpty()) return null // only risk exits
            return compile(if (rest.size == 1) rest[0] else Ast("op", "|", rest.toMutableList()), exitRule = true)
        }

        private fun risk(ast: Ast): Risk {
            val kind = ast.name
            var specs = RISK.getValue(kind)
            if (kind in TAKE_PROFITS) { // several take-profits scale out; the size is a parameter only when given
                val sizeAt = specs.indexOfFirst { it.name == "size" }
                val given = ast.kind == "call" && (ast.args.size > sizeAt || "size" in ast.kwargs)
                if (!given) specs = specs.filter { it.name != "size" }
            } else {
                require(risks.none { it.kind == kind }) { "$kind appears twice in the exit rule" }
            }
            val (key, sp) = member("risk", specs, ast, "risk exit")
            require(risks.none { it.key == key }) { "$key appears twice in the exit rule" }
            return Risk(key, kind, sp.map { it.name })
        }

        private fun key(identity: String, name: String): String = keys.getOrPut(identity) {
            val taken = keys.values.toSet()
            var k = name
            var n = 2
            while (k in taken) k = "${name}_${n++}"
            k
        }

        /** (key, parameter space) of a member called as in [ast]; the call's numbers become the defaults. */
        private fun member(kind: String, specs: List<ParamSpec>, ast: Ast, what: String): Pair<String, List<ParamSpec>> {
            val args = if (ast.kind == "call") ast.args.toList() else emptyList()
            val kwargs = if (ast.kind == "call") LinkedHashMap(ast.kwargs) else LinkedHashMap()
            val tfAst = kwargs.remove("tf")
            require(tfAst == null || kind in setOf("strategy", "rule", "indicator")) { "${ast.name} takes no tf=: a timeframe is for indicators, rules and strategies" }
            val tf = tfAst?.name
            val names = specs.map { it.name }
            require(args.size <= names.size) { "${ast.name} takes at most ${names.size} argument(s): ${names.joinToString().ifEmpty { "none" }}" }
            val given = LinkedHashMap<String, Ast>()
            names.zip(args).forEach { (k, v) -> given[k] = v }
            for ((k, v) in kwargs) {
                require(k in names) { "${ast.name} has no parameter '$k'; it has: ${names.joinToString().ifEmpty { "none" }}" }
                given[k] = v
            }
            val out = specs.map { spec ->
                var s = spec
                given[spec.name]?.let { v ->
                    require(v.kind == "num") { "${ast.name}(${spec.name}=...) must be a number" }
                    val value = if (spec.integer) kotlin.math.round(v.number) else v.number
                    s = ParamSpec(spec.name, value, min(spec.low, value), max(spec.high, value), spec.description, spec.integer, spec.share)
                }
                if (s.description.isEmpty()) s = s.copy(description = "The ${spec.name.replace('_', ' ')} of ${ast.name} in this $what.")
                s
            }
            val k = key("$kind|${ast.name}|$tf|${out.map { it.default }}", if (tf != null) "${ast.name}_$tf" else ast.name)
            for (s in out) space.getOrPut("$k.${s.name}") { s.copy(name = "$k.${s.name}") }
            return k to out
        }

        private fun compile(ast: Ast, exitRule: Boolean, number: Boolean = false): Node {
            fun c(a: Ast) = compile(a, exitRule)
            fun n(a: Ast) = compile(a, exitRule, number = true)
            when (ast.kind) {
                "num" -> return Num(ast.number)
                "op" -> return Logic(ast.name, ast.args.map { c(it) })
                "not" -> return NotNode(c(ast.args[0]))
                "neg" -> return Arith("-", Num(0.0), n(ast.args[0]))
                "arith" -> return Arith(ast.name, n(ast.args[0]), n(ast.args[1]))
                "cmp" -> {
                    val (left, right) = ast.args
                    if (left.kind == "call" && left.name in GROUPS && right.kind == "num" && (ast.name == ">=" || ast.name == ">")) {
                        return group(left, exitRule, right.number, ast.name == ">")
                    }
                    return Compare(ast.name, n(left), n(right))
                }
                "attr" -> {
                    val inner = ast.args[0]
                    requireNotNull(Indicators.find(inner.name)) { "${inner.name}.${ast.name}: only indicators have outputs; '${inner.name}' is no indicator" }
                    return indicator(inner, ast.name)
                }
            }
            val name = ast.name
            if (name in GROUPS) {
                require(ast.kind == "call") { "$name needs members: $name(a, b, ...)" }
                return group(ast, exitRule, null, false)
            }
            require(name !in RISK) { "$name is a risk exit: use it in the exit rule, joined with |" }
            require(name !in LIMITS) { "$name is a limit entry: use it in the entry rule, joined with &" }
            if (name == "entry") {
                require(exitRule && ast.kind != "call") { "'entry' can only be used in the exit rule, for the entry rule" }
                return EntryRef()
            }
            if (name in PRICES) {
                require(!(ast.kind == "call" && "tf" in ast.kwargs)) { "$name(tf=...): use a one-candle average for a higher timeframe's price, e.g. sma(1, tf=${ast.kwargs.getValue("tf").name})" }
                require(ast.kind != "call") { "$name takes no arguments" }
                return PriceNode(name)
            }
            Strategies.find(name)?.let { return strategy(ast, it, exitRule) }
            if (Indicators.find(name) != null) {
                val rule = RULES[name]
                if (rule != null && !number) return rule(ast, rule)
                return indicator(ast, null)
            }
            throw IllegalArgumentException(
                "unknown name '$name': not a strategy, indicator, price (${PRICES.joinToString()}), risk exit (${RISK.keys.joinToString()}) or group (${GROUPS.joinToString()})",
            )
        }

        private fun tfOf(ast: Ast): String? = (if (ast.kind == "call") ast.kwargs["tf"] else null)?.let { checkTimeframe(it.name) }

        private fun strategy(ast: Ast, algo: Strategy, exitRule: Boolean): Node {
            require(algo != VotingEnsemble) { "${ast.name} needs members; use vote(a, b, ...) here instead" }
            require(algo.id != "combo") { "'combo' itself can't be a member; save a combo under a name and use that name" }
            val (key, sp) = member("strategy", algo.params, ast, "strategy")
            return StrategyMember(key, sp, ast.name, algo, exitRule, tfOf(ast)).also { members += it }
        }

        private fun rule(ast: Ast, rule: IndicatorRule): Node {
            val (key, sp) = member("rule", rule.params, ast, "rule")
            return RuleMember(key, sp, ast.name, rule, tfOf(ast)).also { members += it }
        }

        private fun indicator(ast: Ast, outputName: String?): Node {
            val ind = Indicators[ast.name]
            val output = outputName ?: (ind.plotOutputs.ifEmpty { ind.outputs })[0]
            require(output in ind.outputs) { "${ind.id} has no output '$output'; it has: ${ind.outputs.joinToString()}" }
            require(output in causalOutputs(ind)) { "${ind.id}.$output uses later candles (hindsight), so it can't be used in a rule" }
            val (key, sp) = member("indicator", ind.params, ast, "condition")
            return IndicatorMember(key, sp, ast.name, ind, output, output in ind.alerts, tfOf(ast)).also { members += it }
        }

        private fun group(ast: Ast, exitRule: Boolean, threshold: Double?, strict: Boolean): Node {
            require(ast.kwargs.isEmpty() && ast.args.isNotEmpty()) { "${ast.name}(...) takes members, e.g. ${ast.name}(macd_cross, rsi_threshold)" }
            groups++
            val n = if (groups == 1) "" else "$groups"
            val items = ast.args.map { compile(it, exitRule) }
            var weights: List<String>? = null
            if (ast.name == "weighted") {
                weights = items.mapIndexed { i, item ->
                    val label = if (item is Member && item !is IndicatorMember) item.key else "${i + 1}"
                    var k = "w$n.$label"
                    if (k in space) k = "w$n.${i + 1}"
                    val w = ast.weights.getOrNull(i) ?: 1.0
                    space[k] = ParamSpec(k, w, 0.0, max(1.0, w), "Weight of $item in the weighted vote; the weights are scaled to add up to 1.")
                    k
                }
            } else {
                require(ast.weights.all { it == null }) { "vote(...) takes no weights; use weighted(a:0.5, b:0.3)" }
            }
            val thr = "threshold$n"
            val default = threshold ?: 0.5
            val what = if (weights != null) "weighted share" else "share of members"
            space[thr] = ParamSpec(thr, default, min(0.0, default), max(1.0, default), "The $what that must hold for ${ast.name}(...) to hold: 0.6 means 60%.")
            return Group(ast.name, items, weights, thr, strict)
        }
    }
}

// -- building rules from parts (the desktop's combo builder) -----------------------------------------------
/** (terms, risk exits) at the top level of a rule: the members of a group, or what & / | join. */
fun ruleTerms(text: String): Pair<List<String>, List<String>> {
    val toks = if (text.isNotBlank()) tokenize(text) else emptyList()
    if (toks.isEmpty()) return emptyList<String>() to emptyList()
    if (toks[0] in GROUPS && toks.size > 1 && toks[1] == "(") {
        var depth = 0
        var end: Int? = null
        for ((i, tok) in toks.withIndex()) {
            if (tok == "(") depth++
            if (tok == ")") depth--
            if (depth == 0 && i > 0) {
                end = i
                break
            }
        }
        if (end != null && toks.drop(end + 1).all { it == ">=" || it == ">" || Regex("""[\d.eE+-]+""").matches(it) }) {
            val parts = split(toks.subList(2, end), setOf(",")).map { p -> if (p.size > 2 && p[p.size - 2] == ":") p.dropLast(2) else p }
            return parts.map(::join) to emptyList()
        }
    }
    val out = mutableListOf<String>()
    val risk = mutableListOf<String>()
    for (part in split(toks, setOf("&", "|"))) (if (part.isNotEmpty() && part[0] in RISK) risk else out) += join(part)
    return out to risk
}

private fun split(toks: List<String>, seps: Set<String>): List<List<String>> {
    val parts = mutableListOf<List<String>>()
    var cur = mutableListOf<String>()
    var depth = 0
    for (tok in toks) {
        if (depth == 0 && tok in seps) {
            parts += cur
            cur = mutableListOf()
            continue
        }
        if (tok == "(") depth++
        if (tok == ")") depth--
        cur += tok
    }
    parts += cur
    return parts.filter { it.isNotEmpty() }
}

private fun join(toks: List<String>): String {
    val sb = StringBuilder()
    var prev: String? = null
    for (tok in toks) {
        val tight = prev == null || prev in setOf("(", ".", "!", ":") || tok in setOf(")", ",", ".", ":") || (tok == "(" && Regex("""\w+""").matches(prev))
        sb.append(if (tight) tok else " $tok")
        prev = tok
    }
    return sb.toString()
}

/** The ways the builder joins members: all, any, a vote or a weighted vote. */
val LOGIC = listOf("and", "or", "vote", "weighted")

/** A rule joining [items] with [logic], with the risk exits OR-ed on (desktop `combine`). */
fun combineRule(items: List<String>, logic: String, risk: List<String> = emptyList(), threshold: Double = 0.5): String {
    val its = items.map { it.trim() }.filter { it.isNotEmpty() }
    fun wrap(i: String) = if (its.size > 1 && ruleTerms(i).first.size > 1) "($i)" else i
    val body = when {
        its.isEmpty() -> ""
        logic == "and" -> its.joinToString(" & ") { wrap(it) }
        logic == "or" -> its.joinToString(" | ") { wrap(it) }
        logic in GROUPS -> "$logic(${(if (logic == "vote") its else its.map { "$it:1" }).joinToString(", ")}) >= ${io.github.damarxrider.tradebot.data.FundamentalsParser.formatG(threshold)}"
        else -> throw IllegalArgumentException("logic must be one of ${LOGIC.joinToString()}")
    }
    return (listOfNotNull(body.ifEmpty { null }) + risk).joinToString(" | ")
}
