# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""How much the Liquid theme's glass moves (#373): the "Glass motion" setting and the system's
reduced-motion preference.

Levels:

* ``full``: the light follows the pointer, ripples run behind it, a ticker lens swells on a tick.
* ``calm``: the light still follows the pointer and a tick still tints its lens; no ripples and
  no swelling.
* ``off``: nothing moves; a tick still tints its lens (a colour, not motion).

The setting is one of those or ``system`` (the default): ``full``, or ``calm`` while the system
asks for reduced motion. Asking the system never raises; when it can't be asked the answer is
"no reduced motion".

Where the system says so:

* Linux and the BSDs: the desktop portal's ``org.freedesktop.portal.Settings``, key
  ``org.gnome.desktop.interface`` / ``enable-animations`` (the name portals serve it under,
  whatever the desktop).
* Windows: the "Animation effects" switch (``SPI_GETCLIENTAREAANIMATION``).
* macOS: Reduce motion in the accessibility display settings.
"""

from __future__ import annotations

import logging
import subprocess
import sys

log = logging.getLogger(__name__)

LEVELS = ("full", "calm", "off")
CHOICES = (("system", "Follow the system"), ("full", "Full"), ("calm", "Calm"), ("off", "Off"))
CONFIG_KEY = "glass_motion"
DEFAULT = "system"
#: the level in force (set by the window's glass controller): what the switches and segmented
#: controls of Rune Vibrancy (#376) read when they move
current = "full"

PORTAL = ("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop",
          "org.freedesktop.portal.Settings")
PORTAL_KEY = ("org.gnome.desktop.interface", "enable-animations")
PORTAL_TIMEOUT_MS = 500
SPI_GETCLIENTAREAANIMATION = 0x1042


def level(setting: str | None, reduced: bool) -> str:
    """The motion level for the ``setting`` (a level or ``system``) and the system's wish."""
    if setting in LEVELS:
        return setting
    return "calm" if reduced else "full"


def reduced_motion(platform: str | None = None) -> bool:
    """Whether the system asks apps for less motion."""
    platform = sys.platform if platform is None else platform
    try:
        if platform.startswith("win"):
            return _windows_reduced()
        if platform == "darwin":
            return _macos_reduced()
        return _portal_reduced()
    except Exception:  # an old portal, no session bus, a missing API: no preference then
        log.debug("couldn't read the reduced-motion preference", exc_info=True)
        return False


def _portal_reduced() -> bool:
    from PyQt6.QtDBus import QDBus, QDBusConnection, QDBusMessage

    bus = QDBusConnection.sessionBus()
    if not bus.isConnected():
        return False

    def ask(method: str) -> QDBusMessage:
        # a bare call: QDBusInterface introspects first, with no timeout of ours (25 s on a
        # portal that hangs, the GUI frozen)
        message = QDBusMessage.createMethodCall(*PORTAL, method)
        message.setArguments(list(PORTAL_KEY))
        return bus.call(message, QDBus.CallMode.Block, PORTAL_TIMEOUT_MS)

    reply = ask("ReadOne")
    if reply.type() == QDBusMessage.MessageType.ErrorMessage:  # portals before version 2
        reply = ask("Read")
    if reply.type() == QDBusMessage.MessageType.ErrorMessage or not reply.arguments():
        return False
    return animations_off(reply.arguments()[0])


def animations_off(value) -> bool:
    """The portal's answer (a bool, wrapped once by ReadOne, twice by Read): "reduce motion"?"""
    while hasattr(value, "variant"):
        value = value.variant()
    return value is False


def _windows_reduced() -> bool:
    import ctypes

    on = ctypes.c_int(1)
    user32 = ctypes.windll.user32
    ok = user32.SystemParametersInfoW(SPI_GETCLIENTAREAANIMATION, 0, ctypes.byref(on), 0)
    return bool(ok) and not on.value


def _macos_reduced() -> bool:
    try:
        from AppKit import NSWorkspace  # pyobjc, when it's there

        return bool(NSWorkspace.sharedWorkspace().accessibilityDisplayShouldReduceMotion())
    except ImportError:
        out = subprocess.run(["defaults", "read", "com.apple.universalaccess", "reduceMotion"],
                             capture_output=True, text=True, timeout=1, check=False)
        return out.stdout.strip() == "1"


def watch(on_change):
    """Call ``on_change(reduced)`` whenever the desktop portal's setting changes (Linux; elsewhere
    nothing is watched and the preference is read at startup). Returns the watcher, keep it."""
    if sys.platform.startswith("win") or sys.platform == "darwin":
        return None
    try:
        return _watcher_class()(on_change)
    except Exception:
        log.debug("can't watch the reduced-motion preference", exc_info=True)
        return None


def _watcher_class():
    """The watcher's class, made on first use: QtDBus is loaded only then."""
    from PyQt6.QtCore import QObject, pyqtSlot
    from PyQt6.QtDBus import QDBusConnection, QDBusMessage

    class PortalWatcher(QObject):
        def __init__(self, on_change):
            super().__init__()
            self.on_change = on_change
            QDBusConnection.sessionBus().connect(PORTAL[0], PORTAL[1], PORTAL[2], "SettingChanged",
                                                 self._changed)

        @pyqtSlot(QDBusMessage)
        def _changed(self, message):
            args = message.arguments()
            if len(args) >= 3 and (args[0], args[1]) == PORTAL_KEY:
                self.on_change(animations_off(args[2]))

    return PortalWatcher
