#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The study behind ``RESEARCH.md``: every research strategy on a fixed set of markets.

Nothing is fitted: parameters come from the sources or are common variants of them. The markets, costs, periods and the judgement below were written down before the first run:

* each group (equity indices, other assets, crypto) is one equally weighted portfolio of single-market backtests;
* costs per side: 5 bp for ETFs, 15 bp for crypto; idle cash earns nothing; prices include dividends;
* judged by the alpha against buying and holding the same group: does the strategy beat simply holding *less* of it?
  one-sided Newey-West t-test, then Holm's correction over all strategy × group tests;
* "since" is the year after the source was published, the only part its authors could not have seen.

    PYTHONPATH=src python scripts/strategy_study.py --cache DIR [--out results.csv]
    PYTHONPATH=src python scripts/strategy_study.py --cache DIR --checks

``--checks`` was added after seeing the first results: it tries to break the strategies that looked good (fills at the
next open, other costs, neighbouring parameters, each market alone).
"""

from __future__ import annotations

import argparse
import os
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path
from statistics import NormalDist

import numpy as np
import pandas as pd

from tradebot.algorithms.base import BaseAlgorithm
from tradebot.algorithms.builtin import build_algorithm
from tradebot.backtest.engine import simulate
from tradebot.backtest.metrics import max_drawdown
from tradebot.core import ops
from tradebot.core.registry import IntParam, Param
from tradebot.indicators.more import _np
from tradebot.indicators.research import TrendTStat

GROUPS = {
    "equity": ["SPY", "QQQ", "IWM", "EFA", "EEM", "EWJ", "EWG", "EWU", "EWA", "FXI"],
    "other": ["GLD", "SLV", "TLT", "IEF", "DBC", "USO", "UUP"],
    "crypto": ["BTC-USD", "ETH-USD", "LTC-USD", "XRP-USD", "BNB-USD", "ADA-USD", "SOL-USD"],
}
PPY = {"equity": 252.0, "other": 252.0, "crypto": 365.0}
COST = {"equity": 0.0005, "other": 0.0005, "crypto": 0.0015}
#: strategy -> (parameters, first year after publication)
NEW = {
    "ibs_reversion": ({}, 2014),
    "ibs_overlay": ({"lower": 0.8, "upper": 0.8}, 2027),
    "trend_significance": ({}, 2016),
    "momentum_horizons": ({}, 2015),
    "donchian_ensemble": ({}, 2026),
    "turn_of_month": ({}, 2009),
    "timed_trend": ({}, 2027),
}
#: strategies the app already had, for comparison (not part of the tests)
OLD = {"sma_cross": ({}, 0), "macd_cross": ({}, 0), "rsi_threshold": ({}, 0), "bollinger_reversion": ({}, 0)}
ALIAS = {"ibs_overlay": "ibs_reversion"}


# -- tested, but not good enough to be in the app (they register themselves for this script only) ---------------
class TrendSignificance(BaseAlgorithm):
    name = "trend_significance"
    description = "Long while a line through the log price rises with a t-statistic above `threshold`"
    params = {
        "period": IntParam(252, 20, 500, "Candles the trend line is fitted through (252 = a year of trading days)."),
        "threshold": Param(2.0, 0.5, 20.0, "How clear the uptrend must be. Higher waits for steadier trends and stays "
                                           "out more."),
    }

    def signals(self, o, p):
        t = TrendTStat.compute(o, period=p["period"], threshold=2.0)["tstat"]
        return ops.where(t > p["threshold"], 1.0, 0.0)

    def short_signals(self, o, p, long):  # the mirror: a clear downtrend, flat without a clear trend
        t = TrendTStat.compute(o, period=p["period"], threshold=2.0)["tstat"]
        return ops.where(t < -p["threshold"], 1.0, 0.0)

    def chart_indicators(self):
        return [TrendTStat(period=self.values["period"])]


class MomentumHorizons(BaseAlgorithm):
    name = "momentum_horizons"
    description = "A third of the position for each of three horizons over which the price has risen"
    params = {
        "fast": IntParam(21, 2, 60, "Candles in the short horizon (21 = a month of trading days)."),
        "mid": IntParam(63, 20, 150, "Candles in the middle horizon (63 = three months)."),
        "slow": IntParam(252, 100, 500, "Candles in the long horizon (252 = a year)."),
    }

    def signals(self, o, p):
        up = [ops.where(o.close > ops.shift(o.close, p[k]), 1.0, 0.0) for k in ("fast", "mid", "slow")]
        return (up[0] + up[1] + up[2]) / 3.0


class TurnOfMonth(BaseAlgorithm):
    name = "turn_of_month"
    description = "Long only around the end of the month: the last trading day and the first three of the next month"
    params = {
        "before": IntParam(1, 0, 10, "How many of the month's last trading days to be invested for."),
        "after": IntParam(3, 0, 10, "How many of the next month's first trading days to be invested for."),
    }

    def signals(self, o, p):
        if o.time is None:
            return o.close * 0.0
        time = _np(o.time).astype("int64")
        if time.shape[-1] > 1 and np.median(np.diff(time)) >= 86400:
            time = time + 43200  # a daily candle opens at local midnight: the day before in UTC for Frankfurt or Tokyo
        day = time.astype("datetime64[s]").astype("datetime64[D]")
        month = day.astype("datetime64[M]")
        # weekdays, without exchange holidays: the calendar is known in advance, so this looks at no later candle
        done = np.busday_count(month.astype("datetime64[D]"), day + 1)
        left = np.busday_count(day + 1, (month + 1).astype("datetime64[D]"))
        # the position earns the next trading day's return, so that is the day that must lie in the window
        hold = ((left >= 1) & (left <= p["before"])) | ((left == 0) & (p["after"] > 0)) | (done < p["after"])
        return ops.asarray(hold.astype(float), o.close)


def load(symbol: str, cache: Path) -> pd.DataFrame:
    path = cache / f"{symbol}.csv"
    if not path.is_file():
        import yfinance as yf

        raw = yf.Ticker(symbol).history(period="max", interval="1d", auto_adjust=True, actions=False)
        raw = raw.rename(columns=str.lower)[["open", "high", "low", "close", "volume"]]
        raw.index = pd.DatetimeIndex(raw.index.date, name="date")
        raw.to_csv(path)
    df = pd.read_csv(path, index_col=0, parse_dates=True).dropna()
    return df[(df[["open", "high", "low", "close"]] > 0).all(axis=1)].iloc[:-1]  # without the unfinished day


def alpha(strategy: np.ndarray, market: np.ndarray, ppy: float, lags: int = 10) -> tuple[float, float, float]:
    """``(annual alpha, Newey-West t-statistic, beta)`` of the daily returns against the market's."""
    x = np.column_stack([np.ones_like(market), market])
    inv = np.linalg.inv(x.T @ x)
    b = inv @ x.T @ strategy
    u = x * (strategy - x @ b)[:, None]
    s = u.T @ u
    for k in range(1, lags + 1):
        g = u[k:].T @ u[:-k]
        s += (1 - k / (lags + 1)) * (g + g.T)
    return float(b[0] * ppy), float(b[0] / np.sqrt((inv @ s @ inv)[0, 0])), float(b[1])


