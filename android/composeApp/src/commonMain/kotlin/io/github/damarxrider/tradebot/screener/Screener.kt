// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.screener

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.indicators.Atr
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.Rsi
import io.github.damarxrider.tradebot.indicators.Sma
import io.github.damarxrider.tradebot.ui.formatFixed
import io.github.damarxrider.tradebot.ui.formatPrice
import kotlin.math.abs

// The desktop screener (src/tradebot/screener.py and ScreenerView in gui/views.py): one row of columns per symbol
// from its daily candles, then filters like "rsi < 30" or "close > sma50". The phone has no market cap or
// fundamentals source, so those columns and the presets that need them are left out.

/** How a column's value reads: a price, a fraction shown as percent, a plain number, a multiple ("1.8×"), a count. */
enum class ColumnFormat { Price, Percent, Number, Multiple, Count }

/** A screener column; [key] is the desktop's column name, used in filter text. Order = the desktop's table order. */
enum class ScreenColumn(val key: String, val label: String, val title: String, val format: ColumnFormat, val signed: Boolean = false) {
    Close("close", "Last", "Close", ColumnFormat.Price),
    Change1d("change_1d", "Chg 1D", "Change 1 day", ColumnFormat.Percent, signed = true),
    Change1m("change_1m", "Chg 1M", "Change 1 month", ColumnFormat.Percent, signed = true),
    Change1y("change_1y", "Chg 1Y", "Change 1 year", ColumnFormat.Percent, signed = true),
    Rsi14("rsi", "RSI 14", "RSI 14", ColumnFormat.Number),
    Sma50("sma50", "SMA 50", "SMA 50", ColumnFormat.Price),
    Sma200("sma200", "SMA 200", "SMA 200", ColumnFormat.Price),
    AtrPct("atr_pct", "ATR%", "ATR 14 in % of close", ColumnFormat.Percent),
    AvgVolume("avg_volume", "Avg vol", "Average volume 20 days", ColumnFormat.Count),
    VolumeRatio("volume_ratio", "Rel vol", "Volume ÷ 20-day average", ColumnFormat.Multiple),
    ;

    /** What the column measures, for its header's tooltip (#300). All are from daily candles. */
    val tip: String get() = when (this) {
        Close -> "The last daily close."
        Change1d -> "Change of the close against the day before."
        Change1m -> "Change of the close over the last month (21 trading days)."
        Change1y -> "Change of the close over the last year (252 trading days)."
        Rsi14 -> "Relative Strength Index over 14 days, from 0 to 100. Below 30 is often read as oversold, above 70 as overbought."
        Sma50 -> "The average close of the last 50 days. A close above it suggests an uptrend over the past months."
        Sma200 -> "The average close of the last 200 days, the usual line between a long-term up- and downtrend."
        AtrPct -> "Average True Range over 14 days as a percent of the close: how much the price typically moves in a day."
        AvgVolume -> "The average number of shares or coins traded per day over the last 20 days."
        VolumeRatio -> "Today's volume divided by the 20-day average. 2× means twice the usual trading."
    }

    /** [value] as the table shows it; "—" when missing. Signed columns are drawn with `ChangeText` instead. */
    fun format(value: Double): String {
        if (!value.isFinite()) return "—"
        return when (format) {
            ColumnFormat.Price -> formatPrice(value)
            ColumnFormat.Percent -> formatFixed(value * 100, 1) + "%"
            ColumnFormat.Number -> formatFixed(value, 1)
            ColumnFormat.Multiple -> formatFixed(value, 2) + "×"
            ColumnFormat.Count -> compactCount(value)
        }
    }

    /** A value typed in the condition form (percent for [ColumnFormat.Percent]) as the stored fraction, and back. */
    fun fromInput(typed: Double): Double = if (format == ColumnFormat.Percent) typed / 100 else typed

    fun toInput(value: Double): Double = if (format == ColumnFormat.Percent) value * 100 else value

