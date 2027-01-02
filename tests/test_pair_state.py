# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The live pair bot remembers its open pair across restarts and survives partial fills and failed undos (#122)."""

import json

import ccxt
import pytest

import tradebot.live.pairs as lp
from tradebot.brokers.base import BaseBroker, OrderNotSent
from tradebot.core.models import Balance, Order, OrderStatus, OrderType, Ticker
from tradebot.live import PairBot, PairStateError

from .test_pairs import StubData, synthetic_pair

LEGS = ("AAA/USDT:USDT", "BBB/USDT:USDT")


@pytest.fixture(autouse=True)
def _quiet(monkeypatch):
    monkeypatch.setattr(lp.notify, "notify", lambda *a, **k: 0)
    monkeypatch.setattr(lp, "check_candles", lambda *a: None)  # the made-up candles are from 2020


@pytest.fixture
def signal(monkeypatch):
    """Drive the bot by hand: the side it wants next."""
    box = {"side": 0.0}
    monkeypatch.setattr(lp, "next_side", lambda s, *a: box["side"])
    return box


class Futures(BaseBroker):
    """A futures account: signed positions, scripted fills and failures."""

    name = "fake-futures"

    def __init__(self, data):
        super().__init__(data=data)
        self.pos = {s: 0.0 for s in LEGS}
        self.orders, self.fail, self.fill_ratio, self.open_orders, self.can_lookup = [], {}, {}, {}, True

    def get_ticker(self, symbol):
        return Ticker(symbol, 1.0)

    def place_order(self, symbol, side, amount, type=OrderType.MARKET, price=None):
        exc = self.fail.pop((symbol, side.value), None)
        if exc is not None:
            raise exc
        ratio = self.fill_ratio.pop((symbol, side.value), 1.0)
        filled = amount * ratio
        self.pos[symbol] += filled if side.value == "buy" else -filled
        oid = str(len(self.orders) + 1)
        self.orders.append((symbol, side.value, amount, filled))
        status = OrderStatus.CLOSED if ratio == 1.0 else OrderStatus.OPEN
        o = Order(oid, symbol, side, type, amount, None, status, filled)
        if status is OrderStatus.OPEN:
            self.open_orders[oid] = o
        return o

    def get_order(self, order_id, symbol=None):
        return self.open_orders.get(order_id) if self.can_lookup else None

    def cancel_order(self, order_id, symbol=None):
        self.open_orders[order_id].status = OrderStatus.CANCELED
        return True

    def get_balance(self):
        return {}

    def leg_position(self, symbol):
        return self.pos[symbol]


@pytest.fixture
def broker():
    a, b = synthetic_pair(n=120, seed=11)
    return Futures(StubData(a, b))


def make(broker, path, **kw):
    return PairBot(broker, LEGS, "1d", stake=1000.0, window=20, dry_run=False, state_path=path,
                   **{"poll_seconds": 0, "fill_timeout": 0, **kw})


def saved(path):
    return json.loads(path.read_text())


def test_open_pair_survives_a_restart_and_is_closed_with_the_saved_amounts(tmp_path, broker, signal):
    path = tmp_path / "pair.json"
    bot = make(broker, path)
    signal["side"] = 1.0
    e = bot.step()
    assert e.action == "open long" and bot.side == 1.0
    s = saved(path)
    assert s["side"] == 1.0 and s["pending"] is None and s["amounts"] == list(bot.amounts) and s["opened"]
    assert broker.pos[LEGS[0]] == pytest.approx(bot.amounts[0]) and broker.pos[LEGS[1]] == pytest.approx(-bot.amounts[1])
    assert not list(tmp_path.glob("*.tmp"))  # atomic write leaves no temp files behind

    again = make(broker, path)  # restart
    assert again.side == 1.0 and again.amounts == bot.amounts
    assert again.reconcile() == []
    signal["side"] = 0.0
    assert again.step().action == "close"
    assert broker.pos == {LEGS[0]: pytest.approx(0.0), LEGS[1]: pytest.approx(0.0)}
    assert broker.orders[-2][:2] == (LEGS[1], "buy") and broker.orders[-1][:2] == (LEGS[0], "sell")
    assert saved(path)["side"] == 0.0 and make(broker, path).side == 0.0


def test_restart_after_a_crash_mid_trade_refuses_until_checked(tmp_path, broker, signal):
    from typer.testing import CliRunner

    from tradebot.cli.main import app

    path = lp.pair_state_path("fake", LEGS)
    bot = make(broker, path)
    broker.fail[(LEGS[1], "sell")] = KeyboardInterrupt()  # the process dies between the two legs
    signal["side"] = 1.0
    with pytest.raises(KeyboardInterrupt):
        bot.step()
    p = saved(path)["pending"]
    assert p["action"] == "open long" and p["orders"][0]["filled"] > 0 and p["orders"][1]["filled"] is None
    with pytest.raises(PairStateError, match="did not finish"):
        make(broker, path)

    r = CliRunner()
    out = r.invoke(app, ["bot", "pair-state", *LEGS, "--broker", "fake"])
    text = " ".join(out.output.split())  # rich wraps at the terminal width
    assert out.exit_code == 0 and "unfinished trade" in text and "may have been placed" in text
    assert r.invoke(app, ["bot", "pair-state", *LEGS, "--broker", "fake", "--keep", "--forget"]).exit_code != 0
    assert r.invoke(app, ["bot", "pair-state", *LEGS, "--broker", "fake", "--keep", "-y"]).exit_code == 0
    assert make(broker, path).side == 0.0  # the last finished state: flat


def test_unreadable_or_foreign_state_is_refused(tmp_path, broker):
    path = tmp_path / "pair.json"
    path.write_text("{not json")
    with pytest.raises(PairStateError, match="unreadable"):
        make(broker, path)
    path.write_text(json.dumps({"version": 1, "legs": ["X", "Y"], "side": 0.0, "amounts": [0, 0], "pending": None}))
    with pytest.raises(PairStateError, match="belongs to"):
        make(broker, path)
    path.write_text(json.dumps({"version": 1, "legs": list(LEGS), "side": 2.0, "amounts": [0, 0]}))
    with pytest.raises(PairStateError):
        make(broker, path)
    with pytest.raises(ValueError):  # a dry run never writes the live state
        PairBot(broker, LEGS, dry_run=True, state_path=path)


def test_cli_forget_fixes_a_corrupt_file(broker):
    from typer.testing import CliRunner

    from tradebot.cli.main import app

    path = lp.pair_state_path("fake", LEGS, sandbox=True)
    assert path != lp.pair_state_path("fake", LEGS) and "/" not in path.name and ":" not in path.name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("garbage")
    r = CliRunner()
    assert r.invoke(app, ["bot", "pair-state", *LEGS, "--broker", "fake", "--sandbox"]).exit_code == 1
    assert r.invoke(app, ["bot", "pair-state", *LEGS, "--broker", "fake", "--sandbox", "--forget", "-y"]).exit_code == 0
    assert make(broker, path).side == 0.0


def test_partial_first_leg_shrinks_the_second_and_amounts_are_the_fills(tmp_path, broker, signal):
    path = tmp_path / "pair.json"
    bot = make(broker, path)
    broker.fill_ratio[(LEGS[0], "buy")] = 0.5  # stays open, the rest is cancelled after the timeout
    signal["side"] = 1.0
    e = bot.step()
    (_, _, want_a, got_a), (_, _, sell_b, got_b) = broker.orders
    assert got_a == pytest.approx(want_a / 2) and e.note.startswith("partly filled")
    assert bot.amounts == (pytest.approx(got_a), pytest.approx(got_b))
    assert sell_b == pytest.approx(e.amount_b) and broker.open_orders["1"].status is OrderStatus.CANCELED
    assert saved(path)["amounts"] == [pytest.approx(got_a), pytest.approx(got_b)]


def test_partial_close_keeps_closing_the_rest_whatever_the_signal(tmp_path, broker, signal):
    path = tmp_path / "pair.json"
    bot = make(broker, path)
    signal["side"] = -1.0  # short the gap: long B, short A
    bot.step()
    amt_a, amt_b = bot.amounts
    broker.fail[(LEGS[1], "sell")] = ccxt.InsufficientFunds("rejected")  # A bought back, selling B fails
    signal["side"] = 0.0
    with pytest.raises(ccxt.InsufficientFunds, match="rejected"):
        bot.step()
    assert bot.side == -1.0 and bot.closing and bot.amounts == (0.0, pytest.approx(amt_b))
    restarted = make(broker, path)
    assert restarted.closing and restarted.reconcile() == []
    signal["side"] = -1.0  # the signal says hold, but half a pair is no pair: close the rest
    assert restarted.step().action == "close"
    assert restarted.side == 0.0 and not restarted.closing and broker.pos[LEGS[1]] == pytest.approx(0.0)


def test_rejected_short_is_undone_and_a_failed_undo_halts(tmp_path, broker, signal):
    path = tmp_path / "pair.json"
    bot = make(broker, path)
    broker.fail[(LEGS[1], "sell")] = ccxt.InsufficientFunds("can't short")
    signal["side"] = 1.0
    with pytest.raises(ccxt.InsufficientFunds, match="can't short"):
        bot.step()
    assert bot.side == 0.0 and broker.pos[LEGS[0]] == pytest.approx(0.0) and saved(path)["pending"] is None

    broker.fail[(LEGS[1], "sell")] = ccxt.InsufficientFunds("can't short")
    broker.fail[(LEGS[0], "sell")] = ccxt.InsufficientFunds("exchange down")  # the undo fails as well
    with pytest.raises(PairStateError, match="undoing the purchase failed"):
        bot.step()
    assert bot.halted and saved(path)["pending"]["problem"]
    with pytest.raises(PairStateError, match="halted"):
        bot.step()
    with pytest.raises(PairStateError, match="undoing"):
        make(broker, path)


def test_a_timeout_while_placing_halts_because_the_order_may_exist(tmp_path, broker, signal):
    path = tmp_path / "pair.json"
    bot = make(broker, path)
    broker.fail[(LEGS[0], "buy")] = TimeoutError("read timed out")
    signal["side"] = 1.0
    with pytest.raises(PairStateError, match="may have gone through"):
        bot.step()
    assert saved(path)["pending"]["orders"][0]["filled"] is None

    other = make(broker, tmp_path / "other" / "pair.json")  # a plain rejection is no doubt: nothing is pending
    broker.fail[(LEGS[0], "buy")] = ccxt.InsufficientFunds("insufficient margin")
    with pytest.raises(ccxt.InsufficientFunds, match="margin"):
        other.step()
    assert saved(tmp_path / "other" / "pair.json")["pending"] is None and other.side == 0.0


