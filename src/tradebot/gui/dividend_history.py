# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Dividends tab's History and Growth & projection pages (#270): what the shares held on each
ex-date were entitled to against what the broker paid, each holding's dividend growth over 5, 10
and 15 years, and the holdings' dividends projected at those rates."""

from __future__ import annotations

from datetime import date

import pandas as pd
import pyqtgraph as pg
from PyQt6.QtCore import Qt
from PyQt6.QtWidgets import (
    QHBoxLayout,
    QLabel,
    QSizePolicy,
    QSpinBox,
    QStackedWidget,
    QVBoxLayout,
    QWidget,
)

from tradebot import dividends as dv
from tradebot.gui.common import EmptyState, card, up_down_mark
from tradebot.gui.theme import ThemeManager, plot_background, qcolor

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


class HistoryPage(QStackedWidget):
    """Per year: entitled by the shares held on each ex-date (outlined), received (filled)."""

    def __init__(self, themes: ThemeManager):
        super().__init__()
        from tradebot.gui.views import DataFrameModel, _table  # views imports this module

        self.themes = themes
        self.empty = EmptyState(themes, "wallet", "No dated transactions", NO_HISTORY)
        self.plot = _plot()
        self.legend = QLabel()
        self.note = QLabel(objectName="Muted", wordWrap=True)
        money = "{:,.2f}".format
        self.model = DataFrameModel(
            formats=dict.fromkeys(("entitled", "received gross", "tax", "received net"), money)
        )
        chart = card(
            QLabel("Dividends by year: entitled by the shares held, and received"),
            self.plot,
            self.legend,
        )
        chart.layout().setStretchFactor(self.plot, 1)  # the room goes to the bars, not the labels
        page = QWidget()
        lay = QVBoxLayout(page)
        lay.setContentsMargins(0, 12, 0, 0)
        lay.setSpacing(12)
        lay.addWidget(chart, 3)
        lay.addWidget(card(_table(self.model), self.note), 2)
        self.addWidget(self.empty)
        self.addWidget(page)
        self.rows: list[dv.YearRow] = []
        themes.changed.connect(lambda _: self._draw())

    def set_data(self, rows: list[dv.YearRow], missing: list[str], has_dates: bool):
        self.rows = rows
        self.setCurrentIndex(1 if has_dates else 0)
        self.model.set_frame(
            pd.DataFrame(
                [
                    {
                        "year": str(r.year),
                        "entitled": r.entitled,
                        "received gross": r.received_gross,
                        "tax": r.received_gross - r.received_net,
                        "received net": r.received_net,
                    }
                    for r in reversed(rows)
                ]
            )
        )
        note = (
            "Entitled: Yahoo's dividend per share times the shares held the day before each "
            "ex-date, gross, in the listing's currency, sold securities included. Received: "
            "what the broker booked."
        )
        if missing:
            note += (
                f" No dividend data for {', '.join(missing)}: counted by what was received only."
            )
        self.note.setText(note)
        self._draw()

    def _draw(self):
        t = self.themes.current
        _style(self.plot, t)
        self.plot.clear()
        if not self.rows:
            return
        xs = list(range(len(self.rows)))
        self.plot.addItem(
            pg.BarGraphItem(
                x=[x - 0.19 for x in xs],
                height=[r.entitled for r in self.rows],
                width=0.36,
                name="Entitled",
                brush=None,
                pen=pg.mkPen(qcolor(t.accent), width=1.5),
            )
        )
        self.plot.addItem(
            pg.BarGraphItem(
                x=[x + 0.19 for x in xs],
                height=[r.received_net for r in self.rows],
                width=0.36,
                name="Received, net",
                brush=qcolor(t.accent),
                pen=pg.mkPen(None),
            )
        )
        ticks = [(x, str(r.year)) for x, r in zip(xs, self.rows, strict=True)]
        self.plot.getAxis("bottom").setTicks([ticks])
        top = max([r.entitled for r in self.rows] + [r.received_net for r in self.rows] + [1.0])
        self.plot.setXRange(-0.6, len(xs) - 0.4, padding=0)
        self.plot.setYRange(0, top * 1.08, padding=0)
        self.legend.setText(
            f"<span style='color:{t.muted}'><span style='color:{t.accent}'>□</span> "
            f"Entitled &nbsp; <span style='color:{t.accent}'>■</span> Received, net</span>"
        )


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
