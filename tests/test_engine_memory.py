# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What the data engine holds in memory (#419): bounded, and still there for a repeated request."""

import pandas as pd
import pytest

from tradebot.core.models import AssetClass
from tradebot.data import engine as eng
from tradebot.data.providers import BaseDataProvider

START, END = pd.Timestamp("2026-01-01", tz="UTC"), pd.Timestamp("2026-01-11", tz="UTC")


class Minutes(BaseDataProvider):
    """A price of 1 in every minute asked for; counts the requests."""

    name = "minutes"
    asset_classes = frozenset(AssetClass)
    timeframes = frozenset({"1m", "1h", "1d"})
    calls = 0

    def fetch(self, symbol, timeframe, start, end):
        self.calls += 1
        step = {"1m": "min", "1h": "h", "1d": "D"}[timeframe]
        idx = pd.date_range(start.ceil(step), end, freq=step, inclusive="left")
        return pd.DataFrame(1.0, index=idx, columns=["open", "high", "low", "close", "volume"])


@pytest.fixture
def provider():
    return Minutes()


@pytest.fixture
def engine(provider):
    return eng.MarketDataEngine([provider], disk=None)


def test_repeated_requests_for_the_latest_candles_are_not_piled_up(engine):
    for _ in range(20):
        engine.get_ohlc("X/USDT", "1m", bars=500)
    assert len(engine._cache) == 0


def test_repeated_latest_prices_are_not_piled_up(engine):
    for _ in range(20):
        engine.latest_price("X/USDT")
    assert len(engine._cache) == 0


def test_the_latest_candles_are_asked_for_again_each_time(engine, provider):
    engine.get_ohlc("X/USDT", "1m", bars=500)
    engine.get_ohlc("X/USDT", "1m", bars=500)
    assert provider.calls == 2


def test_the_same_range_is_served_from_memory(engine, provider):
    first = engine.get_ohlc("X/USDT", "1h", START, END)
    assert engine.get_ohlc("X/USDT", "1h", START, END) is first
    assert provider.calls == 1


def test_the_last_candles_before_a_fixed_day_are_served_from_memory(engine, provider):
    engine.get_ohlc("X/USDT", "1h", end=END, bars=50)
    engine.get_ohlc("X/USDT", "1h", end=END, bars=50)
    assert provider.calls == 1


def test_the_longest_unused_range_goes_when_the_memory_is_full(engine, provider, monkeypatch):
    monkeypatch.setattr(eng, "MEMORY_CANDLES", 500)  # two of the 240-candle ranges
    engine.get_ohlc("A/USDT", "1h", START, END)
    engine.get_ohlc("B/USDT", "1h", START, END)
    engine.get_ohlc("A/USDT", "1h", START, END)  # used again: B is now the oldest
    engine.get_ohlc("C/USDT", "1h", START, END)
    engine.get_ohlc("A/USDT", "1h", START, END)
    assert (len(engine._cache), provider.calls) == (2, 3)


def test_a_range_longer_than_the_memory_is_still_held(engine, provider, monkeypatch):
    monkeypatch.setattr(eng, "MEMORY_CANDLES", 100)
    engine.get_ohlc("A/USDT", "1h", START, END)
    engine.get_ohlc("A/USDT", "1h", START, END)
    assert provider.calls == 1


def test_the_number_of_short_ranges_is_bounded_too(engine, monkeypatch):
    monkeypatch.setattr(eng, "MEMORY_FRAMES", 3)
    for days in range(1, 8):
        engine.get_ohlc("A/USDT", "1h", START, START + pd.Timedelta(days=days))
    assert len(engine._cache) == 3


def test_clearing_the_memory_forgets_every_range(engine, provider):
    engine.get_ohlc("X/USDT", "1h", START, END)
    engine.clear_memory()
    engine.get_ohlc("X/USDT", "1h", START, END)
    assert provider.calls == 2


# -- candles fetched moments ago -------------------------------------------------------------------------

class Clock:
    """The engine's clocks, both set by hand."""

    def __init__(self, monkeypatch, text):
        self.now = pd.Timestamp(text, tz="UTC")
        clock = self

        class Stamp(pd.Timestamp):
            @classmethod
            def now(cls, tz=None):
                return clock.now

        monkeypatch.setattr(eng.pd, "Timestamp", Stamp)
        monkeypatch.setattr(eng.time, "monotonic", lambda: clock.now.timestamp())


@pytest.fixture
def on_disk(provider, tmp_path):
    from tradebot.data.cache import DiskCache

    return eng.MarketDataEngine([provider], disk=DiskCache(tmp_path / "candles"))


def test_candles_fetched_just_before_a_close_are_fetched_again_after_it(on_disk, provider, monkeypatch):
    clock = Clock(monkeypatch, "2026-12-25 11:59:40")
    on_disk.get_ohlc("X/USDT", "1h", bars=100)
    clock.now += pd.Timedelta(seconds=25)
    on_disk.get_ohlc("X/USDT", "1h", bars=100)
    assert provider.calls == 2


def test_candles_fetched_moments_ago_within_the_same_candle_are_not_fetched_again(on_disk, provider, monkeypatch):
    clock = Clock(monkeypatch, "2026-12-25 11:30:00")
    on_disk.get_ohlc("X/USDT", "1h", bars=100)
    clock.now += pd.Timedelta(seconds=25)
    on_disk.get_ohlc("X/USDT", "1h", bars=100)
    assert provider.calls == 1
