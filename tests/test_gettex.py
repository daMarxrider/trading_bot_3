# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""gettex delayed trades (#382). Every row here is made up: no real gettex data in the repo."""

import gzip
import io
import os
import random
import time
from contextlib import nullcontext

import pandas as pd
import pytest

from tradebot.core.models import AssetClass
from tradebot.data import DataUnavailable, gettex
from tradebot.data.engine import MarketDataEngine, source_note
from tradebot.data.gettex import (
    FileMissingError,
    FileRejectedError,
    GettexCollector,
    GettexProvider,
    GettexStore,
    ParseStats,
    ServerError,
    Slot,
    Trade,
    daily_candles,
    isins_of_interest,
    minute_candles,
    parse_posttrade,
    slots,
)
from tradebot.data.providers import BaseDataProvider

REAL_ENABLED = gettex.enabled  # conftest switches it off for every test; this is the real one
# made-up ISINs with valid check digits (none of them is a real security's)
A, B, C = "DE00TEST0013", "DE00TEST0021", "DE00TEST0039"
NOW = pd.Timestamp("2026-03-10 12:07", tz="UTC")  # a Tuesday


def ts(text: str) -> pd.Timestamp:
    return pd.Timestamp(text, tz="UTC")


def name(when: str, mic: str = "mund") -> str:
    return Slot(ts(when), mic).name


def test_made_up_isins_are_valid():
    assert isins_of_interest([A, B, C, "AAPL", "SAP.DE", "BTC/USDT"]) == [A, B, C]


# -- the setting ------------------------------------------------------------------------------
@pytest.mark.parametrize("text, on", [("", False), ("[gettex]\ndelayed_data = true\n", True),
                                      ("[gettex]\ndelayed_data = false\n", False),
                                      ('[gettex]\ndelayed_data = "true"\n', False),
                                      ("[gettex]\ndelayed_data = 1\n", False),
                                      ('gettex = "on"\n', False)])
def test_only_a_toml_true_switches_it_on(tmp_path, monkeypatch, text, on):
    path = tmp_path / "config.toml"
    path.write_text(text)
    monkeypatch.setenv("TRADEBOT_CONFIG", str(path))
    assert REAL_ENABLED() is on


# -- file names -------------------------------------------------------------------------------
def test_slot_names_and_urls():
    s = Slot(ts("2026-03-10 09:45"), "mund")
    assert s.name == "posttrade.20260310.09.45.mund.csv.gz"
    assert s.url == ("https://erdk.bayerische-boerse.de:8000/delayed-data/MUNC-MUND/posttrade/"
                     "posttrade.20260310.09.45.mund.csv.gz")


def test_slots_cover_the_last_24_hours_in_utc_both_segments_oldest_first():
    names = [s.name for s in slots(NOW)]
    assert len(names) == 96 * 2  # a day of 15-minute slots, two segments each
    # 12:07 less the publishing lag: the newest slot ends 12:00; the oldest is just inside 24 h
    assert names[-2:] == [name("2026-03-10 12:00", "munc"), name("2026-03-10 12:00")]
    assert names[:2] == [name("2026-03-09 12:15", "munc"), name("2026-03-09 12:15")]
    ends = [s.end for s in slots(NOW)]
    assert ends == sorted(ends) and all(e.minute % 15 == 0 for e in ends)


def test_slots_take_any_time_zone_as_utc():
    assert slots(NOW.tz_convert("Europe/Berlin")) == slots(NOW)  # 13:07 local
    assert slots(NOW)[-1].end.hour == 12


def test_a_slot_just_ended_is_not_asked_for_yet():
    assert slots(ts("2026-03-10 12:01"))[-1].end == ts("2026-03-10 11:45")


