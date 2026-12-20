# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Several chart panels on the chart page (#334): grids, the active panel, links, layouts."""

import math
import os
from types import SimpleNamespace

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtCore import QPoint, Qt
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import QApplication, QLineEdit, QToolButton

from tradebot.config import Settings
from tradebot.gui.chart import ChartView
from tradebot.gui.chart_panels import (
    FOLLOW_SYMBOL_KEY,
    FOLLOW_TF_KEY,
    LINK_TIME_KEY,
    ChartPanels,
)
from tradebot.gui.sidebar import OPEN_KEY
from tradebot.gui.theme import ThemeManager
from tradebot.indicators import INDICATORS

from .conftest import assert_usable, make_ohlc

GRIDS = [(c, r) for c in (1, 2, 3) for r in (1, 2, 3)]
EMPTY = {"indicators": [], "signal": None, "line": False}


class Engine:
    """Candles at once, from the "disk cache", so a load needs no thread."""

    def __init__(self):
        self.loads = []

    def peek(self, symbol, tf, **k):
        self.loads.append((symbol, tf))
        return make_ohlc(300, seed=len(symbol))

    def get_ohlc(self, symbol, tf, **k):
        return make_ohlc(300, seed=len(symbol))


@pytest.fixture
def env(tmp_path, monkeypatch):
    monkeypatch.setattr("tradebot.gui.news.NewsPanel.refresh", lambda self: None)  # offline
    app = QApplication.instance() or QApplication([])
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("graphite")
    engine = Engine()
    pages = []

    def make(settings=None, size=(1440, 900)):
        def panel(**kw):
            return ChartView(engine, themes, ["AAA"], settings, **kw)

        page = ChartPanels(themes, settings, panel)
        page.resize(*size)
        page.show()
        page.load()
        app.processEvents()
        pages.append(page)
        return page

    def settings(sidebar_open=False):
        s = Settings(tmp_path / "settings.json")
        s.set(OPEN_KEY, sidebar_open)
        return s

    yield SimpleNamespace(make=make, app=app, engine=engine, settings=settings, themes=themes,
                          reopen=lambda: Settings(tmp_path / "settings.json"))
    for page in pages:
        page.close()
        page.deleteLater()
    app.processEvents()


def chrome_shown(page):
    return [p for p in page.panels if p.toolbar.isVisible() or p.tool_rail.isVisible()]


def panels_button(page) -> QToolButton:
    return next(b for b in page.active.toolbar.findChildren(QToolButton) if b.text() == "Panels")


