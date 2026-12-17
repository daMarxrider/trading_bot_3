# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""gettex delayed trades (#382): free, 15 minutes delayed, by ISIN, for private use only.

gettex (Bayerische Börse) publishes every trade of its two market segments as one gzipped CSV
per 15-minute slot, under Art. 13 MiFIR, and keeps each file for at least 24 hours::

    {BASE_URL}/posttrade/posttrade.YYYYMMDD.HH.MM.{munc|mund}.csv.gz

``MUNC`` is the regulated market, ``MUND`` the open market (most stocks, ETFs and warrants).
The time in the name is the slot's end in UTC; the rows have no header and are
``ISIN,HH:MM:SS.ffffff,currency,price,quantity`` with the trade's UTC time inside the slot.
There are no files at night (about 22:00 to 05:15 UTC). Rows with quantity 0 are skipped:
thousands of them, one per instrument, mostly at the end of a slot and in any currency, at
prices near the trades; what they are is an open question. Rows in another currency than euros
are skipped too. The pre-trade files (``ISIN,time,currency,bid,bid size,ask,ask size``) are
about 500 MB per slot, so they are not used: a security only gets a price on the days it trades.

**Terms** (:data:`CONDITIONS_URL`): only a natural person, for their private purposes, may use
the data; they may not pass it on, nor use it for anyone else's commercial benefit;
downloading a file confirms that. So this stays off until the user switches it on in Settings
after reading the conditions (``[gettex] delayed_data = true``), each user's app downloads the
files itself, nothing goes through any server, and the price is named "gettex, 15 min delayed".