# -- parsing ----------------------------------------------------------------------------------
ROWS = [
    f"{A},11:46:01.327232,EUR,123.45,10",
    f"{A},11:46:30.000001,EUR,123.55,5",
    f"{B},11:50:00.5,EUR,0.98,1000",
    f"{A},11:59:59.999999,EUR,123.40,0",  # quantity 0: no trade
    f"{C},11:52:00.000000,USD,50.0,0",  # another currency, quantity 0
    f"{C},11:52:00.000000,USD,50.0,3",  # another currency
    f"{A},11:47:00,EUR,abc,1",  # bad price
    f"{A},11:47:00,EUR,1.0",  # a field short
    f"{A},25:00:00,EUR,1.0,1",  # no such time
    f"{A},11:48:00,EUR,-1.0,1",  # negative price
    "",
]


def test_parser_keeps_real_trades_and_counts_the_rest():
    stats = ParseStats()
    trades = list(parse_posttrade(ROWS, ts("2026-03-10 12:00"), None, stats))
    assert trades == [Trade(A, ts("2026-03-10 11:46:01.327232"), 123.45, 10.0),
                      Trade(A, ts("2026-03-10 11:46:30.000001"), 123.55, 5.0),
                      Trade(B, ts("2026-03-10 11:50:00.5"), 0.98, 1000.0)]
    assert (stats.rows, stats.kept, stats.no_quantity, stats.other_currency, stats.bad) \
        == (11, 3, 2, 1, 5)


def test_parser_keeps_only_the_isins_asked_for():
    assert [t.isin for t in parse_posttrade(ROWS, ts("2026-03-10 12:00"), {B})] == [B]


def test_the_slot_ending_at_midnight_holds_the_evening_before():
    (trade,) = parse_posttrade([f"{A},23:50:00,EUR,10,1"], ts("2026-03-11 00:00"))
    assert trade.time == ts("2026-03-10 23:50")


def test_a_row_just_after_its_slot_keeps_its_day():
    (trade,) = parse_posttrade([f"{A},12:00:00.25,EUR,10,1"], ts("2026-03-10 12:00"))
    assert trade.time == ts("2026-03-10 12:00:00.25")


def test_trailing_newlines_and_windows_line_ends_are_fine():
    (trade,) = parse_posttrade([f"{A},10:00:00,EUR,10,2\r\n"], ts("2026-03-10 10:15"))
    assert trade.quantity == 2.0


# -- candles ----------------------------------------------------------------------------------
def test_minute_candles_from_trades_in_any_order():
    trades = [Trade(A, ts("2026-03-10 10:00:40"), 11.0, 1),
              Trade(A, ts("2026-03-10 10:00:05"), 10.0, 2),
              Trade(A, ts("2026-03-10 10:00:20"), 12.0, 3),
              Trade(A, ts("2026-03-10 10:02:00"), 9.0, 4), Trade(B, ts("2026-03-10 10:00"), 1.0, 5)]
    out = minute_candles(trades)
    assert list(out[A].index) == [ts("2026-03-10 10:00"), ts("2026-03-10 10:02")]
    assert out[A].iloc[0].to_dict() == {"open": 10.0, "high": 12.0, "low": 10.0, "close": 11.0,
                                        "volume": 6.0}
    assert out[A].iloc[1]["close"] == 9.0 and out[B]["volume"].tolist() == [5.0]


def test_a_day_starts_at_midnight_in_germany():
    minutes = minute_candles([Trade(A, ts("2026-03-09 22:30"), 10.0, 1),  # 23:30 local: the 9th
                              Trade(A, ts("2026-03-09 23:30"), 11.0, 1),  # 00:30 on the 10th
                              Trade(A, ts("2026-03-10 15:00"), 12.0, 1)])[A]
    days = daily_candles(minutes)
    assert list(days.index) == [ts("2026-03-08 23:00"), ts("2026-03-09 23:00")]
    assert days["close"].tolist() == [10.0, 12.0] and days["open"].tolist() == [10.0, 11.0]


# -- a fake server ----------------------------------------------------------------------------
def gz(rows: list[str]) -> bytes:
    return gzip.compress(("\n".join(rows) + "\n").encode())


