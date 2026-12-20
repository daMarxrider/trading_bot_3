// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.theme.solidSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.keepSheetInPlace
import io.github.damarxrider.tradebot.ui.formatFixed
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/**
 * Chart options as a bottom sheet (the desktop toolbar's type box, "vs" field, Line toggle and the log / auto-fit
 * corner buttons): the chart type, the symbols Compare and Ratio need, and the price scale.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChartOptionsSheet(settings: ChartSettings, charted: String, logBlocked: Boolean, onAddVersus: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    ModalBottomSheet(
        onDismissRequest = { settings.sheetOpen = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.solidSurface,
        scrimColor = colors.scrim,
        dragHandle = {
            Spacer(Modifier.padding(top = 16.dp, bottom = 10.dp).size(32.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(colors.outline))
        },
    ) {
        Column(Modifier.fillMaxWidth().keepSheetInPlace().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            SubHeader("Chart type")
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ChartType.entries.forEach { t -> FilterChip(t.label, settings.type == t, onClick = { settings.chooseType(t) }, tip = typeNote(t)) }
            }
            Text(
                typeNote(settings.type),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = colors.muted,
                style = type.secondary,
            )
            if (settings.type.needsOthers) {
                SubHeader(if (settings.type == ChartType.Ratio) "Divide by" else "Compare with", muted = true) {
                    Tip(if (settings.type == ChartType.Ratio) "Pick the symbol to divide $charted by." else "Pick a symbol to draw next to $charted, both as percent change.") {
                        TextButton(onClick = onAddVersus) { Text("Add symbol", color = colors.accent, style = type.tab) }
                    }
                }
                if (settings.versus.isEmpty()) {
                    Text(
                        if (settings.type == ChartType.Ratio) "Add the symbol to divide $charted by." else "Add symbols to compare $charted with.",
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        color = colors.muted,
                        style = type.secondary,
                    )
                }
                settings.versus.forEachIndexed { i, s ->
                    val unused = settings.type == ChartType.Ratio && i > 0
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(s, color = if (unused) colors.muted else colors.text, style = type.title)
                            if (unused) Text("Ratio uses only the first symbol", color = colors.muted, style = type.label)
                        }
                        TipIconButton(TbIcons.Close, "Remove $s", "Takes $s off this chart.", { settings.removeVersus(s) }, tint = colors.muted)
                    }
                }
            }
            SwitchRow(
                "Volume along the bottom",
                "Volume bars under the candles, in the price pane. For volume in a pane of its own, add the Volume indicator.",
                settings.volumeOverlay,
            ) { settings.chooseVolumeOverlay(it) }
            SubHeader("Data")
            SwitchRow(
                "Live candle",
                "The last candle follows the market: every 3 s for crypto, every 15 s for stocks. Off: every 20 s.",
                settings.live,
            ) { settings.chooseLive(it) }
            SwitchRow(
                "Events",
                "E, S and D under the candles for a stock's earnings, splits and ex-dividend dates; R, C, J and ! above them for " +
                    "high-impact rate decisions, CPI, jobs data and other releases. Long-press a candle to read them.",
                settings.events,
            ) { settings.chooseEvents(it) }
            Text("History", Modifier.padding(start = 16.dp, top = 8.dp), color = colors.text, style = type.title)
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    "Recent", settings.bars == null, onClick = { settings.chooseBars(null) },
                    tip = "One request's worth: the last 1,000 candles for crypto; for stocks 5 days of 1m up to 5 years of 1D. Loads fastest.",
                )
                ChartSettings.BAR_CHOICES.forEach { n ->
                    FilterChip(
                        "${formatFixed(n.toDouble(), 0)} candles", settings.bars == n, onClick = { settings.chooseBars(n) },
                        tip = "Loads the last ${formatFixed(n.toDouble(), 0)} candles. More history takes longer to load and gives long averages enough data.",
                    )
                }
            }
            Text(
                "Longer histories load page by page from Binance; Yahoo goes back to the listing for 1D and 1W only.",
                Modifier.padding(horizontal = 16.dp),
                color = colors.muted,
                style = type.secondary,
            )
            SubHeader("Price scale")
            SwitchRow(
                "Logarithmic",
                when {
                    settings.type == ChartType.Compare -> "Compare draws percent change, which can be below 0, so it stays linear."
                    logBlocked -> "Needs prices above 0, so this chart stays linear."
                    else -> "Equal percent moves take equal height. Good for long histories."
                },
                settings.log,
            ) { settings.chooseLog(it) }
            SwitchRow(
                "Auto-fit",
                "Fit the price axis to the candles on screen. Off: drag the chart or the price axis up and down to set it.",
                settings.autoFit,
            ) { settings.chooseAutoFit(it) }
        }
    }
}

private fun typeNote(t: ChartType): String = when (t) {
    ChartType.Candles -> "Open, high, low and close of each candle."
    ChartType.Line -> "The closes as one line."
    ChartType.HeikinAshi -> "Averaged candles: trends show as runs of one colour. Only the drawing changes; indicators use the real candles."
    ChartType.Renko -> "Bricks of one ATR that form only when the close moves a full brick. Time isn't an axis, so indicators are hidden."
    ChartType.Compare -> "Every symbol as percent change from the first time they all have."
    ChartType.Ratio -> "This symbol divided by another one, as candles. Indicators use the ratio."
}

@Composable
private fun SwitchRow(title: String, note: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = colors.text, style = type.title)
            Text(note, color = colors.muted, style = type.secondary)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

/**
 * The chart-corner toggles of the desktop ("↕" auto-fit and "log"), bottom-left over the volume bars: one tap to
 * switch the scale without opening the sheet.
 */
@Composable
fun ScaleToggles(settings: ChartSettings, logShown: Boolean, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (logShown) {
            Tip("Logarithmic price scale: equal percent moves take equal height. Good for long histories.", title = "Log") {
                CornerToggle("Log", settings.log, "Logarithmic price scale") { settings.chooseLog(!settings.log) }
            }
        }
        Tip("Fits the price axis to the candles on screen. Off: drag the price axis to set it yourself.", title = "Auto-fit") {
            CornerToggle("Auto", settings.autoFit, "Auto-fit the price axis") { settings.chooseAutoFit(!settings.autoFit) }
        }
    }
}

@Composable
private fun CornerToggle(label: String, on: Boolean, description: String, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val shape = RoundedCornerShape(6.dp)
    Row(
        Modifier.height(28.dp).clip(shape)
            .background(if (on) colors.accentContainer else colors.surfaceTop)
            .border(1.dp, if (on) colors.accentContainer else colors.outline, shape)
            .selectable(on, role = Role.Switch, onClick = onClick)
            .semantics { contentDescription = "$description, ${if (on) "on" else "off"}" }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = if (on) colors.onAccentContainer else colors.muted, style = LocalTradebotType.current.label)
    }
}
