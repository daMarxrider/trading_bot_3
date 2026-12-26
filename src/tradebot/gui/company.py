# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Company page (#435): one company, fund or coin. The money flow at the top, below it six
questions with their answers; a question opens for its details. The figures and wording come from
:mod:`tradebot.company`."""

from __future__ import annotations

import html
import time
from collections.abc import Callable
from datetime import datetime

from PyQt6.QtCore import QEvent, QPointF, QRectF, QSize, Qt, pyqtSignal
from PyQt6.QtGui import QColor, QFont, QFontMetrics, QPainter, QPainterPath, QPen
from PyQt6.QtWidgets import (
    QButtonGroup,
    QFrame,
    QGridLayout,
    QHBoxLayout,
    QLabel,
    QPushButton,
    QScrollArea,
    QSizePolicy,
    QStackedWidget,
    QToolButton,
    QToolTip,
    QVBoxLayout,
    QWidget,
)

from tradebot import alerts, company as co
from tradebot.gui import dialogs
from tradebot.gui.common import EmptyState, last_and_change, run_async, tooltip, up_down_mark
from tradebot.gui.icons import pixmap
from tradebot.gui.springs import SegmentKnob
from tradebot.gui.theme import ThemeManager, qcolor

WRAP = int(Qt.TextFlag.TextWordWrap)
LEFT, RIGHT, CENTRE = (int(Qt.AlignmentFlag.AlignVCenter | side) for side in
                       (Qt.AlignmentFlag.AlignLeft, Qt.AlignmentFlag.AlignRight, Qt.AlignmentFlag.AlignHCenter))


def _bold(font: QFont) -> QFont:
    font = QFont(font)
    font.setWeight(QFont.Weight.DemiBold)
    return font


class FlowChart(QWidget):
    """A :class:`~tradebot.company.Flow` from left to right: bars as tall as the money, ribbons
    between them, each bar's name and amount beside it. Pointing at a bar traces what it touches."""

    BAR, GAP, PAD = 9.0, 12.0, 8.0

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes = themes
        self.flow: co.Flow | None = None
        self.text: Callable[[co.Node], str] = lambda n: ""
        self.tip: Callable[[co.Node], str] = lambda n: n.label
        self.bars: dict[str, QRectF] = {}
        self.labels: dict[str, QRectF] = {}
        self.ribbons: list[tuple[QPainterPath, str, str]] = []
        self.hot: str | None = None
        self.setMouseTracking(True)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Fixed)
        themes.changed.connect(lambda _: self._layout())

    def set_flow(self, flow: co.Flow | None, text: Callable[[co.Node], str], tip: Callable[[co.Node], str]):
        self.flow, self.text, self.tip, self.hot = flow, text, tip, None
        self.setAccessibleDescription(". ".join(f"{n.label}: {text(n)}" for n in flow.nodes) if flow else "")
        self._layout()

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._layout()

    def changeEvent(self, event):
        super().changeEvent(event)
        if event.type() in (QEvent.Type.FontChange, QEvent.Type.StyleChange):
            self._layout()

    def _layout(self):
        self.bars, self.labels, self.ribbons = {}, {}, []
        if not self.flow or not self.flow.nodes:
            self.update()
            return
        nodes, columns = self.flow.nodes, max(n.column for n in self.flow.nodes) + 1
        step = self.width() / columns
        room = max(step - self.BAR - 2 * self.PAD, 40.0)
        fm, bold = QFontMetrics(self.font()), QFontMetrics(_bold(self.font()))

        def tall(n: co.Node) -> float:
            box = bold.boundingRect(0, 0, int(room), 1000, WRAP, n.label)
            return box.height() + fm.height() + 2.0

        least = {n.id: tall(n) for n in nodes}
        by_column = [[n for n in nodes if n.column == c] for c in range(columns)]
        need = max(sum(least[n.id] + self.GAP for n in col) for col in by_column)
        whole = max(n.value for n in nodes)
        height = max(need + (90 if columns > 3 else 40), 400 if columns > 3 else 0)
        if self.height() != int(height):
            self.setFixedHeight(int(height))

        def used(col, scale: float) -> float:
            return sum(max(n.value * scale, least[n.id]) + self.GAP for n in col) - self.GAP

        lo, hi = 0.0, height / whole  # the largest scale at which every column fits
        for _ in range(40):
            mid = (lo + hi) / 2
            lo, hi = (mid, hi) if all(used(col, mid) <= height for col in by_column) else (lo, mid)
        for c, col in enumerate(by_column):
            y = 0.0
            for n in col:
                h = max(n.value * lo, 1.5)
                slot = max(h, least[n.id])
                self.bars[n.id] = QRectF(c * step, y, self.BAR, h)
                self.labels[n.id] = QRectF(c * step + self.BAR + self.PAD, y, room, min(slot, max(h, least[n.id])))
                y += slot + self.GAP
        out = {i: r.top() for i, r in self.bars.items()}
        into = dict(out)
        for a, b, value in self.flow.links:
            x1, x2, v = self.bars[a].right(), self.bars[b].left(), value * lo
            y1, y2, mid = out[a], into[b], (self.bars[a].right() + self.bars[b].left()) / 2
            path = QPainterPath(QPointF(x1, y1))
            path.cubicTo(mid, y1, mid, y2, x2, y2)
            path.lineTo(x2, y2 + v)
            path.cubicTo(mid, y2 + v, mid, y1 + v, x1, y1 + v)
            path.closeSubpath()
            self.ribbons.append((path, a, b))
            out[a] += v
            into[b] += v
        self.update()

    def colour(self, n: co.Node) -> QColor:
        t = self.themes.current
        if n.id == "loss":
            return qcolor(t.down)
        return qcolor({"cost": t.muted, "paid": t.series[2 % len(t.series)]}.get(n.kind, t.accent))

    def node_at(self, pos: QPointF) -> co.Node | None:
        return next((n for n in self.flow.nodes if self.bars[n.id].united(self.labels[n.id]).contains(pos)), None) if self.bars else None

    def event(self, event):
        if event.type() == QEvent.Type.ToolTip:
            n = self.node_at(QPointF(event.pos()))
            if n:
                QToolTip.showText(event.globalPos(), tooltip(self.tip(n)), self)
            else:
                QToolTip.hideText()
            return True
        return super().event(event)

    def mouseMoveEvent(self, event):
        n = self.node_at(event.position())
        self._trace(n.id if n else None)

    def leaveEvent(self, event):
        self._trace(None)

    def _trace(self, node_id: str | None):
        if node_id != self.hot:
            self.hot = node_id
            self.update()

    def paintEvent(self, _event):
        if not self.bars:
            return
        t = self.themes.current
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        nodes = {n.id: n for n in self.flow.nodes}
        touched = {self.hot} | {i for _, a, b in self.ribbons if self.hot in (a, b) for i in (a, b)}
        for path, a, b in self.ribbons:
            colour = self.colour(nodes[a] if nodes[a].kind == "extra" else nodes[b])
            colour.setAlphaF(0.26 if self.hot is None else 0.45 if self.hot in (a, b) else 0.08)
            p.fillPath(path, colour)
        fm = QFontMetrics(self.font())
        for i, n in nodes.items():
            p.fillRect(self.bars[i], self.colour(n))
            box, lit = self.labels[i], self.hot is None or i in touched
            p.setPen(qcolor(t.text if lit else t.muted))
            p.setFont(_bold(self.font()) if n.kind == "money" else self.font())
            name = p.boundingRect(box, WRAP, n.label)
            y = box.top() + max((box.height() - name.height() - fm.height()) / 2, 0)
            p.drawText(QRectF(box.left(), y, box.width(), name.height()), WRAP, n.label)
            p.setFont(self.font())
            p.drawText(QRectF(box.left(), y + name.height(), box.width(), fm.height() + 1), LEFT,
                       fm.elidedText(self.text(n), Qt.TextElideMode.ElideRight, int(box.width())))
        p.end()


