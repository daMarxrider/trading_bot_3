# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Symbol search for autocompletion (no network: fake sources)."""

import sys
import types

from dataclasses import replace

import pytest

from tradebot.symbols import CryptoPairs, SymbolMatch, SymbolSearch, meant, near, rank, score, yahoo_search

APPLE = SymbolMatch("AAPL", "Apple Inc.", "NASDAQ", "stock")
HOSPITALITY = SymbolMatch("APLE", "Apple Hospitality REIT, Inc.", "NYSE", "stock")
SOL = SymbolMatch("SOL/USDT", "SOL / USDT", "binance", "crypto")


def test_rank_orders_exact_prefix_name_contains():
    assert rank("aapl", APPLE) == 0
    assert rank("sol", SOL) == 0  # the base of a pair counts as the symbol
    assert rank("aa", APPLE) == 1
    assert rank("apple", APPLE) == 2 and rank("hosp", HOSPITALITY) == 2  # any word of the name
    assert rank("pl", APPLE) == 3
    assert rank("xyz", APPLE) is None and rank("  ", APPLE) is None


def test_label():
    assert APPLE.label == "AAPL — Apple Inc. · NASDAQ · stock"
    assert SymbolMatch("SAP.DE", kind="watchlist").label == "SAP.DE · watchlist"


def test_local_first_ranked_and_deduplicated():
    remote = [HOSPITALITY, APPLE, SymbolMatch("AAPL.TO", "Apple Inc.", "Toronto", "stock")]
    s = SymbolSearch(lambda: ["MSFT", "AAPL", "AAPL"], remote=[lambda q: remote])
    out = [m.symbol for m in s.search("aapl")]
    assert out == ["AAPL", "AAPL.TO"]  # watchlist AAPL once, the remote duplicate dropped
    assert s.search("aapl")[0].kind == "watchlist"
    assert [m.symbol for m in s.search("apple")] == ["APLE", "AAPL", "AAPL.TO"]  # name matches, source order


def test_failing_source_falls_back_to_local():
    def offline(query):
        raise ConnectionError("no network")

    s = SymbolSearch(lambda: ["SAP.DE"], remote=[offline, lambda q: [SOL]])
    assert [m.symbol for m in s.search("sa")] == ["SAP.DE"]
    assert [m.symbol for m in s.search("sol")] == ["SOL/USDT"]


def test_limit():
    many = [SymbolMatch(f"AB{i}") for i in range(50)]
    assert len(SymbolSearch(remote=[lambda q: many], limit=7).search("ab")) == 7


def test_yahoo_search_filters_types_and_maps_crypto(monkeypatch):
    quotes = [
        {"symbol": "AAPL", "longname": "Apple Inc.", "exchDisp": "NASDAQ", "quoteType": "EQUITY"},
        {"symbol": "AAPL261218C00200000", "shortname": "AAPL Dec 2026 200 call", "exchDisp": "OPR", "quoteType": "OPTION"},
        {"symbol": "SOL-USD", "shortname": "Solana USD", "exchDisp": "CCC", "quoteType": "CRYPTOCURRENCY"},
        {"symbol": "GC=F", "shortname": "Gold", "exchDisp": "COMEX", "quoteType": "FUTURE"},
        {"symbol": "EURUSD=X", "shortname": "EUR/USD", "exchDisp": "CCY", "quoteType": "CURRENCY"},
    ]
    fake = types.SimpleNamespace(Search=lambda query, max_results, news_count, enable_fuzzy_query: types.SimpleNamespace(quotes=quotes))
    monkeypatch.setitem(sys.modules, "yfinance", fake)
    assert yahoo_search("apple") == [APPLE, SymbolMatch("SOL/USD", "Solana USD", "CCC", "crypto"),
                                     SymbolMatch("GC=F", "Gold", "COMEX", "future"),
                                     SymbolMatch("EURUSD=X", "EUR/USD", "CCY", "forex")]  # options are dropped


