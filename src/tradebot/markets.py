# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What the Start page shows (#440): the world's stock markets, currencies, raw materials, rates and coins with
their change on the day, the US sectors, and what moved most.

Prices come from Yahoo Finance's quote list, which also has each exchange's hours for its current or last trading day
(half days included), and the coins that moved most from Binance. :func:`load` keeps the last answer in the cache
folder (``start.json``), so the page has figures at once and when offline.
"""

from __future__ import annotations

import json
import logging
import math
import os
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict, dataclass, field, replace
from datetime import date, datetime
from typing import Callable
from urllib.parse import quote as url_quote
from zoneinfo import ZoneInfo

from tradebot.config import os_cache_dir
from tradebot.data.market import http_json

log = logging.getLogger(__name__)

CACHE_VERSION = 1
BATCH = 20  #: the most symbols Yahoo answers in one request
SPARK_POINTS = 40
QUOTES_URL = "https://query1.finance.yahoo.com/v7/finance/spark?symbols={}&range=3mo&interval=1d"
MOVERS_URL = "https://query1.finance.yahoo.com/v1/finance/screener/predefined/saved?scrIds={}&count=100"
COINS_URL = "https://api.binance.com/api/v3/ticker/24hr"
COIN_DAY_URL = "https://api.binance.com/api/v3/ticker/tradingDay?symbols={}"  #: since midnight UTC, as the daily candles
MIN_COMPANY = 10e9  #: dollars a company must be worth to be listed under what moved most
MIN_COIN_VOLUME = 5e6  #: dollars traded in a day, for coins
MOVERS = 3  #: how many up, and how many down


@dataclass(frozen=True)
class Place:
    """A stock market on the map; ``at`` is where its label sits, near the exchange's city."""

    symbol: str
    name: str
    city: str
    at: tuple[float, float]  #: longitude, latitude


PLACES = (
    Place("^GSPTSE", "Canada", "Toronto", (-100, 57)), Place("^GSPC", "S&P 500", "New York", (-88, 41)),
    Place("^MXX", "Mexico", "Mexico City", (-102, 22)), Place("^BVSP", "Brazil", "São Paulo", (-50, -14)),
    Place("^FTSE", "FTSE 100", "London", (-14, 62)), Place("^GDAXI", "DAX", "Frankfurt", (14, 45)),
    Place("^NSEI", "India", "Mumbai", (78, 21)), Place("000001.SS", "Shanghai", "Shanghai", (102, 38)),
    Place("^HSI", "Hang Seng", "Hong Kong", (118, 16)), Place("^N225", "Nikkei 225", "Tokyo", (144, 44)),
    Place("^AXJO", "Australia", "Sydney", (134, -25)),
)
#: the row under the map
OTHERS = {"GC=F": "Gold", "BZ=F": "Oil (Brent)", "EURUSD=X": "EUR/USD", "^TNX": "US 10-year rate", "BTC-USD": "Bitcoin", "ETH-USD": "Ether"}
RATES = {"^TNX"}  #: quoted in percent: their change is told in points
#: symbol -> the one the chart opens
CHARTED = {"BTC-USD": "BTC/USDT", "ETH-USD": "ETH/USDT"}
#: the US sectors by their fund, with their share of the S&P 500 (SPY, December 2026) for the size of a field
SECTORS = {"XLK": ("Technology", 35.8), "XLF": ("Finance", 12.5), "XLV": ("Health", 10.5), "XLY": ("Consumer", 10.0),
           "XLC": ("Media", 9.2), "XLI": ("Industry", 7.8), "XLP": ("Staples", 5.1), "XLE": ("Energy", 3.6),
           "XLU": ("Utilities", 2.2), "XLRE": ("Real estate", 1.9), "XLB": ("Materials", 1.6)}
