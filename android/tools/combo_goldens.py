# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android combos, pool and elliott_wave strategies (#234), from the desktop code.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/combo_goldens.py

Writes ``composeApp/src/commonTest/resources/backtest/combos.json``: seeded daily and hourly candles, then per case
the rules, the parameter space (names, defaults, ranges) and the positions (and intrabar fills) the desktop gets;
the pool's positions and canonical parameters for fixed switches; elliott_wave with its defaults and others.
"""

from __future__ import annotations

import json
import math
from pathlib import Path

import numpy as np
import pandas as pd

from tradebot.algorithms.base import ALGORITHMS
from tradebot.algorithms.combo import Combo, combine, terms
from tradebot.algorithms.pool import PoolEnsemble
from tradebot.core.series import OHLC

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/backtest/combos.json"


def candles(n: int, step: int, seed: int, start: int) -> pd.DataFrame:
    rng = np.random.default_rng(seed)
    close = 50 * np.exp(np.cumsum(rng.normal(0.0003, 0.02, n)))
    open_ = np.concatenate([[close[0]], close[:-1]]) * (1 + rng.normal(0, 0.006, n))
    high = np.maximum(open_, close) * (1 + np.abs(rng.normal(0, 0.01, n)))
    low = np.minimum(open_, close) * (1 - np.abs(rng.normal(0, 0.01, n)))
    volume = np.round(rng.lognormal(12, 0.4, n))
    index = pd.to_datetime(start + step * np.arange(n), unit="s", utc=True)
    return pd.DataFrame({"open": open_, "high": high, "low": low, "close": close, "volume": volume}, index=index)


def clean(x):
    return [None if not math.isfinite(float(v)) else float(v) for v in np.asarray(x, dtype=float)]


def frame(df):
    return {"time": [int(t.timestamp()) for t in df.index], **{c: clean(df[c]) for c in ("open", "high", "low", "close", "volume")}}


DAILY = [
    ("rsi_threshold & close > sma(200)", "rsi_threshold | stop_pct(10)", "close", {}),
    ("macd_cross & rsi(14) < 70", "", "close", {}),
    ("sma(20) > sma(50) * 1.01 & !(rsi(14) > 80)", "sma(20) < sma(50) | trail_pct(8) | max_hold(30)", "close", {}),
    ("vote(rsi_threshold, macd_cross, sma_cross) >= 0.6", "", "close", {}),
    ("weighted(rsi_threshold:0.5, macd_cross:0.3, sma_cross:0.2) > 0.4", "", "close", {}),
    ("rsi & ema(period=100)", "!entry | stop_atr(2) | take_profit(15)", "close", {}),
    ("bbands.below_lower | macd.cross_up", "take_profit(5, 0.5) | take_profit(10) | stop_pct(6)", "close", {}),
    ("close > sma(50) & limit_pct(2)", "close < sma(50) | stop_pct(5)", "close", {}),
    ("close > sma(50) & limit_atr(0.5)", "close < sma(50) | stop_atr(2) | take_profit_atr(4)", "intrabar", {}),
    ("rsi_threshold", "rsi_threshold | stop_pct(5) | take_profit(8)", "intrabar", {}),
    ("macd_cross", "macd_cross | trail_atr(3) | take_profit(6, 0.5) | take_profit(12)", "intrabar", {}),
    ("sma_cross & donchian", "", "close", {"sma_cross.fast": 10, "sma_cross.slow": 40}),
    ("(close + open) / 2 > typical - 1 & stoch(14).k < 30", "stoch(14).k > 80", "close", {}),
    ("elliott & halving(start=0, end=1500)", "", "close", {}),
]
HOURLY = [
    ("close > sma(20, tf=1d) & rsi(14, tf=4h) < 60", "", "close", {}),
    ("macd_cross(tf=4h)", "macd_cross(tf=4h) | stop_pct(3)", "close", {}),
    ("regime(tf=1d).bull & sma(period=50)", "", "close", {}),
]


def case(df, entry, exit, fills, params):
    combo = Combo(entry, exit, fills, **params)
    pos, f = combo.execute(OHLC.from_frame(df), combo.values)
    space = [{"name": k, "default": float(s.default), "low": float(s.low), "high": float(s.high),
              "integer": bool(s.integer), "share": bool(s.share)} for k, s in combo.param_space().items()]
    return {"entry": entry, "exit": exit, "fills": fills, "params": params, "space": space,
            "positions": clean(pos), "adjust": None if f is None else clean(f.adjust),
            "turnover": None if f is None else clean(f.turnover)}


def main():
    daily = candles(900, 86_400, 11, 1_577_836_800)
    hourly = candles(700, 3_600, 12, 1_700_006_400)
    out = {"daily": frame(daily), "hourly": frame(hourly),
           "combos": [case(daily, *c) for c in DAILY] + [dict(case(hourly, *c), hourly=True) for c in HOURLY]}
    errors = []
    for entry, exit in (("stop_pct(5)", ""), ("rsi_threshold", "entry"), ("sma(200).nope > 1", ""), ("close > ", ""),
                        ("vote(rsi_threshold:0.5, macd_cross) >= 0.5", ""), ("elliott.zigzag > close", ""),
                        ("rsi_threshold", "stop_pct(5) | stop_pct(6)"), ("frobnicate", "")):
        try:
            Combo(entry, exit)
            errors.append({"entry": entry, "exit": exit, "error": None})
        except ValueError as e:
            errors.append({"entry": entry, "exit": exit, "error": str(e)})
    out["errors"] = errors
    out["terms"] = [[t, *terms(t)] for t in ("rsi_threshold & close > sma(200) | stop_pct(5)", "vote(a, b, c) >= 0.6",
                                               "weighted(a:0.5, b:0.3) >= 0.6", "(a | b) & !c")]
    out["combine"] = [[items, logic, risk, thr, combine(items, logic, risk, thr)] for items, logic, risk, thr in (
        (["rsi_threshold", "close > sma(200)"], "and", ["stop_pct(5)"], 0.5),
        (["a | b", "c"], "or", [], 0.5), (["a", "b", "c"], "vote", [], 0.6), (["a", "b"], "weighted", ["max_hold(10)"], 0.75))]
    members = ["rsi_threshold", "macd_cross", "sma_cross", "sma", "rsi"]
    pool = PoolEnsemble(members, min_members=2, max_members=3)
    o = OHLC.from_frame(daily)
    pool_cases = []
    for use in ({}, {"use.rsi_threshold": 0, "use.sma": 0}, {"use.macd_cross": 0, "use.rsi_threshold": 0, "use.sma_cross": 0},
                {"use.rsi": 0, "use.sma": 0, "use.macd_cross": 0, "use.sma_cross": 0}):
        p = {**pool.values, **use}
        canon = pool.canonical(p)
        pool_cases.append({"use": use, "canonical": {k: float(v) for k, v in canon.items()},
                           "active": pool.selected(canon), "positions": clean(pool.signals(o, canon)),
                           "complexity": pool.complexity(canon)})
    out["pool"] = {"members": members, "min": 2, "max": 3, "cases": pool_cases}
    ew = ALGORITHMS.get("elliott_wave")
    out["elliott_wave"] = [{"params": p, "positions": clean(ew(**p).signals(o, ew(**p).values))}
                           for p in ({}, {"swing_atr": 2.0, "min_score": 0.0}, {"swing_atr": 2.5, "trade_wave5": 0})]
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out) + "\n", encoding="utf-8")
    print(f"wrote {OUT}")
    for c in out["combos"]:
        print(sum(1 for v in c["positions"] if v), c["entry"][:50], "|", c["exit"][:40])
    print([e["error"] for e in errors])
    print([(c["active"], sum(1 for v in c["positions"] if v)) for c in pool_cases])
    print([sum(1 for v in e["positions"] if v) for e in out["elliott_wave"]])


if __name__ == "__main__":
    main()
