# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android dividends (#270), from the desktop's ``tradebot.dividends`` and
``tradebot.brokers.scalable_csv``: the same synthetic export and snapshots, the desktop's answers.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/dividend_goldens.py
"""

from __future__ import annotations

import json
from datetime import date
from pathlib import Path

from tradebot import dividends as dv
from tradebot.brokers.scalable_csv import parse_scalable
from tradebot.fundamentals import Event, Fundamentals, Snapshot

OUT = (Path(__file__).resolve().parents[1]
       / "composeApp/src/commonTest/resources/account/dividends.json")

COLUMNS = ("date", "time", "status", "reference", "description", "assetType", "type", "isin",
           "shares", "price", "amount", "fee", "tax", "currency")
HEADER = ";".join(COLUMNS)
DEFAULTS = {"time": "02:00:00", "status": "Executed", "assetType": "Cash", "shares": "",
            "price": "", "fee": "0,00", "tax": "0,00", "currency": "EUR"}


def row(*fields: str, **cells: str) -> str:
    """One line of the export from (date, reference, description, type, isin, amount); ``cells``
    override the defaults (fee, tax, currency, ...)."""
    given = dict(zip(("date", "reference", "description", "type", "isin", "amount"), fields,
                     strict=True))
    return ";".join({**DEFAULTS, **given, **cells}[c] for c in COLUMNS)


ACME, FUND = "US0000000001", "IE0000000002"
ROWS = [
    row("2024-12-16", "D5", "Acme Corp", "Distribution", ACME, "1.234,50", tax="-185,18"),
    row("2024-11-20", "R1", "Fund", "Reinvestment_Distribution", FUND, "-10,00", 
        assetType="Security", shares="0,5", price="20,00"),
    row("2024-11-20", "D4", "Fund", "Distribution", FUND, "10,00"),
    row("2024-09-16", "D3", "Acme Corp", "Distribution", ACME, "40,00", fee="0,50", tax="6,00"),
    row("2024-09-10", "D9", "Acme Corp", "Distribution", ACME, "99,00", status="Pending"),
    row("2024-06-17", "D2", "Acme Corp", "Dividend", ACME, "40,00", tax="6,00"),
    row("2024-06-01", "B1", "Acme Corp", "Buy", ACME, "-3.000,00", fee="0,99", tax="",
        assetType="Security", shares="100", price="30,00", time="09:00:00"),
    row("2024-02-29", "D0", "Acme Corp", "Distribution", ACME, "12,00", tax="1,80", currency="USD"),
    row("2023-12-15", "D1", "Acme Corp", "Distribution", ACME, "35,00", tax="5,25"),
    row("2023-07-31", "DEP", "Deposit", "Deposit", "", "5.000,00", tax=""),
]


def snapshots() -> dict[str, Snapshot]:
    def ev(d, v, kind="dividend"):
        return Event(date.fromisoformat(d), kind, "", v)

    quarterly = [ev("2024-02-09", 0.24), ev("2024-05-10", 0.25), ev("2024-08-12", 0.25),
                 ev("2024-11-08", 0.25)]
    return {
        "QTR": Snapshot("QTR", Fundamentals(currency="USD"),
                        [*quarterly, ev("2024-10-30", None, "earnings"),
                         ev("2025-01-29", None, "earnings")]),
        "ANN": Snapshot("ANN", Fundamentals(currency="USD"),
                        [*quarterly, ev("2025-02-07", 0.25), ev("2025-05-09", None)],
                        dividend_pay=date(2025, 5, 15)),
        "OLDPAY": Snapshot("OLDPAY", Fundamentals(currency="EUR"),
                           [*quarterly, ev("2025-03-10", 0.26)], dividend_pay=date(2025, 2, 14)),
        "MONTHLY": Snapshot("MONTHLY", Fundamentals(currency="USD"),
                            [ev(f"2024-{m:02d}-28", 0.2685) for m in range(6, 13)]
                            + [ev("2025-01-30", 0.2685), ev("2025-02-27", 0.2685)]),
        "ONCE": Snapshot("ONCE", Fundamentals(currency="EUR"), [ev("2024-11-08", 0.25)]),
        "NONE": Snapshot("NONE", Fundamentals(currency="EUR"), []),
        "TIE": Snapshot("TIE", Fundamentals(currency="EUR"),
                        [ev("2024-01-01", 1.0), ev("2024-01-31", 1.0), ev("2024-03-01", 1.0),
                         ev("2024-03-31", 1.0)]),  # gaps 30, 30, 30: estimate steps 30 days
        "HALF": Snapshot("HALF", Fundamentals(currency="EUR"),
                         [ev("2024-01-01", 2.0), ev("2024-04-01", 2.0), ev("2024-07-01", 2.0),
                          ev("2024-09-30", 2.0), ev("2024-12-31", 2.0)]),  # median 90.5 -> 90
    }


TRADES = [
    row("2024-09-02", "S2", "Acme Corp", "Sell", ACME, "4.500,00", fee="0,99", 
        assetType="Security", shares="100", price="45,00", time="09:00:00"),
    row("2024-05-04", "T2", "Acme Corp", "Security transfer", ACME, "1.000,00", 
        assetType="Security", shares="20", time="09:00:00"),
    row("2024-05-03", "T1", "Acme Corp", "Security transfer", ACME, "-1.000,00", 
        assetType="Security", shares="-20", time="09:00:00"),
    row("2024-03-01", "B2", "Acme Corp", "Savings plan", ACME, "-1.550,00", 
        assetType="Security", shares="50", price="31,00", time="09:00:00"),
    row("2024-01-10", "B1", "Acme Corp", "Buy", ACME, "-1.500,00", fee="0,99", 
        assetType="Security", shares="50", price="30,00", time="09:00:00"),
    row("2023-06-01", "B3", "Fund", "Buy", FUND, "-100,00", fee="0,99", 
        assetType="Security", shares="10", price="10,00", time="09:00:00"),
    row("2023-01-02", "X1", "Gone Co", "Buy", "US0000000009", "-50,00", 
        assetType="Security", shares="5", price="10,00", time="09:00:00"),
    row("2023-01-02", "C1", "Gone Co", "Corporate action", "US0000000009", "0,00",
        assetType="Security", shares="-5", time="10:00:00"),
    row("2023-01-02", "Z1", "Odd", "Something new", "US0000000010", "0,00", 
        assetType="Security", shares="1", time="11:00:00"),
]


def yearly(first, values, symbol, currency="USD"):
    events = [Event(date(first + i, 6, 1), "dividend", "", v) for i, v in enumerate(values) if v]
    return Snapshot(symbol, Fundamentals(currency=currency), events)


def history_goldens(dists):
    text = "\n".join([HEADER, *TRADES]) + "\n"
    changes = dv.share_changes(parse_scalable(text))
    snaps = {"ACME": snapshots()["QTR"],
             "FUND": yearly(2020, [0.5, 0.6, 0.7, 0.8, 0.9], "FUND", "EUR")}
    tickers = {ACME: "ACME", FUND: "FUND"}
    ents = dv.entitlements(changes, tickers, snaps, date(2025, 3, 1))
    today = date(2026, 11, 30)
    growths = {"G": dv.growth(yearly(2008, [1.07 ** i for i in range(19)], "G"), today),
               "CUT": dv.growth(yearly(2015, [1, 1.1, 1.2, 0, 1.0, 1.1, 1.2, 1.3, 1.4, 1.5, 1.6],
                                       "CUT"), today),
               "SHORT": dv.growth(yearly(2021, [2, 2.1, 2.2, 2.3, 2.4], "SHORT"), today)}
    income = {"G": 300.0, "CUT": 100.0, "SHORT": 50.0, "NONE": 20.0}
    return {
        "trades": text,
        "changes": [[c.day.isoformat(), c.isin, c.name, c.shares] for c in changes],
        "shares_on": [[i, d, dv.shares_on(changes, i, date.fromisoformat(d))]
                      for i in (ACME, FUND) for d in ("2024-01-10", "2024-01-11", "2024-05-04",
                                                     "2024-05-05", "2024-12-01")],
        "entitlements": [[e.day.isoformat(), e.isin, e.symbol, e.name, e.shares, e.per_share,
                          e.currency, e.amount] for e in ents],
        "unresolved": dv.unresolved(changes, tickers, snaps),
        "history": [[r.year, r.entitled, r.received_gross, r.received_net]
                    for r in dv.history(ents, dists)],
        "growth": {s: {"dps": {str(y): v for y, v in g.dps.items()},
                       "rates": {str(n): r for n, r in g.rates.items()},
                       "yearly": {str(y): v for y, v in g.yearly.items()}}
                   for s, g in growths.items()},
        "average": {str(n): dv.average_growth(growths.values(), income, n) for n in dv.PERIODS},
        "projection": {str(n): (lambda p: {"years": [[y.year, y.total, y.by_symbol] for y in p[0]],
                                           "assumed": p[1]})(
                           dv.projection(income, growths, n, years=5, today=today))
                       for n in dv.PERIODS},
        "growth_snapshots": "yearly(first, values) at 1 June; see history_goldens()",
    }


def payment_goldens():
    """The single payments (#462): bookings matched to ex-dates, what is still expected, and the sums by holding and month."""
    today = date(2025, 8, 1)
    ev = lambda d, v: Event(date.fromisoformat(d), "dividend", "", v)  # noqa: E731
    snaps = {
        "ACME": Snapshot("ACME", Fundamentals(currency="EUR", name="Acme Corp"),
                         [ev(d, 0.5) for d in ("2024-07-10", "2024-10-10", "2025-01-10", "2025-04-10", "2025-07-10")],
                         dividend_pay=date(2025, 8, 14)),
        "MON": Snapshot("MON", Fundamentals(currency="EUR", name="Monthly"), [ev(f"2025-{m:02d}-05", 0.1) for m in range(1, 8)]),
        "ANNOUNCED": Snapshot("ANNOUNCED", Fundamentals(currency="EUR", name="Known"),
                              [ev("2025-02-07", 0.25), ev("2025-05-09", 0.25), ev("2025-08-08", 0.3)], dividend_pay=date(2025, 8, 20)),
        "NOTHING": Snapshot("NOTHING", Fundamentals(currency="EUR"), []),
    }
    dist = lambda d, isin, name, net, tax, cur="EUR": dv.Distribution(date.fromisoformat(d), isin, name, net, tax, 0.0, cur)  # noqa: E731
    dists = [dist("2024-07-24", "I1", "Acme Corp", 8.0, 2.0), dist("2024-10-24", "I1", "Acme Corp", 8.0, 2.0),
             dist("2025-01-24", "I1", "Acme Corp", 15.0, 5.0), dist("2025-04-24", "I1", "Acme Corp", 14.0, 6.0),
             dist("2024-05-02", "I9", "Sold Co", 30.0, 0.0), dist("2025-05-20", "I2", "Monthly", 77.0, 0.0),
             dist("2025-06-20", "I3", "Known", 4.0, 1.0)]
    ents = [dv.Entitlement(e.day, "I1", "ACME", "Acme Corp", 20 if e.day.year == 2024 else 40, 0.5, "EUR") for e in snaps["ACME"].events]
    tickers = {"I1": "ACME", "I2": "MON", "I3": "ANNOUNCED"}
    held = [("ACME", 30), ("ACME", 10), ("MON", 100), ("ANNOUNCED", 10), ("NOTHING", 5), ("UNKNOWN", 5)]
    paid = dv.received_payments(dists, tickers, ents)
    due = dv.expected_payments(held, snaps, paid, today)
    row = lambda p: [p.day.isoformat(), p.key, p.name, p.gross, p.net, p.currency, p.shares, p.per_share, p.expected]  # noqa: E731
    every = paid + due
    return {
        "today": today.isoformat(),
        "snapshots": {s: [x.fundamentals.name, [[e.day.isoformat(), e.value] for e in x.events], x.dividend_pay and x.dividend_pay.isoformat()]
                      for s, x in snaps.items()},
        "dists": [[d.day.isoformat(), d.isin, d.name, d.paid, d.tax, d.fee, d.currency] for d in dists],
        "ents": [[e.day.isoformat(), e.isin, e.symbol, e.name, e.shares, e.per_share, e.currency] for e in ents],
        "tickers": tickers, "held": held,
        "received": [row(p) for p in paid], "expected": [row(p) for p in due],
        "expected_ex": [row(p) for p in dv.expected_payments(held, snaps, (), today, by_ex_date=True)],
        "payers": [[y, g, [[h.key, h.name, h.count, h.gross, h.net, h.expected, h.before] for h in dv.payers(every, y, today, g)]]
                   for y in (None, 2024, 2025) for g in (False, True)],
        "bars": [[y, [[s, {k: list(v) for k, v in p.items()}] for s, p in dv.bar_parts(every, y, False)]] for y in (None, 2024, 2025)],
        "before": [[y, dv.paid_before(every, y, today, False)] for y in (2024, 2025, 2026)],
    }


def nxt(n):
    return None if n is None else [n.ex_day.isoformat(), n.pay_day and n.pay_day.isoformat(),
                                   n.per_share, n.estimated]


def main():
    text = "\ufeff" + "\n".join([HEADER, *ROWS]) + "\n"
    dists = dv.distributions(parse_scalable(text))
    snaps = snapshots()
    days = ["2025-03-01", "2025-09-01", "2025-01-15", "2024-12-31"]
    out = {
        "export": text,
        "distributions": [[d.day.isoformat(), d.isin, d.name, d.gross, d.tax, d.fee, d.currency,
                           d.net] for d in dists],
        "received": {by: [[r.key, r.currency, r.gross, r.tax, r.net, r.count]
                          for r in dv.received_by(dists, by)]
                     for by in ("month", "year", "holding")},
        "so_far": {d: list(dv.received_so_far(dists, date.fromisoformat(d)))
                   for d in ("2024-09-16", "2024-12-31", "2025-02-28", "2024-02-29", "2024-03-01")},
        "next": {day: {s: nxt(dv.next_dividend(snap, date.fromisoformat(day)))
                       for s, snap in snaps.items()} for day in days},
        "upcoming": [[u.symbol, u.shares, u.currency, u.amount, *nxt(u.next)]
                     for u in dv.upcoming([(s, 10.0) for s in snaps], snaps,
                                          date.fromisoformat("2025-03-01"), days=120)],
        "calendar": [[r.day.isoformat(), r.symbol, r.kind, r.per_share, r.currency, r.estimated,
                      r.label]
                     for r in dv.calendar_rows(snaps, date(2024, 10, 1), date(2025, 6, 30),
                                               date(2025, 3, 1),
                                               kinds=("dividends", "earnings"))],
    }
    out |= history_goldens(dists)
    out["payments"] = payment_goldens()
    OUT.write_text(json.dumps(out, indent=1) + "\n", encoding="utf-8")
    print(f"wrote {OUT}: {len(dists)} distributions, {len(out['calendar'])} calendar rows")


if __name__ == "__main__":
    main()
