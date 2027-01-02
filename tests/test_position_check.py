# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A live bot compares its saved position with the account at every candle (#511): a loss counts when every look for five
minutes shows it, is told once and saved, and nothing is sent for what isn't there. Offline, with a fake account and a fake clock."""

import json

import ccxt
import pandas as pd
import pytest

from tradebot.live import bot as live
from tradebot.live.manager import BotManager, BotSet, BotSpec

from .test_bot_manager import algos, config_dir  # noqa: F401 (fixtures)
from .test_bots_stream import Stream
from .test_shared_limits import pair
from .test_step_retry import Source

COIN, PERP = "ETH/USDT", "ETH/USDT:USDT"


class Exchange(Source):
    """An account that tells what it holds. ``broken``: raised by every look at it; ``looks`` counts them; ``glitches``:
    what the next looks say instead; ``unknown``: it never tells."""

    broken, looks, unknown = None, 0, False

    def __init__(self):
        super().__init__()
        self.glitches = []

    def leg_position(self, symbol):
        self.looks += 1
        if self.broken:
            raise self.broken
        return None if self.unknown else self.glitches.pop(0) if self.glitches else self.held.get("ETH", 0.0)


class Desk:
    """A live bot that bought 1 ETH at 100, with a stop at 95."""

    def __init__(self, folder, algos, sent):  # noqa: F811
        self.folder, self.algos, self.sent, self.broker, self.m = folder, algos, sent, Exchange(), None
        self.now = pd.Timestamp.now(tz="UTC").floor("1D").timestamp() + 12 * 3600

    def start(self, *specs, only=None):
        if self.m:
            self.m.shutdown()
        self.stream = Stream()
        self.m = BotManager(BotSet(list(specs) or [self.spec]), broker_factory=lambda *_: self.broker, allow_live=True,
                            state_path=self.folder, stream_factory=lambda *_: self.stream, clock=lambda: self.now)
        self.algos["x"].next = 1.0
        failed = self.m.start_all() if only is None else self.m.start(only)
        for r in self.m._runners.values():
            if r.bot:
                r.bot.clock = lambda: self.now
        return failed

    def open(self, symbol):
        from .test_services import Scripted

        self.spec = BotSpec("x", symbol, "x", mode="live", timeframe="1d")
        self.algos["x"] = Scripted()
        self.start()
        assert [ev.action for ev in self.later(0)] == ["buy"]
        self.broker.orders.clear()
        return self

    def later(self, seconds):
        self.now += seconds
        return [ev for _, ev in self.m.tick()]

    def candle(self, target=1.0):
        self.algos["x"].next, self.broker.looks = target, 0
        self.bot.retry_pause, self.m._runners["x"].next_due = 0.0, self.now
        return self.later(0)

    def confirm(self):
        """All the looks until a loss counts."""
        return [ev for pause in (5, 10, 20, 40, 80, 160) for ev in self.later(pause)]

    def wait(self, times=60):
        for _ in range(times):
            self.later(60)

    @property
    def bot(self):
        return self.m._runners["x"].bot

    def saved(self):
        return json.loads((self.folder / "x.json").read_text())


@pytest.fixture
def desk(tmp_path, algos, monkeypatch):  # noqa: F811
    sent = []
    monkeypatch.setattr("tradebot.notify.notify", lambda *a, **k: sent.append(a))
    monkeypatch.setattr(live, "exit_levels", lambda a, df: {"position": 1.0, "stop": 95.0, "take_profits": []} if a.next > 0 else None)
    d = Desk(tmp_path, algos, sent)
    yield d
    d.m.shutdown()


@pytest.mark.parametrize("symbol", [COIN, PERP])
@pytest.mark.parametrize("left", [0.0, 0.4])
def test_a_loss_is_told_once_and_saved_and_the_position_stays(desk, symbol, left):
    desk.open(symbol).broker.held["ETH"] = left
    assert desk.candle()[0].note == "" and desk.sent == [] and desk.saved()["found"] is None, "one look is not enough"
    for pause in (5, 10, 20, 40, 80):
        assert desk.later(pause) == [] and desk.sent == [] and desk.saved()["found"] is None
    ev, = desk.later(160)
    assert ev.action == "hold" and ev.note == f"the bot holds 1 ETH, the account had {'only 0.4' if left else 'none'}"
    (kind, title, text), = desk.sent
    assert (kind, title) == ("error", f"Not on the account: {symbol}") and "`tradebot bots checked x --position AMOUNT`" in text
    assert "at every look for 5 minutes" in text
    assert desk.saved()["found"] == left and desk.saved()["position"] == 1.0 and desk.broker.orders == []
    row, = desk.m.snapshot()
    assert row.state == "error" and "the account had" in row.error
    for _ in range(3):
        desk.candle()
        desk.wait(5)
    desk.start()
    desk.later(0)
    desk.confirm()
    assert len(desk.sent) == 1 and desk.bot.holding == 1.0 and desk.bot.found == left, "also after a restart"


