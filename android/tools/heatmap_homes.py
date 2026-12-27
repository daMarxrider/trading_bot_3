# SPDX-License-Identifier: GPL-3.0-or-later
"""What the Android Heat map (#452) can't find out cheaply, from the desktop code and Yahoo Finance.

Run from the repository root with the desktop venv, now and then before a release (it asks about 370 questions):

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/heatmap_homes.py

Writes ``heatmap/HeatHomes.kt``: where the companies listed in several countries are at home (the desktop finds that out
once a week from every country's lists), and the large companies a question for a least market value doesn't find: Yahoo
leaves the value out, or its screener counts only one class of the shares (Interactive Brokers, TKO, Medline).
"""

from __future__ import annotations

import json
import re
import tempfile
import textwrap
from collections import defaultdict
from pathlib import Path

from tradebot import heatmap as hm

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonMain/kotlin/io/github/damarxrider/tradebot/heatmap/HeatHomes.kt"
PREFIX = "finmb_"


def unfound(sector: str, symbols: list[str]) -> list[str]:
    """Those of ``symbols`` the screener doesn't find by (nearly) the market value their own rows have."""
    which = {"operator": "eq", "operands": ["sector", hm._SECTOR_NAMES[sector]]}
    values = {r["symbol"]: hm._number(r.get("marketCap")) for r in hm.screen("EQUITY", [which, hm._any("ticker", symbols)])}
    worth = [{"operator": "and", "operands": [hm._any("ticker", [s]), {"operator": "gt", "operands": ["intradaymarketcap", int(v * 0.9)]}]} for s, v in values.items() if v]
    found = {r["symbol"] for r in hm.screen("EQUITY", [which, {"operator": "or", "operands": worth}])}
    return [s for s in symbols if s not in found]


def main() -> None:
    hm.PER_SECTOR = 75  # some more than the map shows: which are the largest changes with the prices
    with tempfile.TemporaryDirectory() as folder:
        heat = hm.load("stock", cache_dir=Path(folder))
        if heat.note:
            raise SystemExit(f"not complete, try again: {heat.note}")
        kept = {k: json.loads((Path(folder) / "heatmap" / f"{k}.json").read_text(encoding="utf-8"))[k] for k in ("homes", "shares")}
    by_country = defaultdict(list)
    for board, country in kept["homes"].items():
        if board.startswith(PREFIX):
            by_country[country].append(int(board.removeprefix(PREFIX)))
    unvalued = {s: unfound(s, [t.symbol for t in heat.tiles if t.group == s]) for s in hm.SECTORS}
    # Yahoo loses and finds a value from one day to the next (Kweichow Moutai): one named before stays
    for sector, before in re.findall(r'"(\w+)" to\s+((?:"[^"]*"[\s+]*)+),', OUT.read_text(encoding="utf-8").partition("val UNVALUED")[2] if OUT.exists() else ""):
        unvalued[sector] = list(dict.fromkeys([*unvalued[sector], *"".join(re.findall('"([^"]*)"', before)).split()]))
    lines = ["// SPDX-License-Identifier: GPL-3.0-or-later", "// Written by android/tools/heatmap_homes.py", "package io.github.damarxrider.tradebot.heatmap", "",
             f"/** Country -> the numbers of Yahoo's ids (`{PREFIX}…`) of the companies at home there that are listed in other countries too. */",
             "internal val HOMES: Map<String, String> = mapOf("]
    for country in sorted(by_country):
        rows = textwrap.wrap(" ".join(map(str, sorted(by_country[country]))), 130)
        lines += [f'    "{country}" to', *(f'        "{r} " +' for r in rows[:-1]), f'        "{rows[-1]}",']
    lines += [")", "", "/** Sector -> its large companies that Yahoo's screener doesn't find by their market value: it has none, or a lower one. */",
              "internal val UNVALUED: Map<String, String> = mapOf("]
    for s in hm.SECTORS:
        if unvalued[s]:
            rows = textwrap.wrap(" ".join(unvalued[s]), 130, break_on_hyphens=False)
            lines += [f'    "{s}" to', *(f'        "{r} " +' for r in rows[:-1]), f'        "{rows[-1]}",']
    OUT.write_text("\n".join([*lines, ")", ""]), encoding="utf-8")
    print(f"{OUT}: {len(kept['homes'])} homes, {sum(map(len, unvalued.values()))} not found by value")


if __name__ == "__main__":
    main()
