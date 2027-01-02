# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A renamed bot keeps its position (#493). Fake brokers only."""

import json
import os
from dataclasses import replace

import pytest
from typer.testing import CliRunner

from tradebot.cli.main import app
from tradebot.live.lock import FileLock, Locked
from tradebot.live.manager import AccountLimits, BotManager, BotSet, load_bots, save_bots, state_dir

from .test_bot_manager import algos, config_dir  # noqa: F401 (fixtures)
from .test_shared_limits import bot, fund, timed_out  # noqa: F401 (fixtures)

SYM = "A/USDT"


def rename(fund, old, new, save=lambda bots: None):  # noqa: F811
    """What the app does with a changed name."""
    bots = BotSet(list(fund.m.bots.bots), fund.m.bots.limits)
    bots.put(replace(bots.get(old), name=new), old_name=old)
    with fund.m.renaming(old, new):
        save(bots)
    fund.m.reload(bots)


def files(fund):  # noqa: F811
    return {p.name: p.read_text() for p in fund.folder.iterdir() if p.suffix != ".lock"}


def holding(fund, name="old", **state):  # noqa: F811
    fund.save(name, **{"symbol": SYM, "position": 1, "fraction": 1, "entry": 100, "last": 100, **state})


# -- with the app or the command ----------------------------------------------------------------------------------------
@pytest.mark.parametrize("new", ["new", "OLD", "old."])
def test_a_renamed_bot_keeps_its_position(fund, new):  # noqa: F811
    holding(fund)
    fund.open(bot("old", symbol=SYM))
    rename(fund, "old", new)
    fund.m.start(new)
    assert fund.step(new).action == "hold" and fund.step(new, 0.0).action == "sell"
    assert len(fund.broker.orders) == 1 and [p.name for p in fund.folder.glob("*.json")] == [fund.m.state_path(new).name]


def test_what_the_bot_knows_of_its_last_candle_goes_along(fund):  # noqa: F811
    """Without it, a renamed bot could buy back in the candle it was just stopped out of."""
    holding(fund, entered=5.0, exit_candle=7.0, taken=[110.0, 120.0], before=[90.0, 110.0])
    fund.open(bot("old", symbol=SYM))
    fund.m.start("old")
    rename(fund, "old", "new")
    fund.m.start("new")
    b = fund.m._runners["new"].bot
    assert (b.entered, b.exit_candle, b.taken, b._before) == (5.0, 7.0, [110.0, 120.0], (90.0, 110.0))


def test_an_unchecked_order_and_a_damaged_file_go_along(fund):  # noqa: F811
    holding(fund, pending="sell 1 A/USDT was sent at noon")
    fund.open(bot("old", symbol=SYM))
    rename(fund, "old", "new")
    with pytest.raises(ValueError, match="checked new --position"):
        fund.m.start("new")
    fund.m.checked("new", 0.0)
    for end in ("", "-2"):
        (fund.folder / f"new.json.damaged{end}").write_text("{" + end)
    rename(fund, "new", "last")
    assert {n: t for n, t in files(fund).items() if "damaged" in n} == {"last.json.damaged": "{", "last.json.damaged-2": "{-2"}
    with pytest.raises(ValueError, match="was damaged"):
        fund.m.start("last")


@pytest.mark.parametrize("restart", [False, True])
def test_todays_result_goes_along_once(fund, restart):  # noqa: F811
    limits = {"max_daily_loss": 50}
    fund.open(bot("old", symbol=SYM), bot("b"), **limits)
    fund.m.start("old")
    fund.step("old")
    rename(fund, "old", "new", lambda bots: None)  # while it runs: it is stopped and saved first
    assert fund.m.running() == []
    fund.m.start("new")
    assert fund.step("new", 0.0, price=70.0).action == "sell"  # 30 lost
    rename(fund, "new", "last")
    if restart:
        fund.open(bot("last", symbol=SYM), bot("b"), **limits)
    fund.m.start("last")
    fund.m.stop("last")
    assert fund.saved("last")["day_pnl"] == -30
    fund.m.start("b")
    fund.step("b")
    assert fund.step("b", price=81.0).note == ""
    assert "all live bots lost 51.00" in fund.step("b", price=79.0).note


