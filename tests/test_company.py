# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Companies, funds and coins on one page (#435): the figures behind it, offline."""

import json
import sys
import time
import types
from datetime import date, timedelta

import pandas as pd
import pytest

from tradebot import company as co

TODAY = date(2026, 12, 26)


def raw_company(**info):
    """Sales 100, cost 40, selling 20, research 10, operating 30, tax 6, profit 24 (in billions)."""
    row = {"sales": 100e9, "cost": 40e9, "selling": 20e9, "research": 10e9, "operating": 30e9, "tax": 6e9, "profit": 24e9,
           "dividends": -8e9, "buybacks": -4e9, "shares": 1e9}
    before = {**row, "sales": 80e9, "profit": 8e9}
    return {
        "info": {"quoteType": "EQUITY", "longName": "Example AG", "sector": "Technology", "currency": "EUR", "financialCurrency": "EUR",
                 "regularMarketPrice": 480.0, "previousClose": 400.0, "trailingPE": 20.0, "forwardPE": 16.0, **info},
        "years": {"2025-12-31": row, "2024-12-31": before},
        "prices": [["2024-12-30", 160.0, 150.0], ["2025-12-30", 360.0, 350.0], ["2026-12-23", 480.0, 480.0]],
        "dividends": [["2025-05-15", 7.0], ["2026-05-15", 8.0]],
        "quarters": [["2027-01-28", 1.5, None], ["2026-10-20", 1.4, 1.6]],
    }


def make(raw=None, **info):
    return co.parse("EX.DE", raw or raw_company(**info))


def ask(c, question_id):
    return next(q for q in co.questions(c, TODAY) if q.id == question_id)


def values(flow):
    return {n.id: round(n.value / 1e9, 3) for n in flow.nodes}


def daily(*values, start=date(2024, 1, 1)):
    """One close a day, the same with dividends."""
    return [[str(start + timedelta(days=i)), v, v] for i, v in enumerate(values)]


@pytest.fixture(autouse=True)
def cache(tmp_path, monkeypatch):
    monkeypatch.setattr(co, "os_cache_dir", lambda: tmp_path)
    return tmp_path / "company"


# -- the money flow --------------------------------------------------------------------------------


def test_a_profitable_year_goes_step_by_step_from_sales_to_what_became_of_the_profit():
    flow = co.money_flow(make().years[-1])
    assert values(flow) == {"sales": 100, "after": 60, "cost": 40, "operating": 30, "selling": 20, "research": 10,
                            "profit": 24, "tax": 6, "dividends": 8, "buybacks": 4, "kept": 12}


def test_every_bar_passes_on_what_it_gets():
    flow = co.money_flow(make().years[-1])
    for n in flow.nodes:
        gets, gives = (sum(v for link in flow.links for v in [link[2]] if link[side] == n.id) for side in (1, 0))
        assert n.id == "sales" or gets == pytest.approx(n.value)
        assert gives == 0 or gives == pytest.approx(n.value)


def test_costs_the_source_does_not_name_are_shown_as_other_costs():
    year = make().years[-1]
    year.research = None  # 10 billion between the gross and the operating profit have no name now
    assert values(co.money_flow(year))["other"] == 10


def test_a_remainder_too_small_to_see_gets_no_bar():
    year = make().years[-1]
    year.research = 9.9e9
    assert "other" not in values(co.money_flow(year))


def test_income_beside_the_business_comes_in_at_the_operating_profit():
    year = make().years[-1]
    year.profit = 29e9  # 29 profit and 6 tax out of 30: 5 came from elsewhere
    flow = co.money_flow(year)
    assert values(flow)["financial"] == 5 and flow.node("financial").kind == "extra"


def test_paying_out_more_than_the_profit_takes_the_rest_from_reserves():
    year = make().years[-1]
    year.buybacks = 20e9  # 8 + 20 against a profit of 24
    flow = values(co.money_flow(year))
    assert flow["reserves"] == 4 and "kept" not in flow


def test_a_loss_is_the_part_of_the_costs_that_sales_did_not_cover():
    year = co.Year(date(2025, 12, 31), sales=10e9, cost=9e9, selling=4e9, research=3e9, operating=-6e9, profit=-6e9)
    flow = co.money_flow(year)
    assert values(flow) == {"sales": 10, "loss": 6, "cost": 9, "selling": 4, "research": 3}
    assert "profit" not in values(flow) and "dividends" not in values(flow)


def test_a_bank_without_cost_of_sales_goes_to_all_its_costs_at_once():
    year = co.Year(date(2025, 12, 31), sales=180e9, selling=60e9, tax=15e9, profit=55e9)
    flow = co.money_flow(year, financial=True)
    assert values(flow) == {"sales": 180, "profit": 55, "selling": 60, "other": 50, "tax": 15}
    assert flow.node("sales").label == "Income"


