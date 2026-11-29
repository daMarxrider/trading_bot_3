# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android screener (#234), computed by the desktop screener.

Run from the repository root with the desktop venv:

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/screener_goldens.py

It builds a few seeded daily-candle fixtures (so every run writes the same file), computes the desktop's screener
row for each (``tradebot.screener.screen_row``) and runs the desktop presets and some extra filter lists over them
(``run_screen``, no market cap, no fundamentals). It writes the candles, the rows and the matching symbols to
``composeApp/src/commonTest/resources/screener/golden.json``; the Kotlin tests read that file. NaN is written as null.
"""

from __future__ import annotations

import json
import math
from pathlib import Path

import numpy as np
import pandas as pd

from tradebot.screener import run_screen, screen_row

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/screener/golden.json"
START = 1_640_995_200  # 2022-01-01 00:00 UTC
DAY = 86_400

#: the desktop presets the phone ports (ScreenerView.PRESETS without market cap and fundamentals)
PRESETS = {
    "Oversold (RSI < 30)": "rsi < 30",
    "Overbought (RSI > 70)": "rsi > 70",
    "Uptrend (close > SMA50 > SMA200)": "close > sma50; sma50 > sma200",
    "Golden zone pullback": "close > sma200; rsi < 45",
    "Momentum leaders (+10% 1M)": "change_1m > 0.10",
    "High volatility (ATR > 4%)": "atr_pct > 0.04",
    "Unusual volume (> 2× average)": "volume_ratio > 2",
}

#: more filter lists: NaN columns (short history, no volume), != and <=, column against column
EXTRA = [
    "change_1y > 0",
    "change_1y != 0.5",
    "avg_volume >= 0",
    "rsi <= 50; close < sma50",
    "atr_pct < 0.03; change_1d > -0.01",
    "sma50 == sma50",
]


def fixture(seed: int, n: int, drift: float, vol: float, volume: bool = True, spike: bool = False) -> pd.DataFrame:
    rng = np.random.default_rng(seed)
    close = 50 * np.exp(np.cumsum(rng.normal(drift, vol, n)))
    open_ = np.concatenate([[close[0]], close[:-1]]) * (1 + rng.normal(0, vol / 5, n))
    high = np.maximum(open_, close) * (1 + np.abs(rng.normal(0, vol / 3, n)))
    low = np.minimum(open_, close) * (1 - np.abs(rng.normal(0, vol / 3, n)))
    v = np.round(rng.lognormal(12, 0.4, n)) if volume else np.zeros(n)
    if spike:
        v[-1] *= 4
    index = pd.to_datetime(START + DAY * np.arange(n), unit="s")
    return pd.DataFrame({"open": open_, "high": high, "low": low, "close": close, "volume": v}, index=index)


FIXTURES = {
    "UPTREND": fixture(1, 400, 0.004, 0.012),
    "DOWNTREND": fixture(2, 400, -0.004, 0.015),
    "WILD/USDT": fixture(3, 320, 0.001, 0.05, spike=True),
    "SHORT": fixture(4, 120, 0.002, 0.02),  # no SMA 200, no 1-year change
    "^NOVOL": fixture(5, 300, 0.0, 0.01, volume=False),  # an index: volume all 0, so NaN
    "FLAT": fixture(6, 260, 0.0, 0.008),
}


def clean(v) -> float | None:
    v = float(v)
    return v if math.isfinite(v) else None


def main():
    def fetch(symbol):
        return FIXTURES[symbol]

    def screen(filters: str) -> list[str]:
        table = run_screen(list(FIXTURES), fetch, [f.strip() for f in filters.split(";")], market_cap=lambda s: None,
                           fundamentals=False, workers=1)
        return list(table["symbol"])

    out = {
        "candles": {s: {"time": [START + DAY * i for i in range(len(df))],
                        **{c: [float(x) for x in df[c]] for c in ("open", "high", "low", "close", "volume")}}
                    for s, df in FIXTURES.items()},
        "rows": {s: {k: clean(v) for k, v in screen_row(s, df).items() if k not in ("symbol", "market_cap")}
                 for s, df in FIXTURES.items()},
        "presets": [{"name": name, "filters": f, "matches": screen(f)} for name, f in PRESETS.items()],
        "filters": [{"filters": f, "matches": screen(f)} for f in EXTRA],
    }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out, indent=1) + "\n", encoding="utf-8")
    print(f"wrote {OUT}")


if __name__ == "__main__":
    main()
