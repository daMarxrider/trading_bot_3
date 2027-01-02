# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Entry point for the frozen (PyInstaller) binary."""

import multiprocessing

from tradebot.cli.main import app

if __name__ == "__main__":
    multiprocessing.freeze_support()  # a calculation in its own process starts this binary again (tradebot.worker)
    app(prog_name="tradebot")
