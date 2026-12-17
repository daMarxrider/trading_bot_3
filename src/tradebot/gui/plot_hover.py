"""Hover tooltips for every pyqtgraph chart in the app.

One application-wide event filter (:func:`install`) answers the tooltip event of any
``pg.GraphicsView``, so a new chart shows its values on hover without code of its own. The text
lists, at the hovered x, each curve's and bar's name and value, formatted the way the chart's own
axes label them.

A chart can shape the text:

- ``plot_item.hover_text = fn(point) -> str``: the whole text for that plot (e.g. a heatmap's cell).
- ``plot_item.hover_suffix = " %"``: appended to every value.
- ``curve.hover_group = "simulated runs"``: of the curves sharing a group (a fan of many faint
  runs), only the one nearest the cursor is listed, so the text stays readable; of runs on the
  same value there, the one drawn on top (the last).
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

#: graphics items the tooltip names and reads: curves, bars and reference lines (an entry level,
#: the mid price); the rest (labels, shaded regions) only decorate
DATA_ITEMS = (pg.PlotDataItem, pg.BarGraphItem, pg.InfiniteLine)
NEAR = 6  #: pixels from a vertical reference line within which the tooltip names it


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
    texts = (_box_text(view, box, scene_pos) for box in boxes_at(view, scene_pos))
    blocks = [b for b in texts if b]
    if not blocks:
        return ""
    own = view.toolTip().removeprefix("<qt>").removesuffix("</qt>")
    body = "<br><br>".join(dict.fromkeys(blocks))
    return f"<qt>{body}<br><br>{own}</qt>" if own else f"<qt>{body}</qt>"


def boxes_at(view: pg.GraphicsView, scene_pos: QPointF) -> list[pg.ViewBox]:
    """Every view box under ``scene_pos``: a plot's own, and any overlaid on it (e.g. volume)."""
    return [i for i in view.scene().items() if isinstance(i, pg.ViewBox) and i.isVisible()
            and i.sceneBoundingRect().contains(scene_pos)]


def plot_of(view: pg.GraphicsView, box: pg.ViewBox) -> pg.PlotItem | None:
    """The plot whose axes label ``box``: its own, or for an overlaid box the plot beneath it."""
    plots = [i for i in view.scene().items() if isinstance(i, pg.PlotItem)]
    own = [p for p in plots if p.vb is box]
    if own:
        return own[0]
    rect = box.sceneBoundingRect()
    under = [p for p in plots if p.vb.sceneBoundingRect().intersects(rect)]
    return under[0] if under else None


def data_items(box: pg.ViewBox) -> list:
    """The visible items in ``box`` that carry data the tooltip reads."""
    return [i for i in box.addedItems if isinstance(i, DATA_ITEMS) and i.isVisible()]


def _box_text(view, box: pg.ViewBox, scene_pos: QPointF) -> str:
    """The date or category in bold, then a ``name: value`` line per curve, bar and reference
    line at the cursor's x; "" when no curve, bar or vertical line is there."""
    plot = plot_of(view, box)
    point = box.mapSceneToView(scene_pos)
    own_axes = plot is not None and plot.vb is box
    if own_axes and getattr(plot, "hover_text", None) is not None:
        return plot.hover_text(point)
    suffix = getattr(plot, "hover_suffix", "") if own_axes else ""
    head, rows, levels = None, [], []
    nearest: dict[str, tuple[float, str]] = {}  # a hover_group -> its curve nearest the cursor
    for item in data_items(box):
        hit = _hit(item, point.x(), box)
        if hit is None:
            continue
        at, name, axis, value = hit
        if axis == "x":
            text = _x_label(plot, value) if plot is not None else f"{value:,.6g}"
        else:
            text = (_y_label(plot, value) if own_axes else f"{value:,.6g}") + suffix
        line = f"{escape(name)}: {text}" if name else text
        if at is None:  # a horizontal level: listed with the data, never on its own
            levels.append(line)
            continue
        if head is None and plot is not None:
            head = _x_label(plot, at)
        group = getattr(item, "hover_group", None)
        if group is None:
            rows.append(line)
            continue
        away = abs(value - point.y())
        if group not in nearest or away <= nearest[group][0]:
            nearest[group] = (away, line)
    rows += [line for _, line in nearest.values()]
    if not rows:
        return ""
    rows += levels
    return "<br>".join([f"<b>{escape(head)}</b>", *rows]) if head else "<br>".join(rows)


def _hit(item, x: float, box: pg.ViewBox):
    """``(x of the hit or None, name, "x" or "y", value)`` for ``item`` at ``x``, or None."""
    if isinstance(item, pg.InfiniteLine):
        if _is_horizontal(item):
            return None, name_of(item), "y", item.value()
        near = NEAR * box.viewPixelSize()[0]
        if _is_vertical(item) and abs(item.value() - x) <= near:
            return item.value(), name_of(item), "x", item.value()
        return None
    if isinstance(item, pg.PlotDataItem):
        hit = _curve_at(item, x, NEAR * box.viewPixelSize()[0])
    else:
        hit = _bar_at(item, x)
    if hit is None:
        return None
    at, y, name = hit
    return at, name, "y", y


def name_of(item) -> str:
    """What the tooltip calls a curve, a bar series or a reference line."""
    if isinstance(item, pg.PlotDataItem | pg.InfiniteLine):
        return item.name() or ""
    return str(item.opts.get("name") or "")


def _is_horizontal(line: pg.InfiniteLine) -> bool:
    return line.angle % 180 == 0


def _is_vertical(line: pg.InfiniteLine) -> bool:
    return line.angle % 180 == 90


def _curve_at(item: pg.PlotDataItem, x: float, near: float = 0.0):
    """The curve's point nearest ``x``, in view coordinates, if ``x`` is within the curve's span:
    half its usual spacing beyond each end, or ``near`` (a few pixels, in view units) for a curve
    drawn at a single x (a step line's riser, one point), in either direction of drawing.

    Points sharing the nearest x (a step line's riser) give the one whose horizontal run goes
    towards ``x``: the value the curve holds there; at a riser on its own (no run), the last one
    drawn."""
    xs, ys = item.getData()
    if xs is None or len(xs) == 0:
        return None
    xs, ys = np.asarray(xs, dtype=float), np.asarray(ys, dtype=float)
    finite = np.isfinite(xs) & np.isfinite(ys)
    if not finite.any():
        return None
    xs, ys = xs[finite], ys[finite]
    gaps = np.abs(np.diff(xs))
    gaps = gaps[gaps > 0]
    reach = float(np.median(gaps)) / 2 if len(gaps) else near
    if x < xs.min() - reach or x > xs.max() + reach:
        return None
    i = _nearest(xs, x)
    return float(xs[i]), float(ys[i]), name_of(item)


def _nearest(xs: np.ndarray, x: float) -> int:
    """The index of the point nearest ``x``; of points sharing that x, see :func:`_curve_at`."""
    dist = np.abs(xs - x)
    tied = np.flatnonzero(dist == dist.min())
    if len(tied) == 1:
        return int(tied[0])
    at, side = xs[tied[0]], np.sign(x - xs[tied[0]])
    for i in tied:
        for j in (i - 1, i + 1):
            if 0 <= j < len(xs) and xs[j] != at and np.sign(xs[j] - at) == side:
                return int(i)
    return int(tied[-1])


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
    return float((x0[i] + x1[i]) / 2), float(arr("height")[i]), name_of(item)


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
