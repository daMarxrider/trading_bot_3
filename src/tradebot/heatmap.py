# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What the Heat map page shows (#439): a tile for each company, ETF or coin, with its size and its change.

Companies and ETFs come from Yahoo Finance's screener, asked through yfinance's session (it wants a cookie and a
crumb). What its answers need before they can be compared:

* The sector or the ETF's category is not in the answer, so each is asked for on its own.
* A company is listed on many exchanges. Only each country's main one is asked, London's lines of foreign shares
  (``0Q16.L``) are left out, and of what remains one listing counts: :func:`one_each`. Where a company is at home
  can only be told with every country at hand, so it is kept for a week.
* Prices and values are in the listing's currency, London's prices in pence but its market values in pounds.
* Some companies' market value is missing (TCS, Continental, ...): it is worked out from the shares in their last
  annual accounts, asked for one by one and kept for a week.
* The lists have no change over a week and longer. :func:`add_period` works it out from daily closes, when asked.

Yahoo tells the size and the category of ETFs listed in the US only, so there are no others. Coins come from CoinGecko,
their longer history from Binance or Yahoo; a coin that neither has can't be opened in a chart and is left out.

The last answers and the changes over the periods are kept in the cache folder (``heatmap/``).
"""

from __future__ import annotations

import calendar
import json
import logging
import os
import re
import threading
import time
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import asdict, dataclass, replace
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Callable, Iterable
from urllib.parse import quote as url_quote
from zoneinfo import ZoneInfo

from tradebot import markets, universes
from tradebot.config import os_cache_dir
from tradebot.data.currency import split_subunit
from tradebot.data.market import http_json
from tradebot.markets import _listed, _number
from tradebot.onchain import SAME_PRICE

log = logging.getLogger(__name__)

CACHE_VERSION = 1
KINDS = {"stock": "Stocks", "etf": "ETFs", "coin": "Coins"}


@dataclass(frozen=True)
class Show:
    key: str  #: ``world``, ``index:sp500`` or ``country:us``
    label: str
    group: str = ""  #: "", "Indices" or "Countries"


COUNTRIES = {"us": "USA", "de": "Germany", "gb": "UK", "fr": "France", "jp": "Japan", "cn": "China", "in": "India", "hk": "Hong Kong",
             "ca": "Canada", "ch": "Switzerland", "kr": "South Korea", "tw": "Taiwan", "au": "Australia", "nl": "Netherlands",
             "br": "Brazil", "sa": "Saudi Arabia", "se": "Sweden", "dk": "Denmark", "es": "Spain", "it": "Italy", "sg": "Singapore",
             "no": "Norway", "be": "Belgium", "fi": "Finland", "mx": "Mexico"}
#: Yahoo's codes of each country's main exchange. BTS is Cboe's own, where only Cboe itself is listed
EXCHANGES = {"us": ("NMS", "NYQ", "BTS"), "de": ("GER",), "gb": ("LSE",), "fr": ("PAR",), "jp": ("JPX",), "cn": ("SHH", "SHZ"),
             "in": ("NSI",), "hk": ("HKG",), "ca": ("TOR",), "ch": ("EBS",), "kr": ("KSC", "KOE"), "tw": ("TAI", "TWO"), "au": ("ASX",),
             "nl": ("AMS",), "br": ("SAO",), "sa": ("SAU",), "se": ("STO",), "dk": ("CPH",), "es": ("MCE",), "it": ("MIL",),
             "sg": ("SES",), "no": ("OSL",), "be": ("BRU",), "fi": ("HEL",), "mx": ("MEX",)}
CURRENCIES = ("AUD", "BRL", "CAD", "CHF", "CNY", "DKK", "EUR", "GBP", "HKD", "INR", "JPY", "KRW", "MXN", "NOK", "SAR", "SEK", "SGD", "TWD")
INDEX_COUNTRY = {"sp500": "us", "nasdaq100": "us", "dow30": "us", "dax40": "de", "ftse100": "gb"}
SHOWS: tuple[Show, ...] = (
    Show("world", "Whole world"),
    *(Show(f"index:{k}", universes.INDICES[k].title, "Indices") for k in INDEX_COUNTRY),
    *(Show(f"country:{k}", label, "Countries") for k, label in COUNTRIES.items()),
)
SECTORS = {"technology": "Technology", "financial_services": "Finance", "industrials": "Industry", "communication_services": "Media",
           "consumer_cyclical": "Consumer", "healthcare": "Health", "energy": "Energy", "consumer_defensive": "Staples",
           "basic_materials": "Materials", "utilities": "Utilities", "realestate": "Real estate"}
ETF_KINDS = {"stocks": "Stocks", "bonds": "Bonds", "commodities": "Commodities", "property": "Property", "mixed": "Mixed", "crypto": "Crypto"}
#: by CoinGecko's name; the first that lists a coin counts
COIN_CATEGORIES = {"meme-token": "Memes", "layer-1": "Own blockchain", "decentralized-finance-defi": "Finance (DeFi)"}
SIZES = {"cap": "Market value", "volume": "Volume, 1 day", "money": "Money traded, 1 day", "same": "All the same"}
COLOURS = {"1d": "Change, 1 day", "1w": "1 week", "1m": "1 month", "3m": "3 months", "6m": "6 months", "ytd": "This year", "1y": "1 year",
           "pre": "Before the open", "post": "After the close", "rvol": "Volume against usual", "gap": "Gap at the open"}
#: those :func:`load` leaves out of a tile's figures (but for some of the coins') and :func:`add_period` fills
PERIODS: tuple[str, ...] = ("1w", "1m", "3m", "6m", "ytd", "1y")

#: Yahoo's names of the sectors
_SECTOR_NAMES = {k: k.replace("_", " ").title() for k in SECTORS} | {"realestate": "Real Estate"}
#: Morningstar's categories as Yahoo's screener knows them (December 2026)
ETF_CATEGORIES = {
    "stocks": ("Large Blend", "Large Growth", "Large Value", "Mid-Cap Blend", "Mid-Cap Growth", "Mid-Cap Value", "Small Blend", "Small Growth",
               "Small Value", "Foreign Large Blend", "Foreign Large Growth", "Foreign Large Value", "Foreign Small/Mid Blend",
               "Foreign Small/Mid Growth", "Foreign Small/Mid Value", "Global Large-Stock Blend", "Global Large-Stock Growth",
               "Global Large-Stock Value", "Global Small/Mid Stock", "Diversified Emerging Markets", "Europe Stock", "Japan Stock",
               "India Equity", "Focused Region", "Technology", "Financial", "Health", "Industrials", "Communications", "Consumer Cyclical",
               "Consumer Defensive", "Utilities", "Equity Energy", "Energy Limited Partnership", "Equity Precious Metals", "Natural Resources",
               "Infrastructure", "Miscellaneous Sector", "Equity Digital Assets", "Derivative Income", "Defined Outcome", "Equity Hedged",
               "Long-Short Equity", "Equity Market Neutral"),
    "bonds": ("Bank Loan", "Convertibles", "Corporate Bond", "Emerging Markets Bond", "Emerging-Markets Local-Currency Bond", "Global Bond",
              "Global Bond-USD Hedged", "Government Mortgage-Backed Bond", "High Yield Bond", "High Yield Muni", "Inflation-Protected Bond",
              "Intermediate Core Bond", "Intermediate Core-Plus Bond", "Intermediate Government", "Long Government", "Long-Term Bond",
              "Miscellaneous Fixed Income", "Money Market-Taxable", "Multisector Bond", "Muni California Intermediate", "Muni California Long",
              "Muni Massachusetts", "Muni Minnesota", "Muni National Intermediate", "Muni National Long", "Muni National Short", "Muni New Jersey",
              "Muni New York Intermediate", "Muni New York Long", "Muni Ohio", "Muni Pennsylvania", "Muni Single State Short", "Muni Target Maturity",
              "Nontraditional Bond", "Preferred Stock", "Prime Money Market", "Securitized Bond - Diversified", "Securitized Bond - Focused",
              "Short Government", "Short-Term Bond", "Short-Term Inflation-Protected Bond", "Target Maturity", "Ultrashort Bond"),
    "commodities": ("Commodities Broad Basket", "Commodities Focused"),
    "property": ("Real Estate", "Global Real Estate"),
    "mixed": ("Aggressive Allocation", "Moderately Aggressive Allocation", "Moderate Allocation", "Moderately Conservative Allocation",
              "Conservative Allocation", "Global Moderately Aggressive Allocation", "Global Moderate Allocation",
              "Global Moderately Conservative Allocation", "Global Conservative Allocation", "Tactical Allocation", "Target-Date 2030",
              "Target-Date 2035", "Target-Date 2040", "Target-Date 2045", "Target-Date 2050", "Target-Date 2055", "Target-Date Retirement",
              "Multistrategy", "Event Driven", "Systematic Trend", "Macro Trading", "Relative Value Arbitrage"),
    "crypto": ("Digital Assets",),
}
#: daily bets with borrowed money or against a price: never shown
ETF_BETS = ("Trading--Leveraged Equity", "Trading--Inverse Equity", "Trading--Leveraged Commodities", "Trading--Inverse Commodities",
            "Trading--Leveraged Debt", "Trading--Inverse Debt", "Trading--Miscellaneous")
ETF_EXCHANGES = ("PCX", "NMS", "NGM", "BTS", "NYQ")

SCREENER_URL = "https://query1.finance.yahoo.com/v1/finance/screener"
SHARES_URL = "https://query2.finance.yahoo.com/ws/fundamentals-timeseries/v1/finance/timeseries/"
SHARES = "annualOrdinarySharesNumber"
CLOSES_URL = "https://query1.finance.yahoo.com/v7/finance/spark?symbols={}&range=1y&interval=1d"
COINS_URL = "https://api.coingecko.com/api/v3/coins/markets?vs_currency=usd&order=market_cap_desc&per_page=250&page=1"
COIN_CLOSES_URL = "https://api.binance.com/api/v3/klines?symbol={}&interval=1d&limit=370"
#: CoinGecko's lists of what is not a coin of its own; wrapped and staked ones are not in its ranking to begin with
NOT_COINS = ("stablecoins", "tokenized-products")

TIMEOUT = 8.0  #: an answer takes 0.3 to 0.8 s, but now and then one never comes
WORKERS = 8
PAGE = 250  #: the most Yahoo's screener answers
WORLD_PAGE = 100  #: enough for the largest of the world once it is known where companies are at home
PER_SECTOR = 55  #: companies of the whole world in each sector: about 600
MOST = 600  #: tiles of a country
PER_ETF_KIND = 100
COINS = 100
HOME_SHARE = 0.05  #: a listing outside the US with this share of the busiest one's trading is where a company is at home
UNTRADED = 1e-6  #: a listing with less than this share of the company's value traded a day only stands for a foreign one
WORTH_ASKING = 2e6  #: dollars traded on a usual day from which a missing market value is looked up
WEEK = 7 * 24 * 3600
STOPPED = 10 * 24 * 3600  #: a share without a price for this long is no longer traded
SHARED_FOR = 600  #: seconds the Start page takes the kept map of the world for new
STEP = 0.4  #: seconds between two calls of ``progress``

#: known by another name than the exchange's, where the ticker is only a number
LABELS = {"2222.SR": "Aramco", "2330.TW": "TSMC", "005930.KS": "Samsung", "000660.KS": "SK hynix", "601398.SS": "ICBC", "601939.SS": "CCB",
          "0939.HK": "CCB", "1398.HK": "ICBC", "0700.HK": "Tencent", "601857.SS": "PetroChina", "600941.SS": "China Mobile", "0941.HK": "China Mobile",
          "601988.SS": "Bank of China", "3988.HK": "Bank of China", "601288.SS": "AgBank", "1288.HK": "AgBank", "7203.T": "Toyota",
          "8306.T": "MUFG", "9988.HK": "Alibaba", "2454.TW": "MediaTek", "2317.TW": "Foxconn", "6758.T": "Sony", "9984.T": "SoftBank",
          "6501.T": "Hitachi", "300750.SZ": "CATL", "600519.SS": "Moutai"}
_LEGAL = {"the", "co", "company", "corp", "corporation", "inc", "ltd", "limited", "plc", "holding", "holdings", "group", "and", "kk", "co.,ltd", "(publ)", "s.a"}


@dataclass(frozen=True)
class Tile:
    symbol: str  #: what the chart, the Company page and the Scanner open
    name: str
    label: str  #: short text for the tile
    group: str  #: sector key, kind of ETF or coin category; "" when unknown
    country: str  #: "" for coins
    cap: float | None  #: dollars; for an ETF the fund's size
    volume: float | None
    money: float | None  #: dollars traded on the day
    figures: dict[str, float | None]  #: key of :data:`COLOURS` -> share (0.012 = +1.2 %); ``rvol`` is a multiple


@dataclass(frozen=True)
class HeatMap:
    tiles: tuple[Tile, ...]  #: largest first
    stamp: float
    note: str = ""  #: what is missing or old, "" if nothing
    caption: str = ""  #: which part of all there is this is


@dataclass(frozen=True)
class Sector:
    key: str
    label: str
    cap: float
    change: float | None  #: on the day, each company weighted by its market value


Progress = Callable[[HeatMap], None]


def colours(kind: str) -> dict[str, str]:
    """Those of :data:`COLOURS` that have a source for ``kind``: coins never close, and their usual volume isn't known."""
    return {k: v for k, v in COLOURS.items() if kind != "coin" or k not in ("pre", "post", "rvol", "gap")}


