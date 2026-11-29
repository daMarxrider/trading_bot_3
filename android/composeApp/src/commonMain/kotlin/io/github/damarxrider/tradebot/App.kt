// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.github.damarxrider.tradebot.chart.ChartPage
import io.github.damarxrider.tradebot.data.createHttpClient
import io.github.damarxrider.tradebot.data.createMarketData
import io.github.damarxrider.tradebot.news.NewsPage
import io.github.damarxrider.tradebot.scanner.ScanSetupScreen
import io.github.damarxrider.tradebot.scanner.ScannerPage
import io.github.damarxrider.tradebot.scanner.ScannerState
import io.github.damarxrider.tradebot.shell.AppShell
import io.github.damarxrider.tradebot.shell.Page
import io.github.damarxrider.tradebot.shell.PagePlaceholder
import io.github.damarxrider.tradebot.studies.ActiveStudiesScreen
import io.github.damarxrider.tradebot.studies.StudiesState
import io.github.damarxrider.tradebot.studies.StudyFormScreen
import io.github.damarxrider.tradebot.studies.StudySheet
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SymbolSearchScreen
import io.github.damarxrider.tradebot.symbols.infoFor
import io.github.damarxrider.tradebot.symbols.quoteLookup
import io.github.damarxrider.tradebot.symbols.watchedSymbols
import io.github.damarxrider.tradebot.theme.ThemeChoice
import io.github.damarxrider.tradebot.theme.TradebotTheme

/** Root of the shared UI; each platform's entry point (Android: MainActivity) only calls this. */
@Composable
fun App() {
    // Not persisted yet: the Settings page (later step of #234) will store it.
    var theme by rememberSaveable { mutableStateOf(ThemeChoice.System) }
    val http = remember { createHttpClient() }
    DisposableEffect(http) { onDispose { http.close() } }
    val store = rememberKeyValueStore()
    val markets = remember(http, store) { MarketsState(createMarketData(http), store) }
    val studies = remember(store) { StudiesState(store) }
    val scanner = remember(markets, store) { ScannerState(markets.market, store) }
    TradebotTheme(theme) {
        Box(Modifier.fillMaxSize()) {
            AppShell(themeChoice = theme, onThemeChoice = { theme = it }) { page, modifier, openPage ->
                when (page) {
                    Page.Chart -> ChartPage(markets, studies, modifier)
                    Page.Scanner -> ScannerPage(
                        scanner,
                        markets,
                        onOpenSymbol = { symbol ->
                            markets.chart(markets.infoFor(symbol))
                            openPage(Page.Chart)
                        },
                        modifier = modifier,
                    )
                    Page.News -> NewsPage(
                        onOpenSymbol = { symbol ->
                            markets.chart(markets.infoFor(symbol))
                            openPage(Page.Chart)
                        },
                        modifier = modifier,
                        watchlist = markets.watchedSymbols,
                        quotes = remember(markets) { markets.quoteLookup() },
                    )
                    else -> PagePlaceholder(page, modifier)
                }
            }
            // Full screens cover the whole shell, as in the mockups (no app bar or navigation bar).
            markets.search?.let { (target, query) -> SymbolSearchScreen(markets, target, query) }
            if (scanner.setupOpen) ScanSetupScreen(scanner, markets.watchlists)
            if (studies.listOpen) ActiveStudiesScreen(studies)
            studies.form?.let { StudyFormScreen(studies, it) }
            if (studies.sheetOpen) StudySheet(studies)
        }
    }
}
