// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import androidx.compose.ui.geometry.Offset
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong

/** A point of a drawing: a time (epoch milliseconds) and a price, so drawings survive zoom, timeframe and scale. */
data class DPoint(val time: Long, val price: Double)

/**
 * Chart drawings (desktop #160, gui/drawings.py): trendline, level, zone, Fibonacci, time line, note and price
 * measure. [color] is "#rrggbb". They are stored per symbol in the desktop's format, see [toJson].
 */
sealed class Drawing {
    abstract val color: String
    abstract fun recolored(color: String): Drawing

    /** The points a finger can drag when the drawing is selected. */
    abstract val handles: List<DPoint>
    abstract fun moved(handle: Int, to: DPoint): Drawing

    data class Trend(val a: DPoint, val b: DPoint, override val color: String) : Drawing() {
        override fun recolored(color: String) = copy(color = color)
        override val handles get() = listOf(a, b)
        override fun moved(handle: Int, to: DPoint) = if (handle == 0) copy(a = to) else copy(b = to)
    }

    data class Level(val price: Double, override val color: String, val time: Long = 0) : Drawing() {
        override fun recolored(color: String) = copy(color = color)
        override val handles get() = listOf(DPoint(time, price))
        override fun moved(handle: Int, to: DPoint) = copy(price = to.price, time = to.time)
    }

    /** A vertical line at [time]; [price] only places its handle. */
    data class TimeLine(val time: Long, override val color: String, val price: Double = Double.NaN) : Drawing() {
        override fun recolored(color: String) = copy(color = color)
        override val handles get() = listOf(DPoint(time, price))
        override fun moved(handle: Int, to: DPoint) = copy(time = to.time, price = to.price)
    }

    /** A rectangle between two corners. */
    data class Zone(val a: DPoint, val b: DPoint, override val color: String) : Drawing() {
        override fun recolored(color: String) = copy(color = color)
        override val handles get() = listOf(a, b)
        override fun moved(handle: Int, to: DPoint) = if (handle == 0) copy(a = to) else copy(b = to)
    }

    /** Retracement / extension levels from [a]'s price (0) to [b]'s (1) and beyond, see [FIB_LEVELS]. */
    data class Fib(val a: DPoint, val b: DPoint, override val color: String) : Drawing() {
        override fun recolored(color: String) = copy(color = color)
        override val handles get() = listOf(a, b)
        override fun moved(handle: Int, to: DPoint) = if (handle == 0) copy(a = to) else copy(b = to)

        /** (ratio, price) of every level. */
        val levels: List<Pair<Double, Double>> get() = FIB_LEVELS.map { r -> r to a.price + (b.price - a.price) * r }
    }

    /** Price and percent change between two points, and the time between them. */
    data class Measure(val a: DPoint, val b: DPoint, override val color: String) : Drawing() {
        override fun recolored(color: String) = copy(color = color)
        override val handles get() = listOf(a, b)
        override fun moved(handle: Int, to: DPoint) = if (handle == 0) copy(a = to) else copy(b = to)
    }

    data class Note(val at: DPoint, val text: String, override val color: String) : Drawing() {
        override fun recolored(color: String) = copy(color = color)
        override val handles get() = listOf(at)
        override fun moved(handle: Int, to: DPoint) = copy(at = to)
    }

    /** The desktop's spec dict: times in epoch seconds, prices as prices. */
    fun toJson(): JsonObject = buildJsonObject {
        fun pts(vararg p: DPoint) = buildJsonArray { p.forEach { add(buildJsonArray { add(JsonPrimitive(it.time / 1000.0)); add(JsonPrimitive(it.price)) }) } }
        when (val d = this@Drawing) {
            is Trend -> { put("kind", "trend"); put("points", pts(d.a, d.b)) }
            is Fib -> { put("kind", "fib"); put("points", pts(d.a, d.b)) }
            is Measure -> { put("kind", "measure"); put("points", pts(d.a, d.b)) }
            is Level -> { put("kind", "hline"); put("price", d.price) }
            is TimeLine -> { put("kind", "vline"); put("x", d.time / 1000.0) }
            is Zone -> { put("kind", "rect"); put("x0", d.a.time / 1000.0); put("x1", d.b.time / 1000.0); put("p0", d.a.price); put("p1", d.b.price) }
            is Note -> { put("kind", "text"); put("x", d.at.time / 1000.0); put("price", d.at.price); put("text", d.text) }
        }
        put("color", color)
    }

