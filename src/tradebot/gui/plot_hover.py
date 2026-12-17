"""Hover tooltips for every pyqtgraph chart in the app.

One application-wide event filter (:func:`install`) answers the tooltip event of any
``pg.GraphicsView``, so a new chart shows its values on hover without code of its own. The text
lists, at the hovered x, each curve's and bar's name and value, formatted the way the chart's own
axes label them.

A chart can shape the text:

- ``plot_item.hover_text = fn(point) -> str``: the whole text for that plot (e.g. a heatmap's cell).
- ``plot_item.hover_suffix = " %"``: appended to every value.
- ``view.setProperty(TIPS_OFF, True)``: no tooltips, for a chart with a hover readout of its own.
"""

from __future__ import annotations

import math
from datetime import UTC, datetime
from html import escape

import numpy as np
import pyqtgraph as pg
from PyQt6.QtCore import QEvent, QObject, QPointF
from PyQt6.QtWidgets import QApplication, QToolTip

TIPS_OFF = "plotTipsOff"  #: a view property: the chart has a hover readout of its own

#: graphics items that carry data the tooltip reads; the rest (lines, labels, regions) only decorate
DATA_ITEMS = (pg.PlotDataItem, pg.BarGraphItem)


def view_of(widget) -> pg.GraphicsView | None:
    """The chart whose viewport ``widget`` is."""
    parent = widget.parent() if widget is not None else None
    if isinstance(parent, pg.GraphicsView) and parent.viewport() is widget:
        return parent
    return None


def covered(view: pg.GraphicsView) -> bool:
    return not view.property(TIPS_OFF)


def tip_text(view: pg.GraphicsView, scene_pos: QPointF) -> str:
    """The tooltip at ``scene_pos``: rich text, or "" when the cursor isn't over data."""
    blocks = []
    for plot in _plots_at(view, scene_pos):
        point = plot.vb.mapSceneToView(scene_pos)
        custom = getattr(plot, "hover_text", None)
        text = custom(point) if custom is not None else _describe(plot, point)
        if text:
            blocks.append(text)
    if not blocks:
        return ""
    own = view.toolTip().removeprefix("<qt>").removesuffix("</qt>")
    body = "<br><br>".join(blocks)
    return f"<qt>{body}<br><br>{own}</qt>" if own else f"<qt>{body}</qt>"


def _plots_at(view, scene_pos) -> list[pg.PlotItem]:
    plots = [i for i in view.scene().items() if isinstance(i, pg.PlotItem) and i.isVisible()]
    return [p for p in plots if p.vb.sceneBoundingRect().contains(scene_pos)]


def _describe(plot: pg.PlotItem, point: QPointF) -> str:
    """``x`` in bold, then a ``name: value`` line per curve and bar at that x."""
    head, rows = None, []
    suffix = getattr(plot, "hover_suffix", "")
    for item in plot.items:
        if not item.isVisible():
            continue
        if isinstance(item, pg.PlotDataItem):
            hit = _curve_at(item, point.x())
        elif isinstance(item, pg.BarGraphItem):
            hit = _bar_at(item, point.x())
        else:
            continue
        if hit is None:
            continue
        x, y, name = hit
        if head is None:
            head = _x_label(plot, x)
        value = _y_label(plot, y) + suffix
        rows.append(f"{escape(name)}: {value}" if name else value)
    if not rows:
        return ""
    return "<br>".join([f"<b>{escape(head)}</b>", *rows]) if head else "<br>".join(rows)


def _curve_at(item: pg.PlotDataItem, x: float):
    """The curve's point nearest ``x``, in view coordinates, if ``x`` is within the curve's span."""
    xs, ys = item.getData()
    if xs is None or len(xs) == 0:
        return None
    xs, ys = np.asarray(xs, dtype=float), np.asarray(ys, dtype=float)
    finite = np.isfinite(xs) & np.isfinite(ys)
    if not finite.any():
        return None
    xs, ys = xs[finite], ys[finite]
    step = float(np.median(np.diff(xs))) if len(xs) > 1 else 0.0
    if x < xs.min() - step / 2 or x > xs.max() + step / 2:
        return None
    i = int(np.argmin(np.abs(xs - x)))
    return float(xs[i]), float(ys[i]), item.name() or ""


