# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android backtester (#234), computed by the desktop backtester.

Run from the repository root with the desktop venv:

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/backtest_goldens.py

It builds seeded daily candles (so every run writes the same file), runs every built-in strategy the phone has with
its defaults and one other parameter set, plus buy & hold and monthly investing, and writes positions, returns,
equity, trades, metrics and XIRR to ``composeApp/src/commonTest/resources/backtest/golden.json``. NaN and infinity
are written as null and the strings "inf" / "-inf".
"""

from __future__ import annotations

import json
import math
from pathlib import Path

import numpy as np
import pandas as pd

from tradebot.algorithms.base import ALGORITHMS
import importlib

bl = importlib.import_module("tradebot.backtest.baselines")
from tradebot.backtest.engine import backtest

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/backtest/golden.json"
START = 1_577_836_800  # 2020-01-01 00:00 UTC, so the halving clock has a cycle in range
DAY = 86_400
FEE, SLIPPAGE, CAPITAL = 0.001, 0.0005, 10_000.0

CASES = {
    "rsi_threshold": [{}, {"period": 7, "lower": 30, "upper": 70}],
    "macd_cross": [{}, {"fast": 8, "slow": 21, "signal": 5}],
    "ichimoku_cloud": [{}, {"conversion": 7, "base": 22, "span_b": 44}],
    "sma_cross": [{}, {"fast": 10, "slow": 30}],
    "bollinger_reversion": [{}, {"period": 14, "width": 1.5}],
    "halving_cycle": [{}, {"buy_day": 100, "sell_day": 400}],
    "vote": [{}, {"threshold": 0.6}],
    "range": [{"buy_price": 45, "sell_price": 60, "stop_price": 40}],
}


def candles(n: int = 900) -> pd.DataFrame:
    rng = np.random.default_rng(234)
    close = 50 * np.exp(np.cumsum(rng.normal(0.0004, 0.02, n)))
    open_ = np.concatenate([[close[0]], close[:-1]]) * (1 + rng.normal(0, 0.004, n))
    high = np.maximum(open_, close) * (1 + np.abs(rng.normal(0, 0.008, n)))
    low = np.minimum(open_, close) * (1 - np.abs(rng.normal(0, 0.008, n)))
    volume = np.round(rng.lognormal(12, 0.4, n))
    index = pd.to_datetime(START + DAY * np.arange(n), unit="s")
    return pd.DataFrame({"open": open_, "high": high, "low": low, "close": close, "volume": volume}, index=index)


def num(v):
    v = float(v)
    if math.isnan(v):
        return None
    if math.isinf(v):
        return "inf" if v > 0 else "-inf"
    return v


def result(res, df) -> dict:
    pos = {t: i for i, t in enumerate(df.index)}
    return {
        "positions": [num(x) for x in res.positions],
        "returns": [num(x) for x in res.returns],
        "equity": [num(x) for x in res.equity],
        "trades": [{"entry": pos[r.entry], "exit": pos[r.exit], "long": r.side == "long", "return": num(r["return"])}
                   for _, r in res.trades.iterrows()],
        "metrics": {k: num(v) for k, v in res.metrics.items()},
    }


def main():
    df = candles()
    out = {
        "candles": {"time": [START + DAY * i for i in range(len(df))],
                    **{c: [float(x) for x in df[c]] for c in ("open", "high", "low", "close", "volume")}},
        "fee": FEE, "slippage": SLIPPAGE, "capital": CAPITAL,
        "strategies": [],
    }
    for name, sets in CASES.items():
        for params in sets:
            algo = ALGORITHMS.get(name)(**params)
            res = backtest(df, algo, fee=FEE, initial_capital=CAPITAL, slippage=SLIPPAGE)
            out["strategies"].append({"name": name, "params": params, **result(res, df),
                                      "xirr": num(bl.lump_sum_xirr(res, CAPITAL))})
    bh = bl.buy_and_hold(df, fee=FEE, initial_capital=CAPITAL, slippage=SLIPPAGE)
    mi = bl.monthly_investing(df, fee=FEE, initial_capital=CAPITAL, slippage=SLIPPAGE)
    out["buy_hold"] = {**result(bh, df), "xirr": num(bh.metrics["xirr"])}
    out["monthly"] = {**result(mi, df), "xirr": num(mi.metrics["xirr"]), "amount": mi.params["amount"]}
    out["month_starts"] = [bool(x) for x in bl.month_starts(df.index)]
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out) + "\n", encoding="utf-8")
    print(f"wrote {OUT}")


if __name__ == "__main__":
    main()