    companion object {
        /** A drawing from the desktop's spec dict, or null for an unknown or broken one (it never stops the others). */
        fun fromJson(e: JsonElement, fallbackColor: String): Drawing? = runCatching {
            val o = e.jsonObject
            val color = o["color"]?.jsonPrimitive?.content ?: fallbackColor
            fun ms(key: String) = (o.getValue(key).jsonPrimitive.double * 1000).roundToLong()
            fun num(key: String) = o.getValue(key).jsonPrimitive.double
            fun points(): Pair<DPoint, DPoint> {
                val (p, q) = o.getValue("points").jsonArray.map { it.jsonArray }
                fun pt(a: JsonArray) = DPoint((a[0].jsonPrimitive.double * 1000).roundToLong(), a[1].jsonPrimitive.double)
                return pt(p) to pt(q)
            }
            when (o.getValue("kind").jsonPrimitive.content) {
                "trend" -> points().let { (a, b) -> Trend(a, b, color) }
                "fib" -> points().let { (a, b) -> Fib(a, b, color) }
                "measure" -> points().let { (a, b) -> Measure(a, b, color) }
                "hline" -> Level(num("price"), color)
                "vline" -> TimeLine(ms("x"), color)
                "rect" -> Zone(DPoint(ms("x0"), num("p0")), DPoint(ms("x1"), num("p1")), color)
                "text" -> Note(DPoint(ms("x"), num("price")), o.getValue("text").jsonPrimitive.content, color)
                else -> null
            }
        }.getOrNull()
    }
}

/** Retracement and extension ratios, as on desktop. */
val FIB_LEVELS = listOf(0.0, 0.236, 0.382, 0.5, 0.618, 0.786, 1.0, 1.272, 1.618)

/**
 * Drawings per symbol under `chart.drawings` (a JSON object symbol → list of specs), the desktop's key and format.
 * They come back with the symbol on any timeframe.
 */
class DrawingStore(private val store: KeyValueStore) {
    private fun all(): JsonObject =
        store.get(KEY)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: JsonObject(emptyMap())

    fun magnet(): Boolean = store.get(KEY_MAGNET) == "1"

    fun saveMagnet(on: Boolean) = store.put(KEY_MAGNET, if (on) "1" else "0")

    fun load(symbol: String, fallbackColor: String): List<Drawing> =
        (all()[symbol] as? JsonArray)?.mapNotNull { Drawing.fromJson(it, fallbackColor) }.orEmpty()

    fun save(symbol: String, drawings: List<Drawing>) {
        val map = all().toMutableMap()
        if (drawings.isEmpty()) map.remove(symbol) else map[symbol] = JsonArray(drawings.map { it.toJson() })
        store.put(KEY, JsonObject(map).toString())
    }

    companion object {
        const val KEY = "chart.drawings"
        const val KEY_MAGNET = "chart.magnet"
    }
}

/**
 * Times to the chart's index space and back. Candle i spans [i, i + 1), so its time sits at i + 0.5; between candles
 * the position is interpolated, before the first and after the last it runs on at [step] per candle (drawings can
 * reach into the empty space right of the newest candle).
 */
class TimeAxis(private val times: LongArray, private val step: Long) {
    fun position(time: Long): Float {
        if (times.isEmpty()) return 0f
        if (time <= times[0]) return 0.5f - (times[0] - time).toFloat() / step
        val last = times.size - 1
        if (time >= times[last]) return last + 0.5f + (time - times[last]).toFloat() / step
        var lo = 0
        var hi = last
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (times[mid] <= time) lo = mid else hi = mid
        }
        return lo + 0.5f + (time - times[lo]).toFloat() / (times[hi] - times[lo])
    }

    fun time(position: Float): Long {
        if (times.isEmpty()) return 0
        val p = position - 0.5f
        val last = times.size - 1
        if (p <= 0f) return times[0] + (p.toDouble() * step).roundToLong()
        if (p >= last) return times[last] + ((p - last).toDouble() * step).roundToLong()
        val i = p.toInt()
        return times[i] + ((p - i).toDouble() * (times[i + 1] - times[i])).roundToLong()
    }

    companion object {
        fun of(candles: List<Candle>, fallbackStep: Long): TimeAxis {
            val times = LongArray(candles.size) { candles[it].time }
            val gaps = times.toList().zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
            return TimeAxis(times, gaps.getOrNull(gaps.size / 2) ?: fallbackStep)
        }
    }
}

