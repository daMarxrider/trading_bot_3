# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The product-name resolver under the ticker (#310): no Qt, no network."""

from tradebot.names import NAMES, Names, ticker_text


def lookup_from(table: dict[str, str], asked: list[str] | None = None):
    def lookup(symbol: str):
        if asked is not None:
            asked.append(symbol)
        return table.get(symbol)

    return lookup


def test_an_unknown_name_is_empty_so_the_row_shows_the_ticker_alone():
    names = Names(lookup_from({}))
    assert names.name("TMP.DE") == ""
    names.fetch(["TMP.DE"])
    assert names.name("TMP.DE") == ""


def test_fetch_fills_names_and_asks_once_per_symbol():
    asked: list[str] = []
    names = Names(lookup_from({"SAP.DE": "SAP SE"}, asked))
    assert names.fetch(["SAP.DE", "TMP.DE"]) is True
    assert names.fetch(["SAP.DE", "TMP.DE"]) is False  # nothing new: no second lookup
    assert asked == ["SAP.DE", "TMP.DE"]
    assert names.name("SAP.DE") == "SAP SE"


def test_a_remembered_description_wins_over_the_lookup_and_is_not_asked_for():
    asked: list[str] = []
    names = Names(lookup_from({"UU2.DE": "Lookup Inc."}, asked))
    names.remember("UU2.DE", "  Example   Holdings Inc. ")
    names.fetch(["UU2.DE"])
    assert names.name("UU2.DE") == "Example Holdings Inc." and asked == []


def test_a_learned_name_never_replaces_a_known_one():
    names = Names(lookup_from({}))
    names.remember("AAA.DE", "Alpha Example ETF")
    names.learn("AAA.DE", "Other")
    names.learn("BBB.DE", "Beta Example AG")
    names.learn("CCC.DE", "")
    assert [names.name(s) for s in ("AAA.DE", "BBB.DE", "CCC.DE")] == ["Alpha Example ETF", "Beta Example AG", ""]


def test_a_failing_lookup_leaves_a_bare_ticker_and_is_not_retried():
    calls = []

    def offline(symbol):
        calls.append(symbol)
        raise ConnectionError("offline")

    names = Names(offline)
    assert names.fetch(["SAP.DE"]) is False
    names.fetch(["SAP.DE"])
    assert names.name("SAP.DE") == "" and calls == ["SAP.DE"]


def test_a_ratio_shows_both_legs_on_one_line_and_its_ticker_with_a_division_sign():
    names = Names(lookup_from({"AAA.DE": "Alpha ETF", "BBB.DE": "Beta AG"}))
    names.fetch(["AAA.DE:BBB.DE"])  # the legs are looked up, not the pair
    assert names.name("AAA.DE:BBB.DE") == "Alpha ETF ÷ Beta AG"
    assert ticker_text("AAA.DE:BBB.DE") == "AAA.DE ÷ BBB.DE"


def test_a_ratio_with_one_unknown_leg_shows_that_legs_ticker_and_none_gives_nothing():
    names = Names(lookup_from({"AAA.DE": "Alpha ETF"}))
    names.fetch(["AAA.DE:TMP.DE", "TMP.DE:ZZZ.DE"])
    assert names.name("AAA.DE:TMP.DE") == "Alpha ETF ÷ TMP.DE"
    assert names.name("TMP.DE:ZZZ.DE") == ""


def test_a_perpetual_contract_is_one_symbol_not_a_ratio():
    assert ticker_text("BTC/USDT:USDT") == "BTC/USDT:USDT"


def test_the_process_wide_resolver_is_reset_between_tests():
    assert NAMES.name("SAP.DE") == ""


def test_a_currency_is_asked_for_once_and_an_empty_answer_is_not_kept(tmp_path, monkeypatch):
    from tradebot import symbols

    monkeypatch.setattr(symbols, "_symbols_dir", lambda: tmp_path)
    asked: list[str] = []

    def fetch(symbol):
        asked.append(symbol)
        return {"ABC.DE": "EUR"}.get(symbol, "")

    got = [symbols.kept_currency(s, fetch) for s in ("ABC.DE", "ABC.DE", "NOPE", "NOPE")]
    assert got == ["EUR", "EUR", "", ""] and asked == ["ABC.DE", "NOPE", "NOPE"]
