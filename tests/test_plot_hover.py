# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Hover tooltips on every chart: the values under the cursor, without code per chart."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
import numpy as np
import pandas as pd
import pyqtgraph as pg
from PyQt6.QtCore import QEvent, QPoint, QPointF
from PyQt6.QtGui import QHelpEvent
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import QApplication, QToolTip

from tests import chart_tips
from tradebot.config import Settings
from tradebot.gui import app as gui
from tradebot.gui import plot_hover
from tradebot.gui.chart import ChartView, PlotAutoFit
from tradebot.gui.theme import ThemeManager


@pytest.fixture(scope="module")
def qapp():
    app = QApplication.instance() or QApplication([])
    plot_hover.install(app)
    return app


def _hover(view: pg.GraphicsView, at: QPoint) -> str:
    """Rest the cursor at ``at`` (viewport coordinates) until Qt asks for a tooltip: its text."""
    _hide()
    viewport = view.viewport()
    event = QHelpEvent(QEvent.Type.ToolTip, at, viewport.mapToGlobal(at))
    QApplication.sendEvent(viewport, event)
    return QToolTip.text() if QToolTip.isVisible() else ""


def _hide():
    """Hide the tooltip and wait out its fade, so the next read can't see the last one."""
    QToolTip.hideText()
    for _ in range(100):
        if not QToolTip.isVisible():
            return
        QTest.qWait(10)


def _centre(view: pg.GraphicsView, plot: pg.PlotItem) -> QPoint:
    return view.mapFromScene(plot.vb.sceneBoundingRect().center())


def _plot(qapp, **kw) -> pg.PlotWidget:
    w = pg.PlotWidget(**kw)
    w.resize(600, 400)
    w.show()
    qapp.processEvents()
    return w


def _days(n: int) -> np.ndarray:
    return pd.date_range("2025-01-01", periods=n, freq="D").as_unit("ns").asi8 / 1e9


# --- every chart in the app ------------------------------------------------------------------


def test_the_main_window_turns_on_chart_tooltips(qapp, tmp_path, monkeypatch):
    calls = []
    monkeypatch.setattr(plot_hover, "install", lambda *a: calls.append(a))
    monkeypatch.setattr(ChartView, "load", lambda self: None)
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "xdg"))
    win = gui.MainWindow(ThemeManager(user_dir=tmp_path / "themes"), "graphite",
                         Settings(tmp_path / "s.json"))
    try:
        assert calls, "MainWindow never calls plot_hover.install()"
    finally:
        win.close()
        win.deleteLater()


def test_the_source_scan_finds_every_chart_the_main_window_builds(qapp, tmp_path, monkeypatch):
    """The full-run verdict requires each chart from the source scan (chart_tips.source_charts)
    to be drawn and checked; this proves the scan misses none of the charts a real window has."""
    monkeypatch.setattr(ChartView, "load", lambda self: None)
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "xdg"))
    win = gui.MainWindow(ThemeManager(user_dir=tmp_path / "themes"), "graphite",
                         Settings(tmp_path / "s.json"))
    try:
        walked = set(chart_tips.app_charts(win))
        assert len(walked) >= 10, sorted(walked)  # found the app's charts, not an empty window
        known, unnamed = chart_tips.source_charts()
        assert unnamed == []
        assert walked - chart_tips.ALLOWED_OFF <= known, sorted(walked - known)
        for view in win.findChildren(pg.GraphicsView):
            key = chart_tips.chart_key(view)
            assert plot_hover.covered(view) or key in chart_tips.ALLOWED_OFF, f"{key}: tips off"
    finally:
        win.close()
        win.deleteLater()


@pytest.fixture
def zplot(qapp, tmp_path, monkeypatch):
    """An app chart (Pairs' z-score) to break on purpose; its result isn't counted as checked."""
    from tradebot.gui.pairs import PairView

    monkeypatch.setattr(chart_tips, "CHECKED", {})  # not what earlier test files recorded
    sites = set(chart_tips.SITES)
    view = PairView(None, ThemeManager(user_dir=tmp_path), [])
    view.zplot.resize(600, 400)
    days = _days(30)
    view.zplot.setXRange(days[0], days[-1], padding=0)  # as the page's auto-fit does with data
    yield view.zplot
    view.zplot.clear()  # leaves nothing for the check after this test
    view.zplot.setProperty(plot_hover.TIPS_OFF, None)
    chart_tips.SITES.clear()
    chart_tips.SITES.update(sites)
    view.deleteLater()


def test_the_check_passes_a_chart_whose_every_line_is_named(zplot):
    zplot.plot(_days(30), np.linspace(-2, 2, 30), name="z-score")
    zplot.addItem(pg.InfiniteLine(2, angle=0, name="short entry"))
    zplot.addItem(pg.InfiniteLine(_days(30)[5], angle=90, name="event"))
    assert chart_tips.check_view(zplot) == []
    assert chart_tips.CHECKED["PairView.zplot"] == {"z-score", "short entry", "event"}


def test_the_check_fails_an_unnamed_curve(zplot):
    zplot.plot(_days(30), np.linspace(-2, 2, 30))
    assert chart_tips.check_view(zplot) == [
        "PairView.zplot: a PlotDataItem is called '', which doesn't say which line a value "
        "belongs to"]


def test_the_check_fails_an_unnamed_reference_line(zplot):
    zplot.plot(_days(30), np.linspace(-2, 2, 30), name="z-score")
    zplot.addItem(pg.InfiniteLine(2, angle=0))
    assert chart_tips.check_view(zplot) == [
        "PairView.zplot: a InfiniteLine is called '', which doesn't say which line a value "
        "belongs to"]


