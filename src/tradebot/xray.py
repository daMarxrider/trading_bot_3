# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""ETF X-ray (#421): the companies inside the funds of a portfolio, and what the funds share.

Yahoo lists only a fund's ten largest holdings. Every share here is therefore a minimum, and
:attr:`XRay.seen` says how much of the money could be looked into. A stock held directly counts
towards the same company. Crypto and cash are left out: the shares are of the stocks and funds.
"""

from __future__ import annotations

import json
import logging
import re
import time
from collections.abc import Callable, Iterable
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict, dataclass, field

from tradebot.config import os_cache_dir

log = logging.getLogger(__name__)

CACHE_SECONDS = 7 * 24 * 3600.0  #: funds report their holdings monthly at most

#: words of a company's name that differ between Yahoo's fund lists and its quotes
_LEGAL = {
    "inc",
    "incorporated",
    "corp",
    "corporation",
    "co",
    "company",
    "plc",
    "ltd",
    "limited",
    "llc",
    "lp",
    "se",
    "ag",
    "sa",
    "nv",
    "spa",
    "ab",
    "asa",
    "oyj",
    "kgaa",
    "holding",
    "holdings",
    "group",
    "the",
    "ordinary",
    "ord",
    "common",
    "preferred",
    "registered",
    "shares",
    "share",
    "stock",
    "new",
    "class",
    "adr",
    "ads",
    "sponsored",
    "depositary",
    "receipt",
    "reg",
    "shs",
}


@dataclass
class Fund:
    """A fund's largest holdings as ``(symbol, name, weight)``, weights as fractions."""

    symbol: str
    holdings: list[tuple[str, str, float]] = field(default_factory=list)
    fetched: float = 0.0


@dataclass
class Source:
    symbol: str
    value: float
    fund: bool
    failed: bool = False  #: the fund's holdings could not be asked for


@dataclass
class Company:
    key: str
    name: str
    symbol: str
    parts: dict[str, float] = field(default_factory=dict)  #: source symbol -> money through it

    @property
    def value(self) -> float:
        return sum(self.parts.values())


@dataclass
class XRay:
    sources: list[Source]  #: largest first
    companies: list[Company]  #: largest first
    weights: dict[str, dict[str, float]]  #: fund -> company key -> fraction of the fund

    @property
    def total(self) -> float:
        return sum(s.value for s in self.sources)

    @property
    def funds(self) -> list[Source]:
        return [s for s in self.sources if s.fund]

    @property
    def seen(self) -> float:
        """The fraction of the money that could be followed into a company."""
        return sum(c.value for c in self.companies) / self.total if self.total else 0.0

    def shared(self, a: str, b: str) -> list[tuple[Company, float, float]]:
        """The companies both funds list, with their weight in each, the largest overlap first."""
        wa, wb = self.weights.get(a, {}), self.weights.get(b, {})
        out = [(c, wa[c.key], wb[c.key]) for c in self.companies if c.key in wa and c.key in wb]
        return sorted(out, key=lambda r: -min(r[1], r[2]))

    def overlap(self, a: str, b: str) -> float:
        """What both funds hold in common, as a fraction: the sum of the smaller weights."""
        return sum(min(x, y) for _, x, y in self.shared(a, b))


def company_key(name: str) -> str:
    """The same key for ``Apple Inc``, ``Apple Inc.`` and for both of Alphabet's share classes."""
    text = re.sub(r"\bclass [a-c]\b", " ", name.lower().replace("&", " and "))
    words = re.sub(r"[.,'()/-]", " ", text).split()
    return " ".join(w for w in words if w not in _LEGAL) or " ".join(words)


def short_name(name: str) -> str:
    """``Meta Platforms Inc Class A`` -> ``Meta Platforms``: without the legal form and
    a leading "The"."""
    words = re.sub(r"(?i)\s*\(?\bclass [a-c]\b\)?", "", name).replace(",", "").split()
    while len(words) > 1 and words[-1].lower().strip(".") in _LEGAL | {"and", "&"}:
        words.pop()
    return " ".join(words[1:] if len(words) > 1 and words[0].lower() == "the" else words)


