# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Cardano through Koios (keyless community API). Wallets are queried by stake address: one wallet
is many payment addresses under one stake key."""

from __future__ import annotations

from tradebot.wallets.core import (
    SYNC,
    Candidate,
    ChainClient,
    Holding,
    Plan,
    Probe,
    Request,
    Transfer,
    WalletError,
)

LOVELACE = 10**6
BATCH = 8  #: hashes per tx_info call (the public tier limits a body to 1 kB)
MAX_TXS = 40


def asset_symbol(name_hex: str, fallback: str) -> str:
    try:
        text = bytes.fromhex(name_hex).decode("ascii")
    except (ValueError, UnicodeDecodeError):
        return fallback
    return text if text.isprintable() and text else fallback


def unit(asset: dict) -> str:
    return asset["policy_id"] + (asset.get("asset_name") or "")


def tx_moves(tx: dict, stake: str) -> list[Transfer]:
    """What ``tx`` did to the wallet: the ADA and every token, outputs minus inputs."""
    totals: dict[tuple[str, str | None], float] = {}

    def add(side: list[dict], sign: int) -> None:
        for io in side:
            if io.get("stake_addr") != stake:
                continue
            key = ("ADA", None)
            totals[key] = totals.get(key, 0.0) + sign * int(io["value"]) / LOVELACE
            for a in io.get("asset_list") or []:
                size = int(a["quantity"]) / 10 ** (a.get("decimals") or 0)
                k = (asset_symbol(a.get("asset_name") or "", a["policy_id"][:8]), unit(a))
                totals[k] = totals.get(k, 0.0) + sign * size

    add(tx["outputs"], 1)
    add(tx["inputs"], -1)
    return [Transfer(tx["tx_timestamp"], sym, delta, tx["tx_hash"], contract)
            for (sym, contract), delta in totals.items() if delta]


class KoiosClient(ChainClient):
    def _post(self, route: str, body: dict, params: tuple = ()) -> Request:
        return Request("POST", self.base + route, route, params, json=body)

    def resolve_stake(self, address: str) -> Plan:
        """The stake address of a payment address (done once, when the wallet is added)."""
        rows = yield self._post("/address_info", {"_addresses": [address]})
        stake = rows[0].get("stake_address") if rows else None
        if not stake:
            raise WalletError("this address has no stake address, so it cannot be watched")
        return stake

    def balances(self, stake: str) -> Plan:
        info = yield self._post("/account_info", {"_stake_addresses": [stake]})
        out = [Holding("ADA", int(info[0]["total_balance"]) if info else 0, 6)]
        rows = yield self._post("/account_assets", {"_stake_addresses": [stake]})
        for a in (rows[0].get("asset_list") if rows else None) or []:
            raw = int(a["quantity"])
            if raw:
                out.append(Holding(asset_symbol(a.get("asset_name") or "", a["fingerprint"]), raw,
                                   a.get("decimals") or 0, unit(a)))
        return out

    def history(self, stake: str) -> Plan:
        params = (("limit", str(MAX_TXS)),)
        txs = yield self._post("/account_txs", {"_stake_address": stake}, params)
        hashes = [t["tx_hash"] for t in txs]
        yield SYNC
        out: list[Transfer] = []
        for i in range(0, len(hashes), BATCH):
            batch = hashes[i:i + BATCH]
            batch = (batch * BATCH)[:BATCH]  # a full batch, so every body has one size
            infos = yield self._post("/tx_info", {"_tx_hashes": batch})
            for tx in {t["tx_hash"]: t for t in infos}.values():  # padding repeats hashes
                out += tx_moves(tx, stake)
        return out

    def candidates(self, depth: int) -> Plan:
        params = (("tx_count", "gt.0"), ("limit", "1"), ("offset", str(depth)),
                  ("select", "hash,block_time"))
        block = (yield Request("GET", self.base + "/blocks", "/blocks", params))[0]
        txs = yield self._post("/block_txs", {"_block_hashes": [block["hash"]]})
        hashes = [t["tx_hash"] for t in txs][:BATCH]
        hashes = (hashes * BATCH)[:BATCH]
        infos = yield self._post("/tx_info", {"_tx_hashes": hashes})
        return [Candidate(o["stake_addr"], "stake", block["block_time"])
                for tx in infos for o in tx["outputs"] if o.get("stake_addr")]

    def probe(self, stake: str) -> Plan:
        info = yield self._post("/account_info", {"_stake_addresses": [stake]})
        txs = yield self._post("/account_txs", {"_stake_address": stake}, (("limit", "100"),))
        return Probe(int(info[0]["total_balance"]) / LOVELACE if info else 0.0, len(txs))
