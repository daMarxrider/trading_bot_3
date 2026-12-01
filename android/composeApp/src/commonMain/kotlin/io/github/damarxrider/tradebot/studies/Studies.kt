// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.indicators.Indicator
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.indicators.ParamSpec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** The default line width (dp), as the chart drew every study before styles. */
const val DEFAULT_WIDTH = 1.4f

/** The dash choices besides solid (desktop `DASH_CHOICES`). */
val DASHES = listOf("dash", "dot")

/** Indicators offered by the search sheet: everything the chart draws (lines, pattern labels, bands, shades). */
val chartIndicators: List<Indicator> get() = Indicators.all.filter { it.drawable }

/**
 * One indicator on a chart. [key] tells two studies of the same indicator apart; [params] holds only values that
 * differ from the defaults; [color] indexes the theme's series colours.
 */
data class Study(
    val key: Long,
    val indicatorId: String,
    val params: Map<String, Double> = emptyMap(),
    val color: Int = 0,
    val visible: Boolean = true,
    /** Line width in dp (desktop style dialog #52: 0.5 to 8). */
    val width: Float = DEFAULT_WIDTH,
    /** null: solid; "dash" or "dot" (the desktop's dash choices). */
    val dash: String? = null,
) {
    val indicator: Indicator get() = Indicators[indicatorId]

    /** "SMA 20", "Bollinger 20, 2": the display name and the parameter values, as in the mockup's legend. */
    val title: String get() = studyTitle(indicator, params)
}

fun studyTitle(indicator: Indicator, params: Map<String, Double>): String {
    val values = indicator.resolve(params)
    val args = indicator.params.joinToString(", ") { formatParam(it, values[it.name]) }
    return if (args.isEmpty()) indicator.displayName else "${indicator.displayName} $args"
}

/** 20 for whole numbers, 2 for 2.0, 0.5 for halves; no exponent notation. */
fun formatParam(spec: ParamSpec, value: Double): String =
    if (spec.integer || value == value.toLong().toDouble()) value.toLong().toString() else value.toString()

/** A named parameter set of one indicator, saved on the phone so it can be added to any chart ("Mine"). */
data class Loadout(val name: String, val indicatorId: String, val params: Map<String, Double>, val color: Int)

/** The studies of one chart, in drawing order (overlays bottom-up, panes top-down). */
data class ChartStudies(val studies: List<Study> = emptyList()) {
    private val nextKey: Long get() = (studies.maxOfOrNull { it.key } ?: 0L) + 1

    /** The first series colour no study uses yet; all taken, they repeat in turn. */
    fun freeColor(): Int {
        val used = studies.map { it.color }.toSet()
        return (0 until SERIES_COLORS).firstOrNull { it !in used } ?: (studies.size % SERIES_COLORS)
    }

    /** Adds [indicatorId] with [params]; without a [color] it takes [freeColor]. */
    fun add(indicatorId: String, params: Map<String, Double> = emptyMap(), color: Int? = null): ChartStudies =
        copy(studies = studies + Study(nextKey, indicatorId, nonDefault(Indicators[indicatorId], params), color ?: freeColor()))

    fun update(key: Long, params: Map<String, Double>, color: Int): ChartStudies =
        edit(key) { it.copy(params = nonDefault(it.indicator, params), color = color) }

    /** Width and dash of a study's lines (desktop style dialog, #52). */
    fun restyle(key: Long, width: Float, dash: String?): ChartStudies =
        edit(key) { it.copy(width = width.coerceIn(0.5f, 8f), dash = dash?.takeIf { d -> d in DASHES }) }

    fun toggle(key: Long): ChartStudies = edit(key) { it.copy(visible = !it.visible) }

    fun remove(key: Long): ChartStudies = copy(studies = studies.filterNot { it.key == key })

    /** Moves the study at [from] to [to]; out-of-range indices leave the list as it is. */
    fun move(from: Int, to: Int): ChartStudies {
        if (from !in studies.indices || to !in studies.indices || from == to) return this
        return copy(studies = studies.toMutableList().apply { add(to, removeAt(from)) })
    }

    private fun edit(key: Long, change: (Study) -> Study) = copy(studies = studies.map { if (it.key == key) change(it) else it })

    fun toJson(): String = buildJsonArray {
        studies.forEach { s ->
            add(buildJsonObject {
                put("key", s.key)
                put("id", s.indicatorId)
                put("params", paramsJson(s.params))
                put("color", s.color)
                put("visible", s.visible)
                if (s.width != DEFAULT_WIDTH) put("width", s.width)
                s.dash?.let { put("dash", it) }
            })
        }
    }.toString()