class MiniChart(QWidget):
    """The small drawing beside an answer: a :class:`~tradebot.company.Chart`."""

    def __init__(self, themes: ThemeManager, chart: co.Chart):
        super().__init__()
        self.themes, self.chart = themes, chart
        self.setFixedHeight(30 * len(chart.values) if chart.kind == "pair" else 104)
        self.setMinimumWidth(240)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Fixed)
        said = zip(chart.labels, chart.texts) if chart.texts else ()
        self.setAccessibleName("Chart: " + ", ".join(f"{a} {b}" for a, b in said) if chart.texts else "Chart of the price")
        themes.changed.connect(self._repaint)  # a method: a lambda would outlive the widget

    def _repaint(self, _theme=None):
        self.update()

    def paintEvent(self, _event):
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        font = QFont(self.font())
        font.setPixelSize(12)
        p.setFont(font)
        {"bars": self._bars, "pair": self._pair, "line": self._line, "targets": self._line}[self.chart.kind](p, QFontMetrics(font))
        p.end()

    def _bars(self, p: QPainter, fm: QFontMetrics):
        t, c = self.themes.current, self.chart
        line = fm.height()
        top, low = max(*c.values, 0.0), min(*c.values, 0.0)
        room = self.height() - 2 * line - 4 - (line if low < 0 else 0)
        scale = room / ((top - low) or 1)
        base = line + 1 + top * scale
        step = self.width() / len(c.values)
        for i, v in enumerate(c.values):
            x, h, last = i * step, max(abs(v) * scale, 1.0), i == len(c.values) - 1
            fill = qcolor(t.accent)
            fill.setAlphaF(1.0 if last else 0.42)
            p.setPen(Qt.PenStyle.NoPen)
            p.setBrush(fill)
            p.drawRect(QRectF(x + step * 0.14, base - h if v >= 0 else base, step * 0.72, h))
            p.setPen(qcolor(t.text))
            p.drawText(QRectF(x, base - h - line - 1 if v >= 0 else base + h + 1, step, line), CENTRE, c.texts[i])
            p.setPen(qcolor(t.muted))
            p.drawText(QRectF(x, self.height() - line, step, line), CENTRE, c.labels[i])

    def _pair(self, p: QPainter, fm: QFontMetrics):
        t, c = self.themes.current, self.chart
        top = max(*c.values, 1e-12)
        words = [f"{a}  {b}" for a, b in zip(c.labels, c.texts)]
        side = min(max(fm.horizontalAdvance(w) for w in words) + 14, self.width() * 0.6)
        for i, v in enumerate(c.values):
            y = i * 30 + 4
            w = max((self.width() - side) * v / top, 1.5)
            fill = qcolor(t.accent)
            if len(c.values) == 2 and i == 1:
                fill = qcolor(t.muted)
            p.fillRect(QRectF(0, y, w, 22), fill)
            p.setPen(qcolor(t.text))
            p.drawText(QRectF(w + 10, y, side - 10, 22), LEFT, fm.elidedText(words[i], Qt.TextElideMode.ElideMiddle, int(side - 10)))

    def _line(self, p: QPainter, fm: QFontMetrics):
        t, c = self.themes.current, self.chart
        side = max((fm.horizontalAdvance(f"{a} {b}") for a, b in zip(c.texts, c.labels)), default=0) + 10 if c.ends else 0
        foot = 0 if c.ends else fm.height() + 2
        fan = 46 if c.ends else 0
        lo, hi = min(c.values + c.ends), max(c.values + c.ends)
        width, height = self.width() - side - fan - 2, self.height() - foot - 12

        def y(v: float) -> float:
            return 6 + (hi - v) / ((hi - lo) or 1) * height

        path = QPainterPath()
        for i, v in enumerate(c.values):
            at = QPointF(1 + i / max(len(c.values) - 1, 1) * width, y(v))
            path.lineTo(at) if i else path.moveTo(at)
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.setPen(QPen(qcolor(t.accent), 1.5))
        p.drawPath(path)
        p.setPen(qcolor(t.muted))
        if not c.ends:
            p.drawText(QRectF(0, self.height() - fm.height(), self.width(), fm.height()), LEFT, c.labels[0])
            p.drawText(QRectF(0, self.height() - fm.height(), self.width(), fm.height()), RIGHT, c.labels[1])
            return
        line, floor = fm.height(), self.height() - fm.height()
        places: list[float] = []  # the words kept apart, from the highest down
        for i in reversed(range(3)):
            want = min(max(y(c.ends[i]) - line / 2, 0), floor)
            places.append(max(want, places[-1] + line) if places else want)
        over = places[-1] - floor
        if over > 0:
            places = [max(v - over, k * line) for k, v in enumerate(places)]
        start = QPointF(1 + width, y(c.values[-1]))
        for k, i in enumerate(reversed(range(3))):
            p.setPen(QPen(qcolor(t.muted), 1, Qt.PenStyle.DashLine))
            p.drawLine(start, QPointF(self.width() - side - 4, y(c.ends[i])))
            p.setPen(qcolor(t.text))
            p.drawText(QRectF(self.width() - side, places[k], side, line), LEFT, f"{c.texts[i]} {c.labels[i]}")