@pytest.mark.parametrize("missing", ["sales", "profit"])
def test_no_flow_without_sales_or_profit(missing):
    year = make().years[-1]
    setattr(year, missing, None)
    assert co.money_flow(year) is None


# -- a company's questions -------------------------------------------------------------------------


def test_the_price_is_told_in_years_of_profit_with_the_past_beside_it():
    q = ask(make(), "expensive")
    assert q.answer == "20 years of profit" and "it is 16" in q.text
    assert q.chart.labels == ["2024", "2025", "today"]
    assert q.chart.values == pytest.approx([20.0, 15.0, 20.0])  # 160 x 1 bn / 8 bn and 360 x 1 bn / 24 bn


def test_past_ratios_are_left_out_when_the_accounts_are_in_another_currency():
    c = make(currency="USD", financialCurrency="TWD")
    assert co.price_earnings(c) == [] and ask(c, "expensive").chart is None


def test_a_pence_price_is_measured_in_pounds_against_the_accounts():
    c = make(currency="GBp", financialCurrency="GBP")
    assert dict(co.price_earnings(c))["2025"] == pytest.approx(0.15)  # 360p x 1 bn / 24 bn


def test_a_loss_is_measured_against_sales_not_profit():
    raw = raw_company(trailingPE=None, priceToSalesTrailing12Months=3.0)
    raw["years"]["2025-12-31"]["profit"] = -5e9
    c = make(raw)
    assert ask(c, "expensive").answer == "No profit to measure by" and "3.0 times" in ask(c, "expensive").text
    assert ask(c, "earning").answer == "It makes a loss" and "€5.0 bn" in ask(c, "earning").text


def test_growth_is_the_yearly_average_and_carries_its_direction():
    q = ask(make(revenueGrowth=-0.05), "growing")
    assert (q.answer, q.trend) == ("25% a year", 1) and "shrank 5%" in q.text


def test_falling_sales_point_down():
    raw = raw_company()
    raw["years"]["2025-12-31"]["sales"] = 60e9
    q = ask(make(raw), "growing")
    assert (q.answer, q.trend) == ("25% a year", -1)


def test_what_is_left_of_sales():
    q = ask(make(), "earning")
    assert q.answer == "€24 of every €100" and "after €10 in 2024" in q.text


@pytest.mark.parametrize(("cash", "debt", "free", "answer"), [
    (12e9, 10e9, 5e9, "More cash than debt"),
    (10e9, 40e9, 10e9, "3 years to repay"),
    (10e9, 12e9, 10e9, "Repaid within a year"),
    (10e9, 40e9, -1e9, "More debt than cash"),
    (10e9, 40e9, None, "More debt than cash"),
    (None, 40e9, 1e9, "Not known"),
])
def test_debt_against_cash(cash, debt, free, answer):
    assert ask(make(totalCash=cash, totalDebt=debt, freeCashflow=free), "debt").answer == answer


def test_cash_that_is_burnt_is_said_even_when_there_is_more_of_it_than_debt():
    assert "spends more than it takes in: €2.0 bn" in ask(make(totalCash=12e9, totalDebt=1e9, freeCashflow=-2e9), "debt").text


def test_a_banks_debt_is_not_judged():
    assert ask(make(sector="Financial Services", totalCash=1e9, totalDebt=9e9), "debt").answer == "Not comparable"


def test_the_dividend_ahead_and_its_yield():
    q = ask(make(dividendRate=12.0, payoutRatio=0.4), "paying")
    assert q.answer == "€12.00 a share" and "yield of 2.5%" in q.text and "40%" in q.text
    assert q.chart.labels == ["2025", "expected"]  # this year isn't over


def test_a_dividend_in_pounds_for_a_price_in_pence():
    q = ask(make(currency="GBp", financialCurrency="GBP", regularMarketPrice=4000.0, dividendRate=1.2), "paying")
    assert q.answer == "120p a share" and "yield of 3.0%" in q.text


def test_no_dividend_is_said_plainly():
    raw = raw_company()
    raw["dividends"] = []
    assert ask(make(raw), "paying").answer == "Nothing at present"


def test_a_payer_without_a_known_rate_shows_its_last_payment():
    assert ask(make(), "paying").answer == "€8.00 a share last time"


def test_analysts_targets_come_with_a_warning():
    q = ask(make(targetLowPrice=400, targetMeanPrice=600, targetHighPrice=700, numberOfAnalystOpinions=1), "analysts")
    assert q.answer == "€600 on average" and q.text == "1 price target for the next 12 months. Such targets are often wrong."
    assert q.chart.ends == [400, 600, 700]


