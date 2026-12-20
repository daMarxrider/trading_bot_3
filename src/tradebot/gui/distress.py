# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Distressed edges (#391): popups, dropdown lists, menus, dialogs and tooltips that are no plain
rectangles, for themes that name an edge style in :attr:`Theme.edge`.

One mechanism, any number of styles. A style is an :class:`EdgeStyle`: how deep its edge eats into
the window, how each side's edge runs, how its corners go, and what marks (creases, cracks,
stains) its sheets and its panels' tile carry. :data:`STYLES` maps the names a theme may use.

* :func:`outline` is the declared shape of a popup. It is seeded by the style and the popup's kind
  alone and walked in absolute pixels along each side, so a popup that grows keeps the edge it had
  and gains more of it: the same popup is the same sheet in every screenshot and test.
* :func:`shape` gives the window that shape as its mask. Qt clips the window's own painting and
  its children's to the mask in its backing store, so nothing inside (a list's rows, a calendar's
  cells) pokes out of it. The window is translucent too (:class:`PopupGlass
  <tradebot.gui.liquid_popups.PopupGlass>` does that), so on Wayland, where the platform only
  limits input to a mask, what lies outside the shape is never painted and stays transparent:
  plain alpha in the window's buffer, no compositor trick.
* :func:`paint` draws the sheet: paper, grain, the style's marks and an inked edge, antialiased
  inside the outline at the window's device pixel ratio.
* :func:`frame` takes the system's title bar off a dialog (a compositor would put its rectangular
  border, shadow and blur around the torn sheet) and gives it a title strip of its own, painted
  on the sheet, that moves the window, and a close button.
* :func:`tile` is a seamless texture for the panels (a QSS ``background-image``): paper with
  stains, or a screen's scanlines and grid.

A new style is a new :class:`EdgeStyle` in :data:`STYLES`, with :attr:`Theme.edge_ink` for an
edge colour of its own; nothing else changes. Paper tears (torn, chipped) and screens glitch
(glitch: Green Phosphor's scanline tears; notched: Neon Cyberdeck's cut HUD corners), all on the
same outline, mask and sheet.
"""

from __future__ import annotations

import logging
import math
import os
import zlib
from collections import OrderedDict
from collections.abc import Callable, Iterator
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path

import numpy as np
from PyQt6.QtCore import QEvent, QPoint, QPointF, QRect, QRectF, QSize, Qt
from PyQt6.QtGui import (
    QBitmap,
    QBrush,
    QColor,
    QFont,
    QImage,
    QLinearGradient,
    QPainter,
    QPainterPath,
    QPen,
    QPolygonF,
    QRegion,
)
from PyQt6.QtWidgets import QLayout, QToolButton, QWidget

log = logging.getLogger(__name__)

Points = list[tuple[float, float]]
#: a side's edge: an endless run of (step along the side, depth in from it), both in px
Side = Iterator[tuple[float, float]]
_MASKED = "distressMask"  #: property: the window's mask is ours (to take off again)
_FRAMED = "distressFramed"  #: property: the dialog's title bar is ours; its old margins
FOXING = QColor("#8a5a22")  #: the brown of age spots and cup rings
TITLE_H = 30  #: px, a framed dialog's title strip


@dataclass(frozen=True)
class Canvas:
    """What a style's marks are drawn on: a ``w`` x ``h`` sheet (logical px) in ``ink``, with the
    sheet's own seeded random numbers."""

    p: QPainter
    w: float
    h: float
    rng: np.random.Generator
    ink: QColor
    edge: QColor  #: the edge's colour: a screen's marks glow in it


@dataclass(frozen=True)
class EdgeStyle:
    depth: float  #: px (logical) the edge may eat into a menu's or dialog's side
    tip_depth: float  #: and into a tooltip's, whose text sits close to it
    side: Callable[[np.random.Generator, float], Side]  #: (rng, depth) -> the side's edge
    #: (rng, depth, small) -> how far each corner (0 top left, clockwise) is cut back along both
    #: sides; at least ``depth`` + 1, so a side's last point never crosses the next side's first
    corners: Callable[[np.random.Generator, float, bool], list[float]]
    marks: Callable[[Canvas], None]  #: creases, cracks, stains on a popup's sheet
    stains: Callable[[Canvas], None]  #: on a panel's tile (seamless: drawn wrapped around)
    jitter: float = 3.0  #: px a cut corner wavers inwards: 0 cuts it clean (a chamfer)
    #: the edge's line as a dash pattern (in the pen's widths); empty: unbroken
    dashes: tuple[float, ...] = ()
    glow: bool = False  #: the edge glows inwards, a phosphor's or a neon tube's light
    prompt: str = ""  #: put before a framed dialog's title ("> ", a terminal's prompt)


