# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Solana through a public JSON-RPC node (api.mainnet.solana.com, PublicNode as the fallback)."""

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
    UnavailableError,
)

LAMPORTS = 10**9
SYSTEM_PROGRAM = "11111111111111111111111111111111"
TOKEN_PROGRAMS = ("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA",
                  "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")
MAX_TXS = 50  #: transactions read per history run: one getTransaction call each
#: getBlock needs this: version 0 fails since transactions of version 1 exist (error -32015)
MAX_TX_VERSION = 1
SKIPPED_SLOTS = 5


def _rpc(base: str, method: str, params: list) -> Request:
    body = {"jsonrpc": "2.0", "id": 1, "method": method, "params": params}
    return Request("POST", base, "rpc:" + method, json=body)


def _ok(answer: dict):
    if answer.get("error"):
        raise UnavailableError(f"Solana RPC: {answer['error'].get('message')}")
    return answer["result"]


def _tx_moves(tx: dict, address: str, sig: str) -> list[Transfer]:
    meta = tx["meta"]
    if meta.get("err"):
        return []
    keys = [k["pubkey"] if isinstance(k, dict) else k
            for k in tx["transaction"]["message"]["accountKeys"]]
    out: list[Transfer] = []
    if address in keys:
        i = keys.index(address)
        out.append(Transfer(tx["blockTime"], "SOL",
                            (meta["postBalances"][i] - meta["preBalances"][i]) / LAMPORTS, sig))
    out += _token_moves(tx["blockTime"], meta, address, sig)
    return [t for t in out if t.delta]


def _token_moves(when: int, meta: dict, address: str, sig: str) -> list[Transfer]:
    totals: dict[str, float] = {}
    for sign, rows in ((1, meta.get("postTokenBalances") or []),
                       (-1, meta.get("preTokenBalances") or [])):
        for row in rows:
            if row.get("owner") == address:
                amt = row["uiTokenAmount"]
                totals[row["mint"]] = totals.get(row["mint"], 0.0) + sign * (
                    int(amt["amount"]) / 10 ** amt["decimals"])
    return [Transfer(when, mint, delta, sig, mint) for mint, delta in totals.items()]


class SolanaClient(ChainClient):
    def balances(self, address: str) -> Plan:
        lamports = _ok((yield _rpc(self.base, "getBalance", [address])))["value"]
        out = [Holding("SOL", lamports, 9)]
        mints: dict[str, tuple[int, int]] = {}
        for program in TOKEN_PROGRAMS:
            accounts = _ok((yield _rpc(self.base, "getTokenAccountsByOwner", [
                address, {"programId": program}, {"encoding": "jsonParsed"}])))["value"]
            for acc in accounts:
                info = acc["account"]["data"]["parsed"]["info"]
                raw, dec = mints.get(info["mint"], (0, info["tokenAmount"]["decimals"]))
                mints[info["mint"]] = (raw + int(info["tokenAmount"]["amount"]), dec)
        out += [Holding(mint, raw, dec, mint) for mint, (raw, dec) in mints.items() if raw]
        return out

    def history(self, address: str) -> Plan:
        query = [address, {"limit": MAX_TXS}]
        sigs = _ok((yield _rpc(self.base, "getSignaturesForAddress", query)))
        yield SYNC
        out: list[Transfer] = []
        for item in sigs:
            tx = _ok((yield _rpc(self.base, "getTransaction", [
                item["signature"],
                {"encoding": "jsonParsed", "maxSupportedTransactionVersion": MAX_TX_VERSION}])))
            if tx:
                out += _tx_moves(tx, address, item["signature"])
        return out

    def candidates(self, depth: int) -> Plan:
        slot = _ok((yield _rpc(self.base, "getSlot", [{"commitment": "finalized"}]))) - depth
        options = {"transactionDetails": "accounts", "rewards": False,
                   "maxSupportedTransactionVersion": MAX_TX_VERSION}
        for _ in range(SKIPPED_SLOTS):  # a slot can have no block
            answer = yield _rpc(self.base, "getBlock", [slot, options])
            if not answer.get("error"):
                break
            slot -= 1
        block = _ok(answer)
        return [Candidate(tx["transaction"]["accountKeys"][0]["pubkey"], "system",
                          block["blockTime"])
                for tx in block["transactions"] if not tx["meta"].get("err")]

    def probe(self, address: str) -> Plan:
        lamports = _ok((yield _rpc(self.base, "getBalance", [address])))["value"]
        info = _ok((yield _rpc(self.base, "getAccountInfo", [address, {"encoding": "base64"}])))
        sigs = _ok((yield _rpc(self.base, "getSignaturesForAddress", [address, {"limit": 100}])))
        owner = (info["value"] or {}).get("owner")
        return Probe(lamports / LAMPORTS, len(sigs), is_contract=owner != SYSTEM_PROGRAM)
