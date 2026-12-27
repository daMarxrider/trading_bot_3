// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.heatmap

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.MarketDataException
import kotlin.math.abs

/** What the page shows. A choice its kind doesn't have (a country for coins) falls back to the first one. */
data class HeatView(val kind: HeatKind = HeatKind.Stocks, val show: String = "world", val colour: String = "1d", val size: HeatSize = HeatSize.Cap) {
    /** The change in percent that gets the full colour. */
    val full: Int get() = (FULL[colour] ?: 3) * if (kind == HeatKind.Coins) 2 else 1
    val showLabel: String get() = if (kind == HeatKind.Stocks) SHOWS.getValue(show) else kind.label
    val sizeLabel: String get() = if (size == HeatSize.Cap && kind == HeatKind.Etfs) "Fund size" else size.label

    fun measure(t: HeatTile): Double = when (size) {
        HeatSize.Cap -> t.cap
        HeatSize.Volume -> t.volume
        HeatSize.Money -> t.money
        HeatSize.Same -> 1.0
    }?.takeIf { it > 0 } ?: 0.0

    fun valid(): HeatView = copy(show = if (kind == HeatKind.Stocks && show in SHOWS) show else "world", colour = if (colour in colours(kind)) colour else "1d")

    fun write() = "${kind.name}|$show|$colour|${size.name}"

    companion object {
        fun read(text: String?): HeatView {
            val (kind, show, colour, size) = text?.split('|')?.takeIf { it.size == 4 } ?: return HeatView()
            return HeatView(HeatKind.entries.firstOrNull { it.name == kind } ?: HeatKind.Stocks, show, colour, HeatSize.entries.firstOrNull { it.name == size } ?: HeatSize.Cap).valid()
        }
    }
}

/** A sector or kind of ETF on the first screen; [most]: the one that moved it most, by change times value. */
data class HeatGroup(val key: String, val label: String, val size: Double, val change: Double?, val most: HeatTile?)

/** What the Heat map page (#452) shows; the last figures are there at once. */
class HeatState(private val client: HeatClient, private val store: KeyValueStore, private val now: () -> Long) {
    var view by mutableStateOf(HeatView.read(store.get(KEY_VIEW)))
        private set

    /** The open sector (a key of [groups]), null for all of them. */
    var open by mutableStateOf<String?>(null)
        private set
    var marked by mutableStateOf<String?>(null)
        private set
    var bySize by mutableStateOf(store.get(KEY_ORDER) == "size")
        private set
    var heat by mutableStateOf<Heat?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set

    /** Changes over a week and longer, by symbol; they are loaded when chosen. */
    var changes by mutableStateOf<Map<String, Map<String, Double?>>>(emptyMap())
        private set
    var loadingChanges by mutableStateOf(false)
        private set
    var changesFailed by mutableStateOf(false)
        private set

    /** The world's sectors for the Start page, and when their figures are from; empty until this page was used once. */
    var sectors by mutableStateOf<List<HeatSector>>(emptyList())
        private set
    var sectorsAt by mutableStateOf(0L)
        private set
    private var turn = 0
    private var changeTurn = 0
    private var tried = 0L

    // -- choices ----------------------------------------------------------------------------------------------------
    fun choose(kind: HeatKind = view.kind, show: String = view.show, colour: String = view.colour, size: HeatSize = view.size) {
        val before = view
        val next = HeatView(kind, show, colour, size).valid()
        if (next == before) return
        view = next
        store.put(KEY_VIEW, next.write())
        changesFailed = false
        if (next.kind != before.kind || next.show != before.show) {
            turn++ // an answer still on its way is for the earlier choice
            heat = null
            loading = false
            error = ""
            tried = 0
            marked = null
            if (next.kind != before.kind) open = null
        }
    }

    fun openGroup(key: String?) {
        open = key?.takeIf { it in groups(view.kind) || it.isEmpty() }
        marked = null
    }

    /** From the Start page: the world's [sector]. */
    fun showWorld(sector: String?) {
        choose(kind = HeatKind.Stocks, show = "world")
        openGroup(sector)
    }

    /** Marks a company, or takes the mark away when it has it. */
    fun mark(symbol: String) {
        marked = if (marked == symbol) null else symbol
    }

    fun order(size: Boolean) {
        bySize = size
        store.put(KEY_ORDER, if (size) "size" else "change")
    }

    // -- loading ----------------------------------------------------------------------------------------------------
    /** New figures when the shown ones are old: the kept ones first. [retry]: the user asks, so without waiting after a failure. */
    suspend fun refresh(retry: Boolean = false) {
        if (loading) return
        val mine = ++turn
        val v = view
        loading = true
        var unfinished = false
        try {
            if (heat == null) client.kept(v.kind, v.show)?.let { if (mine == turn) show(v, it) }
            if (mine != turn || heat?.let { now() - it.stamp < REFRESH_MS } == true || !retry && now() - tried < RETRY_MS) return
            tried = now()
            val first = heat == null
            val new = client.load(v.kind, v.show) { part ->
                if (first && mine == turn) {
                    heat = part
                    unfinished = true
                }
            }
            if (mine == turn) {
                unfinished = false
                show(v, new)
                error = ""
            }
        } catch (e: MarketDataException) {
            if (mine == turn) error = e.message ?: "no answer"
        } finally {
            if (mine == turn) {
                if (unfinished) heat = null // stopped half way: parts must not pass for the whole
                loading = false
            }
        }
    }

