// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

/**
 * Which palette the app uses. [System] follows the device's dark/light setting: dark = Graphite, light = Paper.
 * [Liquid] is dark glass over coloured light (desktop #373); it never follows the system.
 */
enum class ThemeChoice { System, Graphite, Paper, Liquid }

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
)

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
)

/** The palette for [choice]; [systemDark] is the device's dark-theme setting and only matters for [ThemeChoice.System]. */
fun resolveColors(choice: ThemeChoice, systemDark: Boolean): TradebotColors = when (choice) {
    ThemeChoice.System -> if (systemDark) GraphiteColors else PaperColors
    ThemeChoice.Graphite -> GraphiteColors
    ThemeChoice.Paper -> PaperColors
    ThemeChoice.Liquid -> LiquidColors
}
