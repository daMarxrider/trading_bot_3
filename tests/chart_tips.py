# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Every line in every chart of the app has a descriptive hover tooltip entry.

Four checks, none with a list of charts or lines to maintain:

1. On real data, for every test (:class:`Watch`): every app chart the test created or changed is
   laid out and hovered line by line (a curve on the line itself): each curve, bar series and
   reference line in any view box, however it was added. There the tooltip must have a heading
   (the date or category) and exactly one ``name: value`` row for that line, with a descriptive
   name no other line of the chart has and a value. An unnamed line, a line that can't be hovered
   (out of view, a level with no data to list it with), a drawn item the tooltip can't read, a
   chart the check can't name, or tooltips switched off fail the test that drew it. A chart the
   test closes or deletes is checked as that happens; one destroyed without notice fails as such.
2. Every chart is drawn by some test (:func:`verdict`): the charts are found in the GUI source
   (:func:`source_charts`); on a full run each must have passed check 1 with data at least once.
3. Every place in the GUI source that draws a line (:func:`line_sites`) must, on a full run, have
   drawn at least one line that passed check 1: :func:`record_sites` tags each line with the call
   that made it. A drawing call no test reaches fails, by file, line and column.
4. Every such place gives its line a name (:func:`unnamed_lines`), for the cases tests don't draw.

Limit: lines made by one call with names from data (a list of curves) are verified only as far as
tests draw them: a case no test reaches (e.g. one mode's curves) can still carry a bad name.
"""

from __future__ import annotations

import ast
import re
from contextlib import contextmanager
from dataclasses import dataclass
from html import escape
from pathlib import Path

import numpy as np

#: charts checked with data in this process: key -> the names of the lines verified
CHECKED: dict[str, set[str]] = {}
#: the drawing calls in the GUI source ("views.py:2399:8", line and column) whose lines were
#: hovered and verified
SITES: set[str] = set()
#: charts with tooltips off, and why: the chart page shows the hovered values in its own readout,
#: which :func:`check_readout` holds to the same rule
ALLOWED_OFF = {"ChartView.canvas"}
#: GUI files (paths under gui/) exempt from the source scans of lines (checks 3 and 4): the chart
#: page, whose lines all go to the canvas of ALLOWED_OFF and are named by their readout entries
OWN_READOUT = {"chart.py", "chart_panes.py"}
#: pyqtgraph classes that are charts, and the ones (or methods) that draw a line
CHART_CLASSES = {"PlotWidget", "GraphicsLayoutWidget", "GraphicsView"}
LINE_CLASSES = {"PlotDataItem", "PlotCurveItem", "BarGraphItem", "InfiniteLine", "ScatterPlotItem"}
LINE_METHODS = {"plot", "addLine"}
GUI = "tradebot.gui"


# --- naming charts ------------------------------------------------------------------------------


def chart_key(view) -> str | None:
    """``"PortfolioView.perf_plot"``: the app object holding the chart and its attribute, or the
    chart's own class (``"ReceivedChart"``); None for a chart that isn't held by the app."""
    if type(view).__module__.startswith(GUI):
        return type(view).__name__
    widget = view
    while widget is not None:
        parent = widget.parent()
        if parent is None:
            break
        if type(parent).__module__.startswith(GUI):
            for name, value in vars(parent).items():
                if value is view:
                    return f"{type(parent).__name__}.{name}"
        widget = parent
    return None


def _from_app(view) -> bool:
    """Whether ``view`` is part of the app: GUI code built it, or it is of a GUI class
    (:func:`record_sites`), so a test's own chart inside an app widget is not; for a chart made
    before the recorder was on, its class or a widget around it comes from the GUI."""
    if hasattr(view, "_tip_site"):
        return view._tip_site is not None
    widget = view
    while widget is not None:
        if type(widget).__module__.startswith(GUI):
            return True
        widget = widget.parent()
    return False


def app_charts(root) -> dict[str, object]:
    """Every chart under ``root``, by :func:`chart_key`."""
    import pyqtgraph as pg

    return {chart_key(v): v for v in root.findChildren(pg.GraphicsView) if chart_key(v)}


# --- what a chart draws -------------------------------------------------------------------------


def _kinds():
    """(lines the tooltip reads, decorations, containers): every other drawn item is unreadable."""
    import pyqtgraph as pg
    from PyQt6.QtWidgets import QGraphicsItemGroup

    from tradebot.gui import plot_hover

    decorations = (pg.InfLineLabel, pg.TextItem, pg.LabelItem, pg.LinearRegionItem, pg.ROI,
                   pg.ArrowItem)
    return plot_hover.DATA_ITEMS, decorations, (pg.ItemGroup, QGraphicsItemGroup)


def drawn_items(box) -> list:
    """Every visible item drawn in ``box``, however it was added: the box's own items and anything
    parented into its view, but not the parts a line or decoration is made of."""
    lines, decorations, containers = _kinds()
    out, stack = [], list(box.childGroup.childItems())
    while stack:
        item = stack.pop()
        if not item.isVisible():
            continue
        if isinstance(item, lines + decorations):
            out.append(item)
        else:
            if not isinstance(item, containers):
                out.append(item)
            stack += item.childItems()
    return out


def _boxes(view) -> list:
    import pyqtgraph as pg

    return [i for i in view.scene().items() if isinstance(i, pg.ViewBox) and i.isVisible()]


OUT_OF_VIEW = "is not in view, so it can't be hovered"
NOTHING_TO_LIST = "has nothing to list it with: no curve or bar of its plot is in view"
NO_DATA = "has nothing to list it with: no curve or bar of its plot has data"


def _bar_centres(item) -> np.ndarray:
    o = item.opts
    n = len(np.atleast_1d(o["height"]))
    if o.get("x") is not None:
        return np.broadcast_to(np.asarray(o["x"], float), (n,))
    x0s = np.broadcast_to(np.asarray(o["x0"], float), (n,))
    right = o.get("x1")
    x1s = (np.broadcast_to(np.asarray(right, float), (n,)) if right is not None
           else x0s + np.broadcast_to(np.asarray(o.get("width") or 0, float), (n,)))
    return (x0s + x1s) / 2


def _where_to_hover(item, box) -> float | str | None:
    """The x to hover ``item`` at; why it can't be hovered (a message's tail); or None when it
    draws nothing (no finite data) or is a horizontal level (listed with the data, see
    :func:`_check_box`)."""
    import pyqtgraph as pg

    (x0, x1), _ = box.viewRange()
    if isinstance(item, pg.InfiniteLine):
        if item.angle % 180 == 0:
            return None
        return item.value() if x0 <= item.value() <= x1 else OUT_OF_VIEW
    if isinstance(item, pg.PlotDataItem):
        return _curve_x(item, box, x0, x1)
    xs = _bar_centres(item)
    xs = xs[np.isfinite(xs)]
    if not len(xs):
        return None
    xs = xs[(xs >= x0) & (xs <= x1)]
    return float(xs[len(xs) // 2]) if len(xs) else OUT_OF_VIEW


def _curve_x(item, box, x0: float, x1: float) -> float | str | None:
    """A curve is hovered in the middle of its visible span: an x listed at its end (a step line's
    last corner) would sit on the curve's very edge, where rounding decides."""
    xs, ys = item.getData()
    if xs is None or len(xs) == 0:
        return None
    xs, ys = np.asarray(xs, float), np.asarray(ys, float)
    xs = xs[np.isfinite(xs) & np.isfinite(ys)]
    if not len(xs):
        return None
    lo, hi = float(xs.min()), float(xs.max())
    if hi - lo < box.viewPixelSize()[0]:  # a step line's riser, one point: hovered at its x
        return lo if x0 <= lo <= x1 else OUT_OF_VIEW
    lo, hi = max(lo, x0), min(hi, x1)
    return (lo + hi) / 2 if lo <= hi else OUT_OF_VIEW


