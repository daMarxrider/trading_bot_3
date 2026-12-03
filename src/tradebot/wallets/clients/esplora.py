# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Bitcoin through an Esplora REST API: mempool.space, with blockstream.info as the fallback."""

from __future__ import annotations

from tradebot.wallets.core import Candidate, ChainClient, Holding, Plan, Probe, Request, Transfer

SAT = 10**8
PAGE = 25  #: confirmed transactions per page
MAX_PAGES = 8


def _get(base: str, route: str, address: str = "", **fill: str) -> Request:
    path = route.format(addr=address, **fill)
    return Request("GET", base + path, route)


def net_flow(tx: dict, address: str) -> int:
    """Satoshi the address gained (+) or lost (-) in ``tx``."""
    got = sum(o["value"] for o in tx["vout"] if o.get("scriptpubkey_address") == address)
    spent = sum(i["prevout"]["value"] for i in tx["vin"]
                if i.get("prevout") and i["prevout"].get("scriptpubkey_address") == address)
    return got - spent


def balance_sat(stats: dict) -> int:
    chain, pool = stats["chain_stats"], stats["mempool_stats"]
    return sum(s["funded_txo_sum"] - s["spent_txo_sum"] for s in (chain, pool))


class EsploraClient(ChainClient):
    def balances(self, address: str) -> Plan:
        stats = yield _get(self.base, "/address/{addr}", address)
        return [Holding("BTC", balance_sat(stats), 8)]

    def history(self, address: str) -> Plan:
        route = "/address/{addr}/txs"
        txs: list[dict] = []
        req = _get(self.base, route, address)
        for _ in range(MAX_PAGES):
            page = yield req
            confirmed = [t for t in page if t.get("status", {}).get("confirmed")]
            txs += confirmed
            if len(confirmed) < PAGE:
                break
            req = _get(self.base, "/address/{addr}/txs/chain/{last}", address,
                       last=confirmed[-1]["txid"])
        return [Transfer(t["status"]["block_time"], "BTC", net_flow(t, address) / SAT, t["txid"])
                for t in txs if net_flow(t, address)]

    def candidates(self, depth: int) -> Plan:
        block = yield _get(self.base, "/blocks/tip/hash")
        block = str(block).strip()
        for _ in range(depth):
            info = yield _get(self.base, "/block/{h}", h=block)
            block = info["previousblockhash"]
        txs = yield _get(self.base, "/block/{h}/txs/{start}", h=block, start="0")
        return [Candidate(o["scriptpubkey_address"], o["scriptpubkey_type"],
                          t["status"]["block_time"])
                for t in txs if not t["vin"][0].get("is_coinbase")
                for o in t["vout"] if o.get("scriptpubkey_address")]

    def probe(self, address: str) -> Plan:
        stats = yield _get(self.base, "/address/{addr}", address)
        return Probe(balance_sat(stats) / SAT, stats["chain_stats"]["tx_count"])
