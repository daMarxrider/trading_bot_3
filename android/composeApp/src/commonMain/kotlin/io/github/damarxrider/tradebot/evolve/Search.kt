// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.backtest.Aggregate
import io.github.damarxrider.tradebot.backtest.BacktestResult
import io.github.damarxrider.tradebot.backtest.Objective
import io.github.damarxrider.tradebot.backtest.Optimizer
import io.github.damarxrider.tradebot.backtest.buyAndHold
import io.github.damarxrider.tradebot.backtest.fitness
import io.github.damarxrider.tradebot.backtest.fromPositions
import io.github.damarxrider.tradebot.backtest.periodsPerYear
import io.github.damarxrider.tradebot.backtest.selectFrames
import io.github.damarxrider.tradebot.backtest.simulate
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.round
import kotlin.random.Random

/*
 * The search (desktop #83, src/tradebot/evolve/search.py): genetic programming of whole strategies with its
 * overfitting safeguards. A population of random programs (ramped half-and-half) evolves by tournament selection,
 * subtree crossover (also swapping whole rules), and mutation (new subtree, swapped primitive, nudged constant,
 * hoisted subtree); the best few survive (elitism); fitness pays parsimony per node. The data is split by date into
 * training segments, validation and test: fitness on training only (every segment of every symbol, combined by the
 * aggregate), the result picked from the hall of fame on validation, and scored once on the unseen test part.
 */

const val EVOLVE_REJECTED = -1e9
val LIMITS = 6 to 40
val SCRATCH_LIMITS = 12 to 100

/** The run's settings (the desktop Evolver's keyword arguments that the phone offers). */
data class EvolveSettings(
    val population: Int = 300,
    val generations: Int = 40,
    val maxDepth: Int? = null,
    val maxSize: Int? = null,
    val objective: Objective = Objective.Sharpe,
    val aggregate: Aggregate = Aggregate.Mean,
    val fee: Double = 0.001,
    val slippage: Double = 0.0,
    val validation: Double = 0.2,
    val test: Double = 0.2,
    val segments: Int = 3,
    val minTrades: Int = 4,
    val parsimony: Double = 0.002,
    val tournament: Int = 4,
    val crossover: Double = 0.6,
    val mutation: Double = 0.35,
    val elite: Double = 0.02,
    val hallOfFame: Int = 30,
    val state: Boolean = true,
    val fromScratch: Boolean = false,
    val islands: Int? = null,
    val tune: Int? = null,
    val dedupe: Boolean? = null,
    val permutations: Int = 0,
    val seed: Int? = null,
) {
    companion object {
        /** The desktop's "Best result" preset (#101), scaled to the data: [level] "good" or "best". */
        fun bestResult(candles: Int, symbols: Int = 1, fromScratch: Boolean = false, level: String = "best"): EvolveSettings {
            require(level == "good" || level == "best") { "unknown level $level; choose good, best" }
            val good = level == "good"
            val n = maxOf(candles, 1)
            val train = (n * 0.6).toInt()
            val tier = if (n < 800) 0 else if (n < 3000) 1 else 2
            val (depth, size) = if (fromScratch) listOf(10 to 70, 12 to 100, 14 to 130)[tier] else listOf(5 to 30, 6 to 40, 7 to 55)[tier]
            val (pop, gens) = if (fromScratch) (if (good) 1000 to 120 else 2000 to 250) else (if (good) 500 to 60 else 1000 to 120)
            return EvolveSettings(
                population = pop, generations = gens, maxDepth = depth, maxSize = size, islands = 4, tournament = 5,
                hallOfFame = if (good) 50 else 100, parsimony = if (good) 0.003 else 0.004,
                aggregate = if (symbols > 1 || n >= 800) Aggregate.MeanStd else Aggregate.Mean,
                segments = minOf(6, maxOf(3, train / 300)), minTrades = minOf(20, maxOf(4, train / 100)),
                permutations = if (good) 10 else 20, fromScratch = fromScratch,
            )
        }
    }
}

