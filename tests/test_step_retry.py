# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A bot with a position whose step failed or couldn't sell tries again in the same candle, with its known stop on (#500).
It never sells twice, never buys late and never retries without a pause. Offline, with a fake account and a fake clock."""

import ccxt
import pandas as pd
import pytest

from tradebot.algorithms.combo import check
from tradebot.live import TradingBot
from tradebot.live import bot as live
from tradebot.live.manager import BotManager, BotSet, BotSpec

from .test_bot_manager import FakeBroker, algos, config_dir  # noqa: F401 (fixtures)
from .test_bots_stream import Stream
from .test_failed_exits import Refusing
from .test_services import Scripted

LEVELS = {"position": 1.0, "stop": 95.0}


class Source(Refusing):
    """``down``: raised by every request for candles until it is None; ``asked`` counts them."""

    down, asked = None, 0

    def get_klines(self, *a):
        self.asked += 1
        if self.down:
            raise self.down
        return super().get_klines(*a)


class Desk:
    """One live bot on daily candles at noon; ``later(seconds)`` moves the clock on and runs the scheduler once."""

    def __init__(self, folder, algos, sent):  # noqa: F811
        self.folder, self.algo, self.broker, self.sent = folder, algos.setdefault("x", Scripted()), Source(), sent
        self.now = pd.Timestamp.now(tz="UTC").floor("1D").timestamp() + 12 * 3600
        self.m = None

    def start(self):
        if self.m:
            self.m.shutdown()
        self.stream = Stream()
        self.m = BotManager(BotSet([BotSpec("x", "ETH/USDT", "x", mode="live", timeframe="1d")]),
                            broker_factory=lambda *_: self.broker, allow_live=True, state_path=self.folder,
                            stream_factory=lambda *_: self.stream, clock=lambda: self.now)
        self.m.start("x")
        return self.later(0)

    def later(self, seconds):
        self.now += seconds
        return [ev for _, ev in self.m.tick()]

    def next_candle(self, target):
        """The step at a close: as if the one before had gone well."""
        self.algo.next = target
        self.bot.retry_pause, self.runner.next_due = 0.0, self.now
        return self.later(0)

    @property
    def runner(self):
        return self.m._runners["x"]

    @property
    def bot(self):
        return self.runner.bot

    @property
    def sides(self):
        return [side.value for _, side, _ in self.broker.orders]


@pytest.fixture
def desk(tmp_path, algos, monkeypatch):  # noqa: F811
    sent = []
    monkeypatch.setattr("tradebot.notify.notify", lambda *a, **k: sent.append(a))
    monkeypatch.setattr(live, "exit_levels", lambda a, df: dict(LEVELS, take_profits=[]) if a.next > 0 else None)
    d = Desk(tmp_path, algos, sent)
    d.algo.next = 1.0
    assert [ev.action for ev in d.start()] == ["buy"]
    yield d
    d.m.shutdown()


def test_after_a_restart_without_candles_the_stop_is_back_in_seconds(desk):
    desk.broker.down = ConnectionError("no route")
    assert desk.start() == [] and desk.bot.levels is None
    desk.broker.down = None
    assert desk.later(4) == [] and desk.bot.levels is None, "still pausing"
    desk.later(1)
    desk.stream.send(94.0)
    assert [ev.action for ev in desk.later(1)] == ["sell"] and desk.sides == ["buy", "sell"]


def test_the_pauses_grow_and_the_user_is_told_once_per_candle(desk):
    desk.broker.down, tries, started = ConnectionError("no route"), [], desk.now
    desk.start()
    for second in range(1, 2000):
        before = desk.broker.asked
        desk.later(1)
        if desk.broker.asked > before:
            tries.append(second)
    assert [b - a for a, b in zip([0] + tries, tries)][:9] == [5, 10, 20, 40, 80, 160, 300, 300, 300]
    assert [title for _, title, _ in desk.sent] == ["Bot step failed: x"]
    assert "holds a position, so it tries again" in desk.sent[0][2]
    for now in range(0, 12 * 3600 + 10, 5):
        desk.now = max(desk.now, started + now)
        desk.later(0)
    assert len(desk.sent) == 2, "and again with the next candle"


@pytest.mark.parametrize("refused", [ccxt.InvalidOrder("no"), None], ids=["refused", "coins locked"])
def test_a_refused_exit_at_the_close_is_tried_again_and_sells_once(desk, refused):
    desk.broker.refuse, desk.broker.locked = refused, 0.0 if refused else 1.0
    desk.next_candle(0.0)
    assert desk.bot.holding == 1.0 and desk.bot.levels["stop"] == 95.0, "the known stop stays"
    desk.broker.refuse, desk.broker.locked = None, 0.0
    assert desk.later(4) == []
    assert [ev.action for ev in desk.later(1)] == ["sell"]
    for _ in range(50):
        desk.later(60)
    assert desk.sides == ["buy", "sell"]


def test_tries_that_change_nothing_add_no_events(desk):
    desk.broker.locked = 1.0
    assert len(desk.next_candle(0.0)) == 1
    assert [ev for _ in range(100) for ev in desk.later(10)] == []
    assert len(desk.runner.events) == 2, "the purchase and the first try"


def test_the_rest_of_a_partly_filled_exit_follows_in_seconds(desk):
    desk.broker.locked = 0.6
    desk.next_candle(0.0)
    assert desk.bot.holding == pytest.approx(0.6)
    desk.broker.locked = 0.0
    desk.later(5)
    assert desk.bot.holding == 0 and desk.broker.sales == pytest.approx([0.4, 0.6])


def test_a_scale_out_that_is_too_small_leaves_the_stop_of_the_new_candle(desk):
    desk.bot.levels, desk.broker.refuse = None, ccxt.InvalidOrder("too small")
    desk.next_candle(0.5)
    assert desk.bot.levels["stop"] == 95.0
    desk.broker.refuse = None
    desk.stream.send(94.0)
    assert [ev.action for ev in desk.later(1)] == ["sell"] and desk.bot.holding == 0


def test_a_stop_during_the_pause_is_the_only_sale_and_nothing_is_bought_back(desk):
    desk.broker.refuse = ccxt.InvalidOrder("no")
    desk.next_candle(0.0)
    desk.broker.refuse = None
    desk.stream.send(94.0)
    assert [ev.action for ev in desk.later(1)] == ["sell"]
    desk.algo.next = 1.0
    for _ in range(20):
        desk.later(30)
    assert desk.sides == ["buy", "sell"]


def test_no_late_entry_when_the_position_went_away_during_the_pause(desk):
    desk.broker.down = ConnectionError("no route")
    desk.next_candle(1.0)
    desk.broker.down, desk.bot.holding = None, 0.0  # closed by hand
    ev, = desk.later(5)
    assert ev.action == "hold" and ev.note == "no entry this late after the close" and desk.sides == ["buy"]
    assert desk.bot.retry_pause == 0
    assert [ev.action for ev in desk.next_candle(1.0)] == ["buy"], "the next candle may"


def test_a_failed_step_without_a_position_waits_for_the_next_candle(desk):
    desk.next_candle(0.0)
    desk.broker.down = ConnectionError("no route")
    desk.next_candle(1.0)
    desk.broker.down, asked = None, desk.broker.asked
    for _ in range(50):
        desk.later(10)
    assert desk.broker.asked == asked and desk.sides == ["buy", "sell"]


def test_an_order_with_an_unknown_outcome_is_not_tried_again(desk):
    desk.broker.fails = TimeoutError("no answer")
    desk.next_candle(0.0)
    assert desk.bot.pending
    for _ in range(50):
        desk.later(60)
    assert desk.sides == ["buy", "sell"]


def test_a_step_that_outlasts_its_candle_is_followed_by_the_next_one(desk):
    """The fills are waited for: on 1m candles the next close may pass meanwhile."""
    step, desk.now = desk.bot.step, desk.now // 86400 * 86400 + 86400 - 5

    def slow():
        desk.now += 60
        return step()

    desk.bot.step = slow
    desk.next_candle(1.0)
    assert desk.now >= desk.runner.next_due


# -- a bot on its own (`tradebot bot run`) ---------------------------------------------------------------------------------
class TooOften(Exception):
    pass


def alone(monkeypatch, holding, limit):
    """``(bot, slept)``: its clock stands still and its source is down; the ``limit``-th sleep ends it."""
    slept = []

    def sleep(seconds):
        slept.append(seconds)
        if len(slept) >= limit:
            raise TooOften

    now = pd.Timestamp("2026-12-15 12:00", tz="UTC").timestamp()
    monkeypatch.setattr(live.time, "time", lambda: now)
    monkeypatch.setattr(live.time, "sleep", sleep)
    broker = FakeBroker()
    broker.get_klines = lambda *a: (_ for _ in ()).throw(ConnectionError("no route"))
    bot = TradingBot(broker, check("close > 0", None, "intrabar"), "ETH/USDT", "1d", stake=100.0, dry_run=True)
    bot.holding = holding
    return bot, slept


def test_alone_it_pauses_between_the_tries_also_when_the_clock_stands_still(monkeypatch):
    bot, slept = alone(monkeypatch, 1.0, 8)
    with pytest.raises(TooOften):
        bot.run()
    assert slept == [5, 10, 20, 40, 80, 160, 300, 300]


def test_alone_without_a_position_it_sleeps_until_the_next_candle(monkeypatch):
    bot, slept = alone(monkeypatch, 0.0, 3)
    with pytest.raises(TooOften):
        bot.run()
    assert slept == [12 * 3600 + 2] * 3


def test_one_wait_sleeps_once(monkeypatch):
    """A wait that looped until its time had come filled the memory when the clock stood still."""
    bot, slept = alone(monkeypatch, 0.0, 2)
    bot._wait(live.time.time() + 5, None)
    assert slept == [5]
