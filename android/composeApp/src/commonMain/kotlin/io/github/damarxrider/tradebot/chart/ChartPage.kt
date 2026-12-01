// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.mergeLatest
import io.github.damarxrider.tradebot.data.isCrypto
import io.github.damarxrider.tradebot.data.Snapshot
import io.github.damarxrider.tradebot.data.FundamentalsParser
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.github.damarxrider.tradebot.data.EconCalendar
import io.github.damarxrider.tradebot.data.EconEvent
import io.github.damarxrider.tradebot.data.MarketExtras
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.news.NewsItem
import io.github.damarxrider.tradebot.news.NewsReader
import io.github.damarxrider.tradebot.news.rememberNow
import io.github.damarxrider.tradebot.studies.StudiesState
import io.github.damarxrider.tradebot.studies.renderStudies
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SearchTarget
import io.github.damarxrider.tradebot.symbols.infoFor
import io.github.damarxrider.tradebot.symbols.quoteLookup
import io.github.damarxrider.tradebot.symbols.SymbolPickerSheet
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.formatPriceCompact
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

private const val CANDLE_REFRESH_MS = 20_000L
private const val QUOTE_REFRESH_MS = 10_000L
private val SHEET_PEEK = 80.dp

/**
 * Waits for the next frame. Frames stop while the app is in the background, so a polling loop that calls this
 * before each fetch pauses there instead of using data in the background.
 */
internal suspend fun awaitForeground() {
    withFrameNanos { }
}

/**
 * The Chart page: mockup "chart" A (symbol and timeframe chips over a full-width chart, OHLC readout, long-press
 * crosshair) with variant C's peeking info sheet (Watchlist / Depth / News) below it.
 */