class Candidate(val program: Program, val fitness: Double, val generation: Int) {
    var validation: Double? = null
}

/** One symbol's result: backtests of the training, validation and test parts, each with buy & hold. */
class SymbolReport(
    val symbol: String,
    val train: BacktestResult,
    val validation: BacktestResult?,
    val test: BacktestResult?,
    val validationBuyHold: BacktestResult?,
    val testBuyHold: BacktestResult?,
)

/** Shuffled-price runs (#83): how often noise scored as well; [p] small = the result is more than luck. */
class PermutationTest(val real: Double, val shuffled: List<Double>) {
    val p: Double get() = (1 + shuffled.count { it >= real }).toDouble() / (shuffled.size + 1)
}

class EvolutionResult(
    val program: Program,
    val fitness: Double,
    val reports: List<SymbolReport>,
    /** Per generation: the best training fitness and its validation score. */
    val history: List<Pair<Double, Double?>>,
    val hall: List<Candidate>,
    val objective: Objective,
    val evaluations: Int,
    val generation: Int,
    var permutation: PermutationTest? = null,
) {
    /** The objective on [part] ("train", "validation", "test") per symbol. */
    fun objectives(part: String): Map<String, Double> = reports.mapNotNull { r ->
        val res = when (part) { "train" -> r.train; "validation" -> r.validation; else -> r.test } ?: return@mapNotNull null
        r.symbol to io.github.damarxrider.tradebot.backtest.objectiveValue(res.metrics, objective)
    }.toMap()

    /** Beat buy & hold on the test part (XIRR), per symbol. */
    fun beatsOnTest(): Int = reports.count { r -> r.test != null && r.testBuyHold != null && r.test.xirr > r.testBuyHold.xirr }

    /** Plain-language flags, as the desktop reports them. */
    fun warnings(): List<String> {
        val out = mutableListOf<String>()
        val train = objectives("train").values.average()
        val test = objectives("test").values.takeIf { it.isNotEmpty() }?.average()
        if (test != null && train.isFinite() && test < train / 2) out += "The test score is far below the training score: the rule fits its training data more than the market."
        if (reports.any { it.test != null } && beatsOnTest() < reports.count { it.test != null } / 2.0) out += "On the test part, the rule beats buy & hold on only ${beatsOnTest()} of ${reports.size} symbols."
        permutation?.let { if (it.p > 0.1) out += "Shuffled prices scored as well ${it.shuffled.count { s -> s >= it.real }} of ${it.shuffled.size} times (p = ${io.github.damarxrider.tradebot.ui.formatFixed(it.p, 2)}): the result may be luck." }
        return out
    }
}

private class SymbolData(
    val symbol: String,
    val o: Ohlc,
    val ppy: Double,
    val evaluator: Evaluator,
    val segments: List<Pair<Int, Int>>,
    val validation: Pair<Int, Int>?,
    val test: Pair<Int, Int>?,
) {
    val trainEnd: Int get() = segments.last().second
}

/** Genetic programming of entry / exit rules on one or several symbols. */
class Evolver(frames: Map<String, Ohlc>, val settings: EvolveSettings = EvolveSettings()) {
    private val s = settings
    val maxDepth = s.maxDepth ?: (if (s.fromScratch) SCRATCH_LIMITS else LIMITS).first
    val maxSize = maxOf(s.maxSize ?: (if (s.fromScratch) SCRATCH_LIMITS else LIMITS).second, 4)
    val seed = s.seed ?: Random.nextInt()
    private val rng = Random(seed)
    val ps: PrimitiveSet = if (s.fromScratch) PrimitiveSet.fromScratch(s.state) else PrimitiveSet.default(state = s.state)
    private val tune = s.tune ?: if (s.fromScratch) 3 else 0
    private val dedupe = s.dedupe ?: s.fromScratch
    private val islands = maxOf(1, minOf(s.islands ?: if (s.fromScratch) 4 else 1, s.population / 4))
    private val data: List<SymbolData>
    var evaluations = 0
        private set
    private val fitnessCache = HashMap<String, Double>()
    private val validationCache = HashMap<String, Double>()
    private val signature = HashMap<String, String>()

