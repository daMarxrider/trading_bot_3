// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Bollinger
import io.github.damarxrider.tradebot.indicators.Halving
import io.github.damarxrider.tradebot.indicators.Ichimoku
import io.github.damarxrider.tradebot.indicators.Indicator
import io.github.damarxrider.tradebot.indicators.Macd
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import io.github.damarxrider.tradebot.indicators.Rsi
import io.github.damarxrider.tradebot.indicators.Sma
import io.github.damarxrider.tradebot.indicators.intParam
import io.github.damarxrider.tradebot.indicators.param

// The desktop's built-in strategies (src/tradebot/algorithms/builtin.py): each maps candles to a target position
// per candle, 1 = fully long, 0 = flat. The position decided on candle t is held from its close to the next
// close, as in the desktop backtester and its live bot.

/** A strategy: its desktop name, parameters (defaults and ranges) and the positions it takes. */
abstract class Strategy internal constructor(
    val id: String,
    val displayName: String,
    val description: String,
    val params: List<ParamSpec>,
    /** False keeps it out of automatic searches (absolute prices have no meaningful range). */
    val searchable: Boolean = true,
) {
    /** Defaults filled in, unknown names rejected, every value checked (as [Indicator.resolve]). */
    fun resolve(given: Map<String, Double> = emptyMap()): Map<String, Double> {
        val unknown = given.keys - params.map { it.name }.toSet()
        require(unknown.isEmpty()) { "$id: unknown parameter(s) ${unknown.sorted()}" }
        return params.associate { it.name to it.resolve(given[it.name] ?: it.default) }
    }

    /** Target positions, one per candle, NaN (warm-up) as flat, clipped to 0..1 (long only). */
    fun positions(o: Ohlc, given: Map<String, Double> = emptyMap()): DoubleArray = run(o, given).first

    /** Target positions (as [positions]) and the intrabar fills of a strategy that fills inside candles. */
    fun run(o: Ohlc, given: Map<String, Double> = emptyMap()): Pair<DoubleArray, Fills?> {
        val (raw, fills) = execute(o, resolve(given))
        return DoubleArray(o.size) { val v = raw[it]; if (v.isNaN()) 0.0 else v.coerceIn(0.0, 1.0) } to fills
    }

    /** The raw signal and fills; a strategy that fills away from the close (a combo with intrabar fills) overrides it. */
    protected open fun execute(o: Ohlc, p: Map<String, Double>): Pair<DoubleArray, Fills?> = signals(o, p) to null

    /** For the optimizer: the parameters with constraints applied (a pool's member switches); unchanged by default. */
    open fun canonical(p: Map<String, Double>): Map<String, Double> = p

    /** For the optimizer: subtracted from the fitness (a pool's cost per active member); 0 by default. */
    open fun complexity(p: Map<String, Double>): Double = 0.0

    protected abstract fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray

    /**
     * When the short variant is short, 0..1, given the long positions [long] (desktop `short_signals`, #149). By default
     * the mirror image: short whenever the long version is out of the market, from its first entry on (stop and
     * reverse). Strategies with a neutral zone (a band, a cloud) override it.
     */
    open fun shortSignals(o: Ohlc, p: Map<String, Double>, long: DoubleArray): DoubleArray {
        var started = false
        return DoubleArray(long.size) { t ->
            if (long[t] > 0) started = true
            if (started) 1.0 - long[t] else 0.0
        }
    }

    /**
     * Target positions traded in [direction] (desktop `Directed`): long as [positions]; short = minus the short
     * signal; long and short = long minus short. -1..1.
     */
    fun directedPositions(o: Ohlc, given: Map<String, Double>, direction: Direction): DoubleArray {
        val long = positions(o, given)
        if (direction == Direction.Long) return long
        val short = shortSignals(o, resolve(given), long).let { s -> DoubleArray(s.size) { if (s[it].isNaN()) 0.0 else s[it] } }
        return DoubleArray(long.size) { if (direction == Direction.Short) -short[it] else long[it] - short[it] }
    }

    /** The indicators the chart overlays for this strategy, with the strategy's parameters. */
    open fun studies(p: Map<String, Double>): List<Pair<Indicator, Map<String, Double>>> = emptyList()
}

/**
 * Entry / exit events to a 0/1 holding state, as the desktop's `ops.latch`: 1 from an [enter] until an [exit], held
 * in between; when both fire on one candle the exit wins; flat before the first event.
 */
fun latch(enter: BooleanArray, exit: BooleanArray): DoubleArray {
    var state = 0.0
    return DoubleArray(enter.size) { t ->
        if (exit[t]) state = 0.0 else if (enter[t]) state = 1.0
        state
    }
}

