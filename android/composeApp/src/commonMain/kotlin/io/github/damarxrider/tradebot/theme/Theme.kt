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

/** Text styles of the app chrome, sized as in the mockup CSS (px there = dp/sp here). */
class TradebotType(val sans: FontFamily, val mono: FontFamily) {
    val appBarTitle = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 22.sp, lineHeight = 28.sp)
    val modeChip = TextStyle(
        fontFamily = sans, fontWeight = FontWeight.SemiBold, fontSize = 11.sp, lineHeight = 16.sp, letterSpacing = 0.02.em,
    )
    val tab = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)
    val navLabel = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp)
    val body = TextStyle(fontFamily = sans, fontSize = 14.sp, lineHeight = 20.sp)
    val title = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 22.sp)
    val secondary = TextStyle(fontFamily = sans, fontSize = 13.sp, lineHeight = 18.sp)
    val figure = TextStyle(fontFamily = sans, fontSize = 13.sp, lineHeight = 18.sp, fontFeatureSettings = TABULAR)

    /** Mockup `.lbl`: captions, column headers, the chart readout. */
    val label = TextStyle(fontFamily = sans, fontSize = 12.sp, lineHeight = 16.sp, fontFeatureSettings = TABULAR)

    /** Mockup `.chip`. */
    val chip = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)

    /** Mockup `.li .e .t`: the price column of list rows. */
    val listPrice = TextStyle(fontFamily = sans, fontWeight = FontWeight.Medium, fontSize = 15.sp, lineHeight = 20.sp, fontFeatureSettings = TABULAR)

    /** Mockup `.search`: 16 sp in the search pill. */
    val search = TextStyle(fontFamily = sans, fontSize = 16.sp, lineHeight = 22.sp)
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
    val dynamic = if (materialYou) dynamicAccent(base.isDark) else null
    val colors = dynamic?.let { base.withAccent(it) } ?: base
    val sans = if (colors.liquid) {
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
    val mono = FontFamily(Font(Res.font.ibm_plex_mono_regular, FontWeight.Normal))
    val liquid = if (colors.liquid) rememberLiquidState(glassMotion) else null
    SystemBarsAppearance(darkTheme = colors.isDark)
    CompositionLocalProvider(
        LocalTradebotColors provides colors,
        LocalTradebotType provides TradebotType(sans, mono),
        LocalLiquid provides liquid,
    ) {
        MaterialTheme(colorScheme = colors.toColorScheme(), typography = plexTypography(sans)) {
            // one Box in every theme: switching themes changes its modifier, never the tree below (the pages keep their state)
            Box(Modifier.fillMaxSize().then(if (liquid != null) Modifier.liquidRoot(liquid) else Modifier)) { content() }
        }
    }
}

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
