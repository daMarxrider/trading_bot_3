// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.start

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.times
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.account.PortfolioState
import io.github.damarxrider.tradebot.account.PortfolioSummary
import io.github.damarxrider.tradebot.account.moneyIn
import io.github.damarxrider.tradebot.chart.EventSources
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.EconEvent
import io.github.damarxrider.tradebot.data.FundamentalsParser
import io.github.damarxrider.tradebot.data.Snapshot
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.heatmap.HeatState
import io.github.damarxrider.tradebot.heatmap.WorldSectors
import io.github.damarxrider.tradebot.news.NewsService
import io.github.damarxrider.tradebot.shell.Page
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.watchedSymbols
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.theme.corner
import io.github.damarxrider.tradebot.ui.BackgroundLoad
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.ScrollTabs
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.Triangle
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.minutes

private const val DAY_MS = 86_400_000L
private const val AHEAD_DAYS = 14
private const val DATES = 4
private const val HEADLINES = 4
private const val WATCHED = 5
private val REFRESH = 2.minutes
private val NEWS_AGE = 15.minutes

/** A date that comes up: an economic release, or a company's results. */
data class Coming(val at: Long, val day: String, val text: String)

/** The next economic dates and the results of the companies in [results], over two weeks, earliest first (desktop `coming_up`). */
fun comingUp(events: List<EconEvent>, results: Map<String, Snapshot>, now: Long, write: (Long, TimeStyle) -> String): List<Coming> {
    val today = Day.ofMillis(now)
    val releases = events.filter { it.time >= now }.map { e ->
        Coming(e.time, write(e.time, TimeStyle.Day), e.title + (if (e.country.isEmpty()) "" else " (${e.country})") + ", " + write(e.time, TimeStyle.Clock))
    }
    val reports = results.mapNotNull { (symbol, s) ->
        val day = s.nextEarnings(today)?.takeIf { it.epochDay - today.epochDay <= AHEAD_DAYS } ?: return@mapNotNull null
        // midday, so that it is the same day in every time zone the phone may be in
        Coming(day.epochDay * DAY_MS, write(day.epochDay * DAY_MS + DAY_MS / 2, TimeStyle.Day), "${s.fundamentals.name.ifEmpty { symbol }}: results")
    }
    return (releases + reports).sortedBy { it.at }
}

/** The portfolio's worth and its day in percent, as last loaded. */
data class Worth(val value: Double, val percent: Double?, val currency: String)

/** What the Start page (#440) shows; the last figures are there at once. */
class StartState(private val client: StartClient, private val store: KeyValueStore, private val now: () -> Long) {
    var overview by mutableStateOf(client.stored() ?: Overview())
        private set
    var loading by mutableStateOf(false)
        private set
    var coming by mutableStateOf<List<Coming>>(emptyList())
    var worth by mutableStateOf(readWorth(store.get(KEY_WORTH)))
        private set

    suspend fun refresh() {
        if (loading || (overview.error.isEmpty() && now() - overview.fetched < REFRESH.inWholeMilliseconds)) return
        loading = true
        try {
            overview = client.load()
        } finally {
            loading = false
        }
    }

    /** Follows the Portfolio page; an emptied portfolio leaves the page. */
    fun follow(s: PortfolioSummary, currency: String) {
        val w = if (s.holdings.isEmpty()) null else Worth(s.totalValue, dayPercent(s.holdings.map { it.value to it.changePercent }, s.totalValue), currency)
        if (w == worth) return
        worth = w
        if (w == null) store.remove(KEY_WORTH) else store.put(KEY_WORTH, "${w.value}|${w.percent ?: ""}|${w.currency}")
    }

    companion object {
        const val KEY_WORTH = "start.worth"

        internal fun readWorth(text: String?): Worth? {
            val (value, percent, currency) = text?.split('|')?.takeIf { it.size == 3 } ?: return null
            return value.toDoubleOrNull()?.let { Worth(it, percent.toDoubleOrNull(), currency) }
        }
    }
}