@pytest.mark.parametrize("name", ["x", "1", "--", "PlotDataItem"])
def test_the_check_fails_a_name_that_doesnt_describe_the_line(zplot, name):
    zplot.plot(_days(30), np.linspace(-2, 2, 30), name=name)
    assert chart_tips.check_view(zplot) == [
        f"PairView.zplot: a PlotDataItem is called {name!r}, which doesn't say which line a value "
        "belongs to"]


def test_the_check_fails_two_lines_under_one_name(zplot):
    zplot.plot(_days(30), np.linspace(-2, 2, 30), name="z-score")
    zplot.plot(_days(30), np.linspace(2, -2, 30), name="z-score")
    problems = chart_tips.check_view(zplot)
    assert "PairView.zplot: more than one line is called 'z-score'" in problems
    assert any("shows it 2 times, not once" in p for p in problems)


def test_the_check_fails_an_item_the_tooltip_cant_read(zplot):
    zplot.plot(_days(30), np.linspace(-2, 2, 30), name="z-score")
    zplot.addItem(pg.ScatterPlotItem(_days(30), np.zeros(30)))
    assert chart_tips.check_view(zplot) == [
        "PairView.zplot: draws a ScatterPlotItem, which the tooltip can't read; teach "
        "gui/plot_hover.py to read it"]


def test_the_check_fails_a_chart_with_tooltips_off(zplot):
    zplot.plot(_days(30), np.linspace(-2, 2, 30), name="z-score")
    zplot.setProperty(plot_hover.TIPS_OFF, True)
    assert chart_tips.check_view(zplot) == ["PairView.zplot has its tooltips switched off"]


def test_a_tests_own_chart_inside_an_app_widget_is_not_checked(zplot):
    holder = zplot.parent()
    own = pg.PlotWidget(holder)  # made here, not by the GUI: no name, no attribute, still fine
    own.plot([0.0, 1.0], [1.0, 2.0])
    assert chart_tips.check_view(own) == []
    assert own not in [*chart_tips._live_views()]
    assert zplot in chart_tips._live_views()  # the page's own chart still is
    own.deleteLater()


def test_an_empty_chart_is_not_counted_as_checked(zplot):
    assert chart_tips.check_view(zplot) == []
    assert "PairView.zplot" not in chart_tips.CHECKED


def test_a_checked_line_records_the_source_line_that_drew_it(zplot):
    before = set(chart_tips.SITES)
    item = pg.PlotDataItem(_days(30), np.linspace(-2, 2, 30), name="z-score")
    item._tip_site = "pairs.py:1"  # as record_sites tags a line made in the GUI
    zplot.addItem(item)
    assert chart_tips.check_view(zplot) == []
    assert chart_tips.SITES - before == {"pairs.py:1"}


def test_the_check_hovers_a_curve_drawn_at_a_single_x_at_that_x(zplot):
    day = _days(30)[10]
    zplot.plot([day, day, day], [0.0, 1.0, 2.0], name="z-score")  # a step line's single riser
    assert chart_tips.check_view(zplot) == []
    assert "z-score" in chart_tips.CHECKED["PairView.zplot"]
    zplot.clear()
    zplot.plot([day], [1.0], name="z-score")  # one point
    assert chart_tips.check_view(zplot) == []


def test_the_check_fails_a_curve_the_chart_never_shows(zplot):
    days = _days(90)
    zplot.setLimits(xMax=days[29])  # the chart can't be moved past the 30th day
    zplot.plot(days[60:], np.linspace(-2, 2, 30), name="z-score")
    assert chart_tips.check_view(zplot) == [
        "PairView.zplot: 'z-score' is not in view, so it can't be hovered"]


def test_a_curve_zoomed_out_of_view_is_checked_on_the_fitted_chart(zplot):
    days = _days(90)
    zplot.plot(days[:30], np.linspace(-2, 2, 30), name="z-score")
    zplot.plot(days[60:], np.linspace(2, -2, 30), name="spread")  # beyond the shown 30 days
    box = zplot.getPlotItem().vb
    chart_tips._lay_out(zplot)  # the range as the check finds it, laid out
    shown = [list(r) for r in box.state["targetRange"]]
    assert chart_tips.check_view(zplot) == []
    assert chart_tips.CHECKED["PairView.zplot"] >= {"z-score", "spread"}
    assert [list(r) for r in box.state["targetRange"]] == shown  # and back to the zoom it had


def test_the_check_fails_a_level_with_nothing_to_list_it_with(zplot):
    zplot.addItem(pg.InfiniteLine(2, angle=0, name="short entry"))
    assert chart_tips.check_view(zplot) == [
        "PairView.zplot: the level 'short entry' has nothing to list it with: no curve or bar of "
        "its plot has data"]
    zplot.plot(_days(30), np.full(30, np.nan), name="z-score")  # a curve without data: the same
    assert chart_tips.check_view(zplot) == [
        "PairView.zplot: the level 'short entry' has nothing to list it with: no curve or bar of "
        "its plot has data"]
    zplot.clear()
    days = _days(90)
    zplot.setLimits(xMax=days[29])
    zplot.addItem(pg.InfiniteLine(2, angle=0, name="short entry"))
    zplot.plot(days[60:], np.linspace(-2, 2, 30), name="z-score")  # data, but never in view
    assert sorted(chart_tips.check_view(zplot)) == [
        "PairView.zplot: 'z-score' is not in view, so it can't be hovered",
        "PairView.zplot: the level 'short entry' has nothing to list it with: no curve or bar of "
        "its plot is in view"]


