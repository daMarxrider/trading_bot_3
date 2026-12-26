# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android Start page (#440), from the desktop code.

Run from the repository root with the desktop venv:

    TZ=UTC PYTHONPATH=$PWD/src .venv/bin/python android/tools/start_goldens.py

Writes ``composeApp/src/commonTest/resources/data/start.json``: made-up answers of the quote list with what the desktop
reads from them, and its sentences and figures.
"""

from __future__ import annotations

import json
import os
import time
from pathlib import Path

os.environ["TZ"] = "UTC"  # the time an exchange opens is told in local time
time.tzset()

from tradebot import markets as mk  # noqa: E402

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/data/start.json"
NOW = 1_798_200_000.0


def answer(symbol, price=110.0, closes=(90.0, 100.0, 110.0), change=10.0, hours=(NOW - 3600, NOW + 3600), **meta) -> dict:
    return {"symbol": symbol, "response": [{"meta": {
        "regularMarketPrice": price, "regularMarketChangePercent": change, "regularMarketTime": NOW, "shortName": "Source's name",
        "exchangeTimezoneName": "Europe/Berlin", "currentTradingPeriod": {"regular": {"start": hours[0], "end": hours[1]}}, **meta},
        "indicators": {"quote": [{"close": list(closes)}]}}]}


ANSWERS = [
    answer("^GDAXI"), answer("RUNNING", 111.0, (90.0, 100.0, None)), answer("HOLE", 111.5, (90.0, None, 110.0)), answer("NOCHANGE", change=None),
    answer("ONE", closes=(110.0,), change=None), answer("LONG", closes=[100 + i for i in range(60)]), answer("NOPRICE", price=None), answer("ZERO", price=0.0),
    {"symbol": "EMPTY", "response": []}, answer("NOHOURS", currentTradingPeriod=None),
]
#: changes of the first markets, and their hours
WORLDS = [([0.01] * 11, (NOW - 1, NOW + 1)), ([0.01] * 9 + [-0.01] * 2, (NOW + 7200, NOW + 9000)), ([-0.01] * 7 + [0.02] * 4, (1, 2)),
          ([0.01, -0.01, 0.0], (NOW - 1, NOW + 1)), ([0.01], (NOW - 1, NOW + 1)), ([0.01, 0.01], (NOW - 1, NOW)), ([None], (NOW, NOW + 1)), ([], (0, 0)),
          ([-0.5] * 5, (NOW - 9, NOW + 9))]
TEXTS = [("^GSPC", 7430.93, 0.0071), ("SI=F", 42.42, -0.0232), ("EURUSD=X", 1.06752, 0.0004), ("USDJPY=X", 157.123, -0.0126), ("PEPE/USDT", 0.00000396, None),
         ("DOGE/USDT", 0.1234567, 0.0), ("^TNX", 5.03, 0.006), ("^TNX", 5.03, 0.0), ("^TNX", 4.9, -0.0123), ("BTC-USD", 50068.4, 0.10049), ("AAPL", 999.994, -0.00049)]
MOVES = [0.01, 0.05, -0.02, 0.03, -0.09, 0.0, 0.02, -0.01, -0.04, None]


def quote(q: mk.Quote | None):
    return q and {"name": q.name, "price": q.price, "change": q.change, "opens": q.opens, "closes": q.closes, "points": list(q.points)}


def world(changes, hours) -> dict:
    o = mk.Overview({p.symbol: mk.Quote(p.symbol, p.name, 1.0, c, None, *hours) for p, c in zip(mk.PLACES, changes)})
    return {"changes": changes, "opens": hours[0], "closes": hours[1], "headline": mk.headline(o), "hours": mk.hours(o, NOW)}


def text(symbol, price, change) -> dict:
    q = mk.Quote(symbol, symbol, price, change)
    return {"symbol": symbol, "price": price, "change": change, "price_text": mk.price_text(q), "change_text": mk.change_text(q)}


def main() -> None:
    data = {
        "now": NOW, "places": [[p.symbol, p.name, p.city, *p.at] for p in mk.PLACES], "funds": mk.FUNDS, "land": len(mk.land()),
        "land_sum": [sum(x for x, _ in mk.land()), sum(y for _, y in mk.land())],
        "answers": [{"raw": a, "expected": quote(mk.parse_quote(a, "DAX" if a["symbol"] == "^GDAXI" else ""))} for a in ANSWERS],
        "worlds": [world(*w) for w in WORLDS], "texts": [text(*t) for t in TEXTS],
        "movers": {"changes": MOVES, "expected": [q.change for q in mk.pick_movers([mk.Quote(str(i), "", 1.0, c) for i, c in enumerate(MOVES)])]},
    }
    OUT.write_text(json.dumps(data, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"{OUT}: {len(data['answers'])} answers, {len(data['worlds'])} worlds, {len(data['texts'])} texts")


if __name__ == "__main__":
    main()
