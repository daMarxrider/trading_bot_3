// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlin.math.hypot
import kotlin.math.max

/**
 * The Liquid theme's glass (#373, the desktop's `gui/liquid.py`): the screens show a dark backdrop with three soft
 * lights, and panels drawn with [panel] refract it through a bevelled rim with a little chromatic aberration. The
 * light on the rim follows the last touch and touches leave ripples ([GlassMotion]).
 *
 * The backdrop is computed, not captured: Compose can't read what is under a layer, so a panel draws the part of
 * the backdrop behind it itself, bent by the shader (Android 13+, AGSL), or straight with a lit rim before that.
 */

/** The "Glass motion" setting (desktop `glass_motion`). */
enum class GlassMotion(val label: String, val summary: String) {
    System("Follows the system", "Calm while animations are off in the system settings, else Full"),
    Full("Full", "The light follows your finger and touches ripple through the glass"),
    Calm("Calm", "The light follows your finger, no ripples"),
    Off("Off", "The glass stays still"),
}

/** What [GlassMotion] comes to now. */
enum class MotionLevel { Full, Calm, Off }

fun motionLevel(setting: GlassMotion, reducedMotion: Boolean): MotionLevel = when (setting) {
    GlassMotion.Full -> MotionLevel.Full
    GlassMotion.Calm -> MotionLevel.Calm
    GlassMotion.Off -> MotionLevel.Off
    GlassMotion.System -> if (reducedMotion) MotionLevel.Calm else MotionLevel.Full
}

/** A light of the backdrop: centre as a share of the window's width and height, radius as a share of its longer side. */
class BackdropLight(val x: Float, val y: Float, val radius: Float, val color: Color)

val BACKDROP_BASE = Color(0xFF030408)
val BACKDROP_LIGHTS = listOf(
    BackdropLight(0.2f, 0.2f, 0.35f, Color(255, 60, 120).copy(alpha = 0.55f)),
    BackdropLight(0.8f, 0.3f, 0.4f, Color(40, 140, 255).copy(alpha = 0.6f)),
    BackdropLight(0.5f, 0.95f, 0.45f, Color(60, 255, 190).copy(alpha = 0.35f)),
)

/**
 * How much of [TradebotColors.bg] lies over the lights on a screen's own background: text sits right on it on the
 * phone, and at a light's centre muted text needs it to stay readable (4.5:1). The glass shows them unveiled.
 */
const val SCREEN_VEIL = 0.5f

/** The tint of a panel's glass (desktop `Optics.tint`). */
val GLASS_TINT = Color(6, 8, 18).copy(alpha = 0.5f)

/** Ripples alive at once, how long one lasts, and how far a finger moves before the next one. */
const val TRAIL = 6
const val TRAIL_LIFE_S = 4f
val TRAIL_STEP = 14.dp

/** A ripple where a finger went down or moved; [start] is its first frame's time (ns), -1 until then. */
class Ripple(val at: Offset, var start: Long = -1L)

/** Ages of [ripples] in s at frame time [now] (ns); -1 for a ripple not started yet, one already gone, or an empty slot. */
fun rippleAges(ripples: List<Ripple>, now: Long): FloatArray = FloatArray(TRAIL) { i ->
    val r = ripples.getOrNull(i) ?: return@FloatArray -1f
    if (r.start < 0) return@FloatArray -1f
    val age = (now - r.start) / 1e9f
    if (age in 0f..TRAIL_LIFE_S) age else -1f
}

/** The touch state the panels draw with; one per app, in [LocalLiquid] while the Liquid theme is on. */
@Stable
class LiquidState {
    var motion by mutableStateOf(MotionLevel.Full)
    /** The app's size, px: the backdrop's lights are placed in it. */
    var window by mutableStateOf(Size.Zero)
    /** The last touch, px in the app; null before the first one. */
    var light by mutableStateOf<Offset?>(null)
    val ripples = mutableStateListOf<Ripple>()
    /** The latest frame's time (ns) while ripples run. */
    var now by mutableLongStateOf(0L)
    private var last: Offset? = null