def _walk(side: Side, length: float, start: float, end: float) -> list[tuple[float, float]]:
    """(position, depth) along a side from ``start`` to ``end``: the run read from the side's
    beginning, so the edge at a position doesn't change when the side gets longer."""
    out, s, last = [], 0.0, None
    for step, d in side:
        if s >= start and not out and last is not None:
            out.append((start, last))
        if s > end:
            break
        if s >= start:
            out.append((s, d))
        last, s = d, s + step
    out.append((end, last if last is not None else 0.0))
    return out


def _around(w: float, h: float, sides: list[Side], cuts: list[float],
            rng: np.random.Generator, jitter: float = 3.0) -> Points:
    """The outline of a ``w`` x ``h`` sheet, clockwise from the top left. A cut corner is a
    ragged tear between the two sides' ends, never outwards."""
    corners = [(0.0, 0.0), (w, 0.0), (w, h), (0.0, h)]
    normals = [(0.0, 1.0), (-1.0, 0.0), (0.0, -1.0), (1.0, 0.0)]
    pts: Points = []
    for i in range(4):
        (x0, y0), (x1, y1) = corners[i], corners[(i + 1) % 4]
        length = math.hypot(x1 - x0, y1 - y0)
        ux, uy = (x1 - x0) / length, (y1 - y0) / length
        nx, ny = normals[i]
        start = min(cuts[i], length / 2 - 1)
        end = max(length - cuts[(i + 1) % 4], length / 2 + 1)
        run = _walk(sides[i], length, start, end)
        side = [(x0 + ux * s + nx * d, y0 + uy * s + ny * d) for s, d in run]
        if pts:  # the tear across the corner before this side
            (ax, ay), (bx, by) = pts[-1], side[0]
            for f in (0.33, 0.66):
                j = rng.uniform(0, 3) * jitter / 3  # inwards: towards this side's inside
                pts.append((ax + (bx - ax) * f + nx * j, ay + (by - ay) * f + ny * j))
        pts += side
    return pts


def _torn_side(rng: np.random.Generator, depth: float) -> Side:
    """Torn newsprint: a random walk between the sheet's edge and ``depth`` in; tears wander."""
    drift = 0.5
    while True:
        drift = min(1.0, max(0.0, drift + rng.uniform(-0.3, 0.3)))
        yield float(rng.uniform(3.0, 7.0)), depth * (0.1 + 0.9 * drift) * (0.7 + 0.3 * rng.random())


def _torn_corners(rng: np.random.Generator, depth: float, small: bool) -> list[float]:
    """Two corners torn clean away (15 to 25 px), two nicked."""
    if small:
        return [depth + 1 + rng.uniform(0, 3) for _ in range(4)]
    big = set(rng.choice(4, 2, replace=False).tolist())
    return [max(depth + 1, rng.uniform(15, 25)) if i in big else depth + 1 + rng.uniform(0, 4)
            for i in range(4)]


def _chipped_side(rng: np.random.Generator, depth: float) -> Side:
    """An old card: a straight side that wavers a little, with chips out of it."""
    chip = 0
    while True:
        step = float(rng.uniform(5.0, 9.0))
        if chip > 0:
            chip -= 1
            yield step, depth * (0.55 + 0.45 * rng.random())
            continue
        if rng.random() < 0.05:
            chip = int(rng.integers(1, 3))
        yield step, max(0.0, depth * 0.12 + rng.uniform(-0.4, 0.4))


def _chipped_corners(rng: np.random.Generator, depth: float, small: bool) -> list[float]:
    return [depth + 1 + rng.uniform(0, 0.8 * depth) for _ in range(4)]


def _alpha(c: QColor, a: int) -> QColor:
    c = QColor(c)
    c.setAlpha(a)
    return c


def _fold(p: QPainter, a: QPointF, b: QPointF, ink: QColor):
    """A fold from ``a`` to ``b``: a shaded valley on one side, a lit ridge on the other, both
    fading out over a few px, as a crumpled sheet smoothed flat again shows."""
    dx, dy = b.x() - a.x(), b.y() - a.y()
    length = math.hypot(dx, dy) or 1.0
    n = QPointF(-dy / length, dx / length) * 7
    grad = QLinearGradient(a - n, a + n)
    grad.setColorAt(0.0, _alpha(ink, 0))
    grad.setColorAt(0.42, _alpha(ink, 55))
    grad.setColorAt(0.5, _alpha(ink, 110))
    grad.setColorAt(0.53, _alpha(QColor("#ffffff"), 170))
    grad.setColorAt(0.65, _alpha(QColor("#ffffff"), 60))
    grad.setColorAt(1.0, _alpha(QColor("#ffffff"), 0))
    p.setPen(Qt.PenStyle.NoPen)
    p.setBrush(QBrush(grad))
    p.drawPolygon(QPolygonF([a - n, b - n, b + n, a + n]))