def groups(kind: str) -> dict[str, str]:
    """What the second picker narrows ``kind`` to, and what its tiles are grouped by."""
    return {"stock": SECTORS, "etf": ETF_KINDS, "coin": COIN_CATEGORIES}[kind]


def _check(kind: str, show: str, sector: str) -> None:
    if kind not in KINDS or sector and sector not in groups(kind) or show not in ({s.key for s in SHOWS} if kind == "stock" else {"world"}):
        raise ValueError(f"no heat map of {kind!r}, {show!r}, {sector!r}")


# -- keeping --------------------------------------------------------------------------------------
_locks: dict[tuple, threading.Lock] = defaultdict(threading.Lock)  #: one for each file that is being made


def _folder(cache_dir: Path | None) -> Path:
    return (cache_dir or os_cache_dir()) / "heatmap"


def _file(kind: str, show: str, sector: str) -> str:
    return "_".join(filter(None, (kind, show.replace(":", "-"), sector))) + ".json"


def _read(cache_dir: Path | None, name: str) -> dict:
    """A kept file, {} when there is none this version can read."""
    path = _folder(cache_dir) / name
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if data["version"] == CACHE_VERSION else {}
    except FileNotFoundError:
        return {}
    except (OSError, ValueError, KeyError, TypeError) as exc:
        log.warning("ignoring %s: %s", path, exc)
        return {}


