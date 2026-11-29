# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android deflated Sharpe ratio and normal distribution (#234), from the desktop.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/deflated_goldens.py
"""

from __future__ import annotations

import json
from pathlib import Path
from statistics import NormalDist

import numpy as np

from tradebot.backtest.metrics import deflated_sharpe

OUT = Path(__file__).resolve().parents[1] / "composeApp/src/commonTest/resources/evolve/deflated.json"


def main():
    z = NormalDist()
    rng = np.random.default_rng(3)
    cases = []
    for mean, n_trials in ((0.0008, 120), (0.003, 500), (-0.001, 40), (0.002, 1)):
        r = rng.normal(mean, 0.02, 400) + rng.standard_t(4, 400) * 0.002  # fat tails
        trials = rng.normal(0.0, 0.03, max(n_trials, 1))
        p, luck = deflated_sharpe(r, trials, n_trials)
        cases.append({"returns": r.tolist(), "trials": trials.tolist(), "n": n_trials, "p": p, "luck": luck})
    xs = [-6.0, -3.2, -1.0, -0.3, 0.0, 0.5, 1.7, 2.7, 4.1]
    ps = [1e-9, 1e-6, 0.01, 0.3, 0.5, 0.9, 0.975, 0.999999]
    out = {"cdf": [[x, z.cdf(x)] for x in xs], "inv": [[p, z.inv_cdf(p)] for p in ps], "cases": cases}
    OUT.write_text(json.dumps(out) + "\n", encoding="utf-8")
    print(f"wrote {OUT}", [(c["p"], c["luck"]) for c in cases])


if __name__ == "__main__":
    main()