/** NaN compares false, as NumPy's comparisons. */
private inline fun mask(n: Int, f: (Int) -> Boolean) = BooleanArray(n) { f(it) }

object RsiThreshold : Strategy(
    "rsi_threshold", "RSI threshold", "Buy when RSI falls below `lower`, sell when it rises above `upper`",
    listOf(
        intParam("period", 14, 2, 50, "How many candles the RSI looks back. Shorter reacts faster but gives more false signals."),
        param("lower", 33.0, 5.0, 50.0, "Buy when the RSI drops below this: the price has fallen a lot recently (\"oversold\"). Lower waits for deeper dips."),
        param("upper", 66.0, 50.0, 95.0, "Sell when the RSI rises above this: the price has risen a lot recently (\"overbought\")."),
    ),
) {
    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray {
        val rsi = Rsi.compute(o, mapOf("period" to p.getValue("period"))).getValue("value")
        return latch(mask(o.size) { rsi[it] < p.getValue("lower") }, mask(o.size) { rsi[it] > p.getValue("upper") })
    }

    override fun studies(p: Map<String, Double>) = listOf(Rsi to mapOf("period" to p.getValue("period")))
}

object MacdCross : Strategy(
    "macd_cross", "MACD cross", "Long while the MACD line is above its signal line",
    listOf(
        intParam("fast", 12, 2, 50, "Candles in the short average that follows the price closely."),
        intParam("slow", 26, 5, 120, "Candles in the long average that shows the overall trend."),
        intParam("signal", 9, 2, 50, "Candles used to smooth the difference of the two into the signal line. Shorter trades more often."),
    ),
) {
    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray {
        val m = Macd.compute(o, p)
        val macd = m.getValue("macd")
        val signal = m.getValue("signal")
        return DoubleArray(o.size) { if (macd[it] > signal[it]) 1.0 else 0.0 }
    }

    override fun studies(p: Map<String, Double>) = listOf(Macd to p)
}

object IchimokuCloud : Strategy(
    "ichimoku_cloud", "Ichimoku cloud", "Long while the close is above both cloud spans", Ichimoku.params,
) {
    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray {
        val ich = Ichimoku.compute(o, p)
        val a = ich.getValue("span_a")
        val b = ich.getValue("span_b")
        return DoubleArray(o.size) { if (o.close[it] > a[it] && o.close[it] > b[it]) 1.0 else 0.0 }
    }

    /** Short below the cloud, flat inside it. */
    override fun shortSignals(o: Ohlc, p: Map<String, Double>, long: DoubleArray): DoubleArray {
        val ich = Ichimoku.compute(o, p)
        val a = ich.getValue("span_a")
        val b = ich.getValue("span_b")
        return DoubleArray(o.size) { if (o.close[it] < a[it] && o.close[it] < b[it]) 1.0 else 0.0 }
    }

    override fun studies(p: Map<String, Double>) = listOf(Ichimoku to p)
}

object SmaCross : Strategy(
    "sma_cross", "SMA cross", "Long while the fast SMA is above the slow SMA",
    listOf(
        intParam("fast", 20, 2, 100, "Candles in the short moving average, which follows the price closely."),
        intParam("slow", 50, 10, 300, "Candles in the long moving average. In the market while the short one is above it."),
    ),
) {
    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray {
        val fast = Sma.compute(o, mapOf("period" to p.getValue("fast"))).getValue("value")
        val slow = Sma.compute(o, mapOf("period" to p.getValue("slow"))).getValue("value")
        return DoubleArray(o.size) { if (fast[it] > slow[it]) 1.0 else 0.0 }
    }

    override fun studies(p: Map<String, Double>) =
        listOf(Sma to mapOf("period" to p.getValue("fast")), Sma to mapOf("period" to p.getValue("slow")))
}

object BollingerReversion : Strategy(
    "bollinger_reversion", "Bollinger reversion", "Buy a close below the lower band, exit at the middle band",
    listOf(
        intParam("period", 20, 5, 100, "Candles in the average the bands are drawn around."),
        param("width", 2.0, 1.0, 3.5, "How far the bands are from the average, in standard deviations. Wider bands mean fewer, deeper dips to buy."),
    ),
) {
    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray {
        val bb = Bollinger.compute(o, p)
        val lower = bb.getValue("lower")
        val middle = bb.getValue("middle")
        return latch(mask(o.size) { o.close[it] < lower[it] }, mask(o.size) { o.close[it] > middle[it] })
    }

    /** The mirror: short a close above the upper band, cover at the middle. */
    override fun shortSignals(o: Ohlc, p: Map<String, Double>, long: DoubleArray): DoubleArray {
        val bb = Bollinger.compute(o, p)
        val upper = bb.getValue("upper")
        val middle = bb.getValue("middle")
        return latch(mask(o.size) { o.close[it] > upper[it] }, mask(o.size) { o.close[it] < middle[it] })
    }

    override fun studies(p: Map<String, Double>) = listOf(Bollinger to p)
}

