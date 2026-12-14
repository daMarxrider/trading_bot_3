// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalAtomicApi::class)

package io.github.damarxrider.tradebot.indicators

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Candles, oldest first. [time] is each candle's open time in Unix seconds (null: no timestamps, so the calendar
 * indicators give NaN); [volume] is null or all NaN for symbols without volume data, and the volume indicators then
 * give NaN.
 */
class Ohlc(
    val open: DoubleArray,
    val high: DoubleArray,
    val low: DoubleArray,
    val close: DoubleArray,
    val time: DoubleArray? = null,
    volume: DoubleArray? = null,
    /** Crypto market data lined up with the candles (desktop #166): `{column: array}`, see [MARKET_COLUMNS]. */
    val extra: Map<String, DoubleArray> = emptyMap(),
) {
    val size: Int get() = close.size
    val volume: DoubleArray = volume ?: DoubleArray(close.size) { Double.NaN }

    init {
        val sizes = listOfNotNull(open.size, high.size, low.size, close.size, time?.size, this.volume.size)
        require(sizes.all { it == close.size }) { "open, high, low, close, time and volume need the same length: $sizes" }
    }

    /** The market data column [name] (e.g. "funding_rate"), or all NaN when the candles come without it. */
    fun data(name: String): DoubleArray = extra[name]?.takeIf { it.size == size } ?: DoubleArray(size) { Double.NaN }

    /** (high + low + close) / 3. */
    val typical: DoubleArray by lazy { DoubleArray(size) { (high[it] + low[it] + close[it]) / 3 } }
}

/** Market data columns an indicator can read with [Ohlc.data] (desktop `MARKET_COLUMNS`). */
val MARKET_COLUMNS = listOf("funding_rate", "open_interest", "fear_greed", "mvrv", "active_addresses", "exchange_netflow", "news_sentiment")

/**
 * An output drawn as horizontal bands (desktop `zones`): [color] is a theme key ("up", "down", "muted"), [tag] the
 * letter at the latest band; [latestOnly] draws only the band where the level is now (the point of control).
 */
data class ZoneStyle(val color: String, val tag: String, val latestOnly: Boolean = false)

/** Where the indicator list files an indicator; the labels are the desktop's. */
enum class Category(val key: String, val label: String) {
    Trend("trend", "Trend"),
    Oscillator("oscillator", "Oscillators"),
    Volatility("volatility", "Volatility"),
    Volume("volume", "Volume"),
    Levels("levels", "Levels & patterns"),
    Market("market", "Market data"),
    ;

    /** The indicator list's chip tooltip (#300). */
    val tip: String get() = when (this) {
        Trend -> "Moving averages and other lines that show which way the price is heading."
        Oscillator -> "Indicators that swing between fixed bounds, such as RSI from 0 to 100, to show when a move is stretched."
        Volatility -> "How far the price swings: bands, ranges and ATR."
        Volume -> "How much was traded, and whether buyers or sellers drove it."
        Levels -> "Support and resistance, pivots and chart patterns."
        Market -> "Data beyond the price, such as crypto funding rates, open interest and Fear & Greed."
    }
}

/**
 * A tunable parameter: its default and the range the desktop offers. An [integer] parameter is a whole number; a
 * [share] is a fraction from 0 to 1 that also accepts a percentage above 1 (50 means 0.5), as on the desktop.
 */
data class ParamSpec(
    val name: String,
    val default: Double,
    val low: Double,
    val high: Double,
    val description: String = "",
    val integer: Boolean = false,
    val share: Boolean = false,
) {
    /**
     * [value] as the indicator uses it, checked as the desktop checks it: finite; a share is taken as percent above
     * 1 and must end up from 0 to 1; a whole number is truncated and can't be negative, nor 0 when the range starts
     * at 1 or more. Like the desktop it doesn't clamp to [low]..[high]: the range is what the UI offers.
     */
    fun resolve(value: Double): Double {
        require(value.isFinite()) { "parameter $name: $value is not a finite number" }
        var number = value
        if (share) {
            if (number > 1 && number <= 100) number /= 100
            require(number in 0.0..1.0) { "parameter $name: $value must be a share from 0 to 1 (0.5 or 50 for a half)" }
        }
        if (!integer) return number
        val whole = number.toLong().toDouble() // Python's int(): towards zero
        val floor = minOf(low, 1.0)
        require(whole >= floor) { "parameter $name: $value is too small, it must be at least ${floor.toLong()}" }
        return whole
    }
}

internal fun intParam(name: String, default: Int, low: Int, high: Int, description: String = "") =
    ParamSpec(name, default.toDouble(), low.toDouble(), high.toDouble(), description, integer = true)

internal fun param(name: String, default: Double, low: Double, high: Double, description: String = "", share: Boolean = false) =
    ParamSpec(name, default, low, high, description, share = share)

/** Resolved parameter values by name. */
class Params internal constructor(private val values: Map<String, Double>) {
    operator fun get(name: String): Double = values[name] ?: error("no parameter $name")
    fun int(name: String): Int = get(name).toInt()
    fun asMap(): Map<String, Double> = values
}

/**
 * A technical indicator, ported from the desktop (`tradebot.indicators`). [compute] returns one array per name in
 * [outputs], each as long as the candles and NaN while warming up, exactly where the desktop has NaN. Alert outputs
 * ([alerts]) are 0/1 per bar; they and the [hidden] outputs are for rules and scanners, not drawn.
 */