#: large funds of every kind. Yahoo's own lists of ETFs are nearly all leveraged bets on one share
FUNDS = {"VT": "World stocks", "QQQ": "Nasdaq 100", "IWM": "Small US companies", "VGK": "Europe", "EWJ": "Japan",
         "VWO": "Emerging markets", "MCHI": "China", "INDA": "India", "SMH": "Chip makers", "IBB": "Biotech",
         "ITA": "Defence", "KRE": "US regional banks", "GDX": "Gold miners", "ICLN": "Clean energy", "VNQ": "US real estate",
         "TLT": "Long US government bonds", "AGG": "US bonds", "HYG": "Risky company bonds", "GLD": "Gold", "SLV": "Silver"}


@dataclass(frozen=True)
class Quote:
    symbol: str
    name: str
    price: float
    change: float | None = None  #: on the day, as a share of the price (0.01 = 1 %)
    day: date | None = None  #: the trading day the price is from, where the exchange is
    opens: float = 0.0  #: unix time of that day's opening, or of the next when it's known
    closes: float = 0.0
    points: tuple[float, ...] = ()  #: closes of the last days, oldest first

    def open_at(self, now: float) -> bool:
        return self.opens <= now < self.closes


@dataclass
class Overview:
    quotes: dict[str, Quote] = field(default_factory=dict)
    #: "stocks", "funds" and "coins": what moved most, risers first
    movers: dict[str, list[Quote]] = field(default_factory=dict)
    fetched: float = 0.0
    error: str = ""  #: why the figures are not new

    def places(self) -> list[tuple[Place, Quote]]:
        return [(p, self.quotes[p.symbol]) for p in PLACES if p.symbol in self.quotes]


# -- fetching -------------------------------------------------------------------------------------
def _number(v) -> float | None:
    return float(v) if isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v) else None


def parse_quote(result: dict, name: str = "") -> Quote | None:
    """One symbol of Yahoo's quote list; None without a price."""
    try:
        answer = result["response"][0]
        meta = answer["meta"]
        price = _number(meta.get("regularMarketPrice"))
        if price is None or price <= 0:
            return None
        closes = (answer.get("indicators", {}).get("quote") or [{}])[0].get("close") or []
        known = [c for c in map(_number, closes) if c is not None]
        if closes and _number(closes[-1]) is None:  # the running day's candle has no close yet
            known.append(price)
        elif known:
            known[-1] = price
        change = _number(meta.get("regularMarketChangePercent"))
        change = change / 100 if change is not None else price / known[-2] - 1 if len(known) > 1 and known[-2] else None
        hours = (meta.get("currentTradingPeriod") or {}).get("regular") or {}
        at = _number(meta.get("regularMarketTime"))
        zone = ZoneInfo(meta.get("exchangeTimezoneName") or "UTC")
        return Quote(result["symbol"], name or meta.get("shortName") or result["symbol"], price, change,
                     datetime.fromtimestamp(at, zone).date() if at else None, _number(hours.get("start")) or 0.0,
                     _number(hours.get("end")) or 0.0, tuple(known[-SPARK_POINTS:]))
    except (KeyError, IndexError, TypeError, AttributeError, ValueError, OSError) as exc:
        log.info("unreadable quote: %s", exc)
        return None


def fetch_quotes(names: dict[str, str], get_json=http_json) -> dict[str, Quote]:
    """The quotes of ``{symbol: name}``. A symbol Yahoo doesn't know is left out, and so is a batch that
    fails while others answer; raises when none does."""
    symbols = list(names)
    batches = [symbols[i:i + BATCH] for i in range(0, len(symbols), BATCH)]
    if not batches:
        return {}

    def one(batch):
        try:
            return get_json(QUOTES_URL.format(url_quote(",".join(batch)))), None
        except Exception as exc:  # any network or JSON error: the other batches still count
            log.info("quotes of %d symbols: %s", len(batch), exc)
            return None, exc

    with ThreadPoolExecutor(4) as pool:
        answers = list(pool.map(one, batches))
    if all(exc for _, exc in answers):
        raise answers[0][1]
    found = {}
    for answer, _ in answers:
        for result in ((answer or {}).get("spark") or {}).get("result") or []:
            q = parse_quote(result, names.get(result.get("symbol"), ""))
            if q:
                found[q.symbol] = q
    return found


