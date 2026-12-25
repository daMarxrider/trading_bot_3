# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Local fake explorers for the wallet tests (#312): a small HTTP server per chain that answers the
real request shapes with fixed data. No network, no real wallets. ``tests/test_wallets_contract.py``
checks that the real explorers still answer the way these fakes do."""

from __future__ import annotations

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qsl, urlsplit

NOW = 1_800_000_000
DAY = 86400
USER_BTC = "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq"  # BIP173 documentation address
USER_ETH = "0xde0B295669a9FD93d5F28D9Ec85E40f4cb697BAe"  # a public, well-known address
USER_SOL = "Stake11111111111111111111111111111111111111"  # the Stake program: a public address
USER_TRX = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"  # the USDT contract, a public address
USER_ADA = "stake1uyehkck0lajq8gr28t9uxnuvgcqrc6070x3k9r8048z8y5gh6ffgw"  # from the Koios spec


class StatusError(Exception):
    def __init__(self, code: int, headers: dict | None = None):
        self.code, self.headers = code, headers or {}


class Fake:
    """An HTTP server on a free local port. ``route(method, path, query, body)`` returns JSON data
    (or a str for a text answer) or raises :class:`StatusError`. Requests are kept in ``hits``."""

    def __init__(self, route):
        self.route, self.hits = route, []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def _serve(self, method: str) -> None:
                url = urlsplit(self.path)
                size = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(size) if size else b""
                body = json.loads(raw) if raw else None
                query = dict(parse_qsl(url.query))
                outer.hits.append((method, url.path, query, body))
                try:
                    data, code, head = outer.route(method, url.path, query, body), 200, {}
                except StatusError as st:
                    data, code, head = {"error": st.code}, st.code, st.headers
                payload = data if isinstance(data, str) else json.dumps(data)
                self.send_response(code)
                for k, v in head.items():
                    self.send_header(k, v)
                self.end_headers()
                self.wfile.write(payload.encode())

            def do_GET(self):
                self._serve("GET")

            def do_POST(self):
                self._serve("POST")

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def stop(self) -> None:
        self.server.shutdown()
        self.server.server_close()

    def paths(self) -> list[str]:
        return [h[1] for h in self.hits]


# ---------------------------------------------------------------- Bitcoin (Esplora)

def btc_tx(txid: str, when: int, outs: list[tuple[str, int]],
           ins: list[tuple[str, int]] | None = None, kind: str = "v0_p2wpkh") -> dict:
    vin = [{"prevout": {"scriptpubkey_address": a, "value": v}} for a, v in ins or []]
    return {"txid": txid, "vin": vin or [{"is_coinbase": True}],
            "vout": [{"scriptpubkey_address": a, "value": v, "scriptpubkey_type": kind}
                     for a, v in outs],
            "status": {"confirmed": True, "block_time": when}}


def esplora(addresses: dict, blocks: dict):
    """``addresses``: addr -> {funded, spent, tx_count, txs}; ``blocks``: hash -> {prev, txs}."""
    def route(method, path, query, body):
        parts = path.strip("/").split("/")
        if path == "/blocks/tip/hash":
            return blocks["tip"]
        if parts[0] == "block" and len(parts) == 2:
            return {"previousblockhash": blocks[parts[1]]["prev"]}
        if parts[0] == "block":
            return blocks[parts[1]]["txs"]
        info = addresses[parts[1]]
        if len(parts) == 3:
            return info["txs"]
        return {"address": parts[1], "mempool_stats": {"funded_txo_sum": 0, "spent_txo_sum": 0},
                "chain_stats": {"funded_txo_sum": info["funded"], "spent_txo_sum": info["spent"],
                                "tx_count": info["tx_count"]}}
    return route


# ---------------------------------------------------------------- Blockscout

def iso(when: int) -> str:
    from datetime import UTC, datetime

    return datetime.fromtimestamp(when, UTC).strftime("%Y-%m-%dT%H:%M:%S.000000Z")


def blockscout(accounts: dict, recent: list[dict]):
    """``accounts``: addr -> {balance, tokens, txs (list of pages), transfers (pages), contract,
    tagged, count}; ``recent`` the items of ``/transactions``."""
    def pages(items: list, query: dict) -> dict:
        n = int(query.get("page_no", 0))
        more = {"next_page_params": {"page_no": n + 1}} if n + 1 < len(items) else {}
        return {"items": items[n], **more}

    def route(method, path, query, body):
        parts = path.strip("/").split("/")
        if parts[0] == "transactions":
            return {"items": recent}
        acct = accounts[parts[1].lower()]
        tail = parts[2] if len(parts) > 2 else ""
        return {"": lambda: {"coin_balance": str(acct["balance"]), "is_contract": acct.get(
                    "contract", False), "public_tags": acct.get("tagged", [])},
                "token-balances": lambda: acct.get("tokens", []),
                "counters": lambda: {"transactions_count": str(acct.get("count", 1))},
                "transactions": lambda: pages(acct.get("txs", [[]]), query),
                "token-transfers": lambda: pages(acct.get("transfers", [[]]), query)}[tail]()
    return route


def bs_tx(txid: str, when: int, parties: tuple[str, str], value: int, **opt) -> dict:
    """A native transfer; ``fee`` and ``ok`` (default free and successful) are options."""
    return {"hash": txid, "timestamp": iso(when),
            "from": {"hash": parties[0], "is_contract": False}, "to": {"hash": parties[1]},
            "value": str(value), "status": "ok" if opt.get("ok", True) else "error",
            "fee": {"value": str(opt.get("fee", 0))}}


def bs_transfer(txid: str, when: int, parties: tuple[str, str], value: int, token: dict) -> dict:
    return {"transaction_hash": txid, "timestamp": iso(when), "from": {"hash": parties[0]},
            "to": {"hash": parties[1]}, "token": token,
            "total": {"value": str(value), "decimals": token["decimals"]}}


def bs_token(contract: str, symbol: str, decimals: int = 18) -> dict:
    return {"address_hash": contract, "symbol": symbol, "decimals": str(decimals), "type": "ERC-20"}


# ---------------------------------------------------------------- Etherscan API shape

def etherscan(data: dict):
    """``data``: action -> list of rows; the balance as a string."""
    def route(method, path, query, body):
        rows = data[query["action"]]
        return {"status": "1", "message": "OK", "result": rows}
    return route


# ---------------------------------------------------------------- EVM JSON-RPC

def encode_results(values: list[int | None]) -> str:
    """An ``aggregate3`` answer: (success, returnData) for every call."""
    def w(v: int) -> str:
        return f"{v:064x}"

    items = [w(1) + w(64) + w(32) + w(v) if v is not None else w(0) + w(64) + w(0)
             for v in values]
    offsets, at = [], len(values) * 32
    for it in items:
        offsets.append(at)
        at += len(it) // 2
    return "0x" + w(32) + w(len(values)) + "".join(w(o) for o in offsets) + "".join(items)


def decode_calls(data: str) -> tuple[str, list[str]]:
    """``(owner, [token contract of each call])`` of an ``aggregate3`` calldata."""
    raw = bytes.fromhex(data[10:])

    def word(at: int) -> int:
        return int.from_bytes(raw[at:at + 32], "big")

    start = word(0)
    base = start + 32
    tokens, owner = [], ""
    for i in range(word(start)):
        e = base + word(base + 32 * i)
        tokens.append("0x" + raw[e + 12:e + 32].hex())
        at = e + word(e + 64) + 32
        owner = "0x" + raw[at + 16:at + 36].hex()
    return owner, tokens


def evm_rpc(world: dict):
    """``world``: balance (addr -> wei), tokens (addr -> {contract: raw, None: the call fails}), code, nonce,
    block (dict with transactions), head, transfers (addr -> nr_getAssetTransfers answers)."""
    def call(params):
        owner, tokens = decode_calls(params[0]["data"])
        held = world["tokens"].get(owner, {})
        return encode_results([held.get(t, 0) for t in tokens])

    def assets(params):
        spec = params[0]
        side = spec.get("toAddress") or spec.get("fromAddress")
        mine = world["transfers"].get(side.lower(), {})
        return mine.get("to" if "toAddress" in spec else "from", {"transfers": []})

    def route(method, path, query, body):
        params = body["params"]
        key = params[0].lower() if params and isinstance(params[0], str) else ""
        table = {
            "eth_getBalance": lambda: hex(world["balance"].get(key, 0)),
            "eth_call": lambda: call(params),
            "eth_blockNumber": lambda: hex(world["head"]),
            "eth_getBlockByNumber": lambda: world["block"],
            "eth_getCode": lambda: world["code"].get(key, "0x"),
            "eth_getTransactionCount": lambda: hex(world["nonce"].get(key, 1)),
            "nr_getAssetTransfers": lambda: assets(params)}
        return _ok(table[body["method"]]())
    return route


def _ok(result):
    return {"jsonrpc": "2.0", "id": 1, "result": result}


# ---------------------------------------------------------------- Solana

def solana(world: dict):
    """``world``: balance, accounts (addr -> program -> token accounts), sigs, txs, slot, block,
    owner (addr -> program)."""
    def tokens(p):
        held = world["accounts"].get(p[0], {}).get(p[1]["programId"], [])
        return {"value": [{"account": {"data": {"parsed": {"info": i}}}} for i in held]}

    def tx(p):
        assert p[1]["maxSupportedTransactionVersion"] == 1
        return world["txs"][p[0]]

    def block(p):
        assert p[1]["maxSupportedTransactionVersion"] == 1
        return world["block"]

    def route(method, path, query, body):
        p = body["params"]
        who = p[0] if p and isinstance(p[0], str) else ""
        owner = world["owner"].get(who, "11111111111111111111111111111111")
        table = {
            "getBalance": lambda: {"value": world["balance"].get(p[0], 0)},
            "getTokenAccountsByOwner": lambda: tokens(p),
            "getSignaturesForAddress": lambda: world["sigs"].get(p[0], [])[:p[1]["limit"]],
            "getTransaction": lambda: tx(p), "getSlot": lambda: world["slot"],
            "getBlock": lambda: block(p), "getAccountInfo": lambda: {"value": {"owner": owner}}}
        return _ok(table[body["method"]]())
    return route


# ---------------------------------------------------------------- Tron (TronGrid + full node)

def trongrid(world: dict):
    """``world``: accounts (addr -> data), txs, trc20 (addr -> pages), block."""
    def route(method, path, query, body):
        if path in ("/wallet/getnowblock", "/wallet/getblockbynum"):
            return world["block"]
        parts = path.strip("/").split("/")
        addr = parts[2]
        if len(parts) == 3:
            return {"data": [world["accounts"][addr]] if addr in world["accounts"] else []}
        table = world["trc20"] if parts[-1] == "trc20" else world["txs"]
        pages = table.get(addr, [[]])
        n = int(query.get("fingerprint", 0))
        meta = {"fingerprint": str(n + 1)} if n + 1 < len(pages) else {}
        return {"data": pages[n], "meta": meta}
    return route


# ---------------------------------------------------------------- Cardano (Koios)

def koios(world: dict):
    """``world``: info (stake -> account_info row), assets, txs (stake -> rows), tx_info (hash ->
    row), blocks, block_txs, address_info."""
    def route(method, path, query, body):
        name = path.rsplit("/", 1)[-1]
        table = {
            "account_info": lambda: [world["info"][s] for s in body["_stake_addresses"]
                                     if s in world["info"]],
            "account_assets": lambda: [
                {"stake_address": s, "asset_list": world["assets"].get(s, [])}
                                       for s in body["_stake_addresses"]],
            "account_txs": lambda: world["txs"].get(body["_stake_address"], [])[
                :int(query.get("limit", 1000))],
            "tx_info": lambda: [world["tx_info"][h] for h in body["_tx_hashes"]],
            "blocks": lambda: world["blocks"], "block_txs": lambda: world["block_txs"],
            "address_info": lambda: world["address_info"]}
        return table[name]()
    return route
