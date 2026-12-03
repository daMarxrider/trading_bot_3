# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The calendar event's detail (#266): explanations, actual values and surprise, history, moves."""

from datetime import UTC, datetime, timedelta

import pandas as pd
import pytest

from tradebot import econ_detail as d
from tradebot.economic import EconEvent


def at(y, m, day, h=13, minute=30):
    return datetime(y, m, day, h, minute, tzinfo=UTC)


NFP = EconEvent(at(2026, 12, 4), "Non-Farm Employment Change", "USD", "high", "jobs", "92K", "165K")
VALUES = {"CES0000000001": {"2026-07": 158_800.0, "2026-08": 158_873.0, "2026-09": 159_015.0,
                            "2026-10": 159_180.0},
          "CUSR0000SA0": {"2026-09": 336.298, "2026-10": 337.476},
          "TOTAL": {"2026-11": 3.7, "2026-10": 4.0}}


@pytest.mark.parametrize("title, topic", [
    ("CPI m/m", "inflation"), ("Core PPI m/m", "inflation"), ("FOMC Statement", "rates"),
    ("Official Bank Rate", "rates"), ("ADP Non-Farm Employment Change", "jobs"),
    ("Unemployment Claims", "jobs"), ("ISM Services PMI", "growth"), ("Prelim GDP q/q", "growth"),
    ("President Speaks", "other")])
def test_every_release_has_a_filter(title, topic):
    assert d.topic(title) == topic


def test_the_explanation_is_the_most_specific_one_and_names_the_currencys_markets():
    assert "private payroll" in d.about("ADP Non-Farm Employment Change", "USD")[0]
    assert "without food and energy" in d.about("Core CPI m/m", "USD")[0]
    assert "euro" in d.about("CPI Flash Estimate y/y", "EUR")[1]
    assert d.about("President Speaks", "USD")[0] == ""


def test_an_actual_is_the_series_figure_for_the_month_the_release_reports():
    november = EconEvent(at(2026, 11, 6), NFP.title, "USD", forecast="130K")
    later = at(2026, 11, 7)
    assert d.actual(november, VALUES, later) == 165.0  # October's change, released in November
    assert d.actual(NFP, VALUES, later) is None, "not released yet"
    cpi = EconEvent(at(2026, 11, 12), "CPI m/m", "USD")
    assert d.actual(cpi, VALUES, later + timedelta(days=9)) == 0.4
    flash = EconEvent(at(2026, 11, 30, 10), "CPI Flash Estimate y/y", "EUR")
    final = EconEvent(at(2026, 11, 18, 10), "Final CPI y/y", "EUR")
    now = at(2026, 12, 3)
    assert (d.actual(flash, VALUES, now), d.actual(final, VALUES, now)) == (3.7, 4.0)
    assert d.actual(EconEvent(at(2026, 11, 2), "ISM Services PMI", "USD"), VALUES, now) is None


def test_surprise_needs_a_forecast_in_the_same_unit():
    assert d.surprise(165.0, "130K", "K") == 35.0
    assert d.surprise(0.2, "0.3%", "%") == -0.1
    assert d.surprise(0.2, "52.1", "%") is None and d.surprise(None, "1%", "%") is None
    assert d.surprise_text(35.0, "K") == "+35K"
    assert d.surprise_text(-0.1, "%") == chr(0x2212) + "0.1%"
    assert d.surprise_text(0.0, "%") == "±0.0%" and d.surprise_text(None, "%") == "—"


def test_history_has_an_actual_per_month_and_forecast_and_time_only_where_known():
    seen = EconEvent(at(2026, 11, 6), NFP.title, "USD", forecast="130K")
    rows = d.history(NFP, [seen, NFP], VALUES, at(2026, 12, 3))
    assert [r.month for r in rows] == ["2026-10", "2026-09", "2026-08"]
    assert (rows[0].actual, rows[0].forecast, rows[0].diff) == ("165K", "130K", 35.0)
    assert (rows[1].actual, rows[1].forecast, rows[1].diff) == ("142K", "—", None)
    assert rows[1].time is not None and rows[1].time.month == 10, "the jobs report rule dates it"


