# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android Company page (#435), from the desktop code.

Run from the repository root with the desktop venv:

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/company_goldens.py

Writes ``composeApp/src/commonTest/resources/data/company.json``: made-up companies, funds and coins in the raw form
both apps read, with the flow and the questions the desktop makes of them.
"""

from __future__ import annotations

import json
import math
from datetime import date, timedelta
from pathlib import Path

from tradebot import company as co
from tradebot import sec

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/data/company.json"
TODAY = date(2026, 12, 26)
UNITS = {"n": "Number", "$": "Dollars", "%": "Share", "x": "Ratio", "hash": "HashRate"}


def prices(days: int, seed: float, step: int = 1) -> list:
    """A price that wanders in long and short waves; the total return runs a little ahead of it."""
    first = TODAY - timedelta(days=days * step)
    out = []
    for i in range(days):
        v = 100 * math.exp(0.35 * math.sin(i / 170 + seed) + 0.06 * math.sin(i / 9 + seed) + 0.02 * math.sin(i * 1.7) + i / 4000)
        out.append([str(first + timedelta(days=i * step)), round(v, 3), round(v * (0.9 + 0.1 * i / days), 3)])
    return out


def weeks(n: int, f, end=date(2026, 12, 21)) -> list:
    return [[str(end - timedelta(weeks=n - 1 - i)), float(f"{f(i):.7g}")] for i in range(n)]


def year(**f) -> dict:
    return {"sales": 100e9, "cost": 40e9, "selling": 20e9, "research": 10e9, "operating": 30e9, "tax": 6e9, "profit": 24e9,
            "dividends": -8e9, "buybacks": -4e9, "shares": 1.2e9, **f}


COMPANY = {
    "info": {"quoteType": "EQUITY", "longName": "Example AG", "sector": "Technology", "currency": "EUR", "financialCurrency": "EUR",
             "regularMarketPrice": 480.4, "previousClose": 400.0, "trailingPE": 20.4, "forwardPE": 16.0, "priceToSalesTrailing12Months": 5.24,
             "revenueGrowth": 0.132, "earningsGrowth": -0.04, "grossMargins": 0.6, "totalCash": 10e9, "totalDebt": 31.5e9, "freeCashflow": 7e9,
             "dividendRate": 12.0, "payoutRatio": 0.36, "targetLowPrice": 390.0, "targetMeanPrice": 512.3, "targetHighPrice": 600.0,
             "numberOfAnalystOpinions": 27, "marketCap": 218.98e9, "returnOnEquity": 0.18},
    "years": {"2023-12-31": year(sales=70e9 * 3, cost=30e9, gross=40e9, profit=-2e9, operating=-1e9), "2024-12-31": year(sales=80e9, profit=9e9), "2025-12-31": year(minority=-1e9)},
    "prices": prices(1500, 0.3), "dividends": [["2024-05-15", 6.0], ["2025-05-15", 7.0], ["2026-05-15", 8.0]],
    "quarters": [["2027-01-28", 1.5, None], ["2026-10-20", 1.4, 1.6], ["2026-07-21", 1.3, 1.25]],
}
BANK = {"info": {"quoteType": "EQUITY", "longName": "Example Bank plc", "sector": "Financial Services", "currency": "GBp", "financialCurrency": "GBP",
                 "regularMarketPrice": 812.0, "dividendRate": 0.3, "trailingPE": 9.0, "targetMeanPrice": 900.0},
        "years": {"2024-12-31": {"sales": 20e9, "selling": 8e9, "tax": 2e9, "profit": 6e9}, "2025-12-31": {"sales": 22e9, "selling": 9e9, "tax": 2e9, "profit": 7e9, "shares": 5e9}},
        "prices": prices(500, 1.0), "dividends": [["2025-09-01", 14.0], ["2026-09-01", 15.5]]}
LONG = {"info": COMPANY["info"], "prices": prices(400, 0.3), "dividends": [],
        "years": {f"{y}-12-31": year(sales=(40 + 6 * (y - 2015)) * 1e9, profit=(3.1 + y - 2015) * 1e9, price=20.0 + 30 * (y - 2015)) for y in range(2015, 2026)}}
LOSS = {"info": {"quoteType": "EQUITY", "longName": "The Example Motors Inc", "sector": "Industrials", "currency": "USD", "regularMarketPrice": 9.5,
                 "priceToSalesTrailing12Months": 2.1, "totalCash": 6e9, "totalDebt": 5e9, "freeCashflow": -2e9},
        "years": {"2025-12-31": year(sales=5e9, cost=6e9, operating=-4e9, profit=-4.2e9, tax=-1e8, dividends=0, buybacks=0)}, "prices": prices(120, 2.0)}
FUND = {"info": {"quoteType": "ETF", "currency": "USD", "longName": "Example World ETF", "regularMarketPrice": 50.0, "previousClose": 49.6, "navPrice": 49.9,
                 "netExpenseRatio": 0.2, "totalAssets": 3.2e9, "fundFamily": "Example Funds", "category": "Large Blend", "bid": 49.98, "ask": 50.02,
                 "averageVolume": 1.5e6, "fundInceptionDate": 727660800},
        "fund": {"classes": {"stockPosition": 0.9, "bondPosition": 0.0, "cashPosition": 0.1},
                 "sectors": {"technology": 0.6, "energy": 0.39, "utilities": 0.01}, "ratings": {"us_government": 0.0},
                 "holdings": [["AAPL", "Apple Inc", 0.09], ["GOOGL", "Alphabet Inc Class A", 0.06]],
                 "averages": {"earnings": 22.23, "book": 4.9, "category earnings": 25.0}},
        "prices": prices(1500, 0.6), "dividends": [["2025-03-15", 0.3], ["2026-03-15", 0.31], ["2026-09-15", 0.35]]}
BONDS = {"info": {"quoteType": "ETF", "currency": "USD", "longName": "Example Bond ETF", "regularMarketPrice": 100.0, "netExpenseRatio": 0.1},
         "fund": {"classes": {"bondPosition": 0.99, "cashPosition": 0.01}, "sectors": {}, "ratings": {"aaa": 0.7, "bbb": 0.25, "b": 0.05}, "holdings": []},
         "prices": prices(900, 0.1), "dividends": []}
NOTE = {"info": {"quoteType": "EQUITY", "currency": "EUR", "shortName": "Gold note", "regularMarketPrice": 98.0}, "prices": prices(400, 0.2)}
COIN = {"info": {"quoteType": "CRYPTOCURRENCY", "name": "Example Coin", "longName": "Example Coin USD", "currency": "USD", "regularMarketPrice": 50000.0,
                 "marketCap": 1e12, "volume24Hr": 25e9, "circulatingSupply": 20e6, "totalSupply": 20e6, "maxSupply": 21e6, "startDate": 1278979200},
        "prices": prices(1500, 0.9)}
SMALL_COIN = {"info": {"quoteType": "CRYPTOCURRENCY", "name": "Small Coin", "currency": "USD", "regularMarketPrice": 0.00000395, "circulatingSupply": 4e11, "totalSupply": 5e11},
              "prices": prices(60, 0.9)}


def others(raw: dict) -> dict:
    """Prices that move with the fund, against it and on their own, and a rate that falls when it rises."""
    own = {d: v for d, v, _ in raw["prices"]}
    days = [d for d in own if date.fromisoformat(d).weekday() == 0]
    return {"US stocks": [[d, own[d] * 3] for d in days], "Gold": [[d, 100 + 10 * math.sin(i * 1.3)] for i, d in enumerate(days)],
            "Bitcoin": [[d, 1e6 / own[d] * (1 + 0.01 * math.sin(i * 2.3))] for i, d in enumerate(days)], co.RATE: [[d, 5 - math.log(own[d] / 100) * 4] for d in days]}


NETWORK = {
    "wallets": weeks(300, lambda i: 400_000 + 1000.5 * i), "transactions": weeks(300, lambda i: 9e5 - 500.0 * i), "holders": weeks(120, lambda i: 5e7 + 1e4 * i),
    "moved": weeks(200, lambda i: 9e9 + 1e7 * i), "fees": weeks(200, lambda i: 4e5 - 1000.0 * i), "hash_rate": weeks(200, lambda i: 6e8 + 1e6 * i),
    "paid": weeks(200, lambda i: 1.5 + math.sin(i / 20)), "on_exchanges": weeks(200, lambda i: 0.16 - 0.0002 * i),
    "to_exchanges": weeks(200, lambda i: 1e8 * math.cos(i)), "volume": weeks(200, lambda i: 9e9 + 2e7 * i), "funding": weeks(24, lambda i: 0.05 + 0.01 * i),
    "mood": weeks(200, lambda i: 50 + 40 * math.sin(i / 10)),
}
OWNERS = {"coins": 1.2e6, "count": 2, "companies": [["Big Corp", "US", 855000.0, 0.0407], ["Small Corp", "", 345000.0, 0.0164]]}
CHAIN = {"chain_trades": weeks(100, lambda i: 1e9 + 5e6 * i), "stablecoins": weeks(100, lambda i: 1.3e10), "deposits": weeks(100, lambda i: 4e9), "chain_fees": weeks(100, lambda i: 3e5),
         "mood": weeks(30, lambda i: 13.0)}

CASES = [("EX.DE", COMPANY, {}), ("LONG.DE", LONG, {}), ("BANK.L", BANK, {}), ("LOSS", LOSS, {}), ("FUND", FUND, {"others": others(FUND)}), ("BONDS", BONDS, {"others": others(BONDS)}),
         ("NOTE.DE", NOTE, {}), ("BTC/USDT", COIN, {"others": others(COIN), "network": NETWORK, "owners": OWNERS}), ("BTC/EUR", COIN, {}),
         ("SMALL/USDT", SMALL_COIN, {"network": CHAIN})]


def report(values: dict, form: str = "10-K", instant: bool = False, filed: str = "") -> list:
    """Yearly figures as the SEC's company facts have them."""
    return [{**({} if instant else {"start": f"{y}-01-01"}), "end": f"{y}-12-31", "val": v, "form": form, "filed": filed or f"{y + 1}-02-20"} for y, v in values.items()]