abstract class Indicator internal constructor(
    /** The desktop's name, used in rules and saved layouts (`rsi`, `bbands`). */
    val id: String,
    /** Short name for lists and chart legends. */
    val displayName: String,
    val description: String,
    val category: Category,
    val params: List<ParamSpec>,
    val outputs: List<String>,
    /** True: drawn on the price pane; false: in its own pane below. */
    val overlay: Boolean,
    /** Horizontal reference lines of the pane (RSI 30 / 70). */
    val levels: List<Double> = emptyList(),
    /** Alert conditions by output: `{output: description}`. */
    val alerts: Map<String, String> = emptyMap(),
    hidden: List<String> = emptyList(),
    /** Needs volume: NaN on symbols without volume data. */
    val usesVolume: Boolean = false,
    /** Outputs drawn as text at their codes (desktop `labels`): `{output: {code: text}}`. */
    val labels: Map<String, Map<Int, String>> = emptyMap(),
    /** The output whose value places a label (desktop `label_anchor`); null: the close. */
    val labelAnchor: String? = null,
    /** Labels are patterns with a direction: bullish under the candle in the up colour, bearish over it. */
    val labelSigns: Boolean = false,
    /** Outputs drawn as bands, see [ZoneStyle]. */
    val zones: Map<String, ZoneStyle> = emptyMap(),
    /** Market data columns it reads ([Ohlc.data]); the chart fetches them for crypto pairs. */
    val marketData: List<String> = emptyList(),
    /** Background shades behind the candles (desktop `shades`): `{output: {value: theme colour key}}`. */
    val shades: Map<String, Map<Int, String>> = emptyMap(),
) {
    /** Outputs that are computed but not drawn: the declared hidden ones plus every alert. */
    val hidden: List<String> = hidden + alerts.keys.filter { it !in hidden }

    /** Whether the chart draws anything of it: lines, labels, bands or shades. */
    val drawable: Boolean get() = plotOutputs.isNotEmpty() || labels.isNotEmpty() || zones.isNotEmpty() || shades.isNotEmpty()

    /** Outputs drawn as lines: not hidden, not labels, not zones. */
    val plotOutputs: List<String> get() = outputs.filter { it !in hidden && it !in labels && it !in zones }

    init {
        require(alerts.keys.all { it in outputs } && hidden.all { it in outputs }) { "$id: alerts and hidden must be outputs" }
    }

    /** Defaults filled in, unknown names rejected and every value checked (see [ParamSpec.resolve]). */
    fun resolve(given: Map<String, Double> = emptyMap()): Params {
        val unknown = given.keys - params.map { it.name }.toSet()
        require(unknown.isEmpty()) { "$id: unknown parameter(s) ${unknown.sorted()}; expected ${params.map { it.name }.sorted()}" }
        return Params(params.associate { it.name to it.resolve(given[it.name] ?: it.default) })
    }

    fun compute(candles: Ohlc, params: Map<String, Double> = emptyMap()): Map<String, DoubleArray> {
        val out = calculate(candles, resolve(params))
        check(out.keys == outputs.toSet()) { "$id returned ${out.keys}, declared $outputs" }
        return outputs.associateWith { out.getValue(it) }
    }

    /** Chart label as on the desktop: `rsi(14)`, `bbands(20,2.0)`. */
    fun label(params: Map<String, Double> = emptyMap()): String {
        val values = resolve(params)
        val args = this.params.joinToString(",") { p ->
            val v = values[p.name]
            if (p.integer) v.toLong().toString() else v.toString()
        }
        return if (args.isEmpty()) id else "$id($args)"
    }

    protected abstract fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray>
}

/** Every ported indicator, for the chart's indicator list. */
object Indicators {
    /** The ported indicators. */
    val builtIn: List<Indicator> = listOf(
        Sma, Ema, Rsi, Macd, Bollinger, MaCross, Atr, Stochastic, StochasticShortWaves, Donchian, Ichimoku, Halving,
        Volume, Obv, Vwap, Mfi, VolumeRatio,
        Adx, Supertrend, ParabolicSar, Keltner, Cci, WilliamsR, Roc, Momentum, Pivots, VolumeProfile, AnchoredVwap,
        Regime, Candles,
        ChartPatterns, SupportResistance, VolumeLevels, ElliottWaves,
        Funding, OpenInterest, OpenInterestChange, FearGreed, Mvrv, ActiveAddresses, NewsSentiment, ExchangeNetFlow,
    )

    private val byId = builtIn.associateBy { it.id }

    /**
     * Indicators from the user's scripts (Strategies → Scripts), by id. Copied on every change and swapped in atomically,
     * so reads need no lock: the chart's studies are computed off the main thread (#359), and the background alert
     * worker registers scripts too (ScriptStore.ensureLoaded), so two changes may race; neither is lost.
     */
    private val registry = AtomicReference<Map<String, Indicator>>(emptyMap())
    private val scripts: Map<String, Indicator> get() = registry.load()

    private inline fun change(edit: (MutableMap<String, Indicator>) -> Unit) {
        while (true) {
            val old = registry.load()
            if (registry.compareAndSet(old, LinkedHashMap(old).also(edit))) return
        }
    }

    /** Built-in ones first, then the scripts'. */
    val all: List<Indicator> get() = builtIn + scripts.values

    init {
        check(byId.size == builtIn.size) { "duplicate indicator ids" }
    }

    operator fun get(id: String): Indicator = find(id) ?: throw IllegalArgumentException("unknown indicator $id")

    fun find(id: String): Indicator? = byId[id] ?: scripts[id]

    fun isBuiltIn(id: String): Boolean = id in byId

    /** Adds or replaces a script's indicator; built-in names can't be taken. */
    fun register(indicator: Indicator) {
        require(indicator.id !in byId) { "'${indicator.id}' is a built-in indicator; choose another name" }
        change { it[indicator.id] = indicator }
    }

    fun unregister(id: String) {
        change { it.remove(id) }
    }

    fun inCategory(category: Category): List<Indicator> = all.filter { it.category == category }.sortedBy { it.id }
}
