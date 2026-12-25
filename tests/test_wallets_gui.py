# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Wallets tab (#312), offline: local fake explorers, a fake market-data engine."""

import os
import random

import pandas as pd
import pytest

from . import wallets_fakes as wf

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtWidgets import QApplication

from tradebot.gui.theme import ThemeManager
from tradebot.gui.wallets import AddWalletDialog, WalletSettingsDialog, WalletsView
from tradebot.wallets.core import Chain
from tradebot.wallets.runner import Pacing, Runner, Transport
from tradebot.wallets.service import WalletService
from tradebot.wallets.store import WalletStore
from tradebot.wallets.tokens import TokenLists

from .conftest import assert_usable


class Engine:
    def get_ohlc(self, symbol, timeframe, start=None):
        closes = {"BTC/EUR": [50_000.0, 52_000.0, 60_000.0], "USDEUR=X": [0.8, 0.8, 0.8]}
        if symbol not in closes:
            raise KeyError(symbol)
        idx = pd.date_range("2026-01-01", periods=3, tz="UTC")
        return pd.DataFrame({"close": closes[symbol]}, index=idx)


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def fake():
    addresses = {wf.USER_BTC: {"funded": 4_000_000, "spent": 0, "tx_count": 1, "txs": []}}
    server = wf.Fake(wf.esplora(addresses, {"tip": "h"}))
    yield server
    server.stop()


def make_view(tmp_path, monkeypatch, fake, theme="graphite"):
    monkeypatch.setattr("tradebot.gui.wallets.run_async",
                        lambda work, done, err=None: done(work()))
    store = WalletStore(tmp_path / "wallets.json")
    transport = Transport(pacing=Pacing(sleep=lambda s: None))
    service = WalletService(store, Runner(transport, random.Random(1)),
                            TokenLists(transport, tmp_path / "cache"),
                            {"mempool": fake.url, "blockstream": fake.url})
    themes = ThemeManager(user_dir=tmp_path / "themes")
    themes.apply(theme)
    view = WalletsView(Engine(), themes, service)
    view.resize(1024, 640)
    view.show()
    return view


@pytest.mark.parametrize("theme", ["graphite", "paper"])
def test_the_page_starts_empty_and_its_controls_are_usable(app, tmp_path, monkeypatch, fake, theme):
    view = make_view(tmp_path, monkeypatch, fake, theme)
    app.processEvents()
    for button in (view.add_btn, view.refresh_btn, view.settings_btn, view.hidden_tokens):
        assert_usable(button)
    assert view.model.rowCount() == 0
    view.close()


def test_a_watched_wallet_is_shown_with_its_name_beneath_the_ticker_and_priced_in_eur(
        app, tmp_path, monkeypatch, fake):
    view = make_view(tmp_path, monkeypatch, fake)
    view.service.add_wallet(Chain.BTC, wf.USER_BTC, "Cold storage")
    view.refresh()
    df = view.model.df
    assert df.iloc[0]["asset"] == "BTC\nBitcoin"  # ticker, product name beneath
    assert df.iloc[0]["wallet"] == "Cold storage · Bitcoin"
    assert df.iloc[0]["quantity"] == pytest.approx(0.04)
    assert df.iloc[0]["value"] == pytest.approx(0.04 * 60_000.0)
    assert view.total.text() == f"{0.04 * 60_000.0:,.2f} EUR"
    view.close()


def test_wallets_are_shown_in_the_portfolio_currency(app, tmp_path, monkeypatch, fake):
    monkeypatch.setattr("tradebot.config.portfolio_currency", lambda: "USD")  # #347
    view = make_view(tmp_path, monkeypatch, fake)
    view.service.add_wallet(Chain.BTC, wf.USER_BTC, "Cold storage")
    view.refresh()
    assert view.model.df.iloc[0]["price"] == pytest.approx(60_000.0 / 0.8)
    assert view.total.text() == f"{0.04 * 60_000.0 / 0.8:,.2f} USD"
    view.close()


def test_the_hidden_tokens_switch_is_remembered(app, tmp_path, monkeypatch, fake):
    view = make_view(tmp_path, monkeypatch, fake)
    view.hidden_tokens.setChecked(True)
    assert WalletStore(tmp_path / "wallets.json").show_hidden_tokens
    view.close()


def test_the_add_dialog_offers_the_enabled_chains_and_one_entry_for_all_evm_chains(
        app, tmp_path, monkeypatch, fake):
    view = make_view(tmp_path, monkeypatch, fake)
    dialog = AddWalletDialog(view.service)
    names = [dialog.chain.itemText(i) for i in range(dialog.chain.count())]
    assert "Bitcoin" in names and "Ethereum and other EVM chains" in names
    assert "Base" not in names and "BNB Smart Chain" not in names  # optional, off by default
    dialog.chain.setCurrentIndex(dialog.chain.findData("evm"))
    assert dialog.chains() == [Chain.ETH]
    view.close()


def test_decoy_settings_are_per_chain_with_a_floor_and_a_ceiling(app, tmp_path, monkeypatch, fake):
    view = make_view(tmp_path, monkeypatch, fake)
    dialog = WalletSettingsDialog(view.service)
    assert (dialog.decoy_n[Chain.BTC].minimum(), dialog.decoy_n[Chain.BTC].maximum()) == (5, 100)
    assert dialog.decoy_n[Chain.TRX].value() == 10 and not dialog.decoy_on[Chain.TRX].isChecked()
    dialog.decoy_on[Chain.BTC].setChecked(True)
    dialog.decoy_n[Chain.BTC].setValue(25)
    dialog.keys["trongrid"].setText(" key ")
    dialog.save()
    store = WalletStore(tmp_path / "wallets.json")
    assert (store.decoy_on(Chain.BTC), store.decoy_count(Chain.BTC)) == (True, 25)
    assert not store.decoy_on(Chain.ETH) and store.key("trongrid") == "key"
    view.close()


def test_a_token_that_was_not_read_is_named_under_the_list(app, tmp_path, monkeypatch, fake):
    """#404: in the note that already names the chains that failed."""
    from tradebot.wallets.service import WalletBalance

    view = make_view(tmp_path, monkeypatch, fake)
    view.service.add_wallet(Chain.BTC, wf.USER_BTC, "Cold storage")
    monkeypatch.setattr(view.service, "balances", lambda chain: [
        WalletBalance(Chain.ETH, wf.USER_ETH, "main", unread=["WBTC"])])
    view.refresh()
    assert view.note.text() == "Ethereum: could not read WBTC of main"
    view.close()


def test_nothing_is_noted_when_every_balance_was_read(app, tmp_path, monkeypatch, fake):
    view = make_view(tmp_path, monkeypatch, fake)
    view.service.add_wallet(Chain.BTC, wf.USER_BTC, "Cold storage")
    view.refresh()
    assert view.model.rowCount() == 1 and view.note.text() == ""
    view.close()