class FakeServer:
    """Files by name; every request is recorded. A missing name is a 404; ``fail`` maps a name to
    the exception its request raises."""

    def __init__(self, files=None, fail=None, raw=None, on_request=None):
        self.files, self.fail, self.raw, self.calls = files or {}, fail or {}, raw or {}, []
        self.on_request = on_request

    def __call__(self, url: str):
        file = url.rsplit("/", 1)[1]
        self.calls.append(file)
        if self.on_request:
            self.on_request(file)
        if file in self.fail:
            raise self.fail[file]
        if file in self.raw:
            return nullcontext(io.BytesIO(self.raw[file]))
        if file not in self.files:
            raise FileMissingError(url)
        return nullcontext(io.BytesIO(gz(self.files[file])))


def collector(tmp_path, server, on=True):
    return GettexCollector(GettexStore(tmp_path / "gettex"), server, is_enabled=lambda: on, pause=0)


FILE, OTHER = name("2026-03-10 10:00"), name("2026-03-10 10:00", "munc")


# -- collecting -------------------------------------------------------------------------------
def test_opted_out_means_no_network(tmp_path):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]})
    result = collector(tmp_path, server, on=False).sync([A], NOW)
    assert server.calls == [] and result.files == 0 and not (tmp_path / "gettex").exists()


def test_no_isins_means_no_network(tmp_path):
    server = FakeServer()
    collector(tmp_path, server).sync(["AAPL", "SAP.DE", "BTC/USDT"], NOW)
    assert server.calls == []


def test_catch_up_reads_the_day_and_stores_candles(tmp_path):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1", f"{B},09:51:00,EUR,2,1",
                                f"{A},09:52:00,EUR,11,2"], OTHER: [f"{A},09:50:30,EUR,10.5,1"]})
    c = collector(tmp_path, server)
    result = c.sync([A], NOW)
    assert len(server.calls) == 192  # every file of the day was asked for once
    assert result.files == 2 and result.trades == 3 and result.isins == {A}
    minutes = c.store.candles(A, "1m")
    assert list(minutes.index) == [ts("2026-03-10 09:50"), ts("2026-03-10 09:52")]
    # one minute traded in both segments: one candle
    assert minutes.iloc[0][["high", "low", "volume"]].tolist() == [10.5, 10.0, 2.0]
    assert c.store.candles(B, "1m") is None  # not asked for
    assert c.store.candles(A, "1d")["close"].tolist() == [11.0]


def test_a_second_run_only_asks_for_new_and_still_missing_files(tmp_path):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]})
    c = collector(tmp_path, server)
    c.sync([A], NOW)
    server.calls.clear()
    later = NOW + pd.Timedelta(minutes=15)
    newest = name("2026-03-10 12:15")
    server.files[newest] = [f"{A},12:05:00,EUR,12,1"]
    result = c.sync([A], later)
    # the slots before 10:00 were given up (a newer one was there); 10:15 to 12:00 were missing
    # after it, so they are asked for again (their back-off is over), plus the new slot
    assert FILE not in server.calls and name("2026-03-10 09:45") not in server.calls
    assert newest in server.calls and name("2026-03-10 10:15") in server.calls
    assert result.files == 1
    assert c.store.candles(A, "1m")["close"].tolist() == [10.0, 12.0]  # nothing counted twice


def test_a_server_that_answers_404_to_everything_gives_up_nothing(tmp_path):
    """Maintenance or a moved path: every file 404s. Nothing is given up, and once the server is
    back the whole day is read."""
    server = FakeServer()
    c = collector(tmp_path, server)
    c.sync([A], NOW)
    assert len(server.calls) == 192 and c.store.files()["gone"] == []
    server.files = {name("2026-03-09 13:00"): [f"{A},12:50:00,EUR,9,1"],
                    FILE: [f"{A},09:50:00,EUR,10,1"]}
    server.calls.clear()
    c.sync([A], NOW + pd.Timedelta(minutes=5))  # within the back-off: not asked again yet
    assert server.calls == []
    result = c.sync([A], NOW + pd.Timedelta(minutes=16))
    assert result.files == 2 and c.store.candles(A, "1m")["close"].tolist() == [9.0, 10.0]


