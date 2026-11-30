// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import io.github.damarxrider.tradebot.alerts.EXTRA_SYMBOL

class MainActivity : ComponentActivity() {
    /** The symbol of a tapped alert notification, until the app has opened it on the chart. */
    private val launchSymbol = mutableStateOf<String?>(null)

    /** The text of a CSV shared to the app (Scalable's transaction export, #269), until the import screen took it. */
    private val sharedCsv = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            launchSymbol.value = intent.getStringExtra(EXTRA_SYMBOL)
            sharedCsv.value = readShared(intent)
        }
        setContent {
            App(
                launchSymbol = launchSymbol.value, onLaunchSymbolHandled = { launchSymbol.value = null },
                sharedCsv = sharedCsv.value, onSharedCsvHandled = { sharedCsv.value = null },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_SYMBOL)?.let { launchSymbol.value = it }
        readShared(intent)?.let { sharedCsv.value = it }
    }

    /** The first file of a share (ACTION_SEND / SEND_MULTIPLE) as text; null for anything else or a file over 20 MB. */
    private fun readShared(intent: Intent): String? {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return null
        val uri: Uri = when {
            Build.VERSION.SDK_INT >= 33 && intent.action == Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            Build.VERSION.SDK_INT >= 33 -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.firstOrNull()
            intent.action == Intent.ACTION_SEND -> @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.firstOrNull()
        } ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: return null
        return runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                val bytes = input.readBytes()
                if (bytes.size > 20 * 1024 * 1024) null else bytes.toString(Charsets.UTF_8)
            }
        }.getOrNull()
    }
}
