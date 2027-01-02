# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""How long the desktop window takes to react while background threads run Python code (#352).

    uv run python scripts/bench_gui.py [--intervals 0.005 0.001] [--rounds 5]

Offscreen, without the network, and with settings of its own in a temporary folder. It measures the longest wait of
each interaction (resize with relayout and repaint, mouse moves over the page, switching the page) with no and with one
busy thread for each ``sys.setswitchinterval``, in turns, so that other work on the computer hits all of them alike;
and how much work two busy threads get done, which is what a shorter interval costs."""

from __future__ import annotations

import argparse
import os
import socket
import statistics
import sys
import tempfile
import threading
import time
from pathlib import Path


class Busy:
    """Threads that only run Python code, like Evolve, the optimizer or ccxt's parsing."""

    def __init__(self, threads: int):
        self.done, self._stop = 0, threading.Event()
        self._threads = [threading.Thread(target=self._run, daemon=True) for _ in range(threads)]

    def _run(self) -> None:
        while not self._stop.is_set():
            sum(i * i for i in range(10_000))
            self.done += 1

    def __enter__(self) -> Busy:
        for t in self._threads:
            t.start()
        return self

    def __exit__(self, *_) -> None:
        self._stop.set()
        for t in self._threads:
            t.join()


def throughput(seconds: float = 0.5) -> float:
    """Loops per second of two busy threads beside each other."""
    with Busy(2) as busy:
        start = time.perf_counter()
        time.sleep(seconds)
        return busy.done / (time.perf_counter() - start)


def main(argv: list[str] | None = None) -> None:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--intervals", type=float, nargs="+", default=[0.005, 0.001])
    ap.add_argument("--rounds", type=int, default=5)
    args = ap.parse_args(argv)

    home = Path(tempfile.mkdtemp(prefix="tradebot-bench-"))
    os.environ.update(HOME=str(home), XDG_CONFIG_HOME=str(home / "config"), XDG_CACHE_HOME=str(home / "cache"),
                      XDG_DATA_HOME=str(home / "data"), QT_QPA_PLATFORM="offscreen",
                      # yfinance's curl doesn't use Python's sockets: a proxy that isn't there stops it
                      HTTPS_PROXY="http://127.0.0.1:9", HTTP_PROXY="http://127.0.0.1:9", ALL_PROXY="http://127.0.0.1:9")

    def no_network(*_):
        raise OSError("bench_gui runs without the network")

    socket.socket.connect = socket.socket.connect_ex = socket.getaddrinfo = no_network

    from PyQt6.QtCore import QEvent, QPointF, Qt
    from PyQt6.QtGui import QMouseEvent
    from PyQt6.QtWidgets import QApplication, QPushButton

    from tradebot.config import Settings
    from tradebot.gui import app as gui
    from tradebot.gui.theme import ThemeManager

    def say(text: str) -> None:
        print(f"{time.perf_counter() - began:6.1f} s  {text}", file=sys.stderr, flush=True)

    began = time.perf_counter()
    app = QApplication([])
    window = gui.MainWindow(ThemeManager(), "graphite", Settings(home / "settings.json"))
    window.show()
    say("window shown")
    end = time.monotonic() + 5
    while time.monotonic() < end:  # what starts with the window is done by then
        app.processEvents()
        time.sleep(0.02)
    pages = [b for b in window.findChildren(QPushButton, "Nav") if b.isCheckable()][:6]
    for button in pages:  # built once, so that no round pays for it
        button.click()
        app.processEvents()
        say(f"built {button.text() or button.toolTip()}")

    def resize() -> None:
        for w, h in ((1024, 640), (1440, 900)):
            window.resize(w, h)
            app.processEvents()

    def move() -> None:
        target = window.centralWidget()
        for x in range(200, 400, 20):
            at = QPointF(x, 300)
            app.sendEvent(target, QMouseEvent(QEvent.Type.MouseMove, at, target.mapToGlobal(at), Qt.MouseButton.NoButton,
                                              Qt.MouseButton.NoButton, Qt.KeyboardModifier.NoModifier))
        app.processEvents()

    def switch() -> None:
        for button in pages:
            button.click()
            app.processEvents()

    actions = {"resize": resize, "mouse": move, "pages": switch}
    times: dict[tuple, list[float]] = {}
    work: dict[float, list[float]] = {i: [] for i in args.intervals}
    for n in range(args.rounds):
        for interval in args.intervals if n % 2 == 0 else reversed(args.intervals):
            sys.setswitchinterval(interval)
            work[interval].append(throughput())
            for threads in (0, 1):
                with Busy(threads):
                    for name, action in actions.items():
                        start = time.perf_counter()
                        action()
                        times.setdefault((name, threads, interval), []).append(1000 * (time.perf_counter() - start))
                        say(f"round {n + 1}, {1000 * interval:g} ms, {threads} busy, {name}: {times[name, threads, interval][-1]:.0f} ms")
    print(f"{'median ms (worst)':20}" + "".join(f"{f'{i * 1000:g} ms':>20}" for i in args.intervals))
    for name in actions:
        for threads in (0, 1):
            cells = [times[name, threads, i] for i in args.intervals]
            print(f"{name + (', busy' if threads else ', idle'):20}"
                  + "".join(f"{f'{statistics.median(c):.0f} ({max(c):.0f})':>20}" for c in cells))
    print(f"{'work of 2 threads':20}" + "".join(f"{statistics.median(work[i]) / statistics.median(work[args.intervals[0]]):>20.1%}"
                                               for i in args.intervals))
    sys.stdout.flush()
    os._exit(0)  # the app's pools may still wait for the network


if __name__ == "__main__":
    main()
