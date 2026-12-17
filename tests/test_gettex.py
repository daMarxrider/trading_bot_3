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
    BackOffError,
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


def test_a_row_just_after_its_slot_keeps_its_day_in_its_slots_last_minute():
    (trade,) = parse_posttrade([f"{A},12:00:00.25,EUR,10,1"], ts("2026-03-10 12:00"))
    assert trade.time == ts("2026-03-10 11:59:59.999999")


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
    """Files by name; every request is recorded. Like gettex, a slot in trading hours has a file
    (empty unless ``files`` has rows for it) and one outside them is a 404; ``trading=False``: a
    404 for everything not in ``files`` (an outage). ``fail`` maps a name to the exception its
    request raises."""

    def __init__(self, files=None, fail=None, raw=None, on_request=None, trading=True):
        self.files, self.fail, self.raw, self.calls = files or {}, fail or {}, raw or {}, []
        self.on_request, self.trading = on_request, trading

    def __call__(self, url: str):
        file = url.rsplit("/", 1)[1]
        self.calls.append(file)
        if self.on_request:
            self.on_request(file)
        if file in self.fail:
            raise self.fail[file]
        if file in self.raw:
            return nullcontext(io.BytesIO(self.raw[file]))
        if file in self.files:
            return nullcontext(io.BytesIO(gz(self.files[file])))
        if self.trading and gettex.in_trading_hours(gettex.slot_of(file)):
            return nullcontext(io.BytesIO(b""))  # an empty gzip stream: no trades
        raise FileMissingError(url)


def collector(tmp_path, server, on=True):
    return GettexCollector(GettexStore(tmp_path / "gettex"), server, is_enabled=lambda: on, pause=0)


FILE, OTHER = name("2026-03-10 10:00"), name("2026-03-10 10:00", "munc")


def every_15_min(c, server, start, hours, isins=(A,)) -> int:
    """Runs ``c`` every 15 minutes for ``hours``; the number of requests."""
    server.calls.clear()
    for k in range(int(hours * 4)):
        c.sync(list(isins), start + pd.Timedelta(minutes=15 * k))
    return len(server.calls)


# -- trading hours ----------------------------------------------------------------------------
@pytest.mark.parametrize("end, open_", [
    ("2026-03-10 06:45", True),  # Tuesday 07:30-07:45 in Germany (CET)
    ("2026-03-10 06:30", False),  # 07:15-07:30
    ("2026-03-10 22:00", True),  # 22:45-23:00
    ("2026-03-10 22:15", False),  # 23:00-23:15
    ("2026-03-14 12:00", False),  # Saturday
    ("2026-03-16 06:45", True),  # Monday morning
    ("2026-07-07 05:45", True),  # summer time: 07:30-07:45 is 05:30-05:45 UTC
    ("2026-07-07 05:30", False),
])
def test_trading_hours_are_german_weekdays_7_30_to_23(end, open_):
    assert gettex.in_trading_hours(ts(end)) is open_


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
    assert len(server.calls) == 192 and result.error is None  # every file of the day, once
    assert result.trades == 3 and result.isins == {A}
    minutes = c.store.candles(A, "1m")
    assert list(minutes.index) == [ts("2026-03-10 09:50"), ts("2026-03-10 09:52")]
    # one minute traded in both segments: one candle
    assert minutes.iloc[0][["high", "low", "volume"]].tolist() == [10.5, 10.0, 2.0]
    assert c.store.candles(B, "1m") is None  # not asked for
    assert c.store.candles(A, "1d")["close"].tolist() == [11.0]


def test_a_second_run_only_asks_for_the_new_slot(tmp_path):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]})
    c = collector(tmp_path, server)
    c.sync([A], NOW)
    server.calls.clear()
    newest = name("2026-03-10 12:15")
    server.files[newest] = [f"{A},12:05:00,EUR,12,1"]
    c.sync([A], NOW + pd.Timedelta(minutes=15))
    assert server.calls == [name("2026-03-10 12:15", "munc"), newest]
    assert c.store.candles(A, "1m")["close"].tolist() == [10.0, 12.0]  # nothing counted twice


