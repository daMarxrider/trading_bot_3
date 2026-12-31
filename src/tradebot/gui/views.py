# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Screener, news, portfolio and backtest-lab pages."""

from __future__ import annotations

import html
import math
from functools import partial
import re

import numpy as np
import pandas as pd
import pyqtgraph as pg
from PyQt6.QtCore import QEvent, QRectF, Qt, QTimer, QUrl, pyqtSignal
from PyQt6.QtGui import QColor, QDesktopServices, QPainter, QPen
from PyQt6.QtWidgets import (
    QAbstractItemView,
    QAbstractSpinBox,
    QCheckBox,
    QComboBox,
    QDoubleSpinBox,
    QFormLayout,
    QFrame,
    QGridLayout,
    QHBoxLayout,
    QHeaderView,
    QLabel,
    QLineEdit,
    QListWidget,
    QMenu,
    QPlainTextEdit,
    QProgressBar,
    QPushButton,
    QScrollArea,
    QSizePolicy,
    QSpinBox,
    QSplitter,
    QStackedWidget,
    QTabWidget,
    QTableView,
    QToolTip,
    QToolButton,
    QVBoxLayout,
    QWidget,
)

from tradebot.algorithms import ALGORITHMS, algorithm_names, build_algorithm
from tradebot.algorithms.builtin import VotingEnsemble
from tradebot.algorithms.combo import FILLS, LIMITS, LOGIC, RISK, Combo, check, combine, save_combo, terms
from tradebot.algorithms.direction import DIRECTIONS, directed
from tradebot.algorithms.sizing import DESCRIPTIONS as SIZING_MODELS, sized
from tradebot.algorithms.pool import RULES, PoolEnsemble, default_pool
from tradebot.backtest.baselines import BUY_HOLD, MONTHLY, baselines, buy_and_hold, monthly_investing
from tradebot.backtest import report as rep
from tradebot.backtest.engine import bps
from tradebot.backtest.metrics import fmt
from tradebot.backtest.margin import Margin
from tradebot.backtest.slippage import configured_bps
from tradebot.config import Settings, broker_credentials, load_config, save_config_value, watchlist, watchlists
from tradebot.brokers import BROKERS, create_broker
from tradebot.names import NAMES
from tradebot.portfolio import CASH, KINDS
from tradebot.gui import dialogs
from tradebot.gui.performance_figures import PerformancePanel, PriceNotes
from tradebot.gui.wallets import WalletsView
from tradebot.core.timeframes import TIMEFRAMES
from tradebot.glossary import AGGREGATES, METHODS, OBJECTIVES, STRATEGIES, explain
from tradebot.gui.common import (
    DataFrameModel,
    DateRange,
    EmptyState,
    FlowLayout,
    Kpi,
    TableWithEmpty,
    kpi_strip,
    Panes,
    SymbolCompleter,
    card,
    epoch_seconds,
    pct,
    run_async,
    shortfall,
    tooltip,
    signed_html,
    up_down_mark,
)
from tradebot.gui.chart import PlotAutoFit, PriceAxis, on_common_x, visible_y_range
from tradebot.gui.dividends import DASH, DividendsView
from tradebot.gui.news import fill_news_list, open_link
from tradebot.gui.params import ParamForm
from tradebot.gui.symbol_cell import (
    SymbolLabel,
    draw_symbol,
    install_symbol_column,
    name_feed,
    request_names,
    symbol_tip,
)
from tradebot.gui.theme import ThemeManager, qcolor, style_plot
from tradebot.gui.touch import LongPressTooltips, PlotTouchHandler, TouchController, enable_kinetic_scroll
from tradebot.gui.xray import XRayView
from tradebot.symbols import SymbolSearch


def _title(text: str) -> QLabel:
    label = QLabel(text)
    label.setObjectName("Title")
    return label


def _explain_choices(combo: QComboBox, intro: str, texts: dict):
    """A tooltip per entry (keyed by the entry's data, or its text) and one for the box that explains all of
    them, since the open list's tooltips can't be reached by touch."""
    lines = [intro] if intro else []
    for i in range(combo.count()):
        key = combo.itemData(i) or combo.itemText(i)
        if texts.get(key):
            combo.setItemData(i, tooltip(texts[key]), Qt.ItemDataRole.ToolTipRole)
            lines.append(f"<b>{combo.itemText(i)}</b>: {texts[key]}")
    combo.setToolTip("<qt>" + "<br>".join(lines) + "</qt>")


def _explained_row(form: QFormLayout, label: str, widget: QWidget, term: str):
    """A form row whose label and field both explain ``term`` on hover. A field too wide to sit next to its
    label goes below it, so the lab's fixed-width side panel never scrolls sideways."""
    form.setRowWrapPolicy(QFormLayout.RowWrapPolicy.WrapLongRows)
    form.addRow(label, widget)
    text = tooltip(explain(term))
    form.labelForField(widget).setToolTip(text)
    widget.setToolTip(widget.toolTip() or text)  # a combo box keeps its list of choices


def _results_tip(column: str) -> str:
    """Results-table header: "GA out-of-sample" -> the out-of-sample explanation."""
    for term in (BUY_HOLD, MONTHLY, "out-of-sample", "in-sample", "backtest"):
        if term in column:
            return tooltip(explain(term))
    return tooltip("Point at a row to see what that number means.") if column == "metric" else ""


def _table(model) -> QTableView:
    view = QTableView()
    view.setModel(model)
    view.setSortingEnabled(True)
    view.setAlternatingRowColors(True)
    view.setShowGrid(False)
    view.verticalHeader().hide()
    view.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
    view.horizontalHeader().setSectionResizeMode(QHeaderView.ResizeMode.Stretch)
    enable_kinetic_scroll(view)
    return view


def _signed_color(themes: ThemeManager, cols: set[str]):
    def color(col, value):
        if col in cols and isinstance(value, (int, float)) and not (isinstance(value, float) and math.isnan(value)):
            t = themes.current
            return qcolor(t.up if value > 0 else t.down if value < 0 else t.muted)
        return None

    color.marked = cols  # DataFrameModel prefixes these columns' numbers with an up / down triangle (#191)
    return color


# -- screener -----------------------------------------------------------------------------------------
class MemberPicker(QWidget):
    """Checkboxes for ensemble members plus All: by default the vote's (#78), every registered algorithm but the
    ensembles themselves.

    ``choices`` maps name -> (label, tooltip). Starts with ``default``; unchecking All goes back to it. At least one
    of ``required`` (default: any member) always stays checked.
    """

    changed = pyqtSignal()

    def __init__(self, choices: dict[str, tuple[str, str]] | None = None, default: list[str] | None = None,
                 required: list[str] | None = None, all_tip: str = "Use every known strategy, plugins included."):
        super().__init__()
        if choices is None:
            choices = {name: (name, STRATEGIES.get(name) or ALGORITHMS.get(name).description)
                       for name in ALGORITHMS.names()
                       if not issubclass(ALGORITHMS.get(name), VotingEnsemble)}  # vote and pool can't be members
            default = [m.name for m in VotingEnsemble().members]
        self.default = default or list(choices)
        self.required = set(required or choices)
        self.all = QCheckBox("All")
        self.all.setToolTip(tooltip(all_tip))
        self.all.clicked.connect(self._all_clicked)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.addWidget(self.all)
        self.boxes: dict[str, QCheckBox] = {}
        for name, (label, tip) in choices.items():
            box = self.boxes[name] = QCheckBox(label)
            box.setToolTip(tooltip(tip))
            box.toggled.connect(lambda on, b=box: self._toggled(b, on))
            lay.addWidget(box)
        self.set_selected(self.default)

    def selected(self) -> list[str]:
        return [name for name, box in self.boxes.items() if box.isChecked()]

    def set_selected(self, names):
        for name, box in self.boxes.items():
            box.blockSignals(True)
            box.setChecked(name in names)
            box.blockSignals(False)
        self._sync_all()
        self.changed.emit()

    def _all_clicked(self, on):
        self.set_selected(list(self.boxes) if on else self.default)

    def _toggled(self, box, on):
        if not on and not self.required & set(self.selected()):
            box.setChecked(True)  # the vote needs at least one member, the pool at least one strategy
            return
        self._sync_all()
        self.changed.emit()

    def _sync_all(self):
        self.all.setChecked(all(box.isChecked() for box in self.boxes.values()))


class ComboBuilder(QWidget):
    """The combo builder (#22): entry and exit rules as text, filled by picking blocks, a logic and a threshold."""

    changed = pyqtSignal()
    saved = pyqtSignal(str)  # the name of a newly saved combo

    def __init__(self):
        super().__init__()
        self.entry, self.exit = QLineEdit(Combo.entry_rule), QLineEdit(Combo.exit_rule)
        self.entry.setToolTip(tooltip("When to buy, e.g. elliott_wave & close>sma(200). " + explain("limit_entry")))
        self.exit.setToolTip(tooltip("When to sell, e.g. macd_cross | stop_atr(2); empty: when the entry stops "
                                     "holding. Risk exits: " + ", ".join(RISK) + ". " + explain("scale_out")))
        self.block = QComboBox()
        self.block.setEditable(True)  # any block or condition, e.g. rsi(14) < 30
        self.block.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)
        self.block.setMinimumContentsLength(12)  # the longest entry must not widen the side panel (Windows' wider text)
        self.block.addItems([n for n in ALGORITHMS.names() if not issubclass(ALGORITHMS.get(n), VotingEnsemble)
                             and n != "combo"] + [f"{r}({RISK[r][0][1].default:g})" for r in RISK]
                            + ["take_profit(5, 0.5)"] + [f"{r}({LIMITS[r][0][1].default:g})" for r in LIMITS]
                            + ["close > sma(200)", "rsi(14) < 30"])
        self.block.setToolTip(tooltip("A strategy, a risk exit, a limit entry (entry rule) or an indicator "
                                      "condition to add to a rule."))
        self.fills = QCheckBox("Intrabar")
        self.fills.setToolTip(tooltip(f"{explain('fills')} Off: {explain('fills_close')} On: "
                                      f"{explain('fills_intrabar')}"))
        self.fills.toggled.connect(self.changed)
        self.logic = QComboBox()
        self.logic.addItems(LOGIC)
        self.logic.setToolTip(tooltip("How the blocks of a rule combine: and (all), or (any), vote (share of "
                                      "members that hold), weighted (weighted share; weights are tunable)."))
        self.threshold = QDoubleSpinBox()
        self.threshold.setRange(0.0, 1.0)
        self.threshold.setSingleStep(0.05)
        self.threshold.setValue(0.5)
        self.threshold.setToolTip(tooltip("Vote / weighted: the share needed to hold."))
        self.status = QLabel()
        self.status.setWordWrap(True)
        self.status.setObjectName("Muted")
        self.name = QLineEdit()
        self.name.setPlaceholderText("name to save under")
        self.save = QPushButton("Save combo")
        buttons = [QPushButton("Add to entry"), QPushButton("Add to exit"), QPushButton("Apply logic")]
        buttons[0].clicked.connect(lambda: self.add(self.entry))
        buttons[1].clicked.connect(lambda: self.add(self.exit))
        buttons[2].clicked.connect(self.apply_logic)
        self.save.clicked.connect(self._save)
        form = QFormLayout()
        form.setRowWrapPolicy(QFormLayout.RowWrapPolicy.WrapLongRows)
        form.addRow("Entry", self.entry)
        form.addRow("Exit", self.exit)
        form.addRow("Block", self.block)
        form.addRow("Logic", self.logic)
        form.addRow("Threshold", self.threshold)
        form.addRow("Fills", self.fills)
        for w in (self.entry, self.exit, self.block, self.logic, self.threshold, self.fills):
            form.labelForField(w).setToolTip(w.toolTip())
        row = QHBoxLayout()
        save_row = QHBoxLayout()
        save_row.addWidget(self.name, 1)
        for b in (*buttons, self.save):  # share the width: a wide font must not widen the side panel
            b.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Fixed)
        for b in buttons:
            row.addWidget(b, len(b.text()))
        save_row.addWidget(self.save, 0)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.addLayout(form)
        lay.addLayout(row)
        lay.addLayout(save_row)
        lay.addWidget(self.status)
        for edit in (self.entry, self.exit):
            edit.editingFinished.connect(self.changed)

    def _rewrite(self, edit: QLineEdit, extra: str | None = None):
        items, risk = terms(edit.text())
        if extra:
            (risk if extra.split("(")[0].strip() in RISK else items).append(extra)
        limit = [i for i in items if i.split("(")[0].strip() in LIMITS]  # a limit entry is always joined with &
        items = [i for i in items if i not in limit]
        text = combine(items, self.logic.currentText(), risk, self.threshold.value())
        if limit and text:
            text = (f"({text})" if len(items) > 1 and self.logic.currentText() != "and" else text) + f" & {limit[-1]}"
        edit.setText(text or (limit[-1] if limit else ""))

    def add(self, edit: QLineEdit):
        block = self.block.currentText().strip()
        if block:
            self._rewrite(edit, block)
            self.changed.emit()

    def apply_logic(self):
        self._rewrite(self.entry)
        self._rewrite(self.exit)
        self.changed.emit()

    def fill_mode(self) -> str:
        """``"intrabar"`` or ``"close"`` (:data:`tradebot.algorithms.combo.FILLS`)."""
        return FILLS[1] if self.fills.isChecked() else FILLS[0]

    def algorithm(self) -> Combo:
        """The combo of the current rules; falls back to the defaults, with the problem in the status line."""
        try:
            algo = check(self.entry.text(), self.exit.text(), self.fill_mode())
            self.status.setText("")
            return algo
        except ValueError as e:
            self.status.setText(f"Rule error: {e}")
            return Combo()

    def _save(self):
        try:
            save_combo(self.name.text().strip(), self.entry.text(), self.exit.text(), fills=self.fill_mode())
        except ValueError as e:
            self.status.setText(f"Can't save: {e}")
            return
        self.status.setText(f"Saved {self.name.text().strip()}.")
        self.saved.emit(self.name.text().strip())


def pool_picker() -> MemberPicker:
    """The pool's candidates (#21): every poolable strategy and every indicator with a default rule, all checked."""
    members, _ = default_pool()
    strategies = [n for n in members if n in ALGORITHMS]
    choices = {n: (n, STRATEGIES.get(n) or ALGORITHMS.get(n).description) if n in strategies
               else (f"{n} · filter", RULES[n].description) for n in members}
    return MemberPicker(choices, members, strategies,
                        "Let the optimizer pick from every strategy and indicator, plugins included.")


