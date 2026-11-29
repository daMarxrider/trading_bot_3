# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android script interpreter (#234): the desktop runs the same .py files.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/script_goldens.py

Each script in android/tools/scripts (plus the desktop's new-script template) is imported as a plugin; every indicator
it defines is computed on the desktop's 500 sample candles with its defaults and with other parameters, and every
algorithm's signals are recorded.
"""

from __future__ import annotations

import importlib.util
import json
import math
import sys
import tempfile
from pathlib import Path

import numpy as np

from tradebot.algorithms.base import BaseAlgorithm
from tradebot.indicators.base import BaseIndicator
from tradebot.scripts import TEMPLATE, sample_ohlc

HERE = Path(__file__).resolve().parent
OUT = HERE.parents[0] / "composeApp/src/commonTest/resources/scripts/golden.json"


def nums(a):
    return [None if (isinstance(x, float) and math.isnan(x)) else float(x) for x in np.asarray(a, dtype=float)]


def main():
    o = sample_ohlc(500)
    sources = {p.name: p.read_text(encoding="utf-8") for p in sorted((HERE / "scripts").glob("*.py"))}
    sources["template.py"] = TEMPLATE.format(cls="MyIndicator", name="my_indicator")
    cases = []
    with tempfile.TemporaryDirectory() as d:
        for file, src in sources.items():
            path = Path(d) / file
            path.write_text(src, encoding="utf-8")
            spec = importlib.util.spec_from_file_location(f"golden_{path.stem}", path)
            mod = importlib.util.module_from_spec(spec)
            sys.modules[spec.name] = mod
            spec.loader.exec_module(mod)
            for cls in vars(mod).values():
                if not isinstance(cls, type) or cls.__module__ != mod.__name__:
                    continue
                if issubclass(cls, BaseIndicator):
                    for params in ({}, {k: (p.default * 2 if p.integer else p.default * 1.5) for k, p in cls.params.items()}):
                        values = {k: (int(params.get(k, p.default)) if p.integer else float(params.get(k, p.default))) for k, p in cls.params.items()}
                        out = cls.compute(o, **values)
                        cases.append({"file": file, "kind": "indicator", "name": cls.name, "params": values,
                                      "outputs": {k: nums(v) for k, v in out.items()}})
                elif issubclass(cls, BaseAlgorithm):
                    algo = cls()
                    cases.append({"file": file, "kind": "algorithm", "name": cls.name, "params": dict(algo.values),
                                  "signals": nums(algo.signals(o, algo.values))})
    out = {"candles": {k: nums(getattr(o, k)) for k in ("open", "high", "low", "close", "volume")}, "sources": sources, "cases": cases}
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out) + "\n", encoding="utf-8")
    print(f"wrote {OUT}: {len(cases)} cases")


if __name__ == "__main__":
    main()
