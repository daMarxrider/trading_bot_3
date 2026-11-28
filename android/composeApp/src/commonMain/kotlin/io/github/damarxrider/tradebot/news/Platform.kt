// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.news

import androidx.compose.runtime.Composable
import io.ktor.client.HttpClient

/** The HTTP client the feeds are fetched with (platform engine, with timeouts). */
expect fun createNewsHttpClient(): HttpClient

/** Calls [onBack] on the system back gesture while [enabled]. */
@Composable
expect fun NewsBackHandler(enabled: Boolean, onBack: () -> Unit)

/** A function that opens the platform share sheet for a text (title and link). */
@Composable
expect fun rememberShareText(): (String) -> Unit
