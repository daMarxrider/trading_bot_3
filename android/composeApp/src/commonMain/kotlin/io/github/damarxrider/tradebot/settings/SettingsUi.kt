// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.settings

import io.github.damarxrider.tradebot.theme.panel
import io.github.damarxrider.tradebot.theme.screenBackground
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.alerts.AlertDelivery
import io.github.damarxrider.tradebot.brokers.BrokerClient
import io.github.damarxrider.tradebot.brokers.BrokerException
import io.github.damarxrider.tradebot.brokers.BrokerKeys
import io.github.damarxrider.tradebot.brokers.BrokerKind
import io.github.damarxrider.tradebot.brokers.Permission
import io.github.damarxrider.tradebot.brokers.maskKey
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.news.NewsRepository
import io.github.damarxrider.tradebot.news.NewsService
import io.github.damarxrider.tradebot.news.SourceScope
import io.github.damarxrider.tradebot.news.createNewsHttpClient
import io.github.damarxrider.tradebot.rememberAppVersion
import io.github.damarxrider.tradebot.studies.ScreenBar
import io.github.damarxrider.tradebot.theme.GlassMotion
import io.github.damarxrider.tradebot.theme.GraphiteColors
import io.github.damarxrider.tradebot.theme.LiquidColors
import io.github.damarxrider.tradebot.theme.drawBackdrop
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.caps
import io.github.damarxrider.tradebot.theme.ExtraColors
import io.github.damarxrider.tradebot.theme.GazetteColors
import io.github.damarxrider.tradebot.theme.PhosphorColors
import io.github.damarxrider.tradebot.theme.NeonColors
import io.github.damarxrider.tradebot.theme.EdgeStyle
import io.github.damarxrider.tradebot.theme.EdgeShape
import io.github.damarxrider.tradebot.theme.PopupKind
import io.github.damarxrider.tradebot.theme.edgeSheet
import io.github.damarxrider.tradebot.theme.resolveColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.theme.PaperColors
import io.github.damarxrider.tradebot.theme.ThemeChoice
import io.github.damarxrider.tradebot.theme.TradebotColors
import io.github.damarxrider.tradebot.theme.dynamicAccent
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.Triangle
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

const val SOURCE_URL = "https://github.com/daMarxrider/trading_bot_3"

/** What the settings screens act on, besides [AppSettings]. */
class SettingsDeps(
    val keys: BrokerKeys,
    val http: HttpClient,
    val delivery: AlertDelivery,
    val clearMemoryCache: suspend () -> Unit,
    val now: () -> Long,
    /** Settings → "Check for updates at start" (#268); null where the app can't update itself. */
    val updates: io.github.damarxrider.tradebot.update.UpdateState? = null,
    val installer: io.github.damarxrider.tradebot.update.UpdateInstaller? = null,
    /** Keys of the data sources (EODHD, #273); null: the Keys page shows the brokers only. */
    val dataKeys: io.github.damarxrider.tradebot.data.DataKeys? = null,
    /** Settings → Sync Devices (#336); null: not offered. */
    val sync: io.github.damarxrider.tradebot.sync.SyncDevicesState? = null,
)

