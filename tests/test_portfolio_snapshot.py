# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The last loaded portfolio kept on disk, which the Portfolio page shows the moment it opens."""

import json

from tradebot import portfolio_snapshot as snap
from tradebot.core.models import AssetClass
from tradebot.ledger import TotalReturn
from tradebot.portfolio import DividendInfo, Holding, PortfolioSummary

PF = PortfolioSummary([
    Holding("ACME", 10, 50.0, 40.0, DividendInfo(2.0, 1.8), AssetClass.STOCK),
    Holding("SPYI", 3, 12.5, None, DividendInfo(), AssetClass.STOCK, "etf"),
    Holding("BTC", 0.1, 90000.0, 80000.0, DividendInfo(), AssetClass.CRYPTO, "crypto")],
    cash=123.45, currency="USD")


def test_a_kept_portfolio_comes_back_as_it_was_saved():
    total = TotalReturn(1100.0, -20.0, 3.5)
    snap.save(PF, ["scalable", "kraken"], True, total)
    kept = snap.load()
    assert kept.pf == PF  # every holding, the cash and the currency
    assert kept.brokers == ["scalable", "kraken"]
    assert kept.wallets is True
    assert kept.total == total


def test_without_a_total_return_none_comes_back():
    snap.save(PF, ["scalable"], False, None)
    assert snap.load().total is None


def test_nothing_kept_yet_is_none():
    assert not snap.path().exists()
    assert snap.load() is None


def test_a_damaged_file_is_ignored_not_raised(caplog):
    snap.path().parent.mkdir(parents=True, exist_ok=True)
    snap.path().write_text("{not json", encoding="utf-8")
    assert snap.load() is None
    assert "ignoring the kept portfolio" in caplog.text


def test_a_file_from_another_version_or_with_a_changed_holding_is_ignored():
    snap.save(PF, ["scalable"], False, None)
    data = json.loads(snap.path().read_text(encoding="utf-8"))
    snap.path().write_text(json.dumps({**data, "version": snap.VERSION + 1}), encoding="utf-8")
    assert snap.load() is None
    data["holdings"][0]["renamed_field"] = 1  # a Holding of another version
    snap.path().write_text(json.dumps(data), encoding="utf-8")
    assert snap.load() is None


def test_a_folder_that_cannot_be_written_is_logged(tmp_path, monkeypatch, caplog):
    blocker = tmp_path / "file"
    blocker.write_text("", encoding="utf-8")
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(blocker / "cache"))  # a file where the folder goes
    snap.save(PF, ["scalable"], False, None)
    assert "could not keep the portfolio" in caplog.text
