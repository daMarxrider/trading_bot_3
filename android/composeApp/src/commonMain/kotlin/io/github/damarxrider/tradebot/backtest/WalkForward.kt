// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlin.math.abs
import kotlin.math.sqrt

/*
 * Walk-forward validation (desktop #89, src/tradebot/optimize/walkforward.py): tune on one stretch, score on the
 * next unseen one, move forward, repeat. The test stretches follow each other and end at the newest candle (or the
 * holdout); anchored training windows start at the first candle and grow, others roll. An optional holdout (the last
 * candles) is touched by no fold and scored once at the end with parameters tuned on the stretch right before it.
 */

/** (start, split, end) candle positions of every fold, then of the holdout if there is one (desktop `plan`). */
fun walkForwardPlan(
    length: Int,
    folds: Int,
    trainLength: Int? = null,
    testLength: Int? = null,
    anchored: Boolean = false,
    holdout: Int = 0,
    trainFraction: Double = 0.7,
): List<Triple<Int, Int, Int>> {
    require(folds >= 1) { "walk-forward needs at least one fold" }
    require(holdout in 0 until length) { "the holdout ($holdout candles) must be shorter than the data ($length)" }
    val usable = length - holdout
    var train = trainLength
    var test = testLength
    if (train == null && test == null) {
        val ratio = if (trainFraction < 1) trainFraction / (1 - trainFraction) else 1.0
        test = (usable / (folds + ratio)).toInt()
    }
    if (test == null) test = (usable - train!!).floorDiv(folds)
    if (train == null) train = usable - folds * test
    require(train >= 3 && test >= 3) {
        "$folds folds don't fit into $usable candles: train $train, test $test (at least 3 each); use fewer folds, shorter windows or more data"
    }
    val first = usable - train - folds * test // leftover candles go before the first fold
    require(first >= 0) {
        "$train training + $folds × $test test candles need ${train + folds * test}, but there are $usable" +
            if (holdout > 0) " before the holdout of $holdout" else ""
    }
    val out = (0 until folds).map { i ->
        val split = first + train + i * test
        Triple(if (anchored) first else split - train, split, split + test)
    }.toMutableList()
    if (holdout > 0) out += Triple(if (anchored) first else usable - train, usable, length)
    return out
}

/** One walk-forward step: tuned on [start, split), scored on [split, end). */
class Fold(val index: Int, val start: Int, val split: Int, val end: Int, val result: OptimizationResult, val holdout: Boolean = false) {
    private var multi: Triple<Double, Double?, Boolean>? = null

    /** Several symbols: the aggregated scores and whether buy & hold was beaten on at least half of them. */
    internal fun override(inSample: Double, outOfSample: Double?, beats: Boolean) {
        multi = Triple(inSample, outOfSample, beats)
    }

    val params: Map<String, Double> get() = result.params
    val inSample: Double get() = multi?.first ?: objectiveValue(result.train.metrics, result.objective)
    val outOfSample: Double? get() = if (multi != null) multi!!.second else result.test?.let { objectiveValue(it.metrics, result.objective) }

    /** Out of sample, the strategy's XIRR minus buy & hold's (positive: it beat it); the lead symbol's when several. */
    val vsBuyHold: Double? get() = result.test?.let { t -> result.testBuyHold?.let { t.xirr - it.xirr } }

    /** Beat buy & hold out of sample (by XIRR), on at least half of the symbols when several. */
    fun beatsBuyHold(): Boolean = multi?.third ?: ((vsBuyHold ?: Double.NaN) > 0)
}

