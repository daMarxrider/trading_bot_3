# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android evolver's rules (#234), from the desktop's evolve package.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/evolve_goldens.py

Fixed trees (written as nested lists of primitive names and constants, built the same way on both sides) are
simplified and evaluated with the desktop Evaluator on the backtest golden candles: their text, canonical key and
positions. Also the output unit of every usable indicator output, and arith_unit. The search itself is random.
"""

from __future__ import annotations

import json
from pathlib import Path

import numpy as np

from tradebot.core.series import OHLC
from tradebot.evolve.primitives import ARITH, DIMENSION, PrimitiveSet, arith_unit, causal_outputs, output_unit
from tradebot.evolve.program import Evaluator, Node, Program, const, simplify_tree
from tradebot.indicators import INDICATORS

ROOT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources"
OUT = ROOT / "evolve/golden.json"

RSI_UP = ["wilder:dist", ["pos:dist", ["diff:price", ["close"], 1]], 14]
RSI_DOWN = ["wilder:dist", ["neg:dist", ["diff:price", ["close"], 1]], 14]
RSI = ["pct:osc", ["div:dist,dist", RSI_UP, ["add:dist,dist", RSI_UP, RSI_DOWN]]]  # 100 * up / (up + down)
CASES = [
    ("default", ["crosses_above:price", ["sma.value:price", 10], ["sma.value:price", 30]],
     ["crosses_below:price", ["sma.value:price", 10], ["sma.value:price", 30]]),
    ("default", ["and", ["below:osc", ["rsi.value:osc", 14], 30.0], ["gt:price", ["close"], ["ema.value:price", 100]]],
     ["or", ["above:osc", ["rsi.value:osc", 14], 70.0], ["stop", 0.05]]),
    ("default", ["gt:ratio", ["change:ratio", ["close"], 20], ["volatility:ratio", 30]], ["or", ["held", 15], ["trail", 0.08]]),
    ("default", ["and", ["gt:price", ["close"], ["close"]], ["lt:osc", ["stoch.k:osc", 14, 3], ["stoch.d:osc", 14, 3]]], ["not", ["not", ["never"]]]),
    ("default", ["or", ["crosses_above:macd", ["macd.macd:macd", 12, 26, 9], ["macd.signal:macd", 12, 26, 9]], ["below:osc", ["mfi.value:osc", 14], 20.0]],
     ["or", ["target", 0.1], ["gt:price", ["highest:price", ["high"], 20], ["offset:price", ["close"], ["atr.value:dist", 14], 3.0]]]),
    ("scratch", ["below:osc", RSI, 30.0], ["above:osc", RSI, 70.0]),
    ("scratch", ["and", ["gt:ratio", ["const:ratio", 1.0], ["const:ratio", 0.5]], ["crosses_above:price", ["close"], ["sma:price", ["close"], 20]]],
     ["crosses_below:price", ["close"], ["ema:price", ["close"], 20]]),
]


def build(ps, spec):
    prim = ps[spec[0]]
    args = []
    rest = list(spec[1:])
    for a in prim.args:
        v = rest.pop(0)
        args.append(build(ps, v) if isinstance(a, str) else const(a, v))
    return Node(prim, tuple(args))


def main():
    golden = json.loads((ROOT / "backtest/golden.json").read_text())
    c = golden["candles"]
    o = OHLC(*(np.asarray(c[k], float) for k in ("open", "high", "low", "close", "time", "volume")))
    sets = {"default": PrimitiveSet.default(), "scratch": PrimitiveSet.from_scratch()}
    out = {"cases": [], "units": {}, "arith": {}}
    for kind, entry, exit in CASES:
        ps = sets[kind]
        prog = Program(simplify_tree(build(ps, entry), ps), simplify_tree(build(ps, exit), ps))
        pos = Evaluator(o).positions(prog)
        out["cases"].append({"set": kind, "entry": entry, "exit": exit, "text": prog.rules(), "key": prog.key,
                             "positions": [float(x) for x in pos]})
    for cls in INDICATORS:
        if cls.market_data:
            continue
        units = {k: output_unit(cls, k) for k in causal_outputs(cls)}
        out["units"][cls.name] = {k: v for k, v in units.items() if v is not None}
    out["arith"] = {f"{op}:{a},{b}": arith_unit(op, a, b) for op in ARITH for a in DIMENSION for b in DIMENSION}
    out["counts"] = {k: len(ps.primitives) for k, ps in sets.items()}
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out) + "\n", encoding="utf-8")
    print(f"wrote {OUT}")
    for case in out["cases"]:
        print(sum(case["positions"]), case["text"])
    print(out["counts"])


if __name__ == "__main__":
    main()
