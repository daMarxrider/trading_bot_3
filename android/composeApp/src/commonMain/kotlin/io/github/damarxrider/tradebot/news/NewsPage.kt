// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class, ExperimentalLayoutApi::class)

package io.github.damarxrider.tradebot.news

import io.github.damarxrider.tradebot.ui.rememberAppScope
import io.github.damarxrider.tradebot.ui.BackgroundLoad
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import io.github.damarxrider.tradebot.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/** How often the list refreshes itself when auto-refresh is on, and how old it may be when the page opens. */
val NEWS_AUTO_REFRESH = 5.minutes

/**
 * The News page: mockup "News" variant A (headline list with filter chips) that opens variant C (reader) in place.
 * [onOpenSymbol] is called when a symbol chip or row is tapped (opens the chart); [quotes] fills the reader's
 * symbol rows with price and day change when market data is available.
 */
@Composable
fun NewsPage(
    onOpenSymbol: (String) -> Unit,
    modifier: Modifier = Modifier,
    watchlist: List<String> = DEFAULT_NEWS_SYMBOLS,
    quotes: QuoteLookup? = null,
    feed: NewsFeed = NewsService.feed,
) {
    var category by rememberSaveable { mutableStateOf(NewsCategory.All) }
    var symbol by rememberSaveable { mutableStateOf<String?>(null) }
    var autoRefresh by rememberSaveable { mutableStateOf(true) } // on, as the desktop's (#286)
    var query by rememberSaveable { mutableStateOf("") }
    var publisher by rememberSaveable { mutableStateOf<String?>(null) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var openUrl by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberAppScope()
    val now by rememberNow()

    BackgroundLoad("news", watchlist) {
        if (feed.isStale(watchlist, NEWS_AUTO_REFRESH)) feed.refresh(watchlist)
    }
    LaunchedEffect(autoRefresh, watchlist) {
        while (autoRefresh) {
            delay(NEWS_AUTO_REFRESH)
            feed.refresh(watchlist)
        }
    }

    val items = feed.report?.items.orEmpty()
    val open = openUrl?.let { url -> items.firstOrNull { it.url == url } }
    NewsBackHandler(enabled = open != null) { openUrl = null }
    if (open != null) {
        NewsReader(open, now, onBack = { openUrl = null }, onOpenSymbol = onOpenSymbol, quotes = quotes, modifier = modifier)
        return
    }
    Column(modifier) {
        FilterRow(
            category = category,
            onCategory = { category = it },
            symbol = symbol,
            symbols = (watchlist + items.flatMap { it.symbols }).distinct(),
            onSymbol = { symbol = it },
            publisher = publisher,
            publishers = items.map { it.publisher }.filter { it.isNotBlank() }.distinct().sorted(),
            onPublisher = { publisher = it },
            searching = searching || query.isNotEmpty(),
            onSearch = { searching = !searching; if (!searching) query = "" },
            autoRefresh = autoRefresh,
            onAutoRefresh = { autoRefresh = it },
            loading = feed.loading,
            onRefresh = { scope.launch { feed.refresh(watchlist) } },
        )
        if (searching || query.isNotEmpty()) {
            val focus = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }
            androidx.compose.material3.OutlinedTextField(
                query, { query = it.take(80) }, singleLine = true,
                placeholder = { Text("Filter headlines") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                    .focusRequester(focus),
            )
            LaunchedEffect(searching) { if (searching && query.isEmpty()) focus.requestFocus() } // opened: type at once
        }
        StatusLine(feed)
        val shown = filterNews(items, category, watchlist, symbol, query, publisher)
        when {
            shown.isNotEmpty() -> HeadlineList(shown, now, onOpen = { openUrl = it.url }, onOpenSymbol = onOpenSymbol)
            feed.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else -> EmptyNews(
                if (items.isEmpty()) "No headlines yet. Check the connection and refresh." else "No headlines match this filter.",
            )
        }
    }
}

/** Category chips, the symbol filter and auto-refresh in one scrolling row, refresh pinned at the end. */
@Composable
private fun FilterRow(
    category: NewsCategory,
    onCategory: (NewsCategory) -> Unit,
    symbol: String?,
    symbols: List<String>,
    onSymbol: (String?) -> Unit,
    publisher: String?,
    publishers: List<String>,
    onPublisher: (String?) -> Unit,
    searching: Boolean,
    onSearch: () -> Unit,
    autoRefresh: Boolean,
    onAutoRefresh: (Boolean) -> Unit,
    loading: Boolean,
    onRefresh: () -> Unit,
) {
    val colors = LocalTradebotColors.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NewsCategory.entries.forEach { c -> NewsChip(c.label, c == category, onClick = { onCategory(c) }, tip = c.tip) }
            SymbolFilterChip(symbol, symbols, onSymbol)
            MenuChip("Source", publisher, publishers, onPublisher)
            NewsChip(
                "Filter", searching, onClick = onSearch, modifier = Modifier.semantics { contentDescription = "Filter headlines by text" },
                tip = "Shows a text field: only headlines whose title, summary or symbols contain the text stay.",
            )
            NewsChip(
                "Auto-refresh",
                autoRefresh,
                onClick = { onAutoRefresh(!autoRefresh) },
                modifier = Modifier.semantics { contentDescription = "Auto-refresh every ${NEWS_AUTO_REFRESH.inWholeMinutes} minutes" },
                leading = NewsIcons.Clock,
                tip = "Loads new headlines every ${NEWS_AUTO_REFRESH.inWholeMinutes} minutes while this page is open.",
            )
        }
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            if (loading) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                TipIconButton(NewsIcons.Refresh, "Refresh", "Loads the latest headlines now.", onRefresh)
            }
        }
    }
}

