# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The CLI starts without pandas and the registries (#357), and everything that needs them still finds them.

Each check runs in its own process: in this one, other tests have imported everything long ago."""

import os
import subprocess
import sys

import pytest

HEAVY = "('pandas', 'numpy', 'ccxt', 'requests', 'yfinance', 'PyQt6')"


def python(code: str, tmp_path, *args: str, **env: str) -> str:
    done = subprocess.run([sys.executable, "-c", code, *args], capture_output=True, text=True, encoding="utf-8", timeout=120,
                          env={**os.environ, "TRADEBOT_PLUGIN_DIR": str(tmp_path), "PYTHONIOENCODING": "utf-8", **env})
    assert done.returncode == 0, done.stderr
    return done.stdout


@pytest.mark.parametrize("args", [(), ("--help",), ("bots", "--help"), ("--version",)])
def test_the_cli_starts_without_the_heavy_packages(tmp_path, args):
    code = ("import atexit, sys\n"
            f"atexit.register(lambda: print('LOADED', [m for m in {HEAVY} if m in sys.modules]))\n"
            "from tradebot.cli.main import app\n"
            "if sys.argv[1:]: app()")
    assert python(code, tmp_path, *args).splitlines()[-1] == "LOADED []"


@pytest.mark.parametrize("package, registry, name", [("algorithms", "ALGORITHMS", "sma_cross"),
                                                     ("brokers", "BROKERS", "paper"), ("indicators", "INDICATORS", "rsi")])
def test_each_registry_has_its_built_ins_when_it_is_the_first_import(tmp_path, package, registry, name):
    assert python(f"from tradebot.{package}.base import {registry} as r; print({name!r} in r)", tmp_path).strip() == "True"
    assert python(f"import tradebot; print({name!r} in tradebot.{package}.{registry})", tmp_path).strip() == "True"


def test_a_plugin_is_known_to_a_command(tmp_path):
    (tmp_path / "mine.py").write_text("import tradebot\n\n\nclass Mine(tradebot.indicators.BaseIndicator):\n"
                                      "    name = 'mine_357'\n    description = 'from a plugin'\n\n"
                                      "    def compute(self, df):\n        return df[['close']]\n", encoding="utf-8")
    out = python("import sys; from tradebot.cli.main import app; app()", tmp_path, "list", "indicators", COLUMNS="200")
    assert "mine_357" in out and "rsi" in out