/** Pixels of a point and back, for one frame of the chart; [handle] is where a drawing's handle i is drawn. */
class Projection(
    val toPx: (DPoint) -> Offset,
    val toPoint: (Offset) -> DPoint,
    val priceY: (Double) -> Float,
    val timeX: (Long) -> Float,
    val handle: (Drawing, Int) -> Offset = { d, i -> toPx(d.handles[i]) },
)

private fun distanceToSegment(p: Offset, a: Offset, b: Offset): Float {
    val ab = b - a
    val len2 = ab.x * ab.x + ab.y * ab.y
    if (len2 == 0f) return (p - a).getDistance()
    val t = (((p.x - a.x) * ab.x + (p.y - a.y) * ab.y) / len2).coerceIn(0f, 1f)
    return (p - Offset(a.x + t * ab.x, a.y + t * ab.y)).getDistance()
}

/** Whether [at] is within [radius] pixels of [d] as drawn; [noteSize] is the note box size in pixels. */
fun hits(d: Drawing, at: Offset, radius: Float, proj: Projection, noteSize: (Drawing.Note) -> Offset): Boolean = when (d) {
    is Drawing.Trend -> distanceToSegment(at, proj.toPx(d.a), proj.toPx(d.b)) <= radius
    is Drawing.Level -> abs(at.y - proj.priceY(d.price)) <= radius
    is Drawing.TimeLine -> abs(at.x - proj.timeX(d.time)) <= radius
    is Drawing.Zone -> {
        val a = proj.toPx(d.a)
        val b = proj.toPx(d.b)
        at.x in minOf(a.x, b.x) - radius..maxOf(a.x, b.x) + radius && at.y in minOf(a.y, b.y) - radius..maxOf(a.y, b.y) + radius
    }
    is Drawing.Fib -> {
        val x0 = minOf(proj.toPx(d.a).x, proj.toPx(d.b).x)
        val x1 = maxOf(proj.toPx(d.a).x, proj.toPx(d.b).x)
        distanceToSegment(at, proj.toPx(d.a), proj.toPx(d.b)) <= radius ||
            (at.x in x0 - radius..x1 + radius && d.levels.any { (_, p) -> abs(at.y - proj.priceY(p)) <= radius })
    }
    is Drawing.Measure -> {
        val a = proj.toPx(d.a)
        val b = proj.toPx(d.b)
        distanceToSegment(at, a, Offset(b.x, a.y)) <= radius || distanceToSegment(at, Offset(b.x, a.y), b) <= radius ||
            distanceToSegment(at, a, b) <= radius
    }
    is Drawing.Note -> {
        val a = proj.toPx(d.at)
        val size = noteSize(d)
        at.x in a.x - radius..a.x + size.x + radius && at.y in a.y - size.y - radius..a.y + radius
    }
}

/**
 * The open, high, low or close of the candle nearest [at] in x, if one is within [radius] pixels (the magnet,
 * desktop `snap_point`; the smallest pixel distance wins); null when none is.
 */
fun snapToCandle(at: Offset, candles: List<Candle>, candleAt: (Float) -> Int, centreX: (Int) -> Float, priceY: (Double) -> Float, radius: Float): Pair<Int, Double>? {
    if (candles.isEmpty()) return null
    val i = candleAt(at.x)
    val c = candles[i]
    val x = centreX(i)
    return listOf(c.open, c.high, c.low, c.close)
        .map { p -> p to hypot(x - at.x, priceY(p) - at.y) }
        .filter { (_, d) -> d.isFinite() && d <= radius }
        .minByOrNull { it.second }
        ?.let { (p, _) -> i to p }
}

/** "+1,234.5 (+2.10%) · 3d 4h": the measure's label, as on desktop. */
fun measureLabel(m: Drawing.Measure, formatPrice: (Double) -> String): String {
    val diff = m.b.price - m.a.price
    val pct = if (m.a.price != 0.0) (m.b.price / m.a.price - 1) * 100 else Double.NaN
    val secs = abs(m.b.time - m.a.time) / 1000
    val days = secs / 86_400
    val rest = secs % 86_400
    val span = if (days > 0) "${days}d ${rest / 3600}h" else "${rest / 3600}h ${rest % 3600 / 60}m"
    val sign = if (diff >= 0) "+" else "−"
    val pctText = if (pct.isFinite()) "${if (pct >= 0) "+" else "−"}${formatFixed(abs(pct), 2)}%" else "—"
    return "$sign${formatPrice(abs(diff))} ($pctText) · $span"
}