def _write(cache_dir: Path | None, name: str, **data) -> None:
    path = _folder(cache_dir) / name
    tmp = path.with_suffix(f".{threading.get_ident()}.tmp")
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp.write_text(json.dumps({"version": CACHE_VERSION, **data}), encoding="utf-8")
        os.replace(tmp, path)
    except OSError as exc:
        log.warning("could not keep %s: %s", path, exc)


def _kept(cache_dir: Path | None, name: str, sector: str = "") -> HeatMap | None:
    data = _read(cache_dir, name)
    try:
        tiles = tuple(Tile(**t) for t in data["tiles"] if not sector or t["group"] == sector) if data else ()
        return HeatMap(tiles, float(data["stamp"]), data["note"], data["caption"]) if tiles else None
    except (KeyError, TypeError, ValueError) as exc:
        log.warning("ignoring the kept heat map %s: %s", name, exc)
        return None


def kept(kind: str, show: str = "world", sector: str = "", cache_dir: Path | None = None) -> HeatMap | None:
    """The last answer from disk, without the network. A sector that was never asked for is taken out of the kept map
    of all sectors. None when there is neither."""
    _check(kind, show, sector)
    own = _kept(cache_dir, _file(kind, show, sector))
    return own or (_kept(cache_dir, _file(kind, show, ""), sector) if sector else None)


# -- asking ---------------------------------------------------------------------------------------
def _post(body: dict) -> dict:
    """One request to Yahoo's screener. The seam tests replace."""
    from tradebot.data.providers import quiet_yfinance

    quiet_yfinance()
    from yfinance.data import YfData

    answer = YfData().post(SCREENER_URL, data=json.dumps(body), timeout=TIMEOUT,
                           params={"corsDomain": "finance.yahoo.com", "formatted": "false", "lang": "en-US", "region": "US"})
    answer.raise_for_status()
    return answer.json()


