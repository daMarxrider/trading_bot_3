# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Portfolio page analytics (#169), offline."""

import os
from datetime import datetime, timezone

import numpy as np
import pandas as pd
import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtWidgets import QApplication  # noqa: E402

from tradebot.core.models import AssetClass  # noqa: E402
from tradebot.gui.theme import ThemeManager  # noqa: E402
from tradebot.gui.views import PortfolioView  # noqa: E402
from tradebot.journal import Journal  # noqa: E402
from tradebot.portfolio import DividendInfo, Holding, PortfolioSummary  # noqa: E402


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def view(app, tmp_path, monkeypatch):
    monkeypatch.setattr("tradebot.gui.views.run_async", lambda work, done, err=None: done(work()))
    j = Journal(tmp_path / "p.sqlite")
    j.record("AAA", "buy", 10, 100, mode="paper", time=datetime(2025, 1, 2, tzinfo=timezone.utc))
    j.close()
    idx = pd.date_range("2025-01-01", periods=60, freq="D", tz="UTC")
    rng = np.random.default_rng(0)

    class Engine:
        def get_ohlc(self, symbol, tf, start=None, **kw):
            n = 100 + rng.normal(0, 1, len(idx)).cumsum()
            return pd.DataFrame({"close": n}, index=idx)

    themes = ThemeManager(user_dir=tmp_path / "themes")
    themes.apply("dark")
    v = PortfolioView(Engine(), themes, journal_factory=lambda: Journal(tmp_path / "p.sqlite"))
    v._pf = PortfolioSummary([
        Holding("AAA", 10, 120.0, 100.0, DividendInfo(), AssetClass.STOCK),
        Holding("BBB", 5, 100.0, None, DividendInfo(), AssetClass.STOCK)])
    yield v
    v.close()
    v.deleteLater()


def test_analyze_fills_all_tabs(view):
    view.targets.setText("AAA=50, BBB=50")
    view.analyze()
    assert "Time-weighted" in view.perf_summary.text()
    assert len(view.corr_model.df) == 2
    assert len(view.risk_model.df) == 2
    assert set(view.reb_model.df["symbol"]) == {"AAA", "BBB"}


def test_bad_target_is_reported(view):
    msgs = []
    view.status.connect(msgs.append)
    view.targets.setText("AAA")
    view.analyze()
    assert any("target allocation" in m for m in msgs)
    assert view.reb_model.df.empty


def test_the_value_view_and_the_line_against_the_same_money_in_the_benchmark(view):
    """#276: how far ahead of the same deposits in the benchmark, with a triangle."""
    from tradebot.gui.views import _shadow_line

    class T:
        up, down = "#0a0", "#a00"

    ahead = {"shadow": 1000.0, "shadow_mwr": 0.05, "shadow_mwr_annual": 0.04, "mwr_annual": 0.07,
             "ahead": 250.0, "ahead_pp": 0.03}
    line = _shadow_line(ahead, "SPY", T)
    assert "The same money in SPY: 1,000.00" in line and "▲ 250.00 (+3.0 points a year)" in line
    assert "#0a0" in line and line.endswith("ahead.")
    behind = _shadow_line({**ahead, "ahead": -40.0, "ahead_pp": -0.01}, "SPY", T)
    assert "▼ 40.00 (-1.0 points a year)" in behind and "#a00" in behind
    assert behind.endswith("behind.")
    assert _shadow_line({**ahead, "ahead": 0.0}, "SPY", T).endswith("level with it.")


def test_analyze_shows_the_shadow_and_the_value_view_and_period_rerun(view):
    view.analyze()
    assert "The same money in SPY" in view.perf_summary.text()
    view.perf_view.setCurrentText("Value")
    names = [item.name() for item in view.perf_plot.getPlotItem().listDataItems()]
    assert names == ["Portfolio", "Same money in SPY"]
    view.perf_period.setCurrentIndex(view.perf_period.findData("1m"))  # analyses again from there
    first = view._last_analysis["performance"]["value"].index[0]
    assert first >= pd.Timestamp("2025-01-30", tz="UTC")


def test_a_benchmark_picked_from_the_search_is_kept_and_compared_with(view, tmp_path, monkeypatch):
    from tradebot.config import load_config

    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    view.benchmark_symbols._chosen("BTC/USDT")
    assert load_config()["portfolio"]["benchmark"] == "BTC/USDT"
    assert view._last_analysis is None  # nothing was analysed yet
    view.analyze()
    view.benchmark_symbols._from_dialog("URTH")
    assert load_config()["portfolio"]["benchmark"] == "URTH"
    assert "URTH" in [item.name() for item in view.perf_plot.getPlotItem().listDataItems()]


def test_a_period_change_reads_nothing_again_but_analyze_does(view, monkeypatch):
    """#324: another period only recomputes; the button reads the export, the journal and prices anew."""
    asked: list[str] = []
    get = view.engine.get_ohlc
    monkeypatch.setattr(view.engine, "get_ohlc", lambda s, *a, **k: asked.append(s) or get(s, *a, **k))
    view.analyze()
    first = len(asked)
    assert first > 0
    view.perf_period.setCurrentIndex(view.perf_period.findData("1m"))
    assert len(asked) == first
    view.analyze_btn.click()
    assert len(asked) == 2 * first


def test_journal_fills_get_the_currency_rules_too(tmp_path, monkeypatch):
    # #345: the rules (quote currency -> euros) were only built with a transactions export
    from tradebot.gui.views import _analysis_inputs
    from tradebot.portfolio_account import Account

    monkeypatch.setattr("tradebot.portfolio_account.load_account", lambda *a: Account())
    made = []
    monkeypatch.setattr("tradebot.portfolio_account.price_rules",
                        lambda engine, names, by_coin=False: made.append(names) or "rules")
    out = _analysis_inputs(["scalable"], object(), lambda: Journal(tmp_path / "j.sqlite"))
    assert out["rules"] == "rules" and made == [{}]


def test_the_holdings_figures_name_the_portfolio_currency(view):
    view._load_dividends = lambda *a: None
    view._loaded(PortfolioSummary([Holding("AAA", 1, 10.0, 8.0, DividendInfo(), AssetClass.STOCK)],
                                  currency="USD"))
    assert view.kpis["value"].label.text() == "Total equity (USD)"
    assert view.kpis["total"].label.text() == "Total return since purchase (USD)"


def test_the_status_line_names_what_the_total_leaves_out(view, monkeypatch):
    # #418: a holding without a price was only logged; the line stays when the dividends report too
    from tradebot.wallets.core import Chain
    from tradebot.wallets.service import Position as Coin

    said = []
    view.status.connect(said.append)
    holding = Holding("AAA", 1, 10.0, 8.0, DividendInfo(), AssetClass.STOCK)
    monkeypatch.setattr(view, "_load_dividends", lambda *a: None)
    pf = PortfolioSummary([holding], missing={"GONE.DE": "no quote"})
    monkeypatch.setattr(view.wallets.service.store, "wallets", lambda *a: [{"address": "x"}])
    monkeypatch.setattr(view.wallets, "fetch", lambda: ([Coin(Chain.BTC, "x", "", "BTC", 1.0, None)], []))
    view.wallet_check.setChecked(True)
    view._loaded(view._add_wallets(pf))
    assert said[-1] == "portfolio: 1 holdings. No price for GONE.DE, BTC: left out of the total."
    view._loaded(PortfolioSummary([holding]))
    assert said[-1] == "portfolio: 1 holdings"