def test_refitting_a_linked_chart_for_the_check_leaves_it_and_its_partners_as_they_were(zplot):
    view = zplot.parent()
    while not hasattr(view, "prices"):
        view = view.parent()
    boxes = [p.getPlotItem().vb for p in (view.prices, view.zplot, view.chance)]
    assert boxes[1].linkedView(0) is boxes[0]  # the page ties the z-score to the prices' time
    days = _days(90)
    zplot.plot(days[:30], np.linspace(-2, 2, 30), name="z-score")
    zplot.plot(days[60:], np.linspace(2, -2, 30), name="spread")  # past the zoom: a refit
    view.prices.setXRange(days[5], days[10], padding=0)  # zoomed in, as a user would
    for plot in (view.prices, view.zplot, view.chance):
        chart_tips._lay_out(plot)
    shown = [b.viewRange() for b in boxes]
    links = [(b.linkedView(0), b.linkedView(1)) for b in boxes]
    assert chart_tips.check_view(zplot) == []
    assert chart_tips.CHECKED["PairView.zplot"] >= {"z-score", "spread"}
    assert [(b.linkedView(0), b.linkedView(1)) for b in boxes] == links
    assert [b.viewRange() for b in boxes] == shown
    view.prices.setXRange(days[1], days[3], padding=0)
    span = days[3] - days[1]  # still follows (by pixels: the plots differ a little in width)
    assert boxes[1].viewRange()[0] == pytest.approx(boxes[0].viewRange()[0], abs=span / 4)


def test_a_name_that_is_also_a_pyqtgraph_function_is_descriptive(zplot):
    assert hasattr(pg, "exit") and chart_tips.descriptive("exit")
    assert not chart_tips.descriptive("PlotDataItem")  # a pyqtgraph class
    zplot.plot(_days(30), np.linspace(-2, 2, 30), name="z-score")
    zplot.addItem(pg.InfiniteLine(0.5, angle=0, name="exit"))
    assert chart_tips.check_view(zplot) == []


def test_the_check_fails_a_row_without_a_value(zplot, monkeypatch):
    monkeypatch.setattr(plot_hover, "_y_label", lambda plot, y: "")
    zplot.plot(_days(30), np.linspace(-2, 2, 30), name="z-score")
    [problem] = chart_tips.check_view(zplot)
    assert problem.startswith("PairView.zplot: hovering 'z-score' shows no value: ")


def test_the_check_fails_a_tooltip_without_a_date(zplot, monkeypatch):
    monkeypatch.setattr(plot_hover, "_x_label", lambda plot, x: "")
    zplot.plot(_days(30), np.linspace(-2, 2, 30), name="z-score")
    [problem] = chart_tips.check_view(zplot)
    assert problem.startswith("PairView.zplot: the tooltip of 'z-score' has no date or category: ")


def test_the_check_fails_a_line_outside_every_plot_area(zplot):
    zplot.plot(_days(30), np.linspace(-2, 2, 30), name="z-score")
    stray = pg.PlotDataItem(_days(30), np.zeros(30), name="spread")
    zplot.scene().addItem(stray)
    try:
        assert "PairView.zplot: a PlotDataItem sits outside every plot area" in \
            chart_tips.check_view(zplot)
    finally:
        zplot.scene().removeItem(stray)


def test_the_check_fails_an_app_chart_not_held_in_an_attribute(zplot):
    holder = zplot.parent()
    lonely = pg.PlotWidget(holder)
    lonely._tip_site = "pairs.py:1"  # as record_sites tags a chart made in the GUI
    lonely.plot(_days(30), np.linspace(-2, 2, 30), name="z-score")
    try:
        assert chart_tips.check_view(lonely) == [
            f"a chart in {type(holder).__name__} isn't held in an attribute, so the check can't "
            "tell which one it is"]
    finally:
        lonely._tip_site = None  # no longer the app's: the check after this test leaves it
        lonely.deleteLater()


def test_the_check_fails_cells_whose_hover_text_says_nothing(zplot):
    plot = zplot.getPlotItem()
    plot.hover_text = lambda point: ""
    zplot.addItem(pg.ImageItem(np.zeros((4, 4))))
    try:
        assert chart_tips.check_view(zplot) == [
            "PairView.zplot: hovering its ImageItem gives a headed tooltip with a value on only 0 "
            "of 81 points"]
    finally:
        del plot.hover_text


def test_the_check_fails_unnamed_bars(zplot):
    days = _days(30)
    zplot.addItem(pg.BarGraphItem(x=days, height=np.ones(30), width=43200))
    assert chart_tips.check_view(zplot) == [
        "PairView.zplot: a BarGraphItem is called '', which doesn't say which line a value "
        "belongs to"]


def test_a_chart_class_of_the_gui_built_by_a_test_is_an_app_chart(qapp):
    made_here = type("Received", (pg.PlotWidget,), {"__module__": "tradebot.gui.fake"})()
    try:
        assert chart_tips._from_app(made_here)
        assert not chart_tips._from_app(pg.PlotWidget())  # a test's own plain chart is not
    finally:
        made_here.deleteLater()


UNNAMED = ("PairView.zplot: a PlotDataItem is called '', which doesn't say which line a value "
           "belongs to")


def _unnamed_pairs_chart(tmp_path):
    """A Pairs page whose z-score chart draws an unnamed curve, shown on its data's range."""
    from tradebot.gui.pairs import PairView

    view = PairView(None, ThemeManager(user_dir=tmp_path), [])
    days = _days(30)
    view.zplot.plot(days, np.linspace(-2, 2, 30))
    view.zplot.setXRange(days[0], days[-1], padding=0)
    return view


