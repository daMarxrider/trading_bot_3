// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.symbols

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import io.github.damarxrider.tradebot.data.SymbolInfo

/**
 * The product name shown under a ticker (#310): one resolver for every list. It is the desktop's `tradebot.names`
 * with the same rules:
 *
 *  - [name] answers at once from memory, never from the network, and is `""` when the name is unknown: rows then
 *    show the ticker alone.
 *  - A ratio `A:B` is shown as `A ÷ B`; its name line holds both legs' names, an unknown leg shows its ticker.
 *  - [remember] is for a name from a trusted source (the broker export's description): it wins over a lookup.
 *    [learn] keeps a name only when there is none yet (a search result, a lookup).
 *  - [fetch] looks up the names nobody has asked for, once per symbol (found or not).
 *
 * The names are Compose state, so a row that read [name] redraws when its name arrives. Call everything from the
 * main thread; [lookup] may suspend on the network.
 */
class SymbolNames(private val lookup: suspend (String) -> String? = { null }) {
    private val names = mutableStateMapOf<String, String>()
    private val asked = mutableSetOf<String>()

    fun remember(symbol: String, name: String?) {
        val clean = squash(name)
        if (clean.isNotEmpty() && symbol.isNotEmpty()) {
            names[symbol] = clean
            asked += symbol
        }
    }

    fun learn(symbol: String, name: String?) {
        val clean = squash(name)
        if (clean.isNotEmpty() && symbol.isNotEmpty()) {
            if (names[symbol].isNullOrEmpty()) names[symbol] = clean
            asked += symbol // known now: no lookup needed
        }
    }

    /** Names of search results or watchlist entries, as they come. */
    fun learn(infos: Iterable<SymbolInfo>) = infos.forEach { learn(it.symbol, it.name) }

    fun single(symbol: String): String = names[symbol].orEmpty()

    /** The name line of a row: `""` when unknown. */
    fun name(symbol: String): String {
        val parts = legs(symbol)
        val found = parts.map { single(it) }
        if (found.none { it.isNotEmpty() }) return ""
        return found.zip(parts) { n, p -> n.ifEmpty { p } }.joinToString(DIVIDE)
    }

    /** The legs of [symbols] nobody has asked for yet. */
    fun missing(symbols: Iterable<String>): List<String> =
        symbols.flatMap { legs(it) }.filter { it.isNotEmpty() && it !in asked }.distinct().sorted()

    /** Looks up the unknown names; true when one was found. A failed lookup leaves a bare ticker, not retried. */
    suspend fun fetch(symbols: Iterable<String>): Boolean {
        var got = false
        for (symbol in missing(symbols)) {
            asked += symbol
            val name = try {
                lookup(symbol)
            } catch (e: io.github.damarxrider.tradebot.data.MarketDataException) {
                null // offline: no name is not an error
            }
            if (!name.isNullOrBlank()) {
                learn(symbol, name)
                got = true
            }
        }
        return got
    }

    companion object {
        const val DIVIDE = " ÷ "

        private fun squash(text: String?): String = (text ?: "").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")

        /** `KO:PEP` or `BTC/USDT:ETH/USDT` -> the two legs; anything else is no pair (as the desktop's `split_pair`). */
        fun splitPair(symbol: String): List<String>? {
            val a = symbol.substringBefore(':')
            val b = symbol.substringAfter(':', "")
            if (':' !in symbol || a.isEmpty() || b.isEmpty() || ':' in b || ('/' in a) != ('/' in b)) return null
            return listOf(a, b)
        }

        /** Both legs of a ratio, else the symbol itself. */
        fun legs(symbol: String): List<String> = splitPair(symbol) ?: listOf(symbol)

        /** The ticker line: `XNAS.F` or, for the ratio `A:B`, `A ÷ B`. */
        fun tickerText(symbol: String): String = legs(symbol).joinToString(DIVIDE)
    }
}

/** Names of common quote currencies, as charting platforms show them ("Bitcoin / TetherUS"); the desktop's. */
private val QUOTE_NAMES = mapOf(
    "USD" to "U.S. Dollar", "USDT" to "TetherUS", "USDC" to "USD Coin", "EUR" to "Euro", "GBP" to "British Pound",
    "JPY" to "Japanese Yen", "CHF" to "Swiss Franc", "BTC" to "Bitcoin", "ETH" to "Ethereum", "BNB" to "BNB",
)

/**
 * The name lookup of [SymbolNames]: the search result whose symbol is exactly the ticker; a crypto pair `BTC/USDT`
 * is "Bitcoin / TetherUS" from Yahoo's "Bitcoin USD" and the quote currencies' names. Same as the desktop's
 * `symbols._lookup_name`; a ticker the search lacks is named by [chartName] (the chart's metadata).
 */
fun nameLookup(
    search: suspend (String) -> List<SymbolInfo>,
    chartName: suspend (String) -> String? = { null },
): suspend (String) -> String? {
    suspend fun exact(ticker: String, query: String = ticker): String? =
        search(query).firstOrNull { it.symbol.equals(ticker, ignoreCase = true) && it.name.isNotBlank() }?.name

    suspend fun coin(asset: String): String? =
        search("$asset-USD").firstOrNull { it.symbol.equals("$asset/USD", ignoreCase = true) && it.name.isNotBlank() }
            ?.name?.removeSuffix(" USD")?.trim()?.ifEmpty { null }

    return { symbol ->
        if ('/' !in symbol) {
            // the search never lists many listings (Frankfurt .F ETFs): their chart's metadata names them (#320)
            exact(symbol) ?: chartName(symbol)
        } else {
            val base = symbol.substringBefore('/')
            val quote = symbol.substringAfter('/')
            coin(base)?.let { "$it / ${QUOTE_NAMES[quote] ?: coin(quote) ?: quote}" }
        }
    }
}

/** The app's one resolver; the root provides it, a preview or test without one sees no names. */
val LocalSymbolNames = compositionLocalOf { SymbolNames() }

/** The resolver, asked off the first frame for the names of [symbols] (once each) so their rows fill in. */
@Composable
fun rememberSymbolNames(symbols: Collection<String>): SymbolNames {
    val names = LocalSymbolNames.current
    LaunchedEffect(symbols.toList()) { names.fetch(symbols) }
    return names
}
