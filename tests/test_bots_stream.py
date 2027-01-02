# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The bots of a set watch the prices between the closes (#475). Offline, with fake brokers and streams."""

import threading
import time

import pytest
from typer.testing import CliRunner

from tradebot.algorithms.combo import check
from tradebot.cli import main
from tradebot.data.stream import MarketStream
from tradebot.live import manager as mgr
from tradebot.live.manager import AccountLimits, BotManager, BotSet, BotSpec, save_bots

from .test_bot_manager import FakeBroker, algos, config_dir  # noqa: F401 (fixtures)
from .test_bot_run_state import Tick


class Stream:
    """``holds``: an Event its ``stop`` waits for."""

    holds = None

    def __init__(self):
        self.listeners, self.runs, self.starts, self.stopped_in = [], False, 0, None

    def on_tick(self, fn):
        self.listeners.append(fn)

    def off_tick(self, fn):
        self.listeners.remove(fn)

    def on_state(self, fn):
        fn("streaming", "")

    def start(self):
        self.runs, self.starts = True, self.starts + 1

    def stop(self):
        if self.holds:
            self.holds.wait(5)
        self.runs, self.stopped_in = False, threading.current_thread()

    def send(self, *prices):
        for p in prices:
            for fn in list(self.listeners):
                fn(Tick(p))


@pytest.fixture
def desk(tmp_path):
    """``desk(*specs)``: a started manager whose streams are in ``m.opened`` as (symbol, timeframe, stream)."""
    made = []

    def make(*specs, limits=None, factory=None, start=True):
        opened, broker = [], FakeBroker()

        def stream(spec, _broker):
            opened.append((spec.symbol, spec.timeframe, Stream()))
            return opened[-1][2]

        m = BotManager(BotSet(list(specs), limits or AccountLimits()), broker_factory=lambda *_: broker,
                       state_path=tmp_path / "state", stream_factory=factory or stream)
        m.opened, m.fake = opened, broker
        made.append(m)
        if start:
            assert m.start_all() == {}
            m.tick()
        return m

    yield make
    for m in made:
        m.shutdown()


def spec(name="a", symbol="ETH/USDT", mode="dry", **kw):
    return BotSpec(name, symbol, "x", timeframe=kw.pop("timeframe", "1d"), mode=mode, **kw)


def test_an_intrabar_stop_sells_inside_the_candle(desk, monkeypatch):
    monkeypatch.setattr(BotSpec, "build_algorithm", lambda s: check("close > 0", "stop_pct(5)", "intrabar"))
    m = desk(spec())
    assert m.snapshot()[0].position == 1.0
    m.opened[0][2].send(97.0, 94.0, 96.0)
    (name, ev), = m.tick()
    assert (name, ev.action) == ("a", "sell") and "stop 95 reached inside the candle" in ev.note


def test_a_loss_limit_with_close_on_halt_sells_inside_the_candle(desk, algos):  # noqa: F811
    m = desk(spec(risk={"max_daily_loss": 5, "close_on_halt": True}), start=False)
    buy(m, algos, "a")
    m.opened[0][2].send(94.0)
    assert [ev.action for _, ev in m.tick()] == ["sell"]


def buy(m, algos, *names):  # noqa: F811
    from .test_services import Scripted

    for name in names:
        algos[name] = Scripted()
        algos[name].next = 1.0
    assert m.start_all() == {}
    assert [ev.action for _, ev in m.tick()] == ["buy"] * len(names)


@pytest.mark.parametrize("close", [True, False])
def test_the_shared_loss_limit_counts_the_prices_in_between(desk, algos, close):  # noqa: F811
    m = desk(spec("a"), spec("b", "BTC/USDT"), limits=AccountLimits(max_daily_loss=12, close_on_halt=close), start=False)
    buy(m, algos, "a", "b")
    eth, btc = m.opened[0][2], m.opened[1][2]
    eth.send(93.0)
    assert m.tick() == [] and m.guards["dry"].halted is None, "7 lost, each bot's own loss is below the limit"
    btc.send(93.0)
    eth.send(93.0)
    m.tick()
    eth.send(93.0)
    m.tick()
    assert "all dry-run bots lost 14" in m.guards["dry"].halted
    assert [r.position for r in m.snapshot()] == ([0, 0] if close else [1, 1])


def test_bots_on_the_same_candles_share_a_stream(desk, algos, monkeypatch):  # noqa: F811
    monkeypatch.setattr("tradebot.live.bot.check_candles", lambda *a: None)  # the weekly ones are daily
    m = desk(spec("a"), spec("b"), spec("c", timeframe="1w"), spec("d", "BTC/USDT"), start=False)
    buy(m, algos, "a", "b", "c", "d")
    assert [o[:2] for o in m.opened] == [("ETH/USDT", "1d"), ("ETH/USDT", "1w"), ("BTC/USDT", "1d")]
    shared = m.opened[0][2]
    assert shared.starts == 1 and len(shared.listeners) == 2
    for name in "ab":
        m._runners[name].bot.levels = {"stop": 95.0, "take_profits": []}
    m.stop("a")
    shared.send(94.0)
    assert shared.runs and [name for name, _ in m.tick()] == ["b"], "the other one goes on"
    m.stop("b")
    m.shutdown()
    assert not any(s.runs or s.listeners for *_, s in m.opened)


def test_a_bot_that_starts_again_gets_a_new_stream(desk, algos):  # noqa: F811
    m = desk(spec())
    m.stop("a")
    m.start("a")
    m.tick()
    assert len(m.opened) == 2 and m.opened[1][2].runs and m._runners["a"].bot.stream is m.opened[1][2]


