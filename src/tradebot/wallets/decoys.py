# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Choosing decoy wallets (#312): active addresses of the same type as the user's.

A decoy holds a balance, has a transaction in the last 30 days, is not a contract, not an
exchange-like hot wallet (many transactions, or labelled by the explorer) and not a burn address.
They are drawn from recent blocks, once; :mod:`tradebot.wallets.store` keeps them for good.
"""

from __future__ import annotations

import logging
import math
import random
import time

from tradebot.wallets.core import BURN, Candidate, Chain, Probe, WalletError
from tradebot.wallets.runner import Explorers

log = logging.getLogger(__name__)
MAX_AGE = 30 * 24 * 3600
MAX_DEPTH = 10  #: blocks (pages) looked at before giving up
PROBES_PER_DECOY = 8
#: more transactions than this looks like an exchange or a service, not a person
MAX_TX = {Chain.BTC: 500, Chain.SOL: 99, Chain.TRX: 199, Chain.ADA: 99}
DEFAULT_MAX_TX = 1000


def is_eligible(chain: Chain, cand: Candidate, probe: Probe, now: float) -> bool:
    """The rules a decoy must meet, besides the address type and not being excluded."""
    return (probe.balance > 0
            and now - cand.last_seen <= MAX_AGE
            and not probe.is_contract and not probe.tagged
            and probe.tx_count <= MAX_TX.get(chain, DEFAULT_MAX_TX))


def _closeness(balance: float, hint: float) -> float:
    return abs(math.log10(balance / hint))


class DecoyPicker:
    def __init__(self, chain: Chain, explorers: Explorers, rng: random.Random | None = None,
                 clock=time.time):
        self.chain, self.explorers = chain, explorers
        self.rng = rng or random.Random()
        self.clock = clock

    def pick(self, kind: str, count: int, exclude: set[str],
             balance_hint: float | None = None) -> list[dict]:
        """``count`` new decoys of address type ``kind`` not in ``exclude``; a balance close to
        ``balance_hint`` is preferred where the chain has enough to choose from."""
        skip = {a.lower() for a in exclude} | BURN
        pool = count * (4 if balance_hint else 2)  # more to choose from when matching a balance
        found = self._gather(kind, pool, count * PROBES_PER_DECOY, skip)
        if len(found) < count:
            raise WalletError(
                f"found only {len(found)} of {count} active {self.chain.title} addresses of "
                "this type to hide among; try again in a moment or lower the number")
        if balance_hint:
            found.sort(key=lambda f: _closeness(f[0], balance_hint))
        else:
            self.rng.shuffle(found)
        return [{"address": a, "kind": kind} for _, a in found[:count]]

    def _gather(self, kind: str, pool: int, max_probes: int,
                skip: set[str]) -> list[tuple[float, str]]:
        """Eligible (balance, address) pairs from ever older blocks, at most ``pool`` of them."""
        found: list[tuple[float, str]] = []
        probes = 0
        for depth in range(MAX_DEPTH):
            try:
                cands = self._fresh(depth, kind, skip)
            except WalletError:
                if depth == 0:
                    raise
                break  # no older block to look at
            for cand in cands:
                if probes >= max_probes or len(found) >= pool:
                    return found
                probes += 1
                skip.add(cand.address.lower())
                hit = self._check(cand)
                if hit:
                    found.append(hit)
        return found

    def _check(self, cand: Candidate) -> tuple[float, str] | None:
        try:
            probe = self.explorers.one("probe", cand.address)
        except WalletError as exc:
            log.info("skipping a decoy candidate: %s", exc)
            return None
        ok = is_eligible(self.chain, cand, probe, self.clock())
        return (probe.balance, cand.address) if ok else None

    def _fresh(self, depth: int, kind: str, skip: set[str]) -> list[Candidate]:
        cands = self.explorers.one("candidates", depth)
        seen: set[str] = set()
        out = []
        for c in cands:
            key = c.address.lower()
            if c.kind == kind and key not in skip and key not in seen:
                seen.add(key)
                out.append(c)
        self.rng.shuffle(out)
        return out
