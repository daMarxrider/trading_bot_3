# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What every theme must get right on every page: plots that show the card under them, buttons
on a plot that read in every state, the chart toolbar sized to its tools (#376).

One window per built-in theme with every page opened; the widgets under test are found in it,
not listed, so a plot or a button added later is covered too.
"""

import pytest

QtCore = pytest.importorskip("PyQt6.QtCore")  # conftest has made Qt draw offscreen
QtGui = pytest.importorskip("PyQt6.QtGui")
QtWidgets = pytest.importorskip("PyQt6.QtWidgets")
pg = pytest.importorskip("pyqtgraph")
theme_mod = pytest.importorskip("tradebot.gui.theme")

QPoint, QRect = QtCore.QPoint, QtCore.QRect
QColor, QImage, QPainter, QRegion = QtGui.QColor, QtGui.QImage, QtGui.QPainter, QtGui.QRegion
QAbstractButton, QApplication = QtWidgets.QAbstractButton, QtWidgets.QApplication
QAbstractSpinBox, QComboBox, QLineEdit = (QtWidgets.QAbstractSpinBox, QtWidgets.QComboBox,
                                          QtWidgets.QLineEdit)
QFrame, QPushButton, QWidget = QtWidgets.QFrame, QtWidgets.QPushButton, QtWidgets.QWidget
BUILTIN, qcolor = theme_mod.BUILTIN, theme_mod.qcolor

THEMES = list(BUILTIN)


@pytest.fixture(scope="module")
def qapp():
    return QApplication.instance() or QApplication([])


@pytest.fixture(scope="module", params=THEMES)
def window(request, qapp, tmp_path_factory):
    """The main window in one theme, offline, every page opened once (as a user would)."""
    import socket

    import tradebot.economic
    import tradebot.news
    from tradebot.config import Settings
    from tradebot.gui import app as gui
    from tradebot.gui import motion
    from tradebot.gui.theme import ThemeManager

    def offline(*args, **kwargs):
        raise OSError("tests stay offline")

    home = tmp_path_factory.mktemp(f"window-{request.param}")
    with pytest.MonkeyPatch.context() as mp:
        # conftest's offline guards run per test; this window outlives them
        mp.setattr(socket.socket, "connect", offline)
        mp.setattr(gui, "warm_up", lambda engine, symbols: None)
        mp.setattr(gui.ChartView, "load", lambda self: None)
        mp.setattr(tradebot.news, "fetch_news", lambda *a, **k: [])
        mp.setattr(tradebot.news, "fetch_news_report", lambda *a, **k: ([], {}))
        mp.setattr(tradebot.economic, "fetch_feed", lambda: [])
        mp.setattr(motion, "reduced_motion", lambda *a, **k: False)  # not the test machine's bus
        mp.setattr(motion, "watch", lambda on_change: None)
        mp.setenv("TRADEBOT_CONFIG", str(home / "config.toml"))
        mp.setenv("XDG_CONFIG_HOME", str(home / "xdg"))
        win = gui.MainWindow(ThemeManager(user_dir=home / "themes"), request.param,
                             Settings(home / "settings.json"))
        win.resize(1440, 900)
        win.show()
        for nav in _pages(win):
            nav.click()
            qapp.processEvents()
        try:
            yield win
        finally:
            win.close()
            win.deleteLater()
            qapp.processEvents()


def _pages(win) -> list[QPushButton]:
    return [b for b in win.findChildren(QPushButton, "Nav") if b.isCheckable()]


def _open(win, page: str):
    next(b for b in _pages(win) if b.text() == page).click()
    QApplication.processEvents()


def _theme(win):
    return win.themes.current


def _card(t) -> QColor:
    """The colour a card shows: its (maybe translucent) fill over the window background."""
    panel, bg = qcolor(t.panel), QColor(t.bg)
    a = panel.alphaF()
    pairs = ((panel.red(), bg.red()), (panel.green(), bg.green()), (panel.blue(), bg.blue()))
    return QColor(*(round(c * a + b * (1 - a)) for c, b in pairs))


def _render(widget: QWidget, under: QColor) -> QImage:
    """``widget`` as it paints itself over a surface of colour ``under``."""
    image = QImage(widget.size(), QImage.Format.Format_ARGB32)
    image.fill(under)
    painter = QPainter(image)
    # QWidget's render: a plot's own (QGraphicsView's) draws only the scene
    QWidget.render(widget, painter, QPoint(), QRegion(), QWidget.RenderFlag.DrawChildren)
    painter.end()
    return image


def _pixels(image: QImage, rect: QRect, step: int = 3) -> list[QColor]:
    return [image.pixelColor(x, y) for y in range(rect.top(), rect.bottom() + 1, step)
            for x in range(rect.left(), rect.right() + 1, step)]


def _median(colors: list[QColor]) -> QColor:
    def mid(values):
        return sorted(values)[len(values) // 2]

    return QColor(mid([c.red() for c in colors]), mid([c.green() for c in colors]),
                  mid([c.blue() for c in colors]))


def _luminance(c: QColor) -> float:
    def lin(v):
        v /= 255
        return v / 12.92 if v <= 0.03928 else ((v + 0.055) / 1.055) ** 2.4

    return 0.2126 * lin(c.red()) + 0.7152 * lin(c.green()) + 0.0722 * lin(c.blue())


def _contrast(a: QColor, b: QColor) -> float:
    hi, lo = sorted((_luminance(a), _luminance(b)), reverse=True)
    return (hi + 0.05) / (lo + 0.05)


def _distance(a: QColor, b: QColor) -> int:
    return max(abs(a.red() - b.red()), abs(a.green() - b.green()), abs(a.blue() - b.blue()))


def _name(widget: QWidget) -> str:
    chain, w = [], widget
    while w is not None and len(chain) < 4:
        chain.append(type(w).__name__)
        w = w.parentWidget()
    return " < ".join(chain)


# -- plots ---------------------------------------------------------------------------------------


def test_the_window_has_the_plots_this_suite_checks(window):
    # the chart, depth, pairs (3), backtest, evolve, the basket, dividends: if this drops, the
    # window stopped building a page's plot and the checks below lost it without failing
    assert len(window.findChildren(pg.GraphicsView)) >= 15


def test_every_plot_shows_the_card_under_it(window):
    """A plot's background is its card's: the panel's fill, or see-through in a glass theme. A
    plot with neither gets Qt's light-grey default (the Pairs page in Rune Vibrancy and Liquid)."""
    t = _theme(window)
    card = _card(t)
    wrong = []
    for plot in window.findChildren(pg.GraphicsView):
        image = _render(plot, card)
        seen = _median(_pixels(image, image.rect(), step=5))
        if _distance(seen, card) > 24:
            wrong.append(f"{_name(plot)}: {seen.name()} on a {card.name()} card")
    assert not wrong, f"{t.name}: " + "; ".join(wrong)


# -- buttons on a plot ---------------------------------------------------------------------------


def _floating_buttons(win) -> list[QAbstractButton]:
    """Buttons drawn straight onto a plot (the chart's ↕ / log / vol, the backtest's)."""
    views = win.findChildren(pg.GraphicsView)
    return [b for view in views for b in view.findChildren(QAbstractButton)
            if b.parentWidget() is view]


def _states(button: QAbstractButton):
    checks = (False, True) if button.isCheckable() else (False,)
    return [(checked, enabled) for checked in checks for enabled in (True, False)]


def _inner(button: QAbstractButton) -> QRect:
    """The button minus its rounded corners and border, where only fill and label are."""
    inset = max(4, min(button.width(), button.height()) // 4)
    return button.rect().adjusted(inset, inset, -inset, -inset)


def test_buttons_on_a_plot_are_opaque_and_readable_in_every_state(window):
    """On, off, disabled, disabled while on: an opaque fill (a see-through one shows the dates on
    the axis under it) and a label at 3:1 against it."""
    t = _theme(window)
    buttons = _floating_buttons(window)
    assert len(buttons) >= 5  # the chart's three, the backtest's two
    wrong = []
    for button in buttons:
        before = (button.isChecked(), button.isEnabled())
        try:
            for checked, enabled in _states(button):
                button.blockSignals(True)
                button.setChecked(checked)
                button.setEnabled(enabled)
                button.blockSignals(False)
                state = f"{button.text()!r} {'on' if checked else 'off'}"
                state += "" if enabled else " disabled"
                inner = _inner(button)
                over_black = _pixels(_render(button, QColor("black")), inner, step=1)
                over_white = _pixels(_render(button, QColor("white")), inner, step=1)
                if any(_distance(a, b) > 2 for a, b in zip(over_black, over_white, strict=True)):
                    wrong.append(f"{state}: see-through")
                    continue
                fill = _median(over_black)
                label = max(over_black, key=lambda c: _contrast(c, fill))
                ratio = _contrast(label, fill)
                if ratio < 3.0:
                    wrong.append(f"{state}: label {label.name()} on {fill.name()} is {ratio:.1f}:1")
        finally:
            button.blockSignals(True)
            button.setChecked(before[0])
            button.setEnabled(before[1])
            button.blockSignals(False)
    assert not wrong, f"{t.name}: " + "; ".join(wrong)


# -- the chart's toolbar -------------------------------------------------------------------------


def _toolbar_controls(dock: QFrame) -> list[QWidget]:
    kinds = (QAbstractButton, QComboBox, QLineEdit, QAbstractSpinBox)
    return [w for w in dock.findChildren(QWidget) if isinstance(w, kinds) and w.isVisibleTo(dock)
            and not isinstance(w.parentWidget(), (QLineEdit, QAbstractSpinBox, QComboBox))]


@pytest.mark.parametrize("width", [3000, 1440, 1024])
def test_the_chart_toolbar_fits_its_tools_without_an_empty_band(window, width):
    """Wide enough for one row, the toolbar is one row tall; narrower, it wraps and grows. Never
    a tool cut off, never a band of empty glass under the tools (Liquid on a 4K monitor)."""
    _open(window, "Chart")
    window.resize(width, 900)
    QApplication.processEvents()
    QApplication.processEvents()  # Liquid places its floating glass one event later
    dock = window.findChild(QFrame, "ToolBarDock")
    controls = _toolbar_controls(dock)
    assert controls
    rects = [QRect(c.mapTo(dock, QPoint(0, 0)), c.size()) for c in controls]
    top, bottom = min(r.top() for r in rects), max(r.bottom() for r in rects)
    assert all(dock.rect().contains(r) for r in rects), f"{width}: a tool is cut off"
    band_above, band_below = top, dock.height() - 1 - bottom
    assert band_below <= band_above + 4, f"{width}: {band_below} px empty under the tools"
    if width == 3000:
        row = max(r.height() for r in rects)
        assert bottom - top < 2 * row, "one row fits, but the tools wrapped"