/** Settings as a full screen over the shell (mockup "Settings" A), each row opening its sub-screen. */
@Composable
fun SettingsScreen(settings: AppSettings, deps: SettingsDeps) {
    val screen = settings.screen ?: return
    val colors = LocalTradebotColors.current
    val back = { settings.screen = if (screen == SettingsPage.Main) null else SettingsPage.Main }
    PlatformBackHandler(enabled = true) { back() }
    val title = when (screen) {
        SettingsPage.Main -> "Settings"
        SettingsPage.Theme -> "Theme"
        SettingsPage.FirstPage -> "First page"
        SettingsPage.Currency -> "Portfolio currency"
        SettingsPage.Keys -> "API keys"
        SettingsPage.News -> "News feeds"
        SettingsPage.Cache -> "Cached data"
        SettingsPage.Notifications -> "Notifications"
        SettingsPage.LiveTrading -> "Live trading"
        SettingsPage.Sync -> "Sync Devices"
        SettingsPage.Glossary -> "Glossary"
        SettingsPage.About -> "About"
    }
    Box(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        Column(Modifier.align(androidx.compose.ui.Alignment.TopCenter).widthIn(max = io.github.damarxrider.tradebot.shell.READABLE_WIDTH).fillMaxSize()) {
            ScreenBar(title, lead = { TipIconButton(TbIcons.Back, "Back", "Back. Changes here are saved as you make them.", back) }, actions = {})
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                when (screen) {
                    SettingsPage.Main -> MainList(settings, deps)
                    SettingsPage.Theme -> ThemeScreen(settings)
                    SettingsPage.FirstPage -> FirstPageScreen(settings)
                    SettingsPage.Currency -> CurrencyScreen(settings)
                    SettingsPage.Keys -> KeysScreen(deps)
                    SettingsPage.News -> NewsScreen(settings)
                    SettingsPage.Cache -> CacheScreen(settings, deps)
                    SettingsPage.Notifications -> NotificationsScreen(deps.delivery)
                    SettingsPage.LiveTrading -> LiveTradingScreen(settings)
                    SettingsPage.Sync -> deps.sync?.let { SyncDevicesScreen(it) }
                    SettingsPage.Glossary -> GlossaryScreen()
                    SettingsPage.About -> AboutScreen()
                }
            }
        }
    }
}

@Composable
internal fun Row(icon: ImageVector?, title: String, summary: String?, onClick: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).let { if (onClick != null) it.clickable(onClick = onClick) else it }.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(24.dp), tint = colors.muted)
            Spacer(Modifier.width(16.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium))
            if (summary != null) Text(summary, color = colors.muted, style = type.secondary)
        }
        trailing()
    }
}

@Composable
private fun SwitchRow(
    title: String, summary: String?, checked: Boolean, enabled: Boolean = true, icon: ImageVector? = null, onChange: (Boolean) -> Unit,
) =
    Row(icon, title, summary, onClick = if (enabled) ({ onChange(!checked) }) else null) {
        Switch(checked = checked, onCheckedChange = if (enabled) onChange else null, enabled = enabled)
    }

@Composable
internal fun Note(text: String, color: Color = LocalTradebotColors.current.muted) =
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = color, style = LocalTradebotType.current.secondary)

@Composable
private fun MainList(settings: AppSettings, deps: SettingsDeps) {
    val version = rememberAppVersion()
    val themeName = when (settings.theme) {
        ThemeChoice.Liquid -> "Liquid · glass motion ${settings.glassMotion.label.lowercase()}"
        else -> settings.theme.title
    } + if (settings.materialYou && resolveColors(settings.theme, false).edge == null) " · Material You" else ""
    val brokers = deps.keys.connected
    val custom = settings.customFeeds.size
    val cacheBytes = settings.cacheUsage().sumOf { it.third }
    Row(TbIcons.Palette, "Theme", themeName, { settings.screen = SettingsPage.Theme }, { Chevron() })
    Row(TbIcons.Globe, "First page", "tradebot opens with: ${settings.firstPage.label}", { settings.screen = SettingsPage.FirstPage }, { Chevron() })
    val keyNames = brokers.map { it.title } + listOfNotNull(deps.dataKeys?.eodhd?.let { "EODHD" })
    Row(TbIcons.Key, "API keys", if (keyNames.isEmpty()) "None yet · stored in the Android Keystore" else keyNames.joinToString() + " · stored in the Android Keystore", { settings.screen = SettingsPage.Keys }, { Chevron() })
    Row(TbIcons.News, "News feeds", "${settings.newsSources.size} on" + if (custom > 0) " · $custom of your own" else "", { settings.screen = SettingsPage.News }, { Chevron() })
    Row(TbIcons.Database, "Cached data", formatBytes(cacheBytes) + " on this device", { settings.screen = SettingsPage.Cache }, { Chevron() })
    Row(TbIcons.Bell, "Notifications", if (deps.delivery.allowed) "Alerts and evolve runs" else "Off: alerts can't reach you", { settings.screen = SettingsPage.Notifications }, { Chevron() })
    Row(
        TbIcons.Lock, "Live trading",
        settings.riskAccepted?.let { "Risk notice accepted ${formatTime(it, TimeStyle.Date)}" } ?: "Risk notice not accepted yet",
        { settings.screen = SettingsPage.LiveTrading }, { Chevron() },
    )
    deps.sync?.let { sync ->
        val names = sync.paired.map { it.name }
        Row(
            TbIcons.Devices, "Sync Devices",
            if (names.isEmpty()) "Sync the portfolio with tradebot on your computer" else "Paired with " + names.joinToString(),
            { settings.screen = SettingsPage.Sync }, { Chevron() },
        )
    }
    io.github.damarxrider.tradebot.rememberPinWidget()?.let { pin ->
        Row(TbIcons.Grid, "Home-screen widget", "Your first watchlist with prices, updated about every 30 minutes. Tap to add it.", pin)
    }
    Row(
        TbIcons.Wallet, "Portfolio currency",
        "${settings.portfolioCurrency} · ${CURRENCY_NAMES.getValue(settings.portfolioCurrency)}",
        { settings.screen = SettingsPage.Currency }, { Chevron() },
    )
    SwitchRow(
        "Price crypto ETPs by the coin itself",
        "Values a physically backed crypto product at the coin's price times the coin per share, derived from both prices, instead of its own quote. Off: own quote.",
        settings.etpsByCoin, icon = TbIcons.Database,
    ) { settings.chooseEtpsByCoin(it) }
    Row(TbIcons.Search, "Glossary", "What the metrics and terms mean, in plain words", { settings.screen = SettingsPage.Glossary }, { Chevron() })
    val updates = deps.updates
    val installer = deps.installer
    if (updates != null && installer != null) {
        SwitchRow(
            "Check for updates at start",
            "Once per start, from tradebot's GitHub releases. You confirm every install.",
            updates.enabled,
            icon = TbIcons.Download,
        ) { on ->
            when {
                !on -> updates.chooseEnabled(false)
                installer.canInstall() -> updates.chooseEnabled(true)
                // turning it on asks for the permission again; a refusal leaves it off
                else -> installer.requestPermission { granted -> if (granted) updates.chooseEnabled(true) else updates.permissionDenied() }
            }
        }
    }
    Row(TbIcons.Info, "About", "v$version · GPL-3.0-or-later · not financial advice", { settings.screen = SettingsPage.About }, { Chevron() })
}

