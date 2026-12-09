// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset

/** The drawing tools of the rail (desktop: the chart's left icon rail; mockup "chart" B). */
enum class DrawTool(val label: String, val hint: String) {
    Trend("Trendline", "Drag from one point to the other"),
    Level("Level", "Tap a price"),
    Time("Time line", "Tap a point in time"),
    Zone("Zone", "Drag from one corner to the other"),
    Fib("Fibonacci", "Drag from the 0 to the 1 point"),
    Note("Note", "Tap where the note goes"),
    Measure("Measure", "Drag to read the change in price, percent and time"),
    ;

    val twoPoint: Boolean get() = this == Trend || this == Zone || this == Fib || this == Measure

    /** The rail button's tooltip (#300): what the drawing is for, then [hint]. */
    val tip: String get() = when (this) {
        Trend -> "A straight line between two points, such as along the lows of an uptrend."
        Level -> "A horizontal line at one price, such as support or resistance."
        Time -> "A vertical line at one moment, such as an earnings date."
        Zone -> "A shaded box over a price range and a stretch of time."
        Fib -> "Fibonacci retracement: lines at 23.6, 38.2, 50, 61.8 and 78.6 % of a move (and extensions to 161.8 %), where pullbacks often pause."
        Note -> "A short text pinned to a point on the chart."
        Measure -> "Shows the change in price, percent and time between two points."
    } + " $hint."
}

/**
 * The drawings of the charted symbol and how a finger edits them: with a [tool] chosen a drag (or a tap, for
 * one-point tools) makes a drawing; with none, a tap selects the drawing under it and a drag on a handle of the
 * selected one moves that point. Every change is saved at once ([store], the desktop's `chart.drawings`).
 */
class DrawingsState(private val store: DrawingStore) {
    /** The colour of new drawings: the theme's accent, set by the chart. */
    var defaultColor = "#5b5bd6"
    var key by mutableStateOf("")
        private set
    var items by mutableStateOf<List<Drawing>>(emptyList())
        private set

    /** The tool rail is shown. */
    var railOpen by mutableStateOf(false)
    var tool by mutableStateOf<DrawTool?>(null)
    /** Snap points to the candle's open, high, low or close; remembered (desktop `chart.magnet`). */
    var magnet by mutableStateOf(store.magnet())
        private set

    fun chooseMagnet(on: Boolean) {
        magnet = on
        store.saveMagnet(on)
    }
    var selected by mutableStateOf<Int?>(null)
        private set

    /** A drawing being made (drawn, not saved yet). */
    var draft by mutableStateOf<Drawing?>(null)
        private set

    /** Where a new note goes, while its text is asked for; or the note being edited ([editing]). */
    var notePending by mutableStateOf<DPoint?>(null)
        private set
    var editing by mutableStateOf<Int?>(null)
        private set

    private var dragHandle: Int? = null

    /** Shows [symbol]'s drawings (the old symbol's are already saved). */
    /** Reads the shown symbol's drawings again (a sync wrote them, #345). */
    fun reload() {
        if (key.isEmpty()) return
        items = store.load(key, defaultColor)
        selected = null
        draft = null
    }

    fun show(symbol: String) {
        if (symbol == key) return
        key = symbol
        items = store.load(symbol, defaultColor)
        selected = null
        draft = null
    }

    private fun commit(list: List<Drawing>) {
        items = list
        store.save(key, list)
    }

    fun chooseTool(t: DrawTool?) {
        tool = t
        selected = null
    }

    /** Whether a finger going down at [at] starts a drawing gesture (else the chart pans or the tap selects). */
    fun claims(at: Offset, proj: Projection, radius: Float): Boolean =
        tool != null || handleAt(at, proj, radius) != null

    private fun handleAt(at: Offset, proj: Projection, radius: Float): Int? {
        val d = selected?.let { items.getOrNull(it) } ?: return null
        return d.handles.indices.minByOrNull { (proj.handle(d, it) - at).getDistance() }
            ?.takeIf { (proj.handle(d, it) - at).getDistance() <= radius * 1.5f }
    }

