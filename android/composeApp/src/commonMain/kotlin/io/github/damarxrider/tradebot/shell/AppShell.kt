// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.shell

import io.github.damarxrider.tradebot.theme.Edge
import io.github.damarxrider.tradebot.theme.panel
import io.github.damarxrider.tradebot.theme.screenBackground
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.damarxrider.tradebot.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import androidx.compose.ui.text.font.FontWeight
import io.github.damarxrider.tradebot.theme.corner
import io.github.damarxrider.tradebot.theme.caps
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.TbIcons

private val NavSelectionSaver = listSaver<NavSelection, Int>(
    save = { it.toInts() },
    restore = { NavSelection.fromInts(it) },
)

/**
 * Navigation shell, mockup "Navigation" variant A: the three groups in a bottom navigation bar (a rail on
 * medium/expanded widths, mockup "Tablet"), the pages of the current group as scrollable top tabs, and a top app
 * bar with the mode chip, alerts and settings.
 */
@Composable
fun AppShell(
    /** The gear in the app bar. */
    onSettings: () -> Unit = {},
    /** The bell in the app bar. */
    onAlerts: () -> Unit = {},
    /** A page to switch to from outside the shell (a tapped notification); [onPageRequestHandled] clears it. */
    pageRequest: Page? = null,
    onPageRequestHandled: () -> Unit = {},
    /** The page the app opens with, and what hears of every page shown. */
    firstPage: Page = Page.Chart,
    onPage: (Page) -> Unit = {},
    /** Draws [page]; `openPage` switches to another page (e.g. News → Chart). */
    pageContent: @Composable (page: Page, modifier: Modifier, openPage: (Page) -> Unit) -> Unit =
        { page, modifier, _ -> PagePlaceholder(page, modifier) },
) {
    val colors = LocalTradebotColors.current
    var selection by rememberSaveable(stateSaver = NavSelectionSaver) { mutableStateOf(NavSelection().selectPage(firstPage)) }
    LaunchedEffect(selection.page) { onPage(selection.page) }
    LaunchedEffect(pageRequest) {
        pageRequest?.let { selection = selection.selectPage(it) }
        if (pageRequest != null) onPageRequestHandled()
    }
    BoxWithConstraints(Modifier.fillMaxSize().screenBackground()) {
        // a phone on its side (#287): too short for the app bar; the chart goes full screen (mockup "chart" B)
        val compactHeight = isCompactHeight(maxWidth.value, maxHeight.value)
        var chromeShown by remember(compactHeight) { mutableStateOf(false) } // "exit full screen" until the next rotation
        if (compactHeight && selection.page == Page.Chart && !chromeShown) {
            io.github.damarxrider.tradebot.SystemBars(hidden = true)
            CompositionLocalProvider(LocalFullScreen provides FullScreen { chromeShown = true }) {
                pageContent(Page.Chart, Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout)) { selection = selection.selectPage(it) }
            }
            return@BoxWithConstraints
        }
        val content = @Composable { modifier: Modifier ->
            Column(modifier) {
                val enter: (() -> Unit)? = if (compactHeight) ({ chromeShown = false }) else null
                androidx.compose.runtime.CompositionLocalProvider(LocalEnterFullScreen provides enter) {
                if (!compactHeight) {
                    TopAppBar(
                        title = selection.group.label,
                        mode = TradingMode.Research,
                        onSettings = onSettings,
                        onAlerts = onAlerts,
                        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
                    )
                }
                // without the app bar the tabs keep clear of the status bar themselves
                if (selection.group.pages.size > 1 || compactHeight) Box(if (compactHeight) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)) else Modifier) {
                    if (selection.group.pages.size > 1) PageTabs(selection.group.pages, selection.page, onSelect = { selection = selection.selectPage(it) })
                }
                pageContent(selection.page, Modifier.weight(1f).fillMaxWidth()) { selection = selection.selectPage(it) }
                }
            }
        }
        when (navLayoutFor(maxWidth.value)) {
            NavLayout.BottomBar -> Column(
                Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
            ) {
                content(Modifier.weight(1f).fillMaxWidth())
                NavBar(selection.group, onSelect = { selection = selection.selectGroup(it) })
            }
            NavLayout.Rail -> Row(Modifier.fillMaxSize()) {
                // without the app bar, its bell and gear sit at the bottom of the rail
                NavRail(
                    selection.group, onSelect = { selection = selection.selectGroup(it) },
                    actions = if (compactHeight) ({
                        TipIconButton(TbIcons.Bell, "Alerts", ALERTS_TIP, onAlerts, tint = colors.muted)
                        TipIconButton(TbIcons.Settings, "Settings", SETTINGS_TIP, onSettings, tint = colors.muted)
                    }) else null,
                )
                content(
                    Modifier.weight(1f).fillMaxHeight()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom)),
                )
            }
        }
    }
}