# --- reading a tooltip --------------------------------------------------------------------------


def descriptive(name: str, item=None) -> bool:
    """A name a reader can tell a line by: at least two characters, with letters, not the name of
    a pyqtgraph class nor of the item's own class."""
    import pyqtgraph as pg

    name = name.strip()
    if len(name) < 2 or not any(c.isalpha() for c in name):
        return False
    if isinstance(getattr(pg, name, None), type):
        return False
    return item is None or name != type(item).__name__


def _rows(view, text: str) -> list[str]:
    """The tooltip's rows: its own static explanation (after the values) left out."""
    body = text.removeprefix("<qt>").removesuffix("</qt>")
    own = view.toolTip().removeprefix("<qt>").removesuffix("</qt>")
    if own:
        body = body.removesuffix("<br><br>" + own)
    return body.split("<br>") if body else []


def _heading_ok(rows: list[str]) -> bool:
    return bool(rows) and rows[0].startswith("<b>") and rows[0].removeprefix("<b>").removesuffix(
        "</b>").strip() != ""


def _hover(view, box, x: float, y: float | None = None) -> str:
    """The tooltip at ``x`` and ``y`` (default: mid-height)."""
    from PyQt6.QtCore import QPointF

    from tradebot.gui import plot_hover

    if y is None:
        _, (y0, y1) = box.viewRange()
        y = (y0 + y1) / 2
    return plot_hover.tip_text(view, box.mapViewToScene(QPointF(x, y)))


def _on_line(box, item, x: float) -> float | str | None:
    """Where a reader points at ``item`` at ``x``: the curve's own y there; :data:`OUT_OF_VIEW`
    when that is above or below the plot; None (mid-height) for anything else."""
    import pyqtgraph as pg

    from tradebot.gui import plot_hover

    if not isinstance(item, pg.PlotDataItem):
        return None
    hit = plot_hover._curve_at(item, x, plot_hover.NEAR * box.viewPixelSize()[0])
    if hit is None:
        return None
    _, (y0, y1) = box.viewRange()
    return hit[1] if min(y0, y1) <= hit[1] <= max(y0, y1) else OUT_OF_VIEW


def _check_line(view, box, item, key, x) -> list[str]:
    """Hover ``item`` (named descriptively) at ``x``: what's wrong with its tooltip entry."""
    from tradebot.gui import plot_hover

    name = plot_hover.name_of(item)
    y = _on_line(box, item, x)
    if y == OUT_OF_VIEW:
        return [f"{key}: {name!r} {OUT_OF_VIEW}"]
    text = _hover(view, box, x, y)
    rows = _rows(view, text)
    if getattr(item, "hover_group", None) is not None:  # a fan's run: one row for the run under
        return _check_run(_Spot(box, x, text, rows), item, key)  # the cursor, with its value
    mine = [r.rsplit(": ", 1) for r in rows if ": " in r and r.rsplit(": ", 1)[0] == escape(name)]
    if len(mine) != 1:
        return [f"{key}: hovering {name!r} shows it {len(mine)} times, not once: {text!r}"]
    if not mine[0][1].strip():
        return [f"{key}: hovering {name!r} shows no value: {text!r}"]
    if not _heading_ok(rows):
        return [f"{key}: the tooltip of {name!r} has no date or category: {text!r}"]
    CHECKED.setdefault(key, set()).add(name)
    if getattr(item, "_tip_site", None):
        SITES.add(item._tip_site)
    return []


@dataclass
class _Spot:
    """Where a line was hovered (its box and x), and the tooltip there, whole and as rows."""

    box: object
    x: float
    text: str
    rows: list[str]


