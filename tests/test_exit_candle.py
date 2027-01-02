# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What a single bot does around an exit inside a candle: no way back in before the backtest's, only prices from after the
entry, no sale that opens a short. Offline, with fake brokers and streams."""

import json
import queue

import ccxt
import pandas as pd
import pytest

from tradebot.algorithms.combo import check
from tradebot.backtest import backtest
from tradebot.brokers.crypto import BinanceBroker
from tradebot.live import TradingBot
from tradebot.live import bot as live
from tradebot.live.manager import AccountLimits, BotManager, BotSet, BotSpec, _condense

from .test_bot_manager import FakeBroker, algos, config_dir  # noqa: F401 (fixtures)
from .test_bots_stream import Stream
from .test_halt_exits import Account
from .test_services import Scripted


class At:
    """A price ``ago`` seconds old, with the low and high of its candle so far (``day``: 0 is today's)."""

    def __init__(self, price, low=None, high=None, ago=-1.0, day=0):
        self.price, self.time = price, pd.Timestamp.now(tz="UTC") - pd.Timedelta(seconds=ago)
        start = pd.Timestamp.now(tz="UTC").floor("1D") + pd.Timedelta(days=day)
        self.candle = (start, price, price if high is None else high, price if low is None else low, price, 1.0)


class Desk:
    """Live bots that can be restarted; every process has a stream per bot."""

    def __init__(self, folder, algos):  # noqa: F811
        self.folder, self.algos, self.broker, self.specs, self.limits = folder, algos, Account(), [], AccountLimits()

    def open(self, *names, limits=None, mode="live", **risk):
        self.specs = [BotSpec(n, f"{n.upper()}/USDT", "x", mode=mode, timeframe="1d", risk=risk) for n in names or ["a"]]
        self.limits = limits or AccountLimits()
        return self.restart()

    def restart(self):
        if hasattr(self, "m"):
            self.m.shutdown()
        self.streams = {}
        self.m = BotManager(BotSet(self.specs, self.limits), broker_factory=lambda *_: self.broker, allow_live=True,
                            state_path=self.folder, stream_factory=lambda s, b: self.streams.setdefault(s.name, Stream()))
        for s in self.specs:
            self.algos.setdefault(s.name, Scripted()).next = 1.0
        assert self.m.start_all() == {}
        return [ev for _, ev in self.m.tick()]

    def prices(self, *ticks, name="a"):
        for t in ticks:
            for fn in list(self.streams[name].listeners):
                fn(t)
        return [ev for _, ev in self.m.tick()]

    def step(self, name="a", target=1.0):
        self.algos[name].next = target
        return self.m._step(self.m._runners[name])

    def bot(self, name="a"):
        return self.m._runners[name].bot

    @property
    def sides(self):
        return [side.value for _, side, _ in self.broker.orders]


@pytest.fixture
def desk(tmp_path, algos, monkeypatch):  # noqa: F811
    """Every bot has a stop at 95 and sells half at 110 and the rest at 120."""
    monkeypatch.setattr(live, "exit_levels", lambda a, df: {
        "position": 1.0, "stop": 95.0, "take_profits": [(110.0, 0.5), (120.0, 0.5)]})
    d = Desk(tmp_path, algos)
    yield d
    d.m.shutdown()


# -- #259 1: no entry before the candle after the exit has closed ---------------------------------------------------------
def test_a_restart_after_a_stop_does_not_buy_again(desk):
    desk.open()
    assert [ev.action for ev in desk.prices(At(94.0))] == ["sell"]
    for _ in range(3):
        ev, = desk.restart()
        assert ev.action == "hold" and "another candle has to close first" in ev.note
        assert desk.prices(At(96.0, low=94.0)) == []
    assert desk.sides == ["buy", "sell"]


def test_without_a_restart_neither(desk):
    desk.open()
    desk.prices(At(94.0))
    assert desk.step().action == "hold" and desk.sides == ["buy", "sell"]


def test_a_restart_does_not_repeat_a_take_profit(desk):
    desk.open()
    desk.prices(At(100.0))
    assert [ev.amount for ev in desk.prices(At(111.0))] == [0.5]
    desk.restart()
    assert desk.prices(At(109.0), At(109.0, high=111.0), At(112.0)) == [] and desk.bot().holding == 0.5
    assert [ev.amount for ev in desk.prices(At(121.0))] == [0.5], "the next one still counts"
    ev, = desk.restart()
    assert ev.action == "hold" and desk.sides == ["buy", "sell", "sell"]


@pytest.mark.parametrize("inside", [True, False])
def test_a_restart_after_a_halt_sale_does_not_buy_again(desk, inside):
    desk.open(max_drawdown=3, close_on_halt=True)
    if inside:
        assert [ev.action for ev in desk.prices(At(96.5))] == ["sell"]
    else:
        desk.broker.price = 96.5
        assert desk.step().action == "sell"
    ev, = desk.restart()  # the drawdown counts anew, the candle doesn't
    assert ev.action == "hold" and desk.sides == ["buy", "sell"]


def test_a_shared_halt_neither(desk):
    desk.open("a", "b", limits=AccountLimits(max_daily_loss=3, close_on_halt=True))
    desk.broker.price = 96.5
    assert desk.step("a").action == "sell"
    assert desk.bot("a").exit_candle > 0


def test_a_sale_of_unknown_outcome_is_remembered_too(desk):
    desk.open()
    desk.broker.fails = ccxt.RequestTimeout("no answer")
    desk.prices(At(94.0))
    assert desk.bot().pending
    desk.m.shutdown()
    desk.m.checked("a", 0.0)
    ev, = desk.restart()
    assert ev.action == "hold" and desk.sides == ["buy", "sell"]


def test_a_refused_stop_does_not_count_as_an_exit(desk, monkeypatch):
    desk.open()
    monkeypatch.setattr(desk.broker, "reduce_order", lambda *a: (_ for _ in ()).throw(ccxt.InvalidOrder("no")))
    desk.prices(At(94.0))
    assert desk.bot().holding == 1.0 and desk.bot().exit_candle == 0.0


def test_the_strategys_own_exit_blocks_nothing(desk):
    desk.open()
    assert desk.step(target=0.0).action == "sell" and desk.step().action == "buy"


def test_a_state_file_of_an_older_version_still_works(desk):
    desk.open()
    desk.m.shutdown()
    path = desk.folder / "a.json"
    state = json.loads(path.read_text())
    for key in ("entered", "exit_candle", "taken"):
        del state[key]
    path.write_text(json.dumps(state))
    desk.restart()
    assert [ev.action for ev in desk.prices(At(96.0, low=94.0))] == ["sell"], "as before"


@pytest.mark.parametrize("stop, want", [(3, [1, 1, 1, 0, 1, 1]), (4, [1, 1, 1, 1, 0, 1])])  # on a Friday, on a Monday
@pytest.mark.parametrize("zone", ["UTC", "America/New_York"])
def test_live_enters_again_when_the_backtest_does(zone, stop, want, monkeypatch):
    """Flat at the close of the candle with the stop, in again at the close of the next one."""
    monkeypatch.setattr(live, "too_old", lambda *a: False)  # candles of last summer
    days = pd.DatetimeIndex([pd.Timestamp(d, tz=zone) for d in
                             ("2026-07-07", "2026-07-08", "2026-07-09", "2026-07-10", "2026-07-13", "2026-07-14")])
    df = pd.DataFrame(dict.fromkeys(("open", "high", "low", "close"), 100.0), index=days.tz_convert("UTC"))
    df.iloc[stop, df.columns.get_loc("low")] = 94.0
    combo = check("close > 0", "stop_pct(5)", "intrabar")
    assert backtest(df, combo, fee=0.0).positions.tolist() == want
    always = Scripted()
    always.next = 1.0
    for algorithm in (combo, always):  # also where the strategy itself never notices the exit
        bot = TradingBot(FakeBroker(), algorithm, "ETH/USDT" if zone == "UTC" else "AAPL", "1d", stream=object())
        got = []
        for i in range(len(df)):
            bot.closed_candles = lambda: df.iloc[:i + 1]
            if i == stop:
                bot.levels, bot.entered = {"stop": 95.0, "take_profits": []}, 0.0
                tick = At(96.0, low=94.0)
                tick.candle = (df.index[i], 100.0, 100.0, 94.0, 96.0, 1.0)
                tick.price = 94.0
                assert bot._on_tick(tick).action == "sell"
            bot.step()
            got.append(float(bot.holding > 0))
        assert got == want


# -- #258 6: only what happened after the entry --------------------------------------------------------------------------
def test_prices_from_before_the_entry_neither_stop_nor_halt(desk):
    desk.open(max_drawdown=5, close_on_halt=True)
    assert desk.prices(At(90.0, ago=60), At(100.0)) == [] and desk.sides == ["buy"]
    assert desk.bot().guard.halted is None
    assert [ev.action for ev in desk.prices(At(94.0))] == ["sell"], "a later one does"


def test_an_old_low_does_not_hide_a_new_one(desk):
    desk.open()
    ev, = desk.prices(At(90.0, ago=60), At(94.0), At(96.0))
    assert ev.action == "sell" and ev.price == 94.0


@pytest.mark.parametrize("old", [{"low": 94.0}, {"high": 125.0}])
def test_the_extremes_of_the_entry_candle_count_when_they_are_new(desk, old):
    desk.open()
    assert desk.prices(At(100.0, **old)) == [] and desk.prices(At(101.0, **old)) == []
    assert [ev.action for ev in desk.prices(At(100.0, **{k: v * (0.99 if k == "low" else 1.01) for k, v in old.items()}))] \
        == ["sell"]


def test_a_queued_price_says_how_low_the_candle_was_before_the_entry(desk):
    desk.open()
    ev, = desk.prices(At(97.0, low=96.0, ago=60), At(97.0, low=94.0))
    assert ev.action == "sell" and "stop 95" in ev.note


def test_every_price_from_before_the_entry_says_so(desk):
    desk.open()
    assert desk.prices(At(99.0, low=98.0, ago=60), At(99.0, low=94.0, ago=50), At(99.0, low=94.0)) == []


def test_after_a_restart_the_low_from_before_the_entry_still_does_not_count(desk):
    desk.open()
    desk.restart()
    assert desk.prices(At(100.0, low=94.0)) == [] and desk.sides == ["buy"]


def test_the_candle_after_the_entry_counts_whole(desk):
    desk.open()
    desk.bot().entered -= 86_400
    assert [ev.action for ev in desk.prices(At(100.0, low=94.0))] == ["sell"]


def test_a_clock_set_back_after_the_entry_does_not_switch_the_stop_off(desk):
    desk.open()
    desk.bot().entered += 7_200  # bought at what the clock said before it was set back two hours
    assert [ev.action for ev in desk.prices(At(94.0))] == ["sell"]


def test_a_stop_hit_while_the_bot_was_down_still_sells_in_the_entry_candle(desk):
    desk.open()
    assert desk.prices(At(100.0, low=99.0)) == []
    desk.restart()  # meanwhile the price fell to 94 and came back
    assert [ev.action for ev in desk.prices(At(97.0, low=94.0))] == ["sell"] and desk.sides == ["buy", "sell"]


# -- #258 3 / #259 8: a sale on a contract never opens a short ----------------------------------------------------------
class Futures:
    """One contract is one coin. ``vanish``: so much of the position is closed right after the
    next look at it, or after ``steady`` more."""

    has = {"fetchPositions": True}
    vanish, steady = 0.0, 0

    def __init__(self):
        self.position, self.sent, self.looks = 0.0, [], 0

    def load_markets(self):
        pass

    def market(self, symbol):
        return {"symbol": symbol, "contract": True, "linear": True, "settle": "USDT", "quote": "USDT", "base": "BTC",
                "contractSize": 1.0}

    def amount_to_precision(self, symbol, amount):
        return str(amount)

    def fetch_positions(self, symbols):
        seen, self.looks = self.position, self.looks + 1
        if self.steady:
            self.steady -= 1
        else:
            self.position = max(seen - self.vanish, 0.0)
        return [{"symbol": symbols[0], "contracts": seen, "side": "long", "contractSize": 1.0}]

    def create_order(self, symbol, type, side, amount, price, params=None):
        self.sent.append((side, amount, (params or {}).get("reduceOnly", False)))
        if (params or {}).get("reduceOnly"):
            if self.position <= 0:
                raise ccxt.InvalidOrder('binance {"code":-2022,"msg":"ReduceOnly Order is rejected."}')
            amount = min(amount, self.position)
        self.position += amount if side == "buy" else -amount
        return {"id": 1, "status": "closed", "amount": amount, "filled": amount, "average": 100.0}


@pytest.fixture
def futures(monkeypatch):
    told, exchange, algo = [], Futures(), Scripted()
    monkeypatch.setattr("tradebot.notify.notify", lambda *a, **k: told.append(a))
    broker = BinanceBroker(exchange=exchange)
    broker.get_klines = FakeBroker().get_klines
    bot = TradingBot(broker, algo, "BTC/USDT:USDT", "1d", 100.0, dry_run=False, poll_seconds=0)
    algo.next = 1.0
    bot.step()
    bot.told = told
    return bot, exchange, algo


def test_a_contract_is_sold_reduce_only(futures):
    bot, exchange, algo = futures
    algo.next = 0.0
    assert bot.step().action == "sell" and exchange.sent == [("buy", 1.0, False), ("sell", 1.0, True)]


@pytest.mark.parametrize("inside", [True, False])
def test_a_position_that_went_away_before_the_sale_opens_no_short(futures, inside):
    bot, exchange, algo = futures
    exchange.vanish, algo.next, now = 1.0, 0.0, [0.0]
    exchange.steady = 0 if inside else 1  # a step compares the position first (#511)
    bot.clock, bot.levels = lambda: now[0], {"stop": 95.0, "take_profits": []}
    ev = bot.on_price(90.0) if inside else bot.step()
    assert exchange.position == 0 and ev.action == "hold" and "no long position" in ev.note and not bot.pending
    for second in range(3600):
        now[0] = float(second)
        bot.on_price(90.0)
    bot.step()
    assert len(exchange.sent) == 2, "the refused sale is not sent again"
    assert exchange.looks < 75, "and looked up once a minute at most"
    (kind, title, text), = bot.told
    assert (kind, title) == ("error", "Not sold: BTC/USDT:USDT") and "`checked` command" in text


def test_a_position_that_shrank_is_sold_as_far_as_it_goes(futures):
    bot, exchange, algo = futures
    exchange.vanish, exchange.steady, algo.next = 0.4, 1, 0.0
    ev = bot.step()
    assert ev.action == "sell" and ev.amount == pytest.approx(0.6) and exchange.position == 0


def test_a_sale_refused_for_another_reason_still_fails(futures, monkeypatch):
    bot, exchange, algo = futures
    monkeypatch.setattr(exchange, "create_order", lambda *a: (_ for _ in ()).throw(ccxt.InvalidOrder("too small")))
    algo.next = 0.0
    with pytest.raises(ccxt.InvalidOrder):
        bot.step()
    assert bot.holding == 1.0


# -- #259 7: what is left after a part was sold still has its profit ------------------------------------------------------
@pytest.mark.parametrize("inside", [True, False])
def test_a_take_profit_is_no_drawdown(desk, inside):
    desk.open(max_drawdown=8, close_on_halt=True)
    desk.broker.price = 120.0
    desk.bot().levels["take_profits"] = [(118.0, 0.5)]
    sold = desk.prices(At(120.0))[0] if inside else (desk.step(), desk.step(target=0.5))[1]
    assert sold.action == "sell" and desk.bot().guard.halted is None and desk.bot().holding == 0.5
    assert desk.prices(At(109.0)) == []


# -- #259 5: the bad price of another bot ---------------------------------------------------------------------------------
@pytest.mark.parametrize("close", [True, False])
def test_a_bad_price_of_another_bot_neither_sells_nor_blocks_an_exit(desk, close):
    desk.broker.price = {"A/USDT": 100.0, "B/USDT": 100.0}
    desk.open("a", "b", limits=AccountLimits(max_daily_loss=50, close_on_halt=close))
    desk.broker.price["B/USDT"] = float("nan")
    desk.step("b")
    assert desk.step("a").action == "hold" and desk.prices(At(99.0)) == [], "no reason of its own"
    assert desk.step("a", 0.0).action == "sell"


def test_its_own_bad_price_sells_nothing(desk):
    desk.open()
    desk.broker.price = float("nan")
    desk.bot().guard = None
    assert desk.step(target=0.0).action == "hold"


# -- lines no test noticed ------------------------------------------------------------------------------------------------
def test_no_take_profit_while_a_halt_waits_to_sell(desk):
    desk.open(max_drawdown=3, close_on_halt=True)
    bot = desk.bot()
    bot.clock, desk.broker.fails = lambda: 0.0, None
    real = desk.broker.reduce_order
    desk.broker.reduce_order = lambda *a: (_ for _ in ()).throw(ccxt.InvalidOrder("no"))
    bot.on_price(96.5)
    desk.broker.reduce_order = real
    assert bot.on_price(111.0) is None and desk.sides == ["buy"]
    bot.clock = lambda: 5.0
    assert bot.on_price(111.0).note.startswith("halted") and bot.holding == 0


def test_a_stop_request_during_a_price_waits_for_its_end(desk):
    desk.open()
    runner, bot, seen = desk.m._runners["a"], desk.bot(), []

    def on_price(*_):
        desk.m.stop("a")
        seen.append((runner.bot is bot, runner.lock is not None, desk.streams["a"].listeners != []))

    bot.on_price = on_price
    desk.prices(At(100.0), At(101.0))
    assert seen == [(True, True, True)], "still in place, and no further price"
    assert runner.bot is None and runner.lock is None and not runner.stopping
    assert json.loads((desk.folder / "a.json").read_text())["state"] == "stopped"


def test_a_bot_stopped_by_the_app_just_before_its_prices_are_read(desk):
    desk.open()
    runner = desk.m._runners["a"]
    runner.bot, bot = None, runner.bot  # as in the middle of `_finish_stop`
    assert desk.m._handle_ticks(runner) == []
    runner.bot = bot


def test_a_sale_refused_again_leaves_no_question_in_the_state(desk):
    desk.open()
    now = [0.0]
    desk.bot().clock = lambda: now[0]
    desk.broker.reduce_order = lambda *a: (_ for _ in ()).throw(ccxt.InvalidOrder("no"))
    desk.prices(At(94.0))
    now[0] = 10.0
    assert desk.prices(At(94.0)) == [], "told already"
    assert json.loads((desk.folder / "a.json").read_text())["pending"] == ""


def test_a_bot_stopped_while_its_stream_opens_gets_none(desk):
    desk.open()
    desk.m.stop("a")
    opened = Stream()
    desk.m._stream_factory = lambda *_: (desk.m.stop("a"), opened)[1]
    desk.m.start("a")
    desk.m.tick()
    assert not desk.m._streams and opened.starts == 0 and opened.listeners == []


def test_a_shared_stream_that_closes_at_that_moment_is_opened_again(desk):
    desk.open("a")
    m, r, real = desk.m, desk.m._runners["a"], desk.m._lock
    m.stop("a")
    m.start("a")
    spec = r.started
    m._streams[("binance", False, spec.symbol, spec.timeframe)] = [Stream(), 1]
    entries = []

    class Lock:
        def __enter__(self):
            entries.append(1)
            if len(entries) == 2:  # the other bot stops between the look and the connection
                m._streams.clear()
            return real.__enter__()

        def __exit__(self, *a):
            return real.__exit__(*a)

    m._lock = Lock()
    m._watch(r)
    m._lock = real
    assert r.bot.stream is None and not r.watched
    desk.streams.clear()
    m.tick()
    assert r.watched and r.bot.stream is desk.streams["a"] and r.bot.stream.runs


def test_one_pass_takes_only_the_prices_that_wait_already():
    class Endless(queue.Queue):
        taken = 0

        def get(self, *a, **k):
            self.taken += 1
            assert self.taken < 50, "never ends"
            self.put(At(1.0))  # the next one is there before this one is done
            return super().get(*a, **k)

    q = Endless()
    for price in (3.0, 1.0, 2.0):
        q.put(At(price))
    _condense(q)
    assert q.taken == 3


def test_a_rest_lost_to_fees_ends_the_pauses(desk):
    desk.open()
    bot = desk.bot()
    bot.fraction = bot.holding = 0.005  # the last slice of 1, and its coins are gone
    desk.broker.held.update(A=0.0, OTHER=1.0)
    bot._retry, bot._told = {"stop": (1e9, 60.0)}, {"some reason"}
    assert "went into fees" in desk.step(target=0.0).note
    assert bot.holding == 0 and not bot._retry and not bot._told


# -- a price from an old candle (#503) -------------------------------------------------------------------------------------
@pytest.mark.parametrize("symbol, days, counts", [("A/USDT", 0, True), ("A/USDT", -9, False), ("AAPL", -4, True),
                                                  ("AAPL", -9, False)])
def test_a_price_from_a_candle_that_is_too_old_is_ignored(symbol, days, counts):
    bot = TradingBot(FakeBroker(), Scripted(), symbol, "1d", stake=100.0, dry_run=True)
    bot.holding, bot.levels = 1.0, {"stop": 95.0, "take_profits": []}
    ev = bot._on_tick(At(94.0, day=days))
    assert (ev is not None and ev.action == "sell") is counts and (bot.holding == 0) is counts


# -- another timeframe after an exit -------------------------------------------------------------------------------------
@pytest.mark.parametrize("timeframe, first, days, entry", [
    ("1d", "2026-07-13", "1D", "2026-07-15"), ("1w", "2026-06-29", "7D", "2026-07-13"), ("1mo", "2026-05-01", "MS", "2026-07-01")])
def test_a_longer_timeframe_enters_at_the_first_close_after_the_exit(timeframe, first, days, entry):
    """Stopped out in the 1h candle of Wednesday 15 July 15:00; ``entry`` is the start of the candle that ends next."""
    algo = Scripted()
    algo.next = 1.0
    bot = TradingBot(FakeBroker(), algo, "ETH/USDT", timeframe)
    bot.exit_candle = pd.Timestamp("2026-07-15 16:00", tz="UTC").timestamp()
    starts = pd.date_range(first, periods=6, freq=days, tz="UTC")
    for i in range(1, 7):
        bot.closed_candles = lambda i=i: pd.DataFrame(dict.fromkeys(("open", "high", "low", "close"), 100.0), index=starts[:i])
        if bot.step().action == "buy":
            break
    assert starts[i - 1] == pd.Timestamp(entry, tz="UTC")


def test_a_us_stock_waits_for_the_next_day_however_the_stream_dates_its_candle(monkeypatch):
    """The day starts at 04:00 UTC in the history, and at 00:00 in a stream that had no candle to begin with."""
    monkeypatch.setattr(live, "too_old", lambda *a: False)  # candles of last summer
    algo = Scripted()
    algo.next = 1.0
    bot = TradingBot(FakeBroker(), algo, "AAPL", "1d", stream=object())
    days = pd.DatetimeIndex([pd.Timestamp(d, tz="America/New_York") for d in
                             ("2026-07-09", "2026-07-10", "2026-07-13", "2026-07-14")]).tz_convert("UTC")
    candles = pd.DataFrame(dict.fromkeys(("open", "high", "low", "close"), 100.0), index=days)
    bot.closed_candles = lambda: candles[:2]
    assert bot.step().action == "buy"
    bot.entered, bot.levels = 0.0, {"stop": 95.0, "take_profits": []}
    tick = At(94.0)
    tick.candle = (pd.Timestamp("2026-07-13", tz="UTC"), *tick.candle[1:])
    assert bot._on_tick(tick).action == "sell"
    bot.closed_candles = lambda: candles[:3]
    assert bot.step().action == "hold", "Monday's close: the day of the stop"
    bot.closed_candles = lambda: candles
    assert bot.step().action == "buy"


# -- what a bot remembers of an exit inside the candle ----------------------------------------------------------------------
def profits(desk, name="a"):
    return [level for level, _ in desk.bot(name).levels["take_profits"]]


def test_the_take_profits_of_a_changed_strategy_are_all_there_after_a_restart(desk, monkeypatch):
    desk.open()
    desk.prices(At(111.0))
    monkeypatch.setattr(live, "exit_levels", lambda a, df: {"position": 1.0, "stop": 95.0, "take_profits": [(115.0, 0.5)]})
    desk.restart()
    assert profits(desk) == [115.0]


def test_a_level_that_moved_a_little_was_still_sold(desk, monkeypatch):
    desk.open()
    desk.prices(At(111.0))
    monkeypatch.setattr(live, "exit_levels", lambda a, df: {
        "position": 1.0, "stop": 95.0, "take_profits": [(110.02, 0.5), (120.02, 0.5)]})
    desk.restart()
    assert profits(desk) == [120.02]


@pytest.fixture
def thirds(monkeypatch):
    monkeypatch.setattr(live, "exit_levels", lambda a, df: {
        "position": 1.0, "stop": 95.0, "take_profits": [(110.0, 0.25), (120.0, 0.25), (130.0, 0.5)]})


def test_two_take_profits_sold_one_by_one_are_both_remembered(desk, thirds):
    desk.open()
    desk.prices(At(111.0))
    desk.prices(At(121.0))
    desk.restart()
    assert profits(desk) == [130.0] and desk.bot().holding == pytest.approx(0.5)


def test_what_was_sold_in_the_candle_before_does_not_count_in_a_new_one(desk, thirds):
    desk.open()
    desk.prices(At(111.0))
    desk.prices(At(121.0, day=1))
    assert desk.bot().taken == [120.0]


def test_after_the_close_the_take_profits_count_anew(desk, thirds):
    desk.open()
    desk.prices(At(111.0))
    desk.bot().exit_candle -= 86400  # a day later
    desk.step()
    assert profits(desk) == [110.0, 120.0, 130.0]


def test_a_state_with_a_count_of_take_profits_loads(desk):
    desk.open()
    desk.m.shutdown()
    path = desk.folder / "a.json"
    path.write_text(json.dumps({**json.loads(path.read_text()), "taken": 1}))
    desk.restart()
    assert desk.bot().taken == []


def test_the_time_of_the_entry_is_saved_before_the_order_and_set_when_it_has_filled(desk):
    """Saved before: after a crash the prices from before it still don't count. Afterwards: the wait for the fill neither."""
    import time

    began, seen, send = time.time(), [], Account.place_order

    def place(*a):
        seen.append(json.loads((desk.folder / "a.json").read_text())["entered"])
        time.sleep(0.02)
        seen.append(time.time())
        return send(desk.broker, *a)

    desk.broker.place_order = place
    desk.open()
    assert began <= seen[0] < seen[1] <= desk.bot().entered


def test_the_low_from_before_an_older_entry_does_not_count_for_a_new_one(desk):
    desk.open()
    desk.prices(At(100.0, low=90.0))  # the candle had been at 90 before the bot bought
    desk.step(target=0.0)
    assert desk.step(target=1.0).action == "buy"
    assert desk.prices(At(100.0, low=99.0)) == []
    assert [ev.action for ev in desk.prices(At(97.0, low=94.0))] == ["sell"]


@pytest.mark.parametrize("step", [False, True], ids=["late price", "late source"])
def test_an_exit_counts_for_the_newest_candle_heard_of(desk, step):
    """A price, or the source's candles, may still be from the day before when the next day has begun."""
    desk.open()
    desk.prices(At(100.0, day=1))
    if step:
        desk.step()
        assert desk.bot().on_price(94.0).action == "sell"
    else:
        assert [ev.action for ev in desk.prices(At(94.0))] == ["sell"]
    assert desk.bot().exit_candle == (pd.Timestamp.now(tz="UTC").floor("1D") + pd.Timedelta(days=2)).timestamp()


def test_a_refused_sale_of_coins_is_no_closed_position(desk):
    """Coins that are gone from the free balance are locked in an order, not liquidated."""
    desk.open()

    def refuse(*a):
        desk.broker.locked = 1.0
        raise ccxt.InsufficientFunds("no")

    desk.broker.reduce_order = refuse
    ev, = desk.prices(At(94.0))
    assert ev.action == "hold" and "InsufficientFunds" in ev.note and "no long position" not in ev.note


def test_a_position_that_cannot_be_looked_up_after_a_refusal_is_not_gone():
    bot = TradingBot(FakeBroker(), Scripted(), "BTC/USDT:USDT", "1d", stake=100.0, dry_run=False)
    looks = iter([1.0])
    bot.broker.simulated, bot.broker.leg_position = False, lambda symbol: next(looks)  # the second look fails
    bot.broker.reduce_order = lambda *a: (_ for _ in ()).throw(ccxt.InvalidOrder("no"))
    bot.holding, bot.levels = 1.0, {"stop": 95.0, "take_profits": []}
    ev = bot.on_price(94.0)
    assert ev.action == "hold" and "InvalidOrder" in ev.note and bot.holding == 1.0