def test_a_company_the_source_knows_little_about_gets_six_honest_answers():
    c = co.parse("X", {"info": {"quoteType": "EQUITY", "sector": "Technology"}})
    assert [q.answer for q in co.questions(c, TODAY)] == ["Not known"] * 4 + ["Nothing at present", "Not known"]


# -- funds -----------------------------------------------------------------------------------------


def raw_fund(**info):
    return {"info": {"quoteType": "ETF", "currency": "EUR", "regularMarketPrice": 50.0, "netExpenseRatio": 0.2, **info},
            "fund": {"classes": {"stockPosition": 0.9, "bondPosition": 0.0, "cashPosition": 0.1},
                     "sectors": {"technology": 0.6, "energy": 0.39, "utilities": 0.01}, "ratings": {"us_government": 0.0},
                     "holdings": [["AAPL", "Apple Inc", 0.09], ["MSFT", "Microsoft Corp", 0.06]]},
            "prices": daily(*[100.0] * 400), "dividends": []}


def test_a_fund_is_split_into_what_it_holds_and_the_small_sectors_are_put_together():
    flow = co.flow_of(make(raw_fund()))
    assert {n.label: round(n.value, 3) for n in flow.nodes} == {
        "The fund": 1.0, "Stocks": 0.9, "Cash": 0.1, "Technology": 0.54, "Energy": 0.351, "Others": 0.009}


def test_a_bond_fund_shows_ratings_and_not_the_overlapping_government_share():
    raw = raw_fund()
    raw["fund"] = {"classes": {"bondPosition": 1.0}, "ratings": {"aa": 0.7, "a": 0.3, "us_government": 0.5}}
    assert [n.label for n in co.flow_of(make(raw)).nodes] == ["The fund", "Bonds", "Rated AA", "Rated A"]


def test_a_fund_has_its_own_questions():
    c = make(raw_fund())
    groups = {}
    for q in co.questions(c, TODAY):
        groups.setdefault(q.group, []).append(q.id)
    assert groups == {"What you buy": ["holding", "valued", "bonds", "size"], "What it costs you": ["cost", "fair", "trade"],
                      "How it moves": ["done", "falling", "swinging", "with", "paying"]}
    assert ask(c, "holding").answer == "15% in the 2 largest"
    assert ask(c, "cost").answer == "€2.00 a year"  # 0.2% of 1,000
    assert ask(c, "paying").answer == "Nothing"


def test_the_size_of_a_fund_names_a_currency_only_where_it_is_known():
    assert ask(make(raw_fund(totalAssets=3e9)), "size").answer == "3.0 bn"
    assert ask(make(raw_fund(totalAssets=3e9, currency="USD")), "size").answer == "$3.0 bn"


def test_a_gold_note_the_source_calls_a_stock_counts_as_a_fund():
    c = co.parse("4GLD.DE", {"info": {"quoteType": "EQUITY", "currency": "EUR"}, "prices": daily(1.0, 2.0)})
    assert c.kind == "fund" and co.flow_of(c) is None


def test_a_company_whose_accounts_did_not_arrive_stays_a_company():
    assert co.parse("X", {"info": {"quoteType": "EQUITY", "sector": "Technology"}}).kind == "company"


def test_the_largest_fall_with_its_high_its_low_and_the_way_back():
    c = make({**raw_fund(), "prices": daily(100.0, 120.0, 60.0, 90.0, 120.0, 114.0)})
    assert co.largest_fall(c) == (-0.5, date(2024, 1, 2), date(2024, 1, 3), date(2024, 1, 5))


def test_a_fall_that_has_not_been_made_up_has_no_way_back():
    assert co.largest_fall(make({**raw_fund(), "prices": daily(100.0, 80.0, 90.0)}))[3] is None


def test_a_price_that_only_rose_has_no_fall():
    assert co.largest_fall(make({**raw_fund(), "prices": daily(1.0, 2.0, 3.0)})) is None


def test_the_average_change_a_year():
    rate, since = co.per_year(make({**raw_fund(), "prices": [["2024-12-26", 100.0, 100.0], ["2026-12-26", 121.0, 121.0]]}))
    assert rate == pytest.approx(0.1, abs=1e-3) and since == date(2024, 12, 26)


def test_less_than_a_year_of_prices_gives_no_yearly_average():
    c = make({**raw_fund(), "prices": daily(*range(100, 300))})
    assert co.per_year(c) is None and ask(c, "done").answer == "Not known"


# -- coins -----------------------------------------------------------------------------------------