def _check_run(spot: _Spot, item, key) -> list[str]:
    """Hovered on one run of a fan (curves sharing a ``hover_group``), the tooltip lists exactly one
    run of the fan: this one, or one drawn within a pixel of it there (runs that coincide look like
    one line, and the tooltip names the one on top)."""
    from tradebot.gui import plot_hover

    box, x, text, rows = spot.box, spot.x, spot.text, spot.rows
    group = item.hover_group
    near = plot_hover.NEAR * box.viewPixelSize()[0]
    peers = {escape(plot_hover.name_of(i)): i for i in plot_hover.data_items(box)
             if getattr(i, "hover_group", None) == group}
    listed = [r.rsplit(": ", 1) for r in rows if ": " in r and r.rsplit(": ", 1)[0] in peers]
    name = plot_hover.name_of(item)
    if len(listed) != 1:
        return [f"{key}: hovering {name!r} lists {len(listed)} runs of {group!r}, not one: {text!r}"]
    shown, mine = (plot_hover._curve_at(i, x, near) for i in (peers[listed[0][0]], item))
    if shown is None or mine is None or abs(shown[1] - mine[1]) > box.viewPixelSize()[1]:
        return [f"{key}: hovering {name!r} lists {listed[0][0]!r}, a run elsewhere: {text!r}"]
    if not listed[0][1].strip():
        return [f"{key}: hovering {name!r} shows no value: {text!r}"]
    if not _heading_ok(rows):
        return [f"{key}: the tooltip of {name!r} has no date or category: {text!r}"]
    CHECKED.setdefault(key, set()).add(name)
    if getattr(item, "_tip_site", None):
        SITES.add(item._tip_site)
    return []


def _check_cells(view, box, key, item) -> list[str]:
    """A plot drawn as cells (a heatmap) with its own ``hover_text``: most of the item's area must
    give a headed tooltip with a value."""
    from PyQt6.QtCore import QPointF

    from tradebot.gui import plot_hover

    rect = item.mapRectToView(item.boundingRect())
    good = total = 0
    for fx in np.linspace(0.05, 0.95, 9):
        for fy in np.linspace(0.05, 0.95, 9):
            point = QPointF(rect.left() + rect.width() * fx, rect.top() + rect.height() * fy)
            rows = _rows(view, plot_hover.tip_text(view, box.mapViewToScene(point)))
            total += 1
            good += _heading_ok(rows) and len(rows) >= 2 and rows[1].strip() != ""
    if good * 2 < total:
        return [f"{key}: hovering its {type(item).__name__} gives a headed tooltip with a value "
                f"on only {good} of {total} points"]
    CHECKED.setdefault(key, set()).add(type(item).__name__)
    return []


def _check_box(view, box, key) -> list[str]:
    from tradebot.gui import plot_hover

    lines, decorations, _ = _kinds()
    plot = plot_hover.plot_of(view, box)
    custom = plot is not None and plot.vb is box and getattr(plot, "hover_text", None) is not None
    items = drawn_items(box)
    data = [i for i in items if isinstance(i, lines)]
    problems = []
    for item in items:
        if isinstance(item, lines + decorations):
            continue
        if custom and not data:  # cells (a heatmap): its own text names them
            problems += _check_cells(view, box, key, item)
        else:
            problems.append(f"{key}: draws a {type(item).__name__}, which the tooltip can't read; "
                            "teach gui/plot_hover.py to read it")
    lines_ok = _check_lines(view, box, key, data)
    if any(_off_view(p) for p in lines_ok):  # zoomed in (by the test, as a user would): the rest
        with _fitted(box):  # of the data is checked on the whole of it, as the chart fits it
            lines_ok = _check_lines(view, box, key, data)
    return problems + lines_ok


def _off_view(problem: str) -> bool:
    return problem.endswith((OUT_OF_VIEW, NOTHING_TO_LIST))


def _check_lines(view, box, key, data) -> list[str]:
    from tradebot.gui import plot_hover

    where = {id(i): _where_to_hover(i, box) for i in data}
    data_x = next((x for x in where.values() if isinstance(x, float)), None)
    has_data = any(where[id(i)] is not None for i in data if not _is_level(i))
    problems = []
    for item in data:
        name = plot_hover.name_of(item)
        if not descriptive(name, item):
            problems.append(f"{key}: a {type(item).__name__} is called {name!r}, which doesn't say "
                            "which line a value belongs to")
            continue
        x = where[id(item)]
        if _is_level(item):
            if data_x is None:
                why = NOTHING_TO_LIST if has_data else NO_DATA
                problems.append(f"{key}: the level {name!r} {why}")
                continue
            x = data_x
        if isinstance(x, str):
            problems.append(f"{key}: {name!r} {x}")
        elif x is not None:
            problems += _check_line(view, box, item, key, x)
    return problems


@contextmanager
def _fitted(box):
    """``box`` fitted to all its data for a while, then back to the range it showed. Its links to
    other charts (Pairs' three share their time axis) are cut for the fit, so the partners don't
    move, and tied again after it."""
    links = (box.linkedView(0), box.linkedView(1))
    partners = {id(p): (p, _range_of(p)) for p in links if p is not None}
    mine = _range_of(box)
    box.setXLink(None)
    box.setYLink(None)
    try:
        box.autoRange(padding=0)
        yield
    finally:
        _set_range(box, mine)
        if links[0] is not None:
            box.setXLink(links[0])
        if links[1] is not None:
            box.setYLink(links[1])
        for partner, shown in partners.values():
            _set_range(partner, shown)


def _range_of(box) -> tuple:
    return [list(r) for r in box.state["targetRange"]], list(box.state["autoRange"])


def _set_range(box, shown) -> None:
    (x, y), (auto_x, auto_y) = shown
    box.setRange(xRange=x, yRange=y, padding=0)
    box.enableAutoRange(x=auto_x, y=auto_y)


def _is_level(item) -> bool:
    import pyqtgraph as pg

    return isinstance(item, pg.InfiniteLine) and item.angle % 180 == 0


def _duplicate_names(view, key) -> list[str]:
    from tradebot.gui import plot_hover

    lines, _, _ = _kinds()
    names = [plot_hover.name_of(i) for box in _boxes(view) for i in drawn_items(box)
             if isinstance(i, lines)]
    twice = sorted({n for n in names if n and names.count(n) > 1})
    return [f"{key}: more than one line is called {n!r}" for n in twice]


def _stray_lines(view, key) -> list[str]:
    """Lines put straight into the scene, outside every plot area: never hovered."""
    import pyqtgraph as pg

    lines, _, _ = _kinds()
    out = []
    for item in view.scene().items():
        if not isinstance(item, (*lines, pg.PlotCurveItem, pg.ImageItem)) or not item.isVisible():
            continue
        parent = item.parentItem()
        while parent is not None and not isinstance(parent, pg.ViewBox):
            parent = parent.parentItem()
        if parent is None:
            out.append(f"{key}: a {type(item).__name__} sits outside every plot area")
    return out


