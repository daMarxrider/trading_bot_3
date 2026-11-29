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


FITNESS = {
    "sma_cross": [{"fast": 10, "slow": 30}, {"fast": 20, "slow": 50}, {"fast": 95, "slow": 100}],
    "rsi_threshold": [{"period": 14, "lower": 33.0, "upper": 66.0}, {"period": 5, "lower": 20.5, "upper": 80.25}],
    "bollinger_reversion": [{"period": 20, "width": 2.0}, {"period": 7, "width": 1.25}],
}


def fitness_cases(df: pd.DataFrame) -> list[dict]:
    """The optimizer's in-sample fitness (``PopulationOptimizer.evaluate``) per objective for fixed parameter
    sets: 70 % training split, at least 2 trades, -1e9 for a rejected set. Its search is random (NumPy's RNG),
    so the phone checks the search by its properties and the fitness against these values."""
    from tradebot.optimize.genetic import GeneticOptimizer

    out = []
    for objective in ("sharpe", "return", "calmar"):
        for name, sets in FITNESS.items():
            opt = GeneticOptimizer(ALGORITHMS.get(name)(), df, fee=FEE, slippage=SLIPPAGE, objective=objective,
                                   population=4, generations=1, backend="numpy", seed=1)
            values = opt.evaluate(np.array([opt.encode(p) for p in sets]))
            decoded = [opt.decode(opt.encode(p)) for p in sets]
            out.append({"name": name, "objective": objective, "params": decoded,
                        "fitness": [num(v) for v in values]})
    return out


def option_cases(df: pd.DataFrame) -> list[dict]:
    """Direction (#149), sizing (#147), margin (leverage, liquidation, borrow, funding; #149), the earnings blackout
    (#165) and staying flat around events (#167), each on its own and some combined."""
    from tradebot.algorithms.direction import directed
    from tradebot.algorithms.sizing import sized
    from tradebot.backtest.margin import Margin
    from tradebot import economic, fundamentals

    earnings = [df.index[200].date(), df.index[420].date(), df.index[650].date()]
    events = [df.index[100] + pd.Timedelta(hours=14), df.index[500] + pd.Timedelta(hours=8, minutes=30)]
    blackout = fundamentals.blackout_mask(df.index, earnings, 5)
    flat = economic.flat_mask(df.index, [economic.EconEvent(e.tz_localize("UTC").to_pydatetime(), "x") for e in events], 30)
    specs = [
        ("rsi_threshold", {}, "short", None, {}, None, False, False),
        ("rsi_threshold", {}, "long_short", None, {}, None, False, False),
        ("bollinger_reversion", {}, "long_short", None, {}, None, False, False),
        ("ichimoku_cloud", {}, "short", None, {}, None, False, False),
        ("sma_cross", {}, "long", "fixed", {"size.fraction": 0.3}, None, False, False),
        ("sma_cross", {}, "long", "vol", {}, None, False, False),
        ("rsi_threshold", {}, "long", "risk", {"size.risk": 0.02, "size.stop_atr": 1.5}, None, False, False),
        ("macd_cross", {}, "long", "kelly", {"size.window": 60}, None, False, False),
        ("sma_cross", {}, "long", None, {}, {"leverage": 3.0}, False, False),
        ("sma_cross", {}, "long_short", None, {}, {"leverage": 20.0, "maintenance": 0.01}, False, False),
        ("rsi_threshold", {}, "short", None, {}, {"leverage": 1.0, "borrow": 0.05}, False, False),
        ("sma_cross", {}, "long_short", "fixed", {"size.fraction": 0.5}, {"leverage": 2.0, "funding": 0.0002}, False, False),
        ("sma_cross", {"fast": 5, "slow": 15}, "long", None, {}, None, True, False),
        ("sma_cross", {"fast": 5, "slow": 15}, "long_short", None, {}, None, True, True),
    ]
    out = []
    for name, params, direction, sizing, size_params, margin, use_blackout, use_flat in specs:
        algo = sized(directed(ALGORITHMS.get(name)(**params), direction), sizing, **size_params)
        res = backtest(df, algo, fee=FEE, initial_capital=CAPITAL, slippage=SLIPPAGE,
                       margin=Margin(**margin) if margin else None,
                       blackout=blackout if use_blackout else None, flat=flat if use_flat else None)
        out.append({"name": name, "params": params, "direction": direction, "sizing": sizing,
                    "sizing_params": {k.removeprefix("size."): v for k, v in size_params.items()},
                    "margin": margin, "blackout": use_blackout, "flat": use_flat, **result(res, df),
                    "liquidations": None if res.liquidations is None else [bool(x) for x in res.liquidations]})
    masks = {"earnings": [d.isoformat() for d in earnings], "days": 5, "blackout": [bool(x) for x in blackout],
             "events": [int(e.tz_localize("UTC").timestamp() * 1000) for e in events], "hours": 30,
             "flat": [bool(x) for x in flat]}
    return out, masks


def report_cases(df: pd.DataFrame) -> list[dict]:
    """The report's extra numbers (report.py): drawdown, report_stats, regime_table and the trades CSV."""
    from tradebot.algorithms.direction import directed
    from tradebot.backtest import report as rp

    out = []
    for name, direction in (("sma_cross", "long"), ("rsi_threshold", "long_short")):
        res = backtest(df, directed(ALGORITHMS.get(name)(), direction), fee=FEE, initial_capital=CAPITAL, slippage=SLIPPAGE)
        table = rp.regime_table(res, df)
        csv = rp.trades_frame(res).to_csv(index=False)
        out.append({"name": name, "direction": direction, "drawdown": [num(x) for x in rp.drawdown_series(res.equity)],
                    "stats": {k: num(v) for k, v in rp.report_stats(res.equity, res.trades).items()},
                    "regimes": [{"regime": str(k), **{c: num(v) for c, v in row.items()}} for k, row in table.iterrows()],
                    "csv_lines": csv.splitlines()[:3], "csv_rows": len(csv.splitlines())})
    return out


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
    out["fitness"] = fitness_cases(df)
    out["options"], out["masks"] = option_cases(df)
    out["report"] = report_cases(df)
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out) + "\n", encoding="utf-8")
    print(f"wrote {OUT}")


if __name__ == "__main__":
    main()
