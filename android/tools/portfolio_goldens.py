# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android portfolio (#234), from the desktop's ``tradebot.portfolio``,
``tradebot.portfolio_analytics`` and the holdings-file broker.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/portfolio_goldens.py
"""

from __future__ import annotations

import json
import math
import tempfile
from datetime import datetime, timedelta, timezone
from pathlib import Path

import numpy as np
import pandas as pd

from tradebot import portfolio_analytics as pa
from tradebot.brokers.stocks import ScalableCapitalBroker
from tradebot.core.models import AssetClass, Position
from tradebot.portfolio import DividendInfo, build_portfolio

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/account/portfolio.json"


def num(v):
    if v is None:
        return None
    v = float(v)
    return None if math.isnan(v) else v


def closes_for(seed, n, start, base, weekdays_only=False):
    rng = np.random.default_rng(seed)
    idx = pd.date_range(start, periods=n, freq="D", tz="UTC")
    if weekdays_only:
        idx = idx[idx.dayofweek < 5]
    c = base * np.exp(np.cumsum(rng.normal(0.0005, 0.02, len(idx))))
    return pd.Series(c, index=idx)


def series(s):
    return [[int(t.timestamp() * 1000), float(v)] for t, v in s.items()]


def rebase_cases():
    """``rebase_to_fills`` on made-up closes and fills (#309, #387): a provider-adjusted history,
    lone fills far off the others (between, first, last) and a measure in two steps."""
    from tradebot.portfolio_prices import rebase_to_fills

    idx = pd.date_range("2025-01-01", periods=30, freq="D", tz="UTC")

    def fill(day, price):
        return {"time": f"2025-01-{day:02d}T12:00:00+00:00", "symbol": "X", "price": price}

    halved = [5.0 + 0.01 * i if i < 19 else 10.0 + 0.01 * i for i in range(30)]
    cases = {
        "adjusted": (halved, [fill(3, 10.1), fill(5, 10.0), fill(25, 10.25)]),
        "lone_outlier": ([10.0 if i < 19 else 20.0 for i in range(30)],
                         [fill(3, 10.0), fill(10, 100.0), fill(25, 20.0)]),
        "adjusted_with_outlier": (halved, [fill(3, 10.1), fill(5, 10.0), fill(8, 0.2),
                                           fill(10, 10.3), fill(25, 10.25)]),
        "outlier_between_differing": (halved, [fill(3, 10.0), fill(10, 0.0375), fill(25, 10.0)]),
        "outlier_last": (halved, [fill(3, 10.0), fill(5, 10.0), fill(25, 0.075)]),
        "outlier_first": (halved, [fill(3, 0.04), fill(10, 10.0), fill(25, 10.0)]),
        "first_adjusted_6x": ([10.0 / 6 if i < 19 else 10.0 for i in range(30)],
                              [fill(3, 10.0), fill(25, 10.0)]),
        "two_steps": ([2.5 if i < 9 else 5.0 if i < 19 else 10.0 for i in range(30)],
                      [fill(3, 10.0), fill(15, 10.0), fill(25, 10.0)]),
    }
    out = {}
    for name, (values, fills) in cases.items():
        close = pd.Series(values, index=idx, dtype=float)
        got, note = rebase_to_fills(close, fills)
        out[name] = {"close": series(close), "fills": fills, "out": series(got), "note": note}
    return out


def main():
    start = pd.Timestamp("2025-01-01", tz="UTC")
    closes = {"BTC/USDT": closes_for(1, 300, start, 90000), "AAPL": closes_for(2, 300, start, 220, True), "ETH/USDT": closes_for(3, 300, start, 3300)}
    bench = closes_for(4, 320, start - pd.Timedelta(days=10), 500, True)
    t0 = datetime(2025, 1, 5, 14, tzinfo=timezone.utc)
    fills = [
        dict(id=1, time=t0, symbol="BTC/USDT", side="buy", amount=0.1, price=91000.0, fee=9.1, mode="live"),
        dict(id=2, time=t0 + timedelta(days=3, hours=2), symbol="AAPL", side="buy", amount=10.0, price=221.0, fee=1.0, mode="live"),
        dict(id=3, time=t0 + timedelta(days=40), symbol="ETH/USDT", side="buy", amount=2.0, price=3200.0, fee=6.4, mode="live"),
        dict(id=4, time=t0 + timedelta(days=90), symbol="BTC/USDT", side="sell", amount=0.04, price=99000.0, fee=3.96, mode="live"),
        dict(id=5, time=t0 + timedelta(days=150), symbol="AAPL", side="buy", amount=5.0, price=205.0, fee=1.0, mode="live"),
        dict(id=6, time=t0 + timedelta(days=200), symbol="ETH/USDT", side="sell", amount=1.0, price=3600.0, fee=3.6, mode="live"),
        dict(id=7, time=t0 + timedelta(days=100), symbol="NOPRICE", side="buy", amount=1.0, price=10.0, fee=0.0, mode="live"),
    ]
    pf = pa.performance(fills, closes, bench)
    s = pf["summary"]
    # #276: the same money in the benchmark, over everything and restarted at the period chips
    end = pf["value"].index[-1]
    periods = {}
    for name in ("1m", "3m", "ytd", "1y", "all"):
        first = pa.period_start(name, end)
        pp = pa.performance(fills, closes, bench, first)
        periods[name] = {"start": None if first is None else int(first.timestamp() // 86400),
                         "days": [int(t.timestamp() // 86400) for t in pp["value"].index],
                         "shadow": [num(x) for x in pp["shadow"]],
                         "summary": {k: num(v) for k, v in pp["summary"].items() if not isinstance(v, list)}}
    weights = {"BTC/USDT": 0.5, "AAPL": 0.3, "ETH/USDT": 0.2}
    corr = pa.correlation(closes)
    risk = pa.risk_contributions(closes, weights)
    reb = pa.rebalance({"BTC/USDT": 6000.0, "AAPL": 3000.0, "ETH/USDT": 1000.0}, {"BTC/USDT": 95000.0, "AAPL": 230.0, "ETH/USDT": 3500.0, "MSFT": 410.0},
                       pa.parse_targets("BTC/USDT=40; AAPL:30, MSFT=30%"), tolerance=0.02)
    positions = [Position("BTC", 0.5, 60000.0, AssetClass.CRYPTO), Position("USDT", 1200.0, None, AssetClass.CRYPTO),
                 Position("AAPL", 10.0, 150.0, AssetClass.STOCK), Position("KO", 20.0, None, AssetClass.STOCK),
                 Position("GONE", 1.0, 1.0, AssetClass.STOCK)]
    prices = {"BTC/USDT": 95000.0, "AAPL": 230.0, "KO": 62.0}
    divs = {"AAPL": DividendInfo(1.04, 1.0), "KO": DividendInfo(2.04, 1.98)}

    def price(sym):
        if sym not in prices:
            raise KeyError(sym)
        return prices[sym]

    summ = build_portfolio(positions, price, lambda sym: divs.get(sym, DividendInfo()))
    holdings_cases = {}
    for name, text in {"comma": "symbol,quantity,avg_cost\nAAPL,10,150.5\nVWCE,92,\n,5,1\nSAP,,3\n",
                       "semicolon_bom": "﻿Symbol;Quantity;Avg_Cost\nAAPL;10;150.5\nBTC/EUR;0.2;40000\n",
                       "bad_number": "symbol,quantity\nAAPL,ten\n", "no_columns": "ticker,qty\nAAPL,1\n"}.items():
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "h.csv"
            p.write_text(text, encoding="utf-8")
            try:
                got = ScalableCapitalBroker({"holdings_csv": str(p)}).get_positions()
                holdings_cases[name] = {"text": text, "positions": [[x.symbol, x.quantity, x.avg_cost, x.asset_class.value] for x in got]}
            except ValueError as e:
                holdings_cases[name] = {"text": text, "error": str(e).replace(str(p), "FILE")}
    out = {
        "closes": {k: series(v) for k, v in closes.items()}, "bench": series(bench),
        "fills": [{**f, "time": f["time"].isoformat()} for f in fills],
        "perf": {"days": [int(t.timestamp() // 86400) for t in pf["value"].index], "total": [num(x) for x in pf["value"]["total"]],
                 "twr": [num(x) for x in pf["twr"]], "bench": [[int(t.timestamp() // 86400), num(v)] for t, v in pf["bench"].items()],
                 "summary": {k: num(v) for k, v in s.items() if not isinstance(v, list)}},
        "periods": periods,
        "corr": {"names": list(corr.columns), "matrix": corr.to_numpy().tolist()},
        "risk": [[i, num(r.weight), num(r.volatility), num(r.risk_share)] for i, r in risk.iterrows()],
        "rebalance": [[r.symbol, num(r.value), num(r.weight), num(r.target), num(r.trade_value), num(r.quantity), r.action] for r in reb.itertuples()],
        "targets": pa.parse_targets("BTC/USDT=40; AAPL:30, MSFT=30%"),
        "summary": {"total": summ.total_value, "income": summ.annual_income, "current_yield": summ.current_yield, "annual_yield": summ.annual_yield,
                    "yoc": summ.yield_on_cost, "by_symbol": summ.allocation().to_dict(), "by_class": summ.allocation("asset_class").to_dict(),
                    "holdings": [[h.symbol, h.value, h.current_yield, h.annual_yield, num(h.yield_on_cost), h.annual_income] for h in summ.holdings]},
        "holdings_csv": holdings_cases,
        "rebase": rebase_cases(),
    }
    OUT.write_text(json.dumps(out) + "\n", encoding="utf-8")
    print(f"wrote {OUT}", s)


if __name__ == "__main__":
    main()