def raw_coin(**info):
    return {"info": {"quoteType": "CRYPTOCURRENCY", "name": "Bitcoin", "longName": "Bitcoin USD", "currency": "USD",
                     "regularMarketPrice": 50000.0, "marketCap": 1e12, "volume24Hr": 25e9, "circulatingSupply": 20e6,
                     "totalSupply": 20e6, "maxSupply": 21e6, **info}, "prices": daily(*[100.0] * 400)}


def coin(**info):
    return co.parse("BTC/USDT", raw_coin(**info))


def test_a_coin_with_a_limit_shows_what_is_made_and_what_is_to_come():
    c = coin()
    assert c.name == "Bitcoin"
    assert {n.id: n.value for n in co.flow_of(c).nodes} == {"all": 21e6, "made": 20e6, "future": 1e6, "out": 20e6}
    assert ask(c, "supply").answer == "At most 5.0% more"


def test_a_coin_without_a_limit_shows_what_is_held_back():
    c = coin(maxSupply=0, totalSupply=25e6)
    assert {n.id: n.value for n in co.flow_of(c).nodes} == {"all": 25e6, "out": 20e6, "held": 5e6}
    assert ask(c, "supply").answer == "No fixed limit"


def test_a_coins_questions_have_no_profit_in_them():
    answers = {q.id: q.answer for q in co.questions(coin(), TODAY)}
    assert answers["size"] == "$1,000 bn" and answers["trade"] == "$25.0 bn a day" and answers["paying"] == "Nothing by itself"
    assert "expensive" not in answers


def test_a_coin_of_unknown_supply_has_no_flow():
    assert co.flow_of(coin(circulatingSupply=None, totalSupply=None)) is None


@pytest.mark.parametrize("symbol", ["AAPL", "XNAS.DE", "BTC/USDT", "ETH/EUR"])
def test_supported_symbols(symbol):
    assert co.supported(symbol)


@pytest.mark.parametrize("symbol", ["", "^GSPC", "KO:PEP", "BTC/USDT:ETH/USDT", "EURUSD=X", "GC=F"])
def test_symbols_without_a_page(symbol):
    assert not co.supported(symbol)
    assert co.load(symbol, fetch=lambda *a: pytest.fail("asked for")).error


# -- telling a coin from its namesakes ---------------------------------------------------------------


@pytest.fixture
def yahoo(monkeypatch):
    """A yfinance where ARB-USD is a worthless namesake of the coin the exchanges trade at 0.10."""
    prices = {"ARB-USD": 0.0006, "ARB11841-USD": 0.101, "ARBITX9-USD": 0.1, "BTC-USD": 50000.0}

    class Ticker:
        def __init__(self, name):
            self.name, self.info = name, {"regularMarketPrice": prices.get(name)}

    class Search:
        def __init__(self, query, max_results=0):
            self.quotes = [{"symbol": s} for s in prices]

    monkeypatch.setitem(sys.modules, "yfinance", types.SimpleNamespace(Ticker=Ticker, Search=Search))


def test_a_coin_at_the_exchanges_price_is_taken(yahoo):
    assert co._coin_ticker("BTC/USDT", 49500.0).name == "BTC-USD"


def test_a_namesake_at_another_price_is_passed_over_for_the_right_coin(yahoo):
    assert co._coin_ticker("ARB/USDT", 0.10).name == "ARB11841-USD"


def test_no_coin_rather_than_a_wrong_one(yahoo):
    assert co._coin_ticker("ARB/USDT", 5.0) is None and co._coin_ticker("ZZZ/USDT", None) is None


# -- loading ---------------------------------------------------------------------------------------


def test_a_loaded_company_comes_from_the_cache_until_it_is_old(cache):
    calls = []

    def fetch(symbol):
        calls.append(symbol)
        return raw_company()

    first, again = co.load("EX.DE", fetch), co.load("EX.DE", fetch)
    assert calls == ["EX.DE"] and again.years == first.years and again.prices == first.prices
    co.load("EX.DE", fetch, max_age=0)
    assert len(calls) == 2


def test_a_coins_price_goes_along_with_the_request():
    seen = []
    co.load("BTC/USDT", lambda *a: seen.append(a) or raw_coin(), price_of=lambda s: 49500.0)
    assert seen == [("BTC/USDT", 49500.0)]


def offline(*_):
    raise OSError("offline")


def test_a_failed_request_keeps_the_older_figures_and_says_so():
    co.load("EX.DE", lambda s: raw_company())
    c = co.load("EX.DE", offline, refresh=True)
    assert c.name == "Example AG" and c.error == "offline"


def test_a_failed_first_request_never_raises():
    c = co.load("EX.DE", offline)
    assert c.error == "offline" and not c.kind


