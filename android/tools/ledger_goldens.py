# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android position rebuild and realised gains (#282), from the desktop's
``tradebot.ledger`` on the made-up exports in ``tests/data/scalable/``.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/ledger_goldens.py
"""

from __future__ import annotations

import json
from pathlib import Path

from tradebot.brokers.scalable_csv import parse_scalable
from tradebot.ledger import Ledger

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "android/composeApp/src/commonTest/resources/account/ledger.json"


def main():
    out = {}
    for name in ("export", "patterns"):
        text = (ROOT / "tests/data/scalable" / f"{name}.csv").read_text(encoding="utf-8")
        ledger = Ledger(parse_scalable(text))
        out[name] = {
            "csv": text,
            "holdings": [[h.isin, h.quantity, h.avg_cost] for h in ledger.holdings],
            "realisations": [[x.day.isoformat(), x.isin, x.shares, x.proceeds, x.cost]
                             for x in ledger.realisations],
            "realised": ledger.realised,
        }
    OUT.write_text(json.dumps(out, indent=1) + "\n", encoding="utf-8")
    print(f"wrote {OUT}")


if __name__ == "__main__":
    main()
