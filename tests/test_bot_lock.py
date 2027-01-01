# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""One process per bot (#468), with a second real process that holds the lock."""

import json
import os
import subprocess
import sys
import time

import pytest
from typer.testing import CliRunner

from tradebot.cli.main import app
from tradebot.live.lock import FileLock, Locked
from tradebot.live.manager import BotManager, BotSet, BotSpec
from tradebot.live.pairs import PairBot, PairStateError, pair_state_path

from .test_bot_manager import FakeBroker, algos, config_dir  # noqa: F401 (fixtures)

HOLD = "import sys, time; from tradebot.live.lock import FileLock; lock = FileLock(sys.argv[1]); print('held', flush=True); time.sleep(60)"


@pytest.fixture
def other_process():
    """Starts a process that locks a file and waits; killed at the end."""
    running = []

    def hold(path):
        p = subprocess.Popen([sys.executable, "-c", HOLD, str(path)], stdout=subprocess.PIPE, text=True)
        running.append(p)
        assert p.stdout.readline().strip() == "held"
        return p

    yield hold
    for p in running:
        p.kill()
        p.wait()
        p.stdout.close()


class Live(FakeBroker):
    simulated = False


def desk(tmp_path, mode="live"):
    spec = BotSpec("x", "ETH/USDT", "x", mode=mode, timeframe="1d")
    return BotManager(BotSet([spec]), broker_factory=lambda n, sb: Live(), allow_live=True, state_path=tmp_path)


@pytest.mark.parametrize("mode", ["live", "paper", "dry"])
def test_a_bot_another_process_runs_is_not_started(tmp_path, algos, other_process, mode):  # noqa: F811
    other_process(tmp_path / "x.lock")  # it has not written a state yet: the gap between two starts at once
    with pytest.raises(ValueError, match="x already runs in another process"):
        desk(tmp_path, mode).start("x")


def test_a_crash_releases_the_bot(tmp_path, algos, other_process):  # noqa: F811
    crashed = other_process(tmp_path / "x.lock")
    (tmp_path / "x.json").write_text(json.dumps({
        "name": "x", "symbol": "ETH/USDT", "mode": "live", "broker": "binance", "sandbox": False, "state": "running",
        "pid": crashed.pid, "lock": True, "heartbeat": time.time(), "position": 2, "fraction": 1, "entry": 90}))
    m = desk(tmp_path)
    with pytest.raises(ValueError, match=f"another process .pid {crashed.pid}"):
        m.start("x")
    crashed.kill()
    crashed.wait()
    for _ in range(100):  # Windows may take a moment to release it, and Python there runs in a child of this process
        try:
            m.start("x")
            break
        except ValueError:
            time.sleep(0.1)
    assert m._runners["x"].bot.holding == 2


def test_a_process_of_a_version_without_the_lock_is_noticed_by_its_heartbeat(tmp_path, algos):  # noqa: F811
    (tmp_path / "x.json").write_text(json.dumps({"name": "x", "state": "running", "pid": os.getpid() + 1,
                                                 "heartbeat": time.time()}))
    with pytest.raises(ValueError, match="already runs in another process"):
        desk(tmp_path).start("x")
    FileLock(tmp_path / "x.lock").release()  # the refused start kept nothing


def test_the_lock_is_held_while_the_bot_runs(tmp_path, algos, other_process):  # noqa: F811
    m = desk(tmp_path)
    m.start("x")
    with pytest.raises(AssertionError):
        other_process(tmp_path / "x.lock")
    m.stop("x")
    other_process(tmp_path / "x.lock")


def test_a_bot_that_fails_to_start_keeps_no_lock(tmp_path, algos, other_process, monkeypatch):  # noqa: F811
    m = desk(tmp_path)
    monkeypatch.setattr(BotSpec, "build_algorithm", lambda s: {}["gone"])
    with pytest.raises(ValueError):
        m.start("x")
    other_process(tmp_path / "x.lock")


