# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The figures and sentences of the Start page (#440), offline."""

import importlib
import json
from datetime import date, datetime
from urllib.parse import parse_qs, urlsplit

import pytest

from tradebot import markets as mk

NOW = 1_798_200_000.0  # a Friday, 25 December 2026, 12:00 UTC


@pytest.fixture(autouse=True)
def fresh(tmp_path, monkeypatch):
    """The cache in a folder of its own, and the real functions instead of conftest's offline ones."""
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    importlib.reload(mk)
    yield
    importlib.reload(mk)


def spark(symbol, price=110.0, closes=(90.0, 100.0, 110.0), change=10.0, **meta):
    return {"symbol": symbol, "response": [{"meta": {
        "regularMarketPrice": price, "regularMarketChangePercent": change, "regularMarketTime": NOW, "shortName": "Source's name",
        "exchangeTimezoneName": "Asia/Tokyo", "currentTradingPeriod": {"regular": {"start": NOW - 3600, "end": NOW + 3600}}, **meta},
        "indicators": {"quote": [{"close": list(closes)}]}}]}


def web(known, movers=None, coins=(), days=()):
    """Answers as the sources do; ``known``: symbol -> its quote."""
    def get_json(url):
        parts = urlsplit(url)
        query = {k: v[0] for k, v in parse_qs(parts.query).items()}
        if parts.path.endswith("spark"):
            asked = query["symbols"].split(",")
            assert len(asked) <= 20  # more is refused
            return {"spark": {"result": [known[s] for s in asked if s in known]}}
        if parts.path.endswith("saved"):
            return {"finance": {"result": [{"quotes": (movers or {})[query["scrIds"]]}]}}
        if parts.path.endswith("tradingDay"):
            asked = json.loads(query["symbols"])
            return [d for d in days if d["symbol"] in asked]
        return list(coins)

    return get_json


def quote(symbol="X", change=0.01, price=100.0, opens=0.0, closes=0.0):
    return mk.Quote(symbol, symbol, price, change, opens=opens, closes=closes)


def world(*changes, **kw):
    return mk.Overview({p.symbol: quote(p.symbol, c, **kw) for p, c in zip(mk.PLACES, changes)})


# -- quotes -----------------------------------------------------------------------------------------
def test_a_quote_has_its_change_day_and_hours():
    q = mk.parse_quote(spark("^N225"), "Nikkei 225")
    assert (q.symbol, q.name, q.price, q.change) == ("^N225", "Nikkei 225", 110.0, 0.1)
    assert q.day == date(2026, 12, 25) and q.points == (90.0, 100.0, 110.0)
    assert q.open_at(NOW) and not q.open_at(NOW + 3600) and not q.open_at(NOW - 3601)


def test_the_running_day_without_a_close_ends_at_the_price():
    assert mk.parse_quote(spark("X", 111.0, (90.0, 100.0, None))).points == (90.0, 100.0, 111.0)


def test_a_missing_change_is_worked_out_from_the_closes():
    # 110 after 100 the day before
    assert mk.parse_quote(spark("X", change=None)).change == pytest.approx(0.1)


@pytest.mark.parametrize("broken", [{}, {"symbol": "X", "response": []}, spark("X", price=None), spark("X", price=0.0),
                                    spark("X", exchangeTimezoneName="Mars/Olympus")])
def test_an_unreadable_quote_is_none(broken):
    assert mk.parse_quote(broken) is None


def test_quotes_come_in_batches_and_unknown_symbols_are_left_out():
    names = {f"S{i}": f"Share {i}" for i in range(45)}
    found = mk.fetch_quotes(names, web({s: spark(s) for s in names if s != "S7"}))
    assert len(found) == 44 and "S7" not in found and found["S44"].name == "Share 44"


def test_one_failed_batch_does_not_take_the_others_with_it():
    good = web({f"S{i}": spark(f"S{i}") for i in range(40)})

    def get_json(url):
        if "S0%2C" in url:
            raise OSError("down")
        return good(url)

    assert set(mk.fetch_quotes({f"S{i}": "" for i in range(40)}, get_json)) == {f"S{i}" for i in range(20, 40)}


