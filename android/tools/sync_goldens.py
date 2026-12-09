# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the phone's sync records and merge (#336), from the desktop's
``tradebot.sync``: the key and digest of made-up fills and documents, and the plan of a few
merges. The phone must compute the same keys and digests, or the two devices would see every
record as changed.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/sync_goldens.py
"""

from __future__ import annotations

import json
from pathlib import Path

from tradebot.sync import DELETED, digest, fill_data, fill_key, pack, plan
from tradebot.sync_server import commitment, pairing_code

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
    data = {"fills": fills, "docs": docs, "merges": merges, "pairing": pairing}
    OUT.write_text(json.dumps(data, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUT.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
