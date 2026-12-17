"""A chart's panes: resized by dragging the gap between them, reordered by dragging a title line."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtCore import QEvent, QPointF, Qt
from PyQt6.QtGui import QMouseEvent
from PyQt6.QtWidgets import QApplication

from tradebot.gui.chart import PANE_HEIGHT, ChartView
from tradebot.gui.chart_panes import MIN_PANE, MIN_PRICE
from tradebot.gui.theme import ThemeManager
from tradebot.indicators.builtin import RSI, SMA, Stochastic

from .conftest import make_ohlc


@pytest.fixture
def chart(tmp_path):
    app = QApplication.instance() or QApplication([])
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("dark")
    c = ChartView(None, themes, ["TEST"])
    c.resize(1000, 800)
    c.df = make_ohlc(300)
    c.indicators = [RSI(), SMA(), Stochastic()]
    c.show()
    c.redraw()
    app.processEvents()
    return c


def settle():
    for _ in range(3):
        QApplication.processEvents()


def heights(chart):
    return [round(p.sceneBoundingRect().height()) for p in chart.pane_order()]


def rows(chart):
    """Each pane's layout row, as pyqtgraph and Qt see it."""
    return [chart.canvas.ci.items[p][0][0] for p in chart.pane_order()]


def mouse(chart, kind, y, buttons=Qt.MouseButton.LeftButton, x=300.0):
    view = chart.canvas.mapFromScene(QPointF(x, y))
    event = QMouseEvent(kind, QPointF(view), QPointF(view), Qt.MouseButton.LeftButton, buttons,
                        Qt.KeyboardModifier.NoModifier)
    return chart.pane_drag.eventFilter(chart.canvas.viewport(), event)


def test_the_price_pane_can_move_below_an_indicator_and_back(chart):
    rsi, stoch = chart.panes
    assert chart.pane_order() == [chart.price, rsi, stoch] and rows(chart) == [0, 1, 2]
    chart.move_pane(chart.price, 1)
    settle()
    assert chart.pane_order() == [rsi, chart.price, stoch] and chart.price_slot == 1
    assert rows(chart) == [0, 1, 2]
    # drawn in that order
    assert rsi.sceneBoundingRect().bottom() <= chart.price.sceneBoundingRect().top()
    chart.redraw()  # a redraw keeps the order
    settle()
    assert chart.pane_order()[1] is chart.price and rows(chart) == [0, 1, 2]
    chart.move_pane(chart.price, 0)
    assert chart.price_slot == 0


def test_moving_an_indicator_pane_reorders_the_indicators_around_the_overlays(chart):
    rsi_pane, stoch_pane = chart.panes
    chart.move_pane(stoch_pane, 1)  # above the RSI, below the price
    assert [type(i).__name__ for i in chart.indicators] == ["Stochastic", "SMA", "RSI"]
    assert chart.panes == [stoch_pane, rsi_pane]
    chart.redraw()  # the panes are reused in the indicators' order: each keeps its indicator
    assert chart._pane_inds[0].name == "stoch"
    assert ">stoch 14 3<" in chart._legend[chart.panes[0]].text


def test_dragging_a_gap_resizes_the_panes_and_the_price_pane_fills_the_rest(chart):
    settle()
    price, rsi, stoch = heights(chart)
    upper, lower = (p.sceneBoundingRect() for p in chart.panes)
    gap = (upper.bottom() + lower.top()) / 2
    assert chart.pane_drag.gap_at(gap) == (chart.panes[0], chart.panes[1])
    assert mouse(chart, QEvent.Type.MouseButtonPress, gap)  # the chart doesn't pan
    mouse(chart, QEvent.Type.MouseMove, gap + 40)
    mouse(chart, QEvent.Type.MouseButtonRelease, gap + 40, Qt.MouseButton.NoButton)
    settle()
    _, rsi2, stoch2 = heights(chart)
    assert rsi2 == pytest.approx(rsi + 40, abs=3) and stoch2 == pytest.approx(stoch - 40, abs=3)
    chart.resize_panes(chart.price, chart.panes[0], (price, rsi2), 10_000)  # dragged far down
    settle()
    assert heights(chart)[0] >= MIN_PRICE - 1  # the price pane keeps its least height
    chart.resize_panes(chart.panes[0], chart.panes[1], tuple(heights(chart)[1:]), 10_000)
    settle()
    assert heights(chart)[2] >= MIN_PANE - 1
    top = (chart.price.sceneBoundingRect().bottom() + chart.panes[0].sceneBoundingRect().top()) / 2
    assert chart.pane_drag.gap_at(top) == (chart.price, chart.panes[0])


def test_dragging_a_title_line_moves_the_pane(chart):
    settle()
    stoch = chart.panes[1]
    title = chart._legend[stoch].sceneBoundingRect().center()
    assert chart.pane_drag.title_at(QPointF(chart.canvas.mapFromScene(title))) is stoch
    assert mouse(chart, QEvent.Type.MouseButtonPress, title.y(), x=title.x())
    mouse(chart, QEvent.Type.MouseMove, chart.price.sceneBoundingRect().top() + 5)
    assert chart.pane_drag.marker.isVisible()
    mouse(chart, QEvent.Type.MouseButtonRelease, chart.price.sceneBoundingRect().top() + 5,
          Qt.MouseButton.NoButton)
    assert chart.pane_order()[0] is stoch and not chart.pane_drag.marker.isVisible()


def test_order_and_heights_are_kept_in_the_session(chart, tmp_path):
    settle()
    chart.move_pane(chart.price, 2)
    chart.resize_panes(chart.panes[0], chart.panes[1], (PANE_HEIGHT, PANE_HEIGHT), 30)
    state = chart.session_state()
    resized = [PANE_HEIGHT + 30, PANE_HEIGHT - 30]
    assert state["price_slot"] == 2 and state["pane_heights"] == resized
    again = ChartView(None, chart.themes, ["TEST"])
    again.df = make_ohlc(300)
    again.restore_state(state)
    assert again.price_slot == 2 and again.pane_order()[-1] is again.price
    assert [again._heights.get(id(i)) for i in again._pane_inds] == resized
