# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A coin's network and market over the years, for the Company page (#435): active wallets,
transactions, fees, the money moved and held on the chain, exchange flows, funding, and the companies
that hold it. All from free sources that need no key:

* Coin Metrics' community API: about 140 coins, most since their first day; exchange flows for
  Bitcoin and Ethereum only; the reported exchange volume of nearly every coin
* DefiLlama: trades, deposits and stablecoins on a coin's own chain, and its fees
* blockchain.info: the dollars moved on the Bitcoin chain
* Binance (perpetual funding), alternative.me (fear and greed), CoinGecko (companies' coins)

Every series is kept as weekly averages, which also takes out the quiet weekends. Two coins can share a
ticker, so a source's coin is only taken when its price fits (:data:`SAME_PRICE`). A source that
fails or doesn't know the coin leaves its series out.

What is traded on exchanges (added up over them) and what moves on the chain are different things and
never mixed. The chain is always the coin's own: Ether that is traded as a token on Solana counts there.
"""

from __future__ import annotations

import logging
import math
from collections.abc import Callable, Iterable
from concurrent.futures import ThreadPoolExecutor
from datetime import date, datetime, timedelta, timezone

from tradebot.data.market import COINMETRICS_URL, FEAR_GREED_URL, http_json

log = logging.getLogger(__name__)

SAME_PRICE = 0.15  #: two prices of one coin differ less than this
STALE = timedelta(days=60)  #: a series that ended longer ago is dropped
WEEK_DAYS = 4  #: a week with fewer days of figures is left out: the running one, mostly
METRICS = {"wallets": "AdrActCnt", "transactions": "TxCnt", "transfers": "TxTfrCnt", "holders": "AdrBalCnt", "paid": "CapMVRVCur",
           "hash_rate": "HashRate", "volume": "volume_reported_spot_usd_1d"}
EXTRA = ("PriceUSD", "FeeTotNtv", "FlowInExUSD", "FlowOutExUSD", "SplyExNtv", "SplyCur")
CM_NAMES = {"avax": "avaxc"}  #: where Coin Metrics has the chain's figures under another name
OWNER_IDS = {"BTC": "bitcoin", "ETH": "ethereum", "SOL": "solana", "XRP": "ripple", "BNB": "binancecoin", "DOGE": "dogecoin", "SUI": "sui",
             "LINK": "chainlink", "LTC": "litecoin", "ADA": "cardano", "TRX": "tron", "AVAX": "avalanche-2", "HYPE": "hyperliquid"}
SLOW = 45.0  #: seconds blockchain.info may take
#: a coin wrapped for another chain -> the coin itself: its network is always the native one
WRAPPED = {"WBTC": "BTC", "CBBTC": "BTC", "WETH": "ETH", "WSOL": "SOL", "WBNB": "BNB", "WAVAX": "AVAX"}
LLAMA = "https://api.llama.fi"

Points = list[tuple[date, float]]


def _num(v) -> float | None:
    try:
        f = float(v)
    except (TypeError, ValueError):
        return None
    return f if math.isfinite(f) else None


def _day(stamp) -> date:
    return datetime.fromtimestamp(int(stamp), timezone.utc).date()


def weekly(points: Iterable[tuple[date, float | None]]) -> Points:
    """The average of each week, dated by its Monday; weeks with less than :data:`WEEK_DAYS` days are left out."""
    weeks: dict[date, list[float]] = {}
    for day, v in points:
        if v is not None:
            weeks.setdefault(day - timedelta(days=day.weekday()), []).append(v)
    return [(d, sum(vs) / len(vs)) for d, vs in sorted(weeks.items()) if len(vs) >= WEEK_DAYS]


def fits(there: float | None, price: float | None) -> bool:
    """Whether a source's price can be the coin's; without a price to compare with, no."""
    return bool(there and price) and abs(there / price - 1) <= SAME_PRICE


def native(coin: str) -> str:
    return WRAPPED.get(coin.upper(), coin.upper())


def coin_metrics(coin: str, price: float | None, get: Callable = http_json) -> dict[str, Points]:
    out: dict[str, Points] = {}

    def rows(asset: str, metrics: Iterable[str]) -> list[dict]:
        url = (f"{COINMETRICS_URL}?assets={asset}&metrics={','.join(metrics)}&frequency=1d&page_size=10000"
               "&ignore_unsupported_errors=true&ignore_forbidden_errors=true")
        return get(url).get("data") or []

    data = rows(coin.lower(), (*METRICS.values(), *EXTRA))
    if not fits(next((p for r in reversed(data) if (p := _num(r.get("PriceUSD")))), None), price):
        return {}
    days = [(date.fromisoformat(r["time"][:10]), r) for r in data]
    if coin.lower() in CM_NAMES and "AdrActCnt" not in data[-1]:
        own = {r["time"][:10]: r for r in rows(CM_NAMES[coin.lower()], (*METRICS.values(), *EXTRA))}
        days = [(d, {**own.get(str(d), {}), **{k: v for k, v in r.items() if v is not None}}) for d, r in days]

    def series(name: str, value: Callable[[dict], float | None]):
        out[name] = weekly((d, value(r)) for d, r in days)

    def both(r: dict, a: str, b: str, f: Callable[[float, float], float]) -> float | None:
        x, y = _num(r.get(a)), _num(r.get(b))
        return None if x is None or not y else f(x, y)

    for name, metric in METRICS.items():
        series(name, lambda r, m=metric: _num(r.get(m)))
    series("fees", lambda r: both(r, "FeeTotNtv", "PriceUSD", lambda a, b: a * b))
    series("to_exchanges", lambda r: both(r, "FlowInExUSD", "FlowOutExUSD", lambda a, b: a - b))
    series("on_exchanges", lambda r: both(r, "SplyExNtv", "SplyCur", lambda a, b: a / b))
    return out


def bitcoin_moved(coin: str, price: float | None, get: Callable = http_json) -> dict[str, Points]:
    if coin != "BTC":
        return {}
    got = get("https://api.blockchain.info/charts/estimated-transaction-volume-usd?timespan=all&format=json&sampled=false", SLOW)
    return {"moved": weekly((_day(p["x"]), _num(p["y"])) for p in got["values"])}


def llama(coin: str, price: float | None, get: Callable = http_json) -> dict[str, Points]:
    """The figures of the chain that uses ``coin`` for its fees; the one with the most money when several do."""
    if coin == "BTC":  # Bitcoin isn't made for apps: hardly anything is traded on its chain
        return {}
    chains = [c for c in get(f"{LLAMA}/v2/chains") if c.get("tokenSymbol") == coin and c.get("gecko_id") and (c.get("tvl") or 0) > 1e6]
    if not chains:
        return {}
    chain = max(chains, key=lambda c: c["tvl"])
    there = get(f"https://coins.llama.fi/prices/current/coingecko:{chain['gecko_id']}")["coins"]
    if not fits(_num(next(iter(there.values()), {}).get("price")), price):
        return {}
    name = chain["name"].replace(" ", "%20")

    def total(url: str) -> Points:
        return weekly((_day(t), _num(v)) for t, v in get(url).get("totalDataChart") or [])

    return _all({
        "deposits": lambda: weekly((_day(r["date"]), _num(r["tvl"])) for r in get(f"{LLAMA}/v2/historicalChainTvl/{name}")),
        "chain_trades": lambda: total(f"{LLAMA}/overview/dexs/{name}?excludeTotalDataChartBreakdown=true"),
        "chain_fees": lambda: total(f"{LLAMA}/summary/fees/{name.lower().replace('%20', '-')}?dataType=dailyFees"),
        "stablecoins": lambda: weekly((_day(r["date"]), sum(_num(v) or 0.0 for v in (r.get("totalCirculatingUSD") or {}).values()))
                                      for r in get(f"https://stablecoins.llama.fi/stablecoincharts/{name}")),
    })


def funding(coin: str, price: float | None, get: Callable = http_json) -> dict[str, Points]:
    """What a bet on a rise with borrowed money costs (below 0: earns), as a share of the bet a year."""
    for symbol in (f"{coin}USDT", f"1000{coin}USDT"):
        try:
            rates = get(f"https://fapi.binance.com/fapi/v1/fundingRate?symbol={symbol}&limit=1000")
        except Exception as exc:
            log.debug("no funding for %s: %s", symbol, exc)
            continue
        if len(rates) < 2:
            continue
        per_day: dict[date, float] = {}
        for r in rates:
            day = _day(r["fundingTime"] / 1000)
            per_day[day] = per_day.get(day, 0.0) + float(r["fundingRate"])
        whole = sorted(per_day)[1:-1]  # the first and the last day are cut short
        return {"funding": weekly((d, per_day[d] * 365) for d in whole)}
    return {}


def mood(coin: str, price: float | None, get: Callable = http_json) -> dict[str, Points]:
    return {"mood": weekly((_day(d["timestamp"]), _num(d["value"])) for d in get(FEAR_GREED_URL)["data"])}


def _all(parts: dict[str, Callable[[], Points]]) -> dict[str, Points]:
    out = {}
    for name, part in parts.items():
        try:
            out[name] = part()
        except Exception as exc:  # the others are still useful
            log.debug("no %s: %s", name, exc)
    return out


def fetch(coin: str, price_usd: float | None, get: Callable = http_json, today: date | None = None) -> dict[str, Points]:
    """All series of ``coin`` (``BTC``) by name, those that go on until now. Never raises."""
    today = today or datetime.now(timezone.utc).date()
    coin = native(coin)

    def part(source: Callable) -> dict[str, Points]:
        try:
            return source(coin, price_usd, get)
        except Exception as exc:
            log.debug("%s has nothing for %s: %s", source.__name__, coin, exc)
            return {}

    out: dict[str, Points] = {}
    with ThreadPoolExecutor(5, thread_name_prefix="onchain") as pool:
        for got in pool.map(part, (coin_metrics, bitcoin_moved, llama, funding, mood)):
            out.update(got)
    return {k: v for k, v in out.items() if v and today - v[-1][0] <= STALE}


def owners(coin: str, get: Callable = http_json) -> dict:
    """The companies known to hold the coin: ``{"coins": …, "companies": [[name, country, coins, share], …]}``."""
    coin_id = OWNER_IDS.get(native(coin))
    if not coin_id:
        return {}
    got = get(f"https://api.coingecko.com/api/v3/companies/public_treasury/{coin_id}")
    found = [[str(c.get("name") or ""), str(c.get("country") or ""), _num(c.get("total_holdings")), (_num(c.get("percentage_of_total_supply")) or 0) / 100]
             for c in got.get("companies") or []]
    found = [c for c in found if c[0] and c[2]]
    return {"coins": _num(got.get("total_holdings")), "companies": found[:20], "count": len(found)} if found else {}


__all__ = ["METRICS", "Points", "coin_metrics", "fetch", "fits", "funding", "llama", "native", "owners", "weekly"]
