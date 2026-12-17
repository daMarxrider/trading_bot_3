# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The interface size: ``ui_scale`` in the config file, applied before the QApplication exists
(Qt reads its scale factors once, at startup; a change applies after a restart).

``"auto"`` (the default): on Linux, a monitor the desktop leaves at scale 1 is scaled to its
pixel density, so the interface has the size it was designed at (96 px to the inch): a 28" 4K
monitor at scale 1 gets 150 % instead of drawing everything at 60 % of its size. Rounded down to
a quarter step, and never so far that less than :data:`MIN_LOGICAL` of the screen is left. A
monitor the desktop already scales, a monitor that reports no size, Windows and macOS (which
pick a scale for the monitor themselves) keep the system's scale.

A percentage (``"125"``, …) multiplies the system's scale by it on every monitor. Scale settings
of Qt's own in the environment (``QT_SCALE_FACTOR`` and the like) win over both.
"""

from __future__ import annotations

import logging
import math
import os
import sys
from collections.abc import MutableMapping
from dataclasses import dataclass

log = logging.getLogger(__name__)

CONFIG_KEY = "ui_scale"
DEFAULT = "auto"
#: (config value, label); 100 % is the system's own size
CHOICES = (("auto", "Auto"), ("100", "100 %"), ("125", "125 %"), ("150", "150 %"),
           ("175", "175 %"), ("200", "200 %"))
#: Qt's scale settings: set by the user, they win
QT_VARIABLES = ("QT_SCALE_FACTOR", "QT_SCREEN_SCALE_FACTORS", "QT_USE_PHYSICAL_DPI",
                "QT_ENABLE_HIGHDPI_SCALING")
BASE_DPI = 96.0  #: the pixel density the interface is designed at
STEP = 0.25
MIN_LOGICAL = (1280, 800)  #: the logical screen auto scaling leaves at least
#: reported sizes outside this are a monitor (or a TV, a projector) that doesn't know its size
PLAUSIBLE_DPI = (60.0, 400.0)


@dataclass(frozen=True)
class Screen:
    name: str
    width: int  #: logical pixels, as Qt reports the geometry
    height: int
    width_mm: float  #: physical width; 0 when unknown
    dpr: float  #: the scale the system already applies


def auto_factor(screen: Screen) -> float:
    """The factor to add on top of ``screen``'s own scale: 1.0 to keep it."""
    if screen.dpr != 1.0 or screen.width_mm <= 0 or screen.width <= 0:
        return 1.0
    dpi = screen.width / (screen.width_mm / 25.4)
    if not PLAUSIBLE_DPI[0] <= dpi <= PLAUSIBLE_DPI[1]:
        return 1.0
    room = min(screen.width / MIN_LOGICAL[0], screen.height / MIN_LOGICAL[1])
    factor = math.floor(min(dpi / BASE_DPI, room) / STEP) * STEP
    return max(1.0, factor)


def fixed_factor(value: str) -> float | None:
    """A percentage choice as a factor; None for ``"auto"``. An unknown value is logged and
    treated as auto, so a typo in the config file can't stop the app from starting."""
    if value == "auto":
        return None
    try:
        percent = float(value)
    except ValueError:
        percent = float("nan")
    if not 50 <= percent <= 400:
        log.warning("%s = %r in the config file is no interface size (auto, or a percentage "
                    "such as 125); using auto", CONFIG_KEY, value)
        return None
    return percent / 100


def probe_screens() -> list[Screen]:
    """The monitors, read by a QGuiApplication that exists only for this (a few ms)."""
    from PyQt6.QtGui import QGuiApplication

    probe = QGuiApplication(sys.argv[:1])
    screens = [Screen(s.name(), s.geometry().width(), s.geometry().height(),
                      s.physicalSize().width(), s.devicePixelRatio()) for s in probe.screens()]
    del probe  # the real application is created after this
    return screens


def apply(config: dict, environ: MutableMapping[str, str] = os.environ,
          platform: str = sys.platform, screens=probe_screens) -> str | None:
    """Set Qt's scale variables in ``environ`` for the configured size, before the QApplication
    is created; returns what was set (for the log), None when nothing was."""
    if any(name in environ for name in QT_VARIABLES):
        return None  # the user's own Qt setting
    factor = fixed_factor(str(config.get(CONFIG_KEY, DEFAULT)).strip().lower())
    if factor is not None:
        if factor == 1.0:
            return None
        environ["QT_SCALE_FACTOR"] = f"{factor:g}"
        return f"QT_SCALE_FACTOR={environ['QT_SCALE_FACTOR']}" + _via_xwayland(environ, platform)
    headless = environ.get("QT_QPA_PLATFORM", "") in ("offscreen", "minimal")
    if not platform.startswith("linux") or headless:
        return None
    factors = {s.name: auto_factor(s) for s in screens()}
    if all(f == 1.0 for f in factors.values()):
        return None
    environ["QT_SCREEN_SCALE_FACTORS"] = ";".join(f"{name}={f:g}" for name, f in factors.items())
    return (f"QT_SCREEN_SCALE_FACTORS={environ['QT_SCREEN_SCALE_FACTORS']}"
            + _via_xwayland(environ, platform))


def _via_xwayland(environ: MutableMapping[str, str], platform: str) -> str:
    """Scaled by Qt on native Wayland, every combo box's list opens at the wrong place: Qt 6
    hands the compositor the box's position unscaled, so at 150% the list lands at 2/3 of the
    way from the window's corner (QComboBox's ``setParentControlGeometry``; menus are fine).
    XWayland places it right, so a scaled app runs there when the session has it."""
    qpa = environ.get("QT_QPA_PLATFORM", "")
    native_wayland = qpa == "" or qpa.startswith("wayland")
    if not (platform.startswith("linux") and native_wayland
            and environ.get("WAYLAND_DISPLAY") and environ.get("DISPLAY")):
        return ""
    environ["QT_QPA_PLATFORM"] = "xcb"
    return ", QT_QPA_PLATFORM=xcb"