    companion object {
        const val SERIES_COLORS = 6

        /**
         * Parses [toJson]'s output. Studies of indicators this version doesn't have, or with parameters it rejects,
         * are dropped; anything unreadable gives an empty chart rather than a crash at start-up.
         */
        fun fromJson(text: String): ChartStudies = try {
            val seen = mutableSetOf<Long>()
            ChartStudies(
                Json.parseToJsonElement(text).jsonArray.mapNotNull { element ->
                    val o = element as? JsonObject ?: return@mapNotNull null
                    val id = o.string("id") ?: return@mapNotNull null
                    val indicator = Indicators.find(id)?.takeIf { it.drawable } ?: return@mapNotNull null
                    val params = readParams(indicator, o["params"]) ?: return@mapNotNull null
                    val key = (o["key"] as? JsonPrimitive)?.longOrNull?.takeIf { seen.add(it) } ?: return@mapNotNull null
                    val color = ((o["color"] as? JsonPrimitive)?.intOrNull ?: 0).mod(SERIES_COLORS)
                    val width = (o["width"] as? JsonPrimitive)?.doubleOrNull?.toFloat()?.coerceIn(0.5f, 8f) ?: DEFAULT_WIDTH
                    val dash = o.string("dash")?.takeIf { it in DASHES }
                    Study(key, id, params, color, (o["visible"] as? JsonPrimitive)?.booleanOrNull ?: true, width, dash)
                },
            )
        } catch (e: SerializationException) {
            ChartStudies()
        } catch (e: IllegalArgumentException) { // valid JSON of another shape
            ChartStudies()
        }
    }
}

/** Keeps only the values that differ from the defaults, so a later default change reaches saved studies. */
internal fun nonDefault(indicator: Indicator, params: Map<String, Double>): Map<String, Double> {
    val resolved = indicator.resolve(params).asMap()
    return indicator.params.filter { resolved[it.name] != it.default }.associate { it.name to resolved.getValue(it.name) }
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun paramsJson(params: Map<String, Double>) = buildJsonObject { params.forEach { (k, v) -> put(k, v) } }

/** The saved parameters of [indicator], or null if one is unknown, not a number or no longer valid. */
private fun readParams(indicator: Indicator, element: JsonElement?): Map<String, Double>? {
    val o = element as? JsonObject ?: return emptyMap()
    val params = o.mapValues { (it.value as? JsonPrimitive)?.doubleOrNull ?: return null }
    return try {
        nonDefault(indicator, params)
    } catch (e: IllegalArgumentException) {
        null
    }
}

/**
 * Where studies, the signal, layouts and loadouts live. The studies belong to the chart, not to a symbol: switching
 * symbol keeps them, as on the desktop (#284, #286). Before that they were kept per symbol ([legacy]), which the
 * first start migrates from.
 */
class StudyStore(private val store: KeyValueStore) {
    /** The chart's studies, or null when none were saved since they became the chart's. */
    fun loadChart(): ChartStudies? = store.get(KEY_CHART)?.let(ChartStudies::fromJson)

    fun saveChart(studies: ChartStudies) = store.put(KEY_CHART, studies.toJson())

    /** The studies an older version kept for [symbol]. */
    fun legacy(symbol: String): ChartStudies = store.get(chartKey(symbol))?.let(ChartStudies::fromJson) ?: ChartStudies()

    fun signal(): SignalSpec? = validSignal(readSignalText(store.get(KEY_SIGNAL)))

    fun saveSignal(spec: SignalSpec?) = if (spec == null) store.remove(KEY_SIGNAL) else store.put(KEY_SIGNAL, signalJson(spec).toString())

    fun layouts(): List<Pair<String, Layout>> = readLayouts(store.get(KEY_LAYOUTS))

    fun saveLayouts(layouts: List<Pair<String, Layout>>) = store.put(KEY_LAYOUTS, layoutsJson(layouts))

    fun loadouts(): List<Loadout> {
        val text = store.get(KEY_LOADOUTS) ?: return emptyList()
        return try {
            Json.parseToJsonElement(text).jsonArray.mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                val name = o.string("name")?.ifBlank { null } ?: return@mapNotNull null
                val id = o.string("id") ?: return@mapNotNull null
                val indicator = Indicators.find(id)?.takeIf { it.drawable } ?: return@mapNotNull null
                val params = readParams(indicator, o["params"]) ?: return@mapNotNull null
                Loadout(name, id, params, ((o["color"] as? JsonPrimitive)?.intOrNull ?: 0).mod(ChartStudies.SERIES_COLORS))
            }.distinctBy { it.name }
        } catch (e: SerializationException) {
            emptyList()
        } catch (e: IllegalArgumentException) {
            emptyList()
        }
    }

    fun saveLoadouts(loadouts: List<Loadout>) = store.put(KEY_LOADOUTS, loadoutsJson(loadouts))

    private fun loadoutsJson(loadouts: List<Loadout>): String = JsonArray(
        loadouts.map { l ->
            buildJsonObject {
                put("name", l.name)
                put("id", l.indicatorId)
                put("params", paramsJson(l.params))
                put("color", l.color)
            }
        },
    ).toString()

    companion object {
        const val KEY_LOADOUTS = "studies.loadouts"
        const val KEY_CHART = "studies.chart"
        const val KEY_SIGNAL = "studies.signal"
        const val KEY_LAYOUTS = "studies.layouts"
        fun chartKey(chart: String) = "studies.chart.$chart"
    }
}

/** [loadouts] with [loadout] added, replacing one of the same name in place. */
fun withLoadout(loadouts: List<Loadout>, loadout: Loadout): List<Loadout> {
    val at = loadouts.indexOfFirst { it.name == loadout.name }
    return if (at < 0) loadouts + loadout else loadouts.toMutableList().apply { set(at, loadout) }
}