/** "Source ⌄" opens the publishers; with one chosen it reads "Reuters ×" and a tap clears it (the desktop's source box). */
@Composable
private fun MenuChip(placeholder: String, chosen: String?, options: List<String>, onPick: (String?) -> Unit) {
    var menu by rememberSaveable { mutableStateOf(false) }
    Box {
        if (chosen == null) {
            NewsChip(placeholder, false, onClick = { menu = true }, trailing = NewsIcons.Chevron, tip = "Show only one publisher's headlines.")
        } else {
            NewsChip(
                chosen, true, onClick = { onPick(null) },
                modifier = Modifier.semantics { contentDescription = "Only $chosen. Tap to show all." },
                trailing = NewsIcons.Close,
                tip = "Showing only $chosen. Tap to show every source again.",
            )
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            options.forEach { o -> DropdownMenuItem(text = { Text(o, style = LocalTradebotType.current.body) }, onClick = { onPick(o); menu = false }) }
        }
    }
}

/** "Symbol ⌄" opens the list of symbols; with one chosen it reads "NVDA ×" and a tap clears it. */
@Composable
private fun SymbolFilterChip(symbol: String?, symbols: List<String>, onSymbol: (String?) -> Unit) {
    var menu by rememberSaveable { mutableStateOf(false) }
    Box {
        if (symbol == null) {
            NewsChip("Symbol", false, onClick = { menu = true }, trailing = NewsIcons.Chevron, tip = "Show only headlines about one symbol.")
        } else {
            NewsChip(
                symbol,
                true,
                onClick = { onSymbol(null) },
                modifier = Modifier.semantics { contentDescription = "Only $symbol. Tap to show all symbols." },
                trailing = NewsIcons.Close,
                tip = "Showing only $symbol. Tap to show every symbol again.",
            )
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            symbols.forEach { s ->
                DropdownMenuItem(
                    text = { Text(s, style = LocalTradebotType.current.body) },
                    onClick = { onSymbol(s); menu = false },
                )
            }
        }
    }
}

/** Says which sources failed, so a thin list isn't mistaken for a quiet news day. */
@Composable
private fun StatusLine(feed: NewsFeed) {
    val colors = LocalTradebotColors.current
    val failed = feed.report?.errors?.keys?.toList().orEmpty()
    val text = when {
        feed.failure != null -> "Couldn't refresh: ${feed.failure}"
        failed.isEmpty() -> return
        failed.size <= 2 -> "${failed.joinToString(" and ")} didn't load."
        else -> "${failed.take(2).joinToString(", ")} and ${failed.size - 2} more sources didn't load."
    }
    Text(
        text,
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        color = colors.warn,
        style = LocalTradebotType.current.label,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun HeadlineList(items: List<NewsItem>, now: Instant, onOpen: (NewsItem) -> Unit, onOpenSymbol: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    LazyColumn(Modifier.fillMaxSize()) {
        itemsIndexed(items, key = { _, item -> item.url }) { i, item ->
            if (i > 0) Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.grid))
            HeadlineRow(item, now, onOpen, onOpenSymbol)
        }
    }
}

