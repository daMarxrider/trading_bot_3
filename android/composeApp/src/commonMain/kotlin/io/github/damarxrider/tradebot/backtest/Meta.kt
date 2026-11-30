// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import kotlin.random.Random

/*
 * Meta-search (desktop #90, optimize/meta.py): tune the optimizer's own settings (population, generations, and with
 * several symbols the minimum that must beat buy & hold), rank the combinations by their walk-forward's mean
 * out-of-sample score, and report the winner's holdout: tuned on the stretch before it and scored there once. The
 * holdout ranks nothing, so only that number is the result. The report says how many combinations were tried and how
 * far the winner is ahead of the median one: after enough tries one always looks good by luck.
 */

/** One combination of the optimizer's settings. */
data class MetaSettings(val population: Int, val generations: Int, val minBeating: Int)

/** One tried combination and its walk-forward (or why it couldn't run). */
class MetaTrial(val index: Int, val settings: MetaSettings, val result: WalkForwardResult?, val error: String? = null) {
    val score: Double? get() = result?.mean
}

class MetaResult(val trials: List<MetaTrial>) {
    private val ranked: List<MetaTrial> get() = trials.filter { it.score != null }.sortedByDescending { it.score }
    val winner: MetaTrial? get() = ranked.firstOrNull()

    /** The winner's walk-forward mean minus the median trial's: how much of it could be luck. */
    val lead: Double?
        get() {
            val s = ranked.mapNotNull { it.score }.sorted()
            if (s.size < 2) return null
            val median = if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
            return winner!!.score!! - median
        }

    /** The only number that counts: the winner's score on the holdout. */
    val holdoutScore: Double? get() = winner?.result?.holdout?.outOfSample
}

/** The settings to try: the user's own first, then a random draw from the grid (desktop: random search, own first). */
fun metaSettings(own: MetaSettings, symbols: Int, tries: Int, seed: Int = 0): List<MetaSettings> {
    val grid = listOf(16, 32, 64, 128).flatMap { p -> listOf(5, 10, 20, 40).flatMap { g -> (0..minOf(symbols, 3)).map { b -> MetaSettings(p, g, b) } } }
    return (listOf(own) + grid.filter { it != own }.shuffled(Random(seed))).take(tries.coerceAtLeast(1))
}

suspend fun metaSearch(
    strategy: Strategy,
    frames: Map<String, Ohlc>,
    own: MetaSettings,
    tries: Int,
    folds: Int,
    holdout: Int,
    method: SearchMethod,
    objective: Objective,
    aggregate: Aggregate,
    fee: Double,
    slippage: Double,
    options: TradeOptions = TradeOptions(),
    anchored: Boolean = false,
    align: Boolean = false,
    phase: suspend (String) -> Unit = {},
    stop: () -> Boolean = { false },
): MetaResult {
    require(holdout > 0) { "the meta-search needs a holdout: the candles only the winner is scored on" }
    val trials = mutableListOf<MetaTrial>()
    for ((i, s) in metaSettings(own, frames.size, tries).withIndex()) {
        if (stop()) break // no new combinations; the ones tried still count
        val label = "combination ${i + 1}/$tries (population ${s.population}, ${s.generations} generations" + if (frames.size > 1) ", ≥ ${s.minBeating} beating)" else ")"
        trials += try {
            val wf = walkForwardMulti(
                strategy, frames, folds, method, objective, s.population, s.generations, fee, slippage, aggregate, s.minBeating,
                options, anchored, holdout, align, phase = { phase("$label · $it") },
            ).first
            MetaTrial(i, s, wf)
        } catch (e: IllegalArgumentException) {
            MetaTrial(i, s, null, e.message)
        }
    }
    return MetaResult(trials)
}
