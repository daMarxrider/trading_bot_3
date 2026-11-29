// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.backtest.Higher
import io.github.damarxrider.tradebot.backtest.latch
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.round
import kotlin.random.Random

/*
 * Evolved programs (desktop #83, src/tradebot/evolve/program.py): an entry rule and an exit rule, each an expression
 * tree. Trees are immutable; [simplify] rewrites them into a canonical form (constant folding, x > x is never, sorted
 * arguments of commutative operations, ...), so equivalent programs share one cache entry and print the same.
 * [Evaluator] turns a program into positions, caching every sub-rule.
 */

/** A primitive applied to sub-rules and constants, or a constant ([prim] null). */
class Node(val prim: Primitive?, val args: List<Node> = emptyList(), val value: Any? = null, val spec: ParamSpec? = null) {
    val isConst: Boolean get() = prim == null
    val unit: String? get() = prim?.ret

    /** Exact, canonical identity (the cache key). */
    val key: String by lazy {
        when {
            prim == null -> repr(value)
            args.isEmpty() -> prim.name
            else -> "${prim.name}(${args.joinToString(",") { it.key }})"
        }
    }
    val size: Int by lazy { 1 + args.sumOf { it.size } }

    /** Levels of sub-rules (constants don't count). */
    val depth: Int by lazy { if (prim == null) 0 else 1 + (args.maxOfOrNull { it.depth } ?: 0) }

    /** Looks at the open trade (then it is evaluated trade by trade). */
    val usesState: Boolean by lazy { prim != null && (prim.kind == "state" || args.any { it.usesState }) }

    val prec: Int get() = prim?.prec ?: 9

    override fun toString(): String {
        val p = prim ?: return formatValue(value)
        val parts = args.mapIndexed { i, a ->
            val s = a.toString()
            if (prec < 9 && (a.prec < prec || (a.prec == prec && p.family in setOf("sub", "div") && i == 1))) "($s)" else s
        }
        var out = p.text
        parts.forEachIndexed { i, s -> out = out.replace("{$i}", s) }
        return out.replace("+ -", "- ")
    }

    /** (path, node) of this node and every descendant, depth first. */
    fun nodes(path: List<Int> = emptyList()): Sequence<Pair<List<Int>, Node>> = sequence {
        yield(path to this@Node)
        args.forEachIndexed { i, a -> yieldAll(a.nodes(path + i)) }
    }

    fun at(path: List<Int>): Node = path.fold(this) { n, i -> n.args[i] }

    fun replace(path: List<Int>, new: Node): Node {
        if (path.isEmpty()) return new
        val a = args.toMutableList()
        a[path[0]] = a[path[0]].replace(path.drop(1), new)
        return Node(prim, a, value, spec)
    }

    companion object {
        /** Python's repr of a constant: ints plainly, floats with a dot. */
        fun repr(v: Any?): String = when (v) {
            is Int -> v.toString()
            is Double -> if (v == round(v) && kotlin.math.abs(v) < 1e16) "${v.toLong()}.0" else v.toString()
            else -> v.toString()
        }
    }
}

fun formatValue(v: Any?): String = when (v) {
    is String -> v
    is Int -> v.toString()
    is Double -> io.github.damarxrider.tradebot.data.FundamentalsParser.formatG(v, 4)
    else -> v.toString()
}

/** A constant: whole numbers as they are, others on a grid of 1/200 of the range (near-equal constants share a key). */
fun const(spec: ParamSpec, value: Double): Node = Node(null, value = quantize(spec, value), spec = spec)

fun quantize(spec: ParamSpec, value: Double): Any {
    if (spec.integer) return value.coerceIn(spec.low, spec.high).toInt()
    val step = ((spec.high - spec.low) / 200).takeIf { it != 0.0 } ?: 1.0
    val v = (spec.low + round((value - spec.low) / step) * step).coerceIn(spec.low, spec.high)
    return round(v * 1e10) / 1e10
}

/** A long-only strategy: in on [entry], out on [exit] (an exit on the entry candle wins). */
class Program(val entry: Node, val exit: Node) {
    val key: String by lazy { "${entry.key} | ${exit.key}" }
    val size: Int get() = entry.size + exit.size
    val depth: Int get() = maxOf(entry.depth, exit.depth)
    val usesState: Boolean get() = exit.usesState

    override fun toString(): String = "entry = $entry\nexit  = $exit"
}

// -- random trees -------------------------------------------------------------------------------------
/** Whole-number ranges spanning a factor of 10 or more (windows, lags): log-uniform from scratch. */
fun logScale(spec: ParamSpec) = spec.integer && spec.low >= 1 && spec.high >= 10 * spec.low

fun randomConst(spec: ParamSpec, rng: Random, log: Boolean = false): Node = when {
    log && logScale(spec) -> const(spec, exp(ln(spec.low) + rng.nextDouble() * (ln(spec.high + 1) - ln(spec.low))).toInt().toDouble())
    spec.integer -> const(spec, rng.nextInt(spec.low.toInt(), spec.high.toInt() + 1).toDouble())
    else -> const(spec, spec.low + rng.nextDouble() * (spec.high - spec.low))
}