def test_a_release_without_a_series_lists_the_weeks_the_app_has_seen():
    ism = EconEvent(at(2026, 12, 2), "ISM Services PMI", "USD", forecast="52.1")
    before = EconEvent(at(2026, 11, 4), ism.title, "USD", forecast="51.0")
    rows = d.history(ism, [before, ism], {}, at(2026, 12, 3))
    assert [(r.time, r.actual, r.forecast) for r in rows] == [(before.time, "—", "51.0")]


def test_moves_are_measured_from_the_release_hour_and_a_day_not_yet_over_is_unknown():
    index = pd.date_range("2026-11-06 12:00", periods=30, freq="h", tz="UTC")
    candles = pd.DataFrame({"open": 100.0, "close": 100.0}, index=index)
    candles.loc[index[1], "close"] = 102.0  # the release hour, 13:00
    candles.loc[index[24], "close"] = 95.0  # 23 hours later: closes a day after
    [move] = d.moves([at(2026, 11, 6)], candles)
    assert (move.hour, move.day) == (pytest.approx(2.0), pytest.approx(-5.0))
    [short] = d.moves([at(2026, 11, 6)], candles.iloc[:10])
    assert short.day is None and short.hour is not None
    assert d.moves([at(2026, 10, 1)], candles) == [], "no candles then"
    assert d.typical([move, short]) == (pytest.approx(2.0), pytest.approx(5.0))


def test_candles_that_start_on_the_half_hour_are_measured_from_the_candle():
    index = pd.date_range("2026-11-06 13:30", periods=30, freq="h", tz="UTC")
    candles = pd.DataFrame({"open": 100.0, "close": 101.0}, index=index)
    [move] = d.moves([at(2026, 11, 6)], candles)
    assert (move.hour, move.day) == (pytest.approx(1.0), pytest.approx(1.0))


def test_a_market_closed_at_the_release_is_measured_from_the_close_before_it():
    index = pd.DatetimeIndex(["2026-11-05 20:30", "2026-11-06 14:30", "2026-11-06 15:30"],
                             tz="UTC")
    candles = pd.DataFrame({"open": [99.0, 104.0, 105.0], "close": [100.0, 103.0, 106.0]},
                           index=index)
    [move] = d.moves([at(2026, 11, 6)], candles)
    assert move.hour == pytest.approx(3.0) and move.day is None, "the gap at the open counts"


def test_countdown_and_the_next_high_impact_release():
    now = at(2026, 12, 3, 15, 50)
    assert d.countdown(NFP.time, now) == "in 21 h 40 min"
    assert d.countdown(now + timedelta(minutes=5), now) == "in 5 min"
    assert d.countdown(now + timedelta(days=6), now) == "in 6 days"
    assert d.countdown(now - timedelta(minutes=5), now) == "released"
    low = EconEvent(now + timedelta(hours=1), "x", "USD", "low")
    assert d.next_high([low, NFP], now) == NFP


def test_the_sources_answers_parse_and_a_failing_one_leaves_the_others(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    bls = {"Results": {"series": [{"seriesID": "LNS14000000", "data": [
        {"year": "2026", "period": "M10", "value": "4.1"},
        {"year": "2026", "period": "M09", "value": "-"},
        {"year": "2025", "period": "M13", "value": "4.0"}]}]}}
    eu = {"dimension": {"time": {"category": {"index": {"2026-10": 0, "2026-11": 1}}}},
          "value": {"1": 3.7}}

    def get(url, body=None):
        if "bls" in url:
            return bls
        if url.endswith("=TOTAL"):
            return eu
        raise OSError("down")

    values = d.fetch_values(get)
    assert values == {"LNS14000000": {"2026-10": 4.1}, "TOTAL": {"2026-11": 3.7}}
    calls = []
    assert d.load_values(fetch=lambda: calls.append(1) or values) == values
    assert d.load_values(fetch=lambda: calls.append(1) or {}) == values and calls == [1]
