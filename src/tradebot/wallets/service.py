# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What the Wallets page and the Portfolio use (#312): add wallets (with their decoys), read the
balances and history of every watched wallet, price them in EUR, turn the history into fills."""

from __future__ import annotations

import logging
import random
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import UTC, datetime

import pandas as pd

from tradebot.wallets.clients import build_clients
from tradebot.wallets.core import (
    Chain,
    Holding,
    Transfer,
    WalletError,
    validate,
)
from tradebot.wallets.decoys import DecoyPicker
from tradebot.wallets.runner import Explorers, Runner, Transport
from tradebot.wallets.store import WalletStore
from tradebot.wallets.tokens import TokenLists, split

log = logging.getLogger(__name__)
STABLE = {"USDT", "USDC", "DAI", "BUSD", "TUSD", "FDUSD", "USDE"}
EPS = 1e-9


@dataclass
class WalletBalance:
    chain: Chain
    address: str
    label: str
    shown: list[Holding] = field(default_factory=list)
    hidden: list[Holding] = field(default_factory=list)  #: not on a vetted list
    unread: list[str] = field(default_factory=list)  #: vetted tokens whose balance is unknown

    @property
    def note(self) -> str:
        """What the user has to know about this wallet's balances, empty if all were read."""
        if not self.unread:
            return ""
        return (f"{self.chain.title}: could not read {', '.join(self.unread)} "
                f"of {self.label or self.address}")


@dataclass
class Position:
    chain: Chain
    address: str
    label: str
    symbol: str
    amount: float
    price: float | None  #: EUR, None without a market price
    listed: bool = True

    @property
    def value(self) -> float | None:
        return None if self.price is None else self.amount * self.price


class WalletService:
    def __init__(self, store: WalletStore, runner: Runner, lists: TokenLists,
                 endpoints: dict | None = None, rng: random.Random | None = None):
        self.store, self.runner, self.lists = store, runner, lists
        self.endpoints = endpoints
        self.clock: Callable[[], float] = time.time
        self.rng = rng or random.Random()

    # ------------------------------------------------------------ explorers
    def explorers(self, chain: Chain) -> Explorers:
        tokens: list = []
        if chain.is_evm:
            try:
                tokens = self.lists.rpc_tokens(chain)
            except WalletError as exc:
                log.warning("no token list for %s: %s", chain.title, exc)
        clients = build_clients(chain, self.store.keys(), tokens, self.endpoints)
        return Explorers(clients, self.runner)

    def refresh_seconds(self, chain: Chain) -> float:
        """A rough length of one balance refresh, to tell the user what the decoys cost."""
        client = self.explorers(chain).clients[0]
        n = len(self.store.wallets(chain)) + (len(self.store.decoys(chain))
                                              if self.store.decoy_on(chain) else 0)
        return n * 2 * client.interval * 1.15

    # ------------------------------------------------------------ adding
    def add_wallet(self, chain: Chain, address: str, label: str = "") -> str:
        """Watch ``address``. With decoys on, the wallet's own new decoys are chosen first and saved
        in the same write, so an explorer never sees one new address on its own."""
        address = validate(chain, address)
        ex = self.explorers(chain)
        if chain is Chain.ADA and address.startswith("addr"):
            address = ex.one("resolve_stake", address)
        new: list[dict] = []
        need = self.store.missing_decoys(chain, [address])
        if need:
            new = self._pick(chain, ex, need, address)
        return self.store.add_wallet(chain, address, label, new)

    def add_evm_wallet(self, address: str, label: str = "") -> list[Chain]:
        """One 0x address on every enabled EVM chain; the chains that failed are in the error."""
        done, failed = [], []
        for chain in (c for c in Chain if c.is_evm and self.store.enabled(c)):
            try:
                self.add_wallet(chain, address, label)
                done.append(chain)
            except WalletError as exc:
                failed.append(f"{chain.title}: {exc}")
        if failed:
            raise WalletError("; ".join(failed))
        return done

    def ensure_decoys(self, chain: Chain) -> int:
        """Top the chain's decoys up to the count for every wallet (after the setting was switched
        on or the count raised). Never removes or replaces one. Returns how many were added."""
        need = self.store.missing_decoys(chain)
        if not need:
            return 0
        mine = self.store.wallets(chain)
        new = self._pick(chain, self.explorers(chain), need, mine[0]["address"] if mine else "")
        self.store.add_decoys(chain, new)
        return len(new)

    def enable_chain(self, chain: Chain) -> None:
        """Switch an optional chain on; the EVM addresses already watched are added to it."""
        self.store.set_enabled(chain, True)
        if chain.is_evm:
            known = {w["address"].lower(): w for c in Chain if c.is_evm and c is not chain
                     for w in self.store.wallets(c)}
            for w in known.values():
                try:
                    self.add_wallet(chain, w["address"], w["label"])
                except WalletError as exc:
                    log.warning("not added to %s: %s", chain.title, exc)

    def _pick(self, chain: Chain, ex: Explorers, need: dict[str, int], hint_for: str) -> list[dict]:
        exclude = {w["address"] for w in self.store.wallets(chain)}
        exclude |= {d["address"] for d in self.store.decoys(chain)} | {hint_for}
        picker = DecoyPicker(chain, ex, self.rng, self.clock)
        out: list[dict] = []
        for kind, count in need.items():
            fresh = picker.pick(kind, count, exclude)
            exclude |= {d["address"] for d in fresh}
            out += fresh
        return out

    # ------------------------------------------------------------ reading
    def _addresses(self, chain: Chain) -> tuple[list[str], set[str]]:
        mine = [w["address"] for w in self.store.wallets(chain)]
        on = self.store.decoy_on(chain)
        decoys = [d["address"] for d in self.store.decoys(chain)] if on else []
        return mine + decoys, set(mine)

    def balances(self, chain: Chain) -> list[WalletBalance]:
        addresses, users = self._addresses(chain)
        if not users:
            return []
        if chain.is_evm:  # without the list no token can be read or shown: say so (#404)
            self.lists.vetted(chain)
        answers = self.explorers(chain).batch("balances", addresses, users)
        out = []
        for w in self.store.wallets(chain):
            shown, hidden = split(chain, answers[w["address"]], self.lists)
            out.append(WalletBalance(
                chain, w["address"], w["label"], [h for h in shown if not h.unread],
                [h for h in hidden if not h.unread], [h.symbol for h in shown if h.unread]))
        return out

    def history(self, chain: Chain) -> dict[str, list[Transfer]]:
        """Transfers per wallet address; ``UnavailableError`` says why a chain has none."""
        addresses, users = self._addresses(chain)
        if not users:
            return {}
        return self.explorers(chain).batch("history", addresses, users)

    def positions(self, balances: list[WalletBalance], price: Callable[[str], float | None],
                  show_hidden: bool = False) -> list[Position]:
        """The balances priced in EUR; a token without a market price counts as unlisted."""
        out = []
        for b in balances:
            for h in b.shown:
                px = price(b.chain.price_symbol if h.contract is None else h.symbol)
                if px is None and h.contract is not None:
                    if show_hidden:
                        out.append(Position(b.chain, b.address, b.label, h.symbol, h.amount,
                                            None, listed=False))
                    continue
                out.append(Position(b.chain, b.address, b.label, h.symbol, h.amount, px))
            if show_hidden:
                out += [Position(b.chain, b.address, b.label, h.symbol, h.amount, None, False)
                        for h in b.hidden]
        return out


