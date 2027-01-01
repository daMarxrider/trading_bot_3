# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Shared GUI building blocks: background workers, pandas table model, cards."""

from __future__ import annotations

import re
import traceback
from dataclasses import dataclass
from html import escape
from typing import Callable

import numpy as np
import pandas as pd
from PyQt6.QtCore import (
    QAbstractTableModel,
    QDate,
    QEvent,
    QModelIndex,
    QObject,
    QPoint,
    QRect,
    QRunnable,
    QSize,
    Qt,
    QThreadPool,
    QTimer,
    pyqtSignal,
)
from PyQt6.QtGui import QColor, QIcon, QStandardItem, QStandardItemModel
from PyQt6.QtWidgets import (
    QCalendarWidget,
    QCompleter,
    QDateEdit,
    QFrame,
    QHBoxLayout,
    QLabel,
    QLayout,
    QLineEdit,
    QPushButton,
    QScrollArea,
    QSplitter,
    QSplitterHandle,
    QStackedWidget,
    QStyledItemDelegate,
    QToolButton,
    QVBoxLayout,
    QWidget,
)

from tradebot.core.models import canonical_symbol, split_pair
from tradebot.gui.icons import icon, pixmap
from tradebot.gui.plot_menus import install as install_lazy_plot_menus
from tradebot.gui.symbol_cell import SymbolDelegate
from tradebot.gui.theme import figures_font
from tradebot.names import NAMES
from tradebot.symbols import SymbolMatch, SymbolSearch, rank, share_class
from tradebot.universes import split_group

install_lazy_plot_menus()  # every page with a plot imports this module first (#354)


class _Signals(QObject):
    done = pyqtSignal(object)
    failed = pyqtSignal(str)


class _Task(QRunnable):
    def __init__(self, fn, signals):
        super().__init__()
        self.fn, self.signals = fn, signals

    def run(self):
        try:
            result = self.fn()
        except Exception as exc:  # surfaced in the UI, never crashes the app
            traceback.print_exc()
            self.signals.failed.emit(f"{type(exc).__name__}: {exc}")
        else:
            self.signals.done.emit(result)


_alive: set[_Signals] = set()


def run_async(fn: Callable[[], object], on_done: Callable[[object], None], on_error: Callable[[str], None] | None = None):
    """Run ``fn`` on the global thread pool; callbacks are delivered on the GUI thread."""
    signals = _Signals()
    _alive.add(signals)
    signals.done.connect(on_done)
    signals.done.connect(lambda _: _alive.discard(signals))
    signals.failed.connect(lambda _: _alive.discard(signals))
    if on_error:
        signals.failed.connect(on_error)
    QThreadPool.globalInstance().start(_Task(fn, signals))


def last_and_change(df) -> tuple[float, float | None] | None:
    """``(last close, change from the close before)`` of daily candles; None when there are none."""
    if df is None or df.empty:
        return None
    close = df["close"]
    change = float(close.iloc[-1] / close.iloc[-2] - 1) if len(close) > 1 and close.iloc[-2] else None
    return float(close.iloc[-1]), change


def up_down_mark(value: float) -> str:
    """A triangle for a signed number: up for gains, down for losses, so colour is never the only cue (#191)."""
    return "▲" if value > 0 else "▼"


def change_parts(change: float) -> tuple[str, str]:
    """``("▲", "+2.41%")`` of a fraction. One that shows as 0.00% has no triangle and no sign: an unchanged price is
    neither up nor down."""
    pct = round(change * 100, 2)
    return (up_down_mark(pct), f"{pct:+.2f}%") if pct else ("", "0.00%")


def change_colour(change: float, t) -> str:
    """The colour that goes with :func:`change_parts`: muted when the price is unchanged."""
    pct = round(change * 100, 2)
    return t.up if pct > 0 else t.down if pct < 0 else t.muted


def signed_html(value: float, t, suffix: str = "", decimals: int = 2) -> str:
    """``▲ +1,234.56`` (and ``suffix``) as rich text in the up or down colour; plain when 0."""
    colour = t.up if value > 0 else t.down if value < 0 else t.text
    mark = f"{up_down_mark(value)} " if value else ""
    return f"<span style='color:{colour}'>{mark}{value:+,.{decimals}f}{suffix}</span>"


#: the roles :class:`DataFrameModel` answers; a paint asks every cell for more (decoration,
#: background, check state), and those return at once
_MODEL_ROLES = frozenset(int(r) for r in (
    Qt.ItemDataRole.DisplayRole, Qt.ItemDataRole.ForegroundRole, Qt.ItemDataRole.TextAlignmentRole,
    Qt.ItemDataRole.FontRole, Qt.ItemDataRole.UserRole, Qt.ItemDataRole.ToolTipRole))


