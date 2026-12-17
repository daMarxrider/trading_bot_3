# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""gettex delayed trades (#382). Every row here is made up: no real gettex data in the repo."""

import gzip
import io
import random
from contextlib import nullcontext

import pandas as pd
import pytest

from tradebot.core.models import AssetClass
from tradebot.data import DataUnavailable
from tradebot.data.engine import MarketDataEngine, source_note
from tradebot.data.gettex import (
    GIVE_UP,
    FileMissingError,
    GettexCollector,
    GettexProvider,
    GettexStore,
    ParseStats,
    Slot,
    Trade,
    daily_candles,
    isins_of_interest,
    minute_candles,
    parse_posttrade,
    slots,
)
from tradebot.data.providers import BaseDataProvider

# made-up ISINs with valid check digits (none of them is a real security's)
A, B, C = "DE00TEST0013", "DE00TEST0021", "DE00TEST0039"
NOW = pd.Timestamp("2026-03-10 12:07", tz="UTC")  # a Tuesday


def ts(text: str) -> pd.Timestamp:
    return pd.Timestamp(text, tz="UTC")


def test_made_up_isins_are_valid():
    assert isins_of_interest([A, B, C, "AAPL", "SAP.DE", "BTC/USDT"]) == [A, B, C]


# -- file names -------------------------------------------------------------------------------
def test_slot_names_and_urls():
    s = Slot(ts("2026-03-10 09:45"), "mund")
    assert s.name == "posttrade.20260310.09.45.mund.csv.gz"
    assert s.url == (
        "https://erdk.bayerische-boerse.de:8000/delayed-data/MUNC-MUND/posttrade/"
        "posttrade.20260310.09.45.mund.csv.gz"
    )


def test_slots_cover_the_last_24_hours_in_utc_both_segments_oldest_first():
    names = [s.name for s in slots(NOW)]
    assert len(names) == 96 * 2  # a day of 15-minute slots, two segments each
    # 12:07 less the publishing lag: the newest slot ends 12:00; the oldest is just inside 24 h
    assert names[-2:] == [
        "posttrade.20260310.12.00.munc.csv.gz",
        "posttrade.20260310.12.00.mund.csv.gz",
    ]
    assert names[:2] == [
        "posttrade.20260309.12.15.munc.csv.gz",
        "posttrade.20260309.12.15.mund.csv.gz",
    ]
    ends = [s.end for s in slots(NOW)]
    assert ends == sorted(ends) and all(e.minute % 15 == 0 for e in ends)


def test_slots_take_any_time_zone_as_utc():
    berlin = NOW.tz_convert("Europe/Berlin")  # 13:07 local
    assert slots(berlin) == slots(NOW)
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
    assert trades == [
        Trade(A, ts("2026-03-10 11:46:01.327232"), 123.45, 10.0),
        Trade(A, ts("2026-03-10 11:46:30.000001"), 123.55, 5.0),
        Trade(B, ts("2026-03-10 11:50:00.5"), 0.98, 1000.0),
    ]
    assert (stats.rows, stats.kept, stats.no_quantity, stats.other_currency, stats.bad) == (
        11,
        3,
        2,
        1,
        5,
    )


def test_parser_keeps_only_the_isins_asked_for():
    trades = list(parse_posttrade(ROWS, ts("2026-03-10 12:00"), {B}))
    assert [t.isin for t in trades] == [B]


def test_the_slot_ending_at_midnight_holds_the_day_before():
    rows = [f"{A},23:50:00,EUR,10,1"]
    (trade,) = parse_posttrade(rows, ts("2026-03-11 00:00"))
    assert trade.time == ts("2026-03-10 23:50")


def test_trailing_newlines_and_windows_line_ends_are_fine():
    (trade,) = parse_posttrade([f"{A},10:00:00,EUR,10,2\r\n"], ts("2026-03-10 10:15"))
    assert trade.quantity == 2.0


# -- candles ----------------------------------------------------------------------------------
def test_minute_candles_from_trades_in_any_order():
    trades = [
        Trade(A, ts("2026-03-10 10:00:40"), 11.0, 1),
        Trade(A, ts("2026-03-10 10:00:05"), 10.0, 2),
        Trade(A, ts("2026-03-10 10:00:20"), 12.0, 3),
        Trade(A, ts("2026-03-10 10:02:00"), 9.0, 4),
        Trade(B, ts("2026-03-10 10:00:00"), 1.0, 5),
    ]
    out = minute_candles(trades)
    a = out[A]
    assert list(a.index) == [ts("2026-03-10 10:00"), ts("2026-03-10 10:02")]
    assert a.iloc[0].to_dict() == {
        "open": 10.0,
        "high": 12.0,
        "low": 10.0,
        "close": 11.0,
        "volume": 6.0,
    }
    assert a.iloc[1]["close"] == 9.0
    assert out[B]["volume"].tolist() == [5.0]