def test_crypto_pairs_fall_back_sort_and_load_once(monkeypatch):
    loads = []

    class Down:
        def load_markets(self):
            raise ConnectionError("geo-blocked")

    class Up:
        def load_markets(self):
            loads.append(1)
            return {
                "SOL/BTC": {"symbol": "SOL/BTC", "base": "SOL", "quote": "BTC", "spot": True},
                "SOL/USDT": {"symbol": "SOL/USDT", "base": "SOL", "quote": "USDT", "spot": True},
                "SOL/USDT:USDT": {"symbol": "SOL/USDT:USDT", "base": "SOL", "quote": "USDT", "spot": False},
                "OLD/USDT": {"symbol": "OLD/USDT", "base": "OLD", "quote": "USDT", "spot": True, "active": False},
                "SOL/TRY": {"symbol": "SOL/TRY", "base": "SOL", "quote": "TRY", "spot": True},
            }

    monkeypatch.setitem(sys.modules, "ccxt", types.SimpleNamespace(first=Down, second=Up))
    pairs = CryptoPairs(["first", "second"])
    assert [m.symbol for m in pairs.load()] == ["SOL/USDT", "SOL/BTC"]  # spot, active, common quotes; USDT first
    pairs.load()
    assert loads == [1]  # cached for the session


# -- the completer in the GUI -----------------------------------------------------------------------
@pytest.fixture
def qt_app():
    import os

    os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
    pytest.importorskip("PyQt6")
    from PyQt6.QtWidgets import QApplication

    return QApplication.instance() or QApplication([])


QApplication = None  # marks this as a GUI module for the conftest's GC handling


def wait_until(app, condition, timeout=3.0):
    import time

    from PyQt6.QtCore import QThreadPool

    end = time.monotonic() + timeout
    while time.monotonic() < end and not condition():
        QThreadPool.globalInstance().waitForDone(20)
        app.processEvents()
    return condition()


def test_completer_shows_local_then_remote_and_inserts_symbol(qt_app, tmp_path):
    from PyQt6.QtTest import QTest

    from tradebot.gui.chart import ChartView
    from tradebot.gui.theme import ThemeManager

    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("dark")
    queries = []

    def remote(query):
        queries.append(query)
        return [APPLE, HOSPITALITY]

    chart = ChartView(None, themes, ["AAPL"], symbol_search=SymbolSearch(lambda: ["AAPL"], remote=[remote]))
    loads = []
    chart.load = lambda: loads.append(chart.symbol.text())
    chart.show()
    chart.symbol.setFocus()
    chart.symbol.clear()
    QTest.keyClicks(chart.symbol, "ap")
    model = chart.symbols.model
    assert [model.item(i).text() for i in range(model.rowCount())] == ["AAPL · watchlist"]  # instant, local
    QTest.keyClicks(chart.symbol, "ple")
    assert wait_until(qt_app, lambda: model.rowCount() == 2)
    assert queries == ["apple"]  # debounced: one search after the pause, not one per key
    assert model.item(1).text() == "APLE — Apple Hospitality REIT, Inc. · NYSE · stock"  # equal rank: source order

    chart.symbols.completer.activated[str].emit(model.item(0).data(chart.symbols.SYMBOL_ROLE))
    assert chart.symbol.text() == "AAPL"  # the plain symbol, not the label
    assert loads == ["AAPL"]  # choosing a suggestion loads the chart


def test_stale_remote_results_are_dropped(qt_app, tmp_path):
    from PyQt6.QtWidgets import QLineEdit

    from tradebot.gui.common import SymbolCompleter

    edit = QLineEdit()
    edit.show()
    edit.setFocus()
    completer = SymbolCompleter(edit, SymbolSearch(remote=[]))
    edit.setText("appl")
    completer._pending = "appl"
    completer._remote_done("app", [APPLE])  # an older search finished after the user typed on
    assert completer.model.rowCount() == 0
    completer._remote_done("appl", [APPLE])
    assert completer.model.rowCount() == 1
    completer.model.clear()
    edit.editingFinished.emit()  # Enter pressed / field left before the search finished
    completer._remote_done("appl", [APPLE])
    assert completer.model.rowCount() == 0


