// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scanner

import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.indicators.Indicator
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.studies.chartIndicators
import io.github.damarxrider.tradebot.studies.formatParam
import io.github.damarxrider.tradebot.studies.nonDefault
import io.github.damarxrider.tradebot.studies.studyTitle
import io.github.damarxrider.tradebot.symbols.Watchlists
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Indicators the scanner offers as columns: the ones the chart can draw, so every column has a value to show. */
val scanIndicators: List<Indicator> get() = chartIndicators

/**
 * One indicator column of the scan. [params] holds only values that differ from the defaults; [output] is the
 * output the table shows (null: the first plotted one). Alerts of the indicator become signals.
 */
data class ScanColumn(
    val key: Long,
    val indicatorId: String,
    val params: Map<String, Double> = emptyMap(),
    val output: String? = null,
) {
    val indicator: Indicator get() = Indicators[indicatorId]

    /** The output shown in the table and compared by filters that don't name another. */
    val shownOutput: String get() = output?.takeIf { it in indicator.outputs } ?: indicator.plotOutputs.first()

    /** "RSI 14", "MACD 12, 26, 9", "MACD 12, 26, 9 · hist" when another output than the first is shown. */
    val title: String
        get() = studyTitle(indicator, params) + if (shownOutput != indicator.plotOutputs.first()) " · $shownOutput" else ""

    /** The table header: the name and a single parameter ("RSI 14", "EMA 20"), else just the name ("MACD"). */
    val shortTitle: String
        get() {
            val ind = indicator
            val base = if (ind.params.size == 1) {
                val spec = ind.params[0]
                "${ind.displayName} ${formatParam(spec, ind.resolve(params)[spec.name])}"
            } else {
                ind.displayName
            }
            return if (shownOutput != ind.plotOutputs.first()) "$base $shownOutput" else base
        }

    /** Signed oscillators (a zero line, like MACD or ROC) show their sign with colour and a triangle. */
    val signed: Boolean get() = 0.0 in indicator.levels
}

/** How a filter compares a value. [Outside] and [Between] use both bounds, the others only the first. */
enum class FilterOp(val label: String) {
    Above("above"),
    Below("below"),
    Outside("outside"),
    Between("between"),
    ;

    val twoBounds: Boolean get() = this == Outside || this == Between

    /** The chip's tooltip (#300). */
    val tip: String get() = when (this) {
        Above -> "Passes when the value is above the number."
        Below -> "Passes when the value is below the number."
        Outside -> "Passes when the value is below the low or above the high, such as RSI outside 30 to 70."
        Between -> "Passes when the value is between the low and the high."
    }
}

/**
 * A condition on one column's [output]: "RSI 14 outside 30–70". All enabled filters must hold for a symbol to
 * show in the table and to raise signals; a filter that starts holding raises a threshold signal itself.
 */
data class ScanFilter(
    val key: Long,
    val column: Long,
    val output: String,
    val op: FilterOp,
    val low: Double,
    val high: Double = low,
    val enabled: Boolean = true,
) {
    /** False for a missing value (NaN), so a symbol still warming up never matches. */
    fun matches(value: Double): Boolean = when {
        value.isNaN() -> false
        op == FilterOp.Above -> value > low
        op == FilterOp.Below -> value < low
        op == FilterOp.Outside -> value < low || value > high
        else -> value in low..high
    }

    fun title(columns: List<ScanColumn>): String {
        val col = columns.firstOrNull { it.key == column }
        val name = when {
            col == null -> "Removed column"
            output == col.shownOutput -> studyTitle(col.indicator, col.params)
            else -> "${studyTitle(col.indicator, col.params)} · $output"
        }
        val bounds = if (op.twoBounds) "${formatBound(low)}–${formatBound(high)}" else formatBound(low)
        return "$name ${op.label} $bounds"
    }
}

/** 30 for 30.0, 0.5 for 0.5. */
fun formatBound(value: Double): String = if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString()

/** How often the scan polls, in minutes (mockup C's "Interval"). */
val SCAN_INTERVALS = listOf(1, 5, 15)

/**
 * What the scanner watches (mockup "Scanner" C): the watchlists that are switched on ([sources], by name), the
 * indicator [columns], the [filters], the candle [timeframe] and the poll interval.
 */
const val INDEX_PREFIX = "index:"

