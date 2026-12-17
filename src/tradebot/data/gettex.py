# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""gettex delayed trades (#382): free, 15 minutes delayed, by ISIN, for private use only.

gettex (Bayerische Börse) publishes every trade of its two market segments as one gzipped CSV
per 15-minute slot, under Art. 13 MiFIR, and keeps each file for at least 24 hours::

    {BASE_URL}/posttrade/posttrade.YYYYMMDD.HH.MM.{munc|mund}.csv.gz

``MUNC`` is the regulated market, ``MUND`` the open market (most stocks, ETFs and warrants).
The time in the name is the slot's end in UTC; the rows have no header and are
``ISIN,HH:MM:SS.ffffff,currency,price,quantity`` with the trade's UTC time inside the slot.
Rows with quantity 0 are no trades (thousands of them, one per instrument, mostly at the end
of a slot and in any currency) and are skipped, as are rows in another currency than euros.
The pre-trade files (``ISIN,time,currency,bid,bid size,ask,ask size``) are about 500 MB per
slot, so they are not used.

**Terms** (:data:`CONDITIONS_URL`): only a natural person, for their private purposes, may use
the data; they may not pass it on, nor use it for anyone else's commercial benefit;
downloading a file confirms that. So this stays off until the user switches it on in Settings
after reading the conditions (``[gettex] delayed_data = true``), each user's app downloads the
files itself, nothing goes through any server, and the price is named "gettex, 15 min delayed".

