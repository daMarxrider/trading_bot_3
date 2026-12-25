// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

/**
 * Symbols use the desktop app's notation (src/tradebot/symbols.py): crypto pairs with a slash ("BTC/USDT"),
 * everything else as Yahoo spells it ("AAPL", "SAP.DE", "^GSPC", "EURUSD=X").
 */
fun isCrypto(symbol: String): Boolean = '/' in symbol

/** One OHLCV candle; [time] is the candle's open time in epoch milliseconds (UTC). */
data class Candle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
)

/**
 * The chart's timeframes (mockup chips 1m to 1W). [binance] is the kline interval; Yahoo has no 4h bars, so 4h is
 * built from [yahooInterval] = 60m bars, [yahooRange] keeps each request inside Yahoo's intraday history limits.
 */
enum class Timeframe(
    val label: String,
    val millis: Long,
    val binance: String,
    val yahooInterval: String,
    val yahooRange: String,
) {
    M1("1m", 60_000L, "1m", "1m", "5d"),
    M15("15m", 15 * 60_000L, "15m", "15m", "1mo"),
    H1("1h", 3_600_000L, "1h", "60m", "6mo"),
    H4("4h", 4 * 3_600_000L, "4h", "60m", "1y"),
    D1("1D", 86_400_000L, "1d", "1d", "5y"),
    W1("1W", 7 * 86_400_000L, "1w", "1wk", "max"),
    ;

    val intraday: Boolean get() = millis < D1.millis

    /** The chip's tooltip (#300). */
    val tip: String get() = "Each candle covers " + when (this) {
        M1 -> "one minute. Only the last few days are available."
        M15 -> "15 minutes."
        H1 -> "one hour."
        H4 -> "four hours."
        D1 -> "one day."
        W1 -> "one week."
    }
}

/**
 * Last price and its change in percent: over 24 h for crypto, against the previous close for the rest. [source]: where
 * the price came from ("Yahoo", "Tradegate"); [currency]: what it is in, "" when unknown; [old]: the
 * source has had no trade for days (#413), so the price says little about today's.
 */
data class Quote(val symbol: String, val price: Double, val changePercent: Double, val source: String = "", val currency: String = "", val old: Boolean = false)

data class BookLevel(val price: Double, val amount: Double)

/** An order book snapshot: [bids] best (highest) first, [asks] best (lowest) first. */
data class OrderBook(val symbol: String, val bids: List<BookLevel>, val asks: List<BookLevel>) {
    val bidTotal: Double get() = bids.sumOf { it.amount }
    val askTotal: Double get() = asks.sumOf { it.amount }

    /** Best ask minus best bid, or NaN when a side is empty. */
    val spread: Double get() = if (bids.isEmpty() || asks.isEmpty()) Double.NaN else asks[0].price - bids[0].price

    /** [spread] as a percentage of the mid price. */
    val spreadPercent: Double
        get() = if (bids.isEmpty() || asks.isEmpty()) Double.NaN else spread / ((asks[0].price + bids[0].price) / 2) * 100
}

/** The search screen's category chips (mockup "symbols" A); ETFs get their own chip, funds count as stocks. */
enum class SymbolCategory(val label: String) {
    Crypto("Crypto"),
    Stocks("Stocks"),
    Etfs("ETFs"),
    Forex("Forex"),
    Indices("Indices"),
    Futures("Futures"),
    ;

    /** The search chip's tooltip (#300). */
    val tip: String get() = when (this) {
        Crypto -> "Crypto pairs from Binance, such as BTC/USDT."
        Stocks -> "Company shares, from Yahoo Finance."
        Etfs -> "Exchange-traded funds, from Yahoo Finance."
        Forex -> "Currency pairs such as EUR/USD (Yahoo symbols ending in =X)."
        Indices -> "Stock market indices such as the S&P 500 (^GSPC). You can chart them but not trade them."
        Futures -> "Futures contracts such as gold (GC=F), from Yahoo Finance."
    }
}

/** A search result or watchlist entry. [name] and [exchange] may be empty when unknown. */
data class SymbolInfo(
    val symbol: String,
    val name: String = "",
    val exchange: String = "",
    val category: SymbolCategory = categoryOf(symbol),
    /** Why a search found it when the query names no part of it: "ISIN US0378331005", "WKN 865985" (#263). */
    val via: String = "",
    /** The share class when the name doesn't say it ("Dist": it paid dividends in the last year). */
    val share: String = "",
)

/** The category a bare symbol most likely has, by its spelling (as the desktop's `symbols.category`). */
fun categoryOf(symbol: String): SymbolCategory = when {
    isCrypto(symbol) -> SymbolCategory.Crypto
    symbol.endsWith("=X") -> SymbolCategory.Forex
    symbol.endsWith("=F") -> SymbolCategory.Futures
    symbol.startsWith("^") -> SymbolCategory.Indices
    else -> SymbolCategory.Stocks
}

/** A market data call failed; [message] is short and readable enough to show to the user. */
class MarketDataException(message: String, cause: Throwable? = null) : Exception(message, cause)
