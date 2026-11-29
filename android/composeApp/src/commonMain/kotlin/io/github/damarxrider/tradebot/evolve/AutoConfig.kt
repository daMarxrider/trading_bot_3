// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.backtest.Aggregate
import io.github.damarxrider.tradebot.backtest.Objective
import io.github.damarxrider.tradebot.indicators.Ohlc
import kotlin.math.exp
import kotlin.math.ln
import kotlin.random.Random

/*
 * Auto-configure (desktop #101, src/tradebot/evolve/autoconfig.py): a search chooses the Evolver settings for the
 * data at hand. An outer successive-halving search: every candidate runs a shortened evolve on the data without its
 * newest test part, ranked by robustness (never the training score); the weaker half is dropped before the survivors
 * get a longer run. The test part is touched once, by the final run with the chosen settings.
 */

const val GAP_WEIGHT = 0.5
const val DEFLATE_WEIGHT = 1.0
const val CONSISTENCY_WEIGHT = 0.5
const val AUTO_MIN_TRADES = 3
const val AUTO_FAILED = -1e9

/** Per level: candidates, rounds, and the checks every candidate gets (shuffled-price runs, folds). */
private val EFFORT = mapOf("good" to listOf(8, 3, 0, 0), "best" to listOf(16, 4, 9, 3))

/**
 * Out-of-sample quality of one candidate, never its training score: the mean of the validation score minus
 * [GAP_WEIGHT] times the training-over-validation gap, the walk-forward folds' mean and worst, and the margin over
 * the best shuffled run; minus penalties for an insignificant deflated Sharpe ratio and, with several symbols, for
 * the symbols it doesn't beat buy & hold on.
 */
fun robustness(r: EvolutionResult): Double {
    val v = r.aggregated("validation")
    val t = r.aggregated("train")
    if (v == null || t == null || r.trades("validation") < AUTO_MIN_TRADES || !v.isFinite()) return AUTO_FAILED
    val parts = mutableListOf(v - GAP_WEIGHT * maxOf(0.0, t - v))
    r.walkForward?.let { wf ->
        val scores = wf.scores().map { x -> if (x != null && x.isFinite()) x else 0.0 }
        if (scores.isNotEmpty()) parts += listOf(scores.average(), scores.min())
    }
    r.permutation?.let { pt -> if (pt.shuffled.isNotEmpty()) parts += v - pt.shuffled.max() }
    var score = parts.average()
    r.deflated?.let { d -> if (d.probability.isFinite() && !d.significant) score -= DEFLATE_WEIGHT * (SIGNIFICANT - d.probability) }
    if (r.reports.size > 1) score -= CONSISTENCY_WEIGHT * (1 - r.beats("validation").toDouble() / r.reports.size)
    return score
}

/** The data without its newest [test] fraction (by date, over all symbols together). */
fun holdOut(frames: Map<String, Ohlc>, test: Double): Map<String, Ohlc> {
    if (test == 0.0) return frames
    val timeline = frames.values.flatMap { it.time!!.toList() }.toSortedSet().toList()
    val cut = timeline[timeline.size - kotlin.math.round(timeline.size * test).toInt()]
    return frames.mapValues { it.value.between(Double.NEGATIVE_INFINITY, cut) }
}

class Trial(val settings: EvolveSettings, val round: Int, val generations: Int, val train: Double?, val validation: Double?, val score: Double,
            val folds: List<Double> = emptyList(), val margin: Double? = null, val deflated: Double? = null)

class AutoConfig(val settings: EvolveSettings, val trials: List<Trial>, val test: Double, val level: String) {
    /** Plain-language lines: the chosen values and the last round's candidates (desktop `report`). */
    fun report(): List<String> {
        fun f(v: Double?) = v?.let { io.github.damarxrider.tradebot.ui.formatFixed(it, 3) } ?: "–"
        fun searched(s: EvolveSettings) = "max_depth ${s.maxDepth}, max_size ${s.maxSize}, parsimony ${f(s.parsimony)}, segments ${s.segments}, " +
            "min_trades ${s.minTrades}, aggregate ${s.aggregate.key}, tournament ${s.tournament}, mutation ${f(s.mutation)}"
        val last = trials.maxOfOrNull { it.round } ?: 0
        val out = mutableListOf("Chosen: " + searched(settings) + ", permutations ${settings.permutationRuns}, folds ${settings.foldRuns}")
        trials.filter { it.round == last }.sortedByDescending { it.score }.forEach { t ->
            val checks = (if (t.folds.isNotEmpty()) " · folds " + t.folds.joinToString(", ") { io.github.damarxrider.tradebot.ui.formatFixed(it, 2) } else "") +
                (t.margin?.let { " · margin over shuffled ${io.github.damarxrider.tradebot.ui.formatFixed(it, 2)}" } ?: "") +
                (t.deflated?.takeIf { it.isFinite() }?.let { " · deflated ${io.github.damarxrider.tradebot.ui.formatFixed(it, 2)}" } ?: "")
            out += "Candidate: train ${f(t.train)} · validation ${f(t.validation)}$checks · robust ${f(t.score)} · ${searched(t.settings)}"
        }
        out += "The newest ${(test * 100).toInt()} % of the data was kept out of this search."
        return out
    }
}

