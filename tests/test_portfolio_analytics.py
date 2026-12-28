# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Portfolio analytics (#169), offline."""

import numpy as np
import pandas as pd
import pytest

from tradebot import portfolio_analytics as pa

_ids = iter(range(1, 1000))


def fill(day, sym, side, amount, price, fee=0.0):
    return {"id": next(_ids), "time": f"2025-01-{day:02d}T12:00:00+00:00", "symbol": sym, "side": side,
            "amount": amount, "price": price, "fee": fee, "mode": "paper"}


def closes(values, start="2025-01-01"):
    return pd.Series(values, index=pd.date_range(start, periods=len(values), freq="D", tz="UTC"), dtype=float)


def test_twr_ignores_deposits():
    # 1 unit bought at 100 on day 1, 1 more at 110 on day 2; price 100,110,121 -> +21% from the first day's price
    fills = [fill(1, "A", "buy", 1, 100), fill(2, "A", "buy", 1, 110)]
    perf = pa.performance(fills, {"A": closes([100, 110, 121])})
    assert perf["twr"].iloc[-1] == pytest.approx(0.21)
    s = perf["summary"]
    assert s["value"] == pytest.approx(242) and s["invested"] == pytest.approx(210)
    assert s["mwr"] == pytest.approx(32 / 210)


def test_twr_after_withdrawal_and_flows():
    fills = [fill(1, "A", "buy", 2, 100), fill(2, "A", "sell", 1, 100, fee=1)]
    perf = pa.performance(fills, {"A": closes([100, 100, 200])})
    assert perf["flows"].iloc[1] == pytest.approx(-99)
    assert perf["twr"].iloc[-1] > 0.9  # the sale does not count as a loss


def test_mwr_annualised_matches_known_rate():
    flows = pd.Series([100.0], index=[pd.Timestamp("2024-01-01", tz="UTC")])
    total, annual = pa.money_weighted_return(flows, 110.0, "2025-01-01")
    assert total == pytest.approx(0.10)
    assert annual == pytest.approx(0.10, abs=0.01)


def test_benchmark_and_excess():
    fills = [fill(1, "A", "buy", 1, 100)]
    bench = closes([50, 55, 60])
    perf = pa.performance(fills, {"A": closes([100, 110, 120])}, bench)
    assert perf["summary"]["benchmark"] == pytest.approx(0.2)
    assert perf["summary"]["excess"] == pytest.approx(0.0)


def test_empty_history():
    assert pa.performance([], {})["summary"] == {}


def test_correlation_and_risk_share():
    rng = np.random.default_rng(1)
    a = rng.normal(0, 0.01, 200)
    cl = {"A": closes(100 * np.cumprod(1 + a)), "B": closes(100 * np.cumprod(1 + a)),
          "C": closes(100 * np.cumprod(1 + rng.normal(0, 0.03, 200)))}
    corr = pa.correlation(cl)
    assert corr.loc["A", "B"] == pytest.approx(1.0)
    assert abs(corr.loc["A", "C"]) < 0.3
    risk = pa.risk_contributions(cl, {"A": 0.3, "B": 0.3, "C": 0.4})
    assert risk["risk_share"].sum() == pytest.approx(1.0)
    assert risk.loc["C", "risk_share"] > risk.loc["C", "weight"]


def test_parse_targets():
    assert pa.parse_targets("AAPL=40, MSFT:60%") == {"AAPL": 0.4, "MSFT": 0.6}
    with pytest.raises(ValueError):
        pa.parse_targets("AAPL")


def test_rebalance_buys_and_sells_net_to_zero():
    df = pa.rebalance({"A": 700.0, "B": 300.0}, {"A": 10.0, "B": 5.0, "C": 20.0}, {"A": 0.4, "B": 0.4, "C": 0.2})
    t = df.set_index("symbol")
    assert t.loc["A", "trade_value"] == pytest.approx(-300) and t.loc["A", "action"] == "sell"
    assert t.loc["A", "quantity"] == pytest.approx(-30)
    assert t.loc["B", "trade_value"] == pytest.approx(100)
    assert t.loc["C", "trade_value"] == pytest.approx(200) and t.loc["C", "quantity"] == pytest.approx(10)
    assert df["trade_value"].sum() == pytest.approx(0)


def test_rebalance_tolerance_and_unlisted_sold():
    df = pa.rebalance({"A": 510.0, "B": 490.0}, {"A": 1, "B": 1}, {"A": 0.5, "B": 0.5}, tolerance=0.02)
    assert set(df["action"]) == {"hold"}
    df = pa.rebalance({"A": 500.0, "X": 500.0}, {"A": 1, "X": 1}, {"A": 1.0})
    assert df.set_index("symbol").loc["X", "action"] == "sell"


