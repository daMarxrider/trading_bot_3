// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

/**
 * Which palette the app uses. [System] follows the device's dark/light setting: dark = Graphite, light = Paper.
 * [Liquid] is dark glass over coloured light (desktop #373); it never follows the system. [Extra], [Gazette],
 * [Phosphor] and [Neon] are the desktop's themes with distressed popups (#391): torn newsprint, an old chipped card,
 * a green CRT and a cyan HUD ([EdgeStyle]).
 */
enum class ThemeChoice(val title: String) {
    System("Follows the system"), Graphite("Graphite"), Paper("Paper"), Liquid("Liquid"),
    Extra("Extra Edition"), Gazette("Letterpress Gazette"), Phosphor("Green Phosphor"), Neon("Neon Cyberdeck"),
}

/** The type faces of a palette (desktop `font`, `headline`, `num_font`); [TradebotTheme] loads them. */
enum class Face {
    /** IBM Plex Sans, Graphite and Paper. */
    Plex,

    /** Inter, Liquid. */
    Inter,

    /** Extra Edition: a condensed body, Anton headlines, typewriter figures. */
    Newsprint,

    /** Letterpress Gazette: the system's book serif. */
    Serif,

    /** The terminals: IBM Plex Mono for everything, a size smaller (desktop `font_px` 12). */
    Terminal,
}

/**
 * Colour tokens of one palette. Names follow the CSS variables of the Android mockups
 * (mockups/android/index.html), which take their values from the desktop theme (src/tradebot/gui/theme.py).
 */
data class TradebotColors(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surfaceHi: Color,
    val surfaceTop: Color,
    val border: Color,
    val outline: Color,
    val text: Color,
    val muted: Color,
    val accent: Color,
    val onAccent: Color,
    val accentContainer: Color,
    val onAccentContainer: Color,
    val up: Color,
    val down: Color,
    val warn: Color,
    val live: Color,
    /** Background of the navigation bar and rail. */
    val rail: Color,
    /** Hairlines between list rows and chart grid lines. */
    val grid: Color,
    val scrim: Color,
    /** Chart series colours s1..s6. */
    val series: List<Color>,
    /**
     * The Liquid theme (#373): the screens show the backdrop's lights ([screenBackground]), [glass] panels refract
     * them, and the surface colours are see-through tints of the panels, so plain rows read as glass too.
     */
    val liquid: Boolean = false,
    val face: Face = Face.Plex,
    /** The popups' edge (#391): menus, dialogs, sheets and tooltips torn, chipped, glitched or notched; null: plain. */
    val edge: EdgeStyle? = null,
    /** The ink of a distressed edge and of a screen's marks (desktop `edge_ink`, else `panel_border`). */
    val edgeInk: Color = border,
    /** The paper of a popup's sheet (desktop `menu`). */
    val menu: Color = surfaceHi,
    /** Titles, navigation, tabs, section and table headers in capitals (desktop `caps`). */
    val caps: Boolean = false,
    /** The app bar's and the dialogs' titles (the terminals light them in the accent). */
    val titleInk: Color = text,
    /** The current page tab's underline (Extra Edition's red spot colour). */
    val tabRule: Color = accent,
    /** A heavy rule over the pages (Extra Edition's 6 px ink rule); 0: the hairline. */
    val pageRule: Float = 0f,
    /** The fill and ink of the main buttons (Extra Edition's red); null: the accent. */
    val primary: Color? = null,
    val onPrimary: Color? = null,
    /** Table headers inverted (Extra Edition's ink rows); null: no fill, muted labels. */
    val headerFill: Color? = null,
    val headerInk: Color = muted,
    /** Corners of controls, nav pills and chips, dp (desktop `radius`); null: the mockups' rounding. */
    val radius: Float? = null,
)

/** The current navigation item's or chip's corners: square-ish in a theme with a [TradebotColors.radius]. */
fun TradebotColors.corner(default: Float): Float = radius ?: default

