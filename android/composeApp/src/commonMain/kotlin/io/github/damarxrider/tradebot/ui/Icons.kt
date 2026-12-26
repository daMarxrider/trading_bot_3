// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Line icons from the Android mockups (mockups/android/icons.js): 24x24 viewport, 1.7 stroke, round caps and joins.
 * They are tinted by `Icon`, so the stroke colour here is only a placeholder.
 */
object TbIcons {
    val Chart = icon("chart", "M3 3v18h18M7 15l4-5 3 3 5-7")
    val Screener = icon("screener", "M3 5h18l-7 8v6l-4 2v-8z")
    val Scanner = icon("scanner", "M12 3a9 9 0 1 0 9 9M12 7.5a4.5 4.5 0 1 0 4.5 4.5M12 12l7-7")
    val Pairs = icon("pairs", "M4 8h13l-3-3M20 16H7l3 3")
    val News = icon("news", "M5 4h12v16H7a2 2 0 0 1-2-2zM17 8h3v10a2 2 0 0 1-2 2M8 8h6M8 12h6M8 16h4")
    val Flask = icon("flask", "M9 3h6M10 3v6l-5 9a2 2 0 0 0 2 3h10a2 2 0 0 0 2-3l-5-9V3M7.5 15h9")
    val Dna = icon("dna", "M8 3c0 5 8 5 8 9s-8 4-8 9M16 3c0 5-8 5-8 9s8 4 8 9M9 7h6M9 17h6")
    val Basket = icon("basket", "M5 9h14l-1.5 10h-11zM9 9l3-5 3 5")
    val Code = icon("code", "M8 7l-5 5 5 5M16 7l5 5-5 5M14 4l-4 16")
    val Bot = icon("bot", "M5 9h14v10H5zM12 5v4M12 5h.01M9 13.5h.01M15 13.5h.01M9.5 16.5h5M3 13v2M21 13v2")
    val Wallet = icon("wallet", "M3 7a2 2 0 0 1 2-2h13v4M3 7v11a2 2 0 0 0 2 2h15V9H5a2 2 0 0 1-2-2M16 14.5h.01")
    val Journal = icon("journal", "M6 4h11a1 1 0 0 1 1 1v15H7a1 1 0 0 1-1-1zM6 8H4M6 12H4M6 16H4M10 8h5")
    val Bell = icon("bell", "M6 16v-5a6 6 0 0 1 12 0v5l2 2H4zM10 21h4")
    val Settings = icon(
        "settings",
        "M4 7h10M18 7h2M4 17h2M10 17h10M16 7m-2 0a2 2 0 1 0 4 0a2 2 0 1 0-4 0M8 17m-2 0a2 2 0 1 0 4 0a2 2 0 1 0-4 0",
    )
    val Check = icon("check", "M5 12l5 5L20 7")
    val ChevronDown = icon("chev", "M6 9l6 6 6-6")
    val Search = icon("search", "M11 4a7 7 0 1 0 0 14a7 7 0 0 0 0-14M16 16l5 5")
    val Back = icon("back", "M19 12H5M11 6l-6 6 6 6")
    val Close = icon("close", "M6 6l12 12M18 6L6 18")
    val Plus = icon("plus", "M12 5v14M5 12h14")
    val Trash = icon("trash", "M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13")
    val Sort = icon("sort", "M7 4v16M4 17l3 3 3-3M17 20V4M14 7l3-3 3 3")
    val Tune = icon(
        "tune",
        "M4 7h10M18 7h2M4 17h2M10 17h10M16 7m-2 0a2 2 0 1 0 4 0a2 2 0 1 0-4 0M8 17m-2 0a2 2 0 1 0 4 0a2 2 0 1 0-4 0",
    )
    val Play = icon("play", "M7 4l13 8-13 8z")
    val Info = icon("info", "M12 3a9 9 0 1 0 0 18a9 9 0 0 0 0-18M12 11v5M12 8h.01")
    val Power = icon("power", "M12 3v8M6.3 6.3a8 8 0 1 0 11.4 0")
    val ChevronRight = icon("chevr", "M9 6l6 6-6 6")
    val Lock = icon("lock", "M6 11h12v9H6zM8 11V8a4 4 0 0 1 8 0v3")
    val Key = icon("key", "M8 11a4 4 0 1 0 0 .1M11 13l9 8M16 18l2-2")
    val Devices = icon("devices", "M3 5h12v9H3zM6 18h6M9 14v4M17 8h4v12h-4zM19 17h.01")
    val Database = icon("db", "M4 6c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3zM4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3")
    val Refresh = icon("refresh", "M20 11a8 8 0 1 0-2.3 5.7M20 4v7h-7")
    val Share = icon("share", "M12 4v12M7 9l5-5 5 5M5 14v6h14v-6")
    val Calendar = icon("calendar", "M4 6h16v14H4zM4 10h16M8 3v5M16 3v5")
    val Globe = icon("globe", "M12 3a9 9 0 1 0 0 18a9 9 0 0 0 0-18M3 12h18M12 3c3.6 4 3.6 14 0 18M12 3c-3.6 4-3.6 14 0 18")
    val Company = icon("company", "M4 21V5l8-2v18M12 9h8v12M3 21h18M7 8h2M7 12h2M7 16h2M15 13h2M15 17h2")
    val Alert = icon("alert", "M12 3l10 18H2zM12 10v5M12 18h.01")
    val Stop = icon("stop", "M6 6h12v12H6z")
    val More = icon("more", "M12 5h.01M12 12h.01M12 19h.01")
    val Grid = icon("grid", "M4 4h7v7H4zM13 4h7v7h-7zM4 13h7v7H4zM13 13h7v7h-7z")
    val Menu = icon("menu", "M4 6h16M4 12h16M4 18h16")
    val Layers = icon("layers", "M12 3l9 5-9 5-9-5zM3 13l9 5 9-5")
    val Eye = icon("eye", "M2 12s4-7 10-7 10 7 10 7-4 7-10 7S2 12 2 12M12 12m-3 0a3 3 0 1 0 6 0a3 3 0 1 0-6 0")
    /** Not in the mockup set: [Eye] struck through, for a hidden study. */
    val EyeOff = icon("eye-off", "M2 12s4-7 10-7 10 7 10 7-4 7-10 7S2 12 2 12M12 12m-3 0a3 3 0 1 0 6 0a3 3 0 1 0-6 0M4 4l16 16")
    val Filter = icon("filter", "M4 6h16M7 12h10M10 18h4")

