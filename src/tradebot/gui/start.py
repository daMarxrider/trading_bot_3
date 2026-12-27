# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Start page (#440): the world's stock markets on a map, the other markets below it, and beside it the
portfolio, the world's sectors, what moved most and the watchlist. Everything on it opens the page behind it. The figures
and sentences come from :mod:`tradebot.markets`."""

from __future__ import annotations

import html
import time
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone

from PyQt6.QtCore import QEvent, QPointF, QRect, QRectF, QSize, Qt, QTimer, QUrl, pyqtSignal
from PyQt6.QtGui import QColor, QDesktopServices, QFont, QFontMetrics, QPainter, QPen, QPolygonF
from PyQt6.QtWidgets import (
    QAbstractButton,
    QBoxLayout,
    QButtonGroup,
    QFrame,
    QHBoxLayout,
    QLabel,
    QScrollArea,
    QSizePolicy,
    QToolButton,
    QVBoxLayout,
    QWidget,
)

from tradebot import company as co, economic, fundamentals, heatmap as hm, markets as mk, news, portfolio_snapshot
from tradebot.gui.common import card, last_and_change, run_async, signed_html, tooltip
from tradebot.gui.springs import SegmentKnob
from tradebot.gui.theme import ThemeManager, qcolor

REFRESH_MS = 2 * 60 * 1000  #: while the page is on screen
SLOW_SECONDS = 15 * 60  #: how often dates, headlines and the portfolio are asked for again
NARROW = 880  #: below this width the side column goes under the map
WATCHED = 5
DATES = 4
DAYS = 14  #: how far ahead dates are listed
HEADLINES = 4
LEFT, RIGHT = (int(Qt.AlignmentFlag.AlignVCenter | side) for side in (Qt.AlignmentFlag.AlignLeft, Qt.AlignmentFlag.AlignRight))


def _bold(font: QFont) -> QFont:
    font = QFont(font)
    font.setWeight(QFont.Weight.DemiBold)
    return font


def _triangle(p: QPainter, x: float, y: float, up: bool, colour: QColor):
    """The up or down mark, 9 by 7 pixels, its middle at ``y``."""
    a, b = (y + 3.5, y - 3.5) if up else (y - 3.5, y + 3.5)
    p.save()
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.setPen(Qt.PenStyle.NoPen)
    p.setBrush(colour)
    p.drawPolygon(QPolygonF([QPointF(x, a), QPointF(x + 9, a), QPointF(x + 4.5, b)]))
    p.restore()


class Drawn(QAbstractButton):
    """A button its subclass draws: a click, Enter or Space opens what is behind it."""

    def __init__(self, themes: ThemeManager, parent: QWidget | None = None):
        super().__init__(parent)
        self.themes = themes
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        self.setAttribute(Qt.WidgetAttribute.WA_Hover)
        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)

    def keyPressEvent(self, event):
        if event.key() in (Qt.Key.Key_Return, Qt.Key.Key_Enter):
            self.click()
        else:
            super().keyPressEvent(event)

    def draw_focus(self, p: QPainter):
        if self.hasFocus():
            p.setBrush(Qt.BrushStyle.NoBrush)
            p.setPen(QPen(qcolor(self.themes.current.accent), 2))
            p.drawRect(self.rect().adjusted(1, 1, -1, -1))


class QuoteButton(Drawn):
    """A market with its price and change."""

    def __init__(self, themes: ThemeManager, quote: mk.Quote, parent: QWidget | None = None):
        super().__init__(themes, parent)
        self.set_quote(quote)

    def set_quote(self, quote: mk.Quote):
        self.quote = quote
        text = mk.change_text(quote)
        self.setAccessibleName(f"{quote.name} {mk.price_text(quote)}, {text}")
        day = f", {quote.day:%A, %d %B}" if quote.day else ""
        self.setToolTip(tooltip(f"{quote.name}: {mk.price_text(quote)}, {text}{day}"))
        self.updateGeometry()
        self.update()

    def colour(self) -> QColor:
        t, c = self.themes.current, self.quote.change
        return qcolor(t.up if c and c > 0 else t.down if c and c < 0 else t.muted)

    def draw_change(self, p: QPainter, box: QRectF, align: int):
        """The change with its triangle in ``box``, at its left or right end."""
        text, moved = mk.change_text(self.quote), mk.change_text(self.quote)[0] in "+-"
        width = p.fontMetrics().horizontalAdvance(text) + (13 if moved else 0)
        x = box.left() if align == LEFT else box.right() - width
        colour = self.colour() if moved else qcolor(self.themes.current.muted)
        if moved:
            _triangle(p, x, box.center().y() + 0.5, text[0] == "+", colour)
        p.setPen(colour)
        p.drawText(QRectF(x + (13 if moved else 0), box.top(), width + 2, box.height()), LEFT, text)

    def draw_line(self, p: QPainter, box: QRectF):
        points = self.quote.points
        if len(points) < 2:
            return
        lo, hi = min(points), max(points)
        step, height = box.width() / (len(points) - 1), box.height() / ((hi - lo) or 1)
        pen = QPen(qcolor(self.themes.current.text), 1.3)
        colour = pen.color()
        colour.setAlphaF(0.75)
        pen.setColor(colour)
        p.save()
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setPen(pen)
        p.drawPolyline(QPolygonF([QPointF(box.left() + i * step, box.bottom() - (v - lo) * height) for i, v in enumerate(points)]))
        p.restore()


class QuoteRow(QuoteButton):
    """Name, small chart, price and change on one line."""

    def sizeHint(self) -> QSize:
        return QSize(260, max(32, self.fontMetrics().height() + 14))

    minimumSizeHint = sizeHint

    def paintEvent(self, _event):
        t, p = self.themes.current, QPainter(self)
        w, h, fm = self.width(), self.height(), self.fontMetrics()
        if self.underMouse():
            p.fillRect(self.rect(), qcolor(t.selection))
        change = max(66, fm.horizontalAdvance("+00.0%") + 26)
        price = max(66, fm.horizontalAdvance(mk.price_text(self.quote)) + 8)
        chart = 54 if w > 300 and self.quote.points else 0
        room = w - change - price - (chart + 16 if chart else 8)
        p.setPen(qcolor(t.text))
        p.drawText(QRectF(4, 0, room - 4, h), LEFT, fm.elidedText(self.quote.name, Qt.TextElideMode.ElideRight, int(room - 4)))
        if chart:
            self.draw_line(p, QRectF(room + 8, h * 0.28, chart, h * 0.44))
            p.setPen(qcolor(t.text))
        p.drawText(QRectF(w - change - price, 0, price, h), RIGHT, mk.price_text(self.quote))
        self.draw_change(p, QRectF(w - change, 0, change - 4, h), RIGHT)
        p.setPen(qcolor(t.panel_border))
        p.drawLine(0, h - 1, w, h - 1)
        self.draw_focus(p)


class QuoteTile(QuoteButton):
    """A market of the row under the map: name, price and change, and the chart of the last weeks."""

    def sizeHint(self) -> QSize:
        fm = QFontMetrics(_bold(self.font()))
        width = fm.horizontalAdvance(mk.price_text(self.quote)) + fm.horizontalAdvance(mk.change_text(self.quote)) + 34
        return QSize(max(width, fm.horizontalAdvance(self.quote.name) + 8), 2 * fm.height() + 46)

    minimumSizeHint = sizeHint

    def paintEvent(self, _event):
        t, p = self.themes.current, QPainter(self)
        w, line = self.width(), self.fontMetrics().height()
        if self.underMouse():
            p.fillRect(self.rect(), qcolor(t.selection))
        p.setPen(qcolor(t.muted))
        p.drawText(QRectF(4, 2, w - 8, line), LEFT, self.fontMetrics().elidedText(self.quote.name, Qt.TextElideMode.ElideRight, w - 8))
        self.draw_change(p, QRectF(4, line + 5, w - 8, line), RIGHT)
        p.setPen(qcolor(t.text))
        p.setFont(_bold(self.font()))
        p.drawText(QRectF(4, line + 5, w - 8, line), LEFT, mk.price_text(self.quote))
        self.draw_line(p, QRectF(5, 2 * line + 12, w - 10, self.height() - 2 * line - 18))
        self.draw_focus(p)


class MarketTag(QuoteButton):
    """A stock market on the map: name and change, and a dot that is filled while the exchange is open."""

    def __init__(self, themes: ThemeManager, place: mk.Place, quote: mk.Quote, parent: QWidget):
        self.place, self.trading = place, False
        super().__init__(themes, quote, parent)

    def set_quote(self, quote: mk.Quote, now: float | None = None):
        super().set_quote(quote)
        self.trading = quote.open_at(time.time() if now is None else now)
        state = f"{self.place.city} is open until {datetime.fromtimestamp(quote.closes):%H:%M}" if self.trading else f"{self.place.city} is closed"
        self.setAccessibleName(f"{self.accessibleName()}. {state}")
        self.setToolTip(f"{self.toolTip()}<br>{html.escape(state)}")

    def fill(self) -> QColor:
        """A field's colour, solid over the map's dots: a glass theme's is see-through."""
        top, below = qcolor(self.themes.current.input_bg), qcolor(self.themes.current.bg)
        a = top.alphaF()
        return QColor(*(round(a * x + (1 - a) * y) for x, y in zip(top.getRgb()[:3], below.getRgb()[:3])))

    def sizeHint(self) -> QSize:
        fm = self.fontMetrics()
        return QSize(max(fm.horizontalAdvance(self.quote.name) + 28, fm.horizontalAdvance(mk.change_text(self.quote)) + 27), 2 * fm.height() + 8)

    def paintEvent(self, _event):
        t, p = self.themes.current, QPainter(self)
        w, line = self.width(), self.fontMetrics().height()
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setBrush(self.fill())
        p.setPen(QPen(qcolor(t.accent if self.underMouse() or self.hasFocus() else t.panel_border), 1))
        p.drawRoundedRect(QRectF(self.rect()).adjusted(0.5, 0.5, -0.5, -0.5), t.radius_sm or 4, t.radius_sm or 4)
        ok = qcolor(t.text if self.trading else t.muted)
        p.setPen(QPen(ok, 1.2))
        p.setBrush(ok if self.trading else Qt.BrushStyle.NoBrush)
        p.drawEllipse(QPointF(w - 10, 4 + line / 2), 2.8, 2.8)
        p.setPen(qcolor(t.text))
        p.drawText(QRectF(7, 3, w - 14, line), LEFT, self.quote.name)
        self.draw_change(p, QRectF(7, 4 + line, w - 14, line), LEFT)


