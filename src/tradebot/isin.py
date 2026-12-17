# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""ISIN -> Yahoo ticker, as the Android import does it (#269, #270, #283): the ISIN's euro listings
from OpenFIGI (Xetra first, then the other German and EU venues), the first one Yahoo has a price
for; else Yahoo's search for the ISIN, a euro listing first, else its first result. Scalable's
crypto pseudo-ISINs (``XF000BTC0017``) name the coin.

Yahoo's search alone often knows only a security's London (pence), Hong Kong or Tokyo line, whose
dividends are in that currency; OpenFIGI lists every venue, so the euro line is found.

A security's ISINs by corporate actions (an exchange of share classes, a new ISIN line; not
subscription rights, #387; see :func:`tradebot.ledger.isin_relations`) count as one: the listings of
all of them are candidates, so a delisted line takes its successor's history (#314). When no euro
listing reaches back to the first trade, Yahoo's search, the home exchange (OpenFIGI) and Wikidata
(CC0; one request per ISIN OpenFIGI knows, a pause after HTTP 429) join the candidates.

A listing is chosen by its price history (#309), not by having a quote: thinly traded lines (some
Munich and Paris listings of ETFs and ETPs) have a quote but a chart of one day, which values a
position there at nothing until that day. The first listing, best venue first, whose history covers
the first trade and is still current wins; else the longest current one.

Answers are kept in ``isin_tickers_v5.json`` in the OS cache folder, so a security is looked up
once; a failed search is not remembered, so it is tried again next time. A security bought and sold
long ago needs this as much as a current one: its dividends count for the ex-dates while it was
held.
"""

from __future__ import annotations

import json
import logging
import math
import time
import urllib.request
from collections.abc import Callable, Iterable
from datetime import date, timedelta
from typing import NamedTuple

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
    out = [yahoo_ticker(t) + suffix for code, suffix in EURO_VENUES for ex, t in listings
           if ex == code]
    return list(dict.fromkeys(out))


#: OpenFIGI exchange codes of other venues worth a look when no euro line has the history (#314):
#: the US ones (plain Yahoo symbols), London, Tokyo, Mexico, Switzerland, Stockholm, Toronto
#: (``IsinSources.kt`` ``HOME_VENUES``)
HOME_VENUES = (("US", ""), ("UN", ""), ("UQ", ""), ("UW", ""), ("UA", ""), ("UR", ""), ("UP", ""),
               ("LN", ".L"), ("JT", ".T"), ("SW", ".SW"), ("SS", ".ST"), ("CT", ".TO"),
               ("MM", ".MX"))


def yahoo_ticker(ticker: str) -> str:
    """OpenFIGI's ticker as Yahoo spells it: ``BRK/B`` -> ``BRK-B``, ``WOLF*`` -> ``WOLF``."""
    return ticker.strip().rstrip("*").replace("/", "-").replace(" ", "-")


def home_candidates(listings: list[tuple[str, str]]) -> list[str]:
    """Yahoo symbols of an ISIN's listings outside the euro venues (see :data:`HOME_VENUES`)."""
    out = [yahoo_ticker(t) + suffix for code, suffix in HOME_VENUES for ex, t in listings
           if ex == code]
    return list(dict.fromkeys(out))


#: Wikidata: ISIN (P946) -> the tickers (P249) of its stock exchange (P414); CC0 data, queried
#: with a User-Agent and one request per ISIN. Exchange QIDs -> Yahoo suffix
WIKIDATA_URL = "https://query.wikidata.org/sparql"
WIKIDATA_EXCHANGES = {"Q82059": "", "Q13677": "", "Q217475": ".T", "Q171240": ".L"}


def parse_wikidata(payload: dict) -> list[str]:
    """Wikidata's SPARQL answer (``?ex`` the exchange item, ``?t`` the ticker) -> Yahoo symbols."""
    out = []
    for b in (payload.get("results") or {}).get("bindings") or []:
        qid = str((b.get("ex") or {}).get("value", "")).rsplit("/", 1)[-1]
        ticker = (b.get("t") or {}).get("value")
        if ticker and qid in WIKIDATA_EXCHANGES:
            out.append(yahoo_ticker(ticker) + WIKIDATA_EXCHANGES[qid])
    return list(dict.fromkeys(out))


#: when Wikidata asked us to slow down (HTTP 429), no request until then (``time.monotonic``)
_wikidata_pause_until = 0.0