def test_an_outage_gives_up_nothing_and_the_day_is_read_once_it_ends(tmp_path):
    """Every file 404s (maintenance, a moved path): a run stops after a few, and once the server
    is back the whole day is read."""
    server = FakeServer(trading=False)
    c = collector(tmp_path, server)
    result = c.sync([A], NOW)
    assert result.error and len(server.calls) < 60  # stopped after 16 in trading hours in a row
    assert all(not gettex.in_trading_hours(gettex.slot_of(f)) for f in c.store.files()["gone"])
    asked = every_15_min(c, server, NOW + pd.Timedelta(minutes=15), 2)  # still down for 2 hours
    assert asked < 8 * 40
    server.trading = True
    server.files[FILE] = [f"{A},09:50:00,EUR,10,1"]
    server.files[name("2026-03-09 16:00")] = [f"{A},15:50:00,EUR,9,1"]
    every_15_min(c, server, NOW + pd.Timedelta(hours=2, minutes=15), 1)
    assert c.store.candles(A, "1m")["close"].tolist() == [9.0, 10.0]


def test_a_weekend_costs_one_request_per_file(tmp_path):
    """No files from Friday night to Monday morning: each is asked for once, not again and again."""
    server = FakeServer()
    c = collector(tmp_path, server)
    asked = every_15_min(c, server, ts("2026-03-13 22:07"), 48)  # Friday 23:07 local, 48 hours
    assert asked <= 192 + 2 * 4 * 48  # the first catch-up, then the two files of each new slot


class Holiday(FakeServer):
    """gettex closed on ``closed`` (a weekday holiday: no files at all), open otherwise."""

    def __init__(self, closed: str, **kw):
        super().__init__(**kw)
        self.closed = closed

    def __call__(self, url: str):
        file = url.rsplit("/", 1)[1]
        if f"{gettex.slot_of(file).tz_convert('Europe/Berlin'):%Y-%m-%d}" == self.closed:
            self.calls.append(file)
            raise FileMissingError(url)
        return super().__call__(url)


def test_after_a_holiday_the_first_run_reaches_today(tmp_path):
    """Closed Monday, first start Tuesday 09:07 local: the misses on Monday's slots stop the run
    only until the newest file shows the server works; today's files are read at once."""
    server = Holiday("2026-03-09",
                     files={name("2026-03-10 07:00"): [f"{A},06:55:00,EUR,10,1"]})
    c = collector(tmp_path, server)
    result = c.sync([A], ts("2026-03-10 08:07"))
    assert result.error is None
    assert c.store.candles(A, "1m")["close"].tolist() == [10.0]
    assert len(server.calls) <= 2 * 96  # every file of the day once at most
    files = c.store.files()
    assert name("2026-03-09 12:00") in files["gone"]  # Monday: no trading, not asked again
    server.calls.clear()
    c.sync([A], ts("2026-03-10 08:22"))
    assert len(server.calls) == 2  # only the new slot's two files


def read_all_but(c, keep: str, now) -> None:
    """Marks every file of the day read for A except ``keep`` (a catch-up that went well)."""
    c.store.save_files({"read": {s.name: [A] for s in slots(now) if s.name != keep},
                        "gone": [], "missing": {}}, now)


def test_a_late_file_is_asked_for_again_a_few_times_then_parked(tmp_path):
    late = name("2026-03-10 12:00")
    server = FakeServer(trading=False)  # not up yet, and nothing newer either
    c = collector(tmp_path, server)
    read_all_but(c, late, NOW)
    times = []
    for minutes in range(0, 14, 1):  # within the slot, before the next one is due
        server.calls.clear()
        c.sync([A], NOW + pd.Timedelta(minutes=minutes))
        times += [minutes] * server.calls.count(late)
    assert times == [0]
    for minutes in (15, 30, 45, 60, 120):
        server.calls.clear()
        c.sync([A], NOW + pd.Timedelta(minutes=minutes))
        times += [minutes] * server.calls.count(late)
    assert times == [0, 15, 45]  # waiting 15, then 30 minutes; then parked
    assert c.store.files()["missing"][late]["parked"]


def test_a_parked_file_gets_one_more_look_once_a_newer_one_arrives(tmp_path):
    noon = name("2026-03-10 12:00")
    server = FakeServer(trading=False)  # an outage around noon
    c = collector(tmp_path, server)
    read_all_but(c, noon, NOW)
    for minutes in (0, 15, 45):
        c.sync([A], NOW + pd.Timedelta(minutes=minutes))
    assert c.store.files()["missing"][noon]["parked"]
    server.trading = True  # back: the 12:00 file is there now
    server.files[noon] = [f"{A},11:50:00,EUR,8,1"]
    c.sync([A], NOW + pd.Timedelta(hours=1))
    c.sync([A], NOW + pd.Timedelta(hours=1, minutes=15))
    assert c.store.candles(A, "1m")["close"].tolist() == [8.0]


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


