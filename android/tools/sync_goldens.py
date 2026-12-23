# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the phone's sync records and merge (#336, #345), from the desktop's
``tradebot.sync`` and ``tradebot.sync_settings``: the key and digest of made-up fills and
documents, the plan of a few merges, canonical JSON, the settings' defaults, settings values
the phone must keep to the byte (or know it can't), and the documents rebuilt from what an import
kept (#407). The phone must compute the same keys and digests, or the two devices would see every
record as changed.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/sync_goldens.py
"""

from __future__ import annotations

import json
from datetime import date
from pathlib import Path

from tradebot.brokers.scalable_csv import parse_scalable
from tradebot.dividends import ShareChange, distributions, share_changes
from tradebot.ledger import Ledger, ledger_events
from tradebot.sync import (
    DELETED,
    digest,
    fill_data,
    fill_key,
    millis,
    pack,
    plan,
    rebuilt_export,
    rebuilt_trades,
)
from tradebot.sync_server import commitment, pairing_code
from tradebot.sync_settings import canonical, defaults, setting

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "android/composeApp/src/commonTest/resources/sync/golden.json"

FILLS = [
    {"time": "2026-03-02T09:15:00+00:00", "mode": "live", "broker": "scalable", "bot": "",
     "symbol": "SAP.DE", "side": "buy", "amount": 2.0, "price": 180.5, "fee": 0.99,
     "order_id": "SCALsample1", "status": "executed", "note": "first lot",
     "tags": "scalable import"},
    {"time": "2026-03-03T14:00:00.250000+00:00", "mode": "paper", "broker": "binance",
     "bot": "rsi",
     "symbol": "BTC/USDT", "side": "sell", "amount": 0.00012, "price": 64250.0, "fee": 0.0,
     "order_id": "", "status": "", "note": "line one\nline two \\ with a backslash",
     "tags": "a, b"},
    {"time": "2026-03-04T08:00:00", "mode": "dry", "broker": "", "bot": "", "symbol": "ÄÖÜ €",
     "side": "buy", "amount": 1e-05, "price": 12345678.9, "fee": 1e16, "order_id": "",
     "status": "", "note": "", "tags": ""},
]

DOCS = {"doc:scalable:trades": "date;symbol;quantity\r\n2026-03-02;SAP.DE;2\r\n",
        "doc:traderepublic:holdings": "symbol,quantity,avg_cost\nAAPL,1.5,150\n"}

#: (name, mine, theirs, base) of key -> digest
MERGES = [
    ("first sync", {"a": "1", "b": "2"}, {"b": "2", "c": "3"}, {}),
    ("changed here", {"a": "2"}, {"a": "1"}, {"a": "1"}),
    ("changed there", {"a": "1"}, {"a": "2"}, {"a": "1"}),
    ("changed on both", {"a": "2"}, {"a": "3"}, {"a": "1"}),
    ("deleted here", {"a": DELETED}, {"a": "1"}, {"a": "1"}),
    ("deleted there, edited here", {"a": "2"}, {"a": DELETED}, {"a": "1"}),
    ("tombstone the other never had", {"a": DELETED}, {}, {}),
    ("both deleted", {"a": DELETED}, {"a": DELETED}, {"a": "1"}),
]


#: values whose canonical JSON the phone must write to the byte (#345)
CANONICAL = [
    {"b": [1, 2.5, 1e-05, 1e16, -0.0, 123456789012], "a": {"z": None, "y": True, "x": False}},
    {"t": 'say "hi"\n\ttab \\ \u00e4\u20ac \x01', "": []},
    ["Main", 0.1, 100000.0, 64250.0, 1.5e-07],
]

#: settings the phone keeps whole: its value made local and back is the same bytes
ROUND_TRIP = [
    ("set:alert:a1", {"kind": "price", "symbols": ["BTC/USDT"], "timeframe": "1h", "op": ">=",
                      "value": 100000.0, "indicator": "", "params": {}, "filters": [], "every": 15,
                      "repeat": False, "enabled": True, "note": ""}),
    ("set:alert:a2", {"kind": "indicator", "symbols": ["AAPL"], "timeframe": "1d", "op": ">=",
                      "value": 0.0, "indicator": "rsi", "params": {"period": 14.0},
                      "filters": [{"output": "rsi", "op": "<", "value": 30.0}], "every": "close",
                      "repeat": True, "enabled": True, "note": ""}),
    ("set:alert:a3", {"kind": "scan", "symbols": ["AAPL", "MSFT"], "timeframe": "4h", "op": ">=",
                      "value": 0.0, "indicator": "macd", "params": {},
                      "filters": [{"alert": "cross_up", "state": True}], "every": 60,
                      "repeat": False, "enabled": False, "note": ""}),
    ("set:alert:a4", {"kind": "indicator", "symbols": ["ETH/USDT"], "timeframe": "15m", "op": ">=",
                      "value": 0.0, "indicator": "rsi", "params": {},
                      "filters": [{"output": "rsi", "op": ">=", "value": 40.0},
                                  {"output": "rsi", "op": "<=", "value": 60.0}],
                      "every": 5, "repeat": False, "enabled": True, "note": ""}),
    ("set:layout:trend", {"indicators": [{"name": "sma", "params": {"period": 20.0}},
                                         {"name": "bbands", "params": {"period": 20.0, "width": 2.0}}],
                          "signal": {"name": "sma_cross", "params": {"fast": 10.0}, "members": None},
                          "line": False}),
    ("set:drawings:AAPL", [
        {"kind": "trend", "points": [[1772442900.0, 180.5], [1772529300.0, 185.25]], "color": "#ff0000"},
        {"kind": "hline", "price": 175.0, "color": "#00ff00"},
        {"kind": "vline", "x": 1772442900.0, "color": "#0000ff"},
        {"kind": "rect", "x0": 1772442900.0, "x1": 1772529300.0, "p0": 170.0, "p1": 190.0,
         "color": "#123456"},
        {"kind": "text", "x": 1772442900.0, "price": 181.0, "text": "earnings", "color": "#abcdef"}]),
]

#: settings the phone can't keep: an "==" condition, a 5-minute chart, an alert's condition switched off
CANNOT_KEEP = [
    ("set:alert:b1", {**ROUND_TRIP[1][1], "filters": [{"output": "rsi", "op": "==", "value": 30.0}]}),
    ("set:alert:b2", {**ROUND_TRIP[0][1], "timeframe": "5m"}),
    ("set:alert:b3", {**ROUND_TRIP[2][1], "filters": [{"alert": "cross_up", "state": False}]}),
]


#: a trades file as the phone keeps it: its share changes
TRADES = [ShareChange(date(2024, 1, 10), "SAP.DE", "SAP.DE", 2.0),
          ShareChange(date(2024, 2, 1), "Example, Inc", "Example, Inc", 1e-05),
          ShareChange(date(2024, 3, 5), "SAP.DE", "SAP.DE", -0.5)]


def _changes(changes) -> list:
    return [[c.day.isoformat(), c.isin, c.name, c.shares] for c in changes]


def rebuild_goldens() -> list[dict]:
    """The made-up exports, what the phone keeps of their import (its stored JSON) and the export
    rebuilt from that; a trades file's share changes and the file rebuilt from them."""
    out = []
    for name in ("export", "patterns", "rebuild", "transfer"):
        csv = (ROOT / "tests/data/scalable" / f"{name}.csv").read_text(encoding="utf-8")
        rows = parse_scalable(csv)
        events, dists = ledger_events(rows), distributions(rows)
        sales, changes = Ledger(rows).realisations, share_changes(rows)
        text = rebuilt_export(events, dists, sales, changes)
        assert text is not None, f"{name} doesn't read back"
        out.append({
            "name": name, "csv": csv,
            "ledger": [[millis(e.time), e.kind, e.cash, e.external, e.isin, e.name, e.shares,
                        e.price, e.fee] for e in events],
            "distributions": [[d.day.isoformat(), d.isin, d.name, d.paid, d.tax, d.fee,
                               d.currency] for d in dists],
            "realised": [[x.day.isoformat(), x.isin, x.name, x.shares, x.proceeds, x.cost]
                         for x in sales],
            "changes": _changes(changes), "text": text, "digest": digest({"text": text}),
        })
    text = rebuilt_trades(TRADES)
    out.append({"name": "trades", "changes": _changes(TRADES), "text": text,
                "digest": digest({"text": text})})
    return out


def settings_goldens() -> dict:
    return {
        "canonical": [{"json": json.dumps(v, ensure_ascii=False), "text": canonical(v)}
                      for v in CANONICAL],
        "defaults": {k: setting(k, v).digest for k, v in defaults().items()},
        "round_trip": [{"key": k, "text": canonical(v)} for k, v in ROUND_TRIP],
        "cannot_keep": [{"key": k, "text": canonical(v)} for k, v in CANNOT_KEEP],
    }


def main():
    fills = []
    for f in FILLS:
        data = fill_data(f)
        fills.append({"row": f, "data": data, "key": fill_key(data), "digest": digest(data)})
    docs = [{"key": k, "text": t, "digest": digest({"text": t}), "packed": pack(t)}
            for k, t in DOCS.items()]
    merges = []
    for name, mine, theirs, base in MERGES:
        p = plan(mine, theirs, base)
        merges.append({"name": name, "mine": mine, "theirs": theirs, "base": base,
                       "give": p.give, "take": p.take, "conflicts": p.conflicts})
    OUT.parent.mkdir(parents=True, exist_ok=True)
    fp = "9f" * 32
    pairing = [{"fingerprint": fp, "phone": p, "desktop": d, "code": pairing_code(fp, p, d),
                "commit": commitment(p)}
               for p, d in (("0" * 32, "1" * 32), ("a1b2c3", "d4e5f6"))]
    data = {"fills": fills, "docs": docs, "merges": merges, "pairing": pairing,
            "settings": settings_goldens(), "rebuilt": rebuild_goldens()}
    OUT.write_text(json.dumps(data, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUT.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
