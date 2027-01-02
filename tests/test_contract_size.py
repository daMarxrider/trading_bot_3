# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Futures count contracts, the bots coins (#465). ccxt's own KuCoin and Binance classes build the requests and read the
answers; the endpoints are replaced by a small exchange, so nothing leaves this machine."""

import json

import ccxt
import pytest

from tradebot.brokers.base import AccountUnclear, OrderNotSent
from tradebot.brokers.crypto import BinanceBroker, CcxtBroker, KucoinBroker
from tradebot.live import PairBot, TradingBot, pairs
from tradebot.live.manager import AccountLimits, BotManager, BotSet, BotSpec
from tradebot.live.orders import refused
from tradebot.live.pairs import PairStateError
from tradebot.live.risk import RiskLimits

from .test_bot_manager import FakeBroker, algos, config_dir  # noqa: F401 (fixtures)
from .test_services import Scripted

BTC, DOGE = "BTC/USDT:USDT", "DOGE/USDT:USDT"  # 0.001 and 100 coins per contract
SIZES = {BTC: 0.001, DOGE: 100.0}


def market(symbol, size, **other):
    base, rest = symbol.split("/")
    quote, settle = rest.split(":")
    return {"id": symbol, "symbol": symbol, "base": base, "quote": quote, "settle": settle, "type": "swap", "spot": False,
            "swap": True, "future": False, "option": False, "contract": True, "linear": settle == quote,
            "inverse": settle == base, "contractSize": size, "active": True, "precision": {"amount": 1.0, "price": 0.01},
            "limits": {}, **other}


class Kucoin(ccxt.kucoin):
    """KuCoin futures with real request building and parsing; orders fill at once, positions are signed contracts."""

    def __init__(self, markets):
        super().__init__({"options": {"uta": False}})
        self.set_markets(markets)
        self.sent, self.held = [], {}

    def fetch(self, *_a, **_k):
        raise AssertionError("no network in tests")

    def load_markets(self, reload=False, params={}):
        return self.markets

    def futuresPrivatePostOrders(self, request):
        self.sent.append((request["symbol"], request["side"], request["size"]))
        self.held[request["symbol"]] = self.held.get(request["symbol"], 0) \
            + (request["size"] if request["side"] == "buy" else -request["size"])
        return {"code": "200000", "data": {"orderId": str(len(self.sent))}}

    def futuresPrivateGetOrdersOrderId(self, request):
        symbol, side, size = self.sent[int(request["orderId"]) - 1]
        value = size * self.markets[symbol]["contractSize"] * 100  # everything costs 100
        return {"code": "200000", "data": {
            "id": request["orderId"], "symbol": symbol, "side": side, "type": "market", "size": size, "filledSize": size,
            "price": "0", "filledValue": str(value), "isActive": False, "cancelExist": False}}

    def futuresPrivateGetPositions(self, params={}):
        return {"code": "200000", "data": [{"symbol": s, "currentQty": n} for s, n in self.held.items() if n]}


@pytest.fixture
def kucoin():
    return Kucoin([market(s, size) for s, size in SIZES.items()])


def bot_on(exchange, symbol=BTC, stake=50.0, **kw):
    broker = KucoinBroker(exchange=exchange)
    broker.get_klines = FakeBroker(100.0).get_klines
    algo = Scripted()
    bot = TradingBot(broker, algo, symbol, "1d", stake, dry_run=False, poll_seconds=0, **kw)

    def step(target):
        algo.next = target
        return bot.step()

    return bot, step


@pytest.mark.parametrize("symbol, stake, contracts, coins", [(BTC, 50.0, 500, 0.5), (DOGE, 25_000.0, 2, 200.0)])
def test_the_stake_buys_its_worth_in_contracts_and_books_coins(kucoin, symbol, stake, contracts, coins):
    bot, step = bot_on(kucoin, symbol, stake)
    ev = step(1.0)
    assert kucoin.sent == [(symbol, "buy", contracts)]
    assert bot.holding == pytest.approx(coins) and ev.order.filled == pytest.approx(coins)
    assert bot.entry_price == pytest.approx(100.0)
    step(0.0)
    assert kucoin.sent[-1] == (symbol, "sell", contracts) and kucoin.held[symbol] == 0 and bot.holding == 0


def test_no_contract_is_lost_to_floating_point(kucoin):
    broker = KucoinBroker(exchange=kucoin)
    for n in range(1, 400):
        assert broker.place_order(BTC, "buy", n * 0.001).amount == pytest.approx(n * 0.001)
        assert kucoin.sent[-1][2] == n


def test_the_position_is_reported_in_coins_like_the_orders(kucoin):
    broker = KucoinBroker(exchange=kucoin)
    broker.place_order(DOGE, "sell", 300.0)
    assert broker.leg_position(DOGE) == pytest.approx(-300.0)


def test_a_stake_below_one_contract_is_refused(kucoin):
    bot, step = bot_on(kucoin, DOGE, stake=5_000.0)  # 50 coins
    with pytest.raises(ccxt.InvalidOrder):
        step(1.0)
    assert kucoin.sent == [] and bot.holding == 0 and not bot.pending


def test_the_order_limit_sees_the_real_value(kucoin):
    bot, step = bot_on(kucoin, DOGE, stake=25_000.0, risk=RiskLimits(max_order_value=20_000))
    assert "rejected" in step(1.0).note and kucoin.sent == []


def test_a_scale_out_books_the_whole_contracts_it_sold(kucoin):
    bot, step = bot_on(kucoin, DOGE, stake=50_000.0)
    step(1.0)  # 5 contracts
    step(0.5)  # 2.5 of them
    assert kucoin.sent[-1] == (DOGE, "sell", 2) and bot.holding == pytest.approx(300.0)
    assert step(0.5).action == "hold", "done; the half contract is not tried again"
    step(0.0)
    assert kucoin.held[DOGE] == 0 and bot.holding == 0


def test_a_sale_never_turns_the_position_short(kucoin):
    bot, step = bot_on(kucoin)
    step(1.0)
    kucoin.held[BTC] = 200  # part was closed by hand
    step(0.0)
    assert kucoin.sent[-1] == (BTC, "sell", 200) and kucoin.held[BTC] == 0


@pytest.mark.parametrize("held", [0, -100])
def test_without_a_long_position_nothing_is_sold(kucoin, held, monkeypatch):
    told = []
    monkeypatch.setattr("tradebot.notify.notify", lambda kind, title, text: told.append((kind, title)))
    bot, step = bot_on(kucoin)
    step(1.0)
    kucoin.held[BTC] = held  # liquidated, or turned short by hand
    ev = step(0.0)
    assert ev.action == "hold" and "no long position" in ev.note and len(kucoin.sent) == 1
    bot.stream, bot.levels = object(), {"stop": 95.0, "take_profits": []}
    assert bot.on_price(90.0) is None and bot.on_price(80.0) is None and len(kucoin.sent) == 1
    assert told == [("error", f"Not sold: {BTC}")], "said once, not again at every price (#477)"


# -- what isn't certain is refused ----------------------------------------------------------------------------------------
class Plain:
    """Any other ccxt exchange with one market."""

    def __init__(self, m):
        self.m, self.created = m, []

    def load_markets(self):
        pass

    def market(self, symbol):
        return self.m

    def amount_to_precision(self, symbol, amount):
        return str(amount)

    def create_order(self, symbol, type, side, amount, price):
        self.created.append(amount)
        return {"id": 1, "status": "closed", "amount": amount, "filled": amount}


@pytest.mark.parametrize("m", [
    market("BTC/USD:BTC", 100.0), market("BTC/USD:BTC", 1.0), market("ETH/USDT:BTC", 1.0, linear=True),
    market("BTC/USDT:USDT", 1.0, option=True), market(BTC, None), market(BTC, 0), market(BTC, float("nan")),
], ids=["inverse", "inverse of size 1", "quanto", "option", "no size", "size 0", "size nan"])
def test_a_contract_of_uncertain_size_is_refused(m):
    ex = Plain(m)
    with pytest.raises(OrderNotSent) as exc:
        BinanceBroker(exchange=ex).place_order(m["symbol"], "buy", 1.0)
    assert ex.created == [] and refused(exc.value)


def test_on_an_exchange_nobody_checked_only_contracts_of_one_coin_are_traded():
    broker = type("Unchecked", (CcxtBroker,), {"name": "unchecked", "exchange_id": "kraken",
                                               "__init_subclass__": classmethod(lambda cls, **k: None)})
    ex = Plain(market(BTC, 0.001))
    with pytest.raises(OrderNotSent, match="isn't verified"):
        broker(exchange=ex).place_order(BTC, "buy", 1.0)
    assert ex.created == []
    assert broker(exchange=Plain(market(BTC, 1.0))).place_order(BTC, "buy", 0.5).amount == 0.5


def test_binance_reads_its_linear_contracts_as_one_coin():
    """ccxt's own parser: Binance names a size only for inverse contracts."""
    raw = {"symbol": "BTCUSDT", "pair": "BTCUSDT", "contractType": "PERPETUAL", "deliveryDate": 4133404800000,
           "status": "TRADING", "baseAsset": "BTC", "quoteAsset": "USDT", "marginAsset": "USDT", "filters": []}
    ex = Plain(ccxt.binance().parse_market(raw))
    assert BinanceBroker(exchange=ex).contract_size(BTC) == 1.0
    inverse = ccxt.binance().parse_market({**raw, "symbol": "BTCUSD_PERP", "quoteAsset": "USD", "marginAsset": "BTC",
                                           "contractSize": 100})
    with pytest.raises(OrderNotSent, match="inverse"):
        BinanceBroker(exchange=Plain(inverse)).contract_size("BTC/USD:BTC")


