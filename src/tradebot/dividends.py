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
from dataclasses import dataclass, replace
from datetime import date, datetime, timedelta
from itertools import pairwise
from statistics import median

from tradebot.brokers import scalable_csv as scsv
from tradebot.brokers.scalable_csv import ScalableRow
from tradebot.fundamentals import Snapshot
from tradebot.symbols import SymbolMatch, share_class

#: gaps (in days) used for the estimate of the next ex-date
GAPS_USED = 4


@dataclass(frozen=True)
class Distribution:
    """One cash distribution booked by the broker. ``paid`` is the booked ``amount``: what reached the
    account, tax already taken out (tax/(amount+tax) is 26.4% on German, 18.5% on Irish funds, in
    one export, and a reinvestment buys exactly ``amount``). The cash ledger
    (:func:`tradebot.ledger._cash_event`) counts the same figure, so the two agree to the cent."""

    day: date
    isin: str
    name: str
    paid: float
    tax: float
    fee: float
    currency: str

    @property
    def net(self) -> float:
        return self.paid

    @property
    def gross(self) -> float:
        """Before the tax and fee that were taken out."""
        return self.paid + self.tax + self.fee


def distributions(rows: Iterable[ScalableRow]) -> list[Distribution]:
    """The executed distributions of an export, oldest first. ``amount`` is the net paid out (see
    :class:`Distribution`); tax and fee are taken as positive costs whatever their sign in the file."""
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


def is_accumulating(symbol: str, snap: Snapshot | None) -> bool:
    """Whether the holding is an accumulating ETF or fund (#293), by its name: it pays nothing
    out, so no dividend is not missing data. Unknown classes stay unknown (False)."""
    if snap is None or snap.fundamentals.quote_type.upper() not in ("ETF", "MUTUALFUND"):
        return False
    return share_class(SymbolMatch(symbol, snap.fundamentals.name, kind="ETF")) == "Acc"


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


# -- history: what the shares held on each ex-date were entitled to --------------------------------

@dataclass(frozen=True)
class ShareChange:
    """Shares of a security bought (+) or sold (-), moved in or out, on a day."""

    day: date
    isin: str
    name: str
    shares: float


def share_changes(rows: Iterable[ScalableRow]) -> list[ShareChange]:
    """The dated share changes of an export's executed rows, oldest first: every security ever
    held, sold ones too. Cash rows and rows of unknown types change nothing."""
    sign = {scsv.BUY: 1, scsv.TRANSFER_IN: 1, scsv.SELL: -1, scsv.TRANSFER_OUT: -1}
    out = [ShareChange(r.time.date(), r.isin, r.description, sign[e] * abs(r.shares))
           for r in rows if r.executed and r.shares
           and (e := scsv.effect_of(r)) in sign]
    return sorted(out, key=lambda c: (c.day, c.isin))


def shares_on(changes: Iterable[ShareChange], isin: str, ex_day: date) -> float:
    """Shares of ``isin`` held at the close before ``ex_day``: those that get its dividend."""
    return max(0.0, sum(c.shares for c in changes if c.isin == isin and c.day < ex_day))


@dataclass(frozen=True)
class Entitlement:
    """A dividend the shares held on its ex-date were entitled to (gross, before tax)."""

    day: date
    isin: str
    symbol: str
    name: str
    shares: float
    per_share: float
    currency: str

    @property
    def amount(self) -> float:
        return self.shares * self.per_share


def journal_changes(fills: Iterable[dict]) -> tuple[list[ShareChange], dict[str, str]]:
    """The journal as a dated source (#277): live fills of stocks as share changes, keyed by their
    symbol, and that key's ticker (the symbol itself). Paper and dry-run fills aren't shares anyone
    owned, and crypto pairs pay no dividends, so both are left out."""
    out = []
    for f in fills:
        sym = str(f.get("symbol", ""))
        if f.get("mode") != "live" or not sym or "/" in sym:
            continue
        sign = 1 if f.get("side") == "buy" else -1
        out.append(ShareChange(_fill_day(f["time"]), sym, sym, sign * float(f["amount"])))
    out.sort(key=lambda c: c.day)
    return out, {c.isin: c.isin for c in out}


def _fill_day(value) -> date:
    """The (UTC) day of a journal time: an ISO string or a datetime."""
    if isinstance(value, datetime):
        return value.date()
    return datetime.fromisoformat(str(value)).date()


def entitlements(changes: list[ShareChange], tickers: dict[str, str], snaps: dict[str, Snapshot],
                 today: date | None = None) -> list[Entitlement]:
    """Every past dividend (Yahoo's ex-dates and amounts) of every security in ``changes`` while it
    was held; ``tickers`` maps ISIN to the symbol of ``snaps``. A security without a ticker or
    snapshot is left out (see :func:`unresolved`)."""
    today = today or date.today()
    names = {c.isin: c.name for c in changes}
    out = []
    for isin, name in names.items():
        snap = snaps.get(tickers.get(isin, ""))
        if snap is None:
            continue
        for day, value in _paid(snap):
            if day <= today and (q := shares_on(changes, isin, day)) > 1e-9:
                out.append(Entitlement(day, isin, snap.symbol, name, q, value,
                                       snap.fundamentals.currency))
    return sorted(out, key=lambda e: (e.day, e.symbol))


def unresolved(changes: Iterable[ShareChange], tickers: dict[str, str],
               snaps: dict[str, Snapshot]) -> list[str]:
    """Names of the securities whose dividends can't be looked up (no ticker or no data)."""
    return sorted({c.name or c.isin for c in changes if tickers.get(c.isin, "") not in snaps})


