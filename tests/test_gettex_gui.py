# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The gettex delayed prices opt-in (#382) in Settings, and the background collection."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
from PyQt6.QtCore import QThreadPool
from PyQt6.QtWidgets import QApplication

from tradebot.config import Settings, load_config
from tradebot.data import gettex
from tradebot.gui import gettex_sync
from tradebot.gui.gettex_sync import GettexSync
from tradebot.gui.settings import SettingsDialog
from tradebot.gui.theme import ThemeManager

REAL_ENABLED = gettex.enabled  # conftest switches it off for every test; this is the real one
ISIN = "DE00TEST0013"  # made up, valid check digit


@pytest.fixture
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def config(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    monkeypatch.setenv("TRADEBOT_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setattr(gettex, "enabled", REAL_ENABLED)  # the real setting, in a temp config
    return tmp_path / "config.toml"


@pytest.fixture
def dialog(app, config, tmp_path):
    return SettingsDialog(ThemeManager(user_dir=tmp_path / "themes"), "graphite", embedded=True)


def test_off_by_default_with_the_conditions_and_a_link_before_the_switch(dialog):
    assert not dialog.gettex_box.isChecked()
    text = dialog.gettex_terms.text()
    assert gettex.CONDITIONS_URL in text and "natural person" in text and "private" in text
    assert "pass it on" in text and dialog.gettex_terms.openExternalLinks()
    box = dialog.gettex_box.parentWidget().layout()
    order = [box.itemAt(i).widget() for i in range(box.count())]
    assert order.index(dialog.gettex_terms) < order.index(dialog.gettex_box)  # read, then switch


def test_switching_on_saves_the_setting_and_says_so(dialog):
    seen = []
    dialog.gettex_changed.connect(seen.append)
    dialog.gettex_box.setChecked(True)
    assert load_config()["gettex"]["delayed_data"] is True and gettex.enabled()
    dialog.gettex_box.setChecked(False)
    assert load_config()["gettex"]["delayed_data"] is False and not gettex.enabled()
    assert seen == [True, False]


class FakeCollector:
    def __init__(self, tmp_path, on, isins=None):
        self.store = gettex.GettexStore(tmp_path)
        self.on, self.calls, self.stopped, self.isins = on, [], False, isins
        self.during = None  # called inside a run

    def is_enabled(self):
        return self.on

    def stop(self):
        self.stopped = True

    def sync(self, isins):
        self.calls.append(sorted(isins))
        if self.during:
            self.during()
        return gettex.SyncResult(isins=set(isins if self.isins is None else self.isins))


def settle(app):
    for _ in range(3):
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
    assert on.calls == [[ISIN]] and done == [{ISIN}] and not sync.running


def test_a_run_without_new_trades_forgets_nothing(app, tmp_path):
    sync = GettexSync(lambda: [ISIN], FakeCollector(tmp_path, on=True, isins=set()))
    done = []
    sync.collected.connect(done.append)
    sync.run()
    settle(app)
    assert done == []


def test_asked_to_run_while_running_it_runs_once_more(app, tmp_path):
    fake = FakeCollector(tmp_path, on=True)
    sync = GettexSync(lambda: [ISIN], fake)
    fake.during = lambda: fake.calls == [[ISIN]] and sync.run()  # remember() mid-run
    sync.run()
    settle(app)
    assert len(fake.calls) == 2 and not sync.running


def test_the_portfolio_isins_are_remembered_for_the_next_start(app, tmp_path):
    first = FakeCollector(tmp_path, on=True)
    GettexSync(lambda: [], first).remember(["AAPL", ISIN])
    settle(app)
    nxt = FakeCollector(tmp_path, on=True)
    GettexSync(lambda: [], nxt).run()  # the portfolio isn't loaded yet
    settle(app)
    assert nxt.calls == [[ISIN]]


def test_the_main_window_collects_in_the_background_and_stops_on_close(app, config, tmp_path,
                                                                        monkeypatch):
    from tradebot.gui import app as gui

    monkeypatch.setattr(gui.ChartView, "load", lambda self: None)  # no network
    window = gui.MainWindow(ThemeManager(user_dir=tmp_path / "themes"), "graphite",
                            Settings(tmp_path / "settings.json"))
    sync = window.gettex
    assert sync.timer.isActive() and sync.timer.interval() == gettex_sync.EVERY_MS
    fake = sync.collector = FakeCollector(tmp_path / "store", on=True)
    window.portfolio.loaded.emit(["AAPL", ISIN])
    settle(app)
    assert fake.store.interest() == [ISIN] and fake.calls == [[ISIN]]
    window.engine._cache.update({(ISIN, "1d", 0, 1): "old", ("AAPL", "1d", 0, 1): "kept"})
    window.show_settings()
    window._settings_dialog.gettex_changed.emit(True)  # switched on in Settings: collect now
    settle(app)
    assert len(fake.calls) == 2 and list(window.engine._cache) == [("AAPL", "1d", 0, 1)]
    window.close()
    assert fake.stopped and not sync.timer.isActive()
