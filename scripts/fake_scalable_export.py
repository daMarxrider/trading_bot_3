# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A made-up Scalable Capital transaction export of a whole account, for tests and for trying the apps.

    python scripts/fake_scalable_export.py          # writes the test files again

Nothing in it is anybody's: the trades, dates, references and prices are invented here, from a fixed seed.
The big funds and companies are real listings, so that an import finds their tickers and prices; the ones
with corporate actions are invented. The format and the kinds of rows are those of a real export: fractional
savings plans, reinvested distributions, cancelled orders, a move to another custodian, conversions, a
split, a reverse split, a spin-off and a write-off, tax corrections, interest, thousands separators and up
to ten decimals.

The simulation keeps its own exact books (average cost, fees included) and writes what an import has to
arrive at next to the export, so the tests don't compare the apps with themselves.
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from datetime import date, datetime, time, timedelta
from decimal import Decimal as D
from pathlib import Path
from random import Random

ROOT = Path(__file__).resolve().parent.parent
TARGETS = [ROOT / "tests/data/scalable", ROOT / "android/composeApp/src/commonTest/resources/account"]
HEAD = "date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;currency"
FIRST, LAST = date(2023, 1, 2), date(2026, 11, 20)
NIGHT, FEE, CENT = time(2), D("0.99"), D("0.01")
CUSTODY_MOVE = date(2025, 3, 13)
#: weekdays without trading: Good Friday, Easter Monday (New Year, 1 May and Christmas are in :func:`trading_day`)
EASTER = {date(2023, 4, 7), date(2023, 4, 10), date(2024, 3, 29), date(2024, 4, 1), date(2025, 4, 18), date(2025, 4, 21),
          date(2026, 4, 3), date(2026, 4, 6)}


def trading_day(day: date) -> date:
    """``day``, or the next one the exchanges are open: a broker never books a trade on a closed day, and the
    apps value a holding at its trade price on a day without a close."""
    while day.weekday() > 4 or day in EASTER or (day.month, day.day) in ((1, 1), (5, 1), (12, 24), (12, 25), (12, 26), (12, 31)):
        day += timedelta(days=1)
    return day


@dataclass
class Security:
    isin: str
    name: str
    price: float  #: on the first day
    growth: float  #: per year
    decimals: int = 2
    payout: float = 0.0  #: of the price, per quarter
    shares: D = D(0)
    cost: D = D(0)

    def quote(self, day: date) -> D:
        years = (day - FIRST).days / 365
        wave = 1 + 0.06 * ((day.toordinal() * 37 + int(self.price * 100)) % 100 / 50 - 1)
        return D(self.price * (1 + self.growth * years) * wave).quantize(D(10) ** -self.decimals)


WORLD = Security("IE00B4L5Y983", "iShares Core MSCI World (Acc)", 70, 0.12)
ALL_WORLD = Security("IE00B3RBWM25", "Vanguard FTSE All-World (Dist)", 96, 0.10, payout=0.004)
EMERGING = Security("IE00BKM4GZ66", "iShares Core MSCI EM IMI (Acc)", 27, 0.07, 3)
APPLE = Security("US0378331005", "Apple", 122, 0.18, payout=0.0012)
SAP = Security("DE0007164600", "SAP", 97, 0.22, payout=0.003)
COLA = Security("US1912161007", "Coca-Cola", 59, 0.03, 3, payout=0.0075)
SPLIT = Security("DE00FAKE0010", "Example Machines", 210, 0.2)
PREFERENCE = Security("DE00FAKE0028", "Example Motors Pref.", 88, 0.02)
ORDINARY = Security("DE00FAKE0036", "Example Motors Ord.", 88, 0.02)
OLD_CO = Security("US00FAKE0044", "Example Holdings; Old", 41, 0.05, 4)
NEW_CO = Security("US00FAKE0051", "Example Holdings New", 41, 0.05, 4)
SPUN_OFF = Security("US00FAKE0069", "Example Spin-off", 6, 0)
PENNY = Security("CA00FAKE0077", "Example Mining", 0.4, -0.1, 4)
FAILED = Security("GB00FAKE0085", "Example Airline", 3, -0.2, 3)
SECURITIES = [WORLD, ALL_WORLD, EMERGING, APPLE, SAP, COLA, SPLIT, PREFERENCE, ORDINARY, OLD_CO, NEW_CO, SPUN_OFF,
              PENNY, FAILED]


def number(x: D | None, least: int = 2) -> str:
    """``-1.040,00``: the export's numbers, at least ``least`` decimals."""
    if x is None:
        return ""
    whole, _, frac = f"{x:,f}".partition(".")
    frac = frac.rstrip("0").ljust(least, "0")
    return whole.replace(",", ".") + ("," + frac if frac else "")


