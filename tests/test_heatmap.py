# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The data of the Heat map page (#439), without the network: every source is replaced by :class:`Sources`."""

import threading
import time
from datetime import date, datetime, timedelta, timezone

import pytest

from tradebot import heatmap, markets, universes
from tradebot.heatmap import HeatMap, Tile, add_period, kept, kept_sectors, load, period_changes, sectors

NOW = 1_798_150_000.0  # 2026-12-24
DAY = 86400


def row(symbol, cap, name=None, board=None, currency="USD", price=100.0, usual=1e6, **more):
    return {"symbol": symbol, "longName": name or f"{symbol} Works", "messageBoardId": board or f"b-{symbol}", "currency": currency, "marketCap": cap,
            "regularMarketPrice": price, "regularMarketVolume": usual, "averageDailyVolume3Month": usual, "regularMarketTime": NOW,
            "regularMarketChangePercent": 1.0, "regularMarketOpen": 102.0, "regularMarketPreviousClose": 100.0, **more}


class Sources:
    """Yahoo's screener, histories and exchange rates, CoinGecko and Binance."""

    def __init__(self):
        self.companies = {}  # (country, Yahoo's sector) -> rows
        self.funds = {}  # category -> rows
        self.broken = set()  # what fails: a country, a (country, sector), an ETF category, "rates", part of an address
        self.asked = []
        self.rates = dict.fromkeys(heatmap.CURRENCIES, 2.0)
        self.shares = {}
        self.pages = {}  # part of an address -> answer
        self.once = set()  # fails only the first time

    def post(self, body):
        self.asked.append(body)
        terms = {}
        for t in body["query"]["operands"]:
            inner = t["operands"] if t["operator"] == "or" else [t]
            terms[inner[0]["operands"][0]] = [x["operands"][1] for x in inner]
        if body["quoteType"] == "ETF":
            wanted = terms.get("categoryname")
            if wanted and self.broken & set(wanted):
                raise TimeoutError("no answer")
            rows = [r for c, rows in self.funds.items() if wanted is None or c in wanted for r in rows]
            rows = sorted(rows, key=lambda r: -r["netAssets"])
        else:
            key = terms["region"][0], terms["sector"][0]
            if key in self.once:
                self.once.remove(key)
                raise TimeoutError("no answer")
            if self.broken & {key, key[0]}:
                raise TimeoutError("no answer")
            rows = [r for r in self.companies.get(key, []) if r.get("exchange", terms["exchange"][0]) in terms["exchange"]]
        return {"finance": {"result": [{"quotes": rows[:body["size"]]}]}}

    def quotes(self, names, get_json=None):
        kind = "rates" if "EUR=X" in names else "coins"
        if kind in self.broken:
            raise TimeoutError("no answer")
        prices = {f"{c}=X": v for c, v in self.rates.items()} if kind == "rates" else self.pages.get("yahoo coins", {})
        return {s: markets.Quote(s, n, prices[s]) for s, n in names.items() if s in prices}

    def json(self, url, timeout=None):
        self.asked.append(url)
        if any(isinstance(b, str) and b in url for b in self.broken):
            raise TimeoutError("no answer")
        for part, answer in self.pages.items():
            if part in url:
                return answer(url) if callable(answer) else answer
        raise ValueError(f"unexpected address {url}")


@pytest.fixture
def web(monkeypatch):
    s = Sources()
    monkeypatch.setattr(heatmap, "_post", s.post)
    monkeypatch.setattr(heatmap, "_ask_shares", lambda symbol: s.asked.append(symbol) or s.shares.get(symbol))
    monkeypatch.setattr(heatmap, "http_json", s.json)
    monkeypatch.setattr(markets, "fetch_quotes", s.quotes)
    monkeypatch.setattr(heatmap, "STEP", 0.0)
    return s


def shown(heat):
    return {t.symbol: t for t in heat.tiles}