    init {
        require(s.validation in 0.0..<1.0 && s.test in 0.0..<1.0 && s.validation + s.test <= 0.8) { "validation and test are fractions of the data and may add up to at most 0.8" }
        require(s.population >= 4 && s.generations >= 1 && maxDepth >= 2 && s.segments >= 1) { "need population >= 4, generations >= 1, max_depth >= 2 and segments >= 1" }
        require(s.crossover >= 0 && s.mutation >= 0 && s.crossover + s.mutation <= 1) { "crossover and mutation are probabilities that may add up to at most 1" }
        val (kept, _) = selectFrames(frames, align = false)
        val timeline = kept.values.flatMap { it.time!!.toList() }.toSortedSet().toList()
        val n = timeline.size
        val testAt = if (s.test > 0) n - round(n * s.test).toInt() else n
        val valAt = if (s.validation > 0) testAt - round(n * s.validation).toInt() else testAt
        val testStart = timeline.getOrNull(testAt)
        val valStart = if (valAt < testAt) timeline[valAt] else null
        val cuts = (1 until s.segments).map { timeline[round(valAt.toDouble() * it / s.segments).toInt()] }
        data = kept.map { (symbol, o) ->
            val t = o.time!!
            fun pos(ts: Double) = t.indexOfFirst { it >= ts }.let { if (it < 0) t.size else it }
            val v = valStart?.let { pos(it) }
            val te = testStart?.let { pos(it) } ?: t.size
            val trainEnd = v ?: te
            val bounds = listOf(0) + cuts.map { pos(it) } + trainEnd
            val segs = bounds.zipWithNext().filter { (a, b) -> b - a >= 2 }
            require(trainEnd >= 2 * s.segments + 10 && segs.isNotEmpty()) {
                "${symbol.ifEmpty { "the symbol" }} has only $trainEnd training candles; use more data, fewer segments or smaller validation/test parts"
            }
            SymbolData(
                symbol, o, periodsPerYear(t), Evaluator(o, maxOf(300, 6000 / kept.size)), segs,
                if (v != null && te - v >= 2) v to te else null, if (o.size - te >= 2) te to o.size else null,
            )
        }
    }

    private fun objectiveOn(d: SymbolData, pos: DoubleArray, a: Int, b: Int): Double {
        val v = fitness(simulate(d.o.close.copyOfRange(a, b), pos.copyOfRange(a, b), s.fee, s.slippage), d.ppy, s.objective)
        return if (v.isFinite()) v else EVOLVE_REJECTED
    }

    private fun positions(d: SymbolData, p: Program): DoubleArray? = try {
        d.evaluator.positions(p)
    } catch (e: ArithmeticException) {
        null // a from-scratch formula that blows up on real data
    } catch (e: IllegalArgumentException) {
        null // an indicator failing on some parameters
    }

    /** Objective per (symbol, training segment), combined by the aggregate, minus parsimony per node. */
    fun fitness(p: Program): Double {
        fitnessCache[p.key]?.let { return it }
        val scores = mutableListOf<Double>()
        val trains = StringBuilder()
        var failed = false
        for (d in data) {
            val pos = positions(d, p)
            if (pos == null) {
                failed = true
                break
            }
            val train = pos.copyOfRange(0, d.trainEnd)
            if (dedupe) train.forEach { trains.append(if (it > 0) '1' else '0') }
            var changes = 0
            for (t in train.indices) if (abs(train[t] - (if (t == 0) 0.0 else train[t - 1])) > 0) changes++
            if (changes / 2.0 < s.minTrades) repeat(d.segments.size) { scores += EVOLVE_REJECTED } else d.segments.forEach { (a, b) -> scores += objectiveOn(d, pos, a, b) }
        }
        var value = if (failed) EVOLVE_REJECTED else s.aggregate.of(scores)
        if (!failed && dedupe) signature[p.key] = trains.toString()
        value = maxOf(value, EVOLVE_REJECTED) - s.parsimony * p.size
        fitnessCache[p.key] = value
        evaluations++
        return value
    }

