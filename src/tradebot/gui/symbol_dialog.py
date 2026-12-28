# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The symbol dialog (#220): search every source, filter by category, see price and day change, divide two symbols.

Categories sit in a rail on the left (All, Stocks, Forex, Crypto, Indices, Futures, Bonds; ETFs and funds count as
stocks), followed by the user's lists (recent symbols and the watchlists). Results fill a sortable table. ``/`` or
the ÷ button on a row starts a ratio: the next pick is the divisor, and the dialog returns ``A:B``, the spread
symbol the data engine builds from both legs (#117).

It opens from a symbol field (:class:`~tradebot.gui.common.SymbolCompleter`) and by typing over the chart. What it
needs from the main window (prices, recent symbols, watchlists, theme) comes from a :class:`SymbolContext`, found
as the window's ``symbol_context``; without one it still searches, just without those extras.

For a field that takes several symbols (#448) every row has a box to tick, what is chosen stands as removable chips
under the search, and "Use N symbols" hands the whole selection over. A whole watchlist can be ticked at once, and
where the field takes them (``groups``) a whole index, as one entry each (:func:`~tradebot.universes.split_group`).
"""

from __future__ import annotations

import time
from dataclasses import dataclass, field
from typing import Callable

from PyQt6 import sip
from PyQt6.QtCore import QAbstractTableModel, QEvent, QModelIndex, QObject, QRectF, QSize, Qt, QTimer, pyqtSignal
from PyQt6.QtGui import QColor, QFont, QKeyEvent, QPainter, QPen
from PyQt6.QtWidgets import (
    QAbstractItemView,
    QApplication,
    QDialog,
    QFrame,
    QHBoxLayout,
    QHeaderView,
    QLabel,
    QLineEdit,
    QListWidget,
    QListWidgetItem,
    QPushButton,
    QScrollArea,
    QStackedWidget,
    QStyledItemDelegate,
    QTableView,
    QToolButton,
    QVBoxLayout,
    QWidget,
)

from tradebot.core.models import canonical_symbol, display_symbol, split_pair
from tradebot.gui.symbol_cell import ROW_HEIGHT, SymbolDelegate
from tradebot.names import NAMES
from tradebot.gui.common import FlowLayout, entry_key, last_and_change, run_async
from tradebot.gui.icons import icon, pixmap
from tradebot.gui.watchlists import fmt_price
from tradebot.symbols import (
    CATEGORIES,
    SymbolMatch,
    SymbolSearch,
    category,
    class_note,
    rank,
    score,
    share_class,
    sibling_of,
    symbol_name,
)
from tradebot.universes import INDICES, known_members, split_group

RECENT_KEY = "symbols.recent"
RECENT_MAX = 15
QUOTE_MAX_AGE = 60.0  #: seconds a price stays fresh
QUOTE_BARS = 5  #: daily candles per price: the last close and the one before, with room for holidays
BROWSE_MAX = 300  #: rows listed for a category before anything is typed
SEARCH_LIMIT = 200
DEBOUNCE_MS = 250

#: the Type column's text for a source kind
KIND_LABELS = {"stock": "Stock", "ETF": "ETF", "fund": "Fund", "index": "Index", "crypto": "Crypto", "forex": "FX",
               "future": "Future", "ratio": "Ratio", "list": "List"}
#: and for a symbol without a known kind (from a watchlist), by category; plain tickers could be stock or ETF
CATEGORY_LABELS = {"crypto": "Crypto", "forex": "FX", "futures": "Future", "indices": "Index", "bonds": "Yield"}

PLACEHOLDER = "Symbol or name, e.g. AAPL, bitcoin, EURUSD, BTCUSD/ETHUSD"
PLACEHOLDER_NO_RATIO = PLACEHOLDER.rpartition(",")[0]
HINTS = "↑↓ move    ↵ open    / divide by…    Tab category    Esc close"
HINTS_RATIO = "↑↓ move    ↵ open    ⌫ back to one symbol    Tab category    Esc close"
HINTS_MULTI = "↑↓ move    ↵ tick    / divide by…    Tab category    Ctrl+↵ use    Esc cancel"
HINTS_NO_RATIO = HINTS_MULTI.replace("/ divide by…    ", "")
CHIP_ROWS = 3  #: rows of chips before they scroll


def can_divide(numerator: str, divisor: str) -> bool:
    """Whether ``numerator:divisor`` is a spread the engine can load: any two different symbols (#219)."""
    return numerator != divisor and split_pair(f"{numerator}:{divisor}") is not None


def _compact(text: str) -> str:
    return text.strip().lower().replace("/", "").replace(" ", "")


# -- whole indices and watchlists as entries (#448) --------------------------------------------------------------
def _count(n: int, about: bool = False) -> str:
    return f"{'about ' if about else ''}{n} symbol{'' if n == 1 else 's'}"


def entry_text(entry: str, lists: dict[str, list[str]]) -> tuple[str, str]:
    """An entry of a list of symbols in words, and how much is in it: ``("DAX 40", "40 symbols")``, ``("Main", "14
    symbols")``, ``("AAPL", "")``. Never loads: an index not loaded yet has "about 500 symbols"."""
    group = split_group(entry)
    if group is None:
        return display_symbol(entry), ""
    kind, name = group
    if kind == "index":
        members, complete = known_members(name)
        return INDICES[name].name, _count(len(members) if complete else INDICES[name].size, not complete)
    return name, _count(len(set(lists[name]))) if name in lists else "no longer there"


def group_match(entry: str, lists: dict[str, list[str]]) -> SymbolMatch:
    """The row of a whole index or watchlist among the search results."""
    return SymbolMatch(entry, entry_text(entry, lists)[1], kind=split_group(entry)[0])


def _group_entries(lists: dict[str, list[str]], indices: bool = True) -> list[str]:
    return [*(f"index:{key}" for key in INDICES if indices), *(f"list:{name}" for name in lists)]


def named_group(text: str, lists: dict[str, list[str]]) -> str | None:
    """The index or watchlist that ``text`` is the name of, typed in full; an index also without its number
    ("dax", "s&p")."""
    typed = text.strip().lower()
    for entry in _group_entries(lists):
        name = entry_text(entry, lists)[0].lower()
        kind, key = split_group(entry)
        if typed == name or kind == "index" and typed in (key, name.rstrip("0123456789 ")):
            return entry
    return None


def with_groups(found: list[SymbolMatch], query: str, lists: dict[str, list[str]],
                indices: bool = True) -> list[SymbolMatch]:
    """``found`` and the whole indices and watchlists that match ``query``: an index whose name starts like it comes
    first, the others follow the symbols that start like it, so Enter on a ticker never takes a whole list."""
    q = query.strip().lower()
    first, later = [], []
    for entry in _group_entries(lists, indices) if q else ():
        kind, key = split_group(entry)
        name = entry_text(entry, lists)[0].lower()
        words = [name, *name.split(), *((key, INDICES[key].ticker.lower().lstrip("^")) if kind == "index" else ())]
        starts = any(w.startswith(q) for w in words)
        if starts and kind == "index" and len(q) > 1:
            first.append(group_match(entry, lists))
        elif starts or q in name:
            later.append(group_match(entry, lists))
    n = next((i for i, m in enumerate(found) if (s := score(query, m)) is None or s > 1), len(found))
    return [*first, *found[:n], *later, *found[n:]]


def _is_group(m: SymbolMatch) -> bool:
    return split_group(m.symbol) is not None


class QuoteBook(QObject):
    """Last price and day change per symbol, loaded in the background and kept for :data:`QUOTE_MAX_AGE`."""

    updated = pyqtSignal(str)

    def __init__(self, engine, parent=None):
        super().__init__(parent)
        self.engine = engine
        self.quotes: dict[str, tuple[float, float | None]] = {}
        self._fetched: dict[str, float] = {}
        self._loading: set[str] = set()

    def get(self, symbol: str) -> tuple[float, float | None] | None:
        return self.quotes.get(symbol)

    def loading(self, symbol: str) -> bool:
        """Asked for and not answered yet (and no older price to show meanwhile)."""
        return symbol in self._loading and symbol not in self.quotes

    def request(self, symbol: str):
        if self.engine is None or symbol in self._loading or time.time() - self._fetched.get(symbol, 0) < QUOTE_MAX_AGE:
            return
        from tradebot.data import MarketDataEngine

        engine = self.engine
        if isinstance(engine, MarketDataEngine):  # its memory cache would keep the day's first price all day
            engine = MarketDataEngine(engine.providers, cache=False, disk=engine.disk)
        self._loading.add(symbol)
        if symbol not in self.quotes:  # the disk cache first: a price right away, even offline
            run_async(lambda: engine.peek(symbol, "1d", bars=QUOTE_BARS), lambda df: self._got(symbol, df, False),
                      lambda err: None)
        run_async(lambda: engine.get_ohlc(symbol, "1d", bars=QUOTE_BARS), lambda df: self._got(symbol, df, True),
                  lambda err: self._failed(symbol))  # offline or unknown: no price, and no error

    def _failed(self, symbol: str):
        self._loading.discard(symbol)
        self._fetched[symbol] = time.time()  # not again right away
        self.updated.emit(symbol)  # "…" becomes "–"

    def _got(self, symbol: str, df, fresh: bool):
        if fresh:
            self._loading.discard(symbol)
            self._fetched[symbol] = time.time()
        elif symbol in self._fetched:
            return  # the current price came first
        quote = last_and_change(df)
        if quote is not None:
            self.quotes[symbol] = quote
            self.updated.emit(symbol)


@dataclass
class SymbolContext:
    """What the dialog takes from the main window; every part is optional."""

    engine: object = None
    settings: object = None
    themes: object = None
    lists: Callable[[], dict[str, list[str]]] = dict  #: the watchlists, name -> symbols
    quotes: QuoteBook | None = field(default=None, repr=False)

    def __post_init__(self):
        if self.quotes is None:
            self.quotes = QuoteBook(self.engine)

    def recent(self) -> list[str]:
        return list(self.settings.get(RECENT_KEY, []) or []) if self.settings is not None else []

    def remember(self, symbol: str):
        if self.settings is not None:
            self.settings.set(RECENT_KEY, [symbol, *(s for s in self.recent() if s != symbol)][:RECENT_MAX])

    def watched(self) -> set[str]:
        return {s for symbols in self.lists().values() for s in symbols}

    def dialog(self, search: SymbolSearch, window: QWidget) -> SymbolDialog:
        """The window's one symbol dialog, built on first use (or by :meth:`prewarm`)."""
        if getattr(self, "_dialog", None) is None:
            self._dialog = SymbolDialog(search, window, self)
        return self._dialog

    def prewarm(self, search: SymbolSearch, window: QWidget):
        """Build and style the dialog while the app is idle, so the first open is as quick as the next ones."""
        dialog = self.dialog(search, window)
        dialog.ensurePolished()
        dialog.grab()  # lays out and paints it once, off screen


def _scaled(font: QFont, factor: float) -> QFont:
    """``font`` at ``factor`` of its size; the stylesheet sets sizes in pixels, so the point size may be unset."""
    font = QFont(font)
    if font.pixelSize() > 0:
        font.setPixelSize(max(8, round(font.pixelSize() * factor)))
    else:
        font.setPointSizeF(font.pointSizeF() * factor)
    return font


def fit_dialog(dialog: QDialog, parent: QWidget | None, width: int = 1000, height: int = 640):
    """Size a picker dialog to ``width`` x ``height``, smaller in a small window and never past it, and place it in
    the upper middle of ``parent``'s window."""
    window = parent.window() if parent is not None else None
    w, h = (window.width(), window.height()) if window is not None else (1100, 760)
    dialog.resize(max(620, min(width, w - 48)), max(400, min(height, h - 96)))
    if window is not None:
        center = window.mapToGlobal(window.rect().center())
        dialog.move(center.x() - dialog.width() // 2, max(window.mapToGlobal(window.rect().topLeft()).y() + 48,
                                                          center.y() - dialog.height() // 2 - 40))


def rail_item(rail: QListWidget, key: str, label: str) -> QLabel:
    """A selectable row of a picker's rail: ``label`` with room for a count at the right, which is returned."""
    item = QListWidgetItem()
    item.setData(Qt.ItemDataRole.UserRole, key)
    row = QWidget()
    row.setStyleSheet("background: transparent;")
    name, count = QLabel(label), QLabel(objectName="Muted")
    name.setStyleSheet("background: transparent;")
    count.setStyleSheet("background: transparent;")
    rl = QHBoxLayout(row)
    rl.setContentsMargins(10, 6, 10, 6)
    rl.addWidget(name, 1)
    rl.addWidget(count)
    item.setSizeHint(QSize(120, 32))  # it fills the rail; narrower, so a scroll bar beside it cuts nothing off
    rail.addItem(item)
    rail.setItemWidget(item, row)
    return count


def rail_header(rail: QListWidget, label: str):
    """A heading in a picker's rail, not selectable."""
    item = QListWidgetItem(label)
    item.setFlags(Qt.ItemFlag.NoItemFlags)
    item.setSizeHint(QSize(120, 30))
    font = _scaled(rail.font(), 0.85)
    font.setWeight(QFont.Weight.Medium)
    item.setFont(font)
    rail.addItem(item)


class Palette:
    """Mixed into a picker dialog (symbol, indicators): shown non-modal, like a command palette, so nothing typed while
    it opens is lost (#230). A modal dialog blocks the main window at once, but until the window manager gives the new
    window the keyboard, keys still go to the main window, and Qt drops input to a blocked window before any widget
    sees it. Non-modal, those keys reach the field or chart the picker was opened from, which hands them over with
    :func:`forward_key`. Clicking the main window closes it, as clicking off a menu does.

    Only a click closes it, not the main window becoming active: with focus following the
    mouse (Hyprland's default, an option in KDE and others), moving the pointer off the picker
    activates the main window, and the picker closed under the user's hand. While it is open,
    keys the main window gets go to its search instead."""

    def show_palette(self):
        self.setWindowModality(Qt.WindowModality.NonModal)
        if getattr(self, "_outside", None) is None:
            self._outside = _OutsideWatcher(self)
        self.show()
        # after show(): it removes itself on the first event that finds the picker hidden.
        # Installed again on every show; a second install only moves it to the front
        QApplication.instance().installEventFilter(self._outside)
        self.raise_()
        self.activateWindow()

    def owner_window(self) -> QWidget | None:
        parent = self.parentWidget()
        return parent.window() if parent is not None else None


class _OutsideWatcher(QObject):
    """While its picker is open: a press or touch in the main window closes the picker, and a
    key the main window gets is handed to the picker's search (:func:`forward_key`). Windows
    opened from the picker (parameters, colours) and other applications are left alone. Removes
    itself once the picker is hidden."""

    PRESSES = (QEvent.Type.MouseButtonPress, QEvent.Type.MouseButtonDblClick,
               QEvent.Type.TouchBegin, QEvent.Type.TabletPress)

    def __init__(self, dialog: QDialog):
        super().__init__(dialog)
        self.dialog = dialog

    def eventFilter(self, obj, event):
        dialog = self.dialog
        if not dialog.isVisible():
            QApplication.instance().removeEventFilter(self)
            return False
        kind = event.type()
        watched = kind in self.PRESSES or kind == QEvent.Type.KeyPress
        if not watched or not isinstance(obj, QWidget):
            return False
        owner = dialog.owner_window()
        if owner is None or obj.window() is not owner:
            return False
        if kind == QEvent.Type.KeyPress:
            return forward_key(dialog, event)
        dialog.reject()  # the click still reaches the main window (one that closes a menu doesn't)
        return False


def forward_key(dialog: QDialog | None, event) -> bool:
    """While ``dialog`` is open but doesn't have the keyboard yet, a key that reached its opener goes to its search
    field instead; True if it was handed over."""
    if dialog is None or sip.isdeleted(dialog) or not dialog.isVisible() or dialog.isActiveWindow():
        return False
    query = dialog.query
    QApplication.sendEvent(query, QKeyEvent(event.type(), event.key(), event.modifiers(), event.text(),
                                            event.isAutoRepeat(), event.count()))
    return True


def context_for(widget: QWidget) -> SymbolContext | None:
    return getattr(widget.window(), "symbol_context", None)


# -- the results table -------------------------------------------------------------------------------------------
STAR, SYMBOL, NAME, TYPE, EXCHANGE, LAST, DAY, DIVIDE = range(8)
HEADERS = ("", "Symbol", "Name", "Type", "Exchange", "Last", "Day", "")
SYMBOL_MIN = 220  #: ticker over name (#310): the name column merged into the symbol column
WIDTHS = {STAR: 30, TYPE: 70, EXCHANGE: 112, LAST: 96, DAY: 96, DIVIDE: 34}


def type_label(m: SymbolMatch) -> str:
    """"Stock", "ETF · Dist" (the share class, #263), "Yield"."""
    if not _is_group(m) and category(m) == "bonds":
        return "Yield"
    kind = KIND_LABELS.get(m.kind) or CATEGORY_LABELS.get(category(m), "")
    return " · ".join(p for p in (kind, share_class(m)) if p)


def name_label(m: SymbolMatch, names: dict[str, str]) -> str:
    """The name, and the ISIN or WKN the row was found by (#263): the reason it is listed."""
    name = m.name or names.get(m.symbol, "") or NAMES.name(m.symbol)
    return f"{name} · {m.via}" if m.via and name else name or m.via


class SymbolTableModel(QAbstractTableModel):
    def __init__(self, dialog: SymbolDialog):
        super().__init__(dialog)
        self.dialog = dialog
        self.rows: list[SymbolMatch] = []
        self.hover = -1
        self._sort: tuple[int, Qt.SortOrder] | None = None

    def set_rows(self, rows: list[SymbolMatch]):
        self.beginResetModel()
        self.rows = list(rows)
        if self._sort:
            self._sorted(*self._sort)
        self.endResetModel()

    def rowCount(self, parent=QModelIndex()):
        return 0 if parent.isValid() else len(self.rows)

    def columnCount(self, parent=QModelIndex()):
        return 0 if parent.isValid() else len(HEADERS)

    def headerData(self, section, orientation, role=Qt.ItemDataRole.DisplayRole):
        if orientation != Qt.Orientation.Horizontal:
            return None
        if role == Qt.ItemDataRole.DisplayRole:
            return HEADERS[section]
        if role == Qt.ItemDataRole.TextAlignmentRole and section in (LAST, DAY):
            return Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter
        if role == Qt.ItemDataRole.TextAlignmentRole:
            return Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter
        if role == Qt.ItemDataRole.ToolTipRole and section == STAR and not self.dialog.multi:
            return "In one of your watchlists"
        return None

    def data(self, index, role=Qt.ItemDataRole.DisplayRole):
        if not index.isValid():
            return None
        m, col, d = self.rows[index.row()], index.column(), self.dialog
        quote = d.ctx.quotes.get(m.symbol)
        theme = d.theme()
        if _is_group(m) and (col in (LAST, DAY, DIVIDE) or role == Qt.ItemDataRole.ToolTipRole):
            return " · ".join(entry_text(m.symbol, d.lists)) if role == Qt.ItemDataRole.ToolTipRole else None
        if d.multi and col == STAR:
            if role == Qt.ItemDataRole.AccessibleTextRole:
                return "chosen" if d.ticked(m.symbol) else "not chosen"
            return None
        if role == Qt.ItemDataRole.DisplayRole:
            if col == SYMBOL and _is_group(m):
                return entry_text(m.symbol, d.lists)[0]
            if col == SYMBOL:
                return display_symbol(m.symbol)
            if col == NAME:
                return name_label(m, d.names)
            if col == TYPE:
                return type_label(m)
            if col == EXCHANGE:
                return m.exchange
            if col in (LAST, DAY) and quote is None:
                return "…" if d.ctx.quotes.loading(m.symbol) else "–"
            if col == LAST:
                return fmt_price(quote[0])
            if col == DAY:
                if quote[1] is None:
                    return "–"
                change = quote[1]
                mark = "▲ " if change > 0 else "▼ " if change < 0 else ""  # colour is never the only cue
                return f"{mark}{change * 100:+.2f}%"
        elif role == Qt.ItemDataRole.TextAlignmentRole:
            if col in (LAST, DAY):
                return Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter
            return Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter
        elif role == Qt.ItemDataRole.ForegroundRole and theme is not None:
            if col == DAY and quote and quote[1]:
                return QColor(theme.up if quote[1] > 0 else theme.down)
            if col in (NAME, EXCHANGE) or (col in (LAST, DAY) and not quote):
                return QColor(theme.muted)
        elif role == Qt.ItemDataRole.FontRole and col == SYMBOL:
            font = QFont(d.font())
            font.setWeight(QFont.Weight.DemiBold)
            return font
        elif role == Qt.ItemDataRole.DecorationRole and theme is not None:
            if col == STAR and m.symbol in d.watched:
                return icon("star", theme.accent, 14)
            if col == DIVIDE and d.numerator is None and ":" not in m.symbol and index.row() in (self.hover, d.current_row()):
                return icon("divide", theme.text, 16)
        elif role == Qt.ItemDataRole.ToolTipRole:
            if col == DIVIDE and d.numerator is None and ":" not in m.symbol:
                return f"Divide {m.symbol} by another symbol (/)"
            if col == STAR and m.symbol in d.watched:
                return "In one of your watchlists"
            if col == TYPE and (note := class_note(m, sibling_of(m, self.rows))):
                return f"{m.label}\n{note}"
            return m.label
        return None

    def sort(self, column, order=Qt.SortOrder.AscendingOrder):
        if column in (STAR, DIVIDE):
            return
        self.layoutAboutToBeChanged.emit()
        self._sort = (column, order)
        self._sorted(column, order)
        self.layoutChanged.emit()

    def _sorted(self, column, order):
        quotes, names = self.dialog.ctx.quotes, self.dialog.names

        def key(m: SymbolMatch):
            q = quotes.get(m.symbol)
            if column in (LAST, DAY):  # rows without a price go last either way
                v = q and (q[0] if column == LAST else q[1])
                return (v is None, v if v is not None else 0)
            text = {SYMBOL: m.symbol, NAME: name_label(m, names), TYPE: type_label(m),
                    EXCHANGE: m.exchange}[column]
            return (not text, text.lower())

        self.rows.sort(key=key, reverse=order == Qt.SortOrder.DescendingOrder)

    def refresh_symbol(self, symbol: str):
        for i, m in enumerate(self.rows):
            if m.symbol == symbol:
                self.dataChanged.emit(self.index(i, 0), self.index(i, len(HEADERS) - 1))


class _Themed:
    """The dialog's colours as the ``themes.current`` a symbol delegate reads: a default without a theme."""

    def __init__(self, dialog: QDialog):
        self.dialog = dialog

    @property
    def current(self):
        from tradebot.gui.theme import BUILTIN

        return self.dialog.theme() or BUILTIN["graphite"]


class _ColorDelegate(QStyledItemDelegate):
    """Draws a cell's text in its own colour on the selected row too: the stylesheet's selection colour would turn
    a red or green day change into plain text."""

    def paint(self, painter: QPainter, option, index):
        color = index.data(Qt.ItemDataRole.ForegroundRole)
        if color is None:
            return super().paint(painter, option, index)
        self.initStyleOption(option, index)
        text, option.text = option.text, ""
        style = option.widget.style()
        style.drawControl(style.ControlElement.CE_ItemViewItem, option, painter, option.widget)
        rect = style.subElementRect(style.SubElement.SE_ItemViewItemText, option, option.widget)
        painter.save()
        painter.setFont(option.font)
        painter.setPen(color)
        painter.drawText(rect, int(option.displayAlignment), option.fontMetrics.elidedText(
            text, Qt.TextElideMode.ElideRight, rect.width()))
        painter.restore()


class _TypeDelegate(QStyledItemDelegate):
    """The Type column as a small outlined tag; ``accent`` ones (ETFs here) in the accent colour, so they stand out."""

    def __init__(self, dialog: QDialog, accent: tuple[str, ...] = ("ETF",)):
        super().__init__(dialog)
        self.dialog, self.accent = dialog, accent

    def paint(self, painter: QPainter, option, index):
        text = index.data()
        theme = self.dialog.theme()
        if not text or theme is None:
            return super().paint(painter, option, index)
        self.initStyleOption(option, index)
        option.text = ""
        option.widget.style().drawControl(option.widget.style().ControlElement.CE_ItemViewItem, option, painter,
                                          option.widget)
        painter.save()
        painter.setRenderHint(QPainter.RenderHint.Antialiasing)
        painter.setFont(_scaled(option.font, 0.85))
        width = painter.fontMetrics().horizontalAdvance(text) + 12
        height = painter.fontMetrics().height() + 2
        rect = QRectF(option.rect.left() + 6, option.rect.center().y() - height / 2 + 0.5, width, height)
        color = QColor(theme.accent if text in self.accent else theme.muted)
        painter.setPen(QPen(color, 1))
        painter.drawRoundedRect(rect, 4, 4)
        painter.drawText(rect, Qt.AlignmentFlag.AlignCenter, text)
        painter.restore()


class _TickDelegate(QStyledItemDelegate):
    """The first column while several symbols are chosen: a box, ticked for those that are."""

    def paint(self, painter: QPainter, option, index):
        super().paint(painter, option, index)
        dialog = self.parent()
        if not dialog.multi:
            return
        t = _Themed(dialog).current
        rect = QRectF(0, 0, 16, 16)
        rect.moveCenter(QRectF(option.rect).center())
        painter.save()
        painter.setRenderHint(QPainter.RenderHint.Antialiasing)
        if dialog.ticked(index.model().rows[index.row()].symbol):
            painter.setPen(Qt.PenStyle.NoPen)
            painter.setBrush(QColor(t.accent))
            painter.drawRoundedRect(rect, 3, 3)
            icon("check", t.accent_ink, 14).paint(painter, rect.toRect())
        else:
            outline = QColor(t.text)
            outline.setAlphaF(0.5)
            painter.setPen(QPen(outline, 1.5))
            painter.drawRoundedRect(rect.adjusted(0.75, 0.75, -0.75, -0.75), 3, 3)
        painter.restore()


class _Chip(QFrame):
    """One chosen entry: its name, the size of an index or watchlist, and a cross that takes it out."""

    def __init__(self, dialog: SymbolDialog, entry: str):
        super().__init__(objectName="SymbolChip")
        self.entry = entry
        name, detail = entry_text(entry, dialog.lists)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(8, 2, 2, 2)
        lay.setSpacing(6)
        lay.addWidget(QLabel(name, textFormat=Qt.TextFormat.PlainText))
        size = detail.removesuffix("s").removesuffix(" symbol")
        if size and not name.endswith(f" {size}"):  # "DAX 40" says it
            lay.addWidget(QLabel(size, objectName="Muted"))
        self.close_btn = QToolButton(toolTip=f"Take {name} out", objectName="SymbolIconButton",
                                     focusPolicy=Qt.FocusPolicy.NoFocus)
        self.close_btn.setAccessibleName(self.close_btn.toolTip())
        self.close_btn.clicked.connect(lambda: dialog.toggle(entry))
        lay.addWidget(self.close_btn)
        self.setFixedHeight(28)
        self.setToolTip(f"{name}: {detail}" if detail else "")


# -- the dialog --------------------------------------------------------------------------------------------------
class SymbolDialog(Palette, QDialog):
    """Pick a symbol; :attr:`picked` carries it (``A:B`` for a ratio). With ``multi`` it stays open while symbols are
    ticked and unticked, and :attr:`used` carries the whole selection."""

    picked = pyqtSignal(str)
    used = pyqtSignal(list)

    def __init__(self, search: SymbolSearch, parent: QWidget | None = None, context: SymbolContext | None = None,
                 initial: str = "", multi: bool = False, **options):
        super().__init__(parent, Qt.WindowType.Dialog | Qt.WindowType.FramelessWindowHint)
        self.setObjectName("SymbolDialog")
        self.search = search
        self.ctx = context or (context_for(parent) if parent is not None else None) or SymbolContext()
        self.numerator: str | None = None  # set while picking the divisor of a ratio
        self.source = "cat:all"  # the rail's selection: "cat:<category>" or "list:<name>" ("list:" alone = recent)
        self.names: dict[str, str] = {}  # names looked up for symbols the sources gave without one
        self.watched = self.ctx.watched()
        self._choose_for(multi, **options)
        self._remote: tuple[str, list[SymbolMatch]] | None = None  # (query, its network matches)
        self._browse: dict[str, list[SymbolMatch]] = {}
        self._pending = ""  # the query whose network search is running

        # search bar: [icon] [A ÷ ×] query [×]
        bar = QFrame(objectName="SymbolSearchBar")
        self.search_icon = QLabel()
        self.token = QFrame(objectName="RatioToken", visible=False)
        self.token_label = QLabel()
        self.token_close = QToolButton(toolTip="Back to one symbol (Backspace)", objectName="SymbolIconButton")
        self.token_close.clicked.connect(self.clear_ratio)
        tl = QHBoxLayout(self.token)
        tl.setContentsMargins(8, 2, 2, 2)
        tl.setSpacing(4)
        tl.addWidget(self.token_label)
        tl.addWidget(self.token_close)
        self.token.setFixedHeight(28)
        self.query = QLineEdit(initial, objectName="SymbolQuery",
                               placeholderText=PLACEHOLDER)
        self.query.setClearButtonEnabled(False)
        self.query.textEdited.connect(self._edited)
        self.close_btn = QToolButton(toolTip="Close (Esc)", objectName="SymbolIconButton")
        self.close_btn.clicked.connect(self.reject)
        bl = QHBoxLayout(bar)
        bl.setContentsMargins(14, 0, 10, 0)
        bl.setSpacing(8)
        bl.addWidget(self.search_icon)
        bl.addWidget(self.token, 0, Qt.AlignmentFlag.AlignVCenter)
        bl.addWidget(self.query, 1)
        bl.addWidget(self.close_btn)
        bar.setFixedHeight(48)
        self.ratio_note = QLabel(objectName="RatioNote", visible=False, wordWrap=True)

        # multi: what is chosen, as chips under the search
        self.chip_bar = QFrame(objectName="SymbolChips")
        self.no_chips = QLabel("Nothing chosen yet. Tick what you want in the list.", objectName="Muted")
        self.no_chips.setFixedHeight(28)
        body = QWidget(objectName="SymbolChipBody")
        self.chip_flow = FlowLayout(body, spacing=8)
        self.chip_scroll = QScrollArea(objectName="SymbolChipScroll", widgetResizable=True,
                                       focusPolicy=Qt.FocusPolicy.NoFocus)
        self.chip_scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.chip_scroll.setWidget(body)
        self.clear_btn = QToolButton(text="Clear all", toolTip="Take everything out (Ctrl+Backspace in the empty "
                                     "search)", objectName="Link", focusPolicy=Qt.FocusPolicy.NoFocus)
        self.clear_btn.clicked.connect(self.clear_chosen)
        cl = QHBoxLayout(self.chip_bar)
        cl.setContentsMargins(14, 8, 10, 8)
        cl.setSpacing(12)
        cl.addWidget(self.no_chips, 1)
        cl.addWidget(self.chip_scroll, 1)
        cl.addWidget(self.clear_btn, 0, Qt.AlignmentFlag.AlignTop)
        self._chips: dict[str, _Chip] = {}

        # rail: categories, then the lists
        self.rail = QListWidget(objectName="SymbolRail")
        self.rail.setFixedWidth(180)
        self.rail.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.rail.setVerticalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAsNeeded)
        self._counts: dict[str, QLabel] = {}
        for key, label in CATEGORIES.items():
            self._rail_item(f"cat:{key}", label)
        self._fixed_rail_rows = self.rail.count()
        self._fill_lists()
        self.rail.setCurrentRow(0)
        self.rail.currentItemChanged.connect(self._rail_changed)

        # results
        self.model = SymbolTableModel(self)
        self.table = QTableView(objectName="SymbolTable")
        self.table.setModel(self.model)
        self.table.setItemDelegateForColumn(TYPE, _TypeDelegate(self))
        self.table.setItemDelegateForColumn(STAR, _TickDelegate(self))
        self.table.setItemDelegateForColumn(SYMBOL, SymbolDelegate(
            _Themed(self), self.table, name_of=lambda index, _: name_label(self.model.rows[index.row()],
                                                                           self.names),
            plain_of=lambda index: _is_group(self.model.rows[index.row()])))
        self.table.setColumnHidden(NAME, True)  # the name sits under the ticker now (#310)
        self._color = _ColorDelegate(self)
        for col in (EXCHANGE, LAST, DAY):
            self.table.setItemDelegateForColumn(col, self._color)
        self.table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        self.table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        self.table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        self.table.setFocusPolicy(Qt.FocusPolicy.NoFocus)  # the query keeps the keyboard; arrows move the rows
        self.table.setShowGrid(False)
        self.table.setWordWrap(False)
        self.table.setMouseTracking(True)
        self.table.setIconSize(QSize(16, 16))
        self.table.verticalHeader().hide()
        self.table.verticalHeader().setDefaultSectionSize(ROW_HEIGHT)
        header = self.table.horizontalHeader()
        header.setHighlightSections(False)
        header.setSectionResizeMode(SYMBOL, QHeaderView.ResizeMode.Stretch)
        for col, width in WIDTHS.items():
            header.setSectionResizeMode(col, QHeaderView.ResizeMode.Fixed)
            self.table.setColumnWidth(col, width)
        self.table.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)  # columns drop instead
        self.table.setSortingEnabled(True)
        header.setSortIndicatorShown(False)  # until the user sorts: the ranking is the order
        header.sortIndicatorChanged.connect(lambda *_: header.setSortIndicatorShown(True))
        self.model._sort = None
        self.table.clicked.connect(self._clicked)
        self.table.entered.connect(self._hovered)
        self.table.viewport().installEventFilter(self)
        self.table.verticalScrollBar().valueChanged.connect(lambda _: self._quote_timer.start())
        self.empty = QLabel(objectName="SymbolEmpty", wordWrap=True, alignment=Qt.AlignmentFlag.AlignCenter)
        self.results = QStackedWidget()
        self.results.addWidget(self.table)
        self.results.addWidget(self.empty)

        body = QHBoxLayout()
        body.setContentsMargins(0, 0, 0, 0)
        body.setSpacing(0)
        body.addWidget(self.rail)
        body.addWidget(self.results, 1)

        foot = QFrame(objectName="SymbolFooter")
        self.hints = QLabel(objectName="Muted")
        self.status = QLabel(objectName="Muted", alignment=Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        fl = QHBoxLayout(foot)
        fl.setContentsMargins(14, 7, 14, 7)
        fl.setSpacing(12)
        self.count = QLabel(objectName="Muted")
        self.use_btn = QPushButton(objectName="Primary", toolTip="Put the selection into the field (Ctrl+Enter)",
                                   autoDefault=False, focusPolicy=Qt.FocusPolicy.NoFocus)
        self.use_btn.clicked.connect(self.use)
        fl.addWidget(self.count)
        fl.addWidget(self.hints)
        fl.addStretch(1)
        fl.addWidget(self.status)
        fl.addWidget(self.use_btn)

        lay = QVBoxLayout(self)
        lay.setContentsMargins(1, 1, 1, 1)
        lay.setSpacing(0)
        lay.addWidget(bar)
        lay.addWidget(self.ratio_note)
        lay.addWidget(self.chip_bar)
        lay.addLayout(body, 1)
        lay.addWidget(foot)

        self._search_timer = QTimer(self, singleShot=True, interval=DEBOUNCE_MS, timeout=self._search_remote)
        self._quote_timer = QTimer(self, singleShot=True, interval=120, timeout=self._load_visible)
        self.ctx.quotes.updated.connect(self.model.refresh_symbol)
        if self.ctx.themes is not None:
            self.ctx.themes.changed.connect(self._themed)
        self.query.installEventFilter(self)
        self._themed()
        self._fit_to(parent)
        self._show_mode()
        self._refresh()
        if initial.strip():
            self._search_timer.start()

    def _choose_for(self, multi: bool, chosen: list[str] | None = None, groups: bool = False, ratios: bool = True,
                    first: list[str] | tuple = (), whole: bool = False):
        """What the field it opens for takes, and what that holds already. ``whole``: only the finished selection is
        reported, not each pick."""
        self.multi, self.groups, self.ratios, self.whole = multi, multi and groups, ratios, whole
        self.first = list(first)
        self.lists = self.ctx.lists()
        self.chosen: dict[str, str] = {}  # entry_key -> entry, in the order they were chosen
        for entry in (chosen or ()) if multi else ():
            self.chosen.setdefault(entry_key(entry), entry)
        self.added: list[str] = []  # the symbols ticked since it opened

    def _show_mode(self):
        """The parts that only one of the two uses has: chips and "Use" for several symbols."""
        self.setWindowTitle("Choose symbols" if self.multi else "Choose a symbol")
        for w in (self.chip_bar, self.count, self.use_btn):
            w.setVisible(self.multi)
        self.table.setColumnHidden(DIVIDE, not self.ratios)
        self.query.setPlaceholderText(PLACEHOLDER if self.ratios else PLACEHOLDER_NO_RATIO)
        self._update_hints()
        self._show_chosen()

    def reset(self, search: SymbolSearch, parent: QWidget, initial: str = "", multi: bool = False, **options):
        """Ready a reused dialog for a new pick: shown at once, filled on the next turn of the event loop."""
        self.search = search
        self._choose_for(multi, **options)
        self._search_timer.stop()
        self.numerator, self._pending, self._remote = None, "", None
        self.token.hide()
        self.ratio_note.hide()
        self.watched = self.ctx.watched()
        self.query.setText(initial)
        self.rail.blockSignals(True)
        self._fill_lists()
        self.rail.setCurrentRow(0)
        self.rail.blockSignals(False)
        self.source = "cat:all"
        self.model.set_rows([])
        self.results.setCurrentWidget(self.table)
        self.status.setText("")
        self._fit_to(parent)
        self._show_mode()
        QTimer.singleShot(0, self._refresh)  # the window first, the rows right after
        if initial.strip():
            self._search_timer.start()

    # -- look --------------------------------------------------------------------------------------------------
    def theme(self):
        return self.ctx.themes.current if self.ctx.themes is not None else None

    def _themed(self, *_):
        t = self.theme()
        muted, text = (t.muted, t.text) if t else ("#888888", "#dddddd")
        self.search_icon.setPixmap(pixmap("search", muted, 18))
        self.close_btn.setIcon(icon("close", muted, 16))
        self.token_close.setIcon(icon("close", muted, 12))
        for chip in self._chips.values():
            chip.close_btn.setIcon(icon("close", muted, 12))
        self.model.layoutChanged.emit()

    def _fit_to(self, parent):
        fit_dialog(self, parent)

    def _rail_item(self, key: str, label: str):
        self._counts[key] = rail_item(self.rail, key, label)

    def _fill_lists(self):
        """The recent symbols and the watchlists as they are now; above them the indices, for a field that takes them."""
        while self.rail.count() > self._fixed_rail_rows:
            item = self.rail.takeItem(self.rail.count() - 1)
            self._counts.pop(item.data(Qt.ItemDataRole.UserRole), None)
        if self.groups:
            self._rail_header("Whole indices")
            for key, index in INDICES.items():
                self._rail_item(f"index:{key}", index.name)
                members, complete = known_members(key)
                self._counts[f"index:{key}"].setText(str(len(members)) if complete else f"~{index.size}")
        self._rail_header("Lists")
        self._rail_item("list:", "Recent")
        for name, symbols in self.lists.items():
            self._rail_item(f"list:{name}", name)
            if self.multi:
                self._counts[f"list:{name}"].setText(str(len(set(symbols))))

    def _rail_header(self, label: str):
        rail_header(self.rail, label)

    def _update_hints(self):
        self.hints.setText(HINTS_RATIO if self.numerator else HINTS if not self.multi
                           else HINTS_MULTI if self.ratios else HINTS_NO_RATIO)

    # -- what the table shows ----------------------------------------------------------------------------------
    def _local_pool(self) -> list[SymbolMatch]:
        """The user's own symbols: recent first, then the watchlists and portfolio. What the field asked to have
        first is before them."""
        symbols = dict.fromkeys([*self.first, *self.ctx.recent(), *self.search.local_symbols()])
        return [SymbolMatch(s, kind="watchlist") for s in symbols if self._takes(s)]

    def _takes(self, symbol: str) -> bool:
        return self.ratios or split_pair(symbol) is None

    def _list_symbols(self, name: str) -> list[str]:
        symbols = self.ctx.recent() if not name else dict.fromkeys(self.lists.get(name, []))
        return [s for s in symbols if self._takes(s)]

    def _pool(self) -> list[SymbolMatch]:
        """Everything that matches the query, before the category filter."""
        q = self.query.text().strip()
        kind, _, name = self.source.partition(":")
        if kind in ("list", "index"):
            symbols = self._list_symbols(name) if kind == "list" else known_members(name)[0]
            pool = [SymbolMatch(s, kind="watchlist") for s in symbols]
            if self.multi and name and symbols and self.numerator is None and not q:  # all of it, above what is in it
                pool.insert(0, group_match(self.source, self.lists))
            return [m for m in pool if rank(q, m) is not None] if q else pool
        if not q:
            if name in ("all", ""):
                return self._local_pool()
            if name not in self._browse:
                self._browse[name] = []
                run_async(lambda c=name: self.search.browse(c)[:BROWSE_MAX], lambda found, c=name: self._browsed(c, found),
                          lambda err: None)
            own = [m for m in self._local_pool() if category(m) == name]
            seen = {m.symbol for m in own}
            if self.groups and name == "indices" and self.numerator is None:
                own = [group_match(f"index:{key}", self.lists) for key in INDICES] + own
            return own + [m for m in self._browse[name] if m.symbol not in seen]
        local = [m for m in self._local_pool() if rank(q, m) is not None]
        remote = self._remote[1] if self._remote and self._remote[0] == q else []
        details = {m.symbol: m for m in remote}
        own = [details.get(m.symbol, m) for m in local]  # the user's symbols, with the source's name and type
        seen = {m.symbol for m in own}
        merged = own + [m for m in remote if m.symbol not in seen]
        # stable: on a tie the user's own symbol comes first
        found = sorted(merged, key=lambda m: (m.symbol not in self.first, s if (s := score(q, m)) is not None else 9))
        typed = canonical_symbol(q)  # BTCUSD/ETHUSD typed in full is offered as the ratio it names
        if self.ratios and split_pair(q) and not any(m.symbol == typed for m in found):
            found.insert(0, SymbolMatch(typed, kind="ratio"))
        return with_groups(found, q, self.lists, self.groups) if self.multi and self.numerator is None else found

    @staticmethod
    def _in_category(m: SymbolMatch, name: str) -> bool:
        if name == "all":
            return True
        return m.kind == "index" and name == "indices" if _is_group(m) else category(m) == name

    def _refresh(self):
        q = self.query.text().strip()
        pool = self._pool()
        if self.numerator:
            pool = [m for m in pool if can_divide(self.numerator, m.symbol)]
        kind, _, name = self.source.partition(":")
        rows = [m for m in pool if kind != "cat" or self._in_category(m, name)]
        for key, label in self._counts.items():
            k, _, n = key.partition(":")
            if k == "cat":
                label.setText(str(sum(1 for m in pool if self._in_category(m, n))) if q else "")
        self.model.set_rows(rows)
        if rows:
            self.results.setCurrentWidget(self.table)
            self.select_row(0)
            self.table.scrollToTop()
            self._quote_timer.start()
        else:
            self.results.setCurrentWidget(self.empty)
            self.empty.setText(self._empty_text(q, kind, name))
        self._status()

    def _empty_text(self, q: str, kind: str, name: str) -> str:
        if self._pending and self._pending == q:
            return "Searching…"
        if q:
            return (f"No symbol matches “{q}”.\nTry the company or coin name, or check the spelling. "
                    "Offline, only your lists and recent symbols are searched.")
        if kind == "list":
            return "No recent symbols yet." if not name else f"“{name}” has no symbols yet."
        if name in self._browse and name == "crypto":
            return "Loading the exchange's pairs…"
        return f"Type a ticker or a name to search {CATEGORIES.get(name, 'symbols').lower()}."

    def _status(self):
        self.status.setText("Searching…" if self._pending else "")

    def _browsed(self, name: str, found: list[SymbolMatch]):
        self._browse[name] = found
        if self.source == f"cat:{name}" and not self.query.text().strip():
            self._refresh()

    # -- searching ---------------------------------------------------------------------------------------------
    def _edited(self, text: str):
        if self.numerator is None:  # "BTC/USD / " (a slash between spaces): the first part becomes the numerator
            head, sep, tail = text.rpartition(" / ")
            if self.ratios and sep and not tail.strip() and self._divide_by_text(head):
                return
        self._refresh()
        if len(text.strip()) >= 1:
            self._search_timer.start()  # restarts while typing: one network search per pause
        else:
            self._search_timer.stop()
            self._pending = ""

    def _divide_by_text(self, text: str) -> bool:
        target = _compact(text)
        match = next((m for m in self.model.rows if _compact(m.symbol) == target and not _is_group(m)), None)
        if match is None:
            return False
        self.start_ratio(match.symbol)
        return True

    def _search_remote(self):
        query = self._pending = self.query.text().strip()
        if not query:
            return
        self._status()
        run_async(lambda: self.search.remote_matches(query)[:SEARCH_LIMIT], lambda found: self._searched(query, found),
                  lambda err: self._searched(query, []))

    def _searched(self, query: str, found: list[SymbolMatch]):
        if query != self.query.text().strip():
            return  # the text changed meanwhile: a newer search is coming
        self._pending = ""
        self._remote = (query, found)
        current = self.current_match() if self.current_row() > 0 else None
        self._refresh()
        if current is not None:  # keep a row the user moved to when the network results arrive
            for i, m in enumerate(self.model.rows):
                if m.symbol == current.symbol:
                    self.select_row(i)
                    break

    # -- prices and names --------------------------------------------------------------------------------------
    def _load_visible(self):
        if not self.model.rows:
            return
        first = max(0, self.table.rowAt(0))
        last = self.table.rowAt(self.table.viewport().height() - 1)
        last = len(self.model.rows) - 1 if last < 0 else last
        for m in self.model.rows[first:last + 1]:
            if _is_group(m):
                continue
            self.ctx.quotes.request(m.symbol)
            if not m.name and m.symbol not in self.names and split_pair(m.symbol) is None:
                self.names[m.symbol] = ""  # asked once
                run_async(lambda s=m.symbol: symbol_name(s), lambda name, s=m.symbol: self._named(s, name),
                          lambda err: None)

    def _named(self, symbol: str, name: str | None):
        if name:
            self.names[symbol] = name
            self.model.refresh_symbol(symbol)

    # -- selection, picking, ratios ----------------------------------------------------------------------------
    def current_row(self) -> int:
        return self.table.currentIndex().row()

    def current_match(self) -> SymbolMatch | None:
        row = self.current_row()
        return self.model.rows[row] if 0 <= row < len(self.model.rows) else None

    def select_row(self, row: int):
        if not self.model.rows:
            return
        row = max(0, min(row, len(self.model.rows) - 1))
        self.table.setCurrentIndex(self.model.index(row, SYMBOL))
        self.table.scrollTo(self.model.index(row, SYMBOL))
        self.model.dataChanged.emit(self.model.index(0, DIVIDE), self.model.index(len(self.model.rows) - 1, DIVIDE))

    def _clicked(self, index: QModelIndex):
        m = self.model.rows[index.row()]
        if index.column() == DIVIDE and self.numerator is None and ":" not in m.symbol:
            self.start_ratio(m.symbol)
        else:
            self.pick(m.symbol)

    def _hovered(self, index: QModelIndex):
        old, self.model.hover = self.model.hover, index.row()
        for row in {old, index.row()} - {-1}:
            if row < len(self.model.rows):
                self.model.dataChanged.emit(self.model.index(row, DIVIDE), self.model.index(row, DIVIDE))

    def pick(self, symbol: str):
        """Take the row: with ``multi`` it is ticked or unticked, and the dialog stays."""
        full = f"{self.numerator}:{symbol}" if self.numerator else symbol
        if self.multi:
            self.toggle(full)
            self.clear_ratio()
            self.query.selectAll()
            return
        self.ctx.remember(full)
        self.picked.emit(full)
        self.accept()

    # -- several symbols: what is chosen -----------------------------------------------------------------------
    def _entries(self, entry: str) -> list[str]:
        """What ticking ``entry`` chooses: itself, or the symbols of a watchlist in a field that takes no groups."""
        group = split_group(entry)
        return self._list_symbols(group[1]) if group and group[0] == "list" and not self.groups else [entry]

    def ticked(self, entry: str) -> bool:
        entries = self._entries(entry)
        return bool(entries) and all(entry_key(e) in self.chosen for e in entries)

    def toggle(self, entry: str):
        entries, on = self._entries(entry), not self.ticked(entry)
        for e in entries:
            if not on:
                self.chosen.pop(entry_key(e), None)
            elif entry_key(e) not in self.chosen:
                self.chosen[entry_key(e)] = e
                if len(entries) == 1 and split_group(e) is None:
                    self.added.append(e)
                if not self.whole:
                    self.picked.emit(e)
        self._show_chosen()

    def clear_chosen(self):
        self.chosen.clear()
        self._show_chosen()

    def use(self):
        """Hand the whole selection over and close."""
        for entry in self.added:
            if entry_key(entry) in self.chosen:
                self.ctx.remember(entry)
        entries = list(self.chosen.values())
        self.accept()
        self.used.emit(entries)

    def _symbol_count(self) -> tuple[int, bool]:
        """How many symbols the selection has, each counted once, and whether that is only about right."""
        symbols, missing, about = set(), 0, False
        for entry in self.chosen.values():
            kind, name = split_group(entry) or ("", "")
            if kind == "index":
                members, complete = known_members(name)
                about = about or not complete
                missing += 0 if complete else INDICES[name].size - len(members)
            else:
                members = self.lists.get(name, []) if kind else [entry]
            symbols.update(map(entry_key, members))
        return len(symbols) + missing, about

    def _show_chosen(self):
        """The chips, the count and the ticks follow the selection."""
        for key in [k for k in self._chips if self.chosen.get(k) != self._chips[k].entry]:
            chip = self._chips.pop(key)
            self.chip_flow.removeWidget(chip)
            chip.hide()
            chip.deleteLater()  # later: this may be the click on its own cross
        theme = self.theme()
        for key, entry in self.chosen.items():
            if key not in self._chips:
                chip = self._chips[key] = _Chip(self, entry)
                chip.close_btn.setIcon(icon("close", theme.muted if theme else "#888888", 12))
                self.chip_flow.addWidget(chip)
        some = bool(self.chosen)
        self.no_chips.setVisible(not some)
        self.chip_scroll.setVisible(some)
        self.clear_btn.setVisible(some)
        self.count.setText(f"{len(self.chosen)} chosen")
        n, about = self._symbol_count()
        self.use_btn.setText(f"Use {_count(n, about)}" if n else "Use no symbols")
        self._fit_chips()
        QTimer.singleShot(0, self._show_newest_chip)
        if self.model.rows:
            self.model.dataChanged.emit(self.model.index(0, STAR), self.model.index(len(self.model.rows) - 1, STAR))

    def _fit_chips(self):
        """As high as the chips need, up to :data:`CHIP_ROWS` rows; then they scroll."""
        if not self.multi or not self.chosen:
            return
        self.chip_bar.layout().activate()
        room = self.width() - 2 - 24 - 12 - self.clear_btn.sizeHint().width()
        gap = self.chip_flow.spacing()
        most = CHIP_ROWS * 28 + (CHIP_ROWS - 1) * gap
        self.chip_scroll.setFixedHeight(min(self.chip_flow.heightForWidth(room), most))

    def _show_newest_chip(self):
        bar = self.chip_scroll.verticalScrollBar()
        bar.setValue(bar.maximum())

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._fit_chips()

    def start_ratio(self, symbol: str):
        """``symbol`` becomes the numerator; the next pick divides it."""
        self.numerator = symbol
        self.token_label.setText(f"{symbol}  ÷")
        self.token.show()
        self.ratio_note.setText(f"Ratio: {symbol} divided by the symbol you pick next. Backspace goes back.")
        self.ratio_note.show()
        self.query.setPlaceholderText("Divide by… e.g. ETH/USD")
        self.query.clear()
        self._remote = None
        self._update_hints()
        self._refresh()

    def clear_ratio(self):
        if self.numerator is None:
            return
        self.numerator = None
        self.token.hide()
        self.ratio_note.hide()
        self.query.setPlaceholderText(PLACEHOLDER if self.ratios else PLACEHOLDER_NO_RATIO)
        self._update_hints()
        self._refresh()

    def _wants_divide(self) -> bool:
        """``/`` divides when the query names the highlighted symbol ("BTCUSD/", "KO/") or the user moved the highlight;
        otherwise it is typed, so "EUR/USD" still works."""
        m, q = self.current_match(), self.query.text().strip()
        if not self.ratios or self.numerator is not None or m is None or not q or ":" in m.symbol:
            return False
        return _compact(q) == _compact(m.symbol) or self.current_row() > 0

    def set_source(self, key: str):
        for i in range(self.rail.count()):
            if self.rail.item(i).data(Qt.ItemDataRole.UserRole) == key:
                self.rail.setCurrentRow(i)
                return

    def _rail_changed(self, item, _old=None):
        key = item.data(Qt.ItemDataRole.UserRole) if item is not None else None
        if key:
            self.source = key
            self._refresh()
            self.query.setFocus()

    def _next_category(self, step: int):
        keys = list(self._counts) if self.multi else [f"cat:{k}" for k in CATEGORIES]  # with several: the lists too
        i = keys.index(self.source) if self.source in keys else -1
        self.set_source(keys[(i + step) % len(keys)])

    # -- keyboard ----------------------------------------------------------------------------------------------
    def eventFilter(self, obj, event):
        if obj is self.query and event.type() == QEvent.Type.KeyPress:
            return self._key(event)
        if obj is self.table.viewport() and event.type() == QEvent.Type.Resize:
            self._fit_columns()
        if obj is self.table.viewport() and event.type() == QEvent.Type.Leave and self.model.hover >= 0:
            self._hovered(self.model.index(-1, 0))
        return super().eventFilter(obj, event)

    def _key(self, event: QKeyEvent) -> bool:
        key = event.key()
        page = max(1, self.table.viewport().height() // 36 - 1)
        moves = {Qt.Key.Key_Down: 1, Qt.Key.Key_Up: -1, Qt.Key.Key_PageDown: page, Qt.Key.Key_PageUp: -page}
        if key in moves:
            self.select_row(self.current_row() + moves[key])
            self._quote_timer.start()
            return True
        ctrl = bool(event.modifiers() & Qt.KeyboardModifier.ControlModifier)
        if self.multi and ctrl and key in (Qt.Key.Key_Return, Qt.Key.Key_Enter):
            self.use()
            return True
        if (self.multi and key == Qt.Key.Key_Backspace and self.numerator is None and not self.query.text()
                and self.chosen and not event.isAutoRepeat()):  # held down to clear the text, it stops there
            if ctrl:
                self.clear_chosen()
            else:
                self.toggle(list(self.chosen.values())[-1])
            return True
        if key in (Qt.Key.Key_Return, Qt.Key.Key_Enter):
            m = self.current_match()
            if m is not None:
                self.pick(m.symbol)
            return True
        if key == Qt.Key.Key_Tab:
            self._next_category(1)
            return True
        if key == Qt.Key.Key_Backtab:
            self._next_category(-1)
            return True
        if event.text() == "/" and self._wants_divide():
            self.start_ratio(self.current_match().symbol)
            return True
        if key == Qt.Key.Key_Backspace and self.numerator is not None and not self.query.text():
            numerator = self.numerator
            self.clear_ratio()
            self.query.setText(numerator)
            self._edited(numerator)
            self._search_timer.stop()
            self._search_remote()  # no pause to wait for: the symbol is back as it was
            return True
        return False

    def keyPressEvent(self, event):
        if event.key() == Qt.Key.Key_Escape:
            self.reject()
            return
        super().keyPressEvent(event)

    def _fit_columns(self):
        """In a small window Exchange goes first, then Type, so the name keeps room to be read."""
        room = self.table.viewport().width() - SYMBOL_MIN + (0 if self.ratios else WIDTHS[DIVIDE])
        fixed = sum(WIDTHS.values())
        for col in (EXCHANGE, TYPE):
            hide = fixed > room
            self.table.setColumnHidden(col, hide)
            if hide:
                fixed -= WIDTHS[col]

    def showEvent(self, event):
        super().showEvent(event)
        self.query.setFocus()
        QTimer.singleShot(0, lambda: self.query.end(False))  # the caret after the typed text, nothing selected


def open_symbol_dialog(search: SymbolSearch, parent: QWidget, on_pick: Callable[[str], None] | None, initial: str = "",
                       multi: bool = False, *, chosen: list[str] | None = None,
                       on_done: Callable[[list[str]], None] | None = None, groups: bool = False, ratios: bool = True,
                       first: list[str] | tuple = ()) -> SymbolDialog:
    """Show the dialog over ``parent``'s window; ``on_pick`` gets each chosen symbol.

    With ``multi`` and ``on_done`` it opens with the entries ``chosen`` ticked, and ``on_done`` gets the whole
    selection once the user takes it; closed any other way, nothing is reported. ``groups`` offers whole indices and
    watchlists as entries, ``ratios=False`` takes the divide button and the ratios away, ``first`` are symbols to list
    before all others.

    With a :class:`SymbolContext` the window keeps one dialog and reuses it, so it opens without being built."""
    ctx = context_for(parent)
    window = parent.window()
    options = dict(chosen=chosen, groups=groups, ratios=ratios, first=first, whole=on_done is not None)
    if ctx is None:
        dialog = SymbolDialog(search, window, None, initial, multi, **options)
        dialog.setAttribute(Qt.WidgetAttribute.WA_DeleteOnClose)
    else:
        dialog = ctx.dialog(search, window)
        dialog.reset(search, window, initial, multi, **options)
        for signal in (dialog.picked, dialog.used):
            try:
                signal.disconnect()  # the field it was opened for last time
            except TypeError:
                pass
    if on_done is not None:
        dialog.used.connect(on_done)
    elif on_pick is not None:
        dialog.picked.connect(on_pick)
    dialog.show_palette()
    return dialog
