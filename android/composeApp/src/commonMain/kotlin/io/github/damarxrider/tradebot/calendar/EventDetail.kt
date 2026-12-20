// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.calendar

import io.github.damarxrider.tradebot.theme.screenBackground
import io.github.damarxrider.tradebot.shell.READABLE_WIDTH
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import io.github.damarxrider.tradebot.ui.BackgroundLoad
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.data.EconDetail
import io.github.damarxrider.tradebot.data.EconEvent
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.Triangle

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** "14:30 UTC" of [time], whatever the phone's zone. */
internal fun utcClock(time: Long): String {
    val minutes = time.mod(86_400_000L) / 60_000L
    return "${(minutes / 60).toString().padStart(2, '0')}:${(minutes % 60).toString().padStart(2, '0')} UTC"
}

/** A table cell: text, and for a signed figure its direction (colour plus triangle). */
internal data class Cell(val text: String, val direction: Double? = null, val strong: Boolean = false)

@Composable
internal fun Signed(cell: Cell, modifier: Modifier = Modifier, header: Boolean = false) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        val d = cell.direction
        if (d != null && d != 0.0) {
            Triangle(pointsUp = d > 0, color = if (d > 0) colors.up else colors.down)
            Spacer(Modifier.width(4.dp))
        }
        Text(
            cell.text,
            color = if (header) colors.muted else colors.text,
            style = if (header) type.label else type.figure.copy(fontWeight = if (cell.strong) FontWeight.SemiBold else null),
        )
    }
}

@Composable
private fun Table(header: List<String>, rows: List<List<Cell>>) {
    val colors = LocalTradebotColors.current
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        header.forEach { Signed(Cell(it), Modifier.weight(1f), header = true) }
    }
    rows.forEach { row ->
        HorizontalDivider(color = colors.border)
        Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            row.forEach { Signed(it, Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, Modifier.padding(top = 20.dp, bottom = 6.dp), color = LocalTradebotColors.current.text, style = LocalTradebotType.current.body.copy(fontWeight = FontWeight.SemiBold))
}

/** The picked release as a full screen over the whole app, as mockup B draws it; nothing while none is picked. */
@Composable
fun EventScreen(state: CalendarState, onShowOnChart: (Long) -> Unit) {
    val e = state.picked ?: return
    val colors = LocalTradebotColors.current
    Box(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing)) {
        EventDetail(state, e, Modifier.align(Alignment.TopCenter).widthIn(max = READABLE_WIDTH).fillMaxSize()) { time ->
            state.picked = null
            onShowOnChart(time)
        }
    }
}

/** One release in full (#266, mockup B): figures, what it is, the last releases and how the chart's symbol moved. */
@Composable
internal fun EventDetail(state: CalendarState, e: EconEvent, modifier: Modifier, onShowOnChart: (Long) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val symbol = state.chartSymbol()
    PlatformBackHandler(enabled = true) { state.picked = null }
    BackgroundLoad("calendar.moves", e.key, symbol, state.stored) { state.loadMoves(e, symbol) }
    val now = state.time()
    val series = EconDetail.seriesFor(e)
    val unit = series?.unit.orEmpty()
    val actual = EconDetail.actual(e, state.values, now)
    val diff = EconDetail.surprise(actual, e.forecast, unit)
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        TextButton(onClick = { state.picked = null }) { Text("‹ Calendar") }
        Text(e.title, color = colors.text, style = type.body.copy(fontWeight = FontWeight.SemiBold, fontSize = type.body.fontSize * 1.35f))
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val tint = when (e.impact) { "high" -> colors.down; "medium" -> colors.warn; else -> colors.muted }
            Box(Modifier.size(8.dp).clip(CircleShape).background(tint))
            val kind = EconDetail.topic(e.title).takeIf { it != "other" }
            Text(listOfNotNull(e.country, "${e.impact} impact", kind).joinToString(" · "), color = colors.muted, style = type.secondary)
        }
        Text(
            "${formatTime(e.time, TimeStyle.Date)} · ${formatTime(e.time, TimeStyle.Clock)} your time · ${utcClock(e.time)}" +
                if (e.approx) " · expected date, from the schedule" else "",
            Modifier.padding(top = 8.dp), color = colors.muted, style = type.secondary,
        )
        Text(EconDetail.countdown(e.time, now), color = colors.accent, style = type.body.copy(fontWeight = FontWeight.SemiBold))
        HorizontalDivider(Modifier.padding(top = 12.dp), color = colors.border)
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                "Actual" to Cell(EconDetail.text(actual, unit), strong = true),
                "Forecast" to Cell(e.forecast.ifEmpty { "—" }, strong = true),
                "Previous" to Cell(e.previous.ifEmpty { "—" }, strong = true),
                "Surprise" to Cell(EconDetail.surpriseText(diff, unit), diff, strong = true),
            ).forEach { (name, cell) ->
                Column(Modifier.weight(1f)) {
                    Signed(Cell(name), header = true)
                    Signed(cell)
                }
            }
        }
        HorizontalDivider(color = colors.border)
        Button(
            onClick = { onShowOnChart(e.time) }, Modifier.padding(top = 12.dp), shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
        ) { Text("Show on chart") }
        val (what, markets) = EconDetail.about(e.title, e.country)
        if (what.isNotEmpty()) {
            Heading("What it is")
            Text(what, color = colors.text, style = type.body)
        }
        Text(markets, Modifier.padding(top = 8.dp), color = colors.text, style = type.body)
        Heading("Last releases")
        val releases = EconDetail.history(e, state.stored, state.values, now)
        if (releases.isEmpty()) {
            Text("None seen yet.", color = colors.muted, style = type.secondary)
        } else {
            Table(
                listOf("Released", "Actual", "Forecast", "Surprise"),
                releases.map { r ->
                    val released = r.time?.let { formatTime(it, TimeStyle.Day) } ?: "${MONTHS[r.month.substring(5).toInt() - 1]} figures"
                    listOf(Cell(released), Cell(r.actual), Cell(r.forecast), Cell(EconDetail.surpriseText(r.diff, unit), r.diff))
                },
            )
        }
        Heading("How $symbol moved")
        val moves = state.moves?.takeIf { it.first == e.key to symbol }?.second
        when {
            moves == null -> Text("Loading hourly candles …", color = colors.muted, style = type.secondary)
            moves.isEmpty() -> Text("No earlier release with a known time and hourly candles yet.", color = colors.muted, style = type.secondary)
            else -> {
                val (hour, day) = EconDetail.typical(moves)
                Table(
                    listOf("Released", "1 hour", "1 day"),
                    moves.map { m ->
                        listOf(Cell(formatTime(m.time, TimeStyle.Day)), moveCell(m.hour), moveCell(m.day))
                    } + listOf(listOf(Cell("Typical size", strong = true), Cell(size(hour), strong = true), Cell(size(day), strong = true))),
                )
            }
        }
        Text(
            (if (series != null) "Actual: ${EconDetail.SOURCE_NAMES.getValue(series.source)}, later revisions included." else "No official series for this release, so no actual value.") +
                " Forecasts exist only for weeks this app has seen.",
            Modifier.padding(vertical = 16.dp), color = colors.muted, style = type.label,
        )
    }
}

/** A move that rounds to nothing has no direction. */
private fun moveCell(v: Double?): Cell {
    val text = EconDetail.percent(v)
    return Cell(text, v?.takeIf { text != "0.0%" })
}

private fun size(v: Double?): String = EconDetail.percent(v).removePrefix("+")

