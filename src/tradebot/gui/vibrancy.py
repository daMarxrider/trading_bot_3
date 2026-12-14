# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Rune Vibrancy's shadows (#376): a soft shadow under each card, painted into the window's
backdrop.

Qt's stylesheets have no box shadow, and a drop-shadow effect on a card would render the card
and all it holds (charts, tables) offscreen on every repaint. Instead the backdrop draws the
shadows with the panels' rectangles (the tiled shadow of the Liquid theme, :mod:`liquid`), and
this follows the panels: a panel that moves, resizes, shows or hides repaints only the strip of
backdrop around where it was and where it is.
"""

from __future__ import annotations

from PyQt6 import sip
from PyQt6.QtCore import QEvent, QObject, QRect, QRectF, QTimer
from PyQt6.QtWidgets import QWidget

from tradebot.gui import liquid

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
        self.panels: list[QWidget] = []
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
            for panel in self.panels:
                if not sip.isdeleted(panel):
                    panel.removeEventFilter(self)
            self.panels.clear()
            self._drawn = []
            self.root.panel_rects = None

    def rescan(self):
        """Find the panels (again): another page, a page built on first use, new chart panels."""
        if not self.active:
            return
        self._prune()
        for widget in self.root.findChildren(QWidget):
            fresh = widget.objectName() in PANEL_NAMES and widget not in self.panels
            if fresh and not self._nested(widget):
                self.panels.append(widget)
                widget.installEventFilter(self)
        self._sync.start()

    def _nested(self, widget: QWidget) -> bool:
        w = widget.parentWidget()
        while w is not None and w is not self.root:
            if w.objectName() in PANEL_NAMES:
                return True
            w = w.parentWidget()
        return False

    def _prune(self):
        """Drop the panels Qt has deleted (a closed chart panel). No slot on ``destroyed``: a
        Python slot there runs while PyQt tears objects down and crashed (#373)."""
        self.panels = [w for w in self.panels if not sip.isdeleted(w)]

    def eventFilter(self, obj, event):
        if event.type() in _WATCHED:
            self._sync.start()
        return False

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


def _key(item: tuple[QRectF, float]) -> tuple[float, float, float, float]:
    r = item[0]
    return (r.x(), r.y(), r.width(), r.height())