def test_open_order_that_cant_be_looked_up_halts(tmp_path, broker, signal):
    path = tmp_path / "pair.json"
    bot = make(broker, path, fill_timeout=60)
    broker.can_lookup = False
    broker.fill_ratio[(LEGS[0], "buy")] = 0.0  # e.g. a market order reported as "open, filled 0"
    signal["side"] = 1.0
    with pytest.raises(PairStateError, match="can't look it up"):
        bot.step()
    assert bot.halted and bot.side == 0.0 and len(broker.orders) == 1  # no second leg on a guess
    p = saved(path)["pending"]
    assert p["problem"] and p["orders"][0]["id"] == "1" and p["orders"][0]["filled"] is None


def test_orders_go_to_the_journal_with_what_filled(tmp_path, broker, signal):
    from tradebot.journal import Journal

    j = Journal(tmp_path / "j.sqlite")
    bot = make(broker, tmp_path / "pair.json", journal=j)
    broker.fill_ratio[(LEGS[0], "buy")] = 0.5
    signal["side"] = 1.0
    bot.step()
    fills = j.fills()
    assert [f["symbol"] for f in fills] == list(LEGS)
    assert fills[0]["amount"] == pytest.approx(broker.orders[0][3])


def test_reconcile_refuses_when_the_account_lost_the_pair(tmp_path, broker, signal):
    path = tmp_path / "pair.json"
    bot = make(broker, path)
    signal["side"] = 1.0
    bot.step()
    broker.pos[LEGS[1]] = 0.0  # someone closed the short leg by hand
    with pytest.raises(PairStateError, match="doesn't match"):
        make(broker, path).run(max_steps=1)
    broker.pos[LEGS[1]] = -bot.amounts[1] * 0.995  # fees: a little less is fine
    assert make(broker, path).reconcile() == []
    broker.leg_position = lambda symbol: None  # a broker that can't report positions trusts the file
    assert len(make(broker, path).reconcile()) == 2


def test_ccxt_futures_positions_and_open_market_orders():
    """Binance futures answers a market order with status "open" and filled 0; the fill shows in fetch_order."""
    from tradebot.brokers.crypto import BinanceBroker

    class Ex:
        has = {"fetchOrder": True, "fetchPositions": True}

        def __init__(self):
            self.orders = {}

        def load_markets(self):
            pass

        def market(self, symbol):
            return {"symbol": symbol, "base": symbol.split("/")[0], "contract": symbol.endswith(":USDT"),
                    "linear": True, "quote": "USDT", "settle": "USDT", "contractSize": 1}

        def amount_to_precision(self, symbol, amount):
            return f"{amount:.3f}"

        def create_order(self, symbol, type, side, amount, price):
            self.orders["7"] = {"id": "7", "symbol": symbol, "side": side, "type": type, "amount": amount,
                                "status": "closed", "filled": amount, "average": 1.0}
            return {"id": "7", "symbol": symbol, "status": "open", "amount": amount, "filled": 0}

        def fetch_order(self, oid, symbol):
            return self.orders[oid]

        def fetch_positions(self, symbols):
            return [{"symbol": "BTC/USDT:USDT", "contracts": 0.5, "contractSize": 1, "side": "short"},
                    {"symbol": "ETH/USDT:USDT", "contracts": 2, "side": "long"}]

        def fetch_balance(self):
            return {"free": {"BTC": 0.25}, "used": {}}

    b = BinanceBroker(exchange=Ex())
    assert b.leg_position("BTC/USDT:USDT") == -0.5 and b.leg_position("BTC/USDT") == 0.25
    o = b.place_order("BTC/USDT:USDT", "sell", 0.1234)
    assert o.status is OrderStatus.OPEN and o.filled == 0
    got = b.get_order(o.id, o.symbol)
    assert got.status is OrderStatus.CLOSED and got.filled == pytest.approx(0.123) and got.side.value == "sell"


# -- the kill switch (#416) ------------------------------------------------------------------------------------------
@pytest.fixture
def kill(monkeypatch):
    from tradebot.live import risk

    box = {"on": False}
    monkeypatch.setattr(risk, "kill_file", lambda: type("F", (), {"exists": lambda self: box["on"]})())
    return box


def test_the_kill_switch_stops_a_new_pair(tmp_path, broker, signal, kill):
    bot = make(broker, tmp_path / "pair.json")
    kill["on"], signal["side"] = True, 1.0
    ev = bot.step()
    assert broker.orders == [] and bot.side == 0
    assert ev.action == "hold" and ev.note == "halted: manual kill switch is on"


def test_a_pair_bot_halted_by_the_kill_switch_stays_halted_when_it_goes_off(tmp_path, broker, signal, kill):
    bot = make(broker, tmp_path / "pair.json")
    kill["on"], signal["side"] = True, 1.0
    bot.step()
    kill["on"] = False
    assert bot.step().note == "halted: manual kill switch is on" and broker.orders == []


def test_a_pair_bot_restarted_after_the_kill_switch_went_off_trades(tmp_path, broker, signal, kill):
    kill["on"], signal["side"] = True, 1.0
    make(broker, tmp_path / "pair.json").step()
    kill["on"] = False
    assert make(broker, tmp_path / "pair.json").step().action == "open long"


def test_with_the_kill_switch_off_a_pair_opens_and_closes(tmp_path, broker, signal, kill):
    bot = make(broker, tmp_path / "pair.json")
    signal["side"] = 1.0
    bot.step()
    signal["side"] = 0.0
    bot.step()
    assert [(s, side) for s, side, *_ in broker.orders] == [
        (LEGS[0], "buy"), (LEGS[1], "sell"), (LEGS[1], "buy"), (LEGS[0], "sell")]


def test_the_kill_switch_leaves_an_open_pair_alone(tmp_path, broker, signal, kill):
    bot = make(broker, tmp_path / "pair.json")
    signal["side"] = 1.0
    bot.step()
    before = dict(broker.pos)
    kill["on"], signal["side"] = True, 0.0
    assert bot.step().action == "hold"
    assert broker.pos == before and bot.side == 1.0 and len(broker.orders) == 2


def test_the_kill_switch_between_the_legs_does_not_leave_one_open(tmp_path, broker, signal, kill):
    place = broker.place_order

    def switch_on_after_the_first(*a, **k):
        order = place(*a, **k)
        kill["on"] = True
        return order

    broker.place_order = switch_on_after_the_first
    bot = make(broker, tmp_path / "pair.json")
    signal["side"] = 1.0
    bot.step()
    assert len(broker.orders) == 2 and all(broker.pos.values())


def test_a_half_finished_close_is_completed_despite_the_kill_switch(tmp_path, broker, signal, kill):
    bot = make(broker, tmp_path / "pair.json")
    signal["side"] = 1.0
    bot.step()
    signal["side"] = 0.0
    broker.fail[(LEGS[0], "sell")] = ccxt.InsufficientFunds("rejected")  # the short leg is bought back, the long one stays
    with pytest.raises(ccxt.InsufficientFunds):
        bot.step()
    assert broker.pos[LEGS[0]] > 0 and broker.pos[LEGS[1]] == pytest.approx(0)
    kill["on"] = True
    bot.step()
    assert broker.pos[LEGS[0]] == pytest.approx(0) and bot.side == 0


def test_a_failure_of_unknown_kind_halts_the_pair_too(tmp_path, broker, signal):
    path = tmp_path / "pair.json"
    bot = make(broker, path)
    broker.fail[(LEGS[0], "buy")] = ccxt.OperationFailed("-1006 execution status unknown")
    signal["side"] = 1.0
    with pytest.raises(PairStateError, match="may have gone through"):
        bot.step()
    assert saved(path)["pending"]["orders"][0]["filled"] is None and broker.orders == []


# -- the account is checked before a close (#479) -------------------------------------------------------------------------
@pytest.fixture
def alerts(monkeypatch):
    sent = []
    monkeypatch.setattr(lp.notify, "notify", lambda kind, title, text: sent.append((kind, text)))
    return sent


def opened(broker, path, signal, side=1.0):
    """An open pair, and the signal to close it."""
    bot = make(broker, path)
    signal["side"] = side
    bot.step()
    broker.orders.clear()
    signal["side"] = 0.0
    return bot


@pytest.mark.parametrize("side", [1.0, -1.0])
@pytest.mark.parametrize("now", [0.0, -0.5], ids=["gone", "reversed"])
def test_a_pair_closed_outside_the_bot_gets_no_orders(tmp_path, broker, signal, alerts, side, now):
    path = tmp_path / "pair.json"
    bot = opened(broker, path, signal, side)
    broker.pos = {leg: amount * now for leg, amount in broker.pos.items()}
    before = dict(broker.pos)
    ev = bot.step()
    assert broker.orders == [] and broker.pos == before
    assert ev.action == "close" and (ev.amount_a, ev.amount_b) == (0, 0) and "outside the bot" in ev.note
    assert bot.side == 0 and saved(path)["side"] == 0 and saved(path)["pending"] is None
    assert [k for k, _ in alerts] == ["error"] and all(leg in alerts[0][1] for leg in LEGS)


@pytest.mark.parametrize("side", [1.0, -1.0])
@pytest.mark.parametrize("lost", [0, 1])
def test_the_leg_left_over_from_a_liquidation_is_closed_alone(tmp_path, broker, signal, alerts, side, lost):
    bot = opened(broker, tmp_path / "pair.json", signal, side)
    broker.pos[LEGS[lost]] = 0.0
    bot.step()
    assert [o[0] for o in broker.orders] == [LEGS[1 - lost]] and bot.side == 0
    assert broker.pos == {leg: pytest.approx(0) for leg in LEGS} and len(alerts) == 1


def test_a_leg_left_alone_is_closed_later_whatever_the_signal_says(tmp_path, broker, signal, alerts):
    path = tmp_path / "pair.json"
    bot = opened(broker, path, signal)
    broker.pos[LEGS[1]] = 0.0
    broker.fail[(LEGS[0], "sell")] = ccxt.InsufficientFunds("rejected")
    with pytest.raises(ccxt.InsufficientFunds):
        bot.step()
    assert saved(path)["closing"] and saved(path)["amounts"] == [pytest.approx(bot.amounts[0]), 0.0]
    signal["side"] = 1.0
    restarted = make(broker, path)
    assert restarted.reconcile() == []
    restarted.step()
    assert broker.pos[LEGS[0]] == pytest.approx(0) and restarted.side == 0 and len(alerts) == 1, "said once"