    // drawing tools (mockup "chart" B's rail)
    val Cursor = icon("cursor", "M5 3l14 8-6 2-2 6z")
    val Trend = icon("trend", "M4 19L20 5M4 19m-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0M20 5m-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0")
    val HLine = icon("hline", "M3 12h18")
    val VLine = icon("vline", "M12 3v18M9 6l3-3 3 3")
    val Fib = icon("fib", "M4 5h16M4 10h16M4 15h16M4 20h16")
    val Rect = icon("rect", "M4 7h16v10H4z")
    val Text = icon("text", "M5 6h14M12 6v13M9 19h6")
    val Ruler = icon("ruler", "M3 17L17 3l4 4L7 21zM8 12l2 2M11 9l2 2M14 6l2 2")
    val Magnet = icon("magnet", "M6 3v9a6 6 0 0 0 12 0V3h-4v9a2 2 0 0 1-4 0V3zM6 7h4M14 7h4")
    val Fullscreen = icon("fullscreen", "M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5")
    val Download = icon("download", "M12 4v11M7 11l5 5 5-5M5 20h14")
    val Palette = icon("palette", "M12 3.5c-3.2 4-6 7-6 10.3a6 6 0 0 0 12 0c0-3.3-2.8-6.3-6-10.3zM9.2 14.2a2.8 2.8 0 0 0 2.6 2.6")
}

/** Builds a line icon from mockup path data; pages with their own icon sets (e.g. news) use it too. */
internal fun icon(name: String, pathData: String): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = addPathNodes(pathData),
        fill = null,
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.7f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