@pytest.mark.parametrize("error, pause", [
    (BackOffError("HTTP 429", pd.Timedelta(minutes=30)), pd.Timedelta(minutes=30)),
    (BackOffError("HTTP 403", gettex.REFUSED), gettex.REFUSED)])
def test_told_to_stop_the_collector_pauses(tmp_path, error, pause):
    server = FakeServer(fail={OTHER: error})
    c = collector(tmp_path, server)
    assert c.sync([A], NOW).error and server.calls[-1] == OTHER
    server.calls.clear()
    c.sync([A], NOW + pause - pd.Timedelta(minutes=1))
    assert server.calls == []  # still paused
    server.fail.clear()
    c.sync([A], NOW + pause + pd.Timedelta(minutes=1))
    assert OTHER in server.calls


@pytest.mark.parametrize("problem", ["truncated", "rejected", "all bad", "first row bad"])
def test_an_unusable_file_is_skipped_and_asked_for_again(tmp_path, problem):
    newer = name("2026-03-10 11:00")
    server = FakeServer({newer: [f"{A},10:50:00,EUR,11,1"]})
    if problem == "truncated":
        server.raw[FILE] = gz([f"{A},09:50:00,EUR,10,1"] * 50)[:-20]
    elif problem == "rejected":
        server.fail[FILE] = FileRejectedError("HTTP 410")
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
    assert server.calls == [FILE]  # neither read nor given up


def test_unusable_files_in_a_row_stop_the_run(tmp_path):
    rejected = {s.name: FileRejectedError("HTTP 410") for s in slots(NOW)}
    server = FakeServer(fail=rejected)
    result = collector(tmp_path, server).sync([A], NOW)
    assert result.error and len(server.calls) == gettex.MAX_REJECTED_IN_A_ROW


def test_a_failed_write_leaves_the_file_unread(tmp_path, monkeypatch):
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]})
    c = collector(tmp_path, server)

    def full(*args, **kw):
        raise OSError(28, "No space left on device")

    monkeypatch.setattr(c.store.cache, "save", full)
    result = c.sync([A], NOW)
    assert result.error and "store" in result.error and FILE not in c.store.files()["read"]
    monkeypatch.undo()
    server.calls.clear()
    c.sync([A], NOW)
    assert server.calls[0] == FILE and c.store.candles(A, "1m")["close"].tolist() == [10.0]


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
    other = name("2026-03-10 11:00")
    c.store.save_files({"read": {other: [B]}, "gone": [], "missing": {}}, NOW)
    c.sync([A], NOW)
    assert c.store.files()["read"][other] == [A, B] and c.store.files()["read"][FILE] == [A]


def test_reading_a_file_twice_counts_its_trades_once(tmp_path):
    """A crash after the candles were stored but before the state was saved reads the file again."""
    server = FakeServer({FILE: [f"{A},09:50:00,EUR,10,3"], OTHER: [f"{A},09:50:10,EUR,11,2"]})
    c = collector(tmp_path, server)
    c.sync([A], NOW)
    (c.store.folder / "files.json").unlink()  # the state was lost
    c.sync([A], NOW)
    assert c.store.candles(A, "1m")["volume"].tolist() == [5.0]
    assert c.store.candles(A, "1d")["volume"].tolist() == [5.0]


def test_a_trade_after_its_slot_stays_with_its_file(tmp_path):
    """A row dated just after its slot's end is kept in the slot's last minute, so storing the
    next file (which replaces its own slot's minutes) doesn't drop it."""
    server = FakeServer({FILE: [f"{A},10:00:00.2,EUR,10,1"],  # late, in the 10:00 file
                         name("2026-03-10 10:15"): [f"{A},10:00:30,EUR,11,2"]})
    c = collector(tmp_path, server)
    c.sync([A], NOW)
    minutes = c.store.candles(A, "1m")
    assert list(minutes.index) == [ts("2026-03-10 09:59"), ts("2026-03-10 10:00")]
    assert minutes["volume"].tolist() == [1.0, 2.0]


