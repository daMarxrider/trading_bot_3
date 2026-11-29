# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Kotlin indicator library (#234), computed by the desktop code.

Run from the repository root with the desktop venv:

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/indicator_goldens.py

It builds a fixed OHLC fixture (seeded, so every run writes the same file), computes every ported indicator on it
with its default parameters and a few others, plus the pairs numbers (rolling and Kalman z-score, half-life, the
Feynman-Kac chance that the gap closes), and writes them with the indicators' metadata (parameters, ranges,
outputs) to ``composeApp/src/commonTest/resources/indicators/golden.json``. The Kotlin tests read that file.
NaN is written as null.
"""

from __future__ import annotations

import json
import math
from pathlib import Path

import numpy as np
import pandas as pd

from tradebot.analysis import pairs as pa
from tradebot.analysis import reversion as rv
from tradebot.core.registry import resolve_params
from tradebot.core.series import OHLC
from tradebot.indicators import INDICATORS

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/indicators/golden.json"

#: indicators the Kotlin library ports, each with the parameter sets to check besides the defaults
PORTED: dict[str, list[dict]] = {
    "sma": [{"period": 5}],
    "ema": [{"period": 9}],
    "rsi": [{"period": 5}],
    "macd": [{"fast": 5, "slow": 13, "signal": 4}],
    "bbands": [{"period": 10, "width": 1.5}],
    "ma_cross": [{"fast": 5, "slow": 12, "ema": 1}],
    "atr": [{"period": 5}],
    "stoch": [{"period": 5, "smooth": 1}],
    "ssw": [{"period": 5, "first_drop": 60, "ath": 80, "lower": 30}],
    "donchian": [{"period": 7}],
    "ichimoku": [{"conversion": 5, "base": 12, "span_b": 30}],
    "halving": [],
    "volume": [{"period": 5, "spike": 1.5}],
    "obv": [{"period": 5}],
    "vwap": [{"anchor": 1}, {"anchor": 2}, {"anchor": 3}],
    "mfi": [{"period": 5}],
    "volume_ratio": [{"period": 5, "spike": 1.3}],
    "adx": [{"period": 5}],
    "supertrend": [{"period": 5, "mult": 1.5}],
    "psar": [{"step": 0.05, "max_af": 0.3}],
    "keltner": [{"period": 8, "mult": 1.0, "atr_period": 14}],
    "cci": [{"period": 7}],
    "williams_r": [{"period": 5}],
    "roc": [{"period": 3}],
    "momentum": [{"period": 3}],
    "pivots": [{"anchor": 1}, {"anchor": 2}, {"anchor": 3}],
    "volume_profile": [{"period": 20, "bins": 8, "value_area": 0.5}],
    "avwap": [{"anchor": 20240401}, {"anchor": 20240230}, {"anchor": 5}],
    "regime": [{"period": 10, "threshold": 1.0, "vol_period": 5}],
    "candles": [{"doji_ratio": 0.2, "trend": 2, "long_ratio": 0.4}],
    "chart_patterns": [{"strength": 2, "tolerance": 0.05, "depth": 0.01}, {"strength": 3}],
    "support_resistance": [{"strength": 2, "zone": 0.02, "min_touches": 1, "lookback": 60, "proximity": 0.02}],
    "volume_levels": [{"lookback": 50, "bins": 12, "node_mult": 1.2, "zone": 0.01}],
    "elliott": [{"atr_period": 7, "swing_atr": 1.5, "min_score": 0.0}, {"swing_atr": 2.0}],
    "funding": [{"smooth": 5}],
    "open_interest": [{"smooth": 3}],
    "oi_change": [{"period": 6}],
    "fear_greed": [{"smooth": 4}],
    "mvrv": [{"smooth": 2}],
    "active_addresses": [{"smooth": 3}],
    "news_sentiment": [{"smooth": 6}],
    "exchange_netflow": [{"smooth": 2}],
}

N = 300
START = 1_710_028_800  # 2024-03-10 00:00 UTC; 4-hour candles reach past the 2024-04-20 halving
STEP = 4 * 3600


def fixture() -> dict[str, np.ndarray]:
    rng = np.random.default_rng(234)
    ret = rng.normal(0.0, 0.012, N)
    ret[40:60] = np.abs(ret[40:60]) + 0.002  # a steady rise: RSI without losses, ADX trend
    ret[150:170] = -np.abs(ret[150:170]) - 0.002  # a steady fall
    close = 100 * np.exp(np.cumsum(ret))
    open_ = np.concatenate([[close[0] * 0.998], close[:-1]]) * (1 + rng.normal(0, 0.002, N))
    top, bot = np.maximum(open_, close), np.minimum(open_, close)
    high = top * (1 + np.abs(rng.normal(0, 0.004, N)))
    low = bot * (1 - np.abs(rng.normal(0, 0.004, N)))
    volume = np.round(rng.lognormal(10, 0.5, N))
    # flat candles (open = high = low = close, no change): zero ranges, zero deltas
    for i in range(100, 104):
        open_[i] = high[i] = low[i] = close[i] = close[99]
    # a doji, a hammer and an engulfing candle so the candle patterns have something to find
    open_[200], close[200] = close[199], close[199] * 1.0001
    high[200], low[200] = close[199] * 1.006, close[199] * 0.994
    time = START + STEP * np.arange(N, dtype=float)
    # the partner leg of a pair: cointegrated with the close (beta 0.8 on the logs, a mean-reverting gap)
    gap = np.zeros(N)
    for t in range(1, N):
        gap[t] = 0.9 * gap[t - 1] + rng.normal(0, 0.01)
    other = np.exp(0.5 + 0.8 * np.log(close) + gap)
    other[120] = np.nan  # a candle the other leg lacks: the pairs code drops it
    # market data columns (#166), as the chart lines them up: gaps where a source has no value yet or any more
    market = {
        "funding_rate": rng.normal(0.0001, 0.0002, N),
        "open_interest": 1e9 * np.exp(np.cumsum(rng.normal(0, 0.01, N))),
        "fear_greed": np.clip(np.round(50 + np.cumsum(rng.normal(0, 3, N))), 0, 100),
        "mvrv": 1.5 + np.cumsum(rng.normal(0, 0.02, N)),
        "active_addresses": np.round(rng.normal(9e5, 5e4, N)),
        "exchange_netflow": rng.normal(0, 5e7, N),
        "news_sentiment": np.clip(rng.normal(0, 0.3, N), -1, 1),
    }
    for k, v in market.items():
        v[:7] = np.nan  # before the source's first value
        v[150:153] = np.nan  # a gap
    return {"open": open_, "high": high, "low": low, "close": close, "volume": volume, "time": time, "other": other,
            "market": market}


def clean(x) -> list:
    return [None if not math.isfinite(v) else float(v) for v in np.asarray(x, dtype=float)]


def run(cls, o: OHLC, given: dict) -> dict:
    values = resolve_params(cls.params, given)
    out = cls.compute(o, **values)
    missing = set(cls.outputs) - set(out)
    if missing:
        raise RuntimeError(f"{cls.name}: outputs {sorted(missing)} missing")
    return {"params": values, "outputs": {k: clean(out[k]) for k in cls.outputs}}


def meta(cls) -> dict:
    return {
        "description": cls.description,
        "category": cls.category,
        "overlay": cls.overlay,
        "outputs": list(cls.outputs),
        "levels": list(cls.levels),
        "alerts": list(cls.alerts),
        "hidden": list(cls.hidden),
        "uses_volume": cls.uses_volume,
        "params": [{"name": k, "default": p.default, "low": p.low, "high": p.high, "integer": p.integer,
                    "share": p.share} for k, p in cls.params.items()],
    }


def pairs_cases(f: dict) -> list[dict]:
    a = pd.Series(f["close"], index=pd.to_datetime(f["time"], unit="s"))
    b = pd.Series(f["other"], index=a.index)
    cases = []
    for method, window in (("rolling", 60), ("rolling", 20), ("kalman", 60)):
        roll = pa.kalman_pair(a, b) if method == "kalman" else pa.rolling_pair(a, b, window)
        for horizon, exit, stop in ((30, 0.5, 4.0), (5, 0.0, 2.0)):
            rev = rv.reversion(roll.zscore, horizon, exit, stop, 2 * window)
            cases.append({
                "method": method, "window": window, "horizon": horizon, "exit": exit, "stop": stop,
                # aligned to the input candles, NaN where a leg is missing (as the desktop's pairs page reindexes)
                "beta": clean(roll.beta.reindex(a.index)), "correlation": clean(roll.correlation.reindex(a.index)),
                "zscore": clean(roll.zscore.reindex(a.index)),
                "probability": clean(rev["probability"].reindex(a.index)),
                "half_life": clean(rev["half_life"].reindex(a.index)),
            })
    st = pa.pair_stats(a, b)
    stats = {"bars": st.bars, "correlation": st.correlation, "beta": st.beta, "zscore": st.zscore,
             "half_life": st.half_life, "spread_mean": st.spread_mean, "spread_std": st.spread_std}
    # single probabilities, including the edges (inside the exit band, beyond the stop, no reversion)
    z = np.array([0.3, 0.6, 1.0, 2.0, 2.5, 3.9, 4.0, 5.0, -2.0, 2.0, 2.0, np.nan])
    kappa = np.array([0.1, 0.1, 0.05, 0.02, 1.0, 0.3, 0.1, 0.1, 0.02, 0.0, 10.0, 0.1])
    probs = {"z": clean(z), "kappa": clean(kappa), "horizon": 30, "exit": 0.5, "stop": 4.0,
             "probability": clean(rv.probability(z, kappa, 30, 0.5, 4.0))}
    return {"a": clean(f["close"]), "b": clean(f["other"]), "cases": cases, "stats": stats, "probabilities": probs,
            "cointegration": cointegration_cases(a, b), "search": search_cases()}


def search_cases() -> dict:
    """The pairs list's search (``find_pairs``) over a small seeded universe: two cointegrated pairs, a strongly
    correlated pair that drifts apart, and unrelated walks; with each correction, and FDR / Bonferroni on their
    own."""
    rng = np.random.default_rng(4242)
    n = 800
    common = np.cumsum(rng.normal(0, 0.012, n))
    other = np.cumsum(rng.normal(0, 0.012, n))

    def ou(theta: float, sigma: float) -> np.ndarray:
        x = np.zeros(n)
        for t in range(1, n):
            x[t] = x[t - 1] * (1 - theta) + rng.normal(0, sigma)
        return x

    logs = {
        "KO": 4.0 + common,
        "PEP": 4.2 + 0.9 * common + ou(0.12, 0.004),
        "V": 5.0 + other,
        "MA": 5.3 + 1.1 * other + ou(0.08, 0.005),
        "DRIFT": 4.0 + common + np.cumsum(rng.normal(0.002, 0.006, n)),
        "WALK1": 3.0 + np.cumsum(rng.normal(0, 0.015, n)),
        "WALK2": 3.5 + np.cumsum(rng.normal(0, 0.015, n)),
    }
    index = pd.to_datetime(1_640_995_200 + 86_400 * np.arange(n), unit="s")
    closes = {k: pd.Series(np.exp(v), index=index) for k, v in logs.items()}
    closes["PEP"].iloc[50] = np.nan  # a candle one symbol lacks: the search drops it for everyone
    runs = []
    for correction, min_corr in (("fdr", 0.7), ("bonferroni", 0.7), ("none", 0.0)):
        sc = pa.find_pairs(closes, min_correlation=min_corr, correction=correction, backend="numpy")
        runs.append({
            "correction": correction, "min_correlation": min_corr, "tested": sc.tested, "skipped": sc.skipped,
            "passed_train": sc.passed_train, "expected_by_chance": sc.expected_by_chance,
            "found": [{"a": c.a, "b": c.b, "correlation": c.correlation, "train_stat": c.train.stat,
                       "test_stat": c.test.stat, "beta": c.beta, "half_life": c.half_life, "zscore": c.zscore}
                      for c in sc.found],
        })
    pv = [0.001, 0.04, 0.03, 0.2, 0.011, 0.5, 0.012]
    return {"closes": {k: clean(v.to_numpy()) for k, v in closes.items()}, "runs": runs,
            "significant": {"p": pv, **{c: pa.significant(pv, c, 0.05) for c in ("fdr", "bonferroni", "none")}}}


def cointegration_cases(a: pd.Series, b: pd.Series) -> dict:
    """The Engle-Granger test of the pairs list: the fixture pair both ways, a leg against a random walk it has
    nothing to do with, a short history (fewest lags), and the p-value interpolation on its own."""
    walk = pd.Series(100 * np.exp(np.cumsum(np.random.default_rng(235).normal(0, 0.012, len(a)))), index=a.index)
    tests = []
    for name, x, y in (("a~b", a, b), ("b~a", b, a), ("a~walk", a, walk), ("short", a.iloc[:40], b.iloc[:40])):
        co = pa.cointegration(x, y)
        tests.append({"name": name, "a": clean(x), "b": clean(y), "stat": co.stat, "beta": co.beta, "p": co.p,
                      "level": co.level})
    stats = np.array([-6.0, -3.95, -3.9, -3.6, -3.34, -3.2, -3.04, -3.0, -1.0, np.nan])
    return {"tests": tests, "p_value": {"stat": clean(stats), "p": [pa.p_value(float(s)) for s in stats]},
            "lags": {str(n): pa._lags(n) for n in (30, 40, 60, 100, 299, 750, 1250)}}


def main():
    f = fixture()
    full = OHLC(f["open"], f["high"], f["low"], f["close"], time=f["time"], volume=f["volume"], extra=f["market"])
    bare = OHLC(f["open"], f["high"], f["low"], f["close"])  # no timestamps, no volume
    indicators = {}
    for name, extra in PORTED.items():
        cls = INDICATORS.get(name)
        indicators[name] = {
            "meta": meta(cls),
            "cases": [run(cls, full, given) for given in ({}, *extra)],
            "bare": run(cls, bare, {}),
        }
    data = {
        "fixture": {**{k: clean(f[k]) for k in ("open", "high", "low", "close", "volume", "time")},
                    "market": {k: clean(v) for k, v in f["market"].items()}},
        "indicators": indicators,
        "skipped": sorted(set(INDICATORS.names()) - set(PORTED)),
        "pairs": pairs_cases(f),
    }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(data, separators=(",", ":")) + "\n", encoding="utf-8")
    print(f"wrote {OUT} ({OUT.stat().st_size // 1024} KiB): {len(PORTED)} indicators, skipped {data['skipped']}")


if __name__ == "__main__":
    main()
