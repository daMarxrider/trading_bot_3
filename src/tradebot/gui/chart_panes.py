"""Resizing and reordering a chart's panes with the mouse.

Dragging the gap between two panes resizes them: an indicator pane takes or gives the height,
the price pane fills what is left. Dragging a pane by its title line (the legend in its top-left
corner) moves it above or below the others, the price pane included; a line shows where it will
land. Both are kept in the chart's session.
"""

from __future__ import annotations

from itertools import pairwise
from typing import TYPE_CHECKING

from PyQt6.QtCore import QEvent, QObject, QPointF, Qt
from PyQt6.QtWidgets import QFrame

if TYPE_CHECKING:
    from tradebot.gui.chart import ChartView

GRIP = 4  #: px above and below a gap between panes that resize them
MIN_PANE = 40  #: px an indicator pane can be made
MIN_PRICE = 120  #: px the price pane always keeps


class PaneDrag(QObject):
    """Event filter on the chart canvas' viewport: the gap and title-line drags."""

    def __init__(self, chart: ChartView):
        super().__init__(chart)
        self.chart = chart
        self.mode: str | None = None  # "resize" or "move" while a drag runs
        self.pair: tuple = ()  # resize: the panes above and below the gap
        self.start_y = 0.0
        self.start_h: tuple[float, float] = (0.0, 0.0)
        self.moving = None  # move: the dragged pane
        self.target = 0  # move: where it lands, as an index into the order without it
        self.cursor_set = False
        self.marker = QFrame(chart.canvas, objectName="PaneDropLine")
        self.marker.hide()
        chart.canvas.viewport().installEventFilter(self)

    # -- where the pointer is --------------------------------------------------------------------
    def _scene_y(self, pos) -> float:
        return self.chart.canvas.mapToScene(pos.toPoint()).y()

    def gap_at(self, y: float) -> tuple | None:
        """The two panes on either side of the gap at scene ``y``, if one is that close."""
        order = self.chart.pane_order()
        for top, bottom in pairwise(order):
            low, high = top.sceneBoundingRect().bottom(), bottom.sceneBoundingRect().top()
            if low - GRIP <= y <= high + GRIP:
                return top, bottom
        return None

    def title_at(self, pos) -> object | None:
        """The pane whose title line is under ``pos``, when there is more than one pane."""
        if len(self.chart.panes) < 1:
            return None
        point = self.chart.canvas.mapToScene(pos.toPoint())
        for plot, label in self.chart._legend.items():
            if label.text and label.sceneBoundingRect().contains(point):
                return plot
        return None

    # -- events ----------------------------------------------------------------------------------
    def eventFilter(self, obj, event):
        kind = event.type()
        if kind == QEvent.Type.MouseMove:
            return self._moved(event)
        if kind == QEvent.Type.MouseButtonPress and event.button() == Qt.MouseButton.LeftButton:
            return self._pressed(event)
        if kind == QEvent.Type.MouseButtonRelease and self.mode is not None:
            self._released(event)
            return True
        if kind == QEvent.Type.Leave and self.mode is None:
            self._cursor(None)
        return False

    def _pressed(self, event) -> bool:
        plot = self.title_at(event.position())  # first: a title line sits close below a gap
        if plot is not None:
            self.mode, self.moving = "move", plot
            self._cursor(Qt.CursorShape.ClosedHandCursor)
            return True
        y = self._scene_y(event.position())
        pair = self.gap_at(y)
        if pair is not None:
            self.mode, self.pair, self.start_y = "resize", pair, y
            self.start_h = tuple(p.sceneBoundingRect().height() for p in pair)
            return True
        return False

    def _moved(self, event) -> bool:
        if self.mode == "resize":
            dy = self._scene_y(event.position()) - self.start_y
            self.chart.resize_panes(*self.pair, self.start_h, dy)
            return True
        if self.mode == "move":
            self._show_target(self._scene_y(event.position()))
            return True
        if event.buttons() != Qt.MouseButton.NoButton:
            return False
        if self.title_at(event.position()) is not None:
            self._cursor(Qt.CursorShape.OpenHandCursor)
        elif self.gap_at(self._scene_y(event.position())) is not None:
            self._cursor(Qt.CursorShape.SplitVCursor)
        else:
            self._cursor(None)
        return False

    def _released(self, event):
        mode, self.mode = self.mode, None
        self.marker.hide()
        if mode == "move":
            self.chart.move_pane(self.moving, self.target)
            self.moving = None
        else:
            self.chart.panes_resized()
        self._cursor(None)

    def _show_target(self, y: float):
        """Where the dragged pane lands for the pointer at scene ``y``: before the first pane
        whose middle is below it."""
        rest = [p for p in self.chart.pane_order() if p is not self.moving]
        middles = [p.sceneBoundingRect().center().y() for p in rest]
        self.target = next((i for i, m in enumerate(middles) if y < m), len(rest))
        if self.target < len(rest):
            line = rest[self.target].sceneBoundingRect().top() - 2
        else:
            line = rest[-1].sceneBoundingRect().bottom() + 1
        view = self.chart.canvas.mapFromScene(QPointF(0, line))
        self.marker.setGeometry(0, max(0, view.y() - 1), self.chart.canvas.width(), 3)
        self.marker.show()
        self.marker.raise_()

    def _cursor(self, shape):
        viewport = self.chart.canvas.viewport()
        if shape is None:
            if self.cursor_set:
                viewport.unsetCursor()
                self.cursor_set = False
            return
        viewport.setCursor(shape)
        self.cursor_set = True