# -- companies ------------------------------------------------------------------------------------
def test_a_country_is_asked_for_each_sector_on_its_main_exchange_only(web, tmp_path):
    web.companies = {("us", "Technology"): [row("AAPL", 5e12), row("CHEAP", 1e9, exchange="PNK")], ("us", "Energy"): [row("XOM", 6e11)]}
    heat = load("stock", "country:us", cache_dir=tmp_path)
    assert [(t.symbol, t.group, t.country) for t in heat.tiles] == [("AAPL", "technology", "us"), ("XOM", "energy", "us")]
    assert heat.note == ""


def test_figures_are_shares_and_usual_volume_a_multiple(web, tmp_path):
    web.companies[("us", "Technology")] = [row("AAPL", 5e12, regularMarketVolume=5e5, postMarketChangePercent=-0.5)]
    (t,) = load("stock", cache_dir=tmp_path).tiles
    assert t.figures == pytest.approx({"1d": 0.01, "pre": None, "post": -0.005, "rvol": 0.5, "gap": 0.02})
    assert (t.volume, t.money) == (5e5, 5e7)


def test_a_day_without_a_told_volume_has_none_instead_of_zero(web, tmp_path):
    web.companies[("us", "Technology")] = [row("AAPL", 5e12, regularMarketVolume=0)]
    (t,) = load("stock", cache_dir=tmp_path).tiles
    assert t.volume is None and t.money is None and t.figures["rvol"] is None


def test_values_are_in_dollars_and_only_prices_are_in_pence(web, tmp_path):
    web.companies[("gb", "Healthcare")] = [row("AZN.L", 200e9, currency="GBp", price=12_000.0, usual=1e6)]
    web.rates["GBP"] = 0.5  # pounds for a dollar
    (t,) = load("stock", "country:gb", cache_dir=tmp_path).tiles
    assert (t.cap, t.money) == (400e9, 240e6)


def test_londons_foreign_lines_and_stopped_shares_are_left_out(web, tmp_path):
    web.companies[("gb", "Financial Services")] = [row("0Q16.L", 4e11, "Bank of America"), row("HSBA.L", 2e11), row("OLD.L", 1e11, regularMarketTime=NOW - 30 * DAY)]
    assert set(shown(load("stock", "country:gb", cache_dir=tmp_path))) == {"HSBA.L"}


def test_a_company_counts_once_where_it_is_at_home(web, tmp_path):
    web.companies = {
        ("us", "Technology"): [row("AAPL", 5e12, board="apple", usual=5e7), row("TSM", 2e12, board="tsmc", usual=1e7)],
        ("de", "Technology"): [row("APC.DE", 4e12, board="apple", usual=2e4)],
        ("tw", "Technology"): [row("2330.TW", 2e12, board="tsmc", usual=5e6)]}
    world = shown(load("stock", cache_dir=tmp_path))
    assert set(world) == {"AAPL", "2330.TW"} and world["2330.TW"].label == "TSMC"
    assert not load("stock", "country:us", cache_dir=tmp_path).tiles[1:]  # TSMC's American line isn't an American company


def test_a_country_leaves_out_foreign_companies_even_when_asked_first(web, tmp_path):
    web.companies = {("us", "Technology"): [row("AAPL", 5e12, board="apple", usual=5e7)],
                     ("de", "Technology"): [row("APC.DE", 4e12, board="apple", usual=2e6), row("SAP.DE", 2e11)]}
    assert set(shown(load("stock", "country:de", cache_dir=tmp_path))) == {"SAP.DE"}
    before = len(web.asked)
    load("stock", "country:de", cache_dir=tmp_path)
    assert len(web.asked) - before == len(heatmap.SECTORS)  # who is at home where is known for a week


def test_listings_with_different_ids_but_one_name_are_one_company(web, tmp_path):
    web.companies = {("us", "Consumer Defensive"): [row("MO", 13e10, "Altria Group, Inc.", "one", usual=8e6)],
                     ("de", "Consumer Defensive"): [row("PHM7.DE", 13e10, "Altria Group, Inc.", "two", usual=2e4)]}
    assert set(shown(load("stock", cache_dir=tmp_path))) == {"MO"}


