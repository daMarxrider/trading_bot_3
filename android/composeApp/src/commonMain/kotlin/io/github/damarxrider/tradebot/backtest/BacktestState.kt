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
    /** Saved combos, registered as strategies before anything looks one up. */
    val combos = ComboStore(store).also { it.loadAll() }

    /** The report's equity on a log scale; remembered (desktop `backtest.log`, #76). */
    var logScale by mutableStateOf(store.get(KEY_LOG) == "1")
        private set

    fun chooseLog(on: Boolean) {
        logScale = on
        store.put(KEY_LOG, if (on) "1" else "0")
    }

    // -- the custom combo's rules (desktop's combo builder, #22) and the pool's members (#21) -----------------
    var comboEntry by mutableStateOf(store.get(KEY_COMBO_ENTRY) ?: "rsi_threshold & close > sma(200)")
        private set
    var comboExit by mutableStateOf(store.get(KEY_COMBO_EXIT) ?: "rsi_threshold | stop_pct(10)")
        private set
    var comboFills by mutableStateOf(store.get(KEY_COMBO_FILLS) ?: "close")
        private set

    /** Why the typed rules don't build, or null. */
    var comboError by mutableStateOf<String?>(null)
        private set
    var poolMembers by mutableStateOf(store.get(KEY_POOL)?.split(',')?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() } ?: PoolEnsemble.defaultPool())
        private set
    var poolMin by mutableStateOf(1)
    var poolMax by mutableStateOf<Int?>(null)

    private fun customCombo(): Combo? = runCatching { Combo.build(comboEntry, comboExit, comboFills) }
        .onFailure { comboError = it.message }.onSuccess { comboError = null }.getOrNull()

    private fun pool(): PoolEnsemble? = runCatching { PoolEnsemble(poolMembers, poolMin, poolMax) }.getOrNull()

    var strategy by mutableStateOf(
        when (val saved = store.get(KEY_STRATEGY)) {
            "combo" -> customCombo() ?: SmaCross
            "pool" -> pool() ?: SmaCross
            else -> saved?.let(Strategies::find) ?: SmaCross
        },
    )
        private set
    var texts by mutableStateOf(defaultTexts(strategy))
    var symbol by mutableStateOf(store.get(KEY_SYMBOL) ?: "BTC/USDT")
        private set
    var timeframe by mutableStateOf(Timeframe.entries.firstOrNull { it.name == store.get(KEY_TIMEFRAME) } ?: Timeframe.D1)
        private set
    var range by mutableStateOf(Range.All)
    var feeText by mutableStateOf("0.10")
    var slippageText by mutableStateOf("0.05")

    // -- how the strategy is traded (desktop #147, #149, #165, #167) ------------------------------------------
    var direction by mutableStateOf(Direction.entries.firstOrNull { it.key == store.get(KEY_DIRECTION) } ?: Direction.Long)
    var sizing by mutableStateOf(SizingModel.of(store.get(KEY_SIZING)))
    var sizingTexts by mutableStateOf<Map<String, String>>(emptyMap())
    var leverageText by mutableStateOf("1")
    var maintenanceText by mutableStateOf("0.5")
    var borrowText by mutableStateOf("0")
    var fundingText by mutableStateOf("0")
    var earningsDaysText by mutableStateOf("0")
    var flatHoursText by mutableStateOf("0")

    /** Where earnings dates and economic events come from (set by the app). */
    var fundamentals: io.github.damarxrider.tradebot.data.FundamentalsClient? = null
    var economic: io.github.damarxrider.tradebot.data.EconCalendar? = null

    fun chooseDirection(d: Direction) {
        direction = d
        store.put(KEY_DIRECTION, d.key)
    }

    fun chooseSizing(m: SizingModel?) {
        sizing = m
        sizingTexts = m?.params?.associate { it.name to paramDefault(it, it.default) }.orEmpty()
        store.put(KEY_SIZING, m?.key.orEmpty())
    }

    /**
     * The trading options typed in, or an error per field: sizing parameters as the strategy's, leverage 1..125,
     * maintenance / borrow / funding in percent, blackout days and flat hours whole numbers from 0.
     */
    fun tradeChecked(): Pair<Map<String, String>, TradeOptions?> {
        val errors = HashMap<String, String>()
        fun number(key: String, text: String, range: ClosedFloatingPointRange<Double>, scale: Double = 1.0): Double? {
            val v = text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it in range }
            if (v == null) errors[key] = "${range.start.fmt()} to ${range.endInclusive.fmt()}"
            return v?.div(scale)
        }
        val sizeParams = HashMap<String, Double>()
        sizing?.params?.forEach { spec ->
            when (val c = checkParam(spec, sizingTexts[spec.name].orEmpty())) {
                is ParamCheck.Valid -> sizeParams[spec.name] = c.value
                is ParamCheck.Invalid -> errors["size.${spec.name}"] = c.message
            }
        }
        val leverage = number("leverage", leverageText, 1.0..125.0)
        val maintenance = number("maintenance", maintenanceText, 0.0..50.0, 100.0)
        val borrow = number("borrow", borrowText, 0.0..100.0, 100.0)
        val funding = number("funding", fundingText, -1.0..1.0, 100.0)
        val days = number("earnings", earningsDaysText, 0.0..60.0)?.toInt()
        val hours = number("flat", flatHoursText, 0.0..168.0)
        if (leverage != null && maintenance != null && maintenance >= 1 / leverage) errors["maintenance"] = "below ${(100 / leverage).fmt()} % at ${leverage.fmt()}x"
        if (errors.isNotEmpty()) return errors to null
        val margin = Margin(leverage!!, maintenance!!, borrow!!, funding!!).takeIf { !it.plain || it.borrow > 0 || direction != Direction.Long }
        return errors to TradeOptions(direction, sizing, sizeParams, margin, days!!, flatHours = hours!!)
    }

    private fun Double.fmt(): String = if (this == kotlin.math.floor(this)) toLong().toString() else toString()

    /** [options] with the earnings dates and economic events the blackout / flat rules need, fetched for [candles]. */
    private suspend fun withEvents(options: TradeOptions, candles: List<Candle>): TradeOptions {
        var o = options
        if (o.earningsDays > 0) {
            val snap = fundamentals?.load(symbol)
            o = o.copy(earnings = snap?.earnings.orEmpty())
            if (o.earnings.isEmpty()) note = "No earnings dates for $symbol, so the blackout did nothing."
        }
        if (o.flatHours > 0 && candles.isNotEmpty()) {
            val pad = (o.flatHours * 3_600_000).toLong()
            val events = economic?.load(candles.first().time - pad, candles.last().time + pad, "high").orEmpty()
            o = o.copy(events = events.map { it.time })
            if (events.isEmpty()) note = "No high-impact releases known in this range, so nothing was held flat."
        }
        return o
    }

    /** What a rule couldn't do on the last run (no earnings dates, no events), shown with the result. */
    var note by mutableStateOf<String?>(null)
        private set

    var report by mutableStateOf<BacktestReport?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** The report is shown over the setup. */
    var reportOpen by mutableStateOf(false)

    // -- parameter search (the desktop's Optimize) -------------------------------------------------------------
    /** The running search, kept here so Stop works after coming back to the screen (#331). */
    var optimizeJob: kotlinx.coroutines.Job? = null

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

    // -- several symbols (#84), walk-forward (#89), meta-search (#90) -------------------------------------------
    /** The watchlist to search on (its symbols), or null for the chosen symbol alone. */
    var optimizeList by mutableStateOf<String?>(null)
    var listSymbols by mutableStateOf<List<String>>(emptyList())
    var aggregate by mutableStateOf(Aggregate.Mean)
    var minBeating by mutableStateOf(0)
    var alignDates by mutableStateOf(false)
    /** Walk-forward folds; 0 = one train / test split. */
    var folds by mutableStateOf(0)
    var anchored by mutableStateOf(false)
    /** Share of the candles kept back as the holdout (walk-forward and meta-search). */
    var holdoutShare by mutableStateOf(0.0)
    /** Combinations the meta-search tries; 0 = off. */
    var metaTries by mutableStateOf(0)
    var phase by mutableStateOf<String?>(null)
        private set
    var walkResult by mutableStateOf<WalkForwardResult?>(null)
        private set
    var multiResult by mutableStateOf<MultiSymbolResult?>(null)
        private set
    var metaResult by mutableStateOf<MetaResult?>(null)
        private set

    /** Searches the strategy's parameters on the first 70 % of the candles and tests the winner on the rest. */
    suspend fun optimize() {
        val (fee, slippage) = costs() ?: return
        val typed = tradeChecked().second ?: return
        optimizing = true
        optimizeError = null
        optimization = null
        walkResult = null
        multiResult = null
        metaResult = null
        progress = null
        try {
            if (optimizeList != null || folds > 0 || metaTries > 0) {
                optimizeMore(fee, slippage, typed)
                return
            }
            val candles = load()
            val s = strategy
            require(s.searchable) { "${s.displayName} has no range to search: its parameters are absolute prices or a fixed vote." }
            val start = checked().second.orEmpty()
            val history = ArrayList<Double>()
            val options = withEvents(typed, candles)
            optimization = withContext(Dispatchers.Default) {
                val opt = Optimizer(s, toOhlc(candles), fee, slippage, objective, effort.population, effort.generations, start = start, options = options)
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
            phase = null
        }
    }

    /** Several symbols, walk-forward and the meta-search: the desktop lab's other ways to optimize. */
    private suspend fun optimizeMore(fee: Double, slippage: Double, typed: TradeOptions) {
        val s = strategy
        require(s.searchable) { "${s.displayName} has no range to search: its parameters are absolute prices or a fixed vote." }
        val names = if (optimizeList != null) listSymbols.ifEmpty { throw IllegalArgumentException("The watchlist has no symbols.") } else listOf(symbol)
        phase = "Loading ${names.size} symbol${if (names.size == 1) "" else "s"}…"
        val loaded = names.associateWith { n ->
            runCatching { market.history(n, timeframe, HISTORY_BARS) }.getOrNull().orEmpty().let { all ->
                val cut = range.days?.let { all.lastOrNull()?.time?.minus(it * 86_400_000L) } ?: Long.MIN_VALUE
                all.filter { it.time >= cut }
            }
        }.filterValues { it.size >= 30 }
        require(loaded.isNotEmpty()) { "No symbol had enough candles in that range." }
        val frames = loaded.mapValues { toOhlc(it.value) }
        val options = withEvents(typed, loaded.values.first())
        val longest = frames.values.maxOf { it.size }
        val holdout = (longest * holdoutShare).toInt()
        val report: suspend (Int, Double, Map<String, Double>) -> Unit = { gen, best, _ -> progress = Triple(gen + 1, best, emptyList()) }
        withContext(Dispatchers.Default) {
            when {
                metaTries > 0 -> metaResult = metaSearch(
                    s, frames, MetaSettings(effort.population, effort.generations, minBeating), metaTries, maxOf(folds, 3),
                    if (holdout > 0) holdout else (longest * 0.15).toInt(), method, objective, aggregate, fee, slippage, options, anchored, alignDates,
                    phase = { phase = it },
                )
                folds > 0 && frames.size == 1 -> walkResult = walkForward(
                    s, frames.values.first(), folds, method, objective, effort, fee, slippage, options, anchored, holdout,
                    phase = { phase = it }, progress = report,
                )
                folds > 0 -> walkResult = walkForwardMulti(
                    s, frames, folds, method, objective, effort.population, effort.generations, fee, slippage, aggregate, minBeating,
                    options, anchored, holdout, alignDates, phase = { phase = it }, progress = report,
                ).first
                else -> {
                    phase = "Searching ${frames.size} symbols"
                    val r = MultiSymbolSearch(s, frames, aggregate, minOf(minBeating, frames.size), fee, slippage, objective, effort.population, effort.generations, options, align = alignDates)
                        .run(method, report)
                    multiResult = r
                    optimization = r.lead
                }
            }
        }
        phase = null
    }

    /** Puts the found parameters into the form. */
    fun useOptimized() {
        val params = optimization?.params ?: walkResult?.let { (it.holdout ?: it.folds.lastOrNull())?.params }
            ?: metaResult?.winner?.result?.let { (it.holdout ?: it.folds.lastOrNull())?.params } ?: return
        texts = strategy.params.associate { spec -> spec.name to paramDefault(spec, params[spec.name] ?: spec.default) }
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

    /** The strategies the picker offers: the registry, then the custom combo. */
    val strategyChoices: List<String> get() = Strategies.all.map { it.id } + "combo"

    fun chooseStrategyId(id: String) {
        when (id) {
            "combo" -> customCombo()?.let { chooseStrategy(it) } ?: run { strategy = Combo.build("rsi_threshold"); store.put(KEY_STRATEGY, "combo") }
            "pool" -> pool()?.let { chooseStrategy(it) }
            else -> Strategies.find(id)?.let { chooseStrategy(it) }
        }
    }

    /** New rules for the custom combo: built and checked at once; the parameters keep the values typed for the same names. */
    fun setComboRules(entry: String, exit: String, fills: String) {
        comboEntry = entry
        comboExit = exit
        comboFills = fills
        store.put(KEY_COMBO_ENTRY, entry)
        store.put(KEY_COMBO_EXIT, exit)
        store.put(KEY_COMBO_FILLS, fills)
        val c = customCombo() ?: return
        val old = texts
        strategy = c
        texts = defaultTexts(c).mapValues { (k, v) -> old[k] ?: v }
        store.put(KEY_STRATEGY, "combo")
    }

    /** Saves the custom combo under [name] (it becomes a strategy everywhere); the error, or null. */
    fun saveCombo(name: String, description: String): String? = runCatching {
        val c = combos.save(name.trim(), comboEntry, comboExit, comboFills, description.trim(), checked().second.orEmpty())
        chooseStrategy(c)
    }.exceptionOrNull()?.message

    fun deleteCombo(name: String) {
        combos.delete(name)
        if (strategy.id == name) chooseStrategy(SmaCross)
    }

    fun setPool(members: List<String>, min: Int = poolMin, max: Int? = poolMax) {
        poolMembers = members
        poolMin = min
        poolMax = max
        store.put(KEY_POOL, members.joinToString(","))
        pool()?.let { chooseStrategy(it) }
    }

    /** Parameters shown in the form: a pool's switches and member settings are the optimizer's to pick. */
    val visibleParams: List<ParamSpec> get() = if (strategy is PoolEnsemble) strategy.params.filter { it.name == "threshold" } else strategy.params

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
        val typed = tradeChecked().second ?: return
        running = true
        error = null
        note = null
        try {
            val candles = load()
            val s = strategy
            val options = withEvents(typed, candles)
            report = withContext(Dispatchers.Default) {
                val o = toOhlc(candles)
                BacktestReport(
                    symbol, timeframe, candles, s,
                    backtest(o, s, params, options, fee, CAPITAL, slippage),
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
        const val KEY_LOG = "backtest.log"

        /** The longest backtest: 5,000 candles (about 13 years of daily crypto), a few seconds to load and run. */
        const val HISTORY_BARS = 5_000
        private const val KEY_STRATEGY = "backtest.strategy"
        private const val KEY_SYMBOL = "backtest.symbol"
        private const val KEY_TIMEFRAME = "backtest.timeframe"
        private const val KEY_DIRECTION = "backtest.direction"
        private const val KEY_COMBO_ENTRY = "backtest.combo.entry"
        private const val KEY_COMBO_EXIT = "backtest.combo.exit"
        private const val KEY_COMBO_FILLS = "backtest.combo.fills"
        private const val KEY_POOL = "backtest.pool"
        private const val KEY_SIZING = "backtest.sizing"

        fun defaultTexts(s: Strategy): Map<String, String> = s.params.associate { it.name to paramDefault(it, it.default) }

        private fun paramDefault(spec: ParamSpec, value: Double): String = io.github.damarxrider.tradebot.studies.paramText(spec, value)
    }
}