/** What each portfolio currency is called (desktop `CURRENCY_NAMES`). */
val CURRENCY_NAMES = mapOf(
    "EUR" to "Euro", "USD" to "US dollar", "GBP" to "Pound sterling", "CHF" to "Swiss franc", "JPY" to "Japanese yen",
    "CAD" to "Canadian dollar", "AUD" to "Australian dollar", "SEK" to "Swedish krona", "NOK" to "Norwegian krone",
    "DKK" to "Danish krone", "PLN" to "Polish złoty",
)

@Composable
private fun FirstPageScreen(settings: AppSettings) = FirstPage.entries.forEach { p ->
    Row(null, p.label, p.summary, { settings.chooseFirstPage(p) }) {
        if (settings.firstPage == p) Icon(TbIcons.Check, "Chosen", Modifier.size(20.dp), tint = LocalTradebotColors.current.accent)
    }
}

@Composable
private fun CurrencyScreen(settings: AppSettings) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Text(
        "Holdings, wallets, dividends and the analysis are shown in this currency, converted at each day's rate. Charts keep each market's own currency.",
        color = colors.muted, style = type.secondary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
    )
    io.github.damarxrider.tradebot.account.PORTFOLIO_CURRENCIES.forEach { code ->
        Row(null, code, CURRENCY_NAMES.getValue(code), { settings.choosePortfolioCurrency(code) }) {
            if (settings.portfolioCurrency == code) Icon(TbIcons.Check, "Chosen", Modifier.size(20.dp), tint = colors.accent)
        }
    }
}

@Composable
internal fun Chevron() = Icon(TbIcons.ChevronRight, null, Modifier.size(20.dp), tint = LocalTradebotColors.current.muted)

fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${(bytes + 512) / 1024} KB"
    else -> io.github.damarxrider.tradebot.ui.formatFixed(bytes / 1048576.0, 1) + " MB"
}

