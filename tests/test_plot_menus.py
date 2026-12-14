# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""pyqtgraph's right-click menu of a plot is built on the first right-click, and is the full menu (#354)."""

import pytest

pytest.importorskip("PyQt6")
pg = pytest.importorskip("pyqtgraph")

from PyQt6.QtCore import QEvent, Qt  # noqa: E402
from PyQt6.QtTest import QTest  # noqa: E402
from PyQt6.QtWidgets import QApplication, QMenu  # noqa: E402

import tradebot.gui.common  # noqa: E402, F401  (installs the lazy menus, as for every page with a plot)
from tradebot.gui.plot_menus import LazyViewBoxMenu  # noqa: E402

from .conftest import wait_for  # noqa: E402


@pytest.fixture
def plot():
    app = QApplication.instance() or QApplication([])
    widget = pg.PlotWidget()
    widget.plot([1, 3, 2, 4])
    widget.resize(400, 300)
    widget.show()
    app.processEvents()
    yield widget
    widget.close()
    widget.deleteLater()
    QApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)


def test_the_menu_waits_for_the_first_right_click(plot):
    menu = plot.getPlotItem().vb.menu
    assert isinstance(menu, LazyViewBoxMenu) and not menu.built


def test_right_click_opens_the_full_menu(plot):
    QTest.mouseClick(plot.viewport(), Qt.MouseButton.RightButton, pos=plot.viewport().rect().center())
    assert wait_for(lambda: isinstance(QApplication.activePopupWidget(), QMenu), 3000)
    popup = QApplication.activePopupWidget()
    try:
        texts = [a.text() for a in popup.actions() if a.text()]
        for entry in ("View All", "X axis", "Y axis", "Mouse Mode", "Plot Options"):
            assert entry in texts, texts
        options = next(a.menu() for a in popup.actions() if a.text() == "Plot Options")
        assert [a.text() for a in options.actions()] == [
            "Transforms", "Downsample", "Average", "Alpha", "Grid", "Points"]
        assert plot.getPlotItem().vb.menu.built
    finally:
        popup.close()


def test_view_all_from_the_menu_still_works(plot):
    vb = plot.getPlotItem().vb
    vb.setRange(xRange=(100, 200), yRange=(100, 200), padding=0)
    vb.menu.viewAll.trigger()  # the real menu's action, built on demand
    (x0, x1), _ = vb.viewRange()
    assert x0 <= 0 and x1 >= 3


def test_a_built_backtest_lab_has_no_plot_menu_or_calendar_yet(tmp_path):
    """The gain can't quietly go away: building a page with plots and date fields builds neither menus
    nor calendars."""
    from pyqtgraph.graphicsItems.ViewBox.ViewBoxMenu import ViewBoxMenu

    from tradebot.gui.common import _Calendar
    from tradebot.gui.theme import ThemeManager
    from tradebot.gui.views import BacktestView

    app = QApplication.instance() or QApplication([])

    def built():
        return sum(isinstance(w, (ViewBoxMenu, _Calendar)) for w in QApplication.allWidgets())

    before = built()
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("dark")
    lab = BacktestView(None, themes, ["TEST"])
    lab.show()
    app.processEvents()
    try:
        menus = [item.vb.menu for item in lab.findChildren(pg.PlotWidget) for item in [item.getPlotItem()]]
        assert menus and all(isinstance(m, LazyViewBoxMenu) and not m.built for m in menus)
        assert built() == before
    finally:
        lab.close()
        lab.deleteLater()
        QApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)


def test_without_the_private_pyqtgraph_name_plots_keep_their_own_menus(monkeypatch, caplog):
    """pyqtgraph isn't pinned: if a version moves the menu class, the app still starts, with eager menus."""
    from tradebot.gui import plot_menus

    module = plot_menus.importlib.import_module("pyqtgraph.graphicsItems.ViewBox.ViewBox")
    monkeypatch.delattr(module, "ViewBoxMenu")
    assert plot_menus.install() is False
    assert "built with their plots" in caplog.text

    def missing(name):
        raise ImportError(name)

    monkeypatch.setattr(plot_menus.importlib, "import_module", missing)
    assert plot_menus.install() is False
