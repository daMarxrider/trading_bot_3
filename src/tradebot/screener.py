# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Stock & crypto screener.

Builds one row of technical/fundamental columns per symbol, then filters with
plain expressions, e.g. ``["rsi < 35", "close > sma200", "market_cap > 1e10"]``.
Extra columns can be any registered indicator output: ``extra={"stoch_k": ("stoch", {"period": 14}, "k")}``.
"""

from __future__ import annotations

import logging
import operator
import queue
from concurrent.futures import ThreadPoolExecutor
from typing import Callable

import numpy as np
import pandas as pd

from tradebot.core.series import OHLC
from tradebot.indicators import INDICATORS
from tradebot.indicators.builtin import ATR, RSI, SMA

log = logging.getLogger(__name__)

COLUMNS = ["symbol", "close", "change_1d", "change_1m", "change_1y", "rsi", "sma50", "sma200",
           "atr_pct", "avg_volume", "volume_ratio", "market_cap"]

OPERATORS = {">": operator.gt, ">=": operator.ge, "<": operator.lt, "<=": operator.le, "==": operator.eq, "!=": operator.ne}


def screen_row(symbol: str, df: pd.DataFrame, market_cap: float | None = None,
               extra: dict[str, tuple[str, dict, str | None]] | None = None) -> dict:
    o = OHLC.from_frame(df)
    c = df["close"]

    def change(n):
        return float(c.iloc[-1] / c.iloc[-1 - n] - 1) if len(c) > n else np.nan

    row = {
        "symbol": symbol,
        "close": float(c.iloc[-1]),
        "change_1d": change(1),
        "change_1m": change(21),
        "change_1y": change(252),
        "rsi": float(RSI.compute(o, period=14)["value"][-1]),
        "sma50": float(SMA.compute(o, period=50)["value"][-1]),
        "sma200": float(SMA.compute(o, period=200)["value"][-1]),
        "atr_pct": float(ATR.compute(o, period=14)["value"][-1] / c.iloc[-1]),
        # NaN without volume data (#116); volume_ratio: the last candle's volume / the 20-candle average
        "avg_volume": float(np.mean(o.volume[-20:])),
        "volume_ratio": float(o.volume[-1] / np.mean(o.volume[-20:])),
        "market_cap": market_cap if market_cap is not None else np.nan,
    }
    for col, (name, params, output) in (extra or {}).items():
        ind = INDICATORS.get(name)(**params)
        out = ind.compute(o, **ind.values)
        row[col] = float(np.asarray(out[output or ind.outputs[0]])[-1])
    return row


def yf_market_cap(symbol: str) -> float | None:
    if "/" in symbol:
        return None
    try:
        import yfinance as yf

        return float(yf.Ticker(symbol).fast_info["marketCap"])
    except Exception:
        return None


CAPS_URL = "https://query1.finance.yahoo.com/v7/finance/quote"
CAPS_BATCH = 250


def _ask_caps(symbols: list[str]) -> list[dict]:
    """One request for up to :data:`CAPS_BATCH` symbols. The seam tests replace."""
    from tradebot.data.providers import quiet_yfinance

    quiet_yfinance()
    from yfinance.data import YfData

    answer = YfData().get(CAPS_URL, params={"symbols": ",".join(symbols), "formatted": "false", "fields": "marketCap"}, timeout=8)
    answer.raise_for_status()
    return answer.json()["quoteResponse"]["result"]


def market_caps(symbols: list[str]) -> tuple[dict[str, float], bool]:
    """The market values of many companies in a few requests (:func:`yf_market_cap` makes at least one for each), in the
    currency they trade in, and whether every request was answered. A symbol without one is left out."""
    from tradebot.fundamentals import supported

    asked = [s for s in symbols if supported(s)]
    caps: dict[str, float] = {}
    complete = True
    for i in range(0, len(asked), CAPS_BATCH):
        for last in (False, True):  # an answer takes half a second, but now and then one never comes
            try:
                rows = _ask_caps(asked[i:i + CAPS_BATCH])
                caps.update({r["symbol"]: float(r["marketCap"]) for r in rows if r.get("marketCap")})
                break
            except Exception as exc:
                log.warning("market values: %s%s", exc, "" if last else "; asking again")
                complete = complete and not last
    return caps, complete


def _wants_fundamentals(filters) -> bool:
    import re

    from tradebot.fundamentals import SCREEN_COLUMNS

    text = " ".join(filters or [])
    return any(re.search(rf"\b{c}\b", text) for c in SCREEN_COLUMNS)


def _cheap_test(filters: list[str], extra) -> Callable[[dict], bool] | None:
    """Whether a row without fundamentals can still pass; None when that can't be told row by row (a filter with a mean
    over the table depends on the rows before it)."""
    from tradebot.screen_filters import parse_filter

    conditions = [parse_filter(f) for f in filters]
    if None in conditions or extra:
        return None
    known = set(COLUMNS) - {"market_cap"}  # the fundamentals may still fill that one
    tests = [(OPERATORS[c.op], c.column, c.value) for c in conditions
             if c.column in known and (c.value in known if isinstance(c.value, str) else True)]
    return lambda row: all(op(row[a], row[b] if isinstance(b, str) else float(b)) for op, a, b in tests)


def run_screen(
    symbols: list[str],
    fetch: Callable[[str], pd.DataFrame],
    filters: list[str] | None = None,
    extra: dict | None = None,
    market_cap: Callable[[str], float | None] = yf_market_cap,
    workers: int = 8,
    fundamentals: Callable[[str], object] | bool | None = None,
    progress: Callable[[int, int], None] | None = None,
    cancel: Callable[[], bool] | None = None,
    skipped: list[str] | None = None,
) -> pd.DataFrame:
    """Evaluate ``symbols`` concurrently; rows failing a filter (or lacking data) are dropped.

    ``fundamentals`` (#165) adds P/E, P/S, margins, growth, dividend yield and days to the next earnings (a
    :func:`tradebot.fundamentals.load`-like function, or True for the default). Left at None they are added
    only when a filter uses one of them; a symbol without such data (crypto) has NaN there and fails a filter on it.

    ``progress(done, total)`` is called after each symbol, from the calling thread. ``cancel()`` is asked a few times a
    second; once it says so, the rows found so far are the result, without waiting for downloads under way.
    ``skipped`` gets the symbols that have no data.
    """
    from tradebot import fundamentals as fund

    if fundamentals is None:
        fundamentals = _wants_fundamentals(filters)
    loader = fund.load if fundamentals is True else fundamentals or None

    cheap = _cheap_test(filters or [], extra) if loader else None

    def one(sym):
        row = screen_row(sym, fetch(sym), market_cap(sym), extra)
        if loader:
            if cheap and not cheap(row):
                return None  # it fails anyway: don't ask for its fundamentals
            snap = loader(sym)
            row.update(fund.screen_values(snap))
            if np.isnan(row["market_cap"]) and snap.fundamentals.market_cap:
                row["market_cap"] = snap.fundamentals.market_cap
        return row

    found: dict[int, dict] = {}
    finished: queue.SimpleQueue = queue.SimpleQueue()
    pool = ThreadPoolExecutor(workers)
    stopped = False
    try:
        for i, sym in enumerate(symbols):
            pool.submit(one, sym).add_done_callback(lambda f, i=i: finished.put((i, f)))
        for done in range(1, len(symbols) + 1):
            while not (stopped := bool(cancel and cancel())):
                try:
                    i, future = finished.get(timeout=0.2 if cancel else None)
                    break
                except queue.Empty:
                    pass
            if stopped:
                break
            try:
                if row := future.result():
                    found[i] = row
            except Exception as exc:
                log.warning("screener skipped %s: %s", symbols[i], exc)
                if skipped is not None:
                    skipped.append(symbols[i])
            if progress:
                progress(done, len(symbols))
    finally:
        pool.shutdown(wait=not stopped, cancel_futures=stopped)
    rows = [found[i] for i in sorted(found)]
    table = pd.DataFrame(rows, columns=COLUMNS + list(extra or {}) + (fund.SCREEN_COLUMNS if loader else []))
    for expr in filters or []:
        table = table.query(expr, engine="python")
    return table.reset_index(drop=True)
