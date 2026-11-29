// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.indicators.ParamSpec
import io.github.damarxrider.tradebot.studies.ParamCheck
import io.github.damarxrider.tradebot.studies.checkParam
import io.github.damarxrider.tradebot.studies.toOhlc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** How much of the loaded history a backtest uses. */
enum class Range(val label: String, val days: Int?) {
    All("All", null), Y5("5Y", 5 * 365), Y2("2Y", 2 * 365), Y1("1Y", 365), M6("6M", 182),
}

/** How long a search runs: population x generations. */
enum class Effort(val label: String, val population: Int, val generations: Int) {
    Fast("Fast", 32, 10), Good("Good", 64, 20), Thorough("Thorough", 128, 40),
}

/** A finished backtest with its baselines, and the candles it ran on. */
class BacktestReport(
    val symbol: String,
    val timeframe: Timeframe,
    val candles: List<Candle>,
    val strategy: Strategy,
    val result: BacktestResult,
    val buyHold: BacktestResult,
    val monthly: BacktestResult,
) {
    /** Strategy XIRR minus each baseline's: positive = the strategy did better (the desktop's "vs ..."). */
    val vsBuyHold: Double get() = result.xirr - buyHold.xirr
    val vsMonthly: Double get() = result.xirr - monthly.xirr
}

/** Compounded return per (year, month), oldest first; the desktop report's monthly table. */
fun monthlyReturns(time: DoubleArray, returns: DoubleArray): List<Triple<Int, Int, Double>> {
    val starts = monthStarts(time)
    val out = ArrayList<Triple<Int, Int, Double>>()
    var acc = 1.0
    for (t in returns.indices) {
        if (starts[t] && t > 0) {
            out += monthOf(time[t - 1]).let { (y, m) -> Triple(y, m, acc - 1) }
            acc = 1.0
        }
        acc *= 1 + returns[t]
    }
    if (returns.isNotEmpty()) out += monthOf(time.last()).let { (y, m) -> Triple(y, m, acc - 1) }
    return out
}

private fun monthOf(seconds: Double): Pair<Int, Int> {
    val days = kotlin.math.floor(seconds / 86_400).toLong()
    val z = days + 719_468
    val era = z.floorDiv(146_097L)
    val doe = z - era * 146_097
    val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
    return (yoe + era * 400 + if (m <= 2) 1 else 0).toInt() to m
}

/**
 * The Backtest page: mockup A's setup (strategy, symbol, candles, range, parameters, costs), then B's report with
 * C's Monte Carlo. The setup is saved in [store]; parameters are typed text, checked as the study form checks.
 */
class BacktestState(private val market: MarketData, private val store: KeyValueStore) {
    var strategy by mutableStateOf(store.get(KEY_STRATEGY)?.let(Strategies::find) ?: SmaCross)
        private set
    var texts by mutableStateOf(defaultTexts(strategy))
    var symbol by mutableStateOf(store.get(KEY_SYMBOL) ?: "BTC/USDT")
        private set
    var timeframe by mutableStateOf(Timeframe.entries.firstOrNull { it.name == store.get(KEY_TIMEFRAME) } ?: Timeframe.D1)
        private set
    var range by mutableStateOf(Range.All)
    var feeText by mutableStateOf("0.10")
    var slippageText by mutableStateOf("0.05")

    var report by mutableStateOf<BacktestReport?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** The report is shown over the setup. */
    var reportOpen by mutableStateOf(false)

    // -- parameter search (the desktop's Optimize) -------------------------------------------------------------
    var optimizeOpen by mutableStateOf(false)
    var method by mutableStateOf(SearchMethod.Genetic)
    var objective by mutableStateOf(Objective.Sharpe)
    var effort by mutableStateOf(Effort.Good)
    var optimizing by mutableStateOf(false)
        private set

    /** Generation, best fitness so far, and the best so far per generation. */
    var progress by mutableStateOf<Triple<Int, Double, List<Double>>?>(null)
        private set
    var optimization by mutableStateOf<OptimizationResult?>(null)
        private set
    var optimizeError by mutableStateOf<String?>(null)
        private set