def _flush_deletes():
    QApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)
    QApplication.processEvents()


def test_a_chart_the_test_deletes_is_still_checked(qapp, tmp_path):
    from PyQt6 import sip

    watch = chart_tips.Watch().start()  # as the after-test fixture runs one around every test
    view = _unnamed_pairs_chart(tmp_path)
    zplot = view.zplot
    view.deleteLater()
    _flush_deletes()
    assert sip.isdeleted(zplot)  # gone before the test's end, the after-test check can't see it
    assert watch.finish() == [UNNAMED]


def test_a_chart_the_test_closes_is_checked_before_it_is_gone(qapp, tmp_path):
    from PyQt6 import sip

    watch = chart_tips.Watch().start()
    view = _unnamed_pairs_chart(tmp_path)
    zplot = view.zplot
    view.close()
    zplot.clear()  # as a page may tidy up after closing: the check saw the chart as closed
    view.deleteLater()
    _flush_deletes()
    assert sip.isdeleted(zplot)
    assert watch.finish() == [UNNAMED]


def test_a_chart_the_test_drops_lives_until_it_is_checked(qapp, tmp_path):
    import gc
    import weakref

    watch = chart_tips.Watch().start()
    gone = weakref.ref(_unnamed_pairs_chart(tmp_path))  # no reference left after this line
    gc.collect()
    assert gone() is not None  # held by the watch, not destroyed with the last reference
    assert watch.finish() == [UNNAMED]
    gc.collect()
    assert gone() is None  # and released after the check


def _named_pairs_chart(tmp_path):
    from tradebot.gui.pairs import PairView

    view = PairView(None, ThemeManager(user_dir=tmp_path), [])
    days = _days(30)
    view.zplot.plot(days, np.linspace(-2, 2, 30), name="z-score")
    view.zplot.setXRange(days[0], days[-1], padding=0)
    return view


LOST = ("PairView.zplot: destroyed during the test without a Close or DeferredDelete event (a "
        "parent dropped, sip.delete), so its tooltips were never checked; close it, deleteLater() "
        "it, or keep it until the test ends")


def test_a_chart_destroyed_with_a_dropped_parent_fails_as_never_checked(qapp, tmp_path):
    from PyQt6 import sip
    from PyQt6.QtWidgets import QWidget

    watch = chart_tips.Watch().start()
    view = _named_pairs_chart(tmp_path)  # drawn while the page is a window of its own
    zplot = view.zplot
    holder = QWidget()
    view.setParent(holder)  # the holder owns it now
    del view, holder  # the holder goes, and the page with it, without any event
    assert sip.isdeleted(zplot)
    assert watch.finish() == [LOST]


def test_a_chart_deleted_by_sip_fails_as_never_checked(qapp, tmp_path):
    from PyQt6 import sip

    watch = chart_tips.Watch().start()
    view = _named_pairs_chart(tmp_path)
    zplot = view.zplot
    sip.delete(view)
    assert sip.isdeleted(zplot)
    assert watch.finish() == [LOST]


def test_a_chart_redrawn_with_set_data_is_held_too(qapp, tmp_path):
    """A chart alive before the test (a module's) that the test only redraws is held as well."""
    view = _named_pairs_chart(tmp_path)
    curve = view.zplot.getPlotItem().listDataItems()[0]
    watch = chart_tips.Watch().start()
    curve.setData(_days(30), np.linspace(2, -2, 30))
    try:
        assert id(view) in watch.kept and id(view.zplot) in watch.kept
    finally:
        assert watch.finish() == []


def test_a_page_is_checked_when_python_asks_to_delete_it(qapp, tmp_path):
    """deleteLater() and dropping the last reference leaves Qt holding the page without its Python
    attributes (its charts' names) until the deletion runs, if nothing else holds it (an empty
    chart isn't held): the check runs at deleteLater(), while the names are still there."""
    watch = chart_tips.Watch().start()
    view = _unnamed_pairs_chart(tmp_path)
    view.deleteLater()
    assert watch.problems == [UNNAMED]  # checked at the call, before any event ran
    del view
    _flush_deletes()  # Qt deletes it now; unchanged since that check, it isn't checked twice
    assert watch.finish() == [UNNAMED]


# --- the source scans ----------------------------------------------------------------------------


def _scan(tmp_path, source: str) -> list[str]:
    path = tmp_path / "page.py"
    path.write_text(source, encoding="utf-8")
    return [p.split(": ", 1)[1] for p in chart_tips.unnamed_lines(path)]


def test_the_readout_is_read_into_named_values():
    muted = "#888888"

    def span(colour, text):
        return f"<span style='color:{colour}'>{text}</span>"

    html = "&nbsp;&nbsp;".join([span("#eeeeee", "BTC/USDT · 1d"), span(muted, "O") + span("#0f0", "93,564"),
                                span(muted, "C") + span("#0f0", "93,600"), span("#0f0", "+36 (+0.04%)")])
    html += "<br>" + " ".join([span(muted, "bbands 20 2"), span(muted, "upper"), span("#f00", "101.2"),
                               span(muted, "lower"), span("#00f", "98.8")])
    html += "<br>" + " ".join([span(muted, "macd 12 26 9"), span(muted, "hist"), span(muted, "-0.0123")])
    html += "<br>" + " ".join([span(muted, "rsi 14"), span("#ff0", "–")])
    html += "<br>" + " ".join([span(muted, "rsi_threshold 14 33 66"), span("#0f0", "buy")])
    assert chart_tips._Readout(html, muted).entries == [
        ("O", "93,564"), ("C", "93,600"), ("bbands 20 2 upper", "101.2"), ("bbands 20 2 lower", "98.8"),
        ("macd 12 26 9 hist", "-0.0123"), ("rsi 14", "–")]