def xray(
    holdings: Iterable, funds: dict[str, Fund | None], name_of: Callable[[str], str] = lambda s: ""
) -> XRay:
    """The X-ray of ``holdings`` (:class:`~tradebot.portfolio.Holding`). ``funds``: the ETFs' own
    holdings by symbol, None where the request failed. ``name_of``: the name of a direct stock."""
    values: dict[str, float] = {}
    is_fund: dict[str, bool] = {}
    for h in holdings:
        if h.asset_class.value != "stock" or not h.value > 0:
            continue
        values[h.symbol] = values.get(h.symbol, 0.0) + h.value  # the same security at two brokers
        is_fund[h.symbol] = is_fund.get(h.symbol, False) or h.kind == "etf"
    companies: dict[str, Company] = {}
    weights: dict[str, dict[str, float]] = {}

    def add(source: str, symbol: str, name: str, money: float) -> str:
        key = company_key(name or symbol)
        c = companies.setdefault(key, Company(key, short_name(name) or symbol, symbol))
        c.parts[source] = c.parts.get(source, 0.0) + money
        return key

    order = sorted(values, key=lambda s: -values[s])
    for sym in sorted(
        order, key=lambda s: not is_fund[s]
    ):  # funds first: their names are the cleaner ones
        if not is_fund[sym]:
            add(sym, sym, name_of(sym), values[sym])
            continue
        fund, own = funds.get(sym), weights.setdefault(sym, {})
        for symbol, name, w in fund.holdings if fund else ():
            key = add(sym, symbol, name, values[sym] * w)
            own[key] = own.get(key, 0.0) + w
    return XRay(
        [Source(s, values[s], is_fund[s], is_fund[s] and funds.get(s) is None) for s in order],
        sorted(companies.values(), key=lambda c: -c.value),
        weights,
    )


# -- the funds' holdings ---------------------------------------------------------------------------


def fetch_holdings(symbol: str) -> list[tuple[str, str, float]]:
    """Yahoo's largest holdings of a fund, empty when it lists none; raises on a failed request."""
    import yfinance as yf
    from yfinance.exceptions import YFDataException

    try:
        top = yf.Ticker(symbol).funds_data.top_holdings
    except YFDataException as exc:
        if "No Fund data" in str(
            exc
        ):  # not a fund to Yahoo, or one without holdings (an ISIN, gold)
            return []
        raise
    if top is None:
        return []
    rows = ((str(s), str(r["Name"]), float(r["Holding Percent"])) for s, r in top.iterrows())
    return [(s, n, w) for s, n, w in rows if 0 < w <= 1]


def _path(symbol: str):
    return os_cache_dir() / "funds" / (re.sub(r"[^A-Za-z0-9._=-]", "_", symbol) + ".json")


def _read(symbol: str) -> Fund | None:
    try:
        d = json.loads(_path(symbol).read_text(encoding="utf-8"))
        return Fund(
            d["symbol"],
            [(str(s), str(n), float(w)) for s, n, w in d["holdings"]],
            float(d["fetched"]),
        )
    except (OSError, ValueError, KeyError, TypeError):
        return None


def load(symbol: str, fetch: Callable[[str], list] | None = None) -> Fund | None:
    """A fund's holdings, kept for a week; an old copy when Yahoo can't be reached, else None."""
    kept = _read(symbol)
    if kept and time.time() - kept.fetched < CACHE_SECONDS:
        return kept
    try:
        fund = Fund(symbol, (fetch or fetch_holdings)(symbol), time.time())
    except Exception as exc:  # noqa: BLE001 - yfinance raises many types; the page names the fund
        log.warning("holdings of %s unavailable: %s", symbol, exc)
        return kept
    try:
        p = _path(symbol)
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(json.dumps(asdict(fund)), encoding="utf-8")
    except OSError as exc:
        log.debug("could not cache the holdings of %s: %s", symbol, exc)
    return fund


def load_many(
    symbols: Iterable[str], fetch: Callable[[str], list] | None = None
) -> dict[str, Fund | None]:
    symbols = list(symbols)
    with ThreadPoolExecutor(4) as pool:
        return dict(zip(symbols, pool.map(lambda s: load(s, fetch), symbols), strict=True))
