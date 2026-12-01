// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scanner

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Candle requests in flight at once: enough to scan a watchlist quickly, few enough not to trip rate limits. */
const val SCAN_PARALLEL = 4

/**
 * The Scanner page's state: the setup (saved in [store]), whether the scan runs, the feed and the table. It lives
 * as long as the app, so switching tabs keeps the feed; the page's poll loop stops while the page isn't shown or
 * the app is in the background (there is no background service).
 */
/** Candles per symbol, as the desktop scanner loads them (`scanner.BARS`). */
const val SCAN_BARS = 500

class ScannerState(private val market: MarketData, private val store: KeyValueStore) {
    var setup by mutableStateOf(store.get(KEY_SETUP)?.let(ScanSetup::fromJson) ?: ScanSetup())
        private set
    var running by mutableStateOf(false)
    var setupOpen by mutableStateOf(false)

    var feed by mutableStateOf(SignalFeed())
        private set
    var rows by mutableStateOf<List<ScanRow>>(emptyList())
        private set

    /** Symbols done in the current pass, out of [total]; [scanning] while a pass runs. */
    var done by mutableIntStateOf(0)
        private set
    var total by mutableIntStateOf(0)
        private set
    var scanning by mutableStateOf(false)
        private set

    /** Symbols whose candles didn't load in the last pass. */
    var skipped by mutableIntStateOf(0)
        private set

    fun changeSetup(next: ScanSetup) {
        if (next == setup) return
        val columnsChanged = next.columns != setup.columns || next.timeframe != setup.timeframe
        setup = next
        store.put(KEY_SETUP, next.toJson())
        if (columnsChanged) rows = emptyList() // the old values belong to other columns
    }

    fun clearFeed() {
        feed = feed.clear()
    }

    /**
     * One pass over [symbols]: at most [SCAN_PARALLEL] candle requests at a time, each after [gate] (the page
     * passes "wait until the app is in the foreground"). Rows update as symbols finish; new signals go on top of
     * the feed once the pass is through, newest candle first.
     */
    suspend fun scanOnce(symbols: List<String>, nowMillis: () -> Long, gate: suspend () -> Unit = {}) {
        val setup = setup
        val permits = Semaphore(SCAN_PARALLEL)
        scanning = true
        done = 0
        total = symbols.size
        rows = rows.filter { it.symbol in symbols }
        var failed = 0
        try {
            val found = coroutineScope {
                symbols.map { symbol ->
                    async {
                        val scan = permits.withPermit {
                            gate()
                            try {
                                val candles = market.candles(symbol, setup.timeframe).takeLast(SCAN_BARS) // the desktop's 500 (#286)
                                withContext(Dispatchers.Default) { scanSymbol(symbol, candles, setup, nowMillis()) }
                            } catch (e: MarketDataException) {
                                failed++
                                SymbolScan(ScanRow(symbol, error = e.message ?: "No data"), emptyList())
                            }
                        }
                        rows = upsert(rows, scan.row, symbols)
                        done++
                        scan.signals
                    }
                }.awaitAll().flatten()
            }
            feed = feed.add(found)
            skipped = failed
        } finally {
            scanning = false
        }
    }

    companion object {
        const val KEY_SETUP = "scanner.setup"

        /** [rows] with [row] put in place of the symbol's old one, ordered as [order]. */
        internal fun upsert(rows: List<ScanRow>, row: ScanRow, order: List<String>): List<ScanRow> {
            val bySymbol = rows.associateBy { it.symbol } + (row.symbol to row)
            return order.mapNotNull { bySymbol[it] }
        }
    }
}