def test_a_leg_that_shrank_is_closed_as_far_as_it_is_there(tmp_path, broker, signal, alerts):
    bot = opened(broker, tmp_path / "pair.json", signal)
    broker.pos[LEGS[1]] /= 2
    bot.step()
    assert broker.pos == {leg: pytest.approx(0) for leg in LEGS} and bot.side == 0 and len(alerts) == 1


def test_a_contract_order_is_never_larger_than_the_position(tmp_path, broker, signal, alerts):
    bot = opened(broker, tmp_path / "pair.json", signal)
    amounts = bot.amounts
    broker.pos[LEGS[1]] *= 0.995  # too little for an alarm
    broker.fail[(LEGS[1], "buy")] = ccxt.InsufficientFunds("rejected")
    with pytest.raises(ccxt.InsufficientFunds):
        bot.step()
    assert bot.amounts == amounts and not bot.closing, "nothing was closed"
    bot.step()
    assert broker.pos == {leg: pytest.approx(0) for leg in LEGS} and bot.side == 0 and alerts == []


def test_more_on_the_account_than_the_pair_stays_there(tmp_path, broker, signal, alerts):
    bot = opened(broker, tmp_path / "pair.json", signal)
    broker.pos[LEGS[0]] += 5
    bot.step()
    assert broker.pos == {LEGS[0]: pytest.approx(5), LEGS[1]: pytest.approx(0)} and alerts == []


def test_the_rest_of_a_close_that_is_gone_meanwhile_gets_no_order(tmp_path, broker, signal, alerts):
    bot = opened(broker, tmp_path / "pair.json", signal)
    broker.fail[(LEGS[0], "sell")] = ccxt.InsufficientFunds("rejected")
    with pytest.raises(ccxt.InsufficientFunds):
        bot.step()
    broker.pos[LEGS[0]] = 0.0
    broker.orders.clear()
    bot.step()
    assert broker.orders == [] and bot.side == 0 and not bot.closing


def test_an_account_that_cant_be_read_gets_no_order_and_is_asked_again(tmp_path, broker, signal, alerts):
    path = tmp_path / "pair.json"
    bot = opened(broker, path, signal)
    amounts, look = saved(path)["amounts"], broker.leg_position
    broker.leg_position = lambda s: look(s) if s == LEGS[0] else (_ for _ in ()).throw(ccxt.NetworkError("down"))
    bot.reconcile = lambda: []  # it started before the exchange went down
    bot.run(max_steps=1)
    assert broker.orders == [] and bot.side == 1 and not bot.halted
    assert saved(path)["amounts"] == amounts and saved(path)["pending"] is None
    assert [k for k, _ in alerts] == ["error"]
    broker.leg_position = look
    bot.run(max_steps=1)
    assert len(broker.orders) == 2 and bot.side == 0


def test_a_broker_without_positions_closes_the_saved_pair(tmp_path, broker, signal, alerts):
    bot = opened(broker, tmp_path / "pair.json", signal)
    broker.leg_position = lambda s: None
    bot.step()
    assert len(broker.orders) == 2 and bot.side == 0 and alerts == []


def test_closing_orders_and_the_undo_only_reduce(tmp_path, broker, signal):
    reduced, place = [], broker.place_order
    broker.reduce_order = lambda s, side, amount: (reduced.append((s, side.value)), place(s, side, amount))[1]
    bot = opened(broker, tmp_path / "pair.json", signal)
    assert reduced == []
    bot.step()
    assert reduced == [(LEGS[1], "buy"), (LEGS[0], "sell")]
    broker.fail[(LEGS[1], "sell")] = ccxt.InsufficientFunds("can't short")
    signal["side"] = 1.0
    with pytest.raises(ccxt.InsufficientFunds):
        bot.step()
    assert reduced[2:] == [(LEGS[0], "sell")] and broker.pos[LEGS[0]] == pytest.approx(0)


# -- a spot leg whose fee was taken in the coin (#478) --------------------------------------------------------------------
MIXED = ("AAA/USDT", "BBB/USDT:USDT")


class SpotAndFutures(Futures):
    """Leg A on the spot market, where a purchase costs 0.1 % of the coins and amounts are cut to ``step``; B a perpetual."""

    name = "fake-spot-and-futures"

    def __init__(self, data, step=1e-9, fee=0.001):
        super().__init__(data)
        self.pos, self.step, self.fee, self.locked = {s: 0.0 for s in MIXED}, step, fee, 0.0

    def place_order(self, symbol, side, amount, *a, **k):
        if symbol == MIXED[0]:
            amount = int(amount / self.step + 1e-6) * self.step
            if side.value == "sell" and amount > self.pos[symbol] - self.locked + 1e-12:
                raise ccxt.InsufficientFunds("insufficient balance")
        order = super().place_order(symbol, side, amount, *a, **k)
        if symbol == MIXED[0] and side.value == "buy":
            self.pos[symbol] -= order.filled * self.fee
        return order

    def get_balance(self):
        return {"USDT": Balance("USDT", 1000.0), "AAA": Balance("AAA", self.pos[MIXED[0]] - self.locked, self.locked)}


def spot_pair(path, signal, **kw):
    a, b = synthetic_pair(n=120, seed=11)
    broker = SpotAndFutures(StubData(a, b), **kw)
    bot = PairBot(broker, MIXED, "1d", stake=1000.0, window=20, dry_run=False, state_path=path, poll_seconds=0, fill_timeout=0)
    signal["side"] = 1.0
    bot.step()
    broker.orders.clear()
    signal["side"] = 0.0
    return bot, broker


@pytest.mark.parametrize("step", [1e-9, 0.01])
def test_a_spot_leg_is_sold_up_to_the_free_balance(tmp_path, signal, alerts, step):
    bot, broker = spot_pair(tmp_path / "pair.json", signal, step=step)
    assert 0 < broker.pos[MIXED[0]] < bot.amounts[0]
    bot.step()
    assert [o[:2] for o in broker.orders] == [(MIXED[1], "buy"), (MIXED[0], "sell")]
    assert bot.side == 0 and not bot.closing and alerts == []
    assert 0 <= broker.pos[MIXED[0]] < step and broker.pos[MIXED[1]] == pytest.approx(0)


@pytest.mark.parametrize("why", ["locked", "sold"])
def test_a_bigger_shortfall_closes_nothing_and_says_so(tmp_path, signal, alerts, why):
    path = tmp_path / "pair.json"
    bot, broker = spot_pair(path, signal)
    if why == "locked":
        broker.locked = broker.pos[MIXED[0]] / 2
    else:
        broker.pos[MIXED[0]] /= 2
    amounts = bot.amounts
    bot.reconcile = lambda: []  # it happened after the start
    bot.run(max_steps=1)
    assert broker.orders == [] and bot.side == 1 and bot.amounts == amounts and saved(path)["pending"] is None
    assert len(alerts) == (1 if why == "locked" else 2), "missing coins are also said by the check at every candle"
    assert "locked in another order" in alerts[-1][1] and "--forget" in alerts[-1][1]
    broker.locked, broker.pos[MIXED[0]] = 0.0, amounts[0]
    bot.run(max_steps=1)
    assert len(broker.orders) == 2 and bot.side == 0


def test_a_rest_below_the_step_is_not_dropped_silently(tmp_path, signal, alerts):
    bot, broker = spot_pair(tmp_path / "pair.json", signal)
    broker.step = bot.amounts[0] / 2.5  # two steps can be sold, a fifth of the coins stays
    bot.step()
    assert bot.side == 0 and not bot.closing and broker.pos[MIXED[0]] > 0
    assert len(alerts) == 1 and "stay on the account" in alerts[0][1]


def test_a_partly_filled_sale_of_a_spot_leg_is_finished_later(tmp_path, signal, alerts):
    bot, broker = spot_pair(tmp_path / "pair.json", signal)
    broker.fill_ratio[(MIXED[0], "sell")] = 0.5
    bot.step()
    assert bot.side == 1 and bot.closing and bot.amounts[0] == pytest.approx(broker.pos[MIXED[0]])
    bot.step()
    assert bot.side == 0 and broker.pos[MIXED[0]] == pytest.approx(0, abs=1e-8) and alerts == []


def test_a_spot_leg_sold_by_hand_gets_no_order(tmp_path, signal, alerts):
    bot, broker = spot_pair(tmp_path / "pair.json", signal)
    broker.pos[MIXED[0]] *= 0.005  # a little dust stayed
    bot.step()
    assert [o[:2] for o in broker.orders] == [(MIXED[1], "buy")] and bot.side == 0 and len(alerts) == 1


@pytest.mark.parametrize("fee, step, undone", [(0.001, 1e-9, True), (0.001, 0.01, True), (0.05, 1e-9, False)])
def test_the_undo_of_a_spot_leg_sells_what_the_fee_left(tmp_path, signal, alerts, fee, step, undone):
    path = tmp_path / "pair.json"
    bot, broker = spot_pair(path, signal, fee=fee, step=step)
    bot.side, bot.amounts = 0.0, (0.0, 0.0)
    broker.pos = {s: 0.0 for s in MIXED}
    broker.fail[(MIXED[1], "sell")] = ccxt.InsufficientFunds("can't short")
    signal["side"] = 1.0
    with pytest.raises(ccxt.InsufficientFunds if undone else PairStateError, match="short"):
        bot.step()
    assert bool(bot.halted) is not undone and bool(saved(path)["pending"]) is not undone
    assert (broker.pos[MIXED[0]] < step) is undone


def test_the_undo_is_tried_when_the_balance_cant_be_read(tmp_path, signal, alerts):
    bot, broker = spot_pair(tmp_path / "pair.json", signal, fee=0.0)
    bot.side, bot.amounts = 0.0, (0.0, 0.0)
    broker.fail[(MIXED[1], "sell")] = ccxt.InsufficientFunds("can't short")
    broker.pos = {s: 0.0 for s in MIXED}
    broker.get_balance = lambda: (_ for _ in ()).throw(ccxt.NetworkError("down"))
    signal["side"] = 1.0
    with pytest.raises(ccxt.InsufficientFunds):
        bot.step()
    assert broker.pos[MIXED[0]] == pytest.approx(0) and not bot.halted