/** What part of the world the map shows, in degrees, and whose labels (null: all). */
internal class Region(val west: Double, val east: Double, val north: Double, val south: Double, val labels: Set<String>?) {
    /** Where the map lies in [width]: pixels per degree, the left edge and the height. As wide as fits; a region taller
     *  than [TALLEST] of the width is narrower and centred, so the list under it stays in place when the tab changes. */
    fun fit(width: Double): Triple<Double, Double, Double> {
        val scale = minOf(width / (east - west), TALLEST * width / (north - south))
        return Triple(scale, (width - (east - west) * scale) / 2, (north - south) * scale)
    }
}

private const val TALLEST = 0.59

internal val WORLD = Region(-170.0, 188.0, 78.0, -48.0, null)
// upright (#440): whole continents, with every market of the tab
internal val AMERICA = Region(-170.0, -30.0, 72.0, -56.0, AMERICAS)
internal val EUROPE_ASIA = Region(-20.0, 180.0, 72.0, -46.0, PLACES.map { it.symbol }.toSet() - AMERICAS)
private val TABS = listOf("Europe, Asia", "Americas", "Coins", "Gold, oil, rates")

/**
 * The start page (#440, the picked "world map"): how the world's markets did, on a map and as lists, the portfolio's
 * day, what moved most, the watchlist, the next dates and the headlines. What there is nothing for is left out.
 */
@Composable
fun StartPage(
    state: StartState,
    portfolio: PortfolioState,
    markets: MarketsState,
    sources: EventSources,
    now: () -> Long,
    onOpenChart: (String) -> Unit,
    onOpenCompany: (String) -> Unit,
    openPage: (Page) -> Unit,
    modifier: Modifier = Modifier,
    /** The world's sectors, as the Heat map page last had them (#452), and what opens one there. */
    heat: HeatState? = null,
    onOpenSector: (String?) -> Unit = {},
) {
    LaunchedEffect(heat) { heat?.readSectors() }
    val watched = markets.watchlists.lists.getOrNull(markets.currentList)?.entries.orEmpty().take(WATCHED)
    val feed = NewsService.feed
    val everything = markets.watchedSymbols
    LaunchedEffect(watched.map { it.symbol }) {
        while (true) {
            markets.refreshQuotes(watched.map { it.symbol })
            delay(REFRESH)
        }
    }
    LaunchedEffect(state) {
        while (true) {
            state.refresh()
            delay(REFRESH)
        }
    }
    val walletRevision = portfolio.wallets?.revision ?: 0
    BackgroundLoad("portfolio", portfolio, walletRevision) { if (portfolio.summary == null || walletRevision > 0) portfolio.load() } // as the Portfolio page
    LaunchedEffect(portfolio.summary, portfolio.loading) { portfolio.summary?.let { if (!portfolio.loading) state.follow(it, portfolio.currency) } }
    BackgroundLoad("news", everything) { if (feed.isStale(everything, NEWS_AGE)) feed.refresh(everything) }
    val held = portfolio.snapshots
    BackgroundLoad("start.dates", everything, held) {
        val at = now()
        val events = sources.economic.load(at, at + AHEAD_DAYS * DAY_MS, "medium")
        val own = coroutineScope {
            everything.filter { FundamentalsParser.supported(it) && it !in held }.map { s -> async { s to sources.fundamentals.load(s) } }.awaitAll().toMap()
        }
        state.coming = comingUp(events, held + own, at, ::formatTime)
    }
    StartContent(
        state.overview, state.loading, state.worth, watched.map { info ->
            val q = markets.quotes[info.symbol]
            q?.let { MarketQuote(info.symbol, info.name.ifEmpty { info.symbol }, it.price, it.changePercent.takeIf { c -> c.isFinite() }?.div(100)) }
        }.filterNotNull(),
        state.coming.take(DATES), feed.report?.items.orEmpty().take(HEADLINES).map { it.title to it.url },
        now(), onOpenChart, onOpenCompany, openPage, modifier, sectors = { heat?.let { WorldSectors(it.sectors, it.sectorsAt, onOpenSector) } },
    )
}

