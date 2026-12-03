# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The token reputation filter, pricing in EUR and the history as fills (#312). Local fakes only."""

import pandas as pd
import pytest

from tradebot.wallets.core import Chain, Holding, Transfer
from tradebot.wallets.runner import Pacing, Transport
from tradebot.wallets.service import (
    WalletBalance,
    WalletService,
    eur_series,
    latest_eur,
    wallet_fills,
)
from tradebot.wallets.tokens import TokenLists, split

from . import wallets_fakes as wf

USDC = "0xA0b86991c6218b36c1d19d4a2e9Eb0cE3606eB48"
SPAM = "0x1111111111111111111111111111111111111111"
UNISWAP = {"tokens": [
    {"chainId": 1, "address": USDC, "symbol": "USDC", "decimals": 6, "name": "USD Coin"},
    {"chainId": 56, "address": "0x55d398326f99059fF775485246999027B3197955", "symbol": "USDT",
     "decimals": 18}]}
TRON = {"tokens": [{"address": "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t", "symbol": "USDT",
                    "decimals": 6, "name": "Tether"}]}
YAML_OK = "ticker: MIN\nname: Minswap\ndecimals: 6\nverified: true\n"


@pytest.fixture
def lists(tmp_path):
    state = {"down": False}

    def route(method, path, query, body):
        if state["down"]:
            raise wf.StatusError(500)
        if path.endswith(".yaml"):
            if "verified" in path:
                return YAML_OK
            raise wf.StatusError(404)
        return {"/uniswap": UNISWAP, "/tron": TRON}[path]

    fake = wf.Fake(route)
    urls = {"uniswap": fake.url + "/uniswap", "coingecko-tron": fake.url + "/tron",
            "minswap": fake.url + "/{unit}.yaml"}
    now = [1000.0]
    transport = Transport(pacing=Pacing(sleep=lambda s: None, retries=0))
    tl = TokenLists(transport, tmp_path / "cache", clock=lambda: now[0], endpoints=urls)
    yield tl, fake, state, now
    fake.stop()


def test_only_vetted_tokens_are_shown_and_the_rest_is_hidden(lists):
    tl, *_ = lists
    held = [Holding("ETH", 10**18, 18), Holding("usdc", 5_000_000, 6, USDC.lower()),
            Holding("FREE", 1, 18, SPAM)]
    shown, hidden = split(Chain.ETH, held, tl)
    assert [h.symbol for h in shown] == ["ETH", "USDC"]  # the list's symbol wins
    assert [h.symbol for h in hidden] == ["FREE"]


def test_a_list_is_per_chain_and_decimals_come_from_it_where_the_explorer_has_none(lists):
    tl, *_ = lists
    assert set(tl.vetted(Chain.ETH)) == {USDC.lower()}
    assert [t[1] for t in tl.rpc_tokens(Chain.BSC)] == ["USDT"]
    held = [Holding("TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t", 2_500_000, None,
                    "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t")]
    shown, _ = split(Chain.TRX, held, tl)
    assert (shown[0].symbol, shown[0].amount) == ("USDT", 2.5)  # base58 case is kept


def test_cardano_assets_need_a_verified_minswap_entry(lists):
    tl, *_ = lists
    held = [Holding("a", 7, 0, "verified" + "00"), Holding("b", 1, 0, "unknownpolicy")]
    shown, hidden = split(Chain.ADA, held, tl)
    assert [(h.symbol, h.decimals) for h in shown] == [("MIN", 0)]
    assert [h.contract for h in hidden] == ["unknownpolicy"]


def test_a_list_is_cached_for_a_day_and_a_stale_one_beats_none(lists):
    tl, fake, state, now = lists
    tl.vetted(Chain.ETH)
    tl._memory.clear()
    tl.vetted(Chain.ETH)
    assert len(fake.hits) == 1  # read from the cache folder
    now[0] += 25 * 3600
    tl._memory.clear()
    state["down"] = True
    assert USDC.lower() in tl.vetted(Chain.ETH)  # refresh failed, the old list is used


def test_tokens_without_a_market_price_count_as_unlisted(lists, tmp_path):
    tl, *_ = lists
    from tradebot.wallets.runner import Runner
    from tradebot.wallets.store import WalletStore

    svc = WalletService(WalletStore(tmp_path / "w.json"), Runner(tl.transport), tl)
    bal = WalletBalance(Chain.ETH, wf.USER_ETH, "main",
                        [Holding("ETH", 2 * 10**18, 18), Holding("USDC", 5_000_000, 6, USDC)],
                        [Holding("FREE", 1, 18, SPAM)])
    prices = {"ETH": 2000.0}
    shown = svc.positions([bal], prices.get)
    assert [(p.symbol, p.value) for p in shown] == [("ETH", 4000.0)]
    everything = svc.positions([bal], prices.get, show_hidden=True)
    assert [(p.symbol, p.listed, p.value) for p in everything] == [
        ("ETH", True, 4000.0), ("USDC", False, None), ("FREE", False, None)]


def test_arbitrum_base_and_op_are_priced_as_eth_and_polygon_as_pol():
    assert [Chain(c).price_symbol for c in ("arb", "base", "op", "pol", "bsc")] == [
        "ETH", "ETH", "ETH", "POL", "BNB"]


def test_history_becomes_cash_like_fills_ending_on_todays_balance():
    day = 86400
    moves = [Transfer(10 * day, "BTC", 0.5), Transfer(20 * day, "BTC", -0.2),
             Transfer(30 * day, "SPAM", 9.0)]
    fills = wallet_fills(moves, {"BTC": 0.6}, lambda sym, when: 100.0 + when / day)
    assert [(f["side"], round(f["amount"], 6), f["symbol"]) for f in fills] == [
        ("buy", 0.3, "wallet:BTC"),  # the opening balance before the read history: 0.6 - 0.3
        ("buy", 0.5, "wallet:BTC"), ("sell", 0.2, "wallet:BTC")]
    assert fills[1]["price"] == 110.0 and all(f["fee"] == 0 for f in fills)
    net = sum(f["amount"] * (1 if f["side"] == "buy" else -1) for f in fills)
    assert net == pytest.approx(0.6)


def test_eur_prices_use_the_eur_pair_else_usdt_through_eur_usdt():
    idx = pd.date_range("2026-01-01", periods=2, tz="UTC")
    series = {"BTC/EUR": pd.Series([90.0, 100.0], idx), "EUR/USDT": pd.Series([1.25, 1.25], idx),
              "ETH/USDT": pd.Series([250.0, 500.0], idx)}

    def close(sym):
        if sym not in series:
            raise KeyError(sym)
        return series[sym]

    assert latest_eur(close, "BTC") == 100.0
    assert latest_eur(close, "ETH") == 400.0
    assert latest_eur(close, "USDC") == pytest.approx(0.8)
    assert latest_eur(close, "NOPE") is None
    assert list(eur_series(close, "ETH")) == [200.0, 400.0]
