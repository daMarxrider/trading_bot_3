# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Backtest lab: every input, choice and result explains itself on hover, and on a long press by touch (#70)."""

import gc
import os
import weakref


import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtCore import QEvent, QPoint, Qt  # noqa: E402
from PyQt6.QtTest import QTest  # noqa: E402
from PyQt6.QtWidgets import QApplication, QFormLayout, QLabel, QScrollArea, QToolTip, QWidget  # noqa: E402

from tradebot.algorithms import build_algorithm  # noqa: E402
from tradebot.backtest import backtest  # noqa: E402
from tradebot.glossary import METRICS, OBJECTIVES, STRATEGIES, TERMS  # noqa: E402
from tradebot.gui.theme import ThemeManager  # noqa: E402
from tradebot.gui import touch  # noqa: E402
from tradebot.gui.touch import tooltip_at  # noqa: E402

from .conftest import touch_press, wait_for  # noqa: E402
from tradebot.gui.views import BacktestView  # noqa: E402

from .conftest import make_ohlc  # noqa: E402

TIP = Qt.ItemDataRole.ToolTipRole


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


def make_lab(app, tmp_path):
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("dark")
    view = BacktestView(None, themes, ["TEST"])
    view.resize(1200, 800)
    view.show()
    app.processEvents()
    return view


def close_lab(app, view):
    view.close()  # windows of earlier tests would otherwise cover this one's
    view.deleteLater()
    QApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)  # gone now, and its long-press filter with it
    app.processEvents()


@pytest.fixture
def lab(app, tmp_path):
    view = make_lab(app, tmp_path)
    yield view
    close_lab(app, view)


def test_every_form_row_explains_itself(lab):
    forms = lab.findChildren(QFormLayout)
    rows = [(form.itemAt(i, QFormLayout.ItemRole.LabelRole), form.itemAt(i, QFormLayout.ItemRole.FieldRole))
            for form in forms for i in range(form.rowCount())]
    assert len(rows) >= 10  # setup, optimizer and the strategy's parameters
    for label, field in rows:
        assert label.widget().toolTip(), label.widget().text()
        assert field.widget().toolTip(), label.widget().text()
    assert "0.1%" in lab.fee.toolTip()
    assert "basis points" in lab.slippage.toolTip()


def test_every_choice_explains_itself(lab):
    for i in range(lab.objective.count()):
        key = lab.objective.itemText(i)
        assert OBJECTIVES[key].split(".")[0] in lab.objective.itemData(i, TIP)
        assert OBJECTIVES[key].split(".")[0] in lab.objective.toolTip()  # all choices, also for touch
    assert all(lab.method.itemData(i, TIP) for i in range(lab.method.count()))
    builtin = [i for i in range(lab.algo.count()) if lab.algo.itemText(i) in STRATEGIES]  # other tests add more
    assert len(builtin) >= 7 and all(lab.algo.itemData(i, TIP) for i in builtin)


def test_results_explain_each_metric_and_column(lab):
    df = make_ohlc(400)
    res = backtest(df, build_algorithm("sma_cross"))
    lab._show((df, {"in-sample": res, "out-of-sample": res}))
    model = lab.metrics
    for row in range(model.rowCount()):
        metric = model.df.iat[row, 0]
        for col in range(model.columnCount()):
            assert METRICS[metric].split(".")[0] in model.data(model.index(row, col), TIP)
    headers = [model.headerData(c, Qt.Orientation.Horizontal, TIP) for c in range(model.columnCount())]
    assert "never saw" in headers[2] and "tuned" in headers[1] and headers[0]
    assert lab.verdict.toolTip() and "Fragile" in lab.verdict.toolTip()


def test_tooltips_wrap(lab):
    assert lab.population.toolTip().startswith("<qt>")  # rich text: Qt wraps it instead of one wide line