/** [text] in capitals in a theme with [TradebotColors.caps] (Compose has no text-transform). */
fun TradebotColors.caps(text: String): String = if (caps) text.uppercase() else text

/** [color] over [bg]: for what must hide what is under it (labels, tooltips, menus) even in the Liquid theme,
 * whose surfaces are see-through; the same colour in the other palettes, whose surfaces are opaque. */
fun TradebotColors.solid(color: Color): Color = color.compositeOver(bg)

/** [solid] [surface]. */
val TradebotColors.solidSurface: Color get() = solid(surface)

val GraphiteColors = TradebotColors(
    isDark = true,
    bg = Color(0xFF121211),
    surface = Color(0xFF1A1A18),
    surfaceHi = Color(0xFF21211E),
    surfaceTop = Color(0xFF2A2925),
    border = Color(0xFF2D2C28),
    outline = Color(0xFF55534B),
    text = Color(0xFFECE9E1),
    muted = Color(0xFFA09C91),
    accent = Color(0xFFC4B2FF),
    onAccent = Color(0xFF17122B),
    accentContainer = Color(0xFF2B2740),
    onAccentContainer = Color(0xFFE3DCFF),
    up = Color(0xFF43C2D4),
    down = Color(0xFFFF8453),
    warn = Color(0xFFE9C14C),
    live = Color(0xFFCC2438),
    rail = Color(0xFF0D0D0C),
    grid = Color.White.copy(alpha = 0.055f),
    scrim = Color(0x9E060605), // rgba(6,6,5,.62)
    series = listOf(
        Color(0xFF43C2D4), Color(0xFFFF8453), Color(0xFFE9C14C),
        Color(0xFFC4B2FF), Color(0xFF7EE0A8), Color(0xFFF08FC0),
    ),
)

val PaperColors = TradebotColors(
    isDark = false,
    bg = Color(0xFFF1EFE8),
    surface = Color(0xFFFBF9F3),
    surfaceHi = Color(0xFFF4F1E9),
    surfaceTop = Color(0xFFEBE7DC),
    border = Color(0xFFDCD8CB),
    outline = Color(0xFFA9A493),
    text = Color(0xFF1D1C18),
    muted = Color(0xFF5F5C52),
    accent = Color(0xFF5A3FD1),
    onAccent = Color(0xFFFFFFFF),
    accentContainer = Color(0xFFE4DEF8),
    onAccentContainer = Color(0xFF2A1A78),
    up = Color(0xFF0A7A8C),
    down = Color(0xFFBF4515),
    warn = Color(0xFF916D00),
    live = Color(0xFFC8203A),
    rail = Color(0xFFE8E5DB),
    grid = Color.Black.copy(alpha = 0.06f),
    scrim = Color(0x5228241C), // rgba(40,36,28,.32)
    series = listOf(
        Color(0xFF0A7A8C), Color(0xFFBF4515), Color(0xFF916D00),
        Color(0xFF5A3FD1), Color(0xFF1C7F55), Color(0xFFB0357F),
    ),
)

/** Liquid (desktop theme.py `liquid`): Inter, a cool blue accent, mint up and rose down, panels of tinted glass. */
val LiquidColors = TradebotColors(
    isDark = true,
    bg = Color(0xFF05070D),
    surface = Color(0xA80C0F1E), // rgba(12,15,30,.66), the desktop panel
    surfaceHi = Color(0xB8141830),
    surfaceTop = Color(0xCC1C2140),
    border = Color(0x24FFFFFF), // rgba(255,255,255,.14)
    outline = Color(0xFF5A6080),
    text = Color(0xFFF4F6FF),
    muted = Color(0xFFA6ACC2),
    accent = Color(0xFF9DB7FF),
    onAccent = Color(0xFF0B1030),
    accentContainer = Color(0xFF26305A),
    onAccentContainer = Color(0xFFDCE4FF),
    up = Color(0xFF4FE3B0),
    down = Color(0xFFFF7A93),
    warn = Color(0xFFFFD27A),
    live = Color(0xFFCC2438),
    rail = Color(0xA80C0F1E),
    grid = Color.White.copy(alpha = 0.07f),
    scrim = Color(0x9E020308),
    series = listOf(
        Color(0xFF8FB4FF), Color(0xFFFFD27A), Color(0xFF4FE3B0),
        Color(0xFFFF7A93), Color(0xFFC4B2FF), Color(0xFF7EE0FF),
    ),
    liquid = true,
    face = Face.Inter,
)

