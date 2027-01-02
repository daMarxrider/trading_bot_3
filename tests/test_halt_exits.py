# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A loss limit stops new entries, never the way out of a position (#470), and a sale takes off only what was sold
(#473). Offline, with a fake broker."""

import pytest

from tradebot.core.models import Balance, OrderStatus, Side
from tradebot.live import risk
from tradebot.live.manager import AccountLimits, BotManager, BotSet, BotSpec

from .test_bot_manager import FakeBroker, algos, config_dir  # noqa: F401 (fixtures)


class Account(FakeBroker):
    """A live account whose ``locked`` coins sit in other orders. ``fails``: raised by the next order."""

    simulated = False
    locked = 0.0
    fails = None

    def place_order(self, *a, **k):
        fails, self.fails = self.fails, None
        order = super().place_order(*a, **k)
        if fails:
            raise fails
        order.status, order.filled = OrderStatus.CLOSED, order.amount
        return order

    def get_balance(self):
        return {k: Balance(k, v - self.locked, self.locked) for k, v in self.held.items() if v}

    @property
    def sales(self):
        return [amount for _, side, amount in self.orders if side is Side.SELL]


@pytest.fixture
def desk(tmp_path, algos):  # noqa: F811
    """A live bot that bought 1 ETH at 100; ``step(target, price)`` runs the next candle."""
    def make(limits=None, **risk_limits):
        broker = Account()
        m = BotManager(BotSet([BotSpec("x", "ETH/USDT", "x", mode="live", timeframe="1d", risk=risk_limits)],
                              limits or AccountLimits()),
                       broker_factory=lambda n, sb: broker, allow_live=True, state_path=tmp_path / "state")
        m.start("x")

        def step(target, price):
            algos["x"].next, broker.price = target, price
            return m._step(m._runners["x"])

        assert step(1.0, 100.0).action == "buy"
        return m._runners["x"].bot, broker, step

    return make


LOSS_LIMITS = [{"max_daily_loss": 5}, {"max_drawdown": 5}, {"limits": AccountLimits(max_daily_loss=5)}]


@pytest.mark.parametrize("limits", LOSS_LIMITS, ids=["daily loss", "drawdown", "shared daily loss"])
def test_the_exit_signal_still_sells_during_a_loss_halt(desk, limits):
    bot, broker, step = desk(**limits)
    held = step(1.0, 90.0)
    assert held.action == "hold" and held.note.startswith("halted") and broker.sales == []
    ev = step(0.0, 80.0)
    assert (ev.action, broker.sales, bot.holding) == ("sell", [1.0], 0.0) and ev.note.startswith("halted")


@pytest.mark.parametrize("limits", LOSS_LIMITS, ids=["daily loss", "drawdown", "shared daily loss"])
def test_a_loss_halt_still_blocks_entries(desk, limits):
    bot, broker, step = desk(**limits)
    step(0.0, 90.0)
    assert step(1.0, 90.0).note.startswith("halted") and bot.holding == 0 and len(broker.orders) == 2


def test_a_scale_out_during_a_loss_halt_sells_its_share(desk):
    bot, broker, step = desk(max_daily_loss=5)
    ev = step(0.6, 90.0)
    assert broker.sales == [pytest.approx(0.4)] and bot.fraction == 0.6
    assert ev.note.startswith("halted") and "scale out to 60%" in ev.note


def test_the_stop_still_sells_inside_the_candle_during_a_loss_halt(desk):
    bot, broker, step = desk(max_daily_loss=5)
    step(1.0, 94.0)
    bot.levels = {"stop": 90.0, "take_profits": []}
    assert bot.on_price(91.0) is None
    assert bot.on_price(89.0).action == "sell" and broker.sales == [1.0]


@pytest.mark.parametrize("first", [100.0, 90.0], ids=["alone", "on top of a loss halt"])
def test_the_kill_switch_stops_sales_too(desk, first):
    bot, broker, step = desk(max_daily_loss=5)
    step(1.0, first)
    risk.set_kill(True)
    assert "kill switch" in step(0.0, 90.0).note
    bot.levels = {"stop": 95.0, "take_profits": []}
    assert bot.on_price(80.0) is None and broker.sales == [] and bot.holding == 1.0


def test_an_order_of_unknown_outcome_is_not_followed_by_an_exit(desk):
    bot, broker, step = desk(max_daily_loss=5)
    step(1.0, 90.0)
    broker.fails = TimeoutError("no answer")
    step(0.0, 80.0)
    bot.levels = {"stop": 90.0, "take_profits": []}
    assert bot.on_price(70.0) is None and step(0.0, 60.0).note.startswith("halted: sell")
    assert broker.sales == [1.0], "sent once; it may have gone through"


def test_bad_prices_never_sell(desk):
    bot, broker, step = desk(max_daily_loss=5)
    bot.entry_price = float("nan")  # the open profit is no number
    assert "not a number" in step(0.0, 50.0).note and broker.sales == []


# -- a sale limited by the free balance (#473) -------------------------------------------------------------------------
def test_locked_coins_stay_in_the_position_and_are_sold_later(desk):
    bot, broker, step = desk()
    broker.locked = 0.7
    assert step(0.0, 100.0).action == "sell"
    assert broker.sales == [pytest.approx(0.3)] and bot.holding == pytest.approx(0.7)
    assert step(1.0, 100.0).action == "hold", "still in: no second entry"
    broker.locked = 0.0
    step(0.0, 100.0)
    assert sum(broker.sales) == pytest.approx(1.0) and bot.holding == 0.0


def test_nothing_is_ordered_while_all_coins_are_locked(desk):
    bot, broker, step = desk()
    broker.locked = 1.0
    ev = step(0.0, 100.0)
    assert ev.action == "hold" and "locked in other orders" in ev.note
    assert broker.sales == [] and bot.holding == 1.0


def test_a_fee_taken_in_the_coin_does_not_leave_a_rest(desk):
    bot, broker, step = desk()
    broker.held["ETH"] = 0.999
    step(0.0, 100.0)
    assert broker.sales == [0.999] and (bot.holding, bot.fraction) == (0.0, 0.0)


def test_a_stop_on_locked_coins_is_reported_once_and_sells_when_they_are_free(desk):
    bot, broker, step = desk()
    bot.levels, broker.locked = {"stop": 95.0, "take_profits": []}, 1.0
    now = [0.0]
    bot.clock = lambda: now[0]
    assert "locked in other orders" in bot.on_price(90.0).note
    assert bot.on_price(90.0) is None and broker.sales == []
    broker.locked, now[0] = 0.0, 2.0  # the pause after a failure (#477)
    assert bot.on_price(90.0).action == "sell" and broker.sales == [1.0]


# -- the bot's own halt and the shared one, and a clock set back (#508) ---------------------------------------------------------
def test_the_bots_own_halt_does_not_hide_the_shared_sale(desk):
    bot, broker, step = desk(AccountLimits(max_daily_loss=20, close_on_halt=True), max_drawdown=5)
    assert step(1.0, 90.0).action == "hold" and bot.holding == 1.0, "only its own limit, which keeps the position"
    ev = step(1.0, 70.0)
    assert ev.action == "sell" and ev.note.startswith("halted") and bot.holding == 0


def test_without_the_shared_close_on_halt_the_position_stays(desk):
    bot, broker, step = desk(AccountLimits(max_daily_loss=20), max_drawdown=5)
    assert step(1.0, 70.0).action == "hold" and bot.holding == 1.0


TEN_PAST = 1_800_000_000.0 // 3600 * 3600 + 600


def test_a_clock_set_back_does_not_delay_the_next_step(tmp_path, algos, monkeypatch):  # noqa: F811
    monkeypatch.setattr("tradebot.live.bot.check_candles", lambda *a: None)  # the hourly ones are daily
    now = [TEN_PAST]
    m = BotManager(BotSet([BotSpec("x", "ETH/USDT", "x", timeframe="1h")]), broker_factory=lambda n, sb: FakeBroker(),
                   state_path=tmp_path / "state", clock=lambda: now[0])
    m.start("x")
    assert len(m.tick()) == 1 and m.tick() == []
    now[0] -= 7200
    assert m.tick() == []
    now[0] += 3001
    assert m.tick() == [], "its candle has just closed: a second more"
    now[0] += 1
    assert len(m.tick()) == 1


def test_a_clock_set_back_does_not_delay_a_bot_on_its_own(monkeypatch):
    import queue

    from tradebot.algorithms.combo import check
    from tradebot.live import TradingBot
    from tradebot.live import bot as live

    now, waits = [TEN_PAST], []
    bot = TradingBot(FakeBroker(), check("close > 0", None, "intrabar"), "ETH/USDT", "1h", stake=1.0)
    monkeypatch.setattr(live.time, "time", lambda: now[0])

    class Quiet:
        def get(self, timeout):
            waits.append(timeout)
            now[0] += 60 if len(waits) > 1 else -7200
            raise queue.Empty

    bot._wait(TEN_PAST + 3002, Quiet())
    assert len(waits) <= 60, "an hour at most, not three"
