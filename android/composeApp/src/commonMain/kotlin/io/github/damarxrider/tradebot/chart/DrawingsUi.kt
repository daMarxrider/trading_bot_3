// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.theme.solid
import io.github.damarxrider.tradebot.ui.DialogTitle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

private fun DrawTool.icon(): ImageVector = when (this) {
    DrawTool.Trend -> TbIcons.Trend
    DrawTool.Level -> TbIcons.HLine
    DrawTool.Time -> TbIcons.VLine
    DrawTool.Zone -> TbIcons.Rect
    DrawTool.Fib -> TbIcons.Fib
    DrawTool.Note -> TbIcons.Text
    DrawTool.Measure -> TbIcons.Ruler
}

/**
 * The slim tool rail on the chart's left edge (mockup "chart" B): the seven tools and the magnet, sized so all of
 * them fit beside a 330 dp chart (a 360 x 792 dp phone); it scrolls on anything shorter. Tapping the chosen tool
 * again puts it away (no separate cursor), and "Clear all" lives in "On this chart".
 */
@Composable
fun DrawingRail(state: DrawingsState, modifier: Modifier = Modifier) {
    Column(
        modifier.width(52.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        DrawTool.entries.forEach { t ->
            Tip(t.tip, title = t.label) {
                RailButton(t.icon(), t.label, state.tool == t) { state.chooseTool(if (state.tool == t) null else t) }
            }
        }
        Tip("Points you place snap to the nearest candle's open, high, low or close, so lines meet the price exactly.", title = "Magnet") {
            RailButton(TbIcons.Magnet, "Magnet: snap to the candle's open, high, low or close", state.magnet) { state.chooseMagnet(!state.magnet) }
        }
    }
}

@Composable
private fun RailButton(icon: ImageVector, description: String, on: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    Box(
        Modifier.size(44.dp, 38.dp).clip(RoundedCornerShape(10.dp))
            .background(if (on) colors.accentContainer else colors.bg.copy(alpha = 0f))
            .selectable(on, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = when {
                !enabled -> colors.muted.copy(alpha = 0.4f)
                on -> colors.onAccentContainer
                else -> colors.muted
            },
            modifier = Modifier.size(20.dp),
        )
    }
}

/** What the chosen tool wants next, over the chart's top-left corner. */
@Composable
fun ToolHint(tool: DrawTool, modifier: Modifier = Modifier) {
    val colors = LocalTradebotColors.current
    Text(
        "${tool.label}: ${tool.hint.replaceFirstChar { it.lowercase() }}",
        modifier.clip(RoundedCornerShape(6.dp)).background(colors.solid(colors.surfaceTop)).padding(horizontal = 8.dp, vertical = 4.dp),
        color = colors.text,
        style = LocalTradebotType.current.label,
    )
}

/**
 * Actions for the selected drawing, over the chart's lower edge (so it doesn't cover what was just drawn): colours (the series palette), edit text (notes),
 * delete, and done. Handles on the drawing itself move its points.
 */
@Composable
fun SelectionBar(state: DrawingsState, modifier: Modifier = Modifier) {
    val colors = LocalTradebotColors.current
    val d = state.selected?.let { state.items.getOrNull(it) } ?: return
    Row(
        modifier.clip(RoundedCornerShape(12.dp)).background(colors.solid(colors.surfaceTop)).border(1.dp, colors.border, RoundedCornerShape(12.dp))
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // the swatches scroll so the buttons always fit, even on a 360 dp phone with the rail open
        Row(
            Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState()).padding(start = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            (listOf(colors.accent) + colors.series).map { it.toHex() }.distinct().forEach { hex ->
                val c = parseHex(hex, colors.accent)
                val on = hex.equals(d.color, ignoreCase = true)
                Box(
                    Modifier.size(26.dp).clip(CircleShape).background(c)
                        .border(if (on) 3.dp else 0.dp, if (on) colors.text else c, CircleShape)
                        .clickable(role = Role.Button) { state.recolor(hex) }
                        .semantics { contentDescription = "Colour $hex${if (on) ", chosen" else ""}" },
                )
            }
        }
        if (d is Drawing.Note) {
            TipIconButton(TbIcons.Text, "Edit note", "Change the note's text.", { state.editNote() }, tint = colors.muted)
        }
        TipIconButton(TbIcons.Trash, "Delete drawing", "Removes this drawing from the chart.", { state.delete() }, tint = colors.muted)
        TipIconButton(TbIcons.Check, "Done", "Deselects the drawing. Your changes are already saved.", { state.deselect() }, tint = colors.accent)
    }
}

/** Asks for a note's text (new note or edit). */
@Composable
fun NoteDialog(initial: String, onDone: (String?) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { DialogTitle(if (initial.isEmpty()) "New note" else "Edit note") },
        text = { OutlinedTextField(value = text, onValueChange = { text = it.take(200) }, label = { Text("Note") }) },
        confirmButton = { TextButton(onClick = { onDone(text) }, enabled = text.isNotBlank()) { Text(if (initial.isEmpty()) "Add" else "Save") } },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text("Cancel") } },
    )
}

/** Confirms clearing every drawing of [symbol]. */
@Composable
fun ClearDrawingsDialog(symbol: String, count: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitle("Clear drawings?") },
        text = { Text("Removes all $count drawing${if (count == 1) "" else "s"} of $symbol on every timeframe.") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Clear") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
