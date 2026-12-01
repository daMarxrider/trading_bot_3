// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.damarxrider.tradebot.shell.windowIsCompactHeight

/**
 * A scrolling form with its main actions (Run, Evolve, Review order): pinned under the form when there is height, and
 * the form's last rows on a phone on its side (#287), where a pinned bar would take a quarter of the screen.
 * [scroll] goes on the scrolling column (e.g. `imePadding`).
 */
@Composable
fun ScrollWithActions(
    modifier: Modifier,
    scroll: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
    actions: @Composable ColumnScope.() -> Unit,
) {
    if (windowIsCompactHeight()) {
        Column(modifier.verticalScroll(rememberScrollState()).then(scroll)) {
            content()
            actions()
        }
    } else {
        Column(modifier) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).then(scroll), content = content)
            actions()
        }
    }
}
