# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android journal (#234), from the desktop's ``tradebot.journal``.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/journal_goldens.py

Seeded fills (longs, shorts, partial closes, fees, two modes, a lot held over a year) go through a temporary
journal database: the trades and FIFO-lot CSV exports, the yearly summary, the summary and unrealised P&L.
"""

from __future__ import annotations

import json
import random
import tempfile
from datetime import datetime, timedelta, timezone
from pathlib import Path

from tradebot.journal import Journal, fifo_lots, unrealised, yearly_summary

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/account/journal.json"


def main():
    rng = random.Random(11)
    t = datetime(2024, 3, 1, 9, 30, tzinfo=timezone.utc)
    fills = []
    price = {"BTC/USDT": 60000.0, "AAPL": 180.0, "ETH/USDT": 3000.0}
    for i in range(60):
        sym = rng.choice(list(price))
        price[sym] *= 1 + rng.uniform(-0.04, 0.05)
        side = rng.choice(["buy", "buy", "sell"])
        amount = round(rng.uniform(0.1, 3.0), 3)
        mode = "paper" if i % 7 == 3 else "live"
        fills.append(dict(symbol=sym, side=side, amount=amount, price=round(price[sym], 2), fee=round(amount * price[sym] * 0.001, 4),
                          mode=mode, broker="binance" if "/" in sym else "scalable", note="n,\"q\"" if i == 5 else "",
                          tags="bot, earnings" if i % 5 == 0 else "", time=t))
        t += timedelta(days=rng.randint(0, 20), hours=rng.randint(0, 23), minutes=rng.randint(0, 59))
    with tempfile.TemporaryDirectory() as d:
        j = Journal(Path(d) / "j.sqlite")
        for f in fills:
            j.record(f["symbol"], f["side"], f["amount"], f["price"], fee=f["fee"], mode=f["mode"], broker=f["broker"],
                     note=f["note"], tags=f["tags"], time=f["time"])
        trades_csv = Path(d) / "t.csv"
        lots_csv = Path(d) / "l.csv"
        j.export_trades(trades_csv)
        j.export_lots(lots_csv)
        lots_live = Path(d) / "l2.csv"
        j.export_lots(lots_live, mode="live", year=2025)
        db_fills = j.fills()
        lots, opens = fifo_lots(db_fills)
        prices = {"BTC/USDT": 65000.0, "AAPL": 200.0}
        out = {
            "fills": [{k: (v.isoformat() if isinstance(v, datetime) else v) for k, v in f.items()} for f in fills],
            "trades_csv": trades_csv.read_bytes().decode("utf-8"),
            "lots_csv": lots_csv.read_bytes().decode("utf-8"),
            "lots_live_2025_csv": lots_live.read_bytes().decode("utf-8"),
            "yearly": yearly_summary(lots),
            "summary": j.summary(prices=prices),
            "summary_live": j.summary("live", prices),
            "unrealised": unrealised(opens, prices),
            "opens": len(opens),
        }
        j.close()
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out) + "\n", encoding="utf-8")
    print(f"wrote {OUT}: {len(lots)} lots, {len(opens)} open")


if __name__ == "__main__":
    main()