def wikidata_symbols(isin: str, timeout: float = TIMEOUT) -> list[str]:
    """Tickers Wikidata knows for ``isin`` on the exchanges of :data:`WIKIDATA_EXCHANGES`; raises
    on a failed request. After a 429 answer it asks nothing for the time Wikidata names (default
    a minute) and answers nothing meanwhile, as its policy for automated clients says."""
    import time
    import urllib.error
    import urllib.parse

    global _wikidata_pause_until
    if time.monotonic() < _wikidata_pause_until:
        return []

    from tradebot.data.market import USER_AGENT

    query = ('SELECT ?ex ?t WHERE { ?i wdt:P946 "' + isin + '". ?i p:P414 ?s. ?s ps:P414 ?ex. '
             '?s pq:P249 ?t. }')
    url = WIKIDATA_URL + "?" + urllib.parse.urlencode({"query": query, "format": "json"})
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT,
                                               "Accept": "application/sparql-results+json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return parse_wikidata(json.loads(resp.read().decode("utf-8")))
    except urllib.error.HTTPError as exc:
        if exc.code == 429:
            retry = exc.headers.get("Retry-After", "")
            _wikidata_pause_until = time.monotonic() + (int(retry) if retry.isdigit() else 60)
            log.info("Wikidata asks for a pause: no more requests for now")
            return []
        raise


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
#: venues whose history is looked at per security, best first: the first round (the euro venues of
#: the ISIN and its related ISINs) and the widened one (#314)
MAX_CANDIDATES = 8
MAX_WIDE = 14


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
                    span: Callable[[str], tuple[date, date] | None],
                    limit: int = MAX_CANDIDATES) -> str | None:
    """The listing to price a security with: among the candidates (best venue first) with a price
    history, the first that covers ``first_trade`` and is still current (its last day within
    :data:`CURRENT_DAYS` of the newest candidate's); when none covers it, the current one with the
    longest history. None when no candidate has any history."""
    spans = {c: got for c in candidates[:limit] if (got := span(c)) is not None}
    if not spans:
        return None
    newest = max(last for _, last in spans.values())
    current = [c for c in spans if spans[c][1] >= newest - timedelta(days=CURRENT_DAYS)]
    covering = [c for c in current if spans[c][0] <= first_trade + timedelta(days=COVER_DAYS)]
    return (covering or sorted(current, key=lambda c: (spans[c][0], candidates.index(c))))[0]


def _path():
    # v2 (#283): the first file kept Yahoo-search fallbacks in pence or yen; those are found again
    # v3 (#309): picks by price history; v2's picks may be thin listings with a day of chart
    # v4 (#314): related ISINs (corporate actions), home-exchange and Wikidata listings
    # v5 (#387): v4 related subscription rights to their shares: the rights took the shares' ticker
    return os_cache_dir() / "isin_tickers_v5.json"


def _cache() -> dict[str, str]:
    try:
        return json.loads(_path().read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


#: an ISIN no source knows (a warrant, a delisted line) is looked up again only after this long
MISS_AGE = 7 * 86400.0


def _misses_path():
    return os_cache_dir() / "isin_misses.json"


def _recent_misses() -> dict[str, float]:
    try:
        kept = json.loads(_misses_path().read_text(encoding="utf-8"))
        return {i: t for i, t in kept.items() if time.time() - t < MISS_AGE}
    except (OSError, ValueError, TypeError, AttributeError):
        return {}


def _save(path, data: dict, what: str) -> None:
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(data, indent=1), encoding="utf-8")
    except OSError as exc:
        log.debug("could not cache %s: %s", what, exc)


def _clean_search(search: Callable[[str], list[str]], failed: set[str]) -> Callable[[str], list[str]]:
    """``search``, noting in ``failed`` the ISINs whose search raised: those are no proven miss."""
    def run(isin: str):
        try:
            return search(isin)
        except Exception:
            failed.add(isin)
            raise
    return run


def related_group(isin: str, related: dict[str, list[str]]) -> list[str]:
    """``isin`` and the ISINs of the same security by corporate actions (transitively), itself
    first, then in the order found."""
    group, queue = [isin], [isin]
    while queue:
        for other in related.get(queue.pop(0), []):
            if other not in group:
                group.append(other)
                queue.append(other)
    return group


def _safe(fn: Callable, arg, what: str) -> list[str]:
    try:
        return list(fn(arg))
    except Exception as exc:  # one failed lookup must not stop the others
        log.warning("%s failed for %s: %s", what, arg, exc)
        return []


