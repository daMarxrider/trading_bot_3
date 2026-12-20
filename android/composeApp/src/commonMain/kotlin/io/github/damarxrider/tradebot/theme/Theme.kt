// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.github.damarxrider.tradebot.resources.Res
import io.github.damarxrider.tradebot.resources.anton_regular
import io.github.damarxrider.tradebot.resources.ibm_plex_mono_bold
import io.github.damarxrider.tradebot.resources.ibm_plex_mono_regular
import io.github.damarxrider.tradebot.resources.ibm_plex_sans_medium
import io.github.damarxrider.tradebot.resources.ibm_plex_sans_regular
import io.github.damarxrider.tradebot.resources.ibm_plex_sans_semibold
import io.github.damarxrider.tradebot.resources.inter_medium
import io.github.damarxrider.tradebot.resources.inter_regular
import io.github.damarxrider.tradebot.resources.inter_semibold
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import org.jetbrains.compose.resources.Font

val LocalTradebotColors = staticCompositionLocalOf { GraphiteColors }
val LocalTradebotType = staticCompositionLocalOf { TradebotType(FontFamily.SansSerif, FontFamily.Monospace) }

/** Tabular figures, so prices and changes line up in columns. */
private const val TABULAR = "tnum"

/**
 * Text styles of the app chrome, sized as in the mockup CSS (px there = dp/sp here). [display] sets the app bar's and
 * the dialogs' titles (Extra Edition's Anton), [figures] the prices (its typewriter), [scale] every size (the
 * terminals' monospace runs wider, a size smaller, as the desktop's `font_px`).
 */
class TradebotType(
    val sans: FontFamily,
    val mono: FontFamily,
    val display: FontFamily = sans,
    val figures: FontFamily = sans,
    val scale: Float = 1f,
    val displayWeight: FontWeight = FontWeight.Medium,
) {
    private fun sz(v: Int) = (v * scale).sp

    val appBarTitle = TextStyle(fontFamily = display, fontWeight = displayWeight, fontSize = sz(22), lineHeight = sz(28))
    val modeChip = TextStyle(
        fontFamily = sans, fontWeight = FontWeight.SemiBold, fontSize = sz(11), lineHeight = sz(16), letterSpacing = 0.02.em,
    )
    val tab = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = sz(14), lineHeight = sz(20))
    val navLabel = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = sz(12), lineHeight = sz(16))
    val body = TextStyle(fontFamily = sans, fontSize = sz(14), lineHeight = sz(20))
    val title = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = sz(16), lineHeight = sz(22))
    val secondary = TextStyle(fontFamily = sans, fontSize = sz(13), lineHeight = sz(18))
    val figure = TextStyle(fontFamily = figures, fontSize = sz(13), lineHeight = sz(18), fontFeatureSettings = TABULAR)

    /** Mockup `.lbl`: captions, column headers, the chart readout. */
    val label = TextStyle(fontFamily = sans, fontSize = sz(12), lineHeight = sz(16), fontFeatureSettings = TABULAR)

    /** Mockup `.chip`. */
    val chip = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = sz(14), lineHeight = sz(20))

    /** Mockup `.li .e .t`: the price column of list rows. */
    val listPrice = TextStyle(fontFamily = figures, fontWeight = FontWeight.Medium, fontSize = sz(15), lineHeight = sz(20), fontFeatureSettings = TABULAR)

    /** A dialog's title (#391): the headline face, [TradebotColors.caps] applied by the caller. */
    val dialogTitle = TextStyle(fontFamily = display, fontWeight = displayWeight, fontSize = sz(20), lineHeight = sz(26))

    /** Mockup `.search`: 16 sp in the search pill. */
    val search = TextStyle(fontFamily = sans, fontSize = sz(16), lineHeight = sz(22))
}

/**
 * Graphite (dark) / Paper (light) theme with IBM Plex, or Liquid with Inter and glass ([LocalLiquid]); [choice]
 * defaults to following the system setting. [glassMotion] is how much Liquid's glass moves.
 */
@Composable
fun TradebotTheme(
    choice: ThemeChoice = ThemeChoice.System,
    materialYou: Boolean = false,
    glassMotion: GlassMotion = GlassMotion.System,
    content: @Composable () -> Unit,
) {
    val base = resolveColors(choice, isSystemInDarkTheme())
    // the distressed themes keep their accent: Extra Edition's is its ink, the terminals' their phosphor
    val dynamic = if (materialYou && base.edge == null) dynamicAccent(base.isDark) else null
    val colors = dynamic?.let { base.withAccent(it) } ?: base
    val type = rememberType(colors.face)
    val sans = type.sans
    val liquid = if (colors.liquid) rememberLiquidState(glassMotion) else null
    SystemBarsAppearance(darkTheme = colors.isDark)
    CompositionLocalProvider(
        LocalTradebotColors provides colors,
        LocalTradebotType provides type,
        LocalLiquid provides liquid,
    ) {
        MaterialTheme(colorScheme = colors.toColorScheme(), typography = plexTypography(sans)) {
            // one Box in every theme: switching themes changes its modifier, never the tree below (the pages keep their state)
            Box(Modifier.fillMaxSize().then(if (liquid != null) Modifier.liquidRoot(liquid) else Modifier)) { content() }
        }
    }
}