def _ask_shares(symbol: str) -> float | None:
    """How many shares the company's last annual accounts tell of. The other seam."""
    from yfinance.data import YfData

    now = int(time.time())
    answer = YfData().get(SHARES_URL + url_quote(symbol), timeout=TIMEOUT,
                          params={"symbol": symbol, "type": SHARES, "period1": now - 900 * 86400, "period2": now})
    answer.raise_for_status()
    told = [v["reportedValue"]["raw"] for part in answer.json()["timeseries"]["result"] for v in part.get(SHARES) or [] if v]
    return _number(told[-1]) if told else None


def _twice(ask: Callable):
    """What ``ask`` returns, asked once more when it fails."""
    try:
        return ask()
    except Exception as exc:  # a timeout, mostly
        log.info("heat map: %s; asking again", exc)
        return ask()


def _any(field: str, values: Iterable[str]) -> dict:
    terms = [{"operator": "eq", "operands": [field, v]} for v in values]
    return terms[0] if len(terms) == 1 else {"operator": "or", "operands": terms}


def screen(kind: str, terms: list[dict], size: int = PAGE) -> list[dict]:
    """The ``size`` largest of ``kind`` (EQUITY or ETF) that fit all ``terms``."""
    body = {"offset": 0, "size": size, "sortField": "fundnetassets" if kind == "ETF" else "intradaymarketcap", "sortType": "DESC",
            "quoteType": kind, "query": {"operator": "and", "operands": terms}, "userId": "", "userIdType": "guid"}
    return _twice(lambda: _post(body)["finance"]["result"][0]["quotes"])


def _all(jobs: dict, step: Callable[[dict, dict], None] | None = None) -> tuple[dict, dict]:
    """``{key: work}`` -> the results and the errors by key, the first jobs first. ``step`` gets those so far, at most
    every :data:`STEP` seconds. Raises when every job failed."""
    found, failed, last = {}, {}, 0.0
    with ThreadPoolExecutor(WORKERS) as pool:
        futures = {pool.submit(work): key for key, work in jobs.items()}
        for f in as_completed(futures):
            try:
                found[futures[f]] = f.result()
            except Exception as exc:  # any network or JSON error: the others still count
                log.warning("heat map, %s: %s", futures[f], exc)
                failed[futures[f]] = exc
            if step and found and time.monotonic() - last >= STEP and len(found) + len(failed) < len(jobs):
                step(found, failed)
                last = time.monotonic()
    if jobs and not found:
        raise next(iter(failed.values()))
    return found, failed


# -- one listing ----------------------------------------------------------------------------------
def _share(v) -> float | None:
    v = _number(v)
    return None if v is None else v / 100


def _over(a, b) -> float | None:
    a, b = _number(a), _number(b)
    return a / b if a is not None and b else None


def _label(symbol: str, name: str, country: str) -> str:
    """The ticker, or a short name where the ticker says nothing: ``6857.T`` -> ``Advantest``."""
    if symbol in LABELS:
        return LABELS[symbol]
    ticker = symbol if country == "us" else symbol.rsplit(".", 1)[0]
    if not ticker[:1].isdigit():
        return ticker
    words = [w for w in (w.strip(",.()") for w in name.split()) if w and w.lower() not in _LEGAL]
    return " ".join(words[:3 if words[1:2] in (["of"], ["&"]) else 2]).removesuffix(" &") or ticker


def _tile(row: dict, group: str, country: str, rates: dict[str, float]) -> Tile | None:
    """A row of the screener in dollars; None without a value or a known currency. Market values are in the currency
    itself where prices are in its hundredth."""
    currency, factor = split_subunit(str(row.get("currency") or ""))
    rate = rates.get(currency)
    cap = _number(row.get("netAssets") if row.get("quoteType") == "ETF" else row.get("marketCap"))
    if not rate or not cap or cap <= 0 or not row.get("symbol"):
        return None
    price, volume = _number(row.get("regularMarketPrice")), _number(row.get("regularMarketVolume")) or None  # 0: not told
    opened = _over(row.get("regularMarketOpen"), row.get("regularMarketPreviousClose"))
    name = " ".join(str(row.get("displayName") or row.get("longName") or row.get("shortName") or row["symbol"]).split())
    return Tile(row["symbol"], name, _label(row["symbol"], name, country), group, country, cap * rate, volume,
                price * factor * rate * volume if price is not None and volume is not None else None,
                {"1d": _share(row.get("regularMarketChangePercent")), "pre": _share(row.get("preMarketChangePercent")),
                 "post": _share(row.get("postMarketChangePercent")), "rvol": _over(volume, row.get("averageDailyVolume3Month")),
                 "gap": opened - 1 if opened else None})


def _dollars(cache_dir: Path | None) -> tuple[dict[str, float], str]:
    """What a unit of each of :data:`CURRENCIES` is worth in dollars, and a note when one isn't today's or unknown."""
    before = _read(cache_dir, "rates.json").get("rates", {})
    try:  # EUR=X is euros for a dollar: more digits than dollars for a won
        new = {q.name: 1 / q.price for q in _twice(lambda: markets.fetch_quotes({f"{c}=X": c for c in CURRENCIES})).values()}
    except Exception as exc:  # the US is still there, and every currency that was kept
        log.warning("heat map, exchange rates: %s", exc)
        new = {}
    rates = {**before, **new, "USD": 1.0}
    if new:
        _write(cache_dir, "rates.json", rates=rates)
    old, unknown = [c for c in CURRENCIES if c not in new and c in before], [c for c in CURRENCIES if c not in rates]
    return rates, " ".join(filter(None, (f"Values in {_listed(old)} use an older exchange rate." if old else "",
                                         f"Shares in {_listed(unknown)} are missing: no exchange rate." if unknown else "")))


