# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Positions rebuilt from a broker's dated transactions, with the gains realised on sales, and the
total return since purchase (#282): unrealised + realised + dividends after tax, as Scalable
Capital's "since purchase" counts it.

The rebuild is the Android import's (``CsvImport.kt``, ``ScalableImport.holdings``), so both apps
book the same export the same way; ``android/tools/ledger_goldens.py`` checks the port.

* Cost is the moving average, fees included.
* A sale realises its proceeds after the fee minus the average cost of the shares sold (before
  tax: the export books taxes in their own rows).
* A transfer out and back in (a custody move) keeps the original cost; a corporate action moves
  the cost of the outgoing line to the incoming one on the same day (a share-class conversion);
  a spin-off comes in at its booked cost. None of them realises anything.
"""

from __future__ import annotations

from collections import defaultdict
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import date, datetime

from tradebot.brokers import scalable_csv as scsv
from tradebot.brokers.scalable_csv import ScalableRow


@dataclass(frozen=True)
class RebuiltHolding:
    isin: str
    name: str
    asset_type: str
    quantity: float
    avg_cost: float | None  #: per share, fees included; None when a buy had no amount or price
    currency: str


@dataclass(frozen=True)
class Realisation:
    """A sale: shares sold, proceeds after the fee, and the average cost they leave with."""

    day: date
    isin: str
    name: str
    shares: float
    proceeds: float
    cost: float

    @property
    def gain(self) -> float:
        return self.proceeds - self.cost


@dataclass
class _Acc:
    name: str
    asset_type: str
    currency: str
    qty: float = 0.0
    cost: float = 0.0
    cost_known: bool = True


def _outgoing(r: ScalableRow) -> bool:
    return scsv.effect_of(r) in (scsv.TRANSFER_OUT, scsv.SELL)


def _corporate(r: ScalableRow) -> bool:
    t = r.type.lower()
    return "corporate" in t or "kapitalma" in t


class Ledger:
    """The executed rows of an export booked in order: holdings, realisations."""

    def __init__(self, rows: Iterable[ScalableRow]):
        self.acc: dict[str, _Acc] = {}
        self.realisations: list[Realisation] = []
        # shares and cost moved out by a transfer, waiting to come back (same ISIN)
        self._away: dict[str, tuple[float, float]] = {}
        # cost moved out by a corporate action on a day: that day's incoming line takes it
        self._away_day: dict[date, float] = defaultdict(float)
        executed = [r for r in rows if r.executed]
        # oldest first; at one time outgoing before incoming, then the later line (earlier booking)
        for r in sorted(executed, key=lambda r: (r.time, 0 if _outgoing(r) else 1, -r.line)):
            self._book(r)

    def _book(self, r: ScalableRow) -> None:
        e = scsv.effect_of(r)
        if e in (scsv.NONE, scsv.UNKNOWN) or r.shares is None:
            return
        shares = abs(r.shares)
        a = self.acc.setdefault(r.isin, _Acc(r.description, r.asset_type, r.currency))
        if e == scsv.BUY:
            paid = abs(r.amount) if r.amount is not None else (
                r.price * shares if r.price is not None else None)
            if paid is None:
                a.cost_known = False
            else:
                a.cost += paid + abs(r.fee or 0.0)
            a.qty += shares
        elif e == scsv.TRANSFER_IN:
            self._transfer_in(r, a, shares)
        else:
            self._take_out(r, a, shares, e)
        if a.qty <= 1e-9:
            a.qty, a.cost, a.cost_known = 0.0, 0.0, True

    def _transfer_in(self, r: ScalableRow, a: _Acc, shares: float) -> None:
        away, carried = self._away.get(r.isin), self._away_day.get(r.time.date())
        if away is not None and away[0] > 1e-9:  # back after a transfer out: the original cost
            q = min(shares, away[0])
            c = away[1] * q / away[0]
            self._away[r.isin] = (away[0] - q, away[1] - c)
            a.cost += c
        elif _corporate(r) and carried:  # a conversion or exchange: the outgoing line's cost
            a.cost += carried
            del self._away_day[r.time.date()]
        else:  # spin-offs: as booked (often 0)
            a.cost += abs(r.amount) if r.amount is not None else (
                r.price * shares if r.price is not None else 0.0)
        a.qty += shares

    def _take_out(self, r: ScalableRow, a: _Acc, shares: float, e: str) -> None:
        avg = a.cost / a.qty if a.qty > 0 else 0.0
        q = min(shares, a.qty)
        if e == scsv.SELL and q > 0:
            proceeds = (abs(r.amount or 0.0) - abs(r.fee or 0.0)) * q / shares
            self.realisations.append(Realisation(r.time.date(), r.isin, r.description, q, proceeds,
                                                 avg * q))
        a.cost -= avg * q
        a.qty -= q
        if e == scsv.TRANSFER_OUT:
            if _corporate(r):
                self._away_day[r.time.date()] += avg * q
            else:
                n, c = self._away.get(r.isin, (0.0, 0.0))
                self._away[r.isin] = (n + q, c + avg * q)

    @property
    def holdings(self) -> list[RebuiltHolding]:
        """The positions still held, by name."""
        out = [RebuiltHolding(isin, a.name, a.asset_type, a.qty,
                              a.cost / a.qty if a.cost_known and a.qty > 0 else None, a.currency)
               for isin, a in self.acc.items() if a.qty > 1e-9]
        return sorted(out, key=lambda h: h.name.lower())

    @property
    def realised(self) -> float:
        return sum(x.gain for x in self.realisations)


def isin_relations(rows: Iterable[ScalableRow]) -> dict[str, list[str]]:
    """The ISINs that are one security across corporate actions (#314): ISIN -> the others, both
    ways. Two cases: one ISIN goes out and another comes in on the same day for the same number of
    shares (an exchange, a conversion); or an ISIN comes in alone with the name of another ISIN
    that a corporate action writes out within a few days, all of it and as many shares, with
    nothing traded between (a new ISIN line, its two halves booked on different days). Splits and
    mergers (other numbers) are left out: the shares of the two would not be the same position.
    An ISIN that comes in alone while the other one stays is something given on top, such as
    subscription rights (#387): priced as the shares, their sale for cents would be a fill of the
    shares at about 1 % of the close and rescale the shares' history. A write-out on a day that
    brings any ISIN in counts as an exchange of its own: strict on purpose, a genuine new line
    written out on the day of an unrelated corporate action stays unlinked (and its ISIN is
    valued at its trade price), the cheap mistake."""
    executed = [r for r in rows if r.executed and r.isin and r.shares]
    out: dict[str, list[str]] = defaultdict(list)

    def link(a: str, b: str) -> None:
        if a != b and b not in out[a]:
            out[a].append(b)
            out[b].append(a)

    holders = _by_isin(executed)
    by_day: dict[date, list[ScalableRow]] = defaultdict(list)
    for r in executed:
        if _corporate(r):
            by_day[r.time.date()].append(r)
    # days a corporate action brings an ISIN in: a write-out on such a day is an exchange of its own
    incoming = {d for d, day_rows in by_day.items() if any(r.shares > 0 for r in day_rows)}
    for day, day_rows in sorted(by_day.items()):
        for a, b in _day_links(day, day_rows, holders, incoming):
            link(a, b)
    return dict(out)


_LEGAL_FORMS = {"ag", "se", "sa", "nv", "plc", "inc", "corp", "ltd", "co", "kgaa"}


def _name_key(name: str) -> str:
    """A security's name without case, dots and its legal form: ``BAYWA AG`` and ``BayWa`` match
    (``IsinRelations.kt`` ``nameKey`` is the port)."""
    words = name.casefold().replace(".", " ").replace(",", " ").split()
    while words and words[-1] in _LEGAL_FORMS:
        words.pop()
    return " ".join(words)


def _same_shares(a: float, b: float) -> bool:
    return abs(a - b) <= 1e-6 * max(abs(a), abs(b), 1.0)


def _day_links(day: date, day_rows: list[ScalableRow], holders: dict[str, list[ScalableRow]],
               incoming: set[date]) -> list[tuple[str, str]]:
    """The ISIN pairs one day's corporate action rows say are one security."""
    shares: dict[str, float] = defaultdict(float)
    for r in day_rows:
        shares[r.isin] += r.shares
    gone = {i: -q for i, q in shares.items() if q < -1e-9}
    came = {i: q for i, q in shares.items() if q > 1e-9}
    if len(gone) == 1 and len(came) == 1:
        (a, qa), (b, qb) = next(iter(gone.items())), next(iter(came.items()))
        return [(a, b)] if _same_shares(qa, qb) else []
    if gone:
        return []
    out = []
    for isin, q in came.items():
        name = _name_key(next(r.description for r in day_rows if r.isin == isin))
        for other, other_rows in holders.items():
            if (other != isin and _name_key(other_rows[0].description) == name
                    and _written_out(other_rows, day, q, incoming)):
                out.append((isin, other))
    return out


#: a new ISIN line's old ISIN is written out at most this many days from the new one's arrival
NEW_LINE_DAYS = 5


def _written_out(rows: list[ScalableRow], day: date, q: float, incoming: set[date]) -> bool:
    """Whether a corporate action takes ``q`` shares of this ISIN out within :data:`NEW_LINE_DAYS`
    of ``day``, all it held then, with no buy or sell of it between ``day`` and that write-out. A
    write-out on a day that brings an ISIN in (``incoming``) is an exchange of its own."""
    out_days: dict[date, float] = defaultdict(float)
    for r in rows:
        d = r.time.date()
        if _corporate(r) and abs((d - day).days) <= NEW_LINE_DAYS and d not in incoming:
            out_days[d] += r.shares
    for d, n in out_days.items():
        lo, hi = min(d, day), max(d, day)
        held = sum(_signed(r) for r in rows if r.time.date() < d)
        traded = any(scsv.effect_of(r) in (scsv.BUY, scsv.SELL) and lo <= r.time.date() <= hi
                     for r in rows)
        if n < -1e-9 and _same_shares(-n, q) and _same_shares(held, q) and not traded:
            return True
    return False


def _signed(r: ScalableRow) -> float:
    """The shares a row adds to the position (a sell's shares may be booked unsigned)."""
    e = scsv.effect_of(r)
    sign = {scsv.BUY: 1, scsv.TRANSFER_IN: 1, scsv.SELL: -1, scsv.TRANSFER_OUT: -1}.get(e, 0)
    return sign * abs(r.shares or 0.0)


def _by_isin(rows: list[ScalableRow]) -> dict[str, list[ScalableRow]]:
    out: dict[str, list[ScalableRow]] = defaultdict(list)
    for r in rows:
        out[r.isin].append(r)
    return out


@dataclass(frozen=True)
class TotalReturn:
    """Return since purchase: current gain, what sales realised, dividends after tax."""

    unrealised: float
    realised: float
    dividends: float

    @property
    def total(self) -> float:
        return self.unrealised + self.realised + self.dividends


def total_return(positions: Iterable[tuple[float, float]], realisations: Iterable[Realisation],
                 dividends_net: float) -> TotalReturn:
    """``positions``: (value, cost) of each current holding whose cost is known."""
    pos = list(positions)
    return TotalReturn(sum(v - c for v, c in pos), sum(x.gain for x in realisations),
                       dividends_net)


# -- the account as dated events (#309): quantities, trade prices and the cash account ---------------------------

@dataclass(frozen=True)
class LedgerEvent:
    """One dated change of the account, as the performance page needs it (``CsvImport.kt``
    ``LedgerEvent`` is the port).

    ``kind``: ``buy`` and ``sell`` (``shares`` signed, ``price`` and ``fee`` of the trade), ``move``
    (shares in or out with no cash: a corporate action), ``deposit`` and ``withdrawal`` (external
    money, ``external``), ``income`` (distributions, interest) and ``cost`` (fees, taxes). ``cash``
    is the change of the cash balance."""

    time: datetime
    kind: str
    cash: float = 0.0
    external: bool = False
    isin: str = ""
    name: str = ""
    shares: float = 0.0
    price: float | None = None
    fee: float = 0.0


def _value(r: ScalableRow, shares: float) -> float:
    """What a security row is worth: its booked amount, else shares x price (0 when neither)."""
    if r.amount:
        return abs(r.amount)
    return abs(r.price * shares) if r.price else 0.0


def _custody(rows: list[ScalableRow]) -> dict[int, float]:
    """The part of every custody transfer (not corporate actions) that is cancelled by the opposite
    transfer of the same ISIN: out one day and back in the next leaves the position as it was.
    ``line`` -> the shares matched. Outgoing lines wait in a queue (oldest first) for the
    incoming ones."""
    matched: dict[int, float] = defaultdict(float)
    queue: dict[str, list[list]] = defaultdict(list)
    for r in sorted(rows, key=lambda r: (r.time, 0 if _outgoing(r) else 1, -r.line)):
        e = scsv.effect_of(r)
        if _corporate(r) or e not in (scsv.TRANSFER_IN, scsv.TRANSFER_OUT) or not r.shares:
            continue
        q = abs(r.shares)
        if e == scsv.TRANSFER_OUT:
            queue[r.isin].append([r.line, q])
            continue
        for waiting in queue[r.isin]:
            take = min(q, waiting[1])
            waiting[1] -= take
            q -= take
            matched[waiting[0]] += take
            matched[r.line] += take
            if q <= 1e-9:
                break
    return matched


def _security_events(r: ScalableRow, e: str, cancelled: float) -> list[LedgerEvent]:
    shares = abs(r.shares or 0.0)
    fee, tax = abs(r.fee or 0.0), r.tax or 0.0  # a negative tax is a refund
    if e in (scsv.BUY, scsv.SELL):
        sign = 1 if e == scsv.BUY else -1
        paid = _value(r, shares)
        price = r.price if r.price else (paid / shares if shares else None)
        cash = -sign * paid - fee - tax
        kind = "buy" if sign > 0 else "sell"
        return [LedgerEvent(r.time, kind, cash, False, r.isin, r.description, sign * shares,
                            price, fee)]
    sign = 1 if e == scsv.TRANSFER_IN else -1
    rest = shares - cancelled
    if rest <= 1e-9:
        return []
    price = r.price or None
    if _corporate(r) or not _value(r, shares):
        return [LedgerEvent(r.time, "move", 0.0, False, r.isin, r.description, sign * rest, price)]
    # a custody transfer without its counterpart is the position coming in or going out of the
    # account: money in kind, so a flow (a deposit and a buy at its booked value, or the reverse)
    worth = _value(r, shares) * rest / shares
    kind = "buy" if sign > 0 else "sell"
    trade = LedgerEvent(r.time, kind, -sign * worth, False, r.isin, r.description, sign * rest,
                        price or worth / rest)
    flow = LedgerEvent(r.time, "deposit" if sign > 0 else "withdrawal", sign * worth, True)
    return [flow, trade]


def _cash_event(r: ScalableRow) -> LedgerEvent | None:
    """A cash row. ``amount`` is signed; a deposit or withdrawal is external money; interest pays
    its tax out of the amount, a distribution's ``amount`` is already what was paid out (a
    reinvestment buys exactly that), which is how the end balance meets the broker's."""
    t = r.type.strip().lower()
    amount = r.amount or 0.0
    if t == "deposit":
        return LedgerEvent(r.time, "deposit", abs(amount), True, name=r.description)
    if t == "withdrawal":
        return LedgerEvent(r.time, "withdrawal", -abs(amount), True, name=r.description)
    if t in ("distribution", "dividend"):
        return LedgerEvent(r.time, "income", abs(amount), False, r.isin, r.description)
    if t == "interest":
        net = abs(amount) - (r.tax or 0.0)
        return LedgerEvent(r.time, "income", net, False, name=r.description)
    if t in ("taxes", "tax", "fee", "fees"):
        return LedgerEvent(r.time, "cost", amount, False, r.isin, r.description)
    return None


def ledger_events(rows: Iterable[ScalableRow]) -> list[LedgerEvent]:
    """The executed rows of an export as dated events, oldest first: trades with their cash, the
    cash account's other rows, and the quantity moves of corporate actions and unpaired custody
    transfers."""
    executed = [r for r in rows if r.executed]
    cancelled = _custody(executed)
    out: list[LedgerEvent] = []
    for r in executed:
        e = scsv.effect_of(r)
        if e == scsv.UNKNOWN:
            continue
        if e == scsv.NONE:
            if (ev := _cash_event(r)) is not None and ev.cash:
                out.append(ev)
        elif r.shares:
            out += _security_events(r, e, cancelled.get(r.line, 0.0))
    return sorted(out, key=lambda ev: ev.time)


def account_inputs(events: Iterable[LedgerEvent], tickers: dict[str, str] | None = None
                   ) -> tuple[list[dict], list[dict], list[dict]]:
    """``(fills, moves, cash)`` for :func:`tradebot.portfolio_analytics.performance`: the symbol
    of a security is its ticker, else its ISIN (priced at its trade prices)."""
    tickers = tickers or {}
    fills, moves, cash = [], [], []
    for ev in events:
        sym = tickers.get(ev.isin) or ev.isin
        if ev.kind in ("buy", "sell") and ev.price:
            fills.append({"time": ev.time, "symbol": sym, "side": ev.kind, "amount": abs(ev.shares),
                          "price": ev.price, "fee": ev.fee})
        elif ev.kind in ("buy", "sell", "move"):
            moves.append({"time": ev.time, "symbol": sym, "amount": ev.shares})
        if ev.cash:
            cash.append({"time": ev.time, "amount": ev.cash, "external": ev.external})
    return fills, moves, cash


__all__ = ["Ledger", "LedgerEvent", "Realisation", "RebuiltHolding", "TotalReturn",
           "account_inputs", "isin_relations", "ledger_events", "total_return"]
