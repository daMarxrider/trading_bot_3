# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Dividends tab's History and Growth & projection pages: the dividends by month and by holding (#462),
each holding's dividend growth over 5, 10 and 15 years, and the holdings' dividends projected at those
rates (#270)."""

from __future__ import annotations

from collections import Counter
from datetime import date
from html import escape

import pandas as pd
import pyqtgraph as pg
from PyQt6.QtCore import QRectF, QSize, Qt, pyqtSignal
from PyQt6.QtGui import QBrush, QColor, QPainter
from PyQt6.QtWidgets import (
    QComboBox,
    QHBoxLayout,
    QHeaderView,
    QLabel,
    QSizePolicy,
    QSpinBox,
    QStackedWidget,
    QStyle,
    QStyledItemDelegate,
    QToolButton,
    QVBoxLayout,
    QWidget,
)

from tradebot import dividends as dv
from tradebot.gui.common import EmptyState, card, up_down_mark
from tradebot.gui.symbol_cell import CELL_WIDTH, install_symbol_column
from tradebot.gui.theme import ThemeManager, plot_background, qcolor
from tradebot.names import NAMES

MONTHS = ("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
MONTH_NAMES = ("January", "February", "March", "April", "May", "June", "July", "August", "September", "October",
               "November", "December")

NO_HISTORY = (
    "The history rebuilds the shares you held on each ex-date from the dates of your "
    "transactions. In Settings, Brokers, set Scalable Capital's transaction export as "
    "Transactions CSV, or a file of your trades (date, symbol, quantity) as Trades CSV."
)
DISCLAIMER = (
    "Arithmetic on past growth with today's holdings, not a forecast: companies cut dividends."
)


def _style(plot: pg.PlotWidget, t) -> None:
    plot_background(plot, t)
    for name in ("right", "bottom"):
        plot.getAxis(name).setTextPen(pg.mkPen(qcolor(t.muted)))
        plot.getAxis(name).setPen(pg.mkPen(qcolor(t.panel_border)))


def _plot() -> pg.PlotWidget:
    plot = pg.PlotWidget(axisItems={"right": pg.AxisItem("right")})
    plot.hideAxis("left")
    plot.showAxis("right")
    plot.setMenuEnabled(False)
    plot.setMouseEnabled(False, False)
    plot.hideButtons()
    plot.setMinimumHeight(200)
    # take the room that's left, not pyqtgraph's tall preferred size (which made the page scroll)
    plot.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Ignored)
    return plot


def rate_text(v: float | None) -> str:
    """``▲ +4.6 %``: the growth with its triangle (colour comes from the table's model)."""
    if v is None:
        return chr(0x2013)
    return f"{up_down_mark(v)} {v * 100:+.1f} %" if v else "0.0 %"


class PaymentBars(pg.PlotWidget):
    """A bar per month of a year (per year without one), each in the colours of the holdings that paid it: what is
    still expected hatched, a line at the same month of the year before. Click a bar, or walk with the arrow keys."""

    picked = pyqtSignal(object)  #: the month, or the year in the view of all years; None: none any more

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes = themes
        self.hideAxis("left")
        self.setMenuEnabled(False)
        self.setMouseEnabled(False, False)
        self.hideButtons()
        self.setMinimumHeight(210)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Ignored)
        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)
        self.setAccessibleName("Dividends by month")
        self.plotItem.hover_text = self.tip
        self.parts: list[tuple[int, dict[str, tuple[float, float]]]] = []
        self.before: list[float] = []
        self.colours: dict[str, QColor] = {}
        self.year: int | None = None
        self.slot: int | None = None

    def set_parts(self, parts, before: list[float], colours: dict[str, QColor], year: int | None, slot: int | None):
        """``before``: the same months of the year before, empty in the view of all years."""
        self.parts, self.before, self.colours, self.year, self.slot = parts, before, colours, year, slot
        self.redraw()

    def label(self, slot: int) -> str:
        return MONTHS[slot - 1] if self.year is not None else str(slot)

    def redraw(self):
        t = self.themes.current
        _style(self, t)
        self.clear()
        if not self.parts:
            return
        n = len(self.parts)
        top = max([sum(a + b for a, b in p.values()) for _, p in self.parts] + self.before + [1.0])
        width = 0.6
        if self.slot is not None:
            x = next((i for i, (s, _) in enumerate(self.parts) if s == self.slot), None)
            if x is not None:
                wash = qcolor(t.accent)
                wash.setAlpha(36)
                mark = pg.LinearRegionItem((x - 0.47, x + 0.47), movable=False, brush=wash, pen=pg.mkPen(None))
                self.addItem(mark, ignoreBounds=True)
        level = [0.0] * n
        gap = pg.mkPen(qcolor(t.panel), width=1)
        rest = qcolor(t.muted)
        shown = list(self.colours) + [None]  # None: all the holdings without a colour of their own
        for expected in (False, True):
            for key in shown:
                heights = [sum(v[expected] for k, v in p.items() if (k == key if key else k not in self.colours))
                           for _, p in self.parts]
                if not any(heights):
                    continue
                colour = self.colours.get(key, rest)
                brush = QBrush(colour, Qt.BrushStyle.BDiagPattern) if expected else QBrush(colour)
                pen = pg.mkPen(colour, width=1) if expected else gap
                xs = [i for i, h in enumerate(heights) if h]
                self.addItem(pg.BarGraphItem(x=xs, y0=[level[i] for i in xs], height=[heights[i] for i in xs],
                                             width=width, brush=brush, pen=pen,
                                             name=f"{key or 'Others'} {'expected' if expected else 'paid'}"))
                level = [a + h for a, h in zip(level, heights, strict=True)]
        if any(self.before):
            xs = [x for i in range(n) for x in (i - 0.36, i + 0.36)]
            ys = [v or float("nan") for v in self.before for _ in range(2)]
            self.addItem(pg.PlotDataItem(xs, ys, connect="pairs", pen=pg.mkPen(qcolor(t.text), width=2),
                                         name=f"Same month of {self.year - 1}"))
        every = max(1, -(-n // 12))
        for i, v in enumerate(level):
            if v and i % every == 0:
                text = pg.TextItem(f"{v:,.0f}" if v >= 10 else f"{v:,.1f}", color=qcolor(t.text), anchor=(0.5, 1))
                self.addItem(text, ignoreBounds=True)
                text.setPos(i, max(v, self.before[i] if self.before and abs(self.before[i] - v) < top * 0.07 else 0))
        self.getAxis("bottom").setTicks([[(i, self.label(s)) for i, (s, _) in enumerate(self.parts) if i % every == 0]])
        self.setXRange(-0.5, n - 0.5, padding=0)
        self.setYRange(0, top * 1.16, padding=0)

    def tip(self, point) -> str:
        i = round(point.x())
        if not 0 <= i < len(self.parts):
            return ""
        slot, parts = self.parts[i]
        head = f"{MONTHS[slot - 1]} {self.year}" if self.year is not None else str(slot)
        lines = [f"<b>{head}: {sum(a + b for a, b in parts.values()):,.2f}</b>"]
        rest = [k for k in parts if k not in self.colours]
        for i_due, word in enumerate(("paid", "expected")):
            sums = [(k, parts[k][i_due]) for k in self.colours if k in parts]
            sums.append(("Others", sum(parts[k][i_due] for k in rest)))
            lines += [f"{escape(k)} {word}: {v:,.2f}" for k, v in sums if v]
        if rest:
            lines.append(f"Others are {escape(', '.join(rest[:6]))}" + (f" and {len(rest) - 6} more" if len(rest) > 6 else ""))
        if any(self.before):
            lines.append(f"Same month of {self.year - 1}: {self.before[i]:,.2f}")
        return "<br>".join(lines)

    def _pick(self, slot: int | None):
        self.slot = slot
        self.redraw()
        self.picked.emit(slot)

    def mouseReleaseEvent(self, ev):
        super().mouseReleaseEvent(ev)
        if ev.button() != Qt.MouseButton.LeftButton or not self.parts:
            return
        i = round(self.plotItem.vb.mapSceneToView(self.mapToScene(ev.position().toPoint())).x())
        if 0 <= i < len(self.parts):
            self._pick(None if self.parts[i][0] == self.slot else self.parts[i][0])

    def keyPressEvent(self, ev):
        slots = [s for s, _ in self.parts]
        step = {Qt.Key.Key_Left: -1, Qt.Key.Key_Right: 1}.get(ev.key())
        if step and slots:
            at = slots.index(self.slot) + step if self.slot in slots else (0 if step > 0 else len(slots) - 1)
            self._pick(slots[max(0, min(len(slots) - 1, at))])
        elif ev.key() == Qt.Key.Key_Escape and self.slot is not None:
            self._pick(None)
        else:
            super().keyPressEvent(ev)


class ShareDelegate(QStyledItemDelegate):
    """A share as a bar in its holding's colour with the percentage behind it."""

    def __init__(self, page: HistoryPage):
        super().__init__(page)
        self.page = page

    def paint(self, painter, option, index):
        self.initStyleOption(option, index)
        text, option.text = option.text, ""
        style = option.widget.style()
        style.drawControl(QStyle.ControlElement.CE_ItemViewItem, option, painter, option.widget)
        share = index.data(Qt.ItemDataRole.UserRole) or 0.0
        key = index.sibling(index.row(), 0).data(Qt.ItemDataRole.UserRole)
        r = option.rect.adjusted(6, 0, -6, 0)
        room = r.width() - 46
        painter.save()
        painter.setRenderHint(QPainter.RenderHint.Antialiasing)
        painter.setPen(Qt.PenStyle.NoPen)
        painter.setBrush(self.page.colour(key))
        w = max(2.0, room * share / max(self.page.top_share, 1e-9))
        painter.drawRoundedRect(QRectF(r.left(), r.center().y() - 2.5, w, 6), 2, 2)
        painter.setPen(option.palette.text().color())
        painter.drawText(QRectF(r.left() + w + 8, r.top(), 44, r.height()),
                         int(Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter), text)
        painter.restore()

    def sizeHint(self, option, index):
        return QSize(150, super().sizeHint(option, index).height())


class HistoryPage(QStackedWidget):
    """Dividends by month and by holding (#462): the bars of a year, and below them what each holding brought. A
    clicked month, or a chosen holding, turns the table into its single payments."""

    def __init__(self, themes: ThemeManager):
        super().__init__()
        from tradebot.gui.dividends import segmented  # imports this module
        from tradebot.gui.views import DataFrameModel, _table  # views imports dividends

        self.themes = themes
        self.sources: dict[str, list[dv.Payment]] = {}
        self.today = date.today()
        self.base = ""
        self.missing: list[str] = []
        self.year: int | None = self.today.year
        self.slot: int | None = None
        self.top_share = 0.0
        self._palette: dict[str, QColor] = {}
        self.empty = EmptyState(themes, "wallet", "No dated transactions", NO_HISTORY)

        self.years = QComboBox(accessibleName="Year", toolTip="The year to show, or all of them side by side")
        self.holding = QComboBox(accessibleName="Holding", toolTip="Only one stock or ETF, with each of its payments")
        self.holding.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)
        self.holding.setMinimumContentsLength(14)
        self.kind_box, self.kind = segmented("Net", "Gross", "Entitled")
        for i, tip in enumerate(("What reached your account, after tax", "The same payments before tax",
                                 "Before tax, by the shares you held on each ex-date, on that date: also what no "
                                 "broker's file has")):
            self.kind.button(i).setToolTip(tip)
        self.tools = QWidget()
        tools = QHBoxLayout(self.tools)
        tools.setContentsMargins(0, 0, 0, 0)
        tools.setSpacing(8)
        for w in (self.years, self.holding, self.kind_box):
            tools.addWidget(w)

        self.total = QLabel(objectName="KpiValue")
        self.headline = QLabel(wordWrap=True)
        self.legend = QLabel()
        self.plot = PaymentBars(themes)
        head = QHBoxLayout()
        head.setSpacing(12)
        head.addWidget(self.total)
        head.addWidget(self.headline, 1)
        head.addWidget(self.legend)
        chart = card()
        chart.layout().addLayout(head)
        chart.layout().addWidget(self.plot, 1)
        chart.setMinimumHeight(290)

        self.title = QLabel()
        self.back = QToolButton(text="All holdings", autoRaise=True)
        self.back.setToolTip("Back to what every holding paid")
        row = QHBoxLayout()
        row.addWidget(self.title, 1)
        row.addWidget(self.back)
        money = "{:,.2f}".format
        signed = _signed({"change"}, themes)
        self.model = DataFrameModel(formats={
            **dict.fromkeys(("gross", "tax", "net", "entitled", "expected", "year before"), money),
            "per share": "{:,.4g}".format, "shares": "{:,.6g}".format, "share": "{:.0%}".format,
            "change": "{:+.0%}".format}, colors=signed)
        self.table = _table(self.model)
        self.table.setMinimumHeight(150)
        self.note = QLabel(objectName="Muted", wordWrap=True)
        self._symbols = install_symbol_column(self.table, 0, themes, name_of=self._name, width=None)
        self._shares = ShareDelegate(self)
        box = card()
        box.layout().addLayout(row)
        box.layout().addWidget(self.table, 1)
        box.layout().addWidget(self.note)
        box.setMinimumHeight(290)

        page = QWidget()
        lay = QVBoxLayout(page)
        lay.setContentsMargins(0, 12, 0, 0)
        lay.setSpacing(12)
        lay.addWidget(chart, 5)
        lay.addWidget(box, 5)
        self.addWidget(self.empty)
        self.addWidget(page)

        self.years.currentIndexChanged.connect(self._year_picked)
        self.holding.currentIndexChanged.connect(lambda _: self.refresh())
        self.kind.idClicked.connect(self._kind_picked)
        self.plot.picked.connect(self._slot_picked)
        self.back.clicked.connect(self._all_holdings)
        self.table.doubleClicked.connect(self._row_opened)
        themes.changed.connect(lambda _: self.refresh())

    # -- data --------------------------------------------------------------------------------------------------
    def set_data(self, received: list[dv.Payment], entitled: list[dv.Payment], missing: list[str], today: date,
                 currency: str = ""):
        """The two lists with what each still expects. Payments in another ``currency`` had no exchange rate: they are
        named, not added in."""
        self.today, self.missing, self.base = today, missing, currency
        self.sources = {"received": received, "entitled": entitled}
        booked = [any(not p.expected for p in ps) for ps in self.sources.values()]
        self.setCurrentIndex(1 if any(booked) else 0)
        for i, on in ((0, booked[0]), (1, booked[0]), (2, booked[1])):
            self.kind.button(i).setEnabled(on)
        if any(booked) and not self.kind.checkedButton().isEnabled():
            self.kind.button(0 if booked[0] else 2).setChecked(True)
        self._fill_choices()
        self.refresh()

    @property
    def gross(self) -> bool:
        return self.kind.checkedId() != 0

    @property
    def entitled(self) -> bool:
        return self.kind.checkedId() == 2

    def _all(self) -> list[dv.Payment]:
        return self.sources.get("entitled" if self.entitled else "received", [])

    def payments(self) -> list[dv.Payment]:
        """The payments shown, of the chosen holding when there is one."""
        only = self.holding.currentData()
        return [p for p in self._amounts() if only is None or p.key == only]

    @property
    def currency(self) -> str:
        """The portfolio's currency, or the one most payments have when no rate is known at all."""
        have = Counter(p.currency for p in self._all())
        return self.base if not self.base or self.base in have or not have else have.most_common(1)[0][0]

    def _amounts(self) -> list[dv.Payment]:
        """The payments that can be added up: those in :attr:`currency`."""
        cur = self.currency
        return [p for p in self._all() if not cur or p.currency == cur]

    def _fill_choices(self):
        every = [p for ps in self.sources.values() for p in ps]
        years = sorted({p.day.year for p in every} | {self.today.year}, reverse=True)
        names = {p.key: p.name for p in every}
        for combo, items in ((self.years, [*((str(y), y) for y in years), ("All years", None)]),
                             (self.holding, [("All holdings", None), *((k, k) for k in sorted(names, key=str.casefold))])):
            was = combo.currentData() if combo.count() else (self.year if combo is self.years else None)
            combo.blockSignals(True)
            combo.clear()
            for text, data in items:
                combo.addItem(text, data)
            combo.setCurrentIndex(max(0, next((i for i, (_, d) in enumerate(items) if d == was), 0)))
            combo.blockSignals(False)
        self.year = self.years.currentData()
        self._rank()

    def _rank(self):
        # a holding keeps its colour in every year: by what it paid over all of them
        by_total = dv.payers(self._amounts(), None, self.today, True)
        self._ranked = [h.key for h in by_total]

    def colour(self, key: str | None) -> QColor:
        return self._palette.get(key, qcolor(self.themes.current.muted))

    # -- the choices -------------------------------------------------------------------------------------------
    def _year_picked(self, _):
        self.year, self.slot = self.years.currentData(), None
        self.refresh()

    def _slot_picked(self, slot: int | None):
        self.slot = slot
        self._fill_table()

    def _kind_picked(self, _):
        self._rank()  # other payments, other sums
        self.refresh()

    def _all_holdings(self):
        self.slot = None
        self.holding.blockSignals(True)
        self.holding.setCurrentIndex(0)
        self.holding.blockSignals(False)
        self.refresh()

    def _row_opened(self, index):
        key = index.sibling(index.row(), 0).data(Qt.ItemDataRole.UserRole)
        i = self.holding.findData(key)
        if i > 0:
            self.holding.setCurrentIndex(i)

    # -- showing it --------------------------------------------------------------------------------------------
    def refresh(self):
        t = self.themes.current
        self._palette = {k: qcolor(c) for k, c in zip(getattr(self, "_ranked", []), t.series, strict=False)}
        ps, year, only = self.payments(), self.year, self.holding.currentData()
        if only is not None:
            self._palette.setdefault(only, qcolor(t.accent))
        parts = dv.bar_parts(ps, year, self.gross)
        before = [] if year is None else [sum(a for a, _ in p.values()) for _, p in dv.bar_parts(ps, year - 1, self.gross)]
        shown = {k for _, p in parts for k in p}
        self.plot.set_parts(parts, before, {k: c for k, c in self._palette.items() if k in shown}, year, self.slot)
        paid = sum(p.amount(self.gross) for p in ps if not p.expected and year in (None, p.day.year))
        due = sum(p.amount(self.gross) for p in ps if p.expected and year in (None, p.day.year))
        what, tax = "entitled" if self.entitled else "paid", "before tax" if self.gross else "after tax"
        self.total.setText(f"{paid:,.2f}")
        when = "in all years" if year is None else f"so far in {year}" if year == self.today.year else f"in {year}"
        text = f"<span style='color:{t.muted}'>{escape(self.currency)} {what} {when}, {tax}</span>"
        if year is not None:
            was = dv.paid_before(ps, year, self.today, self.gross)
            if was > 0:
                c = paid / was - 1
                colour = t.up if c > 0 else t.down if c < 0 else t.muted
                than = f"{year - 1} up to this day" if year == self.today.year else f"{year - 1}"
                text += (f" &nbsp;<span style='color:{colour}'>{up_down_mark(c) + ' ' if c else ''}{c * 100:+.1f} %</span>"
                         f"<span style='color:{t.muted}'> against {than}</span>")
            months = self.today.month if year == self.today.year else 12
            text += f"<span style='color:{t.muted}'> &nbsp;·&nbsp; {paid / months:,.2f} a month on average</span>"
        self.headline.setText(text)
        keys = []
        if due:
            keys.append(f"▨ expected {due:,.2f}")
        if any(before):
            keys.append(f"<span style='color:{t.text}'><b>—</b></span> {year - 1}")
        if any(k not in self._palette for k in shown):
            keys.append("<span>■</span> others")
        self.legend.setText(f"<span style='color:{t.muted}'>{' &nbsp; '.join(keys)}</span>")
        self._fill_table()

    def _name(self, index, symbol: str) -> str:
        return NAMES.name(symbol) or self._names.get(index.data(Qt.ItemDataRole.UserRole), "")

    def _fill_table(self):
        ps, year = self.payments(), self.year
        only = self.holding.currentData()
        self._names = {p.key: p.name for p in ps if p.name and p.name != p.key}
        single = only is not None or self.slot is not None
        self.back.setVisible(single)
        scope = str(year) if year is not None else "all years"
        if single:
            slot_year = year if year is not None else self.slot
            mine = [p for p in ps if slot_year in (None, p.day.year)
                    and (self.slot is None or year is None or p.day.month == self.slot)]
            when = scope if self.slot is None else f"{MONTH_NAMES[self.slot - 1]} {year}" if year is not None else str(self.slot)
            total = sum(p.amount(self.gross) for p in mine)
            self.title.setText(f"{escape(only) + ', ' if only else 'Payments in '}{when}: {total:,.2f}")
            amounts = (lambda p: {"entitled": p.gross}) if self.entitled else (
                lambda p: {"gross": p.gross, "tax": p.tax, "net": p.net})
            rows = [{"holding": p.key, "day": f"{p.day:%Y-%m-%d}" + (" expected" if p.expected else ""), "shares": p.shares,
                     "per share": p.per_share, **amounts(p)} for p in sorted(mine, key=lambda p: p.day, reverse=True)]
            columns = ["holding", "day", "shares", "per share", *(["entitled"] if self.entitled else ["gross", "tax", "net"])]
        else:
            self.title.setText(f"Who paid in {scope}")
            found = dv.payers(ps, year, self.today, self.gross)
            whole = sum((h.gross if self.gross else h.net) + h.expected for h in found) or 1.0
            due = any(h.expected for h in found)
            rows = []
            for h in found:
                paid = h.gross if self.gross else h.net
                r = {"holding": h.key, "payments": h.count}
                r |= {"entitled": h.gross} if self.entitled else {"gross": h.gross, "tax": h.gross - h.net, "net": h.net}
                if due:
                    r["expected"] = h.expected or None
                r["share"] = (paid + h.expected) / whole
                if year is not None:
                    r |= {"year before": h.before or None, "change": paid / h.before - 1 if h.before else None}
                rows.append(r)
            columns = ["holding", "payments", *(["entitled"] if self.entitled else ["gross", "tax", "net"]),
                       *(["expected"] if due else []), "share", *(["year before", "change"] if year is not None else [])]
        frame = pd.DataFrame(rows, columns=columns)
        self.top_share = max(frame["share"], default=0.0) if "share" in frame else 0.0
        self.model.set_frame(frame)
        for i, name in enumerate(columns[1:], 1):
            self.table.setItemDelegateForColumn(i, self._shares if name == "share" else None)
        head = self.table.horizontalHeader()  # the largest (or newest) first, as filled
        head.blockSignals(True)  # clearing the arrow would sort by the first column
        head.setSortIndicator(-1, Qt.SortOrder.AscendingOrder)
        head.blockSignals(False)
        self._fit_columns()
        self._note()

    def _fit_columns(self):
        """The holding takes the room that is left; without any the table scrolls sideways."""
        head = self.table.horizontalHeader()
        if not head.count():
            return
        head.setSectionResizeMode(QHeaderView.ResizeMode.ResizeToContents)
        rest = sum(head.sectionSize(i) for i in range(1, head.count()))
        if self.table.viewport().width() - rest >= CELL_WIDTH:
            head.setSectionResizeMode(0, QHeaderView.ResizeMode.Stretch)

    def resizeEvent(self, ev):
        super().resizeEvent(ev)
        self._fit_columns()

    def _note(self):
        parts = []
        if self.entitled:
            parts.append("Entitled: Yahoo's dividend per share times the shares held the day before each ex-date, before "
                         "tax and on the ex-date, sold securities included.")
            if self.missing:
                parts.append(f"No dividend data for {', '.join(self.missing)}: not counted here.")
        else:
            parts.append("What the broker booked, on the day it paid.")
        if any(p.expected for p in self.payments()):
            parts.append("Expected: announced, or estimated from the usual gap" + (
                "." if self.gross else ", after the tax rate of the holding's last payment."))
        cur = self.currency
        other = sorted({f"{p.key} ({p.currency})" for p in self._all() if cur and p.currency != cur})
        if other:
            parts.append(f"Without an exchange rate, not added in: {', '.join(other)}.")
        self.note.setText(" ".join(parts))


def _signed(columns: set[str], themes: ThemeManager):
    from tradebot.gui.views import _signed_color  # views imports this module

    return _signed_color(themes, columns)


class GrowthPage(QWidget):
    """Each holding's dividend growth, the portfolio's average, and the projection."""

    def __init__(self, themes: ThemeManager):
        super().__init__()
        from tradebot.gui.dividends import segmented
        from tradebot.gui.views import DataFrameModel, _table

        self.themes = themes
        self.growths: dict[str, dv.Growth] = {}
        self.income: dict[str, float] = {}
        self.today = date.today()
        self.model = DataFrameModel(colors=self._colour)
        table = _table(self.model)
        seg, self.period = segmented(*(f"{n} years" for n in dv.PERIODS))
        self.period.button(1).setChecked(True)  # 10 years
        self.period.idClicked.connect(lambda _: self._project())
        self.years = QSpinBox(minimum=1, maximum=30, value=10, suffix=" years ahead")
        self.years.valueChanged.connect(lambda _: self._project())
        self.plot = _plot()
        self.summary = QLabel(objectName="Muted", wordWrap=True)
        self.summary.setTextFormat(Qt.TextFormat.RichText)
        head = QHBoxLayout()
        head.addWidget(QLabel("Projection: each dividend growing at its average of the last"))
        head.addWidget(seg)
        head.addStretch()
        head.addWidget(self.years)
        projection = card()
        projection.layout().addLayout(head)
        projection.layout().addWidget(self.plot, 1)
        projection.layout().addWidget(self.summary)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 12, 0, 0)
        lay.setSpacing(12)
        table.setMinimumHeight(190)  # the holdings and the portfolio row stay readable
        lay.addWidget(
            card(
                QLabel("Dividend growth: dividend per share by year, average yearly growth"), table
            ),
            2,
        )
        lay.addWidget(projection, 3)
        themes.changed.connect(lambda _: self._project())

    def _colour(self, col, value):
        if col.endswith("years") and isinstance(value, str) and value[:1] in "▲▼":
            t = self.themes.current
            return qcolor(t.up if value.startswith("▲") else t.down)
        return None

    def set_data(self, growths: dict[str, dv.Growth], income: dict[str, float], today: date):
        self.growths, self.income, self.today = growths, income, today
        rows = []
        for s, g in sorted(growths.items(), key=lambda kv: -income.get(kv[0], 0.0)):
            last = max(g.dps) if g.dps else None
            rows.append(
                {
                    "symbol": s,
                    "since": str(min(g.dps)) if g.dps else chr(0x2013),
                    "last year": f"{g.dps[last]:.4g} ({last})" if last else "no dividends",
                    **{f"{n} years": rate_text(g.rates[n]) for n in dv.PERIODS},
                }
            )
        rows.append(
            {
                "symbol": "Portfolio",
                "since": "",
                "last year": "weighted by income",
                **{
                    f"{n} years": rate_text(dv.average_growth(growths.values(), income, n))
                    for n in dv.PERIODS
                },
            }
        )
        self.model.set_frame(pd.DataFrame(rows))
        self._project()

    def _project(self):
        t = self.themes.current
        _style(self.plot, t)
        self.plot.clear()
        if not self.income:
            self.summary.setText("Load the portfolio to project its dividends.")
            return
        period = dv.PERIODS[self.period.checkedId()]
        rows, assumed = dv.projection(
            self.income, self.growths, period, self.years.value(), self.today
        )
        xs = list(range(len(rows)))
        self.plot.addItem(
            pg.BarGraphItem(
                x=xs,
                height=[r.total for r in rows],
                width=0.6,
                name="Projected",
                brush=qcolor(t.accent),
                pen=pg.mkPen(None),
            )
        )
        step = max(1, len(rows) // 10)
        ticks = [(x, str(r.year)) for x, r in zip(xs, rows, strict=True)]
        self.plot.getAxis("bottom").setTicks([ticks[::step]])
        self.plot.setXRange(-0.6, len(xs) - 0.4, padding=0)
        self.plot.setYRange(0, max(r.total for r in rows) * 1.08 or 1, padding=0)
        now, end = sum(self.income.values()), rows[-1]
        change = end.total / now - 1 if now else 0.0
        colour = t.up if change > 0 else t.down if change < 0 else t.muted
        text = (
            f"{end.year}: <b>{end.total:,.2f}</b> a year, <span style='color:{colour}'>"
            f"{up_down_mark(change) + ' ' if change else ''}{change * 100:+.1f} %</span> "
            f"on today's {now:,.2f}."
        )
        if assumed:
            text += (
                f" Less than {period} years of history, grown at the portfolio's average: "
                f"{', '.join(assumed)}."
            )
        self.summary.setText(f"{text} {DISCLAIMER}")
