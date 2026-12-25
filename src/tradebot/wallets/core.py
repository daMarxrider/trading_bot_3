# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Watch-only crypto wallets (#312): shared types, address checks and the client interface.

One thin client per chain (:mod:`tradebot.wallets.clients`) describes what it asks the explorer as
a *plan*: a generator that yields :class:`Request` objects and is sent the parsed answers, returning
the result. The runner (:mod:`tradebot.wallets.runner`) drives the plans of the user's wallets and
of the decoys in lock step, so every request for a wallet is accompanied by the same request for
each decoy. Swapping an explorer means swapping a client.
"""

from __future__ import annotations

import hashlib
import re
from collections.abc import Generator
from dataclasses import dataclass
from enum import StrEnum
from typing import Any

ALPHABET58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
BECH32 = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"


class Chain(StrEnum):
    BTC = "btc"
    ETH = "eth"
    BSC = "bsc"
    POL = "pol"
    ARB = "arb"
    BASE = "base"
    OP = "op"
    SOL = "sol"
    TRX = "trx"
    ADA = "ada"

    @property
    def title(self) -> str:
        return TITLES[self]

    @property
    def native(self) -> str:
        """The chain's coin as the explorers name it."""
        return NATIVE[self]

    @property
    def price_symbol(self) -> str:
        """The coin whose market price values the native balance (ETH on the rollups)."""
        return "ETH" if self in (Chain.ARB, Chain.BASE, Chain.OP) else self.native

    @property
    def is_evm(self) -> bool:
        return self in EVM

    @property
    def optional(self) -> bool:
        """Chains that are off until the user enables them in the settings."""
        return self in OPTIONAL


TITLES = {Chain.BTC: "Bitcoin", Chain.ETH: "Ethereum", Chain.BSC: "BNB Smart Chain",
          Chain.POL: "Polygon", Chain.ARB: "Arbitrum One", Chain.BASE: "Base",
          Chain.OP: "OP Mainnet", Chain.SOL: "Solana",
          Chain.TRX: "Tron", Chain.ADA: "Cardano"}
NATIVE = {Chain.BTC: "BTC", Chain.ETH: "ETH", Chain.BSC: "BNB", Chain.POL: "POL", Chain.ARB: "ETH",
          Chain.BASE: "ETH", Chain.OP: "ETH", Chain.SOL: "SOL", Chain.TRX: "TRX", Chain.ADA: "ADA"}
#: the EVM chains share one address and one client class; the one source of their endpoints
EVM = {
    Chain.ETH: {"id": 1, "rpc": "https://ethereum-rpc.publicnode.com",
                "blockscout": "https://eth.blockscout.com/api/v2"},
    Chain.BSC: {"id": 56, "rpc": "https://bsc-rpc.publicnode.com", "blockscout": None},
    Chain.POL: {"id": 137, "rpc": "https://polygon-bor-rpc.publicnode.com", "blockscout": None},
    Chain.ARB: {"id": 42161, "rpc": "https://arbitrum-one-rpc.publicnode.com", "blockscout": None},
    Chain.BASE: {"id": 8453, "rpc": "https://base-rpc.publicnode.com", "blockscout": None},
    Chain.OP: {"id": 10, "rpc": "https://optimism-rpc.publicnode.com",
               "blockscout": "https://explorer.optimism.io/api/v2"},
}
OPTIONAL = {Chain.BSC, Chain.POL, Chain.ARB, Chain.BASE, Chain.OP}
MULTICALL3 = "0xcA11bde05977b3631167028862bE2a173976CA11"  # the same address on every EVM chain
DECOY_MIN, DECOY_DEFAULT, DECOY_MAX = 5, 10, 100


class WalletError(Exception):
    """Anything the user should read: a bad address, an explorer that does not answer."""


class UnavailableError(WalletError):
    """This client (or this setup, e.g. no API key) cannot do that; the next fallback may."""


class UnsupportedError(UnavailableError):
    """This client has no such call at all (a fact about it, not a failure of the explorer)."""


