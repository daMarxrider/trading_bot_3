# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Background alerts (#156): price/indicator alerts, scheduled scans, the CLI. No network, no threads."""

import pandas as pd
import pytest
from typer.testing import CliRunner

from tradebot import alerts

from .conftest import make_ohlc


@pytest.fixture
def path(tmp_path, monkeypatch):
    p = tmp_path / "alerts.json"
    monkeypatch.setenv("TRADEBOT_ALERTS", str(p))
    return p


class Feed:
    """Fake candles: a price per symbol, constant history."""

    def __init__(self, **prices):
        self.prices = prices

    def __call__(self, symbol, timeframe):
        df = make_ohlc(60)
        df["close"] = float(self.prices.get(symbol, 100.0))
        return df


class Sink:
    def __init__(self):
        self.sent = []

    def __call__(self, kind, title, text):
        self.sent.append((kind, title, text))


def test_price_alert_fires_once_and_disables(path):
    alerts.add(alerts.Alert("price", ["BTC/USDT"], op=">=", value=100))
    sink, feed = Sink(), Feed(**{"BTC/USDT": 90})
    assert alerts.run_due(feed, sink, now=1000, path=path) == []
    feed.prices["BTC/USDT"] = 101
    lines = alerts.run_due(feed, sink, now=1100, path=path)
    assert len(lines) == 1 and sink.sent[0][0] == "alert" and "101" in sink.sent[0][2]
    assert alerts.load(path)[0].enabled is False
    alerts.run_due(feed, sink, now=2000, path=path)
    assert len(sink.sent) == 1


def test_repeat_alert_rearms_after_condition_clears(path):
    alerts.add(alerts.Alert("price", ["X"], op="<=", value=50, repeat=True))
    sink, feed = Sink(), Feed(X=40)
    alerts.run_due(feed, sink, now=1000, path=path)
    alerts.run_due(feed, sink, now=1100, path=path)  # still below: no second message
    assert len(sink.sent) == 1
    feed.prices["X"] = 60
    alerts.run_due(feed, sink, now=1200, path=path)
    feed.prices["X"] = 45
    alerts.run_due(feed, sink, now=1300, path=path)
    assert len(sink.sent) == 2


def test_not_due_before_interval(path):
    alerts.add(alerts.Alert("price", ["X"], op=">=", value=1, every=5))
    sink = Sink()
    alerts.run_due(Feed(X=0.5), sink, now=1000, path=path)
    called = []
    alerts.run_due(lambda *a: called.append(a), sink, now=1100, path=path)  # 100 s < 5 min
    assert not called


def test_every_close_waits_for_next_candle(path):
    a = alerts.Alert("price", ["X"], "1h", every="close")
    a.last_run = 3600 * 10 + 5
    assert not alerts.is_due(a, 3600 * 10 + 3000)
    assert alerts.is_due(a, 3600 * 11)


def test_indicator_alert(path):
    alerts.add(alerts.Alert("indicator", ["AAA"], "1d", indicator="rsi",
                            filters=[{"output": "value", "op": "<", "value": 30}], every="close"))
    sink = Sink()
    flat_down = lambda s, tf: pd.DataFrame(  # noqa: E731
        {"open": 1.0, "high": 1.0, "low": 1.0, "close": [100 - i for i in range(60)], "volume": 1.0},
        index=pd.date_range("2020-01-01", periods=60, tz="UTC"))
    lines = alerts.run_due(flat_down, sink, now=ts("2020-03-01"), path=path)
    assert lines and sink.sent[0][1] == "Indicator alert AAA"


def test_scan_reports_only_new_matches(path):
    alerts.add(alerts.Alert("scan", ["AAA", "BBB"], "1d", indicator="rsi",
                            filters=[{"output": "value", "op": ">", "value": 0}], every=1))
    sink = Sink()
    alerts.run_due(Feed(), sink, now=1000, path=path)
    assert sink.sent[0][0] == "scanner" and "AAA" in sink.sent[0][2] and "BBB" in sink.sent[0][2]
    alerts.run_due(Feed(), sink, now=1100, path=path)  # same matches: silent
    assert len(sink.sent) == 1
    assert set(alerts.load(path)[0].last_matches) == {"AAA", "BBB"}


def test_failing_alert_does_not_stop_others(path):
    alerts.add(alerts.Alert("price", ["BAD"], op=">=", value=1))
    alerts.add(alerts.Alert("price", ["OK"], op=">=", value=1))
    sink = Sink()

    def feed(sym, tf):
        if sym == "BAD":
            raise RuntimeError("no network")
        return Feed(OK=5)(sym, tf)

    lines = alerts.run_due(feed, sink, now=1000, path=path)
    assert any("failed" in line for line in lines) and len(sink.sent) == 1


