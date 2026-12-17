# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Liquid theme's glass (#373): every panel is a lens that refracts the backdrop behind it.

How it is put together:

* :func:`paint_backdrop` paints the backdrop: a near-black base, three soft coloured lights and
  a soft drop shadow under each panel (only outside the panels, so the glass doesn't refract its
  own shadow).
* :class:`LiquidController` renders that backdrop into an image, again only when the window's
  size or a panel's place changes, and puts a :class:`GlassLens` under each panel.
* Widgets under the glass (the chart, marked with the property ``underGlass``) are painted into
  that image too, after they repaint and only where a lens is over them.
* A :class:`GlassLens` is a ``QOpenGLWidget`` that fills its panel below the panel's own widgets.
  One GLSL shader draws the panel from the part of the image behind it: refraction through a
  deep bevel, an RGB split at the rim, a dark tint, a specular edge that faces the pointer, and
  ripples that follow the pointer.

Only uniforms change while the pointer moves; the image is uploaded again only when it changes.
Nothing animates while the pointer is still and the ripples have died out. The pointer is polled
(a few times a second while idle) rather than filtered out of every event, which would run
Python for each one.

Without OpenGL (no driver, a VM, a shader that doesn't build) the panels keep the theme's tinted
fill and the backdrop still draws their shadows.
"""

from __future__ import annotations

import logging
import math
import time
from collections import deque
from dataclasses import dataclass, field
from functools import cache, lru_cache
from itertools import pairwise

from PyQt6 import sip
from PyQt6.QtCore import QEvent, QObject, QPoint, QPointF, QRect, QRectF, Qt, QTimer, pyqtSignal
from PyQt6.QtGui import (
    QColor,
    QCursor,
    QGuiApplication,
    QImage,
    QOffscreenSurface,
    QOpenGLContext,
    QPainter,
    QPainterPath,
    QRadialGradient,
    QRegion,
    QSurfaceFormat,
    QVector2D,
)
from PyQt6.QtOpenGL import (
    QOpenGLShader,
    QOpenGLShaderProgram,
    QOpenGLTexture,
    QOpenGLVersionFunctionsFactory,
    QOpenGLVersionProfile,
)
from PyQt6.QtOpenGLWidgets import QOpenGLWidget
from PyQt6.QtWidgets import QAbstractScrollArea, QGraphicsView, QWidget

from tradebot.gui import motion
from tradebot.gui.theme import smooth_image

log = logging.getLogger(__name__)

BASE = "#030408"  #: the backdrop under the lights
#: the lights: centre (fraction of width and height), radius (fraction of the longer side),
#: colour, alpha
LIGHTS = (
    (0.2, 0.2, 0.35, (255, 60, 120), 0.55),
    (0.8, 0.3, 0.4, (40, 140, 255), 0.6),
    (0.5, 0.95, 0.45, (60, 255, 190), 0.35),
)
#: the panels that become lenses, by object name; a panel inside another one stays part of that
#: one's glass
LENS_NAMES = frozenset({"Card", "Strip", "ChartSidebar", "Sidebar", "ToolBarDock", "ToolDock",
                        "TickerLens"})
#: lenses with square corners: they sit flush with the window's edge
FLUSH_NAMES = frozenset({"Sidebar"})

SHADOW_DROP = 10  #: px the shadow sits below its panel
SHADOW_INSIDE, SHADOW_OUTSIDE = 8, 34  #: px it fades over, inside and outside the dropped outline
SHADOW_ALPHA = 0.32  #: darkest point of a shadow
SHADOW_STEP = 3  #: px between the shadow's layers

TRAIL = 12  #: ripples alive at once
TRAIL_LIFE = 4.0  #: s a ripple lasts
TRAIL_STEP = 14  #: px the pointer moves before it drops another ripple
MARGIN = 64  #: px of backdrop around a lens that it can refract into view
IDLE_MS, ACTIVE_MS = 66, 16  #: pointer poll while still, frame time while anything moves
SOURCE_S = 0.033  #: the chart is painted into the glass at most this often (it takes ~3 ms)
PULSE_DECAY = 0.93  #: a lens's swell left after each frame


@dataclass(frozen=True)
class Optics:
    """How the glass bends light; the values of the approved sketch."""

    refraction: float = 0.02  #: pull towards the centre: a slight magnification
    bevel_depth: float = 0.2  #: how far the rim bends light, a fraction of half the short side
    bevel_width: float = 0.3  #: how wide the rim is, a fraction of half the short side
    aberration: float = 0.35  #: RGB split at the rim
    specular: float = 0.8
    ripple: float = 0.8
    viscosity: float = 0.3  #: slower, shorter ripples as it rises
    frost: float = 0.0  #: 0: clear; up to 1: frosted, for text over a busy background
    rim: float = 1.0  #: the lit bevel and edge; 0 where a window frame is the edge
    tint: tuple[float, float, float, float] = (6 / 255, 8 / 255, 18 / 255, 0.5)  #: the glass


VERTEX = """
attribute vec2 a;
void main() { gl_Position = vec4(a, 0.0, 1.0); }
"""

FRAGMENT = """
#ifdef GL_ES
precision highp float;
#endif
uniform sampler2D scene;
uniform vec2 size;     // the lens, device px
uniform vec2 origin;   // the lens's top left inside the scene texture, device px
uniform vec2 texSize;  // the scene texture, device px
uniform vec2 light;    // the pointer, lens-local device px
uniform float radius, dpr, refr, bevelDepth, bevelWidth, aber, spec, ripple, visc, pulse;
uniform float outside;  // what shows outside the rounded corners: 1 the scene, 0 nothing
uniform float frost;    // 0: clear glass; up to 1: frosted, the scene blurred over ~22 px
uniform float rim;      // the lit bevel and edge: 1, or 0 where a window frame is the edge
uniform vec4 tint;
uniform vec3 trail[12];  // ripples: x, y (lens-local device px), age in s; age < 0: unused

float sd(vec2 p) {
    vec2 b = size * 0.5;
    vec2 q = abs(p - b) - b + radius;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
}
vec3 tx(vec2 p) { return texture2D(scene, clamp((origin + p) / texSize, 0.0, 1.0)).rgb; }

void main() {
    vec2 p = vec2(gl_FragCoord.x, size.y - gl_FragCoord.y);
    vec3 bg = tx(p);
    float d = sd(p);
    if (d > 0.0) { gl_FragColor = vec4(bg, 1.0) * outside; return; }
    vec2 c = size * 0.5;
    // the rim as on a panel of the sketch's size at most: a wider one would bend light from
    // further away than the margin of backdrop a lens gets
    float m = min(min(size.x, size.y) * 0.5, 150.0 * dpr);
    vec2 e = vec2(1.0, 0.0);
    vec2 n = normalize(vec2(sd(p + e.xy) - sd(p - e.xy), sd(p + e.yx) - sd(p - e.yx)) + 1e-5);
    float ed = 1.0 - clamp(-d / max(bevelWidth * m, 6.0 * dpr), 0.0, 1.0);
    vec2 off = -n * ed * ed * bevelDepth * m + (c - p) * (refr + pulse * 0.07);
    float wv = 0.0;
    for (int j = 0; j < 12; j++) {
        vec3 t = trail[j];
        if (t.z < 0.0) continue;
        vec2 dv = p - t.xy;
        float rc = length(dv) / dpr;
        float front = t.z * (520.0 - visc * 300.0);
        float w = sin(rc * (0.11 - visc * 0.06) - t.z * (10.0 - visc * 5.0))
                * exp(-t.z * (1.2 + visc * 1.6)) * exp(-rc * 0.011)
                * (1.0 - smoothstep(front, front + 40.0, rc));
        off += normalize(dv + 1e-4) * w * ripple * 14.0 * dpr;
        wv += w;
    }
    vec2 split = n * ed * aber * 5.0 * dpr;
    vec2 q = p + off;
    vec3 col;
    if (frost > 0.0) {  // 16 taps on a golden-angle spiral
        col = vec3(0.0);
        for (int j = 0; j < 16; j++) {
            float fj = float(j);
            float r = sqrt(fj / 16.0) * frost * 22.0 * dpr;
            vec2 t = q + vec2(cos(fj * 2.39996), sin(fj * 2.39996)) * r;
            col += vec3(tx(t + off * aber + split).r, tx(t).g, tx(t - off * aber - split).b);
        }
        col /= 16.0;
    } else {
        col = vec3(tx(q + off * aber + split).r, tx(q).g, tx(q - off * aber - split).b);
    }
    col = mix(col, tint.rgb, tint.a);
    float facing = 0.5 + 0.5 * dot(n, normalize(light - c + 1e-3));
    col += rim * spec * pow(ed, 2.6) * facing * 0.55;
    col += spec * 0.07 * exp(-length(light - p) / (170.0 * dpr));
    col += spec * 0.05 * (1.0 - smoothstep(0.0, m * 0.9, p.y));
    col += wv * ripple * 0.03;
    col = mix(col, vec3(1.0), rim * 0.16 * smoothstep(-1.4 * dpr, 0.0, d));
    // less than a step of noise: the slow fades of the tint and sheen show no bands (#376)
    col += (fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - 0.5) / 255.0;
    float a = clamp(-d, 0.0, 1.0);  // premultiplied: the edge fades into what's outside
    gl_FragColor = vec4(mix(bg * outside, col, a), mix(outside, 1.0, a));
}
"""

UNIFORMS = ("scene", "size", "origin", "texSize", "light", "radius", "dpr", "refr", "bevelDepth",
            "bevelWidth", "aber", "spec", "ripple", "visc", "pulse", "tint", "outside", "frost",
            "rim")


def use_true_colour() -> None:
    """Ask for 8-bit colour in every OpenGL surface; call before the application exists.
    Asked for nothing, Wayland's drivers hand out 16-bit colour (5-6-5): once a lens, an
    OpenGL widget, is in the window, Qt draws the whole window through OpenGL in it, and every
    fade shows as rings 8 shades apart (#376)."""
    fmt = QSurfaceFormat.defaultFormat()
    # no alpha asked: an opaque window needs none, a translucent one (blur) asks for its own
    for set_size in (fmt.setRedBufferSize, fmt.setGreenBufferSize, fmt.setBlueBufferSize):
        set_size(8)
    QSurfaceFormat.setDefaultFormat(fmt)


def gl_available() -> bool:
    """Whether an OpenGL context can be made here at all (no driver, a VM: no). Asked once per
    run; a broken driver must never stop the app from starting. False before there is an
    application: Qt can't make a context without one (it crashes)."""
    if QGuiApplication.instance() is None:
        return False
    return _probe_gl()


@cache
def _probe_gl() -> bool:
    context, surface = QOpenGLContext(), QOffscreenSurface()
    try:
        surface.create()
        if not (surface.isValid() and context.create() and context.makeCurrent(surface)):
            return False
        context.doneCurrent()
        return True
    except Exception:
        log.warning("no OpenGL for the Liquid theme's glass", exc_info=True)
        return False
    finally:
        surface.destroy()


def paint_backdrop(p: QPainter, w: float, h: float, panels: list[tuple[QRectF, float]],
                   t: float = 0.0) -> None:
    """The backdrop of a ``w`` x ``h`` window: the base, the lights (drifting slowly with ``t``,
    in s), and a shadow under each of ``panels`` (rectangle and corner radius, in the window's
    coordinates)."""
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.drawImage(QRectF(0, 0, w, h), _lights(w, h, p.device().devicePixelRatioF(), t))
    _paint_shadows(p, w, h, panels)


@lru_cache(maxsize=4)
def _lights(w: float, h: float, dpr: float, t: float) -> QImage:
    """The base and the lights of a ``w`` x ``h`` backdrop, without bands (:func:`smooth_image`):
    drawn again only for another size."""
    def paint(p: QPainter):
        p.fillRect(QRectF(0, 0, w, h), QColor(BASE))
        for i, (x, y, r, rgb, alpha) in enumerate(LIGHTS):
            cx = (x + 0.05 * math.sin(t * 0.25 + i * 1.7)) * w
            cy = (y + 0.06 * math.cos(t * 0.21 + i)) * h
            grad = QRadialGradient(QPointF(cx, cy), r * max(w, h))
            grad.setColorAt(0.0, QColor(*rgb, round(alpha * 255)))
            grad.setColorAt(1.0, QColor(*rgb, 0))
            p.fillRect(QRectF(0, 0, w, h), grad)

    return smooth_image(w, h, dpr, paint)


_SHADOW_TILES: dict[tuple[float, float], tuple[QImage, int]] = {}


def _shadow_tile(radius: float, dpr: float) -> tuple[QImage, int]:
    """The shadow of a small panel of corner ``radius``, and the size of its corners (px): any
    panel's shadow is its corners, edges and middle stretched (nine slices)."""
    key = (radius, dpr)
    if key not in _SHADOW_TILES:
        # every layer reaches the middle
        reach = SHADOW_OUTSIDE + math.ceil(max(radius, SHADOW_INSIDE)) + 1
        side = 2 * reach + 1
        tile = QImage(round(side * dpr), round(side * dpr),
                      QImage.Format.Format_ARGB32_Premultiplied)
        tile.setDevicePixelRatio(dpr)
        tile.fill(Qt.GlobalColor.transparent)
        p = QPainter(tile)
        inner = side - 2 * SHADOW_OUTSIDE
        _stack_shadow(p, QRectF(SHADOW_OUTSIDE, SHADOW_OUTSIDE - SHADOW_DROP, inner, inner), radius)
        p.end()
        _SHADOW_TILES[key] = (tile, reach)
    return _SHADOW_TILES[key]


def _shadow_layers():
    grows = range(SHADOW_OUTSIDE, -SHADOW_INSIDE - 1, -SHADOW_STEP)
    layer = 1 - (1 - SHADOW_ALPHA) ** (1 / len(grows))  # all layers together: SHADOW_ALPHA
    return grows, QColor(0, 0, 0, max(1, round(layer * 255)))


def _stack_shadow(p: QPainter, rect: QRectF, radius: float) -> None:
    """A panel's shadow as stacked translucent outlines, grown from its dropped outline."""
    grows, color = _shadow_layers()
    p.save()
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.setPen(Qt.PenStyle.NoPen)
    p.setBrush(color)
    dropped = rect.translated(0, SHADOW_DROP)
    for g in grows:
        r = dropped.adjusted(-g, -g, g, g)
        if r.width() > 0 and r.height() > 0:
            p.drawRoundedRect(r, max(radius + g, 0.0), max(radius + g, 0.0))
    p.restore()


def _paint_shadows(p: QPainter, w: float, h: float, panels: list[tuple[QRectF, float]]) -> None:
    """Soft shadows dropped below the panels, never inside one. Drawn from a tile per corner
    radius into a layer that the panels then punch holes in: clipping each of a shadow's layers
    to the holes took 40 ms for 50 panels."""
    if not panels:
        return
    dpr = p.device().devicePixelRatioF()
    shadows = QImage(max(1, round(w * dpr)), max(1, round(h * dpr)),
                     QImage.Format.Format_ARGB32_Premultiplied)
    shadows.setDevicePixelRatio(dpr)
    shadows.fill(Qt.GlobalColor.transparent)
    q = QPainter(shadows)
    holes = QPainterPath()
    for rect, radius in panels:
        holes.addRoundedRect(rect, radius, radius)
        tile, c = _shadow_tile(radius, dpr)
        out = rect.translated(0, SHADOW_DROP).adjusted(-SHADOW_OUTSIDE, -SHADOW_OUTSIDE,
                                                       SHADOW_OUTSIDE, SHADOW_OUTSIDE)
        if out.width() < 2 * c or out.height() < 2 * c:  # smaller than the tile's corners
            _stack_shadow(q, rect, radius)
            continue
        side = 2 * c + 1
        src = (0, c, c + 1, side)
        xs = (out.left(), out.left() + c, out.right() - c, out.right())
        ys = (out.top(), out.top() + c, out.bottom() - c, out.bottom())
        for i in range(3):
            for j in range(3):
                q.drawImage(QRectF(xs[i], ys[j], xs[i + 1] - xs[i], ys[j + 1] - ys[j]), tile,
                            QRectF(src[i] * dpr, src[j] * dpr, (src[i + 1] - src[i]) * dpr,
                                   (src[j + 1] - src[j]) * dpr))
    q.setRenderHint(QPainter.RenderHint.Antialiasing)
    q.setCompositionMode(QPainter.CompositionMode.CompositionMode_Clear)
    q.fillPath(holes, Qt.GlobalColor.black)
    q.end()
    p.drawImage(QPointF(0, 0), shadows)


def crop_for(lens: QRect, scene: QRect, margin: int) -> tuple[QRect, QPoint]:
    """The part of the scene a lens at ``lens`` (device px) samples: ``margin`` around it,
    clipped to the scene. And the lens's top left inside that part."""
    crop = lens.adjusted(-margin, -margin, margin, margin).intersected(scene)
    return crop, lens.topLeft() - crop.topLeft()


def disjoint(rects: list[QRect]) -> list[QRect]:
    """The area ``rects`` cover, as rectangles that don't overlap: bands between their top and
    bottom edges, the covered runs of each band, bands with the same runs joined. (PyQt's
    QRegion can't hand its rectangles back.)"""
    rects = [r for r in rects if not r.isEmpty()]
    edges = sorted({y for r in rects for y in (r.top(), r.bottom() + 1)})
    out: list[QRect] = []
    open_runs: dict[tuple[int, int], QRect] = {}  # runs of the band above, to grow down
    for top, bottom in pairwise(edges):
        spans = sorted((r.left(), r.right() + 1) for r in rects
                       if r.top() <= top and r.bottom() + 1 >= bottom)
        runs: list[tuple[int, int]] = []
        for left, right in spans:
            if runs and left <= runs[-1][1]:
                runs[-1] = (runs[-1][0], max(runs[-1][1], right))
            else:
                runs.append((left, right))
        grown = {}
        for run in runs:
            rect = open_runs.pop(run, None)
            if rect is not None and rect.bottom() + 1 == top:
                rect.setBottom(bottom - 1)
            else:
                rect = QRect(run[0], top, run[1] - run[0], bottom - top)
                out.append(rect)
            grown[run] = rect
        open_runs = grown
    return out


def trail_ages(times: list[float], now: float) -> list[float]:
    """The ages the shader gets for ripples dropped at ``times``: -1 for a dead ripple and for
    the unused slots."""
    ages = [now - t if now - t < TRAIL_LIFE else -1.0 for t in times[-TRAIL:]]
    return ages + [-1.0] * (TRAIL - len(ages))


@dataclass
class Glass:
    """One draw of the glass shader; sizes and positions in device px."""

    size: tuple[float, float]  #: the glass
    origin: tuple[float, float]  #: the glass's top left inside the scene texture
    tex_size: tuple[float, float]
    light: tuple[float, float]  #: the pointer, glass-local
    radius: float
    dpr: float
    optics: Optics
    pulse: float = 0.0
    tint: tuple[float, float, float, float] | None = None  #: instead of the optics' tint
    outside: float = 1.0  #: 1: the scene shows outside the corners (lenses); 0: nothing (popups)
    trail: list[tuple[float, float, float]] = field(default_factory=list)  #: x, y, age


class GlassProgram:
    """The linked glass shader of one OpenGL context, ready to draw."""

    def __init__(self, prog: QOpenGLShaderProgram, funcs):
        self.prog, self.funcs = prog, funcs
        self.loc = {name: prog.uniformLocation(name) for name in UNIFORMS}
        self.trail_loc = [prog.uniformLocation(f"trail[{i}]") for i in range(TRAIL)]

    @classmethod
    def build(cls, context: QOpenGLContext, parent: QObject | None = None):
        """``(program, "")`` for the current ``context``, or ``(None, why not)``."""
        prog = QOpenGLShaderProgram(parent)
        built = (prog.addShaderFromSourceCode(QOpenGLShader.ShaderTypeBit.Vertex, VERTEX)
                 and prog.addShaderFromSourceCode(QOpenGLShader.ShaderTypeBit.Fragment, FRAGMENT))
        prog.bindAttributeLocation("a", 0)
        if not (built and prog.link()):
            return None, prog.log()
        profile = QOpenGLVersionProfile()
        profile.setVersion(2, 0)
        funcs = QOpenGLVersionFunctionsFactory.get(profile, context)
        if funcs is None:  # e.g. an OpenGL ES context: its default functions
            funcs = QOpenGLVersionFunctionsFactory.get(None, context)
        if funcs is None:
            return None, "no OpenGL functions for this context"
        return cls(prog, funcs), ""

    def draw(self, glass: Glass):
        """Draw ``glass`` over the whole viewport, from the texture bound to unit 0."""
        prog, loc, o = self.prog, self.loc, glass.optics
        prog.bind()
        prog.setUniformValue(loc["scene"], 0)
        for name, pair in (("size", glass.size), ("origin", glass.origin),
                           ("texSize", glass.tex_size), ("light", glass.light)):
            prog.setUniformValue(loc[name], float(pair[0]), float(pair[1]))
        floats = {"radius": glass.radius, "dpr": glass.dpr, "refr": o.refraction,
                  "bevelDepth": o.bevel_depth, "bevelWidth": o.bevel_width, "aber": o.aberration,
                  "spec": o.specular, "ripple": o.ripple, "visc": o.viscosity,
                  "pulse": glass.pulse, "outside": glass.outside, "frost": o.frost,
                  "rim": o.rim}
        for name, value in floats.items():
            prog.setUniformValue(loc[name], float(value))
        prog.setUniformValue(loc["tint"], *(float(v) for v in (glass.tint or o.tint)))
        trail = glass.trail[-TRAIL:]
        for i, at in enumerate(self.trail_loc):
            x, y, age = trail[i] if i < len(trail) else (0.0, 0.0, -1.0)
            prog.setUniformValue(at, float(x), float(y), float(age))
        prog.enableAttributeArray(0)
        prog.setAttributeArray(0, [QVector2D(-1, -1), QVector2D(3, -1), QVector2D(-1, 3)])
        self.funcs.glDrawArrays(0x0004, 0, 3)  # GL_TRIANGLES: one triangle covers the viewport
        prog.disableAttributeArray(0)
        prog.release()


def make_texture(image: QImage) -> QOpenGLTexture:
    """A texture of ``image`` for the current context, sampled smoothly and clamped at the edge."""
    tex = QOpenGLTexture(QOpenGLTexture.Target.Target2D)
    tex.setData(image.convertToFormat(QImage.Format.Format_RGBA8888),
                QOpenGLTexture.MipMapGeneration.DontGenerateMipMaps)
    tex.setMinMagFilters(QOpenGLTexture.Filter.Linear, QOpenGLTexture.Filter.Linear)
    tex.setWrapMode(QOpenGLTexture.WrapMode.ClampToEdge)
    return tex


class GlassLens(QOpenGLWidget):
    """The glass of one panel: fills it, below its widgets, and lets the mouse through to them."""

    def __init__(self, panel: QWidget, controller: LiquidController):
        super().__init__(panel)
        self.panel, self.controller = panel, controller
        self.pulse = 0.0  #: a swell, 1 right after a tick, fading (#373 step 3)
        self.tint: tuple[float, float, float, float] | None = None  #: overrides the glass's
        self._program: GlassProgram | None = None
        self._tex = None
        self._tex_key = None
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents)
        self.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.setGeometry(panel.rect())
        self.lower()
        panel.installEventFilter(self)

    def eventFilter(self, obj, event):
        # getattr: Qt can call this before __init__ has set the panel, and raising here aborts
        if obj is getattr(self, "panel", None) and event.type() == QEvent.Type.Resize:
            self.setGeometry(self.panel.rect())
        return False

    def detach(self):
        if sip.isdeleted(self) or sip.isdeleted(self.panel):
            return  # went with its panel
        self._free()
        self.panel.removeEventFilter(self)
        self.hide()
        self.deleteLater()

    def initializeGL(self):
        program, why = GlassProgram.build(self.context(), self)
        if program is None:
            self.controller.gl_failed(why)
            return
        self._program = program
        self.context().aboutToBeDestroyed.connect(self._free)

    def _free(self):
        """Free the texture while its context is still there (Qt warns otherwise)."""
        if self._tex is not None:
            self.makeCurrent()
            self._tex.destroy()
            self._tex = None
            self.doneCurrent()
        self._tex_key = None  # a new context (the panel moved to another window) uploads again

    def _upload(self, image: QImage):
        if self._tex is not None:
            self._tex.destroy()
        self._tex = make_texture(image)

    def _lens_rect(self, d: float) -> QRect:
        """Where this lens sits in the scene, in device px."""
        top_left = self.mapTo(self.controller.root, QPoint(0, 0))
        return QRect(round(top_left.x() * d), round(top_left.y() * d), round(self.width() * d),
                     round(self.height() * d))

    def paintGL(self):
        c = self.controller
        scene = c.scene
        if self._program is None or scene is None:
            return
        d = self.devicePixelRatioF()
        lens = self._lens_rect(d)
        crop, origin = crop_for(lens, scene.rect(), round(MARGIN * d))
        if crop.isEmpty():
            return
        key = (c.version_for(crop), crop.x(), crop.y(), crop.width(), crop.height())
        if key != self._tex_key or self._tex is None:
            self._upload(scene.copy(crop))
            self._tex_key = key
        self._tex.bind(0)
        self._program.draw(self._glass(d, lens, crop, origin))
        self._tex.release()

    def _glass(self, d: float, lens: QRect, crop: QRect, origin: QPoint) -> Glass:
        c = self.controller
        light = self.mapFromGlobal(QPointF(c.cursor))
        ages = trail_ages([t for _, t in c.trail], time.monotonic())
        trail = []
        for (pos, _), age in zip(list(c.trail)[-TRAIL:], ages, strict=False):
            q = self.mapFromGlobal(QPointF(pos))
            trail.append((q.x() * d, q.y() * d, age))
        return Glass(size=(lens.width(), lens.height()), origin=(origin.x(), origin.y()),
                     tex_size=(crop.width(), crop.height()), light=(light.x() * d, light.y() * d),
                     radius=c.radius_for(self.panel) * d, dpr=d, optics=c.optics,
                     pulse=self.pulse, tint=self.tint, trail=trail)


def painter_of(source: QWidget) -> QWidget:
    """The widget whose paint events draw ``source``: a scroll area's viewport, else itself."""
    return source.viewport() if isinstance(source, QAbstractScrollArea) else source


NO_GL_NOTE = ("Liquid: no OpenGL here, so the panels are tinted instead of glass "
              "(a driver, a VM or a remote desktop can be the reason)")


def _tree(widget: QWidget) -> list[QWidget]:
    """``widget`` and every widget in it."""
    return [widget, *widget.findChildren(QWidget)]


class LiquidController(QObject):
    """Turns the window's panels into glass while the Liquid theme is on, and back after.

    ``root`` is the widget behind everything (:class:`tradebot.gui.theme.GlassBackdrop`): the
    backdrop is painted in it and lens positions are measured in it. Call :meth:`rescan` when new
    panels appear (another page)."""

    note = pyqtSignal(str)  #: for the status bar: the glass fell back to tinted panels

    def __init__(self, window: QWidget, root: QWidget, themes):
        super().__init__(window)
        self.window, self.root, self.themes = window, root, themes
        self.optics = Optics()
        self.panels: list[QWidget] = []
        self.lenses: dict[QWidget, GlassLens] = {}
        self.scene: QImage | None = None  #: backdrop and chart in device px: what lenses refract
        self._base: QImage | None = None  #: the backdrop alone
        self.serial = 0  #: bumped on every change of the scene
        self._base_serial = 0  #: the serial of the last whole new scene
        self._changes: deque[tuple[QRect, int]] = deque(maxlen=64)  #: parts painted since
        self._scene_key = None
        # under the glass; what paints it (a view's viewport, which Qt makes and may replace) is
        # looked up each time, never kept: see liquid_popups.PopupGlass
        self.sources: set[QWidget] = set()
        self._dirty: set[QWidget] = set()
        self._rendering = False
        self._painted_at = 0.0
        self.cursor = QPoint()  #: the pointer, global
        self.trail: deque[tuple[QPoint, float]] = deque(maxlen=TRAIL)
        self._buttons = Qt.MouseButton.NoButton
        self._gl_broken = False
        self.setting = motion.DEFAULT  #: the Glass motion setting
        self.motion = "full"  #: what it comes to now: full, calm or off
        self._reduced: bool | None = None  #: the system's reduced-motion wish, once asked
        self._watcher = None
        self.timer = QTimer(self, interval=IDLE_MS, timeout=self._tick)
        self._noted = False
        root.liquid_painter = self._paint_backdrop
        themes.changed.connect(self._theme_changed)
        app = QGuiApplication.instance()
        if app is not None:  # the textures go while their contexts are still there
            app.aboutToQuit.connect(self._free_textures)

    @property
    def active(self) -> bool:
        return bool(self.themes.current.liquid)

    @property
    def use_gl(self) -> bool:
        return not self._gl_broken and gl_available()

    def radius_for(self, panel: QWidget) -> float:
        return 0.0 if panel.objectName() in FLUSH_NAMES else float(self.themes.current.radius)

    def set_motion(self, setting: str):
        """The Glass motion setting: a level or ``system``."""
        self.setting = setting
        self._resolve_motion()

    def _system_motion(self, reduced: bool):
        self._reduced = reduced
        self._resolve_motion()

    def _resolve_motion(self):
        self._prune()  # a slot: a lens Qt deleted since the last tick must not be touched
        theme = self.themes.current
        moving = theme.liquid or theme.rune  # Rune's springs follow the setting too (#376)
        if self._reduced is None and moving:  # asked once the glass is first on
            self._reduced = motion.reduced_motion()
            self._watcher = motion.watch(self._system_motion)
        self.motion = motion.current = motion.level(self.setting, bool(self._reduced))
        if self.motion != "full":
            self.trail.clear()
            for lens in self.lenses.values():
                lens.pulse = 0.0
        for lens in self.lenses.values():
            lens.update()

    def _theme_changed(self, theme):
        if theme.liquid:
            self._resolve_motion()
            if not self.use_gl:
                self._note_fallback()
            g = self.window.geometry()  # the light starts top right, as in the sketch
            self.cursor = QPoint(g.x() + round(g.width() * 0.7), g.y() + round(g.height() * 0.2))
            self.rescan()
            self.timer.start()
        else:
            self.timer.stop()
            self._prune()
            for panel in list(self.panels):
                self._release(panel)
            for source in list(self.sources):
                painter_of(source).removeEventFilter(self)
                self._unwatch(source)
            self.scene = self._base = self._scene_key = None
            if theme.rune:
                self._resolve_motion()

    def rescan(self, scope: QWidget | None = None):
        """Find the panels (again): another page, a settings page built on first use. ``scope``:
        only look in that widget (the page just shown), not the whole window: a walk over every
        page cost ~4 ms a page switch."""
        if not self.active:
            return
        self._prune()
        for widget in _tree(scope) if scope is not None else self.root.findChildren(QWidget):
            if (widget.objectName() in LENS_NAMES and widget not in self.panels
                    and not self._nested(widget)):
                self._adopt(widget)
            elif widget.property("underGlass") and widget not in self.sources:
                self._watch(widget)
        self._dirty.update(self.sources)
        self._sync_scene()

    def _watch(self, source: QWidget):
        """Paint ``source`` into the scene whenever it repaints."""
        self.sources.add(source)
        painter_of(source).installEventFilter(self)

    def _unwatch(self, source):
        self.sources.discard(source)
        self._dirty.discard(source)

    def eventFilter(self, obj, event):
        if event.type() == QEvent.Type.Paint and not self._rendering:
            for source in self.sources:
                if not sip.isdeleted(source) and painter_of(source) is obj:
                    self._dirty.add(source)
        return False

    def _adopt(self, panel: QWidget):
        self.panels.append(panel)
        if self.use_gl:
            lens = self.lenses[panel] = GlassLens(panel, self)
            lens.show()
            self._mark(panel, True)

    def _nested(self, widget: QWidget) -> bool:
        w = widget.parentWidget()
        while w is not None and w is not self.root:
            if w.objectName() in LENS_NAMES:
                return True
            w = w.parentWidget()
        return False

    @staticmethod
    def _mark(panel: QWidget, lensed: bool):
        panel.setProperty("lensed", lensed)
        panel.style().unpolish(panel)
        panel.style().polish(panel)

    def _release(self, panel: QWidget):
        lens = self.lenses.pop(panel, None)
        if lens is not None:
            lens.detach()
            self._mark(panel, False)
        self._forget(panel)

    def _forget(self, panel):
        if panel in self.panels:
            self.panels.remove(panel)
        self.lenses.pop(panel, None)

    def _prune(self):
        """Drop the panels and sources that Qt has deleted (a closed chart panel, a page built
        again). Nothing listens for ``destroyed``: a Python slot on it runs while PyQt tears
        objects down, during garbage collection too, and crashed there."""
        for panel in [w for w in self.panels if sip.isdeleted(w)]:
            self._forget(panel)
        for source in [w for w in self.sources if sip.isdeleted(w)]:
            self._unwatch(source)

    def _free_textures(self):
        self._prune()
        for lens in self.lenses.values():
            lens._free()

    def gl_failed(self, message: str):
        """A lens's shader didn't build: every panel goes back to its tinted fill, for the rest
        of the run."""
        if self._gl_broken:
            return
        log.warning("Liquid glass is off, its shader didn't build: %s", message)
        self._gl_broken = True
        self._note_fallback()
        QTimer.singleShot(0, self._drop_lenses)

    def _note_fallback(self):
        if not self._noted:  # once a run
            self._noted = True
            self.note.emit(NO_GL_NOTE)

    def _drop_lenses(self):
        self._prune()
        for panel, lens in list(self.lenses.items()):
            lens.detach()
            self._mark(panel, False)
        self.lenses.clear()

    # the backdrop

    def _panel_rects(self) -> list[tuple[QRectF, float]]:
        out = []
        for panel in self.panels:
            try:
                if not panel.isVisible():
                    continue
                top_left = panel.mapTo(self.root, QPoint(0, 0))
            except RuntimeError:  # deleted in C++ since the last prune
                continue
            rect = QRectF(QPointF(top_left), QRectF(panel.rect()).size())
            out.append((rect, self.radius_for(panel)))
        return out

    def _sync_scene(self):
        """Render the backdrop again when the window's size or a panel's place has changed."""
        rects = self._panel_rects()
        dpr = self.root.devicePixelRatioF()
        w, h = self.root.width(), self.root.height()
        key = (w, h, dpr, tuple((r.x(), r.y(), r.width(), r.height(), rad) for r, rad in rects))
        if key == self._scene_key:
            return
        self._scene_key = key
        image = QImage(max(1, round(w * dpr)), max(1, round(h * dpr)),
                       QImage.Format.Format_ARGB32_Premultiplied)
        image.setDevicePixelRatio(dpr)
        p = QPainter(image)
        paint_backdrop(p, w, h, rects)
        p.end()
        self._base, self.scene = image, image.copy()
        self.serial += 1
        self._base_serial = self.serial
        self._changes.clear()
        self._dirty.update(self.sources)
        self.root.update()
        for lens in self.lenses.values():
            lens.update()

    def version_for(self, crop: QRect) -> int:
        """The serial of the last change to the scene inside ``crop`` (device px)."""
        version = self._base_serial
        for rect, serial in self._changes:
            if serial > version and rect.intersects(crop):
                version = serial
        return version

    def _glass_areas(self) -> list[QRect]:
        """What the visible lenses can refract, with their margin, in the root's coordinates."""
        areas = []
        for panel, lens in self.lenses.items():
            if lens.isVisible():
                top_left = panel.mapTo(self.root, QPoint(0, 0))
                rect = QRect(top_left, panel.size())
                areas.append(rect.adjusted(-MARGIN, -MARGIN, MARGIN, MARGIN))
        return areas

    def _paint_sources(self) -> bool:
        """Paint the widgets under the glass that repainted into the scene, where a lens is over
        them. Whether anything changed."""
        dirty, self._dirty = self._dirty, set()
        if self.scene is None or not dirty:
            return False
        areas = self._glass_areas()
        dpr = self.scene.devicePixelRatio()
        changed = False
        p = QPainter(self.scene)
        try:
            for source in dirty:
                if not source.isVisible():
                    continue
                spot = QRect(source.mapTo(self.root, QPoint(0, 0)), source.size())
                # the lenses' areas overlap: each pixel is rendered once
                for part in disjoint([area.intersected(spot) for area in areas]):
                    self._paint_part(p, source, spot, part, dpr)
                    changed = True
        finally:
            p.end()
        return changed

    def _paint_part(self, p: QPainter, source: QWidget, spot: QRect, part: QRect, dpr: float):
        device = QRect(round(part.x() * dpr), round(part.y() * dpr), round(part.width() * dpr),
                       round(part.height() * dpr))
        p.setCompositionMode(QPainter.CompositionMode.CompositionMode_Source)
        p.drawImage(QRectF(part), self._base, QRectF(device))  # the backdrop again, then on top:
        p.setCompositionMode(QPainter.CompositionMode.CompositionMode_SourceOver)
        local = part.translated(-spot.topLeft())
        if isinstance(source, QGraphicsView):
            # the view's items straight from its scene: a paint event of the view itself (what
            # QWidget.render sends) would use up the repaints it has pending on screen, leaving
            # old crosshairs and legends there
            viewport_part = QRect(source.viewport().mapFrom(source, local.topLeft()), local.size())
            source.render(p, QRectF(part), viewport_part, Qt.AspectRatioMode.IgnoreAspectRatio)
        else:
            self._rendering = True  # render() repaints it: that's no change to paint again
            try:
                QWidget.render(source, p, part.topLeft(), QRegion(local),
                               QWidget.RenderFlag.DrawChildren)
            finally:
                self._rendering = False
        self.serial += 1
        self._changes.append((device, self.serial))

    def _paint_backdrop(self, p: QPainter):
        # the backdrop alone: the scene also holds copies of the chart for the lenses, and the chart
        # itself is drawn on top of this (with a clear background), so those copies would show
        base = self._base
        if base is not None and base.deviceIndependentSize().toSize() == self.root.size():
            p.drawImage(QPoint(0, 0), base)
        else:  # resized and not rendered again yet
            paint_backdrop(p, self.root.width(), self.root.height(), self._panel_rects())

    # the pointer

    def _tick(self):
        win = self.window
        if not win.isVisible() or win.isMinimized():
            self.timer.setInterval(IDLE_MS)  # nothing to draw: no 60 wake-ups a second
            return
        self._prune()
        self._sync_scene()
        now = time.monotonic()
        painted = False
        if now - self._painted_at >= SOURCE_S:
            painted = self._paint_sources()
            self._painted_at = now if painted else self._painted_at
        moved = self._track_pointer(now)
        alive = bool(self.trail) and now - self.trail[-1][1] < TRAIL_LIFE
        swelling = self._decay_pulses()
        busy = moved or alive or swelling or painted
        if busy:
            for lens in self.lenses.values():
                if lens.isVisible():
                    lens.update()
        interval = ACTIVE_MS if busy else IDLE_MS
        if self.timer.interval() != interval:
            self.timer.setInterval(interval)

    def _track_pointer(self, now: float) -> bool:
        """Follow the pointer over the window: the light, and at full motion a ripple every few
        px and one per press. Whether it moved."""
        if self.motion == "off":
            return False
        ripples = self.motion == "full"
        pos = QCursor.pos()
        inside = self.window.rect().contains(self.window.mapFromGlobal(pos))
        moved = inside and pos != self.cursor
        if moved:
            self.cursor = pos
            last = self.trail[-1][0] if self.trail else None
            far = last is None or math.hypot(pos.x() - last.x(), pos.y() - last.y()) > TRAIL_STEP
            if ripples and far:
                self.trail.append((pos, now))
        buttons = QGuiApplication.mouseButtons()
        none = Qt.MouseButton.NoButton
        if ripples and inside and buttons != none and self._buttons == none:
            self.trail.append((pos, now))
        self._buttons = buttons
        return moved

    def _decay_pulses(self) -> bool:
        swelling = False
        for lens in self.lenses.values():
            if lens.pulse > 0.01:
                lens.pulse *= PULSE_DECAY
                swelling = True
        return swelling
