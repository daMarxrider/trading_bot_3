# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Distressed edges (#391): popups, dropdown lists, menus, dialogs and tooltips that are no plain
rectangles, for themes that name an edge style in :attr:`Theme.edge`.

One mechanism, any number of styles. A style is an :class:`EdgeStyle`: how deep its edge eats into
the window, a function that walks the window's outline into a polygon, and one that draws its
marks (creases, cracks, stains) on the sheet. :data:`STYLES` maps the names a theme may use.

* :func:`outline` is the declared shape of a popup: deterministic, seeded by its kind and size, so
  the same popup is the same sheet in every screenshot and test.
* :func:`shape` gives the popup window that shape as its mask. Qt clips the window's own painting
  and its children's to the mask, so nothing inside (a calendar's cells, a list's rows) pokes out
  of it. The popup is translucent too (:class:`tradebot.gui.liquid_popups.PopupGlass` does that), so
  on Wayland, where a mask only limits input, what lies outside the shape is never painted and
  stays transparent: no compositor trick, plain alpha in the window's buffer.
* :func:`paint` draws the sheet: paper, grain, the style's marks, an inked edge, antialiased
  inside the mask, at the window's device pixel ratio.
* :func:`tile` is a seamless paper texture for the panels (a QSS ``background-image``): grain and
  the style's stains, no change to their shape, so their content stays where it was.

