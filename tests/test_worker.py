# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Calculations in a process of their own (#352)."""

import multiprocessing
import os
import pickle
import time

import pytest

from tradebot.evolve.primitives import PrimitiveSet
from tradebot.worker import Stopped, in_process


# what the child process runs: it imports this module, so these are plain functions
def add(a, b, progress):
    progress(1, 0.5, object())
    progress(2, "half", None)
    return a + b, os.getpid()


def broken(kind):
    raise {"value": ValueError, "key": KeyError}[kind]("no candles")


def vanish():
    os._exit(3)


def endless(progress):
    progress(1)
    while True:
        time.sleep(0.01)


def lambda_result():
    return lambda: 1


def patient(stop, progress):
    progress(1)
    while not stop():
        time.sleep(0.01)
    return "the best so far"


def params_of(algo):
    return type(algo).name, algo.values, os.getpid()


def no_children():
    return not [p for p in multiprocessing.active_children() if p.name == "tradebot-worker"]


def test_the_result_and_what_the_callback_was_told():
    told = []
    total, pid = in_process(add, 2, b=3, calls={"progress": lambda *a: told.append(a)})
    assert total == 5 and pid != os.getpid() and told == [(1, 0.5, None), (2, "half", None)] and no_children()


def test_errors_arrive_with_their_text():
    with pytest.raises(ValueError, match="^no candles$"):
        in_process(broken, "value")
    with pytest.raises(RuntimeError, match="KeyError: 'no candles'"):
        in_process(broken, "key")


def test_a_result_that_cant_travel_is_an_error_and_no_endless_wait():
    with pytest.raises(RuntimeError, match="lambda"):
        in_process(lambda_result)


def test_a_process_that_dies_is_reported():
    with pytest.raises(RuntimeError, match="exit code 3"):
        in_process(vanish)


def test_stop_ends_a_calculation_that_reports_nothing_any_more():
    told = []
    with pytest.raises(Stopped):
        in_process(endless, calls={"progress": told.append}, stopped=lambda: bool(told))
    assert told == [1] and no_children()


def test_a_search_that_asks_returns_what_it_has():
    told = []
    assert in_process(patient, calls={"progress": told.append}, stopped=lambda: bool(told), asks="stop") == "the best so far"


PLUGIN = """
from tradebot.algorithms.builtin import SmaCross

class WorkerPlugin(SmaCross):
    name = "worker_plugin"
"""


def test_strategies_of_plugins_and_saved_combinations_travel(tmp_path, monkeypatch):
    from tradebot.algorithms import ALGORITHMS
    from tradebot.algorithms import combo
    from tradebot.core.registry import load_plugins

    monkeypatch.setenv("TRADEBOT_PLUGIN_DIR", str(tmp_path))
    (tmp_path / "worker_plugin.py").write_text(PLUGIN, encoding="utf-8")
    monkeypatch.setattr(ALGORITHMS, "_items", dict(ALGORITHMS._items))
    load_plugins([tmp_path])
    name, _, pid = in_process(params_of, ALGORITHMS.get("worker_plugin")(fast=7))
    assert name == "worker_plugin" and pid != os.getpid()
    saved = combo.save_combo("worker_combo", "sma_cross and rsi_threshold")
    try:
        name, values, pid = in_process(params_of, saved())
    finally:
        combo.delete_combo("worker_combo")
    assert name == "worker_combo" and values and pid != os.getpid()


def test_a_strategy_that_is_in_no_file_runs_here():
    from tradebot.algorithms.builtin import SmaCross

    class Mine(SmaCross):
        name = "mine"

    name, _, pid = in_process(params_of, Mine(fast=7))
    assert name == "mine" and pid == os.getpid()


def test_an_error_in_a_callback_ends_the_process():
    def fail(_):
        raise LookupError("the page is gone")

    with pytest.raises(LookupError):
        in_process(endless, calls={"progress": fail})
    assert no_children()


@pytest.mark.parametrize("scratch", [False, True])
def test_every_building_block_of_a_rule_can_travel(scratch):
    prims = (PrimitiveSet.from_scratch() if scratch else PrimitiveSet.default(timeframes=("1d",))).primitives
    assert len(prims) > 20 and [p.name for p in pickle.loads(pickle.dumps(prims))] == [p.name for p in prims]