# -- positions saved by older versions, in contracts ----------------------------------------------------------------------
def saved_bot(tmp_path, kucoin, symbol=DOGE, **state):
    spec = BotSpec("x", symbol, "x", broker="kucoin", mode="live", timeframe="1d")
    broker = KucoinBroker(exchange=kucoin)
    broker.get_klines = FakeBroker(100.0).get_klines
    (tmp_path / "x.json").write_text(json.dumps({
        "name": "x", "symbol": symbol, "mode": "live", "broker": "kucoin", "sandbox": False, "state": "stopped",
        "position": 3, "fraction": 1, "entry": 90, "realized": 0, **state}))
    return BotManager(BotSet([spec], AccountLimits()), broker_factory=lambda *_: broker, allow_live=True,
                      state_path=tmp_path)


def test_a_position_saved_in_contracts_is_converted_once(tmp_path, kucoin, algos):  # noqa: F811
    kucoin.held[DOGE] = 3
    for _start in range(2):
        m = saved_bot(tmp_path, kucoin, **(json.loads((tmp_path / "x.json").read_text()) if _start else {}))
        m.start("x")
        assert m._runners["x"].bot.holding == pytest.approx(300.0)
        m.stop("x")


def test_a_saved_position_of_uncertain_size_stops_the_start(tmp_path, algos):  # noqa: F811
    inverse = Kucoin([market("BTC/USD:BTC", 1.0)])
    with pytest.raises(ValueError, match="older version saved its position in contracts"):
        saved_bot(tmp_path, inverse, "BTC/USD:BTC").start("x")


