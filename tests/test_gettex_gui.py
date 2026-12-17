# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The gettex delayed prices opt-in (#382) in Settings, and the background collection."""

import os

import pandas as pd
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


# -- a holding valued at a weeks-old gettex trade ---------------------------------------------
NOTE = "gettex, 15 min delayed, last trade 2026-11-20"


@pytest.mark.parametrize("theme", ["graphite", "paper"])
def test_the_holdings_table_says_a_gettex_price_and_its_day(app, tmp_path, monkeypatch, theme):
    from PyQt6.QtCore import Qt
    from PyQt6.QtWidgets import QTableView

    from tradebot.core.models import AssetClass
    from tradebot.portfolio import DividendInfo, Holding, PortfolioSummary

    from .test_dividends_gui import make_view

    v = make_view(tmp_path, monkeypatch, theme)
    pf = PortfolioSummary([Holding(ISIN, 3, 12.5, 10.0, DividendInfo(), AssetClass.STOCK),
                           Holding("ACME", 10, 50.0, 40.0, DividendInfo(), AssetClass.STOCK)])
    pf.price_notes = {ISIN: NOTE}
    pf.price_days = {ISIN: pd.Timestamp("2026-11-20", tz="Europe/Berlin")}
    v.resize(1024, 640)
    v._loaded(pf)
    v.show()
    QApplication.processEvents()
    try:
        table = next(t for t in v.findChildren(QTableView) if t.model() is v.model)
        rows = {v.model.df.iat[r, 0]: r for r in range(v.model.rowCount())}
        delegate = table.itemDelegateForColumn(0)
        gettex_row, other = v.model.index(rows[ISIN], 0), v.model.index(rows["ACME"], 0)
        assert delegate._name(gettex_row, ISIN).startswith("gettex 20 Nov")
        assert "gettex" not in delegate._name(other, "ACME")
        price = v.model.index(rows[ISIN], list(v.model.df.columns).index("price"))
        assert v.model.data(price, Qt.ItemDataRole.ToolTipRole) == NOTE
        assert v.model.data(other, Qt.ItemDataRole.ToolTipRole) is None
    finally:
        v.close()


def test_a_trade_about_a_year_old_shows_its_year():
    from tradebot.gui.views import price_note_meta

    day, today = pd.Timestamp("2025-11-20"), pd.Timestamp("2026-12-17")
    assert price_note_meta(NOTE, day, today) == "gettex 20 Nov 2025"
    assert price_note_meta(NOTE, pd.Timestamp("2026-11-20"), today) == "gettex 20 Nov"
    assert price_note_meta(None, None) == ""


def test_the_cli_prints_the_price_notes(tmp_path, monkeypatch):
    from typer.testing import CliRunner

    from tradebot import portfolio_account
    from tradebot.cli.main import app as cli

    from .test_ledger import EXPORT

    holdings, tx = tmp_path / "h.csv", tmp_path / "t.csv"
    holdings.write_text("symbol,quantity,avg_cost\nSXR8.DE,3,468.396\n", encoding="utf-8")
    tx.write_text(EXPORT, encoding="utf-8")
    (tmp_path / "config.toml").write_text(
        f'[brokers.scalable]\nholdings_csv = "{holdings.as_posix()}"\n'
        f'transactions_csv = "{tx.as_posix()}"\n', encoding="utf-8")
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))
    real = portfolio_account.value_holdings

    def noted(*a, **kw):
        pf = real(*a, **kw)
        pf.price_notes = {"SXR8.DE": NOTE}
        return pf

    class Engine:
        def latest_price(self, symbol):
            return 500.0

    from tradebot import data, portfolio
    from tradebot.portfolio import DividendInfo

    monkeypatch.setattr(data, "MarketDataEngine", Engine)
    monkeypatch.setattr(portfolio_account, "value_holdings", noted)
    monkeypatch.setattr(portfolio, "cached_dividends", lambda s: DividendInfo())
    monkeypatch.setattr(portfolio, "yf_describe", lambda s: ("", ""))
    monkeypatch.setattr("tradebot.symbols.kept_currency", lambda sym, ask: "EUR")
    monkeypatch.setattr("tradebot.fundamentals.load_many", lambda symbols, *a, **k: {})
    for command in (["portfolio"], ["dividends"]):
        out = CliRunner().invoke(cli, command, terminal_width=200)
        assert out.exit_code == 0, out.output
        assert f"SXR8.DE: {NOTE}" in out.output, command


def test_analytics_lists_how_a_holding_was_valued():
    from tradebot.core.models import AssetClass
    from tradebot.portfolio import DividendInfo, Holding, PortfolioSummary
    from tradebot.portfolio_analytics import analyse

    pf = PortfolioSummary([Holding(ISIN, 3, 12.5, 10.0, DividendInfo(), AssetClass.STOCK)])
    pf.price_notes = {ISIN: NOTE}
    out = analyse(lambda s: None, pf, [])
    assert out["price_notes"] == {ISIN: NOTE}
