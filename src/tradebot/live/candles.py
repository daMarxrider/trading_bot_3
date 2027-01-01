# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Are the candles new enough to trade on (#466)? A source that is down leaves the cached ones, and a signal from
yesterday is no signal."""

from __future__ import annotations

import pandas as pd

from tradebot.core.models import AssetClass, guess_asset_class
from tradebot.core.timeframes import candle_close, to_timedelta

LATE = pd.Timedelta(minutes=15)  #: how late a new candle may come (at most one candle)
#: the longest a stock market stays closed between two candles: Easter and Christmas with a weekend, four days and some
CLOSED_MARKET = pd.Timedelta(days=5)


class OldCandles(RuntimeError):
    """The newest candles are too old to act on."""


def closes_at(start: pd.Timestamp, timeframe: str) -> pd.Timestamp:
    if timeframe == "1mo":  # months differ in length; half a day on, as stock candles start at a local midnight
        return pd.Timestamp(candle_close((start + pd.Timedelta(hours=12)).timestamp(), timeframe), unit="s", tz="UTC")
    return start + to_timedelta(timeframe)


def check_candles(df: pd.DataFrame, symbols: str | tuple[str, ...], timeframe: str) -> None:
    """Raise :class:`OldCandles` unless the last candle of ``df`` that has closed is the newest there can be.

    Crypto trades around the clock: the next candle may be overdue by :data:`LATE`. Stocks may also pause for
    :data:`CLOSED_MARKET`, which no source says, so for them only a source that fails is noticed at once."""
    symbols = (symbols,) if isinstance(symbols, str) else symbols
    name = " and ".join(symbols)
    now = pd.Timestamp.now(tz="UTC")
    closed = [c for t in df.index[-2:] if (c := closes_at(t, timeframe)) <= now]
    if not closed:
        raise OldCandles(f"no closed {timeframe} candle for {name}")
    if df.attrs.get("stale"):
        raise OldCandles(f"the data source of {name} doesn't answer; its saved candles end at "
                         f"{df.index[-1]:%Y-%m-%d %H:%M} UTC, too old to trade on")
    step = to_timedelta(timeframe)
    allowed = step + min(step, LATE)
    if any(guess_asset_class(s) is AssetClass.STOCK for s in symbols):
        allowed += CLOSED_MARKET
    if now - closed[-1] > allowed:
        raise OldCandles(f"the newest closed {timeframe} candle of {name} ended at {closed[-1]:%Y-%m-%d %H:%M} UTC, "
                         "too old to trade on")