def test_an_answer_about_an_old_order_is_in_coins(tmp_path, kucoin, algos):  # noqa: F811
    m = saved_bot(tmp_path, kucoin, pending="sell 3 was sent")
    m.checked("x", 200.0)
    m.start("x")
    assert m._runners["x"].bot.holding == 200.0


# -- the pair bot ---------------------------------------------------------------------------------------------------------
def pair_bot(exchange, path, legs=(BTC, DOGE)):
    return PairBot(KucoinBroker(exchange=exchange), legs, "1d", window=20, dry_run=False, state_path=path, poll_seconds=0)


def event():
    return pairs.PairEvent(None, "", 0.0, 1.0, "open long", 100.0, 100.0)


def test_a_pair_is_traded_in_contracts_and_saved_in_coins(tmp_path, kucoin):
    bot = pair_bot(kucoin, tmp_path / "p.json")
    bot._open(1.0, (0.25, 500.0), event())
    assert kucoin.sent == [(BTC, "buy", 250), (DOGE, "sell", 5)] and bot.amounts == pytest.approx((0.25, 500.0))
    again = pair_bot(kucoin, tmp_path / "p.json")
    assert again.amounts == pytest.approx((0.25, 500.0)) and again.reconcile() == []
    again._close(event())
    assert set(kucoin.held.values()) == {0} and again.side == 0


