// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scanner

import io.github.damarxrider.tradebot.ui.BackgroundLoad
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import io.github.damarxrider.tradebot.theme.caps
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.chart.awaitForeground
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.FixedTabs
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.Triangle
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

private val SYMBOL_COL = 104.dp
private val VALUE_COL = 92.dp
private val CHANGE_COL = 80.dp

/**
 * The Scanner page (mockup "Scanner"): a thin live bar over two tabs, Signals (variant A's feed, newest hits on
 * top) and Table (variant B's matrix, sorted by any column). The bar's tune button opens the setup (variant C).
 * Scanning polls while this page is on screen and the app is in the foreground; tapping a symbol charts it.
 */
@Composable
fun ScannerPage(state: ScannerState, markets: MarketsState, onOpenSymbol: (String) -> Unit, modifier: Modifier = Modifier) {
    val setup = state.setup
    val symbols = setup.symbols(markets.watchlists)
    BackgroundLoad("scanner", state.running, setup, symbols) {
        if (!state.running || symbols.isEmpty()) return@BackgroundLoad
        while (true) {
            awaitForeground()
            state.scanOnce(symbols, nowMillis = { Clock.System.now().toEpochMilliseconds() }, gate = { awaitForeground() })
            markets.refreshQuotes(symbols)
            delay(setup.intervalMinutes.minutes)
        }
    }
    var tab by rememberSaveable { mutableStateOf(0) }
    Column(modifier) {
        LiveBar(state, sources = setup.sourceCount(markets.watchlists), symbols = symbols.size)
        FixedTabs(
            listOf("Signals", "Table"), tab, onSelect = { tab = it },
            tips = listOf(
                "Every cross, threshold and alert the scan found, newest on top, with the candle it fired on. Tap one to chart the symbol.",
                "One row per symbol with the current value of every column. Tap a header to sort by it.",
            ),
        )
        when (tab) {
            0 -> SignalList(state, onOpenSymbol, Modifier.weight(1f).fillMaxWidth())
            else -> ScanTable(state, markets, onOpenSymbol, Modifier.weight(1f).fillMaxWidth())
        }
    }
}

/** Variant A's bar: a dot, what the scan is doing and over how much, the setup button, and Stop / Start. */
@Composable
private fun LiveBar(state: ScannerState, sources: Int, symbols: Int) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = "${plural(sources, "list")} · ${plural(symbols, "symbol")}"
    val status = when {
        !state.running -> "Stopped · $scope"
        state.scanning -> "Scanning ${state.done}/${state.total} · $scope"
        state.skipped > 0 -> "Live · $scope · ${state.skipped} skipped"
        else -> "Live · $scope"
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (state.running) colors.up else colors.outline))
        Tip(
            "Live: the scan checks every symbol again at the interval set in the setup. Skipped symbols had no data this round.",
            Modifier.weight(1f).padding(start = 10.dp), "Status",
        ) {
            Text(status, color = colors.text, style = type.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TipIconButton(TbIcons.Settings, "Scan setup", "What to scan: sources, indicator columns, filters, candle size and how often.", { state.setupOpen = true })
        Tip(
            if (state.running) "Stops scanning. The signals found so far stay." else "Starts scanning. It runs while this page is on screen and the app is open.",
        ) {
            TextButton(
                onClick = { if (state.running) state.running = false else if (symbols > 0) state.running = true else state.setupOpen = true },
            ) {
                Text(if (state.running) "Stop" else "Start", color = colors.accent, style = type.tab)
            }
        }
    }
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
}

private fun plural(n: Int, word: String) = if (n == 1) "1 $word" else "$n ${word}s"

@Composable
private fun SignalList(state: ScannerState, onOpenSymbol: (String) -> Unit, modifier: Modifier) {
    val signals = state.feed.signals
    if (signals.isEmpty()) {
        Note(
            when {
                !state.running -> "Start the scan to watch your lists. Hits appear here, newest on top."
                state.setup.filters.any { it.enabled } -> "No signals yet. Symbols raise signals while they match the filters."
                else -> "No signals yet. They appear when a candle closes with a cross or a filter starts to hold."
            },
            modifier,
        )
        return
    }
    val timeStyle = if (state.setup.timeframe.intraday) TimeStyle.Clock else TimeStyle.Day
    LazyColumn(modifier) {
        items(signals, key = { it.id }) { signal ->
            SignalRow(signal, formatTime(signal.barTime + state.setup.timeframe.millis, timeStyle), onClick = { onOpenSymbol(signal.symbol) })
        }
    }
}