    /** A finger at [at]: the light follows it (not at [MotionLevel.Off]), and at [MotionLevel.Full] a ripple goes down
     * when it touches down or has moved [step] px since the last one. */
    fun touch(at: Offset, down: Boolean, step: Float) {
        if (motion == MotionLevel.Off) return
        light = at
        if (motion != MotionLevel.Full) return
        val previous = last
        if (down || previous == null || hypot(at.x - previous.x, at.y - previous.y) > step) {
            last = at
            if (ripples.size >= TRAIL) ripples.removeAt(0)
            ripples.add(Ripple(at))
        }
    }

    /** A frame at [nanos]: ripples start, and those that ran out go. */
    fun frame(nanos: Long) {
        now = nanos
        ripples.forEach { if (it.start < 0) it.start = nanos }
        ripples.removeAll { (nanos - it.start) / 1e9f > TRAIL_LIFE_S }
    }

    fun calm() {
        ripples.clear()
        last = null
        if (motion == MotionLevel.Off) light = null
    }
}

val LocalLiquid = staticCompositionLocalOf<LiquidState?> { null }

/** The app's root in the Liquid theme: its size and the touches, without taking any touch away from the app. */
fun Modifier.liquidRoot(state: LiquidState): Modifier = composed {
    LaunchedEffect(state) {
        while (true) {
            snapshotFlow { state.ripples.size }.first { it > 0 }
            while (state.ripples.isNotEmpty()) withFrameNanos { state.frame(it) }
        }
    }
    val step = with(androidx.compose.ui.platform.LocalDensity.current) { TRAIL_STEP.toPx() }
    onSizeChanged { state.window = Size(it.width.toFloat(), it.height.toFloat()) }
        .pointerInput(state) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull() ?: continue
                    if (change.pressed) state.touch(change.position, change.changedToDown(), step)
                }
            }
        }
}

/** The backdrop as seen from a box at [origin] (px in the app) of an app of [window] size. */
fun DrawScope.drawBackdrop(origin: Offset, window: Size) {
    drawRect(BACKDROP_BASE)
    if (window.width <= 0f || window.height <= 0f) return
    val longer = max(window.width, window.height)
    BACKDROP_LIGHTS.forEach { light ->
        val centre = Offset(light.x * window.width, light.y * window.height) - origin
        drawRect(Brush.radialGradient(listOf(light.color, light.color.copy(alpha = 0f)), centre, light.radius * longer))
    }
}

/** A screen's background: the Liquid backdrop under a [SCREEN_VEIL], else the palette's [TradebotColors.bg]. */
fun Modifier.screenBackground(): Modifier = composed {
    val colors = LocalTradebotColors.current
    val liquid = LocalLiquid.current
    if (!colors.liquid || liquid == null) return@composed background(colors.bg)
    var origin by remember { mutableStateOf(Offset.Zero) }
    onGloballyPositioned { origin = it.positionInRoot() }.drawBehind {
        drawBackdrop(origin, liquid.window)
        drawRect(colors.bg.copy(alpha = SCREEN_VEIL))
    }
}

/** What a panel's glass is drawn with. */
class GlassSpec(
    /** Where the panel is in the app and the app's size, px. */
    val origin: Offset,
    val window: Size,
    val radius: Float,
    /** The light (the last touch), px in the panel. */
    val light: Offset,
    val tint: Color,
    /** Per ripple slot: x and y (px in the panel) and age (s, -1 for none). */
    val ripples: FloatArray,
    val density: Float,
    /** The glass's own size: larger than the panel where it runs into the screen's edge ([panel] `edges`). */
    val box: Size,
)

/** Draws a panel's glass: AGSL on Android 13 and newer, [PlainGlass] before that. */
fun interface GlassPainter {
    fun DrawScope.paint(glass: GlassSpec)
}

@Composable
expect fun rememberGlassPainter(): GlassPainter