def test_symbol_name_for_stocks_and_crypto_pairs():
    from tradebot.symbols import symbol_name

    names = {"AAPL": [APPLE, HOSPITALITY], "BTC-USD": [SymbolMatch("BTC/USD", "Bitcoin USD", "CCC", "crypto")],
             "ETH-USD": [SymbolMatch("ETH/USD", "Ethereum USD", "CCC", "crypto")]}
    search = lambda q: names.get(q, [])  # noqa: E731
    assert symbol_name("AAPL", search) == "Apple Inc."  # the exact ticker, not the first result
    assert symbol_name("BTC/USDT", search) == "Bitcoin / TetherUS"  # common quotes from the table
    assert symbol_name("BTC/ETH", search) == "Bitcoin / Ethereum"
    assert symbol_name("BTC/XYZ", search) == "Bitcoin / XYZ"  # unknown quote: its ticker
    assert symbol_name("NOPE", search) is None and symbol_name("NOPE/USDT", search) is None

    def offline(q):
        raise ConnectionError

    assert symbol_name("MSFT", offline) is None  # no name, no error


def test_symbol_name_falls_back_to_the_chart_for_listings_the_search_leaves_out():
    from tradebot.symbols import symbol_name

    asked = []

    def chart(ticker):
        asked.append(ticker)
        return {"XYZ.F": "Example All-World UCITS ETF"}.get(ticker)

    search = lambda q: [APPLE] if q == "AAPL" else []  # noqa: E731
    assert symbol_name("XYZ.F", search, chart) == "Example All-World UCITS ETF"
    assert symbol_name("AAPL", search, chart) == "Apple Inc." and asked == ["XYZ.F"]  # the search answered
    assert symbol_name("NOPE.F", search, chart) is None  # neither knows it

    def offline(ticker):
        raise ConnectionError

    assert symbol_name("ABC.F", search, offline) is None  # no name, no error
    assert symbol_name("BTC/XYZ", lambda q: [], chart) is None and "BTC/XYZ" not in asked  # pairs: no chart


# -- ISIN, WKN and ETF share classes (#263) ---------------------------------------------
from tradebot import symbols as symbols_mod  # noqa: E402
from tradebot.symbols import figi_matches, is_isin, is_wkn, share_class  # noqa: E402


def test_isins_pass_the_check_digit_and_wkns_are_six_characters_with_a_digit():
    assert is_isin("US0378331005") and is_isin("de0007164600") and is_isin(" IE00B3RBWM25 ")
    assert not is_isin("US0378331006"), "bad check digit: plain text"
    assert not is_isin("APPLEINC1234") and not is_isin("US03783310")
    assert is_wkn("865985") and is_wkn("a0rpwh") and is_wkn("716460")
    assert not is_wkn("NVIDIA") and not is_wkn("A0RPWHX") and not is_wkn("A0RPWO"), "no O or I"


def test_share_class_from_the_name_for_etfs_and_funds_only():
    def etf(name):
        return SymbolMatch("X", name, "", "ETF")

    assert share_class(etf("Vanguard FTSE All-World UCITS ETF USD Acc")) == "Acc"
    assert share_class(etf("iShares Core MSCI World UCITS ETF USD (Acc)")) == "Acc"
    assert share_class(etf("iShares MSCI World UCITS ETF USD (Dist)")) == "Dist"
    assert share_class(etf("Xtrackers MSCI World UCITS ETF 1D")) == ""
    assert share_class(etf("Vanguard FTSE All-World UCITS ETF")) == "", "the name doesn't say"
    accenture = SymbolMatch("ACC", "Accenture Acc", "", "stock")
    assert share_class(accenture) == "", "stocks have no class"
    assert etf("iShares MSCI World UCITS ETF USD (Dist)").label.endswith("· ETF · Dist")


