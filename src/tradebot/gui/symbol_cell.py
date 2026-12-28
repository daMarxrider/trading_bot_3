# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The two-line symbol row (#310): the ticker, and the product's name beneath it in the muted colour.

One component for every list. :func:`draw_symbol` paints the two lines; :class:`SymbolDelegate` puts it
into a table or list column, :class:`SymbolLabel` into a legend or card. Names come from
:data:`tradebot.names.NAMES` and are looked up off the UI thread (:func:`request_names`); until one is
known (or when there is none) the ticker is centred on its own, and the row keeps its height.

Ticker 13 px / 500, name 11 px / 400 in the muted token, one line each, ellipsis, never a third line.
Rows grow from about 28 to 42 px.
"""

from __future__ import annotations

from collections.abc import Callable, Iterable

from PyQt6 import sip
from PyQt6.QtCore import QEvent, QObject, QPointF, QRectF, QSize, Qt, pyqtSignal
from PyQt6.QtGui import QColor, QFont, QFontMetrics, QPainter
from PyQt6.QtWidgets import (
    QAbstractItemView,
    QHeaderView,
    QStyle,
    QStyledItemDelegate,
    QToolTip,
    QWidget,
)

from tradebot.names import NAMES, ticker_text

TICKER_PX = 13
NAME_PX = 11
ROW_HEIGHT = 42  #: a table row with a name
LABEL_HEIGHT = 36  #: a legend entry or card line
PAD = 6
CELL_WIDTH = 170  #: the least a symbol column asks for when it is sized to its content


class _Feed(QObject):
    """Tells every list a name arrived."""

    changed = pyqtSignal()


_feed: _Feed | None = None


def name_feed() -> _Feed:
    global _feed
    if _feed is None or sip.isdeleted(_feed):  # Qt's side can go before Python's reference does
        _feed = _Feed()
    return _feed


def request_names(symbols: Iterable[str]):
    """Look up the names nobody knows yet, off the UI thread, then repaint the lists."""
    from tradebot.gui.common import run_async  # common imports this module

    missing = NAMES.missing(symbols)
    if missing:
        run_async(lambda: NAMES.fetch(missing), lambda got: got and name_feed().changed.emit())


def _fonts(base: QFont) -> tuple[QFont, QFont]:
    ticker, name = QFont(base), QFont(base)
    ticker.setPixelSize(TICKER_PX)
    ticker.setWeight(QFont.Weight.Medium)
    name.setPixelSize(NAME_PX)
    name.setWeight(QFont.Weight.Normal)
    return ticker, name


def _elide(fm: QFontMetrics, text: str, width: float) -> str:
    return fm.elidedText(text, Qt.TextElideMode.ElideRight, max(int(width), 0))


def symbol_lines(symbol: str, name: str, base: QFont, width: float,
                 meta: str = "", plain: bool = False) -> tuple[str, str]:
    """The two lines as drawn in ``width`` px: the ticker (``A ÷ B`` for a ratio) and the name, each
    cut with an ellipsis to one line. The name is ``""`` when unknown. ``plain``: the text is no symbol
    (a watchlist's name, a tag), so a colon in it makes no ratio."""
    ticker_font, name_font = _fonts(base)
    room = width - (_meta_width(meta, name_font, width) if meta else 0)
    return (_elide(QFontMetrics(ticker_font), symbol if plain else ticker_text(symbol), room),
            _elide(QFontMetrics(name_font), name, width) if name else "")


def _meta_width(meta: str, font: QFont, width: float) -> float:
    return min(QFontMetrics(font).horizontalAdvance(meta) + 8, width / 3)


def draw_symbol(p: QPainter, rect: QRectF, symbol: str, name: str, base: QFont, ink: QColor,
                muted: QColor, meta: str = "", plain: bool = False):
    """Ticker line over name line, centred in ``rect``. ``meta`` (exchange, type) sits muted at the
    right of the ticker line. An empty ``name`` leaves the ticker alone, centred."""
    ticker_font, name_font = _fonts(base)
    tfm, nfm = QFontMetrics(ticker_font), QFontMetrics(name_font)
    ticker, line2 = symbol_lines(symbol, name, base, rect.width(), meta, plain)
    p.save()
    p.setClipRect(rect)
    if meta:
        meta_w = _meta_width(meta, name_font, rect.width())
        p.setFont(name_font)
        p.setPen(muted)
        align = Qt.AlignmentFlag.AlignRight | (
            Qt.AlignmentFlag.AlignTop if line2 else Qt.AlignmentFlag.AlignVCenter)
        p.drawText(QRectF(rect.right() - meta_w + 8, rect.top(), meta_w - 8, rect.height()),
                   int(align), _elide(nfm, meta, meta_w - 8))
    top = rect.top() + (rect.height() - tfm.height() - (nfm.height() if line2 else 0)) / 2
    p.setFont(ticker_font)
    p.setPen(ink)
    p.drawText(QPointF(rect.left(), top + tfm.ascent()), ticker)
    if line2:
        p.setFont(name_font)
        p.setPen(muted)
        p.drawText(QPointF(rect.left(), top + tfm.height() + nfm.ascent()), line2)
    p.restore()


def symbol_tip(symbol: str, name: str) -> str:
    """The full text of a row whose name may be cut: shown on hover."""
    return f"{ticker_text(symbol)}\n{name}" if name else ticker_text(symbol)


class ActiveTheme:
    """``themes.current`` of whatever styled the app last, for popups that have no manager of their own."""

    @property
    def current(self):
        from tradebot.gui.theme import BUILTIN, ThemeManager

        manager = ThemeManager.active
        return manager.current if manager else BUILTIN["graphite"]


class SymbolDelegate(QStyledItemDelegate):
    """A table or list column of symbols as two-line rows. The cell's text is the symbol (``A:B`` for a
    ratio); ``name_of(index, symbol)`` overrides where the name comes from, ``plain_of(index)`` tells the rows
    whose text is no symbol."""

    def __init__(self, themes=None, parent=None, name_of: Callable | None = None,
                 meta_of: Callable | None = None, symbol_role: int | None = None,
                 plain_of: Callable | None = None):
        super().__init__(parent)
        self.themes, self.name_of, self.meta_of = themes or ActiveTheme(), name_of, meta_of
        self.plain_of = plain_of or (lambda index: False)
        self.column, self.view = 0, None
        self.symbol_role = symbol_role  #: read the symbol from this role instead of the cell text

    def ask(self, *_):
        """Ask for the names of the symbols the model holds in this delegate's column."""
        if self.view is None or sip.isdeleted(self.view):  # the model signals fire while it is torn down
            return
        model = self.view.model()
        if model is not None:
            request_names(str(model.index(r, self.column).data() or "") for r in range(model.rowCount()))

    def _name(self, index, symbol: str) -> str:
        return self.name_of(index, symbol) if self.name_of else NAMES.name(symbol)

    def paint(self, painter: QPainter, option, index):
        self.initStyleOption(option, index)
        symbol, option.text = option.text, ""
        if self.symbol_role is not None:
            symbol = str(index.data(self.symbol_role) or "")
        style = option.widget.style() if option.widget else None
        if style is not None:
            style.drawControl(QStyle.ControlElement.CE_ItemViewItem, option, painter, option.widget)
        t = self.themes.current
        selected = bool(option.state & QStyle.StateFlag.State_Selected)
        ink = option.palette.highlightedText().color() if selected else QColor(t.text)
        muted = QColor(ink) if selected else QColor(t.muted)
        if selected:
            muted.setAlphaF(0.8)
        rect = QRectF(option.rect).adjusted(PAD, 0, -PAD, 0)
        meta = self.meta_of(index, symbol) if self.meta_of else ""
        draw_symbol(painter, rect, symbol, self._name(index, symbol), option.font, ink, muted, meta,
                    self.plain_of(index))

    def sizeHint(self, option, index):
        hint = super().sizeHint(option, index)
        return QSize(max(hint.width() + 2 * PAD, CELL_WIDTH), max(hint.height(), ROW_HEIGHT))

    def helpEvent(self, event, view, option, index):
        if event is not None and index.isValid():
            symbol = str(index.data(self.symbol_role) if self.symbol_role is not None else index.data() or "")
            name = self._name(index, symbol)
            if name and event.type() == QEvent.Type.ToolTip:
                tip = f"{symbol}\n{name}" if self.plain_of(index) else symbol_tip(symbol, name)
                QToolTip.showText(event.globalPos(), tip, view)
                return True
        return super().helpEvent(event, view, option, index)


def install_symbol_column(view: QAbstractItemView, column: int, themes,
                          name_of: Callable | None = None, meta_of: Callable | None = None,
                          width: int | None = 220) -> SymbolDelegate:
    """Show ``column`` of a table (or the only column of a list) as two-line symbol rows: sets the
    delegate and the row height, asks for the names of what the model holds, repaints when they arrive."""
    delegate = SymbolDelegate(themes, view, name_of, meta_of)
    view._symbol_delegate = delegate  # keeps the Python subclass alive for as long as the view
    if hasattr(view, "setItemDelegateForColumn") and hasattr(view, "horizontalHeader"):
        view.setItemDelegateForColumn(column, delegate)
        view.verticalHeader().setDefaultSectionSize(ROW_HEIGHT)
        if width:
            head = view.horizontalHeader()
            head.setSectionResizeMode(column, QHeaderView.ResizeMode.Interactive)
            head.setMinimumSectionSize(min(width, 120))
            view.setColumnWidth(column, width)
    else:
        view.setItemDelegate(delegate)
    name_feed().changed.connect(view.viewport().update)
    model = view.model()
    if model is not None:
        delegate.column, delegate.view = column, view
        for signal in (model.modelReset, model.rowsInserted, model.layoutChanged):
            signal.connect(delegate.ask)  # a slot of the delegate: gone when the view is
    return delegate


class SymbolLabel(QWidget):
    """One symbol as the two-line row, for legends and cards. ``name`` overrides the resolver's."""

    def __init__(self, themes, symbol: str = "", name: str | None = None, parent=None):
        super().__init__(parent)
        self.themes, self._symbol, self._name = themes, symbol, name
        self.setMinimumHeight(LABEL_HEIGHT)
        self.setMinimumWidth(40)
        name_feed().changed.connect(self._changed)
        themes.changed.connect(self._repaint)  # a method: a lambda would outlive the label
        if symbol:
            request_names([symbol])

    def _repaint(self, _theme=None):
        self.update()

    @property
    def symbol(self) -> str:
        return self._symbol

    def name(self) -> str:
        return self._name if self._name is not None else NAMES.name(self._symbol)

    def set_symbol(self, symbol: str, name: str | None = None):
        self._symbol, self._name = symbol, name
        self.setToolTip(symbol_tip(symbol, self.name()) if self.name() else "")
        request_names([symbol])
        self.update()

    def _changed(self):
        self.setToolTip(symbol_tip(self._symbol, self.name()) if self.name() else "")
        self.update()

    def sizeHint(self):
        return QSize(180, LABEL_HEIGHT)

    def paintEvent(self, event):
        t = self.themes.current
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.TextAntialiasing)
        draw_symbol(p, QRectF(self.rect()), self._symbol, self.name(), self.font(), QColor(t.text),
                    QColor(t.muted))
        p.end()