def test_it_looks_at_the_start_and_before_the_candles(desk):
    desk.open(PERP).broker.held["ETH"] = 0.0
    desk.broker.down = ConnectionError("no candles")
    desk.start()
    desk.later(0)
    desk.confirm()
    assert [title for _, title, _ in desk.sent if "Not on" in title] and desk.bot.found == 0


@pytest.mark.parametrize("symbol", [COIN, PERP])
def test_wrong_answers_for_four_minutes_change_nothing(desk, symbol):
    desk.open(symbol)
    held, desk.broker.held = desk.broker.held, {"USDT": 5.0}
    desk.candle()
    for _ in range(4 * 60):
        desk.later(1)
    desk.stream.send(94.0)
    desk.later(1)
    assert desk.bot.holding == 1.0 and desk.broker.orders == [], "nothing there to sell, so it tries again"
    desk.broker.held = held
    desk.later(3)
    desk.stream.send(94.0)
    assert [ev.action for ev in desk.later(1)] == ["sell"] and desk.broker.sales == [1.0]
    assert [title for _, title, _ in desk.sent] == [f"Not sold: {symbol}"], "the stop could not sell for a moment"


def test_the_signal_is_followed_after_wrong_answers(desk):
    desk.open(PERP)
    held, desk.broker.held = desk.broker.held, {}
    desk.candle(0.0)
    desk.wait(3)
    desk.broker.held = held
    desk.wait(5)
    assert desk.broker.sales == [1.0] and desk.bot.holding == 0


def test_a_small_rest_on_a_contract_survives_a_wrong_answer(desk):
    """A fee taken in coins can explain a missing rest of a purchase, but not on a contract."""
    desk.open(PERP)
    desk.bot.holding, desk.bot.fraction, held, desk.broker.held = 0.01, 0.01, {"ETH": 0.01}, {}
    desk.candle(0.0)
    assert desk.bot.holding == 0.01
    desk.broker.held = held
    desk.wait(5)
    assert desk.broker.sales == [0.01]


@pytest.mark.parametrize("gone", [True, False])
def test_candles_of_a_minute_neither_hurry_nor_start_over(desk, gone):
    desk.open(PERP).broker.held["ETH"] = 0.0
    for minute in range(5):
        desk.candle()
        for _ in range(3):
            desk.later(15)
        assert desk.bot.found is None, f"after {minute} minutes"
        desk.now += 15
    desk.broker.held["ETH"] = 0.0 if gone else 1.0
    desk.candle()
    assert desk.bot.found == (0.0 if gone else None) and len(desk.sent) == gone


def test_a_healthy_bot_looks_once_per_candle(desk):
    desk.open(COIN)
    desk.candle()
    desk.wait()
    assert desk.broker.looks == 1


def test_tries_for_another_reason_do_not_look_again(desk):
    desk.open(COIN).broker.down = ConnectionError("no candles")
    desk.candle()
    desk.wait()
    assert desk.broker.looks == 1 and desk.broker.asked > 5


def test_one_look_that_shows_it_starts_over(desk):
    desk.open(PERP).broker.held["ETH"] = 0.0
    desk.candle()
    for pause in (5, 10, 20, 40, 80):
        desk.later(pause)
    desk.broker.glitches = [1.0]
    desk.later(160)
    desk.candle()
    for pause in (5, 10, 20, 40, 80):
        desk.later(pause)
    assert desk.sent == [] and desk.bot.found is None
    desk.later(160)
    assert len(desk.sent) == 1


def test_two_looks_five_minutes_apart_are_not_enough(desk):
    desk.open(PERP).broker.held["ETH"] = 0.0
    desk.candle()
    desk.bot.retry_pause, desk.m._runners["x"].next_due = 300.0, desk.now + 300
    desk.later(300)
    assert desk.broker.looks == 2 and desk.bot.found is None
    desk.later(300)
    assert desk.bot.found == 0


def test_a_small_rest_on_a_contract_that_is_gone_is_told(desk):
    desk.open(PERP)
    desk.bot.holding = desk.bot.fraction = 0.01
    desk.broker.held["ETH"] = 0.0
    desk.candle()
    desk.confirm()
    assert desk.bot.found == 0


