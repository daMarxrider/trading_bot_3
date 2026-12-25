# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The X-ray tab of the Portfolio page (#421): a switch between the money flow (holdings, through
the funds, into companies) and the overlap grid (what every two funds share). The figures come
from :mod:`tradebot.xray`; they are minimums, as only each fund's largest holdings are known."""

from __future__ import annotations

from dataclasses import dataclass, field

import pandas as pd
from PyQt6.QtCore import QEvent, QPointF, QRectF, Qt, pyqtSignal
from PyQt6.QtGui import QColor, QFontMetrics, QPainter, QPainterPath, QPen
from PyQt6.QtWidgets import (
    QHBoxLayout,
    QLabel,
    QSizePolicy,
    QStackedWidget,
    QTableView,
    QToolTip,
    QVBoxLayout,
    QWidget,
)

from tradebot import xray as xr
from tradebot.gui.common import (
    DataFrameModel,
    EmptyState,
    TableWithEmpty,
    card,
    run_async,
    tooltip,
)
from tradebot.gui.dividends import fit_columns, money, segmented
from tradebot.gui.symbol_cell import draw_symbol
from tradebot.gui.theme import ThemeManager, qcolor
from tradebot.names import NAMES

MAX_SOURCES = 8  #: holdings drawn on their own; the smaller ones share a row
MAX_COMPANIES = 14
MAX_FUNDS = 8  #: funds in the overlap grid, the largest ones
NOTE = "Only each fund's largest holdings are known, so every share is a minimum."


def share_text(share: float) -> str:
    """One decimal: the shares are minimums, so more would claim too much."""
    return f"{share * 100:.1f}%"


def _luminance(c: QColor) -> float:
    def lin(v: float) -> float:
        return v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4

    return 0.2126 * lin(c.redF()) + 0.7152 * lin(c.greenF()) + 0.0722 * lin(c.blueF())


def contrast(a: QColor, b: QColor) -> float:
    hi, lo = sorted((_luminance(a), _luminance(b)), reverse=True)
    return (hi + 0.05) / (lo + 0.05)


def _over(top: QColor, alpha: float, base: QColor) -> QColor:
    """``top`` at ``alpha`` laid over the opaque ``base``."""
    return QColor.fromRgbF(
        *(
            alpha * a + (1 - alpha) * b
            for a, b in (
                (top.redF(), base.redF()),
                (top.greenF(), base.greenF()),
                (top.blueF(), base.blueF()),
            )
        )
    )


def cell_colours(t, share: float) -> tuple[QColor, QColor]:
    """The fill of an overlap cell, stronger the more is shared, and a readable ink on it."""
    panel = qcolor(t.panel)
    base = _over(panel, panel.alphaF(), qcolor(t.bg))
    fill = _over(qcolor(t.accent), 0.12 + 0.68 * min(1.0, share / 0.6), base) if share > 0 else base
    inks = [qcolor(t.text), qcolor(t.accent_ink), QColor("#000000"), QColor("#ffffff")]
    ink = next(
        (c for c in inks if contrast(c, fill) >= 4.5), max(inks, key=lambda c: contrast(c, fill))
    )
    return fill, ink


@dataclass
class _Node:
    """One bar of the flow with its label: a holding on the left, or a company on the right."""

    name: str
    value: float
    tip: str
    colour: QColor | None = None
    symbol: str = ""  #: opened by a double click
    faint: bool = False  #: the money that can't be followed
    bar: QRectF = field(default_factory=QRectF)
    row: QRectF = field(default_factory=QRectF)


