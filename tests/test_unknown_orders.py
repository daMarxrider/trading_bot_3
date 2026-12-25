# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""An order that may or may not have gone through is never placed twice, and only what filled is booked (#425).
Offline, with fake brokers."""

import json

import pytest
from typer.testing import CliRunner

from tradebot.cli.main import app
from tradebot.core.models import Order, OrderStatus, OrderType, Side
from tradebot.live.manager import BotManager, BotSet, BotSpec, save_bots
from tradebot.live.orders import OrderUnknown, ambiguous, settle

from .test_bot_manager import NOON, FakeBroker, algos, config_dir  # noqa: F401 (fixtures)


class Exchange(FakeBroker):
    """A live account at price 100. ``fails``: raised by the next order; ``answers``: what looking it up returns, in turn."""

    simulated = False

    def __init__(self, fails=None, answers=()):
        super().__init__()
        self.fails, self.answers, self.cancelled = fails, list(answers), []

    def get_balance(self):
        return {}

    def place_order(self, symbol, side, amount, type=OrderType.MARKET, price=None):
        order = super().place_order(symbol, side, amount)
        if self.fails:
            fails, self.fails = self.fails, None
            raise fails
        if self.answers:
            order.status, order.price = OrderStatus.OPEN, None
        return order

    def get_order(self, order_id, symbol=None):
        answer = self.answers.pop(0) if len(self.answers) > 1 else self.answers[0]
        if isinstance(answer, Exception):
            raise answer
        if answer is None:
            return None
        status, filled, price = answer
        return Order(order_id, symbol, Side.BUY, OrderType.MARKET, 1.0, price, status, filled)

    def cancel_order(self, order_id, symbol=None):
        self.cancelled.append(order_id)
        return True


@pytest.fixture(autouse=True)
def alerts(monkeypatch, config_dir):  # noqa: F811 (after config_dir, which mutes the notifications)
    sent = []
    monkeypatch.setattr("tradebot.notify.notify", lambda kind, title, text: sent.append(title))
    return sent


SPEC = BotSpec("x", "ETH/USDT", "x", mode="live", timeframe="1d")


def desk(tmp_path, broker, clock=lambda: NOON):
    m = BotManager(BotSet([SPEC]), broker_factory=lambda n, sb: broker, allow_live=True,
                   state_path=tmp_path / "state", clock=clock)
    m.start("x")
    bot = m._runners["x"].bot
    bot.poll_seconds = bot.fill_timeout = 0
    return m, bot


def step(m, algos, target):  # noqa: F811
    algos["x"].next = target
    return m._step(m._runners["x"])


def saved(tmp_path):
    return json.loads((tmp_path / "state" / "x.json").read_text())


# -- the order may have gone through -----------------------------------------------------------------------------------
def test_a_timed_out_buy_is_not_sent_again(tmp_path, algos, alerts):  # noqa: F811
    broker = Exchange(fails=TimeoutError("no answer"))
    m, bot = desk(tmp_path, broker)
    first, second = step(m, algos, 1.0), step(m, algos, 1.0)
    assert len(broker.orders) == 1
    assert (first.action, second.action, bot.holding) == ("hold", "hold", 0.0)
    assert first.note.startswith("halted: buy 1 ETH/USDT was sent at") and m.snapshot()[0].state == "halted"
    assert alerts == ["Check your account: ETH/USDT"]


def test_a_timed_out_sale_is_not_sent_again_inside_the_candle(tmp_path, algos):  # noqa: F811
    broker = Exchange()
    m, bot = desk(tmp_path, broker)
    step(m, algos, 1.0)
    bot.levels, broker.fails = {"stop": 95.0}, ConnectionError("lost")
    assert bot.on_price(90.0).action == "hold"
    assert bot.on_price(89.0) is None
    assert [o[1] for o in broker.orders] == [Side.BUY, Side.SELL] and bot.holding == 1.0


def test_a_refused_order_is_tried_again(tmp_path, algos):  # noqa: F811
    broker = Exchange(fails=ValueError("insufficient funds"))
    m, bot = desk(tmp_path, broker)
    assert step(m, algos, 1.0) is None and bot.pending == ""
    assert step(m, algos, 1.0).action == "buy" and bot.holding == 1.0


def test_the_order_is_saved_before_it_is_sent(tmp_path, algos):  # noqa: F811
    broker = Exchange()
    m, _ = desk(tmp_path, broker)
    seen = []
    send = broker.place_order
    broker.place_order = lambda *a: (seen.append(saved(tmp_path)["pending"]), send(*a))[1]
    step(m, algos, 1.0)
    assert len(seen) == 1 and seen[0].startswith("buy 1 ETH/USDT was sent at")
    assert saved(tmp_path)["pending"] == ""


def test_the_bot_does_not_start_again_until_the_account_was_checked(tmp_path, algos):  # noqa: F811
    m, _ = desk(tmp_path, Exchange(fails=TimeoutError()))
    step(m, algos, 1.0)
    m.shutdown()
    with pytest.raises(ValueError, match="tradebot bots checked x --position"):
        desk(tmp_path, Exchange())
    m.checked("x", 1.0, 101.0)
    _, bot = desk(tmp_path, Exchange())
    assert (bot.holding, bot.entry_price, bot.fraction, bot.pending) == (1.0, 101.0, 1.0, "")


def test_checked_refuses_what_makes_no_sense(tmp_path, algos):  # noqa: F811
    m, _ = desk(tmp_path, Exchange(fails=TimeoutError()))
    step(m, algos, 1.0)
    with pytest.raises(ValueError, match="stop it first"):
        m.checked("x", 0.0)
    m.shutdown()
    for position, entry in ((-1.0, None), (float("nan"), None), (1.0, 0.0)):
        with pytest.raises(ValueError, match="must be"):
            m.checked("x", position, entry)
    m.checked("x", 0.0)
    with pytest.raises(ValueError, match="no order to check"):
        m.checked("x", 0.0)


def test_the_checked_command(tmp_path, config_dir):  # noqa: F811
    save_bots(BotSet([SPEC]))
    path = BotManager(BotSet([SPEC])).state_path("x")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"name": "x", "symbol": "ETH/USDT", "mode": "live", "state": "stopped", "pending": "?"}))
    run = CliRunner().invoke(app, ["bots", "checked", "x", "--position", "2", "--entry", "50"])
    assert run.exit_code == 0 and json.loads(path.read_text())["position"] == 2
    again = CliRunner().invoke(app, ["bots", "checked", "x", "--position", "2"])
    assert again.exit_code == 1 and "no order to check" in again.output


@pytest.mark.parametrize("error, unknown", [("RequestTimeout", True), ("BadResponse", True), ("InsufficientFunds", False),
                                            ("InvalidOrder", False)])
def test_which_exchange_errors_leave_the_order_open(error, unknown):
    ccxt = pytest.importorskip("ccxt")
    assert ambiguous(getattr(ccxt, error)("x")) is unknown


# -- how much filled ---------------------------------------------------------------------------------------------------
def test_an_accepted_order_is_booked_once_it_filled_at_its_real_price(tmp_path, algos):  # noqa: F811
    broker = Exchange(answers=[(OrderStatus.OPEN, 0, None), TimeoutError(), (OrderStatus.CLOSED, 1.0, 102.0)])
    m, bot = desk(tmp_path, broker)
    bot.fill_timeout = 30
    assert step(m, algos, 1.0).action == "buy"
    assert (bot.holding, bot.entry_price, broker.cancelled) == (1.0, 102.0, [])


def test_only_the_filled_part_of_a_buy_is_held(tmp_path, algos):  # noqa: F811
    m, bot = desk(tmp_path, Exchange(answers=[(OrderStatus.CANCELED, 0.4, 100.0)]))
    ev = step(m, algos, 1.0)
    assert (bot.holding, ev.amount, ev.note) == (0.4, 0.4, "0.4 of 1 filled")


def test_an_order_that_never_filled_leaves_no_position(tmp_path, algos):  # noqa: F811
    broker = Exchange(answers=[(OrderStatus.CANCELED, 0.0, None)])
    m, bot = desk(tmp_path, broker)
    assert step(m, algos, 1.0).action == "hold"
    assert (bot.holding, bot.pending, broker.cancelled) == (0.0, "", ["1"])


def test_the_rest_of_a_partly_filled_sale_is_sold_next(tmp_path, algos):  # noqa: F811
    broker = Exchange()
    m, bot = desk(tmp_path, broker)
    step(m, algos, 1.0)
    broker.answers = [(OrderStatus.CANCELED, 0.25, 100.0)]
    step(m, algos, 0.0)
    assert (bot.holding, bot.fraction) == (0.75, 0.75)
    broker.answers = []
    step(m, algos, 0.0)
    assert broker.orders[-1] == ("ETH/USDT", Side.SELL, 0.75) and bot.holding == 0.0


def test_a_stop_that_did_not_fill_stays_on(tmp_path, algos):  # noqa: F811
    broker = Exchange()
    m, bot = desk(tmp_path, broker)
    step(m, algos, 1.0)
    bot.levels, broker.answers = {"stop": 95.0}, [(OrderStatus.CANCELED, 0.0, None)]
    assert bot.on_price(90.0).action == "hold"
    broker.answers = []
    assert bot.on_price(90.0).action == "sell" and bot.holding == 0.0 and bot.levels is None


@pytest.mark.parametrize("answer", [None, (OrderStatus.OPEN, 0.0, None)])
def test_an_order_nobody_can_look_up_or_cancel_halts_the_bot(tmp_path, algos, answer):  # noqa: F811
    m, bot = desk(tmp_path, Exchange(answers=[answer]))
    ev = step(m, algos, 1.0)
    assert ev.note.startswith("halted: buy 1 ETH/USDT was accepted as order 1") and bot.holding == 0.0


def test_a_lookup_that_fails_for_good_is_unknown():
    broker = Exchange(answers=[None])
    with pytest.raises(OrderUnknown, match="can't look it up"):
        settle(broker, Order("7", "ETH/USDT", Side.BUY, OrderType.MARKET, 1.0), 1.0, timeout=30, poll=0)


# -- the bot's own daily limit after a restart -------------------------------------------------------------------------
def test_restarting_keeps_the_bots_own_loss_of_the_day_but_not_yesterdays(tmp_path, algos):  # noqa: F811
    import time

    clock = [time.time()]
    spec = BotSpec("x", "ETH/USDT", "x", timeframe="1d", risk={"max_daily_loss": 30})
    broker = FakeBroker()

    def run(price):
        m = BotManager(BotSet([spec]), broker_factory=lambda n, sb: broker, state_path=tmp_path / "state",
                       clock=lambda: clock[0])
        m.start("x")
        broker.price = price
        return m, step(m, algos, 1.0)

    m, _ = run(100.0)
    broker.price = 80.0
    assert not step(m, algos, 1.0).note.startswith("halted"), "20 lost, 30 allowed"
    m.shutdown()
    m, ev = run(65.0)
    assert ev.note.startswith("halted: lost 35.00 today")
    m.shutdown()
    state = saved(tmp_path)
    (tmp_path / "state" / "x.json").write_text(json.dumps({**state, "day": "2020-01-01"}))
    _, ev = run(65.0)
    assert not ev.note.startswith("halted"), "a new day, a new allowance"