def pick_movers(quotes: list[Quote], n: int = MOVERS) -> list[Quote]:
    """The ``n`` largest rises, largest first, then the ``n`` largest falls, largest last."""
    known = sorted((q for q in quotes if q.change), key=lambda q: -q.change)
    return [q for q in known if q.change > 0][:n] + [q for q in known if q.change < 0][-n:]


def fetch_companies(get_json=http_json) -> list[Quote]:
    """US-listed companies worth over :data:`MIN_COMPANY` that moved most."""
    found = []
    for kind in ("day_gainers", "day_losers"):
        for row in get_json(MOVERS_URL.format(kind))["finance"]["result"][0]["quotes"]:
            price, change = _number(row.get("regularMarketPrice")), _number(row.get("regularMarketChangePercent"))
            if price and change is not None and (_number(row.get("marketCap")) or 0) >= MIN_COMPANY:
                found.append(Quote(row["symbol"], (row.get("shortName") or row["symbol"]).strip(), price, change / 100))
    return pick_movers(found)


def fetch_coins(coins: list[str], get_json=http_json) -> dict[str, Quote]:
    """Those of ``coins`` (``BTC/USDT``) that are traded enough, with their change on the day on the exchange. The
    day begins at midnight UTC, as in the chart's daily candles."""
    wanted = {c.replace("/", ""): c for c in coins}
    traded = [row["symbol"] for row in get_json(COINS_URL) if row.get("symbol") in wanted and float(row["quoteVolume"]) >= MIN_COIN_VOLUME]
    found = {}
    for i in range(0, len(traded), 100):  # the most it answers at once
        for row in get_json(COIN_DAY_URL.format(url_quote(json.dumps(traded[i:i + 100], separators=(",", ":"))))):
            symbol, price = wanted[row["symbol"]], float(row["lastPrice"])
            if price > 0:
                found[symbol] = Quote(symbol, symbol.split("/")[0], price, float(row["priceChangePercent"]) / 100)
    return found


def _top_coins() -> list[str]:
    from tradebot.universes import index_symbols

    return index_symbols("crypto_top100", os_cache_dir())


def fetch(get_json=http_json, top_coins: Callable[[], list[str]] = _top_coins) -> Overview:
    """Everything at once. Raises when there are no quotes; a list of movers that fails is only missing."""
    names = {p.symbol: p.name for p in PLACES} | OTHERS | {s: n for s, (n, _) in SECTORS.items()} | FUNDS

    def quietly(work):
        try:
            return work()
        except Exception as exc:  # a source that is down or changed its answer
            log.info("start page: %s", exc)
            return {}

    with ThreadPoolExecutor(3) as pool:
        quotes = pool.submit(fetch_quotes, names, get_json)
        companies = pool.submit(quietly, lambda: fetch_companies(get_json))
        coins = pool.submit(quietly, lambda: fetch_coins(list(dict.fromkeys([*CHARTED.values(), *top_coins()])), get_json))
        found = quotes.result()
        traded = coins.result()
        movers = {"stocks": companies.result(), "funds": pick_movers([found[s] for s in FUNDS if s in found]), "coins": pick_movers(list(traded.values()))}
    if not found:
        raise ValueError("Yahoo Finance sent no quotes")
    for symbol, pair in CHARTED.items():  # a coin's price is the exchange's, as in the rest of the app
        if symbol in found and pair in traded:
            found[symbol] = replace(found[symbol], price=traded[pair].price, change=traded[pair].change)
    return Overview(found, {k: v for k, v in movers.items() if v}, time.time())