/** Whether the system asks for less motion (Android: animations off in the developer or accessibility settings). */
@Composable
expect fun systemReducedMotion(): Boolean

/** The glass without a shader: the backdrop straight through, the tint, a sheen at the top and a lit rim. */
val PlainGlass = GlassPainter { glass ->
    val shape = RoundRect(0f, 0f, glass.box.width, glass.box.height, CornerRadius(glass.radius))
    clipPath(Path().apply { addRoundRect(shape) }) {
        drawBackdrop(glass.origin, glass.window)
        drawRect(glass.tint)
        drawRect(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.06f), Color.Transparent), endY = size.height * 0.45f))
    }
    drawRoundRect(
        Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.30f), Color.White.copy(alpha = 0.07f)), endY = glass.box.height),
        size = glass.box, cornerRadius = CornerRadius(glass.radius), style = Stroke(glass.density),
    )
}

/** A side of a panel that runs into the screen's edge: its glass carries on past it, with no rim there. */
enum class Edge { Start, Top, End, Bottom }

/** How far the glass carries on past an [Edge]: past its bevel, so the rim along the other edges ends square. */
private val BLEED = 64.dp

/**
 * A panel: glass in the Liquid theme, else [fill] (the surface by default) in a rounded rectangle of [radius].
 * [edges] are the sides that run into the screen's edge (the navigation bar's start, end and bottom; a sheet's
 * bottom): no rim and no rounded corners there.
 */
fun Modifier.panel(
    radius: Dp = 0.dp,
    edges: Set<Edge> = emptySet(),
    fill: Color? = null,
    tint: Color = GLASS_TINT,
): Modifier = composed {
    val colors = LocalTradebotColors.current
    val liquid = LocalLiquid.current
    if (!colors.liquid || liquid == null) {
        fun corner(a: Edge, b: Edge) = if (a in edges || b in edges) 0.dp else radius
        val shape = RoundedCornerShape(
            corner(Edge.Top, Edge.Start), corner(Edge.Top, Edge.End), corner(Edge.Bottom, Edge.End), corner(Edge.Bottom, Edge.Start),
        )
        return@composed background(fill ?: colors.surface, shape)
    }
    val painter = rememberGlassPainter()
    var origin by remember { mutableStateOf(Offset.Zero) }
    onGloballyPositioned { origin = it.positionInRoot() }.drawBehind {
        val bleed = BLEED.toPx()
        fun out(edge: Edge) = if (edge in edges) bleed else 0f
        // the glass's box, from its top left (px in the panel) and in the app
        val shift = Offset(-out(Edge.Start), -out(Edge.Top))
        val box = Size(size.width + out(Edge.Start) + out(Edge.End), size.height + out(Edge.Top) + out(Edge.Bottom))
        val at = origin + shift
        val ages = rippleAges(liquid.ripples, liquid.now)
        val ripples = FloatArray(TRAIL * 3) { k ->
            val i = k / 3
            when (k % 3) {
                0 -> (liquid.ripples.getOrNull(i)?.at?.x ?: 0f) - at.x
                1 -> (liquid.ripples.getOrNull(i)?.at?.y ?: 0f) - at.y
                else -> ages[i]
            }
        }
        // before any touch the light sits up and to the right, as on the desktop
        val light = (liquid.light ?: Offset(liquid.window.width * 0.7f, liquid.window.height * 0.2f)) - at
        val spec = GlassSpec(at, liquid.window, radius.toPx(), light, tint, ripples, density, box)
        // only the panel is drawn of a glass that carries on past it
        clipRect { translate(shift.x, shift.y) { with(painter) { paint(spec) } } }
    }
}

/** The Liquid state for [motion], with the frame loop and the reset when motion goes down. */
@Composable
fun rememberLiquidState(motion: GlassMotion): LiquidState {
    val state = remember { LiquidState() }
    val level = motionLevel(motion, systemReducedMotion())
    LaunchedEffect(level) {
        state.motion = level
        if (level != MotionLevel.Full) state.calm()
    }
    return state
}