    /** Searches the strategy's parameters on the first 70 % of the candles and tests the winner on the rest. */
    suspend fun optimize() {
        val (fee, slippage) = costs() ?: return
        optimizing = true
        optimizeError = null
        optimization = null
        progress = null
        try {
            val candles = load()
            val s = strategy
            require(s.searchable) { "${s.displayName} has no range to search: its parameters are absolute prices or a fixed vote." }
            val start = checked().second.orEmpty()
            val history = ArrayList<Double>()
            optimization = withContext(Dispatchers.Default) {
                val opt = Optimizer(s, toOhlc(candles), fee, slippage, objective, effort.population, effort.generations, start = start)
                val report: suspend (Int, Double, Map<String, Double>) -> Unit = { gen, best, _ ->
                    history += best
                    progress = Triple(gen + 1, best, history.toList())
                }
                if (method == SearchMethod.Genetic) opt.genetic(progress = report) else opt.swarm(progress = report)
            }
        } catch (e: MarketDataException) {
            optimizeError = e.message ?: "No data for $symbol"
        } catch (e: IllegalArgumentException) {
            optimizeError = e.message
        } finally {
            optimizing = false
        }
    }

    /** Puts the found parameters into the form. */
    fun useOptimized() {
        val r = optimization ?: return
        texts = strategy.params.associate { spec -> spec.name to paramDefault(spec, r.params[spec.name] ?: spec.default) }
        optimizeOpen = false
    }

    private suspend fun load(): List<Candle> {
        val all = market.history(symbol, timeframe, HISTORY_BARS)
        require(all.isNotEmpty()) { "No data for $symbol" }
        val cut = range.days?.let { all.last().time - it * 86_400_000L } ?: Long.MIN_VALUE
        val candles = all.filter { it.time >= cut }
        require(candles.size >= 30) { "Only ${candles.size} candles in that range; pick a longer one or another timeframe." }
        return candles
    }

    fun chooseStrategy(s: Strategy) {
        strategy = s
        texts = defaultTexts(s)
        store.put(KEY_STRATEGY, s.id)
    }

    fun chooseSymbol(s: String) {
        symbol = s
        store.put(KEY_SYMBOL, s)
    }

    fun chooseTimeframe(tf: Timeframe) {
        timeframe = tf
        store.put(KEY_TIMEFRAME, tf.name)
    }

    /** Per parameter the error, or null; the parameters when all are valid. */
    fun checked(): Pair<Map<String, String>, Map<String, Double>?> {
        val errors = HashMap<String, String>()
        val values = HashMap<String, Double>()
        for (spec in strategy.params) {
            when (val c = checkParam(spec, texts[spec.name].orEmpty())) {
                is ParamCheck.Valid -> values[spec.name] = c.value
                is ParamCheck.Invalid -> errors[spec.name] = c.message
            }
        }
        return errors to if (errors.isEmpty()) values else null
    }

    /** Fee and slippage per side as fractions (typed in percent), or null when one isn't a number from 0 to 5 %. */
    fun costs(): Pair<Double, Double>? {
        fun pct(t: String) = t.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..5.0 }?.div(100)
        return pct(feeText)?.let { f -> pct(slippageText)?.let { s -> f to s } }
    }

    suspend fun run() {
        val params = checked().second ?: return
        val (fee, slippage) = costs() ?: return
        running = true
        error = null
        try {
            val candles = load()
            val s = strategy
            report = withContext(Dispatchers.Default) {
                val o = toOhlc(candles)
                BacktestReport(
                    symbol, timeframe, candles, s,
                    backtest(o, s, params, fee, CAPITAL, slippage),
                    buyAndHold(o, fee, CAPITAL, slippage),
                    monthlyInvesting(o, fee, CAPITAL, slippage = slippage),
                )
            }
            reportOpen = true
        } catch (e: MarketDataException) {
            error = e.message ?: "No data for $symbol"
        } catch (e: IllegalArgumentException) {
            error = e.message
        } finally {
            running = false
        }
    }

    companion object {
        const val CAPITAL = 10_000.0

        /** The longest backtest: 5,000 candles (about 13 years of daily crypto), a few seconds to load and run. */
        const val HISTORY_BARS = 5_000
        private const val KEY_STRATEGY = "backtest.strategy"
        private const val KEY_SYMBOL = "backtest.symbol"
        private const val KEY_TIMEFRAME = "backtest.timeframe"

        fun defaultTexts(s: Strategy): Map<String, String> = s.params.associate { it.name to paramDefault(it, it.default) }

        private fun paramDefault(spec: ParamSpec, value: Double): String = io.github.damarxrider.tradebot.studies.paramText(spec, value)
    }
}
