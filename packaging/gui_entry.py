# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Entry point for the windowed GUI binary (tradebot-gui.exe on Windows, the tradebot.app launcher on macOS)."""

import multiprocessing
import os
import sys

# a windowed binary has no console, so sys.stdout/stderr are None and any library print would crash
for name in ("stdout", "stderr"):
    if getattr(sys, name) is None:
        setattr(sys, name, open(os.devnull, "w"))

from tradebot.gui.app import main  # noqa: E402

if __name__ == "__main__":
    multiprocessing.freeze_support()  # a calculation in its own process starts this binary again (tradebot.worker)
    sys.exit(main())