def test_missing_files_wait_longer_each_time(tmp_path):
    server = FakeServer()
    c = collector(tmp_path, server)
    newest = name("2026-03-10 12:00")
    for minutes, asked in ((0, True), (16, True), (32, False), (47, True)):  # waits 15, 30 min
        server.calls.clear()
        c.sync([A], NOW + pd.Timedelta(minutes=minutes))
        assert (newest in server.calls) is asked, minutes


def test_a_new_isin_rereads_the_files_for_it_only(tmp_path):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1", f"{B},09:51:00,EUR,2,1"]})
    c = collector(tmp_path, server)
    c.sync([A], NOW)
    server.calls.clear()
    c.sync([A, B], NOW)
    assert FILE in server.calls
    assert c.store.candles(A, "1m")["volume"].tolist() == [1.0]  # A wasn't added again
    assert c.store.candles(B, "1m")["close"].tolist() == [2.0]


def test_a_network_failure_stops_the_run_and_the_next_one_resumes(tmp_path):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]}, fail={FILE: OSError("reset")})
    c = collector(tmp_path, server)
    assert c.sync([A], NOW).error and server.calls[-1] == FILE  # stopped there
    assert c.store.candles(A, "1m") is None
    server.fail.clear()
    server.calls.clear()
    c.sync([A], NOW)
    assert server.calls[0] == FILE  # picked up where it stopped
    assert c.store.candles(A, "1m")["close"].tolist() == [10.0]


def test_a_server_error_stops_the_run(tmp_path):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]}, fail={OTHER: ServerError("HTTP 503")})
    result = collector(tmp_path, server).sync([A], NOW)
    assert result.error and server.calls[-1] == OTHER and FILE not in server.calls


@pytest.mark.parametrize("problem", ["truncated", "rejected", "all bad", "first row bad"])
def test_an_unusable_file_is_skipped_and_asked_for_again(tmp_path, problem):
    newer = name("2026-03-10 11:00")
    server = FakeServer({newer: [f"{A},10:50:00,EUR,11,1"]})
    if problem == "truncated":
        server.raw[FILE] = gz([f"{A},09:50:00,EUR,10,1"] * 50)[:-20]
    elif problem == "rejected":
        server.fail[FILE] = FileRejectedError("HTTP 403")
    elif problem == "all bad":
        server.files[FILE] = [f"{A};09:50:00;EUR;10;1", f"{B};09:51:00;EUR;2;1"]
    else:
        server.files[FILE] = ["ISIN,TIME,CCY,PRICE,QTY", f"{A},09:50:00,EUR,10,1"]
    c = collector(tmp_path, server)
    result = c.sync([A], NOW)
    assert result.skipped == 1 and result.error is None
    assert c.store.candles(A, "1m")["close"].tolist() == [11.0]  # the newer slot was read
    server.calls.clear()
    c.sync([A], NOW)
    assert FILE in server.calls  # neither read nor given up


def test_switching_off_or_closing_stops_a_running_catch_up(tmp_path):
    state = {"on": True}
    server = FakeServer(on_request=lambda f: len(server.calls) == 3 and state.update(on=False))
    c = GettexCollector(GettexStore(tmp_path), server, is_enabled=lambda: state["on"], pause=0)
    assert c.sync([A], NOW).error == "stopped" and len(server.calls) == 3
    state["on"] = True
    server = FakeServer(on_request=lambda f: len(server.calls) == 2 and c.stop())
    c.open_url = server
    assert c.sync([A], NOW).error == "stopped" and len(server.calls) == 2
    server.calls.clear()
    c.sync([A], NOW)  # closed: no more runs
    assert server.calls == []


def test_the_interest_survives_a_run(tmp_path):
    """The portfolio's ISINs are written while a catch-up runs; the run doesn't overwrite them."""
    c = collector(tmp_path, FakeServer(
        on_request=lambda f: f == FILE and c.store.remember_interest([A, B])))
    c.sync([A], NOW)
    assert c.store.interest() == [A, B]


def test_what_another_run_read_meanwhile_is_kept(tmp_path):
    c = collector(tmp_path, FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]}))
    store = c.store
    other = name("2026-03-10 11:00")
    store.save_files({"read": {other: [B]}, "gone": [], "missing": {}}, NOW)
    c.sync([A], NOW)
    assert store.files()["read"][other] == [B] and store.files()["read"][FILE] == [A]