:class:`GettexCollector` downloads the files of the last 24 hours not read yet, keeps only the
trades of the ISINs of interest (the watchlists' and the portfolio's securities known only by
ISIN) and stores them as 1-minute and daily candles (:class:`GettexStore`, in the cache
folder's ``gettex/``). A file is streamed and decompressed row by row, one file at a time. As
the files only cover a day, there is no backfill: the history grows from the day it was
switched on. :class:`GettexProvider` serves those candles to the market data engine.
"""

from __future__ import annotations

import gzip
import io
import json
import logging
import math
from collections.abc import Callable, Iterable, Iterator
from contextlib import AbstractContextManager
from dataclasses import dataclass, field
from pathlib import Path
from typing import IO, NamedTuple

import numpy as np
import pandas as pd

from tradebot.config import load_config, os_cache_dir
from tradebot.core.models import AssetClass
from tradebot.core.timeframes import resample, to_timedelta
from tradebot.data.cache import DiskCache
from tradebot.data.providers import BaseDataProvider, DataUnavailable

log = logging.getLogger(__name__)

BASE_URL = "https://erdk.bayerische-boerse.de:8000/delayed-data/MUNC-MUND"
CONDITIONS_URL = "https://www.gettex.de/en/trading/delayed-data/"
MICS = ("munc", "mund")
SLOT = pd.Timedelta(minutes=15)
WINDOW = pd.Timedelta(hours=24)  #: how long a file stays up
#: a slot's file appears a minute or two after the slot ends; asked for only after this
PUBLISH_LAG = pd.Timedelta(minutes=3)
#: a file still missing this long after its slot ended won't come (no trading at night)
GIVE_UP = pd.Timedelta(hours=1)
CURRENCY = "EUR"  #: gettex trades in euros; rows in another currency are no trades of ours
TIME_ZONE = "Europe/Berlin"  #: a day's candle starts at local midnight, as Yahoo's and EODHD's
SOURCE = "gettex"  #: the provider name each candle is tagged with
LABEL = "gettex, 15 min delayed"  #: how the apps name the source next to the price
CONFIG_TABLE, CONFIG_KEY = "gettex", "delayed_data"
TIMEOUT = 30
AGG = {"open": "first", "high": "max", "low": "min", "close": "last", "volume": "sum"}


def enabled() -> bool:
    """Whether the user switched the gettex delayed data on (Settings; off by default)."""
    conf = load_config().get(CONFIG_TABLE, {})
    return isinstance(conf, dict) and conf.get(CONFIG_KEY) is True


def _enabled() -> bool:
    return enabled()  # looked up when asked, so a test can switch the setting off for all


def is_isin(symbol: str) -> bool:
    from tradebot.symbols import is_isin as check

    return check(symbol)


# -- file names -------------------------------------------------------------------------------
class Slot(NamedTuple):
    end: pd.Timestamp  #: the slot's end, UTC: the time in the file name
    mic: str

    @property
    def name(self) -> str:
        return f"posttrade.{self.end:%Y%m%d.%H.%M}.{self.mic}.csv.gz"

    @property
    def url(self) -> str:
        return f"{BASE_URL}/posttrade/{self.name}"


def slot_ends(now: pd.Timestamp, window: pd.Timedelta = WINDOW,
              lag: pd.Timedelta = PUBLISH_LAG) -> list[pd.Timestamp]:
    """The ends (UTC) of the slots whose files should be up at ``now``, oldest first."""
    now = _utc(now)
    end = (now - lag).floor(SLOT)
    out = []
    while end > now - window:
        out.append(end)
        end -= SLOT
    return out[::-1]


def slots(now: pd.Timestamp, window: pd.Timedelta = WINDOW,
          lag: pd.Timedelta = PUBLISH_LAG) -> list[Slot]:
    """The files of the last ``window`` that should be up at ``now`` (any time zone), oldest
    first, both segments of a slot side by side."""
    return [Slot(end, mic) for end in slot_ends(now, window, lag) for mic in MICS]


# -- parsing ----------------------------------------------------------------------------------
class Trade(NamedTuple):
    isin: str
    time: pd.Timestamp
    price: float
    quantity: float


@dataclass
class ParseStats:
    rows: int = 0
    kept: int = 0
    no_quantity: int = 0  #: quantity 0: no trade
    other_currency: int = 0
    bad: int = 0


def _parse_row(line: str, day: pd.Timestamp, slot_end: pd.Timestamp, stats: ParseStats
               ) -> Trade | None:
    parts = line.rstrip("\r\n").split(",")
    try:
        isin, clock, currency, price, quantity = parts
        px, qty = float(price), float(quantity)
        h, m, s = clock.split(":")
        offset = pd.Timedelta(hours=int(h), minutes=int(m), seconds=float(s))
    except ValueError:  # the wrong number of fields, or one that isn't a number
        stats.bad += 1
        return None
    finite = math.isfinite(px) and math.isfinite(qty)
    if not finite or px <= 0 or qty < 0 or not pd.Timedelta(0) <= offset < pd.Timedelta(days=1):
        stats.bad += 1
        return None
    if qty == 0:
        stats.no_quantity += 1
        return None
    if currency != CURRENCY:
        stats.other_currency += 1
        return None
    t = day + offset
    if t > slot_end:  # the slot ending at 00:00 holds the day before
        t -= pd.Timedelta(days=1)
    stats.kept += 1
    return Trade(isin, t, px, qty)


def parse_posttrade(lines: Iterable[str], slot_end: pd.Timestamp, isins: set[str] | None = None,
                    stats: ParseStats | None = None) -> Iterator[Trade]:
    """The trades in a post-trade file's ``lines``, of ``isins`` only (None: all). The rows hold
    the time of day only: the date is the slot's, a day earlier for a time after the slot's end.
    Rows that don't parse are counted in ``stats`` and skipped."""
    stats = stats if stats is not None else ParseStats()
    slot_end = _utc(slot_end)
    day = slot_end.normalize()
    for line in lines:
        stats.rows += 1
        if isins is not None and line[:12] not in isins:
            continue
        trade = _parse_row(line, day, slot_end, stats)
        if trade is not None:
            yield trade


def minute_candles(trades: Iterable[Trade]) -> dict[str, pd.DataFrame]:
    """1-minute candles per ISIN from trades in any order: open is the minute's first trade."""
    by_isin: dict[str, list[Trade]] = {}
    for t in trades:
        by_isin.setdefault(t.isin, []).append(t)
    out = {}
    for isin, rows in by_isin.items():
        rows.sort(key=lambda t: t.time)
        df = pd.DataFrame({"price": [t.price for t in rows], "volume": [t.quantity for t in rows]},
                          index=pd.DatetimeIndex([t.time for t in rows]))
        g = df.groupby(df.index.floor("1min"))
        candles = pd.DataFrame({"open": g["price"].first(), "high": g["price"].max(),
                                "low": g["price"].min(), "close": g["price"].last(),
                                "volume": g["volume"].sum()})
        candles.index.name = "timestamp"
        out[isin] = candles
    return out


def _by_key(df: pd.DataFrame, key: pd.DatetimeIndex) -> pd.DataFrame:
    out = df.groupby(key).agg(AGG)
    out.index.name = "timestamp"
    return out


def daily_candles(minutes: pd.DataFrame) -> pd.DataFrame:
    """Daily candles from 1-minute ones, a day from the local midnight (:data:`TIME_ZONE`)."""
    if minutes.empty:
        return minutes
    return _by_key(minutes, minutes.index.tz_convert(TIME_ZONE).normalize().tz_convert("UTC"))


def merge_candles(old: pd.DataFrame | None, new: pd.DataFrame) -> pd.DataFrame:
    """``new`` candles added to ``old``; a candle both have (a minute traded in both segments)
    is combined, ``old`` holding the earlier trades."""
    if old is None or old.empty:
        return new.sort_index()
    both = old.index.intersection(new.index)
    out = new.combine_first(old)
    if len(both):
        a, b = old.loc[both], new.loc[both]
        out.loc[both, "open"] = a["open"]
        out.loc[both, "high"] = np.maximum(a["high"], b["high"])
        out.loc[both, "low"] = np.minimum(a["low"], b["low"])
        out.loc[both, "close"] = b["close"]
        out.loc[both, "volume"] = a["volume"] + b["volume"]
    return out.sort_index()


# -- storage ----------------------------------------------------------------------------------
class GettexStore:
    """The collected candles (``ohlc/<ISIN>/1m.npz`` and ``1d.npz``, the cache's format) and
    which file was read for which ISINs (``state.json``), in the cache folder's ``gettex/``.
    The candles can't be downloaded again after a day, so the cache's cleanup and Clear buttons
    leave this folder alone."""

    def __init__(self, folder: Path | None = None):
        self.folder = Path(folder) if folder is not None else os_cache_dir() / "gettex"
        self.cache = DiskCache(self.folder, max_mb=1e9)

    @property
    def state_path(self) -> Path:
        return self.folder / "state.json"

    def state(self) -> dict:
        try:
            data = json.loads(self.state_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            data = {}
        data = data if isinstance(data, dict) else {}
        files = data.get("files")
        interest = data.get("interest")
        return {"files": files if isinstance(files, dict) else {},
                "interest": interest if isinstance(interest, list) else []}

    def save_state(self, state: dict) -> None:
        try:
            self.folder.mkdir(parents=True, exist_ok=True)
            tmp = self.state_path.with_name("state.json.tmp")
            tmp.write_text(json.dumps(state, sort_keys=True), encoding="utf-8")
            tmp.replace(self.state_path)
        except OSError as exc:
            log.warning("could not save %s: %s", self.state_path, exc)

    def interest(self) -> list[str]:
        """The ISINs the last portfolio load named, so a start collects them at once."""
        return [i for i in self.state()["interest"] if isinstance(i, str)]

    def remember_interest(self, isins: Iterable[str]) -> None:
        state = self.state()
        state["interest"] = sorted({i for i in isins if is_isin(i)})
        self.save_state(state)

    def add(self, isin: str, minutes: pd.DataFrame) -> None:
        """Merge new 1-minute candles of ``isin``; rebuild the daily candles of the days touched."""
        if minutes.empty:
            return
        stored = self.cache.load(isin, "1m")
        merged = merge_candles(stored[0] if stored else None, minutes)
        self.cache.save(isin, "1m", merged, origin=pd.Series(SOURCE, index=merged.index))
        days = daily_candles(merged)
        new_days = days.loc[days.index.isin(daily_candles(minutes).index)]
        old = self.cache.load(isin, "1d")
        daily = new_days.combine_first(old[0]) if old else new_days
        self.cache.save(isin, "1d", daily, origin=pd.Series(SOURCE, index=daily.index))

    def candles(self, isin: str, timeframe: str) -> pd.DataFrame | None:
        """Candles of ``isin``: intraday ones from the minutes, longer ones from the days."""
        if to_timedelta(timeframe) < pd.Timedelta(days=1):
            stored = self.cache.load(isin, "1m")
            if stored is None:
                return None
            return stored[0] if timeframe == "1m" else resample(stored[0], timeframe)
        stored = self.cache.load(isin, "1d")
        if stored is None:
            return None
        days = stored[0]
        if timeframe == "1d":
            return days
        local = days.index.tz_convert(TIME_ZONE)
        if timeframe == "1w":  # from the local Monday, as Yahoo's and EODHD's weeks
            key = (local - pd.to_timedelta(local.day_of_week, unit="D")).normalize()
        else:  # 1mo
            key = pd.DatetimeIndex([d.replace(day=1) for d in local.normalize()])
        return _by_key(days, key.tz_convert("UTC"))


# -- downloading ------------------------------------------------------------------------------
class FileMissingError(Exception):
    """The file isn't there (not yet, or no trading in that slot)."""


class _Closing(AbstractContextManager):
    def __init__(self, response):
        self.response = response

    def __enter__(self):
        return self.response.raw

    def __exit__(self, *exc):
        self.response.close()


def _open_url(url: str) -> AbstractContextManager[IO[bytes]]:
    """The file's raw (still gzipped) bytes as a stream, so it is never held in memory whole."""
    import requests

    from tradebot.data.market import USER_AGENT

    r = requests.get(url, headers={"User-Agent": USER_AGENT}, timeout=TIMEOUT, stream=True)
    if r.status_code != 200:
        r.close()
        if r.status_code == 404:
            raise FileMissingError(url)
        raise OSError(f"HTTP {r.status_code}")
    return _Closing(r)


@dataclass
class SyncResult:
    files: int = 0  #: files downloaded and read
    missing: int = 0  #: files not there (yet)
    trades: int = 0  #: trades kept
    isins: set[str] = field(default_factory=set)  #: ISINs that got trades
    error: str | None = None  #: why the run stopped early (offline, a server error)
    stats: ParseStats = field(default_factory=ParseStats)


class GettexCollector:
    """Fetches the files of the last 24 hours not yet read for the ISINs of interest, one at a
    time. ``open_url(url)`` returns a context manager over a file's raw bytes and raises
    :class:`FileMissingError` for a missing file (default: a streamed HTTP GET). ``is_enabled``
    is the opt-in (default: the setting): while it's off, nothing is downloaded."""

    def __init__(self, store: GettexStore | None = None,
                 open_url: Callable[[str], AbstractContextManager[IO[bytes]]] | None = None,
                 is_enabled: Callable[[], bool] | None = None):
        self.store = store or GettexStore()
        self.open_url = open_url or _open_url
        self.is_enabled = is_enabled or _enabled

    def sync(self, isins: Iterable[str], now: pd.Timestamp | None = None) -> SyncResult:
        """Catch up: read every file of the last 24 hours that wasn't read for all of ``isins``
        (other symbols are ignored), for the ISINs it wasn't read for. A file still missing long
        after its slot (night, holiday) is not asked for again; any other failure stops the run,
        and the next run takes it up from there."""
        result = SyncResult()
        wanted = {i.strip().upper() for i in isins if isinstance(i, str) and is_isin(i)}
        if not wanted or not self.is_enabled():
            return result
        now = _utc(now) if now is not None else pd.Timestamp.now(tz="UTC")
        state = self.store.state()
        for end in slot_ends(now):
            read = self._slot(end, wanted, state["files"], now, result)
            for name, got in read.items():
                state["files"][name] = sorted(set(state["files"].get(name, ())) | got)
            if read:  # after the candles were stored: a crash never reads a file twice
                self._save(state, now)
            if result.error:
                break
        self._save(state, now)
        return result

    def _slot(self, end: pd.Timestamp, wanted: set[str], done: dict, now: pd.Timestamp,
              result: SyncResult) -> dict[str, set[str]]:
        """Read one slot's files (both segments) for the ISINs not read yet and store the candles.
        Returns the files read (or given up on) and for which ISINs."""
        trades: list[Trade] = []
        read: dict[str, set[str]] = {}
        for mic in MICS:
            slot = Slot(end, mic)
            need = wanted - set(done.get(slot.name, ()))
            if not need:
                continue
            try:
                with self.open_url(slot.url) as raw:
                    trades.extend(self._read(raw, end, need, result.stats))
            except FileMissingError:
                result.missing += 1
                if now - end > GIVE_UP:
                    read[slot.name] = need
                continue
            except Exception as exc:  # offline, a server error, a broken file: resume next time
                result.error = f"{slot.name}: {exc}"
                log.info("gettex: stopped at %s: %s", slot.name, exc)
                return {}  # this slot's other segment is read again next time, so keep neither
            result.files += 1
            read[slot.name] = need
        for isin, candles in minute_candles(trades).items():
            self.store.add(isin, candles)
            result.isins.add(isin)
        result.trades += len(trades)
        return read

    def _save(self, state: dict, now: pd.Timestamp) -> None:
        state["files"] = {n: v for n, v in state["files"].items() if _recent(n, now)}
        self.store.save_state(state)

    @staticmethod
    def _read(raw: IO[bytes], slot_end: pd.Timestamp, isins: set[str], stats: ParseStats
              ) -> list[Trade]:
        """The trades of ``isins`` in one gzipped file, decompressed as it streams in."""
        with gzip.GzipFile(fileobj=raw) as gz, \
                io.TextIOWrapper(gz, encoding="ascii", errors="replace") as text:
            return list(parse_posttrade(text, slot_end, isins, stats))


def _recent(name: str, now: pd.Timestamp) -> bool:
    """Whether a file's slot is still within the 24 hours files stay up (an hour to spare)."""
    try:
        stamp = pd.to_datetime(name.split(".", 1)[1][:14], format="%Y%m%d.%H.%M")
    except (IndexError, ValueError):
        return False
    return now - pd.Timestamp(stamp, tz="UTC") <= WINDOW + pd.Timedelta(hours=1)


def isins_of_interest(*symbol_lists: Iterable[str]) -> list[str]:
    """The ISINs among the symbols (watchlists, holdings): securities no ticker was found for."""
    return list(dict.fromkeys(s.strip().upper() for lst in symbol_lists for s in lst
                              if isinstance(s, str) and is_isin(s)))


# -- provider ---------------------------------------------------------------------------------
class GettexProvider(BaseDataProvider):
    """The collected gettex candles of an ISIN (no network: :class:`GettexCollector` fetches).
    Off until the user opts in."""

    name = SOURCE
    asset_classes = frozenset({AssetClass.STOCK})
    timeframes = frozenset({"1m", "5m", "15m", "30m", "1h", "2h", "4h", "1d", "1w", "1mo"})

    def __init__(self, store: GettexStore | None = None,
                 is_enabled: Callable[[], bool] | None = None):
        self._store = store
        self.is_enabled = is_enabled or _enabled

    @property
    def store(self) -> GettexStore:
        if self._store is None:
            self._store = GettexStore()
        return self._store

    def supports(self, asset_class, timeframe):
        return (timeframe in self.timeframes and super().supports(asset_class, timeframe)
                and self.is_enabled())

    def fetch(self, symbol, timeframe, start, end):
        if not is_isin(symbol):
            raise DataUnavailable(f"{SOURCE}: only securities known by ISIN")
        df = self.store.candles(symbol.upper(), timeframe)
        if df is None or df.empty:
            raise DataUnavailable(f"{SOURCE}: nothing collected for {symbol} yet")
        df = df[(df.index >= start) & (df.index < end)]
        if df.empty:
            raise DataUnavailable(f"{SOURCE}: nothing collected for {symbol} in that range")
        return df


def _utc(ts) -> pd.Timestamp:
    ts = pd.Timestamp(ts)
    return ts.tz_localize("UTC") if ts.tzinfo is None else ts.tz_convert("UTC")