def test_a_foreign_line_that_nobody_trades_is_left_out(web, tmp_path):
    web.companies[("mx", "Industrials")] = [row("0R87N.MX", 8e11, usual=200), row("AC.MX", 4e11)]
    assert set(shown(load("stock", "country:mx", cache_dir=tmp_path))) == {"AC.MX"}


def test_share_classes_count_once_in_an_index(web, tmp_path, monkeypatch):
    monkeypatch.setattr(universes, "index_members", lambda *a: (["GOOG", "GOOGL", "CBOE"], "new"))
    web.companies = {("us", "Communication Services"): [row("GOOGL", 3.6e12, board="alphabet", usual=3e7), row("GOOG", 3.5e12, board="alphabet", usual=2e7)],
                     ("us", "Financial Services"): [row("CBOE", 3e10, exchange="BTS"), row("OTHER", 9e10)]}
    heat = load("stock", "index:sp500", cache_dir=tmp_path)
    assert [t.symbol for t in heat.tiles] == ["GOOGL", "CBOE"] and heat.note == ""


@pytest.mark.parametrize("source, words", [("bundled", "only 2 of the largest"), ("stale", "an older one is used"), ("new", "")])
def test_an_index_says_when_its_list_of_members_is_not_the_real_one(web, tmp_path, monkeypatch, source, words):
    monkeypatch.setattr(universes, "index_members", lambda *a: (["SAP.DE", "SIE.DE"], source))
    web.companies[("de", "Technology")] = [row("SAP.DE", 2e11), row("SIE.DE", 2e11)]
    note = load("stock", "index:dax40", cache_dir=tmp_path).note
    assert words in note and bool(note) == bool(words)


def test_members_without_figures_are_named(web, tmp_path, monkeypatch):
    monkeypatch.setattr(universes, "index_members", lambda *a: (["SAP.DE", "GONE.DE", "NIL.DE"], "new"))
    web.companies[("de", "Technology")] = [row("SAP.DE", 2e11), row("NIL.DE", None)]
    assert "NIL.DE" in (note := load("stock", "index:dax40", cache_dir=tmp_path).note) and "GONE.DE" in note and "SAP" not in note


def test_a_missing_market_value_comes_from_the_number_of_shares(web, tmp_path):
    web.companies[("gb", "Industrials")] = [row("HLMA.L", None, currency="GBp", price=4000.0), row("SOME.L", None, shortName="SOME-HDR"),
                                            row("TINY.L", None, usual=10)]
    web.companies[("us", "Industrials")] = [row("PREF", None)]
    web.shares, web.rates["GBP"] = {"HLMA.L": 4e8, "PREF": 1e9, "SOME.L": 1e9}, 0.5
    heat = load("stock", cache_dir=tmp_path)
    assert {s: t.cap for s, t in shown(heat).items()} == {"HLMA.L": 32e9}  # 400 million shares at 40 pounds
    assert [a for a in web.asked if isinstance(a, str)] == ["HLMA.L"]
    load("stock", cache_dir=tmp_path)
    assert web.asked.count("HLMA.L") == 1  # kept


def test_the_world_is_the_largest_of_each_sector(web, tmp_path):
    web.companies = {("us", "Technology"): [row(f"T{i}", 1e12 - i) for i in range(80)], ("jp", "Utilities"): [row("9501.T", 1e10, "Tokyo Electric Power")]}
    heat = load("stock", cache_dir=tmp_path)
    assert len(heat.tiles) == heatmap.PER_SECTOR + 1 and str(heatmap.PER_SECTOR) in heat.caption
    assert heat.tiles[-1].label == "Tokyo Electric"
    assert all(b["size"] <= 250 for b in web.asked)