def sec_case() -> dict:
    """Sales whose name changed, one that is only a part, a quarter, a figure corrected later, a split and money paid out."""
    sales = {y: 50 + 10 * (y - 2012) for y in range(2012, 2026)}
    part = {y: v * 0.6 for y, v in sales.items()}
    now = {"Revenues": report(part), "RevenueFromContractWithCustomerExcludingAssessedTax": report({y: v for y, v in sales.items() if y >= 2019}),
           "NetIncomeLoss": report({y: v / 10 for y, v in sales.items()}) + [{**report({2020: 1})[0], "start": "2020-10-01"}], "PaymentsOfDividends": report({y: 2 for y in sales}),
           "IncomeTaxExpenseBenefit": report({2021: 9}, filed="2022-01-10") + report({y: 3 for y in sales})}
    before = {"SalesRevenueNet": report({y: v * 1.01 for y, v in sales.items() if y <= 2019}, form="10-K/A")}
    facts = [{"facts": {"us-gaap": {n: {"units": {"USD": rows}} for n, rows in names.items()}}} for names in (now, before)]
    facts[0]["facts"]["us-gaap"]["CommonStockSharesOutstanding"] = {"units": {"shares": report({y: 10 if y < 2022 else 40 for y in sales}, instant=True)}}
    years = {f"{y}-12-31": {"sales": sales[y], "profit": sales[y] / 10, "tax": 3, "dividends": -2, "shares": 40} for y in range(2022, 2026)}
    splits = [["2022-06-01", 4.0]]
    older = sec.older(years, [sec.yearly(f, "USD") for f in facts], [(date.fromisoformat(d), r) for d, r in splits])
    assert len(older) == 7 and older["2018-12-31"]["shares"] == 40, older
    tickers = [[1, "SAN", "Banco Santander, S.A."], [2, "SNY", "Sanofi"], [3, "NVO", "NOVO NORDISK A S"], [4, "SAP", "SAP SE"]]
    asked = [["SAN", "Banco Santander, S.A."], ["SAN.PA", "Sanofi"], ["NOVO-B.CO", "Novo Nordisk A/S"], ["SAP.DE", "SAP SE"], ["BMW.DE", "BMW AG"]]
    return {"facts": facts, "years": years, "splits": splits, "older": older, "tickers": {str(i): {"cik_str": n, "ticker": t, "title": name} for i, (n, t, name) in enumerate(tickers)},
            "numbers": [[s, n, sec.numbers(s, n, tickers)] for s, n in asked]}