def test_missing_accounts_do_not_replace_known_ones():
    co.load("EX.DE", lambda s: raw_company())
    c = co.load("EX.DE", lambda s: {**raw_company(), "years": {}}, refresh=True)
    assert len(c.years) == 2 and c.error


def test_an_unknown_symbol_and_an_index_say_why_there_is_nothing(cache):
    assert "doesn't know" in co.load("NOPE", lambda s: {"info": {}}).error
    assert co.load("DX-Y.NYB", lambda s: {"info": {"quoteType": "INDEX"}}).error == co.NOT_HERE
    assert not cache.exists()  # nothing worth keeping


@pytest.mark.parametrize("content", ["", "[]", "{}", '{"version": 99}'])
def test_a_broken_cache_file_is_fetched_again(cache, content):
    cache.mkdir()
    (cache / "EX.DE.json").write_text(content, encoding="utf-8")
    assert co.load("EX.DE", lambda s: raw_company()).name == "Example AG"


def test_infinite_and_missing_figures_are_unknown_not_zero():
    raw = raw_company(trailingPE="Infinity")
    raw["years"]["2025-12-31"]["tax"] = float("nan")
    c = make(json.loads(json.dumps(raw)))
    assert c.num("trailingPE") is None and c.years[-1].tax is None


def test_sales_missing_from_the_accounts_are_cost_plus_gross_profit():
    assert co.parse("X", {"years": {"2025-12-31": {"cost": 40e9, "gross": 60e9}}}).years[0].sales == 100e9


def test_the_next_results_are_the_first_ones_still_to_come():
    soon, later = date.today() + timedelta(days=5), date.today() + timedelta(days=90)
    raw = {**raw_company(), "quarters": [[str(later), 1.0, None], [str(soon), 1.0, None], ["2020-01-01", 1.0, None]]}
    assert make(raw).next_results == soon


@pytest.mark.parametrize(("value", "currency", "text"), [
    (36.8e9, "EUR", "€36.8 bn"), (3809e9, "TWD", "3,809 bn TWD"), (650e6, "USD", "$650 m"), (-5.4e9, "USD", "-$5.4 bn"), (20.13e6, "", "20.1 m")])
def test_amounts_read_short(value, currency, text):
    assert co.big(value, currency) == text


def test_fetched_is_the_time_of_the_request():
    assert abs(co.load("EX.DE", lambda s: raw_company()).fetched - time.time()) < 60


# -- more about a fund -----------------------------------------------------------------------------


def with_averages(classes=None, **averages):
    raw = raw_fund()
    raw["fund"]["averages"] = averages
    raw["fund"]["classes"] = classes or raw["fund"]["classes"]
    return make(raw)


def test_a_stock_funds_companies_are_priced_in_years_of_profit():
    q = ask(with_averages(earnings=22.2, book=4.9, **{"category earnings": 25.0}), "valued")
    assert q.answer == "22 years of profit"
    assert q.details == [("Price / earnings", "22.2"), ("Price / book value", "4.9"), ("Price / earnings, funds of its kind", "25.0")]


def test_a_bond_funds_few_stocks_are_not_priced():
    assert ask(with_averages({"bondPosition": 0.95, "stockPosition": 0.05}, earnings=22.0), "valued").answer == "Not known"


def bond_fund(moves, rates, classes=None, **info):
    """Weekly prices and the interest rate beside them, both as steps from week to week."""
    price, rate, prices, levels = 100.0, 4.0, [], []
    for m, r in zip(moves, rates):
        price, rate = price * (1 + m), rate + r
        prices.append(price)
        levels.append(rate)
    raw = raw_fund(currency="USD", **info)
    raw["fund"]["classes"] = classes or {"bondPosition": 1.0}
    raw["prices"] = daily(*[v for v in prices for _ in range(7)])
    c = co.parse("BONDS", raw)
    c.others = {co.RATE: mondays(levels)}
    return c


UP_DOWN = [0.1, -0.1, 0.05, -0.05] * 15


def test_what_a_rate_rise_costs_is_measured_from_the_funds_own_moves():
    c = bond_fund([-0.15 * r for r in UP_DOWN], UP_DOWN)  # 15 % down for one percentage point
    assert ask(c, "bonds").answer == "About 15% down" and co.RATE not in co.together(c)


def test_a_fund_that_does_not_follow_the_rate():
    assert ask(bond_fund([0.01, 0.01, -0.01, -0.01] * 15, UP_DOWN), "bonds").answer == "Little changes"