/** Every fold, the holdout, and what they say together (desktop `WalkForwardResult`). */
class WalkForwardResult(
    val folds: List<Fold>,
    val holdout: Fold?,
    /** The searched parameters (name → spec), for [stability]. */
    val space: List<io.github.damarxrider.tradebot.indicators.ParamSpec>,
    val objective: Objective,
    val anchored: Boolean,
    val trainLength: Int,
    val testLength: Int,
) {
    val scores: DoubleArray get() = folds.mapNotNull { it.outOfSample }.toDoubleArray()
    val mean: Double? get() = scores.takeIf { it.isNotEmpty() }?.average()
    val median: Double? get() = scores.takeIf { it.isNotEmpty() }?.sorted()?.let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }

    /** Population standard deviation, as NumPy's. */
    val std: Double? get() = scores.takeIf { it.isNotEmpty() }?.let { s -> val m = s.average(); sqrt(s.sumOf { (it - m) * (it - m) } / s.size) }

    val beatsBuyHold: Int get() = folds.count { it.beatsBuyHold() }

    /** The out-of-sample score swings more between folds than its average: a lucky fold, not an edge. */
    val unstable: Boolean get() = scores.size >= 2 && std!! > abs(mean!!)

    /** Beat buy & hold in fewer than half of the folds. */
    val rarelyBeats: Boolean get() = folds.isNotEmpty() && beatsBuyHold < folds.size / 2.0

    /**
     * Parameter → how far its tuned value moves between folds, as a share of its range (0 = always the same, 1 =
     * end to end). A pool member's parameters count only in folds that use the member.
     */
    fun stability(): Map<String, Double> {
        val names = space.map { it.name }.toSet()
        return space.mapNotNull { spec ->
            val use = "use.${spec.name.substringBefore('.')}"
            val values = folds.filter { f -> !(use in names && use != spec.name && (f.params[use] ?: 1.0) == 0.0) }.mapNotNull { it.params[spec.name] }
            if (values.size < 2) null else spec.name to (values.max() - values.min()) / ((spec.high - spec.low).takeIf { it != 0.0 } ?: 1.0)
        }.toMap()
    }

    /** Plain-language flags, as the desktop reports them. */
    fun warnings(): List<String> {
        val out = mutableListOf<String>()
        if (unstable) {
            out += "The out-of-sample ${objective.label.lowercase()} varies more between folds than its average " +
                "(${formatFixed(mean!!, 3)} ± ${formatFixed(std!!, 3)}): the result depends on which stretch you look at."
        }
        if (rarelyBeats) out += "Out-of-sample, the strategy beats buy & hold in only $beatsBuyHold of ${folds.size} folds."
        val moving = stability().filterValues { it > 0.5 }.keys
        if (moving.isNotEmpty()) {
            out += "These parameters move across more than half their range between folds: ${moving.joinToString()}. Their exact tuned values are mostly noise."
        }
        if (holdout != null && !holdout.beatsBuyHold()) out += "On the holdout, the strategy does not beat buy & hold."
        return out
    }
}

/**
 * Runs the optimizer ([method]) once per fold of [o]; [phase] is told "fold 2/5" / "holdout" before each run and
 * [progress] gets the optimizer's generations.
 */
suspend fun walkForward(
    strategy: Strategy,
    o: Ohlc,
    folds: Int,
    method: SearchMethod,
    objective: Objective,
    effort: Effort,
    fee: Double,
    slippage: Double,
    options: TradeOptions = TradeOptions(),
    anchored: Boolean = false,
    holdout: Int = 0,
    start: Map<String, Double> = emptyMap(),
    phase: suspend (String) -> Unit = {},
    progress: suspend (Int, Double, Map<String, Double>) -> Unit = { _, _, _ -> },
): WalkForwardResult {
    val windows = walkForwardPlan(o.size, folds, anchored = anchored, holdout = holdout)
    val out = mutableListOf<Fold>()
    for ((n, w) in windows.withIndex()) {
        val (from, split, to) = w
        val isHoldout = n == folds
        val label = if (isHoldout) "holdout" else "fold ${n + 1}/$folds"
        phase(label)
        val cut = Optimizer.slice(o, from, to)
        val result = try {
            val opt = Optimizer(strategy, cut, fee, slippage, objective, effort.population, effort.generations, start = start, options = options, splitAt = split - from)
            if (method == SearchMethod.Genetic) opt.genetic(progress = progress) else opt.swarm(progress = progress)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("$label: ${e.message}")
        }
        out += Fold(n, from, split, to, result, isHoldout)
    }
    val last = if (out.isNotEmpty() && out.last().holdout) out.removeAt(out.lastIndex) else null
    val first = windows.first()
    return WalkForwardResult(out, last, strategy.params, objective, anchored, first.second - first.first, first.third - first.second)
}