def test_an_isin_finds_what_the_sources_return_for_it_labelled_but_never_crypto_pairs():
    """Yahoo answers an ISIN with a listing whose name and ticker don't contain it; rank() drops
    that, so the ISIN path keeps it. The crypto source lists every pair for any query."""
    yahoo = [SymbolMatch("SAP.DE", "SAP SE", "XETRA", "stock")]
    s = SymbolSearch(remote=[lambda q: [SOL], lambda q: yahoo if q == "DE0007164600" else []])
    found = s.search("DE0007164600")
    assert [(m.symbol, m.via) for m in found] == [("SAP.DE", "ISIN DE0007164600")]
    assert "ISIN DE0007164600" in found[0].label
    assert s.search("DE0007164601") == [], "an invalid ISIN is plain text: nothing contains it"


SAP_FIGI = [{"data": [
    {"exchCode": "SW", "ticker": "SAP", "name": "SAP SE", "securityType": "Common Stock"},
    {"exchCode": "GF", "ticker": "SAP", "name": "SAP SE", "securityType": "Common Stock"},
    {"exchCode": "GY", "ticker": "SAP", "name": "SAP SE", "securityType": "Common Stock"},
    {"exchCode": "US", "ticker": "SAP", "name": "SAP SE", "securityType": "ADR"},
    {"exchCode": "GS", "ticker": "SAP", "name": "SAP SE", "securityType": "Common Stock"},
]}]


def test_openfigi_listings_put_xetra_first_then_euro_venues_then_the_us_line():
    got = figi_matches(SAP_FIGI, "WKN 716460")
    assert [(m.symbol, m.exchange) for m in got] == [("SAP.DE", "XETRA"), ("SAP.F", "Frankfurt"),
                                                    ("SAP.SG", "Stuttgart")], "at most three"
    assert {m.via for m in got} == {"WKN 716460"} and got[0].name == "SAP SE"
    assert got[0].kind == "stock"
    assert figi_matches([{"warning": "No identifier found."}], "WKN 000000") == []


def test_a_wkn_offers_the_security_ahead_of_a_ticker_with_the_same_digits(monkeypatch):
    from tradebot import isin as isin_mod

    def mapping(ids, id_type, timeout):
        return SAP_FIGI if (ids, id_type) == (["716460"], "ID_WERTPAPIER") else [{}]

    monkeypatch.setattr(isin_mod, "openfigi_mapping", mapping)
    taiwan = SymbolMatch("716460.TWO", "", "Taipei Exchange", "stock")
    s = SymbolSearch(remote=[symbols_mod.openfigi_search, lambda q: [taiwan]])
    assert [m.symbol for m in s.search("716460")][:4] == ["SAP.DE", "SAP.F", "SAP.SG", "716460.TWO"]
    assert symbols_mod.openfigi_search("apple") == [], "text queries never reach OpenFIGI"


def test_a_name_search_shows_each_share_class_before_a_second_listing_of_one():
    def etf(symbol, name):
        return SymbolMatch(symbol, name, "", "ETF")

    acc = "Vanguard FTSE All-World UCITS ETF USD Acc"
    remote = [etf("VWCE.DE", acc), etf("VWRA.L", acc), etf("VWCE.MI", acc),
              etf("VWRL.AS", "Vanguard FTSE All-World UCITS ETF (Dist)"),
              SymbolMatch("VEU", "Vanguard FTSE All-World ex-US Index Fund", "", "ETF")]
    got = SymbolSearch(remote=[lambda q: remote]).search("vanguard ftse")
    assert [m.symbol for m in got] == ["VWCE.DE", "VWRL.AS", "VEU", "VWRA.L", "VWCE.MI"]
    assert [share_class(m) for m in got[:2]] == ["Acc", "Dist"]


