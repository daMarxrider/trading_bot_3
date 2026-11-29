// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import io.github.damarxrider.tradebot.alerts.EXTRA_SYMBOL

class MainActivity : ComponentActivity() {
    /** The symbol of a tapped alert notification, until the app has opened it on the chart. */
    private val launchSymbol = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) launchSymbol.value = intent.getStringExtra(EXTRA_SYMBOL)
        setContent { App(launchSymbol = launchSymbol.value, onLaunchSymbolHandled = { launchSymbol.value = null }) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_SYMBOL)?.let { launchSymbol.value = it }
    }
}
