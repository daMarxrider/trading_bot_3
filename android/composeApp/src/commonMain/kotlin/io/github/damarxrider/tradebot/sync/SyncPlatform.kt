// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.ktor.client.HttpClient

/** The desktop's discovery port (the desktop's `DISCOVERY_PORT`). */
const val DISCOVERY_PORT = 47811

/**
 * An HTTPS client that trusts exactly the certificate whose SHA-256 is [pin] (any host name: the desktop is reached
 * by its address). With [pin] null (pairing by code) it takes the first certificate it sees and reports its
 * fingerprint to [seen], for the code the user compares; every later request pins that one.
 */
expect fun createPinnedHttpClient(pin: String?, seen: (String) -> Unit = {}): HttpClient

/** Broadcasts the search on the LAN for [timeoutMs] and collects the desktops that answer. */
expect suspend fun discoverDesktops(timeoutMs: Long = 2_500): List<FoundDesktop>

/** This phone's name for the computer's list ("Google Pixel 8"). */
expect fun deviceName(): String

/**
 * The camera, looking for a QR code: [onCode] gets the first one read; [onUnavailable] why there's no camera (the
 * permission refused, none on the device), for the dialog to say.
 */
@androidx.compose.runtime.Composable
expect fun QrScanner(onCode: (String) -> Unit, onUnavailable: (String) -> Unit, modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier)