class FlowView(QWidget):
    """Ribbons from the holdings to the companies, as thick as the money. Pointing at a
    holding, a company or a ribbon traces it; a double click opens a company's chart."""

    open_symbol = pyqtSignal(str)
    GAP, BAR = 8.0, 6.0

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes = themes
        self.data: xr.XRay | None = None
        self.currency = ""
        self.left: list[_Node] = []
        self.right: list[_Node] = []
        self.ribbons: list[
            tuple[QPainterPath, int, int, float]
        ] = []  # path, left index, right index, money
        self._hot: tuple[int | None, int | None] = (None, None)
        self.setMouseTracking(True)
        self.setMinimumHeight(300)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)
        self.setAccessibleName("Money flow from your holdings into companies")
        themes.changed.connect(lambda _: self._layout())

    def set_data(self, data: xr.XRay | None, currency: str):
        self.data, self.currency, self._hot = data, currency, (None, None)
        self._layout()
        if data:
            top = ", ".join(
                f"{c.name} {share_text(c.value / data.total)}" for c in data.companies[:10]
            )
            self.setAccessibleDescription(f"Largest companies: {top}. {NOTE}")

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._layout()

    def _row_height(self) -> float:
        return QFontMetrics(self.font()).height() + 4.0

    def _nodes(self) -> list[list[float]]:
        """Fill ``left`` and ``right``; the money between them as ``flows[left][right]``."""
        x, t = self.data, self.themes.current
        cut = len(x.sources) if len(x.sources) <= MAX_SOURCES else MAX_SOURCES - 1
        groups = [[s] for s in x.sources[:cut]] + ([x.sources[cut:]] if x.sources[cut:] else [])
        self.left = []
        for i, g in enumerate(groups):
            value = sum(s.value for s in g)
            one = len(g) == 1
            name = (NAMES.name(g[0].symbol) or g[0].symbol) if one else f"{len(g)} smaller holdings"
            what = g[0].symbol if one else ", ".join(s.symbol for s in g)
            tip = f"{name}\n{what}\n{money(value, self.currency)}, {share_text(value / x.total)}"
            if any(s.failed for s in g):
                tip += "\nIts holdings could not be loaded."
            self.left.append(
                _Node(
                    name,
                    value,
                    tip,
                    qcolor(t.series[i % len(t.series)]) if one else qcolor(t.muted),
                )
            )
        # as many companies as fit, with two more rows for the rest
        fits = int(max(self.height(), 300) / (self._row_height() + self.GAP) * 0.72) - 2
        shown = x.companies[: max(3, min(MAX_COMPANIES, fits))]
        rest = x.companies[len(shown) :]
        flows: list[list[float]] = []
        for g in groups:
            row = [sum(c.parts.get(s.symbol, 0.0) for s in g) for c in shown]
            other = sum(c.parts.get(s.symbol, 0.0) for s in g for c in rest)
            flows.append([*row, other, max(0.0, sum(s.value for s in g) - sum(row) - other)])
        self.right = [_Node(c.name, c.value, self._company_tip(c), symbol=c.symbol) for c in shown]
        self.right.append(
            _Node(
                "1 other" if len(rest) == 1 else f"{len(rest)} others",
                sum(f[-2] for f in flows),
                ", ".join(c.name for c in rest[:12]) + (" …" if len(rest) > 12 else ""),
            )
        )
        self.right.append(
            _Node(
                "Not visible",
                sum(f[-1] for f in flows),
                "The part of the funds whose holdings are not known.",
                faint=True,
            )
        )
        keep = [j for j, n in enumerate(self.right) if n.value > x.total * 1e-6]
        self.right = [self.right[j] for j in keep]
        return [[f[j] for j in keep] for f in flows]

    def _company_tip(self, c: xr.Company) -> str:
        share = share_text(c.value / self.data.total)
        lines = [f"{c.name}: at least {money(c.value, self.currency)}, {share}"]
        for s in self.data.sources:
            if s.symbol in c.parts:
                via = f"through {NAMES.name(s.symbol) or s.symbol}" if s.fund else "held directly"
                lines.append(f"{money(c.parts[s.symbol], self.currency)} {via}")
        return "\n".join(lines)

    def _layout(self):
        self.ribbons, self.left, self.right = [], [], []
        if not self.data or not self.data.total:
            self.update()
            return
        flows = self._nodes()
        row, h, w = self._row_height(), float(max(self.height(), 300)), float(self.width())
        total = self.data.total

        def height(nodes, scale, least):
            return sum(max(n.value * scale, least) + self.GAP for n in nodes) - self.GAP

        lo, hi = 0.0, h / total  # the largest scale at which both columns fit
        for _ in range(40):
            mid = (lo + hi) / 2
            fits = height(self.left, mid, 2 * row) <= h and height(self.right, mid, row) <= h
            lo, hi = (mid, hi) if fits else (lo, mid)
        label = min(210.0, w * 0.24)
        x1, x2 = label + self.BAR, w - label - self.BAR
        for nodes, least, bar_x, row_x in (
            (self.left, 2 * row, label, 0.0),
            (self.right, row, x2, x2 + self.BAR + 8),
        ):
            y = 0.0
            for n in nodes:
                tall = max(n.value * lo, least)
                n.bar = QRectF(bar_x, y, self.BAR, max(n.value * lo, 1.0))
                n.row = QRectF(row_x, y, label - 8, tall)
                y += tall + self.GAP
        out = [n.bar.top() for n in self.left]
        into = [n.bar.top() for n in self.right]
        mid = (x1 + x2) / 2
        for i, row_flows in enumerate(flows):
            for j, value in enumerate(row_flows):
                if value <= 0:
                    continue
                v, a, b = value * lo, out[i], into[j]
                path = QPainterPath(QPointF(x1, a))
                path.cubicTo(mid, a, mid, b, x2, b)
                path.lineTo(x2, b + v)
                path.cubicTo(mid, b + v, mid, a + v, x1, a + v)
                path.closeSubpath()
                self.ribbons.append((path, i, j, value))
                out[i] += v
                into[j] += v
        self.update()

    def _at(self, pos: QPointF) -> tuple[int | None, int | None]:
        for i, n in enumerate(self.left):
            if n.row.united(n.bar).contains(pos):
                return i, None
        for j, n in enumerate(self.right):
            if n.row.united(n.bar).contains(pos):
                return None, j
        # the thinnest ribbon under the pointer: the wide ones pass below many others
        under = [r for r in self.ribbons if r[0].contains(pos)]
        if under:
            _, i, j, _ = min(under, key=lambda r: r[3])
            return i, j
        return None, None

    def tip_at(self, pos: QPointF) -> str:
        i, j = self._at(pos)
        if i is not None and j is not None:
            value = next(v for _, a, b, v in self.ribbons if (a, b) == (i, j))
            return f"{self.left[i].name} → {self.right[j].name}\n{money(value, self.currency)}"
        return self.left[i].tip if i is not None else self.right[j].tip if j is not None else ""

    def event(self, event):
        if event.type() == QEvent.Type.ToolTip:
            text = self.tip_at(QPointF(event.pos()))
            if text:
                QToolTip.showText(event.globalPos(), tooltip(text), self)
            else:
                QToolTip.hideText()
            return True
        return super().event(event)

    def _point(self, hot):
        if hot != self._hot:
            self._hot = hot
            self.setCursor(
                Qt.CursorShape.PointingHandCursor
                if hot[1] is not None and self.right[hot[1]].symbol
                else Qt.CursorShape.ArrowCursor
            )
            self.update()

    def mouseMoveEvent(self, event):
        self._point(self._at(event.position()))

    def leaveEvent(self, event):
        self._point((None, None))

    def mouseDoubleClickEvent(self, event):
        j = self._at(event.position())[1]
        if j is not None and self.right[j].symbol:
            self.open_symbol.emit(self.right[j].symbol)

    def paintEvent(self, _event):
        t = self.themes.current
        text, muted = qcolor(t.text), qcolor(t.muted)
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        hi, hj = self._hot
        lit_right = (
            {j for _, i, j, _ in self.ribbons if hi is not None and i == hi} if hj is None else {hj}
        )
        lit_left = (
            {i for _, i, j, _ in self.ribbons if hj is not None and j == hj} if hi is None else {hi}
        )
        idle = hi is None and hj is None
        p.setPen(Qt.PenStyle.NoPen)
        for path, i, j, _ in self.ribbons:
            on = (hi is None or i == hi) and (hj is None or j == hj)
            colour = QColor(self.left[i].colour)
            colour.setAlphaF(
                (0.14 if idle else 0.3 if on else 0.05)
                if self.right[j].faint
                else (0.5 if idle else 0.85 if on else 0.1)
            )
            p.fillPath(path, colour)
        for i, n in enumerate(self.left):
            p.fillRect(n.bar, n.colour)
            draw_symbol(
                p,
                QRectF(n.row.left(), n.row.top(), n.row.width(), 2 * self._row_height()),
                n.name,
                money(n.value, self.currency),
                self.font(),
                text if idle or i in lit_left else muted,
                muted,
            )
        fm = QFontMetrics(self.font())
        for j, n in enumerate(self.right):
            p.fillRect(n.bar, muted if n.faint else text)
            p.setPen(muted if n.faint or not (idle or j in lit_right) else text)
            share = share_text(n.value / self.data.total)
            room = n.row.width() - fm.horizontalAdvance(share) - 10
            p.drawText(
                QRectF(n.row.left(), n.row.top(), max(room, 0), n.row.height()),
                int(Qt.AlignmentFlag.AlignVCenter | Qt.AlignmentFlag.AlignLeft),
                fm.elidedText(n.name, Qt.TextElideMode.ElideRight, int(max(room, 0))),
            )
            p.drawText(
                n.row, int(Qt.AlignmentFlag.AlignVCenter | Qt.AlignmentFlag.AlignRight), share
            )
        p.end()