def test_a_short_spot_leg_is_bought_back_as_saved(tmp_path, signal, alerts):
    """Sold from coins the user had: the balance can't show that the pair is short."""
    bot, broker = spot_pair(tmp_path / "pair.json", signal, fee=0.0)
    bot.side, bot.amounts, broker.pos = -1.0, (2.0, 3.0), {MIXED[0]: 1.0, MIXED[1]: 3.0}
    bot.step()
    assert broker.pos == {MIXED[0]: pytest.approx(3.0), MIXED[1]: pytest.approx(0)} and bot.side == 0 and alerts == []


# -- a failing step (#477) ------------------------------------------------------------------------------------------------
def test_every_failed_step_with_an_open_pair_is_notified(tmp_path, broker, signal, alerts, monkeypatch):
    bot = opened(broker, tmp_path / "pair.json", signal)
    monkeypatch.setattr(lp.time, "sleep", lambda s: None)
    monkeypatch.setattr(bot, "closed_closes", lambda: (_ for _ in ()).throw(ccxt.NetworkError("GET https://x/?signature=abc")))
    bot.run(max_steps=5)
    assert [k for k, _ in alerts] == ["error"] * 5 and broker.orders == [] and bot.side == 1
    assert not any("signature" in text for _, text in alerts), "the address of a request stays in the log"


# -- a lost leg is remembered when the other can't be closed yet (#479) ---------------------------------------------------
@pytest.mark.parametrize("restart", [False, True])
def test_a_lost_leg_is_remembered_while_the_other_is_locked(tmp_path, signal, alerts, restart):
    path = tmp_path / "pair.json"
    bot, broker = spot_pair(path, signal)
    coins = bot.amounts[0]
    broker.pos[MIXED[1]], broker.locked = 0.0, broker.pos[MIXED[0]]  # the short was liquidated, the coins are in an order
    with pytest.raises(lp.CloseRefused, match="after a pause"):
        bot.step()
    s = saved(path)
    assert broker.orders == [] and s["closing"] and s["amounts"] == [coins, 0.0] and s["side"] == 1 and s["pending"] is None
    signal["side"] = 1.0  # the signal wants the pair open again
    if restart:
        bot = PairBot(broker, MIXED, "1d", stake=1000.0, window=20, dry_run=False, state_path=path, poll_seconds=0)
        assert bot.reconcile() == []
    with pytest.raises(lp.CloseRefused):
        bot.step()
    assert broker.orders == [] and len(alerts) == 1, "the loss is said once"
    broker.locked = 0.0
    bot.step()
    assert [o[:2] for o in broker.orders] == [(MIXED[0], "sell")] and bot.side == 0 and saved(path)["side"] == 0


@pytest.mark.parametrize("lost", [0, 1])
def test_a_lost_leg_is_remembered_when_the_other_cant_be_read(tmp_path, broker, signal, alerts, lost):
    path = tmp_path / "pair.json"
    bot, look = opened(broker, path, signal), broker.leg_position
    broker.pos[LEGS[lost]] = 0.0
    broker.leg_position = lambda s: look(s) if s == LEGS[lost] else (_ for _ in ()).throw(ccxt.NetworkError("down"))
    with pytest.raises(ccxt.NetworkError):
        bot.step()
    assert broker.orders == [] and saved(path)["closing"] and saved(path)["amounts"][lost] == 0 and len(alerts) == 1
    broker.leg_position, signal["side"] = look, 1.0
    bot.step()
    assert [o[0] for o in broker.orders] == [LEGS[1 - lost]] and bot.side == 0 and len(alerts) == 1


# -- the account is checked at every candle, not only at a close (#495) -----------------------------------------------------
def holding(broker, path, signal, side=1.0):
    """An open pair whose signal says: stay in."""
    bot = opened(broker, path, signal, side)
    signal["side"] = side
    return bot


def dead(*_):
    raise ccxt.NetworkError("down")


@pytest.mark.parametrize("side", [1.0, -1.0])
@pytest.mark.parametrize("lost", [0, 1])
@pytest.mark.parametrize("data", ["fine", "down"])
def test_a_lone_leg_is_closed_at_the_next_candle(tmp_path, broker, signal, alerts, monkeypatch, side, lost, data):
    path = tmp_path / "pair.json"
    bot = holding(broker, path, signal, side)
    broker.pos[LEGS[lost]] = 0.0
    if data == "down":
        monkeypatch.setattr(bot, "closed_closes", dead)
    ev = bot.step()
    assert ev.action == "close" and "outside the bot" in ev.note and bot.events[-1] is ev
    assert [o[0] for o in broker.orders] == [LEGS[1 - lost]] and broker.pos == {leg: pytest.approx(0) for leg in LEGS}
    assert bot.side == 0 and saved(path)["side"] == 0 and len(alerts) == 1


def test_a_healthy_pair_is_read_once_per_candle_and_left_alone(tmp_path, broker, signal, alerts):
    bot, look, reads = holding(broker, tmp_path / "pair.json", signal), broker.leg_position, []
    broker.leg_position = lambda s: (reads.append(s), look(s))[1]
    assert bot.step().action == "hold"
    assert reads == list(LEGS) and broker.orders == [] and alerts == []


@pytest.mark.parametrize("wrong", [0.0, -9.0])
@pytest.mark.parametrize("says", [1.0, 0.0], ids=["hold", "close"])
def test_one_wrong_answer_does_not_touch_a_healthy_pair(tmp_path, broker, signal, alerts, monkeypatch, wrong, says):
    naps = []
    monkeypatch.setattr(lp.time, "sleep", naps.append)
    bot, look = holding(broker, tmp_path / "pair.json", signal), broker.leg_position
    bot.poll_seconds, signal["side"], answers = 1.0, says, [wrong]
    broker.leg_position = lambda s: answers.pop() if answers else look(s)
    bot.step()
    assert naps == [5.0] and alerts == [] and not bot.closing
    assert len(broker.orders) == (0 if says else 2) and bot.side == says


def test_a_second_look_that_fails_closes_nothing(tmp_path, broker, signal, alerts):
    bot, answers = holding(broker, tmp_path / "pair.json", signal), [0.0]
    broker.leg_position = lambda s: answers.pop() if answers else dead()
    ev = bot.step()
    assert ev.action == "hold" and "can't be read" in ev.note and broker.orders == [] and not bot.closing
    assert len(alerts) == 1 and "wasn't checked" in alerts[0][1]


def test_an_unreadable_account_does_not_swallow_the_close_signal(tmp_path, broker, signal, alerts):
    bot, look = holding(broker, tmp_path / "pair.json", signal), broker.leg_position
    fails = [1, 1, 1]  # the whole check at the start of the step
    broker.leg_position = lambda s: dead() if fails and fails.pop() else look(s)
    signal["side"] = 0.0
    assert bot.step().action == "close" and bot.side == 0 and len(broker.orders) == 2 and alerts == []


def test_the_kill_switch_only_lets_a_lost_leg_be_notified(tmp_path, broker, signal, kill, alerts):
    path = tmp_path / "pair.json"
    bot = holding(broker, path, signal)
    before = saved(path)
    broker.pos[LEGS[1]], kill["on"] = 0.0, True
    for _ in range(3):
        assert bot.step().action == "hold"
    assert broker.orders == [] and bot.side == 1 and not bot.closing and saved(path) == before
    told = [text for kind, text in alerts if kind == "error"]
    assert len(told) == 1 and "kill switch is on" in told[0] and LEGS[1] in told[0]


def test_a_broker_without_positions_keeps_the_pair(tmp_path, broker, signal, alerts):
    bot = holding(broker, tmp_path / "pair.json", signal)
    broker.leg_position = lambda s: None
    assert bot.step().action == "hold" and broker.orders == [] and alerts == [] and bot.side == 1


def test_a_dry_run_does_not_read_the_account(broker, signal):
    broker.leg_position = dead
    bot = PairBot(broker, LEGS, "1d", window=20)
    signal["side"] = 1.0
    bot.step()
    assert bot.side == 1 and bot.step().note == ""


def test_a_begun_close_is_finished_without_candles(tmp_path, broker, signal, alerts, monkeypatch):
    bot = opened(broker, tmp_path / "pair.json", signal)
    broker.fail[(LEGS[0], "sell")] = ccxt.InsufficientFunds("rejected")
    with pytest.raises(ccxt.InsufficientFunds):
        bot.step()
    monkeypatch.setattr(bot, "closed_closes", dead)
    bot.step()
    assert bot.side == 0 and broker.pos[LEGS[0]] == pytest.approx(0)


def test_missing_coins_of_a_spot_leg_are_notified_once(tmp_path, signal, alerts):
    bot, broker = spot_pair(tmp_path / "pair.json", signal)
    signal["side"] = 1.0
    broker.pos[MIXED[0]] /= 2
    for _ in range(3):
        assert bot.step().action == "hold"
    assert broker.orders == [] and len(alerts) == 1 and "sold or moved" in alerts[0][1]


# -- what a review of the joined branch found -----------------------------------------------------------------------------
@pytest.mark.parametrize("wrong", [1, 2])
@pytest.mark.parametrize("says", [1.0, 0.0], ids=["hold", "close"])
def test_two_wrong_zeros_for_both_legs_forget_nothing(tmp_path, broker, signal, alerts, wrong, says):
    """Number 1: everything gone at once is believed only after a third look."""
    path = tmp_path / "pair.json"
    bot, look, reads = holding(broker, path, signal), broker.leg_position, []
    amounts, signal["side"] = bot.amounts, says
    broker.leg_position = lambda s: (reads.append(s), 0.0 if reads.count(s) <= wrong else look(s))[1]
    bot.step()
    if says:
        assert broker.orders == [] and bot.side == 1 and bot.amounts == amounts and not bot.closing
    else:
        assert broker.pos == {leg: pytest.approx(0) for leg in LEGS} and len(broker.orders) == 2 and bot.side == 0