    /** The objective on the validation part, combined over the symbols; null without one. */
    fun validation(p: Program): Double? {
        if (data.none { it.validation != null }) return null
        return validationCache.getOrPut(p.key) {
            s.aggregate.of(data.mapNotNull { d -> d.validation?.let { (a, b) -> positions(d, p)?.let { pos -> objectiveOn(d, pos, a, b) } ?: EVOLVE_REJECTED } })
        }
    }

    // -- variation ------------------------------------------------------------------------------------
    private fun fits(p: Program) = p.depth <= maxDepth && p.entry.size <= maxSize && p.exit.size <= maxSize

    private fun newProgram(depth: Int, full: Boolean): Program {
        repeat(20) { randomProgram(ps, depth, rng, full).let { if (fits(it)) return it } }
        return randomProgram(ps, 2, rng)
    }

    /** Ramped half-and-half: depths 2..max (at most 6), half full and half grow trees, no duplicates. */
    fun initialPopulation(size: Int = s.population): List<Program> {
        val out = LinkedHashMap<String, Program>()
        val depths = (2..minOf(maxDepth, 6)).toList()
        for (i in 0 until size * 20) {
            val p = newProgram(depths[i % depths.size], full = (i / depths.size) % 2 == 1)
            out.getOrPut(p.key) { p }
            if (out.size == size) break
        }
        return out.values.toList()
    }

    private fun pick(pop: List<Program>, fit: DoubleArray): Program {
        var best = rng.nextInt(pop.size)
        repeat(s.tournament - 1) { val i = rng.nextInt(pop.size); if (fit[i] > fit[best]) best = i }
        return pop[best]
    }

    private fun randomNode(tree: Node, internal: Double = 0.9): Pair<List<Int>, Node> {
        val nodes = tree.nodes().toList()
        val prims = nodes.filter { !it.second.isConst }
        val consts = nodes.filter { it.second.isConst }
        val pool = if (consts.isEmpty() || rng.nextDouble() < internal) prims else consts
        return pool[rng.nextInt(pool.size)]
    }

    private fun with(p: Program, rule: String, tree: Node): Program {
        val t = simplifyTree(tree, ps)
        return if (rule == "entry") Program(t, p.exit) else Program(p.entry, t)
    }

    private fun rule(p: Program, rule: String) = if (rule == "entry") p.entry else p.exit

    /** A subtree of [a] replaced by one of [b] of the same unit (or a whole rule taken from [b]). */
    fun crossover(a: Program, b: Program): Program {
        if (rng.nextDouble() < 0.1) return if (rng.nextDouble() < 0.5) Program(a.entry, b.exit) else Program(b.entry, a.exit)
        repeat(5) {
            val r = if (rng.nextDouble() < 0.5) "entry" else "exit"
            val (path, node) = randomNode(rule(a, r))
            val same = rule(b, r).nodes().map { it.second }.filter { n -> n.isConst == node.isConst && (if (node.isConst) n.spec == node.spec else n.unit == node.unit) }.toList()
            if (same.isNotEmpty()) {
                val child = with(a, r, rule(a, r).replace(path, same[rng.nextInt(same.size)]))
                if (fits(child)) return child
            }
        }
        return a
    }

    private fun gaussian(): Double {
        var u = 0.0
        while (u == 0.0) u = rng.nextDouble()
        return kotlin.math.sqrt(-2 * kotlin.math.ln(u)) * kotlin.math.cos(2 * kotlin.math.PI * rng.nextDouble())
    }

