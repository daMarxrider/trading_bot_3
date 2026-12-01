// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.news

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import kotlinx.coroutines.CancellationException
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private sealed interface SymbolNewsState {
    data object Loading : SymbolNewsState
    data class Loaded(val report: NewsReport) : SymbolNewsState
    data class Failed(val message: String) : SymbolNewsState
}

/**
 * Mockup "News" variant B, for the chart's info sheet: the headlines about [symbol] only, each with the price
 * change since it was published ([changeSince], supplied by market data). Fetches the feeds itself; tapping a
 * headline calls [onOpenItem] (e.g. to show [NewsReader]).
 */
@Composable
fun SymbolNews(
    symbol: String,
    changeSince: PriceChangeSince,
    onOpenItem: (NewsItem) -> Unit,
    modifier: Modifier = Modifier,
    repository: NewsRepository = NewsService.repository,
) {
    val state by produceState<SymbolNewsState>(SymbolNewsState.Loading, symbol, repository) {
        value = try {
            SymbolNewsState.Loaded(repository.fetch(listOf(symbol)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SymbolNewsState.Failed(e.message ?: e::class.simpleName ?: "failed")
        }
    }
    when (val s = state) {
        SymbolNewsState.Loading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        is SymbolNewsState.Failed -> SheetMessage("Couldn't load news: ${s.message}", modifier)
        is SymbolNewsState.Loaded -> {
            val items = s.report.items.filter { symbol in it.symbols }
            if (items.isEmpty()) {
                SheetMessage(if (s.report.errors.isEmpty()) "No recent headlines for $symbol." else "No headlines: the news sources didn't load.", modifier)
            } else {
                SymbolNewsList(symbol, items, changeSince, onOpenItem, modifier)
            }
        }
    }
}

/** The list of [SymbolNews] for headlines already at hand. */
@Composable
fun SymbolNewsList(
    symbol: String,
    items: List<NewsItem>,
    changeSince: PriceChangeSince,
    onOpenItem: (NewsItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalTradebotColors.current
    val now by rememberNow()
    LazyColumn(modifier.fillMaxSize()) {
        itemsIndexed(items, key = { _, item -> item.url }) { i, item ->
            if (i > 0) Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.grid))
            SymbolNewsRow(symbol, item, now, changeSince, onOpenItem)
        }
    }
}

/** Mockup B row: source and age, the headline, and "since" with the change since publish on the right. */
@Composable
private fun SymbolNewsRow(symbol: String, item: NewsItem, now: Instant, changeSince: PriceChangeSince, onOpenItem: (NewsItem) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val change by produceState<Double?>(null, symbol, item.published, changeSince) {
        value = try {
            changeSince.percentSince(symbol, item.published)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { // no price for that time: show a dash, the headline still counts
            null
        }
    }
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpenItem(item) }.padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(sourceLine(item, now), color = colors.muted, style = type.label, maxLines = 1)
            Text(item.title, color = colors.text, style = type.sheetHeadline)
        }
        io.github.damarxrider.tradebot.ui.Tip("How much the price has moved since the headline was published.", title = "Since") {
            Column(horizontalAlignment = Alignment.End) {
                Text("since", color = colors.muted, style = type.label)
                ChangeText(change ?: Double.NaN)
            }
        }
    }
}

@Composable
private fun SheetMessage(text: String, modifier: Modifier) {
    Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, color = LocalTradebotColors.current.muted, style = LocalTradebotType.current.secondary, textAlign = TextAlign.Center)
    }
}
