# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What a review of the live trading fixes found (#491). Offline, with fake brokers and ccxt's own parsers."""

import json
import queue
from datetime import datetime, timezone

import ccxt
import pytest

from tradebot.brokers.base import OrderNotSent
from tradebot.brokers.crypto import BinanceBroker, KucoinBroker
from tradebot.core.models import OrderStatus, Side

from tradebot.live.bot import TradingBot
from tradebot.live.manager import AccountLimits, BotManager, BotSet, BotSpec, _condense
from tradebot.live.orders import refused, settle
from tradebot.live.pairs import PairStateError

from .test_bot_manager import FakeBroker, algos, config_dir  # noqa: F401 (fixtures)
from .test_bot_run_state import Stream, Tick
from .test_contract_size import BTC, DOGE, Kucoin, event, market, pair_bot
from .test_halt_exits import Account
from .test_services import Scripted

@pytest.fixture
def desk(tmp_path, algos):  # noqa: F811
    """``desk(broker, ...)``: a manager with the bot "x", and ``step(target)`` for its next candle."""
    def make(broker, symbol="ETH/USDT", mode="live", limits=None, start=True, **risk):
        m = BotManager(BotSet([BotSpec("x", symbol, "x", mode=mode, timeframe="1d", risk=risk)],
                              limits or AccountLimits()),
                       broker_factory=lambda *_: broker, allow_live=True, state_path=tmp_path)
        if start:
            m.start("x")

        def step(target):
            algos["x"].next = target
            return m._step(m._runners["x"])

        return m, step

    return make


def saved(tmp_path):
    return json.loads((tmp_path / "x.json").read_text())


# -- which answers refuse an order ------------------------------------------------------------------------------------
def answer(exchange, body):
    """The error ccxt makes of an exchange's answer to an order."""
    url = {"binance": "https://api.binance.com/api/v3/order", "kucoin": "https://api.kucoin.com/api/v1/hf/orders"}[exchange]
    with pytest.raises(ccxt.BaseError) as exc:
        getattr(ccxt, exchange)().handle_errors(400, "", url, "POST", {}, body, json.loads(body), {}, "")
    return exc.value


@pytest.mark.parametrize("exchange, body", [
    ("kucoin", '{"code":"408000","msg":"Network timeout, please try again later"}'),
    ("kucoin", '{"code":"126044","msg":"clientOid duplicate"}'),
    ("kucoin", '{"code":"126033","msg":"Duplicate order"}'),
    ("kucoin", '{"code":"500000","msg":"Internal Server Error"}'),
    ("kucoin", '{"code":"999999","msg":"something new"}'),
    ("kucoin", '{"code":"415000","msg":"Unsupported Media Type"}'),
    ("binance", '{"code":-4116,"msg":"ClientOrderId is duplicated."}'),
    ("binance", '{"code":-1007,"msg":"Timeout waiting for response from backend server."}'),
])
def test_an_answer_that_leaves_the_order_open_is_no_refusal(exchange, body):
    assert not refused(answer(exchange, body))


@pytest.mark.parametrize("exchange, body", [
    ("kucoin", '{"code":"200004","msg":"Balance insufficient!"}'),
    ("kucoin", '{"code":"400100","msg":"account.available.amount"}'),
    ("kucoin", '{"code":"400600","msg":"validation.createOrder.symbolNotAvailable"}'),
    ("binance", '{"code":-2010,"msg":"Account has insufficient balance for requested action."}'),
    ("binance", '{"code":-1013,"msg":"Filter failure: NOTIONAL"}'),
    ("binance", '{"code":-1111,"msg":"Precision is over the maximum defined for this asset."}'),
])
def test_an_answer_about_the_order_itself_is_a_refusal(exchange, body):
    assert refused(answer(exchange, body))


UNCLEAR = [ccxt.ExchangeError("an answer ccxt doesn't know"), ccxt.BadRequest('kucoin {"code":"408000"}'),
           RuntimeError("odd")]


@pytest.mark.parametrize("exc", UNCLEAR, ids=lambda e: type(e).__name__)
def test_the_bot_sends_no_second_order_after_an_unclear_answer(desk, exc):
    broker = Account()
    m, step = desk(broker)
    broker.fails = exc
    for _ in range(3):
        step(1.0)
    assert len(broker.orders) == 1 and m._runners["x"].bot.pending