def spread(boxes: list[QRectF], width: float, height: float, gap: float = 4) -> list[QRectF]:
    """``boxes`` pushed apart until none overlaps another, inside ``width`` by ``height``, each as near to its
    place as that allows."""
    out = [QRectF(b) for b in boxes]

    def inside(b: QRectF):
        b.moveLeft(max(0.0, min(b.left(), width - b.width())))
        b.moveTop(max(0.0, min(b.top(), height - b.height())))

    for b in out:
        inside(b)
    for _ in range(200):
        moved = False
        for i, a in enumerate(out):
            for b in out[i + 1:]:
                dx = min(a.right(), b.right()) - max(a.left(), b.left()) + gap
                dy = min(a.bottom(), b.bottom()) - max(a.top(), b.top()) + gap
                if dx <= 0 or dy <= 0:
                    continue
                moved = True
                if dx < dy:
                    d = (dx / 2 + 0.5) * (1 if a.center().x() <= b.center().x() else -1)
                    a.translate(-d, 0)
                    b.translate(d, 0)
                else:
                    d = (dy / 2 + 0.5) * (1 if a.center().y() <= b.center().y() else -1)
                    a.translate(0, -d)
                    b.translate(0, d)
                inside(a)
                inside(b)
        if not moved:
            break
    return out