def test_reading_a_file_twice_counts_its_trades_once(tmp_path):
    """A crash after the candles were stored but before the state was saved reads the file again."""
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,3"], OTHER: [f"{A},09:50:10,EUR,11,2"]})
    c = collector(tmp_path, server)
    c.sync([A], NOW)
    (c.store.folder / "files.json").unlink()  # the state was lost
    c.sync([A], NOW)
    assert c.store.candles(A, "1m")["volume"].tolist() == [5.0]
    assert c.store.candles(A, "1d")["volume"].tolist() == [5.0]


def test_a_second_app_does_not_collect_at_the_same_time(tmp_path):
    first = collector(tmp_path, FakeServer())
    first.store.lock()
    server = FakeServer()
    result = collector(tmp_path, server).sync([A], NOW)
    assert result.error and server.calls == []
    first.store.unlock()
    old = time.time() - gettex.LOCK_STALE - 1
    first.store.lock()
    os.utime(first.store.lock_path, (old, old))  # left behind by a crashed app: taken over
    collector(tmp_path, server).sync([A], NOW)
    assert server.calls and not first.store.lock_path.exists()


def test_files_older_than_a_day_are_forgotten(tmp_path):
    c = collector(tmp_path, FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]}))
    c.sync([A], NOW)
    assert FILE in c.store.files()["read"]
    c.sync([A], NOW + pd.Timedelta(days=2))
    assert FILE not in c.store.files()["read"] and c.store.files()["gone"] == []
    assert c.store.candles(A, "1m") is not None  # the candles stay


def test_the_downloaded_file_is_streamed(tmp_path):
    """The collector reads the file object in chunks as it decompresses, never all at once."""
    reads = []

    class Stream(io.BytesIO):
        def read(self, n=-1):
            reads.append(n)
            return super().read(n)

    rng = random.Random(382)  # other made-up rows, varied so the file stays large when gzipped
    other = [f"XX{rng.randrange(10**10):010d},09:50:00,EUR,{rng.random():.6f},1"
             for _ in range(60000)]
    body = gz([f"{A},09:50:00,EUR,10,1", *other])

    def open_url(url):
        if FILE not in url:
            raise FileMissingError(url)
        return nullcontext(Stream(body))

    c = GettexCollector(GettexStore(tmp_path), open_url, is_enabled=lambda: True, pause=0)
    c.sync([A], NOW)
    assert reads and -1 not in reads and max(reads) < len(body)


# -- the store --------------------------------------------------------------------------------
def test_the_store_lives_in_the_data_folder_not_the_cache(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))
    assert GettexStore().folder == tmp_path / "data" / "gettex"


def test_an_unreadable_series_is_moved_aside_not_deleted(tmp_path):
    store = store_with_candles(tmp_path)
    path = store.cache.path(A, "1d")
    path.write_bytes(b"not a numpy file")
    assert store.candles(A, "1d") is None
    kept = list(path.parent.glob("1d.npz.unreadable-*"))
    assert len(kept) == 1 and kept[0].read_bytes() == b"not a numpy file"


def test_the_interest_is_remembered_for_the_next_start(tmp_path):
    GettexStore(tmp_path).remember_interest([A, "AAPL", B])
    assert GettexStore(tmp_path).interest() == [A, B]


# -- downloading ------------------------------------------------------------------------------
class Response:
    def __init__(self, status):
        self.status_code, self.raw, self.closed = status, io.BytesIO(b"gz"), False

    def close(self):
        self.closed = True


@pytest.mark.parametrize("status, error", [(200, None), (404, FileMissingError),
                                           (403, FileRejectedError), (503, ServerError)])