/**
 * Extra Edition (desktop theme.py `extra`): yellowed newsprint, black ink, blue up and red down (the accent is the
 * ink itself), the current page an ink block, red as the spot colour; popups torn and creased.
 */
val ExtraColors = TradebotColors(
    isDark = false,
    bg = Color(0xFFD9C582),
    surface = Color(0xFFECDCA6),
    surfaceHi = Color(0xFFF6EDC8),
    surfaceTop = Color(0xFFE2CF92),
    border = Color(0xFF9C8650),
    outline = Color(0xFF6E5C33),
    text = Color(0xFF17130C),
    muted = Color(0xFF4F4128),
    accent = Color(0xFF17130C),
    onAccent = Color(0xFFF0E2AA),
    accentContainer = Color(0xFF17130C),
    onAccentContainer = Color(0xFFF0E2AA),
    up = Color(0xFF14407F),
    down = Color(0xFF961C12),
    warn = Color(0xFF6B4500),
    live = Color(0xFFB3241A),
    rail = Color(0xFFD9C582),
    grid = Color(0x2117130C), // rgba(23,19,12,.13)
    scrim = Color(0x6117130C),
    series = listOf(
        Color(0xFF14407F), Color(0xFFB3241A), Color(0xFF17130C),
        Color(0xFF8A5A00), Color(0xFF2D6A3A), Color(0xFF6A2C70),
    ),
    face = Face.Newsprint,
    edge = EdgeStyle.Torn,
    edgeInk = Color(0xFF17130C),
    menu = Color(0xFFF0E2AA),
    caps = true,
    tabRule = Color(0xFFB3241A),
    pageRule = 6f,
    primary = Color(0xFFB3241A),
    onPrimary = Color(0xFFFFFFFF),
    headerFill = Color(0xFF17130C),
    headerInk = Color(0xFFF0E2AA),
    radius = 2f,
)

/** Letterpress Gazette (desktop `gazette`): aged paper, brown-black ink, a deep blue accent, a book serif; popups are
 * old cards, cracked, chipped and foxed. */
val GazetteColors = TradebotColors(
    isDark = false,
    bg = Color(0xFFC8B385),
    surface = Color(0xFFDCCB9F),
    surfaceHi = Color(0xFFEADCB0),
    surfaceTop = Color(0xFFD3C08F),
    border = Color(0xFF8A6A3A),
    outline = Color(0xFF6B5230),
    text = Color(0xFF2A1F14),
    muted = Color(0xFF54432C),
    accent = Color(0xFF1F3A63),
    onAccent = Color(0xFFF3E9CC),
    accentContainer = Color(0xFFCDB98A),
    onAccentContainer = Color(0xFF1F3A63),
    up = Color(0xFF23472B),
    down = Color(0xFF74220F),
    warn = Color(0xFF5E3810),
    live = Color(0xFF8A2C1C),
    rail = Color(0xFFC8B385),
    grid = Color(0x212A1F14), // rgba(42,31,20,.13)
    scrim = Color(0x612A1F14),
    series = listOf(
        Color(0xFF1F3A63), Color(0xFF8A2C1C), Color(0xFF2D5A37),
        Color(0xFF8A5A22), Color(0xFF5A3F6E), Color(0xFF2F6B6B),
    ),
    face = Face.Serif,
    edge = EdgeStyle.Chipped,
    menu = Color(0xFFE8D9AD),
    radius = 3f,
)

/** Green Phosphor (desktop `phosphor`): near-black glass, phosphor green, hot pink down, monospace, scanlines; the
 * current page and a pressed row in inverse video; popups chamfered with scanline tears and a glowing edge. */