@pytest.fixture
def price_chart(qapp, tmp_path):
    from tradebot.indicators.builtin import RSI, Bollinger
    from tests.conftest import make_ohlc

    themes = ThemeManager(user_dir=tmp_path)
    chart = ChartView(None, themes, ["TEST"])
    chart.resize(1100, 800)
    chart._loaded("BTC/USDT", make_ohlc(300))
    chart.indicators = [Bollinger(), RSI()]
    chart.redraw()
    before = dict(chart_tips.CHECKED)
    yield chart
    chart.price.clear()  # nothing left for the check after this test
    chart.df = None
    chart_tips.CHECKED.clear()
    chart_tips.CHECKED.update(before)
    chart.deleteLater()


def test_the_readout_check_passes_the_chart_page_and_names_what_it_verified(price_chart):
    assert chart_tips.check_view(price_chart.canvas) == []
    assert chart_tips.CHECKED["ChartView.canvas"] >= {
        "O", "H", "L", "C", "bbands 20 2 upper", "bbands 20 2 middle", "bbands 20 2 lower", "rsi 14"}


def test_the_readout_check_fails_a_line_the_readout_doesnt_name(price_chart):
    from tradebot.gui.chart import Curve

    price_chart.price.addItem(Curve(price_chart._x, price_chart.df.close.to_numpy(), name="stray"))
    assert chart_tips.check_view(price_chart.canvas) == [
        "ChartView.canvas: a Curve has no readout_names, so the readout can't name its value"]


def test_the_readout_check_fails_a_name_the_readout_doesnt_show_once(price_chart):
    pane = price_chart.panes[0]
    rsi = next(i for i in pane.vb.addedItems if getattr(i, "readout_names", None))
    rsi.readout_names = ("rsi 14 value",)  # a name the readout doesn't use
    problems = chart_tips.check_view(price_chart.canvas)
    assert len(problems) == 1 and problems[0].startswith(
        "ChartView.canvas: the readout shows 'rsi 14 value' 0 times, not once")


@pytest.mark.parametrize("source, found", [
    ("import pyqtgraph as pg\nw.plot(x, y, name='z-score')\n", []),
    ("import pyqtgraph as pg\nw.plot(x, y)\n", ["w.plot(...) has no name="]),
    ("import pyqtgraph as pg\nw.plot(x, y, name='')\n", ["w.plot(...) is named ''"]),
    ("import pyqtgraph as pg\nw.plot(x, y, name=None)\n", ["w.plot(...) is named None"]),
    ("import pyqtgraph as pg\nw.plot(x, y, **kw)\n",
     ["w.plot(...) passes **kwargs, so its name can't be checked"]),
    ("import pyqtgraph as pg\nw.addItem(pg.InfiniteLine(2))\n", ["pg.InfiniteLine(...) has no name="]),
    ("import pyqtgraph as graph\nw.addItem(graph.BarGraphItem(x=x))\n",
     ["graph.BarGraphItem(...) has no name="]),
    ("from pyqtgraph import PlotDataItem as Line\nw.addItem(Line(x, y))\n",
     ["Line(...) has no name="]),
    ("import pyqtgraph as pg\nLine = pg.InfiniteLine\nw.addItem(Line(2))\n",
     ["Line(...) has no name="]),
    ("import pyqtgraph as pg\nplot.addLine(y=2)\n", ["plot.addLine(...) has no name="]),
    ("import pyqtgraph as pg\ndef draw(w):\n    for label, c in (('fast', 1), ('', 2)):\n"
     "        w.plot(x, c, name=label)\n", ["w.plot(...) is named '' in one of its loop's cases"]),
    ("import pyqtgraph as pg\ndef draw(w):\n    for label in ('fast', 'slow'):\n"
     "        w.plot(x, y, name=label)\n", []),
    # the names come from the loop around the call, not another loop binding the same name
    ("import pyqtgraph as pg\ndef draw(w):\n    for label in ('', 'x'):\n        pass\n"
     "    for label in ('fast', 'slow'):\n        w.plot(x, y, name=label)\n", []),
])
def test_the_source_scan_finds_every_unnamed_line(tmp_path, source, found):
    assert _scan(tmp_path, source) == found


def test_a_method_call_wrapped_across_lines_is_found_where_it_runs(tmp_path):
    """The running frame reports the ``.plot`` part of ``(w\\n .plot(...))``, the scan the
    call's start: the frame's position is matched to the innermost drawing call around it."""
    import sys

    path = tmp_path / "page.py"
    source = ("import pyqtgraph as pg\n"
              "def draw(w, x, y):\n"
              "    return (w\n"
              "            .plot(x, pg.InfiniteLine(2, name='entry'), name='z-score'))\n")
    path.write_text(source, encoding="utf-8")
    frames = []

    class Chart:
        def plot(self, *args, **kwargs):
            frames.append(sys._getframe(1))

    namespace = {"__name__": "page"}
    exec(compile(source.replace("pg.InfiniteLine(2, name='entry')", "y"), str(path), "exec"),
         namespace)
    namespace["draw"](Chart(), 1, 2)
    [frame] = frames
    sites = {where for _, where, _ in chart_tips._draw_calls(path)}
    assert sites == {"page.py:3:12", "page.py:4:21"}
    assert chart_tips._draw_site(path, *chart_tips._position(frame)) == "page.py:3:12"
    assert chart_tips._draw_site(path, 4, 30) == "page.py:4:21"  # inside the inner call


