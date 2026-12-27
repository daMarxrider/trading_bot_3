# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The figures beside the portfolio's performance chart, the Android app's, in three groups; and the
line under the chart that opens the notes on how prices were made (#309)."""

from __future__ import annotations

from PyQt6.QtCore import Qt
from PyQt6.QtWidgets import QFrame, QHBoxLayout, QLabel, QScrollArea, QSizePolicy, QToolButton, QVBoxLayout, QWidget

from tradebot.gui.common import pct, signed_html, tooltip
from tradebot.gui.dividends import DASH
from tradebot.gui.theme import ThemeManager

#: (label, value as rich text, tooltip)
Figure = tuple[str, str, str]


def _signed(value: float | None, t, suffix: str = "", scale: float = 1, decimals: int = 2) -> str:
    if value is None:
        return DASH
    return signed_html(round(value * scale, decimals), t, suffix, decimals)


def figures(s: dict, period: str, bench: str, t) -> list[tuple[str, list[Figure]]]:
    """The groups for a performance summary ``s`` over ``period`` ("all", "3M"), coloured for theme
    ``t``. What there is no figure for shows a dash; without a cash ledger there is no cash row."""
    returns = [
        (f"Portfolio, {period}", _signed(s["twr"], t, "%", 100, 1),
         "The portfolio's time-weighted return: deposits and withdrawals don't count."),
        (f"Benchmark, {period}", _signed(s["benchmark"], t, "%", 100, 1),
         f"What {bench} returned over the same period."),
        ("Difference", _signed(s["excess"], t, " pp", 100, 1),
         "Your return minus the benchmark's, in percentage points (pp)."),
        ("Money-weighted, a year", _signed(s["mwr_annual"], t, "%", 100, 1),
         "Your yearly return on the money while it was invested (XIRR). Unlike time-weighted, it "
         f"rewards buying before rises. Over the whole period: {pct(s['mwr'])}."),
    ]
    money = [("Paid in", f"{s['invested']:,.2f}", "The money put in, minus the money taken out. With a transaction "
              "export that is the deposits less the withdrawals.")]
    if s.get("cash") is not None:
        money.append(("Cash", f"{s['cash']:,.2f}", "Money on the account that isn't in a security. It is part of the value."))
    money.append(("Profit", _signed(s["profit"], t), f"The value on the last day, {s['value']:,.2f}, minus the money paid in."))
    out = [("Return", returns), ("Money", money)]
    if s.get("shadow") is not None:
        yearly = s.get("mwr_annual") is not None and s.get("shadow_mwr_annual") is not None
        rate = pct(s["shadow_mwr_annual"] if yearly else s.get("shadow_mwr"))
        out.append(("Against the benchmark", [
            (f"Same money in {bench}", f"{s['shadow']:,.2f}",
             f"What your deposits would be worth had each gone into {bench} on its day."),
            ("Ahead of it", _signed(s["ahead"], t), f"Your value minus that of the same money in {bench}."),
            ("Ahead, a year" if yearly else "Ahead, in the period", _signed(s["ahead_pp"], t, " pp", 100, 1),
             f"How much more your money earned than it would have in {bench} (money-weighted {rate}), in "
             "percentage points."),
        ]))
    return out


class PerformancePanel(QScrollArea):
    """The chart's legend and, under it, the figures; scrolls where the window is low."""

    WIDTH = 300

    def __init__(self, themes: ThemeManager, legend: QWidget):
        super().__init__(widgetResizable=True, frameShape=QFrame.Shape.NoFrame)
        self.themes = themes
        self.setFixedWidth(self.WIDTH)
        self.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.setStyleSheet("QScrollArea { background: transparent; } "
                           "QScrollArea > QWidget > QWidget { background: transparent; }")
        self.values: dict[str, QLabel] = {}  #: label -> its value
        self._shown: tuple[dict, str, str] | None = None
        self._rows = QWidget()
        column = QWidget()
        self._column = QVBoxLayout(column)
        self._column.setContentsMargins(0, 0, 8, 0)
        legend.setSizePolicy(QSizePolicy.Policy.Preferred, QSizePolicy.Policy.Maximum)  # no gap under it
        self._column.addWidget(legend)
        self._column.addWidget(self._rows)
        self._column.addStretch()
        self.setWidget(column)
        self.hide()
        themes.changed.connect(lambda _: self._fill())  # the up and down colours are the theme's

    def show_summary(self, summary: dict | None, period: str = "", bench: str = ""):
        self._shown = (summary, period, bench) if summary else None
        self._fill()
        self.setVisible(bool(summary))

    def _fill(self):
        old, self._rows = self._rows, QWidget()
        self._column.replaceWidget(old, self._rows)
        old.hide()
        old.deleteLater()
        self.values = {}
        lay = QVBoxLayout(self._rows)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        if self._shown is None:
            return
        for title, rows in figures(*self._shown, self.themes.current):
            head = QLabel(title, indent=0)
            head.setStyleSheet("font-weight: 600; padding: 12px 0 3px 0;")
            lay.addWidget(head)
            for i, row in enumerate(rows):
                if i:
                    lay.addWidget(self._rule())
                lay.addLayout(self._row(*row))

    def _rule(self) -> QFrame:
        rule = QFrame()
        rule.setFixedHeight(1)
        rule.setStyleSheet(f"background: {self.themes.current.panel_border}; border: none;")
        return rule

    def _row(self, label: str, value: str, tip: str) -> QHBoxLayout:
        name = QLabel(label, objectName="Muted", wordWrap=True)
        figure = self.values[label] = QLabel(value, textFormat=Qt.TextFormat.RichText)
        figure.setStyleSheet("font-weight: 600;")
        for w in (name, figure):
            w.setToolTip(tooltip(tip))
        row = QHBoxLayout()
        row.setContentsMargins(0, 5, 0, 5)
        row.addWidget(name, 1)
        row.addWidget(figure, 0, Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        return row


class PriceNotes(QWidget):
    """One line saying how many notes on prices there are; a click opens the list."""

    MAX_HEIGHT = 120

    def __init__(self):
        super().__init__()
        self.toggle = QToolButton(objectName="Link", checkable=True)
        self.toggle.toggled.connect(self._toggled)
        self.text = QLabel(objectName="Muted", wordWrap=True, textFormat=Qt.TextFormat.PlainText)
        self.text.setAlignment(Qt.AlignmentFlag.AlignTop | Qt.AlignmentFlag.AlignLeft)
        self.text.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
        self.list = QScrollArea(widgetResizable=True, frameShape=QFrame.Shape.NoFrame)
        self.list.setStyleSheet("QScrollArea { background: transparent; } "
                                "QScrollArea > QWidget > QWidget { background: transparent; }")
        self.list.setWidget(self.text)
        self.list.setFixedHeight(self.MAX_HEIGHT)
        self.list.hide()
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(2)
        lay.addWidget(self.toggle)
        lay.addWidget(self.list)
        self.hide()

    def set_notes(self, notes: list[str]):
        self.text.setText("\n".join(notes))
        self._count = "1 note" if len(notes) == 1 else f"{len(notes)} notes"
        self._toggled(self.toggle.isChecked())
        self.setVisible(bool(notes))

    def _toggled(self, on: bool):
        self.toggle.setText(f"{'Hide' if on else 'Show'} {self._count} on how positions were priced")
        self.list.setVisible(on)
