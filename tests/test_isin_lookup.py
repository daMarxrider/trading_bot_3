# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The ISIN lookup beyond OpenFIGI's euro lines (#314): related ISINs by corporate actions, home
exchanges, Yahoo's search and Wikidata as wider candidates. Every source is a fake with fixed
answers and every ISIN made up; the ``network`` tests ask the real sources about well-known
public securities and run only with ``pytest --network``."""

from datetime import date

import pytest

from tradebot import isin as isin_mod
from tradebot.brokers.scalable_csv import parse_scalable
from tradebot.ledger import isin_relations

HEAD = ("date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;"
        "currency\n")
A, B = "XX0000000001", "XX0000000002"


def _rows(*lines):
    return parse_scalable(HEAD + "\n".join(lines) + "\n")


def _line(day, name, kind, isin, shares):
    return (f'{day};01:00:00;Executed;"R{day}{isin}";"{name}";Security;{kind};{isin};{shares};'
            '10,00;;0,00;0,00;EUR')


def test_an_exchange_on_one_day_with_equal_shares_links_the_two_isins():
    rows = _rows(_line("2025-01-02", "Acme Pref", "Buy", A, "2"),
                 _line("2025-03-03", "Acme Pref", "Corporate action", A, "-2"),
                 _line("2025-03-03", "Acme Common", "Corporate action", B, "2"))
    assert isin_relations(rows) == {A: [B], B: [A]}


def test_a_split_is_no_relation_but_a_new_line_with_the_same_name_is():
    split = _rows(_line("2025-03-03", "Acme", "Corporate action", A, "-2"),
                  _line("2025-03-03", "Acme", "Corporate action", B, "20"))
    assert isin_relations(split) == {}, "other numbers of shares: not the same position"
    # a new ISIN line: the new ISIN comes in, the old one is written out by the broker a day later
    new_line = _rows(_line("2025-01-02", "Acme AG", "Buy", A, "3"),
                     _line("2025-03-03", "ACME AG", "Corporate action", B, "3"),
                     _line("2025-03-04", "Acme AG", "Corporate action", A, "-3"))
    assert isin_relations(new_line) == {B: [A], A: [B]}
    legal = _rows(_line("2025-01-02", "Acme", "Buy", A, "3"),
                  _line("2025-03-03", "ACME AG", "Corporate action", B, "3"),
                  _line("2025-03-05", "Acme", "Corporate action", A, "-3"))
    assert isin_relations(legal) == {B: [A], A: [B]}, "the legal form is not part of the name"
    other = _rows(_line("2025-01-02", "Beta AG", "Buy", A, "3"),
                  _line("2025-03-03", "ACME AG", "Corporate action", B, "3"),
                  _line("2025-03-04", "Beta AG", "Corporate action", A, "-3"))
    assert isin_relations(other) == {}, "another name"


def test_a_new_line_needs_the_old_isin_written_out_soon_with_nothing_traded_between():
    late = _rows(_line("2025-01-02", "Acme", "Buy", A, "3"),
                 _line("2025-03-03", "ACME AG", "Corporate action", B, "3"),
                 _line("2025-04-03", "Acme", "Corporate action", A, "-3"))
    assert isin_relations(late) == {}, "written out a month later: another event"
    traded = _rows(_line("2025-01-02", "Acme", "Buy", A, "3"),
                   _line("2025-03-03", "ACME AG", "Corporate action", B, "3"),
                   _line("2025-03-04", "Acme", "Buy", A, "1"),
                   _line("2025-03-05", "Acme", "Corporate action", A, "-4"))
    assert isin_relations(traded) == {}, "bought in between: the old line was still trading"


def test_subscription_rights_are_not_a_new_line_of_the_shares_they_came_with():
    # a rights issue (#387): the rights come in alone under the company's name, as many as the
    # shares held, and are sold for a few cents; the shares are not written out. They are not the
    # same security, so the rights' sale must not become a fill of the shares at a nominal price
    traded_on = _rows(_line("2025-01-02", "Acme", "Buy", A, "3"),
                      _line("2025-03-03", "ACME AG", "Corporate action", B, "3"),
                      _line("2025-03-10", "ACME AG", "Sell", B, "3"),
                      _line("2025-05-02", "Acme", "Sell", A, "3"))
    assert isin_relations(traded_on) == {}
    held = _rows(_line("2025-01-02", "Acme", "Buy", A, "3"),
                 _line("2025-03-03", "ACME AG", "Corporate action", B, "3"),
                 _line("2025-03-10", "ACME AG", "Sell", B, "3"))
    assert isin_relations(held) == {}, "the shares kept and never traded again"


def test_rights_are_not_linked_when_the_shares_change_isin_within_days():
    # the shares are exchanged 1:1 for a new ISIN three days after the rights came in: that
    # write-out is an exchange of its own (an ISIN comes in the same day), not the rights' other
    # half
    c = "XX0000000003"
    rows = _rows(_line("2025-01-02", "Acme", "Buy", A, "3"),
                 _line("2025-03-03", "ACME AG", "Corporate action", B, "3"),
                 _line("2025-03-04", "ACME AG", "Sell", B, "3"),
                 _line("2025-03-06", "Acme", "Corporate action", A, "-3"),
                 _line("2025-03-06", "Acme Holding", "Corporate action", c, "3"))
    assert isin_relations(rows) == {A: [c], c: [A]}


def test_a_delisted_isin_takes_its_successors_listing_and_history(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    listings = {A: [("GY", "OLDP")], B: [("GY", "NEWC")]}
    spans = {"OLDP.DE": (date(2020, 1, 2), date(2025, 3, 3)),
             "NEWC.DE": (date(2010, 1, 4), date(2025, 12, 1))}
    got = isin_mod.resolve(
        [A], figi=lambda ids: {i: listings.get(i, []) for i in ids}, span=spans.get,
        search=lambda i: [], priced=lambda s: False, first_trade={A: date(2021, 5, 3)},
        related={A: [B], B: [A]})
    assert got == {A: "NEWC.DE"}
    assert isin_mod.resolve([A]) == got, "kept in the v5 cache"
    assert (tmp_path / "isin_tickers_v5.json").exists()


def test_a_pick_cached_before_v5_is_looked_up_again(tmp_path, monkeypatch):
    # #387: v4 linked subscription rights to their shares, so the rights' ISIN was cached with the
    # shares' ticker; the v5 cache starts over and the rights get no listing of the shares
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    (tmp_path / "isin_tickers_v4.json").write_text(f'{{"{A}": "SHR.DE", "{B}": "SHR.DE"}}')
    listings = {A: [("GY", "SHR")], B: []}
    got = isin_mod.resolve(
        [A, B], figi=lambda ids: {i: listings.get(i, []) for i in ids},
        span=lambda s: (date(2010, 1, 4), date(2025, 12, 1)) if s == "SHR.DE" else None,
        search=lambda i: [], priced=lambda s: False,
        first_trade={A: date(2021, 5, 3), B: date(2025, 3, 3)},
        related={})
    assert got == {A: "SHR.DE"}, "the rights are left to their trade price"


def test_the_wider_sources_are_asked_only_when_no_euro_line_reaches_back(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    c = "XX0000000003"
    figi = {A: [("GY", "ACME"), ("US", "ACME"), ("LN", "ACME")], B: [("GY", "FULL")],
            c: [("XX", "UNUSED")]}
    old, now = date(2019, 1, 2), date(2025, 12, 1)
    spans = {"ACME.DE": (date(2025, 6, 1), now), "ACME": (old, now), "FULL.DE": (old, now),
             "WIKI": (date(2018, 1, 2), now)}
    asked = []
    got = isin_mod.resolve(
        list(figi), figi=lambda ids: {i: figi[i] for i in ids}, span=spans.get,
        priced=lambda s: False, search=lambda i: asked.append(("search", i)) or [],
        wikidata=lambda i: asked.append(("wiki", i)) or (["WIKI"] if i == c else []),
        first_trade={i: date(2020, 1, 3) for i in figi})
    assert got == {A: "ACME", B: "FULL.DE", c: "WIKI"}
    assert ("search", B) not in asked, "a covering euro line ends the search"


def test_a_failing_wider_source_is_logged_and_the_others_still_count(tmp_path, monkeypatch, caplog):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))

    def boom(i):
        raise OSError("offline")

    span = {"ACME": (date(2019, 1, 2), date(2025, 12, 1))}.get
    got = isin_mod.resolve([A], figi=lambda ids: {A: [("XX", "U")]}, span=span, search=boom,
                           wikidata=lambda i: ["ACME"], first_trade={A: date(2020, 1, 3)})
    assert got == {A: "ACME"}
    assert "Yahoo search failed" in caplog.text


def test_an_isin_nothing_knows_is_left_alone_for_a_week(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    asked: list[str] = []

    def lookup():
        return isin_mod.resolve([A], figi=lambda ids: asked.extend(ids) or {},
                                search=lambda i: [], span=lambda s: None, priced=lambda s: False,
                                wikidata=lambda i: [])

    assert lookup() == {} and lookup() == {} and asked == [A], "the second time asks nothing"
    later = isin_mod.time.time() + isin_mod.MISS_AGE + 1
    monkeypatch.setattr(isin_mod.time, "time", lambda: later)
    lookup()
    assert asked == [A, A], "after a week it is looked up again"


def test_a_search_that_failed_is_not_remembered_as_a_miss(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    asked: list[str] = []

    def down(isin):
        raise ConnectionError("offline")

    for _ in range(2):
        assert isin_mod.resolve([A], figi=lambda ids: asked.extend(ids) or {}, search=down,
                                span=lambda s: None, priced=lambda s: False) == {}
    assert asked == [A, A]


def test_openfigi_tickers_are_spelled_as_yahoo_does():
    assert isin_mod.euro_candidates([("GY", "BRK/B")]) == ["BRK-B.DE"]
    got = isin_mod.home_candidates([("MM", "WOLF*"), ("GY", "X"), ("US", "WOLF"), ("LN", "WOLF")])
    assert got == ["WOLF", "WOLF.L", "WOLF.MX"]


def test_wikidata_answers_parse_to_yahoo_symbols():
    def row(qid, ticker):
        return {"ex": {"value": f"http://www.wikidata.org/entity/{qid}"}, "t": {"value": ticker}}

    payload = {"results": {"bindings": [row("Q82059", "WOLF"), row("Q13677", "WOLF"),
                                        row("Q171240", "VOD"), row("Q1", "NOPE")]}}
    assert isin_mod.parse_wikidata(payload) == ["WOLF", "VOD.L"]
    assert isin_mod.parse_wikidata({}) == []


@pytest.mark.network
def test_the_real_sources_still_answer_in_the_expected_format():
    """Contract check, opt-in (``pytest --network``): a well-known public ISIN only."""
    apple = "US0378331005"
    figi = isin_mod.openfigi_listings([apple])
    assert "AAPL" in isin_mod.home_candidates(figi[apple])
    assert any(s.startswith("AAPL") for s in isin_mod.yahoo_search(apple))
    first, last = isin_mod.yahoo_span("AAPL")
    assert first.year < 1990 and (date.today() - last).days < 10
    isin_mod._wikidata_pause_until = 0.0
    wiki = isin_mod.wikidata_symbols(apple)
    if not wiki and isin_mod._wikidata_pause_until:
        pytest.skip("Wikidata asked for a pause (HTTP 429)")
    assert "AAPL" in wiki