def test_a_rename_that_isnt_saved_changes_nothing(fund):  # noqa: F811
    holding(fund)
    fund.save("new", symbol="Z/USDT")  # left by a bot that is gone, and nothing anybody needs
    (fund.folder / "old.json.damaged").write_text("{")
    fund.open(bot("old", symbol=SYM), max_daily_loss=50)
    before = {n: json.loads(t) for n, t in files(fund).items() if n.endswith(".json")}

    def full(_bots):
        assert fund.saved("new")["position"] == 1
        raise OSError(28, "No space left on device")

    with pytest.raises(OSError):
        rename(fund, "old", "new", full)
    assert {n: json.loads(t) for n, t in files(fund).items() if n.endswith(".json")} == before
    assert (fund.folder / "old.json.damaged").exists()
    rename(fund, "old", "new")  # no lock is left behind
    assert sorted(files(fund)) == ["new.json", "new.json.damaged"]


@pytest.mark.parametrize("state", [{"position": 1}, {"pending": "?"}, {"day_pnl": -3}, {"position": "many"}, None], ids=str)
def test_a_state_that_still_counts_is_not_overwritten(fund, state):  # noqa: F811
    holding(fund)
    fund.save("new", symbol="Z/USDT", **(state or {}))
    if state is None:
        (fund.folder / "new.json").write_text("{")
    fund.open(bot("old", symbol=SYM))
    before = files(fund)
    with pytest.raises(ValueError, match="new.json still counts"):
        rename(fund, "old", "new")
    assert files(fund) == before


def test_a_bot_in_the_middle_of_a_step_is_not_renamed(fund):  # noqa: F811
    fund.open(bot("old", symbol=SYM))
    fund.m.start("old")
    fund.m._runners["old"].stepping = True
    with pytest.raises(ValueError, match="working on a candle"):
        rename(fund, "old", "new")
    assert fund.m.running() == ["old"]
    fund.m._runners["old"].stepping = False


def test_a_bot_another_process_runs_is_not_renamed(fund, monkeypatch):  # noqa: F811
    holding(fund, state="running", heartbeat=fund.now[0], pid=os.getpid() + 1)
    fund.open(bot("old", symbol=SYM))
    for locked in (False, True):  # by its heartbeat, and by its lock
        if locked:
            holding(fund)
            monkeypatch.setattr("tradebot.live.manager.FileLock", lambda path: (_ for _ in ()).throw(Locked("held")))
        with pytest.raises(ValueError, match="another process.*stop it before you rename it"):
            rename(fund, "old", "new")
        assert sorted(files(fund)) == ["old.json"]


def test_nobody_else_starts_the_bot_during_the_rename(fund, monkeypatch):  # noqa: F811
    holding(fund)
    fund.open(bot("old", symbol=SYM))
    seen = []
    rename(fund, "old", "new", lambda _b: seen.extend(p.name for p in FileLock._held))
    assert {"old.lock", "new.lock"} <= set(seen)
    assert not {p for p in FileLock._held if p.parent == fund.folder}


def test_the_state_of_the_bot_that_shares_the_file_stays(fund):  # noqa: F811
    fund.save("my_bot", name="my bot", symbol=SYM, position=1, fraction=1, entry=100, last=100)
    fund.open(bot("my bot", symbol=SYM), bot("my_bot", symbol="B/USDT"))
    rename(fund, "my_bot", "other")  # as the message of #482 asks for
    assert fund.saved("my_bot")["name"] == "my bot"
    assert fund.m.start_all() == {} and fund.m._runners["my bot"].bot.holding == 1


@pytest.mark.parametrize("step", ["name written", "moved"])
def test_a_crash_during_a_rename_loses_nothing(fund, step):  # noqa: F811
    """bots.toml still has the old name."""
    holding(fund)
    state = json.dumps({**fund.saved("old"), "name": "new"})
    (fund.folder / "old.json").unlink()
    (fund.folder / ("old.json" if step == "name written" else "new.json")).write_text(state)
    fund.open(bot("old", symbol=SYM))
    if step == "moved":
        with pytest.raises(ValueError, match='bots rename "new" "old"'):
            fund.m.start("old")
        fund.m.rename("new", "old", None)
    fund.m.start("old")
    assert fund.m._runners["old"].bot.holding == 1