class DataFrameModel(QAbstractTableModel):
    """Read-only, sortable view of a DataFrame with per-column formatters.

    ``row_tips(row)`` gives a tooltip for every cell of a row, ``header_tips(column)`` one for a column's
    header; either may return None (#70)."""

    def __init__(self, df: pd.DataFrame | None = None, formats: dict[str, Callable] | None = None,
                 colors: Callable[[str, object], QColor | None] | None = None,
                 row_tips: Callable[[pd.Series], str | None] | None = None,
                 header_tips: Callable[[str], str | None] | None = None):
        super().__init__()
        self.formats, self.colors = formats or {}, colors
        self.row_tips, self.header_tips = row_tips, header_tips
        self.df = df if df is not None else pd.DataFrame()

    @property
    def df(self) -> pd.DataFrame:
        return self._df

    @df.setter
    def df(self, df: pd.DataFrame):
        """The frame, and its cells as plain Python lists: a paint asks for every visible cell a few
        times, and a pandas lookup per call made a 40-row table cost ~20 ms a frame."""
        self._df = df
        self._columns = [df[c].tolist() for c in df.columns] if len(df.columns) and df.columns.is_unique \
            else [df.iloc[:, i].tolist() for i in range(len(df.columns))]
        self._names = list(df.columns)
        self._text: dict[tuple[int, int], str] = {}

    def set_frame(self, df: pd.DataFrame):
        self.beginResetModel()
        self.df = df.reset_index(drop=True)
        self.endResetModel()

    def rowCount(self, parent=QModelIndex()):
        return len(self.df)

    def columnCount(self, parent=QModelIndex()):
        return len(self.df.columns)

    def data(self, index, role=Qt.ItemDataRole.DisplayRole):
        if role not in _MODEL_ROLES:
            return None
        r, c = index.row(), index.column()
        col = self._names[c]
        value = self._columns[c][r]
        if role == Qt.ItemDataRole.DisplayRole:
            text = self._text.get((r, c))
            if text is None:
                text = self._text[r, c] = self._display(col, value)
            return text
        if role == Qt.ItemDataRole.ForegroundRole and self.colors:
            return self.colors(col, value)
        if role == Qt.ItemDataRole.TextAlignmentRole and not isinstance(value, str):
            return int(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        if role == Qt.ItemDataRole.FontRole and not isinstance(value, str):
            return figures_font()  # None: the table's own
        if role == Qt.ItemDataRole.UserRole:
            return value
        if role == Qt.ItemDataRole.ToolTipRole and self.row_tips:
            return self.row_tips(self.df.iloc[index.row()]) or None
        return None

    def _display(self, col, value) -> str:
        if value is None or (isinstance(value, float) and np.isnan(value)):
            return "–"
        fmt = self.formats.get(col)
        text = fmt(value) if fmt else (f"{value:,.4g}" if isinstance(value, (float, np.floating)) else str(value))
        if col in getattr(self.colors, "marked", ()) and isinstance(value, (int, float, np.number)) and value != 0:
            text = f"{up_down_mark(value)} {text}"  # colour never carries up/down alone (#191)
        return text

    def headerData(self, section, orientation, role=Qt.ItemDataRole.DisplayRole):
        if orientation != Qt.Orientation.Horizontal:
            return None
        if role == Qt.ItemDataRole.DisplayRole:
            return str(self.df.columns[section]).replace("_", " ")
        if role == Qt.ItemDataRole.ToolTipRole and self.header_tips:
            return self.header_tips(str(self.df.columns[section])) or None
        return None

    def sort(self, column, order=Qt.SortOrder.AscendingOrder):
        if self.df.empty:
            return
        self.beginResetModel()
        col = self.df.columns[column]
        self.df = self.df.sort_values(col, ascending=order == Qt.SortOrder.AscendingOrder, na_position="last",
                                      ignore_index=True)
        self.endResetModel()


class _PaneHandle(QSplitterHandle):
    def __init__(self, orientation, splitter):
        super().__init__(orientation, splitter)
        self.setToolTip("Drag to resize · double-click to reset")

    def mouseDoubleClickEvent(self, event):
        self.splitter().reset()


class Panes(QSplitter):
    """Panes with draggable dividers between them (#95), remembered under ``key`` in ``settings``.

    :meth:`add` takes a widget with a stretch (its share of the default sizes). With ``scroll``, the widget
    sits in a scroll area, so a tall card can be made smaller than its content instead of pushing its
    neighbours to nothing; the scroll area is shown and hidden together with the widget. Double-clicking a
    divider goes back to the default sizes.
    """

    def __init__(self, orientation: Qt.Orientation, key: str | None = None, settings=None, touch: bool = False):
        super().__init__(orientation)
        self.key, self.settings = key, settings
        self.setChildrenCollapsible(False)
        self.setHandleWidth(14 if touch else 8)  # finger-sized in touch mode
        self._stretch: list[float] = []
        self._fixed: list[int | None] = []
        self._wrapped: dict[QWidget, QScrollArea] = {}
        self._placed = False
        self.splitterMoved.connect(self._save)

    def createHandle(self):
        return _PaneHandle(self.orientation(), self)

    def add(self, widget: QWidget, stretch: float = 1, scroll: bool = False, size: int | None = None) -> QWidget:
        """Add a pane; ``size`` gives it a fixed default size in pixels instead of a share by ``stretch``."""
        pane = widget
        if scroll:
            # hidden on purpose (a parentless widget that was never shown also counts as hidden)
            hidden = widget.isHidden() and widget.testAttribute(Qt.WidgetAttribute.WA_WState_ExplicitShowHide)
            pane = QScrollArea(objectName="Pane")
            pane.setWidget(widget)  # shows the widget
            widget.setAutoFillBackground(False)  # the card draws its own background (setWidget turned this on)
            pane.setWidgetResizable(True)
            pane.setFrameShape(QFrame.Shape.NoFrame)
            widget.setVisible(not hidden)
            pane.setVisible(not hidden)
            self._wrapped[widget] = pane
            widget.installEventFilter(self)
        self.addWidget(pane)
        self._stretch.append(stretch)
        self._fixed.append(size)
        self.setStretchFactor(self.count() - 1, int(stretch * 10))
        return pane

    def eventFilter(self, obj, event):
        pane = self._wrapped.get(obj)
        if pane is not None and event.type() in (QEvent.Type.ShowToParent, QEvent.Type.HideToParent):
            pane.setVisible(event.type() == QEvent.Type.ShowToParent)
        return super().eventFilter(obj, event)

    def default_sizes(self) -> list[int]:
        total = sum(self.sizes()) or 1000
        rest = max(0, total - sum(f for f in self._fixed if f))
        weight = sum(w for w, f in zip(self._stretch, self._fixed) if not f) or 1
        return [f if f else max(1, int(rest * w / weight)) for w, f in zip(self._stretch, self._fixed)]

    def reset(self):
        """Back to the default sizes (and forget the saved ones)."""
        self.setSizes(self.default_sizes())
        if self.settings and self.key:
            self.settings.set(self.key, None)

    def showEvent(self, event):
        super().showEvent(event)
        if not self._placed:  # sizes need the real total, which exists once shown
            self._placed = True
            saved = self.settings.get(self.key) if self.settings and self.key else None
            ok = isinstance(saved, list) and len(saved) == self.count() and all(isinstance(v, int) for v in saved)
            self.setSizes(saved if ok else self.default_sizes())

    def _save(self, *_):
        if not (self.settings and self.key):
            return
        old = self.settings.get(self.key) or []
        sizes = self.sizes()
        # a hidden pane reports 0: keep its last size, so it comes back as it was
        merged = [s if s > 0 or i >= len(old) else old[i] for i, s in enumerate(sizes)]
        self.settings.set(self.key, merged)


def card(*widgets, layout_cls=QVBoxLayout) -> QFrame:
    frame = QFrame()
    frame.setObjectName("Card")
    lay = layout_cls(frame)
    lay.setContentsMargins(14, 12, 14, 12)
    for w in widgets:
        lay.addWidget(w)
    return frame


class Kpi(QFrame):
    """Label + value cell of a :func:`kpi_strip`: dense and flat, not a card of its own (#191)."""

    def __init__(self, label: str, note: str | None = None):
        super().__init__()
        self.setObjectName("Stat")
        lay = QVBoxLayout(self)
        lay.setContentsMargins(14, 8, 14, 8)
        lay.setSpacing(1)
        self.label = QLabel(label)
        self.label.setObjectName("KpiLabel")
        self.value = QLabel("–")
        self.value.setObjectName("KpiValue")
        lay.addWidget(self.label)
        lay.addWidget(self.value)
        self.note = None  #: optional small line under the value: what the figure is, or its change
        if note is not None:
            self.note = QLabel(note, objectName="KpiNote")
            lay.addWidget(self.note)

    def set(self, text: str, note: str | None = None):
        self.value.setText(text)
        if note is not None and self.note is not None:
            self.note.setText(note)


def kpi_strip(kpis) -> QFrame:
    """The given :class:`Kpi` cells in one bordered row with hairline dividers (the mockups' stat strip)."""
    strip = QFrame(objectName="Strip")
    row = QHBoxLayout(strip)
    row.setContentsMargins(0, 0, 0, 0)
    row.setSpacing(0)
    cells = list(kpis)
    for i, cell in enumerate(cells):
        cell.setProperty("last", i == len(cells) - 1)
        row.addWidget(cell, 1)
    return strip


class FlowLayout(QLayout):
    """Lays items out left to right and wraps to a new row when the width runs out (Qt's flow layout).

    With ``last_right``, the last item sits flush with the right edge of its row (e.g. a toolbar's tools).
    """

    def __init__(self, parent=None, spacing: int = 6, last_right: bool = False):
        super().__init__(parent)
        self.last_right = last_right
        self._items: list = []
        self.setSpacing(spacing)
        self.setContentsMargins(0, 0, 0, 0)

    def addItem(self, item):  # noqa: N802 (Qt API)
        self._items.append(item)

    def count(self):
        return len(self._items)

    def itemAt(self, index):  # noqa: N802
        return self._items[index] if 0 <= index < len(self._items) else None

    def takeAt(self, index):  # noqa: N802
        return self._items.pop(index) if 0 <= index < len(self._items) else None

    def expandingDirections(self):  # noqa: N802
        return Qt.Orientation(0)

    def hasHeightForWidth(self):  # noqa: N802
        return True

    def heightForWidth(self, width):  # noqa: N802
        return self._arrange(QRect(0, 0, width, 0), move=False)

    def setGeometry(self, rect):  # noqa: N802
        super().setGeometry(rect)
        self._arrange(rect, move=True)

    def sizeHint(self):  # noqa: N802
        return self.minimumSize()

    def minimumSize(self):  # noqa: N802
        size = QSize()
        for item in self._items:
            size = size.expandedTo(item.minimumSize())
        return size

    def _arrange(self, rect, move: bool) -> int:
        x, y, row_height, gap = rect.x(), rect.y(), 0, self.spacing()
        for n, item in enumerate(self._items):
            if item.isEmpty():  # a hidden one leaves no gap
                continue
            hint = item.sizeHint()
            if x > rect.x() and x + hint.width() > rect.right() + 1:  # doesn't fit: next row
                x, y, row_height = rect.x(), y + row_height + gap, 0
            if move:
                left = x
                if self.last_right and n == len(self._items) - 1:
                    left = max(x, rect.right() + 1 - hint.width())
                item.setGeometry(QRect(QPoint(left, y), hint))
            x += hint.width() + gap
            row_height = max(row_height, hint.height())
        return y + row_height - rect.y()


def flow_row(pairs) -> QWidget:
    """Label/field pairs in a row that wraps when the window is narrow; a label stays with its field."""
    row = QWidget()
    flow = FlowLayout(row, spacing=12)
    for label, field in pairs:
        pair = QWidget()
        lay = QHBoxLayout(pair)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.addWidget(QLabel(label))
        lay.addWidget(field)
        flow.addWidget(pair)
    return row


def toolbar_group(*widgets) -> QWidget:
    """Widgets in one row that a :class:`FlowLayout` moves as a unit."""
    group = QWidget()
    lay = QHBoxLayout(group)
    lay.setContentsMargins(0, 0, 0, 0)
    for w in widgets:
        lay.addWidget(w)
    return group


class _Calendar(QCalendarWidget):
    def __init__(self, parent=None):
        super().__init__(parent)
        # Qt's month arrows are fixed dark icons, invisible on dark themes; text follows the theme colour
        for name, arrow in (("qt_calendar_prevmonth", "‹"), ("qt_calendar_nextmonth", "›")):
            button = self.findChild(QToolButton, name)
            if button is not None:
                button.setIcon(QIcon())
                button.setText(arrow)

    def showEvent(self, event):
        super().showEvent(event)
        if self.selectedDate() == self.minimumDate():  # unset field: open on this month, not 1970
            today = QDate.currentDate()
            self.setCurrentPage(today.year(), today.month())


class _DateEdit(QDateEdit):
    """A date field whose calendar popup is built on the first interaction with it (any click
    or key press in the field, not only one that opens the popup) or a call of
    :meth:`calendarWidget`: a calendar is ~56 hidden widgets, and every theme switch restyles
    each of them (#354)."""

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self._has_calendar = False

    def _ensure_calendar(self) -> None:
        if not self._has_calendar:
            self._has_calendar = True
            # the edit doesn't take ownership: the calendar is parented to it
            self.setCalendarWidget(_Calendar(self))

    def calendarWidget(self) -> QCalendarWidget:
        self._ensure_calendar()
        return super().calendarWidget()

    def mousePressEvent(self, event):
        self._ensure_calendar()  # before Qt opens the popup with a plain calendar of its own
        super().mousePressEvent(event)

    def keyPressEvent(self, event):
        self._ensure_calendar()  # F4 / Alt+Down open the popup too
        super().keyPressEvent(event)


class DateRange(QWidget):
    """Optional From/To dates as an alternative to a candle count.

    An unset field shows "auto": no From means "use the candle count", no To means "up to now".
    """

    def __init__(self, parent=None):
        super().__init__(parent)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        self.start = self._edit("from: auto", "First day (overrides the candle count)")
        self.end = self._edit("to: now", "Last day, inclusive")
        clear = QToolButton(text="✕", toolTip="Clear the dates and use the candle count")
        clear.clicked.connect(self.clear)
        for w in (self.start, self.end, clear):
            lay.addWidget(w)

    @staticmethod
    def _edit(unset_text: str, tip: str) -> QDateEdit:
        edit = _DateEdit(calendarPopup=True, displayFormat="yyyy-MM-dd", toolTip=tip)
        edit.setMinimumWidth(96)  # not the font-dependent size hint: a wide font must not widen the side panels
        edit.setMinimumDate(QDate(1970, 1, 1))
        edit.setSpecialValueText(unset_text)  # shown while the date sits at the minimum, i.e. unset
        edit.setDate(edit.minimumDate())
        return edit

    def clear(self):
        for edit in (self.start, self.end):
            edit.setDate(edit.minimumDate())

    def range(self) -> tuple[pd.Timestamp | None, pd.Timestamp | None]:
        """``(start, end)`` for ``MarketDataEngine.get_ohlc``; ``end`` is exclusive, so the To day is included."""
        def day(edit):
            d = edit.date()
            return None if d == edit.minimumDate() else pd.Timestamp(d.year(), d.month(), d.day(), tz="UTC")

        start, end = day(self.start), day(self.end)
        return start, end + pd.Timedelta(days=1) if end is not None else None


#: what separates the entries of a field for several symbols; a pasted list may have line breaks
ENTRY_SEPARATORS = re.compile(r"[,\r\n\u2028\u2029]")


def split_entries(text: str) -> list[str]:
    """The entries of a comma- or line-separated list, each once. Spaces separate too, except in a ratio
    (``BTC/USDT / ETH/USDT``) or the name of an index or watchlist."""
    out: dict[str, None] = {}
    for part in (p.strip() for p in ENTRY_SEPARATORS.split(text)):
        if split_pair(part) or split_group(part):
            out[canonical_symbol(part) if split_group(part) is None else part] = None
        else:
            out.update(dict.fromkeys(part.split()))
    return list(out)


def entry_key(entry: str) -> str:
    """What makes two entries the same one: a symbol however it is capitalised, a watchlist by its exact name."""
    return entry if split_group(entry) else entry.upper()


class _FieldCompleter(QObject):
    """The popup of suggestions under a field whose text holds several entries; the subclass's ``_chosen`` puts a
    pick into the text. Qt's own completer would replace all of it."""

    TEXT_ROLE = Qt.ItemDataRole.UserRole + 1  #: the first line of a row
    NAME_ROLE = Qt.ItemDataRole.UserRole + 2  #: the muted line under it
    ENTRY_ROLE = Qt.ItemDataRole.UserRole + 4  #: what a pick is

    def __init__(self, edit: QLineEdit, width: int):
        super().__init__(edit)
        self.edit = edit
        self.model = QStandardItemModel(self)
        self.completer = QCompleter(self.model, self)
        # the rows are filtered and ranked already, so show them as they are
        self.completer.setCompletionMode(QCompleter.CompletionMode.UnfilteredPopupCompletion)
        self.completer.setCompletionRole(self.ENTRY_ROLE)
        self.popup = self.completer.popup()
        self.popup.setObjectName("SymbolPopup")
        self.popup.setMinimumWidth(width)
        self.completer.activated[str].connect(self._chosen)

    def _attach(self):
        self.completer.setWidget(self.edit)  # not setCompleter: that would replace the whole text on a choice
        self.popup.installEventFilter(self)

    def _picked_with_enter(self, obj, event) -> bool:
        """Enter on a highlighted row is that pick and nothing else: Qt would also report Enter in the field, which
        still holds the half-typed text."""
        if obj is not self.popup or event.type() != QEvent.Type.KeyPress \
                or event.key() not in (Qt.Key.Key_Return, Qt.Key.Key_Enter):
            return False
        index = self.popup.currentIndex()
        if not self.popup.isVisible() or not index.isValid():
            return False
        self.popup.hide()
        self._chosen(str(index.data(self.ENTRY_ROLE)))
        return True


class SymbolCompleter(_FieldCompleter):
    """Autocompletion for a symbol field: local matches while typing, network matches after a pause.

    The popup lists ``symbol — name · exchange · type``; choosing a row inserts the plain
    symbol and emits :attr:`chosen`. With ``multi`` the field holds comma-separated symbols: the one at the
    caret is searched for and replaced, and the dialog shows all of them ticked (#448); ``chosen`` then has the
    field's text when the pick came from the dialog. ``multi`` and ``ratios`` may be changed later.

    ``groups`` also offers whole indices and watchlists (``index:sp500``, ``list:Main``), ``ratios=False`` leaves
    ratios out. ``on_entry`` is for a field that adds to a list elsewhere: it gets each entry picked, entered or
    pasted, and the field is emptied. ``weights`` is for ``AAPL=40, MSFT=60``: a pick leaves the caret behind
    ``AAPL=``. The symbols ``first`` returns are offered before all others.
    """

    chosen = pyqtSignal(str)
    SYMBOL_ROLE = _FieldCompleter.TEXT_ROLE
    META_ROLE = Qt.ItemDataRole.UserRole + 3
    DEBOUNCE_MS = 250
    MIN_REMOTE_CHARS = 2

    def __init__(self, edit: QLineEdit, search: SymbolSearch, multi: bool = False, *, groups: bool = False,
                 ratios: bool = True, on_entry: Callable[[str], None] | None = None, weights: bool = False,
                 first: Callable[[], list[str]] = list):
        super().__init__(edit, 440)
        self.search, self.multi, self.groups, self.ratios = search, multi, groups, ratios
        self.on_entry, self.weights, self.first = on_entry, weights, first
        self._typed = False  # the entry at the caret was typed, and not finished with Enter or a pick
        self._separators = re.compile(r"[,;\r\n\u2028\u2029]") if weights else ENTRY_SEPARATORS
        self._inline = multi or on_entry is not None  # a pick replaces one entry of the text, or none
        if self._inline:
            self._attach()
        else:
            edit.setCompleter(self.completer)
        # after setCompleter, which resets the popup's delegate; ticker over name, exchange and type
        # at the right (#310)
        self.rows = SymbolDelegate(
            parent=self.popup, symbol_role=self.SYMBOL_ROLE, name_of=lambda i, _: i.data(self.NAME_ROLE) or "",
            meta_of=lambda i, _: i.data(self.META_ROLE) or "",
            plain_of=lambda i: split_group(i.data(self.ENTRY_ROLE) or "") is not None)
        self.popup.setItemDelegate(self.rows)
        self._timer = QTimer(self, singleShot=True, interval=self.DEBOUNCE_MS, timeout=self._search_remote)
        self._pending: str | None = None  # query of the network search whose results are still wanted
        edit.textEdited.connect(self._edited)
        edit.editingFinished.connect(self._cancel)  # Enter or leaving the field: no late popup
        edit.returnPressed.connect(self._entered)
        # the symbol dialog (#220): the search icon opens it; so does a click into a one-symbol field. Typing into
        # the field (reached with Tab) still completes inline. A multi field keeps its click for editing the list.
        self.dialog_action = edit.addAction(icon("search", "#8a877e", 16), QLineEdit.ActionPosition.LeadingPosition)
        self.dialog_action.setToolTip("Search all symbols… (Alt+Down)")
        self.dialog_action.triggered.connect(lambda: self.open_dialog())
        self.dialog = None
        edit.installEventFilter(self)

    def eventFilter(self, obj, event):
        if self._picked_with_enter(obj, event):
            return True
        if obj is self.edit and event.type() == QEvent.Type.KeyPress:
            from tradebot.gui.symbol_dialog import forward_key

            if forward_key(self.dialog, event):
                return True  # typed while the dialog opens: it gets the keys (#230)
            if event.key() == Qt.Key.Key_Down and event.modifiers() & Qt.KeyboardModifier.AltModifier:
                self.open_dialog()
                return True
        if (obj is self.edit and not self.multi and self.on_entry is None
                and event.type() == QEvent.Type.MouseButtonPress and event.button() == Qt.MouseButton.LeftButton
                and self.edit.isEnabled() and not self.edit.isReadOnly()):
            self.open_dialog()
            return True
        return super().eventFilter(obj, event)

    # -- the text's entries ------------------------------------------------------------------------------------
    def _parts(self) -> tuple[list[str], int]:
        """The text's entries as written, and which of them the caret is in."""
        text = self.edit.text()
        before = self._separators.findall(text[:self.edit.cursorPosition()])
        return [p.strip() for p in self._separators.split(text)], len(before)

    def _name(self, part: str) -> tuple[str, str]:
        """An entry's symbol, and with ``weights`` its ``=40`` (``=`` alone while the number is missing)."""
        if self.weights:
            head, eq, value = part.replace(":", "=").rpartition("=")
            if eq and re.fullmatch(r"[\d.\s]*%?\s*", value):  # not "GC=F"
                return head.strip(), f"={value.strip()}"
        return part, ""

    def _query(self) -> str:
        """What is searched for: the field's text, or the entry at the caret when there may be several."""
        if not self._inline:
            return self.edit.text()
        parts, at = self._parts()
        name, weight = self._name(parts[at])
        return "" if weight else name

    def _write(self, parts: list[str], at: int):
        """``parts`` as the field's text, the caret behind the one at ``at``."""
        self._typed = False
        self.edit.setText(", ".join(parts))
        self.edit.setCursorPosition(len(", ".join(parts[:at + 1])))

    def _known(self, text: str) -> bool:
        """Whether ``text`` is a whole symbol as it is written, as opposed to one being typed."""
        from tradebot.gui.symbol_dialog import context_for

        ctx = context_for(self.edit)
        return (split_pair(text) is not None or split_group(text) is not None or bool(NAMES.name(text))
                or text in self.search.local_symbols() or text in self.first() or (ctx is not None and text in ctx.recent()))

    # -- the dialog --------------------------------------------------------------------------------------------
    def open_dialog(self, initial: str = ""):
        """Show the symbol dialog; what it picks goes into the field. With ``multi`` it opens with the field's
        symbols ticked, and a half-typed one becomes its search text."""
        from tradebot.gui.symbol_dialog import open_symbol_dialog

        self._cancel()
        self.popup.hide()
        options = dict(groups=self.groups, ratios=self.ratios, first=self.first())
        if self.on_entry is not None:
            self.dialog = open_symbol_dialog(self.search, self.edit, None, initial or self.edit.text().strip(), True,
                                             on_done=self._add_entries, **options)
        elif not self.multi:
            self.dialog = open_symbol_dialog(self.search, self.edit, self._from_dialog, initial, **options)
        else:
            parts, at = self._parts()
            name, weight = self._name(parts[at])
            half = parts[at] if self._typed and name and not weight and not self._known(name) else ""
            chosen: dict[str, str] = {}  # entry -> as it is written in the field
            after = 0  # how many are in front of the half-typed one
            for i, part in enumerate(parts):
                if i == at:
                    after = len(chosen)
                if part and not (half and i == at):
                    name, weight = self._name(part)
                    if weight:
                        chosen[name] = f"{name}{weight}"
                    else:
                        chosen.update({e: e for e in split_entries(name)})
            self.dialog = open_symbol_dialog(
                self.search, self.edit, None, initial or half, True, chosen=list(chosen),
                on_done=lambda entries: self._selected(entries, chosen, half, after), **options)
        return self.dialog

    def _from_dialog(self, symbol: str):
        self.edit.setText(symbol)
        self.chosen.emit(symbol)

    def _add_entries(self, entries: list[str]):
        if entries:
            self.edit.clear()
        for entry in entries:
            self.on_entry(entry)

    def _selected(self, entries: list[str], before: dict[str, str], half: str, after: int):
        """The dialog's selection into the field. What is new takes the place of the half-typed entry, which was
        behind ``after`` others; that stays when nothing new was picked."""
        self.edit.setFocus()
        if entries == list(before):
            return
        kept = [before[e] for e in entries if e in before]
        new = [f"{e}=" if self.weights else e for e in entries if e not in before]
        if not new and half and kept:
            new = [half]
        at = sum(1 for e in list(before)[:after] if e in entries) if half else len(kept)
        parts = kept[:at] + new + kept[at:]
        self._write(parts, at if self.weights and new else len(parts) - 1)
        self.chosen.emit(self.edit.text())

    # -- completing --------------------------------------------------------------------------------------------
    def _edited(self, text: str):
        self._typed = True
        if self.on_entry is not None and self._separators.search(text):  # a comma typed, or a list pasted
            self._enter(self._parts()[0])
            return
        text = self._query()
        self._show(self.search.local(text))  # instant and offline
        if len(text.strip()) >= self.MIN_REMOTE_CHARS:
            self._timer.start()  # restarts while typing: one network search per pause
        else:
            self._timer.stop()

    def _entered(self):
        self._typed = False
        if self.on_entry is not None:
            self._enter([self.edit.text().strip()])

    def _enter(self, parts: list[str]):
        from tradebot.gui.symbol_dialog import named_group

        self._cancel()
        self.popup.hide()
        self.edit.clear()
        for part in dict.fromkeys(p for p in parts if p):
            self.on_entry((self.groups and named_group(part, self._lists())) or canonical_symbol(part))

    def _lists(self) -> dict[str, list[str]]:
        from tradebot.gui.symbol_dialog import context_for

        ctx = context_for(self.edit)
        return ctx.lists() if ctx is not None else {}

    def _search_remote(self):
        query = self._pending = self._query()
        run_async(lambda: self.search.search(query), lambda found: self._remote_done(query, found))

    def _remote_done(self, query: str, found):
        if query == self._pending == self._query():  # drop results for text already changed or done
            self._show(found)

    def _cancel(self):
        self._timer.stop()
        self._pending = None

    def _chosen(self, symbol: str):
        self._cancel()
        if self.on_entry is not None:
            self.edit.clear()
            self.on_entry(symbol)
            return
        if self.multi:
            parts, at = self._parts()
            listed = next((i for i, p in enumerate(parts) if i != at
                           and entry_key(self._name(p)[0]) == entry_key(symbol)), None)
            if listed is None:
                parts[at] = f"{symbol}{self._name(parts[at])[1] or '='}" if self.weights else symbol
                listed = at
            else:
                parts[at] = ""  # there already: only the half-typed one goes
            self._write([p for p in parts if p], sum(1 for p in parts[:listed] if p))
        else:
            self.edit.setText(symbol)  # this slot runs before QLineEdit's own one, so the field still holds the query
        self.chosen.emit(symbol)

    def _show(self, matches):
        from tradebot.gui.symbol_dialog import entry_text, with_groups

        matches = [m for m in matches if self.ratios or split_pair(m.symbol) is None]
        if self._inline:
            query, first = self._query(), {entry_key(s) for s in self.first()}
            if first:  # what the field is about leads, also when it is no local symbol
                own = [SymbolMatch(s, kind="watchlist") for s in self.first() if rank(query, SymbolMatch(s)) is not None]
                known = {entry_key(m.symbol): m for m in matches}
                matches = [known.pop(entry_key(m.symbol), m) for m in own] + [m for m in matches
                                                                             if entry_key(m.symbol) not in first]
            if self.groups:
                matches = with_groups(matches, query, self._lists())
        self.model.clear()
        for m in matches:
            group = split_group(m.symbol) is not None
            if not group:
                NAMES.learn(m.symbol, m.name)  # the rows of lists that show this symbol get its name too
            text = entry_text(m.symbol, self._lists())[0] if group else m.symbol
            item = QStandardItem(m.label)
            item.setData(m.symbol, self.ENTRY_ROLE)
            item.setData(text, self.SYMBOL_ROLE)
            item.setData(f"{m.name} · {m.via}" if m.name and m.via else m.name or m.via, self.NAME_ROLE)
            item.setData(" · ".join(p for p in (m.exchange, m.kind, share_class(m)) if p), self.META_ROLE)
            item.setToolTip(f"{text}: {m.name}" if group else m.label)
            self.model.appendRow(item)
        if matches:
            self.completer.complete()
        else:
            self.popup.hide()


@dataclass(frozen=True)
class Word:
    """A suggestion of a :class:`WordCompleter`."""

    text: str
    detail: str = ""  #: one muted line under it
    insert: str = ""  #: what a pick writes, when that is more than the word: ``fast=10``
    select: int = 0  #: how many characters at the end of ``insert`` are selected, to be typed over


class WordCompleter(_FieldCompleter):
    """Suggestions for the word at the caret of a plain text field (#448): parameters, rule blocks, tags.

    ``words`` returns what there is. ``chars`` is a character class: what a word is made of. Nothing is suggested
    where the text before the word matches ``not_after`` (behind ``fast=`` comes a number). ``once``: a word that is
    in the text already isn't offered again. With ``joint`` (what goes between two words) the field gets a button
    that lists every word and adds the pick at the end; without, a pick from that list replaces the text.
    Arrow down opens the list too, and so does a click into the empty field."""

    chosen = pyqtSignal(str)

    def __init__(self, edit: QLineEdit, words: Callable[[], list[Word]], chars: str = r"[\w.]", *,
                 not_after: str = "", once: bool = False, joint: str | None = None, button: bool = True):
        super().__init__(edit, 260)
        self.words, self.once, self.joint = words, once, joint
        self._word = re.compile(f"{chars}*")
        self._head = re.compile(f"{chars}*$")
        self._not_after = re.compile(f"(?:{not_after})$") if not_after else None
        self._adding = False  # the list shown is the whole one: a pick is added, not put in place of a word
        self._button = button
        self._attach()
        self._details = SymbolDelegate(parent=self.popup, symbol_role=self.TEXT_ROLE,
                                       name_of=lambda i, _: i.data(self.NAME_ROLE) or "", plain_of=lambda i: True)
        self._plain = QStyledItemDelegate(self.popup)
        edit.textEdited.connect(self._edited)
        edit.installEventFilter(self)
        if button:
            self.list_action = edit.addAction(icon("chev", "#8a877e", 16), QLineEdit.ActionPosition.TrailingPosition)
            self.list_action.setToolTip("Show all (arrow down)")
            self.list_action.triggered.connect(self.show_all)

    def eventFilter(self, obj, event):
        if self._picked_with_enter(obj, event):
            return True
        if obj is self.edit and event.type() == QEvent.Type.KeyPress and event.key() == Qt.Key.Key_Down \
                and not self.popup.isVisible():
            self.show_all()
            return True
        if obj is self.edit and event.type() == QEvent.Type.MouseButtonRelease and self._button \
                and event.button() == Qt.MouseButton.LeftButton and not self.edit.text():
            self.show_all()
        return super().eventFilter(obj, event)

    def _span(self) -> tuple[int, int]:
        """Where the word at the caret is, without the spaces around it."""
        text, caret = self.edit.text(), self.edit.cursorPosition()
        start = self._head.search(text[:caret]).start()
        end = self._word.match(text, caret).end()
        while start < end and text[start].isspace():
            start += 1
        while end > start and text[end - 1].isspace():
            end -= 1
        return start, end

    def _offers(self, start: int, end: int) -> list[Word]:
        words = self.words()
        if self.once:
            text = self.edit.text()
            used = {w.strip().lower() for w in self._word.findall(f"{text[:start]}\n{text[end:]}")}
            words = [w for w in words if w.text.lower() not in used]
        return words

    def _edited(self, _text: str):
        start, end = self._span()
        text = self.edit.text()
        word = text[start:end].lower()
        if not word or (self._not_after and self._not_after.search(text[:start])):
            self.popup.hide()
            return
        found = [w for w in self._offers(start, end) if word in w.text.lower()]
        if [w.text.lower() for w in found] == [word]:
            found = []  # written in full: nothing left to complete
        self._adding = False
        self._show(sorted(found, key=lambda w: not w.text.lower().startswith(word)))

    def show_all(self):
        """Every word; a pick is added behind the text, or replaces the one word the field takes."""
        self.edit.setFocus()
        self._adding = True
        end = len(self.edit.text())
        self._show(self._offers(end, end))

    def _show(self, words: list[Word]):
        self._shown = {w.text: w for w in words}
        self.model.clear()
        for w in words:
            item = QStandardItem(w.text)
            item.setData(w.text, self.TEXT_ROLE)
            item.setData(w.text, self.ENTRY_ROLE)
            item.setData(w.detail, self.NAME_ROLE)
            item.setToolTip(tooltip(w.detail))
            self.model.appendRow(item)
        self.popup.setItemDelegate(self._details if any(w.detail for w in words) else self._plain)
        if words:
            self.completer.complete()
        else:
            self.popup.hide()

    def _chosen(self, name: str):
        word = self._shown.get(name) or Word(name)
        text = self.edit.text()
        if not self._adding:
            start, end = self._span()
        elif self.joint is None:
            start, end = 0, len(text)
        else:
            text = text.rstrip(f"{self.joint} ")
            text += self.joint if text else ""
            start = end = len(text)
        insert, select = word.insert or word.text, word.select
        if insert != word.text and text[end:end + 1] in ("=", "("):  # its value or arguments are there already
            insert, select = word.text, 0
        self.edit.setText(text[:start] + insert + text[end:])
        caret = start + len(insert)
        self.edit.setCursorPosition(caret)
        if select:
            self.edit.setSelection(caret - select, select)
        self.chosen.emit(name)


def shortfall(df: pd.DataFrame, bars: int, start) -> str:
    """Status note when a candle-count request found less history than asked for."""
    return f" (only {len(df)} of {bars} candles available)" if start is None and len(df) < bars else ""


def epoch_seconds(index: pd.DatetimeIndex) -> np.ndarray:
    """Unix seconds for chart x-axes, independent of the index's datetime unit."""
    return index.as_unit("ns").asi8 / 1e9


def tooltip(text: str) -> str:
    """A tooltip as rich text, so Qt wraps a long explanation instead of showing one very wide line."""
    return f"<qt>{escape(text, quote=False)}</qt>" if text else ""


def pct(v) -> str:
    return "–" if v is None or (isinstance(v, float) and np.isnan(v)) else f"{v * 100:.2f}%"


class EmptyState(QWidget):
    """A quiet teaching message for a view with nothing in it yet: drawn icon, heading, one sentence (#191)."""

    def __init__(self, themes, icon: str, title: str, text: str):
        super().__init__()
        self.themes, self.glyph = themes, icon
        self.picture = QLabel(alignment=Qt.AlignmentFlag.AlignCenter)
        self.title = QLabel(title, objectName="EmptyTitle", alignment=Qt.AlignmentFlag.AlignCenter)
        self.text = QLabel(text, objectName="Muted", alignment=Qt.AlignmentFlag.AlignCenter, wordWrap=True)
        self.text.setMaximumWidth(360)
        lay = QVBoxLayout(self)
        lay.setSpacing(8)
        lay.addStretch(2)
        for w in (self.picture, self.title):
            lay.addWidget(w, 0, Qt.AlignmentFlag.AlignHCenter)
        # centred by stretches, not an alignment flag: an aligned word-wrapped label
        # gets the height of one or two lines and the rest of the sentence is cut off
        row = QHBoxLayout()
        row.addStretch(1)
        row.addWidget(self.text)
        row.addStretch(1)
        lay.addLayout(row)
        lay.addStretch(3)
        themes.changed.connect(self._recolour)
        self._recolour()

    def _recolour(self, _theme=None):
        self.picture.setPixmap(pixmap(self.glyph, self.themes.current.muted, 28))

    def set_message(self, title: str, text: str):
        self.title.setText(title)
        self.text.setText(text)


class TableWithEmpty(QStackedWidget):
    """A table that shows an :class:`EmptyState` while its model has no rows."""

    def __init__(self, table, model, themes, icon: str, title: str, text: str):
        super().__init__()
        self.table, self.model = table, model
        self.empty = EmptyState(themes, icon, title, text)
        self.addWidget(self.empty)
        self.addWidget(table)
        model.modelReset.connect(self.sync)
        self.sync()

    def sync(self):
        self.setCurrentWidget(self.table if self.model.rowCount() else self.empty)


class StateOverlay(QFrame):
    """A loading or error message laid over a view (the chart canvas), with an optional Retry (#191)."""

    def __init__(self, themes, parent):
        super().__init__(parent, objectName="StateOverlay")
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        self.state = EmptyState(themes, "refresh", "", "")
        self.retry = QPushButton("Retry", objectName="Primary")
        row = QHBoxLayout()
        row.addStretch()
        row.addWidget(self.retry)
        row.addStretch()
        lay = QVBoxLayout(self)
        lay.addWidget(self.state, 1)
        lay.addLayout(row)
        lay.addStretch(1)
        self._action = None
        self.retry.clicked.connect(lambda: self._action and self._action())
        self.hide()

    def show_loading(self, title: str, text: str = ""):
        self._show("refresh", title, text, None)

    def show_error(self, title: str, text: str, retry=None):
        self._show("alert", title, text, retry)

    def _show(self, glyph: str, title: str, text: str, retry):
        self.state.glyph = glyph
        self.state._recolour()
        self.state.set_message(title, text)
        self._action = retry
        self.retry.setVisible(retry is not None)
        self.setGeometry(self.parentWidget().rect())
        self.show()
        self.raise_()

    def clear(self):
        self.hide()
