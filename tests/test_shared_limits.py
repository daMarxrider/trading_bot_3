# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The limits bots share, and the state files they are read from (#471, #472, #474, #482, #484, #492). Fake brokers only."""

import json
from datetime import datetime, timezone

import pytest

from tradebot.live.manager import AccountGuard, AccountLimits, BotManager, BotSet, BotSpec, load_bots, save_bots
from tradebot.live.pairs import pair_account, pair_state_path

from .test_bot_manager import DAY, NOON, Account, algos, config_dir  # noqa: F401 (fixtures)


class Fund:
    """A bot set over one fake exchange, with a clock. ``step(name, target, price)``: the next candle of one bot."""

    def __init__(self, folder, algos):  # noqa: F811
        self.folder, self.algos, self.now, self.broker = folder, algos, [NOON], Account({})

    def open(self, *bots, **limits):
        for b in bots:
            self.broker.price.setdefault(b.symbol, 100.0)
        self.m = BotManager(BotSet(list(bots), AccountLimits(**limits)), broker_factory=lambda *_: self.broker,
                            allow_live=True, state_path=self.folder, clock=lambda: self.now[0])
        return self.m

    def step(self, name, target=1.0, price=None):
        r = self.m._runners[name]
        if price is not None:
            self.broker.price[r.started.symbol] = price
        self.algos[name].next = target
        return self.m._step(r)

    def save(self, name, /, **state):
        self.folder.mkdir(exist_ok=True)
        today = datetime.fromtimestamp(self.now[0], timezone.utc).date().isoformat()
        data = {"name": name, "symbol": f"{name.upper()}/USDT", "mode": "live", "broker": "binance", "sandbox": False,
                "state": "stopped", "pid": 1, "day": today, "position": 0, "unit": "coins", **state}
        (self.folder / f"{name}.json").write_text(json.dumps(data))

    def saved(self, name):
        return json.loads((self.folder / f"{name}.json").read_text())


@pytest.fixture
def fund(tmp_path, algos):  # noqa: F811
    return Fund(tmp_path / "state", algos)


def bot(name, mode="live", symbol=None, **kw):
    return BotSpec(name, symbol or f"{name.upper()}/USDT", "x", mode=mode, timeframe="1d", **kw)


# -- each mode by itself (#471) ---------------------------------------------------------------------------------------
@pytest.mark.parametrize("other", [{"mode": "dry"}, {"mode": "live", "sandbox": True}], ids=["dry", "testnet"])
def test_made_up_profits_do_not_hide_a_live_loss(fund, other):
    fund.open(bot("a"), bot("b", **other), max_daily_loss=50, close_on_halt=True)
    fund.m.start_all()
    fund.step("a")
    fund.step("b")
    fund.step("b", price=130.0)  # 30 made on paper
    ev = fund.step("a", price=40.0)
    assert (ev.action, ev.note) == ("sell", "halted: all live bots lost 60.00 today (shared limit 50)")
    assert fund.step("b").note == "" and fund.m._runners["b"].bot.holding > 0, "the other mode lost nothing and goes on"
    assert {r.name: r.state for r in fund.m.snapshot()} == {"a": "halted", "b": "running"}
    assert fund.m.summary()["halted"] == "all live bots lost 60.00 today (shared limit 50)"


def test_a_loss_on_paper_does_not_sell_a_live_position(fund):
    fund.open(bot("a"), bot("b", "dry"), max_daily_loss=50, close_on_halt=True)
    fund.m.start_all()
    fund.step("a")
    fund.step("b")
    assert fund.step("b", price=40.0).action == "sell"
    assert fund.step("a").action == "hold" and fund.m._runners["a"].bot.holding == 1.0


def test_positions_count_among_the_bots_of_their_mode(fund):
    fund.open(bot("a"), bot("b", "dry"), bot("c", "dry"), max_open_positions=1, max_total_exposure=150)
    fund.m.start_all()
    assert [fund.step(n).action for n in "bac"] == ["buy", "buy", "hold"]


@pytest.mark.parametrize("restart", [False, True])
def test_a_result_stays_in_the_mode_it_was_made_in(fund, restart):
    """The bot ``a`` loses 40 live, then goes on as a dry run, which makes 30."""
    limits = {"max_daily_loss": 50}
    fund.open(bot("a"), bot("b"), **limits)
    fund.m.start("a")
    fund.step("a")
    fund.step("a", 0.0, price=60.0)
    fund.m.stop("a")
    dry = [bot("a", "dry"), bot("b")]
    fund.m.reload(BotSet(dry, AccountLimits(**limits)))
    fund.m.start("a")
    fund.step("a")
    fund.step("a", price=78.0)
    if restart:
        fund.m.shutdown()
        fund.open(*dry, **limits)
        fund.m.start("a")
    assert fund.step("a").note == "", "a dry run did not lose the 40"
    fund.m.start("b")
    fund.step("b")
    assert fund.step("b", price=89.0).note == "halted: all live bots lost 51.00 today (shared limit 50)"


def test_yesterdays_results_of_another_mode_are_forgotten(fund):
    fund.open(bot("a"), bot("b"), max_daily_loss=50)
    fund.save("a", mode="dry", day_pnl=0, day_others={"live": -45}, day="2020-01-01")
    fund.open(bot("a", "dry"), bot("b"), max_daily_loss=50)
    fund.m.start("b")
    fund.step("b")
    assert fund.step("b", price=90.0).note == ""


