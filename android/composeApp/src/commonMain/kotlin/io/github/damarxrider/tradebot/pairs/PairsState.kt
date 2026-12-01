// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.pairs

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.indicators.Cointegration
import io.github.damarxrider.tradebot.indicators.PairSearch
import io.github.damarxrider.tradebot.indicators.Pairs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** Daily-candle requests in flight at once during a search. */
const val PAIRS_PARALLEL = 6

/** Candles per leg, as the desktop loads them (#286): the Pairs page's 750, `pair-scan`'s 1,000. */
const val ANALYSIS_BARS = 750
const val SCAN_BARS = 1000

/** A group of symbols to search for pairs in. */
data class PairUniverse(val title: String, val symbols: List<String>)

/**
 * Bundled groups of symbols that tend to move together, so a search has candidates without a watchlist. The
 * desktop pre-filters by sector the same way (only symbols with the same label are paired).
 */
val PairGroups: List<PairUniverse> = listOf(
    PairUniverse("US staples", listOf("KO", "PEP", "PG", "CL", "KMB", "MDLZ", "GIS", "KHC", "HSY", "MO", "PM")),
    PairUniverse("Payments", listOf("V", "MA", "AXP", "PYPL", "FI", "FIS", "GPN")),
    PairUniverse("US banks", listOf("JPM", "BAC", "C", "WFC", "GS", "MS", "USB", "PNC")),
    PairUniverse("Oil majors", listOf("XOM", "CVX", "COP", "SHEL", "BP", "TTE", "EOG", "OXY")),
    PairUniverse("Home improvement", listOf("HD", "LOW", "SHW", "MAS", "BLDR")),
    PairUniverse("Crypto majors", listOf("BTC/USDT", "ETH/USDT", "BNB/USDT", "SOL/USDT", "XRP/USDT", "ADA/USDT", "LTC/USDT", "BCH/USDT")),
)

/** The trade the chance is about, as on the desktop: close inside ±exit σ, give up beyond ±stop σ, within the horizon. */
data class PairSettings(
    val window: Int = 60,
    val kalman: Boolean = false,
    val exit: Double = 0.5,
    val stop: Double = 4.0,
    val horizon: Double = 30.0,
    /** The z-score where a trade opens (the chart's entry bands). */
    val entry: Double = 2.0,
    /** The candle size and how many of them each leg loads (the desktop's Timeframe and Candles fields). */
    val timeframe: Timeframe = Timeframe.D1,
    val bars: Int = ANALYSIS_BARS,
) {
    /** What one candle is called in the copy: "days" on the daily timeframe, else "candles". */
    val unit: String get() = if (timeframe == Timeframe.D1) "days" else "candles"
    val unitShort: String get() = if (timeframe == Timeframe.D1) "d" else "c"
}

/** The desktop's Candles range. */
val BARS_RANGE = 100..20_000

/** Two legs' closes on the candles both have, oldest first. */
class AlignedLegs(val times: LongArray, val a: DoubleArray, val b: DoubleArray)

/** Everything the analysis screen shows for one pair. */
class PairReport(
    val a: String,
    val b: String,
    val legs: AlignedLegs,
    val analysis: Pairs.Analysis,
    val stats: Pairs.Stats,
    /** Null when the test can't run (too few common candles). */
    val cointegration: Cointegration.Result?,
    val settings: PairSettings,
) {
    val zNow: Double get() = analysis.zscore.lastOrNull { !it.isNaN() } ?: Double.NaN
    val chanceNow: Double get() = analysis.probability.lastOrNull() ?: Double.NaN
    val halfLifeNow: Double get() = analysis.halfLife.lastOrNull() ?: Double.NaN
    val betaNow: Double get() = analysis.beta.lastOrNull { !it.isNaN() } ?: stats.beta
}

/**
 * Closes of several symbols on the candles all of them have. Candles match by the [timeframe] bucket their open time
 * falls in, not by the exact time: crypto daily candles open at midnight and stock ones at the session open, and a
 * stock's hourly candles open at :30, so their times differ within the same candle.
 */
fun alignCandles(candles: Map<String, List<Candle>>, timeframe: Timeframe = Timeframe.D1): Pair<LongArray, Map<String, DoubleArray>> {
    val step = timeframe.millis
    val byBucket = candles.mapValues { (_, c) -> c.associate { it.time.floorDiv(step) to it.close } }
    val buckets = byBucket.values.map { it.keys }.reduceOrNull { acc, k -> acc intersect k }.orEmpty().sorted()
    return buckets.map { it * step }.toLongArray() to byBucket.mapValues { (_, m) -> DoubleArray(buckets.size) { m.getValue(buckets[it]) } }
}