def test_a_second_app_does_not_collect_at_the_same_time(tmp_path, caplog):
    caplog.set_level("INFO", logger="tradebot.data.gettex")
    first = collector(tmp_path, FakeServer())
    first.store.lock()
    server = FakeServer()
    result = collector(tmp_path, server).sync([A], NOW)
    assert result.error and server.calls == [] and "skipped" in caplog.text
    first.store.unlock()
    assert not first.store.lock_path.exists()


def test_a_lock_left_by_a_gone_process_is_taken_over(tmp_path):
    store = GettexStore(tmp_path)
    store.lock_path.write_text("999999999-dead", encoding="utf-8")  # no such process
    server = FakeServer()
    c = GettexCollector(store, server, is_enabled=lambda: True, pause=0)
    c.sync([A], NOW)
    assert server.calls and not store.lock_path.exists()


def test_a_hung_apps_lock_is_taken_over_and_never_released_by_the_old_holder(tmp_path):
    old = GettexStore(tmp_path)
    old.lock()
    stale = time.time() - gettex.LOCK_STALE - 1
    os.utime(old.lock_path, (stale, stale))
    new = GettexStore(tmp_path)
    new.lock()
    old.unlock()  # the hung app wakes up: the lock is no longer its own
    assert new.lock_path.exists()
    new.unlock()
    assert not new.lock_path.exists()


def test_files_older_than_a_day_are_forgotten(tmp_path):
    c = collector(tmp_path, FakeServer({FILE: [f"{A},09:50:00,EUR,10,1"]}))
    c.sync([A], NOW)
    assert FILE in c.store.files()["read"]
    c.sync([A], NOW + pd.Timedelta(days=2))
    assert FILE not in c.store.files()["read"] and FILE not in c.store.files()["gone"]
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
    server = FakeServer()
    server.raw[FILE] = body
    real = server.__call__

    def open_url(url):
        out = real(url)
        return nullcontext(Stream(body)) if FILE in url else out

    c = GettexCollector(GettexStore(tmp_path), open_url, is_enabled=lambda: True, pause=0)
    c.sync([A], NOW)
    assert reads and -1 not in reads and max(reads) < len(body)
    assert c.store.candles(A, "1m")["close"].tolist() == [10.0]


# -- the store --------------------------------------------------------------------------------
def test_the_store_lives_in_the_data_folder_not_the_cache(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))
    assert GettexStore().folder == tmp_path / "data" / "gettex"


def test_the_tests_never_touch_the_real_data_folder():
    from tradebot.config import os_data_dir

    home = os.path.expanduser("~")
    assert not str(os_data_dir()).startswith(os.path.join(home, ".local"))
    assert not os.environ["XDG_DATA_HOME"].startswith(os.path.join(home, ".local"))
    assert not str(GettexStore().folder).startswith(home + os.sep + ".")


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
    def __init__(self, status, headers=None):
        self.status_code, self.raw, self.closed = status, io.BytesIO(b"gz"), False
        self.headers = headers or {}

    def close(self):
        self.closed = True


@pytest.mark.parametrize("status, error", [(200, None), (404, FileMissingError),
                                           (410, FileRejectedError), (503, ServerError),
                                           (429, BackOffError), (403, BackOffError),
                                           (401, BackOffError)])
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


@pytest.mark.parametrize("header, wait", [
    (None, gettex.THROTTLED), ("120", pd.Timedelta(minutes=2)), ("5", pd.Timedelta(minutes=1)),
    ("999999", pd.Timedelta(days=1)), ("soon", gettex.THROTTLED)])
def test_a_429_waits_as_long_as_the_server_asks(monkeypatch, header, wait):
    import requests

    response = Response(429, {"Retry-After": header} if header else {})
    monkeypatch.setattr(requests, "get", lambda url, **kw: response)
    with pytest.raises(BackOffError) as err:
        gettex._open_url("https://example.invalid/f.csv.gz")
    assert err.value.wait == wait


def test_a_429_with_a_date_waits_until_then():
    later = pd.Timestamp.now(tz="UTC") + pd.Timedelta(minutes=10)
    wait = gettex.retry_after(later.strftime("%a, %d %b %Y %H:%M:%S GMT"), gettex.THROTTLED)
    assert pd.Timedelta(minutes=9) < wait <= pd.Timedelta(minutes=10)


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