# -- one currency (#472) ----------------------------------------------------------------------------------------------
@pytest.mark.parametrize("limit", ["max_total_exposure", "max_daily_loss"])
def test_money_limits_refuse_bots_in_different_currencies(fund, limit):
    fund.open(bot("a"), bot("b", symbol="ETH/BTC"), **{limit: 50})
    failed = fund.m.start_all()
    assert set(failed) == {"a", "b"} and fund.m.running() == []
    assert "USD (a); BTC (b)" in failed["a"] and limit in failed["a"]


def test_counting_positions_works_with_any_currency(fund):
    fund.open(bot("a"), bot("b", symbol="ETH/BTC"), max_open_positions=1)
    assert fund.m.start_all() == {}


@pytest.mark.parametrize("others", [
    [bot("b", symbol="ETH/USDC"), bot("c", symbol="BTC/USDT:USDT"), bot("d", symbol="sol/fdusd"), bot("e", symbol="XRP/USD")],
    [bot("b", "dry", symbol="ETH/BTC")],  # measured by itself
    [bot("b", symbol="ETH/BTC", enabled=False)],  # doesn't run
    [bot("b", symbol="AAPL"), bot("c", symbol="BRK-B")],
], ids=["dollars", "another mode", "disabled", "US stocks"])
def test_what_counts_as_one_currency(fund, others):
    fund.open(bot("a"), *others, max_daily_loss=50)
    assert fund.m.start_all() == {}


@pytest.mark.parametrize("symbol, label", [("ETH/BTC:BTC", "BTC (b)"), ("ETH/EUR", "EUR (b)"), ("SAP.DE", "EUR (b)"),
                                           ("VOD.L", "VOD.L: currency not known (b)")])
def test_what_counts_as_another_currency(fund, symbol, label):
    fund.open(bot("a"), bot("b", symbol=symbol), max_daily_loss=50)
    with pytest.raises(ValueError) as exc:
        fund.m.start("a")
    assert label in str(exc.value)


def test_a_disabled_bot_in_another_currency_does_not_join_the_running_ones(fund):
    fund.open(bot("a"), bot("b", symbol="ETH/BTC", enabled=False), max_daily_loss=50)
    fund.m.start("a")
    with pytest.raises(ValueError, match="different currencies"):
        fund.m.start("b")
    assert fund.m.running() == ["a"]


def test_todays_result_of_a_removed_bot_in_another_currency_is_not_added_up(fund):
    fund.save("old", symbol="ETH/BTC", day_pnl=-0.08)
    fund.open(bot("a"), max_daily_loss=50)
    with pytest.raises(ValueError, match="BTC .old"):
        fund.m.start("a")
    fund.now[0] += DAY
    fund.m.start("a")


@pytest.fixture
def told(monkeypatch, config_dir):  # noqa: F811 (after config_dir, which mutes the notifications)
    sent = []
    monkeypatch.setattr("tradebot.notify.notify", lambda kind, title, text="": sent.append(title))
    return sent


MIXED = [bot("a"), bot("b", symbol="ETH/BTC")]


def watch_stop(fund, stop=95.0):
    """What the intrabar stop of ``a`` does at 90."""
    b = fund.m._runners["a"].bot
    b.levels = {"stop": stop}
    ev = b.on_price(90.0)
    b.exit_candle = 0.0  # as if the candle after that had closed: entries are possible again
    return ev


@pytest.mark.parametrize("how", ["restart", "reload"])
def test_a_bot_with_a_position_keeps_its_exits_in_a_mixed_set(fund, told, how):
    fund.open(*MIXED)
    fund.m.start("a")
    fund.step("a")
    limits = {"max_daily_loss": 5, "max_total_exposure": 1000, "close_on_halt": True}
    if how == "restart":
        fund.m.shutdown()
        fund.open(*MIXED, **limits)
        failed = fund.m.start_all()
        assert set(failed) == {"b"} and "different currencies" in failed["b"]
        assert told == ["No entries: a"]
    else:
        fund.m.start("b")
        fund.m.reload(BotSet(MIXED, AccountLimits(**limits)))
        assert fund.m.running() == ["a", "b"]
        assert "different currencies" in fund.step("b").note and fund.m._runners["b"].bot.holding == 0
    ev = fund.step("a", price=90.0)
    assert (ev.action, ev.note) == ("hold", ""), "10 lost, but in which currency? No shared halt, no sale"
    assert watch_stop(fund).action == "sell" and fund.m._runners["a"].bot.holding == 0
    ev = fund.step("a")
    assert ev.action == "hold" and "rejected: the live bots trade in different currencies (USD (a); BTC (b))" in ev.note