# -- by hand in bots.toml -----------------------------------------------------------------------------------------------
@pytest.mark.parametrize("state", [{}, {"position": 0, "pending": "buy 1 A/USDT was sent at noon"},
                                   {"broker": None, "sandbox": None}], ids=["position", "order", "unknown broker"])
def test_a_bot_renamed_by_hand_does_not_buy_a_second_time(fund, state):  # noqa: F811
    holding(fund, **state)
    if "broker" in state:
        (fund.folder / "old.json").write_text(json.dumps({k: v for k, v in fund.saved("old").items() if v is not None}))
    fund.open(bot("new", symbol=SYM))
    with pytest.raises(ValueError) as exc:
        fund.m.start("new")
    assert "new could buy a second time: a live bot named 'old'" in str(exc.value) and fund.broker.orders == []
    assert 'bots rename "old" "new"' in str(exc.value) and 'bots checked "old" --position 0' in str(exc.value)
    fund.m.checked("old", 0.0)  # it was removed, and its coins are sold or kept by the user
    fund.m.start("new")
    assert fund.step("new").action == "buy"


@pytest.mark.parametrize("state, other", [
    ({"symbol": "Z/USDT"}, {}), ({"broker": "kraken"}, {}), ({"sandbox": True}, {}), ({"mode": "dry"}, {}),
    ({"position": 0}, {}), ({}, {"mode": "dry"}),
], ids=["symbol", "broker", "testnet", "dry state", "flat", "dry bot"])
def test_what_an_old_state_does_not_concern_starts(fund, state, other):  # noqa: F811
    holding(fund, **state)
    fund.open(bot("new", **{"symbol": SYM, **other}))
    fund.m.start("new")


def test_a_bot_of_the_set_keeps_its_state_to_itself(fund):  # noqa: F811
    holding(fund)
    fund.open(bot("old", symbol=SYM, enabled=False), bot("new", symbol=SYM))
    fund.m.start("new")  # the old one is in the set: the user sees both


def test_a_bot_with_its_own_position_starts_beside_one_left_behind(fund, monkeypatch):  # noqa: F811
    told = []
    monkeypatch.setattr("tradebot.notify.notify", lambda kind, title, text="": told.append(title))
    holding(fund)
    holding(fund, "new")
    fund.open(bot("new", symbol=SYM))
    fund.m.start("new")
    assert told == ["A position without a bot: A/USDT"] and fund.step("new", 0.0).action == "sell"


# -- the command ----------------------------------------------------------------------------------------------------------
def run(*args):
    out = CliRunner().invoke(app, ["bots", "rename", *args])
    return out.exit_code, " ".join(out.output.split())


@pytest.mark.parametrize("by_hand", [False, True])
def test_the_command_renames_and_repairs(config_dir, by_hand):  # noqa: F811
    save_bots(BotSet([bot("new" if by_hand else "old", symbol=SYM), bot("b")], AccountLimits(max_open_positions=2)))
    state_dir().mkdir(parents=True)
    (state_dir() / "old.json").write_text(json.dumps({
        "name": "old", "symbol": SYM, "mode": "live", "broker": "binance", "sandbox": False, "state": "stopped", "position": 1}))
    assert run("old", "new")[0] == 0
    assert [b.name for b in load_bots().bots] == ["new", "b"] and load_bots().limits.max_open_positions == 2
    assert [p.name for p in state_dir().glob("*.json")] == ["new.json"]
    assert json.loads((state_dir() / "new.json").read_text())["name"] == "new"


def test_the_command_says_why_not(config_dir):  # noqa: F811
    save_bots(BotSet([bot("a"), bot("b")]))
    state_dir().mkdir(parents=True)
    (state_dir() / "old.json").write_text(json.dumps({
        "name": "old", "symbol": "Z/USDT", "mode": "live", "broker": "binance", "sandbox": False, "position": 1}))
    for args, why in ((("x", "y"), "no bot named 'x' or 'y'"), (("x", "a"), "no saved state of 'x'"), (("a", "b"), "already is a bot"),
                      (("a", "B"), "too close to"), (("old", "a"), "which a doesn't trade")):
        code, text = run(*args)
        assert code == 1 and why in text
    assert BotManager(load_bots()).names() == ["a", "b"]