# -- companies ------------------------------------------------------------------------------------
@dataclass(frozen=True)
class _Listing:
    tile: Tile
    company: str  #: the same for every listing of a company
    board: str  #: Yahoo's id of it, nearly always the same for them all
    trading: float  #: dollars traded on a usual day


def _usual(row: dict, rates: dict[str, float]) -> float:
    """Dollars traded on a usual day."""
    currency, factor = split_subunit(str(row.get("currency") or ""))
    volume = _number(row.get("averageDailyVolume3Month")) or _number(row.get("regularMarketVolume")) or 0
    return volume * (_number(row.get("regularMarketPrice")) or 0) * factor * rates.get(currency, 0)


def _foreign_line(row: dict) -> bool:
    return bool(re.fullmatch(r"0\w{3}\.L", row.get("symbol") or ""))


def _shares(found: dict[tuple[str, str], list[dict]], rates: dict[str, float], known: dict[str, float | None],
            cache_dir: Path | None) -> dict[str, float | None]:
    """The number of shares of the companies whose market value is missing: ``known`` and those it lacks, asked for now.
    Not for preferred shares (in the US all such rows are) and depositary receipts: theirs is another number."""
    asked = [r["symbol"] for (country, _), rows in found.items() if country != "us" for r in rows
             if not _number(r.get("marketCap")) and r.get("longName") and not _foreign_line(r) and r["symbol"] not in known
             and not re.search(r"\b[A-Z]?DRS?\b", str(r.get("shortName")))
             and _usual(r, rates) >= WORTH_ASKING]
    try:
        new, _ = _all({s: lambda s=s: _twice(lambda: _ask_shares(s)) for s in asked})
    except Exception as exc:
        log.warning("heat map, numbers of shares: %s", exc)
        return known
    if new:
        _write(cache_dir, "shares.json", stamp=time.time(), shares=known | new)
    return known | new


def _listings(found: dict[tuple[str, str], list[dict]], rates: dict[str, float], shares: dict[str, float | None]) -> list[_Listing]:
    """The rows of every ``(country, sector)`` without foreign lines and shares that are no longer traded."""
    newest = max((_number(r.get("regularMarketTime")) or 0 for rows in found.values() for r in rows), default=0)
    out, by_board, by_name = [], {}, {}
    for (country, sector), rows in sorted(found.items()):
        for r in rows:
            if _foreign_line(r) or (_number(r.get("regularMarketTime")) or 0) < newest - STOPPED:
                continue
            if not _number(r.get("marketCap")) and shares.get(r["symbol"]):
                r = {**r, "marketCap": shares[r["symbol"]] * (_number(r.get("regularMarketPrice")) or 0) * split_subunit(r["currency"])[1]}
            tile = _tile(r, sector, country, rates)
            if tile:
                name = str(r.get("longName") or tile.name).lower()
                board = r.get("messageBoardId") or name
                company = by_board.get(board) or by_name.get(name) or board
                out.append(_Listing(tile, by_board.setdefault(board, by_name.setdefault(name, company)), board, _usual(r, rates)))
    return out


def one_each(listings: list[_Listing], homes: dict[str, str]) -> tuple[list[Tile], dict[str, str]]:
    """Each company once, with the share class that is traded most, and where those listed in several countries are at
    home: as in ``homes``, else outside the US when at least :data:`HOME_SHARE` of the busiest listing's trading
    happens there, else where it is traded most."""
    by_company, tiles, found = defaultdict(list), [], {}
    for x in listings:
        by_company[x.company].append(x)
    for its in by_company.values():
        its.sort(key=lambda x: -x.trading)
        best, home = its[0], next((homes[x.board] for x in its if x.board in homes), None)
        if home:
            best = next((x for x in its if x.tile.country == home), None)
        else:
            abroad = next((x for x in its if x.tile.country != "us"), None)
            if abroad and abroad.trading >= HOME_SHARE * best.trading:
                best = abroad
            if len({x.tile.country for x in its}) > 1:
                found |= {x.board: best.tile.country for x in its}
        if best and best.trading >= UNTRADED * best.tile.cap:
            tiles.append(best.tile)
    return sorted(tiles, key=lambda t: -t.cap), found