def test_the_warning_says_once_that_the_shared_daily_loss_halts_nobody(fund, monkeypatch, caplog):
    told = []
    monkeypatch.setattr("tradebot.notify.notify", lambda kind, title, text="": told.append((title, text)))
    fund.open(*MIXED)
    fund.m.start_all()
    fund.step("a")
    fund.m.reload(BotSet(MIXED, AccountLimits(max_total_exposure=500)))
    fund.m.reload(BotSet(MIXED, AccountLimits(max_total_exposure=500, max_daily_loss=5)))  # another limit that can't work
    for _ in range(3):
        fund.now[0] += 61
        fund.m.tick()
    assert [title for title, _ in told] == ["No entries: live bots"] * 2
    assert ["shared daily loss halts nobody" in text for _, text in told] == [False, True]
    fund.m.shutdown()
    told.clear()
    caplog.clear()
    fund.open(*MIXED, max_daily_loss=5)
    fund.m.start("a")
    assert len(told) == 1 and "shared daily loss halts nobody" in told[0][1]
    assert caplog.text.count("shared daily loss halts nobody") == 2, "of the bot and of its mode"


def test_the_exit_signal_and_the_bots_own_limit_work_in_a_mixed_set(fund):
    for target, price, own in ((0.0, 100.0, {}), (1.0, 80.0, {"max_drawdown": 15, "close_on_halt": True})):
        fund.open(bot("a", risk=own), MIXED[1])
        fund.m.start("a")
        fund.step("a", price=100.0)
        fund.m.shutdown()
        fund.open(bot("a", risk=own), MIXED[1], max_daily_loss=5)
        fund.m.start("a")
        assert fund.step("a", target, price=price).action == "sell"
        fund.m.shutdown()


def test_an_unchecked_order_still_refuses_the_start_in_a_mixed_set(fund):
    fund.save("a", position=1, fraction=1, entry=100, last=100, pending="sell 1 A/USDT was sent at noon")
    fund.open(*MIXED, max_daily_loss=5)
    with pytest.raises(ValueError, match="checked a"):
        fund.m.start("a")


def test_a_halt_from_before_the_set_was_mixed_stays(fund):
    fund.open(MIXED[0], bot("c"), max_daily_loss=5)
    fund.m.start_all()
    fund.step("a")
    assert "halted: all live bots lost 10.00" in fund.step("a", price=90.0).note
    fund.m.reload(BotSet([MIXED[0], bot("c"), MIXED[1]], AccountLimits(max_daily_loss=5)))
    assert "halted: all live bots lost 10.00" in fund.step("c").note


def test_entries_and_the_daily_limit_come_back_without_a_restart(fund):
    fund.open(*MIXED, max_daily_loss=5)
    fund.save("a", position=1, fraction=1, entry=100, last=100)
    fund.m.start("a")
    fund.step("a", price=90.0)
    fund.m.reload(BotSet([MIXED[0]], AccountLimits(max_daily_loss=20)))
    assert fund.step("a", 0.0).action == "sell" and fund.step("a").action == "buy"
    assert "halted: all live bots lost 21" in fund.step("a", price=80.1).note


@pytest.mark.parametrize("ends", ["midnight", "checked"])
def test_a_change_from_outside_is_noticed_within_a_minute(fund, ends):
    if ends == "midnight":
        fund.save("old", symbol="ETH/BTC", day_pnl=-0.08)
    else:
        fund.save("old", symbol="ETH/BTC", pending="buy 1 ETH/BTC was sent at noon", day="2020-01-01")
    fund.save("a", position=1, fraction=1, entry=100, last=100)
    fund.open(MIXED[0], max_daily_loss=5)
    fund.m.start("a")
    guard = fund.m.guards["live"]
    assert guard.blocked
    if ends == "midnight":
        fund.now[0] += DAY
    else:
        other = BotManager(BotSet([]), state_path=fund.folder)
        other.checked("old", 0.0)
        fund.now[0] += 61
    fund.m._runners["a"].next_due = fund.now[0] + DAY  # no candle: only the clock
    fund.m.tick()
    assert guard.blocked == ""


def test_prices_do_not_read_the_state_files(fund, monkeypatch):
    fund.save("a", position=1, fraction=1, entry=100, last=100)
    fund.open(*MIXED, max_daily_loss=5)
    fund.m.start("a")
    monkeypatch.setattr(BotManager, "_states", lambda self: pytest.fail("read the files"))
    assert fund.m.guards["live"].check(fund.m._runners["a"].bot) is None


def test_a_result_left_in_another_mode_keeps_its_currency(fund):
    fund.save("old", symbol="ETH/BTC", mode="dry", day_others={"live": -0.08})
    fund.open(MIXED[0], max_daily_loss=5)
    with pytest.raises(ValueError, match="BTC .old"):
        fund.m.start("a")


def test_a_mixed_set_still_loads_from_the_file(tmp_path):
    mixed = BotSet([bot("a"), bot("b", symbol="ETH/BTC")], AccountLimits(max_daily_loss=50))
    assert load_bots(save_bots(mixed, tmp_path / "bots.toml")).bots == mixed.bots


# -- an order of unknown outcome counts (#484) ------------------------------------------------------------------------
def timed_out(fund, name, target=1.0):
    """The next order of ``name`` goes out and no answer comes back."""
    def lost(*_a, **_k):
        raise TimeoutError("no answer")

    fund.broker.place_order = lost
    fund.step(name, target)
    del fund.broker.place_order
    assert fund.m._runners[name].bot.pending


LIMITS = [{"max_total_exposure": 150}, {"max_open_positions": 1}]


