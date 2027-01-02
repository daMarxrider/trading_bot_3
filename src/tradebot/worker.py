# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Runs a long calculation in a process of its own (#352).

Python runs one thread at a time, so a calculation in a thread of the desktop app makes the window wait for it again and
again. In another process it can't. Only data travels: the arguments, the result and what the callbacks are told are
pickled, so no Qt objects, engines or lambdas. Jobs that wait for the network or the disk stay in threads."""

from __future__ import annotations

import logging
import multiprocessing
import time
import traceback
from typing import Callable

log = logging.getLogger(__name__)

PLAIN = (int, float, str, bool, type(None))


class Stopped(Exception):
    """The user stopped the calculation."""


def _child(conn, fn, names, args, kwargs) -> None:
    def teller(name):
        # the rest, such as the best program of every generation, would only cost time on the way
        return lambda *values: conn.send(("call", name, tuple(v if isinstance(v, PLAIN) else None for v in values)))

    try:
        from tradebot.algorithms.combo import load_combos
        from tradebot.core.registry import load_plugins

        load_plugins()
        load_combos()
        conn.send(("done", fn(*args, **kwargs, **{name: teller(name) for name in names})))
    except BrokenPipeError:  # the app is gone
        pass
    except BaseException as e:
        conn.send(("failed", type(e).__name__, str(e), traceback.format_exc()))


def check(value: int) -> int:
    return value * 2


def in_process(fn: Callable, *args, calls: dict[str, Callable] | None = None, stopped: Callable[[], bool] = lambda: False,
               **kwargs):
    """``fn(*args, **kwargs)`` in a new process; waits for its result, so call it from a worker thread.

    ``calls`` are callbacks that ``fn`` takes by name; they run here, and get numbers and texts (None for anything else).
    As soon as ``stopped()`` says so, the process is ended and :class:`Stopped` raised. An error in ``fn`` is raised here as
    a ValueError when it was one, otherwise as a RuntimeError with its type and text."""
    calls, name = calls or {}, getattr(fn, "__name__", "calculation")
    context = multiprocessing.get_context("spawn")  # a fork would copy the locks that the app's other threads hold
    here, there = context.Pipe(duplex=False)
    process = context.Process(target=_child, args=(there, fn, tuple(calls), args, kwargs), daemon=True, name="tradebot-worker")
    began = time.monotonic()
    process.start()
    there.close()  # so that reading ends when the process does
    try:
        while True:
            while not here.poll(0.1):
                if stopped():
                    raise Stopped()
            try:
                kind, *what = here.recv()
            except EOFError:
                process.join(5)
                raise RuntimeError(f"the calculation ended unexpectedly (exit code {process.exitcode})") from None
            if kind == "call":
                if stopped():
                    raise Stopped()
                calls[what[0]](*what[1])
            elif kind == "done":
                log.debug("%s: %.1f s in its own process", name, time.monotonic() - began)
                return what[0]
            else:
                error, text, trace = what
                log.info("%s failed in its own process:\n%s", name, trace)
                raise ValueError(text) if error == "ValueError" else RuntimeError(f"{error}: {text}")
    finally:
        here.close()
        process.join(0.5)
        if process.is_alive():
            process.terminate()
            process.join(5)