/** A random, type-valid tree returning [unit] within [depth] levels ("full" keeps branching; [inExit]: trade state allowed). */
fun randomTree(ps: PrimitiveSet, unit: String, depth: Int, rng: Random, full: Boolean = false, inExit: Boolean = false): Node {
    var options = ps.candidates(unit, depth, inExit)
    require(options.isNotEmpty()) { "no primitive returns $unit within depth $depth" }
    if (full && depth > 1) options.filter { !it.terminal }.takeIf { it.isNotEmpty() }?.let { options = it }
    val total = options.sumOf { it.weight }
    var r = rng.nextDouble() * total
    var prim = options.last()
    for (p in options) {
        r -= p.weight
        if (r <= 0) { prim = p; break }
    }
    val args = prim.args.map { a -> if (a is String) randomTree(ps, a, depth - 1, rng, full, inExit) else randomConst(a as ParamSpec, rng, ps.scratch) }
    return simplify(Node(prim, args), ps)
}

fun randomProgram(ps: PrimitiveSet, depth: Int, rng: Random, full: Boolean = false): Program {
    fun rule(inExit: Boolean): Node {
        repeat(50) { // simplifying rarely rebuilds a part deeper than it was
            val t = randomTree(ps, BOOL, depth, rng, full, inExit)
            if (t.depth <= depth) return t
        }
        return randomTree(ps, BOOL, 2, rng, inExit = inExit)
    }
    return Program(rule(false), rule(ps.state))
}

// -- simplification -----------------------------------------------------------------------------------
private fun Node.isPrim(name: String) = prim?.name == name

/** Canonical, smaller form of [node] (its children simplified already), as the desktop's `simplify`. */
fun simplify(node: Node, ps: PrimitiveSet): Node {
    val p = node.prim ?: return node
    if (node.args.isEmpty()) return node
    val fam = p.family
    val a = node.args
    val always = Node(ps["always"])
    val never = Node(ps["never"])
    if (p.kind == "op" && "const:ratio" in ps && a.all { it.isConst || it.isPrim("const:ratio") } && (p.ret == RATIO || p.ret == BOOL)) {
        return fold(node, ps)
    }
    when (fam) {
        "and", "or" -> {
            val absorbing = if (fam == "and") never else always
            val neutral = if (fam == "and") always else never
            val terms = LinkedHashMap<String, Node>()
            for (x in chain(a[0], fam) + chain(a[1], fam)) terms.getOrPut(x.key) { x }
            if (absorbing.key in terms || terms.values.any { it.isPrim("not") && it.args[0].key in terms }) return absorbing
            terms.remove(neutral.key)
            if (terms.isEmpty()) return neutral
            // rebuilt with the least depth: join the two shallowest parts (ties by key, so it stays canonical)
            val order = compareBy<Triple<Int, String, Node>> { it.first }.thenBy { it.second }
            val heap = terms.map { (k, x) -> Triple(x.depth, k, x) }.sortedWith(order).toMutableList()
            while (heap.size > 1) {
                val (_, k1, x) = heap.removeAt(0)
                val (_, k2, y) = heap.removeAt(0)
                val joined = Node(p, if (k1 <= k2) listOf(x, y) else listOf(y, x))
                val item = Triple(joined.depth, joined.key, joined)
                val at = heap.indexOfFirst { order.compare(it, item) > 0 }.let { if (it < 0) heap.size else it }
                heap.add(at, item)
            }
            return heap[0].third
        }
        "not" -> {
            val x = a[0]
            if (x.isPrim("not")) return x.args[0]
            if (x.isPrim("always")) return never
            if (x.isPrim("never")) return always
        }
        "if_else" -> {
            val (c, x, y) = a
            if (c.isPrim("always") || x.key == y.key) return x
            if (c.isPrim("never")) return y
        }
        else -> {
            if (fam in COMPARISONS && a[0].key == a[1].key) return never
            if (fam in setOf("max", "min", "mid") && a[0].key == a[1].key) return a[0]
        }
    }
    if (fam in COMMUTATIVE - setOf("and", "or") && a[0].unit == a[1].unit && a[0].key > a[1].key) return Node(p, listOf(a[1], a[0]))
    return node
}

private fun fold(node: Node, ps: PrimitiveSet): Node {
    val n = 400
    val series = node.args.map { x -> if (!x.isConst) V.Arr(DoubleArray(n) { (x.args[0].value as Number).toDouble() }) else V.Num((x.value as Number).toDouble()) }
    val value = try {
        val out = node.prim!!.fn!!(series, n)
        when (out) {
            is V.Bool -> if (out.b.last()) 1.0 else 0.0
            is V.Arr -> out.a.last()
            is V.Num -> out.v
        }
    } catch (e: ArithmeticException) {
        return node // e.g. a division by zero: kept, the evaluation rejects it
    }
    if (node.prim.ret == BOOL) return Node(if (value != 0.0) ps["always"] else ps["never"])
    val spec = ps["const:ratio"].args[0] as ParamSpec
    if (!value.isFinite() || value < spec.low || value > spec.high) return node
    return Node(ps["const:ratio"], listOf(const(spec, value)))
}

