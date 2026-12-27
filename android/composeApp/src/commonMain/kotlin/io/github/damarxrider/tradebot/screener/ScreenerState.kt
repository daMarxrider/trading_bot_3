// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.screener

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.time.Clock

/** At most this many candle requests at once, so a 50-symbol universe doesn't hammer Yahoo or Binance. */
const val SCREEN_CONCURRENCY = 6

/** Daily history per symbol, as the desktop screener loads it. */
const val SCREEN_DAYS = 420L

enum class ResultsView { List, Table }

/** Where a run stands: [done] of [total] symbols fetched, [failed] of them without data. */
data class ScreenProgress(val done: Int, val total: Int, val failed: Int = 0) {
    val fraction: Float get() = if (total == 0) 1f else done.toFloat() / total
}

/**
 * The Screener page: the builder's draft (mockup C), the last run's rows and how the results show (A's list or B's
 * table). Rows keep every column, so removing a filter chip re-filters them without fetching again.
 */
class ScreenerState(
    private val market: MarketData,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    var draft by mutableStateOf(ScreenSpec.Default)

    /** The spec of the shown results; null before the first run. */
    var applied by mutableStateOf<ScreenSpec?>(null)
        private set

    /** Every screened symbol's row, in universe order; filtered by [applied] for display. */
    var rows by mutableStateOf<List<ScreenRow>>(emptyList())
        private set
    var progress by mutableStateOf<ScreenProgress?>(null)
        private set
    var running by mutableStateOf(false)
        private set

    /** True when the last run stopped early (the user left the page or pressed Stop). */
    var cancelled by mutableStateOf(false)
        private set

    /** When the last run finished (epoch ms). */
    var updatedAt by mutableStateOf<Long?>(null)
        private set

    /** Run asked for; the page starts it in its own scope, so leaving the page cancels it. */
    var runRequest by mutableIntStateOf(0)
        private set
    private var pending = false

    /** Stop asked for; the page restarts its run effect, which cancels the run in flight. */
    var stopRequest by mutableIntStateOf(0)
        private set

    var view by mutableStateOf(ResultsView.List)
    var sortColumn by mutableStateOf<ScreenColumn?>(null)
    var descending by mutableStateOf(true)

    /** The builder as a full screen over the results (the tune chip); the first screen shows it inline instead. */
    var builderOpen by mutableStateOf(false)

    val sortedBy: ScreenColumn get() = sortColumn ?: applied?.keyColumn ?: ScreenColumn.Change1d

    /** The rows [applied] lets through, sorted. */
    val results: List<ScreenRow>
        get() {
            val spec = applied ?: return emptyList()
            return sortRows(screen(rows, spec.conditions, spec.logic), sortedBy, descending)
        }

    val hasPending: Boolean get() = pending

    fun requestRun() {
        builderOpen = false
        pending = true
        runRequest++
    }

    fun stop() {
        pending = false
        stopRequest++
    }

    /** Runs the pending request; called by the page in a coroutine that ends when the page leaves. */
    suspend fun runPending() {
        if (!pending) return
        pending = false
        run(draft)
    }

    /** Fetches daily candles for every symbol, at most [SCREEN_CONCURRENCY] at once, and builds the rows. */
    suspend fun run(spec: ScreenSpec) {
        val symbols = spec.universe.symbols.distinct()
        applied = spec
        sortColumn = null
        descending = true
        rows = emptyList()
        cancelled = false
        running = true
        progress = ScreenProgress(0, symbols.size)
        val found = HashMap<String, ScreenRow>()
        var done = 0
        var failed = 0
        try {
            coroutineScope {
                val gate = Semaphore(SCREEN_CONCURRENCY)
                symbols.forEach { symbol ->
                    launch {
                        val row = gate.withPermit {
                            try {
                                // the desktop's 420 days (#286): RSI and ATR smooth over the history they get
                                val candles = market.candles(symbol, Timeframe.D1)
                                val since = (candles.lastOrNull()?.time ?: 0L) - SCREEN_DAYS * 86_400_000L
                                screenRow(symbol, candles.filter { it.time >= since })
                            } catch (e: MarketDataException) {
                                null // the desktop skips a symbol without data too; the count shows how many
                            } catch (e: IllegalArgumentException) {
                                null
                            }
                        }
                        done++
                        if (row == null) failed++ else found[symbol] = row
                        rows = symbols.mapNotNull { found[it] } // matches appear while the rest load
                        progress = ScreenProgress(done, symbols.size, failed)
                    }
                }
            }
            updatedAt = clock()
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } finally {
            running = false
        }
    }

    /** A filter chip's close button: the results lose that condition, and so does the builder's draft. */
    fun removeCondition(condition: Condition) {
        val spec = applied ?: return
        val next = spec.edit(spec.conditions - condition)
        applied = next
        draft = draft.copy(universe = next.universe, conditions = next.conditions, logic = next.logic, preset = null)
    }

    /** Taps on the sort menu or a table header: the same column flips the direction. */
    fun sortBy(column: ScreenColumn) {
        if (column == sortedBy) descending = !descending else {
            sortColumn = column
            descending = true
        }
    }

    /** Opens the builder for [universe], with the conditions it has (the Heat map's "Open in Screener", #452). */
    fun screenThese(universe: Universe) {
        draft = draft.copy(universe = universe)
        builderOpen = applied != null // before the first run the page itself is the builder
    }

    /** Opens the builder over the results, starting from what they show. */
    fun editScreen() {
        applied?.let { draft = it }
        builderOpen = true
    }
}