def check_view(view) -> list[str]:
    """What's wrong with the tooltips of one chart; :data:`CHECKED` gets the lines verified."""
    from tradebot.gui import plot_hover

    if not _from_app(view):
        return []  # a test's own plot
    key = chart_key(view)
    if key is None:
        return [f"a chart in {type(view.parent()).__name__} isn't held in an attribute, so the "
                "check can't tell which one it is"]
    if not plot_hover.covered(view):
        return check_readout(view, key) if key in ALLOWED_OFF else [
            f"{key} has its tooltips switched off"]
    size = view.size()
    _lay_out(view)
    try:
        problems = [p for box in _boxes(view) for p in _check_box(view, box, key)]
        problems += _duplicate_names(view, key) + _stray_lines(view, key)
    finally:
        view.resize(size)
    return problems


# --- the chart page's own readout ---------------------------------------------------------------


def _owner(view):
    """The app object holding ``view`` (the chart page holding its canvas)."""
    widget = view.parent()
    while widget is not None:
        if any(value is view for value in vars(widget).values()):
            return widget
        widget = widget.parent()
    return None


def _not_series(owner):
    """What the readout check passes over: markers (signals, events), fills between two lines,
    labels, shaded regions, the crosshair and the user's own drawings; horizontal levels (an
    oscillator's 30 and 70) are fixed, not a value of the hovered bar."""
    import pyqtgraph as pg

    from tradebot.gui.chart import Band

    _, decorations, _ = _kinds()
    kinds = (*decorations, pg.ScatterPlotItem, Band)
    own = {id(i) for pair in owner._cross.values() for i in pair} | {id(i) for i in owner.drawings}
    return lambda item: (isinstance(item, kinds) or id(item) in own or _is_level(item))


class _Readout:
    """A pane's readout as shown, read into ``(name, value)`` entries: a value (a number, an amount
    or a dash, in any colour: a grey line's value is grey too) is named by the muted words right
    before it (``O`` 93,564; ``rsi 14`` 48.3); of two, the first names the row for the rest of it
    (``bbands 20 2`` ``upper`` 101.2 ``middle`` 100.0 → ``bbands 20 2 upper``, ``bbands 20 2
    middle``). A value with no name right before it (the change after the close) is no entry; other
    text (the title, a signal's state) is neither."""

    def __init__(self, html: str, muted: str):
        from html.parser import HTMLParser

        self.entries: list[tuple[str, str]] = []
        rows: list[list[tuple[str, str]]] = [[]]

        class Spans(HTMLParser):
            colour = None

            def handle_starttag(self, tag, attrs):
                if tag == "br":
                    rows.append([])
                elif tag == "span":
                    style = dict(attrs).get("style") or ""
                    self.colour = style.removeprefix("color:").strip().lower()

            def handle_endtag(self, tag):
                if tag == "span":
                    self.colour = None

            def handle_data(self, data):
                text = data.strip()
                if self.colour is not None and text:
                    kind = "value" if VALUE.match(text) else (
                        "name" if self.colour == muted.lower() else "other")
                    rows[-1].append((kind, text))

        Spans().feed(html)
        for row in rows:
            self.entries += _row_entries(row)


#: a value in the readout: 93,564 · -1.9535 · 12.3K · +1.23% · – (no value yet)
VALUE = re.compile(r"^[-+]?[\d,]*\.?\d+[KMBT%]?$|^–$")


def _row_entries(row: list[tuple[str, str]]) -> list[tuple[str, str]]:
    """``(name, value)`` of one readout row of ``(kind, text)`` spans (:class:`_Readout`)."""
    entries, prefix, names = [], "", []
    for kind, text in row:
        if kind == "name":
            names.append(text)
            continue
        if kind == "other":
            names = []
            continue
        if len(names) > 1:
            prefix, names = names[0], names[1:]
        if names:
            entries.append((" ".join([prefix, *names]).strip(), text))
        names = []
    return entries


def check_readout(view, key: str) -> list[str]:
    """The chart page's lines (the candles, each indicator output, the volume) named by its
    crosshair readout: with the crosshair on a bar, each line's pane shows exactly one entry under
    each name the line gives (``readout_names``), with a value, a descriptive name (or the price
    row's O H L C) no other entry of that pane has. :data:`CHECKED` gets the names verified."""
    owner = _owner(view)
    if owner is None or getattr(owner, "df", None) is None or owner.df.empty or not len(owner._x):
        return []  # nothing drawn (a test may set candles without drawing them)
    size = view.size()
    _lay_out(view)
    try:
        problems = _readout_problems(view, owner, key)
        if problems is None:  # no bar in view (never shown, or zoomed off them): on all of them
            with _fitted(owner.price.vb):
                problems = _readout_problems(view, owner, key)
        return problems if problems is not None else [
            f"{key}: no bar is in view, so the crosshair can't be put on one"]
    finally:
        view.resize(size)


def _readout_problems(view, owner, key: str) -> list[str] | None:
    """:func:`check_readout` with the crosshair on the latest bar in view; None when none is."""
    from PyQt6.QtCore import QEvent, QPointF
    from PyQt6.QtWidgets import QApplication

    from tradebot.gui import plot_hover
    from tradebot.gui.chart import OHLC, nearest_bar

    price = owner.price
    (x0, x1), (y0, y1) = price.vb.viewRange()
    shown = owner._x[(owner._x >= x0) & (owner._x <= x1)]
    if not len(shown):
        return None
    i = nearest_bar(owner._x, float(shown[-1]))  # the latest bar in view: past the warm-ups
    owner._mouse_moved(price.vb.mapViewToScene(QPointF(owner._x[i], (y0 + y1) / 2)))
    muted = owner.themes.current.muted
    readouts = {pane: _Readout(label.text, muted).entries for pane, label in owner._legend.items()}
    skip = _not_series(owner)
    problems = []
    for box in _boxes(view):
        pane = plot_hover.plot_of(view, box)
        problems += [p for item in drawn_items(box) if not skip(item)
                     for p in _check_entry(key, item, readouts.get(pane, []), OHLC)]
    for entries in readouts.values():
        names = [n for n, _ in entries]
        problems += [f"{key}: the readout has more than one entry called {n!r}"
                     for n in sorted({n for n in names if names.count(n) > 1})]
    QApplication.sendEvent(view, QEvent(QEvent.Type.Leave))  # the cursor leaves again
    return problems


