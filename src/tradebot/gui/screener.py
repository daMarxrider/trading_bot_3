# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Screener page (#448): where to look and what must be true in a column at the side, the results beside it.

An index or a watchlist is one entry, looked up when the screen runs; what another page sends (the Heat map) is one
entry under its name. A condition is a row of column, comparison and value; :mod:`tradebot.screen_filters` turns it into
the filter :func:`tradebot.screener.run_screen` takes, and what it can't take apart stays a row of text.
"""

from __future__ import annotations

import re
import threading
from dataclasses import dataclass
from typing import Callable

import numpy as np
import pandas as pd
from PyQt6.QtCore import QEvent, QPoint, QRect, QSize, Qt, QTimer, pyqtSignal
from PyQt6.QtGui import QFont, QFontMetrics, QStandardItem, QStandardItemModel
from PyQt6.QtWidgets import (
    QApplication,
    QComboBox,
    QCompleter,
    QFrame,
    QHBoxLayout,
    QHeaderView,
    QLabel,
    QLineEdit,
    QListWidget,
    QListWidgetItem,
    QMenu,
    QProgressBar,
    QPushButton,
    QStyle,
    QStyledItemDelegate,
    QStyleOptionComboBox,
    QStylePainter,
    QToolButton,
    QVBoxLayout,
    QWidget,
)

from tradebot import screener, universes
from tradebot import screen_filters as sf
from tradebot.gui import symbol_dialog
from tradebot.gui.common import DataFrameModel, Panes, SymbolCompleter, TableWithEmpty, card, pct, run_async, tooltip
from tradebot.gui.icons import bind_icon, pixmap
from tradebot.gui.symbol_cell import install_symbol_column, name_feed, request_names
from tradebot.gui.theme import ThemeManager, qcolor
from tradebot.gui.touch import enable_kinetic_scroll
from tradebot.gui.watchlists import PORTFOLIO
from tradebot.names import NAMES
from tradebot.symbols import SymbolSearch

HISTORY_DAYS = 420
ALWAYS = ("symbol", "close", "change_1d")  #: the columns every result shows; the conditions' columns follow
SIDE_WIDTH = 386  #: the least a condition's row can be read in
SYMBOL_WIDTH = 130
ROWS_SHOWN = 8  #: longer lists of entries scroll on their own, so the conditions stay in reach
SIGNED = {"change_1d", "change_1m", "change_1y", "revenue_growth", "earnings_growth"}

PRESETS = {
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


def _count(n: int, noun: str = "symbol") -> str:
    return f"{n:,} {noun}{'' if n == 1 else 's'}"


def _money(v: float) -> str:
    size, letter = next(((s, x) for s, x in ((1e12, "T"), (1e9, "B"), (1e6, "M")) if abs(v) >= s), (1, ""))
    return f"{v / size:,.1f}{letter}"


FORMATS = {
    "price": lambda v: f"{v:,.2f}" if abs(v) >= 1 else f"{v:.4g}", "pct": pct, "index": lambda v: f"{v:.1f}",
    "count": lambda v: f"{v:,.0f}", "times": lambda v: f"{v:.2f}×", "ratio": lambda v: f"{v:.1f}", "money": _money,
    "days": lambda v: f"{v:.0f}",
}


class _Problem(QLabel):
    """One line under a field that says what is wrong with it; hidden while nothing is."""

    def __init__(self, themes: ThemeManager):
        super().__init__(wordWrap=True)
        self.themes = themes
        themes.changed.connect(self._recolour)
        self._recolour()
        self.hide()

    def _recolour(self, _theme=None):
        self.setStyleSheet(f"color: {self.themes.current.warn}; background: transparent;")

    def say(self, text: str):
        self.setText(text)
        self.setVisible(bool(text))


# -- where to look ------------------------------------------------------------------------------------
@dataclass(frozen=True)
class Named:
    """The symbols another page sent, as one entry."""

    name: str
    symbols: tuple[str, ...]


class _EntryRows(QStyledItemDelegate):
    """An entry: its name, what it is, how many symbols, and the cross that removes it."""

    CROSS = 30

    def __init__(self, themes: ThemeManager, parent):
        super().__init__(parent)
        self.themes = themes

    def sizeHint(self, option, index):
        return QSize(120, max(44 if self.themes.touch else 32, option.fontMetrics.height() + 12))

    def paint(self, p, option, index):
        self.initStyleOption(option, index)
        name, kind, detail = index.data(Qt.ItemDataRole.UserRole)
        option.text = ""
        style = option.widget.style()
        style.drawControl(QStyle.ControlElement.CE_ItemViewItem, option, p, option.widget)
        t, box = self.themes.current, option.rect.adjusted(6, 0, -self.CROSS, 0)
        strong = QFont(option.font)
        strong.setWeight(QFont.Weight.DemiBold)
        fm, small = QFontMetrics(strong), QFontMetrics(option.font)
        right = min(small.horizontalAdvance(detail), box.width() // 2) if detail else 0
        room = box.width() - right - (10 if right else 0)
        p.save()
        p.setFont(strong)
        p.setPen(qcolor(t.text))
        shown = fm.elidedText(name, Qt.TextElideMode.ElideRight, room)
        middle = Qt.AlignmentFlag.AlignVCenter
        p.drawText(box, middle | Qt.AlignmentFlag.AlignLeft, shown)
        used = fm.horizontalAdvance(shown) + 10
        p.setFont(option.font)
        p.setPen(qcolor(t.muted))
        if kind and room - used > 30:
            p.drawText(QRect(box.left() + used, box.top(), room - used, box.height()), middle | Qt.AlignmentFlag.AlignLeft,
                       small.elidedText(kind, Qt.TextElideMode.ElideRight, room - used))
        p.drawText(box, middle | Qt.AlignmentFlag.AlignRight, small.elidedText(detail, Qt.TextElideMode.ElideRight, right + 1))
        over = option.state & QStyle.StateFlag.State_MouseOver
        cross = pixmap("close", t.text if over else t.muted, 12)
        p.drawPixmap(QPoint(option.rect.right() - self.CROSS // 2 - 6, option.rect.center().y() - 5), cross)
        p.restore()


class EntryList(QListWidget):
    """The entries, one row each. The cross or Delete removes one."""

    removed = pyqtSignal(int)

    def __init__(self, themes: ThemeManager):
        super().__init__(objectName="Watchlist")
        self.rows = _EntryRows(themes, self)
        self.setItemDelegate(self.rows)
        self.setMouseTracking(True)
        self.setVerticalScrollMode(self.ScrollMode.ScrollPerPixel)
        self.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.setAccessibleName("Where to look")
        enable_kinetic_scroll(self)

    def show_entries(self, rows: list[tuple[str, str, str, str]]):
        """``rows``: name, kind, detail and tooltip of each."""
        at, scrolled = self.currentRow(), self.verticalScrollBar().value()
        self.clear()
        for name, kind, detail, tip in rows:
            item = QListWidgetItem(", ".join(x for x in (name, kind, detail) if x))
            item.setData(Qt.ItemDataRole.UserRole, (name, kind, detail))
            item.setToolTip(tip)
            self.addItem(item)
        if rows and at >= 0:
            self.setCurrentRow(min(at, len(rows) - 1))
        self.verticalScrollBar().setValue(scrolled)
        self.setVisible(bool(rows))
        self.setFixedHeight(min(len(rows), ROWS_SHOWN) * max(1, self.sizeHintForRow(0)) + 2 * self.frameWidth())

    def cross_at(self, row: int) -> QPoint:
        box = self.visualItemRect(self.item(row))
        return QPoint(box.right() - _EntryRows.CROSS // 2, box.center().y())

    def _on_cross(self, pos: QPoint) -> int:
        item = self.itemAt(pos)
        return self.row(item) if item and pos.x() > self.visualItemRect(item).right() - _EntryRows.CROSS else -1

    def mouseMoveEvent(self, event):
        over = self._on_cross(event.position().toPoint()) >= 0
        self.viewport().setCursor(Qt.CursorShape.PointingHandCursor if over else Qt.CursorShape.ArrowCursor)
        super().mouseMoveEvent(event)

    def mouseReleaseEvent(self, event):
        super().mouseReleaseEvent(event)
        row = self._on_cross(event.position().toPoint())
        if event.button() == Qt.MouseButton.LeftButton and row >= 0 and row == self.currentRow():  # pressed there, too
            self.removed.emit(row)

    def keyPressEvent(self, event):
        if event.key() in (Qt.Key.Key_Delete, Qt.Key.Key_Backspace) and self.currentRow() >= 0:
            self.removed.emit(self.currentRow())
        else:
            super().keyPressEvent(event)


# -- what must be true --------------------------------------------------------------------------------
@dataclass(frozen=True)
class Suggestion:
    """A row under the condition being typed. ``text`` goes on typing, ``condition`` adds one; with neither it is a
    heading or a note."""

    title: str
    detail: str = ""
    badge: str = ""
    text: str = ""
    condition: str = ""


def suggestions(text: str) -> list[Suggestion]:
    """What can follow in the condition ``text``: a column, then a comparison, then a number or another column."""
    found: list[Suggestion] = []
    if whole := sf.parse_draft(text):
        found.append(Suggestion(whole.words, "", "Enter adds it", condition=whole.text))
    elif text.strip() and not re.fullmatch(r"\s*\w+\s*", text) and not sf.check(text):
        found.append(Suggestion(text.strip(), "", "as written", condition=text.strip()))

    def column(c: sf.Column) -> Suggestion:
        return Suggestion(c.label, c.text, "stocks only" if c.stocks else "", text=f"{c.label} ")

    draft = sf.read_draft(text)
    if draft.column is None:
        named, about = sf.find_columns(draft.rest)
        if draft.rest:
            found += map(column, named)
            if about:
                found += [Suggestion("Related"), *map(column, about)]
        else:
            for group in sf.GROUPS:
                found += [Suggestion(group), *(column(c) for c in named if c.group == group)]
        return found
    c = sf.COLUMNS[draft.column]
    if draft.op is None:
        typed = draft.rest.strip().lower()
        return found + [Suggestion(name, op, text=f"{c.label} {name} ") for op, name in sf.OPS.items()
                        if name.startswith(typed) or op.startswith(typed)]

    def value(v, detail: str = "", badge: str = "") -> Suggestion:
        cond = sf.Condition(c.key, draft.op, v)
        return Suggestion(sf.show_value(c.key, v, brief=False), detail, badge, condition=cond.text)

    if not draft.rest.strip():
        usual = [value(sf.parse_filter(f"{c.key} > {v}").value) for v in c.typical]
        others = [value(o.key, o.text) for o in sf.comparable(c.key)]
        heading = "Type a number, or pick one" + (" in percent" if c.unit == "pct" else "")
        return found + ([Suggestion(heading), *usual] if usual else []) + \
            ([Suggestion("Another column"), *others] if others else [])
    if draft.rest.strip()[0].isalpha():
        named, about = sf.find_columns(draft.rest)
        have = {s.condition for s in found}
        found += [s for o in named + about if o.key != c.key and (s := value(o.key, o.text)).condition not in have]
    return found


class _SuggestionRows(QStyledItemDelegate):
    """A suggestion on one line: the name with the typed part marked, what it is, and a note at the right."""

    ROLE = Qt.ItemDataRole.UserRole + 1

    def __init__(self, themes: ThemeManager, parent, typed: Callable[[], str]):
        super().__init__(parent)
        self.themes, self.typed = themes, typed

    def sizeHint(self, option, index):
        # one height for headings, too: the popup counts with the first row's
        return QSize(200, max(44 if self.themes.touch else 28, option.fontMetrics.height() + 10))

    def paint(self, p, option, index):
        self.initStyleOption(option, index)
        option.text = ""
        s: Suggestion = index.data(self.ROLE)
        if index.flags() & Qt.ItemFlag.ItemIsEnabled:  # a heading never looks chosen
            option.widget.style().drawControl(QStyle.ControlElement.CE_ItemViewItem, option, p, option.widget)
        t, box, middle = self.themes.current, option.rect.adjusted(10, 0, -10, 0), Qt.AlignmentFlag.AlignVCenter
        small = QFontMetrics(option.font)
        p.save()
        p.setPen(qcolor(t.muted))
        if not index.flags() & Qt.ItemFlag.ItemIsEnabled:
            p.drawText(box, middle | Qt.AlignmentFlag.AlignLeft, small.elidedText(s.title, Qt.TextElideMode.ElideRight, box.width()))
            p.restore()
            return
        right = small.horizontalAdvance(s.badge) + 14 if s.badge else 0
        p.drawText(box, middle | Qt.AlignmentFlag.AlignRight, s.badge)
        strong = QFont(option.font)
        strong.setWeight(QFont.Weight.DemiBold)
        fm, room, x = QFontMetrics(strong), box.width() - right, box.left()
        title = fm.elidedText(s.title, Qt.TextElideMode.ElideRight, room)
        typed = self.typed().strip().lower()
        at = title.lower().find(typed) if typed and s.text else -1
        parts = [(title, t.text)] if at < 0 else [
            (title[:at], t.text), (title[at:at + len(typed)], t.accent), (title[at + len(typed):], t.text)]
        p.setFont(strong)
        for part, colour in parts:
            p.setPen(qcolor(colour))
            p.drawText(QRect(x, box.top(), box.right() - x, box.height()), middle | Qt.AlignmentFlag.AlignLeft, part)
            x += fm.horizontalAdvance(part)
        x += 12
        if s.detail and box.left() + room - x > 30:
            p.setFont(option.font)
            p.setPen(qcolor(t.muted))
            left = box.left() + room - x
            p.drawText(QRect(x, box.top(), left, box.height()), middle | Qt.AlignmentFlag.AlignLeft,
                       small.elidedText(s.detail, Qt.TextElideMode.ElideRight, left))
        p.restore()


class ConditionEdit(QLineEdit):
    """The field that starts a condition: suggestions for the column, the comparison and the value while typing, or a
    whole filter as :func:`~tradebot.screener.run_screen` takes it. Several, separated by ``;``, are added at once."""

    added = pyqtSignal(str)
    problem = pyqtSignal(str)

    def __init__(self, themes: ThemeManager):
        super().__init__(placeholderText="Add a condition, like RSI below 35")
        self.setAccessibleName("Add a condition")
        self.items = QStandardItemModel(self)
        self.completer_ = QCompleter(self.items, self)
        self.completer_.setCompletionMode(QCompleter.CompletionMode.UnfilteredPopupCompletion)
        self.completer_.setMaxVisibleItems(12)
        self.completer_.setWidget(self)  # not setCompleter: that would replace the whole text on a choice
        popup = self.completer_.popup()
        popup.setObjectName("SymbolPopup")
        popup.setMinimumWidth(360)
        self.look = _SuggestionRows(themes, popup, lambda: sf.read_draft(self.text()).rest)
        popup.setItemDelegate(self.look)
        popup.installEventFilter(self)
        # a click; Enter is taken in the filter. The list closes after this, so what follows waits for it
        self.completer_.activated["QModelIndex"].connect(lambda i: self._pick(i.data(_SuggestionRows.ROLE)))
        self.textEdited.connect(self._edited)

    def popup(self):
        return self.completer_.popup()

    def mouseReleaseEvent(self, event):
        super().mouseReleaseEvent(event)
        if event.button() == Qt.MouseButton.LeftButton and not self.hasSelectedText():
            self.suggest()

    def keyPressEvent(self, event):
        if event.key() in (Qt.Key.Key_Return, Qt.Key.Key_Enter):
            self.submit()
        elif event.key() == Qt.Key.Key_Down:
            self.suggest()
        else:
            super().keyPressEvent(event)

    def eventFilter(self, obj, event):
        if obj is self.popup() and event.type() == QEvent.Type.KeyPress:
            current = obj.currentIndex()
            chosen = current.isValid() and bool(current.flags() & Qt.ItemFlag.ItemIsEnabled)
            if event.key() in (Qt.Key.Key_Return, Qt.Key.Key_Enter):
                obj.hide()
                if chosen:
                    self._pick(current.data(_SuggestionRows.ROLE))
                else:
                    self.submit()
                return True
            if event.key() == Qt.Key.Key_Down and not chosen:
                self._select_first()
                return True
        return super().eventFilter(obj, event)

    def _select_first(self):
        proxy = self.completer_.completionModel()
        rows = (proxy.index(r, 0) for r in range(proxy.rowCount()))
        if first := next((i for i in rows if i.flags() & Qt.ItemFlag.ItemIsEnabled), None):
            self.popup().setCurrentIndex(first)

    def suggest(self):
        found = suggestions(self.text())
        if found and len(found) < self.completer_.maxVisibleItems():
            found.append(Suggestion("↑ ↓ choose · Enter takes it · Esc closes"))
        self.items.clear()
        for s in found:
            item = QStandardItem(s.title)
            item.setData(s, _SuggestionRows.ROLE)
            if s.text or s.condition:
                item.setToolTip(tooltip(f"{s.title}: {s.detail}") if s.detail else "")
            else:
                item.setFlags(Qt.ItemFlag.NoItemFlags)
            self.items.appendRow(item)
        if not found:
            self.popup().hide()
            return
        self.completer_.complete()
        if sf.read_draft(self.text()).rest.strip() or any(s.text for s in found) and self.text().strip():
            self._select_first()  # Enter takes the best match, but never a column or a number nobody began to type

    def _edited(self, text: str):
        self.problem.emit("")
        if ";" in text:  # typed or pasted the way filters are written: what is finished becomes rows
            *whole, rest = text.split(";")
            self.setText(rest.lstrip())
            left = [part for part in whole if part.strip() and not self._add(part)]
            if left:
                self.setText("; ".join([*(p.strip() for p in left), rest.strip()]))
                self.problem.emit(sf.check(left[0]))
                self.popup().hide()
                return
        self.suggest()

    def _pick(self, s: Suggestion | None):
        if s is None:
            return
        if s.condition:
            self.clear()
            self.added.emit(s.condition)
        elif s.text:
            self.setText(s.text)
            QTimer.singleShot(0, self.suggest)

    def _add(self, text: str) -> bool:
        cond = sf.parse_draft(text)
        if cond is None and sf.check(text):
            return False
        self.added.emit(cond.text if cond else text.strip())
        return True

    def submit(self) -> bool:
        """Add what the field holds; False, and a word about it, when it is not a whole condition."""
        parts = sf.split_filters(self.text())
        broken = [part for part in parts if not self._add(part)]
        if len(broken) < len(parts):
            self.setText("; ".join(broken))
        if broken:
            draft = sf.read_draft(broken[0] + " ")
            self.problem.emit("The value is missing" if draft.op and not draft.rest.strip()
                              else "The comparison is missing, like below 35" if draft.column and not draft.rest.strip()
                              else self._value_problem(draft) or sf.check(broken[0]))
        return not broken

    @staticmethod
    def _value_problem(draft: sf.Draft) -> str:
        if draft.op and not re.search(r"[-+*/()]|\b(and|or)\b", draft.rest):
            try:
                sf.read_value(draft.column, draft.rest)
            except ValueError as exc:
                return str(exc)
        return ""


class _Combo(QComboBox):
    """A dropdown in a column that scrolls: the wheel scrolls the column instead of changing the choice."""

    def __init__(self, name: str):
        super().__init__()
        self.setAccessibleName(name)
        self.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)

    def wheelEvent(self, event):
        event.ignore()

    def paintEvent(self, event):
        if self.isEditable():
            super().paintEvent(event)
            return
        option, p = QStyleOptionComboBox(), QStylePainter(self)
        self.initStyleOption(option)
        room = self.style().subControlRect(QStyle.ComplexControl.CC_ComboBox, option, QStyle.SubControl.SC_ComboBoxEditField, self)
        option.currentText = self.fontMetrics().elidedText(option.currentText, Qt.TextElideMode.ElideRight, room.width())
        p.drawComplexControl(QStyle.ComplexControl.CC_ComboBox, option)
        p.drawControl(QStyle.ControlElement.CE_ComboBoxLabel, option)


class ConditionRow(QWidget):
    """One condition: column, comparison, value and the cross that removes it. A filter that can't be taken apart is a
    field with its text, passed on as it is."""

    removed = pyqtSignal()
    changed = pyqtSignal()

    def __init__(self, themes: ThemeManager, text: str):
        super().__init__()
        line = QHBoxLayout()
        line.setContentsMargins(0, 0, 0, 0)
        line.setSpacing(6)
        cond = sf.parse_filter(text)
        self.raw = self.column = None
        if cond is None:
            self.raw = QLineEdit(text)
            self.raw.setAccessibleName("Condition as text")
            self.raw.setToolTip(tooltip("Passed on as written, percentages as shares: 0.03 is 3 %"))
            self.raw.textEdited.connect(self._touched)
            self.raw.editingFinished.connect(lambda: self.raw.text().strip() and self.problem.say(sf.check(self.raw.text())))
            line.addWidget(self.raw, 1)
            self.fields = [self.raw]
        else:
            self.column = _Combo("Column")
            self.column.setMinimumContentsLength(6)
            group = ""
            for c in sf.COLUMNS.values():
                if c.group != group:
                    group = c.group
                    self.column.addItem(group)
                    self.column.model().item(self.column.count() - 1).setFlags(Qt.ItemFlag.NoItemFlags)
                self.column.addItem(c.label, c.key)
                self.column.setItemData(self.column.count() - 1, tooltip(c.text + (" · stocks only" if c.stocks else "")),
                                        Qt.ItemDataRole.ToolTipRole)
            self.column.view().setMinimumWidth(210)
            self.column.setCurrentIndex(self.column.findData(cond.column))
            self.op = _Combo("Comparison")
            self.op.setMinimumContentsLength(3)
            for op, name in sf.OPS.items():
                self.op.addItem(name, op)
            self.op.setCurrentIndex(self.op.findData(cond.op))
            self.value = _Combo("Value")
            self.value.setMinimumContentsLength(4)
            self.value.setEditable(True)
            self.value.setCompleter(None)
            self.value.setInsertPolicy(QComboBox.InsertPolicy.NoInsert)
            self.value.view().setMinimumWidth(150)
            self._offer_values()
            self.value.setEditText(sf.show_value(cond.column, cond.value))
            self.value.lineEdit().setCursorPosition(0)
            self.unit = sf.COLUMNS[cond.column].unit
            self._explain()
            self.column.activated.connect(self._column_picked)
            self.op.activated.connect(self._touched)
            self.value.activated.connect(self._touched)
            self.value.lineEdit().textEdited.connect(self._touched)
            self.value.lineEdit().editingFinished.connect(self._tidy)
            for w, share, least in ((self.column, 5, 96), (self.op, 0, 90), (self.value, 1, 98)):
                w.setMinimumWidth(least)
                line.addWidget(w, share)
            self.op.setMaximumWidth(140 if themes.touch else 104)
            self.fields = [self.column, self.op, self.value]
        self.cross = QToolButton(objectName="WatchlistRemove", toolTip="Remove this condition")
        self.cross.setAccessibleName("Remove this condition")
        bind_icon(self.cross, "close", themes, off="muted", size=12)
        self.cross.setFixedSize(*(44, 44) if themes.touch else (24, 28))
        self.cross.setStyleSheet("padding: 0;")  # a button's would leave no room for the icon
        self.cross.clicked.connect(self.removed)
        line.addWidget(self.cross)
        self.fields.append(self.cross)
        self.problem = _Problem(themes)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(3)
        lay.addLayout(line)
        lay.addWidget(self.problem)

    def _offer_values(self):
        key = self.column.currentData()
        self.value.clear()
        self.value.addItems([sf.show_value(key, sf.parse_filter(f"{key} > {v}").value) for v in sf.COLUMNS[key].typical])
        self.value.addItems([c.brief for c in sf.comparable(key)])

    def _explain(self):
        c = sf.COLUMNS[self.column.currentData()]
        self.column.setToolTip(tooltip(f"{c.label}: {c.text}" + (" (stocks only)" if c.stocks else "")))

    def _column_picked(self, _index: int):
        before = self.value.currentText()
        unit = sf.COLUMNS[self.column.currentData()].unit
        self._offer_values()
        self.value.setEditText(before if unit == self.unit else "")  # 35 of the RSI would be a yield of 35 %
        self.unit = unit
        self._explain()
        if not self.value.currentText():
            self.value.setFocus()
        self._touched()

    def _touched(self, *_):
        self.problem.say("")
        self.changed.emit()

    def _tidy(self):
        """What was typed, the way the page writes it (``3`` becomes ``3 %``), or what is wrong with it."""
        key, text = self.column.currentData(), self.value.currentText()
        if text.strip():
            try:
                self.value.setEditText(sf.show_value(key, sf.read_value(key, text)))
                self.problem.say("")
            except ValueError as exc:
                self.problem.say(str(exc))

    def filter(self) -> str:
        """The filter this row stands for. Raises ValueError, and says so under the row, when it is broken."""
        try:
            if self.raw is not None:
                text = self.raw.text().strip()
                if wrong := sf.check(text):
                    raise ValueError(wrong)
                return text
            key = self.column.currentData()
            return sf.Condition(key, self.op.currentData(), sf.read_value(key, self.value.currentText())).text
        except ValueError as exc:
            self.problem.say(str(exc))
            raise

    def focus_problem(self):
        (self.raw or self.value).setFocus()


# -- the results --------------------------------------------------------------------------------------
class ResultModel(DataFrameModel):
    """The matches under the names of the columns; figures and their headers sit at the right."""

    def headerData(self, section, orientation, role=Qt.ItemDataRole.DisplayRole):
        if orientation == Qt.Orientation.Horizontal and section < len(self.df.columns):
            key = self.df.columns[section]
            if role == Qt.ItemDataRole.DisplayRole:
                return sf.COLUMNS[key].label if key in sf.COLUMNS else "Symbol"
            if role == Qt.ItemDataRole.ToolTipRole and key in sf.COLUMNS:
                return tooltip(sf.COLUMNS[key].text)
            if role == Qt.ItemDataRole.TextAlignmentRole:
                side = Qt.AlignmentFlag.AlignRight if key in sf.COLUMNS else Qt.AlignmentFlag.AlignLeft
                return int(side | Qt.AlignmentFlag.AlignVCenter)
        return super().headerData(section, orientation, role)


@dataclass
class _Outcome:
    table: pd.DataFrame
    total: int
    old: list[str]  #: indices whose list of members is not up to date
    skipped: list[str]
    caps: bool  #: every request for market values was answered


class ScreenerView(QWidget):
    open_symbol = pyqtSignal(str)
    status = pyqtSignal(str)
    _progress = pyqtSignal(object, int, int)  #: the run, done, total

    def __init__(self, engine, themes: ThemeManager, search: SymbolSearch | None = None,
                 lists: Callable[[], dict[str, list[str]]] = dict, settings=None):
        super().__init__()
        self.engine, self.themes, self.lists = engine, themes, lists
        self.search = search or SymbolSearch(lambda: [s for symbols in lists().values() for s in symbols])
        cache = getattr(getattr(engine, "disk", None), "symbols_dir", None)
        self.members = lambda key: universes.index_members(key, cache)
        self.entries: list[str | Named] = [f"list:{name}" for name, symbols in lists().items() if symbols and name != PORTFOLIO]
        self.conditions: list[ConditionRow] = []
        self.extras: list[str] = []  #: columns shown besides the conditions'
        self.found: pd.DataFrame | None = None  #: every column of the matches of the last run
        self.asked: list[str] = []  #: the columns of the last run's conditions
        self._counted: tuple | None = None  #: the entries of a run and how many symbols they were
        self._run: threading.Event | None = None  #: set to stop the run under way
        self._build(settings)
        self._show_entries()
        self._progress.connect(self._on_progress)
        name_feed().changed.connect(self._show_entries)
        QApplication.instance().aboutToQuit.connect(self._abandon)  # quitting waits for the workers, not for 500 symbols

    # -- layout ---------------------------------------------------------------------------------------
    def _build(self, settings):
        self.columns_btn = QPushButton("Columns", toolTip="More columns for the results")
        self.columns_btn.setMenu(QMenu(self.columns_btn))
        self.columns_btn.menu().aboutToShow.connect(self._fill_columns)
        self.presets_btn = QPushButton("Presets", toolTip="Conditions to start from")
        presets = QMenu(self.presets_btn)
        for name, text in PRESETS.items():
            presets.addAction(name, lambda text=text: self.set_conditions(sf.split_filters(text)))
        self.presets_btn.setMenu(presets)
        self.run_btn = QPushButton("Run screen", objectName="Primary")
        self.run_btn.clicked.connect(self.run)
        head = QHBoxLayout()
        head.addWidget(QLabel("Screener", objectName="Title"))
        head.addStretch()
        for b in (self.columns_btn, self.presets_btn, self.run_btn):
            head.addWidget(b)

        self.total = QLabel(objectName="Muted")
        self.entry_list = EntryList(self.themes)
        self.entry_list.removed.connect(self.remove_entry)
        self.add_entry = QLineEdit(placeholderText="Add an index, a watchlist or a symbol")
        self.add_entry.setAccessibleName("Add an index, a watchlist or a symbol")
        self.add_entry.textEdited.connect(lambda _: self.entry_problem.say(""))
        self.browse_btn = QPushButton("Browse", toolTip="All indices, watchlists and symbols")
        self.browse_btn.clicked.connect(lambda: self.browse())
        self.completer = SymbolCompleter(self.add_entry, self.search, multi=True, groups=True, on_entry=self.add)
        self.completer.open_dialog = self.browse  # the field's icon and Alt+Down: the same dialog as the button
        self.entry_problem = _Problem(self.themes)
        add = QHBoxLayout()
        add.setSpacing(6)
        add.addWidget(self.add_entry, 1)
        add.addWidget(self.browse_btn)

        self.rows = QVBoxLayout()
        self.rows.setSpacing(8)
        self.new_condition = ConditionEdit(self.themes)
        self.new_condition.added.connect(self.add_condition)
        self.condition_problem = _Problem(self.themes)
        self.new_condition.problem.connect(self.condition_problem.say)

        side = card()
        lay = side.layout()
        lay.setSpacing(8)
        lay.addLayout(self._heading("Where to look", self.total))
        lay.addWidget(self.entry_list)
        lay.addLayout(add)
        lay.addWidget(self.entry_problem)
        lay.addSpacing(18)
        lay.addLayout(self._heading("What must be true", QLabel("all of them", objectName="Muted")))
        lay.addLayout(self.rows)
        lay.addWidget(self.new_condition)
        lay.addWidget(self.condition_problem)
        lay.addStretch()

        self.run_label = QLabel()
        self.progress = QProgressBar(textVisible=False)
        self.progress.setMinimumWidth(80)
        self.stop_btn = QPushButton("Stop", toolTip="Stop and keep the matches found so far")
        self.stop_btn.clicked.connect(self.stop)
        self.run_bar = QWidget()
        rl = QHBoxLayout(self.run_bar)
        rl.setContentsMargins(0, 0, 0, 0)
        rl.addWidget(self.run_label)
        rl.addWidget(self.progress, 1)
        rl.addWidget(self.stop_btn)
        self.run_bar.hide()
        self.summary = QLabel(wordWrap=True)
        self.summary.hide()
        self.notice = _Problem(self.themes)

        self.model = ResultModel(
            formats={"symbol": str, **{k: FORMATS[c.unit] for k, c in sf.COLUMNS.items()}}, colors=self._colours())
        from tradebot.gui.views import _table

        self.table = _table(self.model)
        self.table.setAccessibleName("Matches")
        install_symbol_column(self.table, 0, self.themes, width=None)
        self.table.horizontalHeader().setMinimumSectionSize(56)
        self.table.horizontalHeader().setSortIndicator(-1, Qt.SortOrder.AscendingOrder)  # the order of the entries
        self.table.horizontalHeader().setSectionResizeMode(QHeaderView.ResizeMode.ResizeToContents)
        self.table.viewport().installEventFilter(self)
        self.table.activated.connect(lambda i: self.open_symbol.emit(self.model.df.iat[i.row(), 0]))  # double click, Enter
        self.results = TableWithEmpty(self.table, self.model, self.themes, "screener", "Nothing screened yet",
                                      "Pick a preset or add conditions, then press Run screen.")
        right = QWidget()
        rlay = QVBoxLayout(right)
        rlay.setContentsMargins(0, 0, 0, 0)
        for w in (self.run_bar, self.summary, self.notice):
            rlay.addWidget(w)
        rlay.addWidget(self.results, 1)

        self.panes = Panes(Qt.Orientation.Horizontal, "screener.panes", settings, touch=self.themes.touch)
        self.side = self.panes.add(side, 7, scroll=True)
        self.side.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.side.setMinimumWidth(SIDE_WIDTH)
        self.panes.add(right, 13)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(16, 16, 16, 16)
        lay.addLayout(head)
        lay.addWidget(self.panes, 1)

    @staticmethod
    def _heading(text: str, note: QLabel) -> QHBoxLayout:
        line = QHBoxLayout()
        line.addWidget(QLabel(text, objectName="SidebarTitle"))
        line.addStretch()
        line.addWidget(note)
        return line

    def _colours(self):
        def colour(col, value):
            if col in SIGNED and isinstance(value, (int, float)) and value and not np.isnan(value):
                return qcolor(self.themes.current.up if value > 0 else self.themes.current.down)
            return None

        colour.marked = SIGNED  # the model adds the triangle, so colour is never the only cue (#191)
        return colour

    def eventFilter(self, obj, event):
        if obj is self.table.viewport() and event.type() == QEvent.Type.Resize:
            QTimer.singleShot(0, self._fit)
        return super().eventFilter(obj, event)

    def _fit(self):
        """The columns as wide as their content; the symbols get what is left over."""
        head = self.table.horizontalHeader()
        if not head.count():
            return
        others = sum(head.sectionSize(i) for i in range(1, head.count()))
        head.setSectionResizeMode(0, QHeaderView.ResizeMode.Fixed)
        head.resizeSection(0, max(SYMBOL_WIDTH, self.table.viewport().width() - others))

    # -- where to look --------------------------------------------------------------------------------
    def _row(self, entry: str | Named) -> tuple[str, str, str, str]:
        if isinstance(entry, Named):
            return entry.name, "", _count(len(entry.symbols)), tooltip(", ".join(entry.symbols[:60]) + (" …" if len(entry.symbols) > 60 else ""))
        group, lists = universes.split_group(entry), self.lists()
        name, detail = symbol_dialog.entry_text(entry, lists)
        if group is None:
            known = NAMES.name(entry)
            return name, detail or known, "", known
        if group[0] == "list" and group[1] not in lists:
            return group[1], "watchlist", "no longer there", ""
        return name, "index" if group[0] == "index" else "watchlist", detail, ""

    def _show_entries(self):
        rows = [self._row(e) for e in self.entries]
        self.entry_list.show_entries(rows)
        self.total.setText(self._total(rows))

    def _total(self, rows) -> str:
        if self._counted and self._counted[0] == self._universe():
            return _count(self._counted[1])
        indices = [r[2] for e, r in zip(self.entries, rows) if isinstance(e, str) and e.startswith("index:") and universes.split_group(e)]
        known, _ = universes.expand_groups(self._flat(self.entries), self.lists(), lambda key: ([], "new"))
        if not indices:
            return _count(len(known))
        told = [re.search(r"\d[\d,]*", d) for d in indices]  # the members are looked up when the screen runs
        return f"about {_count(len(known) + sum(int(m[0].replace(',', '')) for m in told))}" if all(told) else ""

    @staticmethod
    def _flat(entries) -> list[str]:
        return [s for e in entries for s in (e.symbols if isinstance(e, Named) else (e,))]

    def _universe(self) -> tuple:
        lists = self.lists()
        return tuple((e, *lists.get(e[5:], ())) if isinstance(e, str) and e.startswith("list:") else e for e in self.entries)

    def refresh_lists(self):
        """The watchlists changed: their entries follow."""
        self._show_entries()

    def add(self, entry: str):
        """One more place to look: a symbol, a ratio, ``index:<key>`` or ``list:<name>``."""
        entry = entry.strip()
        self.entry_problem.say("")
        if entry and entry not in self.entries:
            self.entries.append(entry)
            if universes.split_group(entry) is None:
                request_names([entry])
            self._show_entries()
            self.entry_list.scrollToBottom()

    def remove_entry(self, row: int):
        if 0 <= row < len(self.entries):
            del self.entries[row]
            self._show_entries()
            if not self.entries:
                self.add_entry.setFocus()

    def browse(self, initial: str = ""):
        """The dialog with what is listed ticked; a half-typed entry is what it searches for."""
        def done(entries: list[str]):
            self.entries = [e for e in self.entries if isinstance(e, Named)] + list(dict.fromkeys(entries))
            self.add_entry.clear()
            self.entry_problem.say("")
            request_names(e for e in entries if universes.split_group(e) is None)
            self._show_entries()

        self.completer.dialog = symbol_dialog.open_symbol_dialog(
            self.search, self.add_entry, None, initial or self.add_entry.text().strip(), True,
            chosen=[e for e in self.entries if isinstance(e, str)], on_done=done, groups=True)
        return self.completer.dialog

    def show_symbols(self, name: str, symbols: list[str]):
        """Another page's symbols as the only place to look, under its name for them (the Heat map, #439)."""
        self._abandon()
        self.entries = [Named(name, tuple(dict.fromkeys(symbols)))]
        self._show_entries()
        self.status.emit(f"{name}: {_count(len(self.entries[0].symbols))} to look at. Run screen starts")

    # -- what must be true ----------------------------------------------------------------------------
    def set_conditions(self, filters: list[str]):
        for row in list(self.conditions):
            self._drop(row)
        for text in filters:
            self.add_condition(text)
        self.new_condition.clear()
        self.condition_problem.say("")

    def add_condition(self, text: str):
        row = ConditionRow(self.themes, text)
        row.removed.connect(lambda: self._remove_row(row))
        self.conditions.append(row)
        self.rows.addWidget(row)
        self._tab_order()
        QTimer.singleShot(0, lambda: self.side.ensureWidgetVisible(self.new_condition))

    def _drop(self, row: ConditionRow):
        self.conditions.remove(row)
        self.rows.removeWidget(row)
        row.hide()
        row.deleteLater()

    def _remove_row(self, row: ConditionRow):
        at = self.conditions.index(row)
        self._drop(row)
        (self.conditions[min(at, len(self.conditions) - 1)].cross if self.conditions else self.new_condition).setFocus()

    def _tab_order(self):
        """Down the column and across each row: rows made later would come last."""
        chain = [self.columns_btn, self.presets_btn, self.run_btn, self.entry_list, self.add_entry, self.browse_btn,
                 *(w for row in self.conditions for w in row.fields), self.new_condition, self.stop_btn, self.table]
        for a, b in zip(chain, chain[1:]):
            QWidget.setTabOrder(a, b)

    # -- the columns ----------------------------------------------------------------------------------
    def _fill_columns(self):
        menu = self.columns_btn.menu()
        menu.clear()
        group = ""
        for key, c in sf.COLUMNS.items():
            if c.group != group:
                group = c.group
                menu.addSection(group)
            act = menu.addAction(c.label + (" (stocks only)" if c.stocks else ""))
            act.setCheckable(True)
            fixed = key in ALWAYS or key in self.asked
            act.setChecked(fixed or key in self.extras)
            act.setEnabled(not fixed)
            act.toggled.connect(lambda on, key=key: self.set_column(key, on))

    def set_column(self, key: str, on: bool):
        self.extras = [k for k in sf.COLUMNS if (k in self.extras or k == key) and (on or k != key)]
        self._show_table()
        if on and self.found is not None and (key not in self.found or key == "market_cap" and self.found[key].isna().all()):
            self.status.emit(f"{sf.COLUMNS[key].label} is loaded with the next run")

    def _show_table(self):
        if self.found is None:
            self.model.set_frame(pd.DataFrame())
            return
        keys = [k for k in dict.fromkeys([*ALWAYS, *self.asked, *self.extras]) if k in self.found]
        head = self.table.horizontalHeader()
        by = head.sortIndicatorSection()
        self.model.set_frame(self.found[keys])
        for i in range(1, len(keys)):
            head.setSectionResizeMode(i, QHeaderView.ResizeMode.ResizeToContents)
        if self.found.shape[0] and 0 < by < len(keys):  # the arrow in the header stays true
            self.model.sort(by, head.sortIndicatorOrder())
        self._fit()

    # -- the run --------------------------------------------------------------------------------------
    def _filters(self) -> list[str] | None:
        """The conditions as filters; None when one is broken, which is then said at its row."""
        if not self.new_condition.submit():
            self.new_condition.setFocus()
            self.side.ensureWidgetVisible(self.condition_problem)
            return None
        filters, broken = [], None
        for row in self.conditions:
            try:
                filters.append(row.filter())
            except ValueError:
                broken = broken or row
        if broken:
            broken.focus_problem()
            self.side.ensureWidgetVisible(broken)
            return None
        return filters

    def run(self):
        if self._run is not None:
            return
        wrong = ""
        if typed := self.add_entry.text().strip():
            wrong = f"‘{typed}’ is not in the list yet: press Enter to add it, or empty the field"
        elif not self.entries:
            wrong = "Add an index, a watchlist or a symbol to look at"
        self.entry_problem.say(wrong)
        filters = self._filters()
        if wrong:
            self.add_entry.setFocus()
            self.side.ensureWidgetVisible(self.entry_problem)
        if wrong or filters is None:
            return
        entries, lists, universe = self._flat(self.entries), dict(self.lists()), self._universe()
        self.asked = list(dict.fromkeys(k for f in filters for k in sf.columns_in(f)))
        wanted = {*self.asked, *self.extras}
        caps = "market_cap" in wanted
        company = any(sf.COLUMNS[k].stocks for k in wanted) or None
        start = pd.Timestamp.now(tz="UTC") - pd.Timedelta(days=HISTORY_DAYS)
        stop = self._run = threading.Event()
        self.found = None
        self._show_table()
        self.results.empty.set_message("Screening", "The matches appear here when the run ends or is stopped.")
        self.summary.hide()
        self.notice.say("")
        self.run_label.setText("Looking up the symbols")
        self.progress.setRange(0, 0)
        self.run_bar.show()
        self.stop_btn.setEnabled(True)
        if self.run_btn.hasFocus():
            self.stop_btn.setFocus()
        self.run_btn.setEnabled(False)
        engine, members, progress = self.engine, self.members, self._progress

        def work() -> _Outcome:
            symbols, old = universes.expand_groups(entries, lists, members)
            values, complete = screener.market_caps(symbols) if caps and not stop.is_set() else ({}, True)
            progress.emit(stop, 0, len(symbols))
            skipped: list[str] = []
            table = screener.run_screen(symbols, lambda s: engine.get_ohlc(s, "1d", start=start), filters, market_cap=values.get,
                                        fundamentals=company, progress=lambda done, total: progress.emit(stop, done, total),
                                        cancel=stop.is_set, skipped=skipped)
            return _Outcome(table, len(symbols), old, skipped, complete)

        run_async(work, lambda o: self._done(stop, universe, o), lambda err: self._failed(stop, err))

    def _on_progress(self, run: object, done: int, total: int):
        if run is self._run:
            self.progress.setRange(0, max(total, 1))
            self.progress.setValue(done)
            self.run_label.setText(f"{done:,} of {total:,}")

    def stop(self):
        """Keep what was found. While the symbols are still being looked up there is nothing to keep or to wait for."""
        if self._run is None:
            return
        if self.progress.maximum() == 0:
            self._abandon()
            self.results.empty.set_message("Stopped", "No symbol was screened yet.")
        else:
            self._run.set()
            self.stop_btn.setEnabled(False)

    def _abandon(self):
        """End the run under way and forget what it finds."""
        if self._run is not None:
            self._run.set()
            self._end()
            self.results.empty.set_message("Nothing screened yet", "Run screen starts.")

    def _end(self):
        self._run = None
        focus = self.stop_btn.hasFocus() or self.run_bar.isAncestorOf(self.focusWidget() or self)
        self.run_bar.hide()
        self.run_btn.setEnabled(True)
        if focus:
            self.run_btn.setFocus()

    def _failed(self, run, err: str):
        if run is not self._run:
            return
        self._end()
        self.results.empty.set_message("The screen failed", err)
        self.status.emit(f"screener failed: {err}")

    def _done(self, run, universe: tuple, o: _Outcome):
        if run is not self._run:
            return  # stopped before it started, or replaced by another page's symbols
        done = self.progress.value()
        stopped = run.is_set() and done < o.total
        self._end()
        self.found = o.table
        self._counted = (universe, o.total)
        self._show_entries()
        n, gone = len(o.table), len(o.skipped)
        text = f"Stopped after {done:,} of {o.total:,} · {n:,} match" if stopped else f"{n:,} of {_count(o.total)} match"
        self.summary.setText(text + (f" · {gone:,} without data" if gone else ""))
        self.summary.setToolTip(tooltip("Without data: " + ", ".join(o.skipped[:60]) + (" …" if gone > 60 else "")) if gone else "")
        self.summary.show()
        notes = []
        if o.old:
            names = ", ".join(symbol_dialog.entry_text(f"index:{k}", {})[0] for k in o.old)
            notes.append(f"{names}: the current list of members could not be loaded, so an older or short built-in one was used. "
                         "The result may be incomplete.")
        if not o.caps:
            notes.append("Not every market cap could be loaded. A condition on it leaves those companies out.")
        self.notice.say(" ".join(notes))
        if gone and gone == (done if stopped else o.total):
            self.results.empty.set_message("No data", "None of the symbols could be loaded. Check the connection and the symbols.")
        elif stopped:
            self.results.empty.set_message("No match so far", "The run was stopped before every symbol was looked at.")
        else:
            self.results.empty.set_message("No symbol matches", "Loosen a condition, or add more places to look.")
        self._show_table()
        self.status.emit(f"screener: {text}")