def test_a_download_is_a_streamed_get_naming_the_app(monkeypatch, status, error):
    import requests

    from tradebot.data.market import USER_AGENT

    asked, response = [], Response(status)
    monkeypatch.setattr(requests, "get", lambda url, **kw: asked.append((url, kw)) or response)
    if error is None:
        with gettex._open_url("https://example.invalid/f.csv.gz") as raw:
            assert raw.read() == b"gz"
    else:
        with pytest.raises(error):
            gettex._open_url("https://example.invalid/f.csv.gz")
    ((_, kw),) = asked
    assert kw["stream"] is True and kw["headers"]["User-Agent"] == USER_AGENT and kw["timeout"]
    assert response.closed


# -- provider and fallback --------------------------------------------------------------------
def store_with_candles(tmp_path, trades=None) -> GettexStore:
    store = GettexStore(tmp_path / "gettex")
    trades = trades or [Trade(A, ts("2026-03-09 09:00"), 10.0, 1),
                        Trade(A, ts("2026-03-09 09:31"), 10.4, 1),
                        Trade(A, ts("2026-03-10 10:00"), 11.0, 2)]
    by_slot: dict = {}
    for t in trades:  # each trade in the file of its slot
        by_slot.setdefault(t.time.floor("15min") + pd.Timedelta(minutes=15), []).append(t)
    for end, part in by_slot.items():
        store.add_file(A, Slot(end, "mund"), minute_candles(part)[A])
    return store


def test_provider_is_off_unless_opted_in(tmp_path):
    store = store_with_candles(tmp_path)
    assert not GettexProvider(store, is_enabled=lambda: False).supports(AssetClass.STOCK, "1d")
    p = GettexProvider(store, is_enabled=lambda: True)
    assert p.supports(AssetClass.STOCK, "1m") and p.supports(AssetClass.STOCK, "1d")
    assert not p.supports(AssetClass.CRYPTO, "1d")


def test_provider_reads_the_setting_once_in_a_while(tmp_path):
    asked = []
    p = GettexProvider(store_with_candles(tmp_path), is_enabled=lambda: asked.append(1) or True)
    for _ in range(20):
        p.supports(AssetClass.STOCK, "1d")
    assert len(asked) == 1


def test_provider_serves_intraday_and_daily_candles_of_an_isin(tmp_path):
    p = GettexProvider(store_with_candles(tmp_path), is_enabled=lambda: True)
    start, end = ts("2026-03-01"), ts("2026-03-11")
    assert p.fetch(A, "1h", start, end)["close"].tolist() == [10.4, 11.0]
    assert p.fetch(A, "1d", start, end)["close"].tolist() == [10.4, 11.0]
    weeks = p.fetch(A, "1w", start, end)
    assert list(weeks.index) == [ts("2026-03-08 23:00")] and weeks["close"].iloc[0] == 11.0
    months = p.fetch(A, "1mo", ts("2026-02-01"), end)  # the month begins at local midnight
    assert list(months.index) == [ts("2026-02-28 23:00")]
    with pytest.raises(DataUnavailable):
        p.fetch("SAP.DE", "1d", start, end)
    with pytest.raises(DataUnavailable):
        p.fetch(B, "1d", start, end)


class Failing(BaseDataProvider):
    name = "yfinance"
    asset_classes = frozenset({AssetClass.STOCK})
    timeframes = frozenset({"1m", "1d"})

    def __init__(self):
        self.calls = []

    def fetch(self, symbol, timeframe, start, end):
        self.calls.append(symbol)
        raise DataUnavailable("unknown symbol")


class Daily(BaseDataProvider):
    """A keyed daily source that knows the ISIN until a week before the gettex trades."""

    name = "eodhd"
    asset_classes = frozenset({AssetClass.STOCK})
    timeframes = frozenset({"1d"})

    def fetch(self, symbol, timeframe, start, end):
        idx = pd.date_range("2026-02-20 23:00", "2026-03-02 23:00", freq="D", tz="UTC")
        df = pd.DataFrame({"open": 9.0, "high": 9.5, "low": 8.5, "close": 9.0, "volume": 1.0},
                          index=idx)
        return df[(df.index >= start) & (df.index < end)]


def gettex_engine(tmp_path, *before, disk=None, on=True):
    store = store_with_candles(tmp_path)
    return MarketDataEngine([*before, GettexProvider(store, lambda: on)], disk=disk)