class _Lookups(NamedTuple):
    span: Callable[[str], tuple[date, date] | None]
    search: Callable[[str], list[str]]
    wikidata: Callable[[str], list[str]]


def _pick_for(when: date, group: list[str], listings: dict[str, list[tuple[str, str]]],
              look: _Lookups):
    """The listing for a security (see :func:`resolve`): the euro venues of the ISIN and its related
    ISINs first; when no listing there reaches back to the first trade, Yahoo's search, the
    home exchanges and Wikidata join the candidates.
    Returns ``(history pick, euro candidates, search results)``."""
    span = look.span
    euro = list(dict.fromkeys(c for g in group for c in euro_candidates(listings.get(g, []))))
    pick = pick_by_history(euro, when, span)
    got = span(pick) if pick else None
    if got and got[0] <= when + timedelta(days=COVER_DAYS):
        return pick, euro, []
    found = [s for g in group for s in _safe(look.search, g, "Yahoo search")]
    found.sort(key=lambda s: not s.upper().endswith(EUR_SUFFIXES))  # stable: euro lines first
    home = [c for g in group for c in home_candidates(listings.get(g, []))]
    wiki = [s for g in group if listings.get(g) for s in _safe(look.wikidata, g, "Wikidata")]
    wide = list(dict.fromkeys(euro + found + home + wiki))
    return pick_by_history(wide, when, span, MAX_WIDE), euro, found


def resolve(isins: Iterable[str], known: dict[str, str] | None = None,
            search: Callable[[str], list[str]] | None = None,
            figi: Callable[[list[str]], dict[str, list[tuple[str, str]]]] | None = None,
            priced: Callable[[str], bool] | None = None,
            first_trade: dict[str, date] | None = None,
            span: Callable[[str], tuple[date, date] | None] | None = None,
            related: dict[str, list[str]] | None = None,
            wikidata: Callable[[str], list[str]] | None = None) -> dict[str, str]:
    """Tickers of ``isins``: ``known`` first (e.g. the holdings file's), then the cache, then the
    listing with the best price history for the ISIN's ``first_trade`` (see
    :func:`pick_by_history`) among the euro venues (OpenFIGI) of the ISIN and of its ``related``
    ISINs (the same security before or after a corporate action, #314), widened when none reaches
    back: Yahoo's search, the home exchanges, Wikidata. Without any history, the first euro
    listing Yahoo prices, then Yahoo's first search result. An ISIN nothing is found for is left
    out; a lookup that fails is logged and left out. An ISIN OpenFIGI doesn't list and the search
    cleanly finds nothing for is left alone for :data:`MISS_AGE` (#324)."""
    failed: set[str] = set()
    search = _clean_search(search or yahoo_search, failed)
    figi = figi or openfigi_listings
    priced = priced or yahoo_priced
    wikidata = wikidata or wikidata_symbols
    first_trade, related = first_trade or {}, related or {}
    spans: dict[str, tuple[date, date] | None] = {}
    raw_span = span or yahoo_span

    def memo_span(symbol: str):
        if symbol not in spans:
            spans[symbol] = raw_span(symbol)
        return spans[symbol]

    cache, out, found = _cache(), {}, {}
    isins = list(dict.fromkeys(isins))
    misses, missed = _recent_misses(), {}
    todo = [i for i in isins
            if not ((known or {}).get(i) or cache.get(i) or crypto_ticker(i) or i in misses)]
    wanted = list(dict.fromkeys(g for i in todo for g in related_group(i, related)))
    listings = figi(wanted) if wanted else {}
    for isin in isins:
        ticker = (known or {}).get(isin) or cache.get(isin) or crypto_ticker(isin)
        if not ticker and isin not in misses:
            when = first_trade.get(isin) or date.today() - timedelta(days=30)
            ticker, euro, searched = _pick_for(when, related_group(isin, related), listings,
                                               _Lookups(memo_span, search, wikidata))
            ticker = (ticker or next((c for c in euro if priced(c)), None)
                      or pick_listing(searched))
            if ticker:
                found[isin] = ticker
            else:
                group = related_group(isin, related)
                if not (any(listings.get(g) for g in group) or failed.intersection(group)):
                    missed[isin] = time.time()
        if ticker:
            out[isin] = ticker
    if found:
        _save(_path(), {**cache, **found}, "the ISIN tickers")
    if missed:
        _save(_misses_path(), {**misses, **missed}, "the unknown ISINs")
    return out