class ScreenerView(QWidget):
    open_symbol = pyqtSignal(str)
    status = pyqtSignal(str)

    PRESETS = {
        "Custom": "",
        "Oversold (RSI < 30)": "rsi < 30",
        "Overbought (RSI > 70)": "rsi > 70",
        "Uptrend (close > SMA50 > SMA200)": "close > sma50; sma50 > sma200",
        "Golden zone pullback": "close > sma200; rsi < 45",
        "Momentum leaders (+10% 1M)": "change_1m > 0.10",
        "Large caps (> $100B)": "market_cap > 1e11",
        "High volatility (ATR > 4%)": "atr_pct > 0.04",
        "Unusual volume (> 2× average)": "volume_ratio > 2",
        "Cheap and profitable (P/E < 15, margin > 10%)": "pe < 15; profit_margin > 0.10",
        "Dividend payers (yield > 3%)": "dividend_yield > 0.03",
        "Earnings within 14 days": "days_to_earnings <= 14",
    }

    def __init__(self, engine, themes: ThemeManager, watchlist: list[str]):
        super().__init__()
        self.engine = engine
        self.symbols = QPlainTextEdit(", ".join(watchlist))
        self.symbols.setMaximumHeight(70)
        self.preset = QComboBox()
        self.preset.addItems(list(self.PRESETS))
        self.preset.currentTextChanged.connect(lambda k: self.filters.setText(self.PRESETS[k]) if self.PRESETS[k] else None)
        self.filters = QLineEdit()
        self.filters.setPlaceholderText("filters separated by ';'  e.g.  rsi < 35; close > sma200; market_cap > 1e10")
        run = QPushButton("Run screen")
        run.setObjectName("Primary")
        run.clicked.connect(self.run)
        self.progress = QProgressBar()
        self.progress.setRange(0, 0)
        self.progress.hide()
        self.model = DataFrameModel(formats={
            "change_1d": pct, "change_1m": pct, "change_1y": pct, "atr_pct": pct,
            "market_cap": lambda v: f"{v / 1e9:,.1f}B", "avg_volume": lambda v: f"{v:,.0f}",
            "volume_ratio": lambda v: f"{v:.2f}×",
            "pe": lambda v: f"{v:.1f}", "forward_pe": lambda v: f"{v:.1f}", "ps": lambda v: f"{v:.1f}",
            "profit_margin": pct, "operating_margin": pct, "revenue_growth": pct, "earnings_growth": pct,
            "dividend_yield": pct, "days_to_earnings": lambda v: f"{v:.0f}",
        }, colors=_signed_color(themes, {"change_1d", "change_1m", "change_1y", "revenue_growth", "earnings_growth"}))
        table = self.table = _table(self.model)
        table.doubleClicked.connect(lambda idx: self.open_symbol.emit(self.model.df.iat[idx.row(), 0]))
        hint = QLabel("Columns: close, change_1d/1m/1y, rsi, sma50, sma200, atr_pct, avg_volume, volume_ratio, market_cap · stocks only, added when a filter uses "
                      "them: pe, forward_pe, ps, profit_margin, operating_margin, revenue_growth, earnings_growth, "
                      "dividend_yield, days_to_earnings · double-click a row to chart it")
        hint.setWordWrap(True)
        hint.setObjectName("Muted")

        top = QGridLayout()
        top.addWidget(QLabel("Universe"), 0, 0)
        top.addWidget(self.symbols, 0, 1, 1, 3)
        top.addWidget(QLabel("Preset"), 1, 0)
        top.addWidget(self.preset, 1, 1)
        top.addWidget(self.filters, 1, 2)
        top.addWidget(run, 1, 3)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(16, 16, 16, 16)
        lay.addWidget(_title("Screener"))
        box = card()
        box.layout().addLayout(top)
        lay.addWidget(box)
        lay.addWidget(self.progress)
        self.results = TableWithEmpty(table, self.model, themes, "screener", "Nothing screened yet",
                                      "Pick a preset or type filters, then press Run screen.")
        lay.addWidget(self.results, 1)
        lay.addWidget(hint)

    def show_symbols(self, name: str, symbols: list[str]):
        """Another page's symbols as the universe (the Heat map, #439)."""
        self.symbols.setPlainText(", ".join(symbols))
        self.status.emit(f"{name}: {len(symbols)} symbols in the universe. Run screen starts")

    def run(self):
        from tradebot.screener import run_screen

        symbols = [s.strip() for s in self.symbols.toPlainText().replace("\n", ",").split(",") if s.strip()]
        filters = [f.strip() for f in self.filters.text().split(";") if f.strip()]
        start = pd.Timestamp.now(tz="UTC") - pd.Timedelta(days=420)
        self.progress.show()
        self.status.emit(f"screening {len(symbols)} symbols …")

        def done(table):
            self.progress.hide()
            self.results.empty.set_message("No symbol matches", "Loosen a filter, or add symbols to the universe.")
            self.model.set_frame(table)
            wide = len(table.columns) > 14  # with the fundamentals: size to the content (the table scrolls) so no header is cut
            self.table.horizontalHeader().setSectionResizeMode(
                QHeaderView.ResizeMode.ResizeToContents if wide else QHeaderView.ResizeMode.Stretch)
            self.status.emit(f"screener: {len(table)} of {len(symbols)} match")

        def failed(err):
            self.progress.hide()
            self.status.emit(f"screener failed: {err}")

        run_async(lambda: run_screen(symbols, lambda s: self.engine.get_ohlc(s, "1d", start=start), filters), done, failed)


# -- news -------------------------------------------------------------------------------------------------
class NewsView(QWidget):
    status = pyqtSignal(str)
    open_symbol = pyqtSignal(str)
    REFRESH_MS = 5 * 60 * 1000

    def __init__(self, themes: ThemeManager, symbols_fn):
        super().__init__()
        self.themes, self.symbols_fn = themes, symbols_fn
        self.list = QListWidget()
        self.list.setWordWrap(True)
        self.list.setSpacing(4)
        enable_kinetic_scroll(self.list)
        self.list.itemActivated.connect(open_link)
        self.filter = QLineEdit()
        self.filter.setPlaceholderText("filter headlines …")
        self.filter.textChanged.connect(self._render)
        self.publisher = QComboBox()
        self.publisher.setToolTip("Show the headlines of one publisher")
        self.publisher.addItem("All sources", "")
        self.publisher.currentIndexChanged.connect(lambda _: self._render())
        refresh = QPushButton("Refresh")
        refresh.setObjectName("Primary")
        refresh.clicked.connect(self.refresh)
        self.auto = QCheckBox("auto-refresh every 5 min")
        self.auto.setChecked(True)
        self.timer = QTimer(self, interval=self.REFRESH_MS, timeout=self.refresh)
        self.auto.toggled.connect(lambda on: self.timer.start() if on else self.timer.stop())
        self.items = []
        head = QHBoxLayout()
        head.addWidget(_title("News"))
        head.addStretch()
        head.addWidget(self.publisher)
        head.addWidget(self.filter)
        head.addWidget(self.auto)
        head.addWidget(refresh)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(16, 16, 16, 16)
        lay.addLayout(head)
        self.shown = []  # the headlines in the list, in row order
        self.list.currentRowChanged.connect(self._show_detail)
        self.reader = self._build_reader()
        split = QSplitter(Qt.Orientation.Horizontal)
        split.addWidget(self.list)
        split.addWidget(self.reader)
        split.setStretchFactor(0, 2)
        split.setStretchFactor(1, 3)
        lay.addWidget(split, 1)
        hint = QLabel("Watchlist and portfolio symbols · pick a headline to read it, double-click to open it in the browser")
        hint.setObjectName("Muted")
        lay.addWidget(hint)
        themes.changed.connect(lambda _: self._render())

    def _build_reader(self) -> QFrame:
        """The reading pane (#191): the picked headline in full, with the two things to do with it."""
        pane = QFrame(objectName="Card")
        self.reader_meta = QLabel(wordWrap=True)
        self.reader_title = QLabel(objectName="Title", wordWrap=True)
        self.reader_body = QLabel(wordWrap=True, alignment=Qt.AlignmentFlag.AlignTop)
        self.reader_body.setObjectName("Muted")
        self.reader_open = QPushButton("Open article")
        self.reader_chart = QPushButton("Open chart")
        self.reader_open.clicked.connect(lambda: self.shown and self._open_row(self.list.currentRow()))
        self.reader_chart.clicked.connect(lambda: self.shown and self.open_symbol.emit(self.shown[self.list.currentRow()].symbol))
        self.reader_empty = EmptyState(self.themes, "news", "Pick a headline", "Its summary and the links appear here.")
        buttons = QHBoxLayout()
        buttons.addWidget(self.reader_open)
        buttons.addWidget(self.reader_chart)
        buttons.addStretch()
        self.reader_page = QWidget()
        page = QVBoxLayout(self.reader_page)
        page.setContentsMargins(20, 20, 20, 20)
        page.setSpacing(12)
        for w in (self.reader_meta, self.reader_title, self.reader_body):
            page.addWidget(w)
        page.addLayout(buttons)
        page.addStretch()
        self.reader_stack = QStackedWidget()
        self.reader_stack.addWidget(self.reader_empty)
        self.reader_stack.addWidget(self.reader_page)
        box = QVBoxLayout(pane)
        box.setContentsMargins(0, 0, 0, 0)
        box.addWidget(self.reader_stack)
        return pane

    def _open_row(self, row: int):
        if 0 <= row < len(self.shown):
            QDesktopServices.openUrl(QUrl(self.shown[row].url))

    def _show_detail(self, row: int):
        if not 0 <= row < len(self.shown):
            self.reader_stack.setCurrentWidget(self.reader_empty)
            return
        n, t = self.shown[row], self.themes.current
        self.reader_meta.setText(f"<span style='color:{t.accent}; font-weight:600'>{html.escape(n.symbol)}</span>"
                                 f"&nbsp;&nbsp;<span style='color:{t.muted}'>{html.escape(n.publisher)} · {n.published:%Y-%m-%d %H:%M}</span>")
        self.reader_title.setText(n.title)
        self.reader_body.setText(n.summary or "No summary from the publisher. Open the article to read it.")
        self.reader_stack.setCurrentWidget(self.reader_page)

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._render()  # re-wrap headlines to the new width

    def showEvent(self, event):
        super().showEvent(event)
        if not self.items:
            self.refresh()
            self.timer.start()

    def refresh(self):
        from tradebot.news import fetch_news_report

        symbols = self.symbols_fn()
        self.status.emit(f"fetching news for {len(symbols)} symbols …")
        run_async(lambda: fetch_news_report(symbols, 100), self._loaded, lambda e: self.status.emit(f"news failed: {e}"))

    def _loaded(self, result):
        self.items, errors = result
        keep = self.publisher.currentData()
        self.publisher.blockSignals(True)
        self.publisher.clear()
        self.publisher.addItem("All sources", "")
        for name in sorted({n.publisher for n in self.items if n.publisher}, key=str.lower):
            self.publisher.addItem(name, name)
        self.publisher.setCurrentIndex(max(self.publisher.findData(keep), 0))
        self.publisher.blockSignals(False)
        self._render()
        failed = f" · {len(errors)} source{'s' if len(errors) != 1 else ''} failed, see Settings" if errors else ""
        self.status.emit(f"{len(self.items)} headlines{failed}")

    def _render(self):
        needle, publisher = self.filter.text().lower(), self.publisher.currentData()
        items = [n for n in self.items if (not needle or needle in (n.title + n.summary + n.symbol).lower())
                 and (not publisher or n.publisher == publisher)]
        self.shown = items
        fill_news_list(self.list, items, self.themes)
        self._show_detail(self.list.currentRow())