def test_fallback_names_gettex_as_15_min_delayed(tmp_path):
    yahoo = Failing()
    engine = gettex_engine(tmp_path, yahoo)
    df = engine.get_ohlc(A, "1d", start=ts("2026-03-01"), end=ts("2026-03-11"))
    assert yahoo.calls == [A]  # Yahoo was asked first
    assert df["close"].iloc[-1] == 11.0 and df.attrs["sources"] == ["gettex"]
    assert df.attrs["last_source"] == "gettex" and "gettex, 15 min delayed" in source_note(df)


def test_a_longer_daily_source_comes_first_and_gettex_adds_the_newest_days(tmp_path):
    engine = gettex_engine(tmp_path, Failing(), Daily())
    df = engine.get_ohlc(A, "1d", start=ts("2026-02-21"), end=ts("2026-03-11"))
    assert df["close"].iloc[-1] == 11.0 and df.attrs["last_source"] == "gettex"
    assert df.attrs["sources"][0] == "eodhd" and "gettex" in df.attrs["sources"]


def test_opted_out_the_fallback_has_no_gettex_candles(tmp_path):
    engine = gettex_engine(tmp_path, Failing(), on=False)
    with pytest.raises(DataUnavailable):
        engine.get_ohlc(A, "1d", start=ts("2026-03-01"), end=ts("2026-03-11"))


def test_cached_gettex_candles_are_not_shown_as_offline(tmp_path):
    """Yahoo never knows the ISIN; that it fails is no sign of being offline when gettex answers."""
    from tradebot.data.cache import DiskCache

    engine = gettex_engine(tmp_path, Failing(), disk=DiskCache(tmp_path / "cache"))
    for _ in range(2):  # the second request starts from the cached candles
        df = engine.get_ohlc(A, "1d", start=ts("2026-03-01"), end=ts("2026-03-11"))
        assert not df.attrs.get("offline")
    assert engine.peek(A, "1d").attrs["last_source"] == "gettex"


def test_new_trades_forget_only_their_isins_in_memory(tmp_path):
    engine = MarketDataEngine([], disk=None)
    engine._cache.update({(A, "1d", 1, 2): "a", ("AAPL", "1d", 1, 2): "b"})
    engine.clear_memory({A})
    assert list(engine._cache) == [("AAPL", "1d", 1, 2)]


def test_default_providers_put_gettex_after_eodhd():
    from tradebot.data.engine import default_providers

    names = [p.name for p in default_providers()]
    assert names.index("eodhd") < names.index("gettex") < names.index("alphavantage")


# -- valuing a holding ------------------------------------------------------------------------
class Engine:
    """Daily closes of an ISIN, the last one ``age`` old, from ``source``."""

    def __init__(self, age_days: int, source: str):
        self.age, self.source = pd.Timedelta(days=age_days), source

    def get_ohlc(self, symbol, timeframe, start=None, **kw):
        last = pd.Timestamp.now(tz="UTC").normalize() - self.age
        df = pd.DataFrame({"close": [9.0, 12.5]}, index=[last - pd.Timedelta(days=20), last])
        df.attrs["last_source"] = self.source
        return df

    def latest_price(self, symbol):
        raise AssertionError("an ISIN is priced from its candles")


def test_a_holding_takes_its_last_gettex_trade_with_its_day():
    from tradebot.portfolio_account import latest_price

    notes = {}
    assert latest_price(Engine(12, "gettex"), A, notes) == 12.5
    day = (pd.Timestamp.now(tz="UTC").normalize() - pd.Timedelta(days=12)).tz_convert(
        "Europe/Berlin")
    assert notes == {A: f"gettex, 15 min delayed, last trade {day:%Y-%m-%d}"}


def test_other_sources_keep_the_ten_days():
    from tradebot.portfolio_account import latest_price

    notes = {}
    assert latest_price(Engine(2, "eodhd"), A, notes) == 12.5 and notes == {}
    with pytest.raises(DataUnavailable):
        latest_price(Engine(12, "eodhd"), A, notes)
