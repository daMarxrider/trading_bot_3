// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.caps
import io.github.damarxrider.tradebot.theme.corner
import io.github.damarxrider.tradebot.theme.LocalTradebotType

/** Mockup `.chip`: 32 dp, 8 dp corners, outline border; selected = accent container, no border. */
@Composable
fun FilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    bold: Boolean = false,
    trailing: ImageVector? = null,
    tip: String? = null,
) = Tip(tip, modifier) {
    val colors = LocalTradebotColors.current
    val shape = RoundedCornerShape(colors.corner(8f).dp)
    val content = if (selected) colors.onAccentContainer else colors.text
    Row(
        Modifier.height(32.dp).clip(shape)
            .then(if (selected) Modifier.background(colors.accentContainer) else Modifier.border(1.dp, colors.outline, shape))
            .selectable(selected = selected, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val style = LocalTradebotType.current.chip
        Text(label, color = content, style = if (bold) style.copy(fontWeight = FontWeight.SemiBold) else style, maxLines = 1)
        if (trailing != null) Icon(trailing, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
    }
}

/**
 * Mockup `.search`: a 56 dp pill on surface-top with the search icon (or [leading]) and a clear button once there is
 * text. [autoFocus] opens the keyboard when it appears.
 */
@Composable
fun SearchField(
    query: String,
    onQuery: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    autoFocus: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val focus = remember { FocusRequester() }
    if (autoFocus) LaunchedEffect(Unit) { focus.requestFocus() }
    Row(
        modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(28.dp)).background(colors.surfaceTop)
            .padding(start = if (leading == null) 16.dp else 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) leading() else Icon(TbIcons.Search, contentDescription = null, tint = colors.muted)
        Spacer(Modifier.width(if (leading == null) 12.dp else 4.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) Text(placeholder, color = colors.muted, style = type.search, maxLines = 1)
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                textStyle = type.search.copy(color = colors.text),
                cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {}),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        }
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQuery("") }) { Icon(TbIcons.Close, contentDescription = "Clear search", tint = colors.muted) }
        } else {
            Spacer(Modifier.width(12.dp))
        }
    }
}

/** Mockup `.sub`: a 14 sp section header, accent or muted, with an optional action on the right. */
@Composable
fun SubHeader(text: String, muted: Boolean = false, tip: String? = null, action: (@Composable () -> Unit)? = null) {
    val colors = LocalTradebotColors.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 16.dp, end = 4.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Tip(tip, Modifier.weight(1f), title = text) {
            Text(colors.caps(text), color = if (muted) colors.muted else colors.accent, style = LocalTradebotType.current.tab)
        }
        action?.invoke()
    }
}

/** Mockup `.avatar`: 40 dp circle with the symbol's first two letters. */
@Composable
fun SymbolAvatar(symbol: String) {
    val colors = LocalTradebotColors.current
    Box(Modifier.size(40.dp).clip(CircleShape).background(colors.surfaceTop), contentAlignment = Alignment.Center) {
        Text(
            symbol.filter { it.isLetterOrDigit() }.take(2).uppercase(),
            color = colors.text,
            style = LocalTradebotType.current.secondary.copy(fontWeight = FontWeight.SemiBold),
        )
    }
}

/**
 * Mockup `.li` for a symbol: title and subtitle on the left, last price over the change on the right. With
 * [avatar] the title shows the base asset in bold (variant A: bold "SOL", then "/USDT").
 */
@Composable
fun SymbolRow(
    info: SymbolInfo,
    quote: Quote?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    avatar: Boolean = false,
    flash: Color = Color.Transparent,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp)
            .selectable(selected = false, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (avatar) SymbolAvatar(info.symbol)
        // ticker over name (#310); the exchange and share class follow the name, the category stands in for nothing
        SymbolName(
            info.symbol, Modifier.weight(1f), name = info.name,
            detail = listOf(info.exchange, io.github.damarxrider.tradebot.data.shareClass(info), info.via).filter { it.isNotBlank() }.joinToString(" · "),
            ticker = if (avatar && '/' in info.symbol) {
                buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(info.symbol.substringBefore('/')) }
                    append("/" + info.symbol.substringAfter('/'))
                }
            } else {
                null
            },
        )
        Column(horizontalAlignment = Alignment.End) {
            Text(
                formatPrice(quote?.price),
                Modifier.clip(RoundedCornerShape(4.dp)).background(flash).padding(horizontal = 2.dp),
                color = colors.text,
                style = type.listPrice,
                maxLines = 1,
                textAlign = TextAlign.End,
            )
            ChangeText(quote?.changePercent ?: Double.NaN)
        }
    }
}