@Composable
internal fun StartContent(
    o: Overview, loading: Boolean, worth: Worth?, watched: List<MarketQuote>, coming: List<Coming>, headlines: List<Pair<String, String>>, now: Long,
    onOpenChart: (String) -> Unit, onOpenCompany: (String) -> Unit, openPage: (Page) -> Unit, modifier: Modifier = Modifier,
    sectors: @Composable () -> Unit = {},
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val uri = LocalUriHandler.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var moved by rememberSaveable { mutableIntStateOf(0) }
    BoxWithConstraints(modifier) {
        val wide = maxWidth >= 560.dp // room for the whole world and every label
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 12.dp, bottom = 24.dp)) {
            val title = if (o.quotes.isNotEmpty()) headline(o) else if (loading || o.error.isEmpty()) "Loading the markets" else "No prices yet"
            Text(
                title, Modifier.padding(horizontal = 16.dp).semantics { heading() }, color = colors.titleInk,
                style = type.title.copy(fontFamily = type.display, fontWeight = FontWeight.SemiBold, fontSize = 1.2f * type.title.fontSize, lineHeight = 1.2f * type.title.lineHeight),
            )
            val about = if (o.quotes.isEmpty() && o.error.isNotEmpty()) "The sources can't be reached. The page tries again every two minutes." else hours(o, now) { formatTime(it, TimeStyle.Clock) }
            if (about.isNotEmpty()) Text(about, Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = colors.muted, style = type.secondary)
            if (o.quotes.isNotEmpty()) {
                WorldMap(if (wide) WORLD else if (tab == 1) AMERICA else EUROPE_ASIA, o.places(), now, onOpenChart)
                ScrollTabs(TABS, tab, { tab = it })
                val rows = when (tab) {
                    1 -> o.places().filter { it.first.symbol in AMERICAS }.map { it.second }
                    0 -> o.places().filter { it.first.symbol !in AMERICAS }.map { it.second }
                    2 -> COINS.keys.mapNotNull { o.quotes[it] }
                    else -> OTHERS.keys.mapNotNull { o.quotes[it] }
                }
                rows.forEach { q -> QuoteRow(q) { onOpenChart(q.charted) } }
            }
            if (worth != null) {
                SubHeader("Your portfolio", muted = true) { TextButton({ openPage(Page.Portfolio) }) { Text("Open", color = colors.accent, style = type.tab) } }
                Row(
                    Modifier.fillMaxWidth().clickable { openPage(Page.Portfolio) }.heightIn(min = 48.dp).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(moneyIn(worth.value, worth.currency), color = colors.text, style = type.appBarTitle.copy(fontFamily = type.figures, fontWeight = FontWeight.SemiBold))
                    worth.percent?.let { ChangeText(it) }
                }
            }
            sectors()
            val kinds = Movers.entries.filter { !o.movers[it].isNullOrEmpty() }
            if (kinds.isNotEmpty()) {
                SubHeader("Moved most", muted = true)
                val kind = kinds.getOrElse(moved) { kinds.first() }
                ScrollTabs(kinds.map { it.label }, kinds.indexOf(kind), { moved = it })
                o.movers.getValue(kind).forEach { q -> QuoteRow(q) { onOpenCompany(q.symbol) } }
            }
            if (watched.isNotEmpty()) {
                SubHeader("Watchlist", muted = true)
                watched.forEach { q -> QuoteRow(q) { onOpenChart(q.symbol) } }
            }
            if (coming.isNotEmpty()) {
                SubHeader("Coming up", muted = true) { TextButton({ openPage(Page.Calendar) }) { Text("Calendar", color = colors.accent, style = type.tab) } }
                coming.forEach { c ->
                    ListRow({ openPage(Page.Calendar) }) {
                        Text(c.day, Modifier.widthIn(min = 56.dp), color = colors.muted, style = type.secondary)
                        Text(c.text, Modifier.weight(1f), color = colors.text, style = type.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (headlines.isNotEmpty()) {
                SubHeader("Headlines", muted = true) { TextButton({ openPage(Page.News) }) { Text("News", color = colors.accent, style = type.tab) } }
                headlines.forEach { (text, url) ->
                    ListRow({ runCatching { uri.openUri(url) } }) { Text(text, Modifier.weight(1f), color = colors.text, style = type.body, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
            }
            if (o.fetched > 0) {
                val old = if (o.error.isEmpty()) "" else "These figures are from ${formatTime(o.fetched, TimeStyle.DayClock)}: new ones can't be loaded. "
                Text(old + "Yahoo Finance and Binance. Prices can be delayed.", Modifier.padding(horizontal = 16.dp, vertical = 12.dp), color = colors.muted, style = type.secondary)
            }
        }
    }
}

@Composable
private fun ListRow(onClick: () -> Unit, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), content = content,
    )
    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = LocalTradebotColors.current.border)
}

/** Name, the last weeks as a line, price and change. */
@Composable
private fun QuoteRow(q: MarketQuote, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    ListRow(onClick) {
        Text(q.name, Modifier.weight(1f), color = colors.text, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (q.points.size > 1) Line(q.points, colors.muted)
        Text(priceText(q), Modifier.widthIn(min = 60.dp), color = colors.text, style = type.figure, textAlign = TextAlign.End, maxLines = 1)
        Change(q, Modifier.widthIn(min = 68.dp), type.figure)
    }
}

@Composable
private fun Change(q: MarketQuote, modifier: Modifier, style: TextStyle) {
    val colors = LocalTradebotColors.current
    val (direction, text) = changeText(q)
    val colour = if (direction > 0) colors.up else if (direction < 0) colors.down else colors.muted
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
        if (direction != 0) Triangle(direction > 0, colour)
        Text(text, color = colour, style = style, maxLines = 1)
    }
}

@Composable
private fun Line(points: List<Double>, colour: Color) = Canvas(Modifier.size(width = 52.dp, height = 20.dp)) {
    val low = points.min()
    val span = (points.max() - low).takeIf { it > 0 } ?: 1.0
    val path = Path()
    points.forEachIndexed { i, v ->
        val x = size.width * i / points.lastIndex
        val y = size.height * (1 - (v - low) / span).toFloat()
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(path, colour, style = Stroke(1.2.dp.toPx()))
}

/** The dots of the land in [region] with the labels of the markets there, pushed apart where they would touch. */
@Composable
private fun WorldMap(region: Region, places: List<Pair<Place, MarketQuote>>, now: Long, onOpen: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val dot = colors.muted.copy(alpha = 0.38f)
    val shown = places.filter { region.labels == null || it.first.symbol in region.labels }
    Layout(
        content = { shown.forEach { (place, q) -> MapLabel(place, q, now) { onOpen(q.charted) } } },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).drawBehind {
            val (scale, left) = region.fit(size.width.toDouble())
            for ((lon, lat) in LAND_DOTS) {
                if (lon < region.west || lon > region.east || lat > region.north || lat < region.south) continue
                drawCircle(dot, (scale * LAND_STEP * 0.27).toFloat(), Offset((left + (lon - region.west) * scale).toFloat(), ((region.north - lat) * scale).toFloat()))
            }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val (scale, left, tall) = region.fit(width.toDouble())
        val height = tall.toInt()
        val labels = measurables.map { it.measure(Constraints(maxWidth = width)) }
        val boxes = labels.mapIndexed { i, l ->
            val place = shown[i].first
            Box((left + (place.lon - region.west) * scale - l.width / 2).toFloat(), ((region.north - place.lat) * scale - l.height / 2).toFloat(), l.width.toFloat(), l.height.toFloat())
        }
        val at = spread(boxes, width.toFloat(), height.toFloat(), 2.dp.toPx())
        layout(width, height) { labels.forEachIndexed { i, l -> l.place(at[i].x.toInt(), at[i].y.toInt()) } }
    }
}

/** A market on the map: its name, a dot that is filled while the exchange is open, and the change on the day. */
@Composable
private fun MapLabel(place: Place, q: MarketQuote, now: Long, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val shape = RoundedCornerShape(colors.corner(6f).dp)
    val open = q.openAt(now)
    Column(
        Modifier.clip(shape).background(colors.surfaceHi.compositeOver(colors.surface).copy(alpha = 1f)).border(1.dp, colors.border, shape)
            .clickable(onClickLabel = "Open the chart", onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = "${place.city} is ${if (open) "open" else "closed"}" }
            .heightIn(min = 44.dp).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(q.name, color = colors.text, style = type.label, maxLines = 1)
            Spacer(Modifier.width(8.dp))
            Canvas(Modifier.size(7.dp)) { drawCircle(colors.muted, 2.8.dp.toPx(), style = if (open) androidx.compose.ui.graphics.drawscope.Fill else Stroke(1.dp.toPx())) }
        }
        Spacer(Modifier.height(1.dp))
        Change(q, Modifier, type.label)
    }
}
