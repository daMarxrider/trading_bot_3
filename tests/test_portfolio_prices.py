# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Euro prices on every day: currency conversion, crypto ETPs priced by their coin, and the data-quality
check of prices against trades (#309). Made-up data."""

import pandas as pd
import pytest

from tradebot import portfolio_analytics as pa
from tradebot.portfolio_prices import (
    PriceRules,
    entitlement_series,
    price_by_coin,
    to_base,
    underlying_coin,
)
from tradebot.portfolio_quality import check_prices


def series(values, start="2025-01-01", freq="D"):
    idx = pd.date_range(start, periods=len(values), freq=freq, tz="UTC")
    return pd.Series(values, index=idx, dtype=float)


def fill(day, sym, price, amount=1.0, side="buy"):
    return {"time": f"2025-01-{day:02d}T12:00:00+00:00", "symbol": sym, "side": side, "amount": amount,
            "price": price, "fee": 0.0}


def test_pence_are_pounds_and_pounds_are_euros():
    pence = series([1000.0, 1000.0])
    rate = series([0.8, 0.8])  # pounds per euro
    assert list(to_base(pence, "GBp", rate)) == pytest.approx([12.5, 12.5])
    assert list(to_base(series([100.0]), "USD", series([1.25]))) == pytest.approx([80.0])
    assert to_base(series([100.0]), "USD") is None, "no rate: not guessed"
    assert list(to_base(series([5.0]), "EUR")) == [5.0]


def test_the_rate_of_the_day_is_used_and_carried_over_the_weekend():
    close = series([100.0, 100.0, 100.0])
    rate = pd.Series([1.0, 2.0], index=pd.DatetimeIndex(["2025-01-01", "2025-01-03"], tz="UTC"))
    assert list(to_base(close, "USD", rate)) == pytest.approx([100.0, 100.0, 50.0])


def test_a_product_names_its_coin_only_when_unambiguous():
    assert underlying_coin("CoinShares Physical Bitcoin") == "BTC/EUR"
    assert underlying_coin("21Shares Ethereum ETP") == "ETH/EUR"
    assert underlying_coin("Physical Bitcoin and Ethereum ETP") is None
    assert underlying_coin("Crypto Basket Index ETP") is None
    assert underlying_coin("Bitcoin Miners ETF") is None
    assert underlying_coin("Bitcoin Corp") is None, "a company is not a backed product"


def test_the_entitlement_follows_the_slow_decay_of_the_fee():
    days = 120
    coin = series([20000 + 50 * i for i in range(days)])
    ent_true = pd.Series([0.001 * (1 - 0.0005 * i) for i in range(days)], index=coin.index)
    product = (coin * ent_true).where(pd.Series(range(days), index=coin.index) % 7 < 5)  # no weekends
    ent = entitlement_series(product.dropna(), coin)
    assert len(ent) == days
    assert ent.iloc[-1] == pytest.approx(ent_true.iloc[-1], rel=0.02)
    assert ent.iloc[-1] < ent.iloc[40], "dated: it falls with the fee"


def test_the_coin_prices_the_nights_and_the_early_days_of_a_product():
    coin = series([100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 110.0])
    prod = series([1.0] * 9 + [1.1], start="2025-01-01")
    prod = prod.drop(prod.index[7:9])  # missing days
    by = price_by_coin(prod, coin)
    assert by.iloc[8] == pytest.approx(1.0) and by.iloc[9] == pytest.approx(1.1)
    assert len(by) == 10, "every day of the coin"
    assert price_by_coin(series([1.0, 1.0]), coin) is None, "too little overlap to derive an entitlement"


def test_the_setting_off_keeps_the_products_own_price_and_on_prices_by_coin():
    coin = series([100.0] * 10)
    prod = series([1.0] * 10).iloc[:5]
    names = {"ETP": "Some Physical Bitcoin ETP", "MIX": "Physical Bitcoin Ethereum ETP"}
    off = PriceRules(names=names)
    assert len(off.apply("ETP", prod, lambda s: coin)) == 5 and off.notes == {}
    on = PriceRules(names=names, by_coin=True)
    assert len(on.apply("ETP", prod, lambda s: coin)) == 10
    assert on.notes["ETP"] == "priced by BTC/EUR x entitlement"
    on.apply("MIX", prod, lambda s: coin)
    assert on.notes["MIX"] == "own price: its underlying is not unambiguous"
    on.apply("ETP", prod, lambda s: None)
    assert on.notes["ETP"] == "own price: no BTC/EUR history"


def test_a_quote_in_a_currency_without_a_rate_is_not_used():
    rules = PriceRules(currency_of=lambda s: "USD", fx=lambda c: None)
    assert rules.apply("X", series([1.0, 2.0]), lambda s: None) is None
    assert "USD" in rules.notes["X"]


def test_analyse_converts_and_notes():
    pf = type("S", (), {"holdings": []})()
    rules = PriceRules(currency_of=lambda s: "USD", fx=lambda c: series([2.0] * 4))
    out = pa.analyse(lambda s: series([200.0] * 4), pf, [fill(1, "X", 100.0)], rules=rules)
    assert out["performance"]["value"]["X"].iloc[-1] == pytest.approx(100.0)
    assert out["quality"] == [] or all(q.ok for q in out["quality"])


def test_the_quality_check_names_each_kind_of_problem():
    fills = [fill(2, "OK", 100.0), fill(2, "LATE", 100.0), fill(2, "PENCE", 5.0),
             fill(2, "NONE", 10.0), fill(2, "GAP", 100.0)]
    gap = series([100.0] * 3 + [100.0] * 3, start="2025-01-01")
    gap.index = pd.DatetimeIndex(list(gap.index[:3]) + [i + pd.Timedelta(days=20) for i in gap.index[3:]])
    closes = {"OK": series([100.0] * 30), "LATE": series([100.0] * 5, start="2025-01-20"),
              "PENCE": series([500.0] * 30), "GAP": gap}
    res = {q.symbol: q for q in check_prices(fills, closes, end="2025-01-30", currencies={"PENCE": "GBp"})}
    assert res["OK"].ok
    assert any("starts 2025-01-20" in i for i in res["LATE"].issues)
    assert any("off that day's close" in i for i in res["PENCE"].issues) and res["PENCE"].deviation > 0.9
    assert any("quoted in GBp" in i for i in res["PENCE"].issues)
    assert any("no price history" in i for i in res["NONE"].issues)
    assert any("gap of 21 days" in i for i in res["GAP"].issues) and res["GAP"].max_gap_days == 21
    assert not any("stale" in i for i in res["GAP"].issues)
    assert [q.ok for q in check_prices(fills, closes, end="2025-01-30")][-1] is True, "problems come first"
