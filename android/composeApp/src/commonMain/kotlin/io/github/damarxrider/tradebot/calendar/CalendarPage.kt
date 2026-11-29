// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.backtest.ChipRow
import io.github.damarxrider.tradebot.data.EconCalendar
import io.github.damarxrider.tradebot.data.EconEvent
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType

/** The calendar page's choices, kept while the app runs. */
class CalendarState(val calendar: EconCalendar, private val now: () -> Long) {
    var ahead by mutableStateOf(14)
    var back by mutableStateOf(0)
    var impact by mutableStateOf("high")
    var country by mutableStateOf<String?>(null)
    var events by mutableStateOf<List<EconEvent>?>(null)
        private set
    var loading by mutableStateOf(false)
        private set

    suspend fun load() {
        loading = true
        try {
            val t = now()
            events = calendar.load(t - back * 86_400_000L, t + ahead * 86_400_000L, impact)
        } finally {
            loading = false
        }
    }

    val shown: List<EconEvent> get() = events.orEmpty().filter { country == null || it.country.equals(country, ignoreCase = true) }
}

/**
 * The economic calendar (desktop `tradebot calendar`, #167): CPI, rate decisions, jobs data and other releases with
 * their impact, from the Forex Factory weekly feed (kept, so it grows) plus the Fed's decision days and the jobs
 * report rule (marked ~). Times are this phone's time.
 */
@Composable
fun CalendarPage(state: CalendarState, modifier: Modifier = Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    LaunchedEffect(state.ahead, state.back, state.impact) { state.load() }
    Column(modifier) {
        val aheads = listOf(7, 14, 30, 90)
        ChipRow(aheads.map { "Next $it days" }, aheads.indexOf(state.ahead).coerceAtLeast(0)) { state.ahead = aheads[it] }
        val impacts = listOf("high" to "High impact", "medium" to "Medium and up", "low" to "All")
        ChipRow(impacts.map { it.second }, impacts.indexOfFirst { it.first == state.impact }) { state.impact = impacts[it].first }
        ChipRow(listOf("Upcoming", "With the past week"), if (state.back == 0) 0 else 1) { state.back = if (it == 0) 0 else 7 }
        val countries = state.events.orEmpty().map { it.country.uppercase() }.filter { it.isNotEmpty() }.distinct().sorted()
        if (countries.size > 1) {
            val labels = listOf<String?>(null) + countries
            ChipRow(labels.map { it ?: "All countries" }, labels.indexOf(state.country).coerceAtLeast(0)) { state.country = labels[it] }
        }
        if (state.loading && state.events == null) CircularProgressIndicator(Modifier.padding(24.dp).size(28.dp), strokeWidth = 2.dp)
        val shown = state.shown
        if (state.events != null && shown.isEmpty()) {
            Text("No events in this period.", Modifier.padding(16.dp), color = colors.muted, style = type.secondary)
        }
        LazyColumn(Modifier.weight(1f)) {
            shown.groupBy { formatTime(it.time, TimeStyle.Date) }.forEach { (day, evs) ->
                item(key = "d$day") {
                    Text(day, Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp), color = colors.accent, style = type.tab)
                }
                items(evs, key = { "${it.time}|${it.title}|${it.country}" }) { e ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.Top) {
                        Text(formatTime(e.time, TimeStyle.Clock) + if (e.approx) "~" else "", Modifier.width(56.dp), color = colors.muted, style = type.figure)
                        Column(Modifier.weight(1f)) {
                            Text(e.title, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium))
                            val extra = listOfNotNull(e.forecast.takeIf { it.isNotEmpty() }?.let { "forecast $it" }, e.previous.takeIf { it.isNotEmpty() }?.let { "previous $it" })
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val c = when (e.impact) { "high" -> colors.down; "medium" -> colors.warn; else -> colors.muted }
                                Box(Modifier.size(8.dp).clip(CircleShape).background(c))
                                Text((listOf(e.country, "${e.impact} impact") + extra).filter { it.isNotEmpty() }.joinToString(" · "), color = colors.muted, style = type.secondary)
                            }
                        }
                    }
                }
            }
            item {
                Text(
                    "From the Forex Factory weekly feed (each fetch is kept, so the calendar grows) plus the Fed's decision days and the US jobs report rule; ~ marks a date that may shift. Stay flat around them in Backtest with the event blackout.",
                    Modifier.padding(16.dp), color = colors.muted, style = type.label,
                )
            }
        }
    }
}
