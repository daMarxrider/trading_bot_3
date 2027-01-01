# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Live bots don't trade on old candles (#466): a dead source, a source stuck in the past, and markets that are only
closed. Offline."""

import pandas as pd
import pytest

from tradebot.brokers.base import BaseBroker
from tradebot.core.models import AssetClass, Order, OrderStatus, OrderType
from tradebot.data import MarketDataEngine
from tradebot.data.cache import DiskCache
from tradebot.data.providers import BaseDataProvider
from tradebot.live import PairBot, TradingBot, candles
from tradebot.live.candles import OldCandles, check_candles

from .test_services import Scripted


def frame(starts) -> pd.DataFrame:
    return pd.DataFrame(dict.fromkeys(("open", "high", "low", "close"), 100.0), index=pd.DatetimeIndex(starts))


def check_at(monkeypatch, now, last, symbol, timeframe):
    """Check candles whose last closed one starts at ``last``, at the time ``now`` (UTC)."""
    at = pd.Timestamp(now, tz="UTC")

    class Clock(pd.Timestamp):
        @classmethod
        def now(cls, tz=None):
            return at

    with monkeypatch.context() as m:
        m.setattr(candles.pd, "Timestamp", Clock)
        check_candles(frame([pd.Timestamp(last, tz="UTC")]), symbol, timeframe)


@pytest.mark.parametrize("now, last, timeframe", [
    ("2026-12-02 15:00:02", "2026-12-02 14:00", "1h"),  # just closed
    ("2026-12-02 15:00:02", "2026-12-02 13:00", "1h"),  # the next one is a moment late
    ("2026-12-02 00:00:02", "2026-12-01", "1d"), ("2026-12-02 23:59", "2026-12-01", "1d"),
    ("2026-12-13 23:00", "2026-11-30", "1w"), ("2026-12-31 23:00", "2026-11-01", "1mo")])
def test_the_newest_closed_candle_of_a_coin_is_fine(monkeypatch, now, last, timeframe):
    check_at(monkeypatch, now, last, "BTC/USDT", timeframe)


@pytest.mark.parametrize("now, last, timeframe", [
    ("2026-12-02 15:16", "2026-12-02 13:00", "1h"), ("2026-12-02 15:03:02", "2026-12-02 15:00", "1m"),
    ("2026-12-02 00:16", "2026-11-30", "1d"), ("2026-12-16 12:00", "2026-11-30", "1w"),
    ("2027-01-02", "2026-11-01", "1mo")])
def test_a_coin_trades_around_the_clock_so_a_missing_candle_is_noticed(monkeypatch, now, last, timeframe):
    with pytest.raises(OldCandles, match="too old to trade on"):
        check_at(monkeypatch, now, last, "BTC/USDT", timeframe)


@pytest.mark.parametrize("now, last, timeframe", [
    ("2026-11-30 14:30", "2026-11-27 17:30", "1h"),  # over Thanksgiving and the weekend
    ("2026-04-07 07:00", "2026-04-02 15:00", "1h"),  # Xetra over Easter
    ("2026-04-08 00:00:02", "2026-04-01 22:00", "1d"), ("2026-12-29 08:00", "2026-12-24 12:00", "30m")])
def test_a_closed_stock_market_is_no_dead_source(monkeypatch, now, last, timeframe):
    check_at(monkeypatch, now, last, "SAP.DE", timeframe)


def test_a_stock_without_candles_for_a_week_is_noticed(monkeypatch):
    with pytest.raises(OldCandles):
        check_at(monkeypatch, "2026-12-10 15:00", "2026-12-03 15:00", "SAP.DE", "1h")


def test_no_candles_at_all_are_refused():
    with pytest.raises(OldCandles, match="no closed 1d candle"):
        check_candles(frame([]), "BTC/USDT", "1d")


# -- with the data engine: the source dies, the cache stays ---------------------------------------------------------------
class Source(BaseDataProvider):
    """Hourly candles up to now, the running hour included; ``up = False``: it doesn't answer."""

    asset_classes = frozenset(AssetClass)

    def __init__(self, name="source", up=True):
        self.name, self.up = name, up

    def fetch(self, symbol, timeframe, start, end):
        if not self.up:
            raise ConnectionError("no route to host")
        now = pd.Timestamp.now(tz="UTC").floor("h")
        df = frame(pd.date_range(end=now, periods=300, freq="h"))
        return df[(df.index >= start) & (df.index < end)]


