# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""ISIN -> Yahoo ticker, as the Android import does it (#269, #270): Yahoo's search for the ISIN,
a euro listing first (Xetra, then the other EU venues), else the first result. Scalable's crypto
pseudo-ISINs (``XF000BTC0017``) name the coin.

Answers are kept in ``isin_tickers.json`` in the OS cache folder, so a security is looked up once;
a failed search is not remembered, so it is tried again next time. A security bought and sold long
ago needs this as much as a current one: its dividends count for the ex-dates while it was held.
"""

from __future__ import annotations

import json
import logging
from collections.abc import Callable, Iterable

from tradebot.config import os_cache_dir

log = logging.getLogger(__name__)

#: Yahoo suffixes of exchanges that quote in euros, best first (``CsvImport.kt`` ``EUR_SUFFIXES``)
EUR_SUFFIXES = (".DE", ".F", ".SG", ".MU", ".DU", ".BE", ".HM", ".HA", ".MI", ".AS", ".PA", ".BR",
                ".MC", ".LS", ".VI", ".HE", ".IR")


def pick_listing(symbols: list[str]) -> str | None:
    """The listing to use: a euro one (Xetra first) if Yahoo has one, else its first result."""
    for suffix in EUR_SUFFIXES:
        for s in symbols:
            if s.upper().endswith(suffix):
                return s
    return symbols[0] if symbols else None


def crypto_ticker(isin: str) -> str | None:
    """``XF000BTC0017`` -> ``BTC/EUR``."""
    if len(isin) == 12 and isin.startswith("XF000"):
        return isin[5:8].rstrip("0") + "/EUR"
    return None


def yahoo_search(isin: str) -> list[str]:
    """Yahoo's results for an ISIN, as symbols; raises on a failed request."""
    import yfinance as yf

    found = yf.Search(isin, max_results=8, news_count=0).quotes
    return [q["symbol"] for q in found if q.get("symbol")]


def _path():
    return os_cache_dir() / "isin_tickers.json"


def _cache() -> dict[str, str]:
    try:
        return json.loads(_path().read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def resolve(isins: Iterable[str], known: dict[str, str] | None = None,
            search: Callable[[str], list[str]] | None = None) -> dict[str, str]:
    """Tickers of ``isins``: ``known`` first (e.g. the holdings file's), then the cache, then a
    search. An ISIN nothing is found for is left out; a search that fails is logged and left out."""
    search = search or yahoo_search
    cache, out, found = _cache(), {}, {}
    for isin in dict.fromkeys(isins):
        ticker = (known or {}).get(isin) or cache.get(isin) or crypto_ticker(isin)
        if not ticker:
            try:
                ticker = pick_listing(search(isin))
            except Exception as exc:  # one failed lookup must not stop the others
                log.warning("no ticker for %s: %s", isin, exc)
                continue
            if ticker:
                found[isin] = ticker
        if ticker:
            out[isin] = ticker
    if found:
        try:
            p = _path()
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(json.dumps({**cache, **found}, indent=1), encoding="utf-8")
        except OSError as exc:
            log.debug("could not cache the ISIN tickers: %s", exc)
    return out