    /** What the condition form puts after the number. */
    val unit: String
        get() = when (format) {
            ColumnFormat.Percent -> "%"
            ColumnFormat.Multiple -> "×"
            else -> ""
        }

    companion object {
        private val byKey = entries.associateBy { it.key }

        fun find(key: String): ScreenColumn? = byKey[key]
    }
}

/** 1234567 -> "1.2M", 15300 -> "15.3K". */
internal fun compactCount(value: Double): String {
    val a = abs(value)
    return when {
        a >= 1e9 -> formatFixed(value / 1e9, 1) + "B"
        a >= 1e6 -> formatFixed(value / 1e6, 1) + "M"
        a >= 1e3 -> formatFixed(value / 1e3, 1) + "K"
        else -> formatFixed(value, 0)
    }
}

/** One symbol's columns; a value is NaN when the history is too short (no SMA 200 on 120 candles) or has no volume. */
data class ScreenRow(val symbol: String, val values: Map<ScreenColumn, Double>) {
    operator fun get(column: ScreenColumn): Double = values[column] ?: Double.NaN
}

/** The desktop's `screen_row` on daily [candles] (oldest first). Throws [IllegalArgumentException] when there are none. */
fun screenRow(symbol: String, candles: List<Candle>): ScreenRow {
    require(candles.isNotEmpty()) { "no candles for $symbol" }
    val n = candles.size
    val raw = DoubleArray(n) { candles[it].volume }
    // as the desktop's volume_of: all zero (indices, forex) means no volume data
    val volume = if (raw.sumOf { if (it.isNaN()) 0.0 else abs(it) } > 0) raw else DoubleArray(n) { Double.NaN }
    val o = Ohlc(
        open = DoubleArray(n) { candles[it].open },
        high = DoubleArray(n) { candles[it].high },
        low = DoubleArray(n) { candles[it].low },
        close = DoubleArray(n) { candles[it].close },
        volume = volume,
    )
    val c = o.close
    val last = c[n - 1]
    fun change(k: Int) = if (n > k) last / c[n - 1 - k] - 1 else Double.NaN
    val recent = volume.copyOfRange(maxOf(0, n - 20), n)
    val avgVolume = recent.sum() / recent.size // NaN if any is NaN, as np.mean
    return ScreenRow(
        symbol,
        mapOf(
            ScreenColumn.Close to last,
            ScreenColumn.Change1d to change(1),
            ScreenColumn.Change1m to change(21),
            ScreenColumn.Change1y to change(252),
            ScreenColumn.Rsi14 to Rsi.line(c, 14).last(),
            ScreenColumn.Sma50 to Sma.compute(o, mapOf("period" to 50.0)).getValue("value").last(),
            ScreenColumn.Sma200 to Sma.compute(o, mapOf("period" to 200.0)).getValue("value").last(),
            ScreenColumn.AtrPct to Atr.line(o, 14).last() / last,
            ScreenColumn.AvgVolume to avgVolume,
            ScreenColumn.VolumeRatio to volume[n - 1] / avgVolume,
        ),
    )
}

enum class Op(val symbol: String) {
    Gt(">"), Ge(">="), Lt("<"), Le("<="), Eq("=="), Ne("!="),
    ;

    /** IEEE comparisons, as pandas' query: NaN fails every comparison except `!=`. */
    fun test(a: Double, b: Double): Boolean = when (this) {
        Gt -> a > b
        Ge -> a >= b
        Lt -> a < b
        Le -> a <= b
        Eq -> a == b
        Ne -> a != b
    }

    /** How the condition card shows it. */
    val shown: String
        get() = when (this) {
            Ge -> "≥"
            Le -> "≤"
            Eq -> "="
            Ne -> "≠"
            else -> symbol
        }
}

/** The right-hand side of a condition: a number or another column. */
sealed interface Operand {
    data class Number(val value: Double) : Operand
    data class Column(val column: ScreenColumn) : Operand
}