A new style (the hacker themes' glitched, notched edges) is a new :class:`EdgeStyle` in
:data:`STYLES`; nothing else changes.
"""

from __future__ import annotations

import math
import os
import tempfile
import zlib
from collections.abc import Callable
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path

import numpy as np
from PyQt6.QtCore import QPointF, QRectF, Qt
from PyQt6.QtGui import (
    QBitmap,
    QBrush,
    QColor,
    QImage,
    QPainter,
    QPainterPath,
    QPen,
    QPolygonF,
    QRegion,
)

Points = list[tuple[float, float]]
_MASKED = "distressMask"  #: property: the window's mask is ours (to take off again)


@dataclass(frozen=True)
class Canvas:
    """What a style's marks are drawn on: a ``w`` x ``h`` sheet (logical px) in ``paper`` and
    ``ink``, with the sheet's own seeded random numbers."""

    p: QPainter
    w: float
    h: float
    rng: np.random.Generator
    ink: QColor


@dataclass(frozen=True)
class EdgeStyle:
    #: px (logical) the edge may eat into a menu's or dialog's side; a tooltip's is less
    depth: float
    #: (w, h, depth, rng) -> the outline as a polygon
    walk: Callable[[float, float, float, np.random.Generator], Points]
    marks: Callable[[Canvas], None]  #: creases, cracks, stains on a popup's sheet
    stains: Callable[[Canvas], None]  #: on a panel's tile (seamless: drawn wrapped around)


def _around(w: float, h: float, step: Callable[[], float], inset: Callable[[int, float], float],
            cut: dict[int, float]) -> Points:
    """The outline of a ``w`` x ``h`` sheet, clockwise from the top left: points every ``step()`` px
    along each side, moved ``inset(side, t)`` px inwards; a corner ``i`` in ``cut`` (0 top left,
    clockwise) is cut off ``cut[i]`` px along both sides."""
    corners = [(0.0, 0.0), (w, 0.0), (w, h), (0.0, h)]
    normals = [(0.0, 1.0), (-1.0, 0.0), (0.0, -1.0), (1.0, 0.0)]
    pts: Points = []
    for side in range(4):
        (x0, y0), (x1, y1) = corners[side], corners[(side + 1) % 4]
        length = math.hypot(x1 - x0, y1 - y0)
        start, end = cut.get(side, 0.0), length - cut.get((side + 1) % 4, 0.0)
        nx, ny = normals[side]
        s = start
        while s < end:
            t = s / length
            d = inset(side, t)
            pts.append((x0 + (x1 - x0) * t + nx * d, y0 + (y1 - y0) * t + ny * d))
            s += step()
        t = end / length
        d = inset(side, t)
        pts.append((x0 + (x1 - x0) * t + nx * d, y0 + (y1 - y0) * t + ny * d))
    return pts


def _torn(w: float, h: float, depth: float, rng: np.random.Generator) -> Points:
    """Torn, crumpled newsprint: a ragged edge everywhere, one or two corners torn away."""
    cut = {int(i): float(rng.uniform(1.6, 2.6) * depth) for i in rng.choice(4, 2, replace=False)}
    drift = dict.fromkeys(range(4), 0.5)

    def inset(side, t):  # a random walk between the sheet's edge and ``depth`` in: tears wander
        drift[side] = min(1.0, max(0.0, drift[side] + rng.uniform(-0.35, 0.35)))
        return depth * (0.15 + 0.85 * drift[side]) * (0.6 + 0.4 * rng.random())

    return _around(w, h, lambda: float(rng.uniform(3.0, 7.0)), inset, cut)


def _chipped(w: float, h: float, depth: float, rng: np.random.Generator) -> Points:
    """An old, cracked card: straight sides that waver a little, chips out of them, every corner
    chipped."""
    cut = {i: float(rng.uniform(0.8, 1.6) * depth) for i in range(4)}
    chip = {"left": 0}

    def inset(side, t):
        if chip["left"] > 0:
            chip["left"] -= 1
            return depth * (0.55 + 0.45 * rng.random())
        if rng.random() < 0.05:
            chip["left"] = int(rng.integers(1, 3))
        return depth * 0.12 + rng.uniform(-0.4, 0.4)

    return _around(w, h, lambda: float(rng.uniform(5.0, 9.0)), inset, cut)


def _alpha(c: QColor, a: int) -> QColor:
    c = QColor(c)
    c.setAlpha(a)
    return c


def _creases(c: Canvas):
    """Folds across the sheet, each a dark valley beside a light ridge, and a halftone corner."""
    p, w, h, rng, ink = c.p, c.w, c.h, c.rng, c.ink
    for _ in range(int(rng.integers(3, 6))):
        a = QPointF(rng.uniform(0, w), 0) if rng.random() < 0.5 else QPointF(0, rng.uniform(0, h))
        b = QPointF(rng.uniform(0, w), h) if rng.random() < 0.5 else QPointF(w, rng.uniform(0, h))
        mid = (a + b) / 2 + QPointF(rng.uniform(-12, 12), rng.uniform(-12, 12))
        for off, colour in ((0.0, _alpha(ink, 42)), (1.0, _alpha(QColor("#ffffff"), 90))):
            p.setPen(QPen(colour, 1.0))
            shift = QPointF(off, off)
            p.drawPolyline(QPolygonF([a + shift, mid + shift, b + shift]))
    _halftone(c, QPointF(rng.uniform(0, w), rng.uniform(0, h)), min(w, h) * 0.45, 26)


def _halftone(c: Canvas, centre: QPointF, r: float, alpha: int):
    """Halftone dots fading out from ``centre`` over ``r`` px."""
    p, cx, cy = c.p, centre.x(), centre.y()
    p.setPen(Qt.PenStyle.NoPen)
    p.setBrush(_alpha(c.ink, alpha))
    gap = 5.0
    for y in np.arange(cy - r, cy + r, gap):
        for x in np.arange(cx - r, cx + r, gap):
            fall = 1 - math.hypot(x - cx, y - cy) / r
            if fall > 0:
                at = QPointF(x + (gap / 2 if int(y / gap) % 2 else 0), y)
                p.drawEllipse(at, 1.1 * fall, 1.1 * fall)


def _cracks(c: Canvas):
    """Hairline cracks running in from the edges, foxing spots and a cup ring."""
    p, w, h, rng, ink = c.p, c.w, c.h, c.rng, c.ink
    for _ in range(int(rng.integers(2, 4))):
        side = int(rng.integers(4))
        x, y = [(rng.uniform(0, w), 0), (w, rng.uniform(0, h)), (rng.uniform(0, w), h),
                (0, rng.uniform(0, h))][side]
        angle = [math.pi / 2, math.pi, -math.pi / 2, 0][side] + rng.uniform(-0.6, 0.6)
        p.setPen(QPen(_alpha(ink, 70), 0.8))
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


FOXING = QColor("#8a5a22")  #: the brown of age spots and cup rings


def _foxing(c: Canvas, n: int):
    p = c.p
    p.setPen(Qt.PenStyle.NoPen)
    for _ in range(n):
        p.setBrush(_alpha(FOXING, int(c.rng.integers(20, 50))))
        r = c.rng.uniform(0.8, 3.2)
        p.drawEllipse(QPointF(c.rng.uniform(0, c.w), c.rng.uniform(0, c.h)), r, r)


def _news_stains(c: Canvas):
    _halftone(c, QPointF(c.w * 0.7, c.h * 0.3), c.w * 0.35, 14)


def _gazette_stains(c: Canvas):
    _foxing(c, 10)


#: the edge styles a theme can name in :attr:`Theme.edge`
STYLES: dict[str, EdgeStyle] = {
    "torn": EdgeStyle(depth=6.0, walk=_torn, marks=_creases, stains=_news_stains),
    "chipped": EdgeStyle(depth=6.0, walk=_chipped, marks=_cracks, stains=_gazette_stains),
}

TIP_DEPTH = 0.5  #: a tooltip's edge: this share of the style's depth (its text sits close to it)


def depth(style: str, kind: str) -> float:
    return STYLES[style].depth * (TIP_DEPTH if kind == "tip" else 1.0)


def _seed(*parts) -> int:
    return zlib.crc32(":".join(map(str, parts)).encode())


@lru_cache(maxsize=256)
def _polygon(style: str, kind: str, w: int, h: int) -> tuple[tuple[float, float], ...]:
    rng = np.random.default_rng(_seed(style, kind, w, h))
    return tuple(STYLES[style].walk(float(w), float(h), depth(style, kind), rng))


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


def shape(widget, style: str, kind: str) -> None:
    """Mask ``widget`` to its outline (see the module's notes); again on every resize."""
    widget.setMask(_region(style, kind, widget.width(), widget.height()))
    widget.setProperty(_MASKED, True)


def unshape(widget) -> None:
    if widget.property(_MASKED):
        widget.setProperty(_MASKED, None)
        widget.clearMask()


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


@lru_cache(maxsize=64)
def sheet(look: Look, kind: str, size: tuple[int, int], dpr: float) -> QImage:
    """The painted sheet of a ``kind`` popup of ``size``: transparent outside its outline."""
    (w, h), style = size, look.style
    fmt = QImage.Format.Format_ARGB32_Premultiplied
    image = QImage(max(1, round(w * dpr)), max(1, round(h * dpr)), fmt)
    image.setDevicePixelRatio(dpr)
    image.fill(Qt.GlobalColor.transparent)
    path = outline(style, kind, w, h)
    p = QPainter(image)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.fillPath(path, QColor(look.paper))
    p.setClipPath(path)
    p.fillRect(QRectF(0, 0, w, h), QBrush(_grain(QColor(look.ink))))
    rng = np.random.default_rng(_seed("marks", style, kind, w, h))
    STYLES[style].marks(Canvas(p, float(w), float(h), rng, QColor(look.ink)))
    p.setBrush(Qt.BrushStyle.NoBrush)
    p.setPen(QPen(QColor(look.edge), 2.4))  # its inner half: the ink stays on the sheet
    p.drawPath(path)
    p.end()
    return image


def paint(widget, theme, kind: str) -> None:
    """Draw ``widget``'s sheet under whatever it paints itself (this runs first)."""
    p = QPainter(widget)
    p.setCompositionMode(QPainter.CompositionMode.CompositionMode_Source)
    p.fillRect(widget.rect(), Qt.GlobalColor.transparent)
    p.setCompositionMode(QPainter.CompositionMode.CompositionMode_SourceOver)
    look = Look(theme.edge, theme.menu or theme.panel, theme.text, theme.panel_border)
    size = (widget.width(), widget.height())
    p.drawImage(QPointF(0, 0), sheet(look, kind, size, widget.devicePixelRatioF()))
    p.end()


TILE = 256  #: px, the side of a panel's paper tile


def tile(theme) -> str:
    """The path of a seamless paper tile for ``theme``'s panels: its panel colour, grain and its
    style's stains, written once per look to the temp folder."""
    key = _seed(theme.edge, theme.panel, theme.text, TILE)
    user = os.getuid() if hasattr(os, "getuid") else 0
    folder = Path(tempfile.gettempdir()) / f"tradebot-paper-{user}"
    path = folder / f"{theme.edge}-{key:08x}.png"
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
            STYLES[theme.edge].stains(Canvas(p, float(TILE), float(TILE), rng, QColor(theme.text)))
            p.restore()
    p.end()
    folder.mkdir(parents=True, exist_ok=True)
    partial = path.with_suffix(f".{os.getpid()}.tmp")
    if not image.save(str(partial), "PNG"):
        raise OSError(f"could not write the paper tile {partial}")
    partial.replace(path)
    return path.as_posix()
