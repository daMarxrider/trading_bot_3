// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import kotlin.math.pow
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

/**
 * The tint of a panel's glass (desktop `Optics.tint`): dark enough that muted text stays at 4.5:1 at a light's
 * centre with the shader's glow and sheen ([GLASS_HIGHLIGHT]) added on top.
 */
val GLASS_TINT = Color(6, 8, 18).copy(alpha = 0.65f)

/** How wide a panel's lit bevel is at most: text sits at least [TEXT_INSET_DP] in, past most of it. */
const val BEVEL_MAX_DP = 24f

/** The least a panel's text sits from its edge. */
const val TEXT_INSET_DP = 16f

/**
 * The most the shader adds where text is: the glow under the finger, the sheen at the top, and the
 * bevel's light [TEXT_INSET_DP] in from the edge.
 */
val GLASS_HIGHLIGHT = 0.8f * (0.07f + 0.05f + 0.55f * (1f - TEXT_INSET_DP / BEVEL_MAX_DP).pow(2.6f))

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
    /** Whether the glass can show touches at all ([GlassPainter.animated]); else they are not even recorded. */
    var animated = true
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
        if (motion == MotionLevel.Off || !animated) return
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

/** The backdrop as seen from a box of [box] size at [origin] (px in the app), in an app of [window] size. */
fun DrawScope.drawBackdrop(origin: Offset, window: Size, box: Size = size) {
    drawRect(BACKDROP_BASE, size = box)
    if (window.width <= 0f || window.height <= 0f) return
    val longer = max(window.width, window.height)
    BACKDROP_LIGHTS.forEach { light ->
        val centre = Offset(light.x * window.width, light.y * window.height) - origin
        drawRect(Brush.radialGradient(listOf(light.color, light.color.copy(alpha = 0f)), centre, light.radius * longer), size = box)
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
interface GlassPainter {
    /** Whether it shows the light and the ripples: if not, touches are neither recorded nor redrawn. */
    val animated: Boolean

    fun DrawScope.paint(glass: GlassSpec)
}

@Composable
expect fun rememberGlassPainter(): GlassPainter

/** Whether the system asks for less motion (Android: animations off in the developer or accessibility settings). */
@Composable
expect fun systemReducedMotion(): Boolean

/** The glass without a shader: the backdrop straight through, the tint, a sheen at the top and a lit rim. */
object PlainGlass : GlassPainter {
    override val animated = false

    override fun DrawScope.paint(glass: GlassSpec) {
        val box = glass.box
        val shape = RoundRect(0f, 0f, box.width, box.height, CornerRadius(glass.radius))
        clipPath(Path().apply { addRoundRect(shape) }) {
            drawBackdrop(glass.origin, glass.window, box)
            drawRect(glass.tint, size = box)
            drawRect(
                Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.06f), Color.Transparent), endY = box.height * 0.45f),
                size = box,
            )
        }
        drawRoundRect(
            Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.30f), Color.White.copy(alpha = 0.07f)), endY = box.height),
            size = box, cornerRadius = CornerRadius(glass.radius), style = Stroke(glass.density),
        )
    }
}

/** Where a panel's glass sits and how big it is, px: [size] grown by [bleed] past each of [edges]. */
fun glassBox(size: Size, edges: Set<Edge>, bleed: Float): Pair<Offset, Size> {
    fun out(edge: Edge) = if (edge in edges) bleed else 0f
    val shift = Offset(0f - out(Edge.Start), 0f - out(Edge.Top)) // not -0f: Offset compares its bits
    return shift to Size(size.width + out(Edge.Start) + out(Edge.End), size.height + out(Edge.Top) + out(Edge.Bottom))
}

/** A side of a panel that runs into the screen's edge: its glass carries on past it, with no rim there. */
enum class Edge { Start, Top, End, Bottom }

/** How far the glass carries on past an [Edge]: past its bevel, so the rim along the other edges ends square. */
private val BLEED = 64.dp

/**
 * A panel: glass in the Liquid theme, else [fill] (the surface by default; callers with a [radius] clip to their
 * shape). [edges] are the sides that run into the screen's edge (the navigation bar's start, end and bottom; a
 * sheet's bottom): no rim and no rounded corners there.
 *
 * The backdrop is placed by the panel's position in the app's root: a panel inside a dialog or a bottom sheet
 * (another window, another root) would show the wrong part of it. None is today.
 */
fun Modifier.panel(
    radius: Dp = 0.dp,
    edges: Set<Edge> = emptySet(),
    fill: Color? = null,
    tint: Color = GLASS_TINT,
): Modifier = composed {
    val colors = LocalTradebotColors.current
    val liquid = LocalLiquid.current
    // a distressed theme's panels carry its tile (#391): grain and stains, scanlines or a grid
    if (!colors.liquid || liquid == null) return@composed background(fill ?: colors.surface).edgeTexture(colors)
    val painter = rememberGlassPainter()
    var origin by remember { mutableStateOf(Offset.Zero) }
    onGloballyPositioned { origin = it.positionInRoot() }.drawBehind {
        val (shift, box) = glassBox(size, edges, BLEED.toPx())
        val at = origin + shift
        // the touch state is read only by a painter that shows it: each read redraws the panel on every touch
        val ripples = if (painter.animated) rippleSlots(liquid.ripples, liquid.now, at) else NO_RIPPLES
        val touched = if (painter.animated) liquid.light else null
        // before any touch the light sits up and to the right, as on the desktop
        val light = (touched ?: Offset(liquid.window.width * 0.7f, liquid.window.height * 0.2f)) - at
        val spec = GlassSpec(at, liquid.window, radius.toPx(), light, tint, ripples, density, box)
        // only the panel is drawn of a glass that carries on past it
        clipRect { translate(shift.x, shift.y) { with(painter) { paint(spec) } } }
    }
}

/** Per ripple slot x, y (px from [at]) and age (s, -1 for none), for the shader. */
fun rippleSlots(ripples: List<Ripple>, now: Long, at: Offset): FloatArray {
    val ages = rippleAges(ripples, now)
    return FloatArray(TRAIL * 3) { k ->
        val r = ripples.getOrNull(k / 3)
        when (k % 3) {
            0 -> (r?.at?.x ?: 0f) - at.x
            1 -> (r?.at?.y ?: 0f) - at.y
            else -> ages[k / 3]
        }
    }
}

private val NO_RIPPLES = FloatArray(TRAIL * 3) { if (it % 3 == 2) -1f else 0f }

/** The Liquid state for [motion]: its level from the first frame on, calmed when the level goes down. */
@Composable
fun rememberLiquidState(motion: GlassMotion): LiquidState {
    val level = motionLevel(motion, systemReducedMotion())
    val animated = rememberGlassPainter().animated
    val state = remember { LiquidState().apply { this.motion = level; this.animated = animated } }
    LaunchedEffect(level) {
        state.motion = level
        if (level != MotionLevel.Full) state.calm()
    }
    return state
}
