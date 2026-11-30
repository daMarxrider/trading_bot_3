# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Dividends of the portfolio (#270): what was received, what comes next, and the dividend dates
for the calendar. The Android app ports this file (``account/Dividends.kt``) and checks itself
against goldens made from it (``android/tools/dividend_goldens.py``).

* **Received**: the cash distributions a broker booked (Scalable's export, ``Distribution``
  rows), gross, tax and net, by month, by year or by holding.
* **Next dividend** of a holding: the next ex-dividend date Yahoo knows, with the payment date
  when Yahoo has it. Without an announced date, the next one is estimated from the history:
  the last ex-date plus the median gap of the last four, marked ``estimated``. A payer whose
  last dividend is more than two gaps (plus a month) old has stopped: no next dividend.
  The amount per share is the announced one, else the last one paid.
* **Calendar**: the ex-dates (past and upcoming) and payment dates of a set of symbols.
"""

from __future__ import annotations

from collections import defaultdict
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import date, timedelta
from itertools import pairwise
from statistics import median

from tradebot.brokers.scalable_csv import ScalableRow
from tradebot.fundamentals import Snapshot

#: gaps (in days) used for the estimate of the next ex-date
GAPS_USED = 4


@dataclass(frozen=True)
class Distribution:
    """One cash distribution booked by the broker."""

    day: date
    isin: str
    name: str
    gross: float
    tax: float
    fee: float
    currency: str

    @property
    def net(self) -> float:
        return self.gross - self.tax - self.fee


def distributions(rows: Iterable[ScalableRow]) -> list[Distribution]:
    """The executed distributions of an export, oldest first. ``amount`` is the gross; tax and
    fee are taken as positive costs whatever their sign in the file."""
    out = [Distribution(r.time.date(), r.isin, r.description, abs(r.amount or 0.0),
                        abs(r.tax or 0.0), abs(r.fee or 0.0), r.currency)
           for r in rows if r.executed and r.is_distribution and r.amount]
    return sorted(out, key=lambda d: (d.day, d.name))


@dataclass(frozen=True)
class Received:
    """The distributions of one month (``2024-03``), year (``2024``) or holding (its name)."""

    key: str
    currency: str
    gross: float
    tax: float
    net: float
    count: int


def received_by(dists: Iterable[Distribution], by: str = "month") -> list[Received]:
    """Distributions summed by ``month``, ``year`` or ``holding`` (and currency). Months and years
    run oldest first; holdings by net received, largest first."""
    keys = {"month": lambda d: f"{d.day:%Y-%m}", "year": lambda d: f"{d.day:%Y}",
            "holding": lambda d: d.name or d.isin}
    if by not in keys:
        raise ValueError(f"group by month, year or holding, not {by!r}")
    sums: dict[tuple[str, str], list[float]] = defaultdict(lambda: [0.0, 0.0, 0.0, 0])
    for d in dists:
        s = sums[(keys[by](d), d.currency)]
        s[0] += d.gross
        s[1] += d.tax + d.fee
        s[2] += d.net
        s[3] += 1
    out = [Received(k, c, g, t, n, int(cnt)) for (k, c), (g, t, n, cnt) in sums.items()]
    if by == "holding":
        return sorted(out, key=lambda r: (-r.net, r.key))
    return sorted(out, key=lambda r: (r.key, r.currency))


def received_so_far(dists: Iterable[Distribution],
                    today: date | None = None) -> tuple[float, float]:
    """Net received from 1 January to ``today``, and in the same days of the year before
    (29 February counts as the 28th then)."""
    today = today or date.today()
    try:
        then = today.replace(year=today.year - 1)
    except ValueError:  # 29 February
        then = today.replace(year=today.year - 1, day=28)
    dists = list(dists)
    now_net = sum(d.net for d in dists if date(today.year, 1, 1) <= d.day <= today)
    before = sum(d.net for d in dists if date(then.year, 1, 1) <= d.day <= then)
    return now_net, before


@dataclass(frozen=True)
class NextDividend:
    ex_day: date
    pay_day: date | None  #: when Yahoo knows it
    per_share: float | None
    estimated: bool  #: the ex-date comes from the history, not from an announcement


def _paid(snap: Snapshot) -> list[tuple[date, float]]:
    return sorted((e.day, e.value) for e in snap.events if e.kind == "dividend" and e.value)


def _gap(paid: list[tuple[date, float]]) -> float | None:
    days = [d for d, _ in paid[-(GAPS_USED + 1):]]
    gaps = [(b - a).days for a, b in pairwise(days) if (b - a).days > 0]
    return median(gaps) if gaps else None


def next_dividend(snap: Snapshot, today: date | None = None) -> NextDividend | None:
    """The next dividend of a stock, announced or estimated (see the module), or None."""
    today = today or date.today()
    paid = _paid(snap)
    before = [p for p in paid if p[0] < today]
    last_value = before[-1][1] if before else None
    if (known := snap.next_event("dividend", today)) is not None:
        pay = snap.dividend_pay if snap.dividend_pay and snap.dividend_pay >= known.day else None
        return NextDividend(known.day, pay, known.value or last_value, False)
    gap = _gap(before)
    if gap is None:
        return None
    last = before[-1][0]
    if (today - last).days > 2 * gap + 30:
        return None
    step = timedelta(days=round(gap))
    nxt = last + step
    while nxt < today:
        nxt += step
    return NextDividend(nxt, None, last_value, True)


@dataclass(frozen=True)
class Upcoming:
    symbol: str
    shares: float
    currency: str
    next: NextDividend

    @property
    def amount(self) -> float | None:
        """Expected payment: shares x the amount per share."""
        return self.shares * self.next.per_share if self.next.per_share else None


def upcoming(holdings: Iterable[tuple[str, float]], snaps: dict[str, Snapshot],
             today: date | None = None, days: int = 365) -> list[Upcoming]:
    """The next dividend of each ``(symbol, shares)`` holding within ``days``, soonest first."""
    today = today or date.today()
    out = []
    for symbol, shares in holdings:
        snap = snaps.get(symbol)
        nxt = next_dividend(snap, today) if snap else None
        if nxt and (nxt.ex_day - today).days <= days:
            out.append(Upcoming(symbol, shares, snap.fundamentals.currency, nxt))
    return sorted(out, key=lambda u: (u.next.ex_day, u.symbol))


@dataclass(frozen=True)
class CompanyDate:
    """A row of the calendar: an ex-dividend date (``ex``), a payment date (``pay``) or an
    earnings date (``earnings``)."""

    day: date
    symbol: str
    kind: str
    per_share: float | None = None
    currency: str = ""
    estimated: bool = False

    @property
    def label(self) -> str:
        if self.kind == "earnings":
            return "Earnings"
        what = "Ex-dividend" if self.kind == "ex" else "Dividend paid"
        amount = f" {self.per_share:.4g} {self.currency}".rstrip() if self.per_share else ""
        return what + amount + (" (estimated)" if self.estimated else "")


def _dividend_rows(symbol: str, snap: Snapshot, start: date, end: date,
                   today: date) -> set[CompanyDate]:
    cur, rows = snap.fundamentals.currency, set()
    nxt = next_dividend(snap, today)
    for e in snap.events:
        if e.kind == "dividend" and start <= e.day <= end:
            # an announced date without its amount gets the one next_dividend expects
            per = e.value or (nxt.per_share if nxt and nxt.ex_day == e.day else None)
            rows.add(CompanyDate(e.day, symbol, "ex", per, cur))
    if nxt and nxt.estimated and start <= nxt.ex_day <= end:
        rows.add(CompanyDate(nxt.ex_day, symbol, "ex", nxt.per_share, cur, True))
    if nxt and nxt.pay_day and start <= nxt.pay_day <= end:
        rows.add(CompanyDate(nxt.pay_day, symbol, "pay", nxt.per_share, cur))
    return rows


def calendar_rows(snaps: dict[str, Snapshot], start: date, end: date, today: date | None = None,
                  *, kinds: tuple[str, ...] = ("dividends",)) -> list[CompanyDate]:
    """The company dates of ``snaps`` from ``start`` to ``end`` (both included), of the ``kinds``
    ``dividends`` (every known ex-date, the announced payment date, and the estimated next ex-date
    of a regular payer) and ``earnings`` (every known earnings date)."""
    today = today or date.today()
    rows: set[CompanyDate] = set()
    for symbol, snap in snaps.items():
        if "dividends" in kinds:
            rows |= _dividend_rows(symbol, snap, start, end, today)
        if "earnings" in kinds:
            rows |= {CompanyDate(e.day, symbol, "earnings") for e in snap.events
                     if e.kind == "earnings" and start <= e.day <= end}
    return sorted(rows, key=lambda r: (r.day, r.symbol, KIND_ORDER.index(r.kind)))


#: the order of a day's rows of one symbol
KIND_ORDER = ("earnings", "ex", "pay")


__all__ = [
    "CompanyDate",
    "Distribution",
    "NextDividend",
    "Received",
    "Upcoming",
    "calendar_rows",
    "distributions",
    "next_dividend",
    "received_by",
    "upcoming",
]