/** One filter block, e.g. `rsi > 60` or `close > sma50`. */
data class Condition(val column: ScreenColumn, val op: Op, val operand: Operand) {
    fun matches(row: ScreenRow): Boolean {
        val right = when (operand) {
            is Operand.Number -> operand.value
            is Operand.Column -> row[operand.column]
        }
        return op.test(row[column], right)
    }

    /** The desktop's filter text: `change_1m > 0.1`. */
    fun toText(): String = "${column.key} ${op.symbol} " + when (operand) {
        is Operand.Number -> numberText(operand.value)
        is Operand.Column -> operand.column.key
    }

    /** For chips and cards: "RSI 14 > 60", "Chg 1M > 10%", "Close > SMA 50". */
    fun label(): String = "${column.label} ${op.shown} " +
        when (operand) {
            is Operand.Number -> numberText(column.toInput(operand.value)) + column.unit
            is Operand.Column -> operand.column.label
        }
}

/** 60.0 -> "60", 0.1 -> "0.1", 1e11 -> "100000000000". */
internal fun numberText(value: Double): String {
    if (abs(value) >= 1e15) return value.toString()
    val rounded = kotlin.math.round(value * 1e6) / 1e6 // 0.1 * 100 is 10.000000000000002
    return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
}

private val CONDITION = Regex("""^\s*([a-z_0-9]+)\s*(<=|>=|==|!=|<|>)\s*([^\s]+)\s*$""")

/** Parses one desktop filter (`rsi < 30`, `close > sma50`, `market_cap > 1e11`); throws [IllegalArgumentException]. */
fun parseCondition(text: String): Condition {
    val m = CONDITION.matchEntire(text) ?: throw IllegalArgumentException("Can't read “${text.trim()}”: use column, operator, value")
    val (left, op, right) = m.destructured
    val column = ScreenColumn.find(left) ?: throw IllegalArgumentException("Unknown column “$left”")
    val operator = Op.entries.first { it.symbol == op }
    val operand = ScreenColumn.find(right)?.let { Operand.Column(it) }
        ?: right.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { Operand.Number(it) }
        ?: throw IllegalArgumentException("“$right” is neither a number nor a column")
    return Condition(column, operator, operand)
}

/** The desktop's filter box: conditions separated by `;`, blank parts skipped. */
fun parseFilters(text: String): List<Condition> = text.split(';').filter { it.isNotBlank() }.map(::parseCondition)

/** How the conditions combine: the desktop applies them one after another (all must hold); the phone adds Any. */
enum class Logic(val label: String) { All("All match"), Any("Any") }

fun matches(row: ScreenRow, conditions: List<Condition>, logic: Logic): Boolean = when {
    conditions.isEmpty() -> true
    logic == Logic.All -> conditions.all { it.matches(row) }
    else -> conditions.any { it.matches(row) }
}

/** The rows that pass, in their order. */
fun screen(rows: List<ScreenRow>, conditions: List<Condition>, logic: Logic): List<ScreenRow> =
    rows.filter { matches(it, conditions, logic) }

/** Sorted by [column]; missing values always last. */
fun sortRows(rows: List<ScreenRow>, column: ScreenColumn, descending: Boolean): List<ScreenRow> {
    val (known, missing) = rows.partition { it[column].isFinite() }
    val sorted = known.sortedBy { it[column] }
    return (if (descending) sorted.reversed() else sorted) + missing
}

/** A named set of filters (the desktop's ScreenerView.PRESETS, as filter text). */
data class Preset(val name: String, val filters: String) {
    val conditions: List<Condition> by lazy { parseFilters(filters) }
}

/** The desktop presets the phone can run: those on market cap and fundamentals need data the phone has no source for. */
val Presets: List<Preset> = listOf(
    Preset("Oversold (RSI < 30)", "rsi < 30"),
    Preset("Overbought (RSI > 70)", "rsi > 70"),
    Preset("Uptrend (close > SMA50 > SMA200)", "close > sma50; sma50 > sma200"),
    Preset("Golden zone pullback", "close > sma200; rsi < 45"),
    Preset("Momentum leaders (+10% 1M)", "change_1m > 0.10"),
    Preset("High volatility (ATR > 4%)", "atr_pct > 0.04"),
    Preset("Unusual volume (> 2× average)", "volume_ratio > 2"),
)

