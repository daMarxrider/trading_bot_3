// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/*
 * Distressed edges (#391, the desktop's gui/distress.py): menus, dialogs, bottom sheets and tooltips that are no plain
 * rectangles, in the themes that name an [EdgeStyle].
 *
 * One mechanism, four styles. A style says how deep its edge eats into a popup, how each side's edge runs, how its
 * corners go, and what marks (creases, cracks, scanlines, a HUD's grid) its sheet and the panels' tile carry.
 *
 * - [edgeOutline] is a popup's shape. It is seeded by the style and the kind alone and walked in absolute dp along
 *   each side, so a popup that grows keeps the edge it had and gains more of it.
 * - [EdgeShape] gives a Material popup that shape (its clip and shadow), [edgeSheet] paints the sheet under its
 *   content: paper, grain, the style's marks and the inked edge.
 * - [edgeTexture] overlays the panels with the style's tile: grain and stains, or a screen's scanlines and grid.
 *
 * All lengths here are dp (the desktop's logical px).
 */

/** What a popup is: its edge's depth and seeds go by it. A [Sheet] is a bottom sheet: its bottom runs off screen. */
enum class PopupKind { Menu, Dialog, Tip, Sheet }

/** The edge styles a theme can name ([TradebotColors.edge]), with the desktop's numbers. */
enum class EdgeStyle(
    /** dp the edge may eat into a menu's, dialog's or sheet's side. */
    val depth: Float,
    /** and into a tooltip's, whose text sits close to it. */
    val tipDepth: Float,
    /** dp a cut corner wavers inwards: 0 cuts it clean (a chamfer). */
    val jitter: Float,
    /** The edge's line as a dash pattern, in the pen's widths; null: unbroken. */
    val dashes: FloatArray?,
    /** The edge glows inwards, a phosphor's or a neon tube's light. */
    val glow: Boolean,
    /** Put before a dialog's title (a terminal's prompt). */
    val prompt: String,
) {
    /** Torn newsprint (Extra Edition): a ragged edge, two corners torn away, creases and halftone. */
    Torn(13f, 3f, 3f, null, false, ""),

    /** An old card (Letterpress Gazette): straight sides with chips out of them, cracks, foxing, a cup ring. */
    Chipped(6f, 3f, 3f, null, false, ""),

    /** A CRT (Green Phosphor): chamfered, a corner dropped, bands of rows torn sideways, scanlines. */
    Glitch(10f, 3f, 0f, floatArrayOf(40f, 2f, 3f, 2f, 70f, 3f), true, "> "),

    /** A HUD (Neon Cyberdeck): cut corners, notches, a grid of crosses. */
    Notched(7f, 2.5f, 0f, floatArrayOf(28f, 4f, 5f, 4f, 52f, 6f), true, "// "),
    ;

    fun depthOf(kind: PopupKind): Float = if (kind == PopupKind.Tip) tipDepth else depth

    /** dp a popup's content keeps clear of the edge (desktop `edge_pad`). */
    fun pad(kind: PopupKind = PopupKind.Menu): Float = ceil(depthOf(kind)) + 1f
}

/** The brown of age spots and cup rings. */
private val FOXING = Color(0xFF8A5A22)

/** The pen of the inked edge, dp (its inner half shows: the sheet is clipped to the outline). */
private const val EDGE_PEN = 2.4f

private fun seed(vararg parts: Any): Int = parts.joinToString(":").hashCode()

private fun Random.uniform(a: Float, b: Float): Float = a + nextFloat() * (b - a)

/** A side's edge: an endless run of (step along the side, depth in from it), dp. */
private typealias Side = Iterator<Pair<Float, Float>>

private fun tornSide(rng: Random, depth: Float): Side = iterator {
    var drift = 0.5f
    while (true) {
        drift = (drift + rng.uniform(-0.3f, 0.3f)).coerceIn(0f, 1f)
        yield(rng.uniform(3f, 7f) to depth * (0.1f + 0.9f * drift) * (0.7f + 0.3f * rng.nextFloat()))
    }
}

private fun chippedSide(rng: Random, depth: Float): Side = iterator {
    var chip = 0
    while (true) {
        val step = rng.uniform(5f, 9f)
        if (chip > 0) {
            chip--
            yield(step to depth * (0.55f + 0.45f * rng.nextFloat()))
            continue
        }
        if (rng.nextFloat() < 0.05f) chip = rng.nextInt(1, 3)
        yield(step to max(0f, depth * 0.12f + rng.uniform(-0.4f, 0.4f)))
    }
}

private fun glitchSide(rng: Random, depth: Float): Side = iterator {
    while (true) {
        yield(rng.uniform(16f, 70f) to 1f)
        if (rng.nextFloat() < 0.5f) {
            val shove = depth * rng.uniform(0.35f, 1f)
            yield(0f to 1f)
            yield(rng.uniform(2f, 12f) to shove)
            yield(0f to shove)
        }
    }
}

private fun notchedSide(rng: Random, depth: Float): Side = iterator {
    while (true) {
        yield(rng.uniform(40f, 110f) to 0.5f)
        if (rng.nextFloat() < 0.4f) {
            val d = depth * rng.uniform(0.6f, 1f)
            yield(d to 0.5f)
            yield(rng.uniform(12f, 34f) to d)
            yield(d to d)
        }
    }
}

private fun EdgeStyle.side(rng: Random, depth: Float): Side = when (this) {
    EdgeStyle.Torn -> tornSide(rng, depth)
    EdgeStyle.Chipped -> chippedSide(rng, depth)
    EdgeStyle.Glitch -> glitchSide(rng, depth)
    EdgeStyle.Notched -> notchedSide(rng, depth)
}

/** How far each corner (0 top left, clockwise) is cut back along both sides; at least depth + 1, so a side's last
 * point never crosses the next side's first. */
private fun EdgeStyle.corners(rng: Random, depth: Float, small: Boolean): List<Float> = when (this) {
    EdgeStyle.Torn -> if (small) {
        List(4) { depth + 1 + rng.uniform(0f, 3f) }
    } else {
        val big = (0 until 4).shuffled(rng).take(2).toSet() // two corners torn clean away, two nicked
        List(4) { if (it in big) max(depth + 1, rng.uniform(15f, 25f)) else depth + 1 + rng.uniform(0f, 4f) }
    }
    EdgeStyle.Chipped -> List(4) { depth + 1 + rng.uniform(0f, 0.8f * depth) }
    EdgeStyle.Glitch -> if (small) {
        List(4) { depth + 1 + rng.uniform(0f, 2f) }
    } else {
        val dropped = rng.nextInt(4) // chamfered, one corner dropped: cut back further
        List(4) { if (it == dropped) depth + 1 + rng.uniform(7f, 8.5f) else depth + 1 + rng.uniform(1f, 3f) }
    }
    EdgeStyle.Notched -> {
        val wide = depth + 1 + if (small) 3f else rng.uniform(4.5f, 6f) // top left and bottom right cut wide
        List(4) { if (it == 0 || it == 2) wide else depth + 1 + rng.uniform(0f, 1.5f) }
    }
}

/** (position, depth) along a side from [start] to [end]: the run read from the side's beginning, so the edge at a
 * position doesn't change when the side gets longer. */
private fun walk(side: Side, start: Float, end: Float): List<Pair<Float, Float>> {
    val out = mutableListOf<Pair<Float, Float>>()
    var s = 0f
    var last: Float? = null
    while (side.hasNext()) {
        val (step, d) = side.next()
        if (s >= start && out.isEmpty() && last != null) out += start to last
        if (s > end) break
        if (s >= start) out += s to d
        last = d
        s += step
    }
    out += end to (last ?: 0f)
    return out
}

/** The outline of a [w] x [h] sheet, clockwise from the top left; a cut corner is a ragged tear between the two
 * sides' ends, never outwards. */
private fun around(w: Float, h: Float, sides: List<Side>, cuts: List<Float>, rng: Random, jitter: Float): List<Offset> {
    val corners = listOf(Offset(0f, 0f), Offset(w, 0f), Offset(w, h), Offset(0f, h))
    val normals = listOf(Offset(0f, 1f), Offset(-1f, 0f), Offset(0f, -1f), Offset(1f, 0f))
    val pts = mutableListOf<Offset>()
    for (i in 0 until 4) {
        val a = corners[i]
        val b = corners[(i + 1) % 4]
        val length = hypot(b.x - a.x, b.y - a.y)
        val u = (b - a) / length
        val n = normals[i]
        val start = min(cuts[i], length / 2 - 1)
        val end = max(length - cuts[(i + 1) % 4], length / 2 + 1)
        val side = walk(sides[i], start, end).map { (s, d) -> a + u * s + n * d }
        if (pts.isNotEmpty()) { // the tear across the corner before this side
            val from = pts.last()
            val to = side.first()
            for (f in floatArrayOf(0.33f, 0.66f)) {
                val j = rng.uniform(0f, 3f) * jitter / 3 // inwards: towards this side's inside
                pts += from + (to - from) * f + n * j
            }
        }
        pts += side
    }
    return pts
}

@Immutable
private data class OutlineKey(val style: EdgeStyle, val kind: PopupKind, val w: Int, val h: Int)

/** The outlines computed lately (a popup that animates its size asks for each size it passes). */
private val polygons = mutableMapOf<OutlineKey, List<Offset>>()

/** A bottom sheet's outline runs this far below its bottom: its torn bottom edge stays off screen. */
private const val SHEET_OVERHANG = 40

/** The outline of a [kind] popup of [w] x [h] dp in [style], as points in dp. */
fun edgePolygon(style: EdgeStyle, kind: PopupKind, w: Int, h: Int): List<Offset> {
    val tall = if (kind == PopupKind.Sheet) h + SHEET_OVERHANG else h
    val key = OutlineKey(style, kind, max(1, w), max(1, tall))
    if (polygons.size > 256) polygons.clear()
    return polygons.getOrPut(key) {
        val d = style.depthOf(kind)
        val sides = List(4) { style.side(Random(seed(style.name, kind.name, "side", it)), d) }
        val rng = Random(seed(style.name, kind.name, "corners"))
        val cuts = style.corners(rng, d, kind == PopupKind.Tip)
        around(key.w.toFloat(), key.h.toFloat(), sides, cuts, rng, style.jitter)
    }
}

/** [edgePolygon] for a popup of [size] px as a path in px. */
fun edgeOutline(style: EdgeStyle, kind: PopupKind, size: Size, density: Float): Path {
    val pts = edgePolygon(style, kind, (size.width / density).roundToInt(), (size.height / density).roundToInt())
    val sx = size.width / max(1f, (size.width / density).roundToInt().toFloat())
    val sy = size.height / max(1f, (size.height / density).roundToInt().toFloat())
    return Path().apply {
        pts.forEachIndexed { i, p -> if (i == 0) moveTo(p.x * sx, p.y * sy) else lineTo(p.x * sx, p.y * sy) }
        close()
    }
}

/** A Material popup's shape in a distressed theme: its clip and shadow follow the edge. */
@Immutable
data class EdgeShape(val style: EdgeStyle, val kind: PopupKind) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Generic(edgeOutline(style, kind, size, density.density))
}

// -- marks -----------------------------------------------------------------------------------------------------------

/** What a style's marks are drawn on: a [w] x [h] dp sheet in [ink], with the sheet's own seeded random numbers. */
private class Marks(val w: Float, val h: Float, val rng: Random, val ink: Color, val edge: Color)

private fun DrawScope.fold(a: Offset, b: Offset, ink: Color) {
    val d = b - a
    val length = d.getDistance().takeIf { it > 0f } ?: 1f
    val n = Offset(-d.y / length, d.x / length) * 7f
    val brush = Brush.linearGradient(
        0f to ink.copy(alpha = 0f),
        0.42f to ink.copy(alpha = 55 / 255f),
        0.5f to ink.copy(alpha = 110 / 255f),
        0.53f to Color.White.copy(alpha = 170 / 255f),
        0.65f to Color.White.copy(alpha = 60 / 255f),
        1f to Color.White.copy(alpha = 0f),
        start = a - n, end = a + n,
    )
    drawPath(Path().apply { moveTo((a - n).x, (a - n).y); lineTo((b - n).x, (b - n).y); lineTo((b + n).x, (b + n).y); lineTo((a + n).x, (a + n).y); close() }, brush)
}

private fun DrawScope.halftone(m: Marks, centre: Offset, r: Float, alpha: Int) {
    val dots = Path()
    val gap = 5f
    var row = 0
    var y = centre.y - r
    while (y < centre.y + r) {
        var x = centre.x - r
        while (x < centre.x + r) {
            val fall = 1 - hypot(x - centre.x, y - centre.y) / r
            if (fall > 0) {
                val s = 0.5f + 1.4f * fall
                val cx = x + if (row % 2 == 1) gap / 2 else 0f
                dots.addOval(Rect(cx - s, y - s, cx + s, y + s))
            }
            x += gap
        }
        y += gap
        row++
    }
    drawPath(dots, m.ink.copy(alpha = alpha / 255f))
}

private fun DrawScope.creases(m: Marks) {
    repeat(m.rng.nextInt(3, 6)) {
        // the ends as shares of the sheet: the folds stretch with it as it resizes
        val a = if (m.rng.nextFloat() < 0.5f) Offset(m.rng.nextFloat() * m.w, 0f) else Offset(0f, m.rng.nextFloat() * m.h)
        val b = if (m.rng.nextFloat() < 0.5f) Offset(m.rng.nextFloat() * m.w, m.h) else Offset(m.w, m.rng.nextFloat() * m.h)
        val mid = (a + b) / 2f + Offset(m.rng.uniform(-12f, 12f), m.rng.uniform(-12f, 12f))
        // the ends run on past the sheet's edge, so a fold ends under the clip, never squarely on the paper
        fun past(from: Offset, end: Offset) = (end - from).let { d -> end + d / (d.getDistance().takeIf { it > 0f } ?: 1f) * 16f }
        fold(past(mid, a), mid, m.ink)
        fold(mid, past(mid, b), m.ink)
    }
    halftone(m, Offset(m.rng.nextFloat() * m.w, m.rng.nextFloat() * m.h), max(40f, min(m.w, m.h) * 0.5f), 70)
}

private fun DrawScope.foxing(m: Marks, n: Int) {
    repeat(n) {
        val color = FOXING.copy(alpha = m.rng.nextInt(20, 50) / 255f)
        val r = m.rng.uniform(0.8f, 3.2f)
        drawCircle(color, r, Offset(m.rng.nextFloat() * m.w, m.rng.nextFloat() * m.h))
    }
}

private fun DrawScope.cracks(m: Marks) {
    val pen = Stroke(0.8f)
    val ink = m.ink.copy(alpha = 80 / 255f)
    repeat(m.rng.nextInt(2, 4)) {
        val side = m.rng.nextInt(4)
        var x = listOf(m.rng.nextFloat() * m.w, m.w, m.rng.nextFloat() * m.w, 0f)[side]
        var y = listOf(0f, m.rng.nextFloat() * m.h, m.h, m.rng.nextFloat() * m.h)[side]
        var angle = listOf(PI.toFloat() / 2, PI.toFloat(), -PI.toFloat() / 2, 0f)[side] + m.rng.uniform(-0.6f, 0.6f)
        val crack = Path().apply { moveTo(x, y) }
        repeat(m.rng.nextInt(5, 10)) {
            val run = m.rng.uniform(4f, 10f)
            val nx = x + cos(angle) * run
            val ny = y + sin(angle) * run
            crack.moveTo(x, y)
            crack.lineTo(nx, ny)
            if (m.rng.nextFloat() < 0.3f) { // a branch
                val b = angle + (if (m.rng.nextBoolean()) -1 else 1) * m.rng.uniform(0.6f, 1.1f)
                crack.moveTo(nx, ny)
                crack.lineTo(nx + cos(b) * 7, ny + sin(b) * 7)
            }
            x = nx
            y = ny
            angle += m.rng.uniform(-0.5f, 0.5f)
        }
        drawPath(crack, ink, style = pen)
    }
    foxing(m, m.rng.nextInt(5, 12))
    if (min(m.w, m.h) > 60) { // a cup ring by a corner
        val r = min(m.w, m.h) * m.rng.uniform(0.12f, 0.2f)
        val at = Offset(
            (if (m.rng.nextBoolean()) r else m.w - r) + m.rng.uniform(-6f, 6f),
            if (m.rng.nextBoolean()) r else m.h - r,
        )
        drawCircle(FOXING.copy(alpha = 40 / 255f), r, at, style = Stroke(2.2f))
    }
}

private fun DrawScope.scanlines(m: Marks, gap: Float, alpha: Int) {
    val lines = Path()
    var y = 0.5f
    while (y < m.h) {
        lines.addRect(Rect(0f, y - 0.5f, m.w, y + 0.5f))
        y += gap
    }
    drawPath(lines, m.ink.copy(alpha = alpha / 255f))
}

/** Single lit pixels, as a weak signal leaves on a screen. */
private fun DrawScope.noise(m: Marks, n: Int, alpha: Int) {
    repeat(n) {
        val color = m.edge.copy(alpha = m.rng.nextInt(alpha / 2, alpha) / 255f)
        drawRect(color, Offset((m.rng.nextFloat() * m.w).toInt().toFloat(), (m.rng.nextFloat() * m.h).toInt().toFloat()), Size(1f, 1f))
    }
}

/** Scanlines, noise and tears: bands of rows lit up and shoved sideways, the edge's light torn off with them. */
private fun DrawScope.tears(m: Marks) {
    scanlines(m, 3f, 18)
    noise(m, (m.w * m.h / 500).toInt(), 110)
    repeat(m.rng.nextInt(2, 5)) {
        val y = (m.rng.nextFloat() * m.h).toInt().toFloat()
        val band = m.rng.nextInt(2, 6).toFloat()
        val x0 = m.rng.uniform(-0.2f, 0.5f) * m.w
        drawRect(m.edge.copy(alpha = 34 / 255f), Offset(x0, y), Size(m.rng.uniform(0.3f, 0.8f) * m.w, band))
        // the shoved piece of the edge's own line
        drawRect(m.edge.copy(alpha = 170 / 255f), Offset(m.rng.uniform(3f, 10f), y), Size(m.rng.uniform(6f, 24f), 1.2f))
    }
}

/** A HUD's plot: crosses on a grid and noise. */
private fun DrawScope.hud(m: Marks) {
    val crosses = Path()
    var x = 16.5f
    while (x < m.w) {
        var y = 16.5f
        while (y < m.h) {
            crosses.moveTo(x - 2.5f, y); crosses.lineTo(x + 2.5f, y)
            crosses.moveTo(x, y - 2.5f); crosses.lineTo(x, y + 2.5f)
            y += 32f
        }
        x += 32f
    }
    drawPath(crosses, m.edge.copy(alpha = 70 / 255f), style = Stroke(1f))
    noise(m, (m.w * m.h / 900).toInt(), 90)
}

private fun DrawScope.marks(style: EdgeStyle, m: Marks) = when (style) {
    EdgeStyle.Torn -> creases(m)
    EdgeStyle.Chipped -> cracks(m)
    EdgeStyle.Glitch -> tears(m)
    EdgeStyle.Notched -> hud(m)
}

/** The panels' stains, drawn on a [TILE] dp tile (wrapped around by the caller, so it has no seam). */
private fun DrawScope.stains(style: EdgeStyle, m: Marks) {
    when (style) {
        EdgeStyle.Torn -> halftone(m, Offset(m.w * 0.7f, m.h * 0.3f), m.w * 0.3f, 34)
        EdgeStyle.Chipped -> foxing(m, 10)
        EdgeStyle.Glitch -> scanlines(m, 4f, 9)
        EdgeStyle.Notched -> {
            val grid = Path()
            var v = 0.5f
            while (v < TILE) {
                grid.addRect(Rect(v - 0.5f, 0f, v + 0.5f, TILE.toFloat()))
                grid.addRect(Rect(0f, v - 0.5f, TILE.toFloat(), v + 0.5f))
                v += 32f
            }
            drawPath(grid, m.edge.copy(alpha = 16 / 255f))
        }
    }
}

// -- grain and the panels' tile ----------------------------------------------------------------------------------------

private const val GRAIN = 96

/** The grain's alpha per pixel (0..21 of 255), the desktop's numbers in spirit: fixed, so every sheet has the same. */
private val GRAIN_ALPHA: ByteArray = Random(391).let { r -> ByteArray(GRAIN * GRAIN) { r.nextInt(0, 22).toByte() } }

private val grains = mutableMapOf<Color, ImageBitmap>()

/** A tile of fine grain: [ink] at a random, faint alpha per device pixel. */
private fun grain(ink: Color): ImageBitmap = grains.getOrPut(ink) {
    val image = ImageBitmap(GRAIN, GRAIN)
    val canvas = Canvas(image)
    val byAlpha = Array(22) { mutableListOf<Offset>() }
    for (i in 0 until GRAIN * GRAIN) byAlpha[GRAIN_ALPHA[i].toInt()] += Offset(i % GRAIN + 0.5f, i / GRAIN + 0.5f)
    byAlpha.forEachIndexed { a, points ->
        if (a == 0 || points.isEmpty()) return@forEachIndexed
        val paint = Paint().apply { color = ink.copy(alpha = a / 255f); strokeWidth = 1f; strokeCap = StrokeCap.Square }
        canvas.drawPoints(PointMode.Points, points, paint)
    }
    image
}

private fun grainBrush(ink: Color): Brush = ShaderBrush(ImageShader(grain(ink), TileMode.Repeated, TileMode.Repeated))

/** dp, the side of a panel's tile. */
const val TILE = 256

private data class TileKey(val style: EdgeStyle, val ink: Color, val edge: Color, val density: Float)

private val tiles = mutableMapOf<TileKey, ImageBitmap>()

/** A seamless tile for the panels: see-through, with the grain and the style's stains or scanlines. */
private fun tile(style: EdgeStyle, ink: Color, edge: Color, density: Float): ImageBitmap = tiles.getOrPut(TileKey(style, ink, edge, density)) {
    val side = (TILE * density).roundToInt()
    val image = ImageBitmap(side, side)
    val canvas = Canvas(image)
    CanvasDrawScope().draw(Density(density), LayoutDirection.Ltr, canvas, Size(side.toFloat(), side.toFloat())) {
        drawRect(grainBrush(ink))
        scale(density, density, pivot = Offset.Zero) {
            for (dx in listOf(-TILE, 0, TILE)) for (dy in listOf(-TILE, 0, TILE)) {
                translate(dx.toFloat(), dy.toFloat()) {
                    stains(style, Marks(TILE.toFloat(), TILE.toFloat(), Random(seed("tile", style.name)), ink, edge))
                }
            }
        }
    }
    image
}

/** The panels' texture in a distressed theme (desktop: the panels' QSS `background-image`); nothing in the others. */
fun Modifier.edgeTexture(colors: TradebotColors): Modifier {
    val style = colors.edge ?: return this
    return drawBehind {
        val image = tile(style, colors.text, colors.edgeInk, density)
        drawRect(ShaderBrush(ImageShader(image, TileMode.Repeated, TileMode.Repeated)))
    }
}

// -- a popup's sheet ---------------------------------------------------------------------------------------------------

/**
 * Paints a [kind] popup's sheet under its content in [colors]' edge style: the paper ([TradebotColors.menu]), the
 * grain, the style's marks, a glow for a screen, and the inked edge. Put it on a popup whose own fill is transparent
 * and whose shape is [EdgeShape]; nothing in a theme without an edge.
 */
fun Modifier.edgeSheet(colors: TradebotColors, kind: PopupKind): Modifier {
    val style = colors.edge ?: return this
    return drawWithCache {
        val path = edgeOutline(style, kind, size, density)
        val grain = grainBrush(colors.text)
        val dashes = style.dashes?.let { d -> PathEffect.dashPathEffect(FloatArray(d.size) { d[it] * EDGE_PEN * density }) }
        val w = size.width / density
        val h = size.height / density
        onDrawBehind {
            drawPath(path, colors.menu)
            clipPath(path) {
                drawRect(grain, size = Size(size.width, size.height + SHEET_OVERHANG * density))
                scale(density, density, pivot = Offset.Zero) {
                    marks(style, Marks(w, h, Random(seed("marks", style.name, kind.name)), colors.text, colors.edgeInk))
                }
                if (style.glow) { // wide, faint strokes under the line: clipped, its light falls inwards only
                    for ((width, alpha) in listOf(14f to 18, 8f to 34, 4f to 70)) {
                        drawPath(path, colors.edgeInk.copy(alpha = alpha / 255f), style = Stroke(width * density))
                    }
                }
                drawPath(path, colors.edgeInk, style = Stroke(EDGE_PEN * density, pathEffect = dashes))
            }
        }
    }
}