/** Mockup A row: "Source · age", the headline, then the symbols as chips that open the chart. No thumbnail. */
@Composable
private fun HeadlineRow(item: NewsItem, now: Instant, onOpen: (NewsItem) -> Unit, onOpenSymbol: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpen(item) }.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(sourceLine(item, now), color = colors.muted, style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(item.title, Modifier.padding(top = 3.dp), color = colors.text, style = type.headline)
        if (item.symbols.isNotEmpty()) {
            FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item.symbols.forEach { s ->
                    // 32 dp tall tap area around the 22 dp badge
                    Box(
                        Modifier.heightIn(min = 32.dp).clickable(role = Role.Button, onClickLabel = "Open $s chart") { onOpenSymbol(s) },
                        contentAlignment = Alignment.Center,
                    ) { SymbolBadge(s) }
                }
            }
        }
    }
}

@Composable
private fun EmptyNews(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            Modifier.widthIn(max = 320.dp),
            color = LocalTradebotColors.current.muted,
            style = LocalTradebotType.current.secondary,
            textAlign = TextAlign.Center,
        )
    }
}

/** "1 h ago", "just now", or the date for older items. */
internal fun readerAge(published: Instant, now: Instant): String {
    val age = formatAge(published, now)
    return when {
        age == "now" -> "just now"
        age.endsWith(" min") || age.endsWith(" h") || age.endsWith(" d") -> "$age ago"
        else -> age
    }
}

/**
 * Mockup C: the article as far as the feed carries it (summary), "Open article" for the full text in the
 * browser, and the mentioned symbols as rows that open the chart. Public so the chart's news tab can open it too.
 */
@Composable
fun NewsReader(
    item: NewsItem,
    now: Instant,
    onBack: () -> Unit,
    onOpenSymbol: (String) -> Unit,
    modifier: Modifier = Modifier,
    quotes: QuoteLookup? = null,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val uriHandler = LocalUriHandler.current
    val share = rememberShareText()
    var openError by rememberSaveable(item.url) { mutableStateOf<String?>(null) }
    val openArticle: () -> Unit = {
        try {
            uriHandler.openUri(item.url)
            openError = null
        } catch (e: IllegalArgumentException) { // no app on the device handles web links
            openError = "No app on this device opens web links."
        }
    }
    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TipIconButton(NewsIcons.Back, "Back to headlines", "Back to the list of headlines.", onBack)
            Spacer(Modifier.weight(1f))
            TipIconButton(NewsIcons.Share, "Share", "Sends the headline and its link to another app.", { share("${item.title}\n${item.url}") })
            TipIconButton(NewsIcons.External, "Open in browser", "Opens the full article on the publisher's site.", openArticle)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp)) {
                Text("${item.publisher} · ${readerAge(item.published, now)}", color = colors.muted, style = type.label)
                Text(item.title, Modifier.padding(top = 8.dp, bottom = 14.dp), color = colors.text, style = type.readerTitle)
                if (item.summary.isNotEmpty()) {
                    Text(item.summary, Modifier.padding(bottom = 12.dp), color = colors.text, style = type.readerBody)
                }
                Text(
                    if (item.summary.isNotEmpty()) {
                        "The feed carries only this summary. Open the article to read the full text at the source."
                    } else {
                        "The feed carries no summary. Open the article to read it at the source."
                    },
                    color = colors.muted,
                    style = type.readerBody,
                )
            }
            if (item.symbols.isNotEmpty()) {
                Text(
                    "Mentioned",
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp),
                    color = colors.muted,
                    style = type.tab,
                )
                item.symbols.forEachIndexed { i, s ->
                    if (i > 0) Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.grid))
                    SymbolRow(s, quotes, onOpenSymbol)
                }
            }
            Column(Modifier.padding(16.dp)) {
                Button(onClick = openArticle, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                    Icon(NewsIcons.External, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.size(8.dp))
                    Text("Open article", style = type.tab)
                }
                openError?.let {
                    Text(it, Modifier.padding(top = 8.dp), color = colors.warn, style = type.secondary)
                }
            }
        }
    }
}

/** Mockup `.li` with an avatar: symbol, "Open chart", and price + day change when [quotes] knows them. */
@Composable
private fun SymbolRow(symbol: String, quotes: QuoteLookup?, onOpenSymbol: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val quote by produceState<SymbolQuote?>(null, symbol, quotes) {
        value = try {
            quotes?.quote(symbol)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { // market data is optional here; the row still opens the chart
            null
        }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) { onOpenSymbol(symbol) }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SymbolAvatar(symbol)
        Column(Modifier.weight(1f)) {
            Text(symbol, color = colors.text, style = type.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Open chart", color = colors.muted, style = type.secondary, maxLines = 1)
        }
        quote?.let { q ->
            Column(horizontalAlignment = Alignment.End) {
                Text(formatFixed(q.price, if (q.price < 1) 4 else 2), color = colors.text, style = type.figure, maxLines = 1)
                ChangeText(q.changePercent)
            }
        }
    }
}