def stats(r: pd.Series, hold: pd.Series, ppy: float) -> dict:
    a, t, beta = alpha(r.to_numpy(), hold.to_numpy(), ppy)
    equity = np.cumprod(1 + r.to_numpy())
    return {"cagr": equity[-1] ** (ppy / len(r)) - 1, "vol": r.std() * ppy ** 0.5,
            "sharpe": r.mean() / r.std() * ppy ** 0.5, "max_dd": max_drawdown(equity),
            "alpha": a, "t": t, "beta": beta, "days": len(r)}


def run(algo: BaseAlgorithm, df: pd.DataFrame, cost: float) -> tuple[pd.Series, pd.Series]:
    pos = algo.run(df)
    ret = simulate(df["close"].to_numpy(), pos.to_numpy(), fee=cost)
    return pd.Series(ret, index=df.index).iloc[1:], pos


def holm(p: pd.Series) -> pd.Series:
    order = p.sort_values()
    adjusted = (order * np.arange(len(order), 0, -1)).cummax().clip(upper=1.0)
    return adjusted.reindex(p.index)


def study(group: str, cache: Path, cost_factor: float) -> list[dict]:
    """The rows of one group's table."""
    frames = {s: load(s, cache) for s in GROUPS[group]}
    ppy, cost = PPY[group], COST[group] * cost_factor
    ready, start = common_days(frames)
    hold = pd.DataFrame({s: df["close"].pct_change()[ready[s]:] for s, df in frames.items()}).mean(axis=1)[start:]
    rows = [{"group": group, "strategy": "buy & hold", "period": "all", **stats(hold, hold, ppy), "t": np.nan}]
    for name, (params, since) in {**NEW, **OLD}.items():
        algo = build_algorithm(ALIAS.get(name, name), params)
        rets, turnover, exposure = {}, [], []
        for s, df in frames.items():
            r, pos = run(algo, df, cost)
            rets[s] = r[ready[s]:]
            turnover.append(pos[ready[s]:].diff().abs().mean() * ppy)
            exposure.append(pos[ready[s]:].mean())
        r = pd.DataFrame(rets).mean(axis=1)[start:]
        common = {"group": group, "strategy": name, "new": name in NEW, "turnover": np.mean(turnover),
                  "exposure": np.mean(exposure)}
        rows.append({**common, "period": "all", **stats(r, hold, ppy)})
        late = r[f"{since}-01-01":] if since else r[:0]
        if 200 <= len(late) < len(r):
            rows.append({**common, "period": f"since {since}", **stats(late, hold[late.index], ppy)})
        last = slice(-int(5 * ppy), None)
        rows.append({**common, "period": "last 5y", **stats(r.iloc[last], hold.iloc[last], ppy)})
    return rows