    private fun nudge(node: Node): Node {
        val spec = node.spec!!
        val span = spec.high - spec.low
        val v = (node.value as Number).toDouble()
        val value = when {
            ps.scratch && logScale(spec) -> round(v * exp(gaussian() * 0.3)).let { if (it == v) v + (if (rng.nextBoolean()) 1 else -1) else it }
            spec.integer -> v + round(gaussian() * maxOf(1.0, 0.1 * span)).let { if (it == 0.0) (if (rng.nextBoolean()) 1.0 else -1.0) else it }
            else -> v + gaussian() * 0.1 * span
        }
        return Node(null, value = quantize(spec, value), spec = spec)
    }

    /** One random change: new subtree, swapped primitive, nudged constant or hoisted subtree. */
    fun mutate(p: Program): Program {
        repeat(5) {
            val r = if (rng.nextDouble() < 0.5) "entry" else "exit"
            val tree = rule(p, r)
            val roll = rng.nextDouble()
            val kind = when { roll < 0.35 -> "subtree"; roll < 0.55 -> "point"; roll < 0.85 -> "constant"; else -> "hoist" }
            var new: Node? = null
            when (kind) {
                "constant" -> tree.nodes().filter { it.second.isConst }.toList().takeIf { it.isNotEmpty() }?.let { cs ->
                    val (path, node) = cs[rng.nextInt(cs.size)]
                    new = tree.replace(path, nudge(node))
                }
                "point" -> tree.nodes().filter { !it.second.isConst }.mapNotNull { (path, n) -> ps.sameSignature(n.prim!!).takeIf { it.isNotEmpty() }?.let { Triple(path, n, it) } }.toList()
                    .takeIf { it.isNotEmpty() }?.let { opts ->
                        val (path, node, alts) = opts[rng.nextInt(opts.size)]
                        new = tree.replace(path, Node(alts[rng.nextInt(alts.size)], node.args))
                    }
                "hoist" -> tree.nodes().filter { !it.second.isConst }.flatMap { (path, n) ->
                    n.nodes().filter { (sp, sub) -> sp.isNotEmpty() && !sub.isConst && sub.unit == n.unit }.map { path to it.second }
                }.toList().takeIf { it.isNotEmpty() }?.let { opts ->
                    val (path, sub) = opts[rng.nextInt(opts.size)]
                    new = tree.replace(path, sub)
                }
            }
            if (new == null) {
                val (path, node) = randomNode(tree, internal = 1.0)
                val room = maxDepth - path.size
                val sub = try {
                    randomTree(ps, node.unit!!, rng.nextInt(1, maxOf(2, minOf(room, 4)) + 1), rng, inExit = r == "exit" && ps.state)
                } catch (e: IllegalArgumentException) {
                    null
                }
                if (sub != null) new = tree.replace(path, sub)
            }
            val n = new ?: return@repeat
            val child = with(p, r, n)
            if (fits(child)) return child
        }
        return p
    }

    /** Up to [tries] constants moved one step and a bigger step either way; every improvement kept (the memetic step). */
    fun hillClimb(start: Program, startFit: Double, tries: Int = 8): Pair<Program, Double> {
        var program = start
        var fit = startFit
        repeat(tries) {
            val consts = listOf("entry", "exit").flatMap { r -> rule(program, r).nodes().filter { it.second.isConst }.map { Triple(r, it.first, it.second) } }
            if (consts.isEmpty()) return program to fit
            val (r, path, node) = consts[rng.nextInt(consts.size)]
            val spec = node.spec!!
            val v = (node.value as Number).toDouble()
            val steps = if (spec.integer) setOf(v - 1, v + 1, round(v * 0.8), round(v * 1.25)) else ((spec.high - spec.low) / 200).let { st -> setOf(v - 5 * st, v - st, v + st, v + 5 * st) }
            for (value in steps.sorted()) {
                val child = with(program, r, rule(program, r).replace(path, Node(null, value = quantize(spec, value), spec = spec)))
                if (child.key != program.key && fits(child)) {
                    val f = fitness(child)
                    if (f > fit) {
                        program = child
                        fit = f
                        break
                    }
                }
            }
        }
        return program to fit
    }