def _check_entry(key, item, entries, ohlc) -> list[str]:
    """One line's entries in its pane's readout (:func:`check_readout`)."""
    names = getattr(item, "readout_names", None)
    if not names:
        return [f"{key}: a {type(item).__name__} has no readout_names, so the readout can't name "
                "its value"]
    problems = []
    for name in names:
        if not (descriptive(name, item) or name in ohlc):
            problems.append(f"{key}: a {type(item).__name__} is called {name!r} in the readout, "
                            "which doesn't say which line a value belongs to")
            continue
        mine = [value for n, value in entries if n == name]
        if len(mine) != 1:
            problems.append(f"{key}: the readout shows {name!r} {len(mine)} times, not once: "
                            f"{entries!r}")
        elif not mine[0].strip():
            problems.append(f"{key}: the readout shows no value for {name!r}")
        else:
            CHECKED.setdefault(key, set()).add(name)
    return problems


def _lay_out(view) -> None:
    """Give a chart its size, layout and fitted ranges as painting would: tests rarely show their
    charts, and pyqtgraph does all three only once a chart is on screen. Only layout requests are
    processed, nothing else: this also runs while another widget closes or is deleted."""
    import pyqtgraph as pg
    from PyQt6.QtCore import QEvent
    from PyQt6.QtWidgets import QApplication

    if view.width() < 200 or view.height() < 150:  # a page never shown has no room to hover in
        view.resize(max(view.width(), 600), max(view.height(), 400))
    view.resizeEvent(None)  # a hidden widget gets its resize event only when shown
    QApplication.sendPostedEvents(None, QEvent.Type.LayoutRequest)
    for item in view.scene().items():
        if isinstance(item, pg.PlotItem):
            item.layout.activate()
    for item in view.scene().items():
        if isinstance(item, pg.ViewBox):
            item.updateAutoRange()
            item.updateViewRange()


# --- for each test ------------------------------------------------------------------------------


def _signature(view) -> tuple:
    """What a chart shows now: its lines and their data, to tell which charts a test changed."""
    from tradebot.gui import plot_hover

    out = []
    for box in _boxes(view):
        for item in drawn_items(box):
            data = item.getData() if hasattr(item, "getData") else None
            if data is not None and data[0] is not None:
                digest = hash(np.asarray(data[0]).tobytes() + np.asarray(data[1]).tobytes())
            else:
                digest = repr(getattr(item, "opts", ""))
            name = plot_hover.name_of(item) if isinstance(item, plot_hover.DATA_ITEMS) else ""
            out.append((id(item), name, digest))
    return tuple(out), bool(view.property(plot_hover.TIPS_OFF))


def _live_views() -> list:
    import pyqtgraph as pg
    from PyQt6 import sip
    from PyQt6.QtWidgets import QApplication

    if QApplication.instance() is None:
        return []
    return [w for w in QApplication.allWidgets()
            if isinstance(w, pg.GraphicsView) and not sip.isdeleted(w) and _from_app(w)]


def snapshot() -> dict[int, tuple]:
    """The app charts alive before a test, and what they showed."""
    return {id(v): _signature(v) for v in _live_views()}


def check_live_charts(before: dict[int, tuple] | None = None) -> list[str]:
    """:func:`check_view` on every app chart created or changed since ``before``."""
    before = before or {}
    problems = []
    for view in _live_views():
        if before.get(id(view)) != _signature(view):
            problems += check_view(view)
    return list(dict.fromkeys(problems))


#: the watches running, innermost last: only the innermost sees what is drawn and closed
_WATCHES: list[Watch] = []
_FILTER: list = []  #: the application event filter, while a watch needs it


class Watch:
    """One test's charts, checked even when the test closes, deletes or drops them before its end.

    :meth:`start` notes the charts alive. From then on every window a line is drawn into
    (``ViewBox.addItem``, ``setData``, ``setOpts``, see :func:`record_sites`) is held until
    :meth:`finish`, so dropping the last reference can't destroy it; an application event filter
    checks the app charts under a widget the moment it gets a Close or DeferredDelete event, or
    Python calls its ``deleteLater()``, while all of it is still alive. :meth:`finish` checks the
    changed charts still alive, and fails each drawn chart destroyed without any of these (its
    parent dropped, ``sip.delete``): nothing could check it."""

    def __init__(self):
        self.before: dict[int, tuple] = {}
        self.problems: list[str] = []
        self.kept: dict[int, object] = {}
        self.drawn: dict[int, tuple[object, str]] = {}  #: app charts drawn into, and their names
        self.checked: dict[int, tuple] = {}  #: charts checked, and what they showed then
        self._busy: set[int] = set()

    def start(self) -> Watch:
        self.before = snapshot()
        _WATCHES.append(self)
        return self

    def finish(self) -> list[str]:
        from PyQt6 import sip

        try:
            for view in _live_views():
                self._check_if_changed(view)
            lost = [f"{label}: destroyed during the test without a Close or DeferredDelete event "
                    "(a parent dropped, sip.delete), so its tooltips were never checked; close "
                    "it, deleteLater() it, or keep it until the test ends"
                    for i, (view, label) in self.drawn.items()
                    if sip.isdeleted(view) and i not in self.checked]
        finally:
            _WATCHES.remove(self)
            self.kept.clear()
            self.drawn.clear()
            if not _WATCHES:
                _filter_off()
        return list(dict.fromkeys(self.problems + lost))

    def hold(self, box) -> None:
        """Keep the windows ``box`` is shown in alive until :meth:`finish`."""
        scene = box.scene()
        for view in scene.views() if scene is not None else []:
            window = view.window()
            self.kept[id(window)] = window
            self.kept[id(view)] = view
            if id(view) not in self.drawn and _from_app(view):
                label = chart_key(view) or (
                    f"a {type(view).__name__} made at {getattr(view, '_tip_site', None)}")
                self.drawn[id(view)] = (view, label)
        _filter_on()

    def check_under(self, widget) -> None:
        """Check the app charts in and under ``widget`` that changed since :meth:`start`."""
        import pyqtgraph as pg

        views = widget.findChildren(pg.GraphicsView)
        if isinstance(widget, pg.GraphicsView):
            views.append(widget)
        for view in views:
            if id(view) not in self._busy and _from_app(view):
                self._check_if_changed(view)

    def _check_if_changed(self, view) -> None:
        """Check ``view`` unless it shows what it did at the start or at its last check."""
        shown = _signature(view)
        if shown in (self.before.get(id(view)), self.checked.get(id(view))):
            return
        self._busy.add(id(view))
        try:
            self.problems += check_view(view)
            self.checked[id(view)] = shown
        finally:
            self._busy.discard(id(view))


