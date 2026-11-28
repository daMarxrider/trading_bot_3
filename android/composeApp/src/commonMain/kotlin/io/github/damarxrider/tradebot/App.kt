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
import io.github.damarxrider.tradebot.shell.AppShell
import io.github.damarxrider.tradebot.shell.Page
import io.github.damarxrider.tradebot.shell.PagePlaceholder
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SymbolSearchScreen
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
    TradebotTheme(theme) {
        Box(Modifier.fillMaxSize()) {
            AppShell(themeChoice = theme, onThemeChoice = { theme = it }) { page, modifier ->
                when (page) {
                    Page.Chart -> ChartPage(markets, modifier)
                    else -> PagePlaceholder(page, modifier)
                }
            }
            // The full search screen covers the whole shell, as in the mockup (no app bar or navigation bar).
            markets.search?.let { (target, query) -> SymbolSearchScreen(markets, target, query) }
        }
    }
}