def test_an_etf_whose_name_hides_its_class_is_dist_when_it_paid_dividends():
    def etf(symbol, name):
        return SymbolMatch(symbol, name, "", "ETF")

    remote = [etf("VWRL.AS", "Vanguard FTSE All-World UCITS ETF"),
              etf("NEW.DE", "New World UCITS ETF"),
              etf("VWCE.DE", "Vanguard FTSE All-World UCITS ETF USD Acc")]
    asked = []

    def payouts(symbol):
        asked.append(symbol)
        return {"VWRL.AS": True, "NEW.DE": False}[symbol]

    got = SymbolSearch(remote=[lambda q: remote], payouts=payouts).search("ucits")
    assert [(m.symbol, share_class(m)) for m in got] == [
        ("VWRL.AS", "Dist"), ("NEW.DE", ""), ("VWCE.DE", "Acc")], "no payouts: unknown, not Acc"
    assert asked == ["VWRL.AS", "NEW.DE"], "only where the name doesn't say"
    assert [share_class(m) for m in SymbolSearch(remote=[lambda q: remote]).search("ucits")] == [
        "", "", "Acc"], "without a payouts check, nothing is guessed"


def test_every_listing_of_an_isin_shares_the_class_one_of_them_shows():
    name, via = "Vanguard FTSE All-World UCITS ETF", "ISIN IE00B3RBWM25"
    listings = [SymbolMatch("VGWL.F", name, "Frankfurt", "ETF", via),
                SymbolMatch("VGWL.SG", name, "Stuttgart", "ETF", via)]
    s = SymbolSearch(remote=[lambda q: listings], payouts=lambda sym: True if sym == "VGWL.F" else None)
    assert [share_class(m) for m in s.search("IE00B3RBWM25")] == ["Dist", "Dist"]


FUND = "Example Global Index UCITS ETF"


def _etf(symbol, suffix=""):
    return SymbolMatch(symbol, f"{FUND} USD {suffix}".strip(), "", "ETF")


def test_sibling_of_finds_the_other_class_of_the_same_fund_only():
    from tradebot.symbols import class_note, sibling_of

    acc, dist = _etf("EXA.DE", "Accumulating"), _etf("EXD.DE", "Distributing")
    other_fund = SymbolMatch("OTH.DE", "Other World UCITS ETF USD Distributing", "", "ETF")
    assert sibling_of(acc, [acc, other_fund, dist]) is dist
    assert sibling_of(dist, [acc, dist]) is acc
    assert sibling_of(acc, [acc, other_fund]) is None, "another fund is not a sibling"
    assert sibling_of(acc, [acc, _etf("EXA.AS", "Accumulating")]) is None, "same class, other listing"
    assert sibling_of(SymbolMatch("EXA", FUND, "", "ETF"), [dist]) is None, "class unknown"
    assert "no payouts" in class_note(acc) and "EXD.DE" in class_note(acc, dist)
    assert class_note(SymbolMatch("KO", "Coca-Cola", "", "stock")) == ""


def test_search_adds_the_other_class_found_by_the_funds_name():
    acc, dist = _etf("EXA.DE", "Accumulating"), _etf("EXD.DE", "Distributing")
    asked = []

    def source(query):
        asked.append(query)
        return [dist] if query.endswith("distributing") else [acc]

    got = SymbolSearch(remote=[source]).search("EXA")
    assert [m.symbol for m in got] == ["EXA.DE", "EXD.DE"], "the sibling right after its fund"
    assert asked[1].endswith("distributing")


def test_a_failing_sibling_lookup_keeps_the_results():
    acc = _etf("EXA.DE", "Accumulating")

    def source(query):
        if query.endswith("distributing"):
            raise OSError("offline")
        return [acc]

    assert [m.symbol for m in SymbolSearch(remote=[source]).search("EXA")] == ["EXA.DE"]


# -- full tickers that Yahoo's search leaves out (#428) ------------------------------------------------
def _charts(monkeypatch, **metas):
    """Yahoo's chart metadata by ticker (``XNAS_F`` for XNAS.F); records what was asked."""
    asked = []

    def meta(symbol, timeout):
        asked.append(symbol)
        return metas.get(symbol.replace(".", "_"), {})

    monkeypatch.setattr("tradebot.symbols._chart_meta", meta)
    return asked