# -- keeping --------------------------------------------------------------------------------------
def _path():
    return os_cache_dir() / "start.json"


def _plain(q: Quote) -> dict:
    return {**asdict(q), "day": str(q.day) if q.day else None}


def _quote(d: dict) -> Quote:
    return Quote(**{**d, "day": date.fromisoformat(d["day"]) if d["day"] else None, "points": tuple(d["points"])})


def stored() -> Overview | None:
    """The last answer, None when there is none this version can read."""
    try:
        data = json.loads(_path().read_text(encoding="utf-8"))
        if data["version"] != CACHE_VERSION:
            return None
        return Overview({k: _quote(q) for k, q in data["quotes"].items()},
                        {k: [_quote(q) for q in rows] for k, rows in data["movers"].items()}, float(data["fetched"]))
    except FileNotFoundError:
        return None
    except (OSError, ValueError, KeyError, TypeError, AttributeError) as exc:
        log.warning("ignoring the kept start page: %s", exc)
        return None


def _keep(o: Overview) -> None:
    target = _path()
    data = {"version": CACHE_VERSION, "fetched": o.fetched, "quotes": {k: _plain(q) for k, q in o.quotes.items()},
            "movers": {k: [_plain(q) for q in rows] for k, rows in o.movers.items()}}
    try:
        target.parent.mkdir(parents=True, exist_ok=True)
        tmp = target.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(data), encoding="utf-8")
        os.replace(tmp, target)
    except OSError as exc:
        log.warning("could not keep the start page in %s: %s", target, exc)


def load(get: Callable[[], Overview] | None = None) -> Overview:
    """New figures, else the last ones with :attr:`Overview.error` saying why. What one source could not
    say this time stays as it was."""
    before = stored()
    try:
        new = (get or fetch)()
    except Exception as exc:  # offline, blocked or an answer that changed: the page shows what it has
        log.info("start page: %s", exc)
        return replace(before, error=str(exc)) if before else Overview(error=str(exc) or type(exc).__name__)
    if before:
        new.quotes = before.quotes | new.quotes
        new.movers = before.movers | new.movers
    _keep(new)
    return new


# -- in words -------------------------------------------------------------------------------------
def headline(o: Overview) -> str:
    """How the world's stock markets did, in one sentence."""
    changes = [q.change for _, q in o.places() if q.change is not None]
    if not changes:
        return "The markets"
    up, down = sum(c > 0 for c in changes), sum(c < 0 for c in changes)
    for n, word in ((up, "rose"), (down, "fell")):
        if n == len(changes):
            return f"Stock prices {word} everywhere"
        if n >= 0.8 * len(changes):
            return f"Stock prices {word} nearly everywhere"
        if n >= 0.6 * len(changes):
            return f"Stock prices {word} in most markets"
    return "Stock prices went both ways"


def _listed(names: list[str], most: int = 4) -> str:
    if len(names) > most:
        return f"{', '.join(names[:most])} and {len(names) - most} more"
    return " and ".join(filter(None, (", ".join(names[:-1]), names[-1])))


def hours(o: Overview, now: float | None = None) -> str:
    """Which exchanges are open, or which opens next as far as the source says: it knows today's hours only."""
    now = time.time() if now is None else now
    places = o.places()
    if not places:
        return ""
    trading = [p.city for p, q in places if q.open_at(now)]
    if trading:
        return f"Open now: {_listed(trading)}"
    later = min(((q.opens, p.city) for p, q in places if q.opens > now), default=None)
    if later:
        return f"These exchanges are closed. {later[1]} opens at {datetime.fromtimestamp(later[0]):%H:%M}"
    return "These exchanges are closed. The figures are from each one's last trading day"


def change_text(q: Quote) -> str:
    """``+0.7%``, and for an interest rate the points it moved by."""
    if q.change is None:
        return "–"
    if q.symbol in RATES:
        points = round(q.price - q.price / (1 + q.change), 2) + 0.0
        return f"{points:+.2f} points" if points else "unchanged"
    shown = round(q.change * 100, 1)
    return f"{shown:+.1f}%" if shown else "0.0%"


