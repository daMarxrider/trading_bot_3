// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import kotlin.math.sqrt

/*
 * Optimizing on several symbols at once (desktop #84, optimize/base.py): every candidate is scored on each symbol's
 * training part and the scores are combined with an [Aggregate]; optionally a candidate must beat buy & hold's
 * in-sample objective on at least N symbols. Symbols with much less history than the longest are left out, so a short
 * one neither dominates the aggregate nor shortens everyone's data; "common date range" cuts all to the dates all have.
 */

/** How per-symbol scores combine (desktop `AGGREGATES`). */
enum class Aggregate(val key: String, val label: String) {
    Mean("mean", "Mean"),
    Median("median", "Median"),
    Min("min", "Worst"),
    MeanStd("mean-std", "Mean − std"),
    ;

    fun of(x: List<Double>): Double = when (this) {
        Mean -> x.average()
        Median -> x.sorted().let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }
        Min -> x.min()
        MeanStd -> x.average().let { m -> m - sqrt(x.sumOf { (it - m) * (it - m) } / x.size) }
    }
}

/** The symbols to search on and the skipped ones with the reason (desktop `select_frames`); times in Unix seconds. */
fun selectFrames(frames: Map<String, Ohlc>, align: Boolean, minHistory: Double = 0.5): Pair<Map<String, Ohlc>, Map<String, String>> {
    val skipped = LinkedHashMap<String, String>()
    var kept = LinkedHashMap<String, Ohlc>()
    for ((s, f) in frames) if (f.size == 0) skipped[s] = "no data" else kept[s] = f
    if (align && kept.isNotEmpty()) {
        val start = kept.values.maxOf { it.time!!.first() }
        val end = kept.values.minOf { it.time!!.last() }
        kept = LinkedHashMap(kept.mapValues { (_, f) ->
            val t = f.time!!
            val from = t.indexOfFirst { it >= start }.coerceAtLeast(0)
            val to = t.indexOfLast { it <= end } + 1
            Optimizer.slice(f, from, maxOf(from, to))
        })
    }
    val longest = kept.values.maxOfOrNull { it.size } ?: 0
    for ((s, f) in kept.toList()) {
        if (f.size < maxOf(minHistory * longest, 3.0)) {
            skipped[s] = "only ${f.size} of $longest candles"
            kept.remove(s)
        }
    }
    require(kept.isNotEmpty()) {
        "no symbol has enough data to optimize on" + if (skipped.isNotEmpty()) " (${skipped.entries.joinToString("; ") { "${it.key}: ${it.value}" }})" else ""
    }
    return kept to skipped
}

/** One search over [frames]: the shared parameters and each symbol's result. */
class MultiSymbolResult(val lead: OptimizationResult, val perSymbol: Map<String, OptimizationResult>, val skipped: Map<String, String>, val aggregate: Aggregate)

class MultiSymbolSearch(
    val strategy: Strategy,
    frames: Map<String, Ohlc>,
    val aggregate: Aggregate,
    val minBeating: Int,
    fee: Double,
    slippage: Double,
    objective: Objective,
    population: Int,
    generations: Int,
    options: TradeOptions = TradeOptions(),
    start: Map<String, Double> = emptyMap(),
    align: Boolean = false,
    /** Per symbol, the candle the test part starts at (walk-forward); null: 70 %. */
    splitAt: Map<String, Int>? = null,
) {
    val frames: Map<String, Ohlc>
    val skipped: Map<String, String>

    init {
        val (kept, skip) = selectFrames(frames, align)
        this.frames = kept
        skipped = skip
        require(minBeating in 0..kept.size) { "min_symbols_beating must be between 0 and the number of symbols (${kept.size})" }
    }

    private val per: Map<String, Optimizer> = this.frames.mapValues { (s, o) ->
        Optimizer(strategy, o, fee, slippage, objective, population, generations, start = start, options = options, splitAt = splitAt?.get(s))
    }

    /** Aggregated in-sample score; rejected when fewer than [minBeating] symbols beat buy & hold. */
    fun score(params: Map<String, Double>): Double {
        val fits = per.values.map { it.rawScore(params) }
        if (minBeating > 0 && per.values.zip(fits).count { (o, f) -> f > o.buyHoldScore } < minBeating) return REJECTED
        return aggregate.of(fits)
    }

    private val lead = Optimizer(
        strategy, this.frames.values.first(), fee, slippage, objective, population, generations,
        start = start, options = options, splitAt = splitAt?.get(this.frames.keys.first()), scorer = ::score,
    )

    suspend fun run(method: SearchMethod, progress: suspend (Int, Double, Map<String, Double>) -> Unit = { _, _, _ -> }): MultiSymbolResult {
        val best = if (method == SearchMethod.Genetic) lead.genetic(progress = progress) else lead.swarm(progress = progress)
        return MultiSymbolResult(best, per.mapValues { (_, o) -> o.resultFor(best.params, method) }, skipped, aggregate)
    }
}