class QuestionRow(QFrame):
    """A question, its answer and its small chart. A click, Enter or Space opens the details."""

    def __init__(self, themes: ThemeManager, q: co.Question, last: bool = False):
        super().__init__(objectName="QuestionRow")
        self.themes, self.q, self.last = themes, q, last
        self.question = QLabel(q.question, wordWrap=True)
        self.answer = QLabel(textFormat=Qt.TextFormat.RichText, wordWrap=True)
        self.text = QLabel(q.text, objectName="Muted", wordWrap=True)
        words = QVBoxLayout()
        words.setSpacing(3)
        words.addStretch()
        words.addWidget(self.answer)
        words.addWidget(self.text)
        words.addStretch()
        self.arrow = QLabel()
        self.arrow.setFixedWidth(20)
        self.chart = MiniChart(themes, q.chart) if q.chart else None
        head = QGridLayout()
        head.setContentsMargins(4, 14, 4, 14)
        head.setHorizontalSpacing(20)
        head.addWidget(self.question, 0, 0)
        head.addLayout(words, 0, 1)
        # an empty place without a chart, so the answers of all rows start at the same height
        head.addWidget(self.chart or QWidget(), 0, 2, Qt.AlignmentFlag.AlignVCenter)
        head.addWidget(self.arrow, 0, 3, Qt.AlignmentFlag.AlignVCenter)
        for column, stretch in enumerate((3, 5, 5, 0)):
            head.setColumnStretch(column, stretch)
        self.details = QWidget()
        grid = QGridLayout(self.details)
        grid.setContentsMargins(4, 0, 32, 16)
        grid.setHorizontalSpacing(12)
        grid.setVerticalSpacing(6)
        half = (len(q.details) + 1) // 2
        for i, (name, value) in enumerate(q.details):
            row, side = i % half, 0 if i < half else 3
            grid.addWidget(QLabel(name, objectName="Muted", wordWrap=True), row, side)
            grid.addWidget(QLabel(value, alignment=Qt.AlignmentFlag.AlignRight, wordWrap=True), row, side + 1)
        for column, stretch in enumerate((3, 2, 0, 3, 2)):
            grid.setColumnStretch(column, stretch)
        grid.setColumnMinimumWidth(2, 36)
        self.details.hide()
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        lay.addLayout(head)
        lay.addWidget(self.details)
        if q.details:
            self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)
            self.setCursor(Qt.CursorShape.PointingHandCursor)
        themes.changed.connect(self._recolour)
        self._recolour()

    @property
    def is_open(self) -> bool:
        return not self.details.isHidden()

    def set_open(self, on: bool):
        self.details.setVisible(on and bool(self.q.details))
        self._recolour()

    def _recolour(self, _theme=None):
        t, q = self.themes.current, self.q
        mark = f"<span style='color:{t.up if q.trend > 0 else t.down}'>{up_down_mark(q.trend)}</span> " if q.trend else ""
        self.answer.setText(f"<span style='font-size:19px; font-weight:600'>{mark}{html.escape(q.answer)}</span>")
        big = _bold(self.font())
        big.setPixelSize(15)
        self.question.setFont(big)
        if q.details:
            self.arrow.setPixmap(pixmap("chev" if self.is_open else "chevr", t.muted, 18))
        way = {1: "up ", -1: "down "}.get(q.trend, "")
        self.setAccessibleName(f"{q.question} {way}{q.answer}. {q.text}")
        self.setAccessibleDescription("" if not q.details else "Details shown" if self.is_open else "Press Enter for details")
        self.update()

    def mouseReleaseEvent(self, event):
        if event.button() == Qt.MouseButton.LeftButton and self.rect().contains(event.position().toPoint()):
            self.set_open(not self.is_open)

    def keyPressEvent(self, event):
        if event.key() in (Qt.Key.Key_Return, Qt.Key.Key_Enter, Qt.Key.Key_Space) and self.q.details:
            self.set_open(not self.is_open)
        else:
            super().keyPressEvent(event)

    def focusInEvent(self, event):
        super().focusInEvent(event)
        self.update()

    def focusOutEvent(self, event):
        super().focusOutEvent(event)
        self.update()

    def paintEvent(self, event):
        super().paintEvent(event)
        t = self.themes.current
        p = QPainter(self)
        if not self.last:
            p.fillRect(0, self.height() - 1, self.width(), 1, qcolor(t.panel_border))
        if self.hasFocus():
            p.setPen(QPen(qcolor(t.accent), 1))
            p.drawRect(0, 2, self.width() - 1, self.height() - 6)
        p.end()