def test_a_day_starts_at_midnight_in_germany():
    minutes = minute_candles(
        [
            Trade(A, ts("2026-03-09 22:30"), 10.0, 1),  # 23:30 in Germany: the 9th
            Trade(A, ts("2026-03-09 23:30"), 11.0, 1),  # 00:30 on the 10th
            Trade(A, ts("2026-03-10 15:00"), 12.0, 1),
        ]
    )[A]
    days = daily_candles(minutes)
    assert list(days.index) == [ts("2026-03-08 23:00"), ts("2026-03-09 23:00")]
    assert days["close"].tolist() == [10.0, 12.0] and days["open"].tolist() == [10.0, 11.0]


# -- collecting -------------------------------------------------------------------------------
def gz(rows: list[str]) -> bytes:
    return gzip.compress(("\n".join(rows) + "\n").encode())


class FakeServer:
    """Files by name; every request is recorded. A missing name is a 404."""

    def __init__(self, files: dict[str, list[str]] | None = None, fail: set[str] | None = None):
        self.files, self.fail, self.calls = files or {}, fail or set(), []

    def __call__(self, url: str):
        name = url.rsplit("/", 1)[1]
        self.calls.append(name)
        if name in self.fail:
            raise OSError("connection reset")
        if name not in self.files:
            raise FileMissingError(url)
        return nullcontext(io.BytesIO(gz(self.files[name])))


def collector(tmp_path, server, on=True):
    return GettexCollector(GettexStore(tmp_path / "gettex"), server, is_enabled=lambda: on)


FILE = "posttrade.20260310.10.00.mund.csv.gz"
OTHER = "posttrade.20260310.10.00.munc.csv.gz"


def test_opted_out_means_no_network(tmp_path):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]})
    result = collector(tmp_path, server, on=False).sync([A], NOW)
    assert server.calls == [] and result.files == 0
    assert not (tmp_path / "gettex").exists()


def test_no_isins_means_no_network(tmp_path):
    server = FakeServer()
    collector(tmp_path, server).sync(["AAPL", "SAP.DE", "BTC/USDT"], NOW)
    assert server.calls == []


def test_catch_up_reads_the_day_and_stores_candles(tmp_path):
    server = FakeServer(
        {
            FILE: [f"{A},09:50:00,EUR,10,1", f"{B},09:51:00,EUR,2,1", f"{A},09:52:00,EUR,11,2"],
            OTHER: [f"{A},09:50:30,EUR,10.5,1"],
        }
    )
    c = collector(tmp_path, server)
    result = c.sync([A], NOW)
    assert len(server.calls) == 192  # every file of the day was asked for once
    assert result.files == 2 and result.trades == 3 and result.isins == {A}
    minutes = c.store.candles(A, "1m")
    assert list(minutes.index) == [ts("2026-03-10 09:50"), ts("2026-03-10 09:52")]
    # one minute traded in both segments: one candle
    assert minutes.iloc[0].to_dict() == {
        "open": 10.0,
        "high": 10.5,
        "low": 10.0,
        "close": 10.5,
        "volume": 2.0,
    }
    assert c.store.candles(B, "1m") is None  # not asked for
    assert c.store.candles(A, "1d")["close"].tolist() == [11.0]


def test_a_second_run_only_downloads_new_files(tmp_path):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]})
    c = collector(tmp_path, server)
    c.sync([A], NOW)
    server.calls.clear()
    later = NOW + pd.Timedelta(minutes=15)
    server.files["posttrade.20260310.12.15.mund.csv.gz"] = [f"{A},12:05:00,EUR,12,1"]
    result = c.sync([A], later)
    # long-missing files aren't asked again; recent missing ones (could still come) are
    assert FILE not in server.calls and "posttrade.20260310.12.15.mund.csv.gz" in server.calls
    assert all(
        pd.Timestamp(n[10:24].replace(".", ""), tz="UTC")
        >= later - GIVE_UP - pd.Timedelta(minutes=15)
        for n in server.calls
    )
    assert result.files == 1
    assert c.store.candles(A, "1m")["close"].tolist() == [10.0, 12.0]  # nothing counted twice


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
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]}, fail={FILE})
    c = collector(tmp_path, server)
    result = c.sync([A], NOW)
    assert result.error and server.calls[-1] == FILE  # stopped there
    assert c.store.candles(A, "1m") is None
    server.fail.clear()
    server.calls.clear()
    result = c.sync([A], NOW)
    assert server.calls[0] == OTHER and FILE in server.calls  # picked up where it stopped
    assert c.store.candles(A, "1m")["close"].tolist() == [10.0]