def spoken(texts: list, labels: list, step: float) -> list:
    return [texts, labels, step, [[i, near[0], near[-1]] for i, near in co.spoken_bars(texts, labels, step).items()]]


def expected(symbol: str, raw: dict, more: dict) -> dict:
    c = co.parse(symbol, raw)
    c.others = {k: [(date.fromisoformat(d), v) for d, v in rows] for k, rows in (more.get("others") or {}).items()}
    c.network = {k: [(date.fromisoformat(d), v) for d, v in rows] for k, rows in (more.get("network") or {}).items()}
    c.owners = more.get("owners") or {}
    flow = co.flow_of(c, c.years[-1] if c.years else None)
    return {
        "name": c.name, "kind": c.kind,
        "flow": flow and {"nodes": [[n.id, n.label, n.value, n.kind, n.column] for n in flow.nodes], "links": [list(link) for link in flow.links]},
        "questions": [{"id": q.id, "group": q.group, "question": q.question, "answer": q.answer, "text": q.text, "trend": q.trend,
                       "details": [list(d) for d in q.details],
                       "chart": q.chart and {"kind": q.chart.kind, "values": [round(v, 9) for v in q.chart.values], "labels": q.chart.labels, "texts": q.chart.texts, "stress": q.chart.stress},
                       "history": [{"name": s.name, "unit": UNITS[s.unit], "text": s.text, "weekly": s.weekly, "count": len(s.points), "last": s.say(s.points[-1][1])}
                                   for s in q.history]} for q in co.questions(c, TODAY)],
    }


def main():
    out = {"today": str(TODAY), "cases": [{"symbol": s, "raw": raw, "more": more, "expected": expected(s, raw, more)} for s, raw, more in CASES],
           "sec": sec_case(), "spoken": [spoken([t] * n, [20.0] * n, step) for t, n, step in ((30.0, 4, 60.0), (50.0, 5, 30.0), (50.0, 1, 10.0), (500.0, 3, 10.0), (44.0, 12, 23.5))],
           "marks": [[lo, hi, co.round_marks(lo, hi)] for lo, hi in ((595_583, 1_100_000), (0, 0.018), (-3.0, 4.0), (0.12, 0.164))]}
    OUT.write_text(json.dumps(out, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    print(f"{OUT}: {OUT.stat().st_size // 1024} kB")


if __name__ == "__main__":
    main()
