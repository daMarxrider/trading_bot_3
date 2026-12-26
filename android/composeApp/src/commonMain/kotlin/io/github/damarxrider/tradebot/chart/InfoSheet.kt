// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.theme.Edge
import io.github.damarxrider.tradebot.theme.panel
import io.github.damarxrider.tradebot.data.FundamentalsClient
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.isCrypto
import io.github.damarxrider.tradebot.news.NewsItem
import io.github.damarxrider.tradebot.news.SymbolNews
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.priceChangeSince
import io.github.damarxrider.tradebot.symbols.WatchlistPanel
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.FixedTabs
import io.github.damarxrider.tradebot.ui.formatAmount
import io.github.damarxrider.tradebot.ui.formatFixed
import io.github.damarxrider.tradebot.ui.formatPrice
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import io.github.damarxrider.tradebot.ui.Tip

private const val BOOK_REFRESH_MS = 3_000L
private const val BOOK_LEVELS = 20
private const val FLING_VELOCITY = 1_200f

enum class InfoTab(val label: String, val tip: String) {
    Watchlist("Watchlist", "Your watchlists with live prices. Tap a row to chart it."),
    Depth("Depth", "The order book: the buy orders (bids) and sell orders (asks) waiting nearest the price, and the gap between them. Crypto only."),
    News("News", "Headlines that mention this symbol."),
    Info("Info", "Key figures such as P/E, margins and growth, and the earnings and dividend dates, from Yahoo. Stocks and ETFs only."),
}

/** Where the sheet rests: [peek] (handle and tabs), half the page, or nearly all of it. */
internal fun sheetStops(peek: Float, max: Float): List<Float> = listOf(peek, max * 0.55f, max * 0.92f).map { it.coerceAtLeast(peek) }

/** The stop a drag released at [height] with [velocity] (px/s, positive = down) settles on. */
internal fun settleStop(height: Float, velocity: Float, stops: List<Float>): Float = when {
    velocity < -FLING_VELOCITY -> stops.firstOrNull { it > height + 1 } ?: stops.last()
    velocity > FLING_VELOCITY -> stops.lastOrNull { it < height - 1 } ?: stops.first()
    else -> stops.minBy { abs(it - height) }
}

/**
 * Mockup "chart" C: the desktop's info sidebar as a peeking bottom sheet with Watchlist, Depth, News and Info tabs.
 * Drag the handle or the tabs between the stops; tapping a tab while it peeks opens it to half height. The height is
 * read only during layout, so dragging doesn't recompose the content.
 */
@Composable
fun InfoSheet(
    state: MarketsState,
    fundamentals: FundamentalsClient,
    peek: Dp,
    maxHeight: Dp,
    onOpenCompany: (String) -> Unit,
    onOpenNews: (NewsItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalTradebotColors.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val stops = with(density) { sheetStops(peek.toPx(), maxHeight.toPx()) }
    var height by remember { mutableFloatStateOf(stops.first()) }
    var tab by rememberSaveable { mutableIntStateOf(InfoTab.Watchlist.ordinal) }
    val peekPx = stops.first()
    val open by remember(peekPx) { derivedStateOf { height > peekPx + 1 } } // flips twice per drag, not every frame

    fun settle(target: Float, velocity: Float = 0f) {
        scope.launch { animate(height, target, velocity, spring(stiffness = 500f)) { v, _ -> height = v } }
    }

    val drag = rememberDraggableState { delta -> height = (height - delta).coerceIn(stops.first(), stops.last()) }
    val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    Column(
        modifier.fillMaxWidth()
            .layout { measurable, constraints ->
                val h = height.roundToInt().coerceAtMost(constraints.maxHeight)
                val placeable = measurable.measure(constraints.copy(minHeight = h, maxHeight = h))
                layout(placeable.width, h) { placeable.place(0, 0) }
            }
            .shadow(8.dp, shape)
            .clip(shape)
            .panel(28.dp, setOf(Edge.Bottom)),
    ) {
        Column(
            Modifier.fillMaxWidth().draggable(
                drag,
                Orientation.Vertical,
                onDragStopped = { velocity -> settle(settleStop(height, velocity, stops), -velocity) },
            ),
        ) {
            Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 10.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(32.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(colors.outline))
            }
            FixedTabs(InfoTab.entries.map { it.label }, tab, onSelect = {
                tab = it
                if (!open) settle(stops[1])
            }, tips = InfoTab.entries.map { it.tip })
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (InfoTab.entries[tab]) {
                InfoTab.Watchlist -> WatchlistPanel(state)
                InfoTab.Depth -> DepthPanel(state, active = open)
                InfoTab.News -> SymbolNews(
                    state.symbol.symbol,
                    changeSince = remember(state) { state.priceChangeSince() },
                    onOpenItem = onOpenNews,
                )
                InfoTab.Info -> InfoPanel(state.symbol.symbol, fundamentals, active = open, onOpenCompany)
            }
        }
    }
}