def _filter_on() -> None:
    from PyQt6.QtCore import QEvent, QObject
    from PyQt6.QtWidgets import QApplication, QWidget

    app = QApplication.instance()
    if _FILTER or app is None:
        return
    ending = (QEvent.Type.Close, QEvent.Type.DeferredDelete)

    class Ending(QObject):
        def eventFilter(self, obj, event):
            if event.type() in ending and _WATCHES and isinstance(obj, QWidget):
                _ending(obj)
            return False

    watcher = Ending()
    app.installEventFilter(watcher)
    _FILTER.append((app, watcher))


def _ending(widget) -> None:
    """``widget`` closes or is about to be deleted: check the charts under it while it can be."""
    try:
        _WATCHES[-1].check_under(widget)
    except Exception as e:  # an exception escaping a Qt virtual aborts the process
        _WATCHES[-1].problems.append(f"checking the charts of a {type(widget).__name__} as it "
                                     f"closed failed: {type(e).__name__}: {e}")


def _filter_off() -> None:
    from PyQt6 import sip

    while _FILTER:
        app, watcher = _FILTER.pop()
        if not sip.isdeleted(app):
            app.removeEventFilter(watcher)


# --- every chart, from the source ---------------------------------------------------------------


def _pg_aliases(tree) -> tuple[set[str], dict[str, str]]:
    """The names pyqtgraph is imported as, and names bound to its classes (``Line = pg.X``)."""
    modules, classes = set(), {}
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            modules |= {a.asname or a.name for a in node.names if a.name == "pyqtgraph"}
        elif isinstance(node, ast.ImportFrom) and (node.module or "").startswith("pyqtgraph"):
            classes |= {a.asname or a.name: a.name for a in node.names}
    for node in ast.walk(tree):
        if (isinstance(node, ast.Assign) and len(node.targets) == 1
                and isinstance(node.targets[0], ast.Name) and isinstance(node.value, ast.Attribute)
                and isinstance(node.value.value, ast.Name) and node.value.value.id in modules):
            classes[node.targets[0].id] = node.value.attr
    return modules, classes


def _pg_class(func, modules, classes) -> str | None:
    """The pyqtgraph class a call constructs, if it does."""
    if isinstance(func, ast.Attribute) and isinstance(func.value, ast.Name) \
            and func.value.id in modules:
        return func.attr
    if isinstance(func, ast.Name):
        return classes.get(func.id)
    return None


def _gui_dir() -> Path:
    import tradebot.gui

    return Path(tradebot.gui.__file__).parent


def _rel(path: Path) -> str:
    """``path`` under gui/ (``"chart.py"``); a file elsewhere by its name."""
    return path.relative_to(_gui_dir()).as_posix() if path.is_relative_to(_gui_dir()) else path.name


def gui_files() -> list[Path]:
    return sorted(_gui_dir().rglob("*.py"))


def _parse(files: list[Path]) -> list[tuple[Path, ast.Module]]:
    return [(p, ast.parse(p.read_text(encoding="utf-8"))) for p in files]


def _chart_subclasses(parsed) -> set[str]:
    """The classes that are charts: a pyqtgraph chart class among their bases, or (in any of the
    files) a class that is one."""
    defs = []
    for _, tree in parsed:
        modules, classes = _pg_aliases(tree)
        defs += [(c, modules, classes) for c in ast.walk(tree) if isinstance(c, ast.ClassDef)]
    found: set[str] = set()
    while True:
        more = {c.name for c, modules, classes in defs if c.name not in found and any(
            _pg_class(b, modules, classes) in CHART_CLASSES or _base_name(b) in found
            for b in c.bases)}
        if not more:
            return found
        found |= more


def _base_name(node) -> str | None:
    if isinstance(node, ast.Name):
        return node.id
    return node.attr if isinstance(node, ast.Attribute) else None


def source_charts(files: list[Path] | None = None) -> tuple[set[str], list[str]]:
    """Every chart the GUI source builds, by :func:`chart_key`; and the constructions it can't
    name (a chart in a local or a list), each a failure."""
    parsed = _parse(files or gui_files())
    subclasses = _chart_subclasses(parsed)
    keys, unnamed = set(subclasses), []
    for path, tree in parsed:
        found, bad = _file_charts(path, tree, subclasses)
        keys |= found
        unnamed += bad
    return keys, sorted(set(unnamed))


def _file_charts(path: Path, tree, subclasses: set[str]) -> tuple[set[str], list[str]]:
    modules, classes = _pg_aliases(tree)

    def is_chart(call) -> bool:
        return (isinstance(call, ast.Call)
                and _pg_class(call.func, modules, classes) in CHART_CLASSES)

    makers = {f.name for f in ast.walk(tree) if isinstance(f, ast.FunctionDef)
              and _returned(f, is_chart)}
    keys = set()
    for cls in [c for c in ast.walk(tree) if isinstance(c, ast.ClassDef)]:
        if cls.name not in subclasses:
            keys |= {f"{cls.name}.{attr}" for attr in _self_charts(cls, is_chart, makers)}
    unnamed = [f"{path.name}:{node.lineno}" for node in ast.walk(tree)
               if is_chart(node) and not _kept(tree, node, is_chart)]
    return keys, unnamed


