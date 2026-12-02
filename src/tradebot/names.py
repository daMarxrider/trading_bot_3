# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The product name shown under a ticker (#310): one resolver for every list.

``NAMES.name(symbol)`` answers at once from memory, never from the network. Two sources fill it:
names a caller already knows for sure (:meth:`Names.remember`: the broker export's description,
the wallet's token name) and Yahoo's, looked up off the UI thread by :meth:`Names.fetch`
(:func:`tradebot.symbols.symbol_name`, which keeps what it finds on disk). Whatever is unknown
stays ``""``: rows then show the ticker alone.

A ratio symbol ``A:B`` is shown as ``A ÷ B`` with the names of both legs on one line. The Android
app's ``SymbolNames`` follows the same rules.
"""

from __future__ import annotations

import logging
import threading
from collections.abc import Callable, Iterable

from tradebot.core.models import split_pair

log = logging.getLogger(__name__)

DIVIDE = " ÷ "


def legs(symbol: str) -> tuple[str, ...]:
    """The symbols behind a row: both legs of a ratio, else the symbol itself."""
    return split_pair(symbol) or (symbol,)


def ticker_text(symbol: str) -> str:
    """The ticker line: ``XNAS.F`` or, for the ratio ``A:B``, ``A ÷ B``."""
    return DIVIDE.join(legs(symbol))


class Names:
    """Symbol -> product name, cached for the process (thread-safe)."""

    def __init__(self, lookup: Callable[[str], str | None] | None = None):
        self._lookup = lookup
        self._names: dict[str, str] = {}
        self._asked: set[str] = set()
        self._lock = threading.Lock()

    def remember(self, symbol: str, name: str | None):
        """A name from a trusted source (broker export, wallet): wins over a later Yahoo lookup."""
        name = " ".join((name or "").split())
        if name and symbol:
            with self._lock:
                self._names[symbol] = name
                self._asked.add(symbol)

    def learn(self, symbol: str, name: str | None):
        """A name from a search result or a lookup: kept only when there is none yet."""
        name = " ".join((name or "").split())
        if name and symbol:
            with self._lock:
                self._names.setdefault(symbol, name)
                self._asked.add(symbol)  # known now: no lookup needed

    def clear(self):
        with self._lock:
            self._names.clear()
            self._asked.clear()

    def single(self, symbol: str) -> str:
        with self._lock:
            return self._names.get(symbol, "")

    def name(self, symbol: str) -> str:
        """The name line of a row: ``""`` when unknown. A ratio gives ``Name A ÷ Name B`` once
        either leg is known (an unknown leg shows its ticker)."""
        parts = legs(symbol)
        names = [self.single(p) for p in parts]
        if not any(names):
            return ""
        return DIVIDE.join(n or p for n, p in zip(names, parts, strict=True))

    def missing(self, symbols: Iterable[str]) -> list[str]:
        """The legs of ``symbols`` nobody has asked for yet."""
        with self._lock:
            found = {leg for s in symbols for leg in legs(s) if leg and leg not in self._asked}
        return sorted(found)

    def fetch(self, symbols: Iterable[str]) -> bool:
        """Look up the unknown names (blocking: call it off the UI thread). True if one was found."""
        lookup = self._lookup
        if lookup is None:
            from tradebot.symbols import symbol_name as lookup
        got = False
        for symbol in self.missing(symbols):
            with self._lock:
                self._asked.add(symbol)  # asked once, found or not: unknown stays a bare ticker
            try:
                name = lookup(symbol)
            except Exception as exc:  # offline: no name is not an error
                log.debug("no name for %s: %s", symbol, exc)
                continue
            if name:
                with self._lock:
                    self._names.setdefault(symbol, " ".join(name.split()))
                got = True
        return got


#: the process-wide resolver every page uses
NAMES = Names()
