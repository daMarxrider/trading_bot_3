# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The explorer clients, one module per chain family, and the order they are tried in (#312).

``build_clients`` is the one place that knows which explorers serve which chain: keyless ones first,
key-based ones only when the user entered a key, a public RPC node last. Tests point every
endpoint at a local fake service through ``endpoints``.
"""

from __future__ import annotations

from tradebot.wallets.clients.cardano import KoiosClient
from tradebot.wallets.clients.esplora import EsploraClient
from tradebot.wallets.clients.evm import BlockscoutClient, EtherscanClient, EvmRpcClient
from tradebot.wallets.clients.solana import SolanaClient
from tradebot.wallets.clients.tron import TronGridClient
from tradebot.wallets.core import EVM, Chain, ChainClient

ENDPOINTS = {
    "mempool": "https://mempool.space/api",
    "blockstream": "https://blockstream.info/api",
    "routescan": "https://api.routescan.io/v2/network/mainnet/evm/1/etherscan/api",
    "etherscan": "https://api.etherscan.io/v2/api",
    "nodereal": "https://bsc-mainnet.nodereal.io/v1/{key}",
    "solana": "https://api.mainnet.solana.com",
    "solana-publicnode": "https://solana-rpc.publicnode.com",
    "trongrid": "https://api.trongrid.io",
    "tron-node": "https://tron-rpc.publicnode.com",
    "koios": "https://api.koios.rest/api/v1",
}
#: seconds between two requests to one host, below the documented limits (see the PR)
INTERVALS = {"mempool": 1.0, "blockstream": 1.0, "blockscout": 0.5, "routescan": 0.6,
             "etherscan": 0.4, "rpc": 0.2, "solana": 0.3, "trongrid": 2.7, "trongrid-key": 0.6,
             "koios": 0.3}
KEYS = ("etherscan", "nodereal", "trongrid")  #: the optional keys the user can enter


def _evm(chain: Chain, keys: dict, tokens: list, url: dict) -> list[ChainClient]:
    spec = EVM[chain]
    out: list[ChainClient] = []
    if spec["blockscout"]:
        base = url.get(f"{chain.value}-blockscout", spec["blockscout"])
        out.append(BlockscoutClient(chain, base, interval=INTERVALS["blockscout"],
                                    name="Blockscout"))
    if chain is Chain.ETH:
        out.append(EtherscanClient(chain, url["routescan"], interval=INTERVALS["routescan"],
                                   name="Routescan"))
    history = url["nodereal"].format(key=keys["nodereal"]) if (
        chain is Chain.BSC and keys.get("nodereal")) else ""
    out.append(EvmRpcClient(chain, url.get(f"{chain.value}-rpc", spec["rpc"]), tokens=tokens,
                            history_base=history, interval=INTERVALS["rpc"]))
    if keys.get("etherscan"):
        out.append(EtherscanClient(chain, url["etherscan"], keys["etherscan"],
                                   INTERVALS["etherscan"], chain_id=spec["id"]))
    return out


def build_clients(chain: Chain, keys: dict | None = None, tokens: list | None = None,
                  endpoints: dict | None = None) -> list[ChainClient]:
    """The clients of ``chain`` in the order they are tried. ``tokens`` are the vetted
    (contract, symbol, decimals) the EVM RPC client reads balances of."""
    keys, url = keys or {}, {**ENDPOINTS, **(endpoints or {})}
    if chain.is_evm:
        return _evm(chain, keys, tokens or [], url)
    if chain is Chain.BTC:
        return [EsploraClient(chain, url["mempool"], interval=INTERVALS["mempool"],
                              name="mempool.space"),
                EsploraClient(chain, url["blockstream"], interval=INTERVALS["blockstream"],
                              name="blockstream.info")]
    if chain is Chain.SOL:
        return [SolanaClient(chain, url["solana"], interval=INTERVALS["solana"], name="Solana RPC"),
                SolanaClient(chain, url["solana-publicnode"], interval=INTERVALS["solana"],
                             name="PublicNode")]
    if chain is Chain.TRX:
        key = keys.get("trongrid", "")
        slow = INTERVALS["trongrid-key" if key else "trongrid"]
        return [TronGridClient(chain, url["trongrid"], key, slow, node=url["tron-node"])]
    return [KoiosClient(chain, url["koios"], interval=INTERVALS["koios"], name="Koios")]
