# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Contract tests (#312): the real explorers still answer in the format, and with the properties,
that the fake explorers of ``tests/wallets_fakes.py`` assume.

Opt-in: they need the network and are excluded from the default run (marker ``contract``; run them
with ``pytest --contract tests/test_wallets_contract.py``). A weekly workflow runs them. Only
well-known public addresses are used, never a user's. A keyed explorer is skipped without its key
(environment variables ``ETHERSCAN_KEY``, ``NODEREAL_KEY``, ``TRONGRID_KEY``)."""

import os
import time

import pytest

from tradebot.wallets.clients import build_clients
from tradebot.wallets.core import EVM, Chain, UnavailableError
from tradebot.wallets.runner import Runner, Transport
from tradebot.wallets.tokens import TokenLists

pytestmark = pytest.mark.contract

GENESIS = "1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa"
EF = "0xde0B295669a9FD93d5F28D9Ec85E40f4cb697BAe"  # the Ethereum Foundation
AAVE_WBTC = "0x5Ee5bf7ae06D1Be5997A1A72006FE6C607eC6DE8"  # Aave v3's aWBTC contract
STAKE_PROGRAM = "Stake11111111111111111111111111111111111111"
TRON_USDT = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"
RECENT = 30 * 24 * 3600


@pytest.fixture(scope="module")
def runner():
    return Runner(Transport())


@pytest.fixture(scope="module")
def lists(tmp_path_factory, runner):
    return TokenLists(runner.transport, tmp_path_factory.mktemp("lists"))


def run(runner, client, op, *args):
    try:
        return runner.one(client, op, *args)
    except UnavailableError as exc:
        pytest.skip(f"{client.name}: {exc}")


def named(chain: Chain, name: str, keys: dict | None = None, tokens: list | None = None):
    return next(c for c in build_clients(chain, keys, tokens) if c.name == name)


def test_bitcoin_esplora_explorers(runner):
    for name in ("mempool.space", "blockstream.info"):
        client = named(Chain.BTC, name)
        assert run(runner, client, "balances", GENESIS)[0].amount > 50
        moves = run(runner, client, "history", GENESIS)
        assert moves and all(m.time > 1_200_000_000 and m.txid for m in moves)
        cands = run(runner, client, "candidates", 1)
        assert cands and {c.kind for c in cands} <= {
            "p2pkh", "p2sh", "v0_p2wpkh", "v0_p2wsh", "v1_p2tr", "op_return", "p2pk"}
        assert time.time() - max(c.last_seen for c in cands) < RECENT
        assert run(runner, client, "probe", GENESIS).tx_count > 1000


def test_ethereum_blockscout_and_routescan(runner):
    held = run(runner, named(Chain.ETH, "Blockscout"), "balances", EF)
    assert held[0].symbol == "ETH" and held[0].amount > 0
    assert all(h.contract and h.decimals is not None for h in held[1:])
    moves = run(runner, named(Chain.ETH, "Blockscout"), "history", EF)
    assert moves and all(m.time > 1_400_000_000 for m in moves)
    cands = run(runner, named(Chain.ETH, "Blockscout"), "candidates", 0)
    assert cands and time.time() - max(c.last_seen for c in cands) < RECENT
    probe = run(runner, named(Chain.ETH, "Blockscout"), "probe", cands[0].address)
    assert probe.tx_count >= 0 and not probe.is_contract
    assert run(runner, named(Chain.ETH, "Routescan"), "history", EF)


def test_optimism_blockscout(runner):
    assert run(runner, named(Chain.OP, "Blockscout"), "balances", EF)[0].symbol == "ETH"
    assert run(runner, named(Chain.OP, "Blockscout"), "candidates", 0)


@pytest.mark.parametrize("chain", list(EVM))
def test_evm_public_rpc(runner, lists, chain):
    tokens = lists.rpc_tokens(chain)[:5]
    assert tokens, f"the Uniswap list has no tokens for {chain.title}"
    client = named(chain, "public RPC", tokens=tokens)
    held = run(runner, client, "balances", EF)  # the Multicall3 call must decode
    assert held[0].symbol == chain.native
    cands = run(runner, client, "candidates", 0)
    assert cands and time.time() - cands[0].last_seen < RECENT
    # the first sender of a rollup block is a system address with code: look past it
    probes = [run(runner, client, "probe", c.address) for c in cands[:6]]
    assert not all(p.is_contract for p in probes)


def test_the_public_rpc_reads_the_wbtc_of_a_known_holder(runner, lists):
    """#404: the fallback for Blockscout must see tokens. The holder is Aave's public WBTC pool."""
    client = named(Chain.ETH, "public RPC", tokens=lists.rpc_tokens(Chain.ETH))
    held = {h.contract: h for h in run(runner, client, "balances", AAVE_WBTC)}
    wbtc = held["0x2260fac5e5542a773aa44fbcfedf7c193bc2c599"]
    assert (wbtc.symbol, wbtc.decimals, wbtc.unread) == ("WBTC", 8, False) and wbtc.amount > 0


def test_bnb_history_needs_the_nodereal_key(runner):
    keys = {"nodereal": os.environ.get("NODEREAL_KEY", "")}
    client = named(Chain.BSC, "public RPC", keys)
    if not keys["nodereal"]:
        with pytest.raises(UnavailableError):
            runner.one(client, "history", EF)
        pytest.skip("NODEREAL_KEY is not set")
    assert run(runner, client, "history", "0x8894E0a0c962CB723c1976a4421c95949bE2D4E3")


def test_solana_rpc_including_transaction_version_1(runner):
    client = named(Chain.SOL, "Solana RPC")
    assert run(runner, client, "balances", STAKE_PROGRAM)[0].symbol == "SOL"
    cands = run(runner, client, "candidates", 0)  # getBlock must accept version 1
    assert cands and time.time() - cands[0].last_seen < RECENT
    probe = run(runner, client, "probe", cands[0].address)
    assert not probe.is_contract and probe.balance >= 0
    assert run(runner, client, "history", cands[0].address) is not None


def test_tron_trongrid_and_the_public_full_node(runner):
    keys = {"trongrid": os.environ.get("TRONGRID_KEY", "")}
    client = named(Chain.TRX, "TronGrid", keys)
    assert run(runner, client, "balances", TRON_USDT)[0].symbol == "TRX"
    cands = run(runner, client, "candidates", 0)
    assert cands and all(c.address.startswith("T") for c in cands)
    assert run(runner, client, "history", cands[0].address) is not None
    assert run(runner, client, "probe", cands[0].address).balance >= 0


def test_cardano_koios(runner):
    client = named(Chain.ADA, "Koios")
    cands = run(runner, client, "candidates", 0)
    assert cands and all(c.address.startswith("stake1") for c in cands)
    stake = cands[0].address
    assert run(runner, client, "balances", stake)[0].symbol == "ADA"
    assert run(runner, client, "probe", stake).tx_count >= 1
    assert run(runner, client, "history", stake)


def test_the_token_lists_are_still_served(lists):
    for chain in (Chain.ETH, Chain.BSC, Chain.POL, Chain.ARB, Chain.BASE, Chain.OP):
        assert len(lists.vetted(chain)) > 20, chain
    assert len(lists.vetted(Chain.SOL)) > 100 and len(lists.vetted(Chain.TRX)) > 10
