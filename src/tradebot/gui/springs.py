# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Rune Vibrancy's springy controls (#376): checkboxes drawn as switches whose knob springs
across, and the sliding indicator of segmented buttons.

The switch is drawn by the app's style (:class:`tradebot.gui.liquid_popups.LiquidStyle` calls
:func:`draw_switch`), so every checkbox gets it with no widget of its own; in Rune Vibrancy the
stylesheet leaves the checkboxes' indicator alone, and Qt asks the style. A switch remembers
the state it last showed and when that changed in two dynamic properties, and asks for another
frame while its knob travels.

How they move follows the Glass motion setting (:mod:`tradebot.gui.motion`): a spring with a
slight overshoot at full, a short ease at calm, a jump when off.
"""

from __future__ import annotations

import time

from PyQt6.QtCore import QEasingCurve, QPointF, QPropertyAnimation, QRect, QRectF, Qt, QTimer
from PyQt6.QtGui import QColor, QPainter, QPen
from PyQt6.QtWidgets import QAbstractButton, QButtonGroup, QFrame, QStyle, QStyleOption, QWidget

from tradebot.gui import motion

SWITCH_W, SWITCH_H = 34, 20  #: px, the sketch's 38 x 22 at its 13 px text, our controls' size
KNOB_INSET = 2  #: px between the knob and the track's edge
SPRING_MS, EASE_MS = 420, 160  #: how long the knob travels: full motion, calm
FRAME_MS = 16
_SHOWN, _SINCE = "switchShown", "switchSince"  #: the dynamic properties of a switch


def spring(x: float) -> float:
    """0..1 -> 0..1, past 1 by about 8 % on the way (the sketch's cubic-bezier(.3,1.5,.5,1))."""
    if x >= 1.0:
        return 1.0
    c1 = 1.4
    c3 = c1 + 1
    return 1 + c3 * (x - 1) ** 3 + c1 * (x - 1) ** 2


def ease(x: float) -> float:
    return 1.0 if x >= 1.0 else 1 - (1 - x) ** 3


def travel(level: str) -> tuple[float, object]:
    """How long a knob travels (s) and along which curve, at Glass motion ``level``."""
    if level == "full":
        return SPRING_MS / 1000, spring
    if level == "calm":
        return EASE_MS / 1000, ease
    return 0.0, ease


def knob_position(widget: QWidget | None, on: bool, now: float | None = None) -> float:
    """Where the knob of ``widget``'s switch is, 0 (off) to 1 (on), past 1 or below 0 while it
    springs. Starts it travelling when ``on`` differs from what the switch showed last."""
    target = 1.0 if on else 0.0
    if widget is None:
        return target
    now = time.monotonic() if now is None else now
    shown = widget.property(_SHOWN)
    if shown is None:  # first drawn: where it is, no travel
        widget.setProperty(_SHOWN, on)
        return target
    if bool(shown) != on:
        widget.setProperty(_SHOWN, on)
        widget.setProperty(_SINCE, now)
    since = widget.property(_SINCE)
    duration, curve = travel(motion.current)
    if since is None or duration <= 0:
        return target
    x = (now - since) / duration
    if x >= 1.0:
        widget.setProperty(_SINCE, None)
        return target
    QTimer.singleShot(FRAME_MS, widget.update)  # the next frame; dropped if the widget goes
    k = curve(x)
    return k if on else 1.0 - k


def draw_switch(p: QPainter, opt: QStyleOption, widget: QWidget | None, theme) -> None:
    """A checkbox as a switch: a pill track (the accent when on) and a white knob."""
    on = bool(opt.state & QStyle.StateFlag.State_On)
    enabled = bool(opt.state & QStyle.StateFlag.State_Enabled)
    r = QRectF(opt.rect)
    h = min(r.height(), SWITCH_H)
    track = QRectF(r.left(), r.center().y() - h / 2, min(r.width(), SWITCH_W), h)
    at = knob_position(widget, on)
    p.save()
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.setPen(Qt.PenStyle.NoPen)
    if not enabled:
        p.setOpacity(0.4)
    off_fill, on_fill = QColor(255, 255, 255, 34), QColor(theme.accent)
    fill = QColor(*(round(a + (b - a) * min(max(at, 0.0), 1.0)) for a, b in
                    zip(off_fill.getRgb(), on_fill.getRgb(), strict=True)))
    p.setBrush(fill)
    p.drawRoundedRect(track, h / 2, h / 2)
    if opt.state & QStyle.StateFlag.State_HasFocus:  # inside the track: the style's area ends there
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.setPen(QPen(QColor(255, 255, 255, 170), 1.5))
        p.drawRoundedRect(track.adjusted(0.75, 0.75, -0.75, -0.75), h / 2 - 0.75, h / 2 - 0.75)
        p.setPen(Qt.PenStyle.NoPen)
    d = h - 2 * KNOB_INSET
    x = track.left() + KNOB_INSET + at * (track.width() - 2 * KNOB_INSET - d)
    shadow = QColor(0, 0, 0, 70)
    p.setBrush(shadow)
    p.drawEllipse(QRectF(x, track.top() + KNOB_INSET + 1, d, d))
    p.setBrush(QColor("#fbfbfb"))
    p.drawEllipse(QRectF(x, track.top() + KNOB_INSET, d, d))
    p.restore()


def draw_item_check(p: QPainter, opt: QStyleOption, theme) -> None:
    """A check in a list or table (a switch would be too wide there): a rounded box, ticked."""
    on = bool(opt.state & QStyle.StateFlag.State_On)
    side = min(opt.rect.width(), opt.rect.height(), 16)
    box = QRectF(0, 0, side, side)
    box.moveCenter(QRectF(opt.rect).center())
    p.save()
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    if on:
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor(theme.accent))
    else:
        p.setPen(QPen(QColor(theme.muted), 1.5))
        p.setBrush(Qt.BrushStyle.NoBrush)
    p.drawRoundedRect(box.adjusted(0.75, 0.75, -0.75, -0.75), 4, 4)
    if on:
        pen = QPen(QColor(theme.accent_ink), 1.8)
        pen.setCapStyle(Qt.PenCapStyle.RoundCap)
        pen.setJoinStyle(Qt.PenJoinStyle.RoundJoin)
        p.setPen(pen)
        o = box.topLeft()
        tick = ((0.26, 0.52), (0.43, 0.68), (0.74, 0.34))  # a share of the box's side
        p.drawPolyline([o + QPointF(side * x, side * y) for x, y in tick])
    p.restore()


