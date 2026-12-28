# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Screener's conditions taken apart and put together (#448)."""

from decimal import Decimal

import pandas as pd
import pytest

from tradebot import fundamentals, screener
from tradebot import screen_filters as sf


def test_the_table_has_exactly_the_screeners_columns():
    assert set(sf.COLUMNS) == set(screener.COLUMNS) - {"symbol"} | set(fundamentals.SCREEN_COLUMNS)
    assert {k for k, c in sf.COLUMNS.items() if c.stocks} == set(fundamentals.SCREEN_COLUMNS)
    for c in sf.COLUMNS.values():
        assert c.label and c.text and c.group in sf.GROUPS
        for value in c.typical:
            assert sf.parse_filter(f"{c.key} > {value}")
    names = [n for c in sf.COLUMNS.values() for n in {c.key, c.label.lower(), c.brief.lower()}]
    assert len(names) == len(set(names)), "a name must mean one column"


@pytest.mark.parametrize("text, column, op, value, shown", [
    ("rsi < 35", "rsi", "<", Decimal(35), "35"),
    ("close>sma200", "close", ">", "sma200", "200-day"),
    ("dividend_yield >= 0.03", "dividend_yield", ">=", Decimal("0.03"), "3 %"),
    ("change_1m > -0.105", "change_1m", ">", Decimal("-0.105"), "-10.5 %"),
    ("market_cap > 1e10", "market_cap", ">", Decimal("1e10"), "10B"),
    ("market_cap < 1234567.5", "market_cap", "<", Decimal("1234567.5"), "1.2345675M"),
    ("volume_ratio > 2.0", "volume_ratio", ">", Decimal(2), "2×"),
    ("days_to_earnings <= 14", "days_to_earnings", "<=", Decimal(14), "14"),
    ("change_1d != 0", "change_1d", "!=", Decimal(0), "0 %"),
])
def test_a_condition_there_and_back(text, column, op, value, shown):
    cond = sf.parse_filter(text)
    assert (cond.column, cond.op, cond.value) == (column, op, value)
    assert sf.show_value(column, value) == shown
    assert sf.read_value(column, shown) == value
    again = sf.parse_filter(cond.text)
    assert again == cond


def test_the_filter_written_again_selects_the_same_rows():
    table = pd.DataFrame({"rsi": [10.0, 29.9999999, 30.0, float("nan")], "profit_margin": [0.07, 0.29, 0.1, 0.3],
                          "close": [1.0, 2.0, 3.0, 4.0], "sma50": [2.0, 2.0, 2.0, float("nan")]})
    for text in ("rsi < 29.9999999", "rsi<=3e1", "rsi != 30", "profit_margin > .07", "profit_margin == 0.29", "close >= sma50"):
        cond = sf.parse_filter(text)
        # through the text the page shows, too
        shown = sf.Condition(cond.column, cond.op, sf.read_value(cond.column, sf.show_value(cond.column, cond.value)))
        for written in (cond.text, shown.text):
            assert table.query(written, engine="python").equals(table.query(text, engine="python")), written


@pytest.mark.parametrize("text", [
    "close > sma50 * 1.02", "rsi < 30 or rsi > 70", "10 < rsi < 30", "35 > rsi", "(rsi < 35)", "symbol == 'KO'", "rsi < 030",
    "foo > 3", "rsi < foo", "rsi", "rsi <", "", f"close > 0.{'1' * 40}"])
def test_what_is_no_simple_condition_is_left_alone(text):
    assert sf.parse_filter(text) is None


def test_values_typed_by_hand():
    assert sf.read_value("dividend_yield", "3%") == sf.read_value("dividend_yield", " 3 ") == Decimal("0.03")
    assert sf.read_value("market_cap", "1.5b") == Decimal("1.5e9")
    assert sf.read_value("close", "200-DAY average") == "sma200"
    assert sf.read_value("change_1d", "−2 %") == Decimal("-0.02")
    for column, text, said in (("rsi", "", "Type a number"), ("rsi", "3%", "not a percentage"), ("rsi", "abc", "neither"),
                               ("market_cap", "1,000", "comma"), ("close", "Price", "another column")):
        with pytest.raises(ValueError, match=said):
            sf.read_value(column, text)


@pytest.mark.parametrize("text, column, op, rest", [
    ("div", None, None, "div"), ("close", None, None, "close"), ("close ", "close", None, ""), ("Price be", "close", None, "be"),
    ("close>", "close", ">", ""), ("close >= 3", "close", ">=", "3"), ("Dividend yield at least 3", "dividend_yield", ">=", "3"),
    ("rsi is n", "rsi", None, "is n"), ("rsi is not 5", "rsi", "!=", "5"), ("rsi is 5", "rsi", "==", "5"),
    ("Change, 1 day above ", "change_1d", ">", ""), ("closed > 3", None, None, "closed > 3")])
def test_a_draft_knows_what_comes_next(text, column, op, rest):
    assert sf.read_draft(text) == sf.Draft(column, op, rest)


def test_a_filter_keeps_its_meaning_and_words_mean_what_the_page_shows():
    assert sf.parse_draft("dividend_yield > 0.03").text == "dividend_yield > 0.03"
    assert sf.parse_draft("Dividend yield above 3").text == "dividend_yield > 0.03"
    assert sf.parse_draft("dividend_yield > 3%").text == "dividend_yield > 0.03"
    assert sf.parse_draft("close > sma200").words == "Price above 200-day average"
    assert sf.parse_draft("Price above 50-day").text == "close > sma50"
    assert sf.parse_draft("close > ") is None and sf.parse_draft("close > sma") is None


def test_suggested_columns():
    def keys(found):
        return [c.key for c in found]

    named, about = sf.find_columns("div")
    assert keys(named) == ["dividend_yield"]
    assert keys(sf.find_columns("RSI")[0])[0] == "rsi"
    assert {"sma50", "sma200"} <= set(keys(sum(sf.find_columns("average"), [])))
    assert "atr_pct" in keys(sf.find_columns("volatility")[1])
    assert len(sf.find_columns("")[0]) == len(sf.COLUMNS)
    assert keys(sf.comparable("close")) == ["sma50", "sma200"]


def test_a_broken_filter_says_what_is_wrong():
    for fine in ("rsi < 35", "close > sma50 * 1.02", "rsi < 30 or rsi > 70", "rsi < rsi.mean()", "symbol == 'KO'", "not (pe > 5)"):
        assert sf.check(fine) == ""
    assert "‘foo’" in sf.check("foo > 3")
    for broken in ("rsi <", "rsi", "rsi = 5", "close + 1", "rsi < 30 30", "symbol > 3"):
        assert sf.check(broken), broken


def test_the_columns_a_filter_uses():
    assert sf.columns_in("close > sma50 * 1.02 and pe < 9") == ["close", "sma50", "pe"]
    assert sf.split_filters(" rsi < 3 ;; close > 1;") == ["rsi < 3", "close > 1"]
