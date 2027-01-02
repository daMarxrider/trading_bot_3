# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A stop, take-profit or halt sale that fails inside the candle (#477): told once, tried again with growing pauses.
Offline, with a fake account."""

import ccxt
import pytest

from tradebot.brokers.base import OrderNotSent
from tradebot.core.models import OrderStatus
from tradebot.live import manager as mgr
from tradebot.live.orders import in_words

from .test_bot_manager import algos, config_dir  # noqa: F401 (fixtures)
from .test_bot_run_state import Stream, Tick
from .test_halt_exits import Account, desk  # noqa: F401 (fixture)


class Refusing(Account):
    """``refuse``: raised by every sale until it is None; ``tries`` counts them."""

    refuse, tries = None, 0

    def place_order(self, symbol, side, *a, **k):
        if side.value == "sell":
            self.tries += 1
            if self.refuse:
                raise self.refuse
        return super().place_order(symbol, side, *a, **k)


@pytest.fixture
def bot(desk, monkeypatch):  # noqa: F811
    """A bot with 1 ETH bought at 100 and a stop at 95. ``bot.at(seconds, price)`` hands it a price then; ``bot.sent``:
    the notifications."""
    def make(**risk):
        b, broker, step = desk(**risk)
        broker.__class__ = Refusing
        b.levels, b.step_at, b.sent, b.now = {"stop": 95.0, "take_profits": []}, step, [], 0.0
        b.clock = lambda: b.now
        monkeypatch.setattr("tradebot.notify.notify", lambda *a, **k: b.sent.append(a))

        def at(seconds, price):
            b.now = seconds
            return b._on_tick(Tick(price))

        b.at = at
        return b

    return make


def test_fifty_prices_make_a_few_attempts_and_one_notification(bot):
    b = bot()
    b.broker.refuse = ccxt.InvalidOrder("market closed")
    for i in range(50):
        b.at(i / 10, 90.0)
    assert b.broker.tries == 2, "at once and after two seconds, in five seconds"
    assert [(kind, title) for kind, title, _ in b.sent] == [("error", "Not sold: ETH/USDT")]
    text = b.sent[0][2]
    assert "still holds 1 ETH" in text and "stop 95" in text and "InvalidOrder" in text and "market closed" not in text
    assert b.holding == 1.0


def test_the_pause_grows_to_a_minute_at_most(bot):
    b, tries = bot(), []
    b.broker.refuse = ccxt.InvalidOrder("no")
    for second in range(400):
        before = b.broker.tries
        b.at(second, 90.0)
        if b.broker.tries > before:
            tries.append(second)
    assert [y - x for x, y in zip(tries, tries[1:])][:8] == [2, 4, 8, 16, 32, 60, 60, 60]


def test_it_sells_once_it_can_and_a_later_failure_is_told_again(bot):
    b = bot()
    b.broker.refuse = ccxt.InvalidOrder("no")
    b.at(0, 90.0)
    b.broker.refuse = None
    assert b.at(1, 90.0) is None, "still pausing"
    assert b.at(2, 90.0).action == "sell" and b.holding == 0
    b.exit_candle = 0.0  # two candles later
    b.step_at(1.0, 100.0)
    b.levels, b.broker.refuse = {"stop": 95.0, "take_profits": []}, ccxt.InvalidOrder("no")
    b.at(2.5, 90.0)
    assert b.broker.tries == 3 and len(b.sent) == 2, "the new position starts without a pause"


def test_another_reason_is_told_and_changing_numbers_are_none(bot):
    small = "ETH/USDT: {} is too small for an order"
    b = bot()
    for i, (reason, told) in enumerate([
            (OrderNotSent(small.format(0.1)), 1), (OrderNotSent(small.format(0.2)), 1),
            (ccxt.InsufficientFunds("balance 17"), 2), (ccxt.InsufficientFunds("balance 18"), 2),
            (OrderNotSent(small.format(0.3)), 2)]):
        b.broker.refuse = reason
        b.at(i * 100, 90.0)
        assert b.broker.tries == i + 1 and len(b.sent) == told


def test_a_lookup_that_fails_before_the_order_counts_too(bot, monkeypatch):
    b = bot()
    monkeypatch.setattr(b.broker, "get_balance", lambda: (_ for _ in ()).throw(ConnectionError("no route to host")))
    for i in range(10):
        b.at(i / 10, 90.0)
    assert len(b.sent) == 1 and "not sold: ConnectionError" in b.sent[0][2]


def test_a_halt_does_not_wait_for_the_pause_of_a_stop(bot):
    b = bot(max_drawdown=15, close_on_halt=True)
    b.broker.refuse = ccxt.InvalidOrder("no")
    for second in range(20):
        b.at(second, 90.0)
    tries = b.broker.tries
    b.broker.refuse = None
    assert b.at(20, 90.0) is None, "the stop is pausing"
    ev = b.at(20.1, 80.0)
    assert ev.action == "sell" and ev.note.startswith("halted inside the candle") and b.broker.tries == tries + 1


def test_a_stop_does_not_wait_for_the_pause_of_a_halt(bot):
    b = bot(max_drawdown=5, close_on_halt=True)
    b.broker.refuse = ccxt.InvalidOrder("no")
    b.at(0, 94.9)  # halted and at the stop: the halt is tried first
    assert b.broker.tries == 1
    b.broker.refuse = None
    assert b.at(0.1, 94.0).note.startswith("stop 95")


def test_a_failed_take_profit_is_tried_again_and_the_next_one_does_not_wait(bot):
    b = bot()
    b.levels = {"stop": 50.0, "take_profits": [(110.0, 0.5), (120.0, 0.5)]}
    b.broker.refuse = ccxt.InvalidOrder("no")
    b.at(0, 111.0)
    assert b.at(1, 111.0) is None and b.broker.tries == 1
    b.broker.refuse = None
    assert b.at(2, 111.0).action == "sell" and b.holding == pytest.approx(0.5), "not forgotten after the failure"
    assert b.at(3, 111.0) is None, "and done once"
    b.broker.refuse = ccxt.InvalidOrder("no")
    b.at(4, 109.0)
    b.at(5, 121.0)
    assert b.broker.tries == 3
    b.levels["take_profits"].append((125.0, 0.5))
    b.broker.refuse = None
    assert b.at(5.1, 126.0).action == "sell" and b.holding == 0


def test_locked_coins_are_told_once_also_at_the_close(bot):
    b = bot()
    b.broker.locked = 1.0
    for second in range(30):
        b.at(second, 90.0)
    assert [title for _, title, _ in b.sent] == ["Not sold: ETH/USDT"] and "locked in other orders" in b.sent[0][2]
    assert b.step_at(0.0, 90.0).action == "hold" and len(b.sent) == 1


def test_an_order_that_never_fills_is_not_sent_with_every_price(bot):
    b = bot()

    def unfilled(symbol, side, amount, *a, **k):
        order = Account.place_order(b.broker, symbol, side, 0.0)
        b.broker.tries += 1
        order.status, order.filled, order.amount = OrderStatus.CANCELED, 0.0, amount
        return order

    b.broker.place_order = unfilled
    for i in range(20):
        b.at(i / 10, 90.0)
    assert b.broker.tries == 1 and len(b.sent) == 1 and "nothing filled" in b.sent[0][2]


def test_an_unknown_outcome_halts_as_before(bot):
    b = bot()
    b.broker.refuse = ccxt.RequestTimeout("no answer")
    for second in range(300):
        b.at(second, 90.0)
    assert b.broker.tries == 1 and b.pending and [title for _, title, _ in b.sent] == ["Check your account: ETH/USDT"]


# -- what an error may say outside the local log ----------------------------------------------------------------------
SIGNED = "binance GET https://api.example.com/order?timestamp=1&signature=abc"


def test_a_signed_address_stays_in_the_log(tmp_path, algos, monkeypatch, caplog):  # noqa: F811
    sent, stream, broker = [], Stream(), Refusing()
    monkeypatch.setattr("tradebot.notify.notify", lambda *a, **k: sent.append(a))
    m = mgr.BotManager(mgr.BotSet([mgr.BotSpec("x", "ETH/USDT", "x", mode="live", timeframe="1d")]), allow_live=True,
                       broker_factory=lambda *_: broker, state_path=tmp_path, stream_factory=lambda *_: stream)
    m.start("x")
    algos["x"].next = 1.0
    m.tick()
    m._runners["x"].bot.levels = {"stop": 95.0, "take_profits": []}

    def down():
        raise ccxt.NetworkError(SIGNED)

    monkeypatch.setattr(broker, "get_balance", down)
    stream.send(Tick(90.0))
    (_, ev), = m.tick()
    algos["x"].next = 0.0
    m._step(m._runners["x"])  # the sale at the close fails too, and is saved as the bot's error
    saved = m.state_path("x").read_text()
    assert '"error": "NetworkError (details are in the log)"' in saved and "not sold: NetworkError" in saved
    assert "NetworkError" in ev.note and [title for _, title, _ in sent] == ["Not sold: ETH/USDT", "Bot step failed: x"]
    for text in (saved, ev.note, str(sent)):
        assert not any(part in text for part in ("example.com", "signature", "timestamp=", "abc"))
    assert SIGNED in caplog.text
    m.shutdown()


class LibraryError(ValueError):
    pass


@pytest.mark.parametrize("exc, words", [
    (OrderNotSent("ETH/USDT: 0.1 is too small"), "OrderNotSent: ETH/USDT: 0.1 is too small"),
    (ValueError("the stake is too small"), "ValueError: the stake is too small"),
    (OSError(28, "No space left on device"), "OSError: No space left on device"),
    (ValueError(SIGNED), "ValueError (details are in the log)"),
    (ValueError("host/order?signature"), "ValueError (details are in the log)"),
    (LibraryError("plain"), "LibraryError (details are in the log)"),
    (ccxt.InsufficientFunds("plain"), "InsufficientFunds (details are in the log)")])
def test_only_our_own_texts_are_repeated(exc, words):
    assert in_words(exc) == words
