# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The gettex delayed prices opt-in (#382) in Settings, and the background collection."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
from PyQt6.QtCore import QThreadPool
from PyQt6.QtWidgets import QApplication

from tradebot.config import load_config
from tradebot.data import gettex
from tradebot.gui.gettex_sync import GettexSync
from tradebot.gui.settings import SettingsDialog
from tradebot.gui.theme import ThemeManager

ISIN = "DE00TEST0013"  # made up, valid check digit


@pytest.fixture
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def dialog(app, tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    monkeypatch.setattr(gettex, "enabled", lambda: gettex.CONFIG_TABLE in load_config()
                        and load_config()[gettex.CONFIG_TABLE].get(gettex.CONFIG_KEY) is True)
    return SettingsDialog(ThemeManager(user_dir=tmp_path / "themes"), "graphite", embedded=True)


def test_off_by_default_with_the_conditions_and_a_link_before_the_switch(dialog):
    assert not dialog.gettex_box.isChecked()
    text = dialog.gettex_terms.text()
    assert gettex.CONDITIONS_URL in text and "natural person" in text and "private" in text
    assert "pass it on" in text and dialog.gettex_terms.openExternalLinks()
    box = dialog.gettex_box.parentWidget().layout()
    order = [box.itemAt(i).widget() for i in range(box.count())]
    assert order.index(dialog.gettex_terms) < order.index(dialog.gettex_box)  # read, then switch on


def test_switching_on_saves_the_setting_and_says_so(dialog):
    seen = []
    dialog.gettex_changed.connect(seen.append)
    dialog.gettex_box.setChecked(True)
    assert load_config()["gettex"]["delayed_data"] is True and gettex.enabled()
    dialog.gettex_box.setChecked(False)
    assert load_config()["gettex"]["delayed_data"] is False and not gettex.enabled()
    assert seen == [True, False]


class FakeCollector:
    def __init__(self, tmp_path, on):
        self.store = gettex.GettexStore(tmp_path)
        self.on, self.calls = on, []

    def is_enabled(self):
        return self.on

    def sync(self, isins):
        self.calls.append(sorted(isins))
        return gettex.SyncResult(isins=set(isins))


def settle(app):
    QThreadPool.globalInstance().waitForDone(5000)
    app.processEvents()


def test_collection_runs_only_when_opted_in_and_for_isins_only(app, tmp_path):
    off = FakeCollector(tmp_path, on=False)
    GettexSync(lambda: [ISIN], off).run()
    settle(app)
    assert off.calls == []
    on = FakeCollector(tmp_path, on=True)
    sync = GettexSync(lambda: ["AAPL", ISIN, "BTC/USDT"], on)
    done = []
    sync.collected.connect(done.append)
    sync.run()
    settle(app)
    assert on.calls == [[ISIN]] and len(done) == 1 and not sync.running


def test_the_portfolio_isins_are_remembered_for_the_next_start(app, tmp_path):
    first = FakeCollector(tmp_path, on=True)
    GettexSync(lambda: [], first).remember(["AAPL", ISIN])
    settle(app)
    nxt = FakeCollector(tmp_path, on=True)
    GettexSync(lambda: [], nxt).run()  # the portfolio isn't loaded yet
    settle(app)
    assert nxt.calls == [[ISIN]]