    fun press(at: Offset, point: DPoint, proj: Projection, radius: Float) {
        val t = tool
        if (t == null) {
            dragHandle = handleAt(at, proj, radius)
            return
        }
        val c = defaultColor
        draft = when (t) {
            DrawTool.Trend -> Drawing.Trend(point, point, c)
            DrawTool.Zone -> Drawing.Zone(point, point, c)
            DrawTool.Fib -> Drawing.Fib(point, point, c)
            DrawTool.Measure -> Drawing.Measure(point, point, c)
            DrawTool.Level -> Drawing.Level(point.price, c, point.time)
            DrawTool.Time -> Drawing.TimeLine(point.time, c, point.price)
            DrawTool.Note -> null
        }
        if (t == DrawTool.Note) notePending = point
    }

    fun drag(point: DPoint) {
        val h = dragHandle
        val s = selected
        if (h != null && s != null) {
            items = items.toMutableList().also { it[s] = it[s].moved(h, point) }
            return
        }
        draft = when (val d = draft) {
            null -> null
            is Drawing.Level, is Drawing.TimeLine -> d.moved(0, point)
            else -> d.moved(1, point)
        }
    }

    /** The finger lifted: a two-point drawing needs some length ([minPixels]) to count. */
    fun release(proj: Projection, minPixels: Float) {
        if (dragHandle != null) {
            dragHandle = null
            store.save(key, items)
            return
        }
        val d = draft ?: return
        draft = null
        val long = d.handles.size < 2 || (proj.toPx(d.handles[0]) - proj.toPx(d.handles[1])).getDistance() >= minPixels
        if (long) {
            commit(items + d)
            selected = items.lastIndex
        }
        tool = null // one drawing per pick, as TradingView's phone app does; tap the tool again for another
    }

    fun cancel() {
        draft = null
        dragHandle = null
    }

    /** A tap without a tool: select the topmost drawing under it, or nothing. */
    fun tap(at: Offset, proj: Projection, radius: Float, noteSize: (Drawing.Note) -> Offset) {
        selected = items.indices.reversed().firstOrNull { hits(items[it], at, radius, proj, noteSize) }
    }

    fun deselect() {
        selected = null
    }

    fun recolor(color: String) {
        val s = selected ?: return
        commit(items.toMutableList().also { it[s] = it[s].recolored(color) })
    }

    fun delete() {
        val s = selected ?: return
        selected = null
        commit(items.filterIndexed { i, _ -> i != s })
    }

    fun clear() {
        selected = null
        commit(emptyList())
    }

    fun editNote() {
        val s = selected ?: return
        if (items[s] is Drawing.Note) editing = s
    }

    /** The note dialog closed with [text] (null: cancelled). */
    fun finishNote(text: String?) {
        val t = text?.trim()?.takeIf { it.isNotEmpty() }
        val e = editing
        val at = notePending
        editing = null
        notePending = null
        if (t == null) return
        if (e != null) {
            val n = items.getOrNull(e) as? Drawing.Note ?: return
            commit(items.toMutableList().also { it[e] = n.copy(text = t) })
        } else if (at != null) {
            commit(items + Drawing.Note(at, t, defaultColor))
            selected = items.lastIndex
        }
    }

    /** "2 trend lines, 1 Fibonacci": what is drawn, for the "On this chart" list. */
    fun summary(): String {
        val names = mapOf(
            Drawing.Trend::class to ("trend line" to "trend lines"),
            Drawing.Level::class to ("level" to "levels"),
            Drawing.TimeLine::class to ("time line" to "time lines"),
            Drawing.Zone::class to ("zone" to "zones"),
            Drawing.Fib::class to ("Fibonacci" to "Fibonacci"),
            Drawing.Measure::class to ("measure" to "measures"),
            Drawing.Note::class to ("note" to "notes"),
        )
        return items.groupingBy { it::class }.eachCount().entries.joinToString { (k, n) ->
            val (one, many) = names.getValue(k)
            "$n ${if (n == 1) one else many}"
        }
    }
}
