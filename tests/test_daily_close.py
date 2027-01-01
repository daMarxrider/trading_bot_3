# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""When a candle counts as closed (#483): daily stock candles start at the exchange's midnight, the bot wakes at 00:00
UTC. Offline, with a fixed clock."""

import pandas as pd
import pytest

from tradebot.core.timeframes import candle_close
from tradebot.live import TradingBot, candles
from tradebot.live.candles import OldCandles, check_candles, closes_at, drop_forming

from .test_bot_manager import FakeBroker
from .test_services import Scripted


@pytest.fixture
def clock(monkeypatch):
    """``clock("2026-07-14 00:00:02")`` sets the time (UTC)."""
    def at(now):
        fixed = pd.Timestamp(now, tz="UTC")

        class Clock(pd.Timestamp):
            @classmethod
            def now(cls, tz=None):
                return fixed

        monkeypatch.setattr(candles.pd, "Timestamp", Clock)

    return at


def frame(days, zone):
    """Candles that start at midnight in ``zone``, as Yahoo stamps them; the close is the day of the month."""
    idx = pd.DatetimeIndex([pd.Timestamp(d, tz=zone) for d in days]).tz_convert("UTC")
    close = [float(d[-2:]) for d in days]
    return pd.DataFrame(dict.fromkeys(("open", "high", "low", "close"), close), index=idx)


def last_closed(days, zone, symbol, timeframe="1d"):
    df = drop_forming(frame(days, zone), symbol, timeframe)
    check_candles(df, symbol, timeframe)
    return df["close"].iloc[-1]


WEEK = ["2026-07-09", "2026-07-10", "2026-07-13"]  # Thursday, Friday, Monday


def test_a_us_stock_bot_acts_on_the_day_that_just_ended(clock):
    broker, algo = FakeBroker(), Scripted()
    broker.get_klines = lambda *a: frame(WEEK, "America/New_York")
    algo.next = 1.0
    bot = TradingBot(broker, algo, "AAPL", "1d")
    monday = pd.Timestamp("2026-07-13 15:00", tz="UTC").timestamp()
    wakes = pd.Timestamp(candle_close(monday, "1d") + 2, unit="s", tz="UTC")
    clock(str(wakes.tz_localize(None)))
    assert bot.step().price == 13.0, "Monday's close, not Friday's"


@pytest.mark.parametrize("now, day", [
    ("2026-07-13 14:00", 10.0), ("2026-07-13 20:01", 10.0),  # trading, then a moment after the close: the next wake-up
    ("2026-07-14 00:00", 13.0), ("2026-07-14 03:59", 13.0)])
def test_new_york_in_summer(clock, now, day):
    clock(now)
    assert last_closed(WEEK, "America/New_York", "AAPL") == day


@pytest.mark.parametrize("zone, symbol, days, now, day", [
    ("America/New_York", "AAPL", ["2026-12-04", "2026-12-07"], "2026-12-08 00:00:02", 7.0),  # winter
    ("America/New_York", "AAPL", ["2026-11-25", "2026-11-27"], "2026-11-28 00:00:02", 27.0),  # a half day, a Friday
    ("America/New_York", "AAPL", ["2026-03-06", "2026-03-09"], "2026-03-10 00:00:02", 9.0),  # the clocks went forward
    ("America/New_York", "AAPL", ["2026-10-30", "2026-11-02"], "2026-11-03 00:00:02", 2.0),  # and back
    ("America/New_York", "AAPL", WEEK, "2026-07-12 12:00", 10.0),  # a weekend with Friday as the newest closed
    ("America/Sao_Paulo", "PETR4.SA", WEEK, "2026-07-14 00:00:02", 13.0),
    ("America/Vancouver", "X.V", WEEK, "2026-07-14 00:00:02", 13.0),
    ("Europe/Berlin", "SAP.DE", WEEK, "2026-07-13 15:00", 10.0), ("Europe/Berlin", "SAP.DE", WEEK, "2026-07-13 22:00", 13.0),
    ("Europe/Berlin", "SAP.DE", ["2026-12-04", "2026-12-07"], "2026-12-08 00:00:02", 7.0),
    ("Europe/London", "BP.L", ["2026-12-04", "2026-12-07"], "2026-12-07 23:59", 4.0),
    ("Europe/London", "BP.L", ["2026-12-04", "2026-12-07"], "2026-12-08 00:00:02", 7.0),
    ("Asia/Tokyo", "7203.T", WEEK, "2026-07-13 00:00:02", 10.0), ("Asia/Tokyo", "7203.T", WEEK, "2026-07-13 15:00", 13.0),
    ("Australia/Sydney", "BHP.AX", ["2026-12-04", "2026-12-07"], "2026-12-07 05:00", 4.0),
    ("Pacific/Auckland", "AIR.NZ", ["2026-12-04", "2026-12-07"], "2026-12-07 00:00:02", 4.0),  # 13:00 there: trading
    ("Pacific/Auckland", "AIR.NZ", ["2026-12-04", "2026-12-07"], "2026-12-07 11:00", 7.0)])
def test_the_newest_closed_day(clock, zone, symbol, days, now, day):
    clock(now)
    days = [d for d in days if pd.Timestamp(d, tz=zone).tz_convert("UTC") <= pd.Timestamp(now, tz="UTC")]
    assert last_closed(days, zone, symbol) == day


@pytest.mark.parametrize("zone, symbol", [("America/New_York", "AAPL"), ("Europe/Berlin", "SAP.DE"), ("UTC", "BTC/USDT")])
def test_a_week_is_closed_when_the_bot_wakes_on_monday(clock, zone, symbol):
    clock("2026-07-19 20:00")
    assert last_closed(["2026-07-06", "2026-07-13"], zone, symbol, "1w") == 6.0
    clock("2026-07-20 00:00:02")
    assert last_closed(["2026-07-06", "2026-07-13"], zone, symbol, "1w") == 13.0


@pytest.mark.parametrize("zone, symbol", [("America/New_York", "AAPL"), ("Asia/Tokyo", "7203.T"),
                                          ("Pacific/Auckland", "AIR.NZ"), ("UTC", "BTC/USDT")])
def test_a_month_of_30_days_is_closed_on_the_first_of_the_next(clock, zone, symbol):
    clock("2026-11-30 23:59")
    assert last_closed(["2026-10-02", "2026-11-01"], zone, symbol, "1mo") == 2.0
    clock("2026-12-01 00:00:02")
    assert last_closed(["2026-10-02", "2026-11-01"], zone, symbol, "1mo") == 1.0


@pytest.mark.parametrize("timeframe", ["1h", "1d", "1w"])
def test_a_coins_candle_lasts_its_full_length_whatever_the_hour_it_starts_at(timeframe):
    for start in pd.date_range("2026-07-13", periods=24, freq="h", tz="UTC"):
        assert closes_at(start, timeframe, "BTC/USDT") == start + candles.to_timedelta(timeframe)


def test_the_legs_of_a_pair_close_together(clock):
    clock("2026-07-14 00:00:02")
    both = frame(WEEK, "America/New_York")
    for legs in (("KO", "PEP"), ("KO", "BTC/USD"), ("BTC/USD", "KO")):
        assert drop_forming(both["close"], legs, "1d").iloc[-1] == 13.0
        check_candles(both, legs, "1d")


def test_hourly_stock_candles_last_an_hour():
    start = pd.Timestamp("2026-07-13 13:30", tz="UTC")
    assert closes_at(start, "1h", "AAPL") == start + pd.Timedelta(hours=1)


def test_a_source_that_lacks_the_last_week_is_still_noticed(clock):
    clock("2026-07-20 12:00")
    with pytest.raises(OldCandles, match="too old"):
        last_closed(WEEK[:2], "America/New_York", "AAPL")


def test_a_long_weekend_is_still_no_dead_source(clock):
    clock("2026-04-08 00:00:02")  # Xetra's Easter, for a US listing that kept the same days
    assert last_closed(["2026-04-01", "2026-04-02"], "America/New_York", "AAPL") == 2.0