@pytest.mark.parametrize("change", [{"classes": {"stockPosition": 1.0}}, {"weeks": 20}])
def test_no_answer_about_rates_for_stocks_or_a_short_time(change):
    steps = UP_DOWN[:change.get("weeks", 60)]
    assert ask(bond_fund([-0.15 * r for r in steps], steps, change.get("classes")), "bonds").answer == "Not known"


def us_fund(**info):
    return co.parse("FUND", raw_fund(**{"currency": "USD", "regularMarketPrice": 102.0, "previousClose": 102.0, "navPrice": 100.0, **info}))


@pytest.mark.parametrize("price, answer", [(102.0, "2.0% too much"), (97.0, "3.0% too little"), (100.05, "Yes, as good as exact")])
def test_the_price_of_a_fund_against_what_it_holds(price, answer):
    assert ask(us_fund(regularMarketPrice=price, previousClose=price), "fair").answer == answer


def test_a_days_move_is_not_taken_for_a_gap():
    # the value is the last close's: 100 against 100 then, not against today's 103
    assert ask(us_fund(regularMarketPrice=103.0, previousClose=100.0), "fair").answer == "Yes, as good as exact"


def test_a_value_in_an_unnamed_currency_is_not_compared():
    assert ask(make(raw_fund(navPrice=58.0)), "fair").answer == "Not known"


def test_the_gap_between_buying_and_selling():
    assert ask(us_fund(bid=101.9, ask=102.1), "trade").answer == "$1.96 per $1,000"  # 0.2 / 102 of 1,000


@pytest.mark.parametrize("bid, ask_price", [(0.0, 102.1), (50.0, 102.1), (102.1, 101.9), (10.0, 10.1)])
def test_leftover_offers_at_night_are_not_a_gap(bid, ask_price):
    q = ask(us_fund(bid=bid, ask=ask_price, averageVolume=1e6), "trade")
    assert q.answer == "$102 m a day"


# -- how a fund or coin moves ------------------------------------------------------------------------


def moving(*values, **info):
    raw = raw_coin(**info)
    raw["prices"] = daily(*values)
    return co.parse("BTC/USDT", raw)


def test_the_daily_swing_is_the_deviation_of_the_daily_changes():
    # up and down by the same factor every day: ln(1.02) = 1.98 % either way
    q = ask(moving(*[100.0, 102.0] * 100), "swinging")
    assert q.answer == "2.0% a day" and "about as always" in q.text


def test_too_few_days_have_no_swing():
    assert ask(moving(*[100.0, 102.0] * 40), "swinging").answer == "Not known"


def mondays(values, start=date(2024, 1, 1)):  # a Monday
    return [(start + timedelta(weeks=i), v) for i, v in enumerate(values)]


def test_what_moves_the_same_way_every_week_correlates_fully_and_the_opposite_reversed():
    wave = [100.0, 110.0, 105.0, 120.0, 90.0] * 12
    c = moving(*[v for v in wave for _ in range(7)])
    c.others = {"Gold": mondays(wave), "US stocks": mondays([1 / v for v in wave]), "Short": mondays(wave[:10])}
    assert co.together(c) == pytest.approx({"Gold": 1.0, "US stocks": -1.0})
    c.others = {"Gold": mondays(wave)}
    assert ask(c, "with").answer == "Gold"
    c.others = {"US stocks": mondays([1 / v for v in wave])}
    assert ask(c, "with").answer == "Against US stocks"


def test_bitcoin_is_not_compared_with_itself():
    wave = [100.0, 110.0, 105.0, 120.0, 90.0] * 12
    c = moving(*[v for v in wave for _ in range(7)])
    c.others = {"Bitcoin": mondays(wave)}
    assert ask(c, "with").answer == "Not known"


# -- a coin's network --------------------------------------------------------------------------------


def networked(**series):
    c = coin()
    c.network = {name: mondays(values, date(2025, 12, 1)) for name, values in series.items()}
    return c


def test_active_wallets_against_a_year_ago():
    q = ask(networked(wallets=[400_000.0] * 5 + [500_000.0] * 50, transactions=[1000.0] * 55), "used")
    assert q.answer == "500,000 active wallets a day" and q.trend == 1 and "25% more than a year ago" in q.text
    assert [s.name for s in q.history] == ["Active wallets", "Transactions"]
    assert ("Active wallets", "500,000 (+25% in a year)") in q.details


def test_a_coin_without_a_known_network_has_no_question_about_it():
    ids = [q.id for q in co.questions(coin(), TODAY)]
    assert not {"used", "moved", "fees", "in_profit", "on_exchanges", "bets", "owned"} & set(ids)


