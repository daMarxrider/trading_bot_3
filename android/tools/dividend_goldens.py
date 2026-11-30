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


def row(day: str, ref: str, name: str, kind: str, isin: str, amount: str, **cells: str) -> str:
    """One line of the export; ``cells`` override the defaults (fee, tax, currency, ...)."""
    given = {"date": day, "reference": ref, "description": name, "type": kind, "isin": isin,
             "amount": amount}
    return ";".join({**DEFAULTS, **given, **cells}[c] for c in COLUMNS)


ACME, FUND = "US0000000001", "IE0000000002"
ROWS = [
    row("2024-12-16", "D5", "Acme Corp", "Distribution", ACME, "1.234,50", tax="-185,18"),
    row("2024-11-20", "R1", "Fund", "Reinvestment_Distribution", FUND, "-10,00", assetType="Security",
        shares="0,5", price="20,00"),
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
    OUT.write_text(json.dumps(out, indent=1) + "\n", encoding="utf-8")
    print(f"wrote {OUT}: {len(dists)} distributions, {len(out['calendar'])} calendar rows")


if __name__ == "__main__":
    main()
