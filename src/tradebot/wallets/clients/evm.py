# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The EVM chains (Ethereum, BNB Smart Chain, Polygon, Arbitrum, Base, OP): one address format,
so one client per kind of explorer, parameterised by the chain (``core.EVM``)."""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime

from tradebot.wallets.core import (
    MULTICALL3,
    SYNC,
    Candidate,
    ChainClient,
    Holding,
    Plan,
    Probe,
    Request,
    Transfer,
    UnavailableError,
    UnsupportedError,
)

AGGREGATE3 = "82ad56cb"
BALANCE_OF = "70a08231"
WEI = 10**18
MAX_PAGES = 4
CHUNK = 150  #: tokens per Multicall3 call


# ------------------------------------------------------------ ABI of Multicall3.aggregate3

def _word(value: int) -> str:
    return f"{value:064x}"


def encode_balance_calls(tokens: list[tuple[str, str, int]], owner: str) -> str:
    """``aggregate3`` calldata asking every token's ``balanceOf(owner)`` in one ``eth_call``."""
    inner = BALANCE_OF + owner.lower().removeprefix("0x").rjust(64, "0")
    size = 32 * 3 + 32 + 64  # target, allowFailure, offset, length, padded data
    n = len(tokens)
    head = _word(32) + _word(n) + "".join(_word(n * 32 + i * size) for i in range(n))
    body = "".join(
        _word(int(t[0], 16)) + _word(1) + _word(96) + _word(len(inner) // 2) + inner.ljust(128, "0")
        for t in tokens)
    return "0x" + AGGREGATE3 + head + body


def decode_balances(result: str) -> list[int | None]:
    """The ``balanceOf`` of each call of an ``aggregate3`` answer, None where the call failed."""
    raw = bytes.fromhex(result.removeprefix("0x"))

    def word(at: int) -> int:
        return int.from_bytes(raw[at:at + 32], "big")

    base = word(0)
    out: list[int | None] = []
    for i in range(word(base)):
        item = base + 32 + word(base + 32 + i * 32)
        data_at = item + word(item + 32)
        ok, size = word(item), word(data_at)
        out.append(word(data_at + 32) if ok and size >= 32 else None)
    return out


def _num(value) -> int:
    if isinstance(value, str):
        return int(value, 16) if value.startswith("0x") else int(value or 0)
    return int(value or 0)


# ------------------------------------------------------------ JSON-RPC (balances, decoys)

def _rpc(base: str, method: str, params: list) -> Request:
    body = {"jsonrpc": "2.0", "id": 1, "method": method, "params": params}
    return Request("POST", base, "rpc:" + method, json=body)


def _result(answer: dict):
    if answer.get("error"):
        raise UnavailableError(f"RPC error: {answer['error'].get('message', answer['error'])}")
    if answer.get("result") is None:
        raise UnavailableError("RPC error: an answer without a result")
    return answer["result"]


@dataclass
class EvmRpcClient(ChainClient):
    """Public JSON-RPC: native balance, vetted-token balances through Multicall3, recent senders
    for decoys. History only through NodeReal's ``nr_getAssetTransfers`` and only with a key."""

    tokens: list[tuple[str, str, int]] = field(default_factory=list)  #: contract, symbol, decimals
    history_base: str = ""  #: NodeReal's URL for this chain, with the user's key
    name: str = "public RPC"

    def balances(self, address: str) -> Plan:
        native = _num(_result((yield _rpc(self.base, "eth_getBalance", [address, "latest"]))))
        out = [Holding(self.chain.native, native, 18)]
        for i in range(0, len(self.tokens), CHUNK):
            chunk = self.tokens[i:i + CHUNK]
            call = {"to": MULTICALL3, "data": encode_balance_calls(chunk, address)}
            raw = _result((yield _rpc(self.base, "eth_call", [call, "latest"])))
            amounts = decode_balances(raw)
            if len(amounts) != len(chunk):
                raise UnavailableError(
                    f"RPC error: {len(amounts)} of {len(chunk)} token balances answered")
            for (contract, symbol, decimals), amount in zip(chunk, amounts, strict=True):
                if amount is None:  # the call failed: not the same as holding none
                    out.append(Holding(symbol, 0, decimals, contract.lower(), unread=True))
                elif amount:
                    out.append(Holding(symbol, amount, decimals, contract.lower()))
        return out

    def history(self, address: str) -> Plan:
        if not self.history_base:
            raise UnsupportedError("history on this chain needs a NodeReal key")
        moves: list[Transfer] = []
        for side in ("toAddress", "fromAddress"):
            spec = {"category": ["external", "internal", "20"], side: address, "order": "desc",
                    "maxCount": "0x64"}
            answer = _result((yield _rpc(self.history_base, "nr_getAssetTransfers", [spec])))
            sign = 1 if side == "toAddress" else -1
            moves += [self._transfer(t, sign) for t in answer.get("transfers", [])]
        return [m for m in moves if m.delta]

    def _transfer(self, t: dict, sign: int) -> Transfer:
        token = t["category"] == "20"
        decimals = _num(t.get("decimal")) if token else 18
        contract = (t.get("contractAddress") or "").lower() or None
        return Transfer(_num(t.get("blockTimeStamp")),
                        (t.get("asset") if token else self.chain.native) or "?",
                        sign * _num(t["value"]) / 10 ** (decimals or 18), t.get("hash", ""),
                        contract if token else None)

    def candidates(self, depth: int) -> Plan:
        head = _num(_result((yield _rpc(self.base, "eth_blockNumber", []))))
        block = _result((yield _rpc(self.base, "eth_getBlockByNumber", [hex(head - depth), True])))
        when = _num(block["timestamp"])
        return [Candidate(t["from"], "eoa", when) for t in block["transactions"]]

    def probe(self, address: str) -> Plan:
        bal = _num(_result((yield _rpc(self.base, "eth_getBalance", [address, "latest"]))))
        code = _result((yield _rpc(self.base, "eth_getCode", [address, "latest"])))
        nonce = _result((yield _rpc(self.base, "eth_getTransactionCount", [address, "latest"])))
        return Probe(bal / WEI, _num(nonce), is_contract=code not in ("0x", "0x0"))


# ------------------------------------------------------------ Blockscout (keyless)

def _next_page(answer: dict) -> tuple:
    nxt = answer.get("next_page_params") or {}
    return tuple(sorted((k, str(v)) for k, v in nxt.items()))


def _iso(stamp: str) -> int:
    return int(datetime.fromisoformat(stamp.replace("Z", "+00:00")).timestamp())


class BlockscoutClient(ChainClient):
    """Blockscout's ``/api/v2``: plain JSON, no key."""

    def _get(self, route: str, address: str = "", params: tuple = ()) -> Request:
        return Request("GET", self.base + route.format(addr=address), route, params)

    def balances(self, address: str) -> Plan:
        info = yield self._get("/addresses/{addr}", address)
        out = [Holding(self.chain.native, _num(info.get("coin_balance")), 18)]
        tokens = yield self._get("/addresses/{addr}/token-balances", address)
        if not isinstance(tokens, list):
            raise UnavailableError(f"{self.name}: no token list in the answer")
        for item in tokens:
            tok = item["token"]
            if tok.get("type") == "ERC-20":
                value, decimals = item.get("value"), tok.get("decimals")
                out.append(Holding(tok.get("symbol") or "?", _num(value),
                                   None if decimals is None else _num(decimals),
                                   tok["address_hash"].lower(), unread=value is None))
        return out

    def _pages(self, route: str, address: str) -> Plan:
        items: list[dict] = []
        params: tuple = ()
        for _ in range(MAX_PAGES):
            page = yield self._get(route, address, params)
            items += page["items"]
            params = _next_page(page)
            if not params:
                break
        return items

    def history(self, address: str) -> Plan:
        me = address.lower()
        out: list[Transfer] = []
        for tx in (yield from self._pages("/addresses/{addr}/transactions", address)):
            out.append(_native(tx, me, self.chain.native))
        yield SYNC
        for tr in (yield from self._pages("/addresses/{addr}/token-transfers", address)):
            out += _token(tr, me)
        return [t for t in out if t.delta]

    def candidates(self, depth: int) -> Plan:
        params = (("filter", "validated"),)
        page = yield self._get("/transactions", "", params)
        for _ in range(depth):
            page = yield self._get("/transactions", "", _next_page(page) or params)
        return [Candidate(t["from"]["hash"], "eoa", _iso(t["timestamp"]))
                for t in page["items"] if not t["from"].get("is_contract")]

    def probe(self, address: str) -> Plan:
        info = yield self._get("/addresses/{addr}", address)
        count = yield self._get("/addresses/{addr}/counters", address)
        tagged = bool(info.get("public_tags") or info.get("name"))
        return Probe(_num(info.get("coin_balance")) / WEI, _num(count["transactions_count"]),
                     bool(info.get("is_contract")), tagged)


def _native(tx: dict, me: str, symbol: str) -> Transfer:
    sender = tx["from"]["hash"].lower()
    ok = tx.get("status") == "ok" or tx.get("result") == "success"
    value = _num(tx["value"]) if ok else 0
    fee = _num((tx.get("fee") or {}).get("value")) if sender == me else 0
    to = (tx.get("to") or {}).get("hash", "").lower()
    delta = (value if to == me else 0) - (value if sender == me else 0) - fee
    return Transfer(_iso(tx["timestamp"]), symbol, delta / WEI, tx["hash"])


def _token(tr: dict, me: str) -> list[Transfer]:
    tok, total = tr["token"], tr["total"]
    if tok.get("type") != "ERC-20" or total.get("value") is None:
        return []
    amount = _num(total["value"]) / 10 ** _num(total.get("decimals") or tok.get("decimals"))
    frm, to = tr["from"]["hash"].lower(), tr["to"]["hash"].lower()
    delta = (amount if to == me else 0) - (amount if frm == me else 0)
    return [Transfer(_iso(tr["timestamp"]), tok.get("symbol") or "?", delta,
                     tr.get("transaction_hash", ""), tok["address_hash"].lower())]


# ------------------------------------------------------------ Etherscan-style

@dataclass
class EtherscanClient(ChainClient):
    """The Etherscan API shape. Routescan answers it without a key (2 requests a second); Etherscan
    V2 needs the user's key, takes a ``chainid`` and covers only the chains of its plan.

    History only: its balance call knows the coin but no tokens, so as a fallback for a failed
    Blockscout it made every token vanish without an error (#404)."""

    chain_id: int | None = None
    name: str = "Etherscan API"

    def _query(self, action: str, address: str, extra: tuple = ()) -> Request:
        params = [("module", "account"), ("action", action), ("address", address), *extra]
        if self.chain_id:
            params.insert(0, ("chainid", str(self.chain_id)))
        if self.key:
            params.append(("apikey", self.key))
        return Request("GET", self.base, "etherscan:" + action, tuple(params))

    @staticmethod
    def _rows(answer: dict) -> list:
        result = answer.get("result")
        if answer.get("status") == "1" and isinstance(result, list):
            return result
        if answer.get("message") == "No transactions found":
            return []
        raise UnavailableError(f"Etherscan API: {answer.get('message')} {result}")

    def history(self, address: str) -> Plan:
        me = address.lower()
        page = (("page", "1"), ("offset", "100"), ("sort", "desc"))
        txs = self._rows((yield self._query("txlist", address, page)))
        toks = self._rows((yield self._query("tokentx", address, page)))
        out = [_scan_native(t, me, self.chain.native) for t in txs]
        out += [_scan_token(t, me) for t in toks]
        return [t for t in out if t.delta]


def _scan_native(t: dict, me: str, symbol: str) -> Transfer:
    value = _num(t["value"]) if t.get("isError", "0") == "0" else 0
    sender = t["from"].lower()
    fee = _num(t.get("gasUsed")) * _num(t.get("gasPrice")) if sender == me else 0
    delta = (value if t["to"].lower() == me else 0) - (value if sender == me else 0) - fee
    return Transfer(_num(t["timeStamp"]), symbol, delta / WEI, t["hash"])


def _scan_token(t: dict, me: str) -> Transfer:
    amount = _num(t["value"]) / 10 ** _num(t.get("tokenDecimal"))
    delta = (amount if t["to"].lower() == me else 0) - (amount if t["from"].lower() == me else 0)
    return Transfer(_num(t["timeStamp"]), t.get("tokenSymbol") or "?", delta, t["hash"],
                    t["contractAddress"].lower())