@pytest.mark.parametrize("leg", LEGS)
@pytest.mark.parametrize("says", [1.0, 0.0], ids=["hold", "close"])
def test_two_wrong_zeros_for_one_leg_forget_nothing(tmp_path, broker, signal, alerts, monkeypatch, leg, says):
    """The account answers "nothing" for ten seconds and then recovers: the other leg is right all the time."""
    naps, reads = [], []
    monkeypatch.setattr(lp.time, "sleep", naps.append)
    bot, look = holding(broker, tmp_path / "pair.json", signal), broker.leg_position
    bot.poll_seconds, signal["side"], amounts = 1.0, says, bot.amounts
    broker.leg_position = lambda s: (reads.append(s), 0.0 if s == leg and reads.count(s) <= 2 else look(s))[1]
    bot.step()
    assert 10.0 in naps and not bot.closing
    if says:
        assert broker.orders == [] and bot.side == 1 and bot.amounts == amounts
    else:
        assert broker.pos == {s: pytest.approx(0) for s in LEGS} and len(broker.orders) == 2 and bot.side == 0


def test_a_lost_leg_is_closed_also_when_the_other_one_cant_be_read(tmp_path, broker, signal, alerts):
    """It is saved as lost, so the rest is closed as soon as the account answers."""
    path = tmp_path / "pair.json"
    bot, look = holding(broker, path, signal), broker.leg_position
    broker.leg_position = lambda s: 0.0 if s == LEGS[0] else dead()
    with pytest.raises(ccxt.NetworkError):
        bot.step()
    assert saved(path)["closing"] and saved(path)["amounts"][0] == 0 and broker.orders == []
    broker.pos[LEGS[0]], broker.leg_position = 0.0, look
    assert bot.step().action == "close" and bot.side == 0 and [o[0] for o in broker.orders] == [LEGS[1]]


def test_answers_that_contradict_each_other_close_nothing(tmp_path, broker, signal, alerts):
    bot, look, reads = holding(broker, tmp_path / "pair.json", signal), broker.leg_position, []
    broker.leg_position = lambda s: (reads.append(s), 0.0 if s == LEGS[0] or reads.count(s) <= 2 else look(s))[1]
    assert bot.step().action == "hold" and broker.orders == [] and not bot.closing and len(alerts) == 1


@pytest.mark.parametrize("restart", [False, True])
def test_a_close_that_couldnt_read_the_account_is_done_at_the_next_candle(tmp_path, broker, signal, alerts, restart):
    """Number 2, and 7: it needs neither the signal nor fresh candles any more."""
    path = tmp_path / "pair.json"
    bot, look = opened(broker, path, signal), broker.leg_position
    broker.leg_position = dead
    with pytest.raises(ccxt.NetworkError):
        bot.step()
    assert broker.orders == [] and saved(path)["intent"] and not saved(path)["closing"] and saved(path)["pending"] is None
    broker.leg_position, signal["side"] = look, 1.0
    if restart:
        bot = make(broker, path)
        assert bot.reconcile() == []
    bot.closed_closes = dead
    assert bot.step().action == "close" and bot.side == 0 and not saved(path)["intent"]
    assert broker.pos == {leg: pytest.approx(0) for leg in LEGS}


def test_one_failed_read_is_repeated_at_once(tmp_path, broker, signal, alerts, monkeypatch):
    naps, fails = [], [1, 1]
    monkeypatch.setattr(lp.time, "sleep", naps.append)
    bot, look = opened(broker, tmp_path / "pair.json", signal), broker.leg_position
    bot.poll_seconds = 1.0
    broker.leg_position = lambda s: dead() if fails and fails.pop() else look(s)
    assert bot.step().action == "close" and bot.side == 0 and naps == [5.0, 5.0] and alerts == []


def test_a_close_whose_first_order_is_rejected_is_tried_again_whatever_the_signal(tmp_path, broker, signal, alerts):
    bot = opened(broker, tmp_path / "pair.json", signal)
    broker.fail[(LEGS[1], "buy")] = ccxt.InsufficientFunds("rejected")
    with pytest.raises(ccxt.InsufficientFunds):
        bot.step()
    signal["side"] = 1.0
    assert bot.step().action == "close" and bot.side == 0


def test_the_kill_switch_stops_a_close_that_touched_nothing_yet(tmp_path, broker, signal, kill, alerts):
    bot, look = opened(broker, tmp_path / "pair.json", signal), broker.leg_position
    broker.leg_position = dead
    with pytest.raises(ccxt.NetworkError):
        bot.step()
    broker.leg_position, kill["on"] = look, True
    assert bot.step().action == "hold" and broker.orders == [] and bot.side == 1


def test_old_candles_dont_keep_a_leftover_leg_open(tmp_path, broker, signal, alerts, monkeypatch):
    """Number 7."""
    bot = opened(broker, tmp_path / "pair.json", signal)
    broker.fail[(LEGS[0], "sell")] = ccxt.InvalidOrder("no")
    with pytest.raises(ccxt.InvalidOrder):
        bot.step()

    def old(*a):
        raise RuntimeError("old candles")
    monkeypatch.setattr(lp, "check_candles", old)
    bot.step()
    assert bot.side == 0 and broker.pos[LEGS[0]] == pytest.approx(0)


@pytest.mark.parametrize("why", ["lost", "unreadable"])
def test_a_refused_restart_is_notified(tmp_path, broker, signal, alerts, why):
    """Number 12."""
    path = tmp_path / "pair.json"
    opened(broker, path, signal)
    if why == "lost":
        broker.pos[LEGS[1]] = 0.0
    else:
        broker.leg_position = dead
    with pytest.raises(PairStateError):
        make(broker, path).run(max_steps=1)
    assert broker.orders == [] and [k for k, _ in alerts] == ["error"] and LEGS[1 if why == "lost" else 0] in alerts[0][1]


# -- two pairs with one contract (number 5) ---------------------------------------------------------------------------------
THIRD = "CCC/USDT:USDT"
OTHER = (LEGS[0], THIRD)


def shared(broker, legs, account="fake", sandbox=False):
    return PairBot(broker, legs, "1d", stake=1000.0, window=20, dry_run=False, poll_seconds=0, fill_timeout=0,
                   state_path=lp.pair_state_path(account, legs, sandbox))


@pytest.fixture
def two(broker, signal, monkeypatch):
    """Two open pairs from before the check, long and short in the same contract: the account nets it to about 0."""
    broker.pos[THIRD] = 0.0
    with monkeypatch.context() as m:
        m.setattr(PairBot, "_clash", lambda self: "")
        one, other = shared(broker, LEGS), shared(broker, OTHER)
        for bot, side in ((one, 1.0), (other, -1.0)):
            signal["side"] = side
            bot.step()
    assert one.expected()[0] > 0 > other.expected()[0]
    broker.orders.clear()
    broker.reduced, place = [], broker.place_order
    broker.reduce_order = lambda s, side, amount: (broker.reduced.append(s), place(s, side, amount))[1]
    return one, other


def test_a_pair_on_a_contract_of_another_open_pair_is_not_started(broker, signal):
    signal["side"] = 1.0
    broker.pos[THIRD] = 0.0
    one = shared(broker, LEGS)
    waiting = shared(broker, OTHER)  # both flat: no objection yet
    one.step()
    with pytest.raises(PairStateError, match="already uses AAA/USDT:USDT"):
        shared(broker, OTHER)
    for account in ({"account": "another"}, {"sandbox": True}):
        assert shared(broker, OTHER, **account).side == 0
    n = len(broker.orders)
    ev = waiting.step()  # it was running already
    assert ev.action == "hold" and "already uses" in ev.note and len(broker.orders) == n and waiting.side == 0
    assert saved(waiting.state_path)["pending"] is None
    signal["side"] = 0.0
    one.step()
    signal["side"] = 1.0
    assert waiting.step().action == "open long"


def test_an_unfinished_trade_of_another_pair_also_blocks_the_contract(broker, signal):
    one = shared(broker, LEGS)
    one._begin("open long")
    with pytest.raises(PairStateError, match="already uses"):
        shared(broker, OTHER)


@pytest.mark.parametrize("order", [0, 1])
def test_pairs_that_already_share_a_contract_both_close_completely(two, broker, signal, alerts, order):
    signal["side"] = 0.0
    first, second = (two[0], two[1]) if order == 0 else (two[1], two[0])
    want = second.expected()[0]
    assert first.step().action == "close"
    assert broker.pos[LEGS[0]] == pytest.approx(want), "what is left is exactly the hedge of the other pair"
    assert LEGS[0] not in broker.reduced, "the account was about flat: the exchange would refuse to reduce it"
    assert second.step().action == "close"
    assert LEGS[0] in broker.reduced, "alone again"
    assert all(v == pytest.approx(0) for v in broker.pos.values()) and alerts == []


def test_pairs_that_share_a_contract_are_healthy_and_can_restart(two, broker, signal, alerts):
    for bot, side in zip(two, (1.0, -1.0)):
        signal["side"] = side
        assert bot.step().action == "hold"
        assert shared(broker, bot.legs).reconcile() == []
    assert broker.orders == [] and alerts == []


def test_a_loss_on_a_shared_contract_sends_nothing_and_is_notified(two, broker, signal, alerts):
    one, _ = two
    broker.pos[LEGS[0]] -= one.amounts[0] / 2
    for _ in range(3):
        signal["side"] = 1.0
        assert one.step().action == "hold"
    assert len(alerts) == 1 and "can't be told whose" in alerts[0][1]
    signal["side"] = 0.0
    with pytest.raises(lp.CloseRefused, match="can't be told whose"):
        one.step()
    assert broker.orders == [] and one.side == 1 and saved(one.state_path)["intent"]


def test_what_filled_of_the_other_pairs_trade_counts(two, broker, signal, alerts):
    """The other bot halted in the middle of a close: its file holds the old amounts and the fills."""
    one, other = two
    half = other.amounts[0] / 2
    broker.pos[LEGS[0]] += half
    order = {"symbol": LEGS[0], "side": "buy", "amount": half, "id": "1", "filled": None}
    other._save({"action": "close", "started": "", "orders": [order]})
    signal["side"] = 0.0
    with pytest.raises(lp.CloseRefused, match="outcome is unknown"):
        one.step()
    assert broker.orders == []
    order["filled"] = half
    other._save({"action": "close", "started": "", "orders": [order]})
    assert one.step().action == "close" and broker.pos[LEGS[0]] == pytest.approx(-half)


# -- what can't wait for the next candle (#500) ------------------------------------------------------------------------------
class DayOver(BaseException):
    pass


@pytest.fixture
def clock(monkeypatch):
    """Time passes only while the bot sleeps; a sleep after ``end`` stops it."""
    class Clock:
        now, naps, end = 1_700_006_400.0 + 2, [], 1_700_006_400.0 + 86_400  # just after midnight UTC

        def sleep(self, seconds):
            self.naps.append(seconds)
            self.now += seconds
            if self.now > self.end:
                raise DayOver
    c = Clock()
    c.naps = []
    monkeypatch.setattr(lp.time, "time", lambda: c.now)
    monkeypatch.setattr(lp.time, "sleep", c.sleep)
    return c


