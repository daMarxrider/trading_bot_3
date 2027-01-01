# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Market data engine: one call, many providers, complete history.

Prices for a symbol are assumed identical across venues, so candles from
different providers can be stitched together. The engine asks providers in
order of preference and only requests the *missing* head/tail ranges from
the next provider - e.g. Binance supplies recent BTC/USDT candles, Yahoo
fills in the years before the Binance listing.

Requests are either a date range or a candle count (``bars=N``). A count is
exact: markets that don't trade around the clock (weekends, trading hours)
have far fewer candles than ``N x interval`` suggests, so the engine widens
the range until it has N candles or the history runs out.

With a :class:`~tradebot.data.cache.DiskCache` (#63), candles also survive restarts: a request reads the
cached series and asks the providers only for what's missing, plus the last two cached candles again (the
newest may have been incomplete; the one before shows whether a stock's history was split- or
dividend-adjusted since, which makes the engine fetch it again in full). Offline, the cached candles are
returned with ``df.attrs["offline"] = True``. ``df.attrs["stale"]`` is stricter: True only when no provider gave the
newest candles, so live bots don't trade on them (#466); one failing provider of several is no harm.

Every candle remembers which provider it came from (#273), also on disk. ``df.attrs["sources"]`` names them,
most candles first. Where a provider's candles meet another provider's, the engine asks for a few candles of
overlap and compares the closes: a median difference above :data:`DISAGREE` (a listing in another currency,
a wrong mapping) is logged and listed in ``df.attrs["disagree"]`` rather than stitched over silently.
"""

from __future__ import annotations

import logging
import threading
import time
from collections import OrderedDict
from typing import NamedTuple

import pandas as pd

from tradebot.core.models import AssetClass, guess_asset_class, split_pair
from tradebot.core.timeframes import to_timedelta
from tradebot.data.cache import DiskCache
from tradebot.data.currency import quote_currency, yahoo_currency
from tradebot.data.providers import (
    AlphaVantageProvider,
    BaseDataProvider,
    CCXTDataProvider,
    DataUnavailable,
    EODHDProvider,
    FMPProvider,
    YFinanceProvider,
)

log = logging.getLogger(__name__)
MAX_BAR_ROUNDS = 6  #: widening steps for a ``bars=N`` request before settling for what exists
ADJUSTED = 0.005  #: a re-fetched complete candle differing from the cached one by more: history was adjusted
FRESH_FOR = 60.0  #: seconds a series counts as just refreshed, so its last candles aren't fetched again
MEMORY_CANDLES = 4_000_000  #: candles held in memory at most (about 190 MB); the longest unused go first
MEMORY_FRAMES = 1000  #: and frames, which cost a few kB each whatever their length
OVERLAP = 3  #: candles asked for beyond a gap where another provider's candles begin, to compare the two
DISAGREE = 0.02  #: median relative difference of the overlapping closes above which two sources disagree


def default_providers() -> list[BaseDataProvider]:
    """Preference order: exchanges first for crypto, then Yahoo, then keyed APIs (skipped without a key):
    EODHD first of them, as it also knows the European listings and securities known only by ISIN."""
    providers: list[BaseDataProvider] = []
    for exchange_id in ("binance", "kucoin", "kraken"):
        try:
            providers.append(CCXTDataProvider(exchange_id))
        except Exception as exc:  # pragma: no cover - ccxt missing/broken
            log.debug("ccxt %s unavailable: %s", exchange_id, exc)
    providers += [YFinanceProvider(), EODHDProvider(), AlphaVantageProvider(), FMPProvider()]
    return providers


class _Memory:
    """The candles of the latest requests, up to :data:`MEMORY_CANDLES` and :data:`MEMORY_FRAMES` (#419), and always
    the newest request's, however long. Shared by the worker threads of a scan."""

    def __init__(self):
        self._frames: OrderedDict[tuple, pd.DataFrame] = OrderedDict()
        self._candles = 0
        self._lock = threading.Lock()

    def __len__(self) -> int:
        return len(self._frames)

    def get(self, key: tuple) -> pd.DataFrame | None:
        with self._lock:
            if key in self._frames:
                self._frames.move_to_end(key)
            return self._frames.get(key)

    def put(self, key: tuple, df: pd.DataFrame) -> None:
        with self._lock:
            old = self._frames.pop(key, None)
            self._frames[key] = df
            self._candles += len(df) - (0 if old is None else len(old))
            while len(self._frames) > 1 and (self._candles > MEMORY_CANDLES or len(self._frames) > MEMORY_FRAMES):
                self._candles -= len(self._frames.popitem(last=False)[1])

    def clear(self) -> None:
        with self._lock:
            self._frames.clear()
            self._candles = 0


class MarketDataEngine:
    def __init__(self, providers: list[BaseDataProvider] | None = None, cache: bool = True,
                 disk: DiskCache | bool | None = True, currency_lookup=yahoo_currency):
        """``disk``: True = the cache as config.toml sets it up, False/None = memory only.
        ``currency_lookup``: symbol -> the currency a stock is quoted in (for pairs across currencies)."""
        self.currency_lookup = currency_lookup
        #: oldest FX candle (a timedelta) allowed for an intraday bar of a cross-currency pair; None: 2 timeframes
        self.max_fx_age: pd.Timedelta | None = None
        self.providers = providers if providers is not None else default_providers()
        self._cache = _Memory() if cache else None
        self.disk = DiskCache.from_config() if disk is True else (disk or None)
        #: series -> when its newest candles were fetched: the monotonic clock, and the candle forming then
        self._refreshed: dict[tuple[str, str], tuple[float, pd.Timestamp]] = {}
        self._market = None

    @property
    def market(self):
        """Crypto market data beyond candles (#166: funding rate, open interest, Fear & Greed, order book), cached
        next to the candles. Replace it to inject other sources."""
        if self._market is None:
            from tradebot.data.market import MarketData

            self._market = MarketData(cache=self.disk.folder if self.disk is not None else None)
        return self._market

    @market.setter
    def market(self, value) -> None:
        self._market = value

    def clear_memory(self) -> None:
        """Forget the candles held in memory, e.g. after the disk cache was cleared."""
        if self._cache is not None:
            self._cache.clear()

    def peek(self, symbol: str, timeframe: str = "1d", start=None, end=None, bars: int | None = None) -> pd.DataFrame | None:
        """What the disk cache has for a request, without any network: for showing a chart right away."""
        stored = self.disk.load(symbol, timeframe) if self.disk else None
        if stored is None:
            return None
        df = stored[0]
        if end is not None:
            df = df[df.index < _utc(end)]
        df = df[df.index >= _utc(start)] if start is not None else df.iloc[-(bars or 500):]
        return df if not df.empty else None

    def get_ohlc(
        self,
        symbol: str,
        timeframe: str = "1d",
        start: pd.Timestamp | str | None = None,
        end: pd.Timestamp | str | None = None,
        asset_class: AssetClass | None = None,
        bars: int | None = None,
    ) -> pd.DataFrame:
        """OHLC candles for ``[start, end)``, or the last ``bars`` candles before ``end`` when no
        ``start`` is given (default: 500). ``start`` wins over ``bars``.

        A ``bars`` request returns fewer candles only when no more history exists (provider limit
        or listing date); that is logged as a warning.
        """
        legs = split_pair(symbol)
        if legs is not None:  # a spread symbol (#117): built from both legs' candles
            a, b = self.pair_legs(legs, timeframe, start, end, asset_class, bars)
            spread = ratio_ohlc(a, b)
            if spread.empty:
                raise DataUnavailable(f"{legs[0]} and {legs[1]} have no {timeframe} candles in common")
            spread = spread.iloc[-bars:] if start is None and bars else spread
            common, longest = len(spread), len(a.index.union(b.index))
            spread.attrs["aligned"] = {"legs": legs, "common": common, "lost": longest - common}
            if longest - common:
                log.info("%s: %d of %d candles dropped, the legs don't share these timestamps",
                         symbol, longest - common, longest)
            spread.attrs["offline"] = bool(a.attrs.get("offline") or b.attrs.get("offline"))
            spread.attrs["sources"] = list(dict.fromkeys(a.attrs.get("sources", []) + b.attrs.get("sources", [])))
            spread.attrs["disagree"] = a.attrs.get("disagree", []) + b.attrs.get("disagree", [])
            return spread
        # "the last N candles" up to now start at another instant each time: no later request has their key, so
        # keeping them would only fill the memory (#419)
        keep = start is not None or end is not None
        end = _utc(end) if end is not None else pd.Timestamp.now(tz="UTC")
        asset_class = asset_class or guess_asset_class(symbol)
        if start is None:
            return self._last_bars(symbol, timeframe, bars or 500, end, asset_class, keep)
        return self._range(symbol, timeframe, _utc(start), end, asset_class, keep)

    def _range(self, symbol, timeframe, start, end, asset_class, keep: bool) -> pd.DataFrame:
        """The candles of ``[start, end)``; ``keep``: hold them in memory for the next request of the same range."""
        step = to_timedelta(timeframe)
        key = (symbol, timeframe, start, end.floor(step))
        if self._cache is not None and (held := self._cache.get(key)) is not None:
            return held

        stored = self.disk.load(symbol, timeframe) if self.disk else None
        cached, listed = stored if stored is not None else (None, None)
        cached_origin = self.disk.origin(symbol, timeframe, cached) if cached is not None else None
        # just fetched, and no candle closed since: the one forming then has its last price only now (#419)
        forming = pd.Timestamp.now(tz="UTC").floor(step)
        at, in_candle = self._refreshed.get((symbol, timeframe), (-FRESH_FOR, None))
        fresh = time.monotonic() - at < FRESH_FOR and in_candle == forming
        fetch = self._fetch(symbol, timeframe, asset_class, start, end, step, cached, cached_origin, listed, fresh)
        result, errors, fetched = fetch.candles, fetch.errors, fetch.fetched
        if cached is not None and _adjusted(cached, result):
            log.info("%s %s history changed (split or dividend adjustment): fetching it again", symbol, timeframe)
            cached = listed = cached_origin = None
            fetch = self._fetch(symbol, timeframe, asset_class, start, end, step, None, None, None, False)
            result, errors, fetched = fetch.candles, fetch.errors, fetch.fetched
        origin = fetch.origin
        stale = False
        if errors and cached is not None:  # offline or failing: fill in what the cache has
            part = cached[(cached.index >= start) & (cached.index < end)]
            # no source gave the newest candles: they are as old as the cache, the last one perhaps half finished
            stale = not part.empty and (result is None or result.empty or part.index[-1] > result.index[-1])
            result = part if result is None else result.combine_first(part)
            origin = _merge_origin(origin, cached_origin, result.index)
        if result is None or result.empty:
            raise DataUnavailable(f"no data for {symbol} {timeframe}: " + "; ".join(errors or ["no provider"]))
        if self.disk is not None and fetched:
            self._store(symbol, timeframe, result, origin, cached, cached_origin, listed, start, step, errors)
            if not errors and end - result.index[-1] <= _slack(step):
                self._refreshed[symbol, timeframe] = time.monotonic(), forming
        result = result.copy()
        if errors and cached is not None:
            result.attrs["offline"] = True
        result.attrs["stale"] = stale
        result.attrs["sources"] = _sources(origin, result.index)
        result.attrs["disagree"] = fetch.disagree
        if self._cache is not None and keep and not errors:
            self._cache.put(key, result)
        return result

    def pair_legs(self, legs, timeframe="1d", start=None, end=None, asset_class=None, bars=None):
        """Candles of both legs of a pair, the second one in the first one's currency."""
        a, b = (self.get_ohlc(leg, timeframe, start, end, asset_class, bars) for leg in legs)
        converted = self._in_currency_of(legs, b, timeframe, start, end, bars)
        converted.attrs["stale"] = bool(b.attrs.get("stale") or converted.attrs.get("stale"))  # a stale rate counts too
        return a, converted

    def _in_currency_of(self, legs, b, timeframe, start, end, bars) -> pd.DataFrame:
        """The second leg's candles in the first leg's currency, so the gap isn't partly an exchange rate.
        On intraday timeframes bars without a fresh enough FX candle are dropped (#120)."""
        try:
            (ca, fa), (cb, fb) = (quote_currency(leg, self.currency_lookup) for leg in legs)
        except Exception as exc:
            raise DataUnavailable(f"{legs[0]}:{legs[1]}: can't tell which currencies the legs are quoted in ({exc})") from exc
        if ca == cb:
            return b * fb / fa if fa != fb else b
        step = to_timedelta(timeframe)
        fx_symbol = f"{cb}{ca}=X"  # units of ca per unit of cb
        intraday = step < pd.Timedelta(days=1)
        # Intraday: the last FX candle at or before each bar, but not older than ``max_fx_age`` (twice the
        # timeframe by default). Bars beyond that (FX closed, or a stock trading while the FX feed has a gap)
        # are dropped rather than priced with a stale rate (#120). Daily and longer: any earlier rate applies.
        max_age = self.max_fx_age if self.max_fx_age is not None else 2 * step
        try:
            if intraday and not b.empty:  # FX trades around the clock: ask for the span of the stock candles
                fx = self.get_ohlc(fx_symbol, timeframe, b.index[0] - max_age, b.index[-1] + step, AssetClass.STOCK)
            else:
                fx = self.get_ohlc(fx_symbol, timeframe, _utc(start) - pd.Timedelta(days=10) if start is not None else None,
                                   end, AssetClass.STOCK, bars + 10 if bars else None)
        except DataUnavailable as exc:
            raise DataUnavailable(f"{legs[0]}:{legs[1]}: no {cb}->{ca} exchange rate ({exc})") from exc
        union = fx.index.union(b.index)
        rate = fx["close"].reindex(union).ffill().reindex(b.index)  # the last rate at or before
        if intraday:
            used = pd.Series(fx.index, index=fx.index).reindex(union).ffill().reindex(b.index)
            rate = rate[(pd.Series(b.index, index=b.index) - used) <= max_age]
            if rate.empty:
                raise DataUnavailable(f"{legs[0]}:{legs[1]}: no {cb}->{ca} exchange rate within {max_age} of any candle")
            b = b.loc[rate.index]
        if rate.isna().any():
            b, rate = b[rate.notna()], rate.dropna()
        out = b.copy()
        for col in ("open", "high", "low", "close"):
            out[col] = b[col] * rate * fb / fa
        out.attrs["stale"] = bool(fx.attrs.get("stale"))
        return out

    def _fetch(self, symbol, timeframe, asset_class, start, end, step, cached, cached_origin, listed,
               fresh) -> _Fetched:
        """The candles for ``[start, end)``: the cached ones except the last two (all of them if ``fresh``: just
        refreshed), plus the missing head and tail from the providers. Not before ``listed``, where the history
        begins. With each candle's provider, and where two providers disagree."""
        result: pd.DataFrame | None = None
        origin: pd.Series | None = None
        disagree: list[tuple[str, str, float]] = []
        refresh_from = None  # where the re-fetched last two cached candles start, if the request covers them
        if cached is not None and len(cached) > 2:
            known = cached if fresh else cached.iloc[:-2]
            known = known[(known.index >= start) & (known.index < end)]
            result = known if not known.empty else None
            origin = _merge_origin(None, cached_origin, known.index) if result is not None else None
            if not fresh and start <= cached.index[-2] < end:
                refresh_from = cached.index[-2]
        fetch_from = max(start, listed) if listed is not None else start
        errors: list[str] = []
        fetched = False
        for provider in self.providers:
            if not provider.supports(asset_class, timeframe):
                continue
            gaps = _missing_ranges(result, fetch_from, end, step)
            if refresh_from is not None and (result is None or result.index[-1] < refresh_from) \
                    and not any(gap_end >= end for _, gap_end in gaps):
                gaps.append((refresh_from, end))  # within the slack, but they must come back
            if not gaps:
                break
            limit = provider.history_limit(timeframe)
            earliest = pd.Timestamp.now(tz="UTC") - limit if limit is not None else None
            for gap_start, gap_end in gaps:
                # where another provider's candles begin, a few of them again, to compare the two
                neighbour = _neighbour(result, origin, gap_start, gap_end)
                if neighbour is not None and neighbour != provider.name:
                    if result.index[0] >= gap_end:
                        gap_end = gap_end + OVERLAP * step
                    else:
                        gap_start = gap_start - OVERLAP * step
                if earliest is not None:  # ask only for what the provider can serve, instead of failing
                    if gap_end <= earliest:
                        continue
                    gap_start = max(gap_start, earliest)
                try:
                    part = provider.fetch(symbol, timeframe, gap_start, gap_end)
                except Exception as exc:
                    errors.append(f"{provider.name}: {exc}")
                    log.info("provider %s failed for %s: %s", provider.name, symbol, exc)
                    break
                part = part[(part.index >= start) & (part.index < end)]
                if not part.empty:
                    fetched = True
                    if neighbour is not None and neighbour != provider.name:
                        gap = _difference(result, part)
                        if gap is not None and gap > DISAGREE:
                            disagree.append((provider.name, neighbour, gap))
                            log.warning("%s %s: %s and %s differ by %.1f%% where they meet", symbol, timeframe,
                                        provider.name, neighbour, 100 * gap)
                    # earlier providers win on overlapping bars
                    result = part if result is None else result.combine_first(part)
                    origin = _merge_origin(origin, pd.Series(provider.name, index=part.index), result.index)
        return _Fetched(result, errors, fetched, origin, disagree)

    def _store(self, symbol, timeframe, result, origin, cached, cached_origin, listed, start, step, errors):
        """Merge new candles into the cached series. The series stays one contiguous run: new candles that
        don't touch it replace it, so a hole in the middle never needs filling."""
        series = result
        slack = _slack(step)
        if cached is not None and not cached.empty and (
                result.index[0] <= cached.index[-1] + slack and result.index[-1] >= cached.index[0] - slack):
            series = result.combine_first(cached)  # new candles win
            origin = _merge_origin(origin, cached_origin, series.index)
        else:
            listed = None
        if not errors and result.index[0] - start > slack:  # asked for older candles, none exist
            listed = result.index[0] if listed is None else min(listed, result.index[0])
        self.disk.save(symbol, timeframe, series, listed, origin=origin)

    def _last_bars(self, symbol, timeframe, bars, end, asset_class, keep: bool) -> pd.DataFrame:
        step = to_timedelta(timeframe)
        span = bars * step  # exact for 24/7 markets, too short for everything else
        best: pd.DataFrame | None = None
        error: DataUnavailable | None = None
        for _ in range(MAX_BAR_ROUNDS):
            try:
                df = self._range(symbol, timeframe, end - span, end, asset_class, keep)
            except DataUnavailable as exc:  # e.g. only a weekend in range: look further back
                if best is not None:
                    break  # a wider range found less than a narrower one: past the provider's history
                error, span = exc, span * 4
                continue
            if len(df) >= bars:
                return df.iloc[-bars:]
            if best is not None and len(df) <= len(best):
                break  # widening found nothing older: the history ends here
            best = df
            span *= min(max(1.5, 1.2 * bars / len(df)), 50.0)  # scale by the observed candle density
        if best is None:
            raise error or DataUnavailable(f"no data for {symbol} {timeframe}")
        log.warning("only %d of %d %s candles available for %s (provider history limit or listing date)",
                    len(best), bars, timeframe, symbol)
        return best

    def latest_price(self, symbol: str) -> float:
        now = pd.Timestamp.now(tz="UTC")
        if split_pair(symbol) is not None:
            return float(self.get_ohlc(symbol, "1d", start=now - pd.Timedelta(days=10))["close"].iloc[-1])
        df = self._range(symbol, "1d", now - pd.Timedelta(days=10), now, guess_asset_class(symbol), keep=False)
        return float(df["close"].iloc[-1])


class _Fetched(NamedTuple):
    candles: pd.DataFrame | None
    errors: list[str]
    fetched: bool  #: whether any provider answered with candles
    origin: pd.Series | None  #: the provider of each candle ("" where unknown: cached by an older version)
    disagree: list[tuple[str, str, float]]  #: (provider, the other provider, median difference of the closes)


def _merge_origin(origin: pd.Series | None, other: pd.Series | None, index: pd.Index) -> pd.Series:
    """Each candle's provider on ``index``: ``origin`` first, else ``other``, else unknown ("")."""
    out = pd.Series("", index=index, dtype=object)
    for src in (other, origin):  # origin last, so it wins
        if src is not None:
            known = src[src.index.isin(index) & (src != "")]
            out.loc[known.index] = known
    return out


def _sources(origin: pd.Series | None, index: pd.Index) -> list[str]:
    """The providers of the candles on ``index``, most candles first."""
    if origin is None:
        return []
    names = origin[origin.index.isin(index) & (origin != "")]
    return list(names.value_counts().index)


def _neighbour(result: pd.DataFrame | None, origin: pd.Series | None, gap_start, gap_end) -> str | None:
    """The provider of the candle next to a head or tail gap (None: no candles yet, or unknown)."""
    if result is None or result.empty or origin is None:
        return None
    t = result.index[0] if result.index[0] >= gap_end else result.index[-1]
    name = origin.get(t, "")
    return name or None


def _difference(a: pd.DataFrame, b: pd.DataFrame) -> float | None:
    """Median relative difference of the closes both frames have (None: no common candle)."""
    common = a.index.intersection(b.index)
    if common.empty:
        return None
    ca, cb = a.loc[common, "close"], b.loc[common, "close"]
    ok = (ca > 0) & (cb > 0)
    return float((cb[ok] / ca[ok] - 1).abs().median()) if ok.any() else None


#: provider -> the name the apps show
SOURCE_NAMES = {"yfinance": "Yahoo", "eodhd": "EODHD", "alphavantage": "Alpha Vantage", "fmp": "FMP"}


def source_name(provider: str) -> str:
    """``ccxt:binance`` -> ``Binance``, ``yfinance`` -> ``Yahoo``."""
    if provider.startswith("ccxt:"):
        return provider[5:].capitalize()
    return SOURCE_NAMES.get(provider, provider)


def source_note(df: pd.DataFrame) -> str:
    """Where a frame's candles came from, for a status line: `` · data: Binance + Yahoo``, and where two sources
    disagree, by how much."""
    names = [source_name(p) for p in df.attrs.get("sources", [])]
    note = f" · data: {' + '.join(names)}" if names else ""
    for a, b, gap in df.attrs.get("disagree", []):
        note += f" · {source_name(a)} and {source_name(b)} differ by {gap:.1%} where they meet, check the chart"
    return note


def ratio_ohlc(a: pd.DataFrame, b: pd.DataFrame) -> pd.DataFrame:
    """Candles of the ratio ``a / b`` on the timestamps both have (stocks and crypto differ in calendar).
    Open and close are the ratios of the legs' opens and closes; high and low just bound the two."""
    idx = a.index.intersection(b.index)
    o, c = a["open"].loc[idx] / b["open"].loc[idx], a["close"].loc[idx] / b["close"].loc[idx]
    out = pd.DataFrame({"open": o, "high": pd.concat([o, c], axis=1).max(axis=1),
                        "low": pd.concat([o, c], axis=1).min(axis=1), "close": c})
    out.index.name = "timestamp"
    return out.replace([float("inf"), float("-inf")], float("nan")).dropna()


def _utc(ts) -> pd.Timestamp:
    ts = pd.Timestamp(ts)
    return ts.tz_localize("UTC") if ts.tzinfo is None else ts.tz_convert("UTC")


def _missing_ranges(df: pd.DataFrame | None, start, end, step) -> list[tuple[pd.Timestamp, pd.Timestamp]]:
    """Head/tail ranges not yet covered. Tolerates a few bars of slack (weekends, holidays, listing gaps)."""
    if df is None or df.empty:
        return [(start, end)]
    gaps = []
    slack = _slack(step)
    if df.index[0] - start > slack:
        gaps.append((start, df.index[0]))
    if end - df.index[-1] > slack:
        gaps.append((df.index[-1] + step, end))
    return gaps


def _slack(step) -> pd.Timedelta:
    return max(step * 3, pd.Timedelta(days=4))


def _adjusted(cached: pd.DataFrame, fresh: pd.DataFrame | None) -> bool:
    """Whether the providers now report a different close for the last complete cached candle."""
    if fresh is None or len(cached) < 2:
        return False
    t = cached.index[-2]
    if t not in fresh.index:
        return False
    old, new = float(cached["close"].iloc[-2]), float(fresh.loc[t, "close"])
    return old > 0 and abs(new / old - 1) > ADJUSTED