/** What each theme card says, as its tooltip. */
private val THEME_TIPS = mapOf(
    ThemeChoice.Graphite to "Dark grey, easy on the eyes at night.",
    ThemeChoice.Paper to "Light and warm, for daylight.",
    ThemeChoice.Liquid to "Dark glass over coloured light. Panels bend the light behind them; how much it moves is under Glass motion.",
    ThemeChoice.Extra to "A 1920s special edition: yellowed newsprint, ink-black headlines in capitals, red as the spot colour. Menus and dialogs are torn, creased sheets.",
    ThemeChoice.Gazette to "An 1890s gazette: aged paper and a book serif. Menus and dialogs are old cards, chipped and cracked, with foxing.",
    ThemeChoice.Phosphor to "A green CRT terminal in monospace. Menus and dialogs have chamfered edges, a dropped corner, scanline tears and a glowing border.",
    ThemeChoice.Neon to "A cyan and magenta HUD in monospace. Menus and dialogs have cut and notched corners, a grid of crosses and a glowing border.",
)

/** The theme cards, in order. */
private val THEME_CARDS = listOf(
    ThemeChoice.Graphite to GraphiteColors, ThemeChoice.Paper to PaperColors, ThemeChoice.Liquid to LiquidColors,
    ThemeChoice.Extra to ExtraColors, ThemeChoice.Gazette to GazetteColors, ThemeChoice.Phosphor to PhosphorColors,
    ThemeChoice.Neon to NeonColors,
)

/**
 * Mockup C: Graphite, Paper and Liquid as previews, follow system, Material You (accent only), the fixed up / down
 * colours; with Liquid, how much its glass moves.
 */
@Composable
private fun ThemeScreen(settings: AppSettings) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val follow = settings.theme == ThemeChoice.System
    val shown = if (follow) (if (colors.isDark) ThemeChoice.Graphite else ThemeChoice.Paper) else settings.theme
    // picked on the decision page (#391): the everyday themes in a row, the period pieces two by two under their own head
    SubHeader("Everyday", muted = true)
    ThemeCardRow(THEME_CARDS.take(3), shown, settings)
    SubHeader("Period pieces · popups with torn, chipped or glitched edges", muted = true)
    THEME_CARDS.drop(3).chunked(2).forEach { ThemeCardRow(it, shown, settings) }
    SwitchRow("Follow system", "Graphite at night, Paper by day", follow) {
        settings.chooseTheme(if (it) ThemeChoice.System else if (colors.isDark) ThemeChoice.Graphite else ThemeChoice.Paper)
    }
    if (settings.theme == ThemeChoice.Liquid) GlassMotionChoice(settings)
    val supported = dynamicAccent(colors.isDark) != null
    val ownAccent = colors.edge != null // the distressed themes keep their ink or phosphor
    SwitchRow(
        "Material You colours",
        when {
            !supported -> "Needs Android 12 or newer"
            ownAccent -> "Off in ${settings.theme.title}: it keeps its own accent"
            else -> "Accent from your wallpaper; up / down stay fixed"
        },
        settings.materialYou && supported && !ownAccent, enabled = supported && !ownAccent,
    ) { settings.chooseMaterialYou(it) }
    val upDown = when {
        colors.liquid -> "Mint up, rose down"
        colors.edge == EdgeStyle.Torn -> "Blue up, red down"
        colors.edge == EdgeStyle.Chipped -> "Green up, oxblood down"
        colors.edge == EdgeStyle.Glitch -> "Phosphor green up, hot pink down"
        colors.edge == EdgeStyle.Notched -> "Cyan up, magenta down"
        else -> "Blue-teal up, vermilion down"
    }
    Row(null, "Up / down colours", "$upDown, always with a triangle") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Triangle(true, colors.up)
            Triangle(false, colors.down)
        }
    }
    Row(null, "Text size", "Follows the system font size")
}

/** Liquid's "Glass motion": one row per level, the chosen one ticked. */
@Composable
private fun GlassMotionChoice(settings: AppSettings) {
    val colors = LocalTradebotColors.current
    SubHeader("Glass motion", muted = true)
    GlassMotion.entries.forEach { m ->
        Row(null, m.label, m.summary, { settings.chooseGlassMotion(m) }) {
            if (settings.glassMotion == m) Icon(TbIcons.Check, "Chosen", Modifier.size(20.dp), tint = colors.accent)
        }
    }
}