    private fun breed(pop: List<Program>, fit: DoubleArray, n: Int, seen: MutableSet<String>): List<Program> {
        val children = mutableListOf<Program>()
        while (children.size < n) {
            val r = rng.nextDouble()
            val parent = pick(pop, fit)
            var child = when {
                r < s.crossover -> crossover(parent, pick(pop, fit))
                r < s.crossover + s.mutation -> mutate(parent)
                else -> parent
            }
            repeat(3) { if (child.key in seen) child = mutate(child) } // keep the population diverse
            seen += child.key
            children += child
        }
        return children
    }

    private fun rank(pop: List<Program>, fitIn: DoubleArray): Pair<List<Program>, DoubleArray> {
        val fit = fitIn.copyOf()
        if (dedupe) { // a program trading exactly like a fitter one counts once
            val first = HashSet<String>()
            for (i in fit.indices.sortedByDescending { fit[it] }) {
                val sig = signature[pop[i].key] ?: continue
                if (!first.add(sig)) fit[i] = 2 * EVOLVE_REJECTED
            }
        }
        var order = fit.indices.sortedByDescending { fit[it] }
        val p = order.map { pop[it] }.toMutableList()
        val f = order.map { fit[it] }.toDoubleArray()
        if (tune > 0) {
            for (i in 0 until minOf(tune, p.size)) if (f[i] > EVOLVE_REJECTED / 2) hillClimb(p[i], f[i]).let { (q, g) -> p[i] = q; f[i] = g }
            order = f.indices.sortedByDescending { f[it] }
            return order.map { p[it] } to order.map { f[it] }.toDoubleArray()
        }
        return p to f
    }

    /** Runs the search; [progress] gets (generation, best fitness, its program) and may stop it by returning false. */
    suspend fun run(progress: suspend (Int, Double, Program) -> Boolean = { _, _, _ -> true }): EvolutionResult {
        val size = maxOf(4, s.population / islands)
        var isles = (0 until islands).map { initialPopulation(size).let { pop -> pop to DoubleArray(pop.size) { fitness(pop[it]) } } }
        val hall = LinkedHashMap<String, Candidate>()
        val history = mutableListOf<Pair<Double, Double?>>()
        var lastGen = 0
        for (gen in 0 until s.generations) {
            lastGen = gen
            if (islands > 1 && gen > 0 && gen % 10 == 0) { // ring migration: each island's best two replace the worst of the next
                isles = isles.mapIndexed { i, (pop, fit) ->
                    val (srcPop, srcFit) = isles[(i - 1 + isles.size) % isles.size]
                    val k = minOf(2, pop.size / 2)
                    val order = fit.indices.sortedByDescending { fit[it] }
                    val best = srcFit.indices.sortedByDescending { srcFit[it] }.take(k)
                    (order.take(pop.size - k).map { pop[it] } + best.map { srcPop[it] }) to (order.take(pop.size - k).map { fit[it] } + best.map { srcFit[it] }).toDoubleArray()
                }
            }
            isles = isles.map { (pop, fit) -> rank(pop, fit) }
            for ((pop, fit) in isles) for (i in 0 until minOf(s.hallOfFame, pop.size)) {
                if (fit[i] <= EVOLVE_REJECTED / 2) continue
                val k = if (dedupe) signature[pop[i].key] ?: pop[i].key else pop[i].key
                val have = hall[k]
                if (have == null || (dedupe && fit[i] > have.fitness)) hall[k] = Candidate(pop[i], fit[i], gen)
            }
            val kept = hall.entries.sortedByDescending { it.value.fitness }.take(s.hallOfFame)
            hall.clear()
            kept.forEach { hall[it.key] = it.value }
            val (topPop, topFit) = isles.maxBy { it.second[0] }
            history += topFit[0] to validation(topPop[0])
            if (!progress(gen, topFit[0], topPop[0])) break
            if (gen == s.generations - 1) break
            isles = isles.map { (pop, fit) ->
                val nElite = maxOf(1, round(pop.size * s.elite).toInt())
                val elite = pop.take(nElite)
                val children = breed(pop, fit, pop.size - nElite, elite.map { it.key }.toMutableSet())
                (elite + children) to (fit.take(nElite) + children.map { fitness(it) }).toDoubleArray()
            }
        }
        val best = select(hall.values.toList().ifEmpty { isles.maxBy { it.second[0] }.let { (p, f) -> listOf(Candidate(p[0], f[0], lastGen)) } })
        return EvolutionResult(best.program, best.fitness, data.map { report(it, best.program) }, history, hall.values.sortedByDescending { it.fitness }, s.objective, evaluations, best.generation)
    }