class Desk(BaseBroker):  # its candles come from the data engine, as for stocks and the paper account
    name = "test-desk"

    def __init__(self, data):
        super().__init__(data=data)
        self.orders = []

    def get_ticker(self, symbol):
        raise NotImplementedError

    def place_order(self, symbol, side, amount, type=OrderType.MARKET, price=None):
        self.orders.append((symbol, side.value))
        return Order("1", symbol, side, type, amount, 100.0, OrderStatus.CLOSED, amount)

    def cancel_order(self, order_id, symbol=None):
        return False

    def get_balance(self):
        return {}


@pytest.fixture
def engine(tmp_path):
    """Engines on one disk cache: the first fills it, later ones start with what it has."""
    def make(*providers):
        return MarketDataEngine(list(providers), disk=DiskCache(tmp_path / "cache"), currency_lookup=lambda s: "EUR")

    return make


def bot_on(data, symbol):
    broker, algo = Desk(data), Scripted()
    algo.next = 1.0
    return TradingBot(broker, algo, symbol, "1h", history=100, dry_run=False), broker


@pytest.mark.parametrize("symbol", ["SAP.DE", "BTC/USDT"])
def test_a_bot_does_not_buy_on_the_cache_of_a_dead_source(engine, symbol):
    source = Source()
    bot, broker = bot_on(engine(source), symbol)
    assert len(bot.closed_candles()) == 99  # up to date, and now in the cache
    source.up = False
    bot, broker = bot_on(engine(source), symbol)
    with pytest.raises(OldCandles, match="doesn't answer"):
        bot.step()
    assert broker.orders == []
    source.up = True
    bot, broker = bot_on(engine(source), symbol)
    assert bot.step().action == "buy"


def test_one_dead_source_of_two_is_no_harm(engine):
    bot_on(engine(Source()), "BTC/USDT")[0].closed_candles()
    bot, _ = bot_on(engine(Source("blocked", up=False), Source()), "BTC/USDT")
    assert bot.step().action == "buy"


@pytest.fixture
def wants_in(monkeypatch):
    monkeypatch.setattr("tradebot.live.pairs.next_side", lambda *a: 1.0)


def test_a_pair_bot_does_not_open_on_the_cache_of_a_dead_source(engine, wants_in, monkeypatch):
    legs, source, sent = ("AAA/USDT:USDT", "BBB/USDT:USDT"), Source(), []
    monkeypatch.setattr("tradebot.notify.notify", lambda kind, title, text: sent.append((kind, title)))
    PairBot(Desk(engine(source)), legs, history=100).closed_closes()
    source.up = False
    broker = Desk(engine(source))
    PairBot(broker, legs, history=100, dry_run=False).run(max_steps=1)
    assert broker.orders == [] and sent == [("error", "Pair bot step failed: AAA/USDT:USDT:BBB/USDT:USDT")]


def test_a_stale_second_leg_counts_after_its_conversion_too(engine):
    source = Source()
    engine(source).pair_legs(("SAP.DE", "AAPL"), "1h", bars=50)
    source.up = False
    data = engine(source)
    data.currency_lookup = {"SAP.DE": "EUR", "AAPL": "EUR"}.get
    assert all(leg.attrs["stale"] for leg in data.pair_legs(("SAP.DE", "AAPL"), "1h", bars=50))