def test_what_is_traded_on_exchanges_and_what_moves_on_the_chain_stay_apart():
    c = networked(volume=[9e9] * 10, moved=[18e9] * 10)
    assert ask(c, "moved").answer == "$18.0 bn a day" and [s.name for s in ask(c, "moved").history] == ["Moved on the chain"]
    assert [s.name for s in ask(c, "trade").history] == ["Traded on exchanges"]


@pytest.mark.parametrize("ratio, answer, trend", [(1.8, "80% up", 1), (0.7, "30% down", -1), (1.01, "About even", 0)])
def test_whether_holders_are_in_profit(ratio, answer, trend):
    q = ask(networked(paid=[2.0, ratio]), "in_profit")
    assert (q.answer, q.trend) == (answer, trend)


def test_coins_on_exchanges_are_counted_not_added_up_from_the_flows():
    q = ask(networked(on_exchanges=[0.13] * 5 + [0.12] * 50, to_exchanges=[-1e9] * 55), "on_exchanges")
    assert q.answer == "12.0% of all" and q.details[:2] == [("A month ago", "12.0%"), ("A year ago", "13.0%, 200,000 coins more")]  # 1 % of 20 m


@pytest.mark.parametrize("rate, answer", [(0.11, "Neither way"), (0.40, "On a rise"), (-0.10, "On a fall")])
def test_the_usual_funding_is_no_bet_on_a_rise(rate, answer):
    assert ask(networked(funding=[0.1, rate]), "bets").answer == answer


def test_the_mood_alone_when_there_is_no_perpetual():
    assert ask(networked(mood=[50.0, 13.0]), "bets").answer == "13 of 100: extreme fear"


def test_fees_against_the_market_value():
    q = ask(networked(fees=[1e6] * 60), "fees")
    assert q.answer == "$1.0 m a day" and ("Market value / fees of a year", "2,740") in q.details  # 1e12 / 365e6


def test_the_companies_that_hold_a_coin():
    c = coin()
    c.owners = {"coins": 1e6, "count": 2, "companies": [["Big Corp", "US", 9e5, 0.045], ["Small Corp", "", 1e5, 0.005]]}
    q = ask(c, "owned")
    assert q.answer == "5.0% of all coins" and q.details == [("Big Corp (US)", "900,000, 4.50%"), ("Small Corp", "100,000, 0.50%")]


@pytest.mark.parametrize("lo, hi, marks", [(595_583, 1_100_000, [400_000, 600_000, 800_000, 1_000_000, 1_200_000]), (0, 0.018, [0, 0.005, 0.01, 0.015, 0.02]),
                                           (-3.0, 4.0, [-4, -2, 0, 2, 4])])
def test_an_axis_has_round_values_around_the_line(lo, hi, marks):
    assert co.round_marks(lo, hi) == pytest.approx(marks)


@pytest.mark.parametrize("unit, value, text", [("n", 622_944.5, "622,944"), ("$", 0.0, "$0"), ("$", 1.4e5, "$0.14 m"), ("%", 0.1195, "11.9%"), ("hash", 825_132_811.0, "825 EH/s"),
                                               ("x", 0.955, "0.95")])
def test_how_a_series_says_its_values(unit, value, text):
    assert co.Series("", [], unit).say(value) == text


# -- loading what takes longer ------------------------------------------------------------------------

MORE = {"others": {"Gold": [["2026-12-14", 1.0], ["2026-12-21", 2.0]]}, "network": {"wallets": [["2026-12-21", 5.0]]}, "owners": {"coins": 1.0, "companies": []}}


def test_more_is_kept_and_not_asked_for_again(cache):
    asked = []
    c = coin()
    assert co.load_more(c, lambda *a: asked.append(a) or MORE) and asked == [("BTC/USDT", 50000.0)]
    assert c.network == {"wallets": [(date(2026, 12, 21), 5.0)]} and c.others["Gold"][1] == (date(2026, 12, 21), 2.0)
    again = coin()
    assert co.load_more(again, offline) and again.network == c.network


def test_a_source_that_fails_keeps_what_it_had(cache):
    co.load_more(coin(), lambda *a: MORE)
    c = coin()
    assert co.load_more(c, lambda *a: {"network": {"fees": [["2026-12-21", 9.0]]}, "others": {}}, max_age=0)
    assert set(c.network) == {"wallets", "fees"} and "Gold" in c.others
    assert co.load_more(c := coin(), offline, max_age=0) and "wallets" in c.network


@pytest.mark.parametrize("content", ["{", "[]", '{"version": 2, "fetched": 9e12, "raw": {"network": {"wallets": [["never", 1]]}}}'])
def test_an_unreadable_file_leaves_the_page_without_more(cache, content):
    cache.mkdir(parents=True, exist_ok=True)
    c = coin()
    co._path(c.symbol).with_suffix(".more.json").write_text(content, encoding="utf-8")
    assert not co.load_more(c, offline) and c.network == {}