def _load_stocks(show: str, sector: str, cache_dir: Path | None, progress: Progress | None) -> HeatMap:
    what, _, key = show.partition(":")
    known = _read(cache_dir, "homes.json")
    homes = known["homes"] if time.time() - known.get("stamp", 0) < WEEK else {}
    wanted = [INDEX_COUNTRY[key]] if what == "index" else [key] if what == "country" else list(COUNTRIES)
    learn = not homes and what != "index" and not (what == "world" and sector)  # every country, to tell who is at home where
    pairs = [(c, s) for s in (SECTORS if learn or not sector else [sector]) for c in (COUNTRIES if learn else wanted)]
    size = WORLD_PAGE if what == "world" and homes and not sector else PAGE
    rates, note = _dollars(cache_dir)
    members, source = universes.index_members(key, (cache_dir or os_cache_dir()) / "symbols") if what == "index" else ([], "")
    counted = _read(cache_dir, "shares.json")
    shares = counted["shares"] if time.time() - counted.get("stamp", 0) < WEEK else {}
    caption = ""

    def pick(found: dict) -> tuple[list[Tile], dict[str, str]]:
        nonlocal caption
        listings = _listings(found, rates, shares)
        if what == "index":
            return one_each([x for x in listings if x.tile.symbol in members], {})
        tiles, learnt = one_each(listings, homes)
        tiles = [t for t in tiles if t.country in wanted and (not sector or t.group == sector)]
        if what == "world" and not sector:
            caption = f"The {PER_SECTOR} largest companies of each sector, from {len(COUNTRIES)} countries"
            return sorted((t for s in SECTORS for t in [t for t in tiles if t.group == s][:PER_SECTOR]), key=lambda t: -t.cap), learnt
        most = PAGE if what == "world" else MOST
        caption = f"The {most} largest companies" if len(tiles) > most else ""
        return tiles[:most], learnt

    shown = 0

    def step(found: dict, failed: dict) -> None:
        nonlocal shown
        ready = [s for s in SECTORS if all(p in found or p in failed for p in pairs if p[1] == s) and any(p[1] == s for p in found)]
        if len(ready) > shown:
            shown = len(ready)
            tiles, _ = pick({p: rows for p, rows in found.items() if p[1] in ready})
            if tiles:
                progress(HeatMap(tuple(tiles), time.time(), note, caption))

    found, failed = _all({(c, s): lambda c=c, s=s: screen("EQUITY", [_any("region", [c]), _any("exchange", EXCHANGES[c]),
                                                                     _any("sector", [_SECTOR_NAMES[s]])], size) for c, s in pairs},
                         step if progress else None)
    shares = _shares(found, rates, shares, cache_dir)
    tiles, learnt = pick(found)
    if learn and len(failed) <= len(pairs) // 20:
        _write(cache_dir, "homes.json", stamp=time.time(), homes=learnt)
    notes = [note]
    if source == "bundled":
        notes.append(f"The list of members can't be loaded: only {len(members)} of the largest are shown.")
    elif source == "stale":
        notes.append("The list of members can't be loaded: an older one is used.")
    missing = [p for p in pairs if p in failed and p[0] in wanted and (not sector or p[1] == sector)]
    if missing:
        before, have = kept("stock", show, sector, cache_dir), {t.symbol for t in tiles}
        old = [t for t in before.tiles if (t.country, t.group) in missing and t.symbol not in have] if before else []
        tiles = sorted(tiles + old, key=lambda t: -t.cap)
        notes.append(f"Yahoo Finance did not answer for {_listed([f'{SECTORS[s]} in {COUNTRIES[c]}' for c, s in missing])}"
                     f"{': those figures are older' if old else ''}.")
    elif members and not sector:
        valued = {x.tile.symbol for x in _listings(found, rates, shares)}
        gone = [m for m in members if m not in valued]
        if gone:
            notes.append(f"Without figures: {_listed(gone)}.")
    if not tiles:
        raise ValueError("Yahoo Finance sent no companies")
    return HeatMap(tuple(tiles), time.time(), " ".join(filter(None, notes)), caption)


# -- ETFs -----------------------------------------------------------------------------------------
def _load_etfs(kind: str, cache_dir: Path | None, progress: Progress | None) -> HeatMap:
    """The largest funds of each kind. One of the largest of all that no category lists has the group ""."""
    base = [_any("region", ["us"]), _any("exchange", ETF_EXCHANGES)]
    wanted = [kind] if kind else list(ETF_KINDS)
    caption = f"The largest ETFs listed in the US{'' if kind else f', up to {PER_ETF_KIND} of each kind'}, without leveraged and inverse ones"
    jobs = {k: lambda k=k: screen("ETF", [*base, _any("categoryname", ETF_CATEGORIES[k])]) for k in wanted}
    if not kind:
        jobs |= {"": lambda: screen("ETF", base), "bets": lambda: screen("ETF", [*base, _any("categoryname", ETF_BETS)])}

    def pick(rows: list[dict], group: str) -> list[Tile]:
        return [t for t in (_tile({**r, "quoteType": "ETF"}, group, "us", {"USD": 1.0}) for r in rows) if t][:PAGE if kind else PER_ETF_KIND]

    def whole(tiles: Iterable[Tile], note: str = "") -> HeatMap:
        return HeatMap(tuple(sorted({t.symbol: t for t in tiles}.values(), key=lambda t: -t.cap)), time.time(), note, caption)

    def step(found: dict, _) -> None:
        tiles = [t for k in wanted if k in found for t in pick(found[k], k)]
        if tiles:
            progress(whole(tiles))

    found, failed = _all(jobs, step if progress else None)
    tiles = [t for k in wanted if k in found for t in pick(found[k], k)]
    lost = [k for k in wanted if k in failed]
    before = kept("etf", "world", kind, cache_dir) if lost else None
    old = [t for t in before.tiles if t.group in lost] if before else []
    if not failed:  # with a list missing, its funds would look as if they had no kind
        known = {r["symbol"] for k, rows in found.items() if k for r in rows}
        tiles += pick([r for r in found.get("", []) if r["symbol"] not in known], "")
    if not tiles and not old:
        raise ValueError("Yahoo Finance sent no ETFs")
    return whole(old + tiles, f"Yahoo Finance did not answer for {_listed([ETF_KINDS[k] for k in lost])}"
                              f"{': those figures are older' if old else ''}." if lost else "")