class TransportError(WalletError):
    """The explorer did not answer (network, HTTP error, a rate limit that did not clear)."""


@dataclass(frozen=True)
class Request:
    """One HTTP request. ``route`` is the path template (``/address/{addr}``): requests of the same
    *shape* share method, route, parameter names and body structure, whatever the address."""

    method: str
    url: str
    route: str = ""
    params: tuple = ()
    json: Any = None
    headers: tuple = ()

    @property
    def shape(self) -> tuple:
        names = tuple(k for k, _ in self.params)
        return (self.method, self.route or self.url, names, _structure(self.json))


def _structure(value) -> Any:
    if isinstance(value, dict):
        return tuple(sorted((k, _structure(v)) for k, v in value.items()))
    if isinstance(value, (list, tuple)):
        return ("list", len(value), tuple(_structure(v) for v in value))
    return type(value).__name__


#: yielded by a plan after a variable-length phase: wait here until the wallets' phase is over
SYNC = Request("SYNC", "")

Plan = Generator[Request, Any, Any]


@dataclass(frozen=True)
class Holding:
    """What an address holds of one asset. ``raw`` is in the smallest unit; ``decimals`` None: the
    token list tells (Tron, Cardano). ``contract`` is None for the chain's coin."""

    symbol: str
    raw: int
    decimals: int | None
    contract: str | None = None
    unread: bool = False  #: the explorer could not tell the balance: ``raw`` means nothing

    @property
    def amount(self) -> float:
        return self.raw / 10 ** (self.decimals or 0)


@dataclass(frozen=True)
class Transfer:
    """A change of one asset at the address (``delta``: + in, - out, whole units) at a unix time."""

    time: int
    symbol: str
    delta: float
    txid: str = ""
    contract: str | None = None


@dataclass(frozen=True)
class Candidate:
    address: str
    kind: str
    last_seen: int  #: unix seconds of the transaction it was found in


@dataclass(frozen=True)
class Probe:
    balance: float  #: in the chain's coin
    tx_count: int
    is_contract: bool = False
    tagged: bool = False  #: the explorer labels it (exchange, bridge ...)


@dataclass
class ChainClient:
    """The interface of an explorer client. Subclasses implement the plans they can, the others
    raise :class:`UnavailableError`. ``interval``: minimum seconds between two requests."""

    chain: Chain
    base: str = ""
    key: str = ""
    interval: float = 1.0
    name: str = "explorer"

    def balances(self, address: str) -> Plan:
        raise UnsupportedError(f"{self.name} cannot read balances")
        yield  # pragma: no cover

    def history(self, address: str) -> Plan:
        raise UnsupportedError(f"{self.name} has no transaction history")
        yield  # pragma: no cover

    def candidates(self, depth: int) -> Plan:
        raise UnsupportedError(f"{self.name} cannot list recent transactions")
        yield  # pragma: no cover

    def probe(self, address: str) -> Plan:
        raise UnsupportedError(f"{self.name} cannot check an address")
        yield  # pragma: no cover


# ---------------------------------------------------------------- addresses

def b58decode(text: str) -> bytes:
    n = 0
    for ch in text:
        i = ALPHABET58.find(ch)
        if i < 0:
            raise ValueError("not base58")
        n = n * 58 + i
    body = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return b"\0" * (len(text) - len(text.lstrip("1"))) + body


def b58encode(data: bytes) -> str:
    n, out = int.from_bytes(data, "big"), ""
    while n:
        n, r = divmod(n, 58)
        out = ALPHABET58[r] + out
    return "1" * (len(data) - len(data.lstrip(b"\0"))) + out


def b58check(text: str) -> bytes:
    raw = b58decode(text)
    if len(raw) < 5 or hashlib.sha256(hashlib.sha256(raw[:-4]).digest()).digest()[:4] != raw[-4:]:
        raise ValueError("bad checksum")
    return raw[:-4]