def _bar_at(item: pg.BarGraphItem, x: float):
    """The bar under ``x``: its centre, its own segment's height and its name."""
    o = item.opts
    n = len(o.get("height") if o.get("height") is not None else [])
    if n == 0:
        return None

    def arr(key, default=0.0):
        v = o.get(key)
        if v is None:
            return np.full(n, default, dtype=float)
        return np.broadcast_to(np.asarray(v, float), (n,))

    if o.get("x0") is not None:
        x0 = arr("x0")
        x1 = arr("x1") if o.get("x1") is not None else x0 + arr("width", 0.8)
    else:
        half = arr("width", 0.8) / 2
        x0, x1 = arr("x") - half, arr("x") + half
    inside = np.flatnonzero((x0 <= x) & (x <= x1))
    if len(inside) == 0:
        return None
    i = int(inside[0])
    return float((x0[i] + x1[i]) / 2), float(arr("height")[i]), str(o.get("name") or "")


def _x_label(plot: pg.PlotItem, x: float) -> str:
    axis = plot.getAxis("bottom")
    fixed = getattr(axis, "_tickLevels", None)
    if fixed:  # category ticks: the label nearest x
        ticks = [t for level in fixed for t in level]
        if ticks:
            return str(min(ticks, key=lambda t: abs(t[0] - x))[1])
    if isinstance(axis, pg.DateAxisItem):
        if x % 86400 == 0:  # daily bars are stamped at midnight UTC: the date alone
            return datetime.fromtimestamp(x, tz=UTC).strftime("%Y-%m-%d")
        offset = axis.utcOffset  # None: local time, as the axis labels it
        if offset is None:
            when = datetime.fromtimestamp(x)
        else:
            when = datetime.fromtimestamp(x - offset, UTC)
        return when.strftime("%Y-%m-%d %H:%M")
    return _axis_string(axis, x, plot.vb.viewRange()[0], plot.vb.width())


def _y_label(plot: pg.PlotItem, y: float) -> str:
    left = plot.getAxis("left")
    axis = left if left.isVisible() else plot.getAxis("right")
    # pyqtgraph's own log labels are bare exponents; PriceAxis (``log``) labels real values
    if axis.logMode and not getattr(axis, "log", False):
        return f"{10.0 ** y:,.4g}"
    return _axis_string(axis, y, plot.vb.viewRange()[1], plot.vb.height())


def _axis_string(axis: pg.AxisItem, v: float, span, size: float) -> str:
    """``v`` as ``axis`` would label it, with one more decimal than its finest ticks."""
    if not math.isfinite(v):
        return chr(0x2013)
    levels = axis.tickSpacing(span[0], span[1], max(size, 1.0)) if span[1] > span[0] else []
    spacing = levels[-1][0] / 10 if levels else 0.01
    return axis.tickStrings([v], 1.0, spacing)[0]


class _PlotTips(QObject):
    """Shows :func:`tip_text` for the hovered chart, and follows the cursor while it is up."""

    def __init__(self, parent=None):
        super().__init__(parent)
        self.showing = None  # the viewport the tooltip is up for

    def eventFilter(self, obj, event):
        kind = event.type()
        if kind not in (QEvent.Type.ToolTip, QEvent.Type.MouseMove, QEvent.Type.Leave):
            return False
        view = view_of(obj)
        if view is None or not covered(view):
            return False
        if kind == QEvent.Type.Leave:
            if self.showing is obj:
                QToolTip.hideText()
                self.showing = None
            return False
        if kind == QEvent.Type.MouseMove and self.showing is not obj:
            return False
        pos = event.position().toPoint() if kind == QEvent.Type.MouseMove else event.pos()
        text = tip_text(view, view.mapToScene(pos))
        if text:
            QToolTip.showText(obj.mapToGlobal(pos), text, obj)
            self.showing = obj
            return kind == QEvent.Type.ToolTip
        if self.showing is obj:
            QToolTip.hideText()
            self.showing = None
        return False


def install(app: QApplication | None = None) -> None:
    """Hover tooltips on every chart of ``app`` (default: the running one), installed once."""
    app = app or QApplication.instance()
    if app is not None and not app.property("plotTipsInstalled"):
        app.setProperty("plotTipsInstalled", True)
        app.installEventFilter(_PlotTips(app))
