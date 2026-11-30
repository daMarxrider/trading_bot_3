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
from datetime import date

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


__all__ = ["Ledger", "Realisation", "RebuiltHolding", "TotalReturn", "total_return"]