/**
 * Walk-forward over several symbols (desktop: the combined timeline of every date any symbol has; each symbol is cut
 * at the same dates). Each fold runs a [MultiSymbolSearch]; its scores are the aggregated out-of-sample objective.
 */
suspend fun walkForwardMulti(
    strategy: Strategy,
    frames: Map<String, Ohlc>,
    folds: Int,
    method: SearchMethod,
    objective: Objective,
    population: Int,
    generations: Int,
    fee: Double,
    slippage: Double,
    aggregate: Aggregate,
    minBeating: Int = 0,
    options: TradeOptions = TradeOptions(),
    anchored: Boolean = false,
    holdout: Int = 0,
    align: Boolean = false,
    phase: suspend (String) -> Unit = {},
    progress: suspend (Int, Double, Map<String, Double>) -> Unit = { _, _, _ -> },
): Pair<WalkForwardResult, Map<Int, MultiSymbolResult>> {
    val (kept, _) = selectFrames(frames, align)
    val timeline = kept.values.flatMap { it.time!!.toList() }.toSortedSet().toList()
    val windows = walkForwardPlan(timeline.size, folds, anchored = anchored, holdout = holdout)
    val out = mutableListOf<Fold>()
    val multis = HashMap<Int, MultiSymbolResult>()
    for ((n, w) in windows.withIndex()) {
        val (from, split, to) = w
        val isHoldout = n == folds
        val label = if (isHoldout) "holdout" else "fold ${n + 1}/$folds"
        phase(label)
        val lo = timeline[from]
        val at = timeline[split]
        val hi = timeline.getOrNull(to)
        val cut = kept.mapValues { (_, f) ->
            val t = f.time!!
            val a = t.indexOfFirst { it >= lo }.let { if (it < 0) t.size else it }
            val b = if (hi == null) t.size else t.indexOfFirst { it >= hi }.let { if (it < 0) t.size else it }
            Optimizer.slice(f, a, maxOf(a, b))
        }.filterValues { it.size >= 6 }
        val splits = cut.mapValues { (_, f) -> f.time!!.indexOfFirst { it >= at }.let { if (it < 0) f.size else it } }
        val result = try {
            MultiSymbolSearch(strategy, cut, aggregate, minOf(minBeating, cut.size), fee, slippage, objective, population, generations, options, splitAt = splits)
                .run(method, progress)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("$label: ${e.message}")
        }
        multis[n] = result
        // the fold's scores: aggregated over the symbols, in and out of sample
        val oos = result.perSymbol.values.mapNotNull { r -> r.test?.let { objectiveValue(it.metrics, objective) } }
        val ins = result.perSymbol.values.map { objectiveValue(it.train.metrics, objective) }
        out += Fold(n, from, split, to, result.lead, isHoldout).also {
            it.override(aggregate.of(ins), if (oos.isEmpty()) null else aggregate.of(oos), result.perSymbol.values.count { r -> r.test != null && r.testBuyHold != null && r.test.xirr > r.testBuyHold.xirr } >= result.perSymbol.size / 2.0)
        }
    }
    val last = if (out.isNotEmpty() && out.last().holdout) out.removeAt(out.lastIndex) else null
    val first = windows.first()
    return WalkForwardResult(out, last, strategy.params, objective, anchored, first.second - first.first, first.third - first.second) to multis
}
