// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.shell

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.theme.ThemeChoice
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
    themeChoice: ThemeChoice,
    onThemeChoice: (ThemeChoice) -> Unit,
    /** The bell in the app bar. */
    onAlerts: () -> Unit = {},
    /** A page to switch to from outside the shell (a tapped notification); [onPageRequestHandled] clears it. */
    pageRequest: Page? = null,
    onPageRequestHandled: () -> Unit = {},
    /** Draws [page]; `openPage` switches to another page (e.g. News → Chart). */
    pageContent: @Composable (page: Page, modifier: Modifier, openPage: (Page) -> Unit) -> Unit =
        { page, modifier, _ -> PagePlaceholder(page, modifier) },
) {
    val colors = LocalTradebotColors.current
    var selection by rememberSaveable(stateSaver = NavSelectionSaver) { mutableStateOf(NavSelection()) }
    LaunchedEffect(pageRequest) {
        pageRequest?.let { selection = selection.selectPage(it) }
        if (pageRequest != null) onPageRequestHandled()
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.bg)) {
        val content = @Composable { modifier: Modifier ->
            Column(modifier) {
                TopAppBar(
                    title = selection.group.label,
                    mode = TradingMode.Research,
                    themeChoice = themeChoice,
                    onThemeChoice = onThemeChoice,
                    onAlerts = onAlerts,
                    modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
                )
                PageTabs(selection.group.pages, selection.page, onSelect = { selection = selection.selectPage(it) })
                pageContent(selection.page, Modifier.weight(1f).fillMaxWidth()) { selection = selection.selectPage(it) }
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
                NavRail(selection.group, onSelect = { selection = selection.selectGroup(it) })
                content(
                    Modifier.weight(1f).fillMaxHeight()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom)),
                )
            }
        }
    }
}

/** Mockup `.tab`: 64 dp, title 22 sp, mode chip, then 48 dp icon buttons. */
@Composable
private fun TopAppBar(
    title: String,
    mode: TradingMode,
    themeChoice: ThemeChoice,
    onThemeChoice: (ThemeChoice) -> Unit,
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
                title,
                Modifier.padding(start = 12.dp).weight(1f),
                color = colors.text,
                style = type.appBarTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ModeChip(label)
            IconButton(onClick = onAlerts) { Icon(TbIcons.Bell, contentDescription = "Alerts", tint = colors.text) }
            SettingsButton(themeChoice, onThemeChoice)
        }
    }
}

/** Mockup `.mode`: 11 sp semibold, 1 dp border, surface-hi fill, 6 dp corners. */
@Composable
private fun ModeChip(label: String) {
    val colors = LocalTradebotColors.current
    val shape = RoundedCornerShape(6.dp)
    Text(
        label,
        Modifier.clip(shape).background(colors.surfaceHi).border(1.dp, colors.border, shape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        color = colors.text,
        style = LocalTradebotType.current.modeChip,
        maxLines = 1,
    )
}

/** Settings is a later step of #234; for now the button offers the theme choice. */
@Composable
private fun SettingsButton(themeChoice: ThemeChoice, onThemeChoice: (ThemeChoice) -> Unit) {
    val colors = LocalTradebotColors.current
    var open by rememberSaveable { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(TbIcons.Settings, contentDescription = "Settings", tint = colors.text) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf(
                ThemeChoice.System to "Theme: follow system",
                ThemeChoice.Graphite to "Theme: Graphite",
                ThemeChoice.Paper to "Theme: Paper",
            ).forEach { (choice, text) ->
                DropdownMenuItem(
                    text = { Text(text, style = LocalTradebotType.current.body) },
                    onClick = { onThemeChoice(choice); open = false },
                    trailingIcon = {
                        if (choice == themeChoice) Icon(TbIcons.Check, contentDescription = "Selected", tint = colors.accent)
                    },
                )
            }
        }
    }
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
                Box(
                    Modifier.height(48.dp)
                        .selectable(selected = on, role = Role.Tab, onClick = { onSelect(page) })
                        .drawBehind {
                            if (on) {
                                val h = 3.dp.toPx()
                                drawRect(colors.accent, Offset(0f, size.height - h), Size(size.width, h))
                            }
                        }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(page.label, color = if (on) colors.accent else colors.muted, style = type.tab, maxLines = 1)
                }
            }
        }
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
    }
}

/** Mockup `.nav`: 80 dp, rail background, 1 dp top border, 64x32 pill behind the current icon. */
@Composable
private fun NavBar(current: NavGroup, onSelect: (NavGroup) -> Unit) {
    val colors = LocalTradebotColors.current
    Row(
        Modifier.fillMaxWidth().background(colors.rail).topBorder(colors.border)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
            .height(80.dp).selectableGroup(),
    ) {
        NavGroup.entries.forEach { group ->
            NavItem(group, group == current, pillWidth = 64.dp, onClick = { onSelect(group) }, Modifier.weight(1f).fillMaxHeight())
        }
    }
}

/** Mockup `.rail`: 80 dp wide, items 12 dp apart from 8 dp down, 56x32 pill, 1 dp end border. */
@Composable
private fun NavRail(current: NavGroup, onSelect: (NavGroup) -> Unit) {
    val colors = LocalTradebotColors.current
    Box(Modifier.fillMaxHeight().background(colors.rail)) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))
                .width(80.dp).fillMaxHeight().padding(top = 8.dp).selectableGroup(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NavGroup.entries.forEach { group ->
                NavItem(group, group == current, pillWidth = 56.dp, onClick = { onSelect(group) }, Modifier.width(80.dp).height(64.dp))
            }
        }
        Spacer(Modifier.align(Alignment.TopEnd).width(1.dp).fillMaxHeight().background(colors.border))
    }
}

@Composable
private fun NavItem(group: NavGroup, on: Boolean, pillWidth: Dp, onClick: () -> Unit, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    Column(
        modifier.selectable(selected = on, role = Role.Tab, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Box(
            Modifier.size(pillWidth, 32.dp).clip(RoundedCornerShape(16.dp))
                .background(if (on) colors.accentContainer else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(group.icon, contentDescription = null, tint = if (on) colors.onAccentContainer else colors.muted)
        }
        Text(
            group.label,
            color = if (on) colors.text else colors.muted,
            style = LocalTradebotType.current.navLabel,
            maxLines = 1,
        )
    }
}

/** Stand-in until the page is built. */
@Composable
fun PagePlaceholder(page: Page, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val note = if (page == Page.Bots) "Bots run on the desktop app only." else "This page is not built yet."
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 320.dp).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(page.icon, contentDescription = null, tint = colors.muted)
            Text(page.label, color = colors.text, style = type.title)
            Text(note, color = colors.muted, style = type.secondary, textAlign = TextAlign.Center)
        }
    }
}

private fun Modifier.topBorder(color: Color): Modifier = drawBehind {
    drawRect(color, Offset.Zero, Size(size.width, 1.dp.toPx()))
}