/**
 * A neutral highlight behind a price that just changed, fading out over 700 ms. Neutral on purpose: up/down colour
 * must come with a triangle (project rule), and the change figure under the price already carries both.
 */
@Composable
fun rememberPriceFlash(price: Double?): Color {
    val colors = LocalTradebotColors.current
    val alpha = remember { Animatable(0f) }
    val previous = remember { mutableListOf<Double?>(null) }
    LaunchedEffect(price) {
        val before = previous[0]
        previous[0] = price
        if (before != null && price != null && before != price) {
            alpha.snapTo(1f)
            alpha.animateTo(0f, tween(700))
        }
    }
    return colors.accentContainer.copy(alpha = alpha.value)
}

/**
 * Tabs that scroll sideways when they don't fit (four Portfolio tabs at 360 dp with a large font, #270): each as wide as
 * its label, the selected one scrolled into view; otherwise as [FixedTabs].
 */
@Composable
fun ScrollTabs(labels: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, tips: List<String?> = emptyList()) {
    val colors = LocalTradebotColors.current
    val scroll = androidx.compose.foundation.rememberScrollState()
    val starts = remember(labels) { IntArray(labels.size) }
    LaunchedEffect(selected) { scroll.animateScrollTo((starts.getOrElse(selected) { 0 } - 48).coerceAtLeast(0)) }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 8.dp)) {
            labels.forEachIndexed { i, label ->
                val on = i == selected
                Tip(tips.getOrNull(i), Modifier.onGloballyPositioned { starts[i] = it.positionInParent().x.toInt() }, label) { Box(
                    Modifier.height(48.dp).widthIn(min = 72.dp)
                        .selectable(selected = on, role = Role.Tab, onClick = { onSelect(i) })
                        .drawBehind {
                            if (on) {
                                val h = 3.dp.toPx()
                                drawRect(colors.tabRule, Offset(0f, size.height - h), Size(size.width, h))
                            }
                        }
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, color = if (on) colors.accent else colors.muted, style = LocalTradebotType.current.tab, maxLines = 1)
                } }
            }
        }
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
    }
}

/** Mockup `.tabs.fixed`: equal-width tabs, 48 dp, accent with a 3 dp underline when selected. */
@Composable
fun FixedTabs(labels: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, tips: List<String?> = emptyList()) {
    val colors = LocalTradebotColors.current
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            labels.forEachIndexed { i, label ->
                val on = i == selected
                Tip(tips.getOrNull(i), Modifier.weight(1f), label) { Box(
                    Modifier.fillMaxWidth().height(48.dp)
                        .selectable(selected = on, role = Role.Tab, onClick = { onSelect(i) })
                        .drawBehind {
                            if (on) {
                                val h = 3.dp.toPx()
                                drawRect(colors.tabRule, Offset(0f, size.height - h), Size(size.width, h))
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, color = if (on) colors.accent else colors.muted, style = LocalTradebotType.current.tab, maxLines = 1)
                } }
            }
        }
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
    }
}

/** An [IconButton] whose [tip] shows on long-press or hover; [description] is what screen readers say. */
@Composable
fun TipIconButton(
    icon: ImageVector,
    description: String,
    tip: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = LocalTradebotColors.current.text,
) = Tip(tip, modifier, description) {
    IconButton(onClick = onClick, enabled = enabled) { Icon(icon, contentDescription = description, tint = tint) }
}

/**
 * A table header's label colour: the sorted column in the accent, the others muted; a theme with its own header ink
 * (Extra Edition's inverted rows, the terminals' lit headers, #391) uses that for all of them.
 */
fun headerColor(colors: io.github.damarxrider.tradebot.theme.TradebotColors, sorted: Boolean): androidx.compose.ui.graphics.Color = when {
    colors.headerFill != null || colors.headerInk != colors.muted -> colors.headerInk
    sorted -> colors.accent
    else -> colors.muted
}
