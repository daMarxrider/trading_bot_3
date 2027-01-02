# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The window stays usable while a worker thread computes (#352)."""

import sys

import pytest

pytest.importorskip("PyQt6")


def test_the_app_shortens_the_switch_interval_before_it_builds_anything(monkeypatch):
    """With Python's 5 ms, every call from Qt into Python waits that long for a computing thread. This checks the setting,
    not the time, which a busy CI machine can't measure: that is what scripts/bench_gui.py is for."""
    from tradebot.gui import app

    class Started(Exception):
        pass

    def stop(*_):
        raise Started(sys.getswitchinterval())

    before = sys.getswitchinterval()
    monkeypatch.setattr(app.updater, "apply_pending", lambda: False)
    monkeypatch.setattr(app, "quiet_yfinance", stop)  # the first thing main() does after it
    try:
        with pytest.raises(Started) as at:
            app.main([])
    finally:
        sys.setswitchinterval(before)
    assert at.value.args[0] == pytest.approx(0.001)
