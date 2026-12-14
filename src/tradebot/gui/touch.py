# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Touchscreen gestures.

Gesture set, following common platform guidelines (Material, Fiori, Windows):

==============================  ====================================================
gesture                         action on charts
==============================  ====================================================
one-finger drag                 pan
flick (fast drag + release)     pan with momentum
pinch / spread (two fingers)    zoom around the fingers, per axis: a horizontal
                                pinch zooms time, a vertical pinch zooms price
two-finger drag                 pan while zooming
tap                             crosshair / OHLC readout, places drawing points
double-tap                      reset the view (auto range)
long press (500 ms)             context menu (secondary actions only)
==============================  ====================================================

Scrollable lists and tables get kinetic flick scrolling via :func:`enable_kinetic_scroll`.
Two-finger tap is deliberately not used (poor discoverability).

:class:`TouchTracker` holds the platform-independent gesture logic and is
unit-testable without a touchscreen; :class:`TouchController` feeds it real
Qt touch events and runs the long-press timer and flick momentum.
"""

from __future__ import annotations

import math
import time
import weakref
from dataclasses import dataclass, field

from PyQt6 import sip
from PyQt6.QtCore import QEvent, QObject, QPoint, QPointF, Qt, QTimer
from PyQt6.QtGui import QEventPoint, QInputDevice, QWindow
from PyQt6.QtWidgets import QAbstractItemView, QApplication, QHeaderView, QScroller, QToolTip, QWidget

TAP_SLOP_PX = 12.0  #: movement below this still counts as a tap / long press
LONG_PRESS_S = 0.5
DOUBLE_TAP_S = 0.3
DOUBLE_TAP_SLOP_PX = 40.0
MIN_PINCH_SPAN_PX = 40.0  #: finger distance on an axis below this does not zoom that axis
FLICK_MIN_SPEED = 400.0  #: px/s at release to start momentum
FLICK_FRICTION = 4.0  #: exponential decay per second


class GestureHandler:
    """Receives recognized gestures; positions are widget-local pixels. Override what you need."""

    def on_pan(self, dx: float, dy: float, x: float, y: float) -> None: ...
    def on_pinch(self, cx: float, cy: float, sx: float, sy: float) -> None: ...
    def on_tap(self, x: float, y: float) -> None: ...
    def on_double_tap(self, x: float, y: float) -> None: ...
    def on_long_press(self, x: float, y: float) -> None: ...
    def on_gesture_start(self, x: float, y: float) -> None: ...


@dataclass
class TouchTracker:
    """Turns raw touch point updates into gestures.

    Feed :meth:`update` with the full set of current touch points
    (``{id: (x, y)}``) on every touch event, :meth:`release` when the last finger
    lifts, and call :meth:`poll` periodically for long-press detection.
    """

    handler: GestureHandler
    points: dict[int, tuple[float, float]] = field(default_factory=dict)
    _start: tuple[float, float] | None = None
    _start_t: float = 0.0
    _moved: bool = False
    _max_fingers: int = 0
    _long_pressed: bool = False
    _last_tap: tuple[float, float, float] | None = None  # x, y, t
    _samples: list[tuple[float, float, float]] = field(default_factory=list)  # x, y, t of the single finger

    def update(self, points: dict[int, tuple[float, float]], t: float) -> None:
        if not self.points:  # first finger down: new gesture
            x, y = next(iter(points.values()))
            self._start, self._start_t = (x, y), t
            self._moved, self._max_fingers, self._long_pressed = False, 0, False
            self._samples = [(x, y, t)]
            self.handler.on_gesture_start(x, y)
            self.points = dict(points)
            self._max_fingers = len(points)
            return
        self._max_fingers = max(self._max_fingers, len(points))
        if set(points) != set(self.points):
            # finger added or lifted: rebase so the remaining fingers don't cause a jump
            self.points = dict(points)
            self._samples = []
            return
        if len(points) == 1:
            (pid, (x, y)), = points.items()
            px, py = self.points[pid]
            if not self._moved and math.dist((x, y), self._start) > TAP_SLOP_PX:
                self._moved = True
            if self._moved and not self._long_pressed:
                self.handler.on_pan(x - px, y - py, x, y)
                self._samples = [s for s in self._samples if t - s[2] <= 0.1] + [(x, y, t)]
        elif len(points) >= 2:
            self._moved = True
            ids = sorted(points)[:2]
            (ax, ay), (bx, by) = (points[i] for i in ids)
            (pax, pay), (pbx, pby) = (self.points[i] for i in ids)
            cx, cy = (ax + bx) / 2, (ay + by) / 2
            pcx, pcy = (pax + pbx) / 2, (pay + pby) / 2
            if cx != pcx or cy != pcy:
                self.handler.on_pan(cx - pcx, cy - pcy, cx, cy)
            sx = _ratio(abs(ax - bx), abs(pax - pbx))
            sy = _ratio(abs(ay - by), abs(pay - pby))
            if sx != 1.0 or sy != 1.0:
                self.handler.on_pinch(cx, cy, sx, sy)
        self.points = dict(points)

    def poll(self, t: float) -> None:
        """Fire a long press once a single finger rests long enough."""
        if (len(self.points) == 1 and self._max_fingers == 1 and not self._moved and not self._long_pressed
                and t - self._start_t >= LONG_PRESS_S):
            self._long_pressed = True
            self.handler.on_long_press(*self._start)

    def release(self, t: float) -> tuple[float, float] | None:
        """Last finger lifted. Returns a flick velocity (px/s) if the gesture ended in a flick."""
        velocity = None
        if self._max_fingers == 1 and self._start is not None:
            if not self._moved and not self._long_pressed and t - self._start_t < LONG_PRESS_S:
                x, y = self._start
                last = self._last_tap
                if last and t - last[2] <= DOUBLE_TAP_S and math.dist((x, y), last[:2]) <= DOUBLE_TAP_SLOP_PX:
                    self._last_tap = None
                    self.handler.on_double_tap(x, y)
                else:
                    self._last_tap = (x, y, t)
                    self.handler.on_tap(x, y)
            elif self._moved and len(self._samples) >= 2:
                (x0, y0, t0), (x1, y1, t1) = self._samples[0], self._samples[-1]
                if t1 > t0 and t - t1 < 0.05:
                    vx, vy = (x1 - x0) / (t1 - t0), (y1 - y0) / (t1 - t0)
                    if math.hypot(vx, vy) >= FLICK_MIN_SPEED:
                        velocity = (vx, vy)
        self.points = {}
        self._start = None
        return velocity


def _ratio(new: float, old: float) -> float:
    if new < MIN_PINCH_SPAN_PX or old < MIN_PINCH_SPAN_PX:
        return 1.0
    return new / old


class TouchController(QObject):
    """Installs on a widget (e.g. a graphics view's viewport) and drives a :class:`TouchTracker`.

    Touch events are consumed, so Qt does not additionally synthesize mouse
    events for them. Mouse and wheel input keep working unchanged.
    """

    def __init__(self, widget: QWidget, handler: GestureHandler):
        super().__init__(widget)
        self.widget, self.handler = widget, handler
        self.tracker = TouchTracker(handler)
        widget.setAttribute(Qt.WidgetAttribute.WA_AcceptTouchEvents, True)
        widget.installEventFilter(self)
        self._long_press_timer = QTimer(self, interval=50, timeout=self._poll)
        self._flick_timer = QTimer(self, interval=16, timeout=self._flick_step)
        self._flick_v = (0.0, 0.0)
        self._flick_pos = (0.0, 0.0)
        self._flick_t = 0.0

    def eventFilter(self, obj, event):
        et = event.type()
        if et not in (QEvent.Type.TouchBegin, QEvent.Type.TouchUpdate, QEvent.Type.TouchEnd, QEvent.Type.TouchCancel):
            return False
        now = time.monotonic()
        if et == QEvent.Type.TouchBegin:
            self._flick_timer.stop()  # touching the screen stops momentum
        if et == QEvent.Type.TouchCancel:
            self.tracker.points = {}
            self._long_press_timer.stop()
            return True
        active = {}
        for p in event.points():
            if p.state() != QEventPoint.State.Released:
                local = self.widget.mapFromGlobal(p.globalPosition())
                active[p.id()] = (local.x(), local.y())
        if active:
            self.tracker.update(active, now)
            self._long_press_timer.start()
        if et == QEvent.Type.TouchEnd or not active:
            self._long_press_timer.stop()
            velocity = self.tracker.release(now)
            if velocity:
                self._start_flick(velocity, event.points()[0])
        event.accept()
        return True

    def _poll(self):
        self.tracker.poll(time.monotonic())
        if not self.tracker.points or self.tracker._long_pressed or self.tracker._moved:
            self._long_press_timer.stop()

    def _start_flick(self, velocity, point):
        local = self.widget.mapFromGlobal(point.globalPosition())
        self._flick_v, self._flick_pos, self._flick_t = velocity, (local.x(), local.y()), time.monotonic()
        self._flick_timer.start()

    def _flick_step(self):
        now = time.monotonic()
        dt, self._flick_t = now - self._flick_t, now
        decay = math.exp(-FLICK_FRICTION * dt)
        vx, vy = self._flick_v[0] * decay, self._flick_v[1] * decay
        self._flick_v = (vx, vy)
        if math.hypot(vx, vy) < 30:
            self._flick_timer.stop()
            return
        x, y = self._flick_pos
        self.handler.on_pan(vx * dt, vy * dt, x, y)


class PlotTouchHandler(GestureHandler):
    """Chart gestures for pyqtgraph views (``GraphicsLayoutWidget`` / ``PlotWidget``).

    ``plot_at(scene_pos)`` returns the PlotItem under a point; ``on_tap`` /
    ``on_long_press`` receive the scene position (and the global position for menus).
    ``on_reset`` replaces the default double-tap reset (auto range of the touched plot).
    """

    def __init__(self, view, plot_at, on_tap=None, on_long_press=None, on_reset=None):
        self.view, self.plot_at = view, plot_at
        self.tap_cb, self.long_press_cb, self.reset_cb = on_tap, on_long_press, on_reset
        self._plot = None

    def _scene(self, x, y) -> QPointF:
        return self.view.mapToScene(QPoint(round(x), round(y)))

    def on_gesture_start(self, x, y):
        self._plot = self.plot_at(self._scene(x, y))

    def on_pan(self, dx, dy, x, y):
        if self._plot is None:
            return
        vb = self._plot.vb
        a = vb.mapSceneToView(self._scene(x - dx, y - dy))
        b = vb.mapSceneToView(self._scene(x, y))
        mx, my = vb.state["mouseEnabled"]  # touch honours the same axis locks as the mouse
        vb.translateBy(x=(a.x() - b.x()) * mx, y=(a.y() - b.y()) * my)  # content follows the finger

    def on_pinch(self, cx, cy, sx, sy):
        if self._plot is None:
            return
        vb = self._plot.vb
        mx, my = vb.state["mouseEnabled"]
        vb.scaleBy(s=(1 / sx if mx else 1, 1 / sy if my else 1), center=vb.mapSceneToView(self._scene(cx, cy)))

    def on_double_tap(self, x, y):
        if self.reset_cb:
            self.reset_cb()
            return
        plot = self.plot_at(self._scene(x, y)) or self._plot
        if plot is not None:
            plot.autoRange()  # fit now (this also disables auto range in pyqtgraph) ...
            plot.enableAutoRange()  # ... then keep following new data

    def on_tap(self, x, y):
        if self.tap_cb:
            self.tap_cb(self._scene(x, y))

    def on_long_press(self, x, y):
        if self.long_press_cb:
            self.long_press_cb(self._scene(x, y), self.view.mapToGlobal(QPoint(round(x), round(y))))


class LongPressTooltips(QObject):
    """Touchscreens have no hover: pressing and holding a widget inside ``root`` shows its tooltip, or a table
    cell's (#70); with ``on_long_press``, that's called with the global position instead (e.g. a context menu).
    Mouse input is left alone.

    It watches the input of the top-level window ``root`` is shown in, where every touch and mouse event
    arrives first, rather than every event of the app: a filter on the application runs Python for each
    paint, polish and layout of every widget, which made a theme switch twice as slow (#353). Native child
    windows (a widget with its own ``QWindow``, e.g. ``WA_NativeWindow``) aren't watched: input to them
    doesn't pass the top-level window. ``root`` itself gets a small filter for its Show event, which is
    when the window it's in is known (it may not exist yet, or ``root`` may move to another one)."""

    def __init__(self, root: QWidget, on_long_press=None):
        super().__init__(root)
        self.root = root
        self.on_long_press = on_long_press
        _LongPressFilter.shared().add(self)
        root.installEventFilter(self)
        self._watch_window()

    def eventFilter(self, obj, event):
        if event.type() == QEvent.Type.Show:
            self._watch_window()
        return False

    def _watch_window(self) -> None:
        window = self.root.window().windowHandle()
        if window is not None:
            _LongPressFilter.shared().watch(window)

    def show_at(self, widget: QWidget, pos: QPoint) -> None:
        """A long press at ``pos`` on ``widget`` ended: show the tooltip (or call back) if it's inside ``root``."""
        if not (widget is self.root or self.root.isAncestorOf(widget)) or not self.root.isVisible():
            return
        if self.on_long_press is not None:
            self.on_long_press(pos)
            return
        text = tooltip_at(widget, pos)
        if text:
            QToolTip.showText(pos, text, widget)


_PRESS_EVENTS = frozenset((QEvent.Type.TouchBegin, QEvent.Type.MouseButtonPress))
_MOVE_EVENTS = frozenset((QEvent.Type.TouchUpdate, QEvent.Type.MouseMove))
_END_EVENTS = frozenset((QEvent.Type.TouchEnd, QEvent.Type.TouchCancel, QEvent.Type.MouseButtonRelease))
_LONG_PRESS_EVENTS = _PRESS_EVENTS | _MOVE_EVENTS | _END_EVENTS


class _LongPressFilter(QObject):
    """The one filter behind every :class:`LongPressTooltips`, on the windows their roots are shown in: it
    times the press, then hands the widget under the finger to each of them. It holds them weakly, and
    leaves the windows at the first press after the last of them is gone."""

    _instance: _LongPressFilter | None = None

    @classmethod
    def shared(cls) -> _LongPressFilter:
        if cls._instance is None or sip.isdeleted(cls._instance):
            cls._instance = cls(QApplication.instance())
        return cls._instance

    def __init__(self, app: QApplication):
        super().__init__(app)
        self.targets: weakref.WeakSet[LongPressTooltips] = weakref.WeakSet()
        self.windows: list[QWindow] = []
        self._press: QPoint | None = None  # global position of the finger, while it may become a long press
        self._timer = QTimer(self, singleShot=True, interval=int(LONG_PRESS_S * 1000))
        self._timer.timeout.connect(self._show)

    def add(self, target: LongPressTooltips) -> None:
        # no slot on `destroyed`: it can fire while Python collects garbage, and running Python then crashes
        self.targets.add(target)

    def watch(self, window: QWindow) -> None:
        self.windows = [w for w in self.windows if not sip.isdeleted(w)]
        if not any(w is window for w in self.windows):
            self.windows.append(window)
            window.installEventFilter(self)

    def _alive(self) -> list[LongPressTooltips]:
        return [t for t in list(self.targets) if not sip.isdeleted(t)]

    def _leave_windows(self) -> None:
        """No root is left: stop watching the windows (until a new root is shown)."""
        self._cancel()
        for window in self.windows:
            if not sip.isdeleted(window):
                window.removeEventFilter(self)
        self.windows = []

    def eventFilter(self, obj, event):
        kind = event.type()
        if kind not in _LONG_PRESS_EVENTS:  # most events: out again at once
            return False
        if kind in _PRESS_EVENTS:
            if not self._alive():  # the roots are gone (checked here, where it's rare and cheap)
                self._leave_windows()
            elif _from_touchscreen(event):
                pos = event.points()[0].globalPosition().toPoint() if kind == QEvent.Type.TouchBegin \
                    else event.globalPosition().toPoint()
                if self._press is None or (pos - self._press).manhattanLength() > TAP_SLOP_PX:
                    self._press = pos
                    self._timer.start()
        elif kind in _MOVE_EVENTS:
            if self._press is not None:
                pos = event.points()[0].globalPosition().toPoint() if kind == QEvent.Type.TouchUpdate \
                    else event.globalPosition().toPoint()
                if (pos - self._press).manhattanLength() > TAP_SLOP_PX:  # a drag or scroll, not a press
                    self._cancel()
        else:
            self._cancel()
        return False

    def _cancel(self):
        self._timer.stop()
        self._press = None

    def _show(self):
        pos, self._press = self._press, None
        widget = QApplication.widgetAt(pos) if pos is not None else None
        if widget is None:
            return
        for target in self._alive():
            target.show_at(widget, pos)


def tooltip_at(widget: QWidget, global_pos: QPoint) -> str:
    """The tooltip a hover at ``global_pos`` would show: a table cell's, else the nearest widget's."""
    while widget is not None:
        view = widget.parent()
        if isinstance(view, QHeaderView) and widget is view.viewport():
            section = view.logicalIndexAt(widget.mapFromGlobal(global_pos))
            text = view.model().headerData(section, view.orientation(), Qt.ItemDataRole.ToolTipRole) \
                if section >= 0 and view.model() is not None else None
            if text:
                return text
        elif isinstance(view, QAbstractItemView) and widget is view.viewport():
            index = view.indexAt(widget.mapFromGlobal(global_pos))
            text = index.data(Qt.ItemDataRole.ToolTipRole) if index.isValid() else None
            if text:
                return text
        if widget.toolTip():
            return widget.toolTip()
        widget = widget.parentWidget()
    return ""


def _from_touchscreen(event) -> bool:
    device = event.device() if hasattr(event, "device") else None
    return device is not None and device.type() == QInputDevice.DeviceType.TouchScreen


def enable_kinetic_scroll(view: QWidget) -> None:
    """Flick scrolling with momentum for lists, tables and scroll areas."""
    if isinstance(view, QAbstractItemView):
        view.setVerticalScrollMode(QAbstractItemView.ScrollMode.ScrollPerPixel)
        view.setHorizontalScrollMode(QAbstractItemView.ScrollMode.ScrollPerPixel)
    target = view.viewport() if hasattr(view, "viewport") else view
    QScroller.grabGesture(target, QScroller.ScrollerGestureType.TouchGesture)


def has_touchscreen() -> bool:
    return any(d.type() == QInputDevice.DeviceType.TouchScreen for d in QInputDevice.devices())
