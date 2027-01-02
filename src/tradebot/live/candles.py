# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Which candles have closed (#483), and are they new enough to trade on (#466)? A source that is down leaves the
cached ones, and a signal from yesterday is no signal."""

from __future__ import annotations

import pandas as pd

from tradebot.core.models import AssetClass, guess_asset_class
from tradebot.core.timeframes import candle_close, to_timedelta

LATE = pd.Timedelta(minutes=15)  #: how late a new candle may come (at most one candle)
#: the longest a stock market stays closed between two candles: Easter and Christmas with a weekend, four days and some
CLOSED_MARKET = pd.Timedelta(days=5)


class OldCandles(RuntimeError):
    """The newest candles are too old to act on."""


def _has_stock(symbols: str | tuple[str, ...]) -> bool:
    return any(guess_asset_class(s) is AssetClass.STOCK for s in ((symbols,) if isinstance(symbols, str) else symbols))


def closes_at(start: pd.Timestamp, timeframe: str, symbols: str | tuple[str, ...]) -> pd.Timestamp:
    """When the candle of ``symbols`` (one, or the legs of a pair) that starts at ``start`` is complete.

    Daily and longer candles of a stock start at midnight where its exchange is: 04:00 or 05:00 UTC in New York, 22:00
    or 23:00 UTC of the day before in Frankfurt. Every exchange has closed by the end of that day, there and in UTC, so
    the earlier of the two counts. With the 24 hours alone a bot that wakes at 00:00 UTC, three hours or more after New
    York's close, would take the day for unfinished and trade on it a day later (#483). Half days and daylight saving
    need no calendar this way: they only make the exchange close earlier, or move that midnight by an hour.
    A coin's day next to a stock's (a pair of both) ends at 00:00 UTC too."""
    stock = _has_stock(symbols)
    # the date the candle is for: local midnights are between 10 hours after the UTC one and 13 before it (New Zealand)
    day = (start + pd.Timedelta(hours=13 if stock else 12)).normalize()
    if timeframe == "1mo":  # months differ in length
        return pd.Timestamp(candle_close(day.timestamp(), timeframe), unit="s", tz="UTC")
    step = to_timedelta(timeframe)
    return min(start + step, day + step) if stock and step >= pd.Timedelta(days=1) else start + step


def drop_forming(df, symbols: str | tuple[str, ...], timeframe: str):
    """``df`` (a frame or one column) without its last candle while that one is still forming."""
    return df.iloc[:-1] if len(df) and closes_at(df.index[-1], timeframe, symbols) > pd.Timestamp.now(tz="UTC") else df


def _late(symbols: str | tuple[str, ...], timeframe: str) -> pd.Timedelta:
    """How long after the close of a candle the next one may still be missing."""
    step = to_timedelta(timeframe)
    return step + min(step, LATE) + (CLOSED_MARKET if _has_stock(symbols) else pd.Timedelta(0))


def too_old(start: pd.Timestamp, symbols: str | tuple[str, ...], timeframe: str) -> bool:
    """Whether the candle a price comes from is too old for it to be the current one (#503)."""
    return pd.Timestamp.now(tz="UTC") - closes_at(start, timeframe, symbols) > _late(symbols, timeframe)


def check_candles(df: pd.DataFrame, symbols: str | tuple[str, ...], timeframe: str) -> None:
    """Raise :class:`OldCandles` unless the last candle of ``df`` that has closed is the newest there can be.

    Crypto trades around the clock: the next candle may be overdue by :data:`LATE`. Stocks may also pause for
    :data:`CLOSED_MARKET`, which no source says, so for them only a source that fails is noticed at once."""
    symbols = (symbols,) if isinstance(symbols, str) else symbols
    name = " and ".join(symbols)
    now = pd.Timestamp.now(tz="UTC")
    closed = [c for t in df.index[-2:] if (c := closes_at(t, timeframe, symbols)) <= now]
    if not closed:
        raise OldCandles(f"no closed {timeframe} candle for {name}")
    if df.attrs.get("stale"):
        raise OldCandles(f"the data source of {name} doesn't answer; its saved candles end at "
                         f"{df.index[-1]:%Y-%m-%d %H:%M} UTC, too old to trade on")
    if now - closed[-1] > _late(symbols, timeframe):
        raise OldCandles(f"the newest closed {timeframe} candle of {name} ended at {closed[-1]:%Y-%m-%d %H:%M} UTC, "
                         "too old to trade on")