def click(app, panel):
    viewport = panel.canvas.viewport()
    at = QPoint(viewport.width() // 2, viewport.height() // 2)
    QTest.mousePress(viewport, Qt.MouseButton.LeftButton, pos=at)
    QTest.mouseRelease(viewport, Qt.MouseButton.LeftButton, pos=at)
    app.processEvents()


@pytest.mark.parametrize(("cols", "rows"), GRIDS)
def test_every_grid_shows_its_panels_with_one_toolbar(env, cols, rows):
    page = env.make()
    page.set_grid(cols, rows)
    env.app.processEvents()
    assert len(page.visible_panels()) == cols * rows == len(page.panels)
    assert all(p.isVisible() and p.df is not None for p in page.panels)  # new ones load at once
    assert chrome_shown(page) == [page.active]  # the toolbar and rail of the active panel only
    assert_usable(panels_button(page))


def test_new_panels_copy_the_active_chart(env):
    page = env.make()
    page.active.symbol.setText("BBBB")
    page.active.tf.setCurrentText("4h")
    page.active.indicators = [INDICATORS.get("rsi")()]
    page.set_grid(2, 1)
    new = page.panels[1]
    assert new.symbol.text() == "BBBB" and new.tf.currentText() == "4h"
    assert [i.name for i in new.indicators] == ["rsi"]
    assert new.indicators[0] is not page.active.indicators[0]


def test_a_click_on_a_panel_makes_it_active(env):
    page = env.make()
    page.set_grid(2, 2)
    env.app.processEvents()
    target = page.panels[3]
    click(env.app, target)
    assert page.active is target
    assert chrome_shown(page) == [target]
    assert page.tf is target.tf  # what the app asks of "the chart" goes to the active panel
    assert target.frame.property("state") == "active"
    assert {p.frame.property("state") for p in page.panels if p is not target} == {"idle"}


def test_the_sidebar_follows_the_active_panel(env):
    page = env.make(env.settings(sidebar_open=True))
    page.set_grid(2, 1)
    other = page.panels[1]
    other.open_symbol("CCC")
    assert page.panels[0].watchlists.charted != "CCC"  # an inactive panel leaves the sidebar
    page.activate(other)
    assert other.watchlists.charted == "CCC" and other.news.symbol == "CCC"
    assert other.sidebar is page.panels[0].sidebar  # one sidebar for all panels


def test_closing_panels_keeps_the_first_and_hands_back_the_active_role(env):
    page = env.make()
    page.set_grid(3, 3)
    page.activate(page.panels[8])
    first = page.panels[0]
    page.set_grid(1, 1)
    assert page.panels == [first] and page.active is first
    assert chrome_shown(page) == [first]
    assert first.frame.property("state") == ""  # one chart: no panel border


def test_time_is_linked_by_default(env):
    page = env.make()
    assert page.link_actions[LINK_TIME_KEY].isChecked()
    page.set_grid(2, 1)
    a, b = page.panels
    a.price.vb.setXRange(a._x[100], a._x[150], padding=0)
    lo, hi = b.price.vb.viewRange()[0]
    assert lo == pytest.approx(a._x[100]) and hi == pytest.approx(a._x[150])

    a.hovered.emit(float(a._x[120]), 115.0, 0.25)  # the cursor's time and price show in the other panel
    vline, hline = b._cross[b.price]
    assert b._hover == 120 and vline.isVisible() and vline.value() == pytest.approx(b._x[120])
    assert hline.isVisible() and hline.value() == pytest.approx(115.0)  # same symbol: the same price
    a.hovered.emit(math.nan, math.nan, math.nan)  # the cursor left: the lines stay, the values go back to the last bar
    assert b._hover is None and vline.isVisible() and hline.isVisible()


def test_on_another_symbol_the_horizontal_line_is_at_the_same_height(env):
    page = env.make()
    page.set_grid(2, 1)
    a, b = page.panels
    b.open_symbol("OTHER")
    a.hovered.emit(float(a._x[120]), 115.0, 0.25)
    hline = b._cross[b.price][1]
    y0, y1 = b.price.vb.viewRange()[1]
    assert hline.isVisible() and hline.value() == pytest.approx(y0 + 0.25 * (y1 - y0))
    a.hovered.emit(float(a._x[120]), math.nan, math.nan)  # cursor over an indicator pane: no price to show
    assert not hline.isVisible() and b._cross[b.price][0].isVisible()


def test_unlinking_removes_the_other_crosshairs(env):
    page = env.make()
    page.set_grid(2, 1)
    a, b = page.panels
    a.hovered.emit(float(a._x[120]), 115.0, 0.25)
    page.link_actions[LINK_TIME_KEY].setChecked(False)
    assert not any(line.isVisible() for pair in b._cross.values() for line in pair)
    assert b._hover is None


def test_unlinked_panels_keep_their_own_time(env):
    page = env.make()
    page.set_grid(2, 1)
    page.link_actions[LINK_TIME_KEY].setChecked(False)
    a, b = page.panels
    before = b.price.vb.viewRange()[0]
    a.price.vb.setXRange(a._x[100], a._x[150], padding=0)
    assert b.price.vb.viewRange()[0] == pytest.approx(before)
    a.hovered.emit(float(a._x[120]), 115.0, 0.25)
    assert b._hover is None


def test_other_timeframes_keep_their_zoom_and_line_up_the_end(env):
    page = env.make()
    page.set_grid(2, 1)
    a, b = page.panels
    b.tf.setCurrentText("1w")
    env.app.processEvents()
    b.price.vb.setXRange(b._x[200], b._x[250], padding=0)  # zoomed in: room to scroll back
    lo, hi = b.price.vb.viewRange()[0]
    span = hi - lo
    a.price.vb.setXRange(a._x[100], a._x[150], padding=0)
    lo, hi = b.price.vb.viewRange()[0]
    assert hi == pytest.approx(a._x[150]) and hi - lo == pytest.approx(span)


def test_symbol_and_timeframe_dont_follow_by_default(env):
    page = env.make()
    assert not page.link_actions[FOLLOW_SYMBOL_KEY].isChecked()
    assert not page.link_actions[FOLLOW_TF_KEY].isChecked()
    page.set_grid(2, 1)
    page.active.open_symbol("ZZZ")
    page.active.tf.setCurrentText("1h")
    assert page.panels[1].symbol.text() == "AAA" and page.panels[1].tf.currentText() == "1d"


@pytest.mark.parametrize("key", [FOLLOW_SYMBOL_KEY, FOLLOW_TF_KEY])
def test_following_the_active_panel(env, key):
    page = env.make()
    page.set_grid(3, 1)
    page.link_actions[key].setChecked(True)
    page.active.open_symbol("ZZZ")
    page.active.tf.setCurrentText("1h")
    for other in page.panels[1:]:
        assert (other.symbol.text() == "ZZZ") == (key == FOLLOW_SYMBOL_KEY)
        assert (other.tf.currentText() == "1h") == (key == FOLLOW_TF_KEY)
    env.engine.loads.clear()
    page.panels[2].open_symbol("QQQ")  # an inactive panel leads nobody
    assert {s for s, _ in env.engine.loads} == {"QQQ"}


def test_turning_follow_on_catches_up_at_once(env):
    page = env.make()
    page.set_grid(2, 1)
    page.active.open_symbol("ZZZ")
    assert page.panels[1].symbol.text() == "AAA"
    page.link_actions[FOLLOW_SYMBOL_KEY].setChecked(True)
    assert page.panels[1].symbol.text() == "ZZZ"


def test_links_are_settings(env):
    page = env.make(env.settings())
    page.link_actions[LINK_TIME_KEY].setChecked(False)
    page.link_actions[FOLLOW_TF_KEY].setChecked(True)
    again = env.make(env.reopen())
    assert not again.link_actions[LINK_TIME_KEY].isChecked()
    assert again.link_actions[FOLLOW_TF_KEY].isChecked()
    assert not again.link_actions[FOLLOW_SYMBOL_KEY].isChecked()


def test_the_layout_comes_back_on_the_next_start(env):
    page = env.make(env.settings())
    page.set_grid(2, 3)
    fifth = page.panels[4]
    fifth.open_symbol("EEE")
    fifth.tf.setCurrentText("1h")
    fifth.indicators = [INDICATORS.get("rsi")()]
    fifth.redraw()
    page.activate(fifth)

    again = env.make(env.reopen())
    assert again.grid == (2, 3) and len(again.panels) == 6
    restored = again.panels[4]
    assert again.active is restored
    assert restored.symbol.text() == "EEE" and restored.tf.currentText() == "1h"
    assert [i.name for i in restored.indicators] == ["rsi"]
    assert again.panels[0].symbol.text() == "AAA"


def test_a_loadout_keeps_the_panels(env):
    page = env.make(env.settings())
    page.set_grid(2, 1)
    page.panels[1].open_symbol("FFF")
    page.panels[1].tf.setCurrentText("4h")
    page.active.loadouts.save("two", page.with_panels(dict(EMPTY)))
    page.set_grid(1, 1)
    page.active.apply_loadout("two")
    assert page.grid == (2, 1)
    assert page.panels[1].symbol.text() == "FFF" and page.panels[1].tf.currentText() == "4h"
    assert page.panels[1].df is not None


def test_save_current_loadout_adds_the_panels_only_with_several(env, monkeypatch):
    page = env.make(env.settings())
    ask = "tradebot.gui.dialogs.get_text"
    monkeypatch.setattr(ask, lambda *a, **k: ("mine", True))
    page.active.save_current_loadout()
    assert "panels" not in page.active.loadouts.all()["mine"]
    page.set_grid(1, 2)
    monkeypatch.setattr(ask, lambda *a, **k: ("grid", True))
    page.active.save_current_loadout()
    assert page.active.loadouts.all()["grid"]["panels"]["grid"] == [1, 2]


def test_a_loadout_without_panels_only_changes_the_active_panel(env):
    page = env.make(env.settings())
    page.set_grid(2, 1)
    page.active.loadouts.save("rsi", {**EMPTY, "indicators": [{"name": "rsi", "params": {}}]})
    page.activate(page.panels[1])
    page.active.apply_loadout("rsi")
    assert page.grid == (2, 1)
    assert [i.name for i in page.panels[1].indicators] == ["rsi"]
    assert page.panels[0].indicators == []


@pytest.mark.parametrize("theme", ["graphite", "paper"])
def test_controls_fit_at_the_minimum_window_size(env, theme):
    # the page inside the 1024 x 640 window: minus the navigation and the status bar
    page = env.make(size=(1024 - 200, 640 - 60))
    page.themes.apply(theme)
    page.set_grid(3, 3)
    env.app.processEvents()
    button = panels_button(page)
    assert_usable(button)
    page.menu.popup(button.mapToGlobal(button.rect().bottomLeft()))
    env.app.processEvents()
    for cell in page.picker.cells.values():
        assert_usable(cell)
    page.menu.close()


def test_panels_on_the_same_symbol_share_their_drawings(env):
    page = env.make(env.settings())
    page.set_grid(2, 1)
    a, b = page.panels
    b.tf.setCurrentText("1w")
    a._add_level(110.0)
    assert [s["kind"] for s in b.drawing_specs()] == ["hline"]
    b._add_level(120.0)  # saving b's drawings keeps the one made in a
    assert sorted(s["price"] for s in a.drawing_specs()) == [110.0, 120.0]
    stored = env.reopen().get(ChartView.DRAWINGS_KEY)["AAA"]
    assert sorted(s["price"] for s in stored) == [110.0, 120.0]


def test_hovering_a_cell_previews_the_layout(env):
    page = env.make()
    page.set_grid(2, 1)
    page.menu.popup(panels_button(page).mapToGlobal(QPoint(0, 0)))
    env.app.processEvents()
    page.picker._watch.stop()  # offscreen there is no cursor over the cells: it would "leave" at once
    page.picker.cells[(3, 2)].defaultAction().hover()  # the cursor enters a cell
    env.app.processEvents()
    assert page.grid == (2, 1) and len(page.panels) == 2  # nothing changes until a click
    assert len(page._ghosts) == 4 and all(g.isVisible() for g in page._ghosts)  # 6 slots: 2 charts, 4 new
    assert all(p.isVisible() for p in page.panels)
    assert "2 × 1 → 3 × 2" in page.picker.caption.text()

    page.picker.cells[(1, 1)].defaultAction().hover()  # fewer: the panels that would close go
    env.app.processEvents()
    assert page._ghosts == [] and page.panels[0].isVisible() and not page.panels[1].isVisible()

    page.picker._check_left()  # the cursor left the cells: the layout comes back
    env.app.processEvents()
    assert page._ghosts == [] and all(p.isVisible() for p in page.panels)
    assert page.picker.caption.text().startswith("2 × 1 ·")

    page.picker.cells[(3, 3)].defaultAction().hover()
    page.menu.close()  # so does closing the menu
    env.app.processEvents()
    assert page._ghosts == [] and all(p.isVisible() for p in page.panels) and page.grid == (2, 1)


def test_clicking_a_previewed_cell_applies_it(env):
    page = env.make()
    page.menu.popup(panels_button(page).mapToGlobal(QPoint(0, 0)))
    env.app.processEvents()
    page.picker._watch.stop()
    cell = page.picker.cells[(2, 2)]
    cell.defaultAction().hover()
    cell.click()
    env.app.processEvents()
    assert page.grid == (2, 2) and len(page.panels) == 4 and page._ghosts == []
    assert all(p.isVisible() and p.df is not None for p in page.panels)


# -- the Liquid theme: the chart under floating glass (#373) ---------------------------------------


def _in_page(page, widget):
    return widget.geometry().translated(widget.parentWidget().mapTo(page, QPoint(0, 0)))


def _settle(app):
    for _ in range(3):  # the insets follow the layout one event loop later
        app.processEvents()


@pytest.mark.parametrize("size", [(1250, 860), (830, 600)])  # the page at 1440x900 and 1024x640
def test_liquid_floats_the_rail_and_sidebar_beside_the_chart(env, size):
    page = env.make(env.settings(sidebar_open=True), size=size)
    env.themes.apply("liquid")
    _settle(env.app)
    chart, sidebar = page.active, page.active.sidebar
    plot = _in_page(page, chart)
    assert plot.intersects(page.rail_frame.geometry())  # the chart runs on under the rail
    assert not plot.intersects(page.bar_dock.geometry())  # but starts below the toolbar
    assert not plot.intersects(sidebar.geometry())  # and its price axis is never under glass
    assert chart._inset >= page.rail_frame.geometry().right()
    buttons = [*page.bar_dock.findChildren(QToolButton), *page.rail_frame.findChildren(QToolButton)]
    for button in buttons:
        if button.isVisibleTo(page) and not isinstance(button.parentWidget(), QLineEdit):
            assert_usable(button)  # (a field's own icons are part of the field)
    for button in (chart.fit_btn, chart.log_btn, chart.vol_btn):  # out from under the rail
        corner = button.geometry().translated(chart.canvas.mapTo(page, QPoint(0, 0)))
        assert not corner.intersects(page.rail_frame.geometry())


def test_glass_lets_the_first_candle_out_and_goes_with_the_theme(env):
    page = env.make(env.settings())
    chart = page.active
    before = chart.price.vb.state["limits"]["xLimits"][0]
    env.themes.apply("liquid")
    _settle(env.app)
    # the first candle can be panned out from under the rail
    assert chart.price.vb.state["limits"]["xLimits"][0] < before
    env.themes.apply("graphite")
    _settle(env.app)
    assert not page.floating and chart._inset == 0
    assert chart.price.vb.state["limits"]["xLimits"][0] == pytest.approx(before)
    assert page.layout().indexOf(page.bar_dock) == 0  # the toolbar is back above the charts
    assert page.rail_frame.objectName() == "ChartFrame"


@pytest.mark.parametrize("grid", [(1, 2), (2, 2)])
def test_charts_added_under_liquid_stay_below_the_glass(env, grid):
    page = env.make(env.settings())
    env.themes.apply("liquid")
    _settle(env.app)
    grids = []
    page.grid_changed.connect(lambda: grids.append(page.grid))
    page.set_grid(*grid)
    _settle(env.app)
    assert grids == [grid]  # the window puts the new charts under the glass on this (#373)
    rail = page.rail_frame.geometry()
    for y in (rail.top() + 5, rail.center().y(), rail.bottom() - 5):
        hit = page.childAt(rail.center().x(), y)
        assert hit is page.rail_frame or page.rail_frame.isAncestorOf(hit)  # not a new chart
    page.preview_grid((3, 2))  # the faint previews too
    hit = page.childAt(rail.center().x(), rail.bottom() - 5)
    assert hit is page.rail_frame or page.rail_frame.isAncestorOf(hit)
    page.preview_grid(None)


def test_a_category_button_opens_the_floating_sidebar_to_its_width(env):
    page = env.make(env.settings(sidebar_open=False))
    env.themes.apply("liquid")
    _settle(env.app)
    sidebar = page.active.sidebar
    narrow = sidebar.width()
    sidebar.show_category(sidebar.keys[0])  # not the toggle: opened all the same
    _settle(env.app)
    assert sidebar.is_open and sidebar.width() > narrow
    assert sidebar.width() == sidebar.sizeHint().width()


def test_the_first_candle_limit_follows_the_charts_width(env):
    page = env.make(env.settings())
    env.themes.apply("liquid")
    _settle(env.app)
    chart = page.active
    wide = chart.price.vb.state["limits"]["xLimits"][0]
    page.resize(900, 700)
    _settle(env.app)
    narrow = chart.price.vb.state["limits"]["xLimits"][0]
    assert narrow != pytest.approx(wide)  # the inset is the same px, a larger share of the time
    env.themes.apply("graphite")


def test_a_panel_dragged_by_its_grip_swaps_places_and_the_first_keeps_the_sidebar(env):
    from PyQt6.QtCore import QEvent, QPointF
    from PyQt6.QtGui import QMouseEvent

    page = env.make()
    page.set_grid(2, 1)
    QApplication.processEvents()
    first, second = page.panels
    assert first.grip.isVisibleTo(page) and second.grip.isVisibleTo(page)

    def send(kind, panel, target):
        local = QPointF(target.mapTo(panel.grip, target.rect().center()))
        released = kind == QEvent.Type.MouseButtonRelease
        buttons = Qt.MouseButton.NoButton if released else Qt.MouseButton.LeftButton
        event = QMouseEvent(kind, local, QPointF(target.mapToGlobal(target.rect().center())),
                            Qt.MouseButton.LeftButton, buttons, Qt.KeyboardModifier.NoModifier)
        return page.eventFilter(panel.grip, event)

    send(QEvent.Type.MouseButtonPress, first, first.grip)
    send(QEvent.Type.MouseMove, first, second)
    assert second.frame.property("drop") is True
    send(QEvent.Type.MouseButtonRelease, first, second)
    assert page.panels == [second, first] and not second.frame.property("drop")
    assert page.grid_layout.itemAtPosition(0, 0).widget() is second
    assert page.layout_state()["panels"][0] == second.session_state()
    page.set_grid(1, 1)  # the first panel stays, wherever it was dragged
    assert page.panels == [first] and page.owner is first
    assert not first.grip.isVisibleTo(page)  # one chart: nothing to move


@pytest.mark.parametrize("theme", ["graphite", "paper", "extra", "neon"])
def test_every_theme_has_the_ticker_strip_over_the_charts(env, theme):
    page = env.make(env.settings(), size=(830, 600))  # the page at the minimum window size
    env.themes.apply(theme)
    _settle(env.app)
    strip, chart = page.ticker, page.active
    assert strip.isVisibleTo(page) and not page.floating
    top = _in_page(page, strip)
    assert top.bottom() < _in_page(page, chart).top()  # above the charts, never over them
    assert not top.intersects(page.rail_frame.geometry())  # and beside the rail
    env.themes.apply("liquid")  # floating there, and back in its place after
    _settle(env.app)
    assert strip.isVisibleTo(page) and page.floating
    env.themes.apply(theme)
    _settle(env.app)
    assert strip.isVisibleTo(page) and _in_page(page, strip).bottom() < _in_page(page, chart).top()