def test_a_full_ticker_the_search_lacks_is_found_through_its_chart(monkeypatch):
    from tradebot.symbols import SymbolMatch, SymbolSearch, yahoo_listing

    _charts(monkeypatch, XNAS_F={"longName": "Xtrackers NASDAQ 100", "instrumentType": "ETF",
                                 "fullExchangeName": "Frankfurt"})
    found = SymbolSearch(remote=[lambda q: [], yahoo_listing]).search(" xnas.f ")
    assert found == [SymbolMatch("XNAS.F", "Xtrackers NASDAQ 100", "Frankfurt", "ETF")]


def test_a_ticker_without_a_chart_finds_nothing(monkeypatch):
    from tradebot.symbols import yahoo_listing

    _charts(monkeypatch)
    assert yahoo_listing("NOPE.F") == []


@pytest.mark.parametrize("query", ["SAP", "nasdaq 100", "BTC/USDT", "IE00BMFKG444", ""])
def test_only_a_ticker_with_its_exchange_asks_for_a_chart(monkeypatch, query):
    from tradebot.symbols import yahoo_listing

    asked = _charts(monkeypatch)
    assert yahoo_listing(query) == []
    assert asked == []


def test_a_listing_the_search_knows_is_not_shown_twice(monkeypatch):
    from tradebot.symbols import SymbolMatch, SymbolSearch, yahoo_listing

    _charts(monkeypatch, SAP_DE={"longName": "SAP SE (chart)", "instrumentType": "EQUITY"})
    known = SymbolMatch("SAP.DE", "SAP SE", "XETRA", "stock")
    assert SymbolSearch(remote=[lambda q: [known], yahoo_listing]).search("SAP.DE") == [known]


# -- misspelled names ----------------------------------------------------------------------------------
XIAOMI = SymbolMatch("1810.HK", "XIAOMI-W", "Hong Kong", "stock")
XIAO_I = SymbolMatch("AIXI", "XIAO-I Corporation", "NASDAQ", "stock")
WARRANT = SymbolMatch("66316.HK", "SG#XIAMIRC2705E", "Hong Kong", "stock")
MICROSOFT = SymbolMatch("MSFT", "Microsoft Corporation", "NASDAQ", "stock")


@pytest.mark.parametrize("query, name", [
    ("xiami", "XIAOMI-W"), ("xaomi", "Xiaomi Corp."), ("xiaommi", "Xiaomi Corp."), ("microsft", "Microsoft Corporation"),
    ("nvida", "NVIDIA Corporation"), ("amazn", "Amazon.com, Inc."), ("volkswagn", "VOLKSWAGEN AG"), ("siemns", "Siemens AG"),
    ("aplpe", "Apple Inc."), ("deutsche bnk", "Deutsche Bank AG"), ("bnak", "Deutsche Bank AG"),
])
def test_a_name_a_typo_away_is_near(query, name):
    assert near(query, SymbolMatch("X", name))


@pytest.mark.parametrize("query, name", [
    ("xiami", "XIAO-I Corporation"), ("tesla", "Texas Instruments"), ("for", "Fox Corp."),  # too far, too short
    ("US0378331006", "US0378331005"), ("865986", "865985"), ("sola", "SOL / USDT"), ("apple", ""),
])
def test_other_names_identifiers_and_pairs_are_not_near(query, name):
    assert not near(query, SymbolMatch("X", name))


def test_a_misspelled_name_yahoo_misses_is_found_by_its_first_letters():
    asked = []

    def yahoo(query):
        asked.append(query)
        return {"xiami": [WARRANT], "xia": [XIAO_I, XIAOMI]}.get(query, [])

    assert SymbolSearch(remote=[yahoo]).search("xiami") == [XIAOMI, WARRANT]  # ahead of the warrant, without XIAO-I
    assert asked == ["xiami", "xiaomi", "xia"]


