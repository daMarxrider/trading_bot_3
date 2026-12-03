# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Android wallet tables mirror the desktop's (#312): chains, endpoints, intervals, the EVM
table, token list sources and the decoy limits. The Kotlin side is read as text, one entry per
line."""

import json
import re
from pathlib import Path

from tradebot.wallets.clients import ENDPOINTS, INTERVALS, KEYS
from tradebot.wallets.core import DECOY_DEFAULT, DECOY_MAX, DECOY_MIN, EVM, MULTICALL3, Chain
from tradebot.wallets.tokens import SOURCES

KOTLIN = Path(__file__).resolve().parents[1] / (
    "android/composeApp/src/commonMain/kotlin/io/github/damarxrider/tradebot/wallets")
GOLDEN = Path(__file__).resolve().parents[1] / (
    "android/composeApp/src/commonTest/resources/wallets/golden.json")


def kotlin(name: str) -> str:
    return (KOTLIN / name).read_text(encoding="utf-8")


def pairs(text: str, value: str) -> dict:
    return dict(re.findall(rf'"([\w-]+)" to ({value})', text))


def test_endpoints_match():
    found = {k: v.strip('"') for k, v in pairs(kotlin("WalletClients.kt"), r'"https?://[^"]+"').items()}
    assert found == ENDPOINTS


def test_intervals_match():
    found = {k: float(v) for k, v in pairs(kotlin("WalletClients.kt"), r"[\d.]+").items()}
    assert found == INTERVALS


def test_evm_table_matches():
    rows = re.findall(r'Chain\.(\w+) to EvmSpec\((\d+), "([^"]+)", (null|"[^"]+")\)',
                      kotlin("WalletClients.kt"))
    found = {Chain[c]: (int(i), r, None if b == "null" else b.strip('"')) for c, i, r, b in rows}
    assert found == {c: (s["id"], s["rpc"], s["blockscout"]) for c, s in EVM.items()}


def test_chains_titles_and_defaults_match():
    rows = re.findall(r'(\w+)\("(\w+)", "([^"]+)", "(\w+)"(, optional = true)?\)',
                      kotlin("WalletCore.kt"))
    found = {Chain[n]: (v, t, native, bool(opt)) for n, v, t, native, opt in rows}
    assert found == {c: (c.value, c.title, c.native, c.optional) for c in Chain}


def test_decoy_limits_and_multicall_match():
    core = kotlin("WalletCore.kt")
    consts = dict(re.findall(r"const val (DECOY_\w+) = (\d+)", core))
    assert consts == {"DECOY_MIN": str(DECOY_MIN), "DECOY_DEFAULT": str(DECOY_DEFAULT),
                      "DECOY_MAX": str(DECOY_MAX)}
    assert f'MULTICALL3 = "{MULTICALL3}"' in core


def test_token_sources_and_key_names_match():
    found = pairs(kotlin("WalletTokens.kt"), r'"https?://[^"]+"')
    assert {k: v.strip('"') for k, v in found.items()} == SOURCES
    assert re.search(r"KEY_NAMES = listOf\(([^)]*)\)", kotlin("WalletClients.kt")).group(1).replace(
        '"', "").replace(" ", "").split(",") == list(KEYS)


def test_the_shared_golden_file_is_what_the_python_clients_make_today(tmp_path):
    """Regenerating android/tools/wallet_goldens.py must give the file Kotlin tests against."""
    import importlib.util

    spec = importlib.util.spec_from_file_location(
        "wallet_goldens", GOLDEN.parents[5] / "tools" / "wallet_goldens.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    mod.OUT = tmp_path / "golden.json"
    mod.main()
    assert json.loads(mod.OUT.read_text()) == json.loads(GOLDEN.read_text())