def test_the_position_of_a_bot_that_runs_elsewhere_is_not_changed(tmp_path, other_process):
    (tmp_path / "x.json").write_text(json.dumps({"name": "x", "pending": "?", "position": 1}))
    other_process(tmp_path / "x.lock")
    with pytest.raises(ValueError, match="stop it first"):
        desk(tmp_path).checked("x", 0.0)


def no_locks(self, path):
    raise OSError(95, "Operation not supported")


def test_without_locks_a_live_bot_does_not_start_but_a_dry_one_does(tmp_path, algos, monkeypatch):  # noqa: F811
    monkeypatch.setattr(FileLock, "__init__", no_locks)
    with pytest.raises(ValueError, match="can't make sure that no other process runs it"):
        desk(tmp_path).start("x")
    m = desk(tmp_path, "dry")
    m.start("x")
    assert m.running() == ["x"]


def test_one_process_may_take_its_lock_twice(tmp_path, other_process):
    first, second = FileLock(tmp_path / "a"), FileLock(tmp_path / "a")
    first.release()
    first.release()  # once too often: no harm to the second
    with pytest.raises(AssertionError):
        other_process(tmp_path / "a")
    second.release()
    held = other_process(tmp_path / "a")
    with pytest.raises(Locked):
        FileLock(tmp_path / "a")
    assert held.poll() is None


# -- the pair bot (#469) ------------------------------------------------------------------------------------------------
LEGS = ("AAA/USDT:USDT", "BBB/USDT:USDT")
OPEN = {"version": 1, "unit": "coins", "legs": list(LEGS), "side": 1.0, "amounts": [2.0, 3.0], "closing": False,
        "opened": "2026-01-01", "pending": {"action": "close", "started": "2026-01-02", "orders": []}}


def pair_file():
    path = pair_state_path("fake", LEGS)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(OPEN))
    return path


def pair_state(*options):
    out = CliRunner().invoke(app, ["bot", "pair-state", *LEGS, "--broker", "fake", *options])
    return out.exit_code, " ".join(out.output.split())


def test_a_pair_another_process_trades_is_not_started(tmp_path, other_process):
    path = tmp_path / "pair.json"
    path.write_text("{not json")  # the lock comes first: the state of a running bot isn't even read
    other_process(tmp_path / "pair.json.lock")
    with pytest.raises(PairStateError, match="another process is using this pair"):
        PairBot(Live(), LEGS, dry_run=False, state_path=path)
    PairBot(Live(), LEGS)  # a dry run keeps no state


def test_a_running_pair_bot_keeps_other_processes_out(tmp_path):
    bot = PairBot(Live(), LEGS, dry_run=False, state_path=tmp_path / "pair.json")
    bot._save()  # replacing the state file doesn't lose the lock
    other = subprocess.run([sys.executable, "-c", HOLD, str(tmp_path / "pair.json.lock")], capture_output=True, text=True,
                           timeout=60)
    assert other.returncode != 0 and "Locked" in other.stderr


def test_a_refused_start_of_a_pair_keeps_no_lock(tmp_path, other_process):
    (tmp_path / "pair.json").write_text("{not json")
    with pytest.raises(PairStateError, match="unreadable"):
        PairBot(Live(), LEGS, dry_run=False, state_path=tmp_path / "pair.json")
    other_process(tmp_path / "pair.json.lock")


@pytest.mark.parametrize("option", ["--keep", "--forget"])
def test_the_state_of_a_running_pair_bot_is_not_changed(other_process, option):
    path = pair_file()
    bot = other_process(path.with_name(path.name + ".lock"))
    code, text = pair_state(option, "-y")
    assert code == 1 and "another process is using this pair" in text and json.loads(path.read_text()) == OPEN
    code, text = pair_state()
    assert code == 0 and "unfinished trade" in text, "looking is always allowed"
    bot.kill()
    bot.wait()
    for _ in range(100):  # Windows may take a moment to release it
        if pair_state(option, "-y")[0] == 0:
            break
        time.sleep(0.1)
    assert json.loads(path.read_text())["pending"] is None
    other_process(path.with_name(path.name + ".lock"))  # and the command keeps no lock
