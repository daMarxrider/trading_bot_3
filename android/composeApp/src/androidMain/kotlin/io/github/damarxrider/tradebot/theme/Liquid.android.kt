// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import android.graphics.RuntimeShader
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.platform.LocalContext
import kotlin.math.max

/** One shader for every panel: each sets its uniforms right before it draws, all on the main thread. */
private val sharedGlass: GlassPainter by lazy {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) AgslGlass() else PlainGlass
}

@Composable
actual fun rememberGlassPainter(): GlassPainter = sharedGlass

private fun animationsOff(resolver: ContentResolver) =
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/** The animator scale, followed while the app runs: changing it doesn't restart the activity. */
@Composable
actual fun systemReducedMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    var off by remember(resolver) { mutableStateOf(animationsOff(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                off = animationsOff(resolver)
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return off
}

/** Optics of the glass (desktop `liquid.Optics`, the sketch's FX): refraction, bevel, aberration, light, ripples. */
private const val REFRACTION = 0.02f
private const val BEVEL_DEPTH = 0.2f
private const val BEVEL_WIDTH = 0.3f
private const val ABERRATION = 0.35f
private const val SPECULAR = 0.8f
private const val RIPPLE = 0.8f
private const val VISCOSITY = 0.3f

/**
 * The desktop's lens shader in AGSL. The backdrop is computed here (the base and the lights, as [drawBackdrop]
 * draws them) at the bent coordinates, so the glass needs no picture of what is under it.
 */
private val SHADER = """
uniform float2 size;
uniform float2 origin;
uniform float radius;
uniform float dpr;
uniform float2 light;
uniform half4 tint;
uniform float3 ripple[$TRAIL];
uniform float rippling;
uniform half3 base;
uniform float3 lightAt[3];
uniform half4 lightColor[3];

half3 backdrop(float2 w) {
    half3 c = base;
    for (int i = 0; i < 3; i++) {
        float t = clamp(distance(w, lightAt[i].xy) / lightAt[i].z, 0.0, 1.0);
        c = mix(c, lightColor[i].rgb, lightColor[i].a * (1.0 - t));
    }
    return c;
}

float sdRound(float2 p, float2 h, float r) {
    float2 q = abs(p - h) - h + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

half4 main(float2 p) {
    float2 h = size * 0.5;
    float r = min(radius, min(h.x, h.y));
    float d = sdRound(p, h, r);
    if (d > 0.5) return half4(0.0);
    float2 e = float2(1.0, 0.0);
    float2 n = normalize(float2(sdRound(p + e.xy, h, r) - sdRound(p - e.xy, h, r),
                                sdRound(p + e.yx, h, r) - sdRound(p - e.yx, h, r)) + 1e-5);
    float m = min(min(h.x, h.y), 150.0 * dpr);
    float bw = clamp($BEVEL_WIDTH * m, 6.0 * dpr, $BEVEL_MAX_DP * dpr);
    float ed = 1.0 - clamp(-d / bw, 0.0, 1.0);
    float2 off = -n * ed * ed * $BEVEL_DEPTH * m + (h - p) * $REFRACTION;
    float wave = 0.0;
    for (int j = 0; j < $TRAIL; j++) {
        float3 t = ripple[j];
        if (rippling > 0.5 && t.z >= 0.0) {
            float2 dv = p - t.xy;
            float rc = length(dv) / dpr;
            float reach = t.z * (520.0 - $VISCOSITY * 300.0);
            float w = sin(rc * (0.11 - $VISCOSITY * 0.06) - t.z * (10.0 - $VISCOSITY * 5.0))
                * exp(-t.z * (1.2 + $VISCOSITY * 1.6)) * exp(-rc * 0.011) * (1.0 - smoothstep(reach, reach + 40.0, rc));
            off += normalize(dv + 1e-4) * w * $RIPPLE * 14.0 * dpr;
            wave += w;
        }
    }
    float2 q = origin + p + off;
    float2 split = off * $ABERRATION + n * ed * $ABERRATION * 5.0 * dpr;
    half3 col = half3(backdrop(q + split).r, backdrop(q).g, backdrop(q - split).b);
    col = mix(col, tint.rgb, tint.a);
    float facing = 0.5 + 0.5 * dot(n, normalize(light - h + 1e-3));
    col += $SPECULAR * pow(ed, 2.6) * facing * 0.55;
    col += $SPECULAR * 0.07 * exp(-length(light - p) / (170.0 * dpr));
    col += $SPECULAR * 0.05 * (1.0 - smoothstep(0.0, m * 0.9, p.y));
    col += wave * $RIPPLE * 0.03;
    col = mix(col, half3(1.0), 0.16 * smoothstep(-1.4 * dpr, 0.0, d));
    // less than a step of noise: the slow fades show no bands (#376)
    col += (fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453) - 0.5) / 255.0;
    float a = clamp(0.5 - d, 0.0, 1.0);
    return half4(col * a, a);
}
"""

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class AgslGlass : GlassPainter {
    override val animated = true
    private val shader = RuntimeShader(SHADER)
    private val brush = ShaderBrush(shader)
    private val base = floatArrayOf(BACKDROP_BASE.red, BACKDROP_BASE.green, BACKDROP_BASE.blue)

    override fun androidx.compose.ui.graphics.drawscope.DrawScope.paint(glass: GlassSpec) {
        val w = glass.window
        if (w.width <= 0f || w.height <= 0f) return with(PlainGlass) { paint(glass) }
        val longer = max(w.width, w.height)
        shader.setFloatUniform("size", glass.box.width, glass.box.height)
        shader.setFloatUniform("origin", glass.origin.x, glass.origin.y)
        shader.setFloatUniform("radius", glass.radius)
        shader.setFloatUniform("dpr", glass.density)
        shader.setFloatUniform("light", glass.light.x, glass.light.y)
        shader.setFloatUniform("tint", glass.tint.red, glass.tint.green, glass.tint.blue, glass.tint.alpha)
        shader.setFloatUniform("ripple", glass.ripples)
        shader.setFloatUniform("rippling", if ((0 until TRAIL).any { glass.ripples[it * 3 + 2] >= 0f }) 1f else 0f)
        shader.setFloatUniform("base", base)
        shader.setFloatUniform(
            "lightAt",
            FloatArray(9) { k ->
                val l = BACKDROP_LIGHTS[k / 3]
                when (k % 3) {
                    0 -> l.x * w.width
                    1 -> l.y * w.height
                    else -> l.radius * longer
                }
            },
        )
        shader.setFloatUniform(
            "lightColor",
            FloatArray(12) { k ->
                val c = BACKDROP_LIGHTS[k / 4].color
                when (k % 4) {
                    0 -> c.red
                    1 -> c.green
                    2 -> c.blue
                    else -> c.alpha
                }
            },
        )
        drawRect(brush, size = glass.box)
    }
}