def b58check_encode(payload: bytes) -> str:
    return b58encode(payload + hashlib.sha256(hashlib.sha256(payload).digest()).digest()[:4])


def _polymod(values) -> int:
    gen = (0x3B6A57B2, 0x26508E6D, 0x1EA119FA, 0x3D4233DD, 0x2A1462B3)
    chk = 1
    for v in values:
        top = chk >> 25
        chk = (chk & 0x1FFFFFF) << 5 ^ v
        for i in range(5):
            chk ^= gen[i] if (top >> i) & 1 else 0
    return chk


def bech32_hrp(text: str, max_len: int = 90) -> str:
    """The human-readable part of a valid bech32 / bech32m string (case and checksum checked)."""
    if text != text.lower() and text != text.upper():
        raise ValueError("mixed case")
    text = text.lower()
    pos = text.rfind("1")
    body = text[pos + 1:]
    if pos < 1 or len(body) < 6 or len(text) > max_len or any(c not in BECH32 for c in body):
        raise ValueError("not bech32")
    hrp = text[:pos]
    data = [BECH32.find(c) for c in text[pos + 1:]]
    expanded = [ord(c) >> 5 for c in hrp] + [0] + [ord(c) & 31 for c in hrp]
    if _polymod(expanded + data) not in (1, 0x2BC830A3):
        raise ValueError("bad checksum")
    return hrp


def _btc(a: str) -> str:
    if a[:1] in ("1", "3"):
        if b58check(a)[:1] not in (b"\x00", b"\x05"):
            raise ValueError("not a Bitcoin address")
        return a
    if bech32_hrp(a) != "bc":
        raise ValueError("not a Bitcoin address")
    return a.lower()


def _evm(a: str) -> str:
    if not re.fullmatch(r"0x[0-9a-fA-F]{40}", a):
        raise ValueError("expected 0x and 40 hex digits")
    return a


def _sol(a: str) -> str:
    if len(b58decode(a)) != 32:
        raise ValueError("expected a 32 byte base58 key")
    return a


def _trx(a: str) -> str:
    payload = b58check(a)
    if len(payload) != 21 or payload[0] != 0x41:
        raise ValueError("not a Tron address")
    return a


def _ada(a: str) -> str:
    if bech32_hrp(a, 200) not in ("addr", "stake"):
        raise ValueError("expected addr1... or stake1...")
    return a.lower()


def validate(chain: Chain, address: str) -> str:
    """The canonical text of ``address``, or a :class:`WalletError` that says what is wrong."""
    check = {Chain.BTC: _btc, Chain.SOL: _sol, Chain.TRX: _trx, Chain.ADA: _ada}.get(chain, _evm)
    try:
        return check(address.strip())
    except (ValueError, IndexError) as exc:
        raise WalletError(f"not a valid {chain.title} address: {exc}") from None


def address_kind(chain: Chain, address: str) -> str:
    """The address type decoys must share with the user's address."""
    a = address
    if chain is Chain.BTC:
        if a[0] == "1":
            return "p2pkh"
        if a[0] == "3":
            return "p2sh"
        if a.startswith("bc1p"):
            return "v1_p2tr"
        return "v0_p2wpkh" if len(a) == 42 else "v0_p2wsh"
    if chain is Chain.ADA:
        return "stake" if a.startswith("stake") else "base"
    return {Chain.SOL: "system", Chain.TRX: "account"}.get(chain, "eoa")


#: addresses that are never decoys: burn, genesis and well-known sink addresses
BURN = {a.lower() for a in (
    "1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa", "1BitcoinEaterAddressDontSendf59kuE",
    "0x0000000000000000000000000000000000000000", "0x000000000000000000000000000000000000dEaD",
    "0x00000000219ab540356cBB839Cbe05303d7705Fa", "T9yD14Nj9j7xAB4dbGeiX9h8unkKHxuWwb",
    "11111111111111111111111111111111", "1nc1nerator11111111111111111111111111111111")}