/**
 * The Pairs page: B's candidate list from a search over a group or watchlist, and A's analysis of one pair (with
 * C's legs as a second tab). Searches and analyses run in the page's scope, so leaving the page cancels them.
 */
class PairsState(private val market: MarketData, watchlist: List<String> = emptyList()) {
    var universe by mutableStateOf(PairGroups.first())
    var correction by mutableStateOf(PairSearch.Correction.Fdr)

    /** Only pairs whose gap is wide now (|z| ≥ the entry), the "|z| > 2" chip. */
    var onlyWide by mutableStateOf(false)

    var scan by mutableStateOf<PairSearch.Scan?>(null)
        private set
    var searching by mutableStateOf(false)
        private set
    var searchError by mutableStateOf<String?>(null)
        private set

    /** Symbols of the last search that had no data. */
    var missing by mutableStateOf<List<String>>(emptyList())
        private set

    var settings by mutableStateOf(PairSettings())

    /** The legs typed or picked for the analysis; they start as the watchlist's first two symbols, as on the desktop. */
    var legA by mutableStateOf(watchlist.getOrNull(0) ?: "KO")
    var legB by mutableStateOf(watchlist.getOrNull(1) ?: "PEP")

    /** The analysis screen is open (over the list). */
    var analysisOpen by mutableStateOf(false)
    var report by mutableStateOf<PairReport?>(null)
        private set
    var analysing by mutableStateOf(false)
        private set
    var analysisError by mutableStateOf<String?>(null)
        private set

    val shown: List<PairSearch.Candidate>
        get() = scan?.found.orEmpty().filter { !onlyWide || abs(it.zscore) >= settings.entry }

    /** Fetches daily candles of the universe and searches it; symbols without data are left out and listed. */
    suspend fun search() {
        val symbols = universe.symbols.distinct()
        searching = true
        searchError = null
        try {
            val gate = Semaphore(PAIRS_PARALLEL)
            val got = coroutineScope {
                symbols.map { s ->
                    async {
                        gate.withPermit {
                            try {
                                s to market.history(s, Timeframe.D1, SCAN_BARS)
                            } catch (e: MarketDataException) {
                                s to null
                            }
                        }
                    }
                }.awaitAll()
            }
            missing = got.filter { it.second.isNullOrEmpty() }.map { it.first }
            val ok = got.mapNotNull { (s, c) -> c?.takeIf { it.isNotEmpty() }?.let { s to it } }.toMap()
            if (ok.size < 2) {
                scan = null
                searchError = "Need daily data for at least two symbols, got ${ok.size}."
                return
            }
            val (_, closes) = alignCandles(ok)
            scan = withContext(Dispatchers.Default) { PairSearch.search(closes, correction = correction) }
        } catch (e: IllegalArgumentException) {
            scan = null
            searchError = e.message
        } finally {
            searching = false
        }
    }

    /** Opens the analysis of [a] and [b] (a list row, or the leg chips). */
    fun open(a: String, b: String) {
        legA = a
        legB = b
        report = null
        analysisError = null
        analysisOpen = true
    }

    /** Loads both legs and computes the analysis for [legA] and [legB] with [settings]. */
    suspend fun analyse() {
        val a = legA.trim()
        val b = legB.trim()
        analysing = true
        analysisError = null
        try {
            val s = settings
            val (ca, cb) = coroutineScope {
                val x = async { market.history(a, s.timeframe, s.bars) }
                val y = async { market.history(b, s.timeframe, s.bars) }
                x.await() to y.await()
            }
            val (times, closes) = alignCandles(mapOf("a" to ca, "b" to cb), s.timeframe)
            val legs = AlignedLegs(times, closes.getValue("a"), closes.getValue("b"))
            require(times.size >= 30) { "$a and $b share only ${times.size} ${s.unit}; need at least 30." }
            report = withContext(Dispatchers.Default) {
                PairReport(
                    a, b, legs,
                    Pairs.analyse(legs.a, legs.b, s.window, s.kalman, s.horizon, s.exit, s.stop),
                    Pairs.stats(legs.a, legs.b),
                    runCatching { Cointegration.test(legs.a, legs.b) }.getOrNull(),
                    s,
                )
            }
        } catch (e: MarketDataException) {
            report = null
            analysisError = e.message ?: "No data"
        } catch (e: IllegalArgumentException) {
            report = null
            analysisError = e.message
        } finally {
            analysing = false
        }
    }
}