@pytest.mark.parametrize("limits", LIMITS, ids=lambda x: next(iter(x)))
@pytest.mark.parametrize("bot_is", ["halted", "stopped", "refused", "removed"])
def test_a_buy_of_unknown_outcome_counts_as_filled(fund, limits, bot_is):
    a, b = bot("a"), bot("b")
    fund.open(a, b, **limits)
    fund.m.start("a")
    timed_out(fund, "a")
    if bot_is == "stopped":
        fund.m.stop("a")
    elif bot_is != "halted":
        fund.m.shutdown()
        fund.open(*([a, b] if bot_is == "refused" else [b]), **limits)
        if bot_is == "refused":
            with pytest.raises(ValueError, match="checked a"):
                fund.m.start("a")
    fund.m.start("b")
    ev = fund.step("b")
    assert ev.action == "hold" and "counting the unchecked orders of" in ev.note and fund.broker.orders == []
    if bot_is != "halted":
        fund.m.checked("a", 0.0)
        assert fund.step("b").action == "buy"


@pytest.mark.parametrize("limits", LIMITS, ids=lambda x: next(iter(x)))
@pytest.mark.parametrize("stopped", [False, True])
def test_a_sale_of_unknown_outcome_keeps_counting_the_position(fund, limits, stopped):
    fund.open(bot("a"), bot("b"), **limits)
    fund.m.start_all()
    fund.step("a")
    timed_out(fund, "a", 0.0)
    if stopped:
        fund.m.stop("a")
    assert "rejected" in fund.step("b").note
    fund.m.bots.limits.max_total_exposure = 200  # the 100 of the position, not more
    fund.m.bots.limits.max_open_positions = 2
    assert fund.step("b").action == "buy"


@pytest.mark.parametrize("state, fits", [
    ({"pending": "buy 0.5 A/USDT was sent at 2026-12-01 10:00 UTC", "last": 100}, True),
    ({"pending": "buy 2 A/USDT was sent at 2026-12-01 10:00 UTC", "last": 100}, False),
    ({"pending": "sell 9 A/USDT was accepted as order 7", "position": 0.5, "last": 100}, True),
    ({"pending": "?", "last": 100}, False),
    ({"pending": "buy 0.5 A/USDT was sent at 2026-12-01 10:00 UTC"}, False),  # at which price?
], ids=["fits", "too much", "sale", "unreadable", "no price"])
def test_orders_saved_by_older_versions_count_too(fund, state, fits):
    fund.save("a", **state)
    fund.open(bot("b"), max_total_exposure=160)
    fund.m.start("b")
    assert fund.step("b").action == ("buy" if fits else "hold")


def test_an_order_of_another_mode_does_not_count(fund):
    fund.save("a", sandbox=True, pending="?")
    fund.open(bot("b"), max_total_exposure=160, max_open_positions=1)
    fund.m.start("b")
    assert fund.step("b").action == "buy"


# -- one state file per bot (#482) ------------------------------------------------------------------------------------
@pytest.mark.parametrize("name", ["my_bot", "My bot", "my/bot", "my bot."])
def test_a_name_that_leads_to_the_file_of_another_bot_is_refused(name):
    s = BotSet([bot("my bot", symbol="A/USDT"), bot("b")])
    with pytest.raises(ValueError, match="'my bot': both bots would keep their state in the file"):
        s.put(bot(name, symbol="C/USDT"))
    with pytest.raises(ValueError, match="'my bot': both"):
        s.put(bot(name, symbol="C/USDT"), old_name="b")
    s.put(bot(name, symbol="A/USDT"), old_name="my bot")  # its own file
    assert [b.name for b in s.bots] == [name, "b"]


def two_names(fund, saved_as=None):
    if saved_as:
        fund.save("my_bot", name=saved_as, symbol="A/USDT", position=1, fraction=1, entry=100, last=100)
    return fund.open(bot("my bot", symbol="A/USDT"), bot("my_bot", symbol="B/USDT"), bot("c"))


def test_a_file_with_two_such_names_loads_and_the_other_bots_run(fund, tmp_path):
    s = load_bots(save_bots(two_names(fund).bots, tmp_path / "bots.toml"))
    s.put(bot("my_bot", symbol="D/USDT"))  # can still be edited
    failed = fund.m.start_all()
    assert set(failed) == {"my bot", "my_bot"} and fund.m.running() == ["c"]
    assert "same file (my_bot.json)" in failed["my bot"]


def test_of_two_such_names_the_one_with_the_saved_position_goes_on(fund):
    m = two_names(fund, saved_as="my bot")
    failed = m.start_all()
    assert set(failed) == {"my_bot"} and "the saved state is the one of my bot" in failed["my_bot"]
    assert fund.step("my bot", 0.0).action == "sell"
    m.stop("my bot")
    with pytest.raises(ValueError, match="no saved live position"):
        m.checked("my_bot", 5.0)
    assert {r.name: r.realized for r in m.snapshot()}["my_bot"] == 0


def test_the_command_line_refuses_such_a_name(config_dir):  # noqa: F811
    from typer.testing import CliRunner

    from tradebot.cli.main import app

    save_bots(BotSet([bot("my bot", symbol="A/USDT")]))
    for extra in ([], ["--replace"]):
        out = CliRunner().invoke(app, ["bots", "add", "My_Bot", "B/USDT", "rsi_threshold", *extra])
        assert out.exit_code == 2 and "too close to" in out.output
    assert [b.name for b in load_bots().bots] == ["my bot"]