OLDER = {"years": {"2023-12-31": {"sales": 64e9, "profit": 4e9, "shares": 1e9, "dividends": -1e9, "price": 90.0},
                   "2022-12-31": {"sales": 51.2e9, "profit": 2e9}, "2024-12-31": {"sales": 1.0, "profit": 1.0}}}


def test_a_companys_older_years_come_before_the_known_ones(cache):
    c = make()
    assert co.load_more(c, lambda *a: OLDER)
    assert [(y.label, y.sales) for y in c.years] == [("2022", 51.2e9), ("2023", 64e9), ("2024", 80e9), ("2025", 100e9)]
    assert c.older == "2024" and c.years[1].dividends == 1e9
    q = ask(c, "growing")
    assert q.answer == "25% a year" and "since 2022" in q.text and q.chart.labels == ["2022", "2023", "2024", "2025"]
    assert dict(co.price_earnings(c))["2023"] == pytest.approx(22.5)  # the price from the year, before the daily ones begin
    assert not co.load_more(c, offline) and len(c.years) == 4  # a second time adds nothing twice


def test_a_company_the_sec_does_not_have_stays_as_it_is(monkeypatch):
    monkeypatch.setattr(co, "fetch_older", lambda c: {"years": {}})
    c = make()
    assert not co.load_more(c) and len(c.years) == 2 and c.older == ""


def test_the_older_years_are_asked_for_in_yahoos_form(monkeypatch):
    class Ticker:
        def __init__(self, symbol):
            pass

        def history(self, **_):
            days = pd.to_datetime(["2023-12-01", "2024-06-01", "2024-07-01"]).tz_localize("Europe/Berlin")
            return pd.DataFrame({"Close": [90.0, 91.0, float("nan")], "Stock Splits": [0.0, 2.0, 0.0]}, index=days)

    asked = {}

    def fetch(symbol, name, currency, years, splits):
        asked.update(symbol=symbol, name=name, currency=currency, years=years, splits=splits)
        return {"2023-12-31": {"sales": 1.0}, "2022-12-31": {"sales": 1.0}}

    monkeypatch.setitem(sys.modules, "yfinance", types.SimpleNamespace(Ticker=Ticker))
    monkeypatch.setattr(co.sec, "fetch", fetch)
    assert co.fetch_older(make())["years"] == {"2023-12-31": {"sales": 1.0, "price": 90.0}, "2022-12-31": {"sales": 1.0}}
    assert (asked["name"], asked["currency"], asked["splits"]) == ("Example AG", "EUR", [(date(2024, 6, 1), 2.0)])
    assert asked["years"]["2025-12-31"]["dividends"] == -8e9 and asked["years"]["2025-12-31"]["sales"] == 100e9


@pytest.mark.parametrize("sales, cost, gross, shown", [(729e9, 59e9, 250e9, 309e9), (110e9, 40e9, 60e9, 110e9), (None, 40e9, 60e9, 100e9), (100e9, None, 60e9, 100e9)])
def test_sales_before_rebates_give_way_to_cost_and_gross_profit(sales, cost, gross, shown):
    raw = raw_company()
    raw["years"]["2025-12-31"].update(sales=sales, cost=cost, gross=gross)
    assert make(raw).years[-1].sales == shown


def test_growth_over_a_few_years_says_that_no_more_are_known():
    raw = raw_company()
    assert "Earlier years are not known" in ask(make(raw), "growing").text
    raw["years"].update({f"{y}-12-31": {"sales": 1e9} for y in range(2018, 2024)})
    assert "not known" not in ask(make(raw), "growing").text


@pytest.mark.parametrize("texts, step, shown", [
    ([30.0] * 4, 60.0, {0: range(0, 1), 1: range(1, 2), 2: range(2, 3), 3: range(3, 4)}),
    ([50.0] * 5, 30.0, {0: range(0, 2), 2: range(1, 4), 4: range(3, 5)}),  # wider than a bar: over its neighbours too
    ([50.0], 10.0, {0: range(0, 1)}),
    ([500.0] * 3, 10.0, {2: range(0, 3)}),
])
def test_bars_too_narrow_for_their_words_leave_some_out_but_never_the_newest(texts, step, shown):
    assert co.spoken_bars(texts, [20.0] * len(texts), step) == shown


def test_fewer_wallets_point_down():
    q = ask(networked(wallets=[500_000.0] * 5 + [400_000.0] * 50), "used")
    assert q.trend == -1 and q.text.startswith("20% fewer than a year ago.")
