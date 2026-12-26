# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The app-launcher notice of a downloaded build (#436): a slim strip above the pages, like the update notice.

Linux asks first; Windows adds the Start menu entry and offers Undo. What to do is decided in
:func:`tradebot.desktop.first_start`; all file work runs on the thread pool, and a failure becomes a line of text.
"""

from __future__ import annotations

import logging
import sys
from collections.abc import Callable

from PyQt6.QtCore import pyqtSignal
from PyQt6.QtWidgets import QFrame, QHBoxLayout, QLabel, QPushButton

from tradebot import desktop
from tradebot.config import load_config, save_config_value
from tradebot.gui.common import run_async

log = logging.getLogger(__name__)

CONFIG_KEY = "launcher_offer"  #: false: never ask or add again (an entry that exists is still renewed)


def _reason(exc: Exception) -> str:
    """One short line for the strip; the paths and the rest are in its tooltip and the log."""
    cause = exc if isinstance(exc, OSError) else exc.__cause__
    text = cause.strerror if isinstance(cause, OSError) and cause.strerror else (str(exc).splitlines() or [""])[0]
    text = text or type(exc).__name__
    return text if len(text) <= 80 else text[:79] + "…"


class LauncherBanner(QFrame):
    """Hidden until there is something to ask or say. ``message`` carries one-line results for the status bar."""

    message = pyqtSignal(str)

    def __init__(self, parent=None, check: Callable[[bool], str] = desktop.first_start,
                 add: Callable[[], object] = desktop.install, remove: Callable[[], object] = desktop.uninstall):
        super().__init__(parent, objectName="LauncherBanner")
        self._check, self._add, self._remove = check, add, remove
        self._windows = sys.platform == "win32"
        self._place = "Start menu" if self._windows else "app launcher"
        self.text = QLabel(wordWrap=True)
        self.add = QPushButton("Add", objectName="Primary")
        self.add.clicked.connect(self._start_add)
        self.undo = QPushButton("Undo")
        self.undo.clicked.connect(self._start_undo)
        self.later = QPushButton("Not now")
        self.later.clicked.connect(self.hide)
        self.never = QPushButton("Don't ask again")
        self.never.clicked.connect(self._never)
        row = QHBoxLayout(self)
        row.setContentsMargins(16, 6, 16, 6)
        row.addWidget(self.text, 1)
        for button in (self.add, self.undo, self.later, self.never):
            row.addWidget(button)
        self.hide()

    def start(self):
        """Once per start of the program, after the window is up."""
        self._run(lambda: self._check(bool(load_config().get(CONFIG_KEY, True))), self._checked)

    def _run(self, work: Callable[[], object], done: Callable[[object], None]):
        """``done`` gets the result, or the exception ``work`` raised; it must be a bound method of this widget, so Qt
        drops it when the window is closed first."""
        def guarded():
            try:
                return work()
            except Exception as exc:
                log.warning("app-launcher entry: %s", exc)
                return exc

        self.setEnabled(False)
        run_async(guarded, done)

    def _say(self, text: str, *buttons: QPushButton, tip: str = ""):
        self.text.setText(text)
        self.text.setToolTip(tip)
        for button in (self.add, self.undo, self.later, self.never):
            button.setVisible(button in buttons)
        self.setEnabled(True)
        self.show()

    def _finish(self, text: str):
        self.hide()
        self.message.emit(text)

    def _remember(self) -> bool:
        return save_config_value(CONFIG_KEY, False)

    def _checked(self, found):
        if isinstance(found, Exception):
            self.message.emit(f"The {self._place} entry could not be checked or renewed: {_reason(found)}")
        elif found == "renewed":
            self.message.emit(f"The {self._place} entry now starts tradebot from its new folder.")
        elif found == "ask":
            self._say("Add tradebot to your app launcher?", self.add, self.later, self.never)
        elif found == "add":
            self._start_add()
        elif found == "present" and self._windows and load_config().get(CONFIG_KEY, True):
            self._remember()  # an entry the user removes later must not come back by itself

    def _start_add(self):
        self._run(self._add, self._added)

    def _added(self, result):
        if isinstance(result, Exception):
            self.add.setText("Try again")
            self.later.setText("Close")
            self.never.setText("Don't try again" if self._windows else "Don't ask again")
            self._say(f"tradebot could not be added to your {self._place}: {_reason(result)}",
                      self.add, self.later, self.never, tip=str(result))
        elif self._windows:
            self._remember()  # added once: removing it, here or in the Start menu, is final
            self.later.setText("Close")
            self._say("tradebot was added to your Start menu.", self.undo, self.later)
        else:
            self._finish("tradebot is now in your app launcher.")

    def _start_undo(self):
        self._run(self._remove, self._removed)

    def _removed(self, result):
        if isinstance(result, Exception):
            self._say(f"The Start menu entry could not be removed: {_reason(result)}", self.undo, self.later, tip=str(result))
        elif self._remember():
            self._finish("The Start menu entry was removed and will not be added again.")
        else:
            self._finish("The Start menu entry was removed, but this could not be saved: the next start adds it again.")

    def _never(self):
        self.hide()
        if not self._remember():
            self.message.emit("This could not be saved to the settings, so tradebot will ask again.")