/** A row of theme cards, each as wide as the others; [shown] is the one ticked. */
@Composable
private fun ThemeCardRow(cards: List<Pair<ThemeChoice, TradebotColors>>, shown: ThemeChoice, settings: AppSettings) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        cards.forEach { (choice, palette) ->
            val on = shown == choice
            Tip(THEME_TIPS.getValue(choice), Modifier.weight(1f), choice.title) { Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .border(if (on) 2.dp else 1.dp, if (on) colors.accent else colors.border, RoundedCornerShape(14.dp))
                    .selectable(selected = on, role = androidx.compose.ui.semantics.Role.RadioButton) { settings.chooseTheme(choice) }.padding(8.dp),
            ) {
                ThemePreview(palette)
                Row(Modifier.padding(top = 8.dp, start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (on) Icon(TbIcons.Check, null, Modifier.size(18.dp).padding(end = 4.dp), tint = colors.accent)
                    Text(choice.title, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            } }
        }
    }
}

@Composable
private fun ThemePreview(p: TradebotColors) {
    val back = if (p.liquid) Modifier.drawBehind { drawBackdrop(Offset.Zero, size) } else Modifier.background(p.bg)
    val r = p.radius
    Column(Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape((r ?: 8f).dp)).then(back).padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.fillMaxWidth(0.5f).height(8.dp).clip(RoundedCornerShape((r ?: 4f).dp)).background(p.accent))
        // a distressed theme's card shows its edge: the panel is one of its sheets in miniature
        val panel = p.edge?.let { Modifier.clip(EdgeShape(it, PopupKind.Tip)).edgeSheet(p.copy(menu = p.surface), PopupKind.Tip) }
            ?: Modifier.clip(RoundedCornerShape(6.dp)).background(p.surface)
        Row(
            Modifier.weight(1f).fillMaxWidth().then(panel).padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.Bottom,
        ) {
            listOf(0.3f, 0.5f, 0.4f, 0.7f, 0.55f, 0.8f, 0.65f).forEachIndexed { i, h ->
                Box(Modifier.weight(1f).fillMaxHeight(h).background(if (i % 3 == 2) p.down else p.up))
            }
        }
    }
}

/** Mockup B: each broker with its state; a form with masked keys, testnet, remove and save (which checks the keys). */
@Composable
private fun KeysScreen(deps: SettingsDeps) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var open by remember { mutableStateOf<BrokerKind?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    revision.let { _ ->
        BrokerKind.entries.forEach { kind ->
            val c = deps.keys.credentials(kind)
            val summary = if (c == null) "Not set up" else "${deps.keys.permission(kind).label} · added ${formatTime(c.added, TimeStyle.Date)}" + if (c.testnet) " · testnet" else ""
            Row(null, kind.title, summary, { open = if (open == kind) null else kind }) {
                val check = c?.let { deps.keys.checked(kind) }
                val (label, bg, fg) = when {
                    c == null -> Triple("Add", colors.surfaceHi, colors.text)
                    check == true -> Triple("Connected", colors.accentContainer, colors.onAccentContainer)
                    check == false -> Triple("Check failed", colors.surfaceHi, colors.warn)
                    else -> Triple("Saved", colors.surfaceHi, colors.text)
                }
                Text(label, Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal = 8.dp, vertical = 3.dp), color = fg, style = type.label)
            }
            if (open == kind) KeyForm(kind, deps) { revision++ }
        }
    }
    Note("Scalable Capital and Trade Republic have no trading API: add their holdings in Portfolio instead.")
    deps.dataKeys?.let { DataKeysSection(it) }
    Note("Keys stay on this device, encrypted with the Android Keystore. tradebot never sends them anywhere except to the service they belong to.")
}

/** Market data keys (#273): EODHD, the second source for stocks and the one for securities known only by ISIN. */
@Composable
private fun DataKeysSection(keys: io.github.damarxrider.tradebot.data.DataKeys) {
    val colors = LocalTradebotColors.current
    var saved by remember { mutableStateOf(keys.eodhd) }
    var value by remember { mutableStateOf("") }
    SubHeader("Market data")
    Note("EODHD: daily prices when Yahoo has none, and charts for holdings known only by their ISIN. A free key at eodhd.com allows 20 requests a day, for personal use.")
    OutlinedTextField(
        value = value,
        onValueChange = { value = it.trim() },
        label = { Text("EODHD API key") },
        supportingText = saved?.let { k -> { Text("Saved: ${maskKey(k)}") } },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        if (saved != null) {
            Tip("Deletes the EODHD key from this phone. Prices then come from Yahoo only.") {
                TextButton(onClick = { keys.eodhd = null; saved = null }) { Text("Remove", color = colors.down) }
            }
        }
        Tip("Saves the key in the Android Keystore. It is used from the next price or chart request.") {
            Button(enabled = value.isNotEmpty(), onClick = { keys.eodhd = value; saved = keys.eodhd; value = "" }) { Text("Save") }
        }
    }
}