# ---------------------------------------------------------------- history as fills

def _iso(ts: float) -> str:
    return datetime.fromtimestamp(ts, UTC).isoformat()


def wallet_fills(transfers: list[Transfer], now_amounts: dict[str, float],
                 price_at: Callable[[str, float], float | None]) -> list[dict]:
    """The journal-style fills of a wallet's history: a deposit is a buy, a withdrawal a sell, at
    the day's EUR price (cash-like: external flows, #309). The quantity before the first read
    transfer, ``now - sum of deltas``, becomes an opening deposit a day before it, so a history
    cut off at the explorer's page limit still ends on today's balance."""
    fills: list[dict] = []
    by_symbol: dict[str, list[Transfer]] = {}
    for t in transfers:
        by_symbol.setdefault(t.symbol, []).append(t)
    for symbol, moves in by_symbol.items():
        if symbol not in now_amounts:
            continue  # unlisted or unpriced: not part of the portfolio
        opening = now_amounts[symbol] - sum(m.delta for m in moves)
        if opening > EPS:
            moves = [Transfer(min(m.time for m in moves) - 86400, symbol, opening), *moves]
        for m in moves:
            px = price_at(symbol, m.time)
            if px is None:
                continue
            fills.append({"time": _iso(m.time), "symbol": "wallet:" + symbol,
                          "side": "buy" if m.delta > 0 else "sell", "amount": abs(m.delta),
                          "price": px, "fee": 0.0, "mode": "wallet"})
    return sorted(fills, key=lambda f: f["time"])


def eur_series(get_close: Callable[[str], pd.Series], symbol: str) -> pd.Series:
    """Daily EUR closes of ``symbol``: its EUR pair, else its USDT pair converted through EUR/USDT.
    Stablecoins are worth their dollar, converted the same way."""
    try:
        return get_close(f"{symbol}/EUR")
    except Exception as exc:  # no such pair on the venue: fall through to USDT
        log.debug("no %s/EUR: %s", symbol, exc)
    eur = get_close("EUR/USDT")
    if symbol in STABLE:
        return 1.0 / eur
    usdt = get_close(f"{symbol}/USDT")
    both = pd.concat([usdt, eur], axis=1, keys=["a", "b"]).ffill().dropna()
    return both["a"] / both["b"]


def latest_eur(get_close: Callable[[str], pd.Series], symbol: str) -> float | None:
    try:
        series = eur_series(get_close, symbol)
        return float(series.iloc[-1]) if len(series) else None
    except Exception as exc:
        log.info("no EUR price for %s: %s", symbol, exc)
        return None



def default_service() -> WalletService:
    """The service on the user's own wallets file and cache folder."""
    from tradebot.config import os_cache_dir

    transport = Transport()
    lists = TokenLists(transport, os_cache_dir() / "wallets")
    return WalletService(WalletStore(), Runner(transport), lists)
