// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.calendar

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import io.github.damarxrider.tradebot.ui.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.SubHeader

private val AHEADS = listOf(7, 14, 30, 90)
private val IMPACT_LABELS = listOf("high" to "High impact", "medium" to "Medium and up", "low" to "All impacts")
private val TOPIC_LABELS = listOf("" to "All kinds", "inflation" to "Inflation", "rates" to "Rates", "jobs" to "Jobs", "growth" to "Growth")

/** What the list shows, in one line: the period and impact, then whatever else differs from the start. */
internal fun CalendarState.summary(): String {
    val shows = listOfNotNull("Economic".takeIf { economic }, "Dividends".takeIf { dividends }, "Earnings".takeIf { earnings })
    return listOfNotNull(
        ("Next $ahead days" + if (back > 0) " and the past week" else "").takeIf { !monthView }, // the month has its own
        IMPACT_LABELS.firstOrNull { it.first == impact }?.second?.takeIf { economic },
        TOPIC_LABELS.firstOrNull { it.first == topic }?.second?.takeIf { economic && topic.isNotEmpty() },
        country?.takeIf { economic },
        if (defaultShows()) null else shows.joinToString(", ").ifEmpty { "nothing shown" },
    ).joinToString(" · ")
}

private fun CalendarState.defaultShows() = economic && dividends && !earnings

/** How many filters differ from the start; the releases' own filters don't count while releases are hidden. */
internal fun CalendarState.changedFilters(): Int = listOf(
    !defaultShows(),
    !monthView && ahead != 14,
    !monthView && back != 0,
    economic && impact != "high",
    economic && topic.isNotEmpty(),
    economic && country != null,
).count { it }

internal fun CalendarState.resetFilters() {
    economic = true
    dividends = true
    earnings = false
    ahead = 14
    back = 0
    impact = "high"
    topic = ""
    country = null
}

/** The summary line with the Filters button, which opens every choice in a sheet (#328, mockup B). */
@Composable
internal fun FilterLine(state: CalendarState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(state.summary(), Modifier.weight(1f), color = colors.muted, style = type.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val changed = state.changedFilters()
        TextButton(onClick = { open = true }) { Text(if (changed > 0) "Filters ($changed)" else "Filters", color = colors.accent) }
    }
    HorizontalDivider(color = colors.border)
    if (open) FilterSheet(state) { open = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterSheet(state: CalendarState, onDismiss: () -> Unit) {
    val colors = LocalTradebotColors.current
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Section("Show", "What the list holds. Releases move whole markets; dividends and earnings are those of your holdings and watchlists.") {
                FilterChip("Economic", state.economic, onClick = { state.economic = !state.economic })
                FilterChip("Dividends", state.dividends, onClick = { state.dividends = !state.dividends })
                FilterChip("Earnings", state.earnings, onClick = { state.earnings = !state.earnings })
            }
            if (!state.monthView) {
                Section("Period", "How far ahead the list reaches, and whether the last 7 days show too.") {
                    AHEADS.forEach { days -> FilterChip("Next $days days", state.ahead == days, onClick = { state.ahead = days }) }
                    FilterChip("With the past week", state.back > 0, onClick = { state.back = if (state.back > 0) 0 else 7 })
                }
            }
            if (state.economic) {
                Section("Impact", "High impact releases often move markets sharply, such as rate decisions, CPI and payrolls.") {
                    IMPACT_LABELS.forEach { (key, label) -> FilterChip(label, state.impact == key, onClick = { state.impact = key }) }
                }
                Section("Kind", "What a release is about.") {
                    TOPIC_LABELS.forEach { (key, label) -> FilterChip(label, state.topic == key, onClick = { state.topic = key }) }
                }
                val countries = state.events.orEmpty().map { it.country.uppercase() }.filter { it.isNotEmpty() }.distinct().sorted()
                if (countries.size > 1 || state.country != null) {
                    Section("Country", "The currency or country a release affects.") {
                        FilterChip("All countries", state.country == null, onClick = { state.country = null })
                        (countries + listOfNotNull(state.country)).distinct().forEach { c -> FilterChip(c, state.country == c, onClick = { state.country = c }) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { state.resetFilters() }) { Text("Reset", color = colors.accent) }
                Button(onClick = onDismiss, colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent)) { Text("Show releases") }
            }
        }
    }
}

@Composable
private fun Section(title: String, tip: String, chips: @Composable () -> Unit) {
    SubHeader(title, tip = tip)
    FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { chips() }
}