/** The faces of [face] (desktop `font`, `headline`, `num_font`). */
@Composable
private fun rememberType(face: Face): TradebotType {
    val plexMono = FontFamily(Font(Res.font.ibm_plex_mono_regular, FontWeight.Normal), Font(Res.font.ibm_plex_mono_bold, FontWeight.Bold))
    return when (face) {
        Face.Plex, Face.Inter -> {
            val sans = if (face == Face.Inter) {
                FontFamily(
                    Font(Res.font.inter_regular, FontWeight.Normal),
                    Font(Res.font.inter_medium, FontWeight.Medium),
                    Font(Res.font.inter_semibold, FontWeight.SemiBold),
                )
            } else {
                FontFamily(
                    Font(Res.font.ibm_plex_sans_regular, FontWeight.Normal),
                    Font(Res.font.ibm_plex_sans_medium, FontWeight.Medium),
                    Font(Res.font.ibm_plex_sans_semibold, FontWeight.SemiBold),
                )
            }
            TradebotType(sans, plexMono)
        }
        // a narrow newspaper body from the system (Roboto Condensed), Anton headlines, typewriter figures (Cutive Mono)
        Face.Newsprint -> TradebotType(
            sans = systemFamily("sans-serif-condensed") ?: FontFamily.SansSerif,
            mono = plexMono,
            display = FontFamily(Font(Res.font.anton_regular, FontWeight.Normal)),
            figures = systemFamily("serif-monospace") ?: plexMono,
            displayWeight = FontWeight.Normal,
        )
        // an old book face from the system (Noto Serif), as the desktop's first choice
        Face.Serif -> TradebotType(FontFamily.Serif, plexMono, displayWeight = FontWeight.Bold)
        Face.Terminal -> TradebotType(plexMono, plexMono, figures = plexMono, scale = 12f / 13f, displayWeight = FontWeight.Bold)
    }
}

/** A family the system has by name ("sans-serif-condensed", "serif-monospace"); null where it has none. */
expect fun systemFamily(name: String): FontFamily?

/** The wallpaper's accent roles (Material You, Android 12+); null where the system has none. */
class DynamicAccent(val accent: Color, val onAccent: Color, val container: Color, val onContainer: Color)

@Composable
expect fun dynamicAccent(dark: Boolean): DynamicAccent?

/** Material You only takes the accent: up / down, warnings and surfaces stay the palette's, so they never shift. */
fun TradebotColors.withAccent(a: DynamicAccent): TradebotColors =
    copy(accent = a.accent, onAccent = a.onAccent, accentContainer = a.container, onAccentContainer = a.onContainer)

/** Status/navigation bar icons dark on Paper, light on Graphite (the app draws edge to edge). */
@Composable
expect fun SystemBarsAppearance(darkTheme: Boolean)

/** Maps the tokens onto Material 3 roles, so stock Material components (menus, ripples) match the palette. */
fun TradebotColors.toColorScheme(): ColorScheme {
    val scheme = if (isDark) darkColorScheme() else lightColorScheme()
    return scheme.copy(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = accentContainer,
        onPrimaryContainer = onAccentContainer,
        secondaryContainer = accentContainer,
        onSecondaryContainer = onAccentContainer,
        background = bg,
        onBackground = text,
        surface = bg,
        onSurface = text,
        // Liquid's surfaces are see-through tints; menus and dialogs must hide what is under them
        surfaceVariant = surfaceTop.compositeOver(bg),
        onSurfaceVariant = muted,
        surfaceContainerLowest = bg,
        surfaceContainerLow = surface.compositeOver(bg),
        surfaceContainer = surface.compositeOver(bg),
        surfaceContainerHigh = surfaceHi.compositeOver(bg),
        surfaceContainerHighest = surfaceTop.compositeOver(bg),
        outline = outline,
        outlineVariant = border,
        error = live,
        scrim = scrim,
    )
}

private fun plexTypography(sans: FontFamily): Typography {
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.copy(fontFamily = sans),
        displayMedium = base.displayMedium.copy(fontFamily = sans),
        displaySmall = base.displaySmall.copy(fontFamily = sans),
        headlineLarge = base.headlineLarge.copy(fontFamily = sans),
        headlineMedium = base.headlineMedium.copy(fontFamily = sans),
        headlineSmall = base.headlineSmall.copy(fontFamily = sans),
        titleLarge = base.titleLarge.copy(fontFamily = sans),
        titleMedium = base.titleMedium.copy(fontFamily = sans),
        titleSmall = base.titleSmall.copy(fontFamily = sans),
        bodyLarge = base.bodyLarge.copy(fontFamily = sans),
        bodyMedium = base.bodyMedium.copy(fontFamily = sans),
        bodySmall = base.bodySmall.copy(fontFamily = sans),
        labelLarge = base.labelLarge.copy(fontFamily = sans),
        labelMedium = base.labelMedium.copy(fontFamily = sans),
        labelSmall = base.labelSmall.copy(fontFamily = sans),
    )
}