/** One candidate around the preset [base]: complexity limits, parsimony, segments, minimum trades, aggregation and selection pressure. */
private fun sample(rng: Random, base: EvolveSettings): EvolveSettings {
    val mutation = 0.2 + rng.nextDouble() * 0.2
    return base.copy(
        maxDepth = (base.maxDepth!! + rng.nextInt(-2, 3)).coerceIn(3, 16),
        maxSize = (base.maxSize!! * (0.6 + rng.nextDouble() * 0.9)).toInt().coerceIn(10, 160),
        parsimony = exp(ln(0.001) + rng.nextDouble() * (ln(0.02) - ln(0.001))),
        segments = (base.segments + rng.nextInt(-1, 2)).coerceIn(2, 8),
        minTrades = (base.minTrades * (0.5 + rng.nextDouble() * 1.5)).toInt().coerceIn(2, 40),
        aggregate = listOf(Aggregate.Mean, Aggregate.Min, Aggregate.MeanStd, Aggregate.Median)[rng.nextInt(4)],
        tournament = rng.nextInt(3, 8),
        mutation = mutation,
        crossover = minOf(base.crossover, 1 - mutation),
    )
}

/**
 * Chooses the Evolver settings for [frames]: [level] "good" (8 candidates, 3 rounds, judged by one run each) or
 * "best" (16, 4, every candidate also with shuffled-price runs and folds). [onTrial] gets (done, total, label); the
 * returned settings run on the whole data, test part included.
 */
suspend fun autoConfigure(
    frames: Map<String, Ohlc>,
    fromScratch: Boolean = false,
    objective: Objective = Objective.Sharpe,
    level: String = "best",
    candidates: Int? = null,
    rounds: Int? = null,
    population: Int? = null,
    generations: Int? = null,
    seed: Int? = null,
    fee: Double = 0.001,
    onTrial: suspend (Int, Int, String) -> Unit = { _, _, _ -> },
    progress: suspend (Int, Double, Program) -> Boolean = { _, _, _ -> true },
): AutoConfig {
    val effort = EFFORT[level] ?: throw IllegalArgumentException("unknown level $level; choose good, best")
    val nCandidates = candidates ?: effort[0]
    val nRounds = rounds ?: effort[1]
    val rng = Random(seed ?: Random.nextInt())
    val base = EvolveSettings.bestResult(frames.values.minOf { it.size }, frames.size, fromScratch, level).copy(objective = objective, fee = fee)
    val pop = population ?: base.population
    val gens = generations ?: base.generations
    val test = base.test
    val searchData = holdOut(frames, test)
    var pool = listOf(base) + List(maxOf(nCandidates, 1) - 1) { sample(rng, base) }
    val total = (0 until nRounds).sumOf { maxOf(1, pool.size shr it) }
    val trials = mutableListOf<Trial>()
    var done = 0
    for (r in 0 until nRounds) {
        val g = maxOf(2, gens / (1 shl (nRounds - 1 - r)))
        val scored = mutableListOf<Triple<Double, Int, EvolveSettings>>()
        for (s in pool) {
            val run = s.copy(
                population = pop, generations = g, test = 0.0, validation = 0.25, deflate = true, seed = rng.nextInt(),
                permutations = effort[2], folds = effort[3],
            )
            val here = done
            val result = try {
                evolve(searchData, run, phase = { label -> onTrial(here, total, "round ${r + 1}/$nRounds, ${label.lowercase()}") }, progress = progress)
            } catch (e: IllegalArgumentException) { // e.g. too little data for this candidate's segments or folds
                trials += Trial(s, r, g, null, null, AUTO_FAILED)
                scored += Triple(AUTO_FAILED, scored.size, s)
                done++
                continue
            }
            done++
            val t = Trial(
                s, r, g, result.aggregated("train"), result.aggregated("validation"), robustness(result),
                folds = result.walkForward?.scores()?.filterNotNull().orEmpty(),
                margin = result.permutation?.takeIf { it.shuffled.isNotEmpty() }?.let { it.score - it.shuffled.max() },
                deflated = result.deflated?.probability,
            )
            trials += t
            scored += Triple(t.score, scored.size, s)
        }
        pool = scored.sortedWith(compareBy({ -it.first }, { it.second })).take(maxOf(1, scored.size / 2)).map { it.third }
    }
    require(trials.any { it.score != AUTO_FAILED }) { "no setting gave a usable result (too few trades or too little data); use more candles or a smaller validation/test part" }
    return AutoConfig(pool[0].copy(population = pop, generations = gens, test = test), trials, test, level)
}