@pytest.mark.parametrize("exc", UNCLEAR, ids=lambda e: type(e).__name__)
def test_the_pair_bot_halts_after_an_unclear_answer(tmp_path, exc):
    ex = Kucoin([market(BTC, 0.001), market(DOGE, 100.0)])
    bot = pair_bot(ex, tmp_path / "p.json")
    place, sent = bot.broker.place_order, []

    def fail(symbol, side, amount):
        sent.append(symbol)
        place(symbol, side, amount)
        raise exc

    bot.broker.place_order = fail
    with pytest.raises(PairStateError, match="may have gone through"):
        bot._open(1.0, (0.25, 500.0), event())
    assert sent == [BTC] and json.loads((tmp_path / "p.json").read_text())["pending"]


# -- fees taken in the coin -------------------------------------------------------------------------------------------
class Fee(Account):
    """Takes ``fee`` of every purchase in the coin, and refuses to sell more than there is."""

    fee = 0.001

    def place_order(self, symbol, side, amount, *a, **k):
        if side is Side.SELL and amount > self.held.get("ETH", 0) + 1e-12:
            raise ccxt.InsufficientFunds("too little")
        order = super().place_order(symbol, side, amount, *a, **k)
        if side is Side.BUY:
            self.held["ETH"] -= amount * self.fee
        return order


@pytest.mark.parametrize("targets", [(0.6, 0.3, 0.08, 0.0), (0.5, 0.005, 0.0), (0.5, 0.0005, 0.0)])
@pytest.mark.parametrize("fee", [0.001, 0.002])
def test_scaling_out_with_a_coin_fee_ends_flat_and_the_bot_enters_again(desk, targets, fee):
    broker = Fee()
    broker.fee = fee
    broker.held["USDT"] = 1000.0
    m, step = desk(broker)
    bot = m._runners["x"].bot
    step(1.0)
    for target in targets:
        step(target)
    assert bot.holding == 0 and not m._runners["x"].error
    assert step(1.0).action == "buy"


# -- contracts converted on a day with a result ---------------------------------------------------------------------------
@pytest.mark.parametrize("symbol, contracts, size", [(DOGE, 3, 100.0), (BTC, 500, 0.001)])
@pytest.mark.parametrize("entry, last, day", [(90, 110, 0.0), (110, 90, 0.0), (90, 110, 5.0)])
def test_the_days_result_is_converted_with_the_position(tmp_path, desk, symbol, contracts, size, entry, last, day):
    exchange = Kucoin([market(symbol, size)])
    exchange.held = {symbol: contracts}
    broker = KucoinBroker(exchange=exchange)
    broker.get_klines = FakeBroker(float(last)).get_klines
    (tmp_path / "x.json").write_text(json.dumps({
        "name": "x", "symbol": symbol, "mode": "live", "broker": "binance", "sandbox": False, "state": "stopped", "pid": 1,
        "day": datetime.now(timezone.utc).date().isoformat(), "day_pnl": day, "position": contracts, "fraction": 1,
        "entry": entry, "last": last, "realized": day, "open_pnl": contracts * (last - entry)}))
    m, step = desk(broker, symbol, max_daily_loss=5, close_on_halt=True, limits=AccountLimits(max_daily_loss=5))
    bot = m._runners["x"].bot
    assert step(1.0).note == "" and exchange.sent == [], "the price didn't move: nothing was lost"
    assert m.guards["live"].today(bot)[1] == pytest.approx(day * size) and bot.realized == pytest.approx(day * size)
    assert saved(tmp_path)["day_pnl"] == pytest.approx(day * size)
    fall = (day * size + 6) / (contracts * size)  # 6 lost since midnight
    broker.get_klines = FakeBroker(last - fall).get_klines
    assert step(1.0).action == "sell"


# -- what the user says the bot holds -------------------------------------------------------------------------------------
def test_an_unknown_buy_is_not_booked_at_the_price_of_the_trade_before(tmp_path, desk):
    broker = Account(200.0)
    m, step = desk(broker)
    step(1.0)
    step(0.0)
    broker.price, broker.fails = 100.0, TimeoutError()
    step(0.7)
    m.stop("x")
    m.checked("x", 2.0)
    assert (saved(tmp_path)["entry"], saved(tmp_path)["fraction"]) == (100.0, 0.7)
    m.start("x")
    assert step(0.7).action == "hold"