def run_a_day(bot):
    with pytest.raises(DayOver):
        bot.run()


def flaky(broker, call, times):
    """``call`` of the broker fails ``times`` times."""
    real, left = getattr(broker, call), [times]

    def answer(*a, **k):
        if left[0]:
            left[0] -= 1
            raise ccxt.InsufficientFunds("rejected") if "order" in call else ccxt.NetworkError("down")
        return real(*a, **k)
    setattr(broker, call, answer)


def test_an_undone_close_is_tried_again_in_growing_pauses(tmp_path, broker, signal, alerts, clock):
    bot = opened(broker, tmp_path / "pair.json", signal)
    flaky(broker, "reduce_order", 4)
    signal_was_read = []
    closes = bot.closed_closes
    bot.closed_closes = lambda: (signal_was_read.append(clock.now), closes())[1]
    run_a_day(bot)
    assert clock.naps[:4] == [15, 30, 60, 120] and len(clock.naps) == 5, "then it waits for the candle"
    assert bot.side == 0 and len(broker.orders) == 2 and len(signal_was_read) == 1
    assert len([k for k, _ in alerts]) == 1, "said once, not at every try"


def test_the_pauses_have_an_upper_limit_and_end_with_the_candle(tmp_path, broker, signal, alerts, clock):
    bot = opened(broker, tmp_path / "pair.json", signal)
    flaky(broker, "reduce_order", 10_000)
    run_a_day(bot)
    assert max(clock.naps[:-1]) == 900 and 90 < len(clock.naps) < 110 and len(alerts) == 1 and broker.orders == []
    assert clock.now == pytest.approx(clock.end + 2), "the next candle keeps its time"


def test_a_partly_filled_close_is_finished_after_a_pause(tmp_path, broker, signal, alerts, clock):
    bot = opened(broker, tmp_path / "pair.json", signal)
    broker.fill_ratio[(LEGS[0], "sell")] = 0.5
    run_a_day(bot)
    assert clock.naps[0] == 15 and bot.side == 0 and broker.pos[LEGS[0]] == pytest.approx(0) and alerts == []


@pytest.mark.parametrize("lost", [False, True])
def test_an_unread_account_is_read_again_after_a_pause(tmp_path, broker, signal, alerts, clock, lost):
    bot = holding(broker, tmp_path / "pair.json", signal)
    bot.reconcile = lambda: []
    flaky(broker, "leg_position", 12)  # the two legs, three times each, in the step and in the first try
    if lost:
        broker.pos[LEGS[1]] = 0.0
    run_a_day(bot)
    assert clock.naps[:2] == [15, 30] and len(clock.naps) == 3
    assert [o[0] for o in broker.orders] == ([LEGS[0]] if lost else []) and bot.side == (0 if lost else 1)
    assert len(alerts) == (2 if lost else 1)


def test_nothing_is_opened_between_two_candles(tmp_path, broker, signal, alerts, clock):
    bot = opened(broker, tmp_path / "pair.json", signal)
    flaky(broker, "reduce_order", 2)
    real = broker.reduce_order

    def close_and_signal(*a):
        signal["side"] = 1.0  # by the time the pair closes, the signal wants in again
        return real(*a)
    broker.reduce_order = close_and_signal
    run_a_day(bot)
    assert bot.side == 0 and len(broker.orders) == 2 and [e.action for e in bot.events[1:]] == ["close"]


def test_a_close_of_unknown_outcome_is_never_sent_again(tmp_path, broker, signal, alerts, clock):
    path = tmp_path / "pair.json"
    bot, sent = opened(broker, path, signal), []

    def lost_answer(*a):
        sent.append(a)
        raise ccxt.RequestTimeout("timed out") if len(sent) > 1 else ccxt.InsufficientFunds("rejected")
    broker.reduce_order = lost_answer
    with pytest.raises(PairStateError, match="may have gone through"):
        bot.run()
    assert len(sent) == 2 and clock.naps == [15] and saved(path)["pending"] and bot.halted and not bot.unfinished


def test_the_kill_switch_ends_the_tries_for_an_untouched_pair(tmp_path, broker, signal, alerts, clock, kill):
    bot = opened(broker, tmp_path / "pair.json", signal)
    flaky(broker, "reduce_order", 1)
    place = broker.reduce_order
    broker.reduce_order = lambda *a: (kill.update(on=True), place(*a))[1]
    run_a_day(bot)
    assert broker.orders == [] and bot.side == 1 and len(clock.naps) <= 2


def test_a_start_with_an_open_pair_waits_for_the_account(tmp_path, broker, signal, alerts, clock):
    path = tmp_path / "pair.json"
    holding(broker, path, signal)
    bot = make(broker, path)
    flaky(broker, "leg_position", 6)  # two looks of three requests each
    run_a_day(bot)
    assert clock.naps[:2] == [15, 30] and bot.side == 1 and broker.orders == []
    assert len(alerts) == 1 and "isn't watched" in alerts[0][1]


# -- a rest below the least order (#507) -------------------------------------------------------------------------------------
TOO_SMALL = [ccxt.InvalidOrder("binance Filter failure: NOTIONAL"), ccxt.InvalidOrder('{"code":-4164,"msg":"Order\'s notional must be '
             'no smaller than 100 (unless you choose reduce only)."}'), OrderNotSent("x: 0.1 is too small for an order"),
             ccxt.InvalidOrder("amount of X must be greater than minimum amount precision of 0.1")]


def with_rest(path, signal, legs, least=1e6):
    """A close that left a tenth of leg A; from now on an order must be worth ``least``."""
    if legs is MIXED:
        bot, broker = spot_pair(path, signal)
    else:
        a, b = synthetic_pair(n=120, seed=11)
        broker = Futures(StubData(a, b))
        bot = opened(broker, path, signal)
    broker.fill_ratio[(legs[0], "sell")] = 0.9
    bot.step()
    assert bot.closing and bot.amounts[0] > 0 and bot.amounts[1] == 0

    def check(symbol, amount, price):
        if amount * price < least:
            raise OrderNotSent(f"{symbol}: {amount} is too small for an order")
        return amount
    broker.check_order = check
    return bot, broker


@pytest.mark.parametrize("legs", [LEGS, MIXED], ids=["contracts", "spot"])
@pytest.mark.parametrize("exc", TOO_SMALL, ids=["filter", "code", "own check", "ccxt"])
def test_a_rest_below_the_least_order_is_reported_once_and_counts_as_closed(tmp_path, signal, alerts, legs, exc):
    path = tmp_path / "pair.json"
    bot, broker = with_rest(path, signal, legs)
    rest = bot.amounts[0]
    broker.fail[(legs[0], "sell")] = exc
    ev = bot.step()
    assert ev.action == "close" and "too small" in ev.note and bot.side == 0 and not bot.unfinished
    s = saved(path)
    assert s["side"] == 0 and not s["closing"] and not s["intent"] and s["pending"] is None
    assert len(alerts) == 1 and legs[0] in alerts[0][1] and f"{rest:.3g}"[:4] in alerts[0][1]
    broker.check_order, signal["side"] = BaseBroker.check_order.__get__(broker), 1.0
    assert bot.step().action == "open long", "it trades again"


@pytest.mark.parametrize("exc, least", [
    (ccxt.InsufficientFunds("below the minimum margin"), 1e9), (ccxt.InvalidOrder("-2022 ReduceOnly Order is rejected."), 1e9),
    (ccxt.InvalidOrder("market is closed"), 1e9), (ccxt.InvalidOrder("Filter failure: NOTIONAL"), 0.0),
], ids=["funds", "reduce-only", "closed market", "limits disagree"])
def test_a_rest_whose_order_failed_for_another_reason_is_still_closed_later(tmp_path, broker, signal, alerts, exc, least):
    bot, broker = with_rest(tmp_path / "pair.json", signal, LEGS, least)
    broker.fail[(LEGS[0], "sell")] = exc
    with pytest.raises(type(exc)):
        bot.step()
    assert bot.closing and bot.side == 1 and bot.unfinished
    bot.step()
    assert bot.side == 0 and broker.pos[LEGS[0]] == pytest.approx(0)


def test_without_a_price_a_small_rest_is_kept(tmp_path, signal, alerts):
    bot, broker = with_rest(tmp_path / "pair.json", signal, LEGS)
    broker.get_ticker = dead
    broker.fail[(LEGS[0], "sell")] = TOO_SMALL[0]
    with pytest.raises(ccxt.InvalidOrder):
        bot.step()
    assert bot.closing and alerts == []


def test_a_small_rest_the_exchange_takes_anyway_is_closed(tmp_path, signal, alerts):
    """Binance takes reduce-only orders below its least value."""
    bot, broker = with_rest(tmp_path / "pair.json", signal, LEGS)
    bot.step()
    assert bot.side == 0 and broker.pos[LEGS[0]] == pytest.approx(0) and alerts == []


def test_a_first_leg_too_small_does_not_keep_the_other_open(tmp_path, broker, signal, alerts):
    bot = opened(broker, tmp_path / "pair.json", signal)
    bot.amounts = (bot.amounts[0], 0.001)
    broker.pos[LEGS[1]] = -0.001

    def check(symbol, amount, price):
        raise OrderNotSent("too small")
    broker.check_order = check
    broker.fail[(LEGS[1], "buy")] = TOO_SMALL[0]
    bot.step()
    assert [o[0] for o in broker.orders] == [LEGS[0]] and bot.side == 0 and len(alerts) == 1


# -- the state file says which account it belongs to -------------------------------------------------------------------------
def named(broker, path, legs, **kw):
    return PairBot(broker, legs, "1d", stake=1000.0, window=20, dry_run=False, poll_seconds=0, fill_timeout=0, state_path=path, **kw)


def test_files_of_any_name_know_their_account(tmp_path, broker, signal):
    signal["side"] = 1.0
    named(broker, tmp_path / "1.json", LEGS).step()
    assert saved(tmp_path / "1.json")["account"] == "fake-futures"
    with pytest.raises(PairStateError, match="already uses AAA/USDT:USDT"):
        named(broker, tmp_path / "2.json", OTHER)
    assert named(broker, tmp_path / "3.json", OTHER, account="fake-futures-testnet").side == 0