def common_days(frames: dict[str, pd.DataFrame]) -> tuple[dict, pd.Timestamp]:
    """Each market's first day after the longest warm-up (360 candles), and the day from which at least three
    markets have it. Every strategy and the benchmark cover exactly the same days."""
    ready = {s: df.index[360] for s, df in frames.items()}
    return ready, sorted(ready.values())[2]


#: the checks: (label, group, strategy, parameters, fill, cost per side or None for the group's, first year
#: [, year it ends before]); the group may leave out one market ("equity -FXI") or be a single market
CHECKS = [
    ("ibs, before 2014", "equity", "ibs_reversion", {}, "close", None, 0, 2014),
    ("ibs, since 2014 without FXI", "equity -FXI", "ibs_reversion", {}, "close", None, 2014),
    ("ibs_overlay, before 2014", "equity", "ibs_reversion", {"lower": 0.8, "upper": 0.8}, "close", None, 0, 2014),
    ("ibs_overlay, since 2014", "equity", "ibs_reversion", {"lower": 0.8, "upper": 0.8}, "close", None, 2014),
    ("ibs_overlay, since 2014, 0 bp", "equity", "ibs_reversion", {"lower": 0.8, "upper": 0.8}, "close", 0.0, 2014),
    ("timed_trend, before 2014", "equity", "timed_trend", {}, "close", None, 0, 2014),
    ("timed_trend, since 2014", "equity", "timed_trend", {}, "close", None, 2014),
    *((f"ibs, {fill} fill, {bp} bp", "equity", "ibs_reversion", {}, fill, bp / 1e4, 2014)
      for fill in ("close", "next open") for bp in (0, 5, 10, 20)),
    *((f"ibs, lower {lo}, upper {up}", "equity", "ibs_reversion", {"lower": lo, "upper": up}, "close", None, 2014)
      for lo in (0.1, 0.2, 0.3) for up in (0.5, 0.7, 0.8, 0.9)),
    *((f"ibs, {s} alone", s, "ibs_reversion", {}, "close", None, 2014) for s in GROUPS["equity"]),
    *((f"{g}: {n}, {fill} fill", g, n, {}, fill, None, 0)
      for g in GROUPS for n in ("timed_trend", "donchian_ensemble") for fill in ("close", "next open")),
    *((f"{g}: timed_trend, split {x}", g, "timed_trend", {"split": x}, "close", None, 0)
      for g in GROUPS for x in (0.3, 0.7)),
    *((f"{g}: donchian_ensemble, scale {x}%", g, "donchian_ensemble", {"scale": x}, "close", None, 0)
      for g in GROUPS for x in (50, 200)),
]