def test_a_pair_saved_in_contracts_is_converted(tmp_path, kucoin):
    kucoin.held = {BTC: 250, DOGE: -5}
    (tmp_path / "p.json").write_text(json.dumps({"version": 1, "legs": [BTC, DOGE], "side": 1.0, "amounts": [250, 5],
                                                 "closing": False, "opened": None, "pending": None}))
    bot = pair_bot(kucoin, tmp_path / "p.json")
    assert bot.amounts == pytest.approx((0.25, 500.0)) and bot.reconcile() == []


def test_a_pair_with_a_leg_that_is_refused_buys_neither(tmp_path):
    ex = Kucoin([market(BTC, 0.001), market("ETH/USD:ETH", 1.0)])
    bot = pair_bot(ex, tmp_path / "p.json", (BTC, "ETH/USD:ETH"))
    with pytest.raises(OrderNotSent):
        bot._open(1.0, (0.25, 1.0), event())
    assert ex.sent == [] and not (tmp_path / "p.json").exists()


def test_an_old_pair_of_uncertain_size_stops_the_start(tmp_path):
    legs = [BTC, "ETH/USD:ETH"]
    (tmp_path / "p.json").write_text(json.dumps({"version": 1, "legs": legs, "side": 1.0, "amounts": [250, 5]}))
    with pytest.raises(PairStateError, match="older version saved the pair in contracts"):
        pair_bot(Kucoin([market(BTC, 0.001), market("ETH/USD:ETH", 1.0)]), tmp_path / "p.json", tuple(legs))


# -- reduce-only orders (#479): the requests ccxt builds --------------------------------------------------------------------
def test_kucoin_futures_get_reduce_only_closes(tmp_path, kucoin):
    requests, post = [], kucoin.futuresPrivatePostOrders
    kucoin.futuresPrivatePostOrders = lambda request: (requests.append(request), post(request))[1]
    bot = pair_bot(kucoin, tmp_path / "p.json")
    bot._open(1.0, (0.25, 500.0), event())
    bot._close(event())
    assert [r.get("reduceOnly") for r in requests] == [None, None, True, True]
    assert [(r["symbol"], r["side"], r["size"]) for r in requests[2:]] == [(DOGE, "buy", 5), (BTC, "sell", 250)]


def test_a_pair_closed_by_hand_is_not_turned_around(tmp_path, kucoin):
    bot = pair_bot(kucoin, tmp_path / "p.json")
    bot._open(1.0, (0.25, 500.0), event())
    kucoin.held = {BTC: 0, DOGE: -2}  # one leg closed, most of the other as well
    bot._close(event())
    assert kucoin.sent[2:] == [(DOGE, "buy", 2)] and set(kucoin.held.values()) == {0} and bot.side == 0


@pytest.mark.parametrize("unified", [False, True])
def test_kucoin_spot_orders_never_get_reduce_only(unified):
    spot = {**market(BTC, None), "symbol": "BTC/USDT", "type": "spot", "spot": True, "swap": False, "contract": False,
            "settle": None, "linear": None, "precision": {"amount": 0.001, "price": 0.01}}
    ex, requests = Kucoin([spot, market(DOGE, 100.0)]), []
    ex.options["uta"] = unified

    def post(request):
        requests.append(request)
        return {"code": "200000", "data": {"orderId": "1"}}

    ex.privatePostHfOrders = ex.privatePostOrders = ex.utaPrivatePostAccountModeOrderPlace = post
    ex.futuresPrivatePostOrders = post
    broker = KucoinBroker(exchange=ex)
    broker.reduce_order("BTC/USDT", "sell", 0.5)
    broker.reduce_order(DOGE, "sell", 200.0)
    assert ["reduceOnly" in r for r in requests] == [False, True] and requests[1]["reduceOnly"] is True


