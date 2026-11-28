// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.shell.AppShell
import io.github.damarxrider.tradebot.theme.ThemeChoice
import io.github.damarxrider.tradebot.theme.TradebotTheme

/** Root of the shared UI; each platform's entry point (Android: MainActivity) only calls this. */
@Composable
fun App() {
    // Not persisted yet: the Settings page (later step of #234) will store it.
    var theme by rememberSaveable { mutableStateOf(ThemeChoice.System) }
    TradebotTheme(theme) {
        AppShell(themeChoice = theme, onThemeChoice = { theme = it })
    }
}