class CompanyPage(QWidget):
    """The page: who it is and the price, the flow with its year switch, and the questions."""

    status = pyqtSignal(str)
    open_symbol = pyqtSignal(str)

    def __init__(self, engine, themes: ThemeManager, search, charted: Callable[[], str] = lambda: ""):
        super().__init__()
        self.engine, self.themes, self.search, self.charted = engine, themes, search, charted
        self.symbol = ""
        self.company: co.Company | None = None
        self.rows: list[QuestionRow] = []
        self._followed: str | None = None  # the chart's symbol when this page last looked

        self.name = QLabel(objectName="Title", wordWrap=True)
        self.what = QLabel(objectName="Muted", wordWrap=True)
        self.price = QLabel(textFormat=Qt.TextFormat.RichText)
        self.facts = QLabel(textFormat=Qt.TextFormat.RichText)
        self.chart_btn = QPushButton("Open chart")
        self.chart_btn.clicked.connect(lambda: self.open_symbol.emit(self.symbol))
        self.alert_btn = QPushButton("Add alert", toolTip="Tells you when the price gets to a level you choose")
        self.alert_btn.clicked.connect(self.ask_alert)
        self.search_btn = QPushButton("Search")
        self.search_btn.setToolTip("Another company, fund or coin")
        self.search_btn.clicked.connect(self.choose)
        who = QVBoxLayout()
        who.setSpacing(2)
        who.addWidget(self.name)
        who.addWidget(self.what)
        head = QHBoxLayout()
        head.setSpacing(12)
        head.addLayout(who, 1)
        self.about = (self.name, self.what, self.price, self.facts, self.chart_btn, self.alert_btn)
        for w in (self.price, self.facts, self.chart_btn, self.alert_btn, self.search_btn):
            head.addWidget(w, 0, Qt.AlignmentFlag.AlignVCenter)

        self.flow_title = QLabel()
        self.years = QFrame(objectName="Segmented")
        self.year_row = QHBoxLayout(self.years)
        self.year_row.setContentsMargins(0, 0, 0, 0)
        self.year_row.setSpacing(0)
        self.year_group: QButtonGroup | None = None
        self.flow = FlowChart(themes)
        self.flow.setAccessibleName("Money flow")
        self.no_flow = QLabel(objectName="Muted", wordWrap=True)
        flow_card = QFrame(objectName="Card")
        fl = QVBoxLayout(flow_card)
        fl.setContentsMargins(16, 12, 16, 14)
        fl.setSpacing(12)
        top = QHBoxLayout()
        top.addWidget(self.flow_title, 1)
        top.addWidget(self.years)
        fl.addLayout(top)
        fl.addWidget(self.flow)
        fl.addWidget(self.no_flow)
        self.question_card = QFrame(objectName="Card")
        self.question_rows = QVBoxLayout(self.question_card)
        self.question_rows.setContentsMargins(12, 0, 12, 0)
        self.question_rows.setSpacing(0)
        self.source = QLabel(objectName="Muted", wordWrap=True)

        body = QWidget(objectName="CompanyBody")
        body.setStyleSheet("QWidget#CompanyBody { background: transparent; }")
        bl = QVBoxLayout(body)
        bl.setContentsMargins(0, 0, 0, 0)
        bl.setSpacing(12)
        bl.addWidget(flow_card)
        bl.addWidget(self.question_card)
        bl.addWidget(self.source)
        bl.addStretch()
        self.scroll = QScrollArea(widgetResizable=True, frameShape=QFrame.Shape.NoFrame)
        self.scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.scroll.setStyleSheet("QScrollArea { background: transparent; }")
        self.scroll.viewport().setAutoFillBackground(False)
        self.scroll.setWidget(body)
        body.setAutoFillBackground(False)
        self.empty = EmptyState(themes, "company", "", "")
        self.pages = QStackedWidget()
        self.pages.addWidget(self.empty)
        self.pages.addWidget(self.scroll)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(16, 16, 16, 16)
        lay.setSpacing(12)
        lay.addLayout(head)
        lay.addWidget(self.pages, 1)
        themes.changed.connect(lambda _: self._header())
        self._message("No company chosen", "Search for a company, a fund or a coin, or open one in the chart first.")

    # -- which one ---------------------------------------------------------------------------------
    def showEvent(self, event):
        super().showEvent(event)
        self.follow_chart()
        c = self.company  # None while loading
        if c and (not c.kind or time.time() - c.fetched > co.CACHE_SECONDS):
            self.load(self.symbol, again=True)

    def follow_chart(self):
        """Take over the chart's symbol when that has changed since the last look; one searched for
        here stays until then."""
        charted = self.charted()
        if charted != self._followed:
            self._followed = charted
            if co.supported(charted):
                self.load(charted)

    def show_symbol(self, symbol: str):
        """Asked for from elsewhere (the chart's Fundamentals panel)."""
        self._followed = self.charted()
        self.load(symbol)

    def choose(self):
        from tradebot.gui.symbol_dialog import open_symbol_dialog

        open_symbol_dialog(self.search, self, lambda symbol: self.load(symbol))

    def load(self, symbol: str, again: bool = False):
        if symbol == self.symbol and self.company and not self.company.error and not again:
            return
        self.symbol, self.company = symbol, None
        self._message(f"Loading {symbol} …", "Asking Yahoo Finance for its figures.")

        def price_of(coin: str) -> float | None:
            got = last_and_change(self.engine.get_ohlc(coin, "1d", bars=5))
            return got[0] if got else None

        run_async(lambda: co.load(symbol, price_of=price_of), self.show_company,
                  lambda error: self.show_company(co.Company(symbol, error=error)))

    def _message(self, title: str, text: str):
        for w in self.about:
            w.hide()
        self.empty.set_message(title, text)
        self.pages.setCurrentWidget(self.empty)

    # -- what it shows -----------------------------------------------------------------------------
    def show_company(self, c: co.Company):
        if c.symbol != self.symbol:  # another one was asked for meanwhile
            return
        self.company = c
        if not c.kind:
            self._message(f"Nothing to show for {c.symbol}", c.error or "Yahoo Finance has no figures for it.")
            return
        for w in self.about:
            w.show()
        self._header()
        self._years()
        self._questions()
        note = "Yahoo Finance"
        if c.years:
            note += f", business year {c.years[-1].label} and the latest quarter"
        if c.fetched:
            note += f". Loaded {datetime.fromtimestamp(c.fetched):%d %b %Y, %H:%M}"
        if c.error:
            note += f". Not up to date: {c.error}"
        self.source.setText(note + ". Not investment advice.")
        self.pages.setCurrentWidget(self.scroll)
        self.scroll.verticalScrollBar().setValue(0)

    def _header(self):
        c, t = self.company, self.themes.current
        if c is None or not c.kind:
            return
        self.name.setText(c.name)
        people = c.num("fullTimeEmployees")
        parts = [c.symbol, *(str(c.info[k]) for k in ("industry", "country") if c.info.get(k)),
                 f"{people:,.0f} employees" if people else "", {"fund": "Fund", "coin": "Crypto"}.get(c.kind, "")]
        self.what.setText(" · ".join(p for p in parts if p))
        price, before = c.num("regularMarketPrice"), c.num("previousClose")
        change = c.num("regularMarketChangePercent")
        change = change / 100 if change is not None else price / before - 1 if price and before else None
        text = f"<span style='font-size:19px; font-weight:600'>{co.per_share(price, c.currency, _digits(price))}</span>" if price else ""
        if price and change is not None:
            colour = t.up if change > 0 else t.down if change < 0 else t.muted
            text += f"<br><span style='color:{colour}'>{up_down_mark(change) + ' ' if change else ''}{abs(change) * 100:.1f}% on the day</span>"
        self.price.setText(text)
        facts = []
        if c.next_results:
            facts.append(("Next results", f"{c.next_results:%d %b %Y}"))
        cap = c.num("marketCap")
        if cap and c.kind == "company":
            unit = "GBP" if c.currency == "GBp" else c.currency
            facts.append(("Worth", co.big(cap, unit)))
        self.facts.setText("<table cellspacing='0'>" + "".join(
            f"<tr><td style='color:{t.muted}; padding-right:8px'>{a}</td><td>{html.escape(b)}</td></tr>" for a, b in facts) + "</table>" if facts else "")

    def _years(self):
        c = self.company
        while self.year_row.count():
            w = self.year_row.takeAt(0).widget()
            w.hide()
            w.deleteLater()
        for old in self.years.findChildren(QFrame, "SegmentKnob"):
            old.hide()
            old.deleteLater()
        if self.year_group:
            self.year_group.deleteLater()
        self.year_group = QButtonGroup(self.years)
        self._flows = [(y.label, f) for y in c.years if (f := co.flow_of(c, y))] if c.kind == "company" else \
            [("", f)] if (f := co.flow_of(c)) else []
        for i, (label, _) in enumerate(self._flows):
            b = QToolButton(text=label, checkable=True, checked=i == len(self._flows) - 1)
            b.setAccessibleName(f"Business year {label}")
            self.year_group.addButton(b, i)
            self.year_row.addWidget(b)
        self.years.setVisible(len(self._flows) > 1)
        if len(self._flows) > 1:
            SegmentKnob(self.years, self.year_group)
        self.year_group.idClicked.connect(self.show_year)
        self.flow.setVisible(bool(self._flows))
        self.no_flow.setVisible(not self._flows)
        if self._flows:
            self.show_year(len(self._flows) - 1)
        else:
            self.flow_title.setText(f"<b>{TITLES[c.kind]}</b>")
            self.no_flow.setText({"company": "The source has no accounts for this company.",
                                  "fund": "The source doesn't say what this fund holds.",
                                  "coin": "The source has no number of coins for this one."}[c.kind])

    def show_year(self, i: int):
        c, (label, flow) = self.company, self._flows[i]
        earlier = self._flows[i - 1] if i else None
        whole = flow.nodes[0].value

        def amount(n: co.Node) -> str:
            return f"{n.value * 100:.1f}%" if c.kind == "fund" else co.count(n.value) if c.kind == "coin" else co.big(n.value, c.books)

        def text(n: co.Node) -> str:
            return amount(n) if c.kind == "fund" or n is flow.nodes[0] else f"{amount(n)} · {n.value / whole * 100:.0f}%"

        def tip(n: co.Node) -> str:
            lines = [n.label, amount(n)]
            if c.kind == "company" and n is not flow.nodes[0]:
                lines[1] += f", {n.value / whole * 100:.1f}% of {flow.nodes[0].label.lower()}"
            before = next((m for m in earlier[1].nodes if m.id == n.id), None) if earlier else None
            if before:
                lines.append(f"{earlier[0]}: {amount(before)}")
            return "\n".join(lines)

        income = flow.nodes[0].label.lower()
        title = f"Where the {co.big(whole, c.books)} of {income} went in {label}" if c.kind == "company" else TITLES[c.kind]
        self.flow_title.setText(f"<b>{html.escape(title)}</b>")
        self.flow.set_flow(flow, text, tip)

    def _questions(self):
        for row in self.rows:
            self.question_rows.removeWidget(row)
            row.hide()
            row.deleteLater()
        found = co.questions(self.company)
        if self.company.kind != "company":  # a gold note has no fee, holdings or size: say what is known
            found = [q for q in found if q.answer != "Not known"] or found
        self.rows = [QuestionRow(self.themes, q, last=i == len(found) - 1) for i, q in enumerate(found)]
        for row in self.rows:
            self.question_rows.addWidget(row)

    # -- alert -------------------------------------------------------------------------------------
    def ask_alert(self):
        c = self.company
        price = c.num("regularMarketPrice") if c else None
        text, ok = dialogs.get_text(self, "Add alert", f"Tell me when {c.name} gets to this price ({c.currency or 'as quoted'}):",
                                    f"{price:.{_digits(price)}f}" if price else "")
        if ok:
            self.add_alert(text)

    def add_alert(self, text: str):
        try:
            value = float(text.strip().replace(",", "."))
            if value <= 0:
                raise ValueError
        except ValueError:
            self.status.emit(f"alert not saved: {text!r} is not a price")
            return
        now = self.company.num("regularMarketPrice")
        try:
            alert = alerts.add(alerts.Alert("price", [self.symbol], "1m", op="<=" if now and value < now else ">=", value=value))
        except (ValueError, OSError) as exc:
            self.status.emit(f"alert not saved: {exc}")
            return
        self.status.emit(f"alert added: {alert.describe()} (checked while the app or `tradebot watch` runs)")

    def minimumSizeHint(self) -> QSize:
        return QSize(640, 360)


TITLES = {"company": "Where the sales went", "fund": "What is inside", "coin": "How many coins there are"}


def _digits(price: float | None) -> int:
    """Enough decimals to tell a cheap coin's price: 2 from one up, else to four figures."""
    if not price or price >= 1:
        return 2
    return next((d for d in range(2, 11) if price * 10**d >= 1000), 10)


__all__ = ["CompanyPage", "FlowChart", "MiniChart", "QuestionRow"]