def test_validate_rejects_bad_alerts():
    for bad in (alerts.Alert("price", [], op=">="), alerts.Alert("price", ["X"], op="=="),
                alerts.Alert("price", ["X"], "2s"), alerts.Alert("price", ["X"], every="abc"),
                alerts.Alert("indicator", ["X"], indicator="nope"),
                alerts.Alert("indicator", ["X"], indicator="rsi"),
                alerts.Alert("indicator", ["X"], indicator="rsi", filters=[{"output": "zzz", "op": "<", "value": 1}])):
        with pytest.raises(ValueError):
            alerts.validate(bad)


def test_store_roundtrip_remove_and_corrupt(path):
    a = alerts.add(alerts.Alert("price", ["X"], op=">", value=3))
    assert alerts.load(path)[0].id == a.id
    assert alerts.remove(a.id) and not alerts.remove(a.id)
    path.write_text("not json")
    assert alerts.load(path) == []


def test_watch_stops(path):
    alerts.add(alerts.Alert("price", ["X"], op=">=", value=1))
    out, calls = [], iter([False, True])
    alerts.watch(0, stop=lambda: next(calls), log_fn=out.append, fetch=Feed(X=2), notify_fn=Sink())
    assert len(out) == 1


def test_parse_price():
    assert alerts.parse_price(" >=100000") == (">=", 100000.0)
    with pytest.raises(ValueError):
        alerts.parse_price("100")


def test_cli(path, monkeypatch):
    from tradebot.cli.main import app

    run = CliRunner().invoke
    r = run(app, ["alert", "price", "BTC/USDT", ">=100000", "--every", "5"])
    assert r.exit_code == 0 and "added" in r.output
    r = run(app, ["alert", "indicator", "AAPL", "-i", "rsi", "--where", "value < 30"])
    assert r.exit_code == 0, r.output
    r = run(app, ["alert", "price", "X", "100"])
    assert r.exit_code != 0
    r = run(app, ["alert", "price", "X", ">1", "--every", "abc"])
    assert r.exit_code != 0
    r = run(app, ["alert", "list"])
    assert "BTC/USDT" in r.output and "value < 30" in r.output
    first = alerts.load(path)[0].id
    assert run(app, ["alert", "rm", first]).exit_code == 0
    assert run(app, ["alert", "rm", first]).exit_code != 0
    monkeypatch.setattr(alerts, "run_due", lambda: ["a1 fired"])
    r = run(app, ["watch", "--once"])
    assert r.exit_code == 0 and "a1 fired" in r.output


# -- wrong input and hand-edited files ------------------------------------------------------------------------
def test_a_corrupt_alerts_file_is_set_aside_not_overwritten(path):
    lost = '[{"kind": "price", "symbols": ["AAPL"], "op": ">", "value": 1},]'  # a trailing comma from a hand edit
    path.write_text(lost)
    alerts.add(alerts.Alert("price", ["MSFT"], op=">", value=3))
    assert (path.parent / (path.name + ".corrupt")).read_text() == lost


def test_after_setting_a_corrupt_file_aside_the_new_alert_is_stored(path):
    path.write_text("{oops")
    a = alerts.add(alerts.Alert("price", ["MSFT"], op=">", value=3))
    assert [x.id for x in alerts.load(path)] == [a.id]


def test_a_second_corrupt_file_does_not_overwrite_the_first_backup(path):
    path.write_text("first")
    alerts.add(alerts.Alert("price", ["X"], op=">", value=1))
    path.write_text("second")
    alerts.add(alerts.Alert("price", ["X"], op=">", value=1))
    backups = sorted(p.read_text() for p in path.parent.glob(path.name + ".corrupt*"))
    assert backups == ["first", "second"]


def test_a_valid_file_is_not_set_aside(path):
    alerts.add(alerts.Alert("price", ["X"], op=">", value=1))
    alerts.add(alerts.Alert("price", ["Y"], op=">", value=1))
    assert not list(path.parent.glob("*.corrupt*")) and len(alerts.load(path)) == 2


def test_entries_that_are_not_alerts_are_skipped_on_load(path):
    path.write_text('[{"kind": "price", "symbols": ["X"], "op": ">", "value": 1}, 3, "x", {"unknown_field": 1}]')
    assert [a.symbols for a in alerts.load(path)] == [["X"]]


