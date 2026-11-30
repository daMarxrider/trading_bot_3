// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.backtest.Aggregate
import io.github.damarxrider.tradebot.backtest.BacktestResult
import io.github.damarxrider.tradebot.backtest.Objective
import io.github.damarxrider.tradebot.backtest.Optimizer
import io.github.damarxrider.tradebot.backtest.buyAndHold
import io.github.damarxrider.tradebot.backtest.fitness
import io.github.damarxrider.tradebot.backtest.fromPositions
import io.github.damarxrider.tradebot.backtest.objectiveValue
import io.github.damarxrider.tradebot.backtest.periodsPerYear
import io.github.damarxrider.tradebot.backtest.selectFrames
import io.github.damarxrider.tradebot.backtest.simulate
import io.github.damarxrider.tradebot.backtest.walkForwardPlan
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.round
import kotlin.math.sqrt
import kotlin.random.Random

/*
 * The search (desktop #83, src/tradebot/evolve/search.py): genetic programming of whole strategies with its
 * overfitting safeguards. A population of random programs (ramped half-and-half) evolves by tournament selection,
 * subtree crossover (also swapping whole rules), and mutation (new subtree, swapped primitive, nudged constant,
 * hoisted subtree, and from scratch a normalised ratio); the best few survive (elitism); fitness pays parsimony per
 * node. From scratch the search also grows a library of evolved building blocks, counts programs that trade alike
 * once, tunes the constants of a new shape jointly, polishes the best results, and reports the deflated Sharpe ratio.
 * The data is split by date into training segments, validation and test: fitness on training only, the result picked
 * from the hall of fame on validation and scored once on the unseen test part; shuffled prices and walk-forward
 * folds check it further.
 */

const val EVOLVE_REJECTED = -1e9
val LIMITS = 6 to 40
val SCRATCH_LIMITS = 12 to 100
const val SCRATCH_PERMUTATIONS = 5
const val SCRATCH_FOLDS = 3
const val SCRATCH_JOINT = 24
const val SCRATCH_REFINE = 3
const val TIE_SLACK = 0.005
const val SCRATCH_NORMALISE = 0.1
const val SCRATCH_ISLANDS = 4
const val SIGNIFICANT = 0.95

/** The run's settings (the desktop Evolver's keyword arguments); null = the desktop's default (which depends on from scratch). */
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
    val library: Boolean? = null,
    val libraryEvery: Int = 5,
    val dedupe: Boolean? = null,
    val deflate: Boolean? = null,
    val tune: Int? = null,
    val islands: Int? = null,
    val migrateEvery: Int = 10,
    val migrants: Int = 2,
    val joint: Int? = null,
    val normalise: Double? = null,
    val polish: Int? = null,
    /** Shuffled-price runs; null: 0, from scratch [SCRATCH_PERMUTATIONS]. */
    val permutations: Int? = null,
    /** Walk-forward folds; null: 0, from scratch [SCRATCH_FOLDS]. */
    val folds: Int? = null,
    val seed: Int? = null,
) {
    val permutationRuns: Int get() = permutations ?: if (fromScratch) SCRATCH_PERMUTATIONS else 0
    val foldRuns: Int get() = folds ?: if (fromScratch) SCRATCH_FOLDS else 0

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
                folds = if (good) (if (n < 1500) 0 else 3) else (if (n < 600) 0 else minOf(5, maxOf(3, n / 1000))),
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
) {
    fun part(name: String): BacktestResult? = when (name) { "train" -> train; "validation" -> validation; else -> test }
    fun buyHold(name: String): BacktestResult? = when (name) { "validation" -> validationBuyHold; "test" -> testBuyHold; else -> null }
}

/** The same search on shuffled candles: how often it found something as good on noise (out of sample). */
class PermutationTest(val score: Double, val shuffled: List<Double>, val part: String = "test") {
    /** Share of runs (counting the real one) at least as good as the real result: small = unlikely to be luck. */
    val p: Double get() = (1 + shuffled.count { it >= score }).toDouble() / (shuffled.size + 1)
}