    private fun show(v: HeatView, h: Heat) {
        heat = h
        if (v.kind == HeatKind.Stocks && v.show == "world") tellSectors(h)
    }

    private fun tellSectors(h: Heat) {
        sectors = sectorsOf(h)
        sectorsAt = h.stamp
    }

    /** What the Start page shows, from the kept map: opening the app downloads nothing for it. */
    suspend fun readSectors() {
        if (sectors.isEmpty()) client.kept(HeatKind.Stocks, "world")?.let { if (sectors.isEmpty()) tellSectors(it) }
    }

    /** The changes over the chosen period, for what the page shows now. */
    suspend fun loadChanges() {
        val v = view
        val wanted = tiles().filter { v.colour !in it.figures }.map { it.symbol }
        if (v.colour !in PERIODS || wanted.isEmpty() || wanted.all { v.colour in changes[it].orEmpty() }) return
        val mine = ++changeTurn
        loadingChanges = true
        changesFailed = false
        try {
            val new = client.changes(wanted, v.colour)
            // a symbol without a history has no figure; asking again would not change that today
            changes = changes + new + wanted.filter { v.colour !in new[it].orEmpty() }.associateWith { new[it].orEmpty() + (v.colour to null) }
        } catch (_: MarketDataException) {
            if (mine == changeTurn) changesFailed = true
        } finally {
            if (mine == changeTurn) loadingChanges = false
        }
    }

    // -- showing ----------------------------------------------------------------------------------------------------
    fun figure(t: HeatTile): Double? = if (view.colour in t.figures) t.figures[view.colour] else changes[t.symbol]?.get(view.colour)

    /** Those of the open sector, else all. */
    fun tiles(): List<HeatTile> = heat?.tiles.orEmpty().filter { open == null || it.group == open }

    /** Whether the page shows sectors, not companies. */
    val overview: Boolean get() = open == null && groups(view.kind).isNotEmpty()

    /** The fields of the first screen, largest first; those of no kind last. */
    fun groupsShown(): List<HeatGroup> = heat?.tiles.orEmpty().groupBy { it.group }.map { (key, its) ->
        HeatGroup(key, groups(view.kind)[key] ?: "Other", its.sumOf { view.measure(it) }, mean(its, ::figure), its.filter { figure(it) != null }.maxByOrNull { pull(it) })
    }.filter { it.size > 0 }.sortedWith(compareBy({ it.key.isEmpty() }, { -it.size }))

    private fun pull(t: HeatTile): Double = abs(figure(t)!! - if (view.colour == RATIO) 1.0 else 0.0) * (t.cap ?: 0.0)

    /** The list's order; those without a figure come last. */
    fun ranked(): List<HeatTile> {
        val rank: (HeatTile) -> Double? = { t -> if (!bySize) figure(t) else if (view.size == HeatSize.Same) t.cap else view.measure(t).takeIf { it > 0 } }
        return tiles().sortedWith(compareBy({ rank(it) == null }, { -(rank(it) ?: 0.0) }, { it.name }))
    }

    /** "24 up, 13 down". */
    fun counts(): String {
        val its = tiles()
        if (view.colour == RATIO) return "${its.size} in all"
        val ways = its.map { direction(figure(it), view.colour) }
        return "${ways.count { it > 0 }} up, ${ways.count { it < 0 }} down"
    }

    /** "S&P 500, Technology": what is shown, for the page that takes it over. */
    fun title(): String = listOfNotNull(view.showLabel, open?.let { groups(view.kind)[it] ?: "Other" }).joinToString()

    /** What is shown, what is missing and how old it is. [time] writes a moment. */
    fun note(time: (Long) -> String): String {
        val h = heat ?: return ""
        val shown = tiles()
        val unsized = if (overview) 0 else shown.count { view.measure(it) <= 0 }
        return listOfNotNull(
            when {
                error.isNotEmpty() -> "These figures are from ${time(h.stamp)}: new ones can't be loaded."
                loading -> "Loading new figures."
                else -> "As of ${time(h.stamp)}."
            },
            when {
                loadingChanges -> "Loading the changes over ${COLOURS.getValue(view.colour).lowercase()}."
                changesFailed -> "The changes over ${COLOURS.getValue(view.colour).lowercase()} can't be loaded."
                shown.isNotEmpty() && shown.all { figure(it) == null } -> "There are no figures for this colour now."
                else -> null
            },
            h.caption.ifEmpty { null }?.let { "$it." }, h.note.ifEmpty { null },
            if (unsized > 0) "$unsized without a known size are only in the list." else null,
            "A strong colour is ${if (view.colour == RATIO) "three times the usual volume" else "a change of ${view.full}%"} or more. Prices can be delayed.",
        ).joinToString(" ")
    }

    companion object {
        const val KEY_VIEW = "heatmap.view"
        const val KEY_ORDER = "heatmap.order"

        /** How old the figures may get while the page is open. */
        const val REFRESH_MS = 15 * 60_000L
        private const val RETRY_MS = 2 * 60_000L
    }
}