private fun chain(node: Node, family: String): List<Node> =
    if (node.prim?.family == family) chain(node.args[0], family) + chain(node.args[1], family) else listOf(node)

/** [simplify] bottom-up over a whole tree. */
fun simplifyTree(node: Node, ps: PrimitiveSet): Node {
    if (node.isConst || node.args.isEmpty()) return node
    return simplify(Node(node.prim, node.args.map { simplifyTree(it, ps) }, node.value, node.spec), ps)
}

/** The tree a module stands for, its parameters filled in. */
fun expand(module: Primitive, values: List<Any?>): Node {
    var body = module.body!!
    values.forEachIndexed { i, v -> module.slots[i].forEach { path -> body = body.replace(path, const(module.args[i] as ParamSpec, (v as Number).toDouble())) } }
    return body
}

/** [node] with every module written out as its body (modules exist only during the run that evolved them). */
fun expandModules(node: Node): Node = when {
    node.isConst -> node
    node.prim!!.kind == "module" -> expandModules(expand(node.prim, node.args.map { it.value }))
    else -> node.args.map { expandModules(it) }.let { a -> if (a.zip(node.args).all { (x, y) -> x === y }) node else Node(node.prim, a, node.value, node.spec) }
}

fun expandModules(p: Program): Program = Program(expandModules(p.entry), expandModules(p.exit))

// -- evaluation ---------------------------------------------------------------------------------------
/**
 * Positions of a long-only strategy whose exit rule looks at the open trade (desktop `in_trade`): in on an entry,
 * out on an exit, an exit on the entry candle itself means no trade. One evaluation of the exit rule per trade.
 */
fun inTrade(entry: BooleanArray, exitRule: (Trade) -> BooleanArray, close: DoubleArray): DoubleArray {
    val n = close.size
    val pos = DoubleArray(n)
    var t = 0
    while (t < n) {
        var start = -1
        for (i in t until n) if (entry[i]) { start = i; break }
        if (start < 0) break
        val hits = exitRule(Trade(close, start))
        val first = hits.indexOfFirst { it }
        if (first == 0) { // exit on the entry candle: no trade
            t = start + 1
            continue
        }
        val end = if (first < 0) n else start + first
        for (i in start until end) pos[i] = 1.0
        t = end + 1
    }
    return pos
}

/** Computes programs on one symbol's candles, caching sub-rules (least recently used dropped first). */
class Evaluator(val ohlc: Ohlc, private val cacheSize: Int = 3000) {
    private val cache = object : LinkedHashMap<String, V>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?) = size > cacheSize
    }
    private val indicators = HashMap<String, Map<String, DoubleArray>>()
    private val higher = HashMap<String, Higher>()

    /** 0/1 per candle. */
    fun positions(program: Program): DoubleArray {
        val entry = value(program.entry).bools()
        if (!program.exit.usesState) return latch(entry, value(program.exit).bools())
        return inTrade(entry, { t -> value(program.exit, t).bools() }, ohlc.close)
    }

    fun value(node: Node, trade: Trade? = null): V {
        if (node.isConst) return V.Num((node.value as Number).toDouble())
        if (trade != null && node.usesState) {
            return apply(node, node.args.map { a -> if (a.usesState || a.isConst) value(a, trade) else trade.cut(value(a)) }, trade)
        }
        cache[node.key]?.let { return it }
        val out = apply(node, node.args.map { value(it) }, null)
        cache[node.key] = out
        return out
    }

    private fun apply(node: Node, args: List<V>, trade: Trade?): V {
        val p = node.prim!!
        val n = trade?.close?.size ?: ohlc.size
        return when (p.kind) {
            "op" -> p.fn!!(args, n)
            "data" -> p.dataFn!!(ohlc, args)
            "state" -> p.stateFn!!(trade!!, args)
            "module" -> value(expand(p, node.args.map { it.value }))
            else -> {
                val (name, output, keys) = p.indicator!!
                val params = keys.zip(args).associate { (k, v) -> k to v.num() }
                val cacheKey = "$name|${p.tf}|$params"
                val out = indicators.getOrPut(cacheKey) {
                    val ind = Indicators[name]
                    if (p.tf != null) higher.getOrPut(p.tf) { Higher(ohlc, p.tf) }.let { h -> h.lineUp(ind.compute(h.candles, params)) }
                    else ind.compute(ohlc, params)
                }
                V.Arr(out.getValue(output))
            }
        }
    }
}