val PhosphorColors = TradebotColors(
    isDark = true,
    bg = Color(0xFF030703),
    surface = Color(0xFF071107),
    surfaceHi = Color(0xFF0A180B),
    surfaceTop = Color(0xFF0A2610),
    border = Color(0xFF14361A),
    outline = Color(0xFF2E7A3B),
    text = Color(0xFFB6FFC0),
    muted = Color(0xFF5FB36C),
    accent = Color(0xFF39FF6A),
    onAccent = Color(0xFF030703),
    accentContainer = Color(0xFF39FF6A),
    onAccentContainer = Color(0xFF061006),
    up = Color(0xFF39FF6A),
    down = Color(0xFFFF3D6E),
    warn = Color(0xFFE8D44D),
    live = Color(0xFFB3002D),
    rail = Color(0xFF071107),
    grid = Color(0x1739FF6A), // rgba(57,255,106,.09)
    scrim = Color(0xB3000000),
    series = listOf(
        Color(0xFF39FF6A), Color(0xFFFF3D6E), Color(0xFFE8D44D),
        Color(0xFF4FD8FF), Color(0xFFB6FFC0), Color(0xFFC08CFF),
    ),
    face = Face.Terminal,
    edge = EdgeStyle.Glitch,
    edgeInk = Color(0xFF39FF6A),
    menu = Color(0xFF061006),
    titleInk = Color(0xFF39FF6A),
    headerInk = Color(0xFF39FF6A),
    radius = 1f,
)

/** Neon Cyberdeck (desktop `neon`): black, cyan up and accent, magenta down, monospace with titles in capitals; popups
 * with cut HUD corners, notches and a broken neon edge. */
val NeonColors = TradebotColors(
    isDark = true,
    bg = Color(0xFF06060C),
    surface = Color(0xFF0D0D18),
    surfaceHi = Color(0xFF11112A),
    surfaceTop = Color(0xFF1E1E44),
    border = Color(0xFF26264A),
    outline = Color(0xFF50508A),
    text = Color(0xFFE6E6FF),
    muted = Color(0xFF8A8AB8),
    accent = Color(0xFF00F0FF),
    onAccent = Color(0xFF06060C),
    accentContainer = Color(0xFF00F0FF),
    onAccentContainer = Color(0xFF0B0B16),
    up = Color(0xFF00F0FF),
    down = Color(0xFFFF2BD6),
    warn = Color(0xFFFFD166),
    live = Color(0xFFC0007A),
    rail = Color(0xFF0D0D18),
    grid = Color(0x1400F0FF), // rgba(0,240,255,.08)
    scrim = Color(0xB3000000),
    series = listOf(
        Color(0xFF00F0FF), Color(0xFFFF2BD6), Color(0xFFFFD166),
        Color(0xFF7DFF8A), Color(0xFFA78BFF), Color(0xFFFF8A3D),
    ),
    face = Face.Terminal,
    edge = EdgeStyle.Notched,
    edgeInk = Color(0xFF00F0FF),
    menu = Color(0xFF0B0B16),
    caps = true,
    titleInk = Color(0xFF00F0FF),
    headerInk = Color(0xFF00F0FF),
    radius = 1f,
)

/** The palette for [choice]; [systemDark] is the device's dark-theme setting and only matters for [ThemeChoice.System]. */
fun resolveColors(choice: ThemeChoice, systemDark: Boolean): TradebotColors = when (choice) {
    ThemeChoice.System -> if (systemDark) GraphiteColors else PaperColors
    ThemeChoice.Graphite -> GraphiteColors
    ThemeChoice.Paper -> PaperColors
    ThemeChoice.Liquid -> LiquidColors
    ThemeChoice.Extra -> ExtraColors
    ThemeChoice.Gazette -> GazetteColors
    ThemeChoice.Phosphor -> PhosphorColors
    ThemeChoice.Neon -> NeonColors
}
