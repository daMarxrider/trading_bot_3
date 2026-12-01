# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""ISIN -> Yahoo ticker, as the Android import does it (#269, #270, #283): the ISIN's euro listings
from OpenFIGI (Xetra first, then the other German and EU venues), the first one Yahoo has a price
for; else Yahoo's search for the ISIN, a euro listing first, else its first result. Scalable's
crypto pseudo-ISINs (``XF000BTC0017``) name the coin.

Yahoo's search alone often knows only a security's London (pence), Hong Kong or Tokyo line, whose
dividends are in that currency; OpenFIGI lists every venue, so the euro line is found.

A listing is chosen by its price history (#309), not by having a quote: thinly traded lines (some
Munich and Paris listings of ETFs and ETPs) have a quote but a chart of one day, which values a
position there at nothing until that day. The first listing, best venue first, whose history covers
the first trade and is still current wins; else the longest current one.

Answers are kept in ``isin_tickers_v3.json`` in the OS cache folder, so a security is looked up
once; a failed search is not remembered, so it is tried again next time. A security bought and sold
long ago needs this as much as a current one: its dividends count for the ex-dates while it was
held.
"""

from __future__ import annotations

import json
import logging
import math
import urllib.request
from collections.abc import Callable, Iterable
from datetime import date, timedelta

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


#: OpenFIGI exchange codes of euro venues and their Yahoo suffixes, best first
#: (``IsinSources.kt`` ``EURO_VENUES``): Xetra, the other German venues, then the EU
EURO_VENUES = (("GY", ".DE"), ("GF", ".F"), ("GS", ".SG"), ("GM", ".MU"), ("GD", ".DU"),
               ("GB", ".BE"), ("GH", ".HM"), ("GI", ".HA"), ("FP", ".PA"), ("NA", ".AS"),
               ("IM", ".MI"), ("BB", ".BR"), ("SM", ".MC"), ("PL", ".LS"), ("AV", ".VI"),
               ("FH", ".HE"), ("ID", ".IR"))

OPENFIGI_URL = "https://api.openfigi.com/v3/mapping"
#: ISINs per OpenFIGI request without an API key
OPENFIGI_BATCH = 10
TIMEOUT = 20


def euro_candidates(listings: list[tuple[str, str]]) -> list[str]:
    """Yahoo symbols of an ISIN's euro listings (OpenFIGI ``(exchange code, ticker)``), best
    venue first."""
    out = [t + suffix for code, suffix in EURO_VENUES for ex, t in listings if ex == code]
    return list(dict.fromkeys(out))


def parse_openfigi(isins: list[str], payload: list) -> dict[str, list[tuple[str, str]]]:
    """OpenFIGI's mapping answer (one entry per ISIN, in order) -> ISIN -> listings."""
    out = {}
    for isin, entry in zip(isins, payload, strict=False):
        data = entry.get("data") if isinstance(entry, dict) else None
        out[isin] = [(d["exchCode"], d["ticker"]) for d in data or []
                     if isinstance(d, dict) and d.get("exchCode") and d.get("ticker")]
    return out