def test_every_line_the_gui_can_draw_is_given_a_name():
    """The run-time check sees the lines tests draw; this sees every place that can draw one, so a
    line shown only in a rare case (a validation curve, a stop level) can't go unnamed either."""
    unnamed = [line for path in chart_tips.gui_files() if chart_tips._scanned(path)
               for line in chart_tips.unnamed_lines(path)]
    assert unnamed == []


def test_the_source_scan_names_each_chart_and_fails_an_anonymous_one(tmp_path):
    path = tmp_path / "page.py"
    path.write_text(
        "import pyqtgraph as pg\n"
        "class Page:\n"
        "    def __init__(self):\n"
        "        self.perf = pg.PlotWidget()\n"
        "        self.fan = make()\n"
        "        lonely = pg.PlotWidget()\n"
        "def make():\n"
        "    w = pg.PlotWidget()\n"
        "    return w\n"
        "class Received(pg.PlotWidget):\n"
        "    pass\n", encoding="utf-8")
    assert chart_tips.source_charts([path]) == (
        {"Page.perf", "Page.fan", "Received"}, ["page.py:6"])


def test_the_source_scan_takes_methods_that_return_a_chart_and_only_those(tmp_path):
    path = tmp_path / "page.py"
    path.write_text(
        "import pyqtgraph as pg\n"
        "class Page:\n"
        "    def __init__(self, lay):\n"
        "        self.a = self._make()\n"
        "        self.b = self._fill(lay)\n"
        "    def _make(self):\n"
        "        return pg.PlotWidget()\n"
        "    def _fill(self, lay):\n"
        "        lay.addWidget(pg.PlotWidget())\n"  # built here, but never returned
        "        return\n", encoding="utf-8")
    assert chart_tips.source_charts([path]) == ({"Page.a"}, ["page.py:9"])


def test_the_source_scan_finds_subclasses_of_chart_subclasses_in_other_files(tmp_path):
    (tmp_path / "base.py").write_text(
        "import pyqtgraph as pg\nclass Base(pg.PlotWidget):\n    pass\n", encoding="utf-8")
    (tmp_path / "child.py").write_text(
        "from base import Base\nclass Child(Base):\n    pass\nclass Grandchild(Child):\n"
        "    pass\n", encoding="utf-8")
    keys, unnamed = chart_tips.source_charts(sorted(tmp_path.glob("*.py")))
    assert keys == {"Base", "Child", "Grandchild"} and unnamed == []


def test_only_the_chart_page_may_switch_tooltips_off(tmp_path):
    (tmp_path / "chart.py").write_text("w.setProperty(plot_hover.TIPS_OFF, True)\n", "utf-8")
    (tmp_path / "views.py").write_text("w.setProperty(plot_hover.TIPS_OFF, True)\n", "utf-8")
    (tmp_path / "pairs.py").write_text("w.plot(x, y, name='z')\n", "utf-8")
    files = sorted(tmp_path.glob("*.py"))
    assert chart_tips.tips_off_outside_the_chart_page(files) == ["views.py: uses TIPS_OFF"]
    assert chart_tips.tips_off_outside_the_chart_page() == []


def test_a_full_run_lists_every_chart_and_line_no_test_verified():
    worker1 = {"checked": ["B.plot"], "sites": ["views.py:2:4"]}
    worker2 = {"checked": [], "sites": []}
    known, sites = {"A.plot", "B.plot"}, {"views.py:1:4", "views.py:2:4"}
    assert chart_tips.verdict([worker1, worker2], known, sites, ["page.py:6"]) == [
        "page.py:6: a chart the check can't name (not self.<attr> = ..., nor returned by the "
        "function making it)",
        "chart A.plot: no test drew it with data", "views.py:1:4: no test drew a line here"]
    worker2 = {"checked": ["A.plot"], "sites": ["views.py:1:4"]}
    assert chart_tips.verdict([worker1, worker2], known, sites, []) == []


def _run(**changes):
    """A full run under pytest-xdist with two workers, changed by ``changes``."""
    from types import SimpleNamespace

    option = SimpleNamespace(collectonly=False, setuponly=False, setupplan=False, keyword="",
                             markexpr="", deselect=None, lf=False, stepwise=False)
    for name in list(changes):
        if hasattr(option, name):
            setattr(option, name, changes.pop(name))
    ids = {"tests/test_a.py::t1", "tests/test_b.py::t2"}
    run = {"option": option, "exitstatus": 0, "every_file": {"test_a.py", "test_b.py"},
           "collected": ids, "ran": set(ids), "files": {"test_a.py", "test_b.py"}, "workers": 2,
           "states": 2}
    return chart_tips.Run(**{**run, **changes})


@pytest.mark.parametrize("changes, reason", [
    ({}, None),
    ({"exitstatus": 1}, None),  # failed tests still give a verdict
    ({"collectonly": True}, "nothing ran"),
    ({"setuponly": True}, "nothing ran"),
    ({"setupplan": True}, "nothing ran"),
    ({"exitstatus": 2}, "the run ended with exit status 2"),  # Ctrl-C
    ({"exitstatus": 3}, "the run ended with exit status 3"),
    ({"keyword": "depth"}, "tests were selected"),
    ({"markexpr": "slow"}, "tests were selected"),
    ({"deselect": ["tests/test_a.py::t1"]}, "tests were selected"),
    ({"lf": True}, "tests were selected"),
    ({"files": {"test_a.py"}}, "not every test file was collected"),
    ({"ran": {"tests/test_a.py::t1"}}, "not every collected test ran"),  # -x
    ({"collected": set(), "ran": set()}, "not every collected test ran"),
    ({"states": 1}, "1 pytest-xdist worker(s) sent no result"),
])
def test_only_a_full_run_gets_a_verdict(changes, reason):
    assert chart_tips.partial_reason(_run(**changes)) == reason