# -- portfolio --------------------------------------------------------------------------------------------
class DonutChart(QWidget):
    """Asset-allocation donut with legend. With ``names`` the legend rows are symbols: the ticker and
    the product's name beneath it (#310). A legend taller than the widget folds its tail into "other"
    instead of dropping the name line."""

    LEGEND_ROW = 32

    def __init__(self, themes: ThemeManager, names: bool = False):
        super().__init__()
        self.themes, self.names, self.top = themes, names, 7
        self.weights = pd.Series(dtype=float)
        self.setMinimumSize(280, 150)  # the legend folds into "other": a 640 px window has room
        themes.changed.connect(lambda _: self.update())
        name_feed().changed.connect(self.update)

    def set_weights(self, weights: pd.Series, top: int = 7):
        if len(weights) > top:
            weights = pd.concat([weights.iloc[:top], pd.Series({"other": weights.iloc[top:].sum()})])
        self.top, self.weights = top, weights
        if self.names:
            request_names(str(k) for k in weights.index)
        self.update()

    def shown(self) -> pd.Series:
        """The weights as drawn: as many rows as fit, the rest summed into "other"."""
        w = self.weights
        room = max(2, (self.height() - 8) // self.LEGEND_ROW) if self.names else len(w)
        if len(w) > room:  # the last row is the sum of the rest
            w = pd.concat([w.iloc[:room - 1], pd.Series({"other": w.iloc[room - 1:].sum()})])
        return w

    def legend_name(self, key: str) -> str:
        return NAMES.name(key) if self.names and key != "other" else ""

    def event(self, e):
        if e.type() == QEvent.Type.ToolTip and self.names:
            row = int((e.pos().y() - self._legend_top()) // self.LEGEND_ROW)
            keys = list(self.shown().index)
            if 0 <= row < len(keys) and (name := self.legend_name(str(keys[row]))):
                QToolTip.showText(e.globalPos(), symbol_tip(str(keys[row]), name), self)
                return True
        return super().event(e)

    def _legend_top(self) -> float:
        return max(4.0, (self.height() - len(self.shown()) * self.LEGEND_ROW) / 2)

    def paintEvent(self, event):
        weights = self.shown()
        if weights.empty:
            return
        t = self.themes.current
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        side = min(self.height() - 20, self.width() * 0.5)
        rect = QRectF(10, (self.height() - side) / 2, side, side)
        start = 90 * 16
        colors = [QColor(c) for c in t.series * 3]
        for i, w in enumerate(weights):
            span = -int(round(w * 360 * 16))
            pen = QPen(colors[i], side * 0.16)
            pen.setCapStyle(Qt.PenCapStyle.FlatCap)
            p.setPen(pen)
            inset = side * 0.08
            p.drawArc(rect.adjusted(inset, inset, -inset, -inset), start, span)
            start += span
        x0, y = rect.right() + 24, self._legend_top() if self.names else rect.top() + 10
        step = self.LEGEND_ROW if self.names else 22
        for i, (key, w) in enumerate(weights.items()):
            p.fillRect(QRectF(x0, y + step / 2 - 5, 10, 10), colors[i])
            share = f"{w * 100:.1f}%"
            share_w = p.fontMetrics().horizontalAdvance(share)
            left, right = x0 + 18, self.width() - 8
            p.setPen(qcolor(t.text))
            p.drawText(QRectF(right - share_w, y, share_w, step),
                       int(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter), share)
            row = QRectF(left, y, max(right - share_w - 10 - left, 20), step)
            if self.names:
                draw_symbol(p, row, str(key), self.legend_name(str(key)), self.font(),
                            QColor(t.text), QColor(t.muted))
            else:
                p.drawText(row, int(Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter), str(key))
            y += step
        p.end()


class _Legend(QWidget):
    """The performance chart's legend (#310): a colour swatch and a row per line. The benchmark is a
    symbol row, ticker over name; the portfolio's own line has no name to show."""

    def __init__(self, themes: ThemeManager):
        super().__init__()
        self.themes = themes
        self.rows = QVBoxLayout(self)
        self.rows.setContentsMargins(0, 0, 0, 0)
        self.rows.setSpacing(2)
        self.rows.addStretch()
        self.hide()

    def set_entries(self, entries: list[tuple[str, str]], benchmark: str):
        """``entries``: (line name, colour); the line that is or ends with ``benchmark`` shows its name."""
        while self.rows.count() > 1:
            w = self.rows.takeAt(0).widget()
            if w:
                w.setParent(None)
                w.deleteLater()
        for text, color in entries:
            row = QWidget()
            lay = QHBoxLayout(row)
            lay.setContentsMargins(0, 0, 0, 0)
            swatch = QLabel()
            swatch.setFixedSize(10, 10)
            swatch.setStyleSheet(f"background: {color}; border-radius: 2px;")
            lay.addWidget(swatch)
            is_bench = bool(benchmark) and text.endswith(benchmark)
            label = SymbolLabel(self.themes, benchmark if is_bench else text, None if is_bench else "")
            if is_bench and text != benchmark:
                swatch.setToolTip(text)
            lay.addWidget(label, 1)
            self.rows.insertWidget(self.rows.count() - 1, row)
        self.setVisible(bool(entries))


TOTAL_RETURN_TIP = ("What the portfolio has made since the first purchase, as Scalable Capital's "
                    "\"since purchase\" counts it: the current positions' gain (open), what "
                    "sales realised after fees (sold), and the dividends after tax. Realised "
                    "gains need the dated transactions (Transactions CSV in Settings, Brokers).")


def _analysis_inputs(brokers: list[str], engine, journal_factory) -> dict:
    """What an analysis reads before it computes anything (blocking): the export's account, the fills, how far
    back the prices go, the price rules and an empty memo of the closes."""
    from tradebot.config import load_config
    from tradebot.portfolio_account import load_account, price_rules

    account = load_account(brokers, engine)  # the export's trades, transfers and cash (#309)
    if account:
        for sym, text in account.names.items():
            NAMES.remember(sym, text)  # the export's own description beats a lookup (#310)
    j = journal_factory()
    fills = account.fills if account else j.fills("real")
    j.close()
    first = min((pd.Timestamp(f["time"]) for f in fills), default=None)
    since = pd.Timestamp.now(tz="UTC") - pd.Timedelta(days=365)
    if first is not None:
        first = first.tz_localize("UTC") if first.tzinfo is None else first
        since = min(since, first - pd.Timedelta(days=5))
    by_coin = bool(load_config().get("portfolio", {}).get("etps_by_coin", False))
    rules = price_rules(engine, account.names if account else {}, by_coin)
    return {"account": account, "fills": fills, "since": since, "rules": rules, "closes": {}}


#: the Holdings tab's figures, labelled with the portfolio currency once loaded (#347)
KPI_LABELS = {"value": "Total equity", "cost": "Cost basis", "gain": "Unrealised gain",
              "total": "Total return since purchase"}


class PortfolioView(QWidget):
    open_symbol = pyqtSignal(str)
    status = pyqtSignal(str)
    loaded = pyqtSignal(list)

    def __init__(self, engine, themes: ThemeManager, journal_factory=None, settings: Settings | None = None,
                 symbol_search=None):
        super().__init__()
        self.engine, self.themes = engine, themes
        self._symbol_search = symbol_search or SymbolSearch(watchlist)
        self._settings = settings  # where the performance plot keeps its auto-fit and log toggles
        self._journal_factory = journal_factory
        self._pf = None  # the last loaded PortfolioSummary, input of the analytics (#169)
        self._total = None  # its total return since purchase, kept with it
        self._kept = None  # the portfolio kept from the last run, shown until it's loaded again
        self._inputs: dict = {}  # what the last analysis read, kept for a period change (#324)
        self.checks = {name: QCheckBox(name) for name in BROKERS.names()}
        # the brokers that are set up; the phone has no such choice and loads what it has
        ready = [n for n in self.checks if n != "paper" and broker_credentials(n)]
        for name in ready or ["scalable" if "scalable" in self.checks else next(iter(self.checks))]:
            self.checks[name].setChecked(True)
        self._analysed = None  # the portfolio the Analytics tab was filled for
        self._wallets_read = False
        self._due = True  # loaded when the page first opens, if there is anything to load
        load = QPushButton("Load portfolio")
        load.setObjectName("Primary")
        load.clicked.connect(self.load)
        checks = QWidget()  # wraps: Rune's switches are wider than check boxes, and brokers get added
        flow = FlowLayout(checks, spacing=12)
        flow.addWidget(QLabel("Brokers:"))
        for cb in self.checks.values():
            flow.addWidget(cb)
        brokers = QHBoxLayout()
        brokers.addWidget(checks, 1)
        brokers.addWidget(load, 0, Qt.AlignmentFlag.AlignTop)

        self.dividends = DividendsView(themes)
        self.dividends.open_symbol.connect(self.open_symbol)
        self.wallets = WalletsView(engine, themes)  # #312
        self.wallets.status.connect(self.status)
        self.wallets.changed.connect(self.load)
        self.wallet_check = QCheckBox("Wallets")
        self.wallet_check.setToolTip("Include the watched crypto wallets (Wallets tab)")
        self.wallet_check.setChecked(bool(self.wallets.service.store.wallets()))
        lay = QVBoxLayout(self)
        lay.setContentsMargins(16, 16, 16, 16)
        lay.addWidget(_title("Portfolio & Dividends"))
        box = card()
        box.layout().addLayout(brokers)
        box.layout().addWidget(self.wallet_check)  # its own row: the brokers row is as wide as 1024 allows
        lay.addWidget(box)
        self.pages = QTabWidget()  # Holdings | Dividends | Analytics (#270)
        self.pages.addTab(self._holdings_page(), "Holdings")
        self.pages.addTab(self.dividends, "Dividends")
        self.analytics_page = self._analytics_page()
        self.pages.addTab(self.analytics_page, "Analytics")
        self.xray = XRayView(themes)  # #421
        self.xray.open_symbol.connect(self.open_symbol)
        self.pages.addTab(self.xray, "X-ray")
        self.pages.addTab(self.wallets, "Wallets")
        self.pages.currentChanged.connect(self._fill_page)
        lay.addWidget(self.pages, 1)
        # the last run's portfolio, there before the page is first opened; after the window has
        # connected ``loaded``, so the symbol search and the news get its symbols too
        QTimer.singleShot(0, self._restore)

    def _restore(self):
        """Show the portfolio kept from the last run, with the brokers it came from ticked."""
        from tradebot import portfolio_snapshot

        if self._pf is not None:  # loaded already
            return
        kept = portfolio_snapshot.load()
        if kept is None or not any(b in self.checks for b in kept.brokers):
            return
        for name, cb in self.checks.items():
            cb.setChecked(name in kept.brokers)
        self.wallet_check.setChecked(kept.wallets and bool(self.wallets.service.store.wallets()))
        self._kept = kept
        self._show_holdings(kept.pf)
        if kept.total is not None:  # else the dash it starts with, until the load has the transactions
            self._set_total(kept.total)

    def prewarm(self, size):
        """Style, lay out and draw the hidden page once, so the first click on Portfolio doesn't
        pay for it (and in Liquid for its lenses' GL setup): that first paint took 65-75 ms there,
        twice a later one. Not a show: nothing loads."""
        if self.isVisible():
            return
        self.resize(size)
        self.grab()

    def showEvent(self, event):
        """The first time the page opens it shows the kept portfolio, if there is one, and loads it from the brokers."""
        super().showEvent(event)
        if self._due and self._loadable():
            self._due = False  # now: hiding and showing the page again must not load it twice
            QTimer.singleShot(0, self.load)  # after this paint: the click shows data first

    def _fill_page(self, _index: int = 0):
        """The opened tab gets its figures without a click: Analytics once for each load, Wallets once a run."""
        page = self.pages.currentWidget()
        if page is self.wallets and not self._wallets_read and self.wallets.service.store.wallets():
            self._wallets_read = True
            self.wallets.refresh()
        elif page is self.analytics_page and self._pf is not None and self._kept is None and self._analysed is not self._pf:
            self.analyze()

    def _loadable(self) -> bool:
        """Whether a broker or a wallet is set up: without one the page says what to do."""
        return self._kept is not None or any(n != "paper" and cb.isChecked() and broker_credentials(n) for n, cb in self.checks.items()) \
            or (self.wallet_check.isChecked() and bool(self.wallets.service.store.wallets()))

    def _holdings_page(self) -> QWidget:
        # the dividend figures moved to the Dividends tab (#270); Holdings keeps value and gain
        self.kpis = {k: Kpi(label) for k, label in list(KPI_LABELS.items())[:3]}
        self.kpis["gain"].value.setTextFormat(Qt.TextFormat.RichText)
        # as Scalable's "since purchase" counts it (#282): unrealised + realised + dividends
        self.kpis["total"] = Kpi(KPI_LABELS["total"], DASH)
        self.kpis["total"].value.setTextFormat(Qt.TextFormat.RichText)
        self.kpis["total"].setToolTip(TOTAL_RETURN_TIP)
        self.donut = DonutChart(self.themes, names=True)
        self.by_class = DonutChart(self.themes)
        self.model = DataFrameModel(formats={
            "weight": pct, "current_yield": pct, "annual_yield": pct, "yield_on_cost": pct,
            "value": lambda v: f"{v:,.2f}", "price": lambda v: f"{v:,.4g}",
            "annual_income": lambda v: f"{v:,.2f}",
        })
        table = _table(self.model)
        install_symbol_column(table, 0, self.themes)
        table.doubleClicked.connect(lambda idx: self.open_symbol.emit(self.model.df.iat[idx.row(), 0]))
        charts = QHBoxLayout()
        charts.addWidget(card(QLabel("Allocation by holding"), self.donut), 2)
        charts.addWidget(card(QLabel("Allocation by asset class"), self.by_class), 1)
        page = QWidget()
        hl = QVBoxLayout(page)
        hl.setContentsMargins(0, 12, 0, 0)
        hl.addWidget(kpi_strip(self.kpis.values()))
        hl.addLayout(charts)
        hl.addWidget(TableWithEmpty(table, self.model, self.themes, "wallet", "No portfolio loaded",
                                    "Tick your brokers and press Load portfolio to see holdings "
                                    "and dividend income."), 1)
        return page

    def _analytics_page(self) -> QWidget:
        """Analytics (#169): performance against a benchmark, correlation, risk, rebalancing."""
        setup = load_config().get("portfolio", {})  # kept, and synced with the phone (#345)
        self.benchmark = QLineEdit(str(setup.get("benchmark") or "SPY"),
                                   toolTip="Benchmark symbol, e.g. SPY, URTH (MSCI World) or BTC/USDT")
        self.benchmark.editingFinished.connect(lambda: self._save_setup("benchmark", self.benchmark))
        self.benchmark_hint = self.benchmark.toolTip()
        self.benchmark.textChanged.connect(self._benchmark_tip)
        name_feed().changed.connect(self._benchmark_tip)
        self.benchmark_symbols = SymbolCompleter(self.benchmark, self._symbol_search)
        self.benchmark_symbols.chosen.connect(self._benchmark_chosen)
        self.targets = QLineEdit(placeholderText="target allocation, e.g. AAPL=40, MSFT=40, BTC/USDT=20",
                                 toolTip="Weights in percent (any scale, normalised); holdings not listed are sold")
        self.targets.setText(str(setup.get("targets") or ""))
        self.targets.editingFinished.connect(lambda: self._save_setup("targets", self.targets))
        self.analyze_btn = QPushButton("Analyze")
        self.analyze_btn.clicked.connect(self.analyze)
        # #276: a period restarts the comparison; Value shows the money against the same money in
        # the benchmark, Return the time-weighted lines
        self.perf_period = QComboBox(
            toolTip="Restart the comparison at the period's first day, with the value then as the "
                    "first deposit")
        for key, text in PERF_PERIODS.items():
            self.perf_period.addItem(text, key)
        self.perf_period.setCurrentIndex(len(PERF_PERIODS) - 1)
        self.perf_period.currentIndexChanged.connect(self._period_changed)
        self.perf_view = QComboBox(
            toolTip="Return: time-weighted, cash flows removed. Value: the portfolio against every "
                    "deposit invested in the benchmark")
        self.perf_view.addItems(["Return", "Value"])
        self.perf_view.currentIndexChanged.connect(self._view_changed)
        self._last_analysis: dict | None = None
        row = QHBoxLayout()
        row.addWidget(QLabel("Benchmark:"))
        row.addWidget(self.benchmark)
        row.addWidget(self.perf_period)
        row.addWidget(self.perf_view)
        row.addWidget(self.targets, 2)
        row.addWidget(self.analyze_btn)
        self.perf_summary = QLabel("Shown once the portfolio is loaded: needs the journal for the history.")
        self.perf_summary.setWordWrap(True)
        self.perf_plot = pg.PlotWidget(axisItems={"bottom": pg.DateAxisItem()})
        self.perf_plot.setMinimumHeight(180)
        self.perf_fit = PlotAutoFit(self.perf_plot, self._settings, "portfolio.autofit", self.themes.touch,
                                    log_key="portfolio.log")
        self.perf_fit.note.connect(self.status)
        style_plot(self.perf_plot, self.themes.current)
        self.themes.changed.connect(lambda t: style_plot(self.perf_plot, t))
        self.perf_legend = _Legend(self.themes)  # a row per line: the ticker, the name beneath (#310)
        self.perf_figures = PerformancePanel(self.themes, self.perf_legend)
        self.perf_notes = PriceNotes()
        self.corr_model, self.risk_model, self.reb_model = DataFrameModel(), DataFrameModel(formats={
            "weight": pct, "volatility": pct, "risk_share": pct}), DataFrameModel(formats={
            "value": lambda v: f"{v:,.2f}", "weight": pct, "target": pct, "trade_value": lambda v: f"{v:+,.2f}",
            "quantity": lambda v: f"{v:+,.6g}"})
        perf = QWidget()
        pl = QVBoxLayout(perf)
        pl.addWidget(self.perf_summary)
        plot_row = QHBoxLayout()
        plot_row.addWidget(self.perf_plot, 1)
        plot_row.addWidget(self.perf_figures)
        pl.addLayout(plot_row, 1)
        pl.addWidget(self.perf_notes)
        self.analytics = QTabWidget()
        self.analytics.addTab(perf, "Performance")
        for title, model in (("Correlation", self.corr_model), ("Risk", self.risk_model),
                             ("Rebalancing", self.reb_model)):
            self.analytics.addTab(_table(model), title)
        page = QWidget()
        al = QVBoxLayout(page)
        al.setContentsMargins(0, 12, 0, 0)
        al.addLayout(row)
        al.addWidget(self.analytics, 1)
        return page

    def _benchmark_tip(self, *_):
        """Variant B of #310 for the benchmark chip: the name in the tooltip, not beside the ticker."""
        symbol = self.benchmark.text().strip()
        name = NAMES.name(symbol) if symbol else ""
        self.benchmark.setToolTip(f"{symbol_tip(symbol, name)}\n\n{self.benchmark_hint}" if name
                                  else self.benchmark_hint)
        if symbol:
            request_names([symbol])

    def _benchmark_chosen(self, _symbol: str):
        """Picked from the search: kept, and compared with at once when an analysis is shown."""
        self._save_setup("benchmark", self.benchmark)
        if self._pf is not None and self._last_analysis is not None:
            self.analyze(reuse=True)

    def analyze(self, *, reuse: bool = False):
        """``reuse`` keeps what the last analysis of this portfolio and these brokers read."""
        from tradebot.portfolio_analytics import analyse, parse_targets

        if self._pf is None:
            self.status.emit("load the portfolio first")
            return
        try:
            targets = parse_targets(self.targets.text()) if self.targets.text().strip() else None
        except ValueError as e:
            self.status.emit(f"target allocation: {e}")
            return
        from tradebot.journal import Journal

        self._analysed = self._pf
        pf, bench, engine = self._pf, self.benchmark.text().strip(), self.engine
        period = self.perf_period.currentData() or "all"
        factory = self._journal_factory or Journal
        brokers = [n for n, cb in self.checks.items() if cb.isChecked()]
        self.status.emit("analysing the portfolio …")

        key = (tuple(brokers), id(pf), self.wallet_check.isChecked())
        kept = self._inputs if reuse and self._inputs.get("key") == key else {}

        def work():
            inputs = kept or {"key": key, **_analysis_inputs(brokers, engine, factory)}
            account, closes = inputs["account"], inputs["closes"]

            def close(sym):
                if sym not in closes:
                    closes[sym] = engine.get_ohlc(sym, "1d", start=inputs["since"])["close"]
                return closes[sym]

            if "priced" not in inputs:  # the wallets are asked once too (#312)
                inputs["priced"] = self._with_wallets(list(inputs["fills"]), close)
            fills, priced = inputs["priced"]
            out = analyse(priced, pf, fills, bench, targets, period=period,
                          moves=account.moves or None if account else None,
                          cash=account.cash if account else None, rules=inputs["rules"])
            self._inputs = inputs
            return out

        run_async(work, self.show_analytics, lambda e: self.status.emit(f"analysis failed: {e}"))

    def _with_wallets(self, fills: list, raw_close):
        """The wallets' history as fills (#312) and a ``close`` that prices ``wallet:SYM`` in EUR."""
        from tradebot.wallets.service import eur_series

        if not self.wallet_check.isChecked() or not self.wallets.service.store.wallets():
            return fills, raw_close
        extra, notes = self.wallets.fetch_fills(raw_close)
        if notes:
            self.status.emit("; ".join(notes))

        def close(sym):
            if sym.startswith("wallet:"):
                return eur_series(raw_close, sym[len("wallet:"):])
            return raw_close(sym)

        return fills + extra, close

    def _period_changed(self, _index: int):
        if self._pf is not None and self._last_analysis is not None:
            self.analyze(reuse=True)

    def _view_changed(self, _index: int):
        if self._last_analysis is not None:
            self.show_analytics(self._last_analysis)

    def show_analytics(self, out: dict):
        t = self.themes.current
        self._last_analysis = out
        self.perf_plot.clear()
        self.perf_legend.set_entries([], "")
        perf = out["performance"]
        s = perf["summary"] if perf else {}
        if s:
            bench_name = self.benchmark.text() or "Benchmark"
            value_view = self.perf_view.currentText() == "Value"
            self.perf_plot.getPlotItem().hover_suffix = "" if value_view else " %"  # what the hover shows
            if value_view:
                lines = (("Portfolio", perf["value"]["total"], 1),
                         (f"Same money in {bench_name}", perf["shadow"], 1))
            else:
                lines = (("Portfolio (TWR)", perf["twr"], 100), (bench_name, perf["bench"], 100))
            entries, drawn = [], []
            for (name, ser, scale), color in zip(lines, t.series):
                if len(ser):
                    self.perf_plot.plot(epoch_seconds(ser.index), ser.to_numpy(dtype=float) * scale,
                                        pen=pg.mkPen(qcolor(color), width=2), name=name)
                    entries.append((name, color))
                    drawn.append(ser.astype(float) * scale)
            self.perf_fit.set_data(*on_common_x(drawn))
            self.perf_legend.set_entries(entries, self.benchmark.text().strip())
            from tradebot.portfolio_quality import notes_for

            period = self.perf_period.currentText()
            self.perf_figures.show_summary(s, "all" if self.perf_period.currentData() == "all" else period, bench_name)
            self.perf_notes.set_notes(notes_for(s, out.get("price_notes", {}), out.get("quality", [])))
            self.perf_summary.hide()
        else:
            self.perf_figures.show_summary(None)
            self.perf_notes.set_notes([])
            self.perf_summary.show()
            self.perf_summary.setText("No journal fills with price data: the history needs orders recorded in the journal.")
        corr, risk, reb = out["correlation"], out["risk"], out["rebalance"]
        self.corr_model.set_frame(corr.round(2).reset_index(names="symbol") if corr is not None else pd.DataFrame())
        self.risk_model.set_frame(risk.sort_values("risk_share", ascending=False).reset_index(names="symbol")
                                  if risk is not None else pd.DataFrame())
        self.reb_model.set_frame(reb if reb is not None else pd.DataFrame())
        self.status.emit("portfolio analysis done")

    def _save_setup(self, key: str, field: QLineEdit):
        value = field.text().strip() or ("SPY" if key == "benchmark" else "")
        if str(load_config().get("portfolio", {}).get(key, "")) != value \
                and not save_config_value(key, value, table="portfolio"):
            self.status.emit(f"{key} not saved: couldn't write config.toml")

    def synced(self):
        """A phone sync wrote settings or broker files (#345): show them; a loaded portfolio is
        loaded again, as it reads the broker files only on Load."""
        setup = load_config().get("portfolio", {})
        for key, field, default in (("benchmark", self.benchmark, "SPY"), ("targets", self.targets, "")):
            if not field.hasFocus():
                field.setText(str(setup.get(key) or default))
        self.wallets.service.store.reload()
        self.wallets.refresh()
        if self._pf is not None:
            self.load()

    def load(self):
        names = [n for n, cb in self.checks.items() if cb.isChecked()]
        self._due = False
        kept, self._kept = self._kept, None  # loaded once a run; Load and a sync load again
        since = f"portfolio from {kept.saved:%d %b %H:%M} shown; " if kept is not None else ""
        self.status.emit(f"{since}loading portfolio from {', '.join(names)} …")

        def work():
            from tradebot.portfolio_account import cash_of, price_rules, value_holdings

            rules = price_rules(self.engine, {})  # everything in the portfolio currency (#347)
            positions = {n: create_broker(n, data=self.engine).get_positions() for n in names}
            pf = value_holdings(positions, self.engine, rules)
            cash = cash_of(names, self.engine)  # sales kept as cash count (#309)
            pf.cash = rules.amount(cash, "EUR") or 0.0
            if cash and not pf.cash:
                pf.missing[CASH] = f"no {rules.base} rate for EUR"
            return self._add_wallets(pf)

        def failed(error: str):
            self._kept, self._due = kept, True  # tried again when the page is next opened
            self.status.emit(f"portfolio failed: {error}")

        run_async(work, self._loaded, failed)

    def _add_wallets(self, pf):
        """The watched wallets' positions, priced in the portfolio currency (#312, #347), as
        holdings of the portfolio."""
        from tradebot.core.models import AssetClass
        from tradebot.portfolio import DividendInfo, Holding

        if not (self.wallet_check.isChecked() and self.wallets.service.store.wallets()):
            return pf
        positions, notes = self.wallets.fetch()
        if notes:
            self.status.emit("; ".join(notes))
        for p in positions:
            if p.listed and p.price is not None:
                pf.holdings.append(Holding(p.symbol, p.amount, p.price, None, DividendInfo(),
                                           AssetClass.CRYPTO, "crypto"))
            elif p.listed:
                pf.missing[p.symbol] = "no price"
        return pf

    def _loaded(self, pf):
        self._kept, self._due = None, False
        self._show_holdings(pf)
        self.kpis["total"].set(DASH, "reading the transactions …")
        # what the total leaves out is named, as on the phone (#418)
        self.status.emit(f"portfolio: {len(pf.holdings)} holdings" + (f". {pf.missing_note}" if pf.missing else ""))
        brokers = [n for n, cb in self.checks.items() if cb.isChecked()]
        self._total = None
        self._keep()
        self._load_dividends(pf, brokers)
        self._fill_page()

    def _keep(self):
        """Keep the loaded portfolio for the next run (the total return once it's known)."""
        from tradebot import portfolio_snapshot

        portfolio_snapshot.save(self._pf, [n for n, cb in self.checks.items() if cb.isChecked()],
                                self.wallet_check.isChecked(), self._total)

    def _show_holdings(self, pf):
        """The Holdings tab's figures, charts and table for ``pf``."""
        self._pf = pf
        t = self.themes.current
        cur = pf.currency  # every figure here is in it (#347)
        for key, label in KPI_LABELS.items():
            self.kpis[key].label.setText(f"{label} ({cur})")
        self.kpis["value"].set(f"{pf.total_value:,.2f}")
        with_cost = [h for h in pf.holdings if h.cost]
        cost = sum(h.cost for h in with_cost)
        self.kpis["cost"].set(f"{cost:,.2f}" if with_cost else DASH)
        gain = sum(h.value for h in with_cost) - cost
        pct_of = f" ({gain / cost * 100:+.1f} %)" if cost else ""
        self.kpis["gain"].set(signed_html(gain, t, pct_of) if cost else DASH)
        self.donut.set_weights(pf.allocation())
        self.by_class.set_weights(pf.allocation("asset_class").rename(lambda k: KINDS.get(k, k.capitalize())))  # #285
        self.model.set_frame(pf.to_frame().sort_values("value", ascending=False))
        self.xray.set_portfolio(pf)
        self.loaded.emit([h.symbol if h.asset_class.value == "stock" else f"{h.symbol}/USDT" for h in pf.holdings])

    def _show_total_return(self, pf, sales, dists):
        """Total return since purchase (#282): unrealised + realised + dividends after tax; a dash
        without the dated transactions (``sales`` None), which realised gains need."""
        from tradebot.ledger import total_return

        held = [(h.value, h.cost) for h in pf.holdings if h.cost]
        self._set_total(None if sales is None else total_return(held, sales, sum(d.net for d in dists)))
        if pf is self._pf:
            self._keep()

    def _set_total(self, r):
        """The total return KPI from a :class:`~tradebot.ledger.TotalReturn`; None: a dash."""
        self._total = r
        if r is None:
            self.kpis["total"].set(DASH, "needs the transactions CSV")
            return
        self.kpis["total"].set(signed_html(r.total, self.themes.current),
                               f"{r.unrealised:+,.0f} open · {r.realised:+,.0f} sold · "
                               f"{r.dividends:+,.0f} dividends")

    def _load_dividends(self, pf, brokers: list[str]):
        """The Dividends tab's data (#270): the stocks' dividend dates and the dividends the brokers
        booked. A broker whose transactions can't be read is named in the status bar."""
        from tradebot import dividends as dv
        from tradebot import fundamentals, isin
        from tradebot.ledger import Ledger, ledger_events
        from tradebot.portfolio_account import price_rules, realisations_in

        stocks = [h.symbol for h in pf.holdings
                  if h.asset_class.value == "stock" and fundamentals.supported(h.symbol)]

        def work():
            dists, changes, sales, known, failed, dated, covered = [], [], [], {}, [], False, set()
            for name in brokers:
                b, before = create_broker(name, data=self.engine), len(changes)
                if hasattr(b, "trade_changes"):  # a trades file dates the shares too (#277)
                    try:
                        changes += b.trade_changes()
                        known |= b.isin_tickers()
                    except (OSError, ValueError) as exc:
                        failed.append(f"{name}: {exc}")
                        continue
                if hasattr(b, "transactions"):
                    try:
                        rows = b.transactions()  # read once: dividends, history, realised (#282)
                    except (OSError, ValueError) as exc:
                        failed.append(f"{name}: {exc}")
                        continue
                    dated = dated or bool(rows)
                    for ev in ledger_events(rows):
                        if ev.isin in known:
                            NAMES.remember(known[ev.isin], ev.name)  # the export's description (#310)
                    dists += dv.distributions(rows)
                    changes += dv.share_changes(rows)
                    sales += Ledger(rows).realisations
                if len(changes) > before:
                    covered.add(name)
            # the journal's live fills are dated too (#277): stocks bought and sold through the app
            from tradebot.journal import Journal

            j = (self._journal_factory or Journal)()
            try:
                jc, jt = dv.journal_changes(j.fills("live"), covered)
            finally:
                j.close()
            changes, known = changes + jc, known | jt
            # every security ever held, sold ones too, for the history (#270)
            tickers = isin.resolve([c.isin for c in changes], known)
            symbols = {*stocks, *(t for t in tickers.values() if fundamentals.supported(t))}
            snaps = fundamentals.load_many(sorted(symbols))
            rules = price_rules(self.engine, {}, base=pf.currency)  # the holdings' currency (#347)
            sales = realisations_in(rules, sales if dated else None)
            return snaps, dists, (changes, tickers), sales, failed, rules

        def done(out):
            snaps, dists, timeline, sales, failed, rules = out
            name_feed().changed.emit()
            self.dividends.rules = rules
            self.dividends.set_data(pf, snaps, dists, timeline=timeline)
            self._show_total_return(pf, sales, dv.in_currency(dists, rules))
            if failed:
                self.status.emit("; ".join(["transactions: " + "; ".join(failed), *left_out]))

        left_out = [pf.missing_note] if pf.missing else []  # this line replaces the one that named them
        run_async(work, done, lambda e: self.status.emit("; ".join([f"dividends failed: {e}", *left_out])))


# -- backtest lab -----------------------------------------------------------------------------------------
#: the analytics' period choice (#276): key for ``portfolio_analytics.period_start``, label
SIMULATED = "simulated run"  #: the Monte Carlo fan's faint runs: "simulated run 1" … "simulated run 60"
PERF_PERIODS = {"1m": "1M", "3m": "3M", "ytd": "YTD", "1y": "1Y", "all": "All"}


def _heat_cell(table: pd.DataFrame, point) -> str:
    """The monthly-returns heatmap's tooltip: the hovered month and its return."""
    i, j = math.floor(point.y()), math.floor(point.x())
    if not (0 <= i < table.shape[0] and 0 <= j < table.shape[1]):
        return ""
    v = float(table.iat[i, j])
    if not math.isfinite(v):
        return ""
    when = html.escape(f"{table.columns[j]} {table.index[i]}")
    return f"<b>{when}</b><br>{up_down_mark(v)} {v * 100:+.1f} %"


def _earnings_default() -> int:
    from tradebot import fundamentals

    return min(60, fundamentals.blackout_days())


def _blackout(df, symbol, days: int):
    """The earnings mask (#165) of a stock's candles, None when the rule is off or the symbol has no earnings dates."""
    if not days or not symbol:
        return None
    from tradebot import fundamentals

    try:
        return fundamentals.earnings_blackout(df, symbol, days)
    except Exception:  # noqa: BLE001 - a failed fetch must not stop the backtest
        return None


class BacktestView(QWidget):
    status = pyqtSignal(str)
    show_on_chart = pyqtSignal(str, object)
    generation = pyqtSignal(int, float)  # emitted from the worker thread, delivered queued
    meta_step = pyqtSignal(int, int, float)  # meta-search (#90): optimizer runs started, step, best; queued too

    def __init__(self, engine, themes: ThemeManager, watchlist: list[str], symbol_search: SymbolSearch | None = None,
                 settings: Settings | None = None, watchlists_fn=None):
        super().__init__()
        self.engine, self.themes, self.settings = engine, themes, settings
        self.watchlists_fn = watchlists_fn or watchlists  #: name -> symbols, for the list button (#84)
        self._symbol_payloads: dict = {}  # symbol -> its (df, results) after a multi-symbol run
        self._shown_symbol = ""
        self._x = np.empty(0)
        self._fit_series: list = []  # the plotted curves on self._x (NaN where a curve has no value), for auto-fit
        self._curves: list = []  # (name, x, values, pen) of the last run, redrawn when the scale changes
        self._stretches: list = []  # walk-forward test stretches shaded behind the curves (#89)
        self._log = False  # the plot's view y is log10(value) (#76)
        self._adjusting = False  # set while the lab changes the view range itself, as opposed to the user
        self.symbol = QLineEdit(watchlist[0] if watchlist else "BTC/USDT", placeholderText="AAPL, MSFT, BTC/USDT …")
        self.symbols = SymbolCompleter(self.symbol, symbol_search or SymbolSearch(lambda: watchlist), multi=True)
        self.lists_btn = QToolButton(text="☰", toolTip="Use a watchlist's symbols, or those of all watchlists")
        self.lists_btn.setPopupMode(QToolButton.ToolButtonPopupMode.InstantPopup)
        self.lists_menu = QMenu(self.lists_btn)
        self.lists_menu.aboutToShow.connect(self._fill_lists_menu)
        self.lists_btn.setMenu(self.lists_menu)
        symbol_row = QWidget()
        row = QHBoxLayout(symbol_row)
        row.setContentsMargins(0, 0, 0, 0)
        row.addWidget(self.symbol, 1)
        row.addWidget(self.lists_btn)
        self.tf = QComboBox()
        self.tf.addItems(list(TIMEFRAMES))
        self.tf.setCurrentText("1d")
        self.bars = QSpinBox()
        self.bars.setRange(100, 20000)
        self.bars.setValue(1500)
        self.dates = DateRange()
        self.fee = QDoubleSpinBox()
        self.fee.setDecimals(4)
        self.fee.setRange(0, 0.05)
        self.fee.setValue(0.001)
        self.slippage = QDoubleSpinBox()  # basis points per side, charged on top of the fee (#146)
        self.slippage.setDecimals(1)
        self.slippage.setRange(0, 500)
        self.slippage.setSuffix(" bp")
        self.slippage.setValue(configured_bps())
        self.dca_amount = QDoubleSpinBox()  # the monthly-investing baseline (#19)
        self.dca_amount.setRange(0, 1e9)
        self.dca_amount.setDecimals(2)
        self.dca_amount.setSpecialValueText("auto")
        self.algo = QComboBox()
        self.algo.addItems(algorithm_names())
        self.algo.currentTextChanged.connect(self._algo_changed)
        self.sizing = QComboBox()  # position sizing (#147)
        self.sizing.addItem("Full size", "none")
        for key, text in SIZING_MODELS.items():
            self.sizing.addItem(text.split(":")[0], key)
        _explain_choices(self.sizing, explain("sizing"), {k: explain(f"sizing_{k}") for k in ("none", *SIZING_MODELS)})
        self.sizing.currentIndexChanged.connect(lambda _: self._members_changed())
        self.direction = QComboBox()  # shorts (#149), backtests only
        for key, text in DIRECTIONS.items():
            self.direction.addItem(text.split(":")[0], key)
        self.leverage = QDoubleSpinBox()  # liquidation is modelled (#149)
        self.leverage.setRange(1.0, 125.0)
        self.leverage.setDecimals(1)
        self.leverage.setSuffix("x")
        self.borrow_fee = QDoubleSpinBox()  # % a year on a short's value
        self.borrow_fee.setRange(0.0, 100.0)
        self.borrow_fee.setDecimals(2)
        self.borrow_fee.setSuffix(" % / year")
        self.funding = QDoubleSpinBox()  # % per 8 hours, perpetuals
        self.funding.setRange(-1.0, 1.0)
        self.funding.setDecimals(4)
        self.funding.setSingleStep(0.001)
        self.funding.setSuffix(" % / 8 h")
        self.earnings_days = QSpinBox()  # no new entry in the N days before earnings, stocks only (#165)
        self.earnings_days.setRange(0, 60)
        self.earnings_days.setSpecialValueText("off")
        self.earnings_days.setSuffix(" days")
        self.earnings_days.setValue(_earnings_default())
        self.params = ParamForm({})
        self.members = MemberPicker()
        self.members.changed.connect(self._members_changed)
        self.pool = pool_picker()
        self.combo = ComboBuilder()
        self.combo.changed.connect(self._members_changed)
        self.combo.saved.connect(self._combo_saved)
        self.pool.changed.connect(self._members_changed)
        self.min_members, self.max_members = QSpinBox(), QSpinBox()
        self.min_members.setRange(1, len(self.pool.boxes))
        self.max_members.setRange(0, len(self.pool.boxes))
        self.max_members.setSpecialValueText("no limit")
        for box in (self.min_members, self.max_members):
            box.valueChanged.connect(self._members_changed)
        self.population = QSpinBox()
        self.population.setRange(16, 20000)
        self.population.setValue(512)
        self.generations = QSpinBox()
        self.generations.setRange(1, 500)
        self.generations.setValue(20)
        self.objective = QComboBox()
        self.objective.addItems(["sharpe", "calmar", "return"])
        self.aggregate = QComboBox()  # several symbols (#84)
        self.aggregate.addItems(list(AGGREGATES))
        _explain_choices(self.aggregate, explain("aggregate"), AGGREGATES)
        self.align = QCheckBox("Common date range only")
        self.min_beating = QSpinBox()  # 0 = off
        self.min_beating.setRange(0, 1000)
        self.min_beating.setSpecialValueText("off")
        self.min_beating.setSuffix(" symbols")
        self.samples = QSpinBox()  # random windows per symbol and generation; 0 = off
        self.samples.setRange(0, 1000)
        self.samples.setSpecialValueText("off (all candles)")
        self.samples.setSuffix(" per symbol")
        self.sample_length = QSpinBox()
        self.sample_length.setRange(20, 20000)
        self.sample_length.setValue(250)
        self.sample_length.setSuffix(" candles")
        self.samples.valueChanged.connect(lambda n: self.sample_length.setEnabled(n > 0))
        self.sample_length.setEnabled(False)
        self.wf_folds = QSpinBox()  # walk-forward (#89); 0 = off: one train/test split
        self.wf_folds.setRange(0, 50)
        self.wf_folds.setSpecialValueText("off (one 70/30 split)")
        self.wf_folds.setSuffix(" folds")
        self.wf_train, self.wf_test, self.holdout = QSpinBox(), QSpinBox(), QSpinBox()
        for box, off in ((self.wf_train, "auto"), (self.wf_test, "auto"), (self.holdout, "off")):
            box.setRange(0, 100000)
            box.setSpecialValueText(off)
            box.setSuffix(" candles")
        self.wf_anchored = QCheckBox("From first candle")
        self.meta = QSpinBox()  # meta-search (#90): combinations of the optimizer's own settings; 0 = off
        self.meta.setRange(0, 1000)
        self.meta.setSpecialValueText("off")
        self.meta.setSuffix(" combinations")
        self.meta_compute = QCheckBox("Incl. population")
        self.meta.valueChanged.connect(lambda _: self._walk_forward_changed(self.wf_folds.value()))
        self.wf_folds.valueChanged.connect(self._walk_forward_changed)
        self.wf_folds.setValue(5)  # on by default: the honest check; holdout off, since it's a fixed candle count
        self.method = QComboBox()
        for label, key in (("Genetic (GA)", "ga"), ("Particle swarm (PSO)", "pso"),
                           ("Both + compare", "both")):
            self.method.addItem(label, key)
        _explain_choices(self.method, explain("method"), METHODS)
        _explain_choices(self.objective, explain("objective"), OBJECTIVES)
        strategies = {name: STRATEGIES.get(name) or ALGORITHMS.get(name).description for name in ALGORITHMS.names()}
        _explain_choices(self.algo, explain("algorithm"), strategies)
        run = QPushButton("Run backtest")
        run.setObjectName("Primary")
        run.clicked.connect(self.run_backtest)
        opt = QPushButton("Optimize")
        opt.clicked.connect(self.run_optimizer)
        chart = QPushButton("Show on chart")
        chart.clicked.connect(lambda: self.show_on_chart.emit(self._chart_symbol(), self._algorithm()))
        self.mc_runs = QSpinBox()  # Monte Carlo robustness test (#151)
        self.mc_runs.setRange(100, 20000)
        self.mc_runs.setSingleStep(100)
        self.mc_runs.setValue(1000)
        self.mc_runs.setSuffix(" runs")
        self.mc_method = QComboBox()
        for label, key in (("Bootstrap trades", "bootstrap"), ("Shuffle trades", "shuffle"),
                           ("Block bootstrap of candles", "block")):
            self.mc_method.addItem(label, key)
        self.mc_dd = QSpinBox()
        self.mc_dd.setRange(1, 99)
        self.mc_dd.setValue(20)
        self.mc_dd.setSuffix(" %")
        mc_btn = QPushButton("Run Monte Carlo")
        mc_btn.clicked.connect(self.run_monte_carlo)
        mc_btn.setToolTip(tooltip(explain("monte_carlo")))
        mc_form = QFormLayout()
        for label, w in (("Runs", self.mc_runs), ("Method", self.mc_method), ("Drawdown above", self.mc_dd)):
            _explained_row(mc_form, label, w, "monte_carlo")
        self.stop_btn = QPushButton("Stop")  # meta-search only: no new combinations, the holdout is still scored
        self.stop_btn.clicked.connect(self._stop_meta)
        self.stop_btn.hide()
        self._meta_stop = False
        for button, term in ((run, "backtest"), (opt, "optimize"), (chart, "show_on_chart"),
                             (self.stop_btn, "stop_meta")):
            button.setToolTip(tooltip(explain(term)))
        self.progress = QProgressBar()
        self.progress.hide()

        form = QFormLayout()
        for label, w, term in (("Symbols", symbol_row, "symbol"), ("Timeframe", self.tf, "timeframe"),
                               ("Candles", self.bars, "candles"), ("Dates", self.dates, "dates"),
                               ("Fee / side", self.fee, "fee"), ("Slippage / side", self.slippage, "slippage"),
                               ("Monthly amount", self.dca_amount, "dca_amount"), ("Algorithm", self.algo, "algorithm"),
                               ("Position sizing", self.sizing, "sizing"), ("Direction", self.direction, "direction"),
                               ("Leverage", self.leverage, "leverage"), ("Borrow fee", self.borrow_fee, "borrow_fee"),
                               ("Funding", self.funding, "funding"),
                               ("Earnings rule", self.earnings_days, "earnings_blackout")):
            _explained_row(form, label, w, term)
        opt_form = QFormLayout()
        for label, w, term in (("Method", self.method, "method"), ("Population / swarm", self.population, "population"),
                               ("Generations / iterations", self.generations, "generations"),
                               ("Objective", self.objective, "objective"),
                               ("Several symbols", self.aggregate, "aggregate"), ("Align dates", self.align, "align"),
                               ("Beat buy && hold on", self.min_beating, "min_symbols_beating"),
                               ("Random windows", self.samples, "samples"),
                               ("Window length", self.sample_length, "sample_length"),
                               ("Walk-forward", self.wf_folds, "walk_forward"),
                               ("Train window", self.wf_train, "wf_train"), ("Test window", self.wf_test, "wf_test"),
                               ("Anchored", self.wf_anchored, "anchored"), ("Holdout", self.holdout, "holdout"),
                               ("Meta-search", self.meta, "meta_search"),
                               ("Meta: also tune", self.meta_compute, "meta_compute")):
            _explained_row(opt_form, label, w, term)
        from tradebot.optimize import select_backend

        backend = QLabel(f"Compute backend: {select_backend().description}")
        backend.setObjectName("Muted")
        backend.setWordWrap(True)
        backend.setToolTip(tooltip(explain("backend")))
        left = QVBoxLayout()
        left.addWidget(card(_title("Backtest lab")))
        setup = card()
        setup.layout().addLayout(form)
        left.addWidget(setup)
        members_title = QLabel("Members")
        members_title.setToolTip(tooltip(explain("members")))
        self.members_card = card(members_title, self.members)
        left.addWidget(self.members_card)
        pool_title = QLabel("Pool")
        pool_title.setToolTip(tooltip(explain("pool")))
        pool_form = QFormLayout()
        _explained_row(pool_form, "Min members", self.min_members, "min_members")
        _explained_row(pool_form, "Max members", self.max_members, "max_members")
        self.pool_card = card(pool_title, self.pool)
        self.pool_card.layout().addLayout(pool_form)
        left.addWidget(self.pool_card)
        self.combo_card = card(QLabel("Combo builder"), self.combo)
        left.addWidget(self.combo_card)
        params_title = QLabel("Parameters")
        params_title.setToolTip(tooltip(explain("parameters")))
        params_card = card(params_title, self.params)
        left.addWidget(params_card)
        opt_card = card(QLabel("Optimizer"))
        opt_card.layout().addLayout(opt_form)
        opt_card.layout().addWidget(backend)
        left.addWidget(opt_card)
        mc_title = QLabel("Monte Carlo")
        mc_title.setToolTip(tooltip(explain("monte_carlo")))
        mc_card = card(mc_title)
        mc_card.layout().addLayout(mc_form)
        mc_card.layout().addWidget(mc_btn)
        left.addWidget(mc_card)
        buttons = QHBoxLayout()
        for b in (run, opt, chart, self.stop_btn):
            b.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Fixed)  # Windows' wider text must not widen the panel
            buttons.addWidget(b, len(b.text()))
        left.addLayout(buttons)
        left.addWidget(self.progress)
        left.addStretch()
        left_w = QWidget()
        left_w.setLayout(left)
        for field in left_w.findChildren((QComboBox, QAbstractSpinBox)):
            field.setMinimumWidth(min(field.minimumSizeHint().width(), 90))  # not the longest item's / suffix's width: a wide font must not widen the side panel
        scroll = QScrollArea()
        scroll.setWidget(left_w)
        scroll.setWidgetResizable(True)
        scroll.setMinimumWidth(380)  # the settings never scroll sideways; the divider only widens them
        enable_kinetic_scroll(scroll)
        scroll.setStyleSheet("QScrollArea { background: transparent; border: none; } QScrollArea > QWidget > QWidget { background: transparent; }")

        self.value_axis = PriceAxis("left")
        self.plot = pg.PlotWidget(axisItems={"bottom": pg.DateAxisItem(), "left": self.value_axis})
        self.plot.showGrid(x=True, y=True, alpha=0.15)
        self.plot.addLegend()
        self.touch = TouchController(self.plot.viewport(), PlotTouchHandler(self.plot, lambda _: self.plot.getPlotItem(),
                                                                            on_reset=self.reset_view))
        self.plot.getPlotItem().vb.sigRangeChanged.connect(self._range_changed)
        # the same auto-fit toggle as in the chart's bottom-left corner
        self.fit_btn = QToolButton(self.plot, text="↕", checkable=True, toolTip="Auto-fit value axis to visible curves",
                                   objectName="ChartCorner")
        self.fit_btn.setChecked(bool(settings.get("backtest.autofit", True)) if settings else True)
        size = 40 if themes.touch else 28  # finger-sized in touch mode
        self.fit_btn.setFixedSize(size, size)
        self.fit_btn.toggled.connect(self._autofit_toggled)
        self.log_btn = QToolButton(self.plot, text="log", checkable=True, toolTip="Logarithmic value scale",
                                   objectName="ChartCorner")
        self.log_btn.setChecked(bool(settings.get("backtest.log", False)) if settings else False)
        self.log_btn.setFixedSize(size, size)
        self.log_btn.toggled.connect(self._log_toggled)
        self.plot.installEventFilter(self)  # keeps the button in the bottom-left corner
        self.metrics = DataFrameModel(row_tips=lambda row: tooltip(explain(row["metric"])), header_tips=_results_tip)
        self.metrics_view = metrics_view = _table(self.metrics)
        # every result card is a pane with a draggable divider (#95): tall cards scroll instead of crushing the plot
        right = Panes(Qt.Orientation.Vertical, "backtest.panes", settings, themes.touch)
        self.plot.setMinimumHeight(140)
        equity_title = QLabel("Equity curve vs. buy & hold and monthly investing")
        equity_title.setToolTip(tooltip(explain("equity")))
        right.add(card(equity_title, self.plot), 5)
        self.baseline_note = QLabel()  # shown when the strategy loses to a baseline (#19)
        self.baseline_note.setWordWrap(True)
        self.baseline_note.hide()
        results = QWidget()
        results_lay = QVBoxLayout(results)
        results_lay.setContentsMargins(0, 0, 0, 0)
        results_lay.addWidget(self.baseline_note)
        results_lay.addWidget(metrics_view)
        right.add(results, 2)
        self._report_res = None  # the result the report card shows (#152)
        self.report_title = QLabel("Report")
        self.report_title.setToolTip(tooltip(explain("report")))
        self.report_stats = QLabel(wordWrap=True)
        self.report_stats.setTextFormat(Qt.TextFormat.RichText)
        self.report_stats.setToolTip("<qt>" + "<br>".join(f"<b>{k.replace('_', ' ')}</b>: {explain(k)}" for k in (
            "expectancy", "avg_win", "avg_loss", "longest_losing_streak", "time_under_water",
            "longest_under_water_days", "avg_holding_days")) + "</qt>")
        self._report_regimes = None  # per-regime table of the report (#168)
        self.regime_stats = QLabel(wordWrap=True)
        self.regime_stats.setTextFormat(Qt.TextFormat.RichText)
        self.regime_stats.setToolTip(tooltip(explain("regime_table")))
        self.regime_stats.hide()
        self.underwater = pg.PlotWidget(axisItems={"bottom": pg.DateAxisItem()})
        self.underwater.setMinimumHeight(110)
        self.underwater.showGrid(x=True, y=True, alpha=0.15)
        self.underwater.setToolTip(tooltip(explain("underwater")))
        self.underwater_fit = PlotAutoFit(self.underwater, settings, "backtest.underwater_autofit", themes.touch,
                                          "Auto-fit drawdown axis to the visible time")
        self.heatmap = pg.PlotWidget()
        self.heatmap.setMinimumHeight(110)
        self.heatmap.setMouseEnabled(False, False)
        self.heatmap.setToolTip(tooltip(explain("monthly_heatmap")))
        self.export_csv = QPushButton("Export trades (CSV)")
        self.export_csv.setToolTip(tooltip(explain("export_trades")))
        self.export_csv.clicked.connect(lambda: self._export("csv"))
        self.export_html = QPushButton("Export report (HTML)")
        self.export_html.setToolTip(tooltip(explain("export_report")))
        self.export_html.clicked.connect(lambda: self._export("html"))
        export_row = QHBoxLayout()
        export_row.addWidget(self.export_csv)
        export_row.addWidget(self.export_html)
        self.report_card = card(self.report_title, self.report_stats, self.regime_stats, self.underwater, self.heatmap)
        self.report_card.layout().addLayout(export_row)
        self.report_card.hide()
        right.add(self.report_card, 3, scroll=True)
        self.per_symbol = DataFrameModel(header_tips=lambda col: tooltip(explain(col) or explain("per_symbol")),
                                         colors=_signed_color(themes, {"vs buy & hold", "vs monthly investing"}))
        self.per_symbol_view = _table(self.per_symbol)
        self.per_symbol_view.setSortingEnabled(False)  # the aggregate row stays last
        self.per_symbol_view.clicked.connect(lambda idx: self._show_symbol(self.per_symbol.df.iat[idx.row(), 0]))
        self.per_symbol_title = QLabel()
        self.per_symbol_title.setToolTip(tooltip(explain("per_symbol")))
        self.per_symbol_note = QLabel(wordWrap=True)
        self.per_symbol_card = card(self.per_symbol_title, self.per_symbol_view, self.per_symbol_note)
        self.per_symbol_card.hide()
        right.add(self.per_symbol_card, 2, scroll=True)
        self._wf = None  # the last walk-forward run (#89): (result, algorithm)
        self.folds = DataFrameModel(header_tips=lambda col: tooltip(explain(col) or explain("folds")),
                                    colors=_signed_color(themes, {"vs buy & hold", "vs monthly investing"}))
        self.folds_view = _table(self.folds)
        self.folds_view.setSortingEnabled(False)  # in time order
        self.folds_view.clicked.connect(lambda idx: self._show_fold(self.folds.df.iat[idx.row(), 0]))
        self.folds_title = QLabel()
        self.folds_title.setToolTip(tooltip(explain("folds")))
        self.folds_note = QLabel(wordWrap=True)
        self.folds_note.setTextFormat(Qt.TextFormat.RichText)
        self.folds_card = card(self.folds_title, self.folds_view, self.folds_note)
        self.folds_card.hide()
        right.add(self.folds_card, 2, scroll=True)
        self._meta = None  # the last meta-search (#90): (result, algorithm, {trial index: (walk-forward, payloads)})
        self.meta_model = DataFrameModel(header_tips=lambda col: tooltip(explain(col) or explain("meta")))
        self.meta_view = _table(self.meta_model)
        self.meta_view.setSortingEnabled(False)  # best first
        self.meta_view.clicked.connect(lambda idx: self._show_trial(self.meta_model.df.iat[idx.row(), 0]))
        self.meta_title = QLabel()
        self.meta_title.setToolTip(tooltip(explain("meta")))
        self.meta_note = QLabel(wordWrap=True)
        self.meta_note.setTextFormat(Qt.TextFormat.RichText)
        self.meta_apply = QPushButton("Use the winning settings")
        self.meta_apply.setToolTip(tooltip(explain("meta_apply")))
        self.meta_apply.clicked.connect(self._apply_meta)
        self.meta_card = card(self.meta_title, self.meta_view, self.meta_note, self.meta_apply)
        self.meta_card.hide()
        right.add(self.meta_card, 2, scroll=True)
        self.selection = QLabel()  # which pool members the optimizer kept (#21)
        self.selection.setWordWrap(True)
        self.selection.setTextFormat(Qt.TextFormat.RichText)
        self.selection.setToolTip(tooltip(explain("selection")))
        self.selection_card = card(self.selection)
        self.selection_card.hide()
        right.add(self.selection_card, 1, scroll=True)
        self.verdict = QLabel()
        self.verdict.setWordWrap(True)
        self.verdict.setTextFormat(Qt.TextFormat.RichText)
        self.verdict.setToolTip("<qt>" + "<br>".join(f"<b>{name}</b>: {explain(term)}" for name, term in (
            ("Verdict", "verdict"), ("Agreement", "agreement"), ("Gap", "gap"),
            ("Difference (% of range)", "param_diff"))) + "</qt>")
        self.verdict_card = card(self.verdict)
        self.verdict_card.hide()
        right.add(self.verdict_card, 1, scroll=True)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(16, 16, 16, 16)
        columns = self.columns = Panes(Qt.Orientation.Horizontal, "backtest.columns", settings, themes.touch)
        columns.add(scroll, 0, size=380)
        columns.add(right, 1)
        self.panes = right
        lay.addWidget(columns)
        self._algo_changed(self.algo.currentText())
        self.generation.connect(self._progress)
        self.meta_step.connect(self._meta_progress)
        self._tips = LongPressTooltips(self)  # touch: press and hold anything to read its explanation
        themes.changed.connect(self._style)
        self._style(themes.current)

    def _style(self, t):
        for plot in (self.plot, self.underwater, self.heatmap):
            style_plot(plot, t)

    def _algo_changed(self, name):
        self.members_card.setVisible(ALGORITHMS.get(name) is VotingEnsemble)
        self.pool_card.setVisible(ALGORITHMS.get(name) is PoolEnsemble)
        self.combo_card.setVisible(ALGORITHMS.get(name) is Combo)
        algo = self._build()
        self.params.set_space(algo.param_space(), algo.values)

    def _combo_saved(self, name: str):
        """A newly saved combo is a strategy like any other: list it and select it."""
        if self.algo.findText(name) < 0:
            self.algo.addItem(name)
        self.algo.setCurrentText(name)

    def _members_changed(self):
        algo = self._build()
        space = algo.param_space()
        kept = {k: v for k, v in self.params.values().items() if k in space}
        self.params.set_space(space, {**algo.values, **kept})  # keep what was set

    def _walk_forward_changed(self, folds: int):
        for w in (self.wf_train, self.wf_test, self.wf_anchored, self.holdout, self.meta):
            w.setEnabled(folds > 0)
        self.meta_compute.setEnabled(folds > 0 and self.meta.value() > 0)  # the meta-search ranks by walk-forward

    def _build(self):
        """The selected algorithm with default parameters; a vote or a pool with the checked members."""
        name = self.algo.currentText()
        inner, direction = self._build_inner(name), self.direction.currentData()
        if direction != "long" and getattr(inner, "fills", "close") == "intrabar":
            self.status.emit("shorts need fills at the close: trading long only")
            direction = "long"
        return sized(directed(inner, direction), self.sizing.currentData())

    def _margin(self) -> Margin | None:
        """Leverage, borrow fee and funding (#149); None when they are all off."""
        lev, borrow, funding = self.leverage.value(), self.borrow_fee.value() / 100, self.funding.value() / 100
        return Margin(lev, borrow=borrow, funding=funding) if (lev != 1.0 or borrow or funding) else None

    def _build_inner(self, name: str):
        if ALGORITHMS.get(name) is PoolEnsemble:
            lo, hi = self.min_members.value(), self.max_members.value()
            return PoolEnsemble(self.pool.selected(), min_members=lo, max_members=max(lo, hi) if hi else None)
        if ALGORITHMS.get(name) is Combo:
            return self.combo.algorithm()
        return build_algorithm(name, members=self.members.selected() if ALGORITHMS.get(name) is VotingEnsemble else None)

    def _algorithm(self):
        algo = self._build()
        space = algo.param_space()
        return algo.with_params(**{k: v for k, v in self.params.values().items() if k in space})

    def _symbol_list(self) -> list[str]:
        """The symbols in the field (comma- or space-separated), de-duplicated."""
        return list(dict.fromkeys(s for s in re.split(r"[,\s]+", self.symbol.text()) if s))

    def _chart_symbol(self) -> str:
        """The symbol the chart opens: the one shown after a multi-symbol run, else the first."""
        symbols = self._symbol_list()
        return self._shown_symbol if self._symbol_payloads and self._shown_symbol in symbols else \
            (symbols[0] if symbols else "")

    def _fill_lists_menu(self):
        self.lists_menu.clear()
        lists = self.watchlists_fn()
        for name, symbols in lists.items():
            self.lists_menu.addAction(f"{name} ({len(symbols)})", lambda s=symbols: self.symbol.setText(", ".join(s)))
        if len(lists) > 1:
            every = list(dict.fromkeys(s for symbols in lists.values() for s in symbols))
            self.lists_menu.addSeparator()
            self.lists_menu.addAction(f"All watchlists ({len(every)})", lambda: self.symbol.setText(", ".join(every)))

    def _data(self):
        """Runs in the worker thread: the last N candles, or the From/To range when set. Several symbols:
        ``{symbol: candles}``, without the ones that failed to load."""
        symbols, bars = self._symbol_list(), self.bars.value()
        if not symbols:
            raise ValueError("enter a symbol")
        start, end = self.dates.range()
        try:  # crypto market data (#166) the strategy's indicators read
            from tradebot.data.market import wanted_by

            market = wanted_by(self._algorithm().chart_indicators())
        except Exception:  # noqa: BLE001 - nothing to attach when the strategy can't tell
            market = []
        frames, failed = {}, []
        for symbol in symbols:
            try:
                frames[symbol] = df = self.engine.get_ohlc(symbol, self.tf.currentText(), start=start, end=end, bars=bars)
                if market:
                    frames[symbol] = df = self.engine.market.attach(df, symbol, market)
            except Exception:
                if len(symbols) == 1:
                    raise
                failed.append(symbol)
                continue
            if note := shortfall(df, bars, start):
                self.status.emit(f"{symbol}:{note}")
            for column, why in df.attrs.get("market_errors", {}).items():
                self.status.emit(f"{symbol}: no {column.replace('_', ' ')} ({why})")
        if failed:
            self.status.emit(f"could not load {', '.join(failed)}")
        if not frames:
            raise ValueError("none of the symbols could be loaded")
        return frames if len(symbols) > 1 else frames[symbols[0]]

    def _busy(self, on: bool, maximum: int = 0):
        self.progress.setRange(0, maximum)
        self.progress.setVisible(on)
        if not on:
            self.stop_btn.hide()

    @property
    def _amount(self) -> float | None:
        return self.dca_amount.value() or None  # 0 shows as "auto": capital / months

    def _plot_baselines(self, df, fee, amount, slippage: float = 0.0) -> dict:
        """Runs in the worker thread: both baselines over all candles, for the equity chart."""
        return {BUY_HOLD: buy_and_hold(df, fee, slippage=slippage),
                MONTHLY: monthly_investing(df, fee, amount=amount, slippage=slippage)}

    def run_backtest(self):
        from tradebot.backtest import backtest

        algo, fee, amount = self._algorithm(), self.fee.value(), self._amount
        slip, margin = bps(self.slippage.value()), self._margin()
        self._busy(True)

        days = self.earnings_days.value()

        def one(df, symbol=None):
            res = backtest(df, algo, fee=fee, slippage=slip, margin=margin, blackout=_blackout(df, symbol, days))
            return df, {"backtest": res, "_baselines": {"backtest": baselines(df, res, fee, amount=amount, slippage=slip)},
                        "_plot_baselines": self._plot_baselines(df, fee, amount, slip)}

        def work():
            data = self._data()
            if isinstance(data, pd.DataFrame):
                return one(data, self._symbol_list()[0])
            per = {s: one(df, s) for s, df in data.items()}
            rows = []
            for s, (_, results) in per.items():
                res, bl = results["backtest"], results["_baselines"]["backtest"]
                rows.append({"symbol": s, "total_return": res.metrics["total_return"], "sharpe": res.metrics["sharpe"],
                             "xirr": bl.strategy_xirr, **{f"vs {k}": v for k, v in bl.excess.items()},
                             "trades": res.metrics["trades"]})
            beats = {k: sum(r[f"vs {k}"] > 0 for r in rows) for k in (BUY_HOLD, MONTHLY)}
            note = " · ".join(f"beats {k} on {v} of {len(rows)}" for k, v in beats.items())
            return None, {"_per_symbol": per, "_rows": rows, "_title": "Backtest per symbol", "_note": note}

        run_async(work, self._show, self._fail)

    def run_monte_carlo(self):
        """Backtest the first symbol, then re-draw its trades (or candles): the fan of equity curves (#151)."""
        from tradebot.analysis.montecarlo import from_backtest
        from tradebot.backtest import backtest

        algo, fee = self._algorithm(), self.fee.value()
        runs, key, dd = self.mc_runs.value(), self.mc_method.currentData(), self.mc_dd.value() / 100
        self._busy(True)

        def work():
            data = self._data()
            df = data if isinstance(data, pd.DataFrame) else next(iter(data.values()))
            res = backtest(df, algo, fee=fee)
            if key == "block":
                mc = from_backtest(res, runs, source="returns", method="block", dd_threshold=dd)
            else:
                mc = from_backtest(res, runs, source="trades", method=key, dd_threshold=dd)
            return df, mc

        run_async(work, self._show_monte_carlo, self._fail)

    def _show_monte_carlo(self, payload):
        df, mc = payload
        self._busy(False)
        self._wf = None
        self.folds_card.hide()
        self.meta_card.hide()
        self.per_symbol_card.hide()
        self._stretches = []
        self._show_not_beaten({})
        t = self.themes.current
        n = mc.curves.shape[1]
        self._x = x = np.linspace(*epoch_seconds(df.index[[0, -1]]), n)  # the items spread evenly over the period
        fan = mc.fan()
        faint = QColor(qcolor(t.muted))
        faint.setAlpha(60)
        # a sample of the runs, faint behind the band: the tooltip lists the one nearest the cursor
        self._curves = [(f"{SIMULATED} {i}", x, c, pg.mkPen(faint, width=1))
                        for i, c in enumerate(mc.curves[:60], 1)]
        self._curves += [(f"{lbl} band", x, fan[k], pg.mkPen(qcolor(t.series[0]), width=2, style=style))
                         for lbl, k, style in (("5%", "low", Qt.PenStyle.DashLine), ("median", "median", Qt.PenStyle.SolidLine),
                                               ("95%", "high", Qt.PenStyle.DashLine))]
        self._curves.append(("backtest", x, mc.actual_curve, pg.mkPen(qcolor(t.series[1 % len(t.series)]), width=3)))
        self._fit_series = [c[2] for c in self._curves]
        pct = lambda v: f"{v:.1%}"  # noqa: E731
        rows = [{"metric": label, "backtest": "–" if a is None else pct(a),
                 **dict(zip(("5%", "median", "95%"), ["–"] * 3 if b is None else map(pct, b))),
                 "probability": "–" if p is None else pct(p)} for label, a, b, p in mc.rows()]
        self.metrics.set_frame(pd.DataFrame(rows))
        self._draw()
        self._lock_view()
        self.reset_view()
        self.status.emit(f"Monte Carlo: {mc.runs} {mc.method} runs over {mc.items} {mc.source}")

    def run_optimizer(self):
        from tradebot.optimize import OPTIMIZERS, run_comparison

        algo, fee = self._algorithm(), self.fee.value()
        method = self.method.currentData()
        kwargs = dict(population=self.population.value(), generations=self.generations.value(),
                      objective=self.objective.currentText(), fee=fee, slippage=bps(self.slippage.value()), min_trades=4, dca_amount=self._amount,
                      aggregate=self.aggregate.currentText(), align=self.align.isChecked(),
                      min_symbols_beating=self.min_beating.value(), samples=self.samples.value(),
                      sample_length=self.sample_length.value())
        if (margin := self._margin()) is not None:
            kwargs["margin"] = margin
        if self.wf_folds.value() and self.meta.value():
            self._run_meta(algo, method, kwargs)
            return
        if self.wf_folds.value():
            self._run_walk_forward(algo, method, kwargs)
            return
        gens = kwargs["generations"]
        self._busy(True, gens * (2 if method == "both" else 1))
        self._phase = {"name": method.upper(), "offset": 0}
        self.status.emit("optimizing …")

        def phase(name):  # called in the worker thread; only touches plain data
            self._phase = {"name": name.upper(), "offset": 0 if name == "ga" else gens}

        def report(step, best, _params):
            self.generation.emit(self._phase["offset"] + step, best)

        def one(df, single, results):
            """The (df, results) payload of one symbol; ``single``(result) -> that symbol's part of a result."""
            plot = self._plot_baselines(df, fee, kwargs["dca_amount"], kwargs["slippage"])
            if method == "both":
                cmp, (ga, pso) = results, (single(results.ga), single(results.pso))
                return df, {"GA in-sample": ga.train, "GA out-of-sample": ga.test,
                            "PSO in-sample": pso.train, "PSO out-of-sample": pso.test,
                            "_params": cmp.better.best_params, "_comparison": cmp, "_plot_baselines": plot,
                            "_selection": (algo, {"GA": cmp.ga.best_params, "PSO": cmp.pso.best_params}),
                            "_baselines": {f"{m} {period}": getattr(r, f"{attr}_baselines")
                                           for period, attr in (("in-sample", "train"), ("out-of-sample", "test"))
                                           for m, r in (("GA", ga), ("PSO", pso))}}
            res, part = results, single(results)
            return df, {"in-sample": part.train, "out-of-sample": part.test, "_params": res.best_params,
                        "_baselines": {"in-sample": part.train_baselines, "out-of-sample": part.test_baselines},
                        "_plot_baselines": plot, "_selection": (algo, {method.upper(): res.best_params})}

        def work():
            data = self._data()
            if method == "both":
                results = run_comparison(algo, data, progress=report, on_phase=phase, **kwargs)
                best = results.better
            else:
                results = best = OPTIMIZERS[method](algo, data, **kwargs).run(report)
            if isinstance(data, pd.DataFrame):
                return one(data, lambda r: r, results)
            per = {}
            for i, sym in enumerate(r.symbol for r in best.symbols):
                per[sym] = one(data[sym], lambda r, i=i: r.symbols[i], results)
            obj = best.objective
            rows = [{"symbol": r["symbol"], f"{obj} in-sample": r["in-sample"], f"{obj} out-of-sample": r["out-of-sample"],
                     **{k: v for k, v in r.items() if k not in ("symbol", "in-sample", "out-of-sample")}}
                    for r in best.rows()]
            rows.append({"symbol": best.aggregate, f"{obj} in-sample": best.aggregated("train"),
                         f"{obj} out-of-sample": best.aggregated("test")})
            return None, {"_per_symbol": per, "_rows": rows, "_note": self._multi_note(best),
                          "_title": f"Per symbol ({best.method.upper()})" if method == "both" else "Per symbol"}

        run_async(work, self._show, self._fail)

    # -- walk-forward (#89) ---------------------------------------------------------------------
    def _run_walk_forward(self, algo, method: str, kwargs: dict):
        from tradebot.optimize import walk_forward

        folds, holdout, gens = self.wf_folds.value(), self.holdout.value(), kwargs["generations"]
        self._busy(True, gens * (folds + bool(holdout)) * (2 if method == "both" else 1))
        self._phase = {"name": "fold 1", "offset": 0, "runs": 0}
        self.status.emit("walk-forward …")

        def phase(label):  # called in the worker thread before each optimizer run
            runs = self._phase["runs"]
            self._phase = {"name": label, "offset": runs * gens, "runs": runs + 1}

        def report(step, best, _params):
            self.generation.emit(self._phase["offset"] + step, best)

        def work():
            wf = walk_forward(algo, self._data(), folds, train_length=self.wf_train.value() or None,
                              test_length=self.wf_test.value() or None, anchored=self.wf_anchored.isChecked(),
                              holdout=holdout, method=method, progress=report, on_phase=phase, **kwargs)
            return wf, algo, {s: self._walk_forward_overview(wf, algo, s) for s in wf.symbols}

        def done(payload):
            self.meta_card.hide()
            self._show_walk_forward(payload)

        run_async(work, done, self._fail)

    # -- meta-search (#90) ----------------------------------------------------------------------
    def _run_meta(self, algo, method: str, kwargs: dict):
        from tradebot.optimize import meta_search

        folds, trials = self.wf_folds.value(), self.meta.value()
        per_run = 2 if method == "both" else 1
        self._busy(True, (trials * folds + 1) * per_run)
        self._meta_stop = False
        self.stop_btn.setEnabled(True)
        self.stop_btn.show()
        self._phase = {"name": "", "runs": 0}
        self.status.emit("meta-search …")

        def phase(label):  # called in the worker thread before each optimizer run
            self._phase = {"name": label, "runs": self._phase["runs"] + 1}

        def report(step, best, _params):
            self.meta_step.emit(self._phase["runs"], step, best)

        def work():
            res = meta_search(algo, self._data(), trials, folds, compute=self.meta_compute.isChecked(),
                              holdout=self.holdout.value() or None, train_length=self.wf_train.value() or None,
                              test_length=self.wf_test.value() or None, anchored=self.wf_anchored.isChecked(),
                              method=method, progress=report, on_phase=phase, stop=lambda: self._meta_stop, **kwargs)
            views = {}
            for t in res.trials:
                wf = res.final if res.best is t else t.result  # the winner with its holdout
                if wf is not None:
                    views[t.index] = (wf, {s: self._walk_forward_overview(wf, algo, s) for s in wf.symbols})
            return res, algo, views

        run_async(work, self._show_meta, self._fail)

    def _stop_meta(self):
        self._meta_stop = True
        self.stop_btn.setEnabled(False)
        self.status.emit("stopping after this combination; the winner is still scored on the holdout …")

    def _meta_progress(self, runs: int, step: int, best: float):
        self.progress.setValue(max(runs - 1, 0))
        self.status.emit(f"{self._phase['name']} step {step + 1}: best {self.objective.currentText()} = {best:.3f}")

    def _show_meta(self, payload):
        res, algo, views = payload
        self._meta = payload
        self._fill_meta(res)
        if res.best is None:
            self._busy(False)
            self.folds_card.hide()
            self.status.emit("meta-search: no combination produced an out-of-sample score")
            return
        self._show_trial(self._trial_label(res, res.best))

    @staticmethod
    def _trial_label(res, trial) -> str:
        return f"{trial.index + 1}" + (" ★" if trial is res.best else " (yours)" if trial.index == 0 else "")

    def _fill_meta(self, res):
        """The combinations table (best first, the ones that couldn't run last) and the summary below it."""
        obj, tuned = res.objective, list(res.space)
        rows = []
        for t in res.ranked() + [t for t in res.trials if t.score is None]:
            r = t.result
            rows.append({"#": self._trial_label(res, t),
                         **{k: t.settings[k] if k != "sample_length" or t.settings["samples"] else None for k in tuned},
                         f"{obj} out": t.score, "± folds": r.std if r is not None else None,
                         "beats b&h in": f"{r.beat_counts()[BUY_HOLD]} of {len(r.folds)}" if r is not None else t.error,
                         "seconds": t.seconds})
        columns = list(dict.fromkeys(k for row in rows for k in row))
        self.meta_model.formats = {c: (lambda v: f"{v:.3f}") if c in (f"{obj} out", "± folds") else
                                   (lambda v: f"{v:g}") for c in columns if c not in ("#", "beats b&h in")}
        self.meta_model.set_frame(pd.DataFrame(rows, columns=columns))
        self.meta_title.setText(f"<b>Meta-search</b>: {len(res.trials)} of {res.combinations} combinations, ranked "
                                "by walk-forward · click one to see its folds")
        t, best, lines = self.themes.current, res.best, []
        if res.stopped != "done":
            lines.append(f"<span style='color:{t.muted}'>Stopped early.</span>")
        if best is not None:
            lead = f", {res.lead:+.3f} ahead of the median combination ({res.median:.3f})"
            noise = f", fold-to-fold noise ±{res.noise:.3f}" if res.noise is not None else ""
            lines.append(f"Winner #{best.index + 1}: {obj} {best.score:.3f} out of sample over the folds{lead}{noise}.")
            h = res.holdout_score
            lines.append(f"<b>Result: {obj} {'–' if h is None else f'{h:.3f}'} on the holdout of {res.holdout_length} "
                         "candles, scored once.</b> The fold scores picked the winner, so they flatter it.")
        lines += [f"<b style='color:{t.down}'>{w}</b>" for w in res.warnings()]
        self.meta_note.setText("<br>".join(lines))
        self.meta_apply.setEnabled(best is not None)
        self.meta_card.show()

    def _show_trial(self, label: str):
        """Show one combination's walk-forward (the winner's with its holdout) in the folds table and the plot."""
        if self._meta is None:
            return
        res, algo, views = self._meta
        index = int(label.split()[0]) - 1
        if index not in views:
            self.status.emit(f"combination {index + 1} couldn't run")
            return
        wf, per = views[index]
        self._show_walk_forward((wf, algo, per))

    def _apply_meta(self):
        """Put the winning settings into the Optimizer card."""
        if self._meta is None or (best := self._meta[0].best) is None:
            return
        boxes = {"samples": self.samples, "sample_length": self.sample_length, "min_symbols_beating": self.min_beating,
                 "population": self.population, "generations": self.generations}
        for key, value in best.settings.items():
            boxes[key].setValue(int(value))
        self.meta.setValue(0)
        self.status.emit("the winning settings are in the Optimizer card; the meta-search is off")

    @staticmethod
    def _fold_part(fold, symbol: str):
        """One symbol's part of a fold's result (train/test with baselines); None if the fold left it out."""
        if not fold.result.symbols:
            return fold.result
        return next((r for r in fold.result.symbols if r.symbol == symbol), None)

    def _walk_forward_overview(self, wf, algo, symbol: str):
        """Runs in the worker thread: the (df, results) payload of one symbol over all folds: the joined
        out-of-sample run, the holdout continuing it, the baselines over all candles and the test stretches."""
        df, results, bases = wf.frames[symbol], {}, {}
        if (joined := wf.stitched(symbol)) is not None:
            results["walk-forward"], bases["walk-forward"] = joined
        if wf.holdout is not None and (part := self._fold_part(wf.holdout, symbol)) is not None and part.test is not None:
            results["holdout"], bases["holdout"] = part.test, part.test_baselines
        stretches = [(str(f.index + 1), part.test.equity.index[0], part.test.equity.index[-1]) for f in wf.folds
                     if (part := self._fold_part(f, symbol)) is not None and part.test is not None]
        latest = wf.holdout or wf.folds[-1]
        return df, {**results, "_baselines": bases, "_plot_baselines": self._plot_baselines(df, wf.fee, wf.dca_amount, wf.slippage),
                    "_chain": {"holdout": "walk-forward"}, "_stretches": stretches, "_params": latest.params,
                    "_selection": (algo, {"newest": latest.params})}

    def _show_walk_forward(self, payload):
        from tradebot.optimize.base import objective_value

        wf, algo, per = payload
        self._busy(False)
        self._wf = (wf, algo)
        self._symbol_payloads = per
        multi = wf.symbols != [""]
        self.per_symbol_card.setVisible(multi)
        obj = wf.objective
        if multi:
            rows = []
            for s, (_, results) in per.items():
                res, bl = results.get("walk-forward"), results["_baselines"].get("walk-forward")
                rows.append({"symbol": s, f"{obj} walk-forward": objective_value(res.metrics, obj) if res else None,
                             "xirr": bl.strategy_xirr if bl else None,
                             **{f"vs {k}": bl.excess[k] if bl else None for k in (BUY_HOLD, MONTHLY)},
                             "trades": res.metrics["trades"] if res else None})
            beats = {k: sum((r[f"vs {k}"] or 0) > 0 for r in rows) for k in (BUY_HOLD, MONTHLY)}
            self._set_per_symbol(rows, "Walk-forward per symbol",
                                 " · ".join(f"beats {k} on {v} of {len(rows)}" for k, v in beats.items()))
        self._fill_folds(wf, multi)
        self._show_symbol(next(iter(per)))

    def _fill_folds(self, wf, multi: bool):
        """The folds table (one row per fold, the combined row, the holdout) and the notes below it."""
        def day(ts):
            return "end" if ts is None else f"{ts:%Y-%m-%d}"

        def row(f):
            s = f.summary()
            k, n = s["beats"][BUY_HOLD]
            return {"fold": "holdout" if f.holdout else str(f.index + 1),
                    "train": f"{day(f.start)} – {day(f.split)}", "test": f"{day(f.split)} – {day(f.end)}",
                    f"{obj} in": s["in-sample"], f"{obj} out": s["out-of-sample"],
                    "xirr": s["xirr"], "vs buy & hold": s["vs buy & hold"], "vs monthly investing": s["vs monthly investing"],
                    **({"beats b&h on": f"{k} of {n}"} if multi else {}), "trades": s["trades"]}

        obj, counts = wf.objective, wf.beat_counts()
        rows = [row(f) for f in wf.folds]
        rows.append({"fold": "all", f"{obj} out": wf.mean,
                     **({"beats b&h on": f"in {counts[BUY_HOLD]} of {len(wf.folds)}"} if multi else {})})
        if wf.holdout:
            rows.append(row(wf.holdout))
        columns = list(dict.fromkeys(k for row in rows for k in row))
        self.folds.formats = {c: (lambda v: f"{v:.3f}") if c.startswith(obj) else (lambda v: f"{v:.0f}")
                              if c == "trades" else (lambda v, c=c: fmt(c, v)) for c in columns
                              if c not in ("fold", "train", "test", "beats b&h on")}
        self.folds.set_frame(pd.DataFrame(rows, columns=columns))
        for i in (1, 2):  # the date ranges stay readable; the numbers share the rest
            self.folds_view.horizontalHeader().setSectionResizeMode(i, QHeaderView.ResizeMode.ResizeToContents)
        kind = "anchored" if wf.anchored else "rolling"
        self.folds_title.setText(f"<b>Walk-forward</b> ({wf.method.upper()}, {kind}: {wf.train_length} train / "
                                 f"{wf.test_length} test candles) · click a fold to see it, <i>all</i> for the overview")
        t = self.themes.current
        spread = f" ± {wf.std:.3f}" if wf.std is not None else ""
        lines = [f"Out-of-sample {obj} {wf.mean:.3f}{spread} over {len(wf.folds)} folds · "
                 + " · ".join(f"beats {k} in {v} of {len(wf.folds)}" for k, v in counts.items())
                 if wf.mean is not None else "No fold has an out-of-sample stretch."]
        lines += [f"<b style='color:{t.down}'>{w}</b>" for w in wf.warnings()]
        stability = {k: v for k, v in wf.stability().items() if not k.startswith("use.")}  # members: see selection
        if stability:
            head = "".join(f"<th>{f.index + 1}</th>" for f in wf.folds)
            body = "".join(
                f"<tr><td>{k}</td>" + "".join(f"<td align='right'>{f.params[k]:.4g}</td>" for f in wf.folds)
                + f"<td align='right' style='color:{t.down if v > 0.5 else t.up}'>{v:.0%}</td></tr>"
                for k, v in stability.items())
            lines.append(f"<table cellspacing='6'><tr><th align='left'>param</th>{head}<th>moves</th></tr>{body}</table>")
        if wf.skipped:
            lines.append(f"<span style='color:{t.muted}'>Skipped: "
                         + ", ".join(f"{s} ({why})" for s, why in wf.skipped.items()) + "</span>")
        self.folds_note.setText("<br>".join(lines))
        self.folds_card.show()

    def _show_fold(self, label: str):
        """Show one fold (its in- and out-of-sample curves and metrics) of the shown symbol; "all": the overview."""
        if self._wf is None:
            return
        wf, algo = self._wf
        symbol = self._shown_symbol if wf.symbols != [""] else ""
        if label == "all":
            self._render(*self._symbol_payloads[symbol])
            return
        fold = wf.holdout if label == "holdout" else wf.folds[int(label) - 1]
        part = self._fold_part(fold, symbol)
        if part is None:
            self.status.emit(f"fold {label} left out {symbol}")
            return
        df = wf.frames[symbol]
        window = df[(df.index >= fold.start) & ((df.index < fold.end) if fold.end is not None else True)]
        self._render(window, {"in-sample": part.train, "out-of-sample": part.test, "_params": fold.params,
                              "_baselines": {"in-sample": part.train_baselines, "out-of-sample": part.test_baselines},
                              "_plot_baselines": self._plot_baselines(window, wf.fee, wf.dca_amount, wf.slippage),
                              "_selection": (algo, {f"fold {label}": fold.params}), "_comparison": fold.comparison})

    def _progress(self, step, best):
        self.progress.setValue(step + 1)
        self.status.emit(f"{self._phase['name']} step {step + 1}: best {self.objective.currentText()} = {best:.3f}")

    def _fail(self, err):
        self._busy(False)
        self.status.emit(f"backtest failed: {err}")

    def _multi_note(self, res) -> str:
        """Skipped symbols, how often the baselines were beaten, and whether one or two symbols carry it."""
        t, n = self.themes.current, len(res.symbols)
        lines = [" · ".join(f"beats {k} on {v} of {n}" for k, v in res.beats().items())]
        if res.carried_by_few:
            lines.append(f"<b style='color:{t.down}'>Carried by one or two symbols (the median is far below the mean): "
                         "these settings probably don't generalize.</b>")
        if res.skipped:
            lines.append(f"<span style='color:{t.muted}'>Skipped: "
                         + ", ".join(f"{s} ({why})" for s, why in res.skipped.items()) + "</span>")
        return "<br>".join(lines)

    def _show(self, payload):
        df, results = payload
        self._busy(False)
        self._wf = None
        self.folds_card.hide()
        self.meta_card.hide()
        per = results.get("_per_symbol")
        self._symbol_payloads = per or {}
        self.per_symbol_card.setVisible(bool(per))
        if not per:
            self._render(df, results)
            return
        self._set_per_symbol(results["_rows"], results["_title"], results["_note"])
        self._show_symbol(next(iter(per)))

    def _set_per_symbol(self, rows: list[dict], title: str, note: str):
        columns = list(dict.fromkeys(k for row in rows for k in row))
        frame = pd.DataFrame(rows, columns=columns)
        self.per_symbol.formats = {c: (lambda v: f"{v:.3f}") if "sample" in c or "walk-forward" in c else
                                   (lambda v: f"{v:.0f}") if c == "trades" else (lambda v, c=c: fmt(c, v))
                                   for c in columns if c != "symbol"}
        self.per_symbol.set_frame(frame)
        self.per_symbol_title.setText(f"<b>{title}</b> · click a row to show that symbol")
        self.per_symbol_note.setText(note)

    def _show_symbol(self, symbol: str):
        """Show one symbol of a multi-symbol run in the plot and the metrics table."""
        if symbol in self._symbol_payloads:
            self._shown_symbol = symbol
            self._render(*self._symbol_payloads[symbol])

    def _render(self, df, results):
        results = dict(results)  # a multi-symbol run shows the same payload again on a click
        params = results.pop("_params", None)
        comparison = results.pop("_comparison", None)
        chain = results.pop("_chain", {})  # curve -> the curve it continues from (the holdout: the walk-forward)
        self._stretches = results.pop("_stretches", [])  # (label, first, last date) shaded: walk-forward test stretches
        selection_algo, selection = results.pop("_selection", (None, {}))
        self._show_selection(selection_algo, selection)
        bases = results.pop("_baselines", {})
        plot_bases = results.pop("_plot_baselines", None) or self._plot_baselines(df, self.fee.value(), self._amount, bps(self.slippage.value()))
        self._show_comparison(comparison)
        self._show_not_beaten(bases)
        if params:
            self.params.set_space(self._algorithm().param_space(), params)
        t = self.themes.current
        self._x = x_all = epoch_seconds(df.index)
        self._fit_series, self._curves = [], []
        for name, style in ((BUY_HOLD, Qt.PenStyle.DashLine), (MONTHLY, Qt.PenStyle.DotLine)):
            if name in plot_bases:
                values = plot_bases[name].equity.to_numpy(dtype=float)
                self._fit_series.append(values)
                self._curves.append((name, x_all, values, pg.mkPen(qcolor(t.muted), width=1, style=style)))
        rows, base_rows = {}, {}
        for name, res in results.items():  # the strategy's columns first, then one per baseline and period
            if res is not None and bases.get(name) is not None:
                period = name.removeprefix("GA ").removeprefix("PSO ")
                for col, metrics in bases[name].columns(name, res).items():
                    target = rows if col == name else base_rows
                    target[col if col == name or period == "backtest" else f"{col} {period}"] = metrics
        for (name, res), color in zip(results.items(), t.series):
            if res is None:
                continue
            eq = res.equity
            # an out-of-sample curve continues from where the matching in-sample curve ended
            prev = results.get(chain.get(name, name.replace("out-of-sample", "in-sample")))
            if (name.endswith("out-of-sample") or name in chain) and prev is not None:
                eq = eq / eq.iloc[0] * prev.equity.iloc[-1]
            self._curves.append((name, epoch_seconds(eq.index), eq.to_numpy(dtype=float), pg.mkPen(color, width=2)))
            rows.setdefault(name, res.metrics)
            self._fit_series.append(eq.reindex(df.index).to_numpy(dtype=float))
        first = next((r for r in results.values() if r is not None), None)
        self._show_report(first, df)
        columns = {name: {k: fmt(k, v) for k, v in metrics.items()} for name, metrics in {**rows, **base_rows}.items()}
        self.metrics.set_frame(pd.DataFrame(columns).fillna("–").rename_axis("metric").reset_index())
        self._draw()
        self._lock_view()
        self.reset_view()
        if params and hasattr(selection_algo, "reuse_params"):
            params = selection_algo.reuse_params(params)  # the selected members' parameters
        self.status.emit("done" + (f" · best params {params}" if params else ""))

    def _show_report(self, res, df=None):
        """Fill the report card (#152) from the first result: extra statistics, underwater plot, monthly heatmap."""
        self._report_res = res
        self._report_regimes = None
        self.report_card.setVisible(res is not None)
        if res is None:
            return
        if df is not None and len(res.returns):
            try:
                self._report_regimes = rep.regime_table(res, df)
            except Exception:  # too few candles for the regime windows: no breakdown
                self._report_regimes = None
        if self._report_regimes is not None:
            f = rep.fmt_regime(self._report_regimes)
            self.regime_stats.setText("<b>By market regime</b> (return · Sharpe · share of bars)<br>" + "<br>".join(
                f"{n}: {r['return']} · {r['sharpe']} · {r['share']}" for n, r in f.iterrows()))
        self.regime_stats.setVisible(self._report_regimes is not None)
        t = self.themes.current
        stats = rep.report_stats(res.equity, res.trades)
        self.report_stats.setText("  ·  ".join(
            f'{k.replace("_", " ")} <b>{rep.fmt_stat(k, v)}</b>'
            for k, v in stats.items()))
        dd = rep.drawdown_series(res.equity)
        self.underwater.clear()
        x = epoch_seconds(dd.index)
        y = dd.to_numpy(dtype=float) * 100
        self.underwater.plot(x, y, pen=pg.mkPen(qcolor(t.series[0]), width=1), fillLevel=0, name="drawdown",
                             brush=pg.mkBrush(QColor(214, 69, 65, 110)))
        self.underwater.setLabel("left", "drawdown %")
        self.underwater.getPlotItem().hover_suffix = " %"
        self.underwater_fit.set_data(x, [y])
        table = rep.monthly_returns(res.returns)
        values = table.to_numpy(dtype=float)
        scale = float(np.nanpercentile(np.abs(values[:, :12]), 90)) if np.isfinite(values[:, :12]).any() else 1.0
        scale = scale or 1.0
        img = np.zeros(values.shape + (4,), dtype=np.ubyte)
        for (i, j), v in np.ndenumerate(values):
            c = QColor(rep._heat_color(v, scale))
            img[i, j] = (c.red(), c.green(), c.blue(), 255 if np.isfinite(v) else 60)
        self.heatmap.clear()
        item = pg.ImageItem(img, axisOrder="row-major")
        self.heatmap.addItem(item)
        for (i, j), v in np.ndenumerate(values):
            if np.isfinite(v):
                label = pg.TextItem(f"{v * 100:.1f}", color="w", anchor=(0.5, 0.5))
                label.setPos(j + 0.5, i + 0.5)
                self.heatmap.addItem(label)
        plot = self.heatmap.getPlotItem()
        plot.invertY(True)
        plot.getAxis("bottom").setTicks([[(j + 0.5, c) for j, c in enumerate(table.columns)]])
        plot.getAxis("left").setTicks([[(i + 0.5, str(y)) for i, y in enumerate(table.index)]])
        plot.setRange(xRange=(0, values.shape[1]), yRange=(0, values.shape[0]), padding=0.02)
        plot.hover_text = partial(_heat_cell, table)
        self.heatmap.setMinimumHeight(max(110, 30 + 24 * len(table)))

    def _export(self, kind: str):
        res = self._report_res
        if res is None:
            return
        name = f"{res.algorithm}-{'trades.csv' if kind == 'csv' else 'report.html'}"
        path, _ = dialogs.get_save_file_name(self, "Export", name, "CSV (*.csv)" if kind == "csv" else "HTML (*.html)")
        if not path:
            return
        out = rep.export_trades_csv(res, path) if kind == "csv" else rep.export_html(res, path, res.algorithm, self._report_regimes)
        self.status.emit(f"saved {out}")

    def _draw(self):
        """Plot the curves of the last run: log10 of the values while the log scale is on and all are above 0."""
        positive = all((y > 0).all() for _, _, y, _ in self._curves)
        self._log = self.value_axis.log = self.log_btn.isChecked() and positive
        if self.log_btn.isChecked() and not positive:
            self.status.emit("log scale needs values above 0: showing a linear scale")
        self.value_axis.picture = None  # re-generate the ticks
        self.plot.clear()
        muted = qcolor(self.themes.current.muted)
        for i, (label, first, last) in enumerate(self._stretches):  # behind the curves, alternating shades
            fill = QColor(muted)
            fill.setAlpha(22 if i % 2 else 40)
            region = pg.LinearRegionItem(epoch_seconds(pd.DatetimeIndex([first, last])), movable=False,
                                         brush=fill, pen=pg.mkPen(None))
            region.setZValue(-10)
            pg.InfLineLabel(region.lines[0], text=label, position=0.95, anchors=[(0, 0), (0, 0)], color=muted)
            self.plot.addItem(region, ignoreBounds=True)
        for name, x, y, pen in self._curves:
            curve = self.plot.plot(x, self._ty(y), pen=pen, name=name)
            if name.startswith(f"{SIMULATED} "):
                curve.hover_group = SIMULATED
                self.plot.getPlotItem().legend.removeItem(curve)  # the band and backtest stand for them

    def _ty(self, values):
        """Value -> the plot's view y: log10(value) on the log scale."""
        if not self._log:
            return values
        with np.errstate(divide="ignore", invalid="ignore"):
            return np.log10(values)

    def _log_toggled(self, on):
        if self.settings:
            self.settings.set("backtest.log", on)
        x_range = self.plot.getPlotItem().vb.viewRange()[0]
        self._adjusting = True
        try:
            self._draw()
            if self._curves:
                self.plot.setXRange(*x_range, padding=0)  # same time range on the other scale
        finally:
            self._adjusting = False
        self.fit_y(force=True)  # the old y-range means nothing on the other scale

    def reset_view(self):
        """Everything in view, still fitted while auto-fit is on (double tap, a new run)."""
        plot = self.plot.getPlotItem()
        self._adjusting = True
        try:
            plot.autoRange()  # autoRange() disables auto range in pyqtgraph, so re-enable afterwards
            plot.enableAutoRange()
        finally:
            self._adjusting = False
        self.fit_y()

    # -- y-axis auto-fit, as in the chart -------------------------------------------------------
    @property
    def autofit(self) -> bool:
        return self.fit_btn.isChecked()

    def fit_y(self, force: bool = False):
        """Fit the y-axis to the curves inside the visible time range (while auto-fit is on, or ``force``)."""
        if not (self.autofit or force):
            return
        plot = self.plot.getPlotItem()
        x0, x1 = plot.vb.viewRange()[0]
        self._adjusting = True
        try:
            plot.enableAutoRange(y=False)  # pyqtgraph would otherwise fit y to all data
            bounds = visible_y_range(self._x, [self._ty(s) for s in self._fit_series], x0, x1)
            if bounds is not None:
                plot.setYRange(*bounds, padding=0)
        finally:
            self._adjusting = False

    def _range_changed(self, _vb, _ranges, changed):
        if changed[0] and self.autofit and not self._adjusting:
            self.fit_y()  # scrolled or zoomed in time

    def _lock_view(self):
        """While auto-fit is on, mouse and touch move only the time axis, and not past the data."""
        on = self.autofit and len(self._x) > 0
        margin = float(np.median(np.diff(self._x))) if len(self._x) > 1 else 86400.0
        vb = self.plot.getPlotItem().vb
        vb.setMouseEnabled(x=True, y=not on)
        vb.setLimits(**(dict(xMin=self._x[0] - margin, xMax=self._x[-1] + margin) if on else dict(xMin=None, xMax=None)))

    def _autofit_toggled(self, on):
        if self.settings:
            self.settings.set("backtest.autofit", on)
        self._lock_view()
        if on:
            self.fit_y()
        else:
            self.plot.getPlotItem().enableAutoRange(y=False)  # keep the current y-range until the user changes it

    def eventFilter(self, obj, event):
        if obj is self.plot and event.type() == QEvent.Type.Resize:
            bottom = self.plot.height() - self.fit_btn.height() - 8
            self.fit_btn.move(8, bottom)
            self.log_btn.move(8 + self.fit_btn.width() + 4, bottom)
        return super().eventFilter(obj, event)

    def _show_not_beaten(self, bases: dict):
        """A plain warning when the strategy loses to a baseline on unseen data (or in a plain backtest)."""
        lines = []
        for name, bl in bases.items():
            if bl is None or not bl.not_beaten or not (name == "backtest" or "out-of-sample" in name):
                continue
            where = "Over this period" if name == "backtest" else "Out-of-sample"
            who = "the strategy" if name in ("backtest", "out-of-sample") else f"the {name.split()[0]} result"
            lines.append(f"{where}, {who} does not beat {' or '.join(bl.not_beaten)}.")
        self.baseline_note.setText("<b>" + "<br>".join(lines) + "</b>")
        self.baseline_note.setStyleSheet(f"color: {self.themes.current.down};")
        self.baseline_note.setVisible(bool(lines))
        self.baseline_note.setToolTip(tooltip(explain("xirr")))

    def _show_selection(self, algo, results: dict[str, dict]):
        """Which pool members each method used and which it dropped; with two methods, whether they agree (#21)."""
        while hasattr(algo, "inner"):  # a sized (#147) or long/short (#149) pool
            algo = algo.inner
        if not isinstance(algo, PoolEnsemble):
            self.selection_card.hide()
            return
        t = self.themes.current
        chosen = {method: set(algo.selected(params)) for method, params in results.items()}
        both = len(chosen) > 1
        rows, dropped = "", []
        for m in algo.pool:
            used = [m.name in c for c in chosen.values()]
            if not any(used):
                dropped.append(m.name)
                continue
            cells = "".join(f"<td align='center' style='color:{t.up if u else t.muted}'>{'used' if u else 'dropped'}</td>"
                            for u in used)
            if both:
                agree = len(set(used)) == 1
                cells += f"<td align='center' style='color:{t.up if agree else t.down}'>{'yes' if agree else 'no'}</td>"
            kind = "filter" if m in algo.filters else "strategy"
            rows += f"<tr><td>{m.name}</td><td style='color:{t.muted}'>{kind}</td>{cells}</tr>"
        head = "".join(f"<th>{method}</th>" for method in chosen) + ("<th>agree</th>" if both else "")
        summary = " · ".join(f"{method} uses {len(c)} of {len(algo.pool)}" for method, c in chosen.items())
        dropped_text = f"Dropped{' by both' if both else ''}: {', '.join(dropped)}" if dropped else ""
        self.selection.setText(f"<b>Selection</b> · {summary}<table cellspacing='6'><tr><th align='left'>member</th>"
                               f"<th></th>{head}</tr>{rows}</table><span style='color:{t.muted}'>{dropped_text}</span>")
        self.selection_card.show()

    def _show_comparison(self, cmp):
        """Verdict card for GA-vs-PSO runs: parameter differences, fitness gap and interpretation."""
        if cmp is None:
            self.verdict_card.hide()
            return
        t = self.themes.current
        color = {"consistent": t.up, "fragile": "#f5a524", "divergent": t.down}[cmp.verdict]
        rows = "".join(
            f"<tr><td>{k}</td><td align='right'>{cmp.ga.best_params[k]:.4g}</td>"
            f"<td align='right'>{cmp.pso.best_params[k]:.4g}</td><td align='right'>{d:.0%}</td></tr>"
            for k, d in cmp.param_diff.items() if not k.startswith("use."))  # members: see the selection card
        self.verdict.setText(
            f"<b style='color:{color}'>{cmp.verdict.upper()}</b> · agreement {cmp.agreement:.0%} · "
            f"in-sample {cmp.objective} gap {cmp.fitness_gap:.1%}<br>{cmp.explanation()}"
            f"<table cellspacing='6'><tr><th align='left'>param</th><th>GA</th><th>PSO</th>"
            f"<th>difference (% of range)</th></tr>{rows}</table>"
            f"Parameters on the left were set to the better in-sample result ({cmp.better.method.upper()}).")
        self.verdict_card.show()
