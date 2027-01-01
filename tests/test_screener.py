# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Long screens (#448): progress, stopping, market values in one request. Offline."""

import threading
import time

import pytest

from tradebot import fundamentals as fund
from tradebot import screener
from tradebot.screener import run_screen

from .conftest import make_ohlc

FRAME = make_ohlc(60)


def test_progress_and_what_had_no_data():
    def fetch(symbol):
        if symbol == "GONE":
            raise ValueError("no data")
        return FRAME

    steps, skipped = [], []
    table = run_screen(["A", "GONE", "B"], fetch, market_cap=lambda s: None, progress=lambda *a: steps.append(a), skipped=skipped)
    assert list(table.symbol) == ["A", "B"]
    assert steps == [(1, 3), (2, 3), (3, 3)]
    assert skipped == ["GONE"]


def test_stop_keeps_the_rows_found_and_does_not_wait_for_a_slow_download():
    stop, release, asked = threading.Event(), threading.Event(), []

    def fetch(symbol):
        asked.append(symbol)
        if symbol == "SLOW":
            release.wait(20)
        return FRAME

    symbols = ["A", "SLOW", *(f"S{i}" for i in range(50))]
    began = time.monotonic()
    table = run_screen(symbols, fetch, ["close > 0"], market_cap=lambda s: None, workers=2,
                       progress=lambda done, total: done >= 3 and stop.set(), cancel=stop.is_set)
    took = time.monotonic() - began
    release.set()
    assert len(table) == 3 and table.symbol[0] == "A" and "SLOW" not in set(table.symbol)
    assert took < 10
    assert len(asked) < len(symbols)


def test_stopped_before_the_first_row_gives_an_empty_table():
    table = run_screen(["A", "B"], lambda s: FRAME, ["rsi < 200"], market_cap=lambda s: None, cancel=lambda: True)
    assert table.empty and "rsi" in table


def test_fundamentals_are_only_asked_for_what_can_still_match():
    asked = []

    def load(symbol):
        asked.append(symbol)
        return fund.Snapshot(symbol, fund.Fundamentals(pe=9.0))

    data = {"UP": FRAME.assign(close=range(1, 61)), "DOWN": FRAME.assign(close=range(60, 0, -1))}
    kwargs = dict(market_cap=lambda s: None, fundamentals=load, workers=1)
    assert list(run_screen(list(data), data.__getitem__, ["close > sma50", "pe < 10"], **kwargs).symbol) == ["UP"]
    assert asked == ["UP"]
    # a filter over the whole table needs every row
    run_screen(list(data), data.__getitem__, ["close > sma50", "pe <= pe.mean()"], **kwargs)
    assert asked == ["UP", "UP", "DOWN"]


def test_market_values_come_in_batches(monkeypatch):
    batches = []

    def ask(symbols):
        batches.append(len(symbols))
        return [{"symbol": s, "marketCap": 5} for s in symbols if s != "S7"] + [{"symbol": "S7"}]

    monkeypatch.setattr(screener, "_ask_caps", ask)
    caps, complete = screener.market_caps([*(f"S{i}" for i in range(300)), "BTC/USDT", "^GSPC"])
    assert batches == [250, 50] and complete
    assert len(caps) == 299 and caps["S0"] == 5 and "S7" not in caps


@pytest.mark.parametrize("failures, complete", [(1, True), (2, False)])
def test_a_failed_request_for_market_values_is_repeated_once(monkeypatch, failures, complete):
    calls = []

    def ask(symbols):
        calls.append(symbols)
        if len(calls) <= failures:
            raise OSError("timeout")
        return [{"symbol": "KO", "marketCap": 1}]

    monkeypatch.setattr(screener, "_ask_caps", ask)
    assert screener.market_caps(["KO"]) == ({"KO": 1.0} if complete else {}, complete)
    assert len(calls) == 2