# -- a damaged state file is kept (#492) ------------------------------------------------------------------------------
@pytest.mark.parametrize("mode", ["dry", "paper"])
@pytest.mark.parametrize("text", ["{", '{"mode": "live", "symbol": "A/USDT"}', '{"symbol": "A/USDT", "position": 1}'],
                         ids=["cut off", "no position", "no mode"])
def test_a_damaged_state_survives_a_dry_start_and_still_stops_a_live_one(fund, mode, text):
    fund.folder.mkdir()
    path = fund.folder / "a.json"
    for damaged in (text, text + " "):  # twice: the second doesn't replace the first
        path.write_text(damaged)
        fund.open(bot("a", mode))
        fund.m.start("a")
        fund.m.shutdown()
    first, second = fund.folder / "a.json.damaged", fund.folder / "a.json.damaged-2"
    assert (first.read_text(), second.read_text()) == (text, text + " ")
    fund.open(bot("a"))
    for kept in (first, second):
        with pytest.raises(ValueError, match=f"{kept.name}.*Check the account on binance"):
            fund.m.start("a")
        kept.unlink()  # the user looked
    fund.m.start("a")


def test_a_damaged_state_that_cant_be_kept_is_not_overwritten(fund, monkeypatch):
    fund.folder.mkdir()
    (fund.folder / "a.json").write_text("{")
    fund.open(bot("a", "dry"))

    def read_only(*_a):
        raise PermissionError("read-only")

    monkeypatch.setattr("pathlib.Path.rename", read_only)
    with pytest.raises(ValueError, match="not be kept aside"):
        fund.m.start("a")
    assert (fund.folder / "a.json").read_text() == "{"


# -- results saved in contracts (#492) --------------------------------------------------------------------------------
@pytest.mark.parametrize("size, lost, halted", [(0.001, 70, False), (100.0, 0.6, True)])
def test_the_shared_daily_limit_counts_an_older_result_as_money(fund, size, lost, halted):
    fund.save("old", symbol="BTC/USDT:USDT", day_pnl=-lost)
    state = fund.saved("old")
    del state["unit"]
    (fund.folder / "old.json").write_text(json.dumps(state))
    fund.broker.contract_size = lambda symbol: {"BTC/USDT:USDT": size}[symbol]
    fund.open(bot("a"), max_daily_loss=50)
    fund.m.start("a")
    assert fund.step("a").note == ("halted: all live bots lost 60.00 today (shared limit 50)" if halted else "")


def test_an_older_result_nobody_can_convert_is_not_ignored(fund):
    fund.save("old", symbol="BTC/USDT:USDT", day_pnl=-3, pnl_unit="contracts")
    fund.broker.contract_size = lambda symbol: 1 / 0
    fund.open(bot("a"), bot("b", "dry"), max_daily_loss=50)
    with pytest.raises(ValueError, match="today's result of old in contracts.*Start old first"):
        fund.m.start("a")
    fund.m.start("b")  # measured by itself
    fund.now[0] += DAY
    fund.m.start("a")


# -- a saved live position stays, whatever changes (#474) -------------------------------------------------------------
@pytest.mark.parametrize("change", [{"mode": "dry"}, {"mode": "paper"}, {"symbol": "B/USDT"}, {"symbol": "A/EUR"},
                                    {"symbol": "A/USDT:USDT"}, {"broker": "kraken"}, {"sandbox": True},
                                    {"mode": "dry", "sandbox": True}], ids=str)
@pytest.mark.parametrize("state", ["position", "pending", "old position"])
def test_no_change_of_a_bot_forgets_its_live_position(fund, change, state):
    fund.open(bot("a"))
    fund.m.start("a")
    if state == "pending":
        timed_out(fund, "a")
    else:
        fund.step("a")
    sent = len(fund.broker.orders)
    fund.m.shutdown()
    if state == "old position":  # from before the broker was saved
        old = {k: v for k, v in fund.saved("a").items() if k not in ("broker", "sandbox")}
        (fund.folder / "a.json").write_text(json.dumps(old))
    before = fund.saved("a")
    fund.open(bot("a", **change))
    with pytest.raises(ValueError, match="still has a live position saved|from an older version"):
        fund.m.start("a")
    assert fund.saved("a") == before and len(fund.broker.orders) == sent


def test_a_bot_with_a_position_starts_although_an_older_result_cant_be_converted(fund, told):
    fund.save("old", symbol="BTC/USDT:USDT", day_pnl=-3, pnl_unit="contracts")
    fund.save("a", position=1, fraction=1, entry=100, last=100)
    fund.broker.contract_size = lambda symbol: 1 / 0
    fund.open(bot("a"), max_daily_loss=5, close_on_halt=True)
    fund.m.start("a")
    assert told == ["No entries: a"]
    assert fund.step("a", price=90.0).note == "" and watch_stop(fund).action == "sell"
    assert "today's result of old in contracts" in fund.step("a").note
    fund.broker.contract_size = lambda symbol: 1.0  # the exchange answers again
    fund.step("a")
    assert "halted: all live bots lost 13.00" in fund.step("a").note