def test_the_time_around_a_failed_look_does_not_count(desk):
    """An exchange that comes back after an hour may still answer wrongly at first."""
    desk.open(PERP).broker.held["ETH"] = 0.0
    desk.candle()
    for pause in (5, 10, 20, 40, 80):  # 155 seconds
        desk.later(pause)
    desk.broker.broken = ConnectionError("no route")
    desk.wait()
    assert desk.sent == [] and desk.bot.found is None
    desk.broker.broken = None
    desk.candle()
    for pause in (5, 10, 20, 40):  # 75 more
        desk.later(pause)
    assert desk.bot.found is None
    desk.later(80)
    assert desk.bot.found == 0 and len(desk.sent) == 1, "nor does it start over"


@pytest.mark.parametrize("symbol", [COIN, PERP])
@pytest.mark.parametrize("left", [0.0, 0.4])
def test_coins_that_come_later_are_not_the_bots(desk, symbol, left):
    """The user bought them back by hand, or another bot did: the whole amount is there again, and only what the bot found
    of its own is sold, by the stop and by the signal."""
    desk.open(symbol).broker.held["ETH"] = left
    desk.candle()
    desk.confirm()
    desk.broker.held["ETH"] = 1.0
    for _ in range(3):
        desk.candle()
        desk.confirm()
    assert desk.bot.found == left, "not taken back by itself"
    desk.stream.send(94.0)
    desk.later(1)
    desk.candle(0.0)
    desk.wait()
    assert desk.broker.sales == ([left] if left else []) and len(desk.sent) == 1


def test_a_new_position_starts_without_the_old_contradiction(desk):
    desk.open(PERP)
    desk.bot.found, desk.bot.holding = 0.4, 0.0
    assert [ev.action for ev in desk.candle(1.0)] == ["buy"] and desk.bot.found is None


@pytest.mark.parametrize("held, locked", [(0.999, 0.0), (1.0, 1.0), (5.0, 0.0)], ids=["fee", "locked", "the user's own"])
def test_what_is_no_loss(desk, held, locked):
    desk.open(COIN).broker.held["ETH"], desk.broker.locked = held, locked
    desk.candle()
    desk.wait()
    assert desk.sent == [] and desk.broker.looks == 1


def test_the_fee_of_the_whole_purchase_is_missing_from_the_last_slice(desk):
    desk.open(COIN)
    desk.bot.holding, desk.bot.fraction, desk.broker.held["ETH"] = 0.1, 0.1, 0.092
    desk.candle()
    desk.wait()
    assert desk.sent == []


def test_an_account_that_never_tells_is_trusted(desk):
    desk.open(PERP).broker.unknown = True
    assert desk.candle()[0].note == ""
    desk.wait()
    assert desk.sent == [] and desk.broker.looks == 1


def test_an_account_that_does_not_answer_is_no_loss_and_stops_no_exit(desk):
    desk.open(COIN).broker.broken = ccxt.RequestTimeout("https://x?signature=abc")
    ev, = desk.candle()
    assert ev.note == "the account can't be read" and desk.sent == [] and desk.bot.levels["stop"] == 95.0
    desk.stream.send(94.0)
    assert [ev.action for ev in desk.later(1)] == ["sell"] and desk.bot.holding == 0


def test_a_failed_look_is_repeated_in_growing_pauses(desk):
    desk.open(COIN).broker.broken = ConnectionError("no route")
    desk.candle()
    for _ in range(600):
        desk.later(1)
    assert desk.broker.looks == 7, "at once and after 5, 15, 35, 75, 155 and 315 seconds"
    desk.broker.broken, desk.broker.held["ETH"] = None, 0.0
    desk.wait(12)
    assert desk.bot.found == 0 and len(desk.sent) == 1


def test_the_signal_sells_while_the_account_cannot_be_read(desk):
    desk.open(COIN).broker.broken = ConnectionError("no route")
    assert [ev.action for ev in desk.candle(0.0)] == ["sell"]


@pytest.mark.parametrize("symbol", [COIN, PERP])
def test_nothing_is_sent_for_what_is_gone_and_it_is_told_once(desk, symbol):
    desk.open(symbol).broker.held["ETH"] = 0.0
    desk.candle()
    desk.confirm()
    desk.candle(0.0)
    desk.stream.send(94.0)
    desk.wait()
    assert desk.broker.orders == [] and len(desk.sent) == 1 and desk.bot.holding == 1.0