@pytest.mark.parametrize("held, sold_next", [(0.5, []), (0.4995, []), (1.0, [0.5])])
def test_an_unknown_scale_out_is_not_repeated_when_it_went_through(tmp_path, desk, held, sold_next):
    broker = Account()
    m, step = desk(broker)
    step(1.0)
    broker.fails = TimeoutError()
    step(0.5)
    m.stop("x")
    broker.held["ETH"] = held
    m.checked("x", held)
    assert saved(tmp_path)["entry"] == 100.0
    m.start("x")
    step(0.5)
    assert broker.sales[1:] == sold_next


def test_checking_does_not_count_an_older_loss_as_todays(tmp_path, desk):
    broker = Account()
    m, step = desk(broker, max_daily_loss=5)
    step(1.0)
    m.stop("x")
    state = saved(tmp_path)
    (tmp_path / "x.json").write_text(json.dumps({**state, "last": 80.0, "day_pnl": 0.0, "pending": "sell 1 was sent"}))
    broker.price = 80.0  # as it was: the 20 were lost before today
    m.checked("x", 1.0)
    m, step = desk(broker, max_daily_loss=5)
    assert step(1.0).note == ""


def test_a_position_closed_by_hand_is_cleared_by_the_user_only(tmp_path, desk):
    broker = Account()
    broker.held["USDT"] = 1000.0
    m, step = desk(broker)
    step(1.0)
    del broker.held["ETH"]  # sold by hand
    assert "no free ETH" in step(0.0).note and step(1.0).action == "hold" and len(broker.orders) == 1
    with pytest.raises(ValueError, match="stop it first"):
        m.checked("x", 0.0)
    m.stop("x")
    m.checked("x", 0.0)
    m.start("x")
    assert step(1.0).action == "buy"


def test_a_new_position_needs_its_price(tmp_path, desk):
    m, step = desk(Account())
    step(0.0)
    m.stop("x")
    with pytest.raises(ValueError, match="--entry"):
        m.checked("x", 1.0)
    m.checked("x", 1.0, 95.0)
    assert (saved(tmp_path)["position"], saved(tmp_path)["entry"], saved(tmp_path)["fraction"]) == (1.0, 95.0, 1.0)


# -- another mode over a live position ------------------------------------------------------------------------------------
@pytest.mark.parametrize("other", [{"mode": "dry"}, {"mode": "paper"}, {"symbol": "BTC/USDT"}])
def test_a_saved_live_position_is_not_overwritten(tmp_path, desk, other):
    broker = Account()
    m, step = desk(broker)
    step(1.0)
    m.stop("x")
    before = saved(tmp_path)
    m, _ = desk(broker, start=False, **other)
    with pytest.raises(ValueError, match="still has a live position saved .1 ETH/USDT on binance.*checked x --position 0"):
        m.start("x")
    assert saved(tmp_path) == before
    m, step = desk(broker)
    step(1.0)
    assert len(broker.orders) == 1, "back in live mode nothing is bought twice"
    m.stop("x")
    m.checked("x", 0.0)  # the way out
    desk(broker, **other)


# -- fast prices ------------------------------------------------------------------------------------------------------------
def test_prices_that_keep_coming_dont_hold_up_the_scheduler(tmp_path, algos):  # noqa: F811
    stream, broker = Stream(), Account()
    m = BotManager(BotSet([BotSpec("x", "ETH/USDT", "x", mode="live", timeframe="1d")]), allow_live=True,
                   broker_factory=lambda *_: broker, state_path=tmp_path, stream_factory=lambda *_: stream)
    m.start("x")
    algos["x"].next = 1.0
    m.tick()
    bot, seen = m._runners["x"].bot, []

    def on_price(price, low=None, high=None):
        seen.append(price)
        assert len(seen) < 50, "never ends"
        stream.send(Tick(price))  # the next one is there before this one is done

    bot.on_price = on_price
    for price in (100.0, 97.0, 94.0, 96.0, 103.0, 99.0, 98.0):
        stream.send(Tick(price))
    m.tick()
    assert seen == [94.0, 103.0, 98.0], "the lowest, the highest and the latest"


def test_every_candle_keeps_its_own_extremes():
    q = queue.Queue()
    for start, price in ((1, 5.0), (1, 4.0), (1, 6.0), (1, 5.5), (2, 7.0)):
        tick = Tick(price)
        tick.candle = (start, *tick.candle[1:])
        q.put(tick)
    assert [(t.candle[0], t.price) for t in _condense(q)] == [(1, 4.0), (1, 6.0), (1, 5.5), (2, 7.0)]
    assert q.empty() and _condense(None) == []


