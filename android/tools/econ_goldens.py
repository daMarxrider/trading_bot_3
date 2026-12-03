#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Writes ``resources/data/econ.json`` for the Android ``EconDetailTest``: the desktop's
``econ_detail`` answers for fixed inputs. Run from the repository root:
``PYTHONPATH=src python android/tools/econ_goldens.py``."""

import json
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pandas as pd

from tradebot import econ_detail as d
from tradebot.economic import EconEvent

OUT = Path(__file__).parent.parent / "composeApp/src/commonTest/resources/data/econ.json"
TITLES = ("CPI m/m", "Core CPI y/y", "Core PPI m/m", "Core PCE Price Index m/m", "FOMC Statement",
          "Official Bank Rate", "ADP Non-Farm Employment Change", "Non-Farm Employment Change",
          "Unemployment Claims", "Unemployment Rate", "Average Hourly Earnings m/m",
          "ISM Services PMI", "Prelim GDP q/q", "Retail Sales m/m", "President Speaks")


def ms(t):
    return int(t.timestamp() * 1000)


def at(y, m, day, h=13, minute=30):
    return datetime(y, m, day, h, minute, tzinfo=UTC)


def event(e):
    return {"time": ms(e.time), "title": e.title, "country": e.country, "forecast": e.forecast}


def main():
    values = {
        "CES0000000001": {f"2026-{m:02d}": 158_000.0 + m * m * 7 for m in range(4, 11)},
        "LNS14000000": {"2026-09": 4.2, "2026-10": 4.1},
        "CUSR0000SA0": {"2026-08": 335.0, "2026-09": 336.298, "2026-10": 337.476},
        "CUUR0000SA0": {"2025-10": 326.0, "2026-10": 337.511},
        "TOTAL": {"2026-10": 4.0, "2026-11": 3.7},
    }
    now = at(2026, 12, 3, 15, 50)
    nfp = EconEvent(at(2026, 12, 4), "Non-Farm Employment Change", "USD", forecast="92K")
    ism = EconEvent(at(2026, 12, 2, 15, 0), "ISM Services PMI", "USD", forecast="52.1")
    stored = [EconEvent(at(2026, 11, 6), nfp.title, "USD", forecast="130K"),
              EconEvent(at(2026, 11, 4, 15, 0), ism.title, "USD", forecast="51.0"), ism, nfp]
    releases = [stored[0], nfp,
                EconEvent(at(2026, 11, 12), "CPI m/m", "USD", forecast="0.3%"),
                EconEvent(at(2026, 11, 12), "CPI y/y", "USD", forecast="3.5%"),
                EconEvent(at(2026, 11, 6), "Unemployment Rate", "USD", forecast="4.2%"),
                EconEvent(at(2026, 11, 30, 10, 0), "CPI Flash Estimate y/y", "EUR", forecast="3.9%"),
                EconEvent(at(2026, 11, 18, 10, 0), "Final CPI y/y", "EUR", forecast="4.0%"), ism]
    figures = []
    for e in releases:
        series = d.series_for(e)
        value = d.actual(e, values, now)
        unit = series.unit if series else ""
        diff = d.surprise(value, e.forecast, unit)
        figures.append({**event(e), "actual": d.text(value, unit),
                        "surprise": d.surprise_text(diff, unit)})
    index = pd.date_range("2026-11-05 20:30", periods=1, tz="UTC").append(
        pd.date_range("2026-11-06 14:30", periods=40, freq="h", tz="UTC"))
    candles = pd.DataFrame({"open": [100.0 + i % 7 for i in range(41)],
                            "close": [100.0 + (i * 3) % 11 for i in range(41)]}, index=index)
    times = [at(2026, 11, 6), at(2026, 11, 7, 3, 0), at(2026, 10, 1)]
    golden = {
        "topics": {t: d.topic(t) for t in TITLES},
        "about": [[t, c, *d.about(t, c)] for t in TITLES for c in ("USD", "EUR", "JPY")],
        "values": values, "now": ms(now), "stored": [event(e) for e in stored],
        "figures": figures,
        "history": [{**event(e), "rows": [[r.month, ms(r.time) if r.time else 0, r.actual,
                                           r.forecast, d.surprise_text(r.diff, "K")]
                                          for r in d.history(e, stored, values, now)]}
                    for e in (nfp, ism)],
        "candles": [[ms(t), r.open, r.close] for t, r in zip(candles.index, candles.itertuples(),
                                                            strict=True)],
        "times": [ms(t) for t in times],
        "moves": [[ms(m.time), m.hour, m.day] for m in d.moves(times, candles)],
        "countdown": [[s, d.countdown(now + timedelta(minutes=s), now)]
                      for s in (-5, 0, 59, 60, 1300, 2879, 2880, 9000)],
    }
    OUT.write_text(json.dumps(golden, indent=1) + "\n", encoding="utf-8")
    print(OUT)


if __name__ == "__main__":
    main()