def test_one_failed_request_is_asked_again(web, tmp_path):
    web.companies[("us", "Technology")] = [row("AAPL", 5e12)]
    web.once = {("us", "Technology")}
    heat = load("stock", "country:us", cache_dir=tmp_path)
    assert heat.tiles and heat.note == ""


def test_what_did_not_answer_is_named_and_keeps_its_older_figures(web, tmp_path):
    web.companies = {("us", "Technology"): [row("AAPL", 5e12)], ("de", "Technology"): [row("SAP.DE", 2e11)]}
    load("stock", cache_dir=tmp_path)
    web.broken = {("de", "Technology")}
    heat = load("stock", cache_dir=tmp_path)
    assert set(shown(heat)) == {"AAPL", "SAP.DE"}
    assert "Technology in Germany" in heat.note and "older" in heat.note


def test_nothing_at_all_raises_and_leaves_the_kept_map(web, tmp_path):
    web.companies[("us", "Technology")] = [row("AAPL", 5e12)]
    before = load("stock", cache_dir=tmp_path)
    web.broken = set(heatmap.COUNTRIES)
    with pytest.raises(TimeoutError):
        load("stock", cache_dir=tmp_path)
    assert kept("stock", cache_dir=tmp_path) == before


def test_without_exchange_rates_the_older_ones_count(web, tmp_path):
    web.companies = {("us", "Technology"): [row("AAPL", 5e12)], ("de", "Technology"): [row("SAP.DE", 2e11, currency="EUR")]}
    web.broken = {"rates"}
    heat = load("stock", cache_dir=tmp_path)
    assert set(shown(heat)) == {"AAPL"} and "no exchange rate" in heat.note
    web.broken = set()
    load("stock", cache_dir=tmp_path)
    web.broken = {"rates"}
    heat = load("stock", cache_dir=tmp_path)
    assert shown(heat)["SAP.DE"].cap == 1e11 and "older exchange rate" in heat.note


# -- kept, shared, in parts -----------------------------------------------------------------------
def test_a_sector_is_taken_out_of_the_kept_map_of_all(web, tmp_path):
    assert kept("stock", cache_dir=tmp_path) is None
    web.companies = {("us", "Technology"): [row("AAPL", 5e12)], ("us", "Energy"): [row("XOM", 6e11)]}
    heat = load("stock", cache_dir=tmp_path)
    assert kept("stock", cache_dir=tmp_path) == heat
    assert set(shown(kept("stock", sector="energy", cache_dir=tmp_path))) == {"XOM"}
    assert kept("stock", sector="utilities", cache_dir=tmp_path) is None


def test_a_damaged_file_is_no_kept_map(tmp_path):
    (tmp_path / "heatmap").mkdir()
    (tmp_path / "heatmap" / "stock_world.json").write_text('{"version": 1, "tiles": [{}]}', encoding="utf-8")
    assert kept("stock", cache_dir=tmp_path) is None


def test_parts_are_whole_sectors(web, tmp_path):
    web.companies = {(c, s): [row(f"{c}{i}", 1e11)] for c in ("us", "de") for i, s in enumerate(heatmap._SECTOR_NAMES.values())}
    parts = []
    heat = load("stock", cache_dir=tmp_path, progress=parts.append)
    assert parts and len(parts) <= len(heatmap.SECTORS)
    for p in parts:
        done = {t.group for t in p.tiles}
        assert {t.symbol for t in p.tiles} == {t.symbol for t in heat.tiles if t.group in done}


def test_two_threads_share_one_download(web, tmp_path):
    web.companies[("us", "Technology")] = [row("AAPL", 5e12)]
    quick, got = heatmap._post, []
    heatmap._post = lambda body: time.sleep(0.02) or quick(body)  # the fixture puts the real one back
    threads = [threading.Thread(target=lambda: got.append(load("stock", "country:us", cache_dir=tmp_path))) for _ in range(2)]
    [t.start() for t in threads]
    [t.join() for t in threads]
    assert got[0] == got[1] and len(web.asked) == len(heatmap.COUNTRIES) * len(heatmap.SECTORS)


