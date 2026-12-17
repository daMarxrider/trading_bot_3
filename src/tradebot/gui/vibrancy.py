# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Rune Vibrancy's shadows (#376): a soft shadow under each card, painted into the window's
backdrop.

Qt's stylesheets have no box shadow, and a drop-shadow effect on a card would render the card
and all it holds (charts, tables) offscreen on every repaint. Instead the backdrop draws the
shadows with the panels' rectangles (the tiled shadow of the Liquid theme, :mod:`liquid`), and
this follows the panels: a panel that moves, resizes, shows or hides repaints only the strip of
backdrop around where it was and where it is.

It also paints the panels' translucent fill: each panel draws its part of a picture of the
backdrop with the fill already blended in at 16 bits and dithered
(:meth:`tradebot.gui.theme.GlassBackdrop.tinted_image`). The stylesheet's fill, blended at 8
bits over the dithered lights, lost the dither and showed the fades as rings.
"""

from __future__ import annotations

from PyQt6 import sip
from PyQt6.QtCore import QEvent, QObject, QPointF, QRect, QRectF, QTimer
from PyQt6.QtGui import QBrush, QPainter, QPainterPath
from PyQt6.QtWidgets import QWidget

from tradebot.gui import liquid
from tradebot.gui.theme import qcolor

#: the panels that get a shadow: cards and strips, not the navigation (it is the window's edge)
PANEL_NAMES = frozenset({"Card", "Strip", "ChartSidebar"})
#: how far a shadow reaches past its panel, px
REACH = liquid.SHADOW_OUTSIDE + liquid.SHADOW_DROP + 2

_WATCHED = (QEvent.Type.Move, QEvent.Type.Resize, QEvent.Type.Show, QEvent.Type.Hide)


class Shadows(QObject):
    """Keeps the backdrop's shadows under the panels of ``root`` (a :class:`GlassBackdrop`)."""

    def __init__(self, root: QWidget, themes):
        super().__init__(root)
        self.root, self.themes = root, themes
        self.panels: list[QWidget] = []  #: the outermost panels: they cast the shadows
        self.tinted: list[QWidget] = []  #: every panel, nested ones too: they paint their fill
        self._drawn: list[tuple[QRectF, float]] = []  #: what the backdrop shows now
        self._sync = QTimer(self, singleShot=True, interval=0)  # one repaint per burst of events
        self._sync.timeout.connect(self._update)
        themes.changed.connect(self._theme_changed)
        self._theme_changed(themes.current)

    @property
    def active(self) -> bool:
        return bool(self.themes.current.rune)

    def _theme_changed(self, theme):
        if theme.rune:
            self.root.panel_rects = lambda: self._drawn
            self.rescan()
        else:
            for panel in self.tinted:
                if not sip.isdeleted(panel):
                    panel.removeEventFilter(self)
                    _set_tinted(panel, False)
            self.panels.clear()
            self.tinted.clear()
            self._drawn = []
            self.root.panel_rects = None

    def rescan(self, scope: QWidget | None = None):
        """Find the panels (again): another page, a page built on first use, new chart panels.
        ``scope``: only look in that widget (the page just shown), not the whole window."""
        if not self.active:
            return
        self._prune()
        found = [scope, *scope.findChildren(QWidget)] if scope is not None else self.root.findChildren(QWidget)
        for widget in found:
            if widget.objectName() not in PANEL_NAMES or widget in self.tinted:
                continue
            self.tinted.append(widget)
            widget.installEventFilter(self)
            _set_tinted(widget, True)
            if not self._nested(widget):
                self.panels.append(widget)
        self._sync.start()

    def _nested(self, widget: QWidget) -> bool:
        return self._depth(widget) > 1

    def _depth(self, widget: QWidget) -> int:
        """1 for a panel on the backdrop, 2 for a panel in a panel, ..."""
        depth, w = 0, widget
        while w is not None and w is not self.root:
            depth += w.objectName() in PANEL_NAMES
            w = w.parentWidget()
        return depth

    def _prune(self):
        """Drop the panels Qt has deleted (a closed chart panel). No slot on ``destroyed``: a
        Python slot there runs while PyQt tears objects down and crashed (#373)."""
        self.panels = [w for w in self.panels if not sip.isdeleted(w)]
        self.tinted = [w for w in self.tinted if not sip.isdeleted(w)]

    def eventFilter(self, obj, event):
        if event.type() == QEvent.Type.Paint and self.active:
            self._paint_fill(obj)  # under what the panel paints itself (its border, its widgets)
        elif event.type() in _WATCHED and obj in self.panels:
            self._sync.start()
        return False

    def _paint_fill(self, panel: QWidget):
        """The panel's fill: its part of the backdrop with the fill blended in, placed where the
        panel is now (exact while it scrolls: no geometry kept between paints)."""
        t = self.themes.current
        radius = float(t.radius)
        shape = QPainterPath()
        shape.addRoundedRect(QRectF(panel.rect()), radius, radius)
        p = QPainter(panel)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        if getattr(self.root, "blur_active", False):  # the backdrop is no picture of its own
            p.fillPath(shape, qcolor(t.panel))
            return
        image = self.root.tinted_image(t, self._depth(panel))
        at = panel.mapTo(self.root, panel.rect().topLeft())
        brush = QBrush(image)
        # Placed by the brush origin, in logical pixels: Qt lays a texture out by its device pixel
        # ratio and applies that ratio to the brush's transform as well, so any transform here
        # (a 1/dpr scale, or a move by -at) came out 1/dpr off on HiDPI: the cards showed the
        # backdrop shrunk to 1/dpr² of the window, tiled past it, or from the wrong place (#376).
        # This relies on Qt honouring the image's ratio (true in 6.11; pyproject allows >= 6.6):
        # test_a_card_paints_the_backdrop_where_it_is_at_any_scale guards it.
        p.setBrushOrigin(QPointF(-at.x(), -at.y()))
        p.fillPath(shape, brush)

    def rects(self) -> list[tuple[QRectF, float]]:
        """Where the shown panels are in ``root``, cut to what of them shows (a card scrolled half
        out of its page casts the shadow of the half that shows)."""
        out = []
        radius = float(self.themes.current.radius)
        for panel in self.panels:
            if sip.isdeleted(panel) or not panel.isVisible():
                continue
            shown = panel.visibleRegion().boundingRect()
            if shown.isEmpty():
                continue
            top_left = panel.mapTo(self.root, shown.topLeft())
            out.append((QRectF(QRect(top_left, shown.size())), radius))
        return out

    def _update(self):
        """Repaint the backdrop around the panels that changed: where each was and where it is."""
        if not self.active:
            return
        self._prune()
        new = self.rects()
        old, self._drawn = self._drawn, new
        changed = set(map(_key, old)) ^ set(map(_key, new))
        if not changed:
            return
        dirty = QRect()
        for x, y, w, h in changed:
            dirty = dirty.united(QRect(round(x), round(y), round(w), round(h))
                                 .adjusted(-REACH, -REACH, REACH, REACH))
        self.root.update(dirty)


def _set_tinted(panel: QWidget, on: bool):
    """Turn the stylesheet's fill of ``panel`` off (it paints its own) or back on."""
    panel.setProperty("tinted", on)
    panel.style().unpolish(panel)
    panel.style().polish(panel)
    panel.update()


def _key(item: tuple[QRectF, float]) -> tuple[float, float, float, float]:
    r = item[0]
    return (r.x(), r.y(), r.width(), r.height())