# -- coins ----------------------------------------------------------------------------------------
def _coin_lists(cache_dir: Path | None) -> tuple[dict[str, set[str]], list[str]]:
    """CoinGecko's members of :data:`NOT_COINS` and :data:`COIN_CATEGORIES`, each kept for a week, and those that are
    missing. It allows a few requests a minute, so after a refusal the rest waits for the next time."""
    data = _read(cache_dir, "coin_lists.json").get("lists", {})
    changed = False
    for key in (*NOT_COINS, *COIN_CATEGORIES):
        if time.time() - data.get(key, {}).get("stamp", 0) < WEEK:
            continue
        try:
            data[key] = {"stamp": time.time(), "ids": [r["id"] for r in http_json(f"{COINS_URL}&category={key}")]}
            changed = True
        except Exception as exc:
            log.warning("heat map, CoinGecko's %s: %s", key, exc)
            break
    if changed:
        _write(cache_dir, "coin_lists.json", lists=data)
    return {k: set(v["ids"]) for k, v in data.items()}, [k for k in (*NOT_COINS, *COIN_CATEGORIES) if k not in data]


def _same(a: float | None, b: float | None) -> bool:
    return bool(a and b) and abs(a / b - 1) <= SAME_PRICE


def _load_coins(category: str, cache_dir: Path | None) -> HeatMap:
    rows = _twice(lambda: http_json(f"{COINS_URL}&price_change_percentage=24h,7d,30d,1y"))
    lists, missing = _coin_lists(cache_dir)
    left_out = set().union(*(lists.get(k, ()) for k in NOT_COINS))
    notes = []
    if any(k in missing for k in NOT_COINS):
        notes.append("CoinGecko's lists of stablecoins and tokenised funds are missing: some may be shown.")
    if any(k in missing for k in COIN_CATEGORIES):
        notes.append("Some coins have no kind yet: CoinGecko answers only a few questions a minute.")
    coins: dict[str, dict] = {}
    for r in rows:
        ticker = str(r.get("symbol") or "").upper()
        if r["id"] not in left_out and ticker not in universes.STABLECOINS and ticker.isascii() and ticker.isalnum() and _number(r.get("market_cap")):
            coins.setdefault(ticker, r)  # the largest of those that share a ticker
    price = {t: _number(r.get("current_price")) for t, r in coins.items()}
    try:
        traded = {r["symbol"]: float(r["lastPrice"]) for r in _twice(lambda: http_json(markets.COINS_URL))}
    except Exception as exc:
        log.warning("heat map, Binance: %s", exc)
        traded = {}
        notes.append("Binance did not answer: some coins are missing.")
    symbols = {t: f"{t}/USDT" for t in coins if _same(traded.get(f"{t}USDT"), price[t])}
    others = {f"{t}-USD": t for t in coins if t not in symbols}
    try:
        symbols |= {others[s]: s for s, q in markets.fetch_quotes(others).items() if s in others and _same(q.price, price[others[s]])}
    except Exception as exc:
        log.warning("heat map, coins on Yahoo: %s", exc)
        notes.append("Yahoo Finance did not answer: coins that Binance doesn't trade are missing.")
    log.info("heat map: no chart for the coins %s", " ".join(t for t in coins if t not in symbols))
    tiles = []
    for t, r in coins.items():
        if t in symbols:
            money = _number(r.get("total_volume"))
            tiles.append(Tile(symbols[t], str(r.get("name") or t), t, next((k for k in COIN_CATEGORIES if r["id"] in lists.get(k, ())), ""), "",
                              _number(r["market_cap"]), _over(money, price[t]), money,
                              {p: _share(r.get(f"price_change_percentage_{k}_in_currency")) for p, k in (("1d", "24h"), ("1w", "7d"), ("1m", "30d"), ("1y", "1y"))}))
    tiles = [t for t in sorted(tiles, key=lambda t: -t.cap)[:COINS] if not category or t.group == category]
    if not tiles:
        raise ValueError("No coins of this kind could be loaded")
    return HeatMap(tuple(tiles), time.time(), " ".join(notes),
                   f"{'Among the' if category else 'The'} {COINS} largest coins with a chart, without stablecoins and tokenised shares, funds or metals")


# -- changes over a week and longer ---------------------------------------------------------------
def _months_before(day: date, months: int) -> date:
    y, m = divmod(day.year * 12 + day.month - 1 - months, 12)
    return date(y, m + 1, min(day.day, calendar.monthrange(y, m + 1)[1]))


def period_changes(closes: list[tuple[date, float]], price: float | None, before: float | None = None) -> dict[str, float | None]:
    """The change to ``price`` since the last close on or before the day a week, a month, ... ago. ``closes`` are oldest
    first; ``before`` is the close just before the first of them. None where the history doesn't go back that far."""
    if not closes or not price:
        return dict.fromkeys(PERIODS)
    day = closes[-1][0]
    since = {"1w": day - timedelta(days=7), "ytd": date(day.year - 1, 12, 31),
             **{p: _months_before(day, m) for p, m in (("1m", 1), ("3m", 3), ("6m", 6), ("1y", 12))}}
    out: dict[str, float | None] = {}
    for p in PERIODS:
        base = next((c for d, c in reversed(closes) if d <= since[p]), None)
        if base is None and closes[0][0] <= since[p] + timedelta(days=7):  # a year ago was a day without trading
            base = before
        out[p] = price / base - 1 if base else None
    return out


