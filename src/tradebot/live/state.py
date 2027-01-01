# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Writing what a live bot has to remember: its position and an order on its way. Used by the single-symbol bots and
the pair bot."""

from __future__ import annotations

import json
import os
import sys
import tempfile
import time
from pathlib import Path


def write_json_atomic(path: Path, data: dict) -> None:
    """Temp file in the same folder, fsync, then rename: a crash leaves the old file or the new one."""
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=path.name, suffix=".tmp")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(data, fh, indent=1)
            fh.flush()
            os.fsync(fh.fileno())
        _replace(tmp, path)
    except BaseException:
        Path(tmp).unlink(missing_ok=True)
        raise


def _replace(tmp: str, path: Path) -> None:
    """``os.replace``; on Windows it is refused for a moment while another process (the app) reads the file."""
    for _ in range(20 if sys.platform == "win32" else 0):
        try:
            os.replace(tmp, path)
            return
        except PermissionError:
            time.sleep(0.05)
    os.replace(tmp, path)