/** Order book of a crypto pair, refreshed every few seconds while the sheet is open on this tab. */
@Composable
private fun DepthPanel(state: MarketsState, active: Boolean) {
    val symbol = state.symbol.symbol
    if (!isCrypto(symbol)) {
        Note("Order book not available for $symbol. Yahoo publishes no depth for stocks.")
        return
    }
    var book by remember(symbol) { mutableStateOf<OrderBook?>(null) }
    var error by remember(symbol) { mutableStateOf<String?>(null) }
    LaunchedEffect(symbol, active) {
        while (active) {
            awaitForeground()
            try {
                book = state.market.orderBook(symbol, BOOK_LEVELS)
                error = null
            } catch (e: MarketDataException) {
                error = e.message
            }
            delay(BOOK_REFRESH_MS)
        }
    }
    val b = book
    when {
        b != null -> BookTable(b, symbol.substringBefore('/'), stale = error)
        error != null -> Note(error!!)
        else -> Note("Loading the order book…")
    }
}

/**
 * Mockup "chart" C: bids left (amount, price), asks right (price, amount), each row shaded by the cumulative amount
 * up to it, then the totals and the spread.
 */
@Composable
private fun BookTable(book: OrderBook, base: String, stale: String?) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val rows = minOf(book.bids.size, book.asks.size)
    val cumBids = book.bids.runningFold(0.0) { acc, l -> acc + l.amount }.drop(1)
    val cumAsks = book.asks.runningFold(0.0) { acc, l -> acc + l.amount }.drop(1)
    val maxCum = maxOf(cumBids.getOrElse(rows - 1) { 0.0 }, cumAsks.getOrElse(rows - 1) { 0.0 }).takeIf { it > 0 } ?: 1.0
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            for (i in 0 until rows) {
                Row(Modifier.fillMaxWidth()) {
                    BookCell(
                        left = formatAmount(book.bids[i].amount), right = formatPrice(book.bids[i].price), rightColor = colors.up,
                        share = (cumBids[i] / maxCum).toFloat(), shade = colors.up, fromEnd = true,
                        modifier = Modifier.weight(1f).padding(start = 0.dp),
                    )
                    BookCell(
                        left = formatPrice(book.asks[i].price), right = formatAmount(book.asks[i].amount), leftColor = colors.down,
                        share = (cumAsks[i] / maxCum).toFloat(), shade = colors.down, fromEnd = false,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Tip("How much $base buyers want to buy at the prices shown, added up.", Modifier.weight(1f), "Bids") {
                Text("Bids ${formatAmount(book.bidTotal)} $base", color = colors.muted, style = type.label, maxLines = 2)
            }
            val spread = if (book.spread.isFinite()) "${formatPrice(book.spread)} (${formatFixed(book.spreadPercent, 3)}%)" else "—"
            Tip("The gap between the best ask and the best bid. A market order pays about half of it; a wide spread means a thin market.", Modifier.weight(1.2f), "Spread") {
                Text("Spread $spread", Modifier.fillMaxWidth(), color = colors.muted, style = type.label, textAlign = TextAlign.Center, maxLines = 2)
            }
            Tip("How much $base sellers offer at the prices shown, added up.", Modifier.weight(1f), "Asks") {
                Text("Asks ${formatAmount(book.askTotal)} $base", Modifier.fillMaxWidth(), color = colors.muted, style = type.label, textAlign = TextAlign.End, maxLines = 2)
            }
        }
        if (stale != null) {
            Text("Not updated: $stale", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.muted, style = type.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun BookCell(
    left: String,
    right: String,
    share: Float,
    shade: Color,
    fromEnd: Boolean,
    modifier: Modifier,
    leftColor: Color = LocalTradebotColors.current.text,
    rightColor: Color = LocalTradebotColors.current.text,
) {
    val style = LocalTradebotType.current.figure
    Row(
        modifier.drawBehind {
            val w = size.width * share.coerceIn(0f, 1f)
            drawRect(shade.copy(alpha = 0.16f), Offset(if (fromEnd) size.width - w else 0f, 0f), Size(w, size.height))
        }.padding(horizontal = 16.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(left, color = leftColor, style = style, maxLines = 1)
        Spacer(Modifier.size(8.dp))
        Text(right, color = rightColor, style = style, maxLines = 1)
    }
}

@Composable
internal fun Note(text: String) {
    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.TopCenter) {
        Text(
            text,
            Modifier.widthIn(max = 320.dp).padding(top = 16.dp),
            color = LocalTradebotColors.current.muted,
            style = LocalTradebotType.current.secondary,
            textAlign = TextAlign.Center,
        )
    }
}