def test_a_sale_that_found_nothing_is_told_and_later_that_the_exits_are_off(desk):
    desk.open(PERP).broker.held["ETH"] = 0.0
    desk.stream.send(94.0)
    desk.later(1)
    desk.candle()
    desk.confirm()
    desk.wait()
    assert [title for _, title, _ in desk.sent] == [f"Not sold: {PERP}", f"Not on the account: {PERP}"]


def test_what_is_left_still_has_its_stop_and_is_sold_only_once(desk):
    desk.open(PERP).broker.held["ETH"] = 0.4
    desk.candle()
    desk.confirm()
    desk.stream.send(94.0)
    assert [ev.action for ev in desk.later(1)] == ["sell"]
    desk.candle()
    desk.wait()
    assert desk.broker.sales == [0.4] and desk.bot.holding == pytest.approx(0.6) and desk.bot.found == 0
    assert len(desk.sent) == 1, "its own sale is no second loss"


def test_a_further_loss_is_told_again(desk):
    desk.open(PERP).broker.held["ETH"] = 0.4
    for left in (0.4, 0.0):
        desk.broker.held["ETH"] = left
        desk.candle()
        desk.confirm()
    assert len(desk.sent) == 2 and desk.saved()["found"] == 0


@pytest.mark.parametrize("position", [0.0, 1.0])
def test_checked_clears_it(desk, position):
    desk.open(PERP).broker.held["ETH"] = 0.0
    desk.candle()
    desk.confirm()
    desk.m.shutdown()
    desk.m.checked("x", position)
    assert desk.saved()["found"] is None and desk.saved()["position"] == position
    desk.broker.held["ETH"] = position
    desk.start()
    desk.algos["x"].next = 0.0
    desk.later(0)
    assert desk.bot.found is None and len(desk.sent) == 1


@pytest.mark.parametrize("mode", ["dry", "paper"])
def test_only_live_bots_look(desk, mode):
    desk.open(COIN)
    desk.broker.looks, desk.bot.dry_run = 0, mode == "dry"
    desk.broker.simulated = mode == "paper"
    desk.candle()
    assert desk.broker.looks == 0


# -- next to others on the account ---------------------------------------------------------------------------------------
@pytest.mark.parametrize("net, lost", [(0.0, False), (-1.0, True), (-0.5, True)], ids=["both there", "ours is gone", "half"])
def test_a_pair_that_is_short_in_the_contract_explains_what_is_missing(desk, net, lost):
    desk.open(PERP)
    pair(legs=("B/USDT:USDT", PERP))  # short 1 ETH
    desk.broker.held["ETH"] = net
    desk.candle()
    desk.confirm()
    assert (desk.bot.found is not None) is lost and len(desk.sent) == lost


def test_while_a_pair_trades_the_contract_nothing_is_decided(desk):
    desk.open(PERP)
    path = pair(legs=("B/USDT:USDT", PERP), side=0, amounts=[0, 0], pending={"action": "open", "orders": [
        {"symbol": PERP, "side": "sell", "amount": 1, "id": None, "filled": None}]})
    desk.broker.held["ETH"] = 0.0
    desk.candle()
    desk.confirm()
    assert desk.sent == [] and desk.bot.found is None
    path.unlink()
    desk.wait(20)  # the pauses have grown
    assert desk.bot.found == 0


def test_a_position_that_is_gone_does_not_start_beside_a_bot_on_the_same_coin(desk):
    """Its exit would sell the coins of the other one."""
    desk.open(COIN).broker.held["ETH"] = 0.0
    desk.candle()
    desk.confirm()
    other = BotSpec("y", COIN, "x", mode="live", timeframe="1d")
    assert set(desk.start(desk.spec, other)) == {"y"}, "alone it may start"
    desk.m.shutdown()
    desk.start(desk.spec, other, only="y")
    with pytest.raises(ValueError, match="x and y would trade ETH"):
        desk.m.start("x")


def test_of_two_positions_the_contradicted_one_starts_last(desk):
    desk.open(COIN)
    state, other = desk.saved(), BotSpec("y", COIN, "x", mode="live", timeframe="1d")
    desk.m.shutdown()
    (desk.folder / "x.json").write_text(json.dumps({**state, "found": 0.0}))
    (desk.folder / "y.json").write_text(json.dumps({**state, "name": "y"}))
    assert set(desk.start(desk.spec, other)) == {"x"} and desk.m.running() == ["y"]


def test_a_state_of_an_older_version_loads(desk):
    desk.open(COIN)
    desk.m.shutdown()
    state = desk.saved()
    del state["found"]
    (desk.folder / "x.json").write_text(json.dumps(state))
    desk.start()
    assert desk.later(0)[0].note == "" and desk.bot.found is None