def _returned(func, is_chart) -> set[int]:
    """The ids of the chart constructions ``func`` returns: ``return pg.PlotWidget()``, or
    ``w = pg.PlotWidget() ... return w``."""
    names = {r.value.id for r in ast.walk(func) if isinstance(r, ast.Return)
             and isinstance(r.value, ast.Name)}
    out = {id(r.value) for r in ast.walk(func) if isinstance(r, ast.Return) and is_chart(r.value)}
    out |= {id(a.value) for a in ast.walk(func) if isinstance(a, ast.Assign) and is_chart(a.value)
            and isinstance(a.targets[0], ast.Name) and a.targets[0].id in names}
    return out


def _self_charts(cls, is_chart, makers) -> list[str]:
    """The ``self.<attr>`` a class assigns a chart to, built directly or by a chart maker
    (``make()`` or ``self.make()``)."""
    out = []
    for node in ast.walk(cls):
        if not isinstance(node, ast.Assign) or not isinstance(node.value, ast.Call):
            continue
        func, target = node.value.func, node.targets[0]
        maker = (isinstance(func, ast.Name) and func.id in makers) or (
            isinstance(func, ast.Attribute) and _is_self(func.value) and func.attr in makers)
        if (is_chart(node.value) or maker) and _is_self_attr(target):
            out.append(target.attr)
    return out


def _is_self(node) -> bool:
    return isinstance(node, ast.Name) and node.id == "self"


def _is_self_attr(target) -> bool:
    return isinstance(target, ast.Attribute) and _is_self(target.value)


def _kept(tree, call, is_chart) -> bool:
    """Whether a chart construction is ``self.x = ...`` or returned by the function making it."""
    for node in ast.walk(tree):
        if isinstance(node, ast.Assign) and node.value is call and _is_self_attr(node.targets[0]):
            return True
    homes = [f for f in ast.walk(tree) if isinstance(f, ast.FunctionDef)
             and any(n is call for n in ast.walk(f))]
    return bool(homes) and id(call) in _returned(homes[-1], is_chart)


# --- where each line was drawn ----------------------------------------------------------------


_POSITIONS: dict = {}  #: code object -> its call instructions, (offset, source position)


def _site_of(frame) -> str | None:
    """``"views.py:2399:8"``: the drawing call (:func:`_draw_calls`) running in the first frame in
    the GUI (not the tooltip itself) on the stack."""
    gui = str(_gui_dir())
    while frame is not None:
        path = frame.f_code.co_filename
        if path.startswith(gui) and not path.endswith("plot_hover.py"):
            return _draw_site(Path(path), *_position(frame))
        frame = frame.f_back
    return None


def _position(frame) -> tuple[int, int]:
    """(line, column) of the call ``frame`` is in: the last call instruction at or before its
    ``f_lasti`` (which points at the call, or on newer Pythons past it). Part of the call's source:
    its start, or for a method call wrapped across lines the ``.method`` part."""
    import bisect
    import dis

    code = frame.f_code
    if code not in _POSITIONS:
        _POSITIONS[code] = [(i.offset, i.positions) for i in dis.get_instructions(code)
                            if i.opname.startswith("CALL")]
    calls = _POSITIONS[code]
    at = bisect.bisect_right([offset for offset, _ in calls], frame.f_lasti) - 1
    if at < 0 or calls[at][1].lineno is None:
        return frame.f_lineno, 0
    return calls[at][1].lineno, calls[at][1].col_offset or 0


_CALLS: dict[Path, list] = {}  #: file -> its drawing calls, (span, where)


def _draw_site(path: Path, line: int, col: int) -> str:
    """The innermost drawing call of ``path`` whose source span holds (line, col), by
    :func:`_draw_calls`' ``where``; the position itself when none does."""
    if path not in _CALLS:
        _CALLS[path] = [((n.lineno, n.col_offset), (n.end_lineno, n.end_col_offset), where)
                        for n, where, _ in _draw_calls(path)]
    inside = [(start, end, where) for start, end, where in _CALLS[path]
              if start <= (line, col) < end]
    if not inside:
        return f"{_rel(path)}:{line}:{col}"
    # the innermost: starting last, and of those (a.b(...).c(...)) ending first
    return max(inside, key=lambda c: (c[0], (-c[1][0], -c[1][1])))[2]


def record_sites() -> None:
    """Tag every line and chart pyqtgraph makes from now on with the GUI call that made it (None:
    not made by the GUI, e.g. a test's own plot; a chart of a GUI class made by a test gets its
    class); and tell the running :class:`Watch` about every chart a line is drawn into."""
    import sys

    import pyqtgraph as pg

    for cls in (pg.PlotDataItem, pg.BarGraphItem, pg.InfiniteLine, pg.GraphicsView):
        if getattr(cls.__init__, "_records_site", False):
            continue
        original = cls.__init__

        def init(self, *args, _original=original, **kwargs):
            _original(self, *args, **kwargs)
            if not hasattr(self, "_tip_site"):  # the outermost class: PlotDataItem, not its parts
                kind = type(self)
                self._tip_site = _site_of(sys._getframe(1)) or (
                    f"{kind.__module__}.{kind.__qualname__}" if kind.__module__.startswith(GUI)
                    else None)

        init._records_site = True
        cls.__init__ = init
    for cls, method, box_of in ((pg.ViewBox, "addItem", lambda self: self),
                                (pg.PlotDataItem, "setData", lambda self: self.getViewBox()),
                                (pg.BarGraphItem, "setOpts", lambda self: self.getViewBox())):
        original = getattr(cls, method)
        if getattr(original, "_records_site", False):
            continue

        def drawing(self, *args, _original=original, _box_of=box_of, **kwargs):
            box = _box_of(self) if _WATCHES else None
            if box is not None:
                _WATCHES[-1].hold(box)
            return _original(self, *args, **kwargs)

        drawing._records_site = True
        setattr(cls, method, drawing)
    _check_on_delete_later()


