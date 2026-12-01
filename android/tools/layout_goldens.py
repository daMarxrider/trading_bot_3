# SPDX-License-Identifier: GPL-3.0-or-later
"""A layout in the desktop's own format (``tradebot.loadouts.capture``) for the Android layouts
(#284, #286), and the desktop's signal markers on a candle series, so the phone marks the same
candles.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/layout_goldens.py
"""

from __future__ import annotations

import json
from pathlib import Path

import numpy as np
import pandas as pd

from tradebot.algorithms import build_algorithm
from tradebot.indicators import INDICATORS
from tradebot.loadouts import capture

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "android/composeApp/src/commonTest/resources/studies/layouts.json"


def main():
    indicators = [INDICATORS.get("sma")(period=20), INDICATORS.get("rsi")(period=14)]
    algo = build_algorithm("sma_cross").with_params(fast=10, slow=50)
    layout = capture(indicators, algo, True)
    rng = np.random.default_rng(7)
    close = 100 * np.exp(np.cumsum(rng.normal(0, 0.02, 300)))
    idx = pd.date_range("2025-01-01", periods=300, freq="D", tz="UTC")
    df = pd.DataFrame({"open": close, "high": close * 1.01, "low": close * 0.99, "close": close,
                       "volume": np.full(300, 1000.0)}, index=idx)
    pos = algo.run(df).to_numpy()
    change = np.diff(np.r_[0.0, pos])
    out = {"layout": layout, "close": close.tolist(), "positions": pos.tolist(),
           "buys": np.flatnonzero(change > 0).tolist(),
           "sells": np.flatnonzero(change < 0).tolist()}
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out) + "\n", encoding="utf-8")
    print(f"wrote {OUT}: {len(out['buys'])} buys, {len(out['sells'])} sells")


if __name__ == "__main__":
    main()