# -- parse_targets: what a user can type into the target allocation ------------------------------------------
@pytest.mark.parametrize("text, expected", [
    ("AAPL=1, MSFT=3", {"AAPL": 0.25, "MSFT": 0.75}),  # any scale: weights are normalised
    ("AAPL=50%; MSFT=50%", {"AAPL": 0.5, "MSFT": 0.5}),  # semicolons and percent signs
    (" AAPL = 40 ,, MSFT : 60 ,", {"AAPL": 0.4, "MSFT": 0.6}),  # spaces and empty parts
    ("BTC/USDT=1", {"BTC/USDT": 1.0}),
    ("AAPL=0, MSFT=1", {"AAPL": 0.0, "MSFT": 1.0}),  # a zero target means: sell it all
])
def test_targets_that_are_understood(text, expected):
    assert pa.parse_targets(text) == pytest.approx(expected)


@pytest.mark.parametrize("text, message", [
    ("", "positive"),
    (" , ", "positive"),
    ("AAPL=0", "positive"),
    ("AAPL=-10, MSFT=60", "positive"),
    ("AAPL=abc", "'abc' is not a number"),
    ("AAPL=", "'' is not a number"),
    ("=40, MSFT=60", "expected SYMBOL=percent"),
    ("AAPL=nan", "finite"),
    ("AAPL=inf, MSFT=1", "finite"),
    ("AAPL=40, AAPL=60", "AAPL is given twice"),
])
def test_targets_that_are_rejected_say_why(text, message):
    with pytest.raises(ValueError, match=message):
        pa.parse_targets(text)


# -- the same money in the benchmark (#276) ------------------------------------------------------
def test_each_deposit_buys_the_benchmark_on_its_day_and_a_withdrawal_sells_it():
    index = pd.date_range("2025-01-01", periods=4, freq="D", tz="UTC")
    day = index.__getitem__
    flows = pd.Series({day(0): 1000.0, day(2): 1000.0, day(3): -1500.0})
    shadow = pa.shadow_benchmark(flows, closes([100, 150, 200, 300]), index)
    # 10 units on day 0, 15 after day 2's 5 at 200, 10 after day 3's sale of 5 at 300
    assert shadow.tolist() == pytest.approx([1000, 1500, 3000, 3000])


def test_a_withdrawal_larger_than_the_shadow_empties_it():
    index = pd.date_range("2025-01-01", periods=3, freq="D", tz="UTC")
    flows = pd.Series({index[0]: 100.0, index[1]: -500.0, index[2]: 100.0})
    shadow = pa.shadow_benchmark(flows, closes([10, 10, 20]), index)
    assert shadow.tolist() == pytest.approx([100, 0, 100])


def test_performance_compares_with_the_same_money_in_the_benchmark():
    # 1 A at 100 on day 1, 1 more at 100 on day 3; A: 100,100,100,150; benchmark: 100,100,200,200
    fills = [fill(1, "A", "buy", 1, 100), fill(3, "A", "buy", 1, 100)]
    a, bench = closes([100, 100, 100, 150]), closes([100, 100, 200, 200])
    s = pa.performance(fills, {"A": a}, bench)["summary"]
    assert s["value"] == pytest.approx(300)
    assert s["shadow"] == pytest.approx(300), "1 unit at 100, then 0.5 at 200: 1.5 x 200"
    assert s["ahead"] == pytest.approx(0) and s["ahead_pp"] == pytest.approx(0, abs=1e-9)
    assert s["benchmark"] == pytest.approx(1.0), "the one-off line doubles: no later deposit in it"


def test_a_period_restarts_both_with_the_value_before_it_as_the_first_deposit():
    fills = [fill(1, "A", "buy", 1, 100)]
    a, bench = closes([100, 200, 200, 300]), closes([50, 50, 100, 100])
    perf = pa.performance(fills, {"A": a}, bench, start="2025-01-03")
    s = perf["summary"]
    assert perf["value"].index[0] == pd.Timestamp("2025-01-03", tz="UTC")
    assert s["invested"] == pytest.approx(200), "day 2's value, paid in on day 3"
    assert s["twr"] == pytest.approx(0.5) and s["shadow"] == pytest.approx(200)
    assert s["ahead"] == pytest.approx(100)
    assert pa.period_start("ytd", "2025-06-15") == pd.Timestamp("2025-01-01", tz="UTC")
    assert pa.period_start("all", "2025-06-15") is None
    with pytest.raises(ValueError):
        pa.period_start("2w", "2025-06-15")


def test_a_target_may_have_an_equals_sign_in_its_symbol():
    assert pa.parse_targets("GC=F=25, AAPL=75") == {"GC=F": 0.25, "AAPL": 0.75}