private const val ALERTS_TIP = "Price, indicator and signal alerts. They are checked about every 15 minutes in the background and live while the app is open."
private const val SETTINGS_TIP = "Theme, API keys, news sources, data cache, notifications, the glossary and app updates."

/** Mockup `.tab`: 64 dp, title 22 sp, mode chip, then 48 dp icon buttons. */
@Composable
private fun TopAppBar(
    title: String,
    mode: TradingMode,
    onSettings: () -> Unit,
    onAlerts: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val label = with(density) {
            val titleWidth = measurer.measure(title, type.appBarTitle).size.width.toDp()
            val chipText = measurer.measure(mode.label, type.modeChip).size.width.toDp()
            // padding 4+4, title margin 12, three 4 dp gaps, two 48 dp buttons; chip padding 8+8 and 1 dp border.
            modeLabelFor(mode, maxWidth.value, (4 + 4 + 12 + 3 * 4 + 2 * 48).toFloat(), titleWidth.value, chipText.value + 18f)
        }
        Row(
            Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                colors.caps(title),
                Modifier.padding(start = 12.dp).weight(1f),
                color = colors.titleInk,
                style = type.appBarTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ModeChip(label)
            TipIconButton(TbIcons.Bell, "Alerts", ALERTS_TIP, onAlerts)
            TipIconButton(TbIcons.Settings, "Settings", SETTINGS_TIP, onSettings)
        }
    }
}

/** Mockup `.mode`: 11 sp semibold, 1 dp border, surface-hi fill, 6 dp corners. */
@Composable
private fun ModeChip(label: String) = Tip(
    "No bot places orders from this phone; bots run on the desktop app. Orders you place yourself in the order " +
        "ticket each ask for your fingerprint, face or screen lock.",
    title = "Research mode",
) {
    val colors = LocalTradebotColors.current
    val shape = RoundedCornerShape(colors.corner(6f).dp)
    Text(
        label,
        Modifier.clip(shape).background(colors.surfaceHi).border(1.dp, colors.border, shape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        color = colors.text,
        style = LocalTradebotType.current.modeChip,
        maxLines = 1,
    )
}

/** Mockup `.tabs`: scrollable, 48 dp, 14 sp; the current tab in accent with a 3 dp underline; 1 dp border below. */
@Composable
private fun PageTabs(pages: List<Page>, selected: Page, onSelect: (Page) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp).selectableGroup(),
        ) {
            pages.forEach { page ->
                val on = page == selected
                Tip(page.tip, title = page.label) { Box(
                    Modifier.height(48.dp)
                        .selectable(selected = on, role = Role.Tab, onClick = { onSelect(page) })
                        .drawBehind {
                            if (on) {
                                val h = 3.dp.toPx()
                                drawRect(colors.tabRule, Offset(0f, size.height - h), Size(size.width, h))
                            }
                        }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(colors.caps(page.label), color = if (on) colors.accent else colors.muted, style = type.tab, maxLines = 1)
                } }
            }
        }
        // Extra Edition sets the page under a heavy ink rule (#391), the others under a hairline
        if (colors.pageRule > 0f) {
            Spacer(Modifier.fillMaxWidth().height(colors.pageRule.dp).background(colors.text))
        } else {
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
        }
    }
}

/** Mockup `.nav`: 80 dp, rail background, 1 dp top border, 64x32 pill behind the current icon. */
@Composable
private fun NavBar(current: NavGroup, onSelect: (NavGroup) -> Unit) {
    val colors = LocalTradebotColors.current
    Row(
        Modifier.fillMaxWidth().panel(edges = setOf(Edge.Start, Edge.End, Edge.Bottom), fill = colors.rail).topBorder(colors.border)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
            .height(80.dp).selectableGroup(),
    ) {
        NavGroup.shown.forEach { group ->
            NavItem(group, group == current, pillWidth = 64.dp, onClick = { onSelect(group) }, Modifier.weight(1f).fillMaxHeight())
        }
    }
}