class OverlapGrid(QWidget):
    """Every fund against every other. A click or the arrow keys choose a pair."""

    picked = pyqtSignal(str, str)
    HEAD = 26.0

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes = themes
        self.data: xr.XRay | None = None
        self.funds: list[str] = []
        self.pair: tuple[int, int] | None = None
        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)
        self.setMouseTracking(True)
        self.setAccessibleName("Overlap between your funds")
        themes.changed.connect(lambda _: self.update())

    def set_data(self, data: xr.XRay | None):
        """Shows the largest funds; picks the pair sharing the most, or keeps the chosen one."""
        before = [self.funds[k] for k in self.pair] if self.pair else []
        self.data = data
        self.funds = [s.symbol for s in data.funds[:MAX_FUNDS]] if data else []
        self.pair = None
        n = len(self.funds)
        self.setMinimumHeight(int(self.HEAD + 40 * n))
        if n >= 2:
            pairs = [(i, j) for i in range(n) for j in range(i + 1, n)]
            best = max(pairs, key=lambda ij: data.overlap(self.funds[ij[0]], self.funds[ij[1]]))
            kept = len(before) == 2 and all(b in self.funds for b in before)
            self.pick(
                *((self.funds.index(before[0]), self.funds.index(before[1])) if kept else best)
            )
        self.update()

    def pick(self, i: int, j: int):
        n = len(self.funds)
        if i == j or not (0 <= i < n and 0 <= j < n):
            return
        self.pair = (i, j)
        a, b = self.funds[i], self.funds[j]
        self.setAccessibleDescription(
            f"{a} and {b} share at least {share_text(self.data.overlap(a, b))}"
        )
        self.picked.emit(a, b)
        self.update()

    def cell(self, i: int, j: int) -> QRectF:
        """Row ``i``, column ``j`` below the header, right of the names."""
        n = max(1, len(self.funds))
        left = min(190.0, self.width() * 0.3)
        w, h = (self.width() - left) / n, min(84.0, (self.height() - self.HEAD) / n)
        return QRectF(left + j * w, self.HEAD + i * h, w, h).adjusted(2, 2, -2, -2)

    def _at(self, pos: QPointF) -> tuple[int, int] | None:
        n = len(self.funds)
        return next(
            ((i, j) for i in range(n) for j in range(n) if self.cell(i, j).contains(pos)), None
        )

    def mousePressEvent(self, event):
        at = self._at(event.position())
        if at:
            self.pick(*at)

    def keyPressEvent(self, event):
        step = {
            Qt.Key.Key_Left: (0, -1),
            Qt.Key.Key_Right: (0, 1),
            Qt.Key.Key_Up: (-1, 0),
            Qt.Key.Key_Down: (1, 0),
        }.get(event.key())
        if not step or not self.pair:
            super().keyPressEvent(event)
            return
        i, j = self.pair[0] + step[0], self.pair[1] + step[1]
        if i == j:  # step over the diagonal
            i, j = i + step[0], j + step[1]
        self.pick(i, j)

    def focusInEvent(self, event):
        super().focusInEvent(event)
        self.update()

    def focusOutEvent(self, event):
        super().focusOutEvent(event)
        self.update()

    def tip_at(self, pos: QPointF) -> str:
        at = self._at(pos)
        if not at:
            return ""
        a, b = (self.funds[k] for k in at)
        name = NAMES.name(a) or a
        if a == b:
            value = next(s.value for s in self.data.sources if s.symbol == a)
            return f"{name}\n{share_text(value / self.data.total)} of your stocks and funds"
        share = self.data.overlap(a, b)
        return f"{name}\n{NAMES.name(b) or b}\n" + (
            f"share at least {share_text(share)}"
            if share
            else "no shared company among their largest holdings"
        )

    def event(self, event):
        if event.type() == QEvent.Type.ToolTip:
            text = self.tip_at(QPointF(event.pos()))
            if text:
                QToolTip.showText(event.globalPos(), tooltip(text), self)
            else:
                QToolTip.hideText()
            return True
        return super().event(event)

    def _label(self, i: int, j: int, share: float, width: float = 1e9) -> str:
        """A cell's text, its first word alone where ``width`` is too small for more; the diagonal
        has the fund's share of the money."""
        text = self._full_label(i, j, share)
        fits = QFontMetrics(self.font()).horizontalAdvance(text) <= width
        return text if fits or share else text.split()[0]

    def _full_label(self, i: int, j: int, share: float) -> str:
        if i == j:
            value = next(s.value for s in self.data.sources if s.symbol == self.funds[i])
            return f"{value / self.data.total * 100:.0f}% held"
        if not share:
            return "none seen"
        return f"≥ {share * 100:.0f}%" if share >= 0.005 else "< 1%"

    def paintEvent(self, _event):
        t = self.themes.current
        text, muted = qcolor(t.text), qcolor(t.muted)
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        fm = QFontMetrics(self.font())
        centre = int(Qt.AlignmentFlag.AlignCenter)
        for i, a in enumerate(self.funds):
            row = self.cell(i, 0)
            draw_symbol(
                p,
                QRectF(0, row.top(), row.left() - 10, row.height()),
                a,
                NAMES.name(a),
                self.font(),
                text,
                muted,
            )
            col = self.cell(0, i)
            p.setPen(muted)
            p.setFont(self.font())
            p.drawText(
                QRectF(col.left(), 0, col.width(), self.HEAD),
                centre,
                fm.elidedText(a, Qt.TextElideMode.ElideRight, int(col.width())),
            )
            for j, b in enumerate(self.funds):
                r = self.cell(i, j)
                share = 0.0 if i == j else self.data.overlap(a, b)
                fill, ink = cell_colours(t, share)
                p.setPen(Qt.PenStyle.NoPen)
                p.setBrush(fill)
                p.drawRoundedRect(r, 3, 3)
                p.setPen(ink if share else muted)
                label = self._label(i, j, share, r.width())
                p.drawText(
                    r, centre, fm.elidedText(label, Qt.TextElideMode.ElideRight, int(r.width()))
                )
        if self.pair:
            p.setBrush(Qt.BrushStyle.NoBrush)
            p.setPen(QPen(text, 3 if self.hasFocus() else 2))
            p.drawRoundedRect(self.cell(*self.pair).adjusted(1, 1, -1, -1), 3, 3)
        p.end()


