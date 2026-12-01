// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import io.github.damarxrider.tradebot.backtest.Strategies
import io.github.damarxrider.tradebot.backtest.Strategy
import io.github.damarxrider.tradebot.indicators.Indicators
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/*
 * The chart's signal and its layouts (#284, #286), as on the desktop (src/tradebot/loadouts.py): a signal is a strategy
 * whose buy and sell points the chart marks; a layout is a named set of the indicators, the signal and the line style,
 * stored in the desktop's format ({"indicators": [{"name", "params"}], "signal": {"name", "params"} | null, "line"}).
 */

/** The chart's signal: a strategy by its desktop name, with the parameters that differ from its defaults. */
data class SignalSpec(val strategyId: String, val params: Map<String, Double> = emptyMap()) {
    val strategy: Strategy? get() = Strategies.find(strategyId)

    /** "sma_cross 10, 50": the name and the parameter values, as the desktop's legend shows them. */
    val title: String
        get() {
            val s = strategy ?: return strategyId
            val values = runCatching { s.resolve(params) }.getOrDefault(emptyMap())
            val args = s.params.joinToString(", ") { formatParam(it, values[it.name] ?: it.default) }
            return if (args.isEmpty()) s.id else "${s.id} $args"
        }
}

/** A saved set: the indicators (desktop name, parameters), the signal, and whether the price draws as a line. */
data class Layout(val indicators: List<Pair<String, Map<String, Double>>>, val signal: SignalSpec?, val line: Boolean)

/** The chart's setup as a layout (desktop `capture`): every study in its order, hidden ones too. */
fun captureLayout(studies: ChartStudies, signal: SignalSpec?, line: Boolean): Layout =
    Layout(studies.studies.map { it.indicatorId to it.params }, signal, line)

/**
 * A layout's studies, coloured from the palette in order (as the desktop restores a loadout), and the names this
 * version doesn't have, which are skipped (desktop `restore`).
 */
fun studiesOf(layout: Layout): Pair<ChartStudies, List<String>> {
    var studies = ChartStudies()
    val skipped = mutableListOf<String>()
    for ((id, params) in layout.indicators) {
        val indicator = Indicators.find(id)?.takeIf { it.drawable }
        if (indicator == null) {
            skipped += id
            continue
        }
        studies = runCatching { studies.add(id, params) }.getOrElse { skipped += id; studies }
    }
    return studies to skipped
}

/** The signal of a layout or the store, if this version has its strategy and accepts its parameters. */
fun validSignal(spec: SignalSpec?): SignalSpec? {
    val s = spec?.strategy ?: return null
    return runCatching { s.resolve(spec.params) }.map { spec }.getOrNull()
}

internal fun signalJson(spec: SignalSpec?): JsonElement = if (spec == null) JsonNull else buildJsonObject {
    put("name", spec.strategyId)
    put("params", buildJsonObject { spec.params.forEach { (k, v) -> put(k, v) } })
    put("members", JsonNull)
}

internal fun readSignal(e: JsonElement?): SignalSpec? {
    val o = e as? JsonObject ?: return null
    val name = (o["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val params = (o["params"] as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.doubleOrNull ?: return null }.orEmpty()
    return SignalSpec(name, params)
}

internal fun layoutJson(layout: Layout): JsonObject = buildJsonObject {
    put("indicators", buildJsonArray {
        layout.indicators.forEach { (id, params) ->
            add(buildJsonObject {
                put("name", id)
                put("params", buildJsonObject { params.forEach { (k, v) -> put(k, v) } })
            })
        }
    })
    put("signal", signalJson(layout.signal))
    put("line", layout.line)
}

internal fun readLayout(e: JsonElement?): Layout? {
    val o = e as? JsonObject ?: return null
    val indicators = (o["indicators"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { i ->
        val io = i as? JsonObject ?: return@mapNotNull null
        val name = (io["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
        val params = (io["params"] as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null }.orEmpty()
        name to params
    }.orEmpty()
    return Layout(indicators, readSignal(o["signal"]), (o["line"] as? JsonPrimitive)?.booleanOrNull ?: false)
}

/** Layouts as stored: a JSON object of name -> layout, in the order they were saved (desktop `LoadoutStore`). */
fun layoutsJson(layouts: List<Pair<String, Layout>>): String =
    buildJsonObject { layouts.forEach { (name, l) -> put(name, layoutJson(l)) } }.toString()

fun readLayouts(text: String?): List<Pair<String, Layout>> = if (text == null) emptyList() else try {
    Json.parseToJsonElement(text).jsonObject.mapNotNull { (name, e) -> readLayout(e)?.let { name to it } }
} catch (e: SerializationException) {
    emptyList()
} catch (e: IllegalArgumentException) {
    emptyList()
}

/** The signal as stored; null when there is none or the text is unreadable. */
fun readSignalText(text: String?): SignalSpec? = if (text == null) null else try {
    readSignal(Json.parseToJsonElement(text))
} catch (e: SerializationException) {
    null
}

/** Where the signal's position rises (true: a buy, marked ▲ under the candle) or falls (false: a sell, ▼ over it), as the desktop marks them. */
fun signalChanges(positions: DoubleArray): List<Pair<Int, Boolean>> =
    positions.indices.mapNotNull { i ->
        val prev = if (i > 0) positions[i - 1] else 0.0
        when {
            positions[i] > prev -> i to true
            positions[i] < prev -> i to false
            else -> null
        }
    }

/** The signal's state on candle [i] (desktop `_signal_line`): buy or sell where it changes, else long, short or flat. */
fun signalState(positions: DoubleArray, i: Int): String {
    if (i !in positions.indices) return ""
    val prev = if (i > 0) positions[i - 1] else 0.0
    return when {
        positions[i] > prev -> "buy"
        positions[i] < prev -> "sell"
        positions[i] > 0 -> "long"
        positions[i] < 0 -> "short"
        else -> "flat"
    }
}
