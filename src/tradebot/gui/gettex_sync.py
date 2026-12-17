# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Collects the gettex delayed trades while the app runs (#382): a catch-up shortly after the
start, then every 15 minutes, in the background, one run at a time. Only once the user opted in
(Settings → Data & cache); off, nothing is downloaded, and switching it off ends a running
catch-up at the next file."""

from __future__ import annotations

import logging
from collections.abc import Callable, Iterable

from PyQt6.QtCore import QObject, QTimer, pyqtSignal

from tradebot.data import gettex
from tradebot.gui.common import run_async

log = logging.getLogger(__name__)

EVERY_MS = 15 * 60 * 1000  #: a new file per segment every 15 minutes
FIRST_MS = 5000  #: the catch-up, once the window is up


class GettexSync(QObject):
    """``symbols()`` returns the symbols of interest (watchlists, holdings); the ISINs among them
    are collected, with those the last portfolio load named."""

    #: a run stored trades of these ISINs (a set), so their prices can be asked for again
    collected = pyqtSignal(object)

    def __init__(self, symbols: Callable[[], Iterable[str]],
                 collector: gettex.GettexCollector | None = None, parent=None):
        super().__init__(parent)
        self.symbols = symbols
        self.collector = collector or gettex.GettexCollector()
        self.running = False
        self._again = False  # asked to run while running: once more when done
        self.timer = QTimer(self, interval=EVERY_MS)
        self.timer.timeout.connect(self.run)

    def start(self):
        self.timer.start()
        QTimer.singleShot(FIRST_MS, self.run)

    def stop(self):
        """The app is closing: no more runs, and a running one ends at the next file."""
        self.timer.stop()
        self.collector.stop()

    def remember(self, symbols: Iterable[str]):
        """The portfolio's symbols, so the next start collects them before it is loaded again."""
        if self.collector.is_enabled():
            self.collector.store.remember_interest(gettex.isins_of_interest(symbols))
            self.run()

    def run(self):
        if self.running:
            self._again = True
            return
        if not self.collector.is_enabled():
            return
        isins = gettex.isins_of_interest(self.symbols(), self.collector.store.interest())
        if not isins:
            return
        self.running, self._again = True, False
        collector = self.collector
        run_async(lambda: collector.sync(isins), self._done, self._failed)

    def _done(self, result):
        self.running = False
        if result.isins:
            self.collected.emit(set(result.isins))
        if self._again:
            self.run()

    def _failed(self, err: str):
        self.running = False
        log.warning("gettex collection failed: %s", err)
        if self._again:
            self.run()