/** The result's training Sharpe ratio, corrected for how many distinct strategies the search tried. */
class Deflated(val probability: Double, val sharpe: Double, val luck: Double, val trials: Int) {
    val significant: Boolean get() = probability >= SIGNIFICANT
}

/** The whole search once per fold: evolved on a rolling window, scored on the stretch after it. */
class WalkForward(val folds: List<EvolutionResult>) {
    fun scores(): List<Double?> = folds.map { it.aggregated("test") }
    fun losing(): Int = scores().count { it != null && it < 0 }

    /** Folds in which the result beat buy & hold on at least half the symbols. */
    fun beating(): Int = folds.count { it.beats("test") >= it.reports.size / 2.0 }

    fun warnings(objective: String): List<String> {
        val n = folds.size
        val out = mutableListOf<String>()
        val k = losing()
        if (k > n / 2.0 - 1e-9 && k > 0) out += "Walk-forward: evolved afresh on $n rolling windows, the result had a negative $objective on the unseen stretch after its window in $k of $n folds."
        val b = beating()
        if (b < n / 2.0) out += "Walk-forward: the fold results beat buy & hold in only $b of $n folds."
        return out
    }
}

class EvolutionResult(
    val program: Program,
    val fitness: Double,
    val reports: List<SymbolReport>,
    /** Per generation: the best training fitness and its validation score. */
    val history: List<Pair<Double, Double?>>,
    val hall: List<Candidate>,
    val objective: Objective,
    val aggregate: Aggregate,
    val evaluations: Int,
    val generation: Int,
    /** The part the honest score comes from: "test", else "validation", else null. */
    val unseen: String?,
    val modules: List<Primitive> = emptyList(),
    val deflated: Deflated? = null,
    var permutation: PermutationTest? = null,
    var walkForward: WalkForward? = null,
) {
    private val name get() = objective.label.lowercase()

    /** The objective on [part] ("train", "validation", "test") per symbol. */
    fun objectives(part: String): Map<String, Double> = reports.mapNotNull { r -> r.part(part)?.let { r.symbol to objectiveValue(it.metrics, objective) } }.toMap()

    fun aggregated(part: String = "test"): Double? = objectives(part).values.takeIf { it.isNotEmpty() }?.let { aggregate.of(it.toList()) }

    /** On how many symbols the strategy's XIRR beat buy & hold's on [part]. */
    fun beats(part: String = "test"): Int = reports.count { r -> val res = r.part(part); val bh = r.buyHold(part); res != null && bh != null && res.xirr > bh.xirr }

    fun trades(part: String = "test"): Int = reports.sumOf { it.part(part)?.metrics?.trades ?: 0 }

    /** Plain-language flags, as the desktop's report words them. */
    fun warnings(): List<String> {
        val part = unseen ?: return listOf(
            "There is no validation or test part: every score is in-sample, which says nothing about the future for a rule found in a search this large.",
        )
        val out = mutableListOf<String>()
        val n = reports.size
        val b = beats(part)
        if (b < n / 2.0 || b == 0) out += "On the $part part, the evolved strategy beats buy & hold on only $b of $n symbol${if (n > 1) "s" else ""}."
        val train = aggregated("train")
        val seen = aggregated(part)
        if (train != null && seen != null && train > 0 && seen < train / 2) {
            out += "It is much weaker on unseen data ($name ${formatFixed(train, 2)} in training, ${formatFixed(seen, 2)} on the $part part): probably fitted to noise in the training data."
        }
        val t = trades(part)
        if (t < 3) out += "Only $t trade${if (t != 1) "s" else ""} on the $part part; the score says little."
        val v = objectives(part).values.filter { it.isFinite() }
        if (n > 1 && v.size >= 3 && v.average() > 0 && v.sorted().let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 } < v.average() / 2) {
            out += "The result is carried by one or two symbols (median far below the mean)."
        }
        permutation?.let { pt ->
            if (pt.p > 0.05) {
                val k = pt.shuffled.count { it >= pt.score }
                out += if (k > 0) "It doesn't beat shuffled prices: there (no patterns to find) the evolver scored as well in $k of ${pt.shuffled.size} runs (p = ${formatFixed(pt.p, 2)}). No evidence of a real edge."
                else "It beat all ${pt.shuffled.size} shuffled-price runs, but so few runs can't show p below ${formatFixed(pt.p, 2)}; use 19 or more for p ≤ 0.05."
            }
        }
        deflated?.let { d ->
            if (!d.significant) out += "After allowing for the ${d.trials} different strategies the search tried, the training Sharpe ratio is not significant (deflated Sharpe ratio ${formatFixed(d.probability, 2)}, needs $SIGNIFICANT): luck alone reaches that high."
        }
        walkForward?.let { out += it.warnings(name) }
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

/** The candles from time [lo] (inclusive) to [hi] (exclusive; null = the end). */
internal fun Ohlc.between(lo: Double, hi: Double?): Ohlc {
    val t = time!!
    val a = t.indexOfFirst { it >= lo }.let { if (it < 0) size else it }
    val b = if (hi == null) size else t.indexOfFirst { it >= hi }.let { if (it < 0) size else it }
    return Optimizer.slice(this, a, b)
}

/** Genetic programming of entry / exit rules on one or several symbols. */
class Evolver(frames: Map<String, Ohlc>, val settings: EvolveSettings = EvolveSettings()) {
    private val s = settings
    val maxDepth = s.maxDepth ?: (if (s.fromScratch) SCRATCH_LIMITS else LIMITS).first
    val maxSize = maxOf(s.maxSize ?: (if (s.fromScratch) SCRATCH_LIMITS else LIMITS).second, 4)
    val seed = s.seed ?: Random.nextInt()
    private val rng = Random(seed)
    /** Grows with the library's modules. */
    var ps: PrimitiveSet = if (s.fromScratch) PrimitiveSet.fromScratch(s.state) else PrimitiveSet.default(state = s.state)
        private set
    private val library: Library? = if (s.library ?: s.fromScratch) Library() else null
    private val dedupe = s.dedupe ?: s.fromScratch
    private val deflate = s.deflate ?: s.fromScratch
    private val tune = maxOf(0, s.tune ?: if (s.fromScratch) 3 else 0)
    private val joint = maxOf(0, s.joint ?: if (s.fromScratch) SCRATCH_JOINT else 0)
    private val normalise = maxOf(0.0, s.normalise ?: if (s.fromScratch) SCRATCH_NORMALISE else 0.0)
    private val polish = maxOf(0, s.polish ?: if (s.fromScratch) SCRATCH_REFINE else 0)
    private val islands = maxOf(1, minOf(s.islands ?: if (s.fromScratch) SCRATCH_ISLANDS else 1, s.population / 4))
    val frames: Map<String, Ohlc>
    private val data: List<SymbolData>
    val unseen: String?
    var evaluations = 0
        private set
    private val fitnessCache = HashMap<String, Double>()
    private val validationCache = HashMap<String, Double>()
    private val signature = HashMap<String, String>()
    private val sharpe = LinkedHashMap<String, Double>() // per distinct behaviour: training Sharpe ratio per candle

    init {
        require(s.validation in 0.0..<1.0 && s.test in 0.0..<1.0 && s.validation + s.test <= 0.8) { "validation and test are fractions of the data and may add up to at most 0.8" }
        require(s.population >= 4 && s.generations >= 1 && maxDepth >= 2 && s.segments >= 1) { "need population >= 4, generations >= 1, max_depth >= 2 and segments >= 1" }
        require(s.crossover >= 0 && s.mutation >= 0 && s.crossover + s.mutation <= 1) { "crossover and mutation are probabilities that may add up to at most 1" }
        val (kept, _) = selectFrames(frames, align = false)
        this.frames = kept
        val timeline = kept.values.flatMap { it.time!!.toList() }.toSortedSet().toList()
        val n = timeline.size
        val testAt = if (s.test > 0) n - round(n * s.test).toInt() else n
        val valAt = if (s.validation > 0) testAt - round(n * s.validation).toInt() else testAt
        val testStart = timeline.getOrNull(testAt)
        val valStart = if (valAt < testAt) timeline[valAt] else null
        unseen = if (testStart != null) "test" else if (valStart != null) "validation" else null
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

    // -- scoring --------------------------------------------------------------------------------------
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
    } catch (e: IllegalStateException) {
        null
    }

    /** The training part's returns per candle, all symbols in a row. */
    private fun trainReturns(p: Program): DoubleArray =
        data.flatMap { d -> simulate(d.o.close.copyOfRange(0, d.trainEnd), d.evaluator.positions(p).copyOfRange(0, d.trainEnd), s.fee, s.slippage).toList() }.toDoubleArray()

    private fun perCandleSharpe(r: DoubleArray): Double {
        val m = r.average()
        val sd = sqrt(r.sumOf { (it - m) * (it - m) } / r.size)
        return if (sd > 0) m / sd else Double.NaN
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
            if (dedupe || deflate) train.forEach { trains.append(if (it > 0) '1' else '0') }
            var changes = 0
            for (t in train.indices) if (abs(train[t] - (if (t == 0) 0.0 else train[t - 1])) > 0) changes++
            if (changes / 2.0 < s.minTrades) repeat(d.segments.size) { scores += EVOLVE_REJECTED } else d.segments.forEach { (a, b) -> scores += objectiveOn(d, pos, a, b) }
        }
        var value = if (failed) EVOLVE_REJECTED else s.aggregate.of(scores)
        if (!failed && (dedupe || deflate)) {
            val sig = trains.toString()
            signature[p.key] = sig
            if (deflate && value > EVOLVE_REJECTED / 2 && sig !in sharpe) sharpe[sig] = perCandleSharpe(trainReturns(p))
        }
        value = maxOf(value, EVOLVE_REJECTED) - s.parsimony * p.size
        fitnessCache[p.key] = value
        evaluations++
        return value
    }

    /** The deflated Sharpe ratio of [p] over the distinct strategies tried so far (needs deflate). */
    fun deflated(p: Program): Deflated? {
        if (!deflate || sharpe.isEmpty()) return null
        val r = trainReturns(p)
        val trials = sharpe.values.toDoubleArray()
        val (probability, luck) = deflatedSharpe(r, trials, trials.size)
        return Deflated(probability, perCandleSharpe(r), luck, trials.size)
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
        repeat(20) { randomProgram(ps, depth, rng, full).let { if (fits(it)) return library?.rewrite(it) ?: it } }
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
        repeat(maxOf(1, s.tournament) - 1) { val i = rng.nextInt(pop.size); if (fit[i] > fit[best]) best = i }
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
        var t = simplifyTree(tree, ps)
        library?.let { t = rewrite(t, it.byTemplate) } // parts matching a module are written as the module
        return if (rule == "entry") Program(t, p.exit) else Program(p.entry, t)
    }

    private fun rule(p: Program, rule: String) = if (rule == "entry") p.entry else p.exit

    /** Every constant of [p] as (rule, path, node). */
    private fun constants(p: Program): List<Triple<String, List<Int>, Node>> =
        listOf("entry", "exit").flatMap { r -> rule(p, r).nodes().filter { it.second.isConst }.map { Triple(r, it.first, it.second) }.toList() }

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
        return sqrt(-2 * kotlin.math.ln(u)) * kotlin.math.cos(2 * kotlin.math.PI * rng.nextDouble())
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

    /** A condition: [ratio] below or above a random level. */
    private fun compared(ratio: Node): Node {
        val side = if (rng.nextBoolean()) "below" else "above"
        return Node(ps["$side:ratio"], listOf(ratio, randomConst(ps["below:ratio"].args[1] as ParamSpec, rng)))
    }

    /**
     * A normalised ratio (a generic form, not a particular indicator): smooth(x) / smooth(abs(x)) of a random
     * difference or return x (the shape of RSI), or (x − lowest(x)) / (highest(x) − lowest(x)) of a random price (the
     * shape of the stochastic), with one window shared by its parts.
     */
    private fun normalised(): Node? {
        val n = randomConst(WINDOW, rng, true)
        return try {
            if (rng.nextDouble() < 0.65) {
                val u = if (rng.nextDouble() < 0.7) DIST else RATIO
                val x = randomTree(ps, u, rng.nextInt(if (u == DIST) 2 else 1, 4), rng) // no distance at depth 1
                val smooth = ps["${listOf("wilder", "ema", "sma")[rng.nextInt(3)]}:$u"]
                Node(ps["div:$u,$u"], listOf(Node(smooth, listOf(x, n)), Node(smooth, listOf(Node(ps["abs:$u"], listOf(x)), n))))
            } else {
                val x = randomTree(ps, PRICE, rng.nextInt(1, 3), rng)
                val lo = Node(ps["lowest:price"], listOf(x, n))
                val hi = Node(ps["highest:price"], listOf(x, n))
                val sub = ps["sub:price,price"]
                Node(ps["div:dist,dist"], listOf(Node(sub, listOf(x, lo)), Node(sub, listOf(hi, lo))))
            }
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: NoSuchElementException) {
            null
        }
    }

    /** One random change: new subtree, swapped primitive, nudged constant or hoisted subtree (or a normalised ratio). */
    fun mutate(p: Program): Program {
        repeat(5) {
            val r = if (rng.nextDouble() < 0.5) "entry" else "exit"
            val tree = rule(p, r)
            val roll = rng.nextDouble()
            val kind = when { roll < 0.35 -> "subtree"; roll < 0.55 -> "point"; roll < 0.85 -> "constant"; else -> "hoist" }
            var new: Node? = null
            if (normalise > 0 && rng.nextDouble() < normalise) {
                val unit = if (rng.nextDouble() < 0.5) RATIO else BOOL // a ratio of a rule, or a whole condition on one
                val options = tree.nodes().filter { (_, n) -> !n.isConst && n.unit == unit }.toList()
                val ratio = if (options.isNotEmpty()) normalised() else null
                if (ratio != null) {
                    val path = options[rng.nextInt(options.size)].first
                    val child = with(p, r, tree.replace(path, if (unit == RATIO) ratio else compared(ratio)))
                    if (fits(child)) return tuned(child)
                    return@repeat // too big: another try
                }
            }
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
            val consts = constants(program)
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

    /** The constants of [p] as groups of (rule, path, node); equal constants of one kind are one group. */
    private fun groups(p: Program): List<List<Triple<String, List<Int>, Node>>> =
        constants(p).groupBy { it.third.spec!! to (it.third.value as Number).toDouble() }.values.toList()

    /** [p] with every group of constants set to its value. */
    private fun rebuilt(p: Program, groups: List<List<Triple<String, List<Int>, Node>>>, values: List<Double>): Program {
        var entry = p.entry
        var exit = p.exit
        groups.zip(values).forEach { (g, v) ->
            val spec = g[0].third.spec!!
            g.forEach { (r, path, _) -> if (r == "entry") entry = entry.replace(path, const(spec, v)) else exit = exit.replace(path, const(spec, v)) }
        }
        val child = Program(simplifyTree(entry, ps), simplifyTree(exit, ps))
        return library?.rewrite(child) ?: child
    }

    /**
     * Tunes the constants of [p] together (equal constants move as one): random joint draws first (in a share of them
     * all windows are one), then a compass search from the best draw whose directions move several constants at once,
     * so it can follow a ridge.
     */
    fun jointTune(p: Program, fit: Double, draws: Int = joint): Pair<Program, Double> {
        val gs = groups(p)
        if (gs.isEmpty()) return p to fit
        val specs = gs.map { it[0].third.spec!! }
        val base = gs.map { (it[0].third.value as Number).toDouble() }
        var best = p
        var bestFit = fit
        var bestValues = base
        repeat(draws) {
            val same = rng.nextDouble() < 0.4
            val share = maxOf(0.5, 2.0 / gs.size)
            val move = BooleanArray(gs.size) { rng.nextDouble() < share }
            val window = (randomConst(WINDOW, rng, true).value as Number).toDouble()
            val values = specs.indices.map { i -> if (!move[i]) base[i] else if (same && specs[i] == WINDOW) window else (randomConst(specs[i], rng, true).value as Number).toDouble() }
            val child = rebuilt(p, gs, values)
            if (child.key != p.key && fits(child)) {
                val f = fitness(child)
                if (f > bestFit) { best = child; bestFit = f; bestValues = values }
            }
        }
        if (best === p) return p to fit
        val (cp, cf, _) = compass(p, gs, best, bestFit, bestValues)
        return hillClimb(cp, cf)
    }

    private fun <T> cartesian(values: List<T>, repeat: Int): List<List<T>> =
        (0 until repeat).fold(listOf(emptyList())) { acc, _ -> acc.flatMap { prefix -> values.map { prefix + it } } }

    /**
     * Compass search from [bestValues] (one per group of [p]): diagonal steps over up to 3 constants at a time. A step
     * is [scale] times a fifth of a window, or a fortieth of the range for other constants (at least one grid step),
     * up to [reach] steps either way. A round tries 3 random constants ([full]: every pair); it stops after a round
     * without a gain.
     */
    private fun compass(
        p: Program, gs: List<List<Triple<String, List<Int>, Node>>>, best0: Program, bestFit0: Double, bestValues0: List<Double>,
        rounds: Int = 3, scale: Double = 1.0, full: Boolean = false, reach: Int = 1,
    ): Triple<Program, Double, List<Double>> {
        var best = best0
        var bestFit = bestFit0
        var bestValues = bestValues0
        val specs = gs.map { it[0].third.spec!! }
        repeat(rounds) {
            val order = gs.indices.shuffled(rng)
            val subsets = if (full) {
                val k = minOf(2, order.size)
                if (k == 1) listOf(listOf(order[0])) else order.indices.flatMap { a -> (a + 1 until order.size).map { b -> listOf(order[a], order[b]) } }
            } else listOf(order.take(3))
            var improved = false
            for (dims in subsets) for (signs in cartesian((-reach..reach).toList(), dims.size)) {
                if (signs.all { it == 0 }) continue
                val values = bestValues.toMutableList()
                dims.zip(signs).forEach { (i, sign) ->
                    val sp = specs[i]
                    val v = bestValues[i]
                    values[i] = if (sp.integer) {
                        val step = if (logScale(sp)) maxOf(1.0, round(scale * 0.2 * v)) else maxOf(1.0, round(scale))
                        (quantize(sp, v + sign * step) as Number).toDouble()
                    } else (quantize(sp, v + sign * maxOf(scale / 40, 1.0 / 200) * (sp.high - sp.low)) as Number).toDouble()
                }
                val child = rebuilt(p, gs, values)
                if (child.key != best.key && fits(child)) {
                    val f = fitness(child)
                    if (f > bestFit) { best = child; bestFit = f; bestValues = values; improved = true }
                }
            }
            if (!improved) return Triple(best, bestFit, bestValues)
        }
        return Triple(best, bestFit, bestValues)
    }

    /** Two values of one constant's range close enough to be one: windows within a factor 1.25, others within a twentieth of the range. */
    private fun near(spec: ParamSpec, a: Double, b: Double): Boolean =
        if (logScale(spec) && minOf(a, b) > 0) maxOf(a, b) / minOf(a, b) <= 1.25 else abs(a - b) <= (spec.high - spec.low) / 20

    /**
     * The last polish of a result (#105): nearly equal constants of one kind in one rule are tried as one (kept if
     * that costs at most [TIE_SLACK] of the fitness), then a pattern search with finer and finer compass steps.
     */
    fun refine(start: Program, startFit: Double): Pair<Program, Double> {
        var program = start
        var fit = startFit
        val floor = fit - TIE_SLACK * abs(fit)
        repeat(groups(program).size) {
            val gs = groups(program)
            val values = gs.map { (it[0].third.value as Number).toDouble() }
            var best: Pair<Program, Double>? = null
            for (i in gs.indices) for (j in i + 1 until gs.size) {
                val sp = gs[i][0].third.spec!!
                if (sp != gs[j][0].third.spec || !near(sp, values[i], values[j]) || gs[i].map { it.first }.toSet() != gs[j].map { it.first }.toSet()) continue
                for (v in setOf(values[i], values[j], (quantize(sp, (values[i] + values[j]) / 2) as Number).toDouble())) {
                    val tied = values.toMutableList()
                    tied[i] = v
                    tied[j] = v
                    val child = rebuilt(program, gs, tied)
                    if (fits(child)) {
                        val f = fitness(child)
                        if (f >= floor && (best == null || f > best.second)) best = child to f
                    }
                }
            }
            val b = best ?: return@repeat
            program = b.first
            fit = b.second
        }
        val gs = groups(program)
        var best = program
        var values = gs.map { (it[0].third.value as Number).toDouble() }
        if (gs.isNotEmpty()) for ((scale, reach) in listOf(1.0 to 1, 0.5 to 1, 0.2 to 2)) { // finer steps once coarse ones stop helping
            val (b, f, v) = compass(program, gs, best, fit, values, 10, scale, true, reach)
            best = b
            fit = f
            values = v
        }
        return best to fit
    }

    /** [p] after [jointTune] (a newly built shape is judged only once its constants fit). */
    private fun tuned(start: Program): Program {
        if (joint == 0) return start
        var p = start
        if ("held" in ps && rng.nextDouble() < 0.5) { // a fixed holding period: the plain way to take a signal
            p = Program(p.entry, Node(ps["held"], listOf(randomConst(ps["held"].args[0] as ParamSpec, rng, true))))
        }
        val f = fitness(p)
        return if (f > EVOLVE_REJECTED / 2) jointTune(p, f).first else p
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

    /** Promotes the subtrees shared by the best fifth of every island to modules and rewrites everyone. */
    private fun growLibrary(isles: List<Pair<List<Program>, DoubleArray>>): List<Pair<List<Program>, DoubleArray>> {
        val lib = library ?: return isles
        val good = isles.flatMap { (pop, fit) -> pop.indices.take(maxOf(10, pop.size / 5)).filter { fit[it] > EVOLVE_REJECTED / 2 }.map { pop[it] } }
        val (grown, new) = lib.grow(good, ps)
        ps = grown
        if (new.isEmpty()) return isles
        return isles.map { (pop, _) -> pop.map { lib.rewrite(it) }.let { r -> r to DoubleArray(r.size) { fitness(r[it]) } } }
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
            if (library != null && gen > 0 && gen % maxOf(1, s.libraryEvery) == 0) isles = growLibrary(isles)
            if (islands > 1 && gen > 0 && gen % maxOf(1, s.migrateEvery) == 0) { // ring migration: each island's best replace the worst of the next
                isles = isles.mapIndexed { i, (pop, fit) ->
                    val (srcPop, srcFit) = isles[(i - 1 + isles.size) % isles.size]
                    val k = minOf(maxOf(0, s.migrants), pop.size / 2)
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
        for ((k, c) in hall.entries.sortedByDescending { it.value.fitness }.take(polish)) { // the final polish
            val (p, f) = refine(c.program, c.fitness)
            if (p.key != c.program.key) {
                val key = if (dedupe) signature[p.key] ?: p.key else p.key
                hall.remove(k)
                if (key !in hall || f > hall.getValue(key).fitness) hall[key] = Candidate(p, f, c.generation)
            }
        }
        val best = select(hall.values.toList().ifEmpty { isles.maxBy { it.second[0] }.let { (p, f) -> listOf(Candidate(p[0], f[0], lastGen)) } })
        return EvolutionResult(
            best.program, best.fitness, data.map { report(it, best.program) }, history, hall.values.sortedByDescending { it.fitness },
            s.objective, s.aggregate, evaluations, best.generation, unseen, library?.modules.orEmpty(), deflated(best.program),
        )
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
 * The whole search (desktop `evolve`): with [EvolveSettings.permutationRuns], the same search that many times on
 * shuffled candles, compared on the unseen part ([PermutationTest]); with [EvolveSettings.foldRuns], once per
 * walk-forward fold ([WalkForward]). [phase] names each run.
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
    val part = result.unseen
    val perms = settings.permutationRuns
    if (perms > 0 && part != null) {
        val rng = Random(main.seed + 1)
        val shuffled = (1..perms).mapNotNull { i ->
            phase("Shuffled prices $i/$perms")
            val run = Evolver(main.frames.mapValues { shuffleCandles(it.value, rng) }, settings.copy(permutations = 0, folds = 0, seed = rng.nextInt()))
                .run { _, _, _ -> true }
            run.aggregated(part)
        }
        result.permutation = PermutationTest(result.aggregated(part) ?: Double.NaN, shuffled, part)
    }
    val folds = settings.foldRuns
    if (folds > 0) result.walkForward = walkForwardEvolve(main, settings, folds, phase)
    return result
}

/** The search once per fold of the walk-forward plan (rolling windows): each evolves on its window and is scored on the stretch after it. */
private suspend fun walkForwardEvolve(main: Evolver, settings: EvolveSettings, folds: Int, phase: suspend (String) -> Unit, trainFraction: Double = 0.7): WalkForward {
    val timeline = main.frames.values.flatMap { it.time!!.toList() }.toSortedSet().toList()
    val rng = Random(main.seed + 2)
    val out = mutableListOf<EvolutionResult>()
    for ((i, plan) in walkForwardPlan(timeline.size, folds, trainFraction = trainFraction).withIndex()) {
        val (start, split, end) = plan
        val label = "Walk-forward fold ${i + 1}/$folds"
        phase(label)
        val lo = timeline[start]
        val hi = if (end < timeline.size) timeline[end] else null
        val cut = main.frames.mapValues { it.value.between(lo, hi) }
        val test = (end - split).toDouble() / (end - start)
        val validation = minOf(settings.validation, 0.8 - test)
        try {
            out += Evolver(cut, settings.copy(seed = rng.nextInt(), test = test, validation = validation, permutations = 0, folds = 0)).run { _, _, _ -> true }
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("walk-forward ${label.removePrefix("Walk-forward ")}: ${e.message}")
        }
    }
    return WalkForward(out)
}

/** The parts of an evolution, in order (desktop `PARTS`). */
val PARTS = listOf("train", "validation", "test")

/**
 * [report]'s equity per part on one axis (desktop `curves`): each part continues where the one before ended, and is
 * NaN outside its own stretch, so the parts draw as one line in their own colours.
 */
fun chainedEquity(report: SymbolReport): List<Pair<String, DoubleArray>> =
    chainedEquity(PARTS.mapNotNull { p -> report.part(p)?.equity?.let { p to it } })

/** [chainedEquity] over (part, equity) in order; empty parts are left out. */
fun chainedEquity(given: List<Pair<String, DoubleArray>>): List<Pair<String, DoubleArray>> {
    val parts = given.filter { it.second.isNotEmpty() }
    val total = parts.sumOf { it.second.size }
    var offset = 0
    var last: Double? = null
    return parts.map { (name, eq) ->
        val scale = last?.let { l -> if (eq[0] != 0.0) l / eq[0] else 1.0 } ?: 1.0
        val out = DoubleArray(total) { Double.NaN }
        eq.forEachIndexed { i, v -> out[offset + i] = v * scale }
        // the next part starts at this one's last value, so the line has no gap
        offset += eq.size
        last = eq.last() * scale
        name to out
    }
}

/**
 * A baseline's equity on the chained parts' axis (desktop: buy and hold and monthly investing over the shown symbol's
 * candles): its last [length] values, NaN before when it is shorter.
 */
fun alignBaseline(equity: DoubleArray, length: Int): DoubleArray =
    DoubleArray(length) { i -> equity.getOrNull(equity.size - length + i) ?: Double.NaN }