@pytest.mark.parametrize("value, reason", [
    (float("nan"), "finite"), (float("inf"), "finite"), ("abc", "a number, not 'abc'"), (None, "a number"),
])
def test_a_price_alert_needs_a_finite_price(value, reason):
    with pytest.raises(ValueError, match=reason):
        alerts.validate(alerts.Alert("price", ["X"], op=">", value=value))


@pytest.mark.parametrize("every, reason", [(0, "at least 1 minute"), (-5, "at least 1 minute"), (0.5, "at least 1"),
                                          ("soon", "minutes or 'close'"), (None, "minutes or 'close'")])
def test_a_wrong_interval_is_rejected(every, reason):
    with pytest.raises(ValueError, match=reason):
        alerts.validate(alerts.Alert("price", ["X"], op=">", value=1, every=every))


def test_an_interval_written_as_text_is_read():
    assert alerts.validate(alerts.Alert("price", ["X"], op=">", value=1, every="15")).every == 15


def test_a_scan_alert_needs_symbols():
    with pytest.raises(ValueError, match="a scan alert needs symbols"):
        alerts.validate(alerts.Alert("scan", [], indicator="rsi", filters=[{"output": "value", "op": "<", "value": 30}]))


@pytest.mark.parametrize("text, expected", [("<=90000", ("<=", 90000.0)), ("  >  1.5e3 ", (">", 1500.0)),
                                            ("<-1", ("<", -1.0))])
def test_price_conditions_that_are_understood(text, expected):
    assert alerts.parse_price(text) == expected


@pytest.mark.parametrize("text", ["", ">=", "> abc", "> nan", ">= inf", "= 100", "=> 100", "100 <"])
def test_price_conditions_that_are_rejected_show_the_format(text):
    with pytest.raises(ValueError, match="use '>=100000'"):
        alerts.parse_price(text)


# -- once per finished candle (#419) ---------------------------------------------------------------------

def ts(text):
    return pd.Timestamp(text, tz="UTC").timestamp()


def candles(closes, start, freq):
    idx = pd.date_range(pd.Timestamp(start, tz="UTC"), periods=len(closes), freq=freq)
    return pd.DataFrame({"open": closes, "high": closes, "low": closes, "close": closes, "volume": 1.0}, index=idx)


def level_alert(path, timeframe, every="close", value=100):
    return alerts.add(alerts.Alert("price", ["X"], timeframe, op=">=", value=value, every=every, repeat=True), path)


def sent_at(path, df, now):
    sink = Sink()
    alerts.run_due(lambda s, tf: df, sink, now=now, path=path)
    return sink.sent


def cross_feed(now):
    """Hourly candles whose fast average crosses the slow one on the 11:00 candle; the candle that opens at each
    full hour starts at the last close, which hides the cross if it is taken for the last candle."""
    closes = [120 - i / 3 for i in range(60)] + [130.0] * 10
    df = candles(closes, "2026-12-22 23:00", "h")  # candle 60 opens on the 25th at 11:00
    df = df[df.index <= pd.Timestamp(now, unit="s", tz="UTC")]
    if df.index[-1] + pd.Timedelta(hours=1) > pd.Timestamp(now, unit="s", tz="UTC"):
        df = df.copy()
        df.iloc[-1, :4] = df["close"].iloc[-2]
    return df


def cross_alert(path):
    return alerts.add(alerts.Alert("indicator", ["X"], "1h", indicator="ma_cross", params={"fast": 5, "slow": 20},
                                   filters=[{"alert": "cross_up"}], every="close", repeat=True), path)


def test_a_cross_on_the_candle_that_just_closed_fires(path):
    cross_alert(path)
    now = ts("2026-12-25 12:00:05")
    assert [s[1] for s in sent_at(path, cross_feed(now), now)] == ["Indicator alert X"]


def test_no_cross_is_sent_while_its_candle_is_forming(path):
    cross_alert(path)
    forming = candles([120 - i / 3 for i in range(60)] + [130.0], "2026-12-22 23:00", "h")
    assert sent_at(path, forming, ts("2026-12-25 11:30")) == []


def test_a_cross_is_not_sent_again_at_the_next_close(path):
    cross_alert(path)
    noon, one = ts("2026-12-25 12:00:05"), ts("2026-12-25 13:00:05")
    sent_at(path, cross_feed(noon), noon)
    assert sent_at(path, cross_feed(one), one) == []