def test_no_batch_at_all_is_an_error():
    def down(url):
        raise OSError("offline")

    with pytest.raises(OSError, match="offline"):
        mk.fetch_quotes({"X": ""}, down)
    assert mk.fetch_quotes({}, down) == {}


# -- what moved most ----------------------------------------------------------------------------------
def test_movers_are_the_largest_rises_then_the_largest_falls():
    quotes = [quote(str(c), c / 100) for c in (1, 5, -2, 3, -9, 0, 2, -1, -4)]
    assert [q.symbol for q in mk.pick_movers(quotes)] == ["5", "3", "2", "-2", "-4", "-9"]


def test_when_everything_rose_nothing_is_listed_as_fallen():
    assert [q.symbol for q in mk.pick_movers([quote("a", 0.02), quote("b", 0.01), quote("c", None)])] == ["a", "b"]


def test_small_companies_are_not_listed():
    rows = [{"symbol": "BIG", "shortName": "Big Corp ", "regularMarketPrice": 5.0, "regularMarketChangePercent": 4.0, "marketCap": 20e9},
            {"symbol": "TINY", "shortName": "Tiny", "regularMarketPrice": 5.0, "regularMarketChangePercent": 90.0, "marketCap": 9e8},
            {"symbol": "UNKNOWN", "regularMarketPrice": 5.0, "regularMarketChangePercent": 50.0}]
    found = mk.fetch_companies(web({}, {"day_gainers": rows, "day_losers": []}))
    assert [(q.symbol, q.name, q.change) for q in found] == [("BIG", "Big Corp", 0.04)]


def coin(symbol, change="0", volume="9e6", price="2"):
    return {"symbol": symbol, "priceChangePercent": change, "quoteVolume": volume, "lastPrice": price}


def test_coins_use_the_day_of_the_candles_not_the_last_24_hours():
    found = mk.fetch_coins(["BTC/USDT", "ETH/USDT"], web({}, coins=[coin("BTCUSDT", "9"), coin("ETHUSDT", "9"), coin("JUNKUSDT", "80")],
                                                        days=[coin("BTCUSDT", "0.5"), coin("ETHUSDT", "-1")]))
    assert {s: q.change for s, q in found.items()} == {"BTC/USDT": 0.005, "ETH/USDT": -0.01}


def test_a_hardly_traded_coin_is_not_listed():
    assert mk.fetch_coins(["AAA/USDT"], web({}, coins=[coin("AAAUSDT", volume="100")], days=[coin("AAAUSDT", "70")])) == {}


# -- everything together ---------------------------------------------------------------------------------
def everything():
    symbols = [p.symbol for p in mk.PLACES] + [*mk.OTHERS, *mk.SECTORS, *mk.FUNDS]
    return {s: spark(s) for s in symbols}


def test_a_coin_under_the_map_has_the_price_of_the_exchange():
    get = web(everything(), {"day_gainers": [], "day_losers": []}, [coin("BTCUSDT")], [coin("BTCUSDT", "3", price="50000")])
    o = mk.fetch(get, top_coins=lambda: [])
    btc = o.quotes["BTC-USD"]
    assert (btc.price, btc.change, btc.name) == (50000.0, 0.03, "Bitcoin") and len(btc.points) == 3
    assert o.quotes["ETH-USD"].price == 110.0  # not on the exchange just now: Yahoo's stays


def test_a_broken_list_of_movers_leaves_the_prices():
    def get_json(url):
        if "spark" not in url:
            raise OSError("blocked")
        return web(everything())(url)

    o = mk.fetch(get_json, top_coins=lambda: [])
    assert len(o.places()) == len(mk.PLACES) and set(o.movers) == {"funds"}


def test_no_quotes_at_all_is_an_error():
    with pytest.raises(ValueError, match="no quotes"):
        mk.fetch(web({}, {"day_gainers": [], "day_losers": []}), top_coins=lambda: [])


# -- keeping -------------------------------------------------------------------------------------------
def test_the_last_figures_come_back_and_say_why_they_are_old():
    first = mk.Overview({"^GSPC": mk.parse_quote(spark("^GSPC"))}, {"coins": [quote("BTC/USDT")]}, NOW)
    assert mk.load(lambda: first).error == ""

    def offline():
        raise OSError("no network")

    again = mk.load(offline)
    assert (again.quotes, again.movers, again.fetched, again.error) == (first.quotes, first.movers, NOW, "no network")