class WorldMap(QWidget):
    """The world in dots with a :class:`MarketTag` where each stock market is."""

    opened = pyqtSignal(str)
    NORTH, SOUTH, WEST, EAST = 77.0, -48.0, -169.0, 180.0

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes = themes
        self.tags: dict[str, MarketTag] = {}
        self._dots = mk.land()
        policy = QSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Preferred)
        policy.setHeightForWidth(True)
        self.setSizePolicy(policy)
        self.setMinimumWidth(420)

    def hasHeightForWidth(self) -> bool:
        return True

    def heightForWidth(self, width: int) -> int:
        return int(width * 0.41)

    def sizeHint(self) -> QSize:
        return QSize(800, self.heightForWidth(800))

    def minimumSizeHint(self) -> QSize:
        return QSize(420, self.heightForWidth(420))

    def _at(self, lon: float, lat: float) -> QPointF:
        return QPointF((lon - self.WEST) / (self.EAST - self.WEST) * self.width(),
                       (self.NORTH - lat) / (self.NORTH - self.SOUTH) * self.height())

    def show_quotes(self, places: list[tuple[mk.Place, mk.Quote]]):
        for place, quote in places:
            tag = self.tags.get(place.symbol)
            if tag:
                tag.set_quote(quote)
            else:
                tag = self.tags[place.symbol] = MarketTag(self.themes, place, quote, self)
                tag.clicked.connect(lambda _, s=place.symbol: self.opened.emit(s))
                tag.show()
        self._place()

    def _place(self):
        tags = list(self.tags.values())
        wanted = []
        for tag in tags:
            size, at = tag.sizeHint(), self._at(*tag.place.at)
            wanted.append(QRectF(at.x() - size.width() / 2, at.y() - size.height() / 2, size.width(), size.height()))
        for tag, box in zip(tags, spread(wanted, self.width(), self.height())):
            tag.setGeometry(box.toRect())

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._place()

    def changeEvent(self, event):
        super().changeEvent(event)
        if event.type() in (QEvent.Type.FontChange, QEvent.Type.StyleChange):
            self._place()

    def paintEvent(self, _event):
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        colour = qcolor(self.themes.current.muted)
        colour.setAlphaF(0.32)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(colour)
        r = self.width() / (self.EAST - self.WEST) * mk.LAND_STEP * 0.3
        for lon, lat in self._dots:
            p.drawEllipse(self._at(lon, lat), r, r)