class Down(Daily):
    """EODHD, down."""

    def fetch(self, symbol, timeframe, start, end):
        raise DataUnavailable("HTTP 503")


def offline_after(tmp_path, *now) -> bool:
    """Fills the disk cache with EODHD's days and gettex's newer ones from 25 Feb, then asks from
    21 Feb (a new engine, so from the disk: the providers are asked for the days before the cached
    ones and after them) with the providers ``now`` and says whether that is offline."""
    from tradebot.data.cache import DiskCache

    disk, store = DiskCache(tmp_path / "cache"), store_with_candles(tmp_path)
    first = MarketDataEngine([Daily(), GettexProvider(store, lambda: True)], disk=disk)
    assert not first.get_ohlc(A, "1d", start=ts("2026-02-25"), end=ts("2026-03-11")).attrs.get(
        "offline")
    providers = [GettexProvider(store, lambda: True) if p == "gettex" else p for p in now]
    df = MarketDataEngine(providers, disk=disk).get_ohlc(A, "1d", start=ts("2026-02-21"),
                                                         end=ts("2026-03-11"))
    assert df["close"].iloc[-1] == 11.0
    return bool(df.attrs.get("offline"))


def test_a_mixed_answer_is_not_offline(tmp_path):
    """Yahoo fails, EODHD answers, gettex answers up to the last candle: live, not offline."""
    assert not offline_after(tmp_path, Failing(), Daily(), "gettex")


def test_a_last_candle_only_from_the_cache_is_offline(tmp_path):
    """EODHD answers its older days, but the newest candle shown is the cached gettex one."""
    assert offline_after(tmp_path, Failing(), Daily())


def test_eodhd_down_and_only_an_old_gettex_candle_is_offline(tmp_path):
    assert offline_after(tmp_path, Down())


def test_new_trades_forget_ratios_with_their_isin_as_a_leg(tmp_path):
    engine = MarketDataEngine([], disk=None)
    engine._cache.update({(f"{A}:SAP.DE", "1d", 1, 2): "a", ("BTC/EUR", "1d", 1, 2): "b",
                          (B, "1d", 1, 2): "c"})
    engine.clear_memory({A})
    assert sorted(engine._cache) == [("BTC/EUR", "1d", 1, 2), (B, "1d", 1, 2)]


def test_peek_reads_a_cached_series_once(tmp_path, monkeypatch):
    from tradebot.data import cache
    from tradebot.data.cache import DiskCache

    disk = DiskCache(tmp_path / "cache")
    engine = gettex_engine(tmp_path, Failing(), disk=disk)
    engine.get_ohlc(A, "1d", start=ts("2026-03-01"), end=ts("2026-03-11"))
    opened = []
    real = cache.np.load
    monkeypatch.setattr(cache.np, "load", lambda *a, **kw: opened.append(a[0]) or real(*a, **kw))
    assert engine.peek(A, "1d").attrs["last_source"] == "gettex"
    assert len(opened) == 1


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
    """``latest_price`` answers ``price`` or, with None, raises like the real one with no close
    in the last ten days; ``peek`` (disk only) says the last candle came from ``source``."""

    def __init__(self, price: float | None, source: str = "eodhd"):
        self.price, self.source, self.calls = price, source, []

    def latest_price(self, symbol):
        self.calls.append(("latest_price", symbol))
        if self.price is None:
            raise DataUnavailable(f"{symbol}: no close in the last ten days")
        return self.price

    def latest_close(self, symbol):
        return self.latest_price(symbol), self.source, pd.Timestamp("2026-03-09 12:00", tz="UTC")

    def peek(self, *a, **kw):  # the cache may be off: the note comes from the answer itself
        return None

    def get_ohlc(self, *a, **kw):
        raise AssertionError("valuing asks no provider beyond latest_price")


def gettex_on(monkeypatch):
    monkeypatch.setattr(gettex, "enabled", lambda: True)


def stored_trade(days_ago: int, price: float = 12.5) -> pd.Timestamp:
    """One gettex trade of A ``days_ago`` days ago at noon, in the (per-test) data folder."""
    when = pd.Timestamp.now(tz="UTC").normalize() - pd.Timedelta(days=days_ago) \
        + pd.Timedelta(hours=12)
    GettexStore().add_file(A, Slot(when + pd.Timedelta(minutes=15), "mund"),
                           minute_candles([Trade(A, when, price, 1)])[A])
    return when