@Composable
private fun KeyForm(kind: BrokerKind, deps: SettingsDeps, changed: () -> Unit) {
    val colors = LocalTradebotColors.current
    val scope = rememberCoroutineScope()
    val saved = deps.keys.credentials(kind)
    var values by remember(kind) { mutableStateOf(kind.fields.associate { it.key to "" }) }
    var testnet by remember(kind) { mutableStateOf(saved?.testnet ?: false) }
    var status by remember(kind) { mutableStateOf<Pair<String, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }
    SubHeader(kind.title)
    kind.fields.forEach { f ->
        OutlinedTextField(
            value = values.getValue(f.key),
            onValueChange = { v -> values = values + (f.key to v.trim()) },
            label = { Text(f.label) },
            supportingText = saved?.let { c -> { Text("Saved: " + if (f.secret) "hidden" else maskKey(c[f.key])) } },
            singleLine = true,
            visualTransformation = if (f.secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
    if (kind.hasTestnet) SwitchRow("Use testnet", "Orders go to the ${kind.title} sandbox", testnet) { testnet = it }
    if (saved != null) Note("Leave a field empty to keep the saved value.")
    status?.let { (text, ok) -> Note(text, if (ok) colors.text else colors.warn) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        if (saved != null) {
            Tip("Deletes the saved keys for ${kind.title} from this phone. The keys stay valid at ${kind.title} until you delete them there.") {
                TextButton(onClick = { deps.keys.remove(kind); status = null; changed() }) { Text("Remove", color = colors.down) }
            }
        }
        Tip("Saves the keys in the Android Keystore and checks them with ${kind.title} by reading your balance.") { Button(
            enabled = !busy,
            onClick = {
                val merged = kind.fields.associate { f -> f.key to values.getValue(f.key).ifEmpty { saved?.get(f.key).orEmpty() } }
                try {
                    deps.keys.save(kind, merged, testnet, saved?.added ?: deps.now())
                } catch (e: IllegalArgumentException) {
                    status = (e.message ?: "Missing a value") to false
                    return@Button
                }
                values = kind.fields.associate { it.key to "" }
                changed()
                busy = true
                status = "Saved. Checking the keys with ${kind.title}…" to true
                scope.launch {
                    status = try {
                        val a = BrokerClient(deps.http, deps.keys.credentials(kind)!!, deps.now).account()
                        if (a.permission != Permission.Unknown) deps.keys.setPermission(kind, a.permission)
                        deps.keys.setChecked(kind, true)
                        changed()
                        "Connected: ${a.balances.size} asset${if (a.balances.size == 1) "" else "s"} with a balance" +
                            (if (a.permission != Permission.Unknown) " · ${a.permission.label.lowercase()}" else "") to true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: BrokerException) {
                        deps.keys.setChecked(kind, false)
                        changed()
                        "Saved, but the check failed: ${e.message}" to false
                    } finally {
                        busy = false
                    }
                }
            },
        ) { Text(if (busy) "Checking…" else "Save") } }
    }
}

/** The desktop's news settings (#194): built-in sources by group, the user's feeds, add one (checked first). */
@Composable
private fun NewsScreen(settings: AppSettings) {
    val colors = LocalTradebotColors.current
    val scope = rememberCoroutineScope()
    val errors = NewsService.feed.report?.errors.orEmpty()
    fun apply() {
        NewsService.repository.sources = settings.newsSources
    }
    Note("The News page and the chart's News tab only fetch the sources switched on here. A change applies at the next refresh; a source that fails is marked and the others still count.")
    listOf(SourceScope.Stocks to "Stocks", SourceScope.Crypto to "Crypto", SourceScope.Any to "General").forEach { (scope2, title) ->
        val group = io.github.damarxrider.tradebot.news.NEWS_SOURCES.filter { it.scope == scope2 }
        if (group.isEmpty()) return@forEach
        SubHeader(title)
        group.forEach { src ->
            val cover = if (src.perSymbol) "Asked once per symbol" else "One feed, tagged with the symbols it mentions"
            SwitchRow(src.name, errors[src.name]?.let { "Failed at the last refresh: ${it.take(120)}" } ?: cover, src.id in settings.enabledSources) {
                settings.setEnabled(src.id, it)
                apply()
            }
        }
    }
    SubHeader("Your feeds")
    if (settings.customFeeds.isEmpty()) Note("None yet. Add one below.")
    settings.customFeeds.forEach { src ->
        Row(null, src.name, errors[src.name]?.let { "Failed at the last refresh: ${it.take(120)}" } ?: src.url) {
            Tip("On: the News page fetches this feed.") {
                Switch(checked = src.id in settings.enabledSources, onCheckedChange = { settings.setEnabled(src.id, it); apply() })
            }
            TipIconButton(TbIcons.Trash, "Remove ${src.name}", "Deletes this feed from the list.", { settings.removeCustom(src.id); apply() }, tint = colors.muted)
        }
    }
    SubHeader("Add your own feed")
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var checking by remember { mutableStateOf(false) }
    OutlinedTextField(name, { name = it.take(60) }, label = { Text("Name") }, placeholder = { Text("e.g. SEC filings") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp))
    OutlinedTextField(url, { url = it.trim() }, label = { Text("Address") }, placeholder = { Text("https://example.com/feed.xml") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp))
    result?.let { (text, ok) -> Note(text, if (ok) colors.text else colors.warn) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
        Tip("Fetches the feed once to check it is RSS or Atom, then adds it switched on.") { Button(
            enabled = !checking && url.isNotEmpty(),
            onClick = {
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    result = "Enter the feed's full address, starting with https://" to false
                    return@Button
                }
                checking = true
                result = "Fetching the feed once to check it…" to true
                scope.launch {
                    val src = AppSettings.customSource(name.trim(), url)
                    val client = createNewsHttpClient()
                    try {
                        val r = NewsRepository(client, listOf(src)).fetch(emptyList())
                        val err = r.errors.values.firstOrNull()
                        result = when {
                            err != null -> "Not added: $err" to false
                            r.items.isEmpty() -> "Not added: the feed has no items." to false
                            else -> {
                                settings.addCustom(name.trim(), url)
                                apply()
                                name = ""
                                url = ""
                                "Added: ${r.items.size} headlines." to true
                            }
                        }
                    } finally {
                        client.close()
                        checking = false
                    }
                }
            },
        ) { Text(if (checking) "Checking…" else "Add feed") } }
    }
}

@Composable
private fun CacheScreen(settings: AppSettings, deps: SettingsDeps) {
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var done by remember { mutableStateOf(false) }
    revision.let { _ ->
        Note("Fundamentals and the economic calendar are kept on the device, so the chart's Info tab and event markers open without waiting. Candles and quotes are only kept in memory for a few minutes.")
        val usage = settings.cacheUsage()
        usage.forEach { (label, n, bytes) -> Row(null, label, if (n == 0) "Nothing cached" else "$n entr${if (n == 1) "y" else "ies"} · ${formatBytes(bytes)}") }
        Row(null, "Total", formatBytes(usage.sumOf { it.third }))
    }
    if (done) Note("Cleared. It is fetched again when needed.")
    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.End) {
        Tip("Deletes the stored fundamentals, earnings dates and economic calendar, and the prices kept in memory. They are fetched again when needed.") { OutlinedButton(onClick = {
            settings.clearCache()
            scope.launch { deps.clearMemoryCache() }
            revision++
            done = true
        }) { Text("Clear cached data") } }
    }
    Note("Clearing never touches your settings, watchlists, alerts, drawings, strategies or keys.")
}

@Composable
private fun NotificationsScreen(delivery: AlertDelivery) {
    var allowed by remember { mutableStateOf(delivery.allowed) }
    Row(null, "Notifications", if (allowed) "Allowed" else "Off: alerts and finished runs can't reach you") {
        if (!allowed) Tip("Asks Android to let tradebot post notifications.") { TextButton(onClick = { delivery.requestPermission { allowed = it } }) { Text("Allow") } }
    }
    Row(null, "Price and indicator alerts", "When an alert you set fires; checked about every 15 minutes, also with the app closed")
    Row(null, "Evolve runs", "When a search you started has finished")
    Note("Sound, vibration and which of these may interrupt are set per channel in the system settings.")
    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.End) {
        Tip("Opens Android's notification settings for tradebot: sound, vibration and each channel.") {
            OutlinedButton(onClick = { delivery.openSettings() }) { Text("Open system settings") }
        }
    }
}

