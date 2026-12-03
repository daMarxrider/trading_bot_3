// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType

private const val DAY_MS = 86_400_000L
private val WEEKDAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

/** The weeks of the month holding [first] (its 1st), Monday first, with the neighbouring months' days around it. */
internal fun monthWeeks(first: Day): List<List<Day>> {
    val start = first.plusDays(-first.weekday)
    val next = if (first.month == 12) Day(first.year + 1, 1, 1) else Day(first.year, first.month + 1, 1)
    val weeks = (next.epochDay - start.epochDay + 6) / 7
    return (0 until weeks.toInt()).map { w -> (0..6).map { start.plusDays(w * 7 + it) } }
}

internal fun Day.firstOfMonth(): Day = Day(year, month, 1)

internal fun Day.plusMonths(n: Int): Day {
    val months = year * 12 + (month - 1) + n
    return Day(months.floorDiv(12), months.mod(12) + 1, 1)
}

/** The local date of [time] as the lists print it; a [Day]'s is that of its noon (UTC), the same date in any zone. */
internal fun dateKey(time: Long): String = formatTime(time, TimeStyle.Date)

internal fun Day.key(): String = dateKey(epochDay * DAY_MS + DAY_MS / 2)

/** List or month (#330). */
@Composable
internal fun ViewSwitch(state: CalendarState) {
    val colors = LocalTradebotColors.current
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        listOf(false to "List", true to "Month").forEachIndexed { i, (month, label) ->
            SegmentedButton(
                selected = state.monthView == month, onClick = { state.showMonth(month) },
                shape = SegmentedButtonDefaults.itemShape(i, 2), icon = {},
                colors = SegmentedButtonDefaults.colors(
                    activeContainerColor = colors.accentContainer, activeContentColor = colors.onAccentContainer,
                    inactiveContentColor = colors.text,
                ),
            ) { Text(label) }
        }
    }
}

/**
 * The whole month at once (mockup A): dots say how much is on each day (high impact, medium, D dividends, E
 * earnings); tapping a day unfolds its releases and company dates under its week, tapping again closes it.
 */
@Composable
internal fun MonthView(state: CalendarState, rows: List<CalRow>, modifier: Modifier, onOpenAt: (String, Day) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val byDay = rows.groupBy { dateKey(it.time) }
    val today = dateKey(state.time())
    LazyColumn(modifier) {
        item(key = "month") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { state.turnMonth(-1) }, Modifier.semantics { contentDescription = "Previous month" }) { Text("‹", color = colors.accent, style = type.appBarTitle) }
                Text(formatTime(state.month.epochDay * DAY_MS + DAY_MS / 2, TimeStyle.Month), Modifier.weight(1f), color = colors.text, style = type.body.copy(fontWeight = FontWeight.SemiBold), textAlign = TextAlign.Center)
                TextButton(onClick = { state.turnMonth(1) }, Modifier.semantics { contentDescription = "Next month" }) { Text("›", color = colors.accent, style = type.appBarTitle) }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
                WEEKDAYS.forEach { Text(it, Modifier.weight(1f), color = colors.muted, style = type.label, textAlign = TextAlign.Center) }
            }
        }
        monthWeeks(state.month).forEach { week ->
            item(key = "w${week.first()}") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
                    week.forEach { day ->
                        DayCell(day, byDay[day.key()].orEmpty(), inMonth = day.month == state.month.month, today = day.key() == today, selected = day == state.selectedDay, Modifier.weight(1f)) {
                            state.selectedDay = if (state.selectedDay == day) null else day
                        }
                    }
                }
            }
            val open = state.selectedDay?.takeIf { it in week } ?: return@forEach
            val items = byDay[open.key()].orEmpty()
            item(key = "open$open") {
                HorizontalDivider(color = colors.border)
                Row(Modifier.fillMaxWidth().background(colors.surface).padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("${WEEKDAYS[open.weekday]} ${open.key()}", color = colors.text, style = type.body.copy(fontWeight = FontWeight.SemiBold))
                    Text(if (items.isEmpty()) "nothing" else if (items.size == 1) "1 item" else "${items.size} items", color = colors.muted, style = type.secondary)
                }
            }
            items(items, key = { rowKey(it) }) { r ->
                Box(Modifier.fillMaxWidth().background(colors.surface)) {
                    when (r) {
                        is CalRow.Econ -> EconRow(r.e, state) { state.picked = r.e }
                        is CalRow.Company -> CompanyRow(r.c, state.held[r.c.symbol]) { onOpenAt(r.c.symbol, r.c.day) }
                    }
                }
            }
            item(key = "close$open") { HorizontalDivider(color = colors.border) }
        }
        item {
            Text(
                "Releases of weeks the app hasn't seen yet are only the Fed's decision days and the US jobs reports.",
                Modifier.padding(16.dp), color = colors.muted, style = type.label,
            )
        }
    }
}

@Composable
private fun DayCell(day: Day, rows: List<CalRow>, inMonth: Boolean, today: Boolean, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val shape = RoundedCornerShape(8.dp)
    val releases = rows.filterIsInstance<CalRow.Econ>()
    val company = rows.filterIsInstance<CalRow.Company>()
    Column(
        modifier.height(52.dp).clip(shape)
            .then(if (selected) Modifier.background(colors.surface).border(1.dp, colors.accent, shape) else Modifier)
            .then(if (inMonth) Modifier.clickable(onClickLabel = "Show the day", onClick = onClick) else Modifier.alpha(0.4f))
            .semantics { contentDescription = "${day.key()}, ${releases.size} releases, ${company.size} company dates" }
            .padding(top = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(if (today) Modifier.size(22.dp).clip(CircleShape).background(colors.accent) else Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            Text("${day.day}", color = if (today) colors.onAccent else colors.text, style = type.secondary)
        }
        if (inMonth) {
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                releases.take(3).forEach { r ->
                    val tint = when (r.e.impact) { "high" -> colors.down; "medium" -> colors.warn; else -> colors.muted }
                    Box(Modifier.size(6.dp).clip(CircleShape).background(tint))
                }
                if (releases.size > 3) Text("+${releases.size - 3}", color = colors.muted, style = type.label)
                if (company.any { it.c.kind != "earnings" }) Text("D", color = colors.accent, style = type.label.copy(fontWeight = FontWeight.Bold))
                if (company.any { it.c.kind == "earnings" }) Text("E", color = colors.warn, style = type.label.copy(fontWeight = FontWeight.Bold))
            }
        }
    }
}