# -- what a review found no test for (#510) ----------------------------------------------------------------------------
def test_stopping_the_odd_bot_gives_the_others_their_limits_back_at_once(fund):
    bots = [bot("a"), bot("b", symbol="ETH/BTC", enabled=False)]
    fund.open(*bots)
    fund.m.start("a")
    fund.m.start("b")
    fund.step("a")
    fund.m.reload(BotSet(bots, AccountLimits(max_daily_loss=5)))
    fund.step("a", price=90.0)
    assert fund.m.guards["live"].halted is None, "mixed"
    fund.m.stop("b")
    assert "halted: all live bots lost 10.00" in fund.step("a").note


def test_a_limit_switched_on_holds_for_the_next_price(fund):
    fund.open(bot("a"))
    fund.m.start("a")
    fund.step("a")
    fund.m.reload(BotSet([bot("a")], AccountLimits(max_daily_loss=5)))
    assert "halted: all live bots lost 10.00" in fund.step("a", price=90.0).note


def test_a_check_right_after_a_bot_joined_does_not_add_up_its_currency(fund, monkeypatch):
    """The scheduler's thread may check at that moment."""
    fund.save("b", symbol="ETH/BTC", position=1, fraction=1, entry=100, last=100)
    fund.open(bot("a"), bot("b", symbol="ETH/BTC", enabled=False), max_daily_loss=5)
    fund.m.start("a")
    fund.step("a")
    join = AccountGuard.join

    def join_and_check(self, *args, **kw):
        join(self, *args, **kw)
        other = fund.m._runners["a"].bot
        other.last_price = 90.0
        assert self.check(other) is None

    monkeypatch.setattr(AccountGuard, "join", join_and_check)
    fund.m.start("b")
    assert fund.m.guards["live"].halted is None


def test_a_start_that_cant_be_saved_does_not_count_the_loss_twice(fund, monkeypatch):
    fund.save("a", day_pnl=-30)
    fund.open(bot("a"), bot("b"), max_daily_loss=50)

    def full(*_a):
        raise OSError(28, "No space left on device")

    with monkeypatch.context() as broken:
        broken.setattr("tradebot.live.state.os.replace", full)
        with pytest.raises(ValueError, match="state can't be saved"):
            fund.m.start("a")
    fund.m.start_all()
    assert fund.step("b", 0.0).note == "", "30 lost, not 60"


def test_what_another_process_lost_meanwhile_counts(fund):
    fund.open(bot("a"), bot("b"), max_daily_loss=50)
    fund.save("a", day_pnl=-30)  # after this process looked
    fund.m.start_all()
    fund.step("b")
    assert "halted: all live bots lost 51.00" in fund.step("b", price=79.0).note


def test_the_result_of_a_bot_in_another_process_mixes_nothing(fund):
    fund.save("far", symbol="ETH/BTC", day_pnl=-0.08, state="running", heartbeat=fund.now[0])
    fund.open(bot("a"), max_daily_loss=50)
    fund.m.start("a")  # its own process counts it
    assert fund.m.guards["live"].blocked == ""


def test_an_unknown_price_of_another_bot_rejects_the_entry(fund):
    fund.open(bot("a"), bot("b"), max_total_exposure=1000)
    fund.m.start_all()
    fund.step("a")
    fund.m._runners["a"].bot.last_price = float("nan")
    assert "above the shared limit 1000" in fund.m.guards["live"].check_entry(fund.m._runners["b"].bot, 50.0)


def test_an_older_position_in_contracts_of_unknown_size_rejects_the_entry(fund):
    fund.save("old", symbol="BTC/USDT:USDT", position=1, last=1, pending="sell 1 BTC/USDT:USDT was sent at noon")
    state = {k: v for k, v in fund.saved("old").items() if k != "unit"}
    (fund.folder / "old.json").write_text(json.dumps(state))
    fund.open(bot("a"), max_total_exposure=1000)
    fund.m.start("a")
    assert "nobody knows how much the unchecked order of old is worth" in fund.step("a").note


# -- a live bot that doesn't start (#504) --------------------------------------------------------------------------------
@pytest.fixture
def texts(monkeypatch, config_dir):  # noqa: F811
    sent = []
    monkeypatch.setattr("tradebot.notify.notify", lambda kind, title, text="": sent.append((kind, title, text)))
    return sent


HELD = {"position": 1, "fraction": 1, "entry": 100, "last": 100}


@pytest.mark.parametrize("state, says", [
    ({**HELD, "pending": "sell 1 A/USDT was sent at noon"}, "holds 1 A/USDT on binance and has an unchecked order"),
    ({"pending": "buy 1 A/USDT was sent at noon"}, "has an unchecked order"),
    ({**HELD, "symbol": "Z/USDT"}, "holds 1 Z/USDT on binance"),
    ({"position": "many"}, "may hold a position"),
], ids=["position", "order", "other symbol", "damaged"])
def test_a_live_bot_that_leaves_a_position_alone_says_so(fund, texts, state, says):
    fund.save("a", **state)
    fund.open(bot("a"))
    for _ in range(2):  # systemd tries again every minute
        assert set(fund.m.start_all()) == {"a"}
    (kind, title, text), = texts
    assert (kind, title) == ("error", "Not started: a") and says in text and "no exit" in text
    assert str(fund.folder) not in text, "no folders of the user's machine"
    fund.now[0] += DAY
    fund.m.start_all()
    assert len(texts) == 2, "once a day"


