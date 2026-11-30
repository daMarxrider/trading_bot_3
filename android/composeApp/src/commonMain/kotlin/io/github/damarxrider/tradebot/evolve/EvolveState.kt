// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.backtest.Objective
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.studies.toOhlc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How hard the search tries: Fast for a first look, Good and Best as the desktop's "Best result" preset (#101). */
enum class EvolveEffort(val label: String) {
    Fast("Fast"), Good("Good"), Best("Best"),

    /** Desktop "Auto: good" / "Auto: best" (#101): a search chooses the settings first. */
    AutoGood("Auto: good"), AutoBest("Auto: best"),
}

/** The Evolve page (desktop #83): setup (A), the running search (B), its result (C). */
class EvolveState(private val market: MarketData, private val store: KeyValueStore) {
    val saved = EvolvedStore(store)

    /** The result's equity on a log scale; remembered (desktop `evolve.log`). */
    var logScale by mutableStateOf(store.get(KEY_LOG) == "1")
        private set

    fun chooseLog(on: Boolean) {
        logScale = on
        store.put(KEY_LOG, if (on) "1" else "0")
    }

    /** The candles the last run evolved on, by symbol: the result's baselines (buy and hold, monthly investing). */
    var frames by mutableStateOf<Map<String, io.github.damarxrider.tradebot.indicators.Ohlc>>(emptyMap())
        private set

    /** The symbol whose equity the result shows (several evolved together). */
    var shownSymbol by mutableStateOf<String?>(null)

    var symbol by mutableStateOf("BTC/USDT")
    var timeframe by mutableStateOf(Timeframe.D1)
    /** The watchlist to evolve on (its symbols), or null for [symbol] alone. */
    var list by mutableStateOf<String?>(null)
    var listSymbols by mutableStateOf<List<String>>(emptyList())
    var fromScratch by mutableStateOf(false)
    var effort by mutableStateOf(EvolveEffort.Fast)
    var objective by mutableStateOf(Objective.Sharpe)
    /** Run the search again on shuffled prices to tell an edge from luck. */
    var shuffled by mutableStateOf(false)
    /** Evolve afresh on rolling windows and score each on the stretch after it (desktop walk-forward folds). */
    var walkForward by mutableStateOf(false)

    var running by mutableStateOf(false)
        private set
    var phase by mutableStateOf<String?>(null)
        private set
    var generation by mutableStateOf(0)
        private set
    var generations by mutableStateOf(0)
        private set
    var bestFitness by mutableStateOf(Double.NaN)
        private set
    var bestRule by mutableStateOf<String?>(null)
        private set
    var result by mutableStateOf<EvolutionResult?>(null)
        private set
    /** What auto-configure chose and how its candidates scored (Auto efforts only). */
    var autoReport by mutableStateOf<List<String>>(emptyList())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var stopRequested = false

    /**
     * Runs outlive the page: the search keeps going while the user looks at other pages (or the app is in the
     * background), and a notification says when it is done.
     */
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)

    fun start(notify: (String, String) -> Unit) {
        if (running) return
        running = true // at once, so a second tap can't start another run
        scope.launch { run(notify) }
    }

    fun stop() {
        stopRequested = true
    }

    fun newRun() {
        result = null
        error = null
    }

    /** The settings for [candles] candles of [symbols] symbols at the chosen effort. */
    fun settings(candles: Int, symbols: Int): EvolveSettings {
        val base = when (effort) {
            EvolveEffort.Fast -> EvolveSettings(population = if (fromScratch) 200 else 120, generations = if (fromScratch) 25 else 15, fromScratch = fromScratch)
            EvolveEffort.Good, EvolveEffort.AutoGood -> EvolveSettings.bestResult(candles, symbols, fromScratch, "good")
            EvolveEffort.Best, EvolveEffort.AutoBest -> EvolveSettings.bestResult(candles, symbols, fromScratch, "best")
        }
        return base.copy(
            objective = objective, fromScratch = fromScratch,
            permutations = if (shuffled) maxOf(base.permutationRuns, SCRATCH_PERMUTATIONS) else 0,
            // the presets decide the count from the history (none for a short one); Fast uses the desktop's 3
            folds = if (walkForward) base.folds ?: SCRATCH_FOLDS else 0,
        )
    }

    /** Runs the search; [notify] gets a title and text when it is done (a notification while the app is in the background). */
    suspend fun run(notify: (String, String) -> Unit) {
        running = true
        error = null
        result = null
        stopRequested = false
        generation = 0
        bestRule = null
        try {
            val names = if (list != null) listSymbols.ifEmpty { throw IllegalArgumentException("The watchlist has no symbols.") } else listOf(symbol)
            phase = "Loading ${names.joinToString()}…"
            val problems = LinkedHashMap<String, String>()
            val loaded = names.associateWith { n ->
                try {
                    market.history(n, timeframe, 3_000).also { if (it.size < 100) problems[n] = "only ${it.size} candles" }
                } catch (e: MarketDataException) {
                    problems[n] = e.message ?: "couldn't load"
                    emptyList()
                }
            }
            val frames = loaded.filterValues { it.size >= 100 }.mapValues { toOhlc(it.value) }
            require(frames.isNotEmpty()) {
                "Evolving needs at least 100 candles per symbol: " + problems.entries.joinToString("; ") { "${it.key}: ${it.value}" }
            }
            autoReport = emptyList()
            this.frames = frames
            var s = settings(frames.values.maxOf { it.size }, frames.size)
            if (effort == EvolveEffort.AutoGood || effort == EvolveEffort.AutoBest) {
                val level = if (effort == EvolveEffort.AutoGood) "good" else "best"
                val config = withContext(Dispatchers.Default) {
                    autoConfigure(frames, fromScratch, objective, level, onTrial = { done, total, label -> phase = "Choosing settings: run ${done + 1} of $total ($label)" }) { gen, best, _ ->
                        generation = gen + 1
                        bestFitness = best
                        !stopRequested
                    }
                }
                autoReport = config.report()
                s = config.settings
            }
            generations = s.generations
            val r = withContext(Dispatchers.Default) {
                evolve(frames, s, phase = { phase = it }) { gen, best, program ->
                    generation = gen + 1
                    bestFitness = best
                    bestRule = "entry: ${program.entry}\nexit: ${program.exit}"
                    !stopRequested
                }
            }
            result = r
            val test = r.objectives("test").values.takeIf { it.isNotEmpty() }?.average()
            notify("Evolve finished", "${names.joinToString()}: test ${objective.label} ${test?.let { io.github.damarxrider.tradebot.ui.formatFixed(it, 2) } ?: "—"}. Open the app to see the rule.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: MarketDataException) {
            error = e.message
        } catch (e: IllegalArgumentException) {
            error = e.message
        } finally {
            running = false
            phase = null
        }
    }

    /** Saves the result as a strategy (usable in Backtest); the error, or null. */
    fun save(name: String, description: String): String? = runCatching {
        val r = result ?: throw IllegalArgumentException("Nothing to save yet.")
        saved.save(name.trim(), r.program, fromScratch, description.trim())
    }.exceptionOrNull()?.message

    companion object {
        const val KEY_LOG = "evolve.log"
    }
}