def _creases(c: Canvas):
    """Folds across the sheet and a patch of halftone."""
    w, h, rng = c.w, c.h, c.rng
    for _ in range(int(rng.integers(3, 6))):
        # the ends as shares of the sheet: the folds stretch with it as it resizes
        a = QPointF(rng.random() * w, 0) if rng.random() < 0.5 else QPointF(0, rng.random() * h)
        b = QPointF(rng.random() * w, h) if rng.random() < 0.5 else QPointF(w, rng.random() * h)
        mid = (a + b) / 2 + QPointF(rng.uniform(-12, 12), rng.uniform(-12, 12))
        _fold(c.p, a, mid, c.ink)
        _fold(c.p, mid, b, c.ink)
    _halftone(c, QPointF(rng.random() * w, rng.random() * h), max(40.0, min(w, h) * 0.5), 70)


def _halftone(c: Canvas, centre: QPointF, r: float, alpha: int):
    """Halftone dots, largest at ``centre``, fading out over ``r`` px."""
    p, cx, cy = c.p, centre.x(), centre.y()
    p.setPen(Qt.PenStyle.NoPen)
    p.setBrush(_alpha(c.ink, alpha))
    gap = 5.0
    for row, y in enumerate(np.arange(cy - r, cy + r, gap)):
        for x in np.arange(cx - r, cx + r, gap):
            fall = 1 - math.hypot(x - cx, y - cy) / r
            if fall > 0:
                size = 0.5 + 1.4 * fall
                p.drawEllipse(QPointF(x + (gap / 2 if row % 2 else 0), y), size, size)


def _cracks(c: Canvas):
    """Hairline cracks running in from the edges, foxing spots and a cup ring."""
    p, w, h, rng = c.p, c.w, c.h, c.rng
    for _ in range(int(rng.integers(2, 4))):
        side = int(rng.integers(4))
        x, y = [(rng.random() * w, 0), (w, rng.random() * h), (rng.random() * w, h),
                (0, rng.random() * h)][side]
        angle = [math.pi / 2, math.pi, -math.pi / 2, 0][side] + rng.uniform(-0.6, 0.6)
        p.setPen(QPen(_alpha(c.ink, 80), 0.8))
        for _ in range(int(rng.integers(5, 10))):
            run = rng.uniform(4, 10)
            nx, ny = x + math.cos(angle) * run, y + math.sin(angle) * run
            p.drawLine(QPointF(x, y), QPointF(nx, ny))
            if rng.random() < 0.3:  # a branch
                b = angle + rng.choice([-1, 1]) * rng.uniform(0.6, 1.1)
                p.drawLine(QPointF(nx, ny), QPointF(nx + math.cos(b) * 7, ny + math.sin(b) * 7))
            x, y, angle = nx, ny, angle + rng.uniform(-0.5, 0.5)
    _foxing(c, int(rng.integers(5, 12)))
    if min(w, h) > 60:  # a cup ring by a corner
        r = min(w, h) * rng.uniform(0.12, 0.2)
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.setPen(QPen(_alpha(FOXING, 40), 2.2))
        at = QPointF(rng.choice([r, w - r]) + rng.uniform(-6, 6), rng.choice([r, h - r]))
        p.drawEllipse(at, r, r)


def _foxing(c: Canvas, n: int):
    p = c.p
    p.setPen(Qt.PenStyle.NoPen)
    for _ in range(n):
        p.setBrush(_alpha(FOXING, int(c.rng.integers(20, 50))))
        r = c.rng.uniform(0.8, 3.2)
        p.drawEllipse(QPointF(c.rng.random() * c.w, c.rng.random() * c.h), r, r)


def _glitch_side(rng: np.random.Generator, depth: float) -> Side:
    """A screen's edge: straight, a pixel in, torn by scanlines: here and there a band of rows
    shoved sideways into the sheet, square at both ends."""
    while True:
        yield float(rng.uniform(16.0, 70.0)), 1.0
        if rng.random() < 0.5:
            shove = depth * float(rng.uniform(0.35, 1.0))
            yield 0.0, 1.0
            yield float(rng.uniform(2.0, 12.0)), shove
            yield 0.0, shove


def _glitch_corners(rng: np.random.Generator, depth: float, small: bool) -> list[float]:
    """Chamfered corners, one of them dropped: cut back further. Every cut stays short of the
    corner of the content's box (``depth`` + 1 in from both sides), whose rows would otherwise
    poke out of the cut."""
    if small:
        return [depth + 1 + rng.uniform(0, 2) for _ in range(4)]
    dropped = int(rng.integers(4))
    return [depth + 1 + rng.uniform(7, 8.5) if i == dropped else depth + 1 + rng.uniform(1, 3)
            for i in range(4)]


def _notched_side(rng: np.random.Generator, depth: float) -> Side:
    """A HUD panel's side: straight runs with notches cut in, their ends at 45 degrees."""
    while True:
        yield float(rng.uniform(40.0, 110.0)), 0.5
        if rng.random() < 0.4:
            d = depth * float(rng.uniform(0.6, 1.0))
            yield d, 0.5
            yield float(rng.uniform(12.0, 34.0)), d
            yield d, d