def test_the_sectors_of_the_world_weigh_companies_by_their_value(web, tmp_path):
    assert kept_sectors(tmp_path) == []
    web.companies = {("us", "Technology"): [row("BIG", 3e12, regularMarketChangePercent=2.0), row("LESS", 1e12, regularMarketChangePercent=-2.0),
                                            row("NEW", 1e12, regularMarketChangePercent=None)], ("us", "Energy"): [row("XOM", 6e11)]}
    first, second = sectors(tmp_path)
    assert (first.key, first.label, first.cap, second.key) == ("technology", "Technology", 5e12, "energy")
    assert first.change == pytest.approx(0.01)
    asked = len(web.asked)
    assert sectors(tmp_path) == kept_sectors(tmp_path) == [first, second] and len(web.asked) == asked


@pytest.mark.parametrize("what", [("bond", "world", ""), ("stock", "country:xx", ""), ("stock", "world", "../x"), ("coin", "country:us", "")])
def test_an_unknown_choice_is_refused(what, tmp_path):
    with pytest.raises(ValueError):
        kept(*what, cache_dir=tmp_path)


def test_every_choice_has_what_loading_it_needs():
    assert set(heatmap.EXCHANGES) == set(heatmap.COUNTRIES) and set(heatmap.ETF_CATEGORIES) == set(heatmap.ETF_KINDS)
    assert {s.key.partition(":")[2] for s in heatmap.SHOWS if s.group == "Indices"} <= set(universes.INDICES)
    assert set(heatmap.PERIODS) < set(heatmap.COLOURS)
    assert "pre" in heatmap.colours("stock") and not {"pre", "post", "rvol", "gap"} & set(heatmap.colours("coin"))


# -- ETFs -----------------------------------------------------------------------------------------
def fund(symbol, size):
    return {**row(symbol, None), "netAssets": size}


def test_etfs_come_by_kind_with_their_size_and_without_leveraged_ones(web, tmp_path):
    web.funds = {"Large Blend": [fund("VTI", 1.7e12)], "Ultrashort Bond": [fund("SGOV", 9e10)], "Trading--Leveraged Equity": [fund("TQQQ", 3e10)],
                 "A new category": [fund("JEPI", 4e10)]}
    heat = load("etf", cache_dir=tmp_path)
    assert [(t.symbol, t.group, t.cap) for t in heat.tiles] == [("VTI", "stocks", 1.7e12), ("SGOV", "bonds", 9e10), ("JEPI", "", 4e10)]
    assert [t.symbol for t in load("etf", sector="bonds", cache_dir=tmp_path).tiles] == ["SGOV"]


def test_a_kind_of_etf_that_fails_is_named_and_not_shown_as_unknown(web, tmp_path):
    web.funds = {"Large Blend": [fund("VTI", 1.7e12)], "Ultrashort Bond": [fund("SGOV", 9e10)]}
    web.broken = {"Ultrashort Bond"}
    heat = load("etf", cache_dir=tmp_path)
    assert set(shown(heat)) == {"VTI"} and "Bonds" in heat.note
    web.broken = set()
    load("etf", cache_dir=tmp_path)
    web.broken = {"Ultrashort Bond"}
    heat = load("etf", cache_dir=tmp_path)
    assert shown(heat)["SGOV"].group == "bonds" and "older" in heat.note


# -- coins ----------------------------------------------------------------------------------------
def coin(id_, symbol, cap, price=10.0):
    return {"id": id_, "symbol": symbol, "name": id_.title(), "market_cap": cap, "current_price": price, "total_volume": 1e6,
            **{f"price_change_percentage_{k}_in_currency": 5.0 for k in ("24h", "7d", "30d")}, "price_change_percentage_1y_in_currency": None}