object RangeTrader : Strategy(
    "range", "Range", "Buy at or below `buy_price`, sell at or above `sell_price` (or below `stop_price`)",
    listOf(
        param("buy_price", 0.0, 0.0, 1e9, "Buy when the price falls to this or lower."),
        param("sell_price", 1e9, 0.0, 1e9, "Sell when the price rises to this or higher (take profit)."),
        param("stop_price", 0.0, 0.0, 1e9, "Sell when the price falls below this, to limit a loss (stop loss). 0 means no stop."),
    ),
    searchable = false,
) {
    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray = latch(
        mask(o.size) { o.low[it] <= p.getValue("buy_price") },
        mask(o.size) { o.high[it] >= p.getValue("sell_price") || o.low[it] < p.getValue("stop_price") },
    )
}

/** True while [days] is in [start, end); with start > end the window wraps around the halving. */
internal fun inWindow(days: Double, start: Double, end: Double): Boolean =
    if (start <= end) days >= start && days < end else days >= start || days < end

object HalvingCycle : Strategy(
    "halving_cycle", "Halving cycle", "Buy `buy_day` days after a Bitcoin halving, sell `sell_day` days after one",
    listOf(
        param("buy_day", 850.0, 0.0, 1500.0, "Days after a halving to buy. Past cycle bottoms came 777 to 924 days after a halving, about a year before the next one."),
        param("sell_day", 530.0, 0.0, 1500.0, "Days after a halving to sell. Past cycle tops came 371 to 548 days after one. Below buy_day, the trade spans the next halving."),
    ),
) {
    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray {
        val days = Halving.compute(o).getValue("days")
        return DoubleArray(o.size) { if (inWindow(days[it], p.getValue("buy_day"), p.getValue("sell_day"))) 1.0 else 0.0 }
    }

    override fun studies(p: Map<String, Double>) = listOf(Halving to emptyMap<String, Double>())
}

/**
 * Majority vote of RSI threshold, MACD cross and Ichimoku cloud with their defaults (coinbase-pro-trader's 70 %
 * rule): enter when at least `threshold` of them are long, exit when at least `threshold` are flat.
 */
object VotingEnsemble : Strategy(
    "vote", "Majority vote", "Majority vote over several algorithms",
    listOf(param("threshold", 0.7, 0.5, 1.0, "The share of member strategies that must agree before buying or selling: 0.7 means 70%.", share = true)),
    searchable = false,
) {
    val members: List<Strategy> = listOf(RsiThreshold, MacdCross, IchimokuCloud)

    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray {
        val votes = DoubleArray(o.size)
        for (m in members) {
            val pos = m.positions(o)
            for (t in votes.indices) if (pos[t] > 0.5) votes[t] += 1.0
        }
        val th = p.getValue("threshold")
        val share = DoubleArray(o.size) { votes[it] / members.size }
        return latch(mask(o.size) { share[it] >= th }, mask(o.size) { 1 - share[it] >= th })
    }
}

/**
 * Every strategy: the built-in ones, the pool (#21), and the saved combos ([ComboStore], registered under their
 * names, so they work everywhere a strategy does, also inside other combos).
 */
object Strategies {
    val builtIn: List<Strategy> = listOf(
        RsiThreshold, MacdCross, IchimokuCloud, SmaCross, BollingerReversion, HalvingCycle, ElliottWaveTrader, VotingEnsemble, RangeTrader,
    )

    /** Saved combos and evolved strategies by name, in the order they were saved. */
    private val saved = LinkedHashMap<String, Strategy>()

    val all: List<Strategy> get() = builtIn + PoolEnsemble.default + saved.values

    val savedCombos: List<Combo> get() = saved.values.filterIsInstance<Combo>()

    /** Every saved strategy (combos and evolved ones). */
    val savedStrategies: List<Strategy> get() = saved.values.toList()

    fun find(id: String): Strategy? = builtIn.firstOrNull { it.id == id } ?: saved[id] ?: if (id == "pool") PoolEnsemble.default else null

    operator fun get(id: String): Strategy = find(id) ?: throw IllegalArgumentException("unknown strategy $id")

    fun register(strategy: Strategy) {
        saved[strategy.id] = strategy
    }

    fun unregister(name: String) {
        saved.remove(name)
    }
}
