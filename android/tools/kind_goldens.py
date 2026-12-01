# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android stock / ETF / crypto kinds (#285), from the desktop's
``security_kind`` on the cases of ``tests/test_security_kind.py``.

    PYTHONPATH=$PWD/src .venv/bin/python android/tools/kind_goldens.py
"""

from __future__ import annotations

import importlib.util
import json
from pathlib import Path

from tradebot.portfolio import KINDS, security_kind

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "android/composeApp/src/commonTest/resources/account/kinds.json"


def main():
    spec = importlib.util.spec_from_file_location("cases", ROOT / "tests/test_security_kind.py")
    cases = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(cases)
    out = {"labels": KINDS,
           "cases": [[a.value, q, n, security_kind(a, q, n)] for a, q, n, _ in cases.CASES]}
    OUT.write_text(json.dumps(out, indent=1) + "\n", encoding="utf-8")
    print(f"wrote {OUT}: {len(out['cases'])} cases")


if __name__ == "__main__":
    main()