@pytest.mark.parametrize("account, sandbox, clash", [("fake", False, True), ("fake", True, False), ("fake2", False, False)])
def test_an_older_file_without_an_account_is_known_by_its_name(broker, signal, account, sandbox, clash):
    signal["side"] = 1.0
    one = shared(broker, LEGS)
    one.step()
    old = {k: v for k, v in saved(one.state_path).items() if k != "account"}
    one.state_path.write_text(json.dumps(old))
    if clash:
        with pytest.raises(PairStateError, match="already uses"):
            shared(broker, OTHER, account, sandbox)
    else:
        assert shared(broker, OTHER, account, sandbox).side == 0
    again = shared(broker, LEGS)
    assert again.side == 1
    again._save()
    assert saved(one.state_path)["account"] == "fake"


# -- a live single-symbol bot on the same contract ---------------------------------------------------------------------------
@pytest.fixture
def bot_state(tmp_path, monkeypatch):
    """Writes the saved state of a single-symbol bot with the code of the bot manager."""
    from tradebot.config import os_config_dir
    from tradebot.live.manager import BotManager, BotSet, BotSpec, single_bot

    from .test_bot_manager import FakeBroker
    from .test_services import Scripted

    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "xdg"))
    monkeypatch.setenv("APPDATA", str(tmp_path / "xdg"))
    monkeypatch.setattr("sys.platform", "linux")
    monkeypatch.setattr(BotSpec, "build_algorithm", lambda self: Scripted())

    def write(folder="bots", symbol=LEGS[0], holding=2.0, pending="", mode="live", sandbox=False, **change):
        spec = BotSpec("x", symbol, "x", broker="fake", mode=mode, sandbox=sandbox, timeframe="1d")
        path = None
        if folder == "bot_run":
            spec, path = single_bot(spec)
        account = type("Live", (FakeBroker,), {"simulated": False, "name": "fake", "leg_position": lambda self, s: holding})()
        m = BotManager(BotSet([spec]), broker_factory=lambda *_: account, allow_live=True, state_path=path)
        with monkeypatch.context() as c:  # as an older version, which started next to an open pair
            c.setenv("TRADEBOT_PAIR_STATE_DIR", str(tmp_path / "no_pairs"))
            m.start(spec.name)
        r = m._runners[spec.name]
        r.bot.holding, r.bot.pending = holding, pending
        m._write_state(r, must=True)
        file, = (os_config_dir() / folder).glob("*.json")
        if change:
            file.write_text(json.dumps({**json.loads(file.read_text()), **change}))
        r.lock and r.lock.release()
        return file
    yield write
    from tradebot.brokers.base import BROKERS
    if "fake" in BROKERS:
        BROKERS.unregister("fake")


@pytest.mark.parametrize("folder", ["bots", "bot_run"])
@pytest.mark.parametrize("state", [{}, {"holding": 0.0, "pending": "buy 1 was sent"}], ids=["holds", "order on its way"])
def test_no_pair_is_opened_on_a_contract_a_live_bot_holds(broker, signal, alerts, bot_state, folder, state):
    running = shared(broker, LEGS)
    bot_state(folder, **state)
    with pytest.raises(PairStateError, match="the bot .* already holds AAA/USDT:USDT"):
        shared(broker, LEGS)
    signal["side"] = 1.0
    ev = running.step()
    assert ev.action == "hold" and "already holds" in ev.note and broker.orders == [] and running.side == 0 and len(alerts) == 1


@pytest.mark.parametrize("other", [{"holding": 0.0}, {"mode": "dry"}, {"sandbox": True}, {"symbol": THIRD}, {"broker": "another"}],
                         ids=["flat", "dry", "testnet", "other symbol", "other broker"])
def test_other_bots_dont_stop_a_pair(broker, signal, bot_state, other):
    bot_state(**other)
    signal["side"] = 1.0
    assert shared(broker, LEGS).step().action == "open long"


def test_a_damaged_bot_state_is_no_obstacle(broker, signal, bot_state, caplog):
    bot_state().write_text("{not json")
    signal["side"] = 1.0
    assert shared(broker, LEGS).step().action == "open long" and "can't read the saved state of a bot" in caplog.text


@pytest.mark.parametrize("side, real", [(1.0, True), (-1.0, True), (1.0, False)], ids=["long", "short", "stale bot state"])
def test_an_open_pair_closes_next_to_a_bot_that_came_later(broker, signal, alerts, bot_state, side, real):
    signal["side"] = side
    pair = shared(broker, LEGS)
    pair.step()
    bot_state(holding=2.0)
    broker.pos[LEGS[0]] += 2.0 if real else 0.0
    broker.reduced, place = [], broker.place_order
    broker.reduce_order = lambda s, sd, amount: (broker.reduced.append(s), place(s, sd, amount))[1]
    assert shared(broker, LEGS).reconcile() == [] and pair.step().action == "hold"
    signal["side"] = 0.0
    assert pair.step().action == "close" and pair.side == 0 and alerts == []
    assert broker.pos[LEGS[0]] == pytest.approx(2.0 if real else 0.0) and broker.reduced == ([LEGS[1]] if side < 0 else [LEGS[1], LEGS[0]])


# -- a close never opens a position: stale files next to a liquidated leg -----------------------------------------------------
STOPPED = {"state": "stopped"}


def short_pair(broker, signal):
    signal["side"] = -1.0
    pair = shared(broker, LEGS)
    pair.step()
    broker.orders.clear()
    return pair


def no_order_ever(pair, broker, signal, alerts, before):
    for side in (-1.0, 0.0, 0.0):
        signal["side"] = side
        try:
            pair.step()
        except lp.Unsure:
            assert side == 0
    assert broker.orders == [] and broker.pos == before and pair.side == -1 and pair.unfinished, "it keeps looking"
    assert len(alerts) == 1 and "--forget" in alerts[0][1] and "start that bot" in alerts[0][1]


@pytest.mark.parametrize("change", [STOPPED, {"heartbeat": 1000.0}], ids=["stopped", "crashed"])
def test_a_stale_bot_file_next_to_a_liquidated_leg_sends_nothing(broker, signal, alerts, bot_state, change):
    pair = short_pair(broker, signal)
    bot_state(holding=pair.amounts[0], **change)
    broker.pos[LEGS[0]] = 0.0
    no_order_ever(pair, broker, signal, alerts, dict(broker.pos))


@pytest.mark.parametrize("restart", [False, True])
def test_a_running_bot_whose_position_the_account_contradicted_isnt_believed(broker, signal, alerts, bot_state, restart):
    """It was sold by hand just now: the bot itself looks at the account with its next candle (#511)."""
    pair = short_pair(broker, signal)
    bot_state(holding=pair.amounts[0])
    assert pair.step().action == "hold" and alerts == []  # the whole short leg is there, so the bot can't hold anything
    if restart:
        pair = shared(broker, LEGS)
    broker.pos[LEGS[0]] = 0.0
    no_order_ever(pair, broker, signal, alerts, dict(broker.pos))


def test_a_running_bot_that_found_its_position_gone_isnt_believed(broker, signal, alerts, bot_state):
    """Its long position was closed by hand, and it noticed (#511). Then the short leg of the pair is liquidated."""
    pair = short_pair(broker, signal)
    bot_state(holding=pair.amounts[0], found=0.0)
    broker.pos[LEGS[0]] = 0.0
    no_order_ever(pair, broker, signal, alerts, dict(broker.pos))


def test_a_leg_that_is_there_is_closed_next_to_a_stale_file(broker, signal, alerts, bot_state):
    pair = short_pair(broker, signal)
    bot_state(holding=pair.amounts[0], **STOPPED)
    reduced, place = [], broker.place_order
    broker.reduce_order = lambda s, side, amount: (reduced.append(s), place(s, side, amount))[1]
    signal["side"] = 0.0
    assert pair.step().action == "close" and reduced == [LEGS[0], LEGS[1]] and alerts == []
    assert all(v == pytest.approx(0) for v in broker.pos.values())


def test_a_stopped_pair_with_a_stale_file_next_to_a_liquidated_leg_sends_nothing(two, broker, signal, alerts):
    one, other = two
    one.lock.release()  # its process ended; its long leg was sold by hand, then the short one of the other was liquidated
    broker.pos[LEGS[0]] = one.amounts[0] - other.amounts[0]
    signal["side"] = 0.0
    with pytest.raises(lp.Unsure, match="doesn't run"):
        other.step()
    assert broker.orders == [] and other.side == -1 and saved(other.state_path)["intent"]
    again = shared(broker, LEGS)  # the other process is back: now they really offset each other
    assert other.step().action == "close" and broker.pos[LEGS[0]] == pytest.approx(again.amounts[0])


def test_two_pairs_that_share_a_contract_can_start_one_after_the_other(two, broker, signal, alerts):
    for bot in two:
        bot.lock.release()
    first = shared(broker, LEGS)
    signal["side"] = 1.0
    first.run(max_steps=1)
    assert first.side == 1 and broker.orders == [] and len(alerts) == 1 and "doesn't run" in alerts[0][1]
    second = shared(broker, OTHER)
    assert second.reconcile() == [] and first.reconcile() == []


# -- what lies on the account when a pair is opened ---------------------------------------------------------------------------
def with_least(broker, least):
    def check(symbol, amount, price):
        if amount < least:
            raise OrderNotSent(f"{symbol}: too small for an order")
        return amount
    broker.check_order = check


@pytest.mark.parametrize("side", [1.0, -1.0])
@pytest.mark.parametrize("leg", [0, 1])
def test_a_small_rest_against_a_new_pair_is_used_up(broker, signal, alerts, side, leg):
    direction = side if leg == 0 else -side
    with_least(broker, 0.3)
    broker.pos[LEGS[leg]] = -0.2 * direction
    signal["side"] = side
    pair = shared(broker, LEGS)
    assert pair.step().action.startswith("open")
    assert pair.expected() == (pytest.approx(broker.pos[LEGS[0]]), pytest.approx(broker.pos[LEGS[1]]))
    assert pair.step().action == "hold" and pair.side == side, "not taken for a loss"
    signal["side"] = 0.0
    pair.step()
    assert all(v == pytest.approx(0) for v in broker.pos.values()) and alerts == []