def _small(price: float) -> int:
    """Decimals that show four figures of a price below 1."""
    return min(3 - math.floor(math.log10(price)), 12)


def price_text(q: Quote) -> str:
    if q.symbol in RATES:
        return f"{q.price:.2f}%"
    if q.symbol.endswith("=X"):
        return f"{q.price:,.4f}" if q.price < 20 else f"{q.price:,.2f}"
    return f"{q.price:,.0f}" if q.price >= 1000 else f"{q.price:,.2f}" if q.price >= 1 else f"{q.price:.{_small(q.price)}f}"


def day_change(values: dict[str, float], quotes: dict[str, Quote], total: float) -> float | None:
    """What a portfolio worth ``total`` gained on the day, from ``{symbol: value today}`` and the quotes. None
    when less than nine tenths of the holdings' value has a quote: the rest could turn the sign."""
    known = {s: v for s, v in values.items() if s in quotes and quotes[s].change is not None and quotes[s].change > -1}
    invested = sum(values.values())
    if not invested or total <= 0 or sum(known.values()) < 0.9 * invested:
        return None
    return sum(v - v / (1 + quotes[s].change) for s, v in known.items())


# -- the map --------------------------------------------------------------------------------------
#: where there is land, a sign every three degrees: the first is at 168° west, 76° north
#: (made from Natural Earth's coastlines, public domain)
LAND_WEST, LAND_NORTH, LAND_STEP = -168.0, 76.0, 3.0
LAND = """\
..................#...##.#..........##############..........................###.........######........##............
...............##...#..###.##.#.......###########.........................#........##############.#.................
..#######........######.##..######....###########..............####............###############################...#..
..###########################...###....######................#########.#############################################
...########################.##..###....####......##.........###.####################################################
.########################......##.......##................####..#############################################..###..
....#.......##############.....#####........................##...######################################......##.....
.............################.#######..................#...##..#######################################......##......
..............###############.########...............#.##.##############################################............
................###################..##.................###############################################.............
...............######################...................###########..#################################..............
...............##################....................#####..#.####....##############################...##...........
...............#################.....................####..#...#################################.##....#............
................###############.......................##...#.#....###############################..#..#.............
.................##############.......................######........#############################...#...............
...................##########........................#########.##################################...................
..................######.....#......................#####################.#######################...................
...................#####......#.....................################.#####.....#################....................
.....................###......#....................##################.######....##############......................
......................##..#.....#..................##################.######.....####...####........................
........................###........................###################.###.......##......####...#...................
...........................##......................#####################.........##......####.......................
............................#..#####................#####################.........#......#.#.....#..................
...............................######................####################..........#..............#.................
...............................########....................#############..................#...##....................
..............................##########....................###########..................##..###....................
..............................############..................##########....................#..##.#.....#.............
.............................###############................##########.....................#....##....###...........
..............................###############................#########.......................##.......##.#...#......
...............................#############.................#########..............................................
...............................#############.................#########..#...........................##..............
................................###########.................#########..##........................######.#...........
.................................##########..................#######...##.......................##########..........
.................................#########...................#######...#......................#############.........
.................................#######.....................######............................#############........
.................................#######......................#####............................#############........
.................................######........................###.............................####..######.........
................................#####..........................................................#.......####.........
................................#####..................................................................###.........#
................................####.....................................................................#..........
................................###..............................................................................#..
................................##..................................................................................""".splitlines()


def land() -> list[tuple[float, float]]:
    """The map's dots as (longitude, latitude)."""
    return [(LAND_WEST + LAND_STEP * i, LAND_NORTH - LAND_STEP * j) for j, row in enumerate(LAND) for i, c in enumerate(row) if c == "#"]