def test_what_a_source_left_out_stays_from_before():
    mk.load(lambda: mk.Overview({"A": quote("A"), "B": quote("B")}, {"coins": [quote("C")]}, NOW))
    o = mk.load(lambda: mk.Overview({"A": quote("A", price=7.0)}, {}, NOW + 60))
    assert o.quotes["A"].price == 7.0 and "B" in o.quotes and "coins" in o.movers


@pytest.mark.parametrize("text", ["", "[]", "{}", '{"version": 99}', '{"version": 1, "quotes": {"A": {}}, "movers": {}, "fetched": 1}'])
def test_an_unreadable_cache_is_ignored(text, tmp_path):
    (tmp_path / "start.json").write_text(text, encoding="utf-8")
    assert mk.stored() is None


def test_offline_the_first_time_there_is_only_the_reason():
    def offline():
        raise OSError("no network")

    o = mk.load(offline)
    assert (o.quotes, o.error) == ({}, "no network")


# -- in words ------------------------------------------------------------------------------------------
@pytest.mark.parametrize("changes, text", [
    ([0.01] * 5, "Stock prices rose everywhere"),
    ([0.01] * 4 + [-0.01], "Stock prices rose nearly everywhere"),
    ([-0.01] * 3 + [0.01] * 2, "Stock prices fell in most markets"),
    ([0.01, 0.01, -0.01, -0.01], "Stock prices went both ways"),
    ([0.0, 0.0], "Stock prices went both ways"),
    ([None], "The markets"), ([], "The markets"),
])
def test_the_headline(changes, text):
    assert mk.headline(world(*changes)) == text


def test_the_open_exchanges_are_named():
    assert mk.hours(world(0.01, 0.01, opens=NOW - 1, closes=NOW + 1), NOW) == "Open now: Toronto and New York"
    assert mk.hours(world(*[0.01] * 6, opens=NOW - 1, closes=NOW + 1), NOW) == "Open now: Toronto, New York, Mexico City, São Paulo and 2 more"


def test_the_next_opening_is_told_only_when_it_is_known():
    later = NOW + 7200
    assert mk.hours(world(0.01, opens=later, closes=later + 1), NOW).endswith(f"Toronto opens at {datetime.fromtimestamp(later):%H:%M}")
    past = mk.hours(world(0.01, opens=1, closes=2), NOW)  # a weekend, or a holiday nobody told of
    assert "opens" not in past and "closed" in past
    assert mk.hours(mk.Overview(), NOW) == ""


@pytest.mark.parametrize("symbol, price, change, shown", [
    ("^GSPC", 7430.93, 0.0071, ("7,431", "+0.7%")), ("SI=F", 42.42, -0.0232, ("42.42", "-2.3%")),
    ("EURUSD=X", 1.06752, 0.0004, ("1.0675", "0.0%")), ("PEPE/USDT", 0.00000396, None, ("0.000003960", "–")),
    ("^TNX", 5.03, 0.006, ("5.03%", "+0.03 points")), ("^TNX", 5.03, 0.0, ("5.03%", "unchanged")),
])
def test_prices_and_changes(symbol, price, change, shown):
    q = quote(symbol, change, price)
    assert (mk.price_text(q), mk.change_text(q)) == shown


def test_the_portfolios_day():
    quotes = {"A": quote("A", 0.10), "B": quote("B", -0.20)}
    # 110 was 100, 80 was 100: 10 won, 20 lost
    assert mk.day_change({"A": 110.0, "B": 80.0}, quotes, 200.0) == pytest.approx(-10.0)


def test_the_portfolios_day_is_not_guessed():
    quotes = {"A": quote("A", 0.10), "B": quote("B", None)}
    assert mk.day_change({"A": 100.0, "B": 50.0}, quotes, 150.0) is None  # a third of it unknown
    assert mk.day_change({}, quotes, 100.0) is None  # cash only


def test_the_map_has_land_where_there_is_some():
    dots = set(mk.land())
    assert (-99.0, 40.0) in dots and (135.0, -26.0) in dots  # Kansas, Australia
    assert (-39.0, 31.0) not in dots  # the Atlantic
    assert len({len(row) for row in mk.LAND}) == 1