# --- what the tooltip says ---------------------------------------------------------------------


def test_curves_on_a_time_axis_show_the_date_and_each_named_value(qapp):
    w = _plot(qapp, axisItems={"bottom": pg.DateAxisItem()})
    x = _days(30)
    w.plot(x, np.arange(30.0) * 10 + 100, name="Portfolio")
    w.plot(x, np.arange(30.0) + 50, name="Benchmark")
    plot = w.getPlotItem()
    plot.vb.setRange(xRange=(x[0], x[-1]), padding=0)
    qapp.processEvents()
    at = w.mapFromScene(plot.vb.mapViewToScene(QPointF(x[10], 120)))
    text = _hover(w, at)
    assert "2025-01-11" in text
    assert "Portfolio: 200" in text and "Benchmark: 60" in text
    w.close()


def test_a_percent_plot_marks_its_values(qapp):
    w = _plot(qapp)
    w.plot([0, 1, 2], [1.5, 2.5, 3.5], name="return")
    w.getPlotItem().hover_suffix = " %"
    qapp.processEvents()
    at = w.mapFromScene(w.getPlotItem().vb.mapViewToScene(QPointF(1, 2.5)))
    assert "return: 2.5" in _hover(w, at) and " %" in QToolTip.text()
    w.close()


def test_bars_show_their_category_and_name(qapp):
    w = _plot(qapp)
    w.addItem(pg.BarGraphItem(x=[0, 1, 2], height=[3.0, 7.0, 5.0], width=0.6, name="Net"))
    w.getAxis("bottom").setTicks([[(0, "Jan"), (1, "Feb"), (2, "Mar")]])
    w.setXRange(-0.6, 2.6, padding=0)
    w.setYRange(0, 8, padding=0)
    qapp.processEvents()
    vb = w.getPlotItem().vb
    text = _hover(w, w.mapFromScene(vb.mapViewToScene(QPointF(1.1, 1))))
    assert "Feb" in text and "Net: 7" in text
    # between the bars: nothing to read, no tooltip
    assert _hover(w, w.mapFromScene(vb.mapViewToScene(QPointF(1.5, 1)))) == ""
    w.close()


def test_a_log_scale_shows_real_values_not_exponents(qapp, tmp_path):
    w = _plot(qapp)
    fit = PlotAutoFit(w, Settings(tmp_path / "s.json"), "k", log_key="log")
    fit.log_button.setChecked(True)
    x = np.arange(20.0)
    y = 100 * 1.2 ** x
    w.plot(x, y, name="value")
    fit.set_data(x, [y])
    qapp.processEvents()
    at = w.mapFromScene(w.getPlotItem().vb.mapViewToScene(QPointF(10, np.log10(y[10]))))
    text = _hover(w, at)
    assert "value: 619" in text, text  # 100 * 1.2 ** 10 = 619.2
    w.close()


def test_beyond_the_data_there_is_no_tooltip_and_a_static_one_comes_back(qapp):
    w = _plot(qapp)
    w.setToolTip("What this chart means")
    w.plot([0, 1, 2], [1.0, 2.0, 3.0], name="a")
    w.setXRange(0, 10, padding=0)
    qapp.processEvents()
    vb = w.getPlotItem().vb
    # off the data the chart's own explanation shows, as before
    off_data = _hover(w, w.mapFromScene(vb.mapViewToScene(QPointF(8, 2))))
    assert off_data in ("", "What this chart means")
    text = _hover(w, w.mapFromScene(vb.mapViewToScene(QPointF(1, 2))))
    assert "a: 2" in text and "What this chart means" in text  # values first, the explanation after
    w.close()


def test_the_tooltip_follows_the_cursor_and_hides_off_the_data(qapp):
    from PyQt6.QtCore import Qt
    from PyQt6.QtGui import QMouseEvent

    w = _plot(qapp)
    w.plot([0, 1, 2, 3], [10.0, 20.0, 30.0, 40.0], name="a")
    w.setXRange(0, 8, padding=0)
    qapp.processEvents()
    vb = w.getPlotItem().vb

    def move(x):
        at = QPointF(w.mapFromScene(vb.mapViewToScene(QPointF(x, 20))))
        QApplication.sendEvent(w.viewport(), QMouseEvent(
            QEvent.Type.MouseMove, at, w.viewport().mapToGlobal(at), Qt.MouseButton.NoButton,
            Qt.MouseButton.NoButton, Qt.KeyboardModifier.NoModifier))

    assert "a: 20" in _hover(w, w.mapFromScene(vb.mapViewToScene(QPointF(1, 20))))
    move(3)
    assert QToolTip.isVisible() and "a: 40" in QToolTip.text()
    move(7)
    QTest.qWait(400)  # the tooltip fades out
    assert not QToolTip.isVisible()
    w.close()


def _at(w, x: float, y: float, px: float = 0.0) -> QPoint:
    """Viewport point of (x, y), ``px`` pixels to the right."""
    vb = w.getPlotItem().vb
    return w.mapFromScene(vb.mapViewToScene(QPointF(x, y))) + QPoint(round(px), 0)