@Composable
fun ChartPage(
    state: MarketsState,
    studies: StudiesState,
    settings: ChartSettings,
    drawings: DrawingsState,
    sources: EventSources,
    modifier: Modifier = Modifier,
) {
    val symbol = state.symbol.symbol
    val timeframe = state.timeframe
    val chartType = settings.type
    // Ratio charts symbol / the first "vs" symbol: indicators then run on the ratio candles, as on desktop
    val divisor = settings.versus.firstOrNull()?.takeIf { chartType == ChartType.Ratio }
    val compared = if (chartType == ChartType.Compare) settings.versus else emptyList()
    val bars = settings.bars
    val live = settings.live
    var candles by remember(symbol, timeframe, divisor, bars) { mutableStateOf<List<Candle>>(emptyList()) }
    var others by remember(symbol, timeframe) { mutableStateOf<Map<String, List<Candle>>>(emptyMap()) }
    var error by remember(symbol, timeframe, divisor, bars) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var crosshair by remember(symbol, timeframe, chartType) { mutableStateOf<Int?>(null) }

    LaunchedEffect(symbol, timeframe, attempt, divisor, bars, live) {
        suspend fun full(s: String) = if (bars == null) state.market.candles(s, timeframe) else state.market.history(s, timeframe, bars)
        while (true) {
            awaitForeground()
            try {
                candles = when {
                    divisor != null -> coroutineScope {
                        val (a, b) = listOf(symbol, divisor).map { async { full(it) } }.awaitAll()
                        ratioCandles(a, b).also { if (it.isEmpty()) throw MarketDataException("$symbol and $divisor have no candle times in common") }
                    }
                    // after the first load only the newest candles are fetched and merged: a long history isn't reloaded
                    candles.isNotEmpty() && (live || bars != null) -> mergeLatest(candles, state.market.latest(symbol, timeframe))
                    else -> full(symbol)
                }
                error = null
            } catch (e: MarketDataException) {
                error = e.message ?: "Couldn't load $symbol"
            }
            delay(if (live && divisor == null) liveInterval(symbol) else CANDLE_REFRESH_MS)
        }
    }
    LaunchedEffect(symbol, timeframe, compared, attempt) {
        others = others.filterKeys { it in compared }
        while (compared.isNotEmpty()) {
            awaitForeground()
            val loaded = coroutineScope {
                compared.map { s -> async { s to runCatchingMarket { state.market.candles(s, timeframe) } } }.awaitAll()
            }
            others = loaded.mapNotNull { (s, c) -> c?.let { s to it } }.toMap()
            val failed = loaded.filter { it.second == null }.map { it.first }
            if (failed.isNotEmpty()) error = "Couldn't load ${failed.joinToString()} to compare"
            delay(CANDLE_REFRESH_MS)
        }
    }
    val watched = state.watchlists.lists.getOrNull(state.currentList)?.symbols.orEmpty()
    LaunchedEffect(watched, symbol) {
        while (true) {
            awaitForeground()
            state.refreshQuotes(watched + symbol)
            delay(QUOTE_REFRESH_MS)
        }
    }
    LaunchedEffect(symbol) { studies.show(symbol) }
    val themeColors = LocalTradebotColors.current
    val palette = themeColors.series
    // market data for the indicators that read it (funding, open interest, Fear & Greed, on-chain, news tone)
    val wanted = remember(studies.active) {
        studies.active.studies.filter { it.visible }.flatMap { it.indicator.marketData }.toSet()
    }
    var market by remember(symbol, timeframe, divisor) { mutableStateOf<Map<String, DoubleArray>>(emptyMap()) }
    var marketErrors by remember(symbol, timeframe, divisor) { mutableStateOf<Map<String, String>?>(null) }
    val marketSpan = candles.firstOrNull()?.time to candles.size
    LaunchedEffect(wanted, marketSpan, divisor) {
        if (wanted.isEmpty() || candles.isEmpty()) return@LaunchedEffect
        if (divisor != null) {
            market = emptyMap()
            marketErrors = wanted.associateWith { "no market data for a ratio" }
            return@LaunchedEffect
        }
        val (got, errors) = sources.extras.attach(symbol, candles, wanted)
        market = got
        marketErrors = errors
    }
    val layers = remember(candles, studies.active, themeColors, market, marketErrors) {
        renderStudies(studies.active.studies, candles, themeColors, market.filterValues { it.size == candles.size }, marketErrors)
    }
    // what the price pane draws: Heikin-Ashi and Renko replace the candles, Compare draws percent lines
    val shown = remember(candles, chartType) {
        when (chartType) {
            ChartType.HeikinAshi -> heikinAshi(candles)
            ChartType.Renko -> if (candles.size < 2) emptyList() else runCatching { renko(candles) }.getOrDefault(emptyList())
            else -> candles
        }
    }
    val priceStyle = remember(candles, others, chartType, palette, symbol) {
        when (chartType) {
            ChartType.Line -> PriceStyle.Line
            ChartType.Compare -> PriceStyle.Percent(
                percentChange(symbol, candles, others).entries.mapIndexed { k, (name, values) ->
                    OverlaySeries(name, palette[k % palette.size], values, 2.dp)
                },
            )
            else -> PriceStyle.Candles
        }
    }
    val hideStudies = chartType == ChartType.Renko
    val overlays = if (chartType.hidesOverlays) emptyList() else layers.overlays
    val logBlocked = chartType != ChartType.Compare && shown.any { !PriceScale.logPossible(it.low) }
    // drawings belong to what is charted: the symbol, or "A:B" for a ratio as on desktop; Compare draws percent
    val drawingKey = divisor?.let { "$symbol:$it" } ?: symbol
    val canDraw = chartType != ChartType.Compare
    val accentHex = LocalTradebotColors.current.accent.toHex()
    SideEffect { drawings.defaultColor = accentHex }
    LaunchedEffect(drawingKey) { drawings.show(drawingKey) }

    // event marks (desktop #165 / #167): the stock's own dates, and high-impact releases over the candles' range
    var snapshot by remember(symbol) { mutableStateOf<Snapshot?>(null) }
    var econ by remember(symbol, timeframe) { mutableStateOf<List<EconEvent>>(emptyList()) }
    val showEvents = settings.events && chartType != ChartType.Compare
    LaunchedEffect(symbol, showEvents) {
        if (showEvents && snapshot == null && FundamentalsParser.supported(symbol)) snapshot = sources.fundamentals.load(symbol)
    }
    val span = candles.firstOrNull()?.time to candles.lastOrNull()?.time
    LaunchedEffect(showEvents, span) {
        val (from, to) = span
        if (showEvents && from != null && to != null) econ = sources.economic.load(from, to + timeframe.millis, "high")
    }
    val colorsNow = LocalTradebotColors.current
    // a backtest's trades (Backtest → Show on chart): in under the candle, out over it with the trade's return
    val marks = state.backtestTrades?.takeIf { it.symbol == symbol && it.timeframe == timeframe && divisor == null }
    val tradeLabels = remember(shown, marks, colorsNow) {
        if (marks == null || chartType == ChartType.Renko) emptyList() else marks.trades.flatMap { t ->
            listOfNotNull(
                nearestCandle(shown, t.entry)?.let { i ->
                    io.github.damarxrider.tradebot.studies.ChartLabel(
                        i, if (t.long) shown[i].low else shown[i].high, if (t.long) "▲ In" else "▼ Short",
                        if (t.long) colorsNow.up else colorsNow.down, above = !t.long, chip = true,
                    )
                },
                nearestCandle(shown, t.exit)?.let { i ->
                    io.github.damarxrider.tradebot.studies.ChartLabel(
                        i, if (t.long) shown[i].high else shown[i].low,
                        (if (t.ret >= 0) "▲ " else "▼ ") + io.github.damarxrider.tradebot.ui.formatChange(t.ret * 100, 1).text,
                        if (t.ret >= 0) colorsNow.up else colorsNow.down, above = t.long, chip = true,
                    )
                },
            )
        }
    }
    // the chart's signal (desktop: Signal, #286): ▲ where its position rises, ▼ where it falls, on the real candles
    val signal = studies.signal
    val signalPositions = remember(candles, signal, chartType) {
        val strategy = signal?.strategy
        if (strategy == null || candles.isEmpty() || chartType == ChartType.Compare || chartType == ChartType.Renko) null
        else runCatching { strategy.positions(io.github.damarxrider.tradebot.studies.toOhlc(candles), signal.params) }.getOrNull()
    }
    val signalLabels = remember(signalPositions, shown, colorsNow) {
        val pos = signalPositions
        if (pos == null || pos.size != shown.size) emptyList() else io.github.damarxrider.tradebot.studies.signalChanges(pos).map { (i, buy) ->
            io.github.damarxrider.tradebot.studies.ChartLabel(
                i, if (buy) shown[i].low else shown[i].high, if (buy) "▲" else "▼", if (buy) colorsNow.up else colorsNow.down, above = !buy, chip = false,
            )
        }
    }
    val markers = remember(shown, snapshot, econ, showEvents, colorsNow) {
        if (!showEvents) emptyList() else chartMarkers(shown, snapshot?.events.orEmpty(), econ, colorsNow)
    }

    SideEffect {
        studies.candles = candles
        studies.timeframe = timeframe
        studies.errors = layers.errors
    }
    var reading by remember { mutableStateOf<NewsItem?>(null) }

    val fullScreen = io.github.damarxrider.tradebot.shell.LocalFullScreen.current
    // on its side (#287) the chart keeps the height: the info sheet waits for portrait (the symbol picker has the lists)
    val sheet = !io.github.damarxrider.tradebot.shell.windowIsCompactHeight()
    BoxWithConstraints(modifier) {
        val sheetMax = maxHeight
        Column(Modifier.fillMaxSize()) {
            val tools = @Composable {
                ChartTools(
                    onAdd = { studies.sheetOpen = true },
                    onLayers = { studies.listOpen = true },
                    onOptions = { settings.sheetOpen = true },
                    drawing = drawings.railOpen && canDraw,
                    onDraw = if (canDraw) ({ drawings.railOpen = !drawings.railOpen; drawings.chooseTool(null) }) else null,
                    onExitFullScreen = fullScreen?.exit,
                    onEnterFullScreen = io.github.damarxrider.tradebot.shell.LocalEnterFullScreen.current,
                )
            }
            // full screen (landscape, #287): the tools join the symbol row so the chart gets the height
            ChartChips(state, compact = fullScreen != null, trailing = if (fullScreen != null) tools else null)
            Readout(
                shown,
                crosshair,
                state.quotes[symbol]?.changePercent.takeIf { chartType != ChartType.Ratio && chartType != ChartType.Renko },
            )
            val eventText = crosshair?.let { i -> markers.filter { it.index == i }.flatMap { it.details } }.orEmpty()
            if (eventText.isNotEmpty()) {
                Text(
                    eventText.joinToString(" · "),
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    color = LocalTradebotColors.current.text,
                    style = LocalTradebotType.current.label,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (signal != null && signalPositions != null) {
                // the desktop's legend line: the signal and its state at the crosshair (else the last candle)
                val at = crosshair ?: signalPositions.lastIndex
                val state = io.github.damarxrider.tradebot.studies.signalState(signalPositions, at)
                val tint = when (state) { "buy", "long" -> LocalTradebotColors.current.up; "sell", "short" -> LocalTradebotColors.current.down; else -> LocalTradebotColors.current.muted }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tip(
                        "The signal drawn on this chart and what it says at the crosshair, or at the last candle: buy or sell where it " +
                            "changes, long or short while it holds. Change it in the indicators list.",
                        Modifier.weight(1f, fill = false),
                    ) {
                        Row {
                            Text("Signal: ${signal.title} ", Modifier.weight(1f, fill = false), color = LocalTradebotColors.current.muted, style = LocalTradebotType.current.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(state, color = tint, style = LocalTradebotType.current.label)
                        }
                    }
                }
            }
            marks?.let { m ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Backtest: ${m.strategy} · ${m.trades.size} trades", Modifier.weight(1f), color = LocalTradebotColors.current.text, style = LocalTradebotType.current.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Tip("Removes the backtest's buy and sell marks from the chart.") {
                        TextButton(onClick = { state.backtestTrades = null }) { Text("Clear", color = LocalTradebotColors.current.accent, style = LocalTradebotType.current.label) }
                    }
                }
            }
            Legend(
                legendSeries(priceStyle, overlays),
                note = legendNote(chartType, settings.versus, symbol),
                volume = settings.volumeOverlay && chartType != ChartType.Renko && divisor == null,
                tools = if (fullScreen == null) tools else null,
            )
            Row(Modifier.weight(1f).fillMaxWidth()) {
            if (drawings.railOpen && canDraw && shown.isNotEmpty()) DrawingRail(drawings)
            Box(Modifier.weight(1f).fillMaxHeight()) {
                when {
                    shown.isNotEmpty() -> CandleChart(
                        candles = shown,
                        timeframe = timeframe,
                        resetKey = listOf(symbol, timeframe, chartType, divisor, state.focusTime),
                        focusTime = state.focusTime,
                        onCrosshair = { crosshair = it },
                        modifier = Modifier.fillMaxSize(),
                        overlays = overlays,
                        panes = if (hideStudies) emptyList() else layers.panes,
                        style = priceStyle,
                        log = settings.log,
                        autoFit = settings.autoFit,
                        onManualScale = { settings.chooseAutoFit(false) },
                        drawings = if (canDraw) drawings else null,
                        markers = markers,
                        labels = (if (chartType.hidesOverlays) emptyList() else layers.labels) + tradeLabels + signalLabels,
                        zones = if (chartType.hidesOverlays) emptyList() else layers.zones,
                        shades = if (chartType.hidesOverlays) emptyList() else layers.shades,
                        volume = settings.volumeOverlay,
                    )
                    error != null -> Problem(error!!, onRetry = { attempt++ })
                    candles.isNotEmpty() && chartType == ChartType.Renko -> Problem("Not enough movement for a Renko brick yet.", onRetry = null)
                    else -> Problem("Loading ${divisor?.let { "$symbol / $it" } ?: symbol}…", onRetry = null)
                }
                if (canDraw) {
                    drawings.tool?.let { ToolHint(it, Modifier.align(Alignment.TopStart).padding(8.dp)) }
                    SelectionBar(drawings, Modifier.align(Alignment.BottomCenter).padding(bottom = 60.dp, start = 8.dp, end = 8.dp))
                }
                if (shown.isNotEmpty()) {
                    ScaleToggles(
                        settings,
                        logShown = chartType != ChartType.Compare && !logBlocked,
                        modifier = Modifier.align(Alignment.BottomStart).padding(start = 8.dp, bottom = 24.dp),
                    )
                }
                if (candles.isNotEmpty() && error != null) {
                    // stale data stays on screen; say so instead of failing silently
                    Text(
                        "Not updated: ${error!!}",
                        Modifier.align(Alignment.TopStart).padding(horizontal = 16.dp).clip(RoundedCornerShape(6.dp))
                            .background(LocalTradebotColors.current.surfaceTop).padding(horizontal = 8.dp, vertical = 4.dp),
                        color = LocalTradebotColors.current.text,
                        style = LocalTradebotType.current.label,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            }
            if (sheet) Spacer(Modifier.height(SHEET_PEEK))
        }
        if (sheet) InfoSheet(
            state,
            sources.fundamentals,
            peek = SHEET_PEEK,
            maxHeight = sheetMax,
            onOpenNews = { reading = it },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
        reading?.let { item ->
            val now by rememberNow()
            PlatformBackHandler(enabled = true) { reading = null }
            NewsReader(
                item,
                now,
                onBack = { reading = null },
                onOpenSymbol = { s ->
                    state.chart(state.infoFor(s))
                    reading = null
                },
                modifier = Modifier.fillMaxSize().background(LocalTradebotColors.current.bg),
                quotes = remember(state) { state.quoteLookup() },
            )
        }
    }
    if (state.pickerOpen) SymbolPickerSheet(state)
    if (drawings.notePending != null || drawings.editing != null) {
        val initial = drawings.editing?.let { (drawings.items.getOrNull(it) as? Drawing.Note)?.text }.orEmpty()
        NoteDialog(initial) { drawings.finishNote(it) }
    }
    if (settings.sheetOpen) {
        ChartOptionsSheet(settings, symbol, logBlocked) {
            val title = if (settings.type == ChartType.Ratio) "Divide by" else "Compare with"
            settings.sheetOpen = false
            state.openSearch(SearchTarget.Pick(title) { info -> settings.addVersus(info.symbol, symbol) })
        }
    }
}

/** How often Live mode asks for the newest candles: Binance answers cheaply, Yahoo sends the whole range. */
private fun liveInterval(symbol: String): Long = if (isCrypto(symbol)) 3_000L else 15_000L

/** The two sources of event marks and the Info tab, made once per app. */
class EventSources(val fundamentals: FundamentalsClient, val economic: EconCalendar, val extras: MarketExtras)

/** A failed load as null; the caller says which symbols failed. */
private suspend fun <T> runCatchingMarket(load: suspend () -> T): T? =
    try {
        load()
    } catch (e: MarketDataException) {
        null
    }

/** Compare names its lines; other styles show the indicator overlays. */
private fun legendSeries(style: PriceStyle, overlays: List<OverlaySeries>): List<OverlaySeries> =
    if (style is PriceStyle.Percent) style.lines else overlays

/** What the legend says about the chart type, when it needs saying. */
private fun legendNote(type: ChartType, versus: List<String>, symbol: String): String? = when {
    type == ChartType.Renko -> "Renko · indicators hidden"
    type == ChartType.HeikinAshi -> "Heikin-Ashi"
    type == ChartType.Ratio && versus.isEmpty() -> "Ratio: add a symbol to divide by"
    type == ChartType.Ratio -> "$symbol / ${versus.first()}"
    type == ChartType.Compare && versus.isEmpty() -> "Compare: add symbols"
    else -> null
}

/** The symbol chip (opens the picker sheet) and the timeframe chips, scrolling sideways on narrow phones. */
@Composable
private fun ChartChips(state: MarketsState, compact: Boolean = false, trailing: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(end = if (trailing != null) 4.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
    Row(
        Modifier.weight(1f).horizontalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = if (compact) 4.dp else 10.dp, bottom = if (compact) 2.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            state.symbol.symbol,
            selected = true,
            onClick = { state.pickerOpen = true },
            bold = true,
            trailing = TbIcons.ChevronDown,
            tip = "Switch the symbol: your watchlists, recent symbols and a search of every exchange.",
        )
        Timeframe.entries.forEach { tf ->
            FilterChip(tf.label, selected = tf == state.timeframe, onClick = { state.chooseTimeframe(tf) }, tip = tf.tip)
        }
    }
    trailing?.invoke()
    }
}

/**
 * "O · H · L · C" of the crosshair's candle (or the newest one) and its change: against the previous candle under
 * the crosshair, else the quote's daily change, as on the watchlist.
 */
@Composable
private fun Readout(candles: List<Candle>, crosshair: Int?, quoteChange: Double?) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val index = crosshair?.coerceIn(candles.indices) ?: candles.lastIndex
    val candle = candles.getOrNull(index)
    val previous = candles.getOrNull(index - 1)
    val change = when {
        candle == null -> Double.NaN
        crosshair == null && quoteChange != null -> quoteChange
        previous != null && previous.close > 0 -> (candle.close / previous.close - 1) * 100
        else -> Double.NaN
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val text = candle?.let {
            "O ${formatPriceCompact(it.open)} · H ${formatPriceCompact(it.high)} · L ${formatPriceCompact(it.low)} · C ${formatPriceCompact(it.close)}"
        } ?: " "
        Text(text, Modifier.weight(1f), color = colors.muted, style = type.label, maxLines = 2)
        ChangeText(change, style = type.label)
    }
}

/**
 * Mockup `.legend`: a swatch per series. Volume is always drawn; indicator overlays add their own entries (one per
 * study: its further lines have no name). On the right, "add indicator" (sheet A) and "on this chart" (list C).
 */
@Composable
private fun Legend(
    series: List<OverlaySeries>,
    note: String?,
    volume: Boolean,
    /** The chart's buttons; null when they sit in the symbol row (full screen). */
    tools: (@Composable () -> Unit)?,
) {
    val colors = LocalTradebotColors.current
    Row(Modifier.fillMaxWidth().padding(end = 4.dp, top = if (tools == null) 2.dp else 0.dp, bottom = if (tools == null) 4.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (note != null) Text(note, color = colors.text, style = LocalTradebotType.current.label, maxLines = 1)
            series.filter { it.name.isNotEmpty() }.forEach { LegendItem(it.name, it.color) }
            if (volume) LegendItem("Volume", colors.up.copy(alpha = 0.4f))
        }
        tools?.invoke()
    }
}

/** Drawing tools, chart type and scale, add indicator, on this chart; and in full screen, leaving it. */
@Composable
private fun ChartTools(
    onAdd: () -> Unit,
    onLayers: () -> Unit,
    onOptions: () -> Unit,
    drawing: Boolean,
    onDraw: (() -> Unit)?,
    onExitFullScreen: (() -> Unit)?,
    onEnterFullScreen: (() -> Unit)?,
) {
    val colors = LocalTradebotColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (onDraw != null) {
            TipIconButton(
                TbIcons.Trend, if (drawing) "Hide drawing tools" else "Drawing tools",
                "Trend lines, levels, zones, Fibonacci, time lines, notes and a measure tool. Drawings are saved per symbol, in the desktop's format.",
                onDraw, tint = if (drawing) colors.accent else colors.muted,
            )
        }
        TipIconButton(TbIcons.Chart, "Chart type and scale", "Chart type (candles, line, Heikin-Ashi, Renko, compare, ratio), how much history to load, extra data and the price scale.", onOptions, tint = colors.muted)
        TipIconButton(TbIcons.Plus, "Add indicator", "Adds an indicator such as a moving average, RSI or MACD, or one of your scripts.", onAdd, tint = colors.muted)
        TipIconButton(TbIcons.Layers, "Indicators on this chart", "The indicators and the signal on this chart: change their settings, hide or remove them, and save the set as a layout.", onLayers, tint = colors.muted)
        if (onExitFullScreen != null) TipIconButton(TbIcons.Fullscreen, "Exit full screen", "Shows the app bar and tabs again until you turn the phone.", onExitFullScreen, tint = colors.accent)
        if (onEnterFullScreen != null) TipIconButton(TbIcons.Fullscreen, "Full screen", "Hides the app bar and tabs so the chart gets the whole screen.", onEnterFullScreen, tint = colors.muted)
    }
}

@Composable
private fun LegendItem(name: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp, 3.dp).clip(RoundedCornerShape(2.dp)).background(color))
        Spacer(Modifier.width(6.dp))
        Text(name, color = LocalTradebotColors.current.muted, style = LocalTradebotType.current.label, maxLines = 1)
    }
}

@Composable
private fun Problem(message: String, onRetry: (() -> Unit)?) {
    val colors = LocalTradebotColors.current
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 320.dp).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(message, color = colors.muted, style = LocalTradebotType.current.secondary, textAlign = TextAlign.Center)
            if (onRetry != null) Tip("Loads the candles again.") { TextButton(onClick = onRetry) { Text("Retry", color = colors.accent, style = LocalTradebotType.current.tab) } }
        }
    }
}