@pytest.fixture
def coins(web):
    web.pages = {
        "category=stablecoins": [coin("new-dollar", "nusd", 5e9, 1.0)], "category=tokenized-products": [coin("gold-token", "xaut", 2e9)],
        "category=meme-token": [coin("doge", "doge", 8e9)], "category=layer-1": [coin("bitcoin", "btc", 1e12), coin("doge", "doge", 8e9)],
        "category=decentralized-finance-defi": [],
        "price_change_percentage": [coin("bitcoin", "btc", 1e12), coin("tether", "usdt", 1e11, 1.0), coin("doge", "doge", 8e9), coin("leo", "leo", 7e9),
                                    coin("monero", "xmr", 6e9, 400.0), coin("new-dollar", "nusd", 5e9, 1.0), coin("gold-token", "xaut", 2e9),
                                    coin("dog-two", "doge", 1e9), coin("nowhere", "nwh", 1e8)],
        "ticker/24hr": [{"symbol": s, "lastPrice": p} for s, p in (("BTCUSDT", "10.1"), ("DOGEUSDT", "10"), ("XMRUSDT", "118"))],
        "yahoo coins": {"LEO-USD": 10.0, "XMR-USD": 401.0, "NWH-USD": 0.0001}}
    return web


def test_coins_are_those_with_a_chart_and_neither_stable_nor_tokenised(coins, tmp_path):
    heat = load("coin", cache_dir=tmp_path)
    # Monero left Binance: its last price there is an old one. NWH is another coin's ticker on Yahoo
    assert [(t.symbol, t.label, t.group) for t in heat.tiles] == [("BTC/USDT", "BTC", "layer-1"), ("DOGE/USDT", "DOGE", "meme-token"),
                                                                  ("LEO-USD", "LEO", ""), ("XMR-USD", "XMR", "")]
    assert heat.tiles[0].figures == {"1d": 0.05, "1w": 0.05, "1m": 0.05, "1y": None}
    assert (heat.tiles[0].money, heat.tiles[0].volume) == (1e6, 1e5) and heat.note == ""
    assert [t.symbol for t in load("coin", sector="layer-1", cache_dir=tmp_path).tiles] == ["BTC/USDT"]


def test_coin_lists_are_asked_for_once_a_week_and_no_further_after_a_refusal(coins, tmp_path):
    coins.broken = {"category=meme-token"}
    heat = load("coin", cache_dir=tmp_path)
    assert "no kind yet" in heat.note and "stablecoins" not in heat.note
    assert not any("layer-1" in a for a in coins.asked)
    coins.broken = set()
    assert load("coin", cache_dir=tmp_path).note == ""
    load("coin", cache_dir=tmp_path)
    assert sum("category=stablecoins" in a for a in coins.asked) == 1


def test_coins_without_the_lists_or_an_exchange_say_so(coins, tmp_path):
    coins.broken = {"category=", "binance"}
    heat = load("coin", cache_dir=tmp_path)
    assert {"LEO-USD", "XMR-USD"} <= set(shown(heat)) and "USDT" not in {t.label for t in heat.tiles}
    assert "stablecoins" in heat.note and "Binance" in heat.note


# -- longer changes -------------------------------------------------------------------------------
def daily(first, last, price):
    return [(first + timedelta(days=i), price(i)) for i in range((last - first).days + 1)]


def test_changes_count_from_the_last_close_on_or_before_the_day():
    last = date(2026, 12, 24)
    closes = [(d, 100.0 if d < date(2026, 12, 17) else 200.0) for d, _ in daily(date(2025, 12, 1), last, float) if d.weekday() < 5]
    got = period_changes(closes, 220.0)
    assert got["1w"] == pytest.approx(0.1)  # 17 December, a week ago, already closed at 200
    assert [got[p] for p in ("1m", "3m", "6m", "ytd", "1y")] == pytest.approx([1.2] * 5)


def test_a_year_that_starts_on_a_holiday_uses_the_close_before_it():
    closes = [(date(2025, 12, 26), 50.0), (date(2026, 12, 24), 100.0)]
    assert period_changes(closes, 100.0, before=80.0)["1y"] == pytest.approx(0.25)