@Composable
private fun LiveTradingScreen(settings: AppSettings) {
    val colors = LocalTradebotColors.current
    Note("Before the first order that uses real money, tradebot shows the risk notice once and asks you to accept it. Every order you place from the phone also asks for your fingerprint, face or screen lock; the kill switch never does.")
    Row(null, "Risk notice", settings.riskAccepted?.let { "Accepted ${formatTime(it, TimeStyle.DayClock)}" } ?: "Not accepted yet")
    if (settings.riskAccepted != null) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.End) {
            Tip("Takes back your acceptance of the risk notice, so it shows again before the next real order.") {
                OutlinedButton(onClick = { settings.revokeRisk() }) { Text("Withdraw acceptance", color = colors.down) }
            }
        }
        Note("The notice is shown again before the next real order.")
    }
    Note("Bots don't run on the phone; create and run them in the desktop app.")
}

/** The desktop's glossary (#70) as a searchable list. */
@Composable
private fun GlossaryScreen() {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var query by remember { mutableStateOf("") }
    OutlinedTextField(query, { query = it }, label = { Text("Search") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
    val q = query.trim().lowercase()
    io.github.damarxrider.tradebot.glossary.Glossary.entries.filter { q.isEmpty() || q in it.first.lowercase() || q in it.second.lowercase() }.forEach { (t, text) ->
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(t, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium))
            Text(text, color = colors.muted, style = type.secondary)
        }
    }
    Note("Tap a result tile in Backtest to see its explanation there.")
}