/** Mockup `.li.tall`: symbol over what fired, the badge over the candle's close time. */
@Composable
private fun SignalRow(signal: Signal, time: String, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .selectable(selected = false, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(signal.symbol, color = colors.text, style = type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(signal.text, color = colors.muted, style = type.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SignalBadge(signal.kind, signal.label)
            Text(time, color = colors.muted, style = type.label, maxLines = 1)
        }
    }
}

/** Mockup `.badge`: up and down tinted with a triangle, thresholds in warn, the rest in accent. */
@Composable
private fun SignalBadge(kind: SignalKind, label: String) {
    val colors = LocalTradebotColors.current
    val (fg, bg) = when (kind) {
        SignalKind.Up -> colors.up to colors.up.copy(alpha = 0.18f)
        SignalKind.Down -> colors.down to colors.down.copy(alpha = 0.18f)
        SignalKind.Threshold -> colors.warn to colors.warn.copy(alpha = 0.20f)
        SignalKind.Neutral -> colors.onAccentContainer to colors.accentContainer
    }
    Row(
        Modifier.height(22.dp).clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal = 8.dp)
            .widthIn(max = 120.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (kind == SignalKind.Up || kind == SignalKind.Down) Triangle(pointsUp = kind == SignalKind.Up, color = fg)
        Text(
            label,
            color = fg,
            style = LocalTradebotType.current.label.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Variant B: one row per symbol that matches the filters, the symbol column pinned while the value columns
 * scroll sideways together. Tapping a header sorts by it; again flips the direction.
 */
@Composable
private fun ScanTable(state: ScannerState, markets: MarketsState, onOpenSymbol: (String) -> Unit, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val columns = state.setup.columns
    var sort by remember { mutableStateOf<TableSort?>(null) }
    val shown = state.rows.filter { it.matches || it.error != null }
    if (state.rows.isEmpty()) {
        Note(if (state.running) "Loading the first candles…" else "Start the scan to fill the table.", modifier)
        return
    }
    val sorted = sortRows(shown, sort) { markets.quotes[it]?.changePercent ?: Double.NaN }
    val scroll = rememberScrollState()
    Column(modifier) {
        if (state.setup.filters.any { it.enabled }) {
            Text(
                "${state.rows.count { it.matches && it.error == null }} of ${state.rows.size} match the filters",
                Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                color = colors.muted,
                style = type.label,
            )
        }
        Row(Modifier.fillMaxWidth().background(if (colors.liquid) Color.Transparent else colors.bg)) {
            HeaderCell("Symbol", SortKey.Symbol, sort, SYMBOL_COL, TextAlign.Start, tip = "Tap to sort A to Z; tap a row to chart it.") { sort = sort.tap(it) }
            Row(Modifier.weight(1f).horizontalScroll(scroll)) {
                columns.forEach { col ->
                    HeaderCell(col.shortTitle, SortKey.Column(col.key), sort, VALUE_COL, TextAlign.End, tip = "${col.title}: ${col.indicator.description}, on the last closed candle. Tap to sort by it.") { sort = sort.tap(it) }
                }
                HeaderCell("Chg", SortKey.Change, sort, CHANGE_COL, TextAlign.End, tip = "The price change from the quote: 24 hours for crypto, since the previous close for stocks. Tap to sort by it.") { sort = sort.tap(it) }
            }
        }
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
        if (sorted.isEmpty()) {
            Note("No symbol matches the filters right now.", Modifier.weight(1f).fillMaxWidth())
            return@Column
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(sorted, key = { it.symbol }) { row ->
                TableRow(row, columns, markets.quotes[row.symbol]?.changePercent ?: Double.NaN, scroll, onClick = { onOpenSymbol(row.symbol) })
            }
        }
    }
}

@Composable
private fun HeaderCell(label: String, key: SortKey, sort: TableSort?, width: Dp, align: TextAlign, tip: String? = null, onTap: (SortKey) -> Unit) = Tip(tip, title = label) {
    val colors = LocalTradebotColors.current
    val on = sort?.key == key
    val arrow = when {
        !on -> ""
        sort!!.descending -> " ↓"
        else -> " ↑"
    }
    Box(
        Modifier.width(width).height(40.dp)
            .then(colors.headerFill?.let { Modifier.background(it) } ?: Modifier)
            .selectable(selected = on, role = Role.Button, onClick = { onTap(key) })
            .semantics { contentDescription = "Sort by $label" + if (on) if (sort!!.descending) ", descending" else ", ascending" else "" }
            .padding(horizontal = 10.dp),
        contentAlignment = if (align == TextAlign.Start) Alignment.CenterStart else Alignment.CenterEnd,
    ) {
        Text(
            colors.caps(label) + arrow,
            color = io.github.damarxrider.tradebot.ui.headerColor(colors, on),
            style = LocalTradebotType.current.label.copy(fontWeight = if (colors.edge != null) FontWeight.Bold else FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = align,
        )
    }
}

/** Mockup `table.t td`: 44 dp rows, a hairline between them, the symbol in semibold. */
@Composable
private fun TableRow(row: ScanRow, columns: List<ScanColumn>, change: Double, scroll: ScrollState, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Column(Modifier.fillMaxWidth().selectable(selected = false, role = Role.Button, onClick = onClick)) {
        Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                row.symbol,
                Modifier.width(SYMBOL_COL).padding(horizontal = 10.dp).padding(start = 6.dp),
                color = colors.text,
                style = type.figure.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(1.dp).height(44.dp).background(colors.border))
            Row(Modifier.weight(1f).horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
                if (row.error != null) {
                    Text(
                        "Skipped: ${row.error}",
                        Modifier.width(VALUE_COL * columns.size + CHANGE_COL).padding(horizontal = 10.dp),
                        color = colors.muted,
                        style = type.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    columns.forEach { col -> ValueCell(row.values[col.key] ?: Double.NaN, col.signed) }
                    Box(Modifier.width(CHANGE_COL).padding(horizontal = 10.dp), contentAlignment = Alignment.CenterEnd) {
                        ChangeText(change)
                    }
                }
            }
        }
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.grid))
    }
}

@Composable
private fun ValueCell(value: Double, signed: Boolean) {
    val colors = LocalTradebotColors.current
    Box(Modifier.width(VALUE_COL).padding(horizontal = 10.dp), contentAlignment = Alignment.CenterEnd) {
        if (signed && value.isFinite()) {
            ChangeText(value, decimals = cellDecimals(value), suffix = "")
        } else {
            Text(
                formatCell(value),
                Modifier.clearAndSetSemantics { contentDescription = if (value.isFinite()) formatCell(value) else "no value" },
                color = if (value.isFinite()) colors.text else colors.muted,
                style = LocalTradebotType.current.figure,
                maxLines = 1,
            )
        }
    }
}

/**
 * Decimals that keep a cell short (about three significant digits): none from 100 up, 1 from 10, 2 from 1, then
 * one more per factor ten below 1 ("0.0868", "0.000312"), so a value fits its column even at a large font size.
 */
fun cellDecimals(value: Double): Int {
    val v = abs(value)
    return when {
        v >= 100 -> 0
        v >= 10 -> 1
        v >= 1 || v == 0.0 -> 2
        v >= 0.1 -> 3
        v >= 0.01 -> 4
        v >= 0.001 -> 5
        else -> 6
    }
}

/** A table value: "68.21", "1,234", "12.3k" from 10,000 up, "—" when missing. */
fun formatCell(value: Double): String = when {
    !value.isFinite() -> "—"
    abs(value) >= 10_000 -> formatFixed(value / 1000, 1) + "k"
    else -> formatFixed(value, cellDecimals(value))
}

@Composable
private fun Note(text: String, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Text(
            text,
            Modifier.widthIn(max = 320.dp).padding(24.dp),
            color = LocalTradebotColors.current.muted,
            style = LocalTradebotType.current.secondary,
            textAlign = TextAlign.Center,
        )
    }
}

@Suppress("unused")
private val Transparent = Color.Transparent
