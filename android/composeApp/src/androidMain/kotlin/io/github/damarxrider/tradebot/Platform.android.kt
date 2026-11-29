// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The app's settings file; the background alert worker reads the same one. */
internal class PreferencesStore(context: Context) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences("tradebot", Context.MODE_PRIVATE)
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String) = prefs.edit().putString(key, value).apply()
}

@Composable
actual fun rememberKeyValueStore(): KeyValueStore {
    val context = LocalContext.current
    return remember(context) { PreferencesStore(context) }
}

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) = BackHandler(enabled, onBack)

private val formatters = TimeStyle.entries.associateWith { style ->
    val pattern = when (style) {
        TimeStyle.Clock -> "HH:mm"
        TimeStyle.Day -> "d MMM"
        TimeStyle.DayClock -> "d MMM HH:mm"
        TimeStyle.Date -> "d MMM yyyy"
        TimeStyle.Month -> "MMM yyyy"
    }
    DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH) // the app's copy is English, so are month names
}

actual fun formatTime(epochMillis: Long, style: TimeStyle): String =
    formatters.getValue(style).format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
