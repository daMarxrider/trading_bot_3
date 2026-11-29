# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android economic calendar and fundamentals formatting (#234), from the desktop code.

Run from the repository root with the desktop venv:

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/calendar_goldens.py

Writes ``composeApp/src/commonTest/resources/data/calendar.json``: release kinds of sample titles, the US jobs
report day of every month 2024-2027, the scheduled events of 2026, a parsed sample feed (with holiday rows and
time zones), event descriptions, and the number formats (``{:g}``, ``{:.4g}``, ``format_value``).
"""

from __future__ import annotations

import json
from datetime import date
from pathlib import Path

from tradebot import economic, fundamentals

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/data/calendar.json"

TITLES = ["FOMC Statement", "Federal Funds Rate", "Main Refinancing Rate", "Cash Rate", "Official Bank Rate",
          "CPI m/m", "Core CPI y/y", "Consumer Price Index", "Inflation Rate", "Non-Farm Employment Change",
          "Unemployment Rate", "ADP Non-Farm Employment Change", "Employment Change", "Retail Sales m/m",
          "GDP q/q", "Monetary Policy Report", "OPEC Meetings", "ISM Manufacturing PMI"]

FEED = [
    {"title": "CPI m/m", "country": "USD", "date": "2026-11-12T08:30:00-05:00", "impact": "High", "forecast": "0.3%",
     "previous": "0.2%"},
    {"title": "Bank Holiday", "country": "JPY", "date": "2026-11-23T00:00:00-05:00", "impact": "Holiday"},
    {"title": "Cash Rate", "country": "AUD", "date": "2026-12-01T03:30:00Z", "impact": "High", "forecast": "3.60%"},
    {"title": "German Ifo", "country": "EUR", "date": "2026-11-24T09:00:00+01:00", "impact": "Medium"},
    {"title": "Retail Sales", "country": "GBP", "date": "2026-11-21T07:00:00", "impact": "Low", "previous": None},
    {"title": "", "country": "USD", "date": "2026-11-21T07:00:00Z", "impact": "High"},
    {"title": "No date", "country": "USD", "impact": "High"},
]

NUMBERS = [4.0, 0.25, 0.2405, 1.5, 2.0 / 3.0, 10.0, 0.000123456, 12345.678, 0.5]
VALUES = [("pe", 21.43), ("profit_margin", 0.2531), ("revenue_growth", -0.042), ("market_cap", 2.95e12),
          ("market_cap", 5.5e7), ("dividend_yield", 0.0049), ("pe", None)]


def event(e: economic.EconEvent) -> dict:
    return {"time": int(e.time.timestamp() * 1000), "title": e.title, "country": e.country, "impact": e.impact,
            "kind": e.kind, "forecast": e.forecast, "previous": e.previous, "approx": e.approx,
            "describe": economic.format_event(e)}


def main() -> None:
    out = {
        "classify": {t: economic.classify(t) for t in TITLES},
        "jobs": {f"{y}-{m:02d}": economic.jobs_report_day(y, m).isoformat() for y in range(2024, 2028) for m in range(1, 13)},
        "scheduled_2026": [event(e) for e in economic.scheduled(date(2026, 1, 1), date(2026, 12, 31))],
        "feed": FEED,
        "parsed": [event(e) for e in economic.parse_feed(FEED)],
        "g": {repr(v): format(v, "g") for v in NUMBERS},
        "g4": {repr(v): format(v, ".4g") for v in NUMBERS},
        "values": [[n, v, fundamentals.format_value(n, v)] for n, v in VALUES],
    }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out, indent=1) + "\n", encoding="utf-8")
    print(f"wrote {OUT}")


if __name__ == "__main__":
    main()