@dataclass(frozen=True)
class YearRow:
    """A year of the history: entitled by the shares held, and what the broker paid."""

    year: int
    entitled: float
    received_gross: float
    received_net: float


def history(ents: Iterable[Entitlement], dists: Iterable[Distribution]) -> list[YearRow]:
    """Entitled and received per calendar year, oldest first (summed over currencies)."""
    years: dict[int, list[float]] = defaultdict(lambda: [0.0, 0.0, 0.0])
    for e in ents:
        years[e.day.year][0] += e.amount
    for d in dists:
        years[d.day.year][1] += d.gross
        years[d.day.year][2] += d.net
    return [YearRow(y, *v) for y, v in sorted(years.items())]


# -- growth: dividend per share by year, and its average rate --------------------------------------

#: the periods (years) the average growth is given for
PERIODS = (5, 10, 15)


def annual_dps(snap: Snapshot, today: date | None = None) -> dict[int, float]:
    """Dividend per share by calendar year (ex-dates in the year), for every year from the first
    payment up to the last complete one; a year without a payment is 0."""
    today = today or date.today()
    paid = [(d, v) for d, v in _paid(snap) if d.year < today.year]
    if not paid:
        return {}
    out = dict.fromkeys(range(paid[0][0].year, today.year), 0.0)
    for d, v in paid:
        out[d.year] += v
    return out


def growth_rate(dps: dict[int, float], years: int) -> float | None:
    """Average yearly growth (CAGR) of the dividend over the last ``years`` complete years; None
    when the history is shorter or either end is 0."""
    if not dps:
        return None
    last = max(dps)
    first = last - years
    if first not in dps or dps[first] <= 0 or dps[last] <= 0:
        return None
    return (dps[last] / dps[first]) ** (1 / years) - 1


@dataclass(frozen=True)
class Growth:
    symbol: str
    dps: dict[int, float]  #: dividend per share by year
    rates: dict[int, float | None]  #: average yearly growth by period (5, 10, 15 years)

    @property
    def yearly(self) -> dict[int, float | None]:
        """Each year's growth against the year before (None after a year without a payment)."""
        return {y: (v / self.dps[y - 1] - 1 if self.dps.get(y - 1) else None)
                for y, v in self.dps.items() if y - 1 in self.dps}


def growth(snap: Snapshot, today: date | None = None) -> Growth:
    dps = annual_dps(snap, today)
    return Growth(snap.symbol, dps, {n: growth_rate(dps, n) for n in PERIODS})


def average_growth(growths: Iterable[Growth], weights: dict[str, float],
                   period: int) -> float | None:
    """The portfolio's average dividend growth over ``period`` years: the holdings' rates weighted
    by ``weights`` (their income per year); None when no holding has a rate."""
    pairs = [(g.rates[period], weights.get(g.symbol, 0.0)) for g in growths
             if g.rates.get(period) is not None and weights.get(g.symbol, 0.0) > 0]
    total = sum(w for _, w in pairs)
    return sum(r * w for r, w in pairs) / total if total else None


# -- projection: future dividends of the current holdings ------------------------------------------

@dataclass(frozen=True)
class ProjectedYear:
    year: int
    total: float
    by_symbol: dict[str, float]


def projection(income: dict[str, float], growths: dict[str, Growth], period: int,
               years: int = 10, today: date | None = None) -> tuple[list[ProjectedYear], list[str]]:
    """The dividends of the current holdings for the next ``years`` calendar years, each holding's
    income per year (``income``: shares x the forward dividend) growing at its own average rate
    over ``period`` years. A holding without that much history grows at the portfolio's average
    (its symbol is returned second), or not at all when no holding has a rate."""
    today = today or date.today()
    avg = average_growth(growths.values(), income, period) or 0.0
    assumed = sorted(s for s in income
                     if growths.get(s) is None or growths[s].rates.get(period) is None)
    rate = {s: (avg if s in assumed else growths[s].rates[period]) for s in income}
    out = []
    for k in range(years):
        by = {s: v * (1 + rate[s]) ** k for s, v in income.items()}
        out.append(ProjectedYear(today.year + 1 + k, sum(by.values()), by))
    return out, assumed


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


# -- the portfolio currency (#347) ----------------------------------------------------------------

def in_currency(items: Iterable, rules, today: date | None = None) -> list:
    """Distributions, entitlements and upcoming payments in the portfolio currency of ``rules``
    (:class:`~tradebot.portfolio_prices.PriceRules`), each at its own day's rate: the payment day,
    the ex-date, today for what is still to come. One without a rate keeps its own currency, which
    the page then names, rather than a guessed amount. Growth stays in the listing's currency."""
    today = today or date.today()
    out = []
    for x in items:
        if isinstance(x, Distribution):
            paid, tax, fee = (rules.amount(v, x.currency, x.day) for v in (x.paid, x.tax, x.fee))
            ok = None not in (paid, tax, fee)
            out.append(replace(x, paid=paid, tax=tax, fee=fee, currency=rules.base) if ok else x)
        elif isinstance(x, Entitlement):
            per = rules.amount(x.per_share, x.currency, x.day)
            out.append(x if per is None else replace(x, per_share=per, currency=rules.base))
        elif isinstance(x, Upcoming):
            per = rules.amount(x.next.per_share, x.currency, today)
            out.append(x if per is None and x.next.per_share else
                       replace(x, next=replace(x.next, per_share=per), currency=rules.base))
        else:
            out.append(x)
    return out
