# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android Heat map (#452), from the desktop code.

Run from the repository root with the desktop venv:

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/heatmap_goldens.py

Writes ``composeApp/src/commonTest/resources/data/heatmap.json``: made-up answers of Yahoo's screener and quote list with
what the desktop makes of them, its texts, its fields and its lists of countries, sectors and categories. No network.
"""

from __future__ import annotations

import json
from dataclasses import asdict
from datetime import date, datetime, timedelta, timezone
from pathlib import Path

from tradebot import heatmap as hm
from tradebot import universes
from tradebot.gui import heatmap as page
from tradebot.treemap import squarify

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/data/heatmap.json"
NOW = 1_798_150_000.0
DAY = 86400
RATES = {"USD": 1.0, "EUR": 1.25, "GBP": 1.5, "JPY": 0.0078125, "TWD": 0.03125, "KRW": 0.00078125, "HKD": 0.125}


def row(symbol, cap, name=None, board=None, currency="USD", price=100.0, usual=1e6, change=1.25, **more) -> dict:
    return {"symbol": symbol, "longName": name or f"{symbol} Works", "messageBoardId": board or f"b-{symbol}", "currency": currency, "marketCap": cap,
            "regularMarketPrice": price, "regularMarketVolume": usual, "averageDailyVolume3Month": usual * 2, "regularMarketTime": NOW,
            "regularMarketChangePercent": change, "regularMarketOpen": 102.0, "regularMarketPreviousClose": 100.0, **more}


#: (country, sector) -> rows, with every trap the desktop knows
FOUND = {
    ("us", "technology"): [
        row("AAPL", 5e12, "Apple Inc.", "apple", usual=5e7), row("TSM", 2e12, "Taiwan Semiconductor", "tsmc", usual=1e7),
        row("GOOGL", 3.6e12, "Alphabet Inc.", "alphabet", usual=3e7), row("GOOG", 3.5e12, "Alphabet Inc.", "alphabet", usual=2e7),
        row("PREF", None, usual=1e8), row("NOVOL", 9e10, regularMarketVolume=0), row("NOOPEN", 8e10, regularMarketOpen=None, displayName="  No   Open "),
        row("LATE", 7e10, postMarketChangePercent=-0.5, preMarketChangePercent=0.25), row("NOCHG", 6e10, change=None)],
    ("us", "consumer_defensive"): [row("MO", 13e10, "Altria Group, Inc.", "one", usual=8e6)],
    ("de", "consumer_defensive"): [row("PHM7.DE", 10e10, "Altria Group, Inc.", "two", "EUR", usual=2e4)],
    ("de", "technology"): [row("APC.DE", 4e12, "Apple Inc.", "apple", "EUR", usual=2e4), row("SAP.DE", 2e11, "SAP SE", currency="EUR"),
                           row("TSFA.DE", 1.6e12, "Taiwan Semiconductor", "tsmc", "EUR", usual=2e5), row("OLD.DE", 1e11, currency="EUR", regularMarketTime=NOW - 30 * DAY)],
    ("tw", "technology"): [row("2330.TW", 6e13, "Taiwan Semiconductor", "tsmc", "TWD", 2300.0, 5e6)],
    ("gb", "healthcare"): [row("AZN.L", 2e11, "AstraZeneca PLC", currency="GBp", price=12_000.0), row("0Q16.L", 4e11, "Bank of America", currency="USD")],
    ("gb", "industrials"): [row("HLMA.L", None, "Halma plc", currency="GBp", price=4000.0), row("SOME.L", None, currency="GBp", shortName="SOME-HDR"),
                            row("TINY.L", None, currency="GBp", usual=10)],
    ("jp", "industrials"): [row("6857.T", 1e13, "Advantest Corporation", currency="JPY", price=9000.0), row("6501.T", 2e13, "Hitachi, Ltd.", currency="JPY"),
                            row("8001.T", 3e13, "Bank of Somewhere Ltd.", currency="JPY"), row("8002.T", 2e13, "Smith & Sons Holdings", currency="JPY"), row("9999.T", 1e13, "The Company", currency="JPY")],
    ("hk", "industrials"): [row("0001.HK", 4e11, "CK Hutchison Holdings Limited", currency="HKD"), row("UNKNOWN.HK", 4e11, currency="XYZ"), row("IDLE.HK", 4e13, currency="HKD", usual=20)],
}
SHARES = {"HLMA.L": 4e8}
#: where companies are said to be at home: nowhere yet, as the desktop learns it, and a home that isn't in the lists
HOMES = [{}, None, {"apple": "de", "b-SAP.DE": "fr"}]
FUNDS = [{**row("VTI", None), "netAssets": 1.7e12, "quoteType": "ETF"}, {**row("EMPTY", 5e9), "netAssets": None, "quoteType": "ETF"}]


def spark(symbol, stamps, closes, price, zone="America/New_York", offset=-18000, before=None) -> dict:
    return {"symbol": symbol, "response": [{"timestamp": stamps, "indicators": {"quote": [{"close": closes}]}, "meta": {
        "regularMarketPrice": price, "exchangeTimezoneName": zone, "gmtoffset": offset, "chartPreviousClose": before}}]}


def days(first: date, last: date, hour: int) -> list[float]:
    return [datetime(d.year, d.month, d.day, hour, 30, tzinfo=timezone.utc).timestamp() for d in (first + timedelta(i) for i in range((last - first).days + 1)) if d.weekday() < 5]


def sparks() -> list[dict]:
    year, month = days(date(2025, 12, 24), date(2026, 12, 24), 14), days(date(2026, 11, 24), date(2026, 12, 24), 0)
    rising, short = [100 + i / 4 for i in range(len(year))], days(date(2025, 12, 26), date(2026, 12, 24), 14)
    leap = days(date(2025, 3, 31), date(2026, 3, 31), 14)
    return [spark("YEAR", year, rising, 190.0), spark("RUNNING", year, rising[:-1] + [None], 190.0), spark("HOLE", month, [50.0, None, *([60.0] * (len(month) - 2))], 66.0, "Asia/Tokyo", 32400),
            spark("HOLIDAY", short, [50.0] * len(short), 100.0, before=80.0), spark("LEAP", leap, [10 + i / 8 for i in range(len(leap))], 50.0), spark("NOPRICE", month, [1.0] * len(month), None)]


def changes(result: dict) -> dict | None:
    hm.http_json = lambda *_: {"spark": {"result": [result]}}  # the seam the desktop's tests replace too
    return hm._yahoo_changes([result["symbol"]]).get(result["symbol"])


def picked(homes: dict | None) -> dict:
    listings = hm._listings(FOUND, RATES, SHARES)
    if homes is None:
        homes = hm.one_each(listings, {})[1]
    tiles, learnt = hm.one_each(listings, homes)
    return {"homes": homes, "tiles": [asdict(t) for t in tiles], "learnt": learnt}


def main() -> None:
    fields = [([5.0, 3.0, 2.0, 1.0, 1.0, 0.5], (300, 200)), ([1.0], (10, 20)), ([1.0] * 7, (358, 626)), ([60.0, 20.0, 9.0, 4.0, 1.0, 0.01], (700, 150)), ([3.0, 2.0], (0, 10))]
    money = [None, 0.0, 950.0, 1_234_567.0, 12_345_678.0, 9.94e9, 377e9, 2.099e12, 41e12]
    figures = [(None, "1d"), (0.0123, "1d"), (-0.0123, "1w"), (0.0004, "1d"), (-0.0004, "1d"), (0.0, "1y"), (1.5, "1y"), (12.345, "1y"), (-0.9, "1y"), (1.26, "rvol"), (0.31, "rvol")]
    whole = hm.HeatMap(tuple(hm.Tile(**t) for t in picked({})["tiles"]), NOW)
    data = {
        "countries": hm.COUNTRIES, "exchanges": {k: list(v) for k, v in hm.EXCHANGES.items()}, "sectors": hm.SECTORS, "sector_names": hm._SECTOR_NAMES, "etf_kinds": hm.ETF_KINDS,
        "etf_categories": hm.ETF_CATEGORIES, "etf_bets": hm.ETF_BETS, "etf_exchanges": hm.ETF_EXCHANGES, "labels": hm.LABELS, "currencies": hm.CURRENCIES,
        "stablecoins": sorted(universes.STABLECOINS), "periods": hm.PERIODS, "colours": list(hm.COLOURS), "full": page.FULL, "shows": [s.key for s in hm.SHOWS],
        "found": [{"country": c, "sector": s, "rows": rows} for (c, s), rows in FOUND.items()], "rates": RATES, "shares": SHARES, "picked": [picked(h) for h in HOMES],
        "asked": sorted(r["symbol"] for r in FOUND["gb", "industrials"] if hm._usual(r, RATES) >= hm.WORTH_ASKING and "HDR" not in str(r.get("shortName"))),
        "funds": [{"row": r, "tile": (t := hm._tile(r, "stocks", "us", {"USD": 1.0})) and asdict(t)} for r in FUNDS],
        "sparks": [{"raw": s, "changes": changes(s)} for s in sparks()],
        "world": [asdict(s) for s in hm._sectors(whole)],
        "fields": [{"values": v, "size": size, "boxes": squarify(v, (0, 0, *size))} for v, size in fields],
        "money": [[m, page.money_text(m)] for m in money], "figures": [[v, c, page.figure_text(v, c), page.direction(v, c)] for v, c in figures],
    }
    OUT.write_text(json.dumps(data, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"{OUT}: {len(data['picked'])} maps, {len(data['sparks'])} histories, {OUT.stat().st_size} bytes")


if __name__ == "__main__":
    main()