def test_a_level_touched_by_the_forming_candle_does_not_fire_a_close_alert(path):
    level_alert(path, "1h")
    assert sent_at(path, candles([90, 90, 110], "2026-12-25 10:00", "h"), ts("2026-12-25 12:00:05")) == []


def test_a_level_reached_by_the_closed_candle_fires_a_close_alert(path):
    level_alert(path, "1h")
    assert len(sent_at(path, candles([90, 110, 90], "2026-12-25 10:00", "h"), ts("2026-12-25 12:00:05"))) == 1


def test_an_alert_checked_every_minute_still_uses_the_forming_candle(path):
    level_alert(path, "1h", every=1)
    assert len(sent_at(path, candles([90, 90, 110], "2026-12-25 10:00", "h"), ts("2026-12-25 12:00:05"))) == 1


def test_a_scan_at_each_close_leaves_the_forming_candle_out(path):
    alerts.add(alerts.Alert("scan", ["X"], "1h", indicator="ma_cross", params={"fast": 5, "slow": 20},
                            filters=[{"alert": "cross_up"}], every="close"), path)
    forming = candles([120 - i / 3 for i in range(60)] + [130.0], "2026-12-22 23:00", "h")
    assert sent_at(path, forming, ts("2026-12-25 11:30")) == []


def test_a_symbol_without_a_closed_candle_is_reported(path):
    level_alert(path, "1h")
    df = candles([110], "2026-12-25 12:00", "h")
    [line] = alerts.run_due(lambda s, tf: df, Sink(), now=ts("2026-12-25 12:00:05"), path=path)
    assert "failed: no closed 1h candle yet for X" in line


@pytest.mark.parametrize("market, midnight", [
    ("crypto", "2026-12-21 00:00"), ("New York", "2026-12-21 05:00"), ("Frankfurt", "2026-12-20 23:00"),
    ("Tokyo", "2026-12-20 15:00"), ("Sydney", "2026-12-20 13:00")])
def test_the_day_that_just_ended_is_kept_and_the_new_one_is_not(market, midnight):
    days = candles([1, 2, 3], midnight, "D")  # the 21st, 22nd and 23rd, stamped with the exchange's midnight
    kept = alerts.closed_candles(days, "1d", ts("2026-12-23 00:00:05"))
    assert kept["close"].tolist() == [1, 2]


def test_the_last_day_before_a_holiday_is_kept():
    days = candles([1, 2, 3], "2026-12-21 05:00", "D")  # no candle after the 23rd
    assert alerts.closed_candles(days, "1d", ts("2026-12-26 00:00:05"))["close"].tolist() == [1, 2, 3]


def test_the_last_hour_of_a_short_session_is_kept():
    hours = candles([1, 2, 3], "2026-12-24 15:30", "h")  # New York closes at 18:00 on the 24th
    assert alerts.closed_candles(hours, "1h", ts("2026-12-24 19:00:05"))["close"].tolist() == [1, 2, 3]


def test_the_week_in_progress_is_left_out():
    weeks = candles([1, 2, 3], "2026-12-07 05:00", "7D")  # Mondays; the last is the 21st
    assert alerts.closed_candles(weeks, "1w", ts("2026-12-24 00:00:05"))["close"].tolist() == [1, 2]


def test_a_finished_month_is_kept_whatever_its_length():
    months = candles([1, 2, 3], "2026-01-01", "MS")
    assert alerts.closed_candles(months, "1mo", ts("2026-03-01 00:00:05"))["close"].tolist() == [1, 2]


# -- weekly and monthly candles (#419): the week starts on Monday; the 1970 epoch was a Thursday -----------

def due(timeframe, last_run, now):
    a = alerts.Alert("price", ["X"], timeframe, every="close", last_run=ts(last_run))
    return alerts.is_due(a, ts(now))


def test_a_weekly_alert_is_due_when_monday_begins():
    assert due("1w", "2026-12-16", "2026-12-21 00:00")


def test_a_weekly_alert_is_not_due_on_thursday():
    assert not due("1w", "2026-12-16", "2026-12-17 00:00")


def test_a_weekly_alert_is_not_due_on_sunday_night():
    assert not due("1w", "2026-12-16", "2026-12-20 23:59")


def test_a_monthly_alert_is_due_on_the_first():
    assert due("1mo", "2026-11-10", "2026-12-01 00:00")


def test_a_monthly_alert_is_not_due_within_the_month():
    assert not due("1mo", "2026-12-01 00:01", "2026-12-31 23:59")


def test_a_daily_alert_is_due_at_midnight():
    assert due("1d", "2026-12-16 12:00", "2026-12-17 00:00")
