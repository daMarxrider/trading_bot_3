// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt
import kotlin.random.Random

// The desktop's parameter search (src/tradebot/optimize: base.py, genetic.py, pso.py) for one symbol on the CPU:
// candidates are vectors in [0, 1]^D decoded onto the parameter ranges, searched on the first part of the candles
// and reported out-of-sample on the rest. The first candidate is the strategy's current parameters, so a search
// never ends worse than them in-sample.

enum class Objective(val label: String) {
    Sharpe("Sharpe"), Return("Return"), Calmar("Calmar");

    /** The glossary key (desktop OBJECTIVES). */
    val key: String get() = name.lowercase()
}

enum class SearchMethod(val label: String, val key: String) { Genetic("Genetic algorithm", "ga"), Swarm("Particle swarm", "pso") }

/** The desktop's `batch_fitness` for one series of per-candle returns; higher is better. */
fun fitness(returns: DoubleArray, ppy: Double, objective: Objective): Double {
    var e = 1.0
    val equity = DoubleArray(returns.size) { e *= 1 + returns[it]; e }
    return when (objective) {
        Objective.Return -> equity.last() - 1
        Objective.Calmar -> {
            val years = returns.size / ppy
            val cagr = equity.last().pow(1 / years) - 1
            cagr / (maxDrawdown(equity) + 1e-9)
        }
        Objective.Sharpe -> {
            val mean = returns.average()
            val std = sqrt(returns.sumOf { (it - mean) * (it - mean) } / returns.size)
            mean / (std + 1e-12) * sqrt(ppy)
        }
    }
}

/** A finished search: the parameters, their in- and out-of-sample backtests and baselines, and the history. */
class OptimizationResult(
    val params: Map<String, Double>,
    val fitness: Double,
    /** Best fitness per generation (and the final pick). */
    val history: List<Double>,
    val train: BacktestResult,
    val test: BacktestResult?,
    val testBuyHold: BacktestResult?,
    val evaluations: Int,
    val objective: Objective,
    val method: SearchMethod,
)

/** The value of [objective] from a backtest's metrics, for comparing in- and out-of-sample (the desktop's `objective_value`). */
fun objectiveValue(m: Metrics, objective: Objective): Double = when (objective) {
    Objective.Return -> m.totalReturn
    Objective.Calmar -> if (m.maxDrawdown > 0) m.cagr / m.maxDrawdown else Double.POSITIVE_INFINITY
    Objective.Sharpe -> m.sharpe
}

/** Rejection fitness: too few trades, or a NaN score. */
const val REJECTED = -1e9

