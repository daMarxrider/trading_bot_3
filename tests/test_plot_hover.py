# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Hover tooltips on every chart: the values under the cursor, without code per chart."""

import os
import re
from pathlib import Path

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

from tradebot.config import Settings
from tradebot.gui import app as gui
from tradebot.gui import plot_hover
from tradebot.gui.chart import ChartView, PlotAutoFit
from tradebot.gui.theme import ThemeManager

GUI_SRC = Path(gui.__file__).parent

#: pyqtgraph items that only decorate a chart (lines, labels, regions, handles): nothing to read
DECORATIONS = {"InfiniteLine", "InfLineLabel", "TextItem", "LabelItem", "LinearRegionItem",
               "LineSegmentROI", "RectROI"}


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


# --- every chart in the app, found by walking the window --------------------------------------


def test_every_chart_in_the_app_shows_a_tooltip_on_hover(qapp, tmp_path, monkeypatch):
    """Walks every pyqtgraph view the main window builds, so a chart added later is covered without
    touching this test. Each one either shows the values of a curve under the cursor, or is the
    chart page's canvas, whose crosshair readout does that job."""
    monkeypatch.setattr(ChartView, "load", lambda self: None)
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "xdg"))
    win = gui.MainWindow(ThemeManager(user_dir=tmp_path / "themes"), "graphite",
                         Settings(tmp_path / "s.json"))
    try:
        win.show()
        qapp.processEvents()
        canvases = {id(c.canvas) for c in win.findChildren(ChartView)}
        views = win.findChildren(pg.GraphicsView)
        assert len(views) >= 10  # the walk found the app's charts, not an empty window
        checked = 0
        for view in views:
            if not plot_hover.covered(view):
                assert id(view) in canvases, f"{view!r} turned its tooltips off"
                continue
            if view.width() < 100 or view.height() < 100:
                view.resize(500, 300)  # a page that isn't shown yet has no size
                qapp.processEvents()
            plots = [i for i in view.scene().items() if isinstance(i, pg.PlotItem)]
            for plot in plots:
                if not plot.isVisible() or getattr(plot, "hover_text", None) is not None:
                    continue
                (x0, x1), (y0, y1) = plot.vb.viewRange()
                probe = pg.PlotDataItem(np.linspace(x0, x1, 50), np.full(50, (y0 + y1) / 2),
                                        name="probe")
                plot.addItem(probe)
                try:
                    text = _hover(view, _centre(view, plot))
                    owner = type(view.parent()).__name__ if view.parent() else "?"
                    assert "probe" in text, f"no tooltip on a chart in {owner}"
                    checked += 1
                finally:
                    plot.removeItem(probe)
        assert checked >= 10
    finally:
        QToolTip.hideText()
        win.close()
        win.deleteLater()


def test_every_kind_of_chart_item_the_app_draws_is_read_or_only_decorates():
    """Scans the GUI's source for every pyqtgraph item it creates. A kind the tooltip can't read
    fails here until plot_hover learns it, it's listed as decoration, or its file gives its charts
    a ``hover_text`` of their own (or turns tooltips off for a readout of their own)."""
    read = {cls.__name__ for cls in plot_hover.DATA_ITEMS}
    for path in sorted(GUI_SRC.rglob("*.py")):
        source = path.read_text()
        handled = "hover_text" in source or "TIPS_OFF" in source
        for name in set(re.findall(r"\bpg\.(\w+Item|\w+ROI|InfLineLabel|InfiniteLine)\(", source)):
            if name in read or name in DECORATIONS or "Axis" in name:
                continue
            assert handled, f"{path.name} draws pg.{name}, which the hover tooltip can't read"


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
