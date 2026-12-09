# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Is the price used for every holding on every day the right one (#309)? A per-symbol check of the
price history against the trades the portfolio is rebuilt from, reported rather than hidden:

* coverage: the first close must come at or before the first trade, else the days before are valued
  at the trade price;
* the longest gap between closes since the first trade (weekends and holidays are normal, a month is
  not) and how old the last close is;
* the deviation of every fill price from that day's close: a large one means a different listing,
  currency (pence against pounds, dollars against euros), an unadjusted split or a bad quote;
* the quote currency, when known, if it is not the account's.

Pure functions on the fills and closes :mod:`tradebot.portfolio_analytics` works with.
"""

from __future__ import annotations

from dataclasses import dataclass, field

import pandas as pd

from tradebot.portfolio_analytics import STALE_DAYS, _daily, _day

#: calendar days between two closes that is no longer a weekend or a holiday
MAX_GAP_DAYS = 7
#: a fill price this far from the close of its day is reported (a spread or a gap is a few percent)
DEVIATION = 0.15
#: closes more than this many days before a fill are no comparison for it
NEAR_DAYS = 4
#: the currency the portfolio is valued in, unless one is given (#347)
BASE = "EUR"


@dataclass
class SymbolQuality:
    symbol: str
    first_trade: pd.Timestamp
    first_close: pd.Timestamp | None
    last_close: pd.Timestamp | None
    max_gap_days: int
    deviation: float | None  #: the largest |fill / close - 1| over the fills with a close nearby
    currency: str = ""
    issues: list[str] = field(default_factory=list)

    @property
    def ok(self) -> bool:
        return not self.issues


def _fill_deviation(fills: list[dict], close: pd.Series) -> float | None:
    worst = None
    for f in fills:
        d = _day(f["time"])
        near = close[(close.index <= d) & (close.index >= d - pd.Timedelta(days=NEAR_DAYS))]
        if near.empty or not near.iloc[-1] > 0 or not float(f["price"]) > 0:
            continue
        dev = abs(float(f["price"]) / float(near.iloc[-1]) - 1)
        worst = dev if worst is None else max(worst, dev)
    return worst


def check_symbol(symbol: str, fills: list[dict], close: pd.Series | None, end,
                 currency: str = "") -> SymbolQuality:
    """The quality of one symbol's prices against its ``fills``, up to ``end``."""
    first = min(_day(f["time"]) for f in fills)
    q = SymbolQuality(symbol, first, None, None, 0, None, currency)
    if close is None or not len(close):
        q.issues.append("no price history: valued at its last trade price")
    else:
        c = _daily(close)
        q.first_close, q.last_close = c.index[0], c.index[-1]
        since = c.index[c.index >= first]
        gaps = pd.Series(since).diff().dt.days.dropna()
        q.max_gap_days = int(gaps.max()) if len(gaps) else 0
        q.deviation = _fill_deviation(fills, c)
        if q.first_close > first + pd.Timedelta(days=NEAR_DAYS):
            q.issues.append(f"history starts {q.first_close:%Y-%m-%d}, after the first trade "
                            f"{first:%Y-%m-%d}: valued at trade prices before")
        if (_day(end) - q.last_close).days > STALE_DAYS:
            q.issues.append(f"last close {q.last_close:%Y-%m-%d} is stale")
        if q.max_gap_days > MAX_GAP_DAYS:
            q.issues.append(f"a gap of {q.max_gap_days} days between closes")
        if q.deviation is not None and q.deviation > DEVIATION:
            q.issues.append(f"a fill is {q.deviation:.0%} off that day's close: another listing, "
                            "currency or an unadjusted split?")
    if currency:  # the caller passes only a currency that isn't the portfolio's (#347)
        q.issues.append(f"quoted in {currency}, not the portfolio's currency: convert first")
    return q


def _foreign(currency: str, base: str) -> str:
    """``currency`` when it isn't the portfolio's ``base``; "" (nothing to report) when it is."""
    return "" if currency == base else currency or ""


def check_prices(fills: list[dict], closes: dict[str, pd.Series], end=None,
                 currencies: dict[str, str] | None = None, base: str = BASE) -> list[SymbolQuality]:
    """:func:`check_symbol` for every traded symbol, the ones with problems first."""
    by: dict[str, list[dict]] = {}
    for f in fills:
        by.setdefault(f["symbol"], []).append(f)
    last = max((_daily(c).index[-1] for c in closes.values() if len(c)), default=None)
    stop = end if end is not None else last
    if stop is None:
        stop = max(_day(f["time"]) for f in fills) if fills else pd.Timestamp.now(tz="UTC")
    out = [check_symbol(s, fs, closes.get(s), stop,
                        _foreign((currencies or {}).get(s, ""), base))
           for s, fs in by.items()]
    return sorted(out, key=lambda q: (q.ok, q.symbol))


def notes_for(summary: dict, price_notes: dict[str, str], quality: list[SymbolQuality]) -> list[str]:
    """The lines the page and the CLI show under the performance: what was valued at a trade price,
    what is stale, how prices were made and every problem the check found."""
    lines = []
    if summary.get("trade_priced"):
        lines.append("Valued at the last trade price (no usable close): "
                     + ", ".join(summary["trade_priced"]))
    if summary.get("unpriced"):
        lines.append("No price at all, counted as 0: " + ", ".join(summary["unpriced"]))
    if summary.get("stale"):
        lines.append("Last close is stale: " + ", ".join(summary["stale"]))
    lines += [f"{sym}: {note}" for sym, note in sorted(price_notes.items())]
    lines += [f"{q.symbol}: {issue}" for q in quality for issue in q.issues]
    return lines