def _check_on_delete_later() -> None:
    """Check the charts under a widget when Python asks to delete it: a test that drops its last
    reference right after leaves Qt holding a page without its Python attributes (the names of
    its charts) until the deletion runs."""
    from PyQt6.QtCore import QObject, QThread
    from PyQt6.QtWidgets import QWidget

    original = QObject.deleteLater
    if getattr(original, "_records_site", False):
        return

    def delete_later(self, _original=original):
        if _WATCHES and isinstance(self, QWidget) and self.thread() is QThread.currentThread():
            _ending(self)
        return _original(self)

    delete_later._records_site = True
    QObject.deleteLater = delete_later


def _draw_calls(path: Path):
    """``(call, where, tree)`` for every call in ``path`` that draws a line; ``where`` is the
    call's ``file:line:column``, as :func:`_site_of` names it."""
    tree = ast.parse(path.read_text(encoding="utf-8"))
    modules, classes = _pg_aliases(tree)
    rel = _rel(path)
    for node in ast.walk(tree):
        if isinstance(node, ast.Call) and (
                _pg_class(node.func, modules, classes) in LINE_CLASSES
                or (isinstance(node.func, ast.Attribute) and node.func.attr in LINE_METHODS)):
            yield node, f"{rel}:{node.lineno}:{node.col_offset}", tree


def _scanned(path: Path) -> bool:
    return _rel(path) not in OWN_READOUT


def line_sites() -> set[str]:
    """Every call in the GUI source (but the chart page) that draws a line."""
    return {where for path in gui_files() if _scanned(path) for _, where, _ in _draw_calls(path)}


# --- every line, from the source ----------------------------------------------------------------


def _literal_names(func_node, var: str, call) -> list | None:
    """The values ``var`` takes in the innermost ``for ... in <literal tuples>`` loop around
    ``call``; None when it isn't bound that way."""
    loops = [n for n in ast.walk(func_node) if isinstance(n, ast.For)
             and any(c is call for c in ast.walk(n))]
    for loop in reversed(loops):  # ast.walk goes outside in
        targets = loop.target.elts if isinstance(loop.target, ast.Tuple) else [loop.target]
        names = [t.id if isinstance(t, ast.Name) else None for t in targets]
        if var not in names:
            continue
        if not isinstance(loop.iter, ast.Tuple | ast.List):
            return None
        at, out = names.index(var), []
        for elt in loop.iter.elts:
            parts = elt.elts if isinstance(elt, ast.Tuple) and len(targets) > 1 else [elt]
            value = parts[at] if at < len(parts) else None
            out.append(value.value if isinstance(value, ast.Constant) else ...)
        return out
    return None


def unnamed_lines(path: Path) -> list[str]:
    """Every call in ``path`` that draws a line without a usable ``name=``: none, an empty or
    None literal, ``**kwargs`` that can't be checked, or a loop over literals with an empty one."""
    out = []
    for node, where, tree in _draw_calls(path):
        where = f"{where}: {ast.unparse(node.func)}(...)"
        if any(k.arg is None for k in node.keywords):
            out.append(f"{where} passes **kwargs, so its name can't be checked")
            continue
        name = next((k.value for k in node.keywords if k.arg == "name"), None)
        if name is None:
            out.append(f"{where} has no name=")
        elif isinstance(name, ast.Constant) and not (isinstance(name.value, str)
                                                    and descriptive(name.value)):
            out.append(f"{where} is named {name.value!r}")
        elif isinstance(name, ast.Name):
            out += _loop_names(tree, node, name.id, where)
    return out


def _loop_names(tree, call, var: str, where: str) -> list[str]:
    home = [f for f in ast.walk(tree) if isinstance(f, ast.FunctionDef)
            and any(n is call for n in ast.walk(f))]
    values = _literal_names(home[-1], var, call) if home else None
    bad = [v for v in values or [] if v is not ... and not (isinstance(v, str) and descriptive(v))]
    return [f"{where} is named {bad[0]!r} in one of its loop's cases"] if bad else []


def tips_off_outside_the_chart_page(files: list[Path] | None = None) -> list[str]:
    """Charts switching their tooltips off anywhere but the chart page."""
    return [f"{_rel(p)}: uses TIPS_OFF" for p in files or gui_files()
            if _scanned(p) and p.name != "plot_hover.py"
            and "TIPS_OFF" in p.read_text(encoding="utf-8")]


# --- the end of a run ---------------------------------------------------------------------------


@dataclass
class Run:
    """What a run did, to tell a full run (:func:`partial_reason`). ``collected``/``ran``: the
    test ids collected and those that reported; ``files``: the test files collected;
    ``workers``/``states``: the pytest-xdist workers started and the results they sent (0 and 0
    without xdist)."""

    option: object
    exitstatus: int
    every_file: set[str]
    collected: set[str]
    ran: set[str]
    files: set[str]
    workers: int = 0
    states: int = 0


def partial_reason(run: Run) -> str | None:
    """Why a run can't judge which charts the whole suite draws, or None for a full run."""
    option = run.option
    checks = (
        (any(getattr(option, o, False) for o in ("collectonly", "setuponly", "setupplan")),
         "nothing ran"),
        # OK and TESTS_FAILED only: not interrupted, nor an internal or usage error
        (run.exitstatus not in (0, 1), f"the run ended with exit status {int(run.exitstatus)}"),
        (any(getattr(option, o, None) for o in ("keyword", "markexpr", "deselect", "lf",
                                                "stepwise")), "tests were selected"),
        (run.files != run.every_file, "not every test file was collected"),
        (not run.collected or run.ran != run.collected, "not every collected test ran"),
        (run.workers != run.states, f"{run.workers - run.states} pytest-xdist worker(s) sent no "
                                    "result"),
    )
    return next((why for bad, why in checks if bad), None)


def verdict(states: list[dict], known: set[str], sites: set[str], unnamed: list[str]) -> list[str]:
    """For a full run: the charts the source builds that can't be named, and the charts and
    line-drawing calls no test drew with data and verified."""
    checked = {k for s in states for k in s["checked"]}
    verified = {k for s in states for k in s.get("sites", [])}
    return ([f"{u}: a chart the check can't name (not self.<attr> = ..., nor returned by the "
             "function making it)" for u in unnamed]
            + [f"chart {k}: no test drew it with data" for k in sorted(known - checked)]
            + [f"{k}: no test drew a line here" for k in sorted(sites - verified)])
