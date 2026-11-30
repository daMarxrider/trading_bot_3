# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android chart types (#234), computed by the desktop code.

Run from the repository root with the desktop venv:

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/charttype_goldens.py

It builds three seeded candle series (the second misses some times, the third starts later) and writes Heikin-Ashi,
the ATR brick, Renko with the default and a fixed brick, percent change of all three (reindexed to the first, as
the chart draws it) and the ratio candles of the first two to
``composeApp/src/commonTest/resources/chart/charttypes.json``. Times are epoch milliseconds; NaN is written as null.
"""

from __future__ import annotations

import json
import math
from pathlib import Path

import numpy as np
import pandas as pd

from tradebot.analysis.charttypes import atr_brick, heikin_ashi, percent_change, renko
from tradebot.data.engine import ratio_ohlc

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/chart/charttypes.json"
N = 160
START = 1_704_067_200  # 2024-01-01 00:00 UTC
STEP = 86_400


def candles(seed: int, scale: float) -> pd.DataFrame:
    rng = np.random.default_rng(seed)
    ret = rng.normal(0.0, 0.02, N)
    ret[30:50] = np.abs(ret[30:50]) + 0.004  # a run up: several Renko bricks in a row
    ret[90:110] = -np.abs(ret[90:110]) - 0.004  # and down: reversals
    close = scale * np.exp(np.cumsum(ret))
    open_ = np.concatenate([[close[0]], close[:-1]]) * (1 + rng.normal(0, 0.003, N))
    high = np.maximum(open_, close) * (1 + np.abs(rng.normal(0, 0.006, N)))
    low = np.minimum(open_, close) * (1 - np.abs(rng.normal(0, 0.006, N)))
    volume = rng.uniform(100, 1000, N)
    index = pd.to_datetime((START + STEP * np.arange(N)) * 10**9, utc=True)
    return pd.DataFrame({"open": open_, "high": high, "low": low, "close": close, "volume": volume}, index=index)


def rows(df: pd.DataFrame) -> list[list]:
    ms = df.index.as_unit("ns").asi8 // 10**6
    cols = [df[k].to_numpy(float) for k in ("open", "high", "low", "close")]
    vol = df["volume"].to_numpy(float) if "volume" in df else np.zeros(len(df))
    return [[int(ms[i]), *(clean(c[i]) for c in cols), clean(vol[i])] for i in range(len(df))]


def clean(v: float):
    return None if not math.isfinite(v) else float(v)


def main() -> None:
    a = candles(1, 100.0)
    b = candles(2, 40.0).drop(index=candles(2, 40.0).index[[5, 6, 70]])  # times only a has
    c = candles(3, 0.5).iloc[12:]  # starts later: the shared start is a's 13th candle
    frame = percent_change({"A": a["close"], "B": b["close"], "C": c["close"]}).reindex(a.index)
    out = {
        "a": rows(a),
        "b": rows(b),
        "c": rows(c),
        "heikin_ashi": rows(heikin_ashi(a)),
        "atr_brick": atr_brick(a),
        "renko": rows(renko(a)),
        "renko_brick": 4.0,
        "renko_fixed": rows(renko(a, brick=4.0)),
        "percent": {k: [clean(v) for v in frame[k].to_numpy(float)] for k in frame.columns},
        "ratio": rows(ratio_ohlc(a, b)),
    }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out, separators=(",", ":")) + "\n", encoding="utf-8")
    print(f"wrote {OUT}")


if __name__ == "__main__":
    main()