:class:`GettexCollector` downloads the files of the last 24 hours not read yet, keeps only the
trades of the ISINs of interest (the watchlists' and the portfolio's securities known only by
ISIN) and stores them as 1-minute and daily candles (:class:`GettexStore`, in the data folder's
``gettex/``: unlike the cache, this history can't be downloaded again). A file is streamed and
decompressed row by row, one file at a time. Storing a file's trades replaces what an earlier
read of the same file stored, so reading a file twice (a crash before the state was saved)
counts nothing twice. As the files only cover a day, there is no backfill: the history grows
from the day it was switched on. :class:`GettexProvider` serves the candles to the engine.
"""

from __future__ import annotations

import gzip
import io
import json
import logging
import math
import os
import sys
import threading
import time
import uuid
import zlib
from collections.abc import Callable, Iterable, Iterator
from contextlib import AbstractContextManager, suppress
from dataclasses import dataclass, field
from itertools import chain
from pathlib import Path
from typing import IO, NamedTuple

import numpy as np
import pandas as pd

from tradebot.config import load_config, os_data_dir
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
#: a missing file is asked for again after this, doubling up to :data:`MAX_BACKOFF`
BACKOFF = pd.Timedelta(minutes=15)
MAX_BACKOFF = pd.Timedelta(hours=2)
#: a row this far after its slot's end belongs to the day before (the slot ending at 00:00)
DAY_BEFORE = pd.Timedelta(hours=1)
CURRENCY = "EUR"  #: gettex trades in euros; rows in another currency are no trades of ours
TIME_ZONE = "Europe/Berlin"  #: a day's candle starts at local midnight, as Yahoo's and EODHD's
SOURCE = "gettex"  #: the provider name each candle is tagged with
LABEL = "gettex, 15 min delayed"  #: how the apps name the source next to the price
CONFIG_TABLE, CONFIG_KEY = "gettex", "delayed_data"
TIMEOUT = (10, 20)  #: connect, read (seconds)
PAUSE = 0.2  #: seconds between two requests
THROTTLED = pd.Timedelta(hours=1)  #: no requests after an HTTP 429 without Retry-After
REFUSED = pd.Timedelta(hours=6)  #: no requests after an HTTP 401 or 403
#: a run stops after this many files in a row were missing or unusable (it resumes next time)
MAX_IN_A_ROW = 16
MAX_REJECTED_IN_A_ROW = 3
#: times a missing file is asked for: a slot in trading hours (a late file), one outside them
TRIES_IN_HOURS, TRIES_OUTSIDE = 3, 1
#: gettex's trading hours, Monday to Friday in local time (certificates 8:00 to 22:00)
OPEN, CLOSE = pd.Timedelta(hours=7, minutes=30), pd.Timedelta(hours=23)
LOCK_STALE = 600.0  #: seconds after which another app's lock counts as left behind
ENABLED_FOR = 5.0  #: seconds the provider trusts its last look at the setting
AGG = {"open": "first", "high": "max", "low": "min", "close": "last", "volume": "sum"}


def enabled() -> bool:
    """Whether the user switched the gettex delayed data on (Settings; off by default). Only a
    TOML ``true`` counts."""
    conf = load_config().get(CONFIG_TABLE, {})
    return isinstance(conf, dict) and conf.get(CONFIG_KEY) is True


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


def slot_of(name: str) -> pd.Timestamp | None:
    """A file name's slot end (UTC); None for anything else."""
    try:
        return pd.Timestamp(pd.to_datetime(name.split(".", 1)[1][:14], format="%Y%m%d.%H.%M"),
                            tz="UTC")
    except (IndexError, ValueError):
        return None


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

    def add(self, other: ParseStats) -> None:
        for k in ("rows", "kept", "no_quantity", "other_currency", "bad"):
            setattr(self, k, getattr(self, k) + getattr(other, k))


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
    if t - slot_end > DAY_BEFORE:  # the slot ending at 00:00 holds the evening before
        t -= pd.Timedelta(days=1)
    elif t >= slot_end:  # just after its slot (not seen in the files): kept in its slot's last
        t = slot_end - pd.Timedelta(microseconds=1)  # minute, so each minute is one file's
    stats.kept += 1
    return Trade(isin, t, px, qty)


def parse_posttrade(lines: Iterable[str], slot_end: pd.Timestamp, isins: set[str] | None = None,
                    stats: ParseStats | None = None) -> Iterator[Trade]:
    """The trades in a post-trade file's ``lines``, of ``isins`` only (None: all). The rows hold
    the time of day only: the date is the slot's, a day earlier for a time well after the slot's
    end. Rows that don't parse are counted in ``stats`` and skipped."""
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


def _local_days(index: pd.DatetimeIndex) -> pd.DatetimeIndex:
    """Each time's local midnight (:data:`TIME_ZONE`), in UTC."""
    return index.tz_convert(TIME_ZONE).normalize().tz_convert("UTC")


def daily_candles(minutes: pd.DataFrame) -> pd.DataFrame:
    """Daily candles from 1-minute ones, a day from the local midnight (:data:`TIME_ZONE`)."""
    if minutes.empty:
        return minutes
    return _by_key(minutes, _local_days(minutes.index))


def merge_candles(a: pd.DataFrame | None, b: pd.DataFrame | None) -> pd.DataFrame | None:
    """Two segments' candles as one series; a minute traded in both is combined (open from the
    first, close from the second: within a minute the order across segments is unknown)."""
    if a is None or a.empty:
        return b
    if b is None or b.empty:
        return a
    both = a.index.intersection(b.index)
    out = b.combine_first(a)
    if len(both):
        x, y = a.loc[both], b.loc[both]
        out.loc[both, "open"] = x["open"]
        out.loc[both, "high"] = np.maximum(x["high"], y["high"])
        out.loc[both, "low"] = np.minimum(x["low"], y["low"])
        out.loc[both, "volume"] = x["volume"] + y["volume"]
    return out.sort_index()


# -- storage ----------------------------------------------------------------------------------
class StoreLockedError(RuntimeError):
    """Another tradebot is collecting into the same folder."""


class GettexStore:
    """The collected candles and what was read, in the data folder's ``gettex/``:

    * ``ohlc/<ISIN>/1m-munc.npz`` and ``1m-mund.npz``: each segment's 1-minute candles, and
      ``1d.npz`` the daily ones of both (the cache's format, :class:`DiskCache`, which here never
      deletes a file it can't read: an unreadable one is moved aside and logged);
    * ``files.json``: which file was read for which ISINs, which ones won't come, and when to ask
      again for one that was missing; ``interest.json``: the ISINs the last portfolio load named.
    """

    def __init__(self, folder: Path | None = None):
        self.folder = Path(folder) if folder is not None else os_data_dir() / "gettex"
        self.cache = DiskCache(self.folder, max_mb=1e9, strict=True)
        self._token = f"{os.getpid()}-{uuid.uuid4().hex[:8]}"  #: this store's lock

    # -- state --------------------------------------------------------------------------------
    def _read_json(self, name: str) -> dict:
        try:
            data = json.loads((self.folder / name).read_text(encoding="utf-8"))
        except FileNotFoundError:
            return {}
        except (OSError, ValueError) as exc:
            log.warning("gettex: ignoring unreadable %s: %s", name, exc)
            return {}
        return data if isinstance(data, dict) else {}

    def _write_json(self, name: str, data: dict) -> None:
        try:
            self.folder.mkdir(parents=True, exist_ok=True)
            tmp = self.folder / f"{name}.tmp"
            tmp.write_text(json.dumps(data, sort_keys=True), encoding="utf-8")
            tmp.replace(self.folder / name)
        except OSError as exc:
            log.warning("gettex: could not save %s: %s", name, exc)

    def files(self) -> dict:
        """``{"read": {file: [ISIN, ...]}, "gone": [file, ...], "missing": {file: {"tries": n,
        "next": iso time}}, "pause_until": iso time or None}``."""
        data = self._read_json("files.json")
        read = data.get("read") if isinstance(data.get("read"), dict) else {}
        gone = data.get("gone") if isinstance(data.get("gone"), list) else []
        missing = data.get("missing") if isinstance(data.get("missing"), dict) else {}
        pause = data.get("pause_until") if isinstance(data.get("pause_until"), str) else None
        return {"read": {k: list(v) for k, v in read.items() if isinstance(v, list)},
                "gone": [g for g in gone if isinstance(g, str)],
                "missing": {k: v for k, v in missing.items() if isinstance(v, dict)},
                "pause_until": pause}

    def save_files(self, files: dict, now: pd.Timestamp) -> None:
        """Save ``files`` merged with what is on disk (what was read stays read), without the
        files older than the 24 hours they stay up."""
        disk = self.files()
        read = disk["read"]
        for name, isins in files["read"].items():
            read[name] = sorted(set(read.get(name, ())) | set(isins))
        gone = set(disk["gone"]) | set(files["gone"])
        keep = _recent_filter(now)
        pauses = [p for p in (disk["pause_until"], files.get("pause_until")) if p]
        self._write_json("files.json", {
            "read": {k: v for k, v in read.items() if keep(k)},
            "gone": sorted(g for g in gone if keep(g)),
            "missing": {k: v for k, v in files["missing"].items() if keep(k) and k not in gone},
            "pause_until": max(pauses, key=pd.Timestamp) if pauses else None})

    def interest(self) -> list[str]:
        """The ISINs the last portfolio load named, so a start collects them at once."""
        found = self._read_json("interest.json").get("isins")
        return [i for i in found if isinstance(i, str)] if isinstance(found, list) else []

    def remember_interest(self, isins: Iterable[str]) -> None:
        self._write_json("interest.json", {"isins": sorted({i for i in isins if is_isin(i)})})

    # -- one tradebot at a time ---------------------------------------------------------------
    @property
    def lock_path(self) -> Path:
        return self.folder / "collect.lock"

    def lock(self) -> None:
        """Take the folder for a collection run; :class:`StoreLockedError` while another app has
        it. The lock names its holder's process; it is taken over when that process is gone or
        the lock wasn't refreshed for :data:`LOCK_STALE` (an app that hangs)."""
        self.folder.mkdir(parents=True, exist_ok=True)
        try:
            fd = os.open(self.lock_path, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
        except FileExistsError:
            self._take_over()
            return
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(self._token)

    def _take_over(self) -> None:
        try:
            holder = self.lock_path.read_text(encoding="utf-8")
            age = time.time() - self.lock_path.stat().st_mtime
        except OSError:
            holder, age = "", LOCK_STALE
        if age < LOCK_STALE and _alive(holder):
            raise StoreLockedError(f"held by process {holder.split('-')[0] or '?'}")
        tmp = self.folder / f"collect.lock.{self._token}"
        tmp.write_text(self._token, encoding="utf-8")
        tmp.replace(self.lock_path)  # atomic; two apps taking over: the later one wins
        time.sleep(0.05)
        try:
            ours = self.lock_path.read_text(encoding="utf-8") == self._token
        except OSError:
            ours = False
        if not ours:
            raise StoreLockedError("another app took it over first")

    def touch_lock(self) -> None:
        with suppress(OSError):
            os.utime(self.lock_path)

    def unlock(self) -> None:
        """Give the lock back, if it is still ours."""
        try:
            if self.lock_path.read_text(encoding="utf-8") == self._token:
                self.lock_path.unlink(missing_ok=True)
        except OSError:
            pass

    # -- candles ------------------------------------------------------------------------------
    def _load(self, isin: str, timeframe: str) -> pd.DataFrame | None:
        """A stored series; an unreadable file is moved aside (kept for a look), not deleted."""
        try:
            stored = self.cache.load(isin, timeframe)
        except Exception as exc:
            path = self.cache.path(isin, timeframe)
            aside = path.with_name(f"{path.name}.unreadable-{int(time.time())}")
            log.warning("gettex: %s is unreadable (%s), moved to %s", path, exc, aside.name)
            with suppress(OSError):
                path.replace(aside)
            return None
        return stored[0] if stored else None

    def _save(self, isin: str, timeframe: str, df: pd.DataFrame) -> None:
        self.cache.save(isin, timeframe, df, origin=pd.Series(SOURCE, index=df.index))

    def add_file(self, isin: str, slot: Slot, minutes: pd.DataFrame) -> None:
        """Store one file's 1-minute candles of ``isin``. They replace whatever an earlier read of
        that file stored (its slot's minutes in its segment), so a file read twice counts once.
        The daily candles of the days touched are rebuilt from both segments. A failed write
        raises (:class:`OSError`): the file is then not marked read.

        Known limit: a stored minute outside the file's slot (none is: rows are kept in their
        slot, see :func:`_parse_row`) would be combined with a re-read's, not replaced, so after
        a crash between storing and marking the file read its trades could count twice."""
        start = slot.end - SLOT
        old = self._load(isin, f"1m-{slot.mic}")
        if old is not None:
            old = old[~((old.index >= start) & (old.index < slot.end))]
        series = merge_candles(old, minutes)
        if series is None or series.empty:
            return
        self._save(isin, f"1m-{slot.mic}", series)
        days = _local_days(pd.DatetimeIndex([start, *minutes.index]))
        self._rebuild_days(isin, days)

    def _rebuild_days(self, isin: str, days: pd.DatetimeIndex) -> None:
        both = self.minutes(isin)
        if both is None or both.empty:
            return
        fresh = daily_candles(both)
        fresh = fresh[fresh.index.isin(days)]
        old = self._load(isin, "1d")
        if old is not None:
            old = old[~old.index.isin(days)]
        daily = fresh if old is None or old.empty else pd.concat([old, fresh]).sort_index()
        if not daily.empty:
            self._save(isin, "1d", daily)

    def minutes(self, isin: str) -> pd.DataFrame | None:
        """Both segments' 1-minute candles as one series."""
        return merge_candles(*(self._load(isin, f"1m-{mic}") for mic in MICS))

    def candles(self, isin: str, timeframe: str) -> pd.DataFrame | None:
        """Candles of ``isin``: intraday ones from the minutes, longer ones from the days."""
        if to_timedelta(timeframe) < pd.Timedelta(days=1):
            minutes = self.minutes(isin)
            if minutes is None:
                return None
            return minutes if timeframe == "1m" else resample(minutes, timeframe)
        days = self._load(isin, "1d")
        if days is None or timeframe == "1d":
            return days
        local = days.index.tz_convert(TIME_ZONE)
        if timeframe == "1w":  # from the local Monday, as Yahoo's and EODHD's weeks
            key = (local - pd.to_timedelta(local.day_of_week, unit="D")).normalize()
        else:  # 1mo
            key = pd.DatetimeIndex([d.replace(day=1) for d in local.normalize()])
        return _by_key(days, key.tz_convert("UTC"))


# -- downloading ------------------------------------------------------------------------------
class FileMissingError(Exception):
    """HTTP 404: the file isn't there (not yet, no trading in that slot, or the server is down)."""


class FileRejectedError(Exception):
    """The file can't be used this time (a broken gzip, no row that parses, a 4xx other than
    those below): it is skipped and asked for again at the next run."""


class ServerError(OSError):
    """HTTP 5xx: the run stops and the next one takes it up."""


class BackOffError(OSError):
    """The server asks us to stop (HTTP 429, 401 or 403): the run stops and no request goes out
    for ``wait``."""

    def __init__(self, message: str, wait: pd.Timedelta):
        super().__init__(message)
        self.wait = wait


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
    if r.status_code == 200:
        return _Closing(r)
    r.close()
    if r.status_code == 404:
        raise FileMissingError(url)
    if r.status_code == 429:
        raise BackOffError("HTTP 429", retry_after(r.headers.get("Retry-After"), THROTTLED))
    if r.status_code in (401, 403):
        raise BackOffError(f"HTTP {r.status_code}", REFUSED)
    if r.status_code >= 500:
        raise ServerError(f"HTTP {r.status_code}")
    raise FileRejectedError(f"HTTP {r.status_code}")


def retry_after(value: str | None, default: pd.Timedelta) -> pd.Timedelta:
    """A Retry-After header (seconds or an HTTP date) as a wait, at least a minute, at most a day;
    ``default`` without one."""
    if not value:
        return default
    try:
        wait = pd.Timedelta(seconds=int(value))
    except ValueError:
        from email.utils import parsedate_to_datetime

        try:
            wait = pd.Timestamp(parsedate_to_datetime(value)) - pd.Timestamp.now(tz="UTC")
        except (TypeError, ValueError):
            return default
    return min(max(wait, pd.Timedelta(minutes=1)), pd.Timedelta(days=1))


@dataclass
class SyncResult:
    files: int = 0  #: files downloaded and read
    missing: int = 0  #: files not there (yet)
    skipped: int = 0  #: files that couldn't be used this time (asked for again next run)
    trades: int = 0  #: trades kept
    isins: set[str] = field(default_factory=set)  #: ISINs that got trades
    error: str | None = None  #: why the run stopped early (offline, a server error, switched off)
    stats: ParseStats = field(default_factory=ParseStats)


#: a broken or cut-off gzip, or text that isn't ASCII
_BROKEN = (gzip.BadGzipFile, EOFError, zlib.error, UnicodeDecodeError)


@dataclass
class _Run:
    """One catch-up's bookkeeping: what it read, what was missing, the streaks that stop it."""

    files: dict
    done: dict = field(default_factory=dict)  #: what earlier runs read
    absent: list[Slot] = field(default_factory=list)
    newest_ok: pd.Timestamp | None = None
    missing_in_a_row: int = 0
    rejected_in_a_row: int = 0

    def __post_init__(self):
        self.done, self.files["read"] = self.files["read"], {}  # only this run's: saving merges

    def need(self, slot: Slot, wanted: set[str], now: pd.Timestamp) -> set[str]:
        """The ISINs to read ``slot`` for: none when it was read (by an earlier run or this one),
        given up, or waiting after it was missing."""
        if slot.name in self.files["read"] or not self.due(slot, now):
            return set()
        return wanted - set(self.done.get(slot.name, ()))

    def due(self, slot: Slot, now: pd.Timestamp) -> bool:
        """Whether to ask for a file: not given up, and not waiting after it was missing."""
        return slot.name not in self.files["gone"] and _due(self.files["missing"], slot, now)

    def count(self, slot: Slot, outcome, result: SyncResult) -> bool:
        """Note a file's outcome; True when the run must stop."""
        if outcome == "read":
            self.newest_ok, self.missing_in_a_row, self.rejected_in_a_row = slot.end, 0, 0
        elif outcome == "missing":
            self.absent.append(slot)
            # no file at night, at weekends, or before a newer one that was there (the server
            # works: no trading then) is no sign of trouble
            if in_trading_hours(slot.end) and (self.newest_ok is None or slot.end > self.newest_ok):
                self.missing_in_a_row += 1
        elif outcome == "skipped":
            self.rejected_in_a_row += 1
        else:  # an error, or the server asked us to wait
            return True
        if self.missing_in_a_row >= MAX_IN_A_ROW or self.rejected_in_a_row >= MAX_REJECTED_IN_A_ROW:
            result.error = "too many files in a row missing or unusable: the rest next time"
            return True
        return False

    def settle(self, now: pd.Timestamp) -> None:
        """The missing files. Given up: when a newer slot was there (the server works), and a
        slot outside trading hours after one try. A slot in trading hours is asked for again,
        waiting longer each time; after :data:`TRIES_IN_HOURS` tries it is parked until a newer
        file arrives (it may have been an outage, or a holiday), then asked once more."""
        missing = self.files["missing"]
        for slot in self.absent:
            entry = _backoff(missing.get(slot.name), now)
            if (self.newest_ok is not None and slot.end < self.newest_ok) \
                    or not in_trading_hours(slot.end):
                self.files["gone"].append(slot.name)
                missing.pop(slot.name, None)
            else:
                missing[slot.name] = {**entry, "parked": entry["tries"] >= TRIES_IN_HOURS}
        if self.newest_ok is None:
            return
        for name, entry in missing.items():  # the server works again: one more look
            end = slot_of(name)
            if entry.get("parked") and end is not None and end < self.newest_ok:
                missing[name] = {**entry, "parked": False, "next": now.isoformat()}


class GettexCollector:
    """Fetches the files of the last 24 hours not yet read for the ISINs of interest, one at a
    time. ``open_url(url)`` returns a context manager over a file's raw bytes and raises
    :class:`FileMissingError`, :class:`FileRejectedError` or :class:`ServerError` (default: a
    streamed HTTP GET). ``is_enabled`` is the opt-in (default: the setting), checked before every
    slot: while it's off, nothing is downloaded. :meth:`stop` ends a run at the next file."""

    def __init__(self, store: GettexStore | None = None,
                 open_url: Callable[[str], AbstractContextManager[IO[bytes]]] | None = None,
                 is_enabled: Callable[[], bool] | None = None, pause: float = PAUSE):
        self.store = store or GettexStore()
        self.open_url = open_url or _open_url
        self.is_enabled = is_enabled or enabled
        self.pause = pause
        self._stop = threading.Event()

    def stop(self) -> None:
        """End the running and any later run (the app is closing)."""
        self._stop.set()

    def sync(self, isins: Iterable[str], now: pd.Timestamp | None = None) -> SyncResult:
        """Catch up: read every file of the last 24 hours that wasn't read for all of ``isins``
        (other symbols are ignored), for the ISINs it wasn't read for.

        A missing file (404) is given up when this run read a newer slot (the server works, that
        slot had no trading), or after :data:`TRIES_IN_HOURS` tries for a slot in gettex's
        trading hours, waiting longer each time (:data:`BACKOFF`), and after one try for a slot
        outside them (nights, weekends). A file that can't be used is skipped and asked for again
        next run. A connection error, HTTP 5xx, :data:`MAX_IN_A_ROW` missing files or
        :data:`MAX_REJECTED_IN_A_ROW` unusable ones in a row stop the run; the next one resumes
        there. HTTP 429, 401 and 403 stop it and pause the collector (:class:`BackOffError`)."""
        result = SyncResult()
        wanted = {i.strip().upper() for i in isins if isinstance(i, str) and is_isin(i)}
        if not wanted or self._stop.is_set() or not self.is_enabled():
            return result
        now = _utc(now) if now is not None else pd.Timestamp.now(tz="UTC")
        paused = self.store.files().get("pause_until")
        if paused and now < pd.Timestamp(paused):
            result.error = f"paused until {paused}: the server asked us to wait"
            return result
        try:
            self.store.lock()
        except StoreLockedError as exc:
            result.error = f"another tradebot is collecting ({exc})"
            log.info("gettex: catch-up skipped: %s", result.error)
            return result
        try:
            self._run(wanted, now, result)
        finally:
            self.store.unlock()
        return result

    def _run(self, wanted: set[str], now: pd.Timestamp, result: SyncResult) -> None:
        run, todo = _Run(self.store.files()), slots(now)
        probed = False
        for i, slot in enumerate(todo):
            if self._stop.is_set() or not self.is_enabled():
                result.error = "stopped"
                break
            need = run.need(slot, wanted, now)
            if not need:
                continue
            if self._ask(run, slot, need, now, result):
                if probed or run.missing_in_a_row < MAX_IN_A_ROW:
                    break
                # many misses in a row: an outage, or a closed day (a holiday). The newest file
                # tells: read, the server works and the older misses had no trading.
                probed = True
                newest = next((s for s in reversed(todo[i + 1:]) if run.need(s, wanted, now)), None)
                if newest is None or self._ask(run, newest, run.need(newest, wanted, now), now,
                                               result) or newest.name not in run.files["read"]:
                    break
                result.error = None
        run.settle(now)
        self.store.save_files(run.files, now)

    def _ask(self, run: _Run, slot: Slot, need: set[str], now: pd.Timestamp,
             result: SyncResult) -> bool:
        """Fetch one file and note its outcome; True when the run must stop."""
        outcome = self._fetch(slot, need, result)
        if outcome == "read":
            run.files["read"][slot.name] = sorted(need)
            run.files["missing"].pop(slot.name, None)
            self.store.save_files(run.files, now)
        elif isinstance(outcome, pd.Timedelta):  # the server asked us to wait
            run.files["pause_until"] = (now + outcome).isoformat()
        if run.count(slot, outcome, result):
            return True
        self.store.touch_lock()
        self._stop.wait(self.pause)
        return False

    def _fetch(self, slot: Slot, need: set[str], result: SyncResult) -> str | pd.Timedelta:
        """Read one file and store its candles: "read", "missing", "skipped", "error", or the wait
        the server asked for."""
        stats = ParseStats()
        try:
            with self.open_url(slot.url) as raw:
                trades = self._read(raw, slot.end, need, stats)
        except FileMissingError:
            result.missing += 1
            return "missing"
        except (FileRejectedError, *_BROKEN) as exc:
            result.skipped += 1
            log.warning("gettex: skipped %s for now: %s", slot.name, exc)
            return "skipped"
        except BackOffError as exc:
            result.error = f"{slot.name}: {exc}: waiting {exc.wait}"
            log.warning("gettex: the server answered %s; no requests for %s", exc, exc.wait)
            return exc.wait
        except Exception as exc:  # offline, a server error: stop, resume next time
            result.error = f"{slot.name}: {exc}"
            log.info("gettex: stopped at %s: %s", slot.name, exc)
            return "error"
        try:
            for isin, candles in minute_candles(trades).items():
                self.store.add_file(isin, slot, candles)
                result.isins.add(isin)
        except OSError as exc:  # disk full, a locked file: not marked read, read again next time
            result.error = f"{slot.name}: could not store the trades: {exc}"
            log.warning("gettex: %s", result.error)
            return "error"
        result.stats.add(stats)
        result.files += 1
        result.trades += len(trades)
        return "read"

    @staticmethod
    def _read(raw: IO[bytes], slot_end: pd.Timestamp, isins: set[str], stats: ParseStats
              ) -> list[Trade]:
        """The trades of ``isins`` in one gzipped file, decompressed as it streams in. A file
        whose first row doesn't parse, or whose rows of ``isins`` all fail, is rejected: its
        format may have changed."""
        with gzip.GzipFile(fileobj=raw) as gz, \
                io.TextIOWrapper(gz, encoding="ascii", errors="strict") as text:
            first = text.readline()
            probe = ParseStats()
            if first and _parse_row(first, slot_end.normalize(), slot_end, probe) is None \
                    and probe.bad:
                raise FileRejectedError("the first row does not parse: has the format changed?")
            trades = list(parse_posttrade(chain([first], text), slot_end, isins, stats))
        checked = stats.kept + stats.no_quantity + stats.other_currency + stats.bad
        if checked and stats.bad == checked:
            raise FileRejectedError(f"none of {stats.bad} rows parse: has the format changed?")
        return trades


def in_trading_hours(slot_end: pd.Timestamp) -> bool:
    """Whether a slot overlaps gettex's trading hours (Monday to Friday, 7:30 to 23:00 local
    time); public holidays aren't known here and count as trading days."""
    end = _utc(slot_end).tz_convert(TIME_ZONE).tz_localize(None)  # wall-clock time, also at DST
    start = end - SLOT
    day = start.normalize()
    return day.day_of_week < 5 and end - day > OPEN and start - day < CLOSE


def _alive(holder: str) -> bool:
    """Whether the process named by a lock (``<pid>-<token>``) still runs. Unknown (another
    format, or Windows, where a probe would end the process) counts as running."""
    try:
        pid = int(holder.split("-")[0])
    except ValueError:
        return True
    if sys.platform == "win32":
        return True
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except OSError:  # it exists, owned by someone else
        return True
    return True


def _due(missing: dict, slot: Slot, now: pd.Timestamp) -> bool:
    """Whether a file that was missing may be asked for again."""
    entry = missing.get(slot.name)
    if not entry:
        return True
    if entry.get("parked"):
        return False
    try:
        return now >= pd.Timestamp(entry["next"])
    except (KeyError, ValueError, TypeError):
        return True


def _backoff(entry: dict | None, now: pd.Timestamp) -> dict:
    tries = int(entry.get("tries", 0)) + 1 if isinstance(entry, dict) else 1
    wait = min(BACKOFF * 2 ** (tries - 1), MAX_BACKOFF)
    return {"tries": tries, "next": (now + wait).isoformat()}


def _recent_filter(now: pd.Timestamp) -> Callable[[str], bool]:
    """Whether a file's slot is still within the 24 hours files stay up (an hour to spare)."""
    def keep(name: str) -> bool:
        end = slot_of(name)
        return end is not None and now - end <= WINDOW + pd.Timedelta(hours=1)

    return keep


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
        self.is_enabled = is_enabled or enabled
        self._on: tuple[float, bool] | None = None  # (when, the setting): few config reads

    @property
    def store(self) -> GettexStore:
        if self._store is None:
            self._store = GettexStore()
        return self._store

    def _enabled(self) -> bool:
        now = time.monotonic()
        if self._on is None or now - self._on[0] > ENABLED_FOR:
            self._on = (now, self.is_enabled())
        return self._on[1]

    def supports(self, asset_class, timeframe):
        return (timeframe in self.timeframes and super().supports(asset_class, timeframe)
                and self._enabled())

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
