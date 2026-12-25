// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.symbols

import io.github.damarxrider.tradebot.theme.solidSurface
import io.github.damarxrider.tradebot.theme.screenBackground
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.SymbolCategory
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.withOwn
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.SearchField
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.SymbolRow
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.keepSheetInPlace
import kotlinx.coroutines.delay
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

private const val SEARCH_DEBOUNCE_MS = 300L
private const val QUOTED_RESULTS = 15

class SearchResults(val matches: List<SymbolInfo>, val loading: Boolean, val error: String?)

/** The user's own symbols for [query] at once, then the network's, debounced while typing; an empty query gives no results. */
@Composable
fun rememberSearch(state: MarketsState, query: String): SearchResults {
    var results by remember { mutableStateOf(SearchResults(emptyList(), loading = false, error = null)) }
    LaunchedEffect(query) {
        if (query.isBlank()) {
            results = SearchResults(emptyList(), loading = false, error = null)
            return@LaunchedEffect
        }
        results = SearchResults(results.matches, loading = true, error = null)
        delay(SEARCH_DEBOUNCE_MS)
        results = try {
            SearchResults(state.market.search(query), loading = false, error = null)
        } catch (e: MarketDataException) {
            SearchResults(emptyList(), loading = false, error = e.message)
        }
    }
    return if (query.isBlank()) results else SearchResults(withOwn(query, state.own(), results.matches), results.loading, results.error)
}

/** Symbols to offer before anything is typed: recent ones first, then every watchlist's entries. */
fun suggestions(watchlists: Watchlists): List<SymbolInfo> =
    (watchlists.recent + watchlists.lists.flatMap { it.entries }).distinctBy { it.symbol }

/** [matches] in the chip's category; null = All. ETFs also show under Stocks, as on the desktop. */
fun filterCategory(matches: List<SymbolInfo>, category: SymbolCategory?): List<SymbolInfo> = when (category) {
    null -> matches
    SymbolCategory.Stocks -> matches.filter { it.category == SymbolCategory.Stocks || it.category == SymbolCategory.Etfs }
    else -> matches.filter { it.category == category }
}

/** Loads quotes for the first rows of [shown], so results carry price and change. */
@Composable
private fun QuoteRows(state: MarketsState, shown: List<SymbolInfo>) {
    LaunchedEffect(shown.map { it.symbol }) { state.refreshQuotes(shown.take(QUOTED_RESULTS).map { it.symbol }) }
}

/**
 * Mockup "symbols" C: tapping the chart's symbol chip opens a half-height sheet over the chart, recent symbols
 * first, search on top. "See all" opens the full search screen with the same query.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SymbolPickerSheet(state: MarketsState) {
    val colors = LocalTradebotColors.current
    var query by rememberSaveable { mutableStateOf("") }
    val search = rememberSearch(state, query)
    val shown = if (query.isBlank()) suggestions(state.watchlists) else search.matches
    QuoteRows(state, shown)
    ModalBottomSheet(
        onDismissRequest = { state.pickerOpen = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.solidSurface,
        scrimColor = colors.scrim,
        dragHandle = {
            Spacer(Modifier.padding(top = 16.dp, bottom = 10.dp).size(32.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(colors.outline))
        },
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.5f).imePadding()) {
            SearchField(query, { query = it }, placeholder = "Search symbol", modifier = Modifier.padding(horizontal = 16.dp))
            SubHeader(if (query.isBlank()) "Recent" else "Results", muted = true) {
                Tip("Opens the full search with every result and filters by type: crypto, stocks, ETFs, forex, indices, futures.") {
                    TextButton(onClick = { state.openSearch(SearchTarget.Chart, query) }) {
                        Text("See all", color = colors.accent, style = LocalTradebotType.current.tab)
                    }
                }
            }
            Column(Modifier.weight(1f).keepSheetInPlace().verticalScroll(rememberScrollState())) {
                SearchStatus(search, query, shown.isEmpty())
                shown.forEach { info ->
                    SymbolRow(info, state.quotes[info.symbol], onClick = {
                        state.chart(info)
                        state.pickerOpen = false
                    })
                }
            }
        }
    }
}

/**
 * Mockup "symbols" A: full-screen search with category chips; rows show price and change so the user can pick
 * without opening a chart. [target] decides whether a pick is charted or added to a watchlist.
 */
@Composable
fun SymbolSearchScreen(state: MarketsState, target: SearchTarget, initialQuery: String) {
    val colors = LocalTradebotColors.current
    var query by rememberSaveable(target) { mutableStateOf(initialQuery) }
    var category by rememberSaveable { mutableStateOf<SymbolCategory?>(null) }
    val search = rememberSearch(state, query)
    val shown = filterCategory(if (query.isBlank()) suggestions(state.watchlists) else search.matches, category)
    QuoteRows(state, shown)
    PlatformBackHandler(enabled = true) { state.closeSearch() }

    Column(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing)) {
        SearchField(
            query,
            { query = it },
            placeholder = when (target) {
                is SearchTarget.Watchlist -> "Add to ${state.watchlists.lists.getOrNull(target.list)?.name ?: "watchlist"}"
                is SearchTarget.Pick -> target.title
                SearchTarget.Chart -> "Search symbol"
            },
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
            autoFocus = true,
            leading = { TipIconButton(TbIcons.Back, "Back", "Closes the search without picking a symbol.", { state.closeSearch() }) },
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip("All", selected = category == null, onClick = { category = null }, tip = "Results of every type.")
            SymbolCategory.entries.forEach { c ->
                FilterChip(c.label, selected = category == c, onClick = { category = c }, tip = c.tip)
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (query.isBlank()) SubHeader("Recent and watched", muted = true)
            SearchStatus(search, query, shown.isEmpty())
            shown.forEach { info ->
                SymbolRow(info, state.quotes[info.symbol], onClick = { state.pick(target, info) }, avatar = true)
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SearchStatus(search: SearchResults, query: String, empty: Boolean) {
    val text = when {
        query.isBlank() -> null
        search.error != null -> search.error
        search.loading && empty -> "Searching…"
        empty && !search.loading -> "Nothing found for “${query.trim()}”"
        else -> null
    } ?: return
    Text(
        text,
        Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        color = LocalTradebotColors.current.muted,
        style = LocalTradebotType.current.secondary,
    )
}
