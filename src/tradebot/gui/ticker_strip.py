# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The ticker strip (#373): the first symbols of the shown watchlist as pills over the charts, in
every theme. In Liquid they float as small glass lenses that swell and tint up or down when a
price moves; elsewhere the price takes the colour for a moment.

The prices are the watchlist's: the strip asks it to load the quotes of its own symbols (more
often than the list itself does, while the strip is on screen) and follows its ``quoted`` signal.
"""

from __future__ import annotations

from PyQt6.QtCore import QSize, Qt, QTimer, pyqtSignal
from PyQt6.QtGui import QMouseEvent
from PyQt6.QtWidgets import QFrame, QHBoxLayout, QLabel, QWidget

from tradebot.gui.common import change_colour, change_parts
from tradebot.gui.theme import ThemeManager

MAX_PILLS = 8
PILL_WIDTH = 168  #: px a pill needs: symbol, price and change side by side
PILL_GAP = 10
REFRESH_MS = 30 * 1000  #: the strip's symbols' quotes, while it's shown
TINT_MS = 700  #: how long a lens stays tinted after a tick
TINT_ALPHA = 0.38


def short_name(symbol: str) -> str:
    """``BTC/USDT`` -> ``BTC``: the strip has room for the base only; stocks stay as they are."""
    return symbol.split("/")[0]


def tick_direction(before: float | None, after: float) -> int:
    """+1 when the price rose, -1 when it fell, 0 for no change or the first price."""
    if before is None or after == before:
        return 0
    return 1 if after > before else -1


def _rgba(color: str, alpha: float) -> tuple[float, float, float, float]:
    from tradebot.gui.theme import qcolor

    c = qcolor(color)
    return c.redF(), c.greenF(), c.blueF(), alpha


class TickerPill(QFrame):
    """One symbol: base, price and day change (a triangle and the colour). A click charts it."""

    clicked = pyqtSignal(str)

    def __init__(self, parent=None):
        super().__init__(parent, objectName="TickerLens")
        self.symbol = ""
        self.setAttribute(Qt.WidgetAttribute.WA_Hover)
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        self.name = QLabel(objectName="TickerName")
        self.price = QLabel(objectName="TickerPrice")
        self.change = QLabel(objectName="TickerChange")
        lay = QHBoxLayout(self)
        lay.setContentsMargins(14, 8, 14, 8)
        lay.setSpacing(10)
        lay.addWidget(self.name)
        lay.addStretch(1)
        lay.addWidget(self.price)
        lay.addWidget(self.change)
        # ends a tick's tint; one per pill, so a second tick restarts it, and it goes with the pill
        self.untint = QTimer(self, singleShot=True, interval=TINT_MS)
        self.untint.timeout.connect(self._untint)

    def _untint(self):
        self.price.setStyleSheet("")
        lens = self.lens()
        if lens is not None:
            lens.tint = None
            lens.update()  # at calm and off nothing else repaints it

    def mouseReleaseEvent(self, event: QMouseEvent):
        super().mouseReleaseEvent(event)
        inside = self.rect().contains(event.position().toPoint())
        if event.button() == Qt.MouseButton.LeftButton and inside:
            self.clicked.emit(self.symbol)

    def lens(self):
        """The glass under this pill, while the Liquid theme has given it one."""
        from tradebot.gui.liquid import GlassLens

        return self.findChild(GlassLens)


class TickerStrip(QWidget):
    """The pills in a row; as many as fit, up to :data:`MAX_PILLS`. All exist from the start (the
    glass is put under them once), the ones that don't fit are hidden."""

    open_symbol = pyqtSignal(str)

    def __init__(self, watchlists, themes: ThemeManager, parent=None):
        super().__init__(parent)
        self.watchlists, self.themes = watchlists, themes
        self.pills = [TickerPill(self) for _ in range(MAX_PILLS)]
        self._last: dict[str, float] = {}  # symbol -> the price shown, to tell a tick's direction
        lay = QHBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(PILL_GAP)
        # the strip never widens the window: it shows as many pills as its width holds (count())
        lay.setSizeConstraint(QHBoxLayout.SizeConstraint.SetNoConstraint)
        for pill in self.pills:
            pill.clicked.connect(self.open_symbol)
            lay.addWidget(pill, 1)
        self.timer = QTimer(self, interval=REFRESH_MS, timeout=self.refresh)
        watchlists.quoted.connect(self._quoted)
        watchlists.changed.connect(self.fill)
        watchlists.selector.currentTextChanged.connect(lambda _: self.fill())
        themes.changed.connect(lambda _: self.fill())
        self.fill()

    def minimumSizeHint(self) -> QSize:
        return QSize(PILL_WIDTH, super().minimumSizeHint().height())

    def count(self) -> int:
        """How many pills fit the strip's width."""
        return max(1, min(MAX_PILLS, (self.width() + PILL_GAP) // (PILL_WIDTH + PILL_GAP)))

    def symbols(self) -> list[str]:
        return self.watchlists.symbols()[: self.count()]

    def fill(self):
        shown = self.symbols()
        for i, pill in enumerate(self.pills):
            pill.symbol = shown[i] if i < len(shown) else ""
            pill.setVisible(bool(pill.symbol))
            if pill.symbol:
                pill.setToolTip(f"{pill.symbol}: open on the chart")
                self._show(pill)

    def _show(self, pill: TickerPill):
        from tradebot.gui.watchlists import fmt_price

        t = self.themes.current
        pill.name.setText(short_name(pill.symbol))
        quote = self.watchlists.quotes.get(pill.symbol)
        if quote is None:
            pill.price.setText("\N{EN DASH}")
            pill.change.setText("")
            return
        last, change, _ = quote
        pill.price.setText(fmt_price(last))
        if change is None:
            pill.change.setText("")
            return
        mark, figure = change_parts(change)
        pill.change.setText(f"{mark} {figure.lstrip('+-')}".strip())
        pill.change.setStyleSheet(f"color: {change_colour(change, t)};")

    def resizeEvent(self, event):
        super().resizeEvent(event)
        shown = sum(1 for p in self.pills if p.symbol)
        if shown != min(self.count(), len(self.watchlists.symbols())):
            self.fill()

    def showEvent(self, event):
        super().showEvent(event)
        self.timer.start()
        self.refresh()

    def hideEvent(self, event):
        super().hideEvent(event)
        self.timer.stop()

    def refresh(self):
        for symbol in self.symbols():
            self.watchlists.load_quote(symbol)

    def _quoted(self, symbol: str):
        pill = next((p for p in self.pills if p.symbol == symbol and p.isVisible()), None)
        last = self.watchlists.quotes[symbol][0]
        direction = tick_direction(self._last.get(symbol), last)
        self._last[symbol] = last
        if pill is None:
            return
        self._show(pill)
        if direction:
            self._tick(pill, direction)

    def _tick(self, pill: TickerPill, direction: int):
        """The pill's glass swells and takes the up or down colour for a moment, as does its
        price."""
        t = self.themes.current
        color = t.up if direction > 0 else t.down
        pill.price.setStyleSheet(f"color: {color};")
        pill.untint.start()
        lens = pill.lens()
        if lens is None:
            return
        if lens.controller.motion == "full":  # calm and off: the tint only (#373)
            lens.pulse = 1.0
        lens.tint = _rgba(color, TINT_ALPHA)
        lens.update()