# -- orders that ended without being closed ------------------------------------------------------------------------------
class Looked:
    has = {"fetchOrder": True}

    def __init__(self, **order):
        self.order = {"id": 1, "side": "sell", "amount": 1.0, **order}

    def load_markets(self):
        pass

    def market(self, symbol):
        return {}

    def cancel_order(self, *a):
        raise ccxt.OrderNotFound("it is over")

    def fetch_order(self, *a):
        return self.order


@pytest.mark.parametrize("status", ["expired", "rejected", "canceled"])
@pytest.mark.parametrize("filled", [0.0, 0.4])
def test_an_order_that_is_over_counts_what_filled(status, filled):
    broker = BinanceBroker(exchange=Looked(status=status, filled=filled))
    order = broker.get_order("1", "ETH/USDT")
    assert order.status is OrderStatus.CANCELED and settle(broker, order, 1.0, 0, 0)[1] == filled


class Expiring(Looked):
    """Daily candles at 1000; every order is open at first and then over with ``filled`` of it."""

    def __init__(self, status, filled):
        super().__init__(status=status, filled=filled)
        self.sent = []

    def fetch_ohlcv(self, symbol, timeframe, limit):
        start = int(datetime.now(timezone.utc).replace(hour=0, minute=0, second=0, microsecond=0).timestamp() * 1000)
        return [[start - i * 86_400_000, 1000, 1000, 1000, 1000, 1] for i in range(9, 0, -1)]

    def amount_to_precision(self, symbol, amount):
        return str(amount)

    def create_order(self, symbol, type, side, amount, price):
        self.sent.append((side, amount))
        return {"id": 1, "side": side, "amount": amount, "status": "open", "filled": 0.0}


@pytest.mark.parametrize("status, filled, held", [("expired", 0.6, 0.6), ("expired", 0.0, 0.0), ("rejected", 0.0, 0.0)])
def test_a_buy_that_expired_after_a_part_is_booked_and_the_bot_goes_on(status, filled, held):  # the example of #476
    algo = Scripted()
    algo.next = 1.0
    exchange = Expiring(status, filled)
    bot = TradingBot(BinanceBroker(exchange=exchange), algo, "ETH/USDT", "1d", stake=1000.0, dry_run=False,
                     fill_timeout=0.05, poll_seconds=0.01)
    bot.step()
    assert exchange.sent == [("buy", 1.0)] and bot.holding == held and not bot.pending


@pytest.mark.parametrize("status", ["expired", "canceled"])
def test_an_order_that_is_over_without_saying_what_filled_stays_open(status):
    broker = BinanceBroker(exchange=Looked(status=status, filled=None))
    assert broker.get_order("1", "ETH/USDT").status is OrderStatus.OPEN


# -- pairs: both legs are checked first -----------------------------------------------------------------------------------
@pytest.mark.parametrize("want, limits, why", [
    ((0.25, 50.0), {}, "half a contract"),
    ((0.0019, 100.0), {}, "the first leg is cut to 1 of 1.9 contracts, which leaves half a contract for the second"),
    ((0.25, 200.0), {"amount": {"min": 3}}, "below the exchange's least amount"),
    ((0.25, 200.0), {"cost": {"min": 30_000}}, "below the exchange's least value"),
])
def test_a_pair_whose_short_leg_is_too_small_buys_nothing(tmp_path, want, limits, why):
    exchange = Kucoin([market(BTC, 0.001), market(DOGE, 100.0, limits=limits)])
    bot = pair_bot(exchange, tmp_path / "p.json")
    for _ in range(3):
        with pytest.raises((ccxt.InvalidOrder, OrderNotSent)):
            bot._open(1.0, want, event())
    assert exchange.sent == [], why
    assert bot.side == 0 and not (tmp_path / "p.json").exists()


# -- rounding to whole contracts ----------------------------------------------------------------------------------------
@pytest.mark.parametrize("size, contracts", [(0.001, 2001), (0.01, 29), (0.01, 57)])
def test_rounding_loses_no_contract(size, contracts):
    exchange = Kucoin([market(BTC, size)])
    amount = next(a for a in (contracts * size, round(contracts * size, 10)) if int(a / size) < contracts)
    KucoinBroker(exchange=exchange).place_order(BTC, "buy", amount)
    assert exchange.sent == [(BTC, "buy", contracts)]
