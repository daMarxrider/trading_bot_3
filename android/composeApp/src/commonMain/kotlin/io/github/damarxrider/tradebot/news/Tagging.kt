// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.news

import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

// Symbol rules of the desktop app (src/tradebot/news.py): is_crypto, base_ticker, CRYPTO_NAMES, match_symbols.

private val CRYPTO_SUFFIXES = listOf("-USD", "-USDT", "-EUR", "-USDC")

/** "BTC/USDT" or "BTC-USD" is crypto; "NVDA", "SAP.DE" are not. */
fun isCrypto(symbol: String): Boolean = '/' in symbol || CRYPTO_SUFFIXES.any { symbol.uppercase().endsWith(it) }

/** "BTC/USDT" -> "BTC", "BRK-B" -> "BRK", "SAP.DE" -> "SAP.DE". */
fun baseTicker(symbol: String): String = symbol.split('/', '-').first().uppercase()

/** Coin names a headline may use instead of the ticker (regex alternatives). */
val CRYPTO_NAMES: Map<String, String> = mapOf(
    "BTC" to "bitcoin", "ETH" to "ethereum", "SOL" to "solana", "XRP" to "ripple|xrp", "ADA" to "cardano",
    "DOGE" to "dogecoin", "BNB" to "binance", "LTC" to "litecoin", "DOT" to "polkadot", "AVAX" to "avalanche",
    "LINK" to "chainlink", "MATIC" to "polygon", "TRX" to "tron", "XMR" to "monero", "ATOM" to "cosmos",
)

private val STABLE_QUOTES = setOf("USDT", "USDC", "BUSD", "TUSD", "FDUSD")

/** Yahoo's name for a symbol: "BTC/USDT" -> "BTC-USD" (a stablecoin quote counts as USD), stocks unchanged. */
fun yahooSymbol(symbol: String): String {
    if ('/' !in symbol) return symbol
    val (base, quote) = symbol.split('/', limit = 2)
    return "$base-${if (quote.uppercase() in STABLE_QUOTES) "USD" else quote}"
}

/** The search text a per-symbol feed is asked with (before URL encoding). */
fun feedQuery(source: NewsSource, symbol: String): String = when (source.id) {
    "google_stocks" -> "\"$symbol\" stock"
    "google_crypto" -> {
        val base = baseTicker(symbol)
        "$base ${CRYPTO_NAMES[base]?.substringBefore('|') ?: "crypto"} crypto"
    }
    else -> yahooSymbol(symbol)
}

private fun symbolPattern(symbol: String): Regex {
    val base = baseTicker(symbol)
    var pattern = """(?<![A-Za-z0-9])\$?${Regex.escape(base)}(?![A-Za-z0-9])"""
    val crypto = isCrypto(symbol)
    if (crypto) CRYPTO_NAMES[base]?.let { pattern += "|$it" }
    // Crypto matches any case ("Bitcoin", "btc"); stock tickers only in capitals, so "AI" isn't every "ai".
    return if (crypto) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
}

/**
 * The [symbols] that the headline or summary mentions, by ticker or coin name, in the order of [symbols].
 * The desktop keeps only the first; the phone shows them all as chips.
 */
fun matchSymbols(item: NewsItem, symbols: List<String>): List<String> {
    val text = "${item.title} ${item.summary}"
    return symbols.filter { symbolPattern(it).containsMatchIn(text) }
}

/** Age as in the mockup: "now", "12 min", "3 h", "2 d", then the date ("Nov 3"). A future date counts as now. */
fun formatAge(published: Instant, now: Instant): String {
    val age: Duration = now - published
    val minutes = age.inWholeMinutes
    return when {
        minutes < 1 -> "now"
        minutes < 60 -> "$minutes min"
        minutes < 24 * 60 -> "${minutes / 60} h"
        minutes < 7 * 24 * 60 -> "${minutes / (24 * 60)} d"
        else -> shortDate(published)
    }
}

private val MONTH_NAMES = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** "Nov 3" (UTC). */
private fun shortDate(instant: Instant): String {
    // civil-from-days (H. Hinnant)
    val z = instant.epochSeconds.floorDiv(86_400L) + 719_468
    val era = z.floorDiv(146_097L)
    val doe = z - era * 146_097
    val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val day = doy - (153 * mp + 2) / 5 + 1
    val month = if (mp < 10) mp + 3 else mp - 9
    return "${MONTH_NAMES[(month - 1).toInt()]} $day"
}
