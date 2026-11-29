// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.github.damarxrider.tradebot.data.FundamentalsParser
import io.github.damarxrider.tradebot.data.Snapshot
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.SubHeader
import kotlin.time.Clock

/**
 * The Info tab (desktop sidebar "Info", #165): valuation, margins, growth and dividend yield of a stock, then its
 * next and past earnings, split and ex-dividend dates. Growth figures carry a direction: colour plus a triangle.
 */
@Composable
internal fun InfoPanel(symbol: String, client: FundamentalsClient, active: Boolean) {
    if (!FundamentalsParser.supported(symbol)) {
        Note("No fundamentals for $symbol. Yahoo has them for stocks and ETFs, not for crypto pairs, indices or ratios.")
        return
    }
    var snap by remember(symbol) { mutableStateOf<Snapshot?>(null) }
    LaunchedEffect(symbol, active) { if (active && snap == null) snap = client.load(symbol) }
    val s = snap
    when {
        s == null -> Note("Loading $symbol's fundamentals…")
        !s.fundamentals.hasData && s.events.isEmpty() -> Note("Couldn't load $symbol's fundamentals. ${s.error}")
        else -> Facts(s)
    }
}

@Composable
private fun Facts(s: Snapshot) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val f = s.fundamentals
    val today = Day.ofMillis(Clock.System.now().toEpochMilliseconds())
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        val header = listOf(f.name, f.sector, f.currency).filter { it.isNotEmpty() }.joinToString(" · ")
        if (header.isNotEmpty()) Text(header, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.muted, style = type.secondary)
        if (s.error.isNotEmpty()) {
            Text("Not updated: ${s.error}", Modifier.padding(horizontal = 16.dp), color = colors.warn, style = type.label)
        }
        for ((label, value, kind) in f.fields) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, Modifier.weight(1f), color = colors.muted, style = type.body)
                if (label.endsWith("growth") && value != null) {
                    ChangeText(value * 100, decimals = 1, style = type.figure)
                } else {
                    Text(FundamentalsParser.format(kind, value), color = colors.text, style = type.figure)
                }
            }
        }
        val upcoming = s.events.filter { it.day >= today }.sortedBy { it.day }
        val past = s.events.filter { it.day < today }.sortedByDescending { it.day }.take(12)
        if (upcoming.isNotEmpty()) SubHeader("Next")
        upcoming.forEach { EventRow(it.label, it.day, "in ${it.day.epochDay - today.epochDay} days") }
        if (past.isNotEmpty()) SubHeader("Past")
        past.forEach { EventRow(it.label, it.day, null) }
    }
}

@Composable
private fun EventRow(label: String, day: Day, note: String?) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, Modifier.weight(1f), color = colors.text, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            formatTime(day.epochDay * 86_400_000L + 12 * 3_600_000L, TimeStyle.Date) + (note?.let { " · $it" } ?: ""),
            color = colors.muted,
            style = type.label,
        )
    }
}