def _yahoo_changes(symbols: list[str]) -> dict[str, dict]:
    answer = _twice(lambda: http_json(CLOSES_URL.format(url_quote(",".join(symbols))), TIMEOUT))
    out = {}
    for r in answer["spark"]["result"]:
        try:
            series = r["response"][0]
            meta, zone = series["meta"], ZoneInfo(series["meta"].get("exchangeTimezoneName") or "UTC")
            price, stamps, known = _number(meta.get("regularMarketPrice")), series["timestamp"], series["indicators"]["quote"][0]["close"]
            closes = [(datetime.fromtimestamp(t, zone).date(), float(c)) for t, c in zip(stamps, [*known[:-1], price]) if _number(c)]  # a running day has no close yet
            out[r["symbol"]] = period_changes(closes, price, _number(meta.get("chartPreviousClose")))
        except (KeyError, IndexError, TypeError, ValueError, OSError) as exc:  # a symbol without a history
            log.info("heat map: no history of %s: %r", r.get("symbol"), exc)
    return out


def _binance_changes(symbol: str) -> dict[str, dict]:
    rows = _twice(lambda: http_json(COIN_CLOSES_URL.format(symbol.replace("/", "")), TIMEOUT))
    closes = [(datetime.fromtimestamp(r[0] / 1000, timezone.utc).date(), float(r[4])) for r in rows]
    return {symbol: period_changes(closes, closes[-1][1] if closes else None)}


def add_period(heat: HeatMap, period: str, cache_dir: Path | None = None, progress: Progress | None = None) -> HeatMap:
    """``heat`` with the change over ``period`` in every tile's figures, None where there is none. All of
    :data:`PERIODS` come from the same closes and are kept for the day, so another one is there at once. Raises when
    nothing could be loaded."""
    if period not in COLOURS:
        raise ValueError(f"unknown period {period!r}")
    if period not in PERIODS or all(period in t.figures for t in heat.tiles):
        return heat

    def filled(changes: dict[str, dict], note: str = "") -> HeatMap:
        tiles = tuple(t if period in t.figures else replace(t, figures={**t.figures, period: changes.get(t.symbol, {}).get(period)}) for t in heat.tiles)
        return replace(heat, tiles=tiles, note=heat.note if note in heat.note else f"{heat.note} {note}".strip())

    with _locks[_folder(cache_dir), "periods"]:  # who waited here finds what the other has loaded
        data, today = _read(cache_dir, "periods.json"), str(datetime.fromtimestamp(time.time(), timezone.utc).date())
        known = data["changes"] if data.get("day") == today else {}
        wanted = [t.symbol for t in heat.tiles if period not in t.figures and t.symbol not in known]
        on_yahoo, pairs = [s for s in wanted if "/" not in s], [s for s in wanted if "/" in s]
        jobs = {f"history {i}": lambda b=on_yahoo[i:i + markets.BATCH]: _yahoo_changes(b) for i in range(0, len(on_yahoo), markets.BATCH)}
        jobs |= {s: lambda s=s: _binance_changes(s) for s in pairs}
        merged = lambda found: known | {s: c for part in found.values() for s, c in part.items()}  # noqa: E731
        found, _ = _all(jobs, (lambda found, _: progress(filled(merged(found)))) if progress else None)
        changes = merged(found)
        if found:
            _write(cache_dir, "periods.json", day=today, changes=changes)
    lost = [s for s in wanted if s not in changes]
    return filled(changes, f"The changes over a week and longer are missing for {_listed(lost)}." if lost else "")


# -- for the page ---------------------------------------------------------------------------------
def load(kind: str, show: str = "world", sector: str = "", cache_dir: Path | None = None, progress: Progress | None = None) -> HeatMap:
    """New figures, kept for the next time; :attr:`HeatMap.note` says what is missing. Raises when nothing could be
    loaded; what was kept stays. ``progress`` gets the sectors or kinds that are complete so far. A second thread that
    asks for a map while it is being loaded gets the same one."""
    _check(kind, show, sector)
    asked, name = time.time(), _file(kind, show, sector)
    with _locks[_folder(cache_dir), name]:
        other = _kept(cache_dir, name)
        if other and other.stamp >= asked:
            return other
        if kind == "stock":
            heat = _load_stocks(show, sector, cache_dir, progress)
        elif kind == "etf":
            heat = _load_etfs(sector, cache_dir, progress)
        else:
            heat = _load_coins(sector, cache_dir)
        _write(cache_dir, name, **asdict(heat))
        return heat


def _sectors(heat: HeatMap | None) -> list[Sector]:
    out = []
    for key, label in SECTORS.items():
        its = [(t.cap, t.figures.get("1d")) for t in heat.tiles if t.group == key] if heat else []
        known = [(c, v) for c, v in its if v is not None]
        if its:
            out.append(Sector(key, label, sum(c for c, _ in its), sum(c * v for c, v in known) / sum(c for c, _ in known) if known else None))
    return sorted(out, key=lambda s: -s.cap)


def kept_sectors(cache_dir: Path | None = None) -> list[Sector]:
    """:func:`sectors` from disk only, [] when there is nothing."""
    return _sectors(kept("stock", cache_dir=cache_dir))


def sectors(cache_dir: Path | None = None) -> list[Sector]:
    """The whole world's sectors for the Start page, largest first: from the kept map while that is younger than
    :data:`SHARED_FOR`, else from a new one."""
    heat = kept("stock", cache_dir=cache_dir)
    return _sectors(heat if heat and time.time() - heat.stamp < SHARED_FOR else load("stock", cache_dir=cache_dir))


def screener_filters(kind: str, show: str = "world", sector: str = "") -> str:
    """The part of a choice the Screener's filters can say. Its columns are prices, indicators and a company's figures;
    none is a sector, a country, an index or a kind of fund, so there is nothing to add to the symbols."""
    _check(kind, show, sector)
    return ""
