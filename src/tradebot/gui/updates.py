# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The update notice of the main window (#302): a slim strip above the pages, never a dialog.

The check and the download run on the thread pool; a failed check is silent (the About page and Settings -> Updates
offer it again by hand). The strip uses the panel colours of the active theme, so Graphite and Paper both match.
"""

from __future__ import annotations

from collections.abc import Callable

from PyQt6.QtCore import QUrl, pyqtSignal
from PyQt6.QtGui import QDesktopServices
from PyQt6.QtWidgets import QFrame, QHBoxLayout, QLabel, QPushButton

from tradebot import __version__, updater
from tradebot.config import load_config
from tradebot.gui.common import run_async


def check_enabled() -> bool:
    return bool(load_config().get("update_check", True))


def auto_update_enabled() -> bool:
    return bool(load_config().get("update_auto", False))


class UpdateBanner(QFrame):
    """Hidden until a newer release is found. ``message`` carries one-line results for the status bar."""

    message = pyqtSignal(str)

    def __init__(self, parent=None, fetch: Callable[[], updater.Release | None] = updater.check_for_update,
                 stage: Callable[[updater.Release], object] = updater.stage):
        super().__init__(parent, objectName="UpdateBanner")
        self._fetch, self._stage = fetch, stage
        self.release: updater.Release | None = None
        self.text = QLabel(wordWrap=False)
        self.notes = QPushButton("Release notes")
        self.notes.clicked.connect(self._open_page)
        self.install = QPushButton("Install on restart", objectName="Primary")
        self.install.clicked.connect(self._install)
        self.later = QPushButton("Later")
        self.later.clicked.connect(self.hide)
        row = QHBoxLayout(self)
        row.setContentsMargins(16, 6, 16, 6)
        row.addWidget(self.text, 1)
        for button in (self.notes, self.install, self.later):
            row.addWidget(button)
        self.hide()

    def check(self, manual: bool = False):
        """Look for a newer release in the background. ``manual``: also say so when there is none."""
        run_async(self._fetch, lambda found: self._found(found, manual))

    def _found(self, release, manual: bool):
        if release is None:
            if manual:
                self.message.emit(f"tradebot {__version__} is up to date (or GitHub could not be reached)")
            return
        self.release = release
        self.text.setText(f"tradebot {release.version} is available (you have {__version__}).")
        self.text.setToolTip(release.notes[:800])
        self.notes.setVisible(bool(release.page))
        self.install.setVisible(updater.can_self_update() and bool(release.asset_url and release.checksum_url))
        self.install.setText("Install on restart")
        self.install.setEnabled(True)
        self.show()
        if self.install.isVisible() and auto_update_enabled():
            self._install()

    def _open_page(self):
        if self.release and self.release.page:
            QDesktopServices.openUrl(QUrl(self.release.page))

    def _install(self):
        release = self.release
        if release is None:
            return
        self.install.setEnabled(False)
        self.install.setText("Downloading…")
        run_async(lambda: self._stage(release), lambda _: self._staged(release), self._stage_failed)

    def _staged(self, release):
        self.text.setText(f"tradebot {release.version} is ready and installs the next time tradebot starts.")
        self.install.hide()

    def _stage_failed(self, error: str):
        self.install.hide()  # the page link stays: download it by hand
        self.text.setText(f"The update could not be downloaded ({error.split(': ', 1)[-1]}).")
