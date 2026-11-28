// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import androidx.compose.runtime.Composable

/** Small string settings that survive restarts (Android: SharedPreferences). */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

/** The app's [KeyValueStore]. */
@Composable
expect fun rememberKeyValueStore(): KeyValueStore

/** Calls [onBack] on the system back gesture while [enabled]. */
@Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)

/**
 * [epochMillis] in the device's time zone: "HH:mm" for [TimeStyle.Clock], "d MMM" for [TimeStyle.Day],
 * "d MMM HH:mm" for [TimeStyle.DayClock], "d MMM yyyy" for [TimeStyle.Date], "MMM yyyy" for [TimeStyle.Month].
 */
expect fun formatTime(epochMillis: Long, style: TimeStyle): String

enum class TimeStyle { Clock, Day, DayClock, Date, Month }
