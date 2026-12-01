// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.studies.toOhlc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The Basket page (desktop #148): one strategy across several symbols from a shared account. */
/** Candles per symbol, the desktop basket's default. */
const val BASKET_BARS = 1_000

class BasketState(private val market: MarketData, private val store: KeyValueStore, private val backtest: BacktestState) {
    var symbols by mutableStateOf(store.get(KEY_SYMBOLS)?.split(',')?.filter { it.isNotBlank() } ?: listOf("BTC/USDT", "ETH/USDT", "SOL/USDT"))
        private set
    var strategy by mutableStateOf<Strategy>(SmaCross)
    var timeframe by mutableStateOf(Timeframe.D1)
    /** Null = one slot per symbol. */
    var maxPositions by mutableStateOf<Int?>(null)
    var allocation by mutableStateOf(Allocation.Equal)
    var rebalance by mutableStateOf(Rebalance.Month) // the desktop's default (#286)

    var running by mutableStateOf(false)
        private set
    var result by mutableStateOf<BasketResult?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** Symbols left out of the last run, and why. */
    var skipped by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    fun add(symbol: String) {
        if (symbol !in symbols) updateSymbols(symbols + symbol)
    }

    fun remove(symbol: String) = updateSymbols(symbols - symbol)

    private fun updateSymbols(list: List<String>) {
        symbols = list
        store.put(KEY_SYMBOLS, list.joinToString(","))
        maxPositions = maxPositions?.coerceAtMost(maxOf(1, list.size))
    }

    fun back() {
        result = null
    }

    /** The parameters: Backtest's typed values when it has the same strategy and they check out, else the defaults. */
    fun params(): Pair<Map<String, Double>, Boolean> {
        val typed = if (backtest.strategy.id == strategy.id) backtest.checked().second else null
        return (typed ?: strategy.params.associate { it.name to it.default }) to (typed != null)
    }

    suspend fun run() {
        running = true
        error = null
        try {
            require(symbols.size >= 2) { "Add at least two symbols: a basket of one is a plain backtest." }
            val problems = LinkedHashMap<String, String>()
            val loaded = symbols.associateWith { n ->
                try {
                    market.history(n, timeframe, BASKET_BARS).also { if (it.size < 30) problems[n] = "only ${it.size} candles" }
                } catch (e: MarketDataException) {
                    problems[n] = e.message ?: "couldn't load"
                    emptyList()
                }
            }.filterValues { it.size >= 30 }
            require(loaded.size >= 2) { "Fewer than two symbols loaded: " + problems.entries.joinToString("; ") { "${it.key}: ${it.value}" } }
            skipped = problems
            val (params, _) = params()
            val fee = (backtest.feeText.toDoubleOrNull() ?: 0.1) / 100
            val slippage = (backtest.slippageText.toDoubleOrNull() ?: 0.05) / 100
            result = withContext(Dispatchers.Default) {
                basketBacktest(loaded.mapValues { toOhlc(it.value) }, strategy, params, maxPositions, allocation, rebalance, fee, slippage)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            error = e.message
        } finally {
            running = false
        }
    }

    companion object {
        const val KEY_SYMBOLS = "basket.symbols"
    }
}

/** Pairs that move together (correlation >= [limit]) as text for the warning (mockup C), or null. */
fun correlationWarning(symbols: List<String>, c: Array<DoubleArray>, limit: Double = 0.7): String? {
    val high = symbols.indices.flatMap { a -> (a + 1 until symbols.size).filter { b -> c[a][b] >= limit }.map { b -> Triple(a, b, c[a][b]) } }
    if (high.isEmpty()) return null
    val names = high.flatMap { listOf(it.first, it.second) }.distinct().sorted().map { symbols[it].substringBefore('/') }
    val lo = high.minOf { it.third }
    val hi = high.maxOf { it.third }
    val range = if (hi - lo < 0.005) io.github.damarxrider.tradebot.ui.formatFixed(hi, 2) else "${io.github.damarxrider.tradebot.ui.formatFixed(lo, 2)}–${io.github.damarxrider.tradebot.ui.formatFixed(hi, 2)}"
    val list = if (names.size == 2) names.joinToString(" and ") else names.dropLast(1).joinToString(", ") + " and " + names.last()
    return "$list move together ($range): the basket is less diversified than it looks."
}