/** Mockup "About" A: version, licence, the not-financial-advice line and links. */
@Composable
private fun AboutScreen() {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val uri = LocalUriHandler.current
    Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 8.dp)) {
        Text(colors.caps("tradebot"), color = colors.titleInk, style = type.appBarTitle.copy(fontWeight = if (type.display == type.sans) FontWeight.SemiBold else type.displayWeight))
        Text("Version ${rememberAppVersion()} · GPL-3.0-or-later", color = colors.muted, style = type.secondary)
    }
    Text(
        DISCLAIMER,
        Modifier.fillMaxWidth().padding(16.dp).clip(RoundedCornerShape(12.dp)).panel(12.dp).border(1.dp, colors.border, RoundedCornerShape(12.dp)).padding(16.dp),
        color = colors.text, style = type.body,
    )
    Row(null, "Source code", SOURCE_URL.removePrefix("https://"), { uri.openUri(SOURCE_URL) }, { Chevron() })
    var licence by remember { mutableStateOf(false) }
    Row(null, "Licences", "tradebot and the bundled fonts", { licence = !licence }, { Chevron() })
    if (licence) Note(LICENCES, colors.text)
    Row(null, "Works with", "Binance, KuCoin, Pionex, Scalable Capital, Trade Republic, Yahoo. Not affiliated.")
    Row(null, "Report a problem", "Opens an issue on GitHub", { uri.openUri("$SOURCE_URL/issues/new") }, { Chevron() })
}

const val DISCLAIMER =
    "Not financial advice. No warranty. Backtest and optimizer results describe the past and do not predict future returns. " +
        "You are responsible for every order you place."

private const val LICENCES =
    "tradebot is free software: you can redistribute it and modify it under the terms of the GNU General Public License, " +
        "version 3 or (at your option) any later version. It comes with NO WARRANTY.\n\n" +
        "IBM Plex Sans and IBM Plex Mono: SIL Open Font License 1.1, © IBM Corp.\n\n" +
        "Inter (the Liquid theme): SIL Open Font License 1.1, © The Inter Project Authors.\n\n" +
        "Anton (the Extra Edition theme's headlines): SIL Open Font License 1.1, © The Anton Project Authors.\n\n" +
        "Kotlin, Jetpack Compose, Ktor and kotlinx: Apache License 2.0."
