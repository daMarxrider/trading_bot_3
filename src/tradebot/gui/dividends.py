# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Dividends tab of the Portfolio page (#270, mockup B): income KPIs, the dividends received
per month or year (net and tax, this year against last), the upcoming ex-dates with the expected
payments, and income and received per holding. The figures come from :mod:`tradebot.dividends`."""

from __future__ import annotations

from datetime import date

import pandas as pd
import pyqtgraph as pg
from PyQt6.QtCore import Qt, pyqtSignal
from PyQt6.QtWidgets import (
    QBoxLayout,
    QButtonGroup,
    QFrame,
    QHBoxLayout,
    QHeaderView,
    QLabel,
    QScrollArea,
    QStackedWidget,
    QTableView,
    QToolButton,
    QVBoxLayout,
    QWidget,
)

from tradebot import dividends as dv
from tradebot.gui.common import EmptyState, Kpi, card, kpi_strip, pct, up_down_mark
from tradebot.gui.dividend_history import MONTHS, GrowthPage, HistoryPage
from tradebot.gui.springs import SegmentKnob
from tradebot.gui.symbol_cell import SymbolLabel, install_symbol_column
from tradebot.gui.theme import ThemeManager, plot_background, qcolor

DASH, TIMES = chr(0x2013), chr(0xD7)  #: en dash for a missing figure; the "x" of "0.51 USD x 25"
SYMBOLS = {"EUR": "€", "USD": "$", "GBP": "£"}
NO_RECEIVED = ("Dividends received come from your broker's transaction export. For Scalable "
               "Capital, export it in the web broker (Transactions, Export CSV) and set it as "
               "Transactions CSV in Settings, Brokers.")


def money(v: float, currency: str = "") -> str:
    sign = SYMBOLS.get(currency)
    return f"{sign}{v:,.2f}" if sign else f"{v:,.2f} {currency}".rstrip()


def change_html(now: float, before: float, t, since: str) -> str:
    """``▲ +16.6 % vs 2025`` in the up or down colour; muted when there is nothing to compare."""
    if before <= 0:
        return f"<span style='color:{t.muted}'>nothing received by now in {since}</span>"
    c = now / before - 1
    colour = t.up if c > 0 else t.down if c < 0 else t.muted
    mark = up_down_mark(c) + " " if c else ""
    return (f"<span style='color:{colour}'>{mark}{c * 100:+.1f} %</span>"
            f"<span style='color:{t.muted}'> vs {since}</span>")


def segmented(*labels: str) -> tuple[QFrame, QButtonGroup]:
    """Exclusive buttons in one outlined row (Month | Year); the group's ids are the indices."""
    frame = QFrame(objectName="Segmented")
    row = QHBoxLayout(frame)
    row.setContentsMargins(0, 0, 0, 0)
    row.setSpacing(0)
    group = QButtonGroup(frame)
    for i, text in enumerate(labels):
        b = QToolButton(text=text, checkable=True, checked=i == 0)
        group.addButton(b, i)
        row.addWidget(b)
    SegmentKnob(frame, group)  # slides under the checked button in Rune Vibrancy (#376)
    return frame, group


def fit_columns(table: QTableView) -> QTableView:
    """Columns as wide as their content, the first one taking the rest: a narrow window scrolls
    the table sideways instead of cutting the headers."""
    head = table.horizontalHeader()
    head.setSectionResizeMode(QHeaderView.ResizeMode.ResizeToContents)
    head.setSectionResizeMode(0, QHeaderView.ResizeMode.Stretch)
    head.setStretchLastSection(True)
    return table