def test_a_start_that_works_forgets_what_was_told(fund, texts):
    fund.save("a", pending="buy 1 A/USDT was sent at noon")
    fund.open(bot("a"))
    fund.m.start_all()
    fund.m.checked("a", 0.0)
    fund.m.start("a")
    fund.m.stop("a")
    fund.save("a", pending="buy 1 A/USDT was sent at noon")  # the same once more
    fund.m.start_all()
    assert len(texts) == 2


def test_a_bot_that_still_finishes_its_step_has_its_exits(fund, texts):
    fund.save("a", **HELD)
    fund.open(bot("a"))
    fund.m.start("a")
    fund.m._runners["a"].stepping = True
    fund.m.reload(BotSet([]))
    fund.m.reload(BotSet([bot("a")]))
    with pytest.raises(ValueError, match="still finishing"):
        fund.m.start("a")
    assert texts == []


def test_an_error_of_the_exchange_is_not_quoted(fund, texts):
    fund.save("a", symbol="BTC/USDT:USDT", position=1, entry=1, last=1, pnl_unit="contracts")

    def signed(_symbol):
        raise RuntimeError("GET https://x.test/?signature=abc")

    fund.broker.contract_size = signed
    fund.open(bot("a", symbol="BTC/USDT:USDT"))
    fund.m.start_all()
    assert len(texts) == 1 and "signature" not in str(texts)


@pytest.mark.parametrize("case", ["flat", "dry", "app", "elsewhere"])
def test_what_needs_no_message(fund, texts, case):
    state = {"flat": {}, "dry": {"mode": "dry", "position": "many"}, "app": HELD,
             "elsewhere": {**HELD, "state": "running", "heartbeat": fund.now[0]}}[case]
    fund.save("a", **state)
    fund.open(bot("a", "dry" if case == "dry" else "live"), bot("b", symbol="ETH/BTC"), max_daily_loss=5)
    fund.m.allow_live = case != "app"
    failed = fund.m.start_all()
    assert ("a" in failed) is (case != "dry") and texts == []


def test_a_position_of_no_bot_is_told_when_it_refuses_a_start(fund, texts):
    fund.save("old", **{**HELD, "symbol": "A/USDT"})
    fund.open(bot("a"))
    for _ in range(2):
        assert set(fund.m.start_all()) == {"a"}
    assert [title for _, title, _ in texts] == ["A position without a bot: A/USDT"]


@pytest.mark.parametrize("state", [{**HELD, "pending": "sell 1 A/USDT was sent at noon"}, {"position": "many"}],
                         ids=["order", "damaged"])
def test_the_loss_of_a_bot_that_is_refused_after_a_crash_counts(fund, state):
    """Its heartbeat is a minute old, so it looks as if another process ran it."""
    fund.save("a", day_pnl=-30, state="running", heartbeat=fund.now[0] - 60, lock=True, **state)
    fund.open(bot("a"), bot("b"), max_daily_loss=50)
    assert set(fund.m.start_all()) == {"a"}
    fund.step("b")
    assert "halted: all live bots lost 51.00" in fund.step("b", price=79.0).note


def test_the_refused_loss_keeps_its_currency(fund):
    fund.save("a", symbol="ETH/BTC", day_pnl=-0.1, state="running", heartbeat=fund.now[0] - 60, lock=True, pending="?")
    fund.open(bot("a", symbol="ETH/BTC", enabled=False), bot("b"), max_daily_loss=50)
    with pytest.raises(ValueError):
        fund.m.start("a")
    state = {**fund.saved("a"), "pending": ""}  # checked meanwhile
    (fund.folder / "a.json").write_text(json.dumps(state))
    with pytest.raises(ValueError, match="different currencies"):
        fund.m.start("b")


def test_a_loss_saved_under_the_earlier_spelling_of_the_name_counts_once(fund):
    fund.save("my_bot", name="my bot", symbol="A/USDT", day_pnl=-30)
    fund.open(bot("my_bot", symbol="A/USDT"), bot("b"), max_daily_loss=50)
    fund.m.start_all()
    assert fund.step("b", 0.0).note == "", "30 lost, not 60"


# -- two bots on one coin (#505) -------------------------------------------------------------------------------------------
def test_the_testnet_is_an_account_of_its_own(fund):
    fund.open(bot("a"), bot("t", symbol="A/USDT", sandbox=True), bot("k", symbol="A/USDT", broker="kraken"),
              bot("u", symbol="A/USDT", sandbox=True))
    failed = fund.m.start_all()
    assert set(failed) == {"u"} and "u and t would trade A on the same binance testnet account" in failed["u"]


def test_the_bot_with_the_position_starts_first(fund):
    fund.save("a", **HELD)
    fund.open(bot("flat", symbol="A/USDT"), bot("a"))
    assert set(fund.m.start_all()) == {"flat"} and fund.m.running() == ["a"]


@pytest.mark.parametrize("mode", ["live", "paper"])
def test_a_flat_bot_that_runs_already_makes_room_for_the_position(fund, mode):
    fund.save("a", mode=mode, **HELD)
    if mode == "paper":
        fund.save("a", mode=mode, broker="paper", **HELD)
    fund.open(bot("flat", mode, symbol="A/USDT"), bot("a", mode))
    fund.m.start("flat")
    fund.m.start("a")
    assert "rejected: a holds A on the same" in fund.step("flat").note and fund.broker.orders == []
    assert fund.step("a", 0.0).action == "sell"
    assert fund.step("flat").action == "buy"
    assert "rejected: flat holds A" in fund.step("a").note, "and the other way round"