/** The symbols to screen: a market index or a watchlist. */
data class Universe(val id: String, val title: String, val symbols: List<String>, val note: String = "")

/**
 * The desktop's index universes (src/tradebot/universes.py), as its bundled lists: the biggest members of each index.
 * The desktop fetches the full lists from Wikipedia, Nasdaq and CoinGecko; the phone doesn't yet.
 */
val IndexUniverses: List<Universe> = listOf(
    Universe(
        "sp500", "S&P 500",
        ("AAPL MSFT NVDA AMZN GOOGL META BRK-B TSLA AVGO JPM LLY V XOM UNH MA COST HD PG JNJ ABBV WMT NFLX BAC " +
            "CRM ORCL KO CVX MRK AMD PEP TMO ADBE LIN MCD CSCO ACN ABT WFC DIS GE IBM INTU QCOM TXN CAT VZ AMGN PFE NOW").split(" "),
        "largest members",
    ),
    Universe(
        "nasdaq100", "Nasdaq 100",
        ("AAPL MSFT NVDA AMZN GOOGL META AVGO TSLA COST NFLX AMD PEP ADBE CSCO TMUS LIN INTU QCOM TXN AMGN " +
            "AMAT ISRG BKNG HON CMCSA PANW MU ADP GILD LRCX VRTX SBUX ADI MDLZ KLAC INTC").split(" "),
        "largest members",
    ),
    Universe(
        "dow30", "Dow Jones 30",
        ("AAPL AMGN AXP BA CAT CRM CSCO CVX DIS GS HD HON IBM JNJ JPM KO MCD MMM MRK MSFT NKE NVDA PG SHW TRV " +
            "UNH V VZ WMT AMZN").split(" "),
    ),
    Universe(
        "dax40", "DAX 40",
        ("SAP SIE ALV DTE AIR MBG MUV2 BMW VOW3 BAS BAYN ADS DHL IFX DB1 HEI RWE EOAN DBK CBK ENR FRE HNR1 MRK " +
            "PAH3 QIA RHM SHL SY1 VNA ZAL BEI CON 1COV DTG BNR P911 SRT3 HEN3 MTX").split(" ").map { "$it.DE" },
    ),
    Universe(
        "ftse100", "FTSE 100",
        ("AZN SHEL HSBA ULVR BP GSK RIO DGE BATS LSEG REL NG LLOY BARC VOD GLEN CPG AAL PRU NWG RR TSCO BA STAN " +
            "LGEN BT-A").split(" ").map { "$it.L" },
        "largest members",
    ),
    Universe(
        "crypto_top", "Top crypto",
        "BTC ETH XRP BNB SOL DOGE ADA TRX LINK AVAX XLM SUI BCH HBAR LTC DOT UNI AAVE NEAR ATOM".split(" ").map { "$it/USDT" },
        "by market cap",
    ),
)

/** What the builder edits and Run screens. */
data class ScreenSpec(
    val universe: Universe,
    val conditions: List<Condition>,
    val logic: Logic = Logic.All,
    /** The preset the conditions came from; null once they are edited ("Custom"). */
    val preset: String? = null,
) {
    fun withPreset(p: Preset) = copy(conditions = p.conditions, preset = p.name, logic = Logic.All)

    fun edit(conditions: List<Condition>) = copy(conditions = conditions, preset = null)

    /** The column the results show and sort by first: the first condition's, else the day's change. */
    val keyColumn: ScreenColumn get() = conditions.firstOrNull()?.column ?: ScreenColumn.Change1d

    companion object {
        val Default = ScreenSpec(IndexUniverses[1], Presets[2].conditions, Logic.All, Presets[2].name)
    }
}