class Optimizer(
    val strategy: Strategy,
    val candles: Ohlc,
    val fee: Double = 0.001,
    val slippage: Double = 0.0,
    val objective: Objective = Objective.Sharpe,
    val population: Int = 64,
    val generations: Int = 20,
    val trainFraction: Double = 0.7,
    val minTrades: Int = 2,
    /** Parameters held at a value instead of searched. */
    val fixed: Map<String, Double> = emptyMap(),
    /** The parameters the search starts from (the first candidate); the strategy's defaults if empty. */
    val start: Map<String, Double> = emptyMap(),
    seed: Int = 0,
    /** Direction, sizing, margin and the blackout / flat rules every candidate is traded with. */
    val options: TradeOptions = TradeOptions(),
    /** The candle the test part starts at (walk-forward folds); null: [trainFraction] of the candles. */
    splitAt: Int? = null,
    /** Scores a parameter set instead of [rawScore] (several symbols at once); null: this symbol alone. */
    private val scorer: ((Map<String, Double>) -> Double)? = null,
) {
    private val rng = Random(seed)
    val space: List<ParamSpec> = strategy.params.filter { it.name !in fixed }
    private val split = (splitAt ?: (candles.size * trainFraction).toInt()).coerceAtMost(candles.size)
    private val train: Ohlc = slice(candles, 0, split)
    private val test: Ohlc = slice(candles, split, candles.size)
    private val ppy = periodsPerYear(requireNotNull(candles.time) { "candles need times" })
    private val cache = HashMap<List<Double>, Double>()
    var evaluations = 0
        private set

    init {
        require(trainFraction > 0) { "the training fraction must be above 0" }
        require(split >= 2) { "the training part has $split candle(s), at least 2 are needed" }
        require(space.isNotEmpty()) { "${strategy.displayName} has no parameters to search" }
    }

    /** One value per gene, clipped to the range and rounded for whole-number parameters (the desktop's `Param.clip`). */
    fun decode(genome: DoubleArray): Map<String, Double> {
        val out = HashMap(fixed)
        space.forEachIndexed { i, spec ->
            val v = (spec.low + genome[i] * (spec.high - spec.low)).coerceIn(spec.low, spec.high)
            out[spec.name] = if (spec.integer) round(v) else v
        }
        return out
    }

    fun encode(params: Map<String, Double>): DoubleArray =
        DoubleArray(space.size) { i -> space[i].let { s -> ((params[s.name] ?: s.default) - s.low) / ((s.high - s.low).takeIf { it != 0.0 } ?: 1.0) } }

    /** In-sample fitness of one parameter set; cached, since whole-number parameters repeat a lot. */
    fun evaluate(given: Map<String, Double>): Double {
        val params = strategy.canonical(given) // a pool's switches: equivalent subsets share one cached score
        val key = strategy.params.map { params[it.name] ?: it.default }
        cache[key]?.let { return it }
        evaluations++
        val raw = scorer?.invoke(params) ?: rawScore(params)
        val f = if (raw == REJECTED) REJECTED else raw - strategy.complexity(params)
        cache[key] = f
        return f
    }

    /** In-sample objective of [params] on this symbol; [REJECTED] with too few trades or a NaN score. */
    fun rawScore(params: Map<String, Double>): Double {
        val (pos, fills) = traded(train, strategy, params, options)
        var changes = 0
        for (t in pos.indices) if (abs(pos[t] - (if (t == 0) 0.0 else pos[t - 1])) > 0) changes++
        if (changes / 2.0 < minTrades) return REJECTED
        val returns = if (needsMargin(pos, options.margin)) {
            simulateMargin(train.close, pos, fee, slippage, options.margin, train.low, train.high, null, ppy).first
        } else {
            simulate(train.close, pos, fee, slippage, fills)
        }
        return fitness(returns, ppy, objective).let { if (it.isNaN()) REJECTED else it }
    }

    /** Buy & hold's in-sample objective (for "at least N symbols beating buy & hold"). */
    val buyHoldScore: Double by lazy { fitness(simulate(train.close, DoubleArray(train.size) { 1.0 }, fee, slippage), ppy, objective) }

    /** The full result of [params]: in- and out-of-sample backtests and the test part's buy & hold. */
    fun resultFor(params: Map<String, Double>, method: SearchMethod): OptimizationResult = finish(params, evaluate(params), emptyList(), method)

    private fun evaluate(genomes: List<DoubleArray>): DoubleArray = DoubleArray(genomes.size) { evaluate(decode(genomes[it])) }

    private fun initial(): MutableList<DoubleArray> {
        val first = encode(strategy.resolve(start)).map { it.coerceIn(0.0, 1.0) }.toDoubleArray()
        return MutableList(population) { if (it == 0) first else DoubleArray(space.size) { rng.nextDouble() } }
    }

    /** Box-Muller normal draws. */
    private fun gaussian(): Double {
        var u = 0.0
        while (u == 0.0) u = rng.nextDouble()
        return sqrt(-2.0 * kotlin.math.ln(u)) * kotlin.math.cos(2 * kotlin.math.PI * rng.nextDouble())
    }

    /**
     * Tournament selection, BLX-0.25 blend crossover, Gaussian mutation and elitism (the desktop's GA).
     * [progress] gets the generation, the best fitness and its parameters; cancelling the coroutine stops the search.
     */
    suspend fun genetic(
        eliteFraction: Double = 0.1,
        mutationRate: Double = 0.2,
        mutationScale: Double = 0.15,
        tournament: Int = 3,
        progress: suspend (Int, Double, Map<String, Double>) -> Unit = { _, _, _ -> },
    ): OptimizationResult {
        val nElite = maxOf(1, (population * eliteFraction).toInt())
        var pop: List<DoubleArray> = initial()
        var fit = evaluate(pop)
        val history = ArrayList<Double>()
        repeat(generations) { gen ->
            val order = fit.indices.sortedByDescending { fit[it] }
            pop = order.map { pop[it] }
            fit = DoubleArray(order.size) { fit[order[it]] }
            history += fit[0]
            progress(gen, fit[0], decode(pop[0]))
            fun pick(): DoubleArray {
                var best = rng.nextInt(pop.size)
                repeat(tournament - 1) { val c = rng.nextInt(pop.size); if (fit[c] > fit[best]) best = c }
                return pop[best]
            }
            val children = List(population - nElite) {
                val a = pick()
                val b = pick()
                DoubleArray(space.size) { d ->
                    var c = a[d] + (rng.nextDouble() * 1.5 - 0.25) * (b[d] - a[d])
                    if (rng.nextDouble() < mutationRate) c += gaussian() * mutationScale
                    c.coerceIn(0.0, 1.0)
                }
            }
            pop = pop.take(nElite) + children
            fit = fit.copyOfRange(0, nElite) + evaluate(children)
        }
        val best = fit.indices.maxBy { fit[it] }
        history += fit[best]
        return finish(decode(pop[best]), fit[best], history, SearchMethod.Genetic)
    }

    /** Particle swarm with the Clerc-Kennedy constriction coefficients and absorbing walls (the desktop's PSO). */
    suspend fun swarm(
        inertia: Double = 0.7298,
        cognitive: Double = 1.49618,
        social: Double = 1.49618,
        maxVelocity: Double = 0.2,
        progress: suspend (Int, Double, Map<String, Double>) -> Unit = { _, _, _ -> },
    ): OptimizationResult {
        val x = initial()
        val v = MutableList(population) { DoubleArray(space.size) { (rng.nextDouble() * 2 - 1) * maxVelocity / 2 } }
        var fit = evaluate(x)
        val pBest = x.map { it.copyOf() }.toMutableList()
        val pFit = fit.copyOf()
        var g = pFit.indices.maxBy { pFit[it] }
        val history = ArrayList<Double>()
        repeat(generations) { it ->
            history += pFit[g]
            progress(it, pFit[g], decode(pBest[g]))
            for (i in x.indices) for (d in 0 until space.size) {
                var vel = inertia * v[i][d] + cognitive * rng.nextDouble() * (pBest[i][d] - x[i][d]) + social * rng.nextDouble() * (pBest[g][d] - x[i][d])
                vel = vel.coerceIn(-maxVelocity, maxVelocity)
                var pos = x[i][d] + vel
                if (pos < 0.0 || pos > 1.0) {
                    pos = pos.coerceIn(0.0, 1.0)
                    vel = 0.0 // absorbing walls: stop at the range limit
                }
                x[i][d] = pos
                v[i][d] = vel
            }
            fit = evaluate(x)
            for (i in x.indices) if (fit[i] > pFit[i]) {
                pBest[i] = x[i].copyOf()
                pFit[i] = fit[i]
            }
            g = pFit.indices.maxBy { pFit[it] }
        }
        history += pFit[g]
        return finish(decode(pBest[g]), pFit[g], history, SearchMethod.Swarm)
    }

    private fun finish(params: Map<String, Double>, fit: Double, history: List<Double>, method: SearchMethod): OptimizationResult {
        val trainResult = backtest(train, strategy, params, options, fee, slippage = slippage)
        val testResult = if (test.size > 2) backtest(test, strategy, params, options, fee, slippage = slippage) else null
        val testBh = if (test.size > 2) buyAndHold(test, fee, slippage = slippage) else null
        return OptimizationResult(params, fit, history, trainResult, testResult, testBh, evaluations, objective, method)
    }

    companion object {
        fun slice(o: Ohlc, from: Int, to: Int): Ohlc = Ohlc(
            o.open.copyOfRange(from, to), o.high.copyOfRange(from, to), o.low.copyOfRange(from, to),
            o.close.copyOfRange(from, to), o.time?.copyOfRange(from, to), o.volume.copyOfRange(from, to),
        )
    }
}