def openfigi_mapping(ids: list[str], id_type: str = "ID_ISIN", timeout: float = TIMEOUT) -> list:
    """OpenFIGI's raw answer for up to :data:`OPENFIGI_BATCH` ``ids`` (``ID_ISIN``,
    ``ID_WERTPAPIER`` for a WKN): one entry per id, in order. Raises on a failed request."""
    from tradebot.data.market import USER_AGENT

    body = json.dumps([{"idType": id_type, "idValue": x} for x in ids]).encode()
    req = urllib.request.Request(OPENFIGI_URL, data=body, method="POST", headers={
        "Content-Type": "application/json", "User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        payload = json.loads(resp.read().decode("utf-8"))
    if not isinstance(payload, list):
        raise ValueError("unexpected OpenFIGI answer")
    return payload


def openfigi_listings(isins: list[str]) -> dict[str, list[tuple[str, str]]]:
    """Every listing of ``isins`` per exchange; a failed batch is logged and left out."""
    out: dict[str, list[tuple[str, str]]] = {}
    isins = list(dict.fromkeys(isins))
    for i in range(0, len(isins), OPENFIGI_BATCH):
        chunk = isins[i:i + OPENFIGI_BATCH]
        try:
            out |= parse_openfigi(chunk, openfigi_mapping(chunk))
        except (OSError, ValueError) as exc:
            log.warning("OpenFIGI lookup failed for %s: %s", ", ".join(chunk), exc)
    return out


def yahoo_priced(symbol: str) -> bool:
    """Whether Yahoo has a price for ``symbol`` (a listing OpenFIGI names may be unknown there)."""
    import yfinance as yf

    try:
        price = yf.Ticker(symbol).fast_info.get("lastPrice")
    except Exception as exc:  # an unknown symbol raises inside yfinance in several ways
        log.debug("no Yahoo price for %s: %s", symbol, exc)
        return False
    return bool(price) and math.isfinite(price) and price > 0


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


#: a listing whose last day is older than the newest candidate's by more than this is not current
CURRENT_DAYS = 10
#: a history starting this many days after the first trade still covers it (weekends, the order)
COVER_DAYS = 5
#: venues whose history is looked at per security, best first
MAX_CANDIDATES = 8


def yahoo_span(symbol: str) -> tuple[date, date] | None:
    """The first and last day of ``symbol``'s daily history on Yahoo; None without any."""
    import yfinance as yf

    try:
        hist = yf.Ticker(symbol).history(period="max", interval="1d", auto_adjust=False)
    except Exception as exc:  # an unknown symbol raises inside yfinance in several ways
        log.debug("no Yahoo history for %s: %s", symbol, exc)
        return None
    if hist is None or hist.empty:
        return None
    return hist.index[0].date(), hist.index[-1].date()


def pick_by_history(candidates: list[str], first_trade: date,
                    span: Callable[[str], tuple[date, date] | None]) -> str | None:
    """The listing to price a security with: among the candidates (best venue first) with a price
    history, the first that covers ``first_trade`` and is still current (its last day within
    :data:`CURRENT_DAYS` of the newest candidate's); when none covers it, the current one with the
    longest history. None when no candidate has any history."""
    spans = {c: got for c in candidates[:MAX_CANDIDATES] if (got := span(c)) is not None}
    if not spans:
        return None
    newest = max(last for _, last in spans.values())
    current = [c for c in spans if spans[c][1] >= newest - timedelta(days=CURRENT_DAYS)]
    covering = [c for c in current if spans[c][0] <= first_trade + timedelta(days=COVER_DAYS)]
    return (covering or sorted(current, key=lambda c: (spans[c][0], candidates.index(c))))[0]


def _path():
    # v2 (#283): the first file kept Yahoo-search fallbacks in pence or yen; those are found again
    # v3 (#309): picks by price history; v2's picks may be thin listings with a day of chart
    return os_cache_dir() / "isin_tickers_v3.json"


def _cache() -> dict[str, str]:
    try:
        return json.loads(_path().read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def resolve(isins: Iterable[str], known: dict[str, str] | None = None,
            search: Callable[[str], list[str]] | None = None,
            figi: Callable[[list[str]], dict[str, list[tuple[str, str]]]] | None = None,
            priced: Callable[[str], bool] | None = None,
            first_trade: dict[str, date] | None = None,
            span: Callable[[str], tuple[date, date] | None] | None = None) -> dict[str, str]:
    """Tickers of ``isins``: ``known`` first (e.g. the holdings file's), then the cache, then the
    euro listing (OpenFIGI) with the best price history for the ISIN's ``first_trade`` (see
    :func:`pick_by_history`), else the first one Yahoo prices, then Yahoo's search. An ISIN nothing is found for
    is left out; a search that fails is logged and left out."""
    search = search or yahoo_search
    figi = figi or openfigi_listings
    priced = priced or yahoo_priced
    span = span or yahoo_span
    first_trade = first_trade or {}
    cache, out, found = _cache(), {}, {}
    isins = list(dict.fromkeys(isins))
    todo = [i for i in isins if not ((known or {}).get(i) or cache.get(i) or crypto_ticker(i))]
    listings = figi(todo) if todo else {}
    for isin in isins:
        ticker = (known or {}).get(isin) or cache.get(isin) or crypto_ticker(isin)
        if not ticker:
            cands = euro_candidates(listings.get(isin, []))
            when = first_trade.get(isin) or date.today() - timedelta(days=30)
            ticker = pick_by_history(cands, when, span) or next((c for c in cands if priced(c)), None)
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
