# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android basket backtest (#234), from the desktop's ``tradebot.backtest.portfolio``.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/basket_goldens.py

Three seeded daily symbols (one starting later, one with gaps) traded with sma_cross and rsi_threshold under every
allocation, several rebalance rules and slot counts: returns, equity, weights, contributions, trades, metrics.
"""

from __future__ import annotations

import json
import math
from pathlib import Path

import numpy as np
import pandas as pd

from tradebot.algorithms.base import ALGORITHMS
from tradebot.backtest.portfolio import portfolio_backtest

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/backtest/basket.json"


def frame(seed, n, start):
    rng = np.random.default_rng(seed)
    close = 30 * np.exp(np.cumsum(rng.normal(0.0004, 0.02, n)))
    open_ = np.r_[close[0], close[:-1]]
    high = np.maximum(open_, close) * 1.01
    low = np.minimum(open_, close) * 0.99
    idx = pd.to_datetime(start + 86_400 * np.arange(n), unit="s", utc=True)
    return pd.DataFrame({"open": open_, "high": high, "low": low, "close": close, "volume": 1000.0}, index=idx)


def num(v):
    v = float(v)
    return None if math.isnan(v) else ("inf" if v == math.inf else "-inf" if v == -math.inf else v)


def main():
    a = frame(1, 500, 1_577_836_800)
    b = frame(2, 470, 1_577_836_800 + 20 * 86_400)
    c = frame(3, 500, 1_577_836_800).drop(index=frame(3, 500, 1_577_836_800).index[[50, 51, 52, 300]])
    frames = {"A": a, "B": b, "C": c}
    cases = []
    for algo, maxp, alloc, reb in (("sma_cross", None, "equal", "none"), ("sma_cross", 2, "volatility", "month"),
                                   ("rsi_threshold", 1, "signal", "week"), ("sma_cross", 2, "equal", "quarter"),
                                   ("rsi_threshold", None, "volatility", "candle")):
        r = portfolio_backtest(frames, ALGORITHMS.get(algo)(), maxp, alloc, reb, fee=0.001, slippage=0.0005)
        res = r.result
        cases.append({"algo": algo, "max": maxp, "allocation": alloc, "rebalance": reb,
                      "returns": [num(x) for x in res.returns], "weights": [[num(x) for x in row] for row in r.weights.to_numpy()],
                      "contribution": [num(x) for x in r.contribution], "xirr": num(res.metrics["xirr"]),
                      "bench_returns": [num(x) for x in r.benchmark.returns], "bench_xirr": num(r.benchmark.metrics["xirr"]),
                      "trades": [[t.symbol, int(r.weights.index.get_loc(t.entry)), int(r.weights.index.get_loc(t.exit)), num(t["return"])] for _, t in res.trades.iterrows()],
                      "metrics": {k: num(v) for k, v in res.metrics.items()},
                      "time": [int(t.timestamp()) for t in r.weights.index]})
    out = {"frames": {s: {"time": [int(t.timestamp()) for t in f.index], **{k: f[k].tolist() for k in ("open", "high", "low", "close", "volume")}} for s, f in frames.items()},
           "cases": cases}
    OUT.write_text(json.dumps(out) + "\n", encoding="utf-8")
    print(f"wrote {OUT}", [len(c["trades"]) for c in cases])


if __name__ == "__main__":
    main()
