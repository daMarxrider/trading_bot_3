# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Heat map page (#439): a field for each company, ETF or coin, its size the market value and its colour the change,
and beside it the same ones ranked in a list. The figures come from :mod:`tradebot.heatmap`."""

from __future__ import annotations

import html
import math
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import datetime

from PyQt6.QtCore import QAbstractListModel, QEvent, QModelIndex, QPoint, QPointF, QRect, QRectF, QSize, Qt, QTimer, pyqtSignal
from PyQt6.QtGui import QColor, QFont, QFontMetricsF, QPainter, QPen, QPolygonF
from PyQt6.QtWidgets import (
    QAbstractItemView,
    QButtonGroup,
    QFrame,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QListView,
    QMenu,
    QPushButton,
    QStyle,
    QStyledItemDelegate,
    QStyleOptionToolButton,
    QStylePainter,
    QToolButton,
    QToolTip,
    QVBoxLayout,
    QWidget,
    QWidgetAction,
)

from tradebot import heatmap as hm
from tradebot.config import Settings
from tradebot.gui.common import FlowLayout, StateOverlay, run_async, tooltip
from tradebot.gui.sidebar import ChartSidebar
from tradebot.gui.springs import SegmentKnob
from tradebot.gui.theme import ThemeManager, qcolor
from tradebot.gui.touch import enable_kinetic_scroll
from tradebot.treemap import squarify

REFRESH_SECONDS = 10 * 60  #: how old the shown figures may get while the page is on screen
GAP = 1.5  #: between two fields
GROUP_GAP = 6
GROUPS = {"group": "Sector", "country": "Country", "none": "None"}
#: the change that gets the full colour, in percent, for a day up to a year; a coin moves about twice as much
FULL = {"1d": 3, "pre": 3, "post": 3, "gap": 3, "1w": 5, "1m": 10, "3m": 20, "6m": 30, "ytd": 50, "1y": 50}
RATIOS = ("rvol",)  #: figures that are a multiple of the usual, not a change
LEFT, RIGHT = (int(Qt.AlignmentFlag.AlignVCenter | side) for side in (Qt.AlignmentFlag.AlignLeft, Qt.AlignmentFlag.AlignRight))


def figure_text(value: float | None, colour: str) -> str:
    if value is None:
        return "no figure"
    if colour in RATIOS:
        return f"{value:.1f}×"
    shown = round(value * 100, 1)
    return f"{shown:+.1f}%".replace("-", "−") if shown else "0.0%"


def direction(value: float | None, colour: str) -> int:
    """1 up, -1 down, 0 neither: what the triangle says."""
    shown = 0 if value is None or colour in RATIOS else round(value * 100, 1)
    return (shown > 0) - (shown < 0)


def money_text(dollars: float | None) -> str:
    if dollars is None:
        return "–"
    for size, unit in ((1e12, "tn"), (1e9, "bn"), (1e6, "m")):
        if dollars >= size:
            n = dollars / size
            return f"{n:,.1f} {unit}" if n < 10 else f"{n:,.0f} {unit}"
    return f"{dollars:,.0f}"


def mean(tiles: list[hm.Tile], colour: str) -> float | None:
    """The average of a group, each member counted by its market value."""
    known = [(t.figures.get(colour), t.cap) for t in tiles if t.figures.get(colour) is not None and t.cap]
    total = sum(cap for _, cap in known)
    return sum(v * cap for v, cap in known) / total if total else None


def solid(top: QColor, below: QColor, share: float) -> QColor:
    return QColor(*(round(share * a + (1 - share) * b) for a, b in zip(top.getRgb()[:3], below.getRgb()[:3])))


class Palette:
    """A theme's colours for a figure. The fields are opaque, also where the theme's panels are not."""

    def __init__(self, theme, colour: str, full: float):
        self.theme, self.colour, self.full = theme, colour, full
        panel = qcolor(theme.panel)
        self.base = solid(panel, qcolor(theme.bg), panel.alphaF())

    def fill(self, value: float | None) -> QColor:
        t = self.theme
        if value is None:
            return solid(qcolor(t.muted), self.base, 0.05)
        if self.colour in RATIOS:  # the usual is 1; three times that is the full colour
            strength = min(max(math.log(max(value, 0.01), 3), -1), 1)
            return solid(qcolor(t.accent), self.base, 0.22 + 0.22 * strength)
        way = direction(value, self.colour)
        if not way:
            return solid(qcolor(t.muted), self.base, 0.12)
        return solid(qcolor(t.up if way > 0 else t.down), self.base, 0.10 + 0.40 * min(abs(value) * 100 / self.full, 1))


def draw_triangle(p: QPainter, x: float, middle: float, size: float, way: int, colour: QColor):
    a, b = (middle + size / 2, middle - size / 2) if way > 0 else (middle - size / 2, middle + size / 2)
    p.save()
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.setPen(Qt.PenStyle.NoPen)
    p.setBrush(colour)
    p.drawPolygon(QPolygonF([QPointF(x, a), QPointF(x + size, a), QPointF(x + size / 2, b)]))
    p.restore()


@dataclass
class View:
    """What the page shows of what is loaded."""

    kind: str = "stock"
    show: str = "world"
    sector: str = ""
    size: str = "cap"
    colour: str = "1d"
    group: str = "group"

    def full(self) -> float:
        return FULL.get(self.colour, 3) * (2 if self.kind == "coin" else 1)

    def measure(self, tile: hm.Tile) -> float:
        return 1.0 if self.size == "same" else getattr(tile, self.size) or 0.0

    def group_of(self, tile: hm.Tile) -> str:
        if self.group == "country":
            return hm.COUNTRIES.get(tile.country, "Other countries")
        return group_names(self.kind).get(tile.group, "Other")


def group_names(kind: str) -> dict[str, str]:
    return {"stock": hm.SECTORS, "etf": hm.ETF_KINDS, "coin": hm.COIN_CATEGORIES}[kind]


@dataclass
class Group:
    name: str
    tiles: list[hm.Tile]
    head: QRectF
    change: float | None = None
    boxes: list[QRectF] = field(default_factory=list)


class TileMap(QWidget):
    """The fields. A click selects one, a double click or Enter opens it, the arrow keys go to the next one."""

    selected = pyqtSignal(object)  #: a tile
    opened = pyqtSignal(object)
    asked = pyqtSignal(object, QPoint)  #: the menu of a tile, at a place on the screen
    narrowed = pyqtSignal(str)  #: a group's heading was clicked: the group's name

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes = themes
        self.view = View()
        self.tiles: list[hm.Tile] = []
        self.groups: list[Group] = []
        self.current: hm.Tile | None = None
        self.under: hm.Tile | str | None = None  # a tile, or the name of the group whose heading the mouse is on
        self.setMouseTracking(True)
        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)
        self.setMinimumSize(300, 240)
        self.setAccessibleName("Heat map")

    def set_tiles(self, tiles: list[hm.Tile], view: View):
        self.tiles, self.view = tiles, view
        if self.current:  # the same one with its new figures, if it is still there
            self.current = next((t for t in tiles if t.symbol == self.current.symbol), None)
        self.under = None
        self._place()

    def select(self, tile: hm.Tile | None):
        self.current = tile
        what = f": {tile.name}, {figure_text(tile.figures.get(self.view.colour), self.view.colour)}" if tile else ""
        self.setAccessibleName(f"Heat map{what}")
        self.update()

    def _place(self):
        measured = sorted(((self.view.measure(t), t) for t in self.tiles), key=lambda m: -m[0])
        parts: dict[str, list[tuple[float, hm.Tile]]] = {}
        for size, tile in measured:
            if size > 0:
                parts.setdefault("" if self.view.group == "none" else self.view.group_of(tile), []).append((size, tile))
        ranked = sorted(parts.items(), key=lambda kv: (kv[0].startswith("Other"), -sum(s for s, _ in kv[1])))
        gap, head = (GROUP_GAP, self.fontMetrics().height() + 5) if self.view.group != "none" else (GAP, 0)
        outer = squarify([sum(s for s, _ in members) for _, members in ranked], (0, 0, self.width() + gap, self.height() + gap))
        self.groups = []
        for (name, members), (x, y, w, h) in zip(ranked, outer):
            w, h = max(w - gap, 0), max(h - gap, 0)
            top = min(head, h)
            group = Group(name, [t for _, t in members], QRectF(x, y, w, top), mean([t for _, t in members], self.view.colour))
            group.boxes = [QRectF(a, b, max(c - GAP, 0.5), max(d - GAP, 0.5))
                           for a, b, c, d in squarify([s for s, _ in members], (x, y + top, w + GAP, h - top + GAP))]
            self.groups.append(group)
        self.update()

    def drawn(self) -> list[tuple[hm.Tile, QRectF]]:
        return [pair for g in self.groups for pair in zip(g.tiles, g.boxes)]

    def at(self, pos: QPointF) -> hm.Tile | str | None:
        for g in self.groups:
            if g.head.contains(pos):
                return g.name
            for tile, box in zip(g.tiles, g.boxes):
                if box.contains(pos):
                    return tile
        return None

    # -- painting ---------------------------------------------------------------------------------
    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._place()

    def changeEvent(self, event):
        super().changeEvent(event)
        if event.type() in (QEvent.Type.FontChange, QEvent.Type.StyleChange):
            self._place()

    def paintEvent(self, event):
        t, p, seen = self.themes.current, QPainter(self), QRectF(event.rect())
        palette = Palette(t, self.view.colour, self.view.full())
        for g in self.groups:
            if g.name and g.head.intersects(seen):
                self._heading(p, g)
            for tile, box in zip(g.tiles, g.boxes):
                if box.intersects(seen):
                    self._field(p, tile, box, palette)
        for tile, box in self.drawn():
            if tile is self.current or tile is self.under:
                p.setBrush(Qt.BrushStyle.NoBrush)
                p.setPen(QPen(qcolor(t.accent if tile is self.current else t.text), 2 if tile is self.current else 1))
                p.drawRect(box.adjusted(1, 1, -1, -1))
        if self.hasFocus() and not self.current:
            p.setBrush(Qt.BrushStyle.NoBrush)
            p.setPen(QPen(qcolor(t.accent), 2))
            p.drawRect(self.rect().adjusted(1, 1, -1, -1))

    def _heading(self, p: QPainter, g: Group):
        t, bold = self.themes.current, QFont(self.font())
        bold.setWeight(QFont.Weight.DemiBold)
        fm = QFontMetricsF(bold)
        room, width = g.head.width() - 4, fm.horizontalAdvance(g.name)
        if min(width, room) < 24 or g.head.height() < fm.height():
            return
        p.setFont(bold)
        p.setPen(qcolor(t.accent if self.under == g.name and self._narrows(g.name) else t.text))
        p.drawText(g.head.adjusted(2, 0, 0, -2), LEFT, fm.elidedText(g.name, Qt.TextElideMode.ElideRight, room))
        p.setFont(self.font())
        text = figure_text(g.change, self.view.colour)
        if g.change is not None and width + 26 + QFontMetricsF(self.font()).horizontalAdvance(text) <= room:
            way, x = direction(g.change, self.view.colour), g.head.left() + width + 10
            if way:
                draw_triangle(p, x, g.head.center().y() - 1, 7, way, qcolor(t.up if way > 0 else t.down))
                x += 11
            p.setPen(qcolor(t.muted))
            p.drawText(QRectF(x, g.head.top(), room, g.head.height() - 2), LEFT, text)

    def _field(self, p: QPainter, tile: hm.Tile, box: QRectF, palette: Palette):
        value, t = tile.figures.get(self.view.colour), self.themes.current
        p.fillRect(box, palette.fill(value))
        w, h, least = box.width(), box.height(), max(11, self.font().pixelSize() - 2)
        if w < 24 or h < least + 5:
            return
        font = QFont(self.font())
        font.setWeight(QFont.Weight.DemiBold)
        size = max(least, min(26, round(min(w / (len(tile.label) * 0.72 + 1.2), h / 3.4))))
        font.setPixelSize(size)
        fm = QFontMetricsF(font)
        if fm.horizontalAdvance(tile.label) + 6 > w or fm.height() > h:
            return
        small = QFont(self.font())
        small.setPixelSize(max(least, round(size * 0.72)))
        sm, text, way = QFontMetricsF(small), figure_text(value, self.view.colour), direction(value, self.view.colour)
        mark = small.pixelSize() * 0.6 if way else 0
        width = sm.horizontalAdvance(text) + (mark + 4 if way else 0)
        both = value is not None and fm.height() + sm.height() + 2 <= h and width + 6 <= w
        top = box.center().y() - (fm.height() + (sm.height() if both else 0)) / 2
        p.setPen(qcolor(t.text))
        p.setFont(font)
        p.drawText(QRectF(box.left(), top, w, fm.height()), int(Qt.AlignmentFlag.AlignCenter), tile.label)
        if both:
            x, line = box.center().x() - width / 2, QRectF(box.left(), top + fm.height(), w, sm.height())
            if way:
                draw_triangle(p, x, line.center().y(), mark, way, qcolor(t.up if way > 0 else t.down))
                x += mark + 4
            p.setFont(small)
            p.drawText(QRectF(x, line.top(), width, line.height()), LEFT, text)

    # -- mouse and keyboard -----------------------------------------------------------------------
    def _narrows(self, name: str) -> bool:
        return self.view.group == "group" and not self.view.sector and name in group_names(self.view.kind).values()

    def mouseMoveEvent(self, event):
        under = self.at(event.position())
        if under is not self.under and under != self.under:
            self.under = under
            hand = isinstance(under, str) and self._narrows(under)
            self.setCursor(Qt.CursorShape.PointingHandCursor if hand else Qt.CursorShape.ArrowCursor)
            self.update()

    def leaveEvent(self, event):
        self.under = None
        self.update()

    def mousePressEvent(self, event):
        hit = self.at(event.position())
        if isinstance(hit, hm.Tile):
            self.select(hit)
            self.selected.emit(hit)
        elif isinstance(hit, str) and event.button() == Qt.MouseButton.LeftButton and self._narrows(hit):
            self.narrowed.emit(hit)

    def mouseDoubleClickEvent(self, event):
        hit = self.at(event.position())
        if isinstance(hit, hm.Tile) and event.button() == Qt.MouseButton.LeftButton:
            self.opened.emit(hit)

    def contextMenuEvent(self, event):
        by_key = event.reason() == event.Reason.Keyboard
        hit = self.current if by_key else self.at(QPointF(event.pos()))
        if isinstance(hit, hm.Tile):
            box = next((b for tile, b in self.drawn() if tile is hit), None)
            self.asked.emit(hit, self.mapToGlobal(box.center().toPoint()) if by_key and box else event.globalPos())

    def keyPressEvent(self, event):
        step = {Qt.Key.Key_Left: (-1, 0), Qt.Key.Key_Right: (1, 0), Qt.Key.Key_Up: (0, -1), Qt.Key.Key_Down: (0, 1)}.get(event.key())
        if step:
            found = self._next(*step)
            if found:
                self.select(found)
                self.selected.emit(found)
        elif event.key() in (Qt.Key.Key_Return, Qt.Key.Key_Enter) and self.current:
            self.opened.emit(self.current)
        else:
            super().keyPressEvent(event)

    def _next(self, dx: int, dy: int) -> hm.Tile | None:
        """The field touching the current one on that side, nearest to its middle; the largest one to begin with."""
        fields = self.drawn()
        here = next((box for tile, box in fields if tile is self.current), None)
        if here is None:
            return fields[0][0] if fields else None
        middle, best = here.center(), None
        for tile, box in fields:
            at = box.center()
            ahead = (box.left() - here.right() if dx > 0 else here.left() - box.right()) if dx else \
                (box.top() - here.bottom() if dy > 0 else here.top() - box.bottom())
            if ahead < 0:
                continue
            aside = max(box.top() - middle.y(), middle.y() - box.bottom(), 0) if dx else max(box.left() - middle.x(), middle.x() - box.right(), 0)
            rank = (ahead + 3 * aside, abs(at.y() - middle.y()) if dx else abs(at.x() - middle.x()))
            if best is None or rank < best[0]:
                best = (rank, tile)
        return best[1] if best else None

    def focusInEvent(self, event):
        super().focusInEvent(event)
        self.update()

    def focusOutEvent(self, event):
        super().focusOutEvent(event)
        self.update()

    def tip(self, tile: hm.Tile) -> str:
        v = self.view
        where = ", ".join(x for x in (group_names(v.kind).get(tile.group, ""), hm.COUNTRIES.get(tile.country, "")) if x)
        worth = {"etf": "Fund size"}.get(v.kind, "Market value")
        lines = [f"<b>{html.escape(tile.name)}</b> ({html.escape(tile.symbol)})", html.escape(where),
                 f"{html.escape(hm.COLOURS[v.colour])}: {figure_text(tile.figures.get(v.colour), v.colour)}",
                 f"{worth}: {'unknown' if tile.cap is None else '$' + money_text(tile.cap)}"]
        return "<qt>" + "<br>".join(line for line in lines if line) + "</qt>"

    def event(self, event):
        if event.type() == QEvent.Type.ToolTip:
            hit = self.at(QPointF(event.pos()))
            if isinstance(hit, hm.Tile):
                box = next(b for tile, b in self.drawn() if tile is hit)
                QToolTip.showText(event.globalPos(), self.tip(hit), self, box.toAlignedRect())
            elif hit:
                more = ". Click to show only this one" if self._narrows(hit) else ""
                group = next(g for g in self.groups if g.name == hit)
                QToolTip.showText(event.globalPos(), tooltip(f"{hit}: {len(group.tiles)}, {figure_text(group.change, self.view.colour)}{more}"), self)
            else:
                QToolTip.hideText()
            return True
        return super().event(event)


class Ranking(QAbstractListModel):
    def __init__(self):
        super().__init__()
        self.tiles: list[hm.Tile] = []
        self.view = View()

    def set_tiles(self, tiles: list[hm.Tile], view: View):
        self.beginResetModel()
        self.tiles, self.view = tiles, view
        self.endResetModel()

    def rowCount(self, parent=QModelIndex()) -> int:
        return 0 if parent.isValid() else len(self.tiles)

    def data(self, index, role=Qt.ItemDataRole.DisplayRole):
        if not index.isValid():
            return None
        tile = self.tiles[index.row()]
        if role in (Qt.ItemDataRole.DisplayRole, Qt.ItemDataRole.AccessibleTextRole):
            return f"{tile.label} {tile.name}, {figure_text(tile.figures.get(self.view.colour), self.view.colour)}"
        if role == Qt.ItemDataRole.ToolTipRole:
            return tooltip(f"{tile.name} ({tile.symbol})")
        return tile if role == Qt.ItemDataRole.UserRole else None


class RankRow(QStyledItemDelegate):
    """Short name, full name, market value and change on one line."""

    def __init__(self, themes: ThemeManager, parent):
        super().__init__(parent)
        self.themes = themes

    def sizeHint(self, option, index) -> QSize:
        return QSize(200, max(44 if self.themes.touch else 28, option.fontMetrics.height() + 12))

    def paint(self, p: QPainter, option, index):
        tile, view, t = index.data(Qt.ItemDataRole.UserRole), index.model().view, self.themes.current
        box, state = QRectF(option.rect), option.state
        if state & (QStyle.StateFlag.State_Selected | QStyle.StateFlag.State_MouseOver):
            p.fillRect(option.rect, qcolor(t.selection))
        if state & QStyle.StateFlag.State_Selected and state & QStyle.StateFlag.State_HasFocus:
            p.setPen(QPen(qcolor(t.accent), 1))
            p.drawRect(option.rect.adjusted(0, 0, -1, -1))
        value = tile.figures.get(view.colour)
        text, way, fm = figure_text(value, view.colour) if value is not None else "–", direction(value, view.colour), option.fontMetrics
        change, worth = fm.horizontalAdvance("+000.0%") + 18, fm.horizontalAdvance("8,888 bn") + 8
        p.setFont(option.font)
        right = box.right() - 8
        p.setPen(qcolor(t.text))
        p.drawText(QRectF(right - change, box.top(), change, box.height()), RIGHT, text)
        if way:
            draw_triangle(p, right - fm.horizontalAdvance(text) - 13, box.center().y(), 8, way, qcolor(t.up if way > 0 else t.down))
        p.setPen(qcolor(t.muted))
        p.drawText(QRectF(right - change - worth, box.top(), worth, box.height()), RIGHT, money_text(tile.cap))
        room = right - change - worth - box.left() - 12
        bold = QFont(option.font)
        bold.setWeight(QFont.Weight.DemiBold)
        short = QFontMetricsF(bold).elidedText(tile.label, Qt.TextElideMode.ElideRight, room)
        width = QFontMetricsF(bold).horizontalAdvance(short) + 6
        p.setFont(bold)
        p.setPen(qcolor(t.text))
        p.drawText(QRectF(box.left() + 6, box.top(), width, box.height()), LEFT, short)
        if room - width > 24 and tile.name != tile.label:
            p.setFont(option.font)
            p.setPen(qcolor(t.muted))
            p.drawText(QRectF(box.left() + 6 + width, box.top(), room - width, box.height()), LEFT,
                       fm.elidedText(tile.name, Qt.TextElideMode.ElideRight, int(room - width)))


class RankList(QWidget):
    """Every one on the map, ranked by change or by size."""

    selected = pyqtSignal(object)
    opened = pyqtSignal(object)
    asked = pyqtSignal(object, QPoint)
    order_changed = pyqtSignal(str)

    def __init__(self, themes: ThemeManager, order: str):
        super().__init__()
        self.tiles: list[hm.Tile] = []
        self.view = View()
        self.counts = QLabel(objectName="SidebarTitle")
        self.order = QFrame(objectName="Segmented")
        row = QHBoxLayout(self.order)
        row.setContentsMargins(0, 0, 0, 0)
        row.setSpacing(0)
        self.orders = QButtonGroup(self.order)
        for i, (key, label) in enumerate((("change", "Change"), ("size", "Size"))):
            b = QToolButton(text=label, checkable=True, checked=key == order or (i == 0 and order != "size"))
            b.setAccessibleName(f"Ranked by {label.lower()}")
            self.orders.addButton(b, i)
            row.addWidget(b)
        SegmentKnob(self.order, self.orders)
        self.orders.idClicked.connect(self._reorder)
        head = QHBoxLayout()
        head.addWidget(self.counts)
        head.addStretch()
        head.addWidget(self.order)
        self.model = Ranking()
        self.list = QListView(uniformItemSizes=True, mouseTracking=True, frameShape=QFrame.Shape.NoFrame)
        self.list.setObjectName("Ranking")
        self.list.setStyleSheet("QListView#Ranking { background: transparent; border: none; }")
        self.list.setAccessibleName("Ranked list")
        self.list.setModel(self.model)
        self.list.setItemDelegate(RankRow(themes, self.list))
        self.list.setVerticalScrollMode(QAbstractItemView.ScrollMode.ScrollPerPixel)
        self.list.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.list.setContextMenuPolicy(Qt.ContextMenuPolicy.CustomContextMenu)
        enable_kinetic_scroll(self.list)
        self.list.selectionModel().currentChanged.connect(self._picked)
        self.list.activated.connect(lambda i: self.opened.emit(i.data(Qt.ItemDataRole.UserRole)))
        self.list.customContextMenuRequested.connect(self._ask)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.addLayout(head)
        lay.addWidget(self.list, 1)

    @property
    def by(self) -> str:
        return "size" if self.orders.checkedId() == 1 else "change"

    def _reorder(self, _id: int):
        self.order_changed.emit(self.by)
        self.set_tiles(self.tiles, self.view)

    def set_tiles(self, tiles: list[hm.Tile], view: View):
        current = self.list.currentIndex().data(Qt.ItemDataRole.UserRole)
        self.tiles, self.view = tiles, view

        def rank(tile: hm.Tile):
            value = view.measure(tile) if self.by == "size" and view.size != "same" else \
                tile.cap if self.by == "size" else tile.figures.get(view.colour)
            return (value is None, -(value or 0), tile.name)

        self.model.set_tiles(sorted(tiles, key=rank), view)
        ways = [direction(t.figures.get(view.colour), view.colour) for t in tiles]
        self.counts.setText(f"{len(tiles)} in all" if view.colour in RATIOS else f"{ways.count(1)} up, {ways.count(-1)} down")
        self.select(current)

    def select(self, tile: hm.Tile | None):
        row = next((i for i, x in enumerate(self.model.tiles) if tile and x.symbol == tile.symbol), -1)
        index = self.model.index(row) if row >= 0 else QModelIndex()
        self.list.selectionModel().blockSignals(True)
        self.list.setCurrentIndex(index)
        self.list.selectionModel().blockSignals(False)
        if index.isValid():
            self.list.scrollTo(index, QAbstractItemView.ScrollHint.EnsureVisible)
        self.list.viewport().update()

    def _picked(self, index: QModelIndex, _old=None):
        self.list.viewport().update()
        if index.isValid():
            self.selected.emit(index.data(Qt.ItemDataRole.UserRole))

    def _ask(self, pos: QPoint):
        index = self.list.indexAt(pos)
        if index.isValid():
            self.asked.emit(index.data(Qt.ItemDataRole.UserRole), self.list.viewport().mapToGlobal(pos))


class Choice(QToolButton):
    """A button that says what is chosen and opens the menu to change it: "Show  S&P 500"."""

    chosen = pyqtSignal(str)

    def __init__(self, themes: ThemeManager, title: str, search: str = ""):
        super().__init__()
        self.themes, self.title, self.search = themes, title, search
        self.key, self.options = "", {}
        self.clicked.connect(self.open)
        self.setSizePolicy(self.sizePolicy().horizontalPolicy().Fixed, self.sizePolicy().verticalPolicy().Fixed)

    def set_options(self, options: dict[str, str | tuple[str, str]], key: str):
        """``options``: key -> label, or (label, heading above it in the menu)."""
        self.options = {k: v if isinstance(v, tuple) else (v, "") for k, v in options.items()}
        self.set_key(key)

    def set_key(self, key: str):
        self.key = key
        label = self.options.get(key, ("",))[0]
        self.setText(f"{self.title}  {label}")
        self.setAccessibleName(f"{self.title}: {label}")
        self.updateGeometry()

    def sizeHint(self) -> QSize:
        hint = super().sizeHint()
        return QSize(self.fontMetrics().horizontalAdvance(self.text()) + 44, max(hint.height(), self.fontMetrics().height() + 14))

    minimumSizeHint = sizeHint

    def paintEvent(self, _event):
        t, option, p = self.themes.current, QStyleOptionToolButton(), QStylePainter(self)
        self.initStyleOption(option)
        option.text = ""
        p.drawComplexControl(QStyle.ComplexControl.CC_ToolButton, option)
        fm, box = self.fontMetrics(), QRectF(self.rect())
        lead = fm.horizontalAdvance(f"{self.title}  ")
        p.setPen(qcolor(t.muted))
        p.drawText(box.adjusted(12, 0, 0, 0), LEFT, self.title)
        p.setPen(qcolor(t.text))
        p.drawText(box.adjusted(12 + lead, 0, -20, 0), LEFT, self.options.get(self.key, ("",))[0])
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setPen(QPen(qcolor(t.muted), 1.4))
        x, y = box.right() - 18, box.center().y() + 0.5
        p.drawPolyline(QPolygonF([QPointF(x, y - 2), QPointF(x + 4, y + 2), QPointF(x + 8, y - 2)]))
        if self.hasFocus():
            p.setPen(QPen(qcolor(t.accent), 1.5))
            p.setBrush(Qt.BrushStyle.NoBrush)
            p.drawRoundedRect(box.adjusted(1, 1, -1, -1), t.radius_sm or 4, t.radius_sm or 4)

    def menu_for(self) -> QMenu:
        menu = QMenu(self)
        if self.search:
            box = QLineEdit(placeholderText=self.search, clearButtonEnabled=True)
            box.setAccessibleName(self.search)
            holder = QWidget()
            inside = QHBoxLayout(holder)
            inside.setContentsMargins(8, 6, 8, 6)
            inside.addWidget(box)
            first = QWidgetAction(menu)
            first.setDefaultWidget(holder)
            menu.addAction(first)
        heads, heading = {}, ""
        rows = []
        for key, (label, group) in self.options.items():
            if group != heading:
                heading = group
                text = QLabel(group, objectName="Muted")
                text.setContentsMargins(12, 8, 12, 2)
                heads[group] = QWidgetAction(menu)
                heads[group].setDefaultWidget(text)
                heads[group].setEnabled(False)
                menu.addAction(heads[group])
            act = menu.addAction(label.replace("&", "&&"))
            act.setCheckable(True)
            act.setChecked(key == self.key)
            act.triggered.connect(lambda _, k=key: self.chosen.emit(k))
            rows.append((act, label.lower(), group))
        if self.search:
            def narrow(text: str):
                text = text.strip().lower()
                for act, label, _ in rows:
                    act.setVisible(text in label)
                for group, act in heads.items():
                    act.setVisible(any(a.isVisible() for a, _, g in rows if g == group))

            def take():
                found = next((a for a, _, _ in rows if a.isVisible()), None)
                if found:
                    menu.close()
                    found.trigger()

            box.textChanged.connect(narrow)
            box.returnPressed.connect(take)
            menu.aboutToShow.connect(lambda: QTimer.singleShot(0, box.setFocus))
        return menu

    def open(self):
        menu = self.menu_for()
        menu.aboutToHide.connect(menu.deleteLater)
        menu.popup(self.mapToGlobal(QPoint(0, self.height() + 4)))


class Legend(QWidget):
    """What the colours mean: from the strongest fall to the strongest rise."""

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes, self.view = themes, View()

    def set_view(self, view: View):
        self.view = view
        ends = self.ends()
        self.setAccessibleName(f"Colours from {ends[0]} to {ends[1]}")
        self.setToolTip(tooltip("Three times the usual volume or more has the strongest colour" if view.colour in RATIOS
                                else f"A change of {view.full():g}% or more has the strongest colour"))
        self.updateGeometry()
        self.update()

    def ends(self) -> tuple[str, str]:
        return ("0.3×", "3×") if self.view.colour in RATIOS else (f"−{self.view.full():g}%", f"+{self.view.full():g}%")

    def sizeHint(self) -> QSize:
        fm = self.fontMetrics()
        return QSize(sum(fm.horizontalAdvance(e) for e in self.ends()) + 7 * 18 + 14, fm.height() + 14)

    minimumSizeHint = sizeHint

    def paintEvent(self, _event):
        p, fm, (low, high) = QPainter(self), self.fontMetrics(), self.ends()
        palette = Palette(self.themes.current, self.view.colour, self.view.full())
        p.setPen(qcolor(self.themes.current.muted))
        p.drawText(self.rect(), LEFT, low)
        p.drawText(self.rect(), RIGHT, high)
        x, y = fm.horizontalAdvance(low) + 7, self.height() / 2 - 6
        for i in range(-3, 4):
            value = 3 ** (i / 3) if self.view.colour in RATIOS else i / 3 * self.view.full() / 100
            p.fillRect(QRectF(x + (i + 3) * 18, y, 17, 12), palette.fill(value))


class HeatMapPage(QWidget):
    status = pyqtSignal(str)
    open_symbol = pyqtSignal(str)  #: chart it
    open_company = pyqtSignal(str)
    open_scanner = pyqtSignal(str, list)  #: a name for what is shown, and its symbols
    open_screener = pyqtSignal(str, list, str)  #: the same, and the filters that say it in the Screener's words
    _part = pyqtSignal(int, object)  #: figures that arrived so far, from the loading thread

    def __init__(self, themes: ThemeManager, settings: Settings | None = None, clock: Callable[[], float] = time.time):
        super().__init__()
        self.themes, self.settings, self.clock = themes, settings, clock
        self.view = self._restored()
        self.heat: hm.HeatMap | None = None
        self.error = ""
        self._token = 0
        self._busy = False
        self._asked: set[str] = set()  # periods asked for since the figures were loaded, so a missing one isn't asked for again

        self.title = QLabel("Heat map", objectName="Title")
        self.kinds = QFrame(objectName="Segmented")
        row = QHBoxLayout(self.kinds)
        row.setContentsMargins(0, 0, 0, 0)
        row.setSpacing(0)
        self.kind_group = QButtonGroup(self.kinds)
        for i, (key, label) in enumerate(hm.KINDS.items()):
            b = QToolButton(text=label, checkable=True, checked=key == self.view.kind)
            self.kind_group.addButton(b, i)
            row.addWidget(b)
        SegmentKnob(self.kinds, self.kind_group)
        self.kind_group.idClicked.connect(lambda i: self.choose(kind=list(hm.KINDS)[i]))
        self.to_screener = QPushButton("Open in Screener")
        self.to_scanner = QPushButton("Open in Scanner")
        self.to_screener.clicked.connect(self._screen)
        self.to_scanner.clicked.connect(lambda: self.open_scanner.emit(self.name(), self.symbols()))

        self.choices = {"show": Choice(themes, "Show", "Search country or index"), "sector": Choice(themes, "Sector"),
                        "size": Choice(themes, "Size"), "colour": Choice(themes, "Colour"), "group": Choice(themes, "Group by")}
        for what, choice in self.choices.items():
            choice.chosen.connect(lambda key, what=what: self.choose(**{what: key}))
        self.legend = Legend(themes)
        self.map = TileMap(themes)
        self.ranked = RankList(themes, settings.get("heatmap.order", "change") if settings else "change")
        self.ranked.order_changed.connect(lambda by: settings and settings.set("heatmap.order", by))
        for source, other in ((self.map, self.ranked), (self.ranked, self.map)):
            source.selected.connect(other.select)
            source.selected.connect(self._describe)
            source.opened.connect(lambda tile: self.open_symbol.emit(tile.symbol))
            source.asked.connect(self._menu)
        self.map.narrowed.connect(self._narrow)
        self.side = ChartSidebar(settings, touch=themes.touch, themes=themes, name="heatmap.sidebar", spare=500)
        self.side.title.hide()  # the list has its own heading, with the counts
        self.side.add_category("list", "list", "Ranked list", self.ranked)
        self.note = QLabel(objectName="Muted", wordWrap=True)

        head = QHBoxLayout()
        head.setSpacing(10)
        head.addWidget(self.title)
        head.addSpacing(6)
        head.addWidget(self.kinds)
        head.addStretch()
        head.addWidget(self.to_screener)
        head.addWidget(self.to_scanner)
        bar = QWidget()
        flow = FlowLayout(bar, spacing=10)
        for w in (*self.choices.values(), self.legend):
            flow.addWidget(w)
        self.area = QWidget()
        inside = QVBoxLayout(self.area)
        inside.setContentsMargins(0, 0, 0, 0)
        inside.addWidget(self.map)
        self.overlay = StateOverlay(themes, self.area)
        body = QHBoxLayout()
        body.setSpacing(12)
        body.addWidget(self.area, 1)
        body.addWidget(self.side)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(16, 16, 16, 10)
        lay.setSpacing(10)
        lay.addLayout(head)
        lay.addWidget(bar)
        lay.addLayout(body, 1)
        lay.addWidget(self.note)

        self.timer = QTimer(self, interval=30_000)
        self.timer.timeout.connect(self.refresh)
        self._part.connect(self._arrived)
        themes.changed.connect(self._themed)
        self._offer()
        self._draw()

    # -- choices ----------------------------------------------------------------------------------
    def _restored(self) -> View:
        saved = self.settings.get("heatmap.view") if self.settings else None
        known = {k: v for k, v in saved.items() if k in View.__dataclass_fields__ and isinstance(v, str)} if isinstance(saved, dict) else {}
        return self._valid(View(**known))

    @staticmethod
    def _valid(v: View) -> View:
        """``v`` without choices its kind doesn't have, e.g. a country for coins."""
        if v.kind not in hm.KINDS:
            v.kind = "stock"
        names = group_names(v.kind)
        if v.kind != "stock" or v.show not in {s.key for s in hm.SHOWS}:
            v.show = "world"
        if v.sector not in names:
            v.sector = ""
        if v.size not in hm.SIZES:
            v.size = "cap"
        if v.colour not in hm.colours(v.kind):
            v.colour = "1d"
        if v.group not in GROUPS or (v.kind != "stock" and v.group == "country") or (v.group == "group" and not names):
            v.group = "group" if names else "none"
        return v

    def _offer(self):
        """The choices that make sense for the kind shown."""
        v, names = self.view, group_names(self.view.kind)
        what = "Sector" if v.kind == "stock" else "Kind"
        self.choices["show"].set_options({s.key: (s.label, s.group) for s in hm.SHOWS}, v.show)
        self.choices["sector"].title = what
        self.choices["sector"].set_options({"": "All sectors" if v.kind == "stock" else "All kinds", **names}, v.sector)
        self.choices["size"].set_options({**hm.SIZES, **({"cap": "Fund size"} if v.kind == "etf" else {})}, v.size)
        self.choices["colour"].set_options({k: (label, "" if k in ("1d", "1w", "1m", "3m", "6m", "ytd", "1y") else "Other")
                                            for k, label in hm.colours(v.kind).items()}, v.colour)
        self.choices["group"].set_options({k: what if k == "group" else label for k, label in GROUPS.items()
                                           if (k != "country" or v.kind == "stock") and (k != "group" or names)}, v.group)
        self.choices["show"].setVisible(v.kind == "stock")
        self.choices["sector"].setVisible(bool(names))
        self.choices["group"].setVisible(bool(names))
        self.legend.set_view(v)

    def choose(self, **changes):
        """Change what is shown: ``choose(show="index:dax", sector="technology")``."""
        before, v = self.view, self._valid(View(**{**self.view.__dict__, **changes}))
        if v == before:
            return
        self.view = v
        if self.settings:
            self.settings.set("heatmap.view", dict(v.__dict__))
        self.kind_group.button(list(hm.KINDS).index(v.kind)).setChecked(True)
        self._offer()
        if (v.kind, v.show, v.sector) != (before.kind, before.show, before.sector):
            self.heat = None
            self.error = ""
            self.map.current = None
            self._load()
        else:
            self._draw()
            self._periods()

    def _narrow(self, name: str):
        key = next((k for k, label in group_names(self.view.kind).items() if label == name), "")
        self.choose(sector=key)

    # -- loading ----------------------------------------------------------------------------------
    def showEvent(self, event):
        super().showEvent(event)
        self.timer.start()
        self.refresh()

    def hideEvent(self, event):
        super().hideEvent(event)
        self.timer.stop()

    def refresh(self):
        """New figures when the shown ones are old."""
        if not self._busy and (self.heat is None or self.clock() - self.heat.stamp >= REFRESH_SECONDS):
            self._load()

    def _load(self):
        if not self.isVisible():  # when the page is next opened
            self._token += 1
            self._busy = False
            return
        self._token += 1
        token, v = self._token, self.view
        self._busy = True
        self._asked = set()
        if self.heat is None:
            self.heat = hm.kept(v.kind, v.show, v.sector)
        self._draw()
        if self.heat and self.clock() - self.heat.stamp < REFRESH_SECONDS:
            self._busy = False
            self._periods()
            return
        run_async(lambda: hm.load(v.kind, v.show, v.sector, progress=lambda heat: self._part.emit(token, heat)),
                  lambda heat: self._loaded(token, heat), lambda err: self._failed(token, err))

    def _arrived(self, token: int, heat: hm.HeatMap):
        """Part of the figures, while the rest loads: only where there was nothing, or for the same ones."""
        if token == self._token and (not self.heat or len(heat.tiles) >= len(self.heat.tiles)):
            self.heat = heat
            self._draw()

    def _loaded(self, token: int, heat: hm.HeatMap):
        if token != self._token:
            return  # something else was chosen meanwhile
        self._busy, self.heat, self.error = False, heat, ""
        self._draw()
        self._periods()

    def _failed(self, token: int, err: str):
        if token != self._token:
            return
        self._busy, self.error = False, err
        self.status.emit("Heat map: the figures can't be loaded")
        self._draw()

    def _periods(self):
        """The change over a week and longer is loaded once it is chosen."""
        v = self.view
        if self._busy or not self.heat or v.colour not in hm.PERIODS or v.colour in self._asked:
            return
        if all(v.colour in t.figures for t in self.heat.tiles):
            return
        self._asked.add(v.colour)
        self._token += 1
        self._busy = True
        token, heat = self._token, self.heat
        self._draw()

        def failed(err: str):
            if token == self._token:
                self._busy = False
                self.status.emit(f"Heat map: the change over {hm.COLOURS[v.colour].lower()} can't be loaded")
                self._draw()

        run_async(lambda: hm.add_period(heat, v.colour, progress=lambda h: self._part.emit(token, h)),
                  lambda h: self._loaded(token, h), failed)

    # -- showing ----------------------------------------------------------------------------------
    def shown(self) -> list[hm.Tile]:
        return list(self.heat.tiles) if self.heat else []

    def symbols(self) -> list[str]:
        """Those the map shows now, the largest first."""
        return [t.symbol for t in sorted(self.shown(), key=lambda t: -(t.cap or 0))]

    def name(self) -> str:
        """What is shown, in words: "Heat map: S&P 500, Technology"."""
        v = self.view
        parts = [next(s.label for s in hm.SHOWS if s.key == v.show)] if v.kind == "stock" else [hm.KINDS[v.kind]]
        return "Heat map: " + ", ".join([*parts, *([group_names(v.kind)[v.sector]] if v.sector else [])])

    def _draw(self):
        tiles, v = self.shown(), self.view
        self.map.set_tiles(tiles, v)
        self.ranked.set_tiles(tiles, v)
        for b in (self.to_screener, self.to_scanner):
            b.setEnabled(bool(tiles))
        missing = tiles and not any(t.figures.get(v.colour) is not None for t in tiles)
        if not tiles and self.error:
            self.overlay.show_error("No figures", "Yahoo Finance can't be reached. Check the connection and try again."
                                    if v.kind != "coin" else "The coins' prices can't be reached. Check the connection and try again.", self._load)
        elif not tiles and self._busy:
            self.overlay.show_loading("Loading", "The first time takes up to half a minute.")
        elif not tiles and self.heat:
            self.overlay.show_error("Nothing to show", "There are no figures for this choice. Pick another one above.", None)
        else:
            self.overlay.clear()
        self._note(bool(missing))

    def _note(self, missing: bool):
        parts = []
        if self.heat:
            v = self.view
            if self.error:
                parts.append(f"These figures are from {datetime.fromtimestamp(self.heat.stamp):%a %d %b, %H:%M}: new ones can't be loaded.")
            elif self._busy and missing:
                parts.append("Loading the changes …")
            elif self._busy:
                parts.append("Loading new figures …")
            elif missing:
                parts.append("There are no figures for this colour now.")
            if self.heat.note:
                parts.append(self.heat.note)
            unsized = sum(not v.measure(t) for t in self.heat.tiles)
            if unsized:
                parts.append(f"{unsized} without a known size are only in the list.")
            parts.append("Prices can be delayed.")
        self.note.setText(" ".join(parts))

    def _describe(self, tile: hm.Tile):
        where = ", ".join(x for x in (group_names(self.view.kind).get(tile.group, ""), hm.COUNTRIES.get(tile.country, "")) if x)
        self.status.emit(f"{tile.name}{': ' + where if where else ''}. Double-click opens the chart, right-click the Company page")

    def _menu(self, tile: hm.Tile, at: QPoint):
        menu = self.menu_of(tile)
        menu.aboutToHide.connect(menu.deleteLater)
        menu.popup(at)

    def menu_of(self, tile: hm.Tile) -> QMenu:
        menu = QMenu(self)
        menu.addAction("Open chart", lambda: self.open_symbol.emit(tile.symbol))
        menu.addAction("Open Company page", lambda: self.open_company.emit(tile.symbol))
        name = group_names(self.view.kind).get(tile.group)
        if name and not self.view.sector:
            menu.addAction(f"Show only {name}", lambda: self.choose(sector=tile.group))
        elif self.view.sector:
            menu.addAction("Show all sectors" if self.view.kind == "stock" else "Show all kinds", lambda: self.choose(sector=""))
        return menu

    def _screen(self):
        v = self.view
        self.open_screener.emit(self.name(), self.symbols(), hm.screener_filters(v.kind, v.show, v.sector))

    def _themed(self, _theme):
        for w in (*self.choices.values(), self.legend, self.map):
            w.update()
        self.ranked.list.viewport().update()

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self.overlay.setGeometry(QRect(QPoint(0, 0), self.area.size()))
