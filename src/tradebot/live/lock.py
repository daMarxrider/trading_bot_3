# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""One process per bot (#468): a lock of the operating system on a file next to the bot's state. However the process
ends, also in a crash, the system releases it."""

from __future__ import annotations

import os
import threading
from pathlib import Path

if os.name == "nt":
    import msvcrt

    def _try_lock(fh) -> bool:
        try:
            msvcrt.locking(fh.fileno(), msvcrt.LK_NBLCK, 1)
            return True
        except OSError:
            return False
else:
    import fcntl

    def _try_lock(fh) -> bool:
        try:
            fcntl.flock(fh, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return True
        except BlockingIOError:
            return False


class Locked(RuntimeError):
    """Another process holds the lock."""


class FileLock:
    """Held from creation to :meth:`release`. It keeps other processes out, not this one. The file stays: removing it
    would let two processes lock two different files of the same name."""

    _mutex = threading.Lock()
    _held: dict[Path, list] = {}  #: path -> [open file, how often this process holds it]

    def __init__(self, path: Path):
        """Raises :class:`Locked`, or OSError when the file can't be made or the file system has no locks."""
        self.path, self._mine = Path(os.path.abspath(path)), False
        with self._mutex:
            held = self._held.get(self.path)
            if held is None:
                self.path.parent.mkdir(parents=True, exist_ok=True)
                fh = open(self.path, "a+b")  # noqa: SIM115 (open as long as the lock is held)
                try:
                    got = _try_lock(fh)
                except BaseException:
                    fh.close()
                    raise
                if not got:
                    fh.close()
                    raise Locked(f"{self.path} is locked by another process")
                held = self._held[self.path] = [fh, 0]
            held[1] += 1
            self._mine = True

    def release(self) -> None:
        with self._mutex:
            if not self._mine:
                return
            self._mine = False
            held = self._held[self.path]
            held[1] -= 1
            if not held[1]:
                del self._held[self.path]
                held[0].close()  # closing the file releases the lock