class SegmentKnob(QFrame):
    """The indicator under a segmented row's checked button, sliding to the next one picked
    (Rune Vibrancy); hidden in the other themes, whose checked button is filled instead."""

    def __init__(self, frame: QFrame, group: QButtonGroup):
        super().__init__(frame, objectName="SegmentKnob")
        self.group = group
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents)
        self.lower()
        self._slide = QPropertyAnimation(self, b"geometry", self)
        group.buttonToggled.connect(self._toggled)
        frame.installEventFilter(self)

    def target(self) -> QRect | None:
        button = self.group.checkedButton()
        return button.geometry() if isinstance(button, QAbstractButton) else None

    def eventFilter(self, obj, event):
        if event.type() in (event.Type.Resize, event.Type.LayoutRequest, event.Type.Show):
            self.snap()
        return False

    def snap(self):
        """At the checked button at once (a resize, the first show)."""
        to = self.target()
        if to is not None and self._slide.state() != QPropertyAnimation.State.Running:
            self.setGeometry(to)

    def _toggled(self, _button, checked: bool):
        if not checked:
            return
        to = self.target()
        if to is None:
            return
        duration, curve = travel(motion.current)
        if duration <= 0 or not self.isVisible():
            self.setGeometry(to)
            return
        self._slide.stop()
        self._slide.setDuration(round(duration * 1000))
        easing = QEasingCurve(QEasingCurve.Type.OutBack if curve is spring else
                              QEasingCurve.Type.OutCubic)
        if curve is spring:
            easing.setOvershoot(1.4)
        self._slide.setEasingCurve(easing)
        self._slide.setStartValue(self.geometry())
        self._slide.setEndValue(to)
        self._slide.start()

