// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.news

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.theme.TradebotType
import io.github.damarxrider.tradebot.ui.icon
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Icons of the news screens (mockups/android/icons.js). */
internal object NewsIcons {
    val Refresh = icon("refresh", "M20 11a8 8 0 1 0-2 6M20 4v7h-7")
    val Back = icon("back", "M19 12H5M11 6l-6 6 6 6")
    val Share = icon("share", "M12 4v12M7 9l5-5 5 5M5 14v6h14v-6")
    val External = icon("ext", "M14 4h6v6M20 4l-9 9M18 14v5H5V6h5")
    val Close = icon("close", "M6 6l12 12M18 6L6 18")
    val Chevron = icon("chev", "M6 9l6 6 6-6")
    val Clock = icon("clock", "M12 3a9 9 0 1 0 0 18a9 9 0 0 0 0-18M12 7v5l3 2")
}

// Text styles of the news mockup (px there = sp here).
internal val TradebotType.label get() = TextStyle(fontFamily = sans, fontSize = 12.sp, lineHeight = 16.sp)
internal val TradebotType.headline get() = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 15.sp, lineHeight = 21.sp)
internal val TradebotType.sheetHeadline get() = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)
internal val TradebotType.chip get() = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)
internal val TradebotType.badge get() = TextStyle(fontFamily = sans, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 16.sp)
internal val TradebotType.readerTitle get() = TextStyle(fontFamily = sans, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp)
internal val TradebotType.readerBody get() = TextStyle(fontFamily = sans, fontSize = 16.sp, lineHeight = 25.sp)
internal val TradebotType.rowTitle get() = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 22.sp)

/** The current time, updated every minute, so ages ("12 min") move on while the page is open. */
@Composable
internal fun rememberNow(): State<Instant> = produceState(Clock.System.now()) {
    while (true) {
        delay(1.minutes)
        value = Clock.System.now()
    }
}

/** "Reuters · 12 min". */
internal fun sourceLine(item: NewsItem, now: Instant) = "${item.publisher} · ${formatAge(item.published, now)}"

/** Mockup `.chip`: 32 dp, 8 dp corners, outline border; selected = accent container. */
@Composable
internal fun NewsChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leading: ImageVector? = null,
    trailing: ImageVector? = null,
    tip: String? = null,
) = io.github.damarxrider.tradebot.ui.Tip(tip, modifier) {
    val colors = LocalTradebotColors.current
    val shape = RoundedCornerShape(8.dp)
    val content = if (selected) colors.onAccentContainer else colors.text
    Row(
        Modifier.height(32.dp).clip(shape)
            .then(if (selected) Modifier.background(colors.accentContainer) else Modifier.border(1.dp, colors.outline, shape))
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = { onClick() })
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        leading?.let { Icon(it, contentDescription = null, tint = content, modifier = Modifier.size(18.dp)) }
        Text(text, color = content, style = LocalTradebotType.current.chip, maxLines = 1)
        trailing?.let { Icon(it, contentDescription = null, tint = content, modifier = Modifier.size(18.dp)) }
    }
}

/** Mockup `.badge`: a symbol tag, 22 dp, surface-top fill. */
@Composable
internal fun SymbolBadge(symbol: String, modifier: Modifier = Modifier) {
    val colors = LocalTradebotColors.current
    Box(
        modifier.height(22.dp).clip(RoundedCornerShape(6.dp)).background(colors.surfaceTop).padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, color = colors.text, style = LocalTradebotType.current.badge, maxLines = 1)
    }
}

/** Mockup `.avatar`: 40 dp circle with two letters. */
@Composable
internal fun SymbolAvatar(symbol: String) {
    val colors = LocalTradebotColors.current
    Box(Modifier.size(40.dp).clip(CircleShape).background(colors.surfaceTop), contentAlignment = Alignment.Center) {
        Text(
            baseTicker(symbol).take(2),
            color = colors.text,
            style = LocalTradebotType.current.badge.copy(fontSize = 13.sp),
            maxLines = 1,
        )
    }
}