def test_long_press_by_touch_shows_the_tooltip(lab):
    field = lab.population
    lab.findChild(QScrollArea).ensureWidgetVisible(field)  # a field clipped by the viewport would hit another widget
    QApplication.processEvents()
    center = field.rect().center()
    hit = QApplication.widgetAt(field.mapToGlobal(center))
    touch_press(field, center)
    # poll: on a loaded CI runner the 500 ms long-press timer can fire well after a fixed wait would have ended
    wait_for(lambda: QToolTip.isVisible() and QToolTip.text() == field.toolTip())
    assert QToolTip.isVisible() and QToolTip.text() == field.toolTip(), (hit, QToolTip.text()[:60])
    touch_press(field, center, QEvent.Type.MouseButtonRelease)  # no button left down for later tests
    QToolTip.hideText()

    touch_press(field, center)  # a short tap shows nothing
    touch_press(field, center, QEvent.Type.MouseButtonRelease)
    QTest.qWait(1000)  # well past the 500 ms long press: the release must have cancelled the timer
    assert not QToolTip.isVisible()


def test_long_press_filter_stays_out_of_a_theme_switch(app, tmp_path, monkeypatch):
    """The long-press filter runs Python for each event it sees. It watches the window's input, not the
    thousands of polish and paint events of a theme switch, which made the switch twice as slow while it
    filtered the whole app (#353)."""
    calls = []
    monkeypatch.setattr(touch._LongPressFilter, "eventFilter", lambda self, obj, event: calls.append(1) or False)
    view = make_lab(app, tmp_path)
    try:
        calls.clear()
        view.themes.apply("light")
        app.processEvents()
        assert len(calls) < 50, len(calls)  # an app-wide filter saw over 10,000 here
        center = view.population.rect().center()
        touch_press(view.population, center)  # it does see the input
        touch_press(view.population, center, QEvent.Type.MouseButtonRelease)
        assert calls
    finally:
        close_lab(app, view)


def test_a_dropped_root_is_collected(app):
    """The shared filter holds the roots weakly: one dropped without deleteLater() doesn't live on."""
    root = QWidget()
    touch.LongPressTooltips(root)
    gone = weakref.ref(root)
    del root
    gc.collect()
    assert gone() is None


def test_tooltip_at_finds_table_cells_headers_and_labels(lab):
    df = make_ohlc(400)
    lab._show((df, {"backtest": backtest(df, build_algorithm("sma_cross"))}))
    QApplication.processEvents()
    table = lab.metrics_view
    cell = table.visualRect(lab.metrics.index(0, 1)).center()
    metric = lab.metrics.df.iat[0, 0]
    assert METRICS[metric].split(".")[0] in tooltip_at(table.viewport(), table.viewport().mapToGlobal(cell))
    header = table.horizontalHeader()
    x = header.sectionViewportPosition(1) + 5
    assert "replayed" in tooltip_at(header.viewport(), header.viewport().mapToGlobal(QPoint(x, 5)))
    title = next(w for w in lab.findChildren(QLabel) if w.text() == "Parameters")
    assert tooltip_at(title, title.mapToGlobal(QPoint(1, 1))) == title.toolTip()
    assert TERMS["parameters"].split(".")[0] in title.toolTip()


def test_report_card_shows_and_exports(lab, tmp_path, monkeypatch):
    from PyQt6.QtWidgets import QFileDialog

    df = make_ohlc(400)
    lab._show((df, {"backtest": backtest(df, build_algorithm("sma_cross"))}))
    QApplication.processEvents()
    assert not lab.report_card.isHidden() and "expectancy" in lab.report_stats.text()
    for w in (lab.report_title, lab.report_stats, lab.underwater, lab.heatmap, lab.export_csv, lab.export_html):
        assert w.toolTip()
    target = tmp_path / "t.csv"
    monkeypatch.setattr(QFileDialog, "getSaveFileName", lambda *a, **k: (str(target), ""))
    lab.export_csv.click()
    assert target.exists()