    /** The hall-of-fame program that does best on validation (the training fitness breaks ties). */
    private fun select(hall: List<Candidate>): Candidate {
        hall.forEach { it.validation = validation(it.program) }
        if (hall[0].validation == null) return hall.maxBy { it.fitness }
        return hall.maxWith(compareBy<Candidate> { it.validation }.thenBy { it.fitness })
    }

    private fun report(d: SymbolData, p: Program): SymbolReport {
        val pos = positions(d, p) ?: DoubleArray(d.o.size)
        fun part(bounds: Pair<Int, Int>?): Pair<BacktestResult?, BacktestResult?> {
            val (a, b) = bounds ?: return null to null
            val o = Optimizer.slice(d.o, a, b)
            return fromPositions(o, pos.copyOfRange(a, b), "evolved", emptyMap(), s.fee, slippage = s.slippage) to buyAndHold(o, s.fee, slippage = s.slippage)
        }
        val (train, _) = part(0 to d.trainEnd)
        val (validation, vb) = part(d.validation)
        val (test, tb) = part(d.test)
        return SymbolReport(d.symbol, train!!, validation, test, vb, tb)
    }
}

/**
 * The same candles in random order (desktop `shuffle_candles`): every move is kept (open vs previous close, high /
 * low / close vs open), so volatility and drift stay, but no pattern in time is left.
 */
fun shuffleCandles(o: Ohlc, rng: Random): Ohlc {
    val n = o.size
    val moves = (1 until n).map { i -> doubleArrayOf(o.open[i] / o.close[i - 1], o.high[i] / o.open[i], o.low[i] / o.open[i], o.close[i] / o.open[i]) }
    val order = moves.indices.shuffled(rng)
    val open = DoubleArray(n)
    val high = DoubleArray(n)
    val low = DoubleArray(n)
    val close = DoubleArray(n)
    open[0] = o.open[0]; high[0] = o.high[0]; low[0] = o.low[0]; close[0] = o.close[0]
    order.forEachIndexed { k, j ->
        val (gap, hi, lo, c) = moves[j].toList()
        val start = close[k] * gap
        open[k + 1] = start
        high[k + 1] = start * hi
        low[k + 1] = start * lo
        close[k + 1] = start * c
    }
    val volume = DoubleArray(n) { if (it == 0) o.volume[0] else o.volume[order[it - 1] + 1] }
    return Ohlc(open, high, low, close, o.time, volume)
}

/**
 * The whole search, with the permutation test when [EvolveSettings.permutations] > 0: the same search on shuffled
 * candles that many times; the result's p-value says how often noise scored as well.
 */
suspend fun evolve(
    frames: Map<String, Ohlc>,
    settings: EvolveSettings,
    phase: suspend (String) -> Unit = {},
    progress: suspend (Int, Double, Program) -> Boolean = { _, _, _ -> true },
): EvolutionResult {
    phase("Evolving")
    val main = Evolver(frames, settings)
    val result = main.run(progress)
    if (settings.permutations > 0) {
        val real = result.fitness
        val rng = Random(main.seed + 1)
        val shuffled = (1..settings.permutations).map { i ->
            phase("Shuffled prices $i/${settings.permutations}")
            Evolver(frames.mapValues { shuffleCandles(it.value, rng) }, settings.copy(permutations = 0, seed = main.seed + 1 + i)).run { _, _, _ -> true }.fitness
        }
        result.permutation = PermutationTest(real, shuffled)
    }
    return result
}