def check(cache: Path, label, where, name, params, fill, cost, since, until=2100) -> dict:
    """One line of ``--checks``. A next-open fill earns the open-to-open return after the candle of the signal."""
    where, _, without = where.partition(" -")
    group = where if where in GROUPS else "equity"
    frames = {s: load(s, cache) for s in (GROUPS[group] if where in GROUPS else [where]) if s != without}
    ready = {s: df.index[360] for s, df in frames.items()}
    start = common_days(frames)[1] if len(frames) > 2 else ready[where]
    rets, hold = {}, {}
    for s, df in frames.items():
        price = df["close"] if fill == "close" else df["open"].shift(-1).ffill()
        pos = build_algorithm(name, params).run(df)
        r = simulate(price.to_numpy(), pos.to_numpy(), fee=COST[group] if cost is None else cost)
        rets[s] = pd.Series(r, index=df.index)[ready[s]:]
        hold[s] = price.pct_change()[ready[s]:]
    days = slice(max(start, pd.Timestamp(f"{since or 1900}-01-01")), pd.Timestamp(f"{until - 1}-12-31"))
    r, h = (pd.DataFrame(x).mean(axis=1)[days] for x in (rets, hold))
    return {"check": label, "from": r.index[0].date(), **stats(r, h, PPY[group])}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--cache", type=Path, required=True, help="folder for the downloaded prices")
    parser.add_argument("--out", type=Path, help="write the full table as CSV")
    parser.add_argument("--cost-factor", type=float, default=1.0, help="multiply all costs (2 = twice as expensive)")
    parser.add_argument("--checks", action="store_true", help="the robustness checks instead of the study")
    args = parser.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    for symbol in (s for symbols in GROUPS.values() for s in symbols):
        load(symbol, args.cache)  # one download at a time, before the workers start

    pd.set_option("display.width", 220)
    with ProcessPoolExecutor(max_workers=min(4, os.process_cpu_count() or 1)) as pool:
        if args.checks:
            table = pd.DataFrame([f.result() for f in [pool.submit(check, args.cache, *c) for c in CHECKS]])
            shown = ["check", "from", "days", "cagr", "sharpe", "max_dd", "alpha", "t"]
        else:
            parts = pool.map(study, GROUPS, [args.cache] * 3, [args.cost_factor] * 3)
            table = pd.DataFrame([row for part in parts for row in part])
            tested = (table["period"] == "all") & (table["new"] == True)  # noqa: E712
            p = table.loc[tested, "t"].map(lambda t: 1 - NormalDist().cdf(t))
            table.loc[tested, "p_holm"] = holm(p)
            shown = ["group", "strategy", "period", "days", "cagr", "vol", "sharpe", "max_dd", "exposure", "turnover",
                     "beta", "alpha", "t", "p_holm"]
    if args.out:
        table.to_csv(args.out, index=False)
    print(table[shown].round(3).to_string(index=False))


if __name__ == "__main__":
    main()