/** Mockup `.rail`: 80 dp wide, items 12 dp apart from 8 dp down, 56x32 pill, 1 dp end border. */
@Composable
private fun NavRail(current: NavGroup, onSelect: (NavGroup) -> Unit, actions: (@Composable () -> Unit)? = null) {
    val colors = LocalTradebotColors.current
    Box(Modifier.fillMaxHeight().panel(edges = setOf(Edge.Start, Edge.Top, Edge.Bottom), fill = colors.rail)) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))
                .width(80.dp).fillMaxHeight().padding(top = 8.dp).selectableGroup(),
            horizontalAlignment = Alignment.CenterHorizontally,
            // a phone on its side has no height to spare
            verticalArrangement = Arrangement.spacedBy(if (actions != null) 0.dp else 12.dp),
        ) {
            NavGroup.shown.forEach { group ->
                NavItem(group, group == current, pillWidth = 56.dp, onClick = { onSelect(group) }, Modifier.width(80.dp).height(if (actions != null) 54.dp else 64.dp))
            }
            if (actions != null) {
                Spacer(Modifier.weight(1f))
                actions()
            }
        }
        Spacer(Modifier.align(Alignment.TopEnd).width(1.dp).fillMaxHeight().background(colors.border))
    }
}

@Composable
private fun NavItem(group: NavGroup, on: Boolean, pillWidth: Dp, onClick: () -> Unit, modifier: Modifier) = Tip(group.tip, modifier, group.label) {
    val colors = LocalTradebotColors.current
    Column(
        Modifier.fillMaxSize().selectable(selected = on, role = Role.Tab, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Box(
            Modifier.size(pillWidth, 32.dp).clip(RoundedCornerShape(colors.corner(16f).dp))
                .background(if (on) colors.accentContainer else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(group.icon, contentDescription = null, tint = if (on) colors.onAccentContainer else colors.muted)
        }
        Text(
            colors.caps(group.label),
            color = if (on) colors.text else colors.muted,
            style = LocalTradebotType.current.navLabel.let { if (on && colors.edge != null) it.copy(fontWeight = FontWeight.Bold) else it },
            maxLines = 1,
        )
    }
}

/** Stand-in for a page without its own screen; only Bots uses it (mockup "Bots" A: plainly no bots on a phone). */
@Composable
fun PagePlaceholder(page: Page, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val bots = page == Page.Bots
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 320.dp).padding(start = 32.dp, end = 32.dp, top = 72.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(72.dp).clip(CircleShape).background(colors.surfaceTop), contentAlignment = Alignment.Center) {
                Icon(page.icon, contentDescription = null, tint = colors.muted)
            }
            Text(colors.caps(if (bots) "Bots run on the desktop" else page.label), color = colors.titleInk, style = type.appBarTitle, textAlign = TextAlign.Center)
            Text(
                if (bots) "You can’t create, run or watch bots on a phone. Open tradebot on your computer to manage them." else "This page is not built yet.",
                color = colors.muted, style = type.body, textAlign = TextAlign.Center,
            )
        }
    }
}

private fun Modifier.topBorder(color: Color): Modifier = drawBehind {
    drawRect(color, Offset.Zero, Size(size.width, 1.dp.toPx()))
}

/** The full-screen landscape chart (#287): [exit] brings the app's bars back until the phone turns again. */
class FullScreen(val exit: () -> Unit)

/** On a phone on its side with the app's bars shown: hides them again (the chart's full-screen button). */
val LocalEnterFullScreen = androidx.compose.runtime.compositionLocalOf<(() -> Unit)?> { null }

/** Set while the page draws full screen, null otherwise. */
val LocalFullScreen = androidx.compose.runtime.compositionLocalOf<FullScreen?> { null }

/** A window on its side and short (a phone in landscape): under 480 dp tall and wider than tall. */
fun isCompactHeight(widthDp: Float, heightDp: Float): Boolean = heightDp < 480f && widthDp > heightDp

/** [isCompactHeight] for the whole window, for screens drawn over the shell (the study form). */
@Composable
fun windowIsCompactHeight(): Boolean {
    val size = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    return with(density) { isCompactHeight(size.width.toDp().value, size.height.toDp().value) }
}