def test_a_line_drawn_at_a_single_x_is_named_within_a_few_pixels(qapp):
    w = _plot(qapp)
    w.plot([5.0, 5.0, 5.0], [0.0, 3.0, 3.0], name="bids, total size")  # a book with one bid level
    w.setXRange(0, 10, padding=0)
    w.setYRange(0, 4, padding=0)
    qapp.processEvents()
    for px in (0, -4, 4):
        assert "bids, total size: 3" in _hover(w, _at(w, 5, 2, px)), px  # the amount, not the 0
    assert _hover(w, _at(w, 5, 2, 20)) == ""  # well off it
    w.clear()
    w.plot([5.0], [2.0], name="one point")
    qapp.processEvents()
    assert "one point: 2" in _hover(w, _at(w, 5, 2, 3))
    w.close()


def test_a_curve_drawn_right_to_left_reaches_half_a_step_past_both_ends(qapp):
    w = _plot(qapp)
    w.plot([4.0, 3.0, 2.0, 1.0, 0.0], [40.0, 30.0, 20.0, 10.0, 0.0], name="falling")
    w.setXRange(-2, 6, padding=0)
    w.setYRange(0, 50, padding=0)
    qapp.processEvents()
    assert "falling: 40" in _hover(w, _at(w, 4.4, 20))
    assert "falling: 0" in _hover(w, _at(w, -0.4, 20))
    assert _hover(w, _at(w, 4.7, 20)) == "" and _hover(w, _at(w, -0.7, 20)) == ""
    w.close()


def test_a_step_line_shows_what_it_holds_on_each_side_of_a_riser(qapp):
    from tradebot.gui.depth import outward

    w = _plot(qapp)
    prices = np.array([100.0, 99.0, 98.0])  # bids, from the best one outward (falling)
    x, y = outward(prices, np.array([1.0, 3.0, 6.0]), 97.0)
    w.plot(x, y, name="bids")
    w.setXRange(96, 101, padding=0)
    w.setYRange(0, 7, padding=0)
    qapp.processEvents()
    # 1 is held from 100 down to 99, 3 from 99 down to 98: just either side of the riser at 99
    assert "bids: 1" in _hover(w, _at(w, 99.05, 2))
    assert "bids: 3" in _hover(w, _at(w, 98.95, 2))
    assert "bids: 1" in _hover(w, _at(w, 99.95, 2))  # inside the best bid, not the 0 it starts at
    w.close()


def test_of_a_fan_of_runs_only_the_one_nearest_the_cursor_is_listed(qapp):
    w = _plot(qapp)
    x = np.arange(5.0)
    for i, level in enumerate((10.0, 20.0, 30.0), 1):
        w.plot(x, np.full(5, level), name=f"run {i}").hover_group = "runs"
    w.plot(x, np.full(5, 21.0), name="median")
    w.setXRange(0, 4, padding=0)
    w.setYRange(0, 40, padding=0)
    qapp.processEvents()
    rows = _hover(w, _at(w, 2, 29)).removesuffix("</qt>").split("<br>")
    assert rows[1:] == ["median: 21.0", "run 3: 30.0"], rows
    assert "run 1: 10.0" in _hover(w, _at(w, 2, 9))
    w.close()


def test_the_check_hovers_each_run_of_a_fan_on_the_run_itself(zplot):
    days = _days(30)
    for i in range(1, 4):
        zplot.plot(days, np.linspace(-i, i, 30) + i, name=f"run {i}").hover_group = "runs"
    assert chart_tips.check_view(zplot) == []
    assert chart_tips.CHECKED["PairView.zplot"] >= {"run 1", "run 2", "run 3"}


def test_reference_lines_are_named_with_the_data_but_never_alone(qapp):
    w = _plot(qapp)
    w.plot([0, 1, 2], [1.0, 2.0, 3.0], name="z-score")
    w.addItem(pg.InfiniteLine(2.5, angle=0, name="short entry"))
    w.addItem(pg.InfiniteLine(1, angle=90, name="event"))
    w.setXRange(0, 10, padding=0)
    w.setYRange(0, 4, padding=0)
    qapp.processEvents()
    vb = w.getPlotItem().vb
    rows = _hover(w, w.mapFromScene(vb.mapViewToScene(QPointF(1, 2)))).split("<br>")
    assert rows[1:] == ["z-score: 2.00", "event: 1.00", "short entry: 2.50</qt>"], rows
    assert _hover(w, w.mapFromScene(vb.mapViewToScene(QPointF(8, 2)))) == ""  # past the data
    w.close()


def test_a_chart_with_its_own_readout_can_turn_tooltips_off(qapp):
    w = _plot(qapp)
    w.plot([0, 1, 2], [1.0, 2.0, 3.0], name="a")
    w.setProperty(plot_hover.TIPS_OFF, True)
    qapp.processEvents()
    assert _hover(w, w.mapFromScene(w.getPlotItem().vb.mapViewToScene(QPointF(1, 2)))) == ""
    w.close()


def test_the_monthly_heatmap_names_the_hovered_month_and_its_return():
    from tradebot.gui.views import _heat_cell

    table = pd.DataFrame([[0.032, -0.011], [np.nan, 0.05]], index=[2024, 2025],
                         columns=["Jan", "Feb"])
    assert _heat_cell(table, QPointF(0.5, 0.5)) == "<b>Jan 2024</b><br>▲ +3.2 %"
    assert "▼ -1.1 %" in _heat_cell(table, QPointF(1.2, 0.4))
    assert _heat_cell(table, QPointF(0.5, 1.5)) == ""  # no value that month
    assert _heat_cell(table, QPointF(3, 0.5)) == ""  # off the grid