@pytest.mark.parametrize("query, name", [
    ("ntflix", "netflix"), ("tsela", "tesla"), ("seimens", "siemens"), ("allainz", "allianz"), ("plantir", "palantir"),
    ("rehinmetall", "rheinmetall"), ("porshe", "porsche"), ("nestel", "nestle"), ("deutsche bnak", "deutsche bank"), ("gogle", "google"),
    ("faceboko", "facebook"),
    ("tesla", ""), ("sieme", ""), ("bank", ""), ("qwertzu", ""), ("tsl", ""), ("865985", ""),
])
def test_the_well_known_name_a_typo_is_meant_for(query, name):
    assert meant(query) == name


def test_a_typo_in_the_first_letters_finds_the_company_ahead_of_funds_on_its_ticker():
    fund = SymbolMatch("TSLL", "Direxion Daily TSLA Bull 2X", "NASDAQ", "ETF")
    tesla = SymbolMatch("TSLA", "Tesla, Inc.", "NASDAQ", "stock")
    asked = []
    s = SymbolSearch(remote=[lambda q: asked.append(q) or {"tsela": [fund], "tesla": [tesla]}.get(q, [])], payouts=lambda _: None)
    assert s.search("tsela") == [tesla, fund]
    assert asked[:2] == ["tsela", "tesla"]


@pytest.mark.parametrize("query", ["google", "Gogle"])
def test_a_brand_finds_the_company_behind_it_first(query):
    tracker = SymbolMatch("AVA", "AVA GOOGLE TRACKER", "Stockholm", "stock")
    alphabet, other = SymbolMatch("GOOGL", "Alphabet Inc.", "NASDAQ", "stock"), SymbolMatch("BET", "Bet on Alphabet", "NASDAQ", "stock")
    found = SymbolSearch(remote=[lambda q: [other, alphabet] if q == "alphabet" else [tracker]]).search(query)
    assert found == [replace(alphabet, via="Google"), tracker]
    assert score(query, found[0]) < score(query, tracker)  # the symbol dialog sorts by it


def test_a_pair_named_like_the_company_does_not_stand_in_for_it():
    pair = SymbolMatch("XIAOMIB/USDT", "XIAOMIB / USDT", "Binance", "crypto")
    assert SymbolSearch(remote=[lambda q: [pair] + ([XIAOMI] if q == "xiaomi" else [])]).search("xaomi") == [XIAOMI]


def test_a_shell_completes_no_brands():
    s = SymbolSearch(remote=[lambda q: [SymbolMatch("GOOGL", "Alphabet Inc.")]])
    s.typos = False
    assert s.search("google") == []


def test_score_puts_a_near_name_between_a_name_and_a_mere_mention():  # the symbol dialog sorts by it
    assert score("xiaomi", XIAOMI) < score("xiami", XIAOMI) < score("xiami", WARRANT)


def test_yahoos_fuzzy_answer_is_kept_and_needs_no_second_lookup():
    asked = []
    s = SymbolSearch(remote=[lambda q: asked.append(q) or [APPLE, MICROSOFT]])
    assert s.search("microsft") == [MICROSOFT]
    assert asked == ["microsft"]


def test_a_name_spelled_right_gets_no_guesses_and_no_second_lookup():
    asked = []
    ford, fork = SymbolMatch("F", "Ford Motor Company", "NYSE", "stock"), SymbolMatch("FRK", "Fork Inc.", "NYSE", "stock")
    assert SymbolSearch(remote=[lambda q: asked.append(q) or [fork, ford]]).search("ford") == [ford]
    assert asked == ["ford"]


@pytest.mark.parametrize("query", ["US0378331005", "865985", "BTC/USDX", "NOPE.F", "xyz"])
def test_identifiers_pairs_and_tickers_are_never_guessed(query):
    asked = []
    SymbolSearch(remote=[lambda q: asked.append(q) or []]).search(query)
    assert asked == [query]


def test_a_failed_second_lookup_keeps_the_first_answer():
    def yahoo(query):
        if query == "xia":
            raise ConnectionError("rate limited")
        return [WARRANT]

    assert SymbolSearch(remote=[yahoo]).search("xiami") == [WARRANT]
