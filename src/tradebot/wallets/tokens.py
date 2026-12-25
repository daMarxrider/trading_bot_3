# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The token reputation filter (#312): only tokens on a vetted list are shown, like MetaMask.

The lists are fetched at runtime and cached in the user's cache folder for a day; they are never
shipped in the repository (CoinGecko's terms forbid redistribution): Uniswap's default list for the
EVM chains, CoinGecko's for Solana and Tron, Minswap's verified tokens for Cardano.
"""

from __future__ import annotations

import json
import logging
import re
import time
from dataclasses import dataclass, replace
from pathlib import Path

from tradebot.wallets.core import EVM, Chain, Holding, TransportError
from tradebot.wallets.runner import Request, Transport

log = logging.getLogger(__name__)
MAX_AGE = 24 * 3600
SOURCES = {
    "uniswap": "https://tokens.uniswap.org",
    "coingecko-solana": "https://tokens.coingecko.com/solana/all.json",
    "coingecko-tron": "https://tokens.coingecko.com/tron/all.json",
    "minswap": ("https://raw.githubusercontent.com/minswap/minswap-tokens/"
                "main/src/tokens/{unit}.yaml"),
}


@dataclass(frozen=True)
class Token:
    contract: str
    symbol: str
    decimals: int
    name: str = ""


def _fold(contract: str, chain: Chain) -> str:
    """The key of a contract: EVM addresses are case-insensitive, Solana and Tron ones are not."""
    return contract.lower() if chain.is_evm else contract


class TokenLists:
    """The vetted tokens per chain. ``cache`` is a folder, ``clock`` returns the unix time."""

    def __init__(self, transport: Transport, cache: Path, clock=time.time,
                 endpoints: dict | None = None):
        self.transport, self.cache, self.clock = transport, cache, clock
        self.urls = {**SOURCES, **(endpoints or {})}
        self._memory: dict[str, list[dict]] = {}

    def _fetch(self, source: str) -> list[dict]:
        if source in self._memory:
            return self._memory[source]
        path = self.cache / f"tokens-{source}.json"
        try:
            saved = json.loads(path.read_text(encoding="utf-8"))
            if not saved["tokens"]:
                saved = None
            elif self.clock() - saved["time"] < MAX_AGE:
                self._memory[source] = saved["tokens"]
                return saved["tokens"]
        except (OSError, ValueError, KeyError):
            saved = None
        try:
            tokens = self._download(source)
        except TransportError as exc:
            if saved:  # a stale list beats none
                log.warning("token list %s not refreshed: %s", source, exc)
                return saved["tokens"]
            raise
        self._write(path, tokens)
        self._memory[source] = tokens
        return tokens

    def _download(self, source: str) -> list[dict]:
        """The list, never an empty one: that would hide every token for a day."""
        url = self.urls[source]
        answer = self.transport.send(Request("GET", url), 1.0)
        tokens = answer.get("tokens") if isinstance(answer, dict) else None
        if not tokens:
            raise TransportError(f"{url}: no tokens in the list")
        return tokens

    def _write(self, path: Path, tokens: list[dict]) -> None:
        try:
            self.cache.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps({"time": self.clock(), "tokens": tokens}), encoding="utf-8")
        except OSError as exc:
            log.warning("could not cache the token list %s: %s", path, exc)

    def vetted(self, chain: Chain) -> dict[str, Token]:
        """Contract -> token for ``chain`` (empty for Cardano: see :meth:`cardano`)."""
        if chain.is_evm:
            rows = [t for t in self._fetch("uniswap") if t.get("chainId") == EVM[chain]["id"]]
        elif chain in (Chain.SOL, Chain.TRX):
            rows = self._fetch("coingecko-solana" if chain is Chain.SOL else "coingecko-tron")
        else:
            return {}
        return {_fold(t["address"], chain): Token(_fold(t["address"], chain), t["symbol"],
                                                  int(t["decimals"]), t.get("name", ""))
                for t in rows if t.get("address") and t.get("symbol")}

    def rpc_tokens(self, chain: Chain) -> list[tuple[str, str, int]]:
        """What the EVM RPC client reads the balances of."""
        return [(t.contract, t.symbol, t.decimals) for t in self.vetted(chain).values()]

    def cardano(self, unit: str) -> Token | None:
        """A Cardano native asset, if Minswap lists it as verified."""
        url = self.urls["minswap"].format(unit=unit)
        try:
            text = self.transport.send(Request("GET", url), 1.0)
        except TransportError:
            return None
        if not isinstance(text, str) or not re.search(r"^verified:\s*true\s*$", text, re.M):
            return None
        ticker, decimals = _field(text, "ticker"), _field(text, "decimals")
        return Token(unit, ticker.strip("'\"") if ticker else unit[:8], int(decimals or 0))


def _field(text: str, name: str) -> str | None:
    found = re.search(rf"^{name}:\s*(.+?)\s*$", text, re.M)
    return found.group(1) if found else None


def split(chain: Chain, holdings: list[Holding], lists: TokenLists,
          ) -> tuple[list[Holding], list[Holding]]:
    """``(shown, hidden)``: the coin and vetted tokens are shown (symbol and decimals from the
    list when the explorer did not say), everything else is hidden."""
    vetted = {} if chain is Chain.ADA else lists.vetted(chain)
    shown, hidden = [], []
    for h in holdings:
        if h.contract is None:
            shown.append(h)
            continue
        key = _fold(h.contract, chain)
        tok = lists.cardano(h.contract) if chain is Chain.ADA else vetted.get(key)
        if tok is None:
            hidden.append(h)
        else:
            shown.append(replace(h, symbol=tok.symbol,
                                 decimals=h.decimals if h.decimals is not None else tok.decimals))
    return shown, hidden