def test_two_positions_in_one_coin_both_keep_their_exits(fund):
    fund.save("a", **HELD)
    fund.save("b", **{**HELD, "symbol": "A/USDT"})
    fund.open(bot("a"), bot("b", symbol="A/USDT"))
    assert fund.m.start_all() == {}
    fund.broker.held["A"] = 2.0
    assert [fund.step(n, 0.0).action for n in "ab"] == ["sell", "sell"]


def far(fund, **state):
    """A bot another process runs on A/USDT."""
    fund.save("far", **{"symbol": "A/USDT", "state": "running", "heartbeat": fund.now[0], **state})


@pytest.mark.parametrize("state, refused", [
    ({}, True), (HELD, True), ({"state": "stopped"}, False), ({"sandbox": True}, False), ({"broker": "kraken"}, False),
    ({"mode": "dry"}, False), ({"symbol": "B/USDT"}, False), ({"heartbeat": 0}, False),
], ids=["flat", "holds", "stopped", "testnet", "broker", "dry", "coin", "gone"])
def test_a_flat_bot_does_not_join_one_of_another_process(fund, state, refused):
    far(fund, **state)
    fund.open(bot("a"), bot("far", symbol="A/USDT", enabled=False))
    failed = fund.m.start_all()
    assert set(failed) == ({"a"} if refused else set())
    if refused:
        assert "a and far (in another process) would trade A" in failed["a"]


def test_a_position_starts_beside_a_bot_of_another_process_and_the_flat_one_waits(fund):
    far(fund)
    fund.save("a", **HELD)
    fund.open(bot("a"), bot("far", symbol="A/USDT", enabled=False))
    fund.m.start("a")
    fund.broker.held["A"] = 1.0
    assert fund.step("a", 0.0).action == "sell" and fund.step("a").action == "buy"
    fund.step("a", 0.0)
    for state in (HELD, {"pending": "buy 1 A/USDT was sent at noon"}):
        far(fund, **state)
        assert "rejected: far (in another process) holds A on the same binance account" in fund.step("a").note
    far(fund, **{**HELD, "state": "stopped"})
    assert fund.step("a").action == "buy"


# -- a contract that an open pair holds (#505) ---------------------------------------------------------------------------
PERP = "A/USDT:USDT"


def pair(name="binance", sandbox=False, /, legs=("B/USDT:USDT", PERP), raw=None, **state):
    """What a live pair bot has saved."""
    path = pair_state_path(name, legs, sandbox)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(raw or json.dumps({"version": 1, "unit": "coins", "account": pair_account(name, sandbox), "legs": legs,
                                       "side": 1, "amounts": [2, 1], "pending": None, **state}))
    return path


@pytest.mark.parametrize("saved", [{}, {"side": -1}, {"side": 0, "pending": {"action": "open", "orders": []}}, {"account": None},
                                   {"raw": "{"}], ids=["long", "short", "unchecked", "older file", "unreadable"])
def test_a_flat_bot_does_not_start_on_a_contract_of_an_open_pair(fund, saved):
    pair(**saved)
    fund.open(bot("a", symbol=PERP), bot("s"), bot("d", "dry", symbol=PERP), bot("p", "paper", symbol=PERP),
              bot("t", symbol=PERP, sandbox=True), bot("k", symbol=PERP, broker="kraken"), bot("c", symbol="C/USDT:USDT"))
    failed = fund.m.start_all()
    assert set(failed) == {"a"}, "coins, other contracts and other accounts are free"
    assert "a would trade A/USDT:USDT on the same binance account as a pair" in failed["a"]
    assert "B-USDT-USDT_A-USDT-USDT" in failed["a"]
    assert ("the pair B/USDT:USDT:A/USDT:USDT" in failed["a"]) == ("raw" not in saved)


def test_a_pair_on_the_testnet_keeps_testnet_bots_out(fund):
    pair("binance", True)
    fund.open(bot("a", symbol=PERP), bot("t", symbol=PERP, sandbox=True))
    failed = fund.m.start_all()
    assert set(failed) == {"t"} and "on the same binance testnet account" in failed["t"]


def test_a_closed_pair_leaves_the_contract_free(fund):
    pair(side=0, amounts=[0, 0])
    fund.open(bot("a", symbol=PERP))
    assert fund.m.start_all() == {} and fund.step("a").action == "buy"


def test_a_running_bot_does_not_enter_while_a_pair_holds_the_contract(fund):
    fund.open(bot("a", symbol=PERP))
    fund.m.start("a")
    for saved in ({}, {"raw": "{"}):
        path = pair(**saved)
        note = fund.step("a").note
        assert note.startswith("rejected: ") and path.name in note and fund.broker.orders == []
    path.unlink()
    assert fund.step("a").action == "buy"


def test_a_bot_with_a_position_in_the_contract_of_a_pair_still_sells(fund):
    fund.save("a", **{**HELD, "symbol": PERP})
    pair()
    fund.open(bot("a", symbol=PERP))
    fund.broker.leg_position = lambda symbol: 1.0
    assert fund.m.start_all() == {}
    assert fund.step("a", 0.0).action == "sell"
    assert "rejected: " in fund.step("a").note, "and doesn't buy again"
