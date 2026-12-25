# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Canonical timeframe names and OHLC resampling."""

from __future__ import annotations

import pandas as pd

TIMEFRAMES: dict[str, pd.Timedelta] = {
    "1m": pd.Timedelta(minutes=1),
    "5m": pd.Timedelta(minutes=5),
    "15m": pd.Timedelta(minutes=15),
    "30m": pd.Timedelta(minutes=30),
    "1h": pd.Timedelta(hours=1),
    "2h": pd.Timedelta(hours=2),
    "4h": pd.Timedelta(hours=4),
    "1d": pd.Timedelta(days=1),
    "1w": pd.Timedelta(weeks=1),
    "1mo": pd.Timedelta(days=31),  # the longest month: gap checks must never mistake a month for a hole
}


def month_start(ts: pd.Timestamp) -> pd.Timestamp:
    """The first instant of ``ts``'s calendar month, in its timezone."""
    return ts.normalize().replace(day=1)


def to_timedelta(timeframe: str) -> pd.Timedelta:
    try:
        return TIMEFRAMES[timeframe]
    except KeyError:
        raise ValueError(f"unknown timeframe {timeframe!r}; use one of {', '.join(TIMEFRAMES)}") from None


def candle_start(ts_ms: float, timeframe: str) -> int:
    """Start (ms since the epoch) of the ``timeframe`` candle holding ``ts_ms``: weeks start on Monday,
    months on the first, everything else on a multiple of its length since 1970-01-01 UTC."""
    if timeframe in ("1w", "1mo"):
        day = pd.Timestamp(int(ts_ms), unit="ms", tz="UTC").normalize()
        day = day - pd.Timedelta(days=day.weekday()) if timeframe == "1w" else day.replace(day=1)
        return int(day.timestamp() * 1000)
    step = int(to_timedelta(timeframe).total_seconds() * 1000)
    return int(ts_ms) - int(ts_ms) % step


def candle_close(now: float, timeframe: str) -> float:
    """When (epoch seconds) the ``timeframe`` candle forming at ``now`` closes; see :func:`candle_start`."""
    start = candle_start(now * 1000, timeframe)
    if timeframe == "1mo":
        return candle_start(start + 32 * 86_400_000, "1mo") / 1000  # 32 days on is always in the next month
    return start / 1000 + to_timedelta(timeframe).total_seconds()


def resample(df: pd.DataFrame, timeframe: str) -> pd.DataFrame:
    """Aggregate a finer OHLC frame into ``timeframe`` candles."""
    rule = "MS" if timeframe == "1mo" else to_timedelta(timeframe)  # calendar months aren't a fixed Timedelta
    agg = {"open": "first", "high": "max", "low": "min", "close": "last"}
    if "volume" in df.columns:
        agg["volume"] = "sum"
    return df.resample(rule, label="left", closed="left").agg(agg).dropna(subset=["close"])
