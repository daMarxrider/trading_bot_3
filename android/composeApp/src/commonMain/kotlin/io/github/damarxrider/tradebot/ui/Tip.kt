// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import io.github.damarxrider.tradebot.theme.solid
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.RichTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.glossary.Glossary
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.graphics.Color
import io.github.damarxrider.tradebot.theme.EdgeShape
import io.github.damarxrider.tradebot.theme.PopupKind
import io.github.damarxrider.tradebot.theme.edgeSheet

/**
 * Shows [text] when [content] is long-pressed, or hovered with a mouse (Chromebook, DeX), like the desktop's tooltips
 * (#300). It stays open until the next tap, so a long explanation can be read. Null or blank [text] shows only
 * [content]. Put the layout modifiers (weight, fillMaxWidth) on [modifier]: the tooltip anchor wraps [content].
 *
 * Don't wrap something that uses long-press itself (watchlist tabs, chart gestures, drag handles).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Tip(text: String?, modifier: Modifier = Modifier, title: String? = null, content: @Composable () -> Unit) {
    if (text.isNullOrBlank()) {
        androidx.compose.foundation.layout.Box(modifier) { content() }
        return
    }
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    // TooltipBox doesn't put its modifier on its outermost node, so weight() would be lost: the Box carries it, and
    // passes a fixed size (a weighted tab) on to the content
    androidx.compose.foundation.layout.Box(modifier, propagateMinConstraints = true) { TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = {
            val edge = colors.edge // a distressed theme (#391): the tooltip is a small torn or chipped slip
            RichTooltip(
                modifier = if (edge != null) {
                    Modifier.widthIn(max = 300.dp).edgeSheet(colors, PopupKind.Tip).padding(edge.pad(PopupKind.Tip).dp)
                } else {
                    Modifier.widthIn(max = 300.dp).border(1.dp, colors.outline, RoundedCornerShape(8.dp))
                },
                title = title?.let { { Text(it, style = type.secondary.copy(fontWeight = FontWeight.SemiBold)) } },
                shape = if (edge != null) EdgeShape(edge, PopupKind.Tip) else RoundedCornerShape(8.dp),
                // a shadow would darken the painted sheet: the surface over it is see-through
                tonalElevation = 0.dp,
                shadowElevation = if (edge != null) 0.dp else 3.dp, // material's default: elevation level 2
                colors = TooltipDefaults.richTooltipColors(
                    containerColor = if (edge != null) Color.Transparent else colors.solid(colors.surfaceTop),
                    contentColor = colors.text,
                    titleContentColor = colors.text,
                ),
            ) { Text(text, style = type.secondary) }
        },
        state = rememberTooltipState(isPersistent = true),
        content = content,
    ) }
}

/** [Tip] with the glossary's explanation of [key] (desktop `explain`), titled with the term. */
@Composable
fun GlossaryTip(key: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    Tip(Glossary.explain(key), modifier, Glossary.title(key), content)

/** [Tip] with the glossary's explanation of a label as shown ("Max drawdown", "Win rate"). */
@Composable
fun LabelTip(label: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    Tip(Glossary.explainLabel(label), modifier, label, content)