def test_files_older_than_a_day_are_forgotten(tmp_path):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]})
    c = collector(tmp_path, server)
    c.sync([A], NOW)
    assert FILE in c.store.state()["files"]
    c.sync([A], NOW + pd.Timedelta(days=2))
    assert FILE not in c.store.state()["files"]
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
    c = GettexCollector(
        GettexStore(tmp_path / "g"),
        lambda url: (
            nullcontext(Stream(body))
            if FILE in url
            else (_ for _ in ()).throw(FileMissingError(url))
        ),
        is_enabled=lambda: True,
    )
    c.sync([A], NOW)
    assert reads and -1 not in reads and max(reads) < len(body)


def test_interest_is_remembered_for_the_next_start(tmp_path):
    store = GettexStore(tmp_path)
    store.remember_interest([A, "AAPL", B])
    assert GettexStore(tmp_path).interest() == [A, B]


# -- provider and fallback --------------------------------------------------------------------
def store_with_candles(tmp_path) -> GettexStore:
    store = GettexStore(tmp_path / "gettex")
    store.add(
        A,
        minute_candles(
            [
                Trade(A, ts("2026-03-09 09:00"), 10.0, 1),
                Trade(A, ts("2026-03-09 09:31"), 10.4, 1),
                Trade(A, ts("2026-03-10 10:00"), 11.0, 2),
            ]
        )[A],
    )
    return store


def test_provider_is_off_unless_opted_in(tmp_path):
    store = store_with_candles(tmp_path)
    assert not GettexProvider(store, is_enabled=lambda: False).supports(AssetClass.STOCK, "1d")
    p = GettexProvider(store, is_enabled=lambda: True)
    assert p.supports(AssetClass.STOCK, "1m") and p.supports(AssetClass.STOCK, "1d")
    assert not p.supports(AssetClass.CRYPTO, "1d")


def test_provider_serves_intraday_and_daily_candles_of_an_isin(tmp_path):
    p = GettexProvider(store_with_candles(tmp_path), is_enabled=lambda: True)
    start, end = ts("2026-03-01"), ts("2026-03-11")
    assert p.fetch(A, "1h", start, end)["close"].tolist() == [10.4, 11.0]
    assert p.fetch(A, "1d", start, end)["close"].tolist() == [10.4, 11.0]
    weeks = p.fetch(A, "1w", start, end)
    assert (
        list(weeks.index) == [ts("2026-03-08 23:00")] and weeks["close"].iloc[0] == 11.0
    )  # Monday 9th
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
        df = pd.DataFrame(
            {"open": 9.0, "high": 9.5, "low": 8.5, "close": 9.0, "volume": 1.0}, index=idx
        )
        return df[(df.index >= start) & (df.index < end)]


def test_fallback_names_gettex_as_15_min_delayed(tmp_path):
    yahoo = Failing()
    engine = MarketDataEngine(
        [yahoo, GettexProvider(store_with_candles(tmp_path), lambda: True)], disk=None
    )
    df = engine.get_ohlc(A, "1d", start=ts("2026-03-01"), end=ts("2026-03-11"))
    assert yahoo.calls == [A]  # Yahoo was asked first
    assert df["close"].iloc[-1] == 11.0 and df.attrs["sources"] == ["gettex"]
    assert "gettex, 15 min delayed" in source_note(df)


def test_a_longer_daily_source_comes_first_and_gettex_adds_the_newest_days(tmp_path):
    engine = MarketDataEngine(
        [Failing(), Daily(), GettexProvider(store_with_candles(tmp_path), lambda: True)], disk=None
    )
    df = engine.get_ohlc(A, "1d", start=ts("2026-02-21"), end=ts("2026-03-11"))
    assert df["close"].iloc[-1] == 11.0  # the newest days from gettex
    assert df.attrs["sources"][0] == "eodhd" and "gettex" in df.attrs["sources"]


def test_opted_out_the_fallback_has_no_gettex_candles(tmp_path):
    engine = MarketDataEngine(
        [Failing(), GettexProvider(store_with_candles(tmp_path), lambda: False)], disk=None
    )
    with pytest.raises(DataUnavailable):
        engine.get_ohlc(A, "1d", start=ts("2026-03-01"), end=ts("2026-03-11"))


def test_default_providers_put_gettex_after_eodhd():
    from tradebot.data.engine import default_providers

    names = [p.name for p in default_providers()]
    assert names.index("eodhd") < names.index("gettex") < names.index("alphavantage")
