# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Symbol search for autocompletion: local symbols, Yahoo search and exchange crypto pairs.

:class:`SymbolSearch` merges three sources into one ranked list:

* local symbols (watchlist, portfolio): instant and offline, always ranked first
* Yahoo search by ticker or company name (stocks, ETFs, indices, funds)
* the spot pairs of a crypto exchange (ccxt ``load_markets``, loaded once and cached)
* an ISIN or WKN (#263): OpenFIGI's listings of that security, Xetra and the other euro venues
  first, then the US line; Yahoo's own answer to an ISIN is kept too. A WKN is only a hint (six
  characters are often a ticker as well), so the other sources still answer.

ETFs and funds carry their share class (:func:`share_class`: accumulating or distributing, from the
name), and a name search lists each class once before a second listing of the same class.

A misspelled name still finds its company (:func:`near`): Yahoo's own fuzzy search is on, the well-known name
it is a typo away from is searched (:func:`meant`), and when there is nothing close either, its first three
letters are, and the names within a typo kept. "Google" and the like find the company behind (:data:`BRANDS`).

Remote sources are slow, so :meth:`SymbolSearch.local` answers immediately and
:meth:`SymbolSearch.search` adds the network results; errors there are swallowed,
so search degrades to local suggestions when offline.

Shell completion starts a new process for every TAB, so it can't keep anything in
memory: it uses :func:`yahoo_search_http` (no yfinance import). The CLI and the GUI keep
the crypto pairs, recent queries and instrument names in on-disk caches in the cache
folder's ``symbols/`` (#63, see :func:`disk_symbol_search`).
"""

from __future__ import annotations

import json
import logging
import re
import threading
import time

from dataclasses import astuple, dataclass, replace
from functools import lru_cache
from pathlib import Path
from typing import Callable, Iterable

from tradebot.company_names import NAMES
from tradebot.core.models import split_pair

log = logging.getLogger(__name__)

#: Yahoo quote types the data providers can chart (no options)
YAHOO_TYPES = {"EQUITY": "stock", "ETF": "ETF", "INDEX": "index", "MUTUALFUND": "fund", "CRYPTOCURRENCY": "crypto",
               "CURRENCY": "forex", "FUTURE": "future"}

#: the symbol dialog's categories (#220), in rail order; ETFs, funds and ADRs count as stocks
CATEGORIES = {"all": "All", "stocks": "Stocks", "forex": "Forex", "crypto": "Crypto", "indices": "Indices",
              "futures": "Futures", "bonds": "Bonds"}
_KIND_CATEGORY = {"stock": "stocks", "ETF": "stocks", "fund": "stocks", "forex": "forex", "crypto": "crypto",
                  "index": "indices", "future": "futures"}
#: Yahoo lists Treasury yields as indices; they belong with bonds
YIELD_SYMBOLS = {"^IRX", "^FVX", "^TNX", "^TYX"}
CRYPTO_QUOTES = ("USDT", "USDC", "USD", "EUR", "BTC")  #: pairs offered for completion, most common first


@dataclass(frozen=True)
class SymbolMatch:
    symbol: str
    name: str = ""
    exchange: str = ""
    kind: str = ""
    #: why it matched when the query names no part of it: "ISIN US0378331005", "WKN 865985"
    via: str = ""
    #: the share class when the name doesn't say it ("Dist": it paid dividends in the last year)
    share: str = ""

    @property
    def label(self) -> str:
        """``AAPL — Apple Inc. · NASDAQ · stock``; ``VWRL.AS — Vanguard FTSE All-World UCITS ETF ·
        Amsterdam · ETF · Dist``; then the ISIN or WKN it was found by."""
        parts = (self.exchange, self.kind, share_class(self), self.via)
        details = " · ".join(p for p in parts if p)
        head = " — ".join(p for p in (self.symbol, self.name) if p)
        return head + (f" · {details}" if details else "")


_ACC = re.compile(r"\((?:acc|a|c)\)"
                  r"|\b(?:acc|accumulating|accumulation|thesaurierend|capitali[sz]ation)\b",
                  re.IGNORECASE)
_DIST = re.compile(r"\((?:dist|d|dis|inc)\)"
                   r"|\b(?:dist|distributing|distribution|ausschüttend|dis)\b", re.IGNORECASE)


def share_class(match: SymbolMatch) -> str:
    """``"Acc"`` or ``"Dist"`` for an ETF or fund whose name says which share class it is (#263),
    else ``""``. Only the Dist class pays dividends; the two are separate instruments."""
    if match.kind not in ("ETF", "fund"):
        return ""
    if match.share:
        return match.share
    if _DIST.search(match.name):
        return "Dist"
    if _ACC.search(match.name):
        return "Acc"
    return ""


def is_isin(query: str) -> bool:
    """``US0378331005``: two letters, nine letters or digits, and a check digit that passes Luhn
    over the letters as numbers (A = 10), so a random twelve-character word doesn't count."""
    q = query.strip().upper()
    if not re.fullmatch(r"[A-Z]{2}[A-Z0-9]{9}[0-9]", q):
        return False
    digits = "".join(str(int(c, 36)) for c in q)
    total = 0
    for i, ch in enumerate(reversed(digits)):
        d = int(ch) * (2 if i % 2 else 1)
        total += d - 9 if d > 9 else d
    return total % 10 == 0


def is_wkn(query: str) -> bool:
    """``865985``, ``A0RPWH``: six digits or capitals without I and O, at least one a digit. Only a
    hint: plenty of tickers look like that too."""
    q = query.strip().upper()
    return bool(re.fullmatch(r"[0-9A-HJ-NP-Z]{6}", q)) and any(c.isdigit() for c in q)


def category(match: SymbolMatch) -> str:
    """The :data:`CATEGORIES` key of ``match``; a symbol without a known kind (from a watchlist) by its spelling."""
    symbol = match.symbol.upper()
    if symbol in YIELD_SYMBOLS or match.kind == "index" and "yield" in match.name.lower():  # not bond ETFs: stocks
        return "bonds"
    if match.kind in _KIND_CATEGORY:
        return _KIND_CATEGORY[match.kind]
    if "/" in symbol:
        return "crypto"
    if symbol.endswith("=X"):
        return "forex"
    if symbol.endswith("=F"):
        return "futures"
    if symbol.startswith("^"):
        return "indices"
    return "stocks"


def rank(query: str, match: SymbolMatch) -> int | None:
    """Lower is better; None = no match. Exact symbol < symbol prefix < name prefix < contains."""
    q = query.strip().lower()
    symbol, name = match.symbol.lower(), match.name.lower()
    base = symbol.split("/")[0].split(".")[0].split("-")[0]  # "sol" matches "SOL/USDT", "sap" matches "SAP.DE"
    if not q:
        return None
    compact = symbol.replace("/", "")  # "btcusd" finds "BTC/USD", as typed on Scalable (#219)
    if q in (symbol, base, compact):
        return 0
    if symbol.startswith(q) or compact.startswith(q):
        return 1
    if name.startswith(q) or any(word.startswith(q) for word in name.split()):
        return 2
    if q in symbol or q in name:
        return 3
    return None


#: :func:`score` of a match by :func:`near`: after a name that starts with the query, before one that only has it
#: somewhere inside ("xiami": Xiaomi before the warrant "SG#XIAMIRC2705E")
NEAR = 2.5


def score(query: str, match: SymbolMatch) -> float | None:
    """:func:`rank`, with a match found by the ISIN or WKN typed ahead of every text match (#263):
    its name and ticker don't contain the query, and a WKN's digits may be a ticker as well. A name
    that is only a typo away counts too (:data:`NEAR`)."""
    if match.via:
        return -1
    found = rank(query, match)
    return NEAR if (found is None or found > NEAR) and near(query, match) else found


def can_be_misspelled(query: str) -> bool:
    """Whether ``query`` may be matched loosely: a name of four characters or more. Never a digit or a pair's or
    listing's sign: an ISIN or WKN a digit off is another security."""
    q = query.strip()
    return len(q) >= 4 and all(c.isalpha() or c in " &'-" for c in q)


def near(query: str, match: SymbolMatch) -> bool:
    """Whether the name, from any of its words on, starts with ``query`` but for a typo (two from eight letters on):
    a letter missing, added, wrong or swapped with its neighbour. "xiami" is near "XIAOMI-W"."""
    if not can_be_misspelled(query) or " / " in match.name:  # an exchange pair's "SOL / USDT" is no name
        return False
    q, words = query.strip().lower(), match.name.lower().split()
    allowed = 1 if len(q) < 8 else 2
    return any(_typos(q, " ".join(words[i:])[: len(q) + allowed]) <= allowed for i in range(len(words)))


#: what people call a company its listing's name doesn't say
BRANDS = {"google": "alphabet", "youtube": "alphabet", "facebook": "meta platforms", "instagram": "meta platforms", "whatsapp": "meta platforms",
          "aramco": "saudi arabian oil", "tsmc": "taiwan semiconductor"}


def meant(query: str) -> str:
    """The well-known name :func:`near` a misspelled ``query``: "ntflix" -> "netflix", "gogle" -> "google"; "" when
    there is none or ``query`` begins one as it is. The fewest typos count, then the larger company."""
    if not can_be_misspelled(query):
        return ""
    q = " ".join(query.lower().split())
    allowed = 1 if len(q) < 8 else 2
    best, found = allowed + 1, ""
    for name in (*BRANDS, *NAMES):
        words = name.split()
        for i in range(len(words)):
            text = " ".join(words[i:])
            if text.startswith(q):
                return ""
            typos = _typos(q, text[: len(q) + allowed])
            if typos < best:
                best = typos
                n = next((n for n in range(1, len(words) - i + 1) if len(" ".join(words[i:i + n])) >= len(q) - allowed), len(words) - i)
                found = " ".join(words[i:i + n])
    return found


def _typos(query: str, text: str) -> int:
    """The fewest typos that turn ``query`` into a beginning of ``text``."""
    before, row = [], list(range(len(text) + 1))
    for i, a in enumerate(query, 1):
        older, before, row = before, row, [i]
        for j, b in enumerate(text, 1):
            cost = min(before[j] + 1, row[j - 1] + 1, before[j - 1] + (a != b))
            if i > 1 and j > 1 and a == text[j - 2] and query[i - 2] == b:
                cost = min(cost, older[j - 2] + 1)
            row.append(cost)
    return min(row)


def yahoo_search(query: str, limit: int = 12) -> list[SymbolMatch]:
    import yfinance as yf

    return _yahoo_matches(yf.Search(query, max_results=limit, news_count=0,
                                    enable_fuzzy_query=can_be_misspelled(query)).quotes)


YAHOO_SEARCH_URL = "https://query2.finance.yahoo.com/v1/finance/search"


def yahoo_search_http(query: str, limit: int = 12, timeout: float = 1.0) -> list[SymbolMatch]:
    """Same as :func:`yahoo_search` over plain HTTP: no ~0.5 s yfinance import, and a hard timeout."""
    import requests

    resp = requests.get(YAHOO_SEARCH_URL, params={"q": query, "quotesCount": limit, "newsCount": 0,
                                                  "enableFuzzyQuery": str(can_be_misspelled(query)).lower()},
                        headers={"User-Agent": "Mozilla/5.0"}, timeout=timeout)
    resp.raise_for_status()
    return _yahoo_matches(resp.json().get("quotes", []))


#: a ticker with its exchange's suffix, typed in full: ``XNAS.F``
_LISTING = re.compile(r"[A-Z0-9-]{1,15}\.[A-Z]{1,3}")


def yahoo_listing(query: str, timeout: float = 2.0) -> list[SymbolMatch]:
    """The listing a full ticker names, from its chart's metadata. Yahoo's search leaves many
    listings out (Frankfurt's ETFs, ``XNAS.F``); the chart knows every symbol that has prices (#428)."""
    symbol = query.strip().upper()
    if not _LISTING.fullmatch(symbol):
        return []
    meta = _chart_meta(symbol, timeout)
    kind = YAHOO_TYPES.get(meta.get("instrumentType", ""))
    name = meta.get("longName") or meta.get("shortName") or ""
    return [SymbolMatch(symbol, name, meta.get("fullExchangeName", ""), kind)] if kind else []


def _yahoo_matches(quotes: list[dict]) -> list[SymbolMatch]:
    out = []
    for q in quotes:
        kind = YAHOO_TYPES.get(q.get("quoteType", ""))
        symbol = q.get("symbol", "")
        if not kind or not symbol:
            continue
        if kind == "crypto":
            symbol = symbol.replace("-", "/")  # Yahoo "SOL-USD" -> "SOL/USD", the app's pair notation
        name = q.get("longname") or q.get("shortname") or ""
        out.append(SymbolMatch(symbol, name, q.get("exchDisp", ""), kind))
    return out


#: Names of common quote currencies, as charting platforms show them ("Bitcoin / TetherUS")
QUOTE_NAMES = {"USD": "U.S. Dollar", "USDT": "TetherUS", "USDC": "USD Coin", "EUR": "Euro", "GBP": "British Pound",
               "JPY": "Japanese Yen", "CHF": "Swiss Franc", "BTC": "Bitcoin", "ETH": "Ethereum", "BNB": "BNB"}


NAME_MAX_AGE = 30 * 86400.0  #: instrument names rarely change


@lru_cache(maxsize=256)
def symbol_name(symbol: str, search: Callable[[str], list[SymbolMatch]] | None = None,
                chart: Callable[[str], str | None] | None = None) -> str | None:
    """Full name for a chart title: ``AAPL`` -> ``Apple Inc.``, ``BTC/USDT`` -> ``Bitcoin / TetherUS``.

    None when Yahoo doesn't know it (or is unreachable); callers then keep showing the ticker. Slow: network,
    unless the disk cache has it (found names only, for 30 days). Yahoo's search never lists many listings
    (Frankfurt ``VGWL.F`` and the like), so a ticker it can't find is named by its chart's metadata (#320).
    """
    if split_pair(symbol):
        return None  # a ratio has no name of its own; callers show "A ÷ B"
    cache = _symbols_dir()
    names = _read_json(cache / "names.json") if cache else {}
    hit = names.get(symbol)
    if hit and time.time() - hit[0] <= NAME_MAX_AGE:
        return hit[1]
    name = _lookup_name(symbol, search or yahoo_search_http)
    if not name and "/" not in symbol:
        name = _chart_name(symbol, chart or yahoo_chart_name)
    if name and cache:
        names = _read_json(cache / "names.json")  # re-read: another lookup may have written meanwhile
        names[symbol] = [time.time(), name]
        _write_json(cache / "names.json", names)
    return name


def _lookup_name(symbol: str, search) -> str | None:
    if "/" not in symbol:
        return _exact_name(symbol, search)
    base, _, quote = symbol.partition("/")
    base_name = _crypto_name(base, search)
    if base_name is None:
        return None
    return f"{base_name} / {QUOTE_NAMES.get(quote) or _crypto_name(quote, search) or quote}"


def _exact_name(ticker: str, search) -> str | None:
    try:
        matches = search(ticker)
    except Exception as exc:  # offline: no name, not an error
        log.debug("name lookup for %s failed: %s", ticker, exc)
        return None
    return next((m.name for m in matches if m.symbol.upper() == ticker.upper() and m.name), None)


def yahoo_chart_name(symbol: str, timeout: float = 3.0) -> str | None:
    """The name in the metadata of ``symbol``'s chart: known for every listing that has prices, also the
    ones Yahoo's search leaves out. The long name, else the (abbreviated) short one."""
    meta = _chart_meta(symbol, timeout)
    return meta.get("longName") or meta.get("shortName") or None


def _chart_meta(symbol: str, timeout: float) -> dict:
    import requests

    resp = requests.get(f"https://query2.finance.yahoo.com/v8/finance/chart/{symbol}",
                        params={"range": "1d", "interval": "1d"}, headers={"User-Agent": "Mozilla/5.0"},
                        timeout=timeout)
    resp.raise_for_status()
    result = (resp.json().get("chart") or {}).get("result") or []
    return result[0].get("meta") or {} if result else {}


def _chart_name(ticker: str, chart) -> str | None:
    try:
        return chart(ticker)
    except Exception as exc:  # offline or no chart: no name, not an error
        log.debug("chart name lookup for %s failed: %s", ticker, exc)
        return None


def _crypto_name(asset: str, search) -> str | None:
    """Yahoo lists coins as ``BTC-USD`` named ``Bitcoin USD``; the coin's name is the part before `` USD``."""
    name = _exact_name(f"{asset}/USD", lambda q: search(q.replace("/", "-")))
    return name.removesuffix(" USD").strip() or None if name else None


class CryptoPairs:
    """Spot pairs of the first ccxt exchange that answers, loaded once per session.

    With ``cache`` (a JSON file), the list also survives across processes for ``max_age`` seconds.
    """

    def __init__(self, exchange_ids: Iterable[str] = ("binance", "kucoin", "kraken"), cache: Path | None = None,
                 max_age: float = 86400.0):
        self.exchange_ids = tuple(exchange_ids)
        self.cache, self.max_age = cache, max_age
        self._pairs: list[SymbolMatch] | None = None
        self._lock = threading.Lock()

    def load(self) -> list[SymbolMatch]:
        with self._lock:  # one download even if several searches start at once
            if self._pairs is None:
                self._pairs, stale = self._read_cache()
                if self._pairs is not None and stale:  # answer from the old list, refresh it meanwhile
                    threading.Thread(target=self._refresh, daemon=True).start()
            if self._pairs is None:
                self._pairs = self._refresh()
            return self._pairs

    def _refresh(self) -> list[SymbolMatch]:
        pairs = self._fetch()
        if pairs:  # don't cache an outage
            _write_json(self.cache, [astuple(m) for m in pairs])  # saved before it's used, so both agree
            self._pairs = pairs
        return pairs

    def _read_cache(self) -> tuple[list[SymbolMatch] | None, bool]:
        """``(pairs, stale)``: a cache older than ``max_age`` still answers, but should be refreshed."""
        if self.cache is None or not self.cache.is_file():
            return None, False
        try:
            stale = time.time() - self.cache.stat().st_mtime > self.max_age
            return [SymbolMatch(*row) for row in json.loads(self.cache.read_text(encoding="utf-8"))], stale
        except (OSError, ValueError, TypeError):
            return None, False

    def _fetch(self) -> list[SymbolMatch]:
        import ccxt

        for exchange_id in self.exchange_ids:
            try:
                markets = getattr(ccxt, exchange_id)().load_markets()
            except Exception as exc:
                log.debug("crypto pairs from %s unavailable: %s", exchange_id, exc)
                continue
            spot = [m for m in markets.values()
                    if m.get("spot") and m.get("active", True) is not False and m.get("quote") in CRYPTO_QUOTES]
            spot.sort(key=lambda m: CRYPTO_QUOTES.index(m["quote"]))  # SOL/USDT before SOL/BTC
            return [SymbolMatch(m["symbol"], f"{m['base']} / {m['quote']}", exchange_id, "crypto") for m in spot]
        return []


class SymbolSearch:
    def __init__(self, local: Callable[[], Iterable[str]] = list,
                 remote: Iterable[Callable[[str], list[SymbolMatch]]] | None = None,
                 limit: int = 15, payouts: Callable[[str], bool | None] | None = None):
        """``local`` returns the user's own symbols; ``remote`` sources take the query and may
        raise. ``payouts`` tells whether an ETF paid dividends in the last year (None: unknown),
        for the class of the few top ETFs whose name doesn't say it; without it: no label."""
        self.payouts = payouts
        self.local_symbols = local
        # exchange pairs before Yahoo, so "sol" offers the tradable SOL/USDT ahead of Yahoo's SOL/USD
        default = [openfigi_search, _crypto_source(), yahoo_search, yahoo_listing]
        self.remote = list(remote) if remote is not None else default
        if remote is None and payouts is None:
            self.payouts = _remembered(yahoo_paid_dividends)
        self.limit = limit
        self.typos = True  #: also look for names a typo away; costs more lookups when nothing matches well

    def local(self, query: str) -> list[SymbolMatch]:
        return self._ranked(query, [SymbolMatch(s, kind="watchlist") for s in dict.fromkeys(self.local_symbols())])

    def search(self, query: str, limit: int | None = None) -> list[SymbolMatch]:
        """Local matches first, then remote ones; slow (network), run it off the GUI thread."""
        local = self.local(query)
        seen = {m.symbol for m in local}
        remote = [m for m in self.remote_matches(query) if not (m.symbol in seen or seen.add(m.symbol))]
        return (local + remote)[: limit or self.limit]

    def remote_matches(self, query: str) -> list[SymbolMatch]:
        """The network sources' matches, ranked, without the local ones; slow, run it off the GUI thread."""
        found = self._ask(query)
        if self.typos and can_be_misspelled(query):
            best = min((s for m in found if (s := score(query, m)) is not None), default=None)
            typed = " ".join(query.lower().split())
            name = typed if typed in BRANDS else meant(query) if best is None or best >= NEAR else ""
            if name in BRANDS:
                company = BRANDS[name]
                known = [replace(m, via=name.title()) for m in self._ask(company) if m.name.lower().startswith(company)]
                found = known + [m for m in found if m.symbol not in {k.symbol for k in known}]
            else:
                if name and not any(near(query, m) and f" {name}" in f" {m.name.lower()}" for m in found):
                    # ahead of what only has a similar ticker: "tsela" is Tesla, then the funds on TSLA
                    found = [m for m in self._ask(name) if near(query, m)] + found
                if all((s := score(query, m)) is None or s > NEAR for m in found):  # still nothing: "xia" has Xiaomi
                    found += [m for m in self._ask(query.strip()[:3]) if near(query, m)]
        if any((r := rank(query, m)) is not None and r < NEAR for m in found):
            found = [m for m in found if m.via or rank(query, m) is not None]  # spelled right: no guesses
        if is_isin(query):
            # the name and ticker don't contain the ISIN: what a source found for it is the answer
            isin = query.strip().upper()
            found = [m if m.via else replace(m, via=f"ISIN {isin}")
                     for m in found if m.via or (m.kind != "crypto" and rank(query, m) is None)]
            # Yahoo's name reads better than OpenFIGI's abbreviation ("Vang Ftse Aw Usdd")
            named = next((m.name for m in found if m.name and m.symbol not in _FIGI_SEEN), "")
            if named:
                found = [replace(m, name=named) if m.symbol in _FIGI_SEEN else m for m in found]
        out = self._classes(_classes_first(_unique(self._ranked(query, found))))
        out = self._with_sibling(out)
        if is_isin(query):  # one ISIN is one share class: what one listing shows holds for all
            known = next((c for m in out if (c := share_class(m))), "")
            if known:
                out = [replace(m, share=known) if m.kind in ("ETF", "fund") else m for m in out]
        return out

    def _ask(self, query: str) -> list[SymbolMatch]:
        """Every source's answer to ``query``, unranked."""
        found: list[SymbolMatch] = []
        for source in self.remote:
            try:
                found += source(query)
            except Exception as exc:  # offline or rate limited: local suggestions still work
                log.debug("symbol search source failed: %s", exc)
        return found

    def _with_sibling(self, matches: list[SymbolMatch]) -> list[SymbolMatch]:
        """The first ETF's other share class right after it (#293), looked up by the fund's name
        when the results don't have it; a failed lookup leaves the results as they were."""
        top = next((i for i, m in enumerate(matches) if m.kind in ("ETF", "fund") and m.name and share_class(m)), None)
        if top is None or sibling_of(matches[top], matches) is not None:
            return matches
        m = matches[top]
        key, other = fund_key(m), OTHER_CLASS[share_class(m)]
        query = f"{m.name} {_CLASS_WORD[other]}"
        for source in self.remote:
            try:
                found = source(query)
            except Exception as exc:
                log.debug("share class lookup failed: %s", exc)
                continue
            sibling = next((o for o in found if o.kind == m.kind and o.name and fund_key(o) == key
                            and share_class(o) == other and o.symbol not in {x.symbol for x in matches}), None)
            if sibling is not None:
                return matches[: top + 1] + [sibling] + matches[top + 1:]
        return matches

    def _classes(self, matches: list[SymbolMatch], top: int = 4) -> list[SymbolMatch]:
        """The share class of the first ``top`` ETFs whose name doesn't say it, by their payouts."""
        if self.payouts is None:
            return matches
        out, asked = [], 0
        for m in matches:
            if m.kind in ("ETF", "fund") and not share_class(m) and asked < top:
                asked += 1
                try:
                    paid = self.payouts(m.symbol)
                except Exception as exc:  # unknown: no label, rather than a guess
                    log.debug("payouts of %s unknown: %s", m.symbol, exc)
                    paid = None
                if paid:
                    m = replace(m, share="Dist")
            out.append(m)
        return out

    def browse(self, category_key: str) -> list[SymbolMatch]:
        """Every symbol a source lists without a query (only the crypto pairs do); slow the first time."""
        out: list[SymbolMatch] = []
        for source in self.remote:
            listing = getattr(source, "browse", None)
            if listing is None:
                continue
            try:
                out += [m for m in listing() if category(m) == category_key]
            except Exception as exc:
                log.debug("symbol listing failed: %s", exc)
        return out

    def _ranked(self, query: str, matches: list[SymbolMatch]) -> list[SymbolMatch]:
        scored = [(r, i, m) for i, m in enumerate(matches) if (r := score(query, m)) is not None]
        return [m for _, _, m in sorted(scored, key=lambda t: t[:2])]  # stable: source order breaks ties


def _unique(matches: list[SymbolMatch]) -> list[SymbolMatch]:
    """The first match of each symbol (an ISIN's listing can come from OpenFIGI and Yahoo)."""
    seen: set[str] = set()
    return [m for m in matches if not (m.symbol in seen or seen.add(m.symbol))]


def fund_key(m: SymbolMatch) -> str:
    """A key shared by the listings of one fund across its share classes (#293): the name without
    the currency, exchange and class noise Yahoo adds."""
    name = re.sub(r"\b(?:USD|EUR|GBP|CHF)\b|[^a-z0-9 ]", " ", m.name.lower())
    name = re.sub(r"\b(?:acc|accumulating|dist|distributing|ac|di|a|d)\b", " ", name)
    return " ".join(name.split()[:6])


def _fund_class(m: SymbolMatch) -> str:
    """A key shared by the listings of one ETF or fund share class."""
    return fund_key(m) + "|" + share_class(m)


#: the other share class of a fund
OTHER_CLASS = {"Acc": "Dist", "Dist": "Acc"}
_CLASS_WORD = {"Acc": "accumulating", "Dist": "distributing"}


def sibling_of(m: SymbolMatch, matches: Iterable[SymbolMatch]) -> SymbolMatch | None:
    """The listing of the same fund's other share class among ``matches`` (#293), else None. Two
    share classes are two instruments: this only points at the other one."""
    other = OTHER_CLASS.get(share_class(m))
    if not other or not m.name:
        return None
    key = fund_key(m)
    return next((o for o in matches if o.name and share_class(o) == other and fund_key(o) == key), None)


def class_note(m: SymbolMatch, sibling: SymbolMatch | None = None) -> str:
    """What the share class means, and where the other one is: for the symbol dialog's tooltip."""
    cls = share_class(m)
    if not cls:
        return ""
    note = ("Accumulating: income is reinvested, no payouts." if cls == "Acc"
            else "Distributing: income is paid out as dividends.")
    if sibling is not None:
        note += f" The {_CLASS_WORD[share_class(sibling)]} class of this fund is {sibling.symbol}."
    return note


def _classes_first(matches: list[SymbolMatch]) -> list[SymbolMatch]:
    """Each ETF/fund share class once before a second listing of the same class (#263), so five
    exchange listings of the Acc class don't hide the Dist class; stocks keep their order."""
    seen: set[str] = set()
    first, later = [], []
    for m in matches:
        if m.kind not in ("ETF", "fund") or not m.name:
            first.append(m)
            continue
        key = _fund_class(m)
        (later if key in seen else first).append(m)
        seen.add(key)
    return first + later


#: OpenFIGI exchange codes the app's data covers -> (Yahoo suffix, display name); euro venues
#: first, Xetra first, as the ISIN lookup ranks them (``isin.EURO_VENUES``)
FIGI_VENUES = {"GY": (".DE", "XETRA"), "GF": (".F", "Frankfurt"), "GS": (".SG", "Stuttgart"),
               "GM": (".MU", "Munich"), "GD": (".DU", "Düsseldorf"), "GB": (".BE", "Berlin"),
               "GH": (".HM", "Hamburg"), "GI": (".HA", "Hanover"), "FP": (".PA", "Paris"),
               "NA": (".AS", "Amsterdam"), "IM": (".MI", "Milan"), "BB": (".BR", "Brussels"),
               "SM": (".MC", "Madrid"), "PL": (".LS", "Lisbon"), "AV": (".VI", "Vienna"),
               "FH": (".HE", "Helsinki"), "ID": (".IR", "Dublin"), "US": ("", "US")}
_FIGI_KINDS = {"Common Stock": "stock", "ADR": "stock", "Preference": "stock", "ETP": "ETF",
               "Mutual Fund": "fund", "Open-End Fund": "fund", "Closed-End Fund": "fund"}
#: listings offered per security: the best euro venues and the US line are enough to pick from
FIGI_MAX = 3


#: symbols last built from OpenFIGI's names, so an ISIN search can give them Yahoo's name instead
_FIGI_SEEN: set[str] = set()
_UPPER_WORDS = {"SE", "AG", "NV", "SA", "PLC", "ETF", "UCITS", "USD", "EUR", "GBP", "MSCI", "FTSE",
                "S&P", "ADR", "KGAA", "SPA", "ASA", "AB", "OYJ", "II", "III", "ETC", "ETN"}


_TITLE_WORDS = {"INC", "LTD", "CO", "THE", "AND", "OF", "NEW", "ONE", "ALL"}


def _figi_name(name: str) -> str:
    """OpenFIGI writes names in capitals: ``SAP SE`` stays (short words read as initials),
    ``APPLE INC`` reads ``Apple Inc``."""
    return " ".join(w if w in _UPPER_WORDS or (len(w) <= 3 and w not in _TITLE_WORDS) else w.title()
                    for w in name.split())


def yahoo_paid_dividends(symbol: str, timeout: float = 3.0) -> bool | None:
    """Whether ``symbol`` paid a dividend in the last year (Yahoo's chart events); None: unknown."""
    import requests

    resp = requests.get(f"https://query2.finance.yahoo.com/v8/finance/chart/{symbol}",
                        params={"range": "1y", "interval": "1mo", "events": "div"},
                        headers={"User-Agent": "Mozilla/5.0"}, timeout=timeout)
    resp.raise_for_status()
    result = (resp.json().get("chart") or {}).get("result") or []
    if not result:
        return None
    return bool((result[0].get("events") or {}).get("dividends"))


def figi_matches(payload: list, via: str) -> list[SymbolMatch]:
    """OpenFIGI's listings of one identifier as matches: Xetra and the other euro venues, then the
    US line (``FIGI_VENUES``), at most :data:`FIGI_MAX`; OpenFIGI's names, title-cased."""
    data = payload[0].get("data") if payload and isinstance(payload[0], dict) else None
    rows = [d for d in data or []
            if isinstance(d, dict) and d.get("ticker") and d.get("exchCode") in FIGI_VENUES]
    order = list(FIGI_VENUES)
    rows.sort(key=lambda d: order.index(d["exchCode"]))
    out = []
    for d in rows:
        suffix, exchange = FIGI_VENUES[d["exchCode"]]
        symbol = d["ticker"].replace("/", "-") + suffix
        name = _figi_name(d.get("name") or "")
        _FIGI_SEEN.add(symbol)
        kind = (_FIGI_KINDS.get(d.get("securityType") or "")
                or _FIGI_KINDS.get(d.get("securityType2") or "", ""))
        out.append(SymbolMatch(symbol, name, exchange, kind or "stock", via))
    return _unique(out)[:FIGI_MAX]


def openfigi_search(query: str) -> list[SymbolMatch]:
    """The listings of the ISIN or WKN ``query`` (#263); ``[]`` for any other query. Raises when
    OpenFIGI can't be reached, so the search treats it as unavailable."""
    from tradebot import isin as isin_mod

    q = query.strip().upper()
    if is_isin(q):
        id_type, via = "ID_ISIN", f"ISIN {q}"
    elif is_wkn(q):
        id_type, via = "ID_WERTPAPIER", f"WKN {q}"
    else:
        return []
    return figi_matches(isin_mod.openfigi_mapping([q], id_type, timeout=3.0), via)


def _crypto_source(cache: Path | None = None) -> Callable[[str], list[SymbolMatch]]:
    pairs = CryptoPairs(cache=cache)

    def source(query: str) -> list[SymbolMatch]:
        return pairs.load()

    source.browse = pairs.load  # the symbol dialog lists the pairs before anything is typed (#220)
    return source


def cached_queries(source: Callable[[str], list[SymbolMatch]], cache: Path, max_age: float = 7 * 86400.0,
                   keep: int = 5000) -> Callable[[str], list[SymbolMatch]]:
    """Wrap a search source with a JSON cache of recent queries (failures aren't cached)."""

    def search(query: str) -> list[SymbolMatch]:
        key = query.strip().lower()
        try:
            entries = json.loads(cache.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            entries = {}
        hit = entries.get(key)
        if hit and time.time() - hit[0] <= max_age:
            return [SymbolMatch(*row) for row in hit[1]]
        found = source(query)  # may raise: SymbolSearch treats that as "source unavailable"
        entries[key] = [time.time(), [astuple(m) for m in found]]
        newest = sorted(entries.items(), key=lambda kv: kv[1][0])[-keep:]
        _write_json(cache, dict(newest))
        return found

    return search


def disk_symbol_search(local: Callable[[], Iterable[str]], cache_dir: Path | None,
                       yahoo: Callable[[str], list[SymbolMatch]] = yahoo_search_http) -> SymbolSearch:
    """Symbol search whose crypto pairs and Yahoo results come from the disk cache when they can.

    Shell completion and the GUI share the files in ``cache_dir`` (the cache folder's ``symbols/``);
    ``cache_dir=None`` (cache switched off) searches online every time.
    """
    payouts = _remembered(yahoo_paid_dividends)
    if cache_dir is None:
        return SymbolSearch(local, remote=[openfigi_search, _crypto_source(), yahoo, yahoo_listing],
                            payouts=payouts)
    # an ISIN's or WKN's listings hardly change: a month in the cache
    figi = cached_queries(openfigi_search, cache_dir / "openfigi.json", max_age=30 * 86400.0)
    return SymbolSearch(local, remote=[figi, _crypto_source(cache_dir / "crypto_pairs.json"),
                                       cached_queries(yahoo, cache_dir / "yahoo_search.json"),
                                       yahoo_listing],
                        payouts=payouts)


def _remembered(check: Callable[[str], bool | None]) -> Callable[[str], bool | None]:
    """``check`` with its answers kept for the session (a failure is not kept)."""
    known: dict[str, bool | None] = {}

    def remembered(symbol: str) -> bool | None:
        if symbol not in known:
            known[symbol] = check(symbol)
        return known[symbol]

    return remembered


cli_symbol_search = disk_symbol_search  # the shell completion's name for it


def _symbols_dir() -> Path | None:
    from tradebot.data.cache import DiskCache

    cache = DiskCache.from_config()
    return cache.symbols_dir if cache else None


def kept_currency(symbol: str, fetch: Callable[[str], str]) -> str:
    """``fetch(symbol)``'s quote currency, kept in the cache folder: a listing never changes its currency,
    so it is asked for once (#324). An empty answer is not kept."""
    cache = _symbols_dir()
    path = cache / "currencies.json" if cache else None
    hit = _read_json(path).get(symbol) if path else None
    if hit:
        return hit
    found = fetch(symbol)
    if found and path:
        _write_json(path, {**_read_json(path), symbol: found})
    return found


def _read_json(path: Path) -> dict:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def _write_json(path: Path | None, data) -> None:
    if path is None:
        return
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data), encoding="utf-8")
        tmp.replace(path)
    except OSError as exc:
        log.debug("could not write cache %s: %s", path, exc)