class ReceivedChart(pg.PlotWidget):
    """Received per month (this year against last, net with the tax stacked on top) or per year."""

    def __init__(self, themes: ThemeManager):
        super().__init__(axisItems={"right": pg.AxisItem("right")})
        self.themes = themes
        self.dists: list[dv.Distribution] = []
        self.today = date.today()
        self.by = "month"
        self.hideAxis("left")
        self.showAxis("right")
        self.setMenuEnabled(False)
        self.setMouseEnabled(False, False)
        self.hideButtons()
        self.setMinimumHeight(200)
        themes.changed.connect(lambda _: self.redraw())

    def set_data(self, dists: list[dv.Distribution], today: date):
        self.dists, self.today = dists, today
        self.redraw()

    def set_by(self, by: str):
        self.by = by
        self.redraw()

    def bars(self) -> tuple[list[str], list[tuple[float, float, float]]]:
        """Labels and ``(last year net, net, tax)`` per month of this year, or ``(0, net, tax)``
        per year."""
        if self.by == "year":
            rows = dv.received_by(self.dists, "year")
            years: dict[str, list[float]] = {}
            for r in rows:  # summed over currencies: one bar per year
                y = years.setdefault(r.key, [0.0, 0.0])
                y[0] += r.net
                y[1] += r.tax
            return list(years), [(0.0, n, tx) for n, tx in years.values()]
        months = {r.key: r for r in dv.received_by(self.dists, "month")}
        y = self.today.year

        def net(key):
            return months[key].net if key in months else 0.0

        out = []
        for m in range(1, 13):
            key, last = f"{y}-{m:02d}", f"{y - 1}-{m:02d}"
            out.append((net(last), net(key), months[key].tax if key in months else 0.0))
        return list(MONTHS), out

    def redraw(self):
        t = self.themes.current
        plot_background(self, t)
        for name in ("right", "bottom"):
            self.getAxis(name).setTextPen(pg.mkPen(qcolor(t.muted)))
            self.getAxis(name).setPen(pg.mkPen(qcolor(t.panel_border)))
        self.clear()
        labels, values = self.bars()
        two = self.by == "month"
        width = 0.36 if two else 0.6
        off = width / 2 + 0.02 if two else 0.0
        last, tax = qcolor(t.muted), qcolor(t.muted)
        last.setAlpha(70)
        tax.setAlpha(150)
        xs = list(range(len(values)))
        if two:
            self.addItem(pg.BarGraphItem(x=[x - off for x in xs], height=[v[0] for v in values],
                                         width=width, brush=last, name="Last year", pen=pg.mkPen(None)))
        net = [v[1] for v in values]
        self.addItem(pg.BarGraphItem(x=[x + off for x in xs], height=net, width=width, name="Net",
                                     brush=qcolor(t.accent), pen=pg.mkPen(None)))
        self.addItem(pg.BarGraphItem(x=[x + off for x in xs], y0=net, height=[v[2] for v in values],
                                     width=width, brush=tax, name="Tax", pen=pg.mkPen(None)))
        self.getAxis("bottom").setTicks([list(enumerate(labels))])
        top = max([v[0] for v in values] + [v[1] + v[2] for v in values] + [1.0])
        self.setXRange(-0.6, len(values) - 0.4, padding=0)
        self.setYRange(0, top * 1.08, padding=0)

    def legend_html(self) -> str:
        t = self.themes.current

        def key(colour, alpha, text):
            c = qcolor(colour)
            c.setAlpha(alpha)
            rgba = f"rgba({c.red()},{c.green()},{c.blue()},{alpha / 255:.2f})"
            return f"<span style='color:{rgba}'>■</span> {text}"

        y = self.today.year
        parts = [key(t.muted, 70, str(y - 1))] if self.by == "month" else []
        parts += [key(t.accent, 255, f"Net {y}" if self.by == "month" else "Net"),
                  key(t.muted, 150, "Tax")]
        return f"<span style='color:{t.muted}'>{' &nbsp; '.join(parts)}</span>"