class Account:
    def __init__(self, seed: int = 20260101):
        self.random = Random(seed)
        self.rows: list[tuple[datetime, int, str]] = []
        self.cash = self.realised = self.received = D(0)
        self.sales = self.distributions = self.cancelled = 0

    def reference(self) -> str:
        return "FAKE" + "".join(self.random.choice("0123456789ABCDEFGHJKLMNPQRSTUVWXYZ") for _ in range(10))

    def row(self, at: datetime, kind: str, s: Security | None = None, shares: D | None = None,
            price: D | None = None, amount: D | None = None, fee: D | None = D(0), tax: D | None = None,
            *, name: str = "", status: str = "Executed", asset: str = "Security") -> None:
        name = s.name if s else name
        name = f'"{name}"' if ";" in name else name
        cells = [f"{at:%Y-%m-%d}", f"{at:%H:%M:%S}", status, self.reference(), name, asset, kind,
                 s.isin if s else "", number(shares, 0), number(price), number(amount), number(fee), number(tax), "EUR"]
        self.rows.append((at, len(self.rows), ";".join(cells)))

    def clock(self, day: date) -> datetime:
        return datetime.combine(day, time(8 + self.random.randrange(13), self.random.randrange(60),
                                          self.random.randrange(60)))

    # -- trades --------------------------------------------------------------------------------------------
    def buy(self, day: date, s: Security, shares: D, fee: D = FEE, kind: str = "Buy") -> None:
        assert day == trading_day(day), f"no trading on {day}"
        price = s.quote(day)
        self.row(self.clock(day), kind, s, shares, price, -shares * price, fee, D(0))
        s.shares += shares
        s.cost += shares * price + fee
        self.cash -= shares * price + fee

    def plan(self, day: date, s: Security, euros: int, kind: str = "Buy") -> None:
        self.buy(day, s, (D(euros) / s.quote(day)).quantize(D("0.000001")), D(0), kind)

    def sell(self, day: date, s: Security, shares: D, tax_rate: str = "0.26375") -> None:
        assert day == trading_day(day), f"no trading on {day}"
        price = s.quote(day)
        cost = s.cost * shares / s.shares
        gain = shares * price - FEE - cost
        tax = (gain * D(tax_rate)).quantize(CENT)  # a loss gives tax back: a negative tax
        self.row(self.clock(day), "Sell", s, shares, price, shares * price, FEE, tax)
        s.shares -= shares
        s.cost -= cost
        self.cash += shares * price - FEE - tax
        self.realised += gain
        self.sales += 1

    def cancel(self, day: date, s: Security) -> None:
        zero = D(0)
        self.row(self.clock(day), "Buy", s, zero, zero, zero, zero, zero, status="Cancelled")
        self.cancelled += 1

    def distribute(self, day: date, s: Security, reinvest: bool) -> None:
        gross = s.shares * s.quote(day) * D(str(s.payout))
        tax = (gross * D("0.18")).quantize(CENT)
        net = gross.quantize(CENT) - tax
        if net <= 0:
            return
        at = datetime.combine(day, NIGHT)
        self.row(at, "Distribution", s, amount=net, tax=tax, asset="Cash")
        self.cash += net
        self.received += net
        self.distributions += 1
        if reinvest:
            price = s.quote(day)
            shares = (net / price).quantize(D("0.000001"))
            on = trading_day(day + timedelta(days=1))
            self.row(datetime.combine(on, NIGHT), "Reinvestment_Distribution", s, shares, price, -shares * price, D(0), D(0))
            s.shares += shares
            s.cost += shares * price
            self.cash -= shares * price

    # -- the cash account ----------------------------------------------------------------------------------
    def money(self, day: date, kind: str, name: str, amount: D, tax: D | None = None) -> None:
        self.row(datetime.combine(day, NIGHT), kind, amount=amount, tax=tax, name=name, asset="Cash")
        self.cash += amount - (tax or 0)

    # -- moves without money -------------------------------------------------------------------------------
    def corporate(self, day: date, s: Security, shares: D, price: D = D(0)) -> None:
        self.row(datetime.combine(day, NIGHT), "Corporate action", s, shares, price, shares * price, None)

    def convert(self, day: date, old: Security, new: Security, price: D = D(0)) -> None:
        self.corporate(day, old, -old.shares, price)
        self.corporate(day, new, old.shares, price)
        new.shares, new.cost = new.shares + old.shares, new.cost + old.cost
        old.shares = old.cost = D(0)

    def custody_move(self, day: date) -> None:
        """Everything leaves one custodian and is back the next day, booked at other prices; the cost stays."""
        for sign, on in ((-1, day), (1, day + timedelta(days=1))):
            for s in SECURITIES:
                if s.shares:
                    price = s.quote(on)
                    self.row(datetime.combine(on, NIGHT), "Security transfer", s, sign * s.shares, price,
                             sign * s.shares * price, None)

    # -- the story -----------------------------------------------------------------------------------------
    def day(self, day: date) -> None:
        month = (day.year - FIRST.year) * 12 + day.month
        if day.day == 1:
            self.money(day, "Deposit", "Example Bank transfer", D(1250) if month % 6 else D(3400))
        if day == trading_day(day.replace(day=3)):
            self.plan(day, WORLD, 400, "Savings plan" if month <= 6 else "Buy")
            self.plan(day, ALL_WORLD, 250)
            self.plan(day, EMERGING, 100)
        if day.day == 16 and month % 3 == 0:
            for s in (ALL_WORLD, APPLE, SAP, COLA):
                if s.shares and day not in (CUSTODY_MOVE, CUSTODY_MOVE + timedelta(days=1)):
                    self.distribute(day, s, reinvest=s is not SAP)
        if day.day == 28 and month % 2 == 0:
            self.cancel(day, self.random.choice([WORLD, APPLE, SAP]))
        if day.day == 27 and month % 6 == 0:
            self.money(day, "Interest", "Interest on cash", D("11.37") + month, D("2.99"))
            self.money(day, "Fee", "PRIME+ subscription", D("-4.99"))
        if day.day == 22 and month % 8 == 0:
            self.money(day, "Taxes", "Tax settlement", D("-6.42") if month % 16 else D("3.18"))
        self.once(day)

    def once(self, day: date) -> None:
        orders = {
            date(2023, 1, 20): [(APPLE, 6), (SAP, 5)], date(2023, 2, 14): [(PREFERENCE, 8), (PENNY, 2400)],
            date(2023, 3, 9): [(SPLIT, 2), (COLA, 20)], date(2023, 5, 11): [(OLD_CO, 25), (FAILED, 150)],
            date(2024, 2, 8): [(APPLE, 4), (COLA, 15)], date(2024, 9, 5): [(PENNY, 1100)],
            date(2025, 6, 12): [(SAP, 3)], date(2026, 2, 19): [(APPLE, 2)]}
        sales = {
            date(2023, 9, 21): (APPLE, D(2)), date(2024, 5, 23): (WORLD, D("12.5")), date(2024, 11, 7): (ORDINARY, D(8)),
            date(2025, 8, 21): (PENNY, D(3500)), date(2026, 1, 15): (COLA, D(10)), date(2026, 7, 9): (SPLIT, D(6))}
        for s, n in orders.get(day, []):
            self.buy(day, s, D(n))
        if day in sales:
            self.sell(day, *sales[day])
        if day == date(2023, 10, 5):  # five for one: four more for each, at no cost
            self.corporate(day, SPLIT, SPLIT.shares * 4)
            SPLIT.shares *= 5
        elif day == date(2024, 4, 18):
            self.convert(day, PREFERENCE, ORDINARY)
        elif day == date(2024, 7, 4):
            self.convert(day, OLD_CO, NEW_CO, OLD_CO.quote(day))
        elif day == date(2024, 8, 1):
            self.corporate(day, SPUN_OFF, D(5))
            SPUN_OFF.shares += 5
        elif day == date(2025, 1, 9):  # ten for one, the other way: the cost stays
            self.corporate(day, FAILED, -FAILED.shares)
            self.corporate(day, FAILED, FAILED.shares / 10)
            FAILED.shares = (FAILED.shares / 10).normalize()
        elif day == date(2025, 10, 2):  # worthless: gone without a sale
            self.corporate(day, FAILED, -FAILED.shares)
            FAILED.shares = FAILED.cost = D(0)
        elif day == date(2026, 6, 18):
            self.money(day, "Withdrawal", "Example Bank withdrawal", D("-1500"))
        elif day == CUSTODY_MOVE:
            self.custody_move(day)

    def run(self) -> tuple[str, dict]:
        for s in SECURITIES:
            s.shares = s.cost = D(0)
        for n in range((LAST - FIRST).days + 1):
            self.day(FIRST + timedelta(days=n))
        newest_first = [line for _, _, line in sorted(self.rows, reverse=True)]
        expected = {
            "rows": len(self.rows), "not_executed": self.cancelled, "sales": self.sales,
            "realised": round(float(self.realised), 6), "distributions": self.distributions,
            "received": float(self.received), "cash": round(float(self.cash), 6),
            "holdings": {s.isin: {"quantity": float(s.shares), "avg_cost": round(float(s.cost / s.shares), 8)}
                         for s in SECURITIES if s.shares}}
        return "\n".join([HEAD, *newest_first]) + "\n", expected


def main() -> None:
    text, expected = Account().run()
    for folder in TARGETS:
        folder.mkdir(parents=True, exist_ok=True)
        (folder / "full_account.csv").write_text(text, encoding="utf-8", newline="\n")
        (folder / "full_account.json").write_text(json.dumps(expected, indent=1) + "\n", encoding="utf-8", newline="\n")
    print(f"{expected['rows']} rows, cash {expected['cash']:.2f}, {len(expected['holdings'])} holdings")


if __name__ == "__main__":
    main()
