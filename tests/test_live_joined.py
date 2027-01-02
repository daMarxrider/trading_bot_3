# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Live trading where separate fixes meet: shared limits with price streams (#472, #475), pairs of stocks (#483), and
error texts in the shared limits' messages (#477, #492). Offline, with fake brokers and streams."""

from types import SimpleNamespace

import pandas as pd
import pytest

from tradebot.algorithms.combo import check
from tradebot.live import pairs as pairs_mod
from tradebot.live.manager import AccountLimits, BotSet, BotSpec
from tradebot.live.pairs import PairBot

from .conftest import make_ohlc
from .test_bot_manager import config_dir  # noqa: F401 (fixture)
from .test_bots_stream import desk, spec  # noqa: F401 (fixture)


def test_a_stop_sells_inside_the_candle_while_the_set_is_mixed(desk, config_dir, monkeypatch):  # noqa: F811
    monkeypatch.setattr(BotSpec, "build_algorithm", lambda s: check("close > 0", "stop_pct(5)", "intrabar"))
    specs = [spec("a"), spec("b", "ETH/BTC")]
    m = desk(*specs)
    assert [r.position for r in m.snapshot()] == [1, 1]
    m.reload(BotSet(specs, AccountLimits(max_daily_loss=3, close_on_halt=True)))
    m.opened[0][2].send(96.0)
    assert m.tick() == [] and m.guards["dry"].halted is None, "the sum of two currencies halts and sells nothing"
    m.opened[0][2].send(94.0)
    (name, ev), = m.tick()
    assert (name, ev.action) == ("a", "sell") and "stop 95" in ev.note
    m._runners["a"].next_due = 0
    (name, ev), = m.tick()
    assert ev.action == "hold" and "another candle has to close" in ev.note, "and it doesn't buy again"
    m._runners["a"].bot.exit_candle = 0.0  # as if that candle had closed
    m._runners["a"].next_due = 0
    (name, ev), = m.tick()
    assert ev.action == "hold" and "different currencies" in ev.note, "nor later, while the set is mixed"


@pytest.mark.parametrize("legs, newest", [(("AAPL", "MSFT"), -1), (("SOL/USDT", "ETH/USDT"), -2)])
def test_a_pair_of_us_stocks_uses_the_day_that_has_just_closed(monkeypatch, legs, newest):
    """Tuesday 00:00:02 UTC in January: New York closed Monday three hours ago, and its candle started at 05:00 UTC.
    With coins stamped the same way, only the full 24 hours count."""
    stamps = pd.DatetimeIndex([d for d in pd.date_range("2026-08-03 05:00", "2027-01-04 05:00", tz="UTC") if d.weekday() < 5])
    frame = make_ohlc(len(stamps)).set_axis(stamps)
    monkeypatch.setattr(pd.Timestamp, "now", classmethod(lambda cls, tz=None: pd.Timestamp("2027-01-05 00:00:02", tz="UTC")))
    monkeypatch.setattr(pairs_mod, "check_candles", lambda *a: None)
    broker = SimpleNamespace(data=SimpleNamespace(pair_legs=lambda *a, **k: (frame, frame)))
    ca, _ = PairBot(broker, legs, "1d").closed_closes()
    assert ca.index[-1] == stamps[newest]


def test_an_error_of_the_exchange_is_not_quoted_when_a_result_cannot_be_converted(desk, config_dir):  # noqa: F811
    m = desk(spec("a"), limits=AccountLimits(max_daily_loss=50), start=False)
    m.fake.contract_size = lambda s: (_ for _ in ()).throw(RuntimeError("GET https://api.example.com/x?signature=abc"))
    day = pd.Timestamp.now(tz="UTC").date().isoformat()
    m._contracts["old"] = {"name": "old", "mode": "dry", "symbol": "ETH/USDT:USDT", "broker": "binance", "day": day, "day_pnl": -5.0}
    m._convert_results("dry")
    why = m._blocked("dry")
    assert "RuntimeError" in why and "signature" not in why and "://" not in why
