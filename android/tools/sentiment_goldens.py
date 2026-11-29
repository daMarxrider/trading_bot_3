# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden scores for the Android news sentiment (#234), from the desktop's ``tradebot.sentiment``.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/sentiment_goldens.py

Writes ``composeApp/src/commonTest/resources/news/sentiment.json``: scores of sample headlines (negations,
intensifiers, words on both lists, punctuation, case) and of headline + summary pairs.
"""

from __future__ import annotations

import json
from pathlib import Path
from types import SimpleNamespace

from tradebot import sentiment

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/news/sentiment.json"
HEADLINES = [
    "Bitcoin surges to record high as ETF inflows jump",
    "Stocks plunge sharply amid recession fears",
    "Company fails to beat estimates, shares slip slightly",
    "Exchange hacked; withdrawals halted after massive exploit",
    "Apple does not expect a recession",
    "Fed holds rates steady",
    "SEC approves spot ETF — a milestone for crypto adoption",
    "Miner's shares didn't fall despite the sell-off",
    "",
    "UP UP and away: Rally RALLIES on upgrade",
    "No growth, no profit, no support",
    "Record losses and bankruptcy fears hit the lender",
]
ITEMS = [("Shares rise after earnings beat", "Analysts warn of risks ahead"),
         ("Token crashes", ""), ("Quiet day", "Volumes were thin")]


def main() -> None:
    out = {
        "texts": [[t, sentiment.score_text(t)] for t in HEADLINES],
        "items": [[t, s, sentiment.score_item(SimpleNamespace(title=t, summary=s))] for t, s in ITEMS],
    }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUT}")


if __name__ == "__main__":
    main()
