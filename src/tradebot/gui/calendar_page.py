# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Calendar page (#266): the economic releases as a table, and beside it the picked release's
detail (what it is, actual against forecast, the last releases, how the charted symbol moved)."""

from __future__ import annotations

import html
from collections.abc import Callable
from datetime import UTC, datetime, time, timedelta

from PyQt6.QtCore import Qt, QTimer, pyqtSignal
from PyQt6.QtGui import QColor
from PyQt6.QtWidgets import (
    QAbstractItemView,
    QButtonGroup,
    QComboBox,
    QHBoxLayout,
    QHeaderView,
    QLabel,
    QPushButton,
    QSplitter,
    QStackedWidget,
    QTableWidget,
    QTableWidgetItem,
    QTextBrowser,
    QVBoxLayout,
    QWidget,
)

from tradebot import econ_detail, economic
from tradebot.core.models import display_symbol
from tradebot.economic import EconEvent
from tradebot.gui.calendar_month import MonthGrid, month_weeks, turn
from tradebot.gui.common import run_async, up_down_mark
from tradebot.gui.theme import ThemeManager

#: (label, days back, days ahead)
RANGES = (("Last 7 and next 14 days", 7, 14), ("Next 14 days", 0, 14), ("Next 45 days", 0, 45),
          ("Last 30 days", 30, 0))
IMPACT_CHOICES = (("High impact", "high"), ("Medium and high", "medium"), ("All impacts", "low"))
TOPIC_LABELS = (("", "All kinds"), ("inflation", "Inflation"), ("rates", "Rates"),
                ("jobs", "Jobs"), ("growth", "Growth"))
COLUMNS = ("When", "Release", "", "Actual", "Forecast", "Surprise")
PANEL_WIDTH = 380


def _local(when: datetime) -> datetime:
    return when.astimezone()


class CalendarView(QWidget):
    status = pyqtSignal(str)
    open_time = pyqtSignal(object)  #: "Show on chart": the release's time (aware datetime)

    def __init__(
        self,
        engine,
        themes: ThemeManager,
        symbol: Callable[[], str],
        clock: Callable[[], datetime] = lambda: datetime.now(UTC),
        settings=None,
    ):
        super().__init__()
        self.engine, self.themes, self.symbol, self.clock = engine, themes, symbol, clock
        self.events: list[EconEvent] = []
        self.stored: list[EconEvent] = []
        self.values: econ_detail.Values = {}
        self.shown: list[EconEvent] = []
        self.picked: EconEvent | None = None
        #: (event key, symbol, rows); None while they load
        self.moved: tuple[tuple, str, list[econ_detail.Move]] | None = None
        self._loaded_days: tuple | None = None
        self.settings = settings
        self.upcoming: list[EconEvent] = []
        self.month = clock().astimezone().date().replace(day=1)  # the month view's (#330)
        self._build()
        if settings and settings.get("calendar.view") == "month":
            self.month_button.setChecked(True)
            self._switch_view()
        themes.changed.connect(self._themed)  # a method: dropped with the page
        self.timer = QTimer(self, interval=60_000)
        self.timer.timeout.connect(self._tick)

    def _build(self):
        self.next_label = QLabel(objectName="Muted", wordWrap=True,
                                 textFormat=Qt.TextFormat.RichText)
        self._build_table()
        self.split = QSplitter(Qt.Orientation.Horizontal)
        self.grid = MonthGrid(self.themes, lambda: self.clock().astimezone().date())
        self.grid.turned.connect(self._turn_month)
        self.grid.picked.connect(self._open_release)
        self.views = QStackedWidget()
        self.views.addWidget(self.table)
        self.views.addWidget(self.grid)
        self.split.addWidget(self.views)
        self.panel = self._build_panel()
        self.split.addWidget(self.panel)
        self.split.setStretchFactor(0, 1)
        self.split.setChildrenCollapsible(False)
        self.split.setSizes([900, PANEL_WIDTH])
        lay = QVBoxLayout(self)
        lay.setContentsMargins(16, 16, 16, 16)
        lay.addLayout(self._build_toolbar())
        lay.addLayout(self._build_chips())
        lay.addWidget(self.next_label)
        lay.addWidget(self.split, 1)

    def _build_toolbar(self) -> QHBoxLayout:
        title = QLabel("Calendar", objectName="Title")
        self.range = QComboBox()
        for label, back, ahead in RANGES:
            self.range.addItem(label, (back, ahead))
        self.impact = QComboBox()
        for label, key in IMPACT_CHOICES:
            self.impact.addItem(label, key)
        self.currency = QComboBox()
        self.currency.addItem("All currencies", "")
        reload = QPushButton("Reload")
        reload.setToolTip("Ask the calendar feed and the statistics offices again")
        reload.clicked.connect(lambda: self.load(refresh=True))
        top = QHBoxLayout()
        top.addWidget(title)
        views = QButtonGroup(self)
        self.list_button = QPushButton("List", checkable=True, checked=True)
        self.month_button = QPushButton("Month", checkable=True)
        for button in (self.list_button, self.month_button):
            views.addButton(button)
            top.addWidget(button)
        views.buttonClicked.connect(lambda _: self._switch_view())
        top.addStretch()
        for w in (self.range, self.impact, self.currency, reload):
            top.addWidget(w)
        self.range.currentIndexChanged.connect(lambda _: self.load())
        self.impact.currentIndexChanged.connect(lambda _: self._filter())
        self.currency.currentIndexChanged.connect(lambda _: self._filter())
        return top

    def _build_chips(self) -> QHBoxLayout:
        self.topics = QButtonGroup(self)
        chips = QHBoxLayout()
        chips.setSpacing(6)
        for key, label in TOPIC_LABELS:
            chip = QPushButton(label, checkable=True)
            chip.setProperty("topic", key)
            chip.setChecked(not key)
            self.topics.addButton(chip)
            chips.addWidget(chip)
        chips.addStretch()
        self.topics.buttonClicked.connect(lambda _: self._filter())
        return chips

    def _build_table(self):
        self.table = QTableWidget(0, len(COLUMNS))
        self.table.setHorizontalHeaderLabels(COLUMNS)
        self.table.verticalHeader().setVisible(False)
        self.table.setShowGrid(False)
        self.table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        self.table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        self.table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        self.table.setWordWrap(False)
        head = self.table.horizontalHeader()
        head.setSectionResizeMode(QHeaderView.ResizeMode.ResizeToContents)
        head.setSectionResizeMode(1, QHeaderView.ResizeMode.Stretch)
        self.table.itemSelectionChanged.connect(self._selected)

    def _build_panel(self) -> QWidget:
        self.detail = QTextBrowser(openLinks=False, objectName="CalendarDetail")
        self.detail.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.chart_btn = QPushButton("Show on chart", objectName="Primary", enabled=False)
        self.chart_btn.clicked.connect(lambda: self.open_time.emit(self.picked.time))
        panel = QWidget()
        side = QVBoxLayout(panel)
        side.setContentsMargins(8, 0, 0, 0)
        side.addWidget(self.detail, 1)
        self.close_btn = QPushButton("Close", visible=False)
        self.close_btn.clicked.connect(self._close_release)
        buttons = QHBoxLayout()
        buttons.addWidget(self.chart_btn, 1)
        buttons.addWidget(self.close_btn)
        side.addLayout(buttons)
        panel.setMinimumWidth(300)
        return panel

    # -- loading ---------------------------------------------------------------------------------
    def set_active(self, active: bool):
        """The page came on screen or left it: load once, and count down only while it shows."""
        if not active:
            self.timer.stop()
            return
        self.timer.start()
        if self._loaded_days is None:
            self.load()
        elif self.picked is not None:
            self._load_moves()  # the chart may be on another symbol now

    # -- list or month (#330) --------------------------------------------------------------------
    @property
    def month_view(self) -> bool:
        return self.month_button.isChecked()

    def _switch_view(self):
        month = self.month_view
        if self.settings:
            self.settings.set("calendar.view", "month" if month else "list")
        self.views.setCurrentIndex(int(month))
        self.range.setVisible(not month)
        self.close_btn.setVisible(month)
        self.panel.setVisible(not month)  # in the month view only for a release picked in a day
        self.grid.close_card()
        self.picked = None
        if month:
            self.grid.show_month(self.month, self.shown)
        if self._loaded_days is not None:
            self.load()

    def _turn_month(self, by: int):
        self.month = turn(self.month, by)
        self._close_release()
        self.load()

    def _open_release(self, e: EconEvent):
        self.picked = e
        self.panel.setVisible(True)
        self._render_detail()
        self._load_moves()

    def _close_release(self):
        if self.month_view:
            self.picked = None
            self.panel.setVisible(False)

    def _bounds(self, now: datetime) -> tuple[tuple, datetime, datetime]:
        """What the view shows: its key and its first and last moment."""
        if not self.month_view:
            back, ahead = self.range.currentData()
            return (back, ahead), now - timedelta(days=back), now + timedelta(days=ahead)
        weeks = month_weeks(self.month)
        first = datetime.combine(weeks[0][0], time.min).astimezone()
        last = datetime.combine(weeks[-1][-1], time.max).astimezone()
        return ("month", self.month), first, last

    def load(self, refresh: bool = False):
        now = self.clock()
        key, lo, hi = self._bounds(now)
        self._loaded_days = key
        self.status.emit("loading the economic calendar …")

        def work():
            events = economic.load(lo, hi, refresh=refresh)
            upcoming = economic.load(now, now + timedelta(days=30), min_impact="high")
            values = econ_detail.load_values(events, now=now)
            return key, events, upcoming, economic.stored(), values

        run_async(work, self._arrived, lambda err: self.status.emit(f"calendar: {err}"))

    def _arrived(self, out):
        key, events, upcoming, stored, values = out
        if key != self._loaded_days:
            return  # another range was picked meanwhile
        self.events, self.stored, self.values = events, stored, values
        self.upcoming = upcoming
        wanted = self.currency.currentData()
        self.currency.blockSignals(True)
        while self.currency.count() > 1:
            self.currency.removeItem(1)
        for code in sorted({e.country for e in events if e.country}):
            self.currency.addItem(code, code)
        self.currency.setCurrentIndex(max(self.currency.findData(wanted), 0))
        self.currency.blockSignals(False)
        self.status.emit(f"calendar: {len(events)} releases")
        self._filter()

    # -- the table -------------------------------------------------------------------------------
    def _filter(self):
        rank = economic.IMPACTS.index(self.impact.currentData())
        currency = self.currency.currentData()
        topic = self.topics.checkedButton().property("topic")
        self.shown = [e for e in self.events
                      if economic.IMPACTS.index(e.impact) >= rank
                      and (not currency or e.country == currency)
                      and (not topic or econ_detail.topic(e.title) == topic)]
        if not self.month_view and self.picked not in self.shown:
            self.picked = econ_detail.next_high(self.shown, self.clock()) or next(
                iter(self.shown), None)
        self._render()
        self._load_moves()

    def _figures(self, e: EconEvent) -> tuple[str, float | None, str]:
        """``(actual text, surprise, unit)`` of a release."""
        series = econ_detail.series_for(e)
        value = econ_detail.actual(e, self.values, self.clock())
        unit = series.unit if series else ""
        diff = econ_detail.surprise(value, e.forecast, unit)
        return econ_detail.text(value, unit), diff, unit

    def _render(self):
        t = self.themes.current
        self.table.blockSignals(True)
        self.table.setRowCount(len(self.shown))
        for row, e in enumerate(self.shown):
            actual, diff, unit = self._figures(e)
            mark = f"{up_down_mark(diff)} " if diff else ""
            name = e.title + (" (expected date)" if e.approx else "")
            cells = (f"{_local(e.time):%a %d %b %H:%M}", name, e.country, actual,
                     e.forecast or "—", mark + econ_detail.surprise_text(diff, unit))
            for col, text in enumerate(cells):
                item = QTableWidgetItem(text)
                item.setToolTip(f"{e.title} · {e.country} · {e.impact} impact")
                if col == 1 and e.impact == "high":
                    font = item.font()
                    font.setBold(True)
                    item.setFont(font)
                if col == 5 and diff:
                    item.setForeground(QColor(t.up if diff > 0 else t.down))
                self.table.setItem(row, col, item)
        if self.picked in self.shown:
            self.table.selectRow(self.shown.index(self.picked))
        self.table.blockSignals(False)
        if self.month_view:  # filled only while it shows: restyling pays for every cell
            self.grid.show_month(self.month, self.shown)
        self._render_next()
        self._render_detail()

    def _render_next(self):
        now = self.clock()
        upcoming = econ_detail.next_high(self.upcoming, now)
        self.next_label.setText("" if upcoming is None else (
            f"Next high impact: <b>{html.escape(upcoming.title)}</b> ({upcoming.country}) "
            f"{econ_detail.countdown(upcoming.time, now)}"))

    def _themed(self, _theme):
        self._render()

    def _tick(self):
        self._render_next()
        self._render_detail()

    def _selected(self):
        rows = self.table.selectionModel().selectedRows()
        if rows:
            self.picked = self.shown[rows[0].row()]
            self._render_detail()
            self._load_moves()

    # -- the detail ------------------------------------------------------------------------------
    def _load_moves(self):
        e = self.picked
        symbol = self.symbol()
        if e is None or not symbol or (self.moved and self.moved[:2] == (e.key, symbol)):
            return
        times = econ_detail.past_times(e, self.stored, self.clock())
        if not times:
            self.moved = (e.key, symbol, [])
            self._render_detail()
            return
        self.moved = None

        def work():
            candles = self.engine.get_ohlc(symbol, "1h", start=min(times) - timedelta(days=1))
            return e.key, symbol, econ_detail.moves(times, candles)

        def failed(err):
            self.status.emit(f"{symbol}: no hourly candles for the moves ({err})")
            if self.picked is e:
                self.moved = (e.key, symbol, [])
                self._render_detail()

        run_async(work, self._moves_arrived, failed)

    def _moves_arrived(self, out):
        if self.picked is not None and out[0] == self.picked.key:
            self.moved = out
            self._render_detail()

    def _render_detail(self):
        self.chart_btn.setEnabled(self.picked is not None)
        scroll = self.detail.verticalScrollBar().value()
        self.detail.setHtml(self._detail_html() if self.picked else
                            "<p>No releases match these filters.</p>")
        self.detail.verticalScrollBar().setValue(scroll)

    def _signed(self, diff: float | None, text: str) -> str:
        if not diff:
            return text
        t = self.themes.current
        colour = t.up if diff > 0 else t.down
        return f"<span style='color:{colour}'>{up_down_mark(diff)}</span> {text}"

    def _detail_html(self) -> str:
        e, now, t = self.picked, self.clock(), self.themes.current
        actual, diff, unit = self._figures(e)
        what, markets = econ_detail.about(e.title, e.country)
        utc = e.time.astimezone(UTC)
        when = f"{_local(e.time):%a %d %b · %H:%M} your time · {utc:%H:%M} UTC"
        if e.approx:
            when += " · expected date, from the schedule"
        figures = (("Actual", actual), ("Forecast", e.forecast or "—"),
                   ("Previous", e.previous or "—"),
                   ("Surprise", self._signed(diff, econ_detail.surprise_text(diff, unit))))
        out = [f"<h3>{html.escape(e.title)}</h3>",
               f"<p style='color:{t.muted}'>{e.country} · {e.impact} impact</p>",
               f"<p>{when}<br><b>{econ_detail.countdown(e.time, now)}</b></p>",
               _table([[f"<span style='color:{t.muted}'>{k}</span>" for k, _ in figures],
                       [f"<b>{v}</b>" for _, v in figures]])]
        if what:
            out.append(f"<h4>What it is</h4><p>{what}</p>")
        out.append(f"<p>{markets}</p>")
        out.append(self._history_html() + self._moves_html())
        series = econ_detail.series_for(e)
        source = (f"Actual: {econ_detail.SOURCE_NAMES[series.source]}, later revisions included."
                  if series else "No official series for this release, so no actual value.")
        out.append(f"<p style='color:{t.muted}'>{source} Forecasts exist only for weeks this app "
                   "has seen.</p>")
        return "".join(out)

    def _history_html(self) -> str:
        e = self.picked
        rows = econ_detail.history(e, self.stored, self.values, self.clock())
        if not rows:
            return "<h4>Last releases</h4><p>None seen yet.</p>"
        series = econ_detail.series_for(e)
        unit = series.unit if series else ""
        body = [["Released", "Actual", "Forecast", "Surprise"]]
        for r in rows:
            month = datetime(int(r.month[:4]), int(r.month[5:]), 1)
            released = f"{_local(r.time):%d %b}" if r.time else f"{month:%b} figures"
            body.append([released, r.actual, r.forecast,
                         self._signed(r.diff, econ_detail.surprise_text(r.diff, unit))])
        return "<h4>Last releases</h4>" + _table(body)

    def _moves_html(self) -> str:
        symbol = self.symbol()
        title = f"<h4>How {html.escape(display_symbol(symbol))} moved</h4>"
        if self.moved is None or self.moved[1] != symbol:
            return title + "<p>Loading hourly candles …</p>"
        rows = self.moved[2]
        if not rows:
            return title + "<p>No earlier release with a known time and hourly candles yet.</p>"

        def cell(v):
            if v is None:
                return "—"
            return self._signed(v, f"{v:+.1f}%") if round(v, 1) else "0.0%"  # no "-0.0%"

        body = [["Released", "1 hour", "1 day"]]
        body += [[f"{_local(m.time):%d %b}", cell(m.hour), cell(m.day)] for m in rows]
        body.append(["<b>Typical size</b>"] + ["—" if v is None else f"<b>{v:.1f}%</b>"
                                               for v in econ_detail.typical(rows)])
        return title + _table(body)


def _table(rows: list[list[str]]) -> str:
    cells = "".join("<tr>" + "".join(f"<td style='padding:3px 10px 3px 0'>{c}</td>" for c in row)
                    + "</tr>" for row in rows)
    return f"<table width='100%'>{cells}</table>"