class SectorTile(QuoteButton):
    def set_quote(self, quote: mk.Quote):
        super().set_quote(quote)
        self.setAccessibleName(f"{quote.name}, {mk.change_text(quote)}")
        self.setToolTip(tooltip(f"{quote.name}: {mk.change_text(quote)}. Opens its companies on the Heat map page"))

    def paintEvent(self, _event):
        t, p = self.themes.current, QPainter(self)
        line, w = self.fontMetrics().height(), self.width()
        change = self.quote.change or 0.0
        fill = qcolor(t.up if change > 0 else t.down if change < 0 else t.muted)
        fill.setAlphaF(0.10 + 0.26 * min(abs(change) / 0.02, 1))
        p.fillRect(self.rect(), fill)
        p.setPen(qcolor(t.text))
        p.drawText(QRectF(6, 3, w - 8, line), LEFT, self.fontMetrics().elidedText(self.quote.name, Qt.TextElideMode.ElideRight, w - 8))
        if self.fontMetrics().horizontalAdvance(mk.change_text(self.quote)) + 19 <= w:
            self.draw_change(p, QRectF(6, 4 + line, w - 8, line), LEFT)
        self.draw_focus(p)


def tile_rows(shares: list[float], width: float, height: float, lowest: float, gap: float = 2) -> list[QRectF]:
    """Fields for ``shares`` (largest first) in rows, as large as their share as far as every row is at least
    ``lowest`` high."""
    n = len(shares)
    rows = [shares[:2], shares[2:5], shares[5:8], shares[8:]] if n > 6 else [shares[: n // 2 or 1], shares[n // 2 or 1:]]
    rows = [r for r in rows if r]
    total = sum(shares)
    heights = [max(height * sum(r) / total, lowest) for r in rows]
    spare = sum(heights) - height
    heights[0] = max(heights[0] - spare, lowest)
    boxes, y = [], 0.0
    for r, h in zip(rows, heights):
        x = 0.0
        for share in r:
            w = width * share / sum(r)
            boxes.append(QRectF(x, y, max(w - gap, 1), h - gap))
            x += w
        y += h
    return boxes


class SectorMap(QWidget):
    """The world's sectors, each as large as its companies' market value and coloured by its change."""

    opened = pyqtSignal(str)

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes = themes
        self.sectors: list[hm.Sector] = []
        self.tiles: dict[str, SectorTile] = {}
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Fixed)

    def sizeHint(self) -> QSize:
        return QSize(300, 5 * self._lowest())

    def _lowest(self) -> int:
        return 2 * self.fontMetrics().height() + 9

    def show_sectors(self, sectors: list[hm.Sector]):
        for s in sectors:
            quote = mk.Quote(s.key, s.label, s.cap, s.change)
            if s.key in self.tiles:
                self.tiles[s.key].set_quote(quote)
            else:
                tile = self.tiles[s.key] = SectorTile(self.themes, quote, self)
                tile.clicked.connect(lambda _, key=s.key: self.opened.emit(key))
                tile.show()
        self.sectors = sorted(sectors, key=lambda s: -s.cap)  # once each has its tile: showing one can lay the map out
        self._place()

    def _place(self):
        # the small ones about even, so that each has room for its name
        shares = [s.cap for s in self.sectors]
        if len(shares) > 8:
            mean = sum(shares[8:]) / len(shares[8:])
            shares[8:] = [(v + 2 * mean) / 3 for v in shares[8:]]
        if shares:
            for s, box in zip(self.sectors, tile_rows(shares, self.width(), self.height(), self._lowest())):
                left, top = round(box.left()), round(box.top())
                self.tiles[s.key].setGeometry(QRect(left, top, round(box.right()) - left, round(box.bottom()) - top))

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._place()

    def changeEvent(self, event):
        super().changeEvent(event)
        if event.type() in (QEvent.Type.FontChange, QEvent.Type.StyleChange):
            self.updateGeometry()
            self._place()


class TextRow(Drawn):
    """A line that opens something: an optional muted text in front, then the words."""

    LEAD = 84

    def __init__(self, themes: ThemeManager, text: str, lead: str = "", tip: str = ""):
        super().__init__(themes)
        self.lead, self.words = lead, text
        self.setAccessibleName(f"{lead} {text}".strip())
        self.setToolTip(tooltip(tip or text))

    def sizeHint(self) -> QSize:
        return QSize(200, max(32, self.fontMetrics().height() + 14))

    minimumSizeHint = sizeHint

    def paintEvent(self, _event):
        t, p = self.themes.current, QPainter(self)
        w, h, fm = self.width(), self.height(), self.fontMetrics()
        if self.underMouse():
            p.fillRect(self.rect(), qcolor(t.selection))
        x = 4
        if self.lead:
            p.setPen(qcolor(t.muted))
            p.drawText(QRectF(x, 0, self.LEAD, h), LEFT, self.lead)
            x += max(self.LEAD, fm.horizontalAdvance(self.lead) + 12)
        p.setPen(qcolor(t.text))
        p.drawText(QRectF(x, 0, w - x - 4, h), LEFT, fm.elidedText(self.words, Qt.TextElideMode.ElideRight, w - x - 4))
        p.setPen(qcolor(t.panel_border))
        p.drawLine(0, h - 1, w, h - 1)
        self.draw_focus(p)


class Section(QWidget):
    """A heading, a link to the page behind it, and its rows. Hidden while it has none."""

    def __init__(self, title: str, link: str = "", tip: str = ""):
        super().__init__()
        head = QHBoxLayout()
        head.setSpacing(8)
        head.addWidget(QLabel(f"<b>{html.escape(title)}</b>"))
        head.addStretch()
        self.head = head
        self.link = QToolButton(objectName="Link", text=link, toolTip=tip)
        self.link.setAccessibleName(f"{title}: {link}")
        self.link.setVisible(bool(link))
        head.addWidget(self.link)
        self.rows = QVBoxLayout()
        self.rows.setSpacing(0)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(4)
        lay.addLayout(head)
        lay.addLayout(self.rows)
        self.hide()

    def fill(self, widgets: list[QWidget]):
        while self.rows.count():
            w = self.rows.takeAt(0).widget()
            w.hide()
            w.deleteLater()
        for w in widgets:
            self.rows.addWidget(w)
        self.setVisible(bool(widgets))

    def widgets(self) -> list[QWidget]:
        return [self.rows.itemAt(i).widget() for i in range(self.rows.count())]


@dataclass(frozen=True)
class Coming:
    when: str
    text: str
    order: float
    tip: str = ""


def coming_up(events: list[economic.EconEvent], results: dict[str, fundamentals.Snapshot], now: datetime) -> list[Coming]:
    """The next economic dates and the results of the companies in ``results``, over :data:`DAYS`, earliest first."""
    found = []
    for e in events:
        if e.time >= now:
            local = e.time.astimezone()
            place = f" ({e.country})" if e.country else ""
            found.append(Coming(f"{local:%a %d %b}", f"{e.title}{place}, {local:%H:%M}", e.time.timestamp()))
    today = now.astimezone().date()
    for symbol, snapshot in results.items():
        day = snapshot.next_earnings(today)
        if day and (day - today).days <= DAYS:
            at = datetime(day.year, day.month, day.day).astimezone().timestamp()
            found.append(Coming(f"{day:%a %d %b}", f"{snapshot.fundamentals.name or symbol}: results", at))
    return sorted(found, key=lambda c: c.order)


class StartPage(QWidget):
    status = pyqtSignal(str)
    open_symbol = pyqtSignal(str)  #: chart it
    open_company = pyqtSignal(str)
    open_page = pyqtSignal(str)  #: a page of the sidebar, by its name
    open_sector = pyqtSignal(str)  #: a sector of :data:`tradebot.heatmap.SECTORS`; "" for all

    KINDS = (("stocks", "Stocks"), ("funds", "ETFs"), ("coins", "Coins"))

    def __init__(self, engine, themes: ThemeManager, watched: Callable[[], list[str]] = list,
                 clock: Callable[[], datetime] = lambda: datetime.now(timezone.utc)):
        super().__init__()
        self.engine, self.themes, self.watched, self.clock = engine, themes, watched, clock
        self.overview = mk.Overview()
        self._busy = False
        self._slow = 0.0

        self.title = QLabel(objectName="Title", wordWrap=True)
        self.hours = QLabel(objectName="Muted", wordWrap=True)
        self.world = WorldMap(themes)
        self.world.opened.connect(self.open_symbol)
        self.strip = QHBoxLayout()
        self.strip.setSpacing(12)
        self.tiles: dict[str, QuoteTile] = {}
        self.dates = Section("Coming up", "Calendar", "All dates, with what was expected")
        self.dates.link.clicked.connect(lambda: self.open_page.emit("Calendar"))
        self.headlines = Section("Headlines", "News", "All headlines, for your symbols and the markets")
        self.headlines.link.clicked.connect(lambda: self.open_page.emit("News"))

        self.value = QLabel(textFormat=Qt.TextFormat.RichText, wordWrap=True)
        self.portfolio = Section("Your portfolio", "Portfolio")
        self.portfolio.link.clicked.connect(lambda: self.open_page.emit("Portfolio"))
        self.sectors = SectorMap(themes)
        self.sectors.opened.connect(self.open_sector)
        self.sector_box = Section("World sectors", "Heat map", "The companies behind them")
        self.sector_box.link.clicked.connect(lambda: self.open_sector.emit(""))
        self.moved = Section("Moved most", " ")
        self.moved.link.hide()
        self.kinds = QFrame(objectName="Segmented")
        row = QHBoxLayout(self.kinds)
        row.setContentsMargins(0, 0, 0, 0)
        row.setSpacing(0)
        self.kind_group = QButtonGroup(self.kinds)
        for i, (_, label) in enumerate(self.KINDS):
            b = QToolButton(text=label, checkable=True, checked=i == 0)
            b.setAccessibleName(f"Moved most: {label}")
            self.kind_group.addButton(b, i)
            row.addWidget(b)
        SegmentKnob(self.kinds, self.kind_group)
        self.kind_group.idClicked.connect(self._show_movers)
        self.moved.head.addWidget(self.kinds)
        self.watchlist = Section("Watchlist")
        self.note = QLabel(objectName="Muted", wordWrap=True)

        head = QVBoxLayout()
        head.setSpacing(2)
        head.addWidget(self.title)
        head.addWidget(self.hours)
        map_card = card(self.world)
        map_card.layout().setSpacing(12)
        map_card.layout().addLayout(self.strip)
        below = QHBoxLayout()
        below.setSpacing(28)
        for section in (self.dates, self.headlines):
            below.addWidget(section, 1, Qt.AlignmentFlag.AlignTop)
        self.below = QFrame(objectName="Card")
        self.below.setLayout(below)
        below.setContentsMargins(14, 12, 14, 12)
        self.below.hide()
        main = QVBoxLayout()
        main.setSpacing(12)
        main.addWidget(map_card)
        main.addWidget(self.below)
        main.addWidget(self.note)
        main.addStretch()
        side = card(self.portfolio, self.sector_box, self.moved, self.watchlist)
        side.layout().setSpacing(18)
        side.layout().addStretch()
        self.side = side

        body = QWidget(objectName="StartBody")
        body.setStyleSheet("QWidget#StartBody { background: transparent; }")
        self.columns = QBoxLayout(QBoxLayout.Direction.LeftToRight, body)
        self.columns.setContentsMargins(0, 0, 0, 0)
        self.columns.setSpacing(12)
        self.columns.addLayout(main, 5)
        self.columns.addWidget(side, 2)
        self.scroll = QScrollArea(widgetResizable=True, frameShape=QFrame.Shape.NoFrame)
        self.scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.scroll.setStyleSheet("QScrollArea { background: transparent; }")
        self.scroll.viewport().setAutoFillBackground(False)
        self.scroll.setWidget(body)
        body.setAutoFillBackground(False)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(16, 16, 16, 16)
        lay.setSpacing(12)
        lay.addLayout(head)
        lay.addWidget(self.scroll, 1)

        self.timer = QTimer(self, interval=REFRESH_MS)
        self.timer.timeout.connect(self.refresh)
        themes.changed.connect(self._themed)
        self._portfolio: tuple[portfolio_snapshot.Snapshot, float | None] | None = None
        self._show_sectors(hm.kept_sectors())
        kept = mk.stored()
        if kept:
            self._show(kept)
        else:
            self.title.setText("The markets")
            self.hours.setText("Asking for the latest prices …")

    # -- loading ----------------------------------------------------------------------------------
    def showEvent(self, event):
        super().showEvent(event)
        self.timer.start()
        self.refresh()

    def hideEvent(self, event):
        super().hideEvent(event)
        self.timer.stop()

    def refresh(self):
        """New prices when the shown ones are older than the timer's step; the slow parts less often."""
        if not self._busy and time.time() - self.overview.fetched >= REFRESH_MS / 1000 - 5:
            self._busy = True
            run_async(mk.load, self._loaded, lambda error: self._loaded(mk.Overview(error=error)))
            self._load_own()
        if time.time() - self._slow >= SLOW_SECONDS:
            self._slow = time.time()
            now = self.clock()
            own = list(dict.fromkeys([*self.watched()[:12], *self._held()]))
            stocks = [s for s in own if fundamentals.supported(s)][:20]
            run_async(lambda: coming_up(economic.load(now, now + timedelta(days=DAYS), min_impact="medium"),
                                        fundamentals.load_many(stocks), now), self._show_dates, lambda _: None)
            run_async(hm.sectors, self._show_sectors, lambda _: None)
            run_async(lambda: news.fetch_news_report(own[:12], 20)[0], self._show_news, lambda _: None)

    def _held(self) -> list[str]:
        return list(self._values(self._portfolio[0])) if self._portfolio else []

    @staticmethod
    def _values(kept: portfolio_snapshot.Snapshot) -> dict[str, float]:
        """What each held symbol is worth; one held at two brokers is added up."""
        values: dict[str, float] = {}
        for h in kept.pf.holdings:
            symbol = f"{h.symbol}/USDT" if h.asset_class.value == "crypto" else h.symbol
            values[symbol] = values.get(symbol, 0.0) + h.value
        return values

    def _load_own(self):
        """The watchlist's quotes and the kept portfolio with its change on the day."""
        watched = self.watched()[:WATCHED]

        def work():
            kept = portfolio_snapshot.load()
            values = self._values(kept) if kept else {}
            quotes = self._quotes(list(dict.fromkeys([*watched, *values])))
            change = mk.day_change(values, quotes, kept.pf.total_value) if kept else None
            return [quotes[s] for s in watched if s in quotes], (kept, change) if kept else None

        run_async(work, self._show_own, lambda _: None)

    def _quotes(self, symbols: list[str]) -> dict[str, mk.Quote]:
        """Stocks and funds from Yahoo's list; coins from their exchange, as everywhere in the app."""
        on_exchange = [s for s in symbols if "/" in s or ":" in s]
        try:
            quotes = mk.fetch_quotes({s: s for s in symbols if s not in on_exchange})
        except Exception:  # offline: what the exchange says still counts
            quotes = {}
        for s in on_exchange if self.engine is not None else []:
            try:
                df = self.engine.get_ohlc(s, "1d", bars=mk.SPARK_POINTS)
                price, change = last_and_change(df)
                quotes[s] = mk.Quote(s, s, price, change, points=tuple(df["close"].tail(mk.SPARK_POINTS)))
            except Exception:  # an exchange that is down or doesn't list it
                continue
        return quotes

    # -- showing ----------------------------------------------------------------------------------
    def _loaded(self, o: mk.Overview):
        self._busy = False
        if not o.quotes:
            if not self.overview.quotes:
                self.title.setText("No prices yet")
                self.hours.setText("Yahoo Finance can't be reached. The page tries again every two minutes.")
            return
        self._show(o)

    def _show(self, o: mk.Overview):
        self.overview = o
        self.title.setText(mk.headline(o))
        self.hours.setText(mk.hours(o))
        self.world.show_quotes(o.places())
        for symbol in mk.OTHERS:
            if symbol not in o.quotes:
                continue
            if symbol in self.tiles:
                self.tiles[symbol].set_quote(o.quotes[symbol])
            else:
                tile = self.tiles[symbol] = QuoteTile(self.themes, o.quotes[symbol])
                tile.clicked.connect(lambda _, s=symbol: self.open_symbol.emit(mk.CHARTED.get(s, s)))
                self.strip.addWidget(tile, 1)
        self._fit()
        self._show_movers()
        self._note()

    def _note(self):
        o = self.overview
        old = f"These figures are from {datetime.fromtimestamp(o.fetched):%a %d %b, %H:%M}: new ones can't be loaded. " if o.error else ""
        self.note.setText(f"{old}Yahoo Finance and Binance. Prices can be delayed.")

    def _show_movers(self, _id: int = 0):
        for i, (key, _) in enumerate(self.KINDS):
            self.kind_group.button(i).setEnabled(bool(self.overview.movers.get(key)))
        if not self.kind_group.checkedButton().isEnabled():
            first = next((b for b in self.kind_group.buttons() if b.isEnabled()), None)
            if first:
                first.setChecked(True)
        key = self.KINDS[self.kind_group.checkedId()][0]
        self.moved.fill([self._row(q, self.open_company) for q in self.overview.movers.get(key, [])])

    def _row(self, q: mk.Quote, opened) -> QuoteRow:
        row = QuoteRow(self.themes, q)
        row.clicked.connect(lambda _: opened.emit(q.symbol))
        return row

    def _show_sectors(self, sectors: list[hm.Sector]):
        if sectors and not self.sector_box.widgets():
            self.sector_box.fill([self.sectors])
        self.sectors.show_sectors(sectors)

    def _show_own(self, own):
        quotes, self._portfolio = own
        self.watchlist.fill([self._row(q, self.open_symbol) for q in quotes])
        self._show_portfolio()

    def _show_portfolio(self):
        if not self._portfolio:
            self.portfolio.hide()
            return
        kept, change = self._portfolio
        t, total = self.themes.current, kept.pf.total_value
        symbol = co.sign(kept.pf.currency)
        amount = f"{symbol}{total:,.0f}" if symbol else f"{total:,.0f} {kept.pf.currency}"
        text = f"<span style='font-size:22px; font-weight:600'>{amount}</span>"
        if change is not None and total - change:
            text += f"&nbsp;&nbsp;{signed_html(round(change / (total - change) * 100, 2), t, '%')}"
        self.value.setText(text)
        self.value.setToolTip(tooltip(f"As the Portfolio page last loaded it, {kept.saved:%a %d %b, %H:%M}. The change is "
                                      "that of the prices on their last trading day, without exchange rates."))
        if not self.portfolio.widgets():
            self.portfolio.rows.addWidget(self.value)
        self.portfolio.show()

    def _show_dates(self, dates: list[Coming]):
        rows = []
        for d in dates[:DATES]:
            row = TextRow(self.themes, d.text, d.when, d.tip)
            row.clicked.connect(lambda _: self.open_page.emit("Calendar"))
            rows.append(row)
        self.dates.fill(rows)
        self._below()

    def _show_news(self, items: list[news.NewsItem]):
        rows = []
        for n in items[:HEADLINES]:
            row = TextRow(self.themes, n.title, tip=f"{n.title} ({n.publisher})")
            row.clicked.connect(lambda _, url=n.url: QDesktopServices.openUrl(QUrl(url)))
            rows.append(row)
        self.headlines.fill(rows)
        self._below()

    def _below(self):
        self.below.setVisible(bool(self.dates.widgets() or self.headlines.widgets()))

    # -- layout -----------------------------------------------------------------------------------
    def resizeEvent(self, event):
        super().resizeEvent(event)
        narrow = self.width() < NARROW
        self.columns.setDirection(QBoxLayout.Direction.TopToBottom if narrow else QBoxLayout.Direction.LeftToRight)
        self._fit()

    def _fit(self):
        """As many markets under the map as have room."""
        side = 0 if self.width() < NARROW else self.width() * 2 / 7
        room = self.width() - 32 - side - 44
        for tile in self.tiles.values():
            room -= tile.sizeHint().width() + self.strip.spacing()
            tile.setVisible(room >= -self.strip.spacing())

    def _themed(self, _theme):
        self._show_portfolio()
        self._fit()
        self.update()