def test_a_rest_in_the_direction_of_the_pair_stays(broker, signal, alerts):
    with_least(broker, 0.3)
    broker.pos[LEGS[0]] = 0.2
    signal["side"] = 1.0
    pair = shared(broker, LEGS)
    pair.step()
    signal["side"] = 0.0
    pair.step()
    assert broker.pos[LEGS[0]] == pytest.approx(0.2) and alerts == []


def test_a_real_position_against_the_pair_stops_the_opening(broker, signal, alerts):
    with_least(broker, 0.3)
    broker.pos[LEGS[1]] = 0.5
    signal["side"] = 1.0
    pair = shared(broker, LEGS)
    for _ in range(3):
        ev = pair.step()
    assert ev.action == "hold" and "already holds +0.5" in ev.note and broker.orders == [] and len(alerts) == 1
    assert pair.side == 0 and not pair.state_path.exists()


def test_the_undo_leaves_out_the_rest_that_the_purchase_used_up(broker, signal, alerts):
    with_least(broker, 0.3)
    broker.pos[LEGS[0]] = -0.2
    broker.fail[(LEGS[1], "sell")] = ccxt.InsufficientFunds("can't short")
    signal["side"] = 1.0
    pair = shared(broker, LEGS)
    with pytest.raises(ccxt.InsufficientFunds):
        pair.step()
    assert broker.pos[LEGS[0]] == pytest.approx(0) and pair.side == 0 and not pair.halted


def test_an_account_that_cant_be_read_opens_nothing(broker, signal, alerts):
    signal["side"] = 1.0
    pair = shared(broker, LEGS)
    broker.leg_position = dead
    with pytest.raises(ccxt.NetworkError):
        pair.step()
    assert broker.orders == [] and not pair.state_path.exists()


# -- the follow-ups of the second review ---------------------------------------------------------------------------------------
@pytest.mark.parametrize("first", [0, 1])
@pytest.mark.parametrize("stake", [1000.0, 1600.0], ids=["same amounts", "different amounts"])
def test_a_liquidated_net_position_of_two_pairs_opens_nothing(broker, signal, alerts, monkeypatch, first, stake):
    """Both bots run and both files are right about what was opened, but the account is flat in the shared contract. With
    different amounts that shows: the sum of the saved pairs isn't there. With the same ones the sum is 0 either way."""
    broker.pos[THIRD] = 0.0
    with monkeypatch.context() as m:
        m.setattr(PairBot, "_clash", lambda self: "")
        pairs = shared(broker, LEGS), shared(broker, OTHER)
        pairs[1].stake = stake
        for bot, side in zip(pairs, (1.0, -1.0)):
            signal["side"] = side
            bot.step()
    broker.orders.clear()
    broker.pos[LEGS[0]], signal["side"] = 0.0, 0.0
    before = dict(broker.pos)
    for bot in (pairs[first], pairs[1 - first]):
        if stake == 1000.0:
            assert bot.step().action == "close"
            continue
        for _ in range(2):
            with pytest.raises(lp.CloseRefused):
                bot.step()
        assert bot.side and bot.unfinished and saved(bot.state_path)["intent"]
    if stake == 1000.0:
        assert all(v == pytest.approx(0) for v in broker.pos.values())
    else:
        assert broker.orders == [] and broker.pos == before
        for bot in pairs:
            with pytest.raises(lp.CloseRefused, match="--forget"):
                bot._still_held()


def test_a_shared_position_that_doesnt_add_up_is_notified_once(two, broker, signal, alerts):
    """More is missing than the other pair could explain; the signal says hold."""
    one, other = two
    other.amounts = (other.amounts[0] * 1.6, other.amounts[1])
    other._save()  # the account still holds what was bought: the short side of 0.6 is gone
    signal["side"] = 1.0
    for _ in range(3):
        assert one.step().action == "hold"
    assert broker.orders == [] and len(alerts) == 1 and "doesn't add up" in alerts[0][1] and "pair-state" in alerts[0][1]


def broken(legs, account="fake"):
    path = lp.pair_state_path(account, legs)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("{not json")
    return path


def test_an_unreadable_file_of_another_pair_doesnt_stop_a_close(broker, signal, alerts):
    """The account alone shows that the whole leg is there."""
    pair = shared(broker, LEGS)
    signal["side"] = 1.0
    pair.step()
    broken(OTHER)
    assert pair.step().action == "hold" and alerts == []
    signal["side"] = 0.0
    assert pair.step().action == "close" and alerts == []
    assert broker.pos == {leg: pytest.approx(0) for leg in LEGS}


def test_a_loss_next_to_an_unreadable_file_cant_be_told_apart(broker, signal, alerts):
    """It may be that other pair's position that is missing, or that offsets this one."""
    pair = shared(broker, LEGS)
    signal["side"] = 1.0
    pair.step()
    broker.orders.clear()
    path, broker.pos[LEGS[0]] = broken(OTHER), 0.0
    for _ in range(2):
        assert pair.step().action == "hold"
    assert broker.orders == [] and pair.side == 1 and not pair.closing and pair.unfinished
    assert len(alerts) == 1 and path.name in alerts[0][1]
    path.unlink()  # the way out: now the account alone settles it
    assert pair.step().action == "close" and [o[0] for o in broker.orders] == [LEGS[1]]


def test_an_offset_next_to_an_unreadable_file_isnt_believed(two, broker, signal, alerts):
    broken((LEGS[0], "DDD/USDT:USDT"))
    signal["side"] = 0.0
    with pytest.raises(lp.Unsure, match="DDD"):
        two[0].step()
    assert broker.orders == []


@pytest.mark.parametrize("account, legs, blocks", [("fake", OTHER, True), ("fake2", OTHER, False), ("fake", ("CCC/USDT:USDT", "DDD/USDT:USDT"), False)],
                         ids=["same account", "another account", "other legs"])
def test_an_unreadable_file_stops_an_opening_only_where_it_may_matter(broker, signal, alerts, account, legs, blocks):
    running = shared(broker, LEGS)
    path = broken(legs, account)
    signal["side"] = 1.0
    if blocks:
        with pytest.raises(PairStateError, match="may use AAA/USDT:USDT as well"):
            shared(broker, LEGS)
        ev = running.step()
        assert ev.action == "hold" and str(path) in ev.note and broker.orders == [] and len(alerts) == 1
        assert saved(running.state_path)["pending"] is None
    else:
        assert running.step().action == "open long"


def test_of_two_pairs_that_open_at_the_same_moment_only_one_does(broker, signal, alerts):
    """Each writes its trade down before it looks at the others, so the later one sees the earlier one."""
    broker.pos[THIRD] = 0.0
    one, other = shared(broker, LEGS), shared(broker, OTHER)
    look, events = one._clash, []

    def then_the_other():
        text = look()
        events.append(other.step())
        return text

    one._clash, signal["side"] = then_the_other, 1.0
    assert one.step().action == "open long" and [e.action for e in events] == ["hold"]
    assert other.side == 0 and broker.pos[LEGS[0]] == pytest.approx(one.amounts[0]) and broker.pos[THIRD] == 0


def test_what_another_pair_sold_in_an_unfinished_trade_counts(two, broker, signal, alerts):
    """The long pair halted in the middle of its close; the short one still finds its own part."""
    one, other = two
    half = one.amounts[0] / 2
    broker.pos[LEGS[0]] -= half
    one._save({"action": "close", "started": "", "orders": [{"symbol": LEGS[0], "side": "sell", "amount": half, "id": "1", "filled": half}]})
    signal["side"] = 0.0
    assert other.step().action == "close" and broker.pos[LEGS[0]] == pytest.approx(half)


def test_an_older_file_of_another_pair_counts_contracts(two, broker, signal, alerts):
    """Versions before #465 saved contracts of, here, a tenth of a coin."""
    one, other = two
    old = {k: v for k, v in saved(other.state_path).items() if k != "unit"}
    other.state_path.write_text(json.dumps({**old, "amounts": [a * 10 for a in old["amounts"]]}))
    broker.contract_size = lambda s: 0.1
    signal["side"] = 0.0
    assert one.step().action == "close" and broker.pos[LEGS[0]] == pytest.approx(other.expected()[0]) and alerts == []


def test_an_older_file_of_a_bot_counts_contracts(broker, signal, alerts, bot_state):
    pair = short_pair(broker, signal)
    path = bot_state(holding=20.0)
    path.write_text(json.dumps({k: v for k, v in json.loads(path.read_text()).items() if k != "unit"}))
    broker.contract_size, broker.pos[LEGS[0]] = lambda s: 0.1, broker.pos[LEGS[0]] + 2.0
    signal["side"] = 0.0
    assert pair.step().action == "close" and broker.pos[LEGS[0]] == pytest.approx(2.0) and alerts == []


def test_the_better_of_two_looks_counts(tmp_path, broker, signal, alerts):
    """Half of a leg is gone, and every second answer is empty: the other half must not be forgotten."""
    bot, look, reads = holding(broker, tmp_path / "pair.json", signal), broker.leg_position, []
    broker.pos[LEGS[0]] /= 2
    broker.leg_position = lambda s: (reads.append(s), 0.0 if s == LEGS[0] and reads.count(s) % 2 == 0 else look(s))[1]
    bot.step()
    assert broker.pos == {leg: pytest.approx(0) for leg in LEGS} and bot.side == 0


def test_a_third_look_that_fails_forgets_nothing_and_says_why(tmp_path, broker, signal, alerts):
    path = tmp_path / "pair.json"
    bot, look, reads = holding(broker, path, signal), broker.leg_position, []
    before = saved(path)
    broker.leg_position = lambda s: look(s) if s != LEGS[0] else (reads.append(s), 0.0 if len(reads) <= 2 else dead())[1]
    with pytest.raises(ccxt.NetworkError):
        bot._still_held()
    assert len(reads) > 2 and saved(path) == before and bot.side == 1 and not bot.closing and broker.orders == []


def test_a_bot_that_came_later_is_part_of_the_sum(two, broker, signal, alerts, bot_state):
    """Long 1, short 1.6 and a bot with 0.6: the account is rightly flat, so nobody's position is missing."""
    one, other = two
    more = other.amounts[0] * 0.6
    other.amounts = (other.amounts[0] + more, other.amounts[1])
    other._save()
    bot_state(holding=more)
    signal["side"] = 1.0
    assert one.step().action == "hold" and alerts == []
    signal["side"] = 0.0
    assert one.step().action == "close" and alerts == [] and broker.pos[LEGS[0]] == pytest.approx(-one.expected()[0] - other.amounts[0] + more)