def broken(*_):
    raise OSError("no websocket")


class NoStart(Stream):
    def start(self):
        raise RuntimeError("can't start new thread")


@pytest.mark.parametrize("factory", [broken, lambda *_: None, lambda *_: NoStart()])
def test_a_bot_without_a_stream_runs_on(desk, algos, factory):  # noqa: F811
    m = desk(spec(), factory=factory, start=False)
    buy(m, algos, "a")
    assert m.is_running("a") and m._runners["a"].bot.stream is None and not m._streams
    assert m.tick() == []


def test_a_real_stream_that_only_polls_or_fails_keeps_the_bot_going(desk, algos):  # noqa: F811
    polls = []

    def poll():
        polls.append(1)
        if len(polls) % 2:
            raise ConnectionError("down")
        return FakeBroker(90.0).get_klines("ETH/USDT", "1d", 3)

    m = desk(spec(), factory=lambda s, b: MarketStream(s.symbol, s.timeframe, None, poll, poll_interval=0.01), start=False)
    buy(m, algos, "a")
    m._runners["a"].bot.levels = {"stop": 95.0, "take_profits": []}
    deadline, sold = time.monotonic() + 5, []
    while not sold and time.monotonic() < deadline:
        sold = m.tick()
        time.sleep(0.01)
    assert [ev.action for _, ev in sold] == ["sell"]
    m.shutdown()
    assert not [t for t in threading.enumerate() if t.name.startswith(("stream ETH", "close stream ETH"))]


# -- the app starts and stops bots in its GUI thread ------------------------------------------------------------------
def test_starting_and_stopping_never_wait_for_a_stream(desk, algos):  # noqa: F811
    opening, gate, stream = threading.Event(), threading.Event(), Stream()
    stream.holds = gate

    def slow(*_):
        opening.set()
        gate.wait(5)
        return stream

    m = desk(spec(), factory=slow, start=False)
    begun = time.monotonic()
    m.start("a")
    m.start_loop()
    assert opening.wait(5)
    m.snapshot()
    m.stop("a")  # while it is opened
    m.start("a")
    assert time.monotonic() - begun < 2
    gate.set()
    while not stream.runs and time.monotonic() - begun < 5:
        time.sleep(0.01)
    gate.clear()
    begun = time.monotonic()
    m.stop("a")
    assert time.monotonic() - begun < 2 and stream.runs, "closing goes on in the background"
    gate.set()
    m.shutdown()
    assert not stream.runs and stream.stopped_in is not threading.current_thread()


def test_the_bots_page_streams(monkeypatch, tmp_path):
    pytest.importorskip("PyQt6")
    monkeypatch.setenv("QT_QPA_PLATFORM", "offscreen")
    from PyQt6.QtWidgets import QApplication

    from tradebot.gui.bots import BotsView
    from tradebot.gui.theme import ThemeManager

    app = QApplication.instance() or QApplication([])
    view = BotsView(ThemeManager(user_dir=tmp_path / "themes"), path=tmp_path / "bots.toml", interval=60_000)
    try:
        assert view.manager._stream_factory is mgr.price_stream and not view.manager.allow_live
    finally:
        view.shutdown()
        view.deleteLater()
        app.processEvents()


# -- `bots run` -------------------------------------------------------------------------------------------------------
@pytest.mark.parametrize("options, streams", [((), 1), (("--no-stream",), 0), (("--once",), 0)])
def test_bots_run_streams_unless_told_not_to(monkeypatch, algos, options, streams):  # noqa: F811
    opened, broker, run = [], FakeBroker(), BotManager.run
    save_bots(BotSet([spec("a"), spec("b")]))
    monkeypatch.setattr(mgr, "_default_broker", lambda *a: broker)

    def open_stream(symbol, tf, broker, regular_hours):
        assert regular_hours is True, "no prices of shares from before and after the trading hours"
        opened.append(Stream())
        return opened[-1]

    monkeypatch.setattr("tradebot.data.stream.open_stream", open_stream)
    monkeypatch.setattr(BotManager, "run", lambda self, max_ticks=None, **kw: run(self, max_ticks=1))
    res = CliRunner().invoke(main.app, ["bots", "run", "--no-journal", *options])
    assert res.exit_code == 0, res.output
    assert len(opened) == streams and not any(s.runs for s in opened)
    assert ("price stream ETH/USDT 1d: streaming" in res.output) == bool(streams)


# -- showing an event fails (#501) -------------------------------------------------------------------------------------------
def gone(*event):
    raise BrokenPipeError("the terminal is gone")


def test_an_error_while_showing_an_event_stops_no_bot(desk, algos, caplog):  # noqa: F811
    m = desk(spec("a", risk={"max_daily_loss": 5, "close_on_halt": True}), spec("b", "BTC/USDT"), start=False)
    m.on_event = gone
    buy(m, algos, "a", "b")
    m.opened[0][2].send(94.0)
    assert [(name, ev.action) for name, ev in m.tick()] == [("a", "sell")]
    assert m.running() == ["a", "b"] and "an event of bot a couldn't be shown" in caplog.text


def test_an_error_while_showing_the_event_of_a_bot_on_its_own(caplog):
    from tradebot.live import TradingBot

    bot = TradingBot(FakeBroker(), check("close > 0", None, "intrabar"), "ETH/USDT", "1d", stake=100.0, dry_run=True,
                     on_event=gone)
    assert bot.step().action == "buy" and bot.holding == 1.0 and "couldn't be shown" in caplog.text
