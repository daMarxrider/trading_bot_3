# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Tron through TronGrid (keyless, with an optional key for the higher limit). Recent blocks for
decoys come from a public full node (PublicNode), which spares TronGrid's credits."""

from __future__ import annotations

from dataclasses import dataclass

from tradebot.wallets.core import (
    SYNC,
    Candidate,
    ChainClient,
    Holding,
    Plan,
    Probe,
    Request,
    Transfer,
    b58check_encode,
)

SUN = 10**6
MAX_PAGES = 2
PAGE = "50"


def _base58(address: str) -> str:
    """A node answers hex (``41...``) even when asked for ``visible``; Base58 passes through."""
    if len(address) == 42 and address.startswith("41"):
        return b58check_encode(bytes.fromhex(address))
    return address


def _transfer_moves(tx: dict, me: str) -> list[Transfer]:
    contract = tx["raw_data"]["contract"][0]
    ok = tx["ret"][0].get("contractRet") == "SUCCESS"
    value = contract["parameter"]["value"]
    sender = _base58(value["owner_address"])
    fee = tx["ret"][0].get("fee", 0) if sender == me else 0
    amount = 0
    if contract["type"] == "TransferContract" and ok:
        amount = (value["amount"] if _base58(value["to_address"]) == me else 0) - (
            value["amount"] if sender == me else 0)
    delta = (amount - fee) / SUN
    return [Transfer(tx["block_timestamp"] // 1000, "TRX", delta, tx["txID"])] if delta else []


def _trc20_move(item: dict, me: str) -> Transfer:
    info = item["token_info"]
    amount = int(item["value"]) / 10 ** int(info["decimals"])
    delta = (amount if item["to"] == me else 0) - (amount if item["from"] == me else 0)
    return Transfer(item["block_timestamp"] // 1000, info["symbol"], delta,
                    item["transaction_id"], info["address"])


@dataclass
class TronGridClient(ChainClient):
    node: str = ""  #: public full node for recent blocks
    name: str = "TronGrid"

    def _get(self, route: str, address: str, params: tuple = ()) -> Request:
        head = (("TRON-PRO-API-KEY", self.key),) if self.key else ()
        return Request("GET", self.base + route.format(addr=address), route, params, headers=head)

    def balances(self, address: str) -> Plan:
        answer = yield self._get("/v1/accounts/{addr}", address)
        data = (answer.get("data") or [{}])[0]  # empty for an address that was never activated
        out = [Holding("TRX", int(data.get("balance", 0)), 6)]
        for entry in data.get("trc20", []):
            for contract, raw in entry.items():
                if int(raw):
                    out.append(Holding(contract, int(raw), None, contract))
        return out

    def _pages(self, route: str, address: str) -> Plan:
        rows: list[dict] = []
        params = (("limit", PAGE), ("only_confirmed", "true"))
        for _ in range(MAX_PAGES):
            page = yield self._get(route, address, params)
            rows += page.get("data", [])
            finger = (page.get("meta") or {}).get("fingerprint")
            if not finger:
                break
            params = (("limit", PAGE), ("only_confirmed", "true"), ("fingerprint", finger))
        return rows

    def history(self, address: str) -> Plan:
        out: list[Transfer] = []
        for tx in (yield from self._pages("/v1/accounts/{addr}/transactions", address)):
            out += _transfer_moves(tx, address)
        yield SYNC
        for item in (yield from self._pages("/v1/accounts/{addr}/transactions/trc20", address)):
            out.append(_trc20_move(item, address))
        return [t for t in out if t.delta]

    def candidates(self, depth: int) -> Plan:
        body = {"visible": True}
        route = "/wallet/getnowblock"
        block = yield Request("POST", self.node + route, route, json=body)
        if depth:
            number = block["block_header"]["raw_data"]["number"] - depth
            route = "/wallet/getblockbynum"
            block = yield Request("POST", self.node + route, route,
                                  json={"num": number, "visible": True})
        when = block["block_header"]["raw_data"]["timestamp"] // 1000
        out = []
        for tx in block.get("transactions", []):
            contract = tx["raw_data"]["contract"][0]
            if contract["type"] == "TransferContract" and tx["ret"][0]["contractRet"] == "SUCCESS":
                owner = _base58(contract["parameter"]["value"]["owner_address"])
                out.append(Candidate(owner, "account", when))
        return out

    def probe(self, address: str) -> Plan:
        answer = yield self._get("/v1/accounts/{addr}", address)
        data = (answer.get("data") or [{}])[0]
        txs = yield self._get("/v1/accounts/{addr}/transactions", address, (("limit", "200"),))
        return Probe(int(data.get("balance", 0)) / SUN, len(txs.get("data", [])),
                     is_contract=data.get("type") == "Contract")
