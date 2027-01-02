# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Runs a long calculation in a process of its own (#352).

Python runs one thread at a time, so a calculation in a thread of the desktop app makes the window wait for it again and
again. In another process it can't. Only data travels: the arguments, the result and what the callbacks are told are
pickled, so no Qt objects, engines or lambdas. A strategy of a plugin or a saved combination is looked up by its name over
there. Jobs that wait for the network or the disk stay in threads."""

from __future__ import annotations

import io
import logging
import multiprocessing
import pickle
import time
import traceback
from typing import Callable

log = logging.getLogger(__name__)

PLAIN = (int, float, str, bool, type(None))


class Stopped(Exception):
    """The user stopped the calculation."""


def _registered(name: str) -> type:
    from tradebot.algorithms import ALGORITHMS

    return ALGORITHMS.get(name)


class _Pickler(pickle.Pickler):
    def reducer_override(self, obj):
        if isinstance(obj, type) and obj.__module__.startswith("tradebot"):
            from tradebot.algorithms import ALGORITHMS

            name = getattr(obj, "name", None)  # the class of a saved combination is in no module
            if isinstance(name, str) and name in ALGORITHMS and ALGORITHMS.get(name) is obj:
                return _registered, (name,)
        return NotImplemented


def _pack(data) -> bytes:
    out = io.BytesIO()
    _Pickler(out, pickle.HIGHEST_PROTOCOL).dump(data)
    return out.getvalue()


def _child(conn, names, asks, stop, packed) -> None:
    def teller(name):
        # the rest, such as the best program of every generation, would only cost time on the way
        return lambda *values: conn.send(("call", name, tuple(v if isinstance(v, PLAIN) else None for v in values)))

    try:
        from tradebot.algorithms.combo import load_combos
        from tradebot.core.registry import load_plugins

        load_plugins()
        load_combos()
        try:
            fn, args, kwargs = pickle.loads(packed)  # only now: a strategy can come from a plugin
        except Exception as e:
            conn.send(("unknown", repr(e)))
            return
        if asks:
            kwargs[asks] = stop.is_set
        conn.send(("done", _pack(fn(*args, **kwargs, **{name: teller(name) for name in names}))))
    except BrokenPipeError:  # the app is gone
        pass
    except BaseException as e:
        conn.send(("failed", type(e).__name__, str(e), traceback.format_exc()))


def check(value: int) -> int:
    return value * 2


def in_process(fn: Callable, *args, calls: dict[str, Callable] | None = None, stopped: Callable[[], bool] = lambda: False,
               asks: str | None = None, **kwargs):
    """``fn(*args, **kwargs)`` in a new process; waits for its result, so call it from a worker thread.

    ``calls`` are callbacks that ``fn`` takes by name; they run here, and get numbers and texts (None for anything else).
    As soon as ``stopped()`` says so, the process is ended and :class:`Stopped` raised; with ``asks``, ``fn`` gets ``stopped``
    under that name instead and decides itself, for a search that returns what it has. Arguments that can't travel, such as a
    strategy that is in no file: ``fn`` runs in this thread. An error in ``fn`` is raised here as
    a ValueError when it was one, otherwise as a RuntimeError with its type and text."""
    calls, name = calls or {}, getattr(fn, "__name__", "calculation")

    def here_instead(why):
        log.info("%s runs in the app's process: %s", name, why)

        def checked(call):
            def run(*values):
                if stopped():
                    raise Stopped()
                call(*values)
            return run

        return fn(*args, **kwargs, **(calls | {asks: stopped} if asks else {k: checked(c) for k, c in calls.items()}))

    try:
        packed = _pack((fn, args, kwargs))
    except Exception as e:
        return here_instead(repr(e))
    context = multiprocessing.get_context("spawn")  # a fork would copy the locks that the app's other threads hold
    (here, there), stop = context.Pipe(duplex=False), context.Event() if asks else None
    process = context.Process(target=_child, args=(there, tuple(calls), asks, stop, packed), daemon=True, name="tradebot-worker")
    began = time.monotonic()
    process.start()
    there.close()  # so that reading ends when the process does

    def check_stop():
        if stopped():
            if not asks:
                raise Stopped()
            stop.set()

    unknown = None
    try:
        while unknown is None:
            while not here.poll(0.1):
                check_stop()
            check_stop()
            try:
                kind, *what = here.recv()
            except EOFError:
                process.join(5)
                raise RuntimeError(f"the calculation ended unexpectedly (exit code {process.exitcode})") from None
            if kind == "call":
                calls[what[0]](*what[1])
            elif kind == "done":
                log.debug("%s: %.1f s in its own process", name, time.monotonic() - began)
                return pickle.loads(what[0])
            elif kind == "unknown":
                unknown = what[0]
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
    return here_instead(unknown)
