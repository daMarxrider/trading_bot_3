# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The interface size: ``ui_scale`` in the config file, a percentage of the size the desktop
reports, applied before the QApplication exists (Qt reads its scale factors once, at startup, so
so Settings' Apply button restarts the app).

Until the user picks a size in Settings the app takes the desktop's own scale as it is: nothing
is guessed from the monitor. A percentage (``"125"``, ``"90"``, …) multiplies the desktop's
scale on every monitor and every system. Scale settings of Qt's own in the environment
(``QT_SCALE_FACTOR`` and the like) win.
"""

from __future__ import annotations

import logging
import os
import sys
from collections.abc import MutableMapping

log = logging.getLogger(__name__)

CONFIG_KEY = "ui_scale"
SYSTEM = 100  #: the desktop's own size, the default
LIMITS = (50, 300)  #: the sizes Settings offers, in percent
STEP = 5
#: Qt's scale settings: set by the user, they win
QT_VARIABLES = ("QT_SCALE_FACTOR", "QT_SCREEN_SCALE_FACTORS", "QT_USE_PHYSICAL_DPI",
                "QT_ENABLE_HIGHDPI_SCALING")

#: what :func:`apply` replaced: variable -> its value before, None when it wasn't set
_replaced: dict[str, str | None] = {}


def _set(environ: MutableMapping[str, str], name: str, value: str) -> None:
    _replaced.setdefault(name, environ.get(name))
    environ[name] = value


def undo(environ: MutableMapping[str, str] = os.environ) -> None:
    """Take back what :func:`apply` set. A restarted app inherits the environment and would take
    the old size for the user's own Qt setting, which wins."""
    for name, before in _replaced.items():
        if before is None:
            environ.pop(name, None)
        else:
            environ[name] = before
    _replaced.clear()


def percent(config: dict) -> int:
    """The configured size in percent; :data:`SYSTEM` when none was chosen. Anything else
    (``"auto"`` from an older version, a typo, a size out of range) is logged and read as the
    system's size, so the config file can't stop the app from starting."""
    raw = config.get(CONFIG_KEY)
    if raw is None or str(raw).strip().lower() in ("", "auto", "system"):
        return SYSTEM
    try:
        value = round(float(str(raw).strip().rstrip("%")))
    except ValueError:
        value = -1
    if not LIMITS[0] <= value <= LIMITS[1]:
        log.warning("%s = %r in the config file is no interface size (a percentage from %d to "
                    "%d); using the system's size", CONFIG_KEY, raw, *LIMITS)
        return SYSTEM
    return value


def apply(config: dict, environ: MutableMapping[str, str] = os.environ,
          platform: str = sys.platform) -> str | None:
    """Set Qt's scale variables in ``environ`` for the configured size, before the QApplication
    is created; returns what was set (for the log), None when nothing was."""
    if any(name in environ for name in QT_VARIABLES):
        return None  # the user's own Qt setting
    size = percent(config)
    if size == SYSTEM:
        return None
    _set(environ, "QT_SCALE_FACTOR", f"{size / 100:g}")
    return f"QT_SCALE_FACTOR={environ['QT_SCALE_FACTOR']}" + _via_xwayland(environ, platform)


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
    _set(environ, "QT_QPA_PLATFORM", "xcb")
    return ", QT_QPA_PLATFORM=xcb"