data class ScanSetup(
    val sources: List<String> = listOf("Main"),
    val columns: List<ScanColumn> = listOf(ScanColumn(1, "rsi"), ScanColumn(2, "macd")),
    val filters: List<ScanFilter> = emptyList(),
    val timeframe: Timeframe = Timeframe.H1,
    val intervalMinutes: Int = SCAN_INTERVALS.first(),
) {
    private val nextKey: Long get() = ((columns.map { it.key } + filters.map { it.key }).maxOrNull() ?: 0L) + 1

    /** The switched-on watchlists that still exist. */
    fun activeLists(watchlists: Watchlists) = watchlists.lists.filter { it.name in sources }

    /** The switched-on market indices (desktop #111's Indices tab), kept in [sources] as "index:<id>". */
    val activeIndices: List<io.github.damarxrider.tradebot.screener.Universe>
        get() = io.github.damarxrider.tradebot.screener.IndexUniverses.filter { "$INDEX_PREFIX${it.id}" in sources }

    /** Every symbol of the switched-on watchlists and indices, once each, in order. */
    fun symbols(watchlists: Watchlists): List<String> = (activeLists(watchlists).flatMap { it.symbols } + activeIndices.flatMap { it.symbols }).distinct()

    /** How many sources are on (watchlists and indices). */
    fun sourceCount(watchlists: Watchlists): Int = activeLists(watchlists).size + activeIndices.size

    fun toggleSource(name: String): ScanSetup = copy(sources = if (name in sources) sources - name else sources + name)

    fun addColumn(indicatorId: String): ScanSetup = copy(columns = columns + ScanColumn(nextKey, indicatorId))

    fun updateColumn(key: Long, params: Map<String, Double>, output: String?): ScanSetup = copy(
        columns = columns.map {
            if (it.key != key) it else it.copy(params = nonDefault(it.indicator, params), output = output)
        },
    )

    /** Removes the column and the filters on it. */
    fun removeColumn(key: Long): ScanSetup =
        copy(columns = columns.filterNot { it.key == key }, filters = filters.filterNot { it.column == key })

    /** Adds [filter] under a fresh key, or replaces the filter with its key. */
    fun putFilter(filter: ScanFilter): ScanSetup =
        if (filters.any { it.key == filter.key }) {
            copy(filters = filters.map { if (it.key == filter.key) filter else it })
        } else {
            copy(filters = filters + filter.copy(key = nextKey))
        }

    fun removeFilter(key: Long): ScanSetup = copy(filters = filters.filterNot { it.key == key })

    fun toggleFilter(key: Long): ScanSetup = copy(filters = filters.map { if (it.key == key) it.copy(enabled = !it.enabled) else it })

    /** Why the scan can't start, or null when it can. */
    fun problem(watchlists: Watchlists): String? = when {
        symbols(watchlists).isEmpty() -> "Switch on a watchlist or an index"
        columns.isEmpty() -> "Add an indicator column"
        else -> null
    }

    fun toJson(): String = buildJsonObject {
        put("sources", buildJsonArray { sources.forEach { add(JsonPrimitive(it)) } })
        put("columns", buildJsonArray {
            columns.forEach { c ->
                add(buildJsonObject {
                    put("key", c.key)
                    put("indicator", c.indicatorId)
                    put("params", buildJsonObject { c.params.forEach { (k, v) -> put(k, v) } })
                    c.output?.let { put("output", it) }
                })
            }
        })
        put("filters", buildJsonArray {
            filters.forEach { f ->
                add(buildJsonObject {
                    put("key", f.key)
                    put("column", f.column)
                    put("output", f.output)
                    put("op", f.op.name)
                    put("low", f.low)
                    put("high", f.high)
                    put("enabled", f.enabled)
                })
            }
        })
        put("timeframe", timeframe.name)
        put("interval", intervalMinutes)
    }.toString()

    companion object {
        /**
         * Reads [toJson]'s output. Unknown indicators, outputs and parameters are dropped (an indicator may be
         * renamed between versions); anything unreadable gives null, so the caller falls back to the default.
         */
        fun fromJson(text: String): ScanSetup? = try {
            val root = Json.parseToJsonElement(text).jsonObject
            val sources = (root["sources"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
            val columns = (root["columns"] as? JsonArray).orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val key = (o["key"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
                val ind = (o["indicator"] as? JsonPrimitive)?.content?.let(Indicators::find)
                    ?.takeIf { it in scanIndicators } ?: return@mapNotNull null
                val names = ind.params.map { it.name }.toSet()
                val params = (o["params"] as? JsonObject).orEmpty()
                    .mapNotNull { (k, v) -> (v as? JsonPrimitive)?.doubleOrNull?.takeIf { k in names }?.let { k to it } }.toMap()
                val safe = try {
                    ind.resolve(params); params
                } catch (e: IllegalArgumentException) {
                    emptyMap()
                }
                val output = (o["output"] as? JsonPrimitive)?.content?.takeIf { it in ind.outputs }
                ScanColumn(key, ind.id, safe, output)
            }
            val filters = (root["filters"] as? JsonArray).orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                fun p(k: String) = o[k] as? JsonPrimitive
                val column = columns.firstOrNull { it.key == p("column")?.longOrNull } ?: return@mapNotNull null
                val output = p("output")?.content?.takeIf { it in column.indicator.outputs } ?: return@mapNotNull null
                val low = p("low")?.doubleOrNull?.takeIf { it.isFinite() } ?: return@mapNotNull null
                ScanFilter(
                    key = p("key")?.longOrNull ?: return@mapNotNull null,
                    column = column.key,
                    output = output,
                    op = FilterOp.entries.firstOrNull { it.name == p("op")?.content } ?: return@mapNotNull null,
                    low = low,
                    high = p("high")?.doubleOrNull?.takeIf { it.isFinite() } ?: low,
                    enabled = p("enabled")?.booleanOrNull ?: true,
                )
            }
            ScanSetup(
                sources = sources,
                columns = columns,
                filters = filters,
                timeframe = Timeframe.entries.firstOrNull { it.name == (root["timeframe"] as? JsonPrimitive)?.content } ?: Timeframe.H1,
                intervalMinutes = (root["interval"] as? JsonPrimitive)?.intOrNull?.takeIf { it in SCAN_INTERVALS } ?: SCAN_INTERVALS.first(),
            )
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}