class UpcomingList(QScrollArea):
    """The next ex-dividend dates: a date tile (dashed when estimated), what and how much."""

    def __init__(self, themes: ThemeManager):
        super().__init__(objectName="Pane")
        self.themes = themes
        self.setWidgetResizable(True)
        self.setFrameShape(QFrame.Shape.NoFrame)
        self.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.body = QWidget()
        self.rows = QVBoxLayout(self.body)
        self.rows.setContentsMargins(0, 0, 0, 0)
        self.rows.setSpacing(0)
        self.setWidget(self.body)
        self.body.setAutoFillBackground(False)
        self.items: list[dv.Upcoming] = []
        themes.changed.connect(lambda _: self.set_items(self.items))

    def set_items(self, items: list[dv.Upcoming]):
        self.items = items
        while self.rows.count():
            w = self.rows.takeAt(0).widget()
            if w:
                w.setParent(None)
                w.deleteLater()
        t = self.themes.current
        for u in items:
            self.rows.addWidget(self._row(u, t))
        if not items:
            self.rows.addWidget(QLabel("No ex-dividend dates in the next 90 days.",
                                       objectName="Muted", wordWrap=True))
        self.rows.addStretch()

    def _row(self, u: dv.Upcoming, t) -> QWidget:
        n = u.next
        row = QWidget()
        lay = QHBoxLayout(row)
        lay.setContentsMargins(4, 6, 4, 6)
        lay.setSpacing(12)
        tile = QLabel(objectName="DateTile", alignment=Qt.AlignmentFlag.AlignCenter)
        tile.setProperty("estimated", n.estimated)
        tile.setText(f"<span style='font-size:16px;font-weight:600'>{n.ex_day.day}</span><br>"
                     f"<span style='color:{t.muted};font-size:11px'>"
                     f"{MONTHS[n.ex_day.month - 1].upper()}{' ~' if n.estimated else ''}</span>")
        tile.setFixedWidth(52)
        tile.setToolTip("Estimated from the payment history" if n.estimated else "Announced")
        per = f"{n.per_share:.4g} {u.currency}".strip() if n.per_share else "amount unknown"
        pay = (f"paid {n.pay_day.day} {MONTHS[n.pay_day.month - 1]}" if n.pay_day
               else "pay date not announced")
        mid = QWidget()  # the symbol (name beneath it, #310), then what is paid when
        mid_lay = QVBoxLayout(mid)
        mid_lay.setContentsMargins(0, 0, 0, 0)
        mid_lay.setSpacing(0)
        mid_lay.addWidget(SymbolLabel(self.themes, u.symbol))
        detail = QLabel(f"<span style='color:{t.muted};font-size:12px'>"
                        f"ex-dividend · {per} {TIMES} {u.shares:g} · {pay}</span>")
        detail.setWordWrap(True)  # wraps in a narrow card instead of pushing the amount out
        detail.setMinimumWidth(0)
        mid_lay.addWidget(detail)
        mid.setMinimumWidth(0)
        amount = money(u.amount, u.currency) if u.amount else DASH
        right = QLabel(f"<span style='font-size:14px;font-weight:500'>{amount}</span><br>"
                       f"<span style='color:{t.muted};font-size:12px'>"
                       f"{'estimated' if n.estimated else 'expected'}</span>",
                       alignment=Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        lay.addWidget(tile)
        lay.addWidget(mid, 1)
        lay.addWidget(right)
        return row


class DividendsView(QWidget):
    """The Dividends tab; fill it with :meth:`set_data`."""

    open_symbol = pyqtSignal(str)

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes = themes
        self._last: tuple | None = None
        #: :class:`~tradebot.portfolio_prices.PriceRules` of the loaded portfolio (#347)
        self.rules = None
        self.kpis = {k: Kpi(label, note) for k, label, note in (
            ("income", "Income per year", "expected, before tax"),
            ("current", "Current yield", "forward dividend / price"),
            ("trailing", "Trailing yield", "paid in the last 12 months"),
            ("yoc", "Yield on cost", "forward dividend / avg cost"),
            ("received", "Received this year, net", DASH))}
        self.kpis["received"].note.setTextFormat(Qt.TextFormat.RichText)
        top = QHBoxLayout()
        top.setSpacing(12)
        top.addWidget(self._received_card(), 1)
        top.addWidget(self._upcoming_card())
        bottom = QHBoxLayout()
        bottom.setSpacing(12)
        income, per_holding = self._tables()
        bottom.addWidget(income, 2)
        bottom.addWidget(per_holding, 1)
        body = QWidget()
        lay = QVBoxLayout(body)
        lay.setContentsMargins(0, 8, 0, 0)
        lay.setSpacing(12)
        lay.addWidget(kpi_strip(self.kpis.values()))
        lay.addLayout(top, 3)
        lay.addLayout(bottom, 2)
        scroll = QScrollArea(objectName="Pane")  # a small window scrolls instead of crushing cards
        scroll.setWidgetResizable(True)
        scroll.setFrameShape(QFrame.Shape.NoFrame)
        scroll.setWidget(body)
        body.setAutoFillBackground(False)
        # Overview | History | Growth & projection (#270, the user's pick)
        self.history = HistoryPage(themes)
        self.growth = GrowthPage(themes)
        seg, self.views = segmented("Overview", "History", "Growth && projection")  # && shows "&"
        self.stack = QStackedWidget()
        self.stack.addWidget(scroll)
        for page in (self.history, self.growth):  # these scroll in a small window too
            pane = QScrollArea(objectName="Pane", widgetResizable=True)
            pane.setFrameShape(QFrame.Shape.NoFrame)
            pane.setWidget(page)
            page.setAutoFillBackground(False)
            self.stack.addWidget(pane)
        self.views.idClicked.connect(self.stack.setCurrentIndex)
        self.history.setMinimumHeight(610)
        outer = QVBoxLayout(self)
        outer.setContentsMargins(0, 12, 0, 0)
        self.bar = QBoxLayout(QBoxLayout.Direction.LeftToRight)  # the History's choices beside the pages, below when narrow
        self.bar.addWidget(seg, 0, Qt.AlignmentFlag.AlignLeft)
        self.bar.addStretch(1)
        self.bar.addWidget(self.history.tools, 0, Qt.AlignmentFlag.AlignLeft)
        self.history.tools.hide()
        self.stack.currentChanged.connect(lambda _: self._show_tools())
        self.history.currentChanged.connect(lambda _: self._show_tools())
        outer.addLayout(self.bar)
        outer.addWidget(self.stack, 1)
        themes.changed.connect(lambda _: self._last and self.set_data(*self._last))
        self._refresh_legend()

    def _show_tools(self):
        self.history.tools.setVisible(self.stack.currentIndex() == 1 and self.history.currentIndex() == 1)

    def resizeEvent(self, ev):
        super().resizeEvent(ev)
        wide = self.width() >= 900
        self.bar.setDirection(QBoxLayout.Direction.LeftToRight if wide else QBoxLayout.Direction.TopToBottom)

    def _received_card(self) -> QFrame:
        self.chart = ReceivedChart(self.themes)
        self.legend = QLabel()
        seg, self.by = segmented("Month", "Year")
        self.by.idClicked.connect(lambda i: self._set_by(("month", "year")[i]))
        head = QHBoxLayout()
        head.addWidget(QLabel("Received"))
        self.received_note = QLabel(objectName="Muted")
        head.addWidget(self.received_note, 1)
        head.addWidget(seg)
        chart_box = QWidget()
        cl = QVBoxLayout(chart_box)
        cl.setContentsMargins(0, 0, 0, 0)
        cl.addWidget(self.chart, 1)
        cl.addWidget(self.legend)
        self.no_received = EmptyState(self.themes, "wallet", "No dividends received yet",
                                      NO_RECEIVED)
        self.received_stack = QStackedWidget()
        self.received_stack.addWidget(self.no_received)
        self.received_stack.addWidget(chart_box)
        box = card()
        box.layout().addLayout(head)
        box.layout().addWidget(self.received_stack, 1)
        box.setMinimumHeight(300)
        return box

    def _upcoming_card(self) -> QFrame:
        self.upcoming = UpcomingList(self.themes)
        head = QHBoxLayout()
        head.addWidget(QLabel("Upcoming"))
        head.addStretch()
        head.addWidget(QLabel("next 90 days", objectName="Muted"))
        box = card()
        box.layout().addLayout(head)
        box.layout().addWidget(self.upcoming, 1)
        box.setMinimumWidth(300)  # narrows in a small window, so the chart keeps its room
        box.setMaximumWidth(380)
        return box

    def _tables(self) -> tuple[QFrame, QFrame]:
        from tradebot.gui.views import DataFrameModel, _table  # views imports this module

        money2 = "{:,.2f}".format
        self.income_model = DataFrameModel(formats={
            "yield": pct, "trailing": pct, "YoC": pct, "income/yr": money2,
            "shares": "{:g}".format}, colors=self._colour)
        self.income_table = fit_columns(_table(self.income_model))
        install_symbol_column(self.income_table, 0, self.themes, width=None)
        self.income_table.doubleClicked.connect(
            lambda idx: self.open_symbol.emit(self.income_model.df.iat[idx.row(), 0]))
        self.holding_model = DataFrameModel(formats={"tax": money2, "net": money2})
        income = card(QLabel("Income per holding"), self.income_table)
        income.setMinimumHeight(220)
        per_holding = card(QLabel("Received per holding"),
                           fit_columns(_table(self.holding_model)))
        per_holding.setMaximumWidth(380)
        return income, per_holding

    def _colour(self, col, value):
        if col in ("next ex-date", "expected") and value in ACCUMULATING:
            return qcolor(self.themes.current.muted)
        if col == "next ex-date" and isinstance(value, str) and value.endswith("~"):
            return qcolor(self.themes.current.muted)
        return None

    def _set_by(self, by: str):
        self.chart.set_by(by)
        self._refresh_legend()
        if self._last:
            self._received_note(self._last[3])

    def _refresh_legend(self):
        self.legend.setText(self.chart.legend_html())

    def _received_note(self, today: date):
        self.received_note.setText(f"net and tax, {today.year} against {today.year - 1}"
                                   if self.chart.by == "month" else "net and tax per year")

    def set_data(self, pf, snaps: dict, dists: list[dv.Distribution], today: date | None = None,
                 timeline: tuple[list[dv.ShareChange], dict[str, str]] | None = None):
        """``pf``: the loaded PortfolioSummary; ``snaps``: fundamentals by symbol of its stocks (and
        of every security in the timeline); ``dists``: the cash distributions the brokers booked;
        ``timeline``: the dated share changes and ISIN -> symbol. :attr:`rules` converts every
        amount to the portfolio currency (#347; None: as booked)."""
        today = today or date.today()
        changes, tickers = timeline or ([], {})
        self._last = (pf, snaps, dists, today, (changes, tickers))
        rules = self.rules
        conv = (lambda items: dv.in_currency(items, rules, today)) if rules else list
        dists = conv(dists)
        ents = conv(dv.entitlements(changes, tickers, snaps, today))
        self._set_history(pf, snaps, dists, ents, conv, changes, tickers, today)
        stock_income = {h.symbol: h.annual_income for h in pf.holdings
                        if h.asset_class.value == "stock"}
        self.growth.set_data({s: dv.growth(snaps[s], today) for s in stock_income if s in snaps},
                             stock_income, today)
        self._set_kpis(pf, dists, today)
        self._received_note(today)
        self.chart.set_data(dists, today)
        self.received_stack.setCurrentIndex(1 if dists else 0)
        self._refresh_legend()
        stocks = [h for h in pf.holdings if h.asset_class.value == "stock"]
        held = [(h.symbol, h.quantity) for h in stocks]
        nexts = {u.symbol: u for u in conv(dv.upcoming(held, snaps, today, days=366))}
        self.upcoming.set_items([u for u in nexts.values() if (u.next.ex_day - today).days <= 90])
        by_income = sorted(stocks, key=lambda h: -h.annual_income)
        rows = [income_row(h, nexts.get(h.symbol), dv.is_accumulating(h.symbol, snaps.get(h.symbol)))
                for h in by_income]
        self.income_model.set_frame(pd.DataFrame(rows))
        self.holding_model.set_frame(pd.DataFrame(
            [{"holding": r.key, "payments": r.count, "tax": r.tax, "net": r.net}
             for r in dv.received_by(dists, "holding")]))

    def _set_history(self, pf, snaps, dists, ents, conv, changes, tickers, today: date):
        held = [(h.symbol, h.quantity) for h in pf.holdings if h.asset_class.value == "stock"]
        paid = dv.received_payments(dists, tickers, ents)
        self.history.set_data(
            paid + conv(dv.expected_payments(held, snaps, paid, today)),
            dv.entitled_payments(ents) + conv(dv.expected_payments(held, snaps, (), today, by_ex_date=True)),
            dv.unresolved(changes, tickers, snaps), today, self.rules.base if self.rules else "")

    def _set_kpis(self, pf, dists, today: date):
        t = self.themes.current
        labels = (("income", "Income per year"), ("received", f"Received {today.year}, net"))
        for key, label in labels:
            self.kpis[key].label.setText(f"{label} ({pf.currency})")  # #347
        self.kpis["income"].set(f"{pf.annual_income:,.2f}")
        self.kpis["current"].set(pct(pf.current_yield))
        self.kpis["trailing"].set(pct(pf.annual_yield))
        self.kpis["yoc"].set(pct(pf.yield_on_cost))
        now, before = dv.received_so_far(dists, today)
        received = self.kpis["received"]
        if dists:
            received.set(f"{now:,.2f}", change_html(now, before, t, str(today.year - 1)))
        else:
            received.set(DASH, f"<span style='color:{t.muted}'>no transactions file</span>")


ACCUMULATING = ("accumulating", "no payouts")  #: an Acc fund's cells, instead of dashes that look like missing data


def income_row(h, u: dv.Upcoming | None, accumulating: bool = False) -> dict:
    """A row of the income table: a holding's yields and income, and its next dividend."""
    nxt = f"{u.next.ex_day:%Y-%m-%d}" + (" ~" if u.next.estimated else "") if u else DASH
    expected = f"{u.amount:,.2f} {u.currency}".strip() if u and u.amount else DASH
    if accumulating and u is None:
        nxt, expected = ACCUMULATING
    return {"holding": h.symbol, "shares": h.quantity, "yield": h.current_yield,
            "trailing": h.annual_yield, "YoC": h.yield_on_cost,
            "income/yr": h.annual_income, "next ex-date": nxt, "expected": expected}