def test_a_young_company_has_no_change_over_a_year():
    got = period_changes(daily(date(2026, 11, 1), date(2026, 12, 24), lambda i: 10.0), 11.0, before=10.0)
    assert got["1m"] == pytest.approx(0.1) and got["1y"] is got["ytd"] is got["3m"] is None


def test_a_month_before_the_31st_is_the_last_day_of_a_shorter_one():
    assert heatmap._months_before(date(2026, 3, 31), 1) == date(2026, 2, 28) and heatmap._months_before(date(2026, 1, 15), 3) == date(2025, 10, 15)


def tile(symbol, **figures):
    return Tile(symbol, symbol, symbol, "", "us", 1e9, None, None, {"1d": 0.0, **figures})


def spark(url):
    symbols = url.split("symbols=")[1].split("&")[0].split("%2C")
    stamps = [datetime(2026, 12, d, 12, tzinfo=timezone.utc).timestamp() for d in (1, 10, 24)]
    return {"spark": {"result": [{"symbol": s, "response": [{"timestamp": stamps, "indicators": {"quote": [{"close": [50.0, 100.0, None]}]},
                                                             "meta": {"regularMarketPrice": 110.0, "exchangeTimezoneName": "America/New_York"}}]}
                                 for s in symbols if s != "UNKNOWN"]}}


def test_a_period_is_filled_for_every_tile_in_batches_and_kept_for_the_day(web, tmp_path):
    web.pages["finance/spark"] = spark
    heat = HeatMap(tuple(tile(f"S{i}") for i in range(45)) + (tile("UNKNOWN"),), NOW)
    parts = []
    full = add_period(heat, "1w", tmp_path, parts.append)
    assert len(web.asked) == 3 and parts and all("1w" in t.figures for p in parts for t in p.tiles)
    assert full.tiles[0].figures["1w"] == pytest.approx(0.1) and full.tiles[-1].figures["1w"] is None and "UNKNOWN" in full.note
    assert "1m" not in full.tiles[0].figures and "1w" not in heat.tiles[0].figures
    web.asked.clear()
    assert add_period(HeatMap(heat.tiles[:45], NOW), "1m", tmp_path).tiles[0].figures["1m"] is None  # the closes don't go back that far
    assert web.asked == []


def test_changes_that_can_not_be_loaded_raise_only_when_there_are_none(web, tmp_path):
    web.pages["finance/spark"] = spark
    heat = HeatMap(tuple(tile(f"S{i}") for i in range(25)), NOW, "Before.")
    web.broken = {"S20"}
    part = add_period(heat, "1w", tmp_path)
    assert part.tiles[0].figures["1w"] and part.tiles[24].figures["1w"] is None and part.note.startswith("Before.") and "S20" in part.note
    web.broken = {"spark"}
    with pytest.raises(TimeoutError):
        add_period(HeatMap((tile("X"),), NOW), "1w", tmp_path)


def test_a_coins_longer_changes_come_from_its_exchange(web, tmp_path):
    first = datetime(2025, 12, 20, tzinfo=timezone.utc)
    web.pages["klines"] = lambda url: [[(first + timedelta(days=i)).timestamp() * 1000, "", "", "", "200" if i == 369 else "100"] for i in range(370)]
    heat = add_period(HeatMap((tile("BTC/USDT", **{"1w": 0.3}),), NOW), "3m", tmp_path)
    assert heat.tiles[0].figures == {"1d": 0.0, "1w": 0.3, "3m": 1.0} and "symbol=BTCUSDT" in web.asked[0]


def test_what_the_listing_has_needs_no_request(web, tmp_path):
    heat = HeatMap((tile("BTC/USDT", **{"1w": None}),), NOW)
    assert add_period(heat, "1w", tmp_path) is heat and add_period(heat, "1d", tmp_path) is heat and web.asked == []
    with pytest.raises(ValueError):
        add_period(heat, "2w", tmp_path)