def test_binance_gets_reduce_only_on_futures_and_not_on_spot():
    raw = {"symbol": "BTCUSDT", "status": "TRADING", "baseAsset": "BTC", "quoteAsset": "USDT",
           "orderTypes": ["MARKET"],
           "filters": [{"filterType": "LOT_SIZE", "minQty": "0.001", "maxQty": "1000", "stepSize": "0.001"}]}
    future = {**raw, "pair": "BTCUSDT", "contractType": "PERPETUAL", "deliveryDate": 4133404800000, "marginAsset": "USDT"}
    ex = ccxt.binance({"apiKey": "x", "secret": "x"})
    ex.options.update(crossMarginPairsData=[], isolatedMarginPairsData=[])  # ccxt downloads these with the markets
    ex.set_markets([ex.parse_market(raw), ex.parse_market(future)])
    ex.load_markets = lambda *a, **k: ex.markets
    sent = []

    def fetch(url, method="GET", headers=None, body=None):  # the last step before the network: the signed request
        sent.append((url, method, body))
        return {"orderId": 1, "symbol": "BTCUSDT", "status": "FILLED", "origQty": "1", "executedQty": "1"}

    ex.fetch = fetch
    broker = BinanceBroker(exchange=ex)
    broker.reduce_order("BTC/USDT", "sell", 1.0)
    broker.reduce_order(BTC, "sell", 1.0)
    broker.place_order(BTC, "sell", 1.0)
    (spot, _, a), (futures, method, b), (_, _, c) = sent
    assert "/api/v3/order" in spot and "/fapi/v1/order" in futures and method == "POST"
    assert ["reduceOnly=true" in x for x in (a, b, c)] == [False, True, False] and "reduceOnly" not in a + c


@pytest.mark.parametrize("answer", [
    {}, {"info": {}}, {"free": {}, "used": {}, "total": {}},
    {"free": {"BTC": None, "USDT": 1.0}, "used": {"BTC": None}, "total": {"BTC": None}}])
def test_an_empty_or_incomplete_balance_is_not_zero(answer):
    ex = Plain({**market(BTC, 1.0), "contract": False})
    ex.fetch_balance = lambda: answer
    with pytest.raises(AccountUnclear):
        BinanceBroker(exchange=ex).leg_position("BTC/USDT")
    ex.fetch_balance = lambda: {"free": {"USDT": 5.0}, "used": {}, "total": {"USDT": 5.0}}
    assert BinanceBroker(exchange=ex).leg_position("BTC/USDT") == 0.0, "other coins are there: this one is really gone"


def test_a_position_without_its_size_is_not_zero():
    ex = Plain(market(BTC, 1.0))
    ex.has, ex.fetch_positions = {"fetchPositions": True}, lambda s: [{"symbol": BTC, "contracts": None, "side": "long"}]
    with pytest.raises(AccountUnclear):
        BinanceBroker(exchange=ex).leg_position(BTC)
    ex.fetch_positions = lambda s: []  # how exchanges report that nothing is open
    assert BinanceBroker(exchange=ex).leg_position(BTC) == 0.0


def test_the_rest_of_a_contract_below_binances_least_value_counts_as_closed(tmp_path, monkeypatch):
    """With the limits as ccxt reads them from the market (#507)."""
    sent, told = [], []
    monkeypatch.setattr(pairs.notify, "notify", lambda kind, title, text: told.append(text))

    class Ex(Plain):
        has = {"fetchPositions": True}

        def fetch_positions(self, symbols):
            return [{"symbol": BTC, "contracts": 0.001, "contractSize": 1, "side": "long"}] if symbols == [BTC] else []

        def fetch_ticker(self, symbol):
            return {"last": 50_000.0}

        def create_order(self, symbol, type, side, amount, price, *extra):
            sent.append((side, amount, *extra))
            raise ccxt.InvalidOrder('binance {"code":-4164,"msg":"Order\'s notional must be no smaller than 100"}')
    ex = Ex(market(BTC, 1.0, limits={"amount": {"min": 0.001}, "cost": {"min": 100.0}}))
    bot = PairBot(BinanceBroker(exchange=ex), (BTC, DOGE), "1d", dry_run=False, poll_seconds=0, state_path=tmp_path / "p.json")
    bot.side, bot.amounts, bot.closing = 1.0, (0.001, 0.0), True
    bot._close(event())
    assert sent == [("sell", 0.001, {"reduceOnly": True})] and bot.side == 0 and "0.001 BTC/USDT:USDT" in told[0]