class XRayView(QWidget):
    """The tab: what can be seen, the switch, and the two views. The funds are asked for when
    it's first shown."""

    open_symbol = pyqtSignal(str)
    status = pyqtSignal(str)

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes = themes
        self._pf = None
        self._due = False  # the portfolio changed since the funds were last asked for
        self.data: xr.XRay | None = None
        self.note = QLabel(objectName="Muted", wordWrap=True)
        switch, self.views = segmented("Money flow", "Overlap")
        self.flow = FlowView(themes)
        self.flow.open_symbol.connect(self.open_symbol)
        self.grid = OverlapGrid(themes)
        self.grid.picked.connect(self._show_pair)
        self.pair_title = QLabel(wordWrap=True)
        self.shared = DataFrameModel()
        table = QTableView()
        table.setModel(self.shared)
        table.verticalHeader().setVisible(False)
        table.setSelectionBehavior(QTableView.SelectionBehavior.SelectRows)
        table.doubleClicked.connect(lambda idx: self._open_shared(idx.row()))
        self.shared_table = fit_columns(table)
        self._symbols: dict[str, str] = {}  # of the shared companies, by name
        overlap = QWidget()
        row = QHBoxLayout(overlap)
        row.setContentsMargins(0, 0, 0, 0)
        row.addWidget(card(QLabel("Overlap between funds"), self.grid), 1)
        row.addWidget(
            card(
                self.pair_title,
                TableWithEmpty(
                    table,
                    self.shared,
                    themes,
                    "wallet",
                    "No shared company seen",
                    "None of their largest holdings is in both funds.",
                ),
            ),
            1,
        )
        self.pages = QStackedWidget()
        self.pages.addWidget(card(self.flow))
        self.pages.addWidget(overlap)
        self.views.idClicked.connect(self.pages.setCurrentIndex)
        head = QHBoxLayout()
        head.addWidget(switch)
        head.addWidget(self.note, 1)
        content = QWidget()
        lay = QVBoxLayout(content)
        lay.setContentsMargins(0, 12, 0, 0)
        lay.addLayout(head)
        lay.addWidget(self.pages, 1)
        self.empty = EmptyState(themes, "wallet", "", "")
        self.stack = QStackedWidget()
        self.stack.addWidget(self.empty)
        self.stack.addWidget(content)
        outer = QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)
        outer.addWidget(self.stack)
        self._message(
            "No portfolio loaded", "Load your portfolio to see the companies inside your funds."
        )

    def _message(self, title: str, text: str):
        self.empty.set_message(title, text)
        self.stack.setCurrentWidget(self.empty)

    def set_portfolio(self, pf):
        self._pf, self._due = pf, True
        if self.isVisible():
            self.load()

    def showEvent(self, event):
        super().showEvent(event)
        if self._due or (self.data and any(s.failed for s in self.data.sources)):
            self.load()

    def load(self):
        pf, self._due = self._pf, False
        if pf is None:
            return
        funds = sorted({h.symbol for h in pf.holdings if h.kind == "etf"})
        if not funds:
            self.data = None
            self._message(
                "No funds in this portfolio",
                "The X-ray looks inside ETFs. Your other holdings are on the Holdings tab.",
            )
            return
        if self.data is None:
            self._message("Looking inside your funds …", "Asking Yahoo for their largest holdings.")

        def work():
            from tradebot import fundamentals

            stocks = [
                h.symbol
                for h in pf.holdings
                if h.kind == "stock" and fundamentals.supported(h.symbol)
            ]
            names = {
                s: snap.fundamentals.name for s, snap in fundamentals.load_many(stocks).items()
            }
            return xr.xray(
                pf.holdings, xr.load_many(funds), lambda s: names.get(s) or NAMES.name(s)
            )

        run_async(work, lambda x: self.show_data(x, pf), lambda e: self._failed(e, pf))

    def _failed(self, error: str, pf):
        if pf is self._pf:
            self._message("The X-ray failed", f"{error}. Open the tab again to retry.")
            self._due = True

    def show_data(self, x: xr.XRay, pf):
        if pf is not self._pf:  # a newer portfolio is on its way
            return
        self.data = x
        failed = [NAMES.name(s.symbol) or s.symbol for s in x.sources if s.failed]
        note = f"<b>Looks inside {share_text(x.seen)} of your stocks and funds.</b> {NOTE}"
        if failed:
            note += f" Not loaded: {', '.join(failed)}. Open the tab again to retry."
        self.note.setText(note)
        self.flow.set_data(x, pf.currency)
        self.shared.set_frame(pd.DataFrame())
        self.pair_title.setText("Overlap needs at least two funds.")
        self.grid.set_data(x)
        self.stack.setCurrentIndex(1)

    def _show_pair(self, a: str, b: str):
        rows = self.data.shared(a, b)
        self._symbols = {c.name: c.symbol for c, _, _ in rows}
        share = self.data.overlap(a, b)
        self.pair_title.setText(
            f"<b>{a}</b> and <b>{b}</b>" + (f" share at least {share_text(share)}" if share else "")
        )
        self.shared.formats = {
            a: share_text,
            b: share_text,
            "you own": lambda v: money(v, self._pf.currency),
        }
        self.shared.set_frame(
            pd.DataFrame(
                [(c.name, x, y, c.value) for c, x, y in rows], columns=["company", a, b, "you own"]
            )
        )

    def _open_shared(self, row: int):
        self.open_symbol.emit(self._symbols[self.shared.df.at[row, "company"]])


__all__ = ["FlowView", "OverlapGrid", "XRayView"]
