# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The About dialog (#58, #191): version, the disclaimers, licence and source links, one Close button."""

from __future__ import annotations

from PyQt6.QtCore import Qt
from PyQt6.QtWidgets import QDialog, QFrame, QHBoxLayout, QLabel, QPushButton, QVBoxLayout

from tradebot import __version__
from tradebot.gui.theme import ThemeManager
from tradebot.legal import NO_WARRANTY, NOT_AFFILIATED

SOURCE_URL = "https://github.com/daMarxrider/trading_bot_3"
LICENCE_URL = "https://www.gnu.org/licenses/gpl-3.0.html"


class AboutDialog(QDialog):
    def __init__(self, parent=None):
        super().__init__(parent)
        self.setWindowTitle("About tradebot")
        self.setMinimumWidth(520)
        title = QLabel("tradebot", objectName="Title")
        version = QLabel(f"v{__version__}", objectName="Muted")
        head = QHBoxLayout()
        head.addWidget(title)
        head.addWidget(version)
        head.addStretch()
        # links in the theme's accent, as on the sync page: Qt's own link blue is unreadable on the dark themes
        theme = ThemeManager.active.current if ThemeManager.active is not None else None
        style = f" style='color:{theme.accent}'" if theme is not None else ""
        links = QLabel(f"<a href='{LICENCE_URL}'{style}>Licence: GPL-3.0-or-later</a> &nbsp;&nbsp; "
                       f"<a href='{SOURCE_URL}'{style}>Source code</a> &nbsp;&nbsp; "
                       "Licences of the bundled libraries: THIRD_PARTY_NOTICES.txt next to the program",
                       textFormat=Qt.TextFormat.RichText, openExternalLinks=True, wordWrap=True)
        close = QPushButton("Close", objectName="Primary")
        close.clicked.connect(self.accept)
        foot = QHBoxLayout()
        foot.addStretch()
        foot.addWidget(close)
        rule = QFrame(frameShape=QFrame.Shape.HLine)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(20, 18, 20, 16)
        lay.setSpacing(12)
        lay.addLayout(head)
        for text in (NOT_AFFILIATED, NO_WARRANTY):
            lay.addWidget(QLabel(text, objectName="Muted", wordWrap=True))
        lay.addWidget(links)
        lay.addWidget(rule)
        lay.addLayout(foot)

    def _fit_height(self) -> None:
        # A top-level window takes its height from the layout's size hint, which wraps the labels at a different
        # width than the dialog ends up with, so the last disclaimer came out clipped. Ask at the real width.
        self.setMinimumHeight(self.layout().totalHeightForWidth(self.width()))

    def showEvent(self, event):
        super().showEvent(event)
        self._fit_height()

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._fit_height()