def test_with_gettex_off_a_holding_is_valued_as_before():
    from tradebot.portfolio_account import latest_price

    stored_trade(30)  # even with old trades stored
    engine, notes = Engine(None), {}
    with pytest.raises(DataUnavailable):
        latest_price(engine, A, notes)
    assert engine.calls == [("latest_price", A)] and notes == {}
    engine = Engine(7.0, "gettex")
    assert latest_price(engine, A, notes) == 7.0
    assert engine.calls == [("latest_price", A)] and notes == {}


def test_a_holding_without_a_recent_close_takes_its_last_gettex_trade(monkeypatch):
    from tradebot.portfolio_account import latest_price

    gettex_on(monkeypatch)
    when = stored_trade(30)
    engine, notes = Engine(None), {}
    assert latest_price(engine, A, notes) == 12.5
    assert engine.calls == [("latest_price", A)]  # the store is read directly, nothing re-asked
    day = when.tz_convert("Europe/Berlin")
    assert notes == {A: (f"gettex, 15 min delayed, last trade {day:%Y-%m-%d}", day.normalize())}


def test_a_gettex_trade_older_than_the_lookback_is_not_used(monkeypatch):
    from tradebot.portfolio_account import GETTEX_LOOKBACK, latest_price

    gettex_on(monkeypatch)
    stored_trade(GETTEX_LOOKBACK.days + 2)
    with pytest.raises(DataUnavailable):
        latest_price(Engine(None), A, {})
    stored_trade(GETTEX_LOOKBACK.days - 2, price=4.0)
    assert latest_price(Engine(None), A, {}) == 4.0


def test_a_recent_price_is_noted_only_when_it_came_from_gettex(monkeypatch):
    from tradebot.portfolio_account import latest_price

    gettex_on(monkeypatch)
    notes = {}
    assert latest_price(Engine(7.0, "eodhd"), A, notes) == 7.0 and notes == {}
    assert latest_price(Engine(7.0, "gettex"), A, notes) == 7.0
    assert notes[A][0] == "gettex, 15 min delayed, last trade 2026-03-09"
    assert notes[A][1] == pd.Timestamp("2026-03-09 13:00", tz="Europe/Berlin")


def test_a_lower_case_isin_falls_back_to_its_gettex_trade(monkeypatch):
    from tradebot.portfolio_account import latest_price

    gettex_on(monkeypatch)
    stored_trade(30)
    assert latest_price(Engine(None), A.lower(), {}) == 12.5


def test_a_ticker_never_falls_back_to_gettex(monkeypatch):
    from tradebot.portfolio_account import latest_price

    gettex_on(monkeypatch)
    with pytest.raises(DataUnavailable):
        latest_price(Engine(None), "AAPL", {})


def test_the_valued_portfolio_carries_the_price_notes(monkeypatch):
    from tradebot.core.models import Position
    from tradebot.portfolio import DividendInfo
    from tradebot.portfolio_account import value_holdings
    from tradebot.portfolio_prices import PriceRules

    gettex_on(monkeypatch)
    stored_trade(30)
    rules = PriceRules(currency_of=lambda s: "EUR", base="EUR")
    pf = value_holdings({"scalable": [Position(A, 2, 10.0)]}, Engine(None), rules,
                        describe=lambda s: ("", ""), dividends=lambda s: DividendInfo(0.0, 0.0))
    assert pf.holdings[0].price == 12.5
    assert list(pf.price_notes) == [A]
    assert pf.price_notes[A].startswith("gettex, 15 min delayed, last trade ")
    assert list(pf.price_days) == [A]


def test_a_recent_gettex_price_is_noted_with_the_cache_off(monkeypatch):
    """With ``[cache] enabled = false`` there is nothing to peek at: the note comes from the
    answer that gave the price."""
    from tradebot.portfolio_account import latest_price

    gettex_on(monkeypatch)
    stored_trade(2)
    engine = MarketDataEngine([Failing(), GettexProvider(GettexStore(), lambda: True)], disk=None)
    notes = {}
    assert latest_price(engine, A, notes) == 12.5
    assert notes[A][0].startswith("gettex, 15 min delayed, last trade ")