def _notched_corners(rng: np.random.Generator, depth: float, small: bool) -> list[float]:
    """Cut corners: the top left and bottom right cut wide (as far as the content's box allows,
    see :func:`_glitch_corners`), the others clipped."""
    wide = depth + 1 + (3 if small else rng.uniform(4.5, 6))
    return [wide if i in (0, 2) else depth + 1 + rng.uniform(0, 1.5) for i in range(4)]


def _scanlines(c: Canvas, gap: float, alpha: int):
    c.p.setPen(QPen(_alpha(c.ink, alpha), 1))
    for y in np.arange(0.5, c.h, gap):
        c.p.drawLine(QPointF(0, y), QPointF(c.w, y))


def _noise(c: Canvas, n: int, alpha: int):
    """Single lit pixels, as a weak signal leaves on a screen."""
    c.p.setPen(Qt.PenStyle.NoPen)
    for _ in range(n):
        c.p.setBrush(_alpha(c.edge, int(c.rng.integers(alpha // 2, alpha))))
        c.p.drawRect(QRectF(float(int(c.rng.random() * c.w)), float(int(c.rng.random() * c.h)),
                            1, 1))


def _tears(c: Canvas):
    """Scanlines, noise and tears: bands of rows lit up and shoved sideways, the edge's light
    torn off with them."""
    p, w, h, rng = c.p, c.w, c.h, c.rng
    _scanlines(c, 3.0, 18)
    _noise(c, int(w * h / 500), 110)
    p.setPen(Qt.PenStyle.NoPen)
    for _ in range(int(rng.integers(2, 5))):
        y, band = float(int(rng.random() * h)), float(rng.integers(2, 6))
        x0 = rng.uniform(-0.2, 0.5) * w
        p.setBrush(_alpha(c.edge, 34))
        p.drawRect(QRectF(x0, y, rng.uniform(0.3, 0.8) * w, band))
        p.setBrush(_alpha(c.edge, 170))  # the shoved piece of the edge's own line
        p.drawRect(QRectF(rng.uniform(3, 10), y, rng.uniform(6, 24), 1.2))


def _hud(c: Canvas):
    """A HUD's plot: crosses on a grid and noise."""
    p = c.p
    p.setPen(QPen(_alpha(c.edge, 70), 1))
    for x in np.arange(16.5, c.w, 32):
        for y in np.arange(16.5, c.h, 32):
            p.drawLine(QPointF(x - 2.5, y), QPointF(x + 2.5, y))
            p.drawLine(QPointF(x, y - 2.5), QPointF(x, y + 2.5))
    _noise(c, int(c.w * c.h / 900), 90)


def _phosphor_stains(c: Canvas):
    _scanlines(c, 4.0, 9)


def _grid_stains(c: Canvas):
    c.p.setPen(QPen(_alpha(c.edge, 16), 1))
    for v in np.arange(0.5, TILE, 32):
        c.p.drawLine(QPointF(v, 0), QPointF(v, TILE))
        c.p.drawLine(QPointF(0, v), QPointF(TILE, v))


def _news_stains(c: Canvas):
    _halftone(c, QPointF(c.w * 0.7, c.h * 0.3), c.w * 0.3, 34)


def _gazette_stains(c: Canvas):
    _foxing(c, 10)


#: the edge styles a theme can name in :attr:`Theme.edge`
STYLES: dict[str, EdgeStyle] = {
    "torn": EdgeStyle(depth=13.0, tip_depth=3.0, side=_torn_side, corners=_torn_corners,
                      marks=_creases, stains=_news_stains),
    "chipped": EdgeStyle(depth=6.0, tip_depth=3.0, side=_chipped_side, corners=_chipped_corners,
                         marks=_cracks, stains=_gazette_stains),
    "glitch": EdgeStyle(depth=10.0, tip_depth=3.0, side=_glitch_side, corners=_glitch_corners,
                        marks=_tears, stains=_phosphor_stains, jitter=0.0,
                        dashes=(40.0, 2.0, 3.0, 2.0, 70.0, 3.0), glow=True, prompt="> "),
    "notched": EdgeStyle(depth=7.0, tip_depth=2.5, side=_notched_side, corners=_notched_corners,
                         marks=_hud, stains=_grid_stains, jitter=0.0,
                         dashes=(28.0, 4.0, 5.0, 4.0, 52.0, 6.0), glow=True, prompt="// "),
}


def depth(style: str, kind: str) -> float:
    s = STYLES[style]
    return s.tip_depth if kind == "tip" else s.depth


def _seed(*parts) -> int:
    return zlib.crc32(":".join(map(str, parts)).encode())


@lru_cache(maxsize=256)
def _polygon(style: str, kind: str, w: int, h: int) -> tuple[tuple[float, float], ...]:
    s, d = STYLES[style], depth(style, kind)
    sides = [s.side(np.random.default_rng(_seed(style, kind, "side", i)), d) for i in range(4)]
    rng = np.random.default_rng(_seed(style, kind, "corners"))
    cuts = s.corners(rng, d, kind == "tip")
    return tuple(_around(float(w), float(h), sides, cuts, rng, s.jitter))


def outline(style: str, kind: str, w: int, h: int) -> QPainterPath:
    """The declared shape of a ``kind`` popup of ``w`` x ``h`` px in edge ``style``."""
    path = QPainterPath()
    path.addPolygon(QPolygonF([QPointF(x, y) for x, y in _polygon(style, kind, w, h)]))
    path.closeSubpath()
    return path


@lru_cache(maxsize=64)
def _region(style: str, kind: str, w: int, h: int) -> QRegion:
    """The pixels whose centres lie inside the outline: rounding the polygon's corners to whole
    pixels instead would let the mask stray up to a pixel outside the painted sheet."""
    image = QImage(max(1, w), max(1, h), QImage.Format.Format_ARGB32_Premultiplied)
    image.fill(Qt.GlobalColor.transparent)
    p = QPainter(image)
    p.fillPath(outline(style, kind, w, h), QColor("black"))
    p.end()
    return QRegion(QBitmap.fromImage(image.createAlphaMask()))


class _Clip(QWidget):
    """Clears the window's buffer outside its outline, above everything the window and its
    children paint. Qt clips a masked window's painting to the mask only where the platform does
    (X11); on Wayland, which takes a mask for input alone, a child that reaches the window's edge
    (a dialog's own bar, a list's highlighted row in a torn corner) would paint its rectangle into
    the buffer, and the compositor would show it. This child covers exactly the outside (its own
    mask), stays on top, and paints transparency there."""

    def __init__(self, parent: QWidget):
        super().__init__(parent, objectName="DistressClip")
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents, True)
        self.setAttribute(Qt.WidgetAttribute.WA_NoSystemBackground, True)
        self.setFocusPolicy(Qt.FocusPolicy.NoFocus)

    def paintEvent(self, event):
        """Keeps what lies under it by the outline's antialiased coverage: cleared outside, the
        edge's soft pixels kept soft."""
        parent = self.parentWidget()
        p = QPainter(self)
        p.setCompositionMode(QPainter.CompositionMode.CompositionMode_DestinationIn)
        p.drawImage(QPointF(0, 0), _coverage(self.property("style"), self.property("kind"),
                                             (parent.width(), parent.height()),
                                             parent.devicePixelRatioF()))
        p.end()


@lru_cache(maxsize=16)
def _coverage(style: str, kind: str, size: tuple[int, int], dpr: float) -> QImage:
    """The outline as alpha: opaque inside, clear outside, antialiased between."""
    (w, h), fmt = size, QImage.Format.Format_ARGB32_Premultiplied
    image = QImage(max(1, round(w * dpr)), max(1, round(h * dpr)), fmt)
    image.setDevicePixelRatio(dpr)
    image.fill(Qt.GlobalColor.transparent)
    p = QPainter(image)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.fillPath(outline(style, kind, w, h), QColor("black"))
    p.end()
    return image


def shape(widget: QWidget, style: str, kind: str) -> None:
    """Mask ``widget`` to its outline and clear its buffer outside it (see the module's notes and
    :class:`_Clip`); again on every resize."""
    inside = _region(style, kind, widget.width(), widget.height())
    widget.setMask(inside)
    widget.setProperty(_MASKED, True)
    clip = widget.findChild(_Clip, "DistressClip", Qt.FindChildOption.FindDirectChildrenOnly)
    if clip is None:
        clip = _Clip(widget)
    clip.setProperty("style", style)
    clip.setProperty("kind", kind)
    clip.setGeometry(widget.rect())
    # over the outside and the outline's own edge pixels, where its coverage is partial
    core = inside
    for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
        core = core.intersected(inside.translated(dx, dy))
    clip.setMask(QRegion(widget.rect()).subtracted(core))
    clip.show()
    clip.raise_()


def keep_clip_on_top(widget: QWidget) -> None:
    """A child added to a shaped window goes above the clip: put the clip back on top."""
    clip = widget.findChild(_Clip, "DistressClip", Qt.FindChildOption.FindDirectChildrenOnly)
    if clip is not None:
        clip.raise_()


def unshape(widget: QWidget) -> None:
    if widget.property(_MASKED):
        widget.setProperty(_MASKED, None)
        widget.clearMask()
    clip = widget.findChild(_Clip, "DistressClip", Qt.FindChildOption.FindDirectChildrenOnly)
    if clip is not None:
        clip.setParent(None)
        clip.deleteLater()


_GRAIN = np.random.default_rng(391).integers(0, 22, (96, 96), dtype=np.uint8)


def _grain(ink: QColor) -> QImage:
    """A tile of fine grain: ``ink`` at a random, faint alpha per pixel (premultiplied)."""
    a = _GRAIN.astype(np.uint32)
    r, g, b = (ink.red() * a // 255, ink.green() * a // 255, ink.blue() * a // 255)
    px = (a << 24) | (r << 16) | (g << 8) | b
    data = np.ascontiguousarray(px.astype(np.uint32))
    image = QImage(data.data, 96, 96, 96 * 4, QImage.Format.Format_ARGB32_Premultiplied)
    return image.copy()


@dataclass(frozen=True)
class Look:
    """A sheet's colours: ``paper`` under ``ink`` (grain, marks), its edge inked in ``edge``."""

    style: str
    paper: str
    ink: str
    edge: str


def look(theme) -> Look:
    return Look(theme.edge, theme.menu or theme.panel, theme.text,
                theme.edge_ink or theme.panel_border)


SHEET_BYTES = 48 << 20  #: the painted sheets kept for reuse, at most this many bytes
_SHEETS: OrderedDict[tuple, QImage] = OrderedDict()


def sheet(lk: Look, kind: str, size: tuple[int, int], dpr: float) -> QImage:
    """The painted sheet of a ``kind`` popup of ``size``: transparent outside its outline. The
    last ones drawn are kept, up to :data:`SHEET_BYTES`."""
    key = (lk, kind, size, dpr)
    image = _SHEETS.get(key)
    if image is not None:
        _SHEETS.move_to_end(key)
        return image
    image = _draw_sheet(lk, kind, size, dpr)
    _SHEETS[key] = image
    while sum(i.sizeInBytes() for i in _SHEETS.values()) > SHEET_BYTES and len(_SHEETS) > 1:
        _SHEETS.popitem(last=False)
    return image


def _draw_sheet(lk: Look, kind: str, size: tuple[int, int], dpr: float) -> QImage:
    (w, h), style = size, lk.style
    fmt = QImage.Format.Format_ARGB32_Premultiplied
    image = QImage(max(1, round(w * dpr)), max(1, round(h * dpr)), fmt)
    image.setDevicePixelRatio(dpr)
    image.fill(Qt.GlobalColor.transparent)
    path = outline(style, kind, w, h)
    p = QPainter(image)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.fillPath(path, QColor(lk.paper))
    p.setClipPath(path)
    p.fillRect(QRectF(0, 0, w, h), QBrush(_grain(QColor(lk.ink))))
    rng = np.random.default_rng(_seed("marks", style, kind))
    s, edge = STYLES[style], QColor(lk.edge)
    s.marks(Canvas(p, float(w), float(h), rng, QColor(lk.ink), edge))
    p.setBrush(Qt.BrushStyle.NoBrush)
    if s.glow:  # wide, faint strokes under the line: clipped, its light falls inwards only
        for width, alpha in ((14.0, 18), (8.0, 34), (4.0, 70)):
            p.setPen(QPen(_alpha(edge, alpha), width))
            p.drawPath(path)
    pen = QPen(edge, 2.4)  # its inner half: the ink stays on the sheet
    if s.dashes:
        pen.setDashPattern(list(s.dashes))
    p.setPen(pen)
    p.drawPath(path)
    p.end()
    return image


def paint(widget: QWidget, theme, kind: str) -> None:
    """Draw ``widget``'s sheet under whatever it paints itself (this runs first), and a framed
    dialog's title strip on it."""
    p = QPainter(widget)
    p.setCompositionMode(QPainter.CompositionMode.CompositionMode_Source)
    p.fillRect(widget.rect(), Qt.GlobalColor.transparent)
    p.setCompositionMode(QPainter.CompositionMode.CompositionMode_SourceOver)
    size = (widget.width(), widget.height())
    p.drawImage(QPointF(0, 0), sheet(look(theme), kind, size, widget.devicePixelRatioF()))
    if widget.property(_FRAMED) is not None:
        _paint_title(p, widget, theme)
    p.end()


# -- a dialog's own title strip ----------------------------------------------------------------


def title_rect(widget: QWidget) -> QRect:
    """Where a framed dialog's title strip is: across its top, inside the torn edge."""
    d = math.ceil(depth(_style(widget), "dialog"))
    return QRect(d, d, widget.width() - 2 * d, TITLE_H)


def _style(widget: QWidget) -> str:
    return widget.property(_FRAMED + "Style") or "torn"


def _paint_title(p: QPainter, widget: QWidget, theme):
    strip = title_rect(widget)
    font = QFont(widget.font())
    families = [f.strip().strip("'") for f in (theme.headline or theme.font).split(",")]
    font.setFamilies(families)
    font.setPixelSize(15)
    font.setCapitalization(QFont.Capitalization.AllUppercase if theme.caps
                           else QFont.Capitalization.MixedCase)
    if not theme.headline:
        font.setWeight(QFont.Weight.DemiBold)
    p.setFont(font)
    p.setPen(QColor(theme.text))
    text = strip.adjusted(8, 0, -(TITLE_H + 4), 0)
    title = STYLES[_style(widget)].prompt + widget.windowTitle()
    elided = p.fontMetrics().elidedText(title, Qt.TextElideMode.ElideRight, text.width())
    p.drawText(text, Qt.AlignmentFlag.AlignVCenter | Qt.AlignmentFlag.AlignLeft, elided)
    p.setPen(QPen(QColor(theme.edge_ink or theme.text), 2))
    y = strip.bottom() + 0.5
    p.drawLine(QPointF(strip.left() + 4, y), QPointF(strip.right() - 4, y))


def frame(widget: QWidget, style: str) -> None:
    """Take the system's title bar off dialog ``widget`` and give it the strip and close button
    of its own. A frameless dialog (one that draws its own top) is left as it is."""
    if widget.property(_FRAMED) is not None:
        widget.setProperty(_FRAMED + "Style", style)
        place_close(widget)
        return
    if widget.windowFlags() & Qt.WindowType.FramelessWindowHint:
        return
    visible = widget.isVisible()
    m = widget.contentsMargins()
    widget.setProperty(_FRAMED, (m.left(), m.top(), m.right(), m.bottom()))
    widget.setProperty(_FRAMED + "Style", style)
    widget.setWindowFlag(Qt.WindowType.FramelessWindowHint, True)
    # a fixed size (setFixedSize, a fixed size constraint) stays fixed
    fixed = widget.minimumSize() == widget.maximumSize() or (
        widget.layout() is not None
        and widget.layout().sizeConstraint() == QLayout.SizeConstraint.SetFixedSize)
    widget.setProperty(_RESIZABLE, not fixed)
    widget.setMouseTracking(True)  # the resize cursor over its sides
    d = math.ceil(STYLES[style].depth)
    widget.setContentsMargins(m.left() + d, m.top() + d + TITLE_H, m.right() + d, m.bottom() + d)
    if widget.testAttribute(Qt.WidgetAttribute.WA_Resized):  # sized already: grow by the margins
        widget.resize(widget.width() + 2 * d, widget.height() + 2 * d + TITLE_H)
    close = QToolButton(widget, objectName="DistressClose", autoRaise=True)
    close.setToolTip("Close")
    close.setAccessibleName("Close")
    close.setCursor(Qt.CursorShape.ArrowCursor)
    close.clicked.connect(widget.reject if hasattr(widget, "reject") else widget.close)
    place_close(widget)
    if visible:
        widget.show()


def unframe(widget: QWidget) -> None:
    """The system's title bar back on a dialog :func:`frame` took it off."""
    old = widget.property(_FRAMED)
    if old is None:
        return
    visible = widget.isVisible()
    widget.setProperty(_FRAMED, None)
    close = widget.findChild(QToolButton, "DistressClose")
    if close is not None:
        close.setParent(None)
        close.deleteLater()
    widget.setContentsMargins(*old)
    widget.setProperty(_RESIZABLE, None)
    widget.unsetCursor()
    widget.setWindowFlag(Qt.WindowType.FramelessWindowHint, False)
    if visible:
        widget.show()


def place_close(widget: QWidget) -> None:
    close = widget.findChild(QToolButton, "DistressClose")
    if close is None:
        return
    from tradebot.gui.icons import icon
    from tradebot.gui.theme import _active_theme

    theme = _active_theme()
    strip = title_rect(widget)
    size = TITLE_H - 6
    close.setGeometry(strip.right() - size - 2, strip.top() + 3, size, size)
    close.setIconSize(QSize(14, 14))
    close.setIcon(icon("close", theme.text if theme else "#000000", 14))
    close.raise_()


RESIZE_GRAB = 2  #: px beyond the edge's depth that still grab a framed dialog's side
_RESIZABLE = "distressResizable"  #: property: the dialog could be resized before it was framed
_CURSORS = {
    Qt.Edge.LeftEdge: Qt.CursorShape.SizeHorCursor, Qt.Edge.RightEdge: Qt.CursorShape.SizeHorCursor,
    Qt.Edge.TopEdge: Qt.CursorShape.SizeVerCursor, Qt.Edge.BottomEdge: Qt.CursorShape.SizeVerCursor,
}


def edges_at(widget: QWidget, at: QPointF) -> Qt.Edge:
    """The sides of a framed, resizable dialog that a press at ``at`` grabs: within the torn
    edge's depth (plus :data:`RESIZE_GRAB`) of the window's border."""
    if not widget.property(_RESIZABLE):
        return Qt.Edge(0)
    m = math.ceil(depth(_style(widget), "dialog")) + RESIZE_GRAB
    x, y, w, h = at.x(), at.y(), widget.width(), widget.height()
    edges = Qt.Edge(0)
    for near, edge in ((x < m, Qt.Edge.LeftEdge), (x >= w - m, Qt.Edge.RightEdge),
                       (y < m, Qt.Edge.TopEdge), (y >= h - m, Qt.Edge.BottomEdge)):
        if near:
            edges |= edge
    return edges


def _cursor(edges: Qt.Edge):
    diagonal = {Qt.Edge.LeftEdge | Qt.Edge.TopEdge: Qt.CursorShape.SizeFDiagCursor,
                Qt.Edge.RightEdge | Qt.Edge.BottomEdge: Qt.CursorShape.SizeFDiagCursor,
                Qt.Edge.RightEdge | Qt.Edge.TopEdge: Qt.CursorShape.SizeBDiagCursor,
                Qt.Edge.LeftEdge | Qt.Edge.BottomEdge: Qt.CursorShape.SizeBDiagCursor}
    return diagonal.get(edges) or _CURSORS.get(edges)


def drag(widget: QWidget, event) -> bool:
    """Move a framed dialog by its title strip, resize it by its sides; True if ``event``
    started, continued or ended one."""
    if widget.property(_FRAMED) is None:
        return False
    if event.type() == QEvent.Type.MouseButtonPress:
        return _press(widget, event)
    return _follow(widget, event)


def _press(widget: QWidget, event) -> bool:
    """A press on a side or the title strip: the system resizes or moves the window (Wayland,
    where an app can't place its windows), else the app follows the pointer itself."""
    if event.button() != Qt.MouseButton.LeftButton:
        return False
    at, handle = event.position(), widget.windowHandle()
    edges = edges_at(widget, at)
    if edges:
        if handle is None or not handle.startSystemResize(edges):
            start = (int(edges.value), event.globalPosition().toPoint(), widget.geometry())
            widget.setProperty("distressResize", start)
        return True
    if not title_rect(widget).contains(at.toPoint()):
        return False
    if handle is None or not handle.startSystemMove():
        widget.setProperty("distressGrab", event.globalPosition().toPoint() - widget.pos())
    return True


def _resize_to(widget: QWidget, edges: Qt.Edge, moved: QPoint, start: QRect) -> None:
    """``start`` with the grabbed ``edges`` moved by ``moved``, no smaller than the minimum."""
    r, low = QRect(start), widget.minimumSizeHint().expandedTo(widget.minimumSize())
    if edges & Qt.Edge.LeftEdge:
        r.setLeft(min(start.left() + moved.x(), start.right() - low.width() + 1))
    if edges & Qt.Edge.RightEdge:
        r.setRight(max(start.right() + moved.x(), start.left() + low.width() - 1))
    if edges & Qt.Edge.TopEdge:
        r.setTop(min(start.top() + moved.y(), start.bottom() - low.height() + 1))
    if edges & Qt.Edge.BottomEdge:
        r.setBottom(max(start.bottom() + moved.y(), start.top() + low.height() - 1))
    widget.setGeometry(r)


def _follow(widget: QWidget, event) -> bool:
    kind, grab = event.type(), widget.property("distressGrab")
    sizing = widget.property("distressResize")
    pointer = event.globalPosition().toPoint()
    if kind == QEvent.Type.MouseMove and sizing is not None:
        edges, origin, start = sizing
        _resize_to(widget, Qt.Edge(edges), pointer - origin, start)
        return True
    if kind == QEvent.Type.MouseMove and grab is not None:
        widget.move(pointer - grab)
        return True
    if kind == QEvent.Type.MouseButtonRelease and (grab is not None or sizing is not None):
        widget.setProperty("distressGrab", None)
        widget.setProperty("distressResize", None)
        return True
    if kind == QEvent.Type.MouseMove:  # hovering: the cursor shows what a press would grab
        shape = _cursor(edges_at(widget, event.position()))
        if shape is None:
            widget.unsetCursor()
        else:
            widget.setCursor(shape)
    return False


# -- the panels' tile ----------------------------------------------------------------------------

TILE = 256  #: px, the side of a panel's paper tile


def _cache_dir() -> Path:
    base = os.environ.get("XDG_CACHE_HOME") or Path.home() / ".cache"
    return Path(base) / "tradebot" / "paper"


def tile(theme) -> str:
    """The path of a seamless tile for ``theme``'s panels (its panel colour, grain and its
    style's stains or scanlines), written once per look to the user's cache; "" if it can't be written: the
    panels keep their plain fill then."""
    edge = QColor(theme.edge_ink or theme.panel_border)
    key = _seed(theme.edge, theme.panel, theme.text, edge.name(), TILE)
    path = _cache_dir() / f"{theme.edge}-{key:08x}.png"
    if path.exists():
        return path.as_posix()
    image = QImage(TILE, TILE, QImage.Format.Format_ARGB32_Premultiplied)
    image.fill(QColor(theme.panel))
    p = QPainter(image)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.fillRect(0, 0, TILE, TILE, QBrush(_grain(QColor(theme.text))))
    for dx in (-TILE, 0, TILE):  # the stains drawn wrapped around, so the tile has no seam
        for dy in (-TILE, 0, TILE):
            p.save()
            p.translate(dx, dy)
            rng = np.random.default_rng(_seed("tile", theme.edge))
            STYLES[theme.edge].stains(Canvas(p, float(TILE), float(TILE), rng, QColor(theme.text),
                                             edge))
            p.restore()
    p.end()
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        partial = path.with_name(f"{path.stem}.{os.getpid()}.tmp")
        if not image.save(str(partial), "PNG"):
            raise OSError(f"Qt could not write {partial}")
        partial.replace(path)
    except OSError as e:
        log.warning("no paper texture on the panels, the tile could not be written: %s", e)
        return ""
    return path.as_posix()
