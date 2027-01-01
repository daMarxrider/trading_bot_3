# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""`tradebot bot run --live` keeps its position across restarts (#480). Offline, with a fake broker; every `run` is a
new bot, as after a restart."""

import json
import re

import ccxt
import pytest
from typer.testing import CliRunner

from tradebot.cli import main
from tradebot.core.models import Balance, ExecutionMode, OrderStatus, Side
from tradebot.live import risk
from tradebot.live.manager import BotManager, BotSet, BotSpec, single_bot

from .test_bot_manager import FakeBroker, algos, config_dir  # noqa: F401 (fixtures)
from .test_services import Scripted


class Account(FakeBroker):
    """``answer``: raised by the next order; ``sends``: whether that order went through all the same."""

    simulated = False
    execution_mode = ExecutionMode.LIVE
    answer, sends = None, True

    def place_order(self, *a, **k):
        answer, self.answer = self.answer, None
        if answer and not self.sends:
            raise answer
        order = super().place_order(*a, **k)
        if answer:
            raise answer
        order.status, order.filled = OrderStatus.CLOSED, order.amount
        return order

    @property
    def sides(self):
        return [side for _, side, _ in self.orders]


@pytest.fixture
def account(monkeypatch):
    broker = Account()
    monkeypatch.setattr(main, "create_broker", lambda *a, **k: broker)
    monkeypatch.setattr(main, "confirm_live_risk", lambda live: None)
    return broker


@pytest.fixture
def run(algos, account):  # noqa: F811
    """``run(target, *options)``: one candle of `bot run --live`; returns what it printed."""
    def once(target, *options, symbol="ETH/USDT", exit_code=0):
        name = single_bot(BotSpec("-", symbol, "-", mode="live", sandbox="--sandbox" in options))[0].name
        algos.setdefault(name, Scripted()).next = target
        return cli("bot", "run", symbol, "sma_cross", "--tf", "1d", "--once", "--no-journal", "--live", *options,
                   exit_code=exit_code)

    return once



def cli(*args, exit_code=0):
    res = CliRunner().invoke(main.app, list(args))
    assert res.exit_code == exit_code, res.output[-700:]
    return re.sub(r"\s+", " ", re.sub(r"\x1b\[[0-9;]*m", "", res.output))


def test_a_restarted_bot_keeps_its_position_and_sells_it(run, account):
    run(1.0)
    assert "resumed the position: 1 bought at 100" in run(1.0)
    assert account.sides == [Side.BUY], "the restart bought nothing"
    run(0.0)
    assert account.sides == [Side.BUY, Side.SELL] and account.held["ETH"] == 0


def test_a_restart_after_the_kill_switch_does_not_buy_again(run, account):
    run(1.0)
    risk.set_kill(True)
    assert "halted" in run(1.0)
    risk.set_kill(False)
    run(1.0)
    assert account.sides == [Side.BUY]


def test_another_strategy_takes_the_position_over(run, account):
    run(1.0)
    cli("bot", "run", "ETH/USDT", "rsi_threshold", "--tf", "1d", "--once", "--no-journal", "--live", "--stake", "20")
    assert account.sides == [Side.BUY]


def test_testnet_and_real_account_have_their_own_position(run, account):
    run(1.0)
    run(1.0, "--sandbox")
    assert account.sides == [Side.BUY, Side.BUY]


def test_a_stock_in_small_letters_is_the_same_position(run, account):
    run(1.0, symbol="AAPL")
    run(1.0, symbol="aapl")
    assert account.sides == [Side.BUY]


def test_after_an_unknown_order_it_starts_only_once_checked(run, account):
    account.answer = ccxt.RequestTimeout("no answer")
    assert "check the account" in run(1.0)
    said = run(1.0, exit_code=1)
    assert "not starting" in said and "tradebot bot checked ETH/USDT --broker binance --position AMOUNT" in said
    cli("bot", "checked", "ETH/USDT", "--position", "1", "--entry", "100")
    assert "resumed the position: 1 bought at 100" in run(1.0) and account.sides == [Side.BUY]


def test_a_refused_order_can_be_tried_again(run, account):
    account.answer, account.sends = ccxt.InsufficientFunds("too little"), False
    run(1.0)
    run(1.0)
    assert account.sides == [Side.BUY]


def test_checked_needs_a_saved_position_and_changes_it_on_request(run, account):
    assert "no saved live position" in cli("bot", "checked", "ETH/USDT", "--position", "0", exit_code=1)
    run(1.0)
    cli("bot", "checked", "ETH/USDT", "--position", "0")  # sold by hand
    run(1.0)
    assert account.sides == [Side.BUY, Side.BUY]


def test_a_broken_state_file_stops_the_start(run, account, algos):  # noqa: F811
    run(1.0)
    spec, folder = single_bot(BotSpec("-", "ETH/USDT", "-", mode="live"))
    BotManager(BotSet([spec]), state_path=folder).state_path(spec.name).write_text("{")
    assert "not starting" in run(1.0, exit_code=1) and account.sides == [Side.BUY]


def test_coins_found_on_the_first_start_are_pointed_out(run, account):
    account.get_balance = lambda: {"ETH": Balance("ETH", 3.0, 0.0)}
    assert "the account holds 3 ETH" in run(0.0)
    assert "the account holds" not in run(0.0)
    assert account.orders == []


def test_dry_and_paper_runs_write_no_state(account, tmp_path):
    account.simulated = True
    cli("bot", "run", "ETH/USDT", "sma_cross", "--tf", "1d", "--once", "--no-journal")
    cli("bot", "run", "ETH/USDT", "sma_cross", "--tf", "1d", "--once", "--no-journal", "--paper")
    assert not list(tmp_path.rglob("bot_run"))


# -- the price stream between the closes --------------------------------------------------------------------------------
class Tick:
    def __init__(self, price):
        self.price, self.candle = price, (0, price, price, price, price, 0)


class Stream:
    def __init__(self):
        self.send, self.running = None, False

    def on_tick(self, fn):
        self.send = fn

    def off_tick(self, fn):
        self.send = None

    def start(self):
        self.running = True

    def stop(self):
        self.running = False


@pytest.fixture
def streaming(tmp_path, algos, account):  # noqa: F811
    """A bot with 1 ETH and a stop at 95, its stream, and a way to read the saved state."""
    stream = Stream()
    m = BotManager(BotSet([BotSpec("x", "ETH/USDT", "x", mode="live", timeframe="1d")]), allow_live=True,
                   broker_factory=lambda *_: account, state_path=tmp_path / "s", stream_factory=lambda *_: stream)
    m.start("x")
    algos["x"].next = 1.0
    m.tick()
    m._runners["x"].bot.levels = {"stop": 95.0, "take_profits": []}
    return m, stream, lambda: json.loads(m.state_path("x").read_text())


def test_a_stop_inside_the_candle_is_saved(streaming, account):
    m, stream, saved = streaming
    stream.send(Tick(97.0))
    assert m.tick() == [] and account.sides == [Side.BUY]
    stream.send(Tick(94.0))
    stream.send(Tick(93.0))
    assert [ev.action for _, ev in m.tick()] == ["sell"]
    assert account.sides == [Side.BUY, Side.SELL] and saved()["position"] == 0
    m.stop("x")
    assert not stream.running and stream.send is None


def test_a_refused_stop_leaves_no_open_question_in_the_state(streaming, account):
    m, stream, saved = streaming
    account.answer, account.sends = ccxt.InvalidOrder("no"), False
    stream.send(Tick(94.0))
    m.tick()
    assert (saved()["position"], saved()["pending"]) == (1.0, "")


def test_an_unknown_stop_order_is_saved_and_not_repeated(streaming, account):
    m, stream, saved = streaming
    account.answer = ccxt.RequestTimeout("no answer")
    stream.send(Tick(94.0))
    stream.send(Tick(93.0))
    m.tick()
    assert account.sides == [Side.BUY, Side.SELL] and saved()["pending"]
