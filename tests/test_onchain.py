# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A coin's network over the years (:mod:`tradebot.onchain`), offline."""

from datetime import date, datetime, timedelta, timezone

import pytest

from tradebot import onchain as oc

MONDAY = date(2026, 12, 14)
DAYS = [MONDAY + timedelta(days=i) for i in range(7)]


def stamp(day):
    return int(datetime(day.year, day.month, day.day, tzinfo=timezone.utc).timestamp())


def metrics(days=DAYS, price="50000", **values):
    return {"data": [{"asset": "x", "time": f"{d}T00:00:00.000000000Z", "PriceUSD": price, **values} for d in days]}


def source(answers):
    """The sources by a part of their address; everything else is offline."""
    asked = []

    def get(url, *_):
        asked.append(url)
        for part, answer in answers.items():
            if part in url:
                return answer
        raise OSError("offline")

    get.asked = asked
    return get


def test_a_week_is_the_average_of_its_days_and_the_running_week_is_left_out():
    points = [(d, float(i)) for i, d in enumerate(DAYS)] + [(MONDAY + timedelta(days=7), 100.0)]
    assert oc.weekly(points) == [(MONDAY, 3.0)]


def test_missing_days_are_not_zero():
    assert oc.weekly([(d, 10.0 if i < 4 else None) for i, d in enumerate(DAYS)]) == [(MONDAY, 10.0)]


def test_the_network_of_a_coin():
    get = source({"assets=btc&": metrics(AdrActCnt="600000", FeeTotNtv="2", SplyExNtv="3", SplyCur="20", FlowInExUSD="5", FlowOutExUSD="7")})
    got = oc.coin_metrics("BTC", 50100.0, get)
    assert {k: v[0][1] for k, v in got.items() if v} == {"wallets": 600000.0, "fees": 100000.0, "on_exchanges": 0.15, "to_exchanges": -2.0}


@pytest.mark.parametrize("price", [30000.0, None, 0.0])
def test_a_namesake_at_another_price_is_not_taken(price):
    assert oc.coin_metrics("BTC", price, source({"assets=btc&": metrics(AdrActCnt="1")})) == {}


def test_a_chain_the_source_has_under_another_name():
    get = source({"assets=avax&": metrics(price="6"), "assets=avaxc&": metrics(price=None, AdrActCnt="36000")})
    assert oc.coin_metrics("AVAX", 6.0, get)["wallets"] == [(MONDAY, 36000.0)]


CHAINS = [{"name": "Ethereum", "tokenSymbol": "ETH", "gecko_id": "ethereum", "tvl": 33e9}, {"name": "Copy", "tokenSymbol": "ETH", "gecko_id": "copy", "tvl": 2e9},
          {"name": "Base", "tokenSymbol": None, "gecko_id": None, "tvl": 4e9}]


def test_a_coins_chain_is_its_own_not_one_it_is_traded_on():
    get = source({"/v2/chains": CHAINS, "coingecko:ethereum": {"coins": {"coingecko:ethereum": {"price": 1600}}},
                  "overview/dexs/Ethereum": {"totalDataChart": [[stamp(d), 1e9] for d in DAYS]}})
    assert oc.llama("ETH", 1590.0, get) == {"chain_trades": [(MONDAY, 1e9)]}
    assert not any("Copy" in u or "Solana" in u for u in get.asked)


def test_a_chain_whose_coin_has_another_price_is_not_taken():
    get = source({"/v2/chains": CHAINS, "coingecko:ethereum": {"coins": {"coingecko:ethereum": {"price": 3}}}})
    assert oc.llama("ETH", 1590.0, get) == {}


def test_a_coin_without_a_chain_and_bitcoin_have_no_apps():
    assert oc.llama("PEPE", 1.0, source({"/v2/chains": CHAINS})) == {} and oc.llama("BTC", 1.0, source({})) == {}


def test_a_wrapped_coin_shows_the_network_of_the_coin_itself():
    get = source({"assets=btc&": metrics(AdrActCnt="600000")})
    assert oc.fetch("WBTC", 50000.0, get, today=date(2026, 12, 26))["wallets"] == [(MONDAY, 600000.0)]


def rates(symbol_days=10, rate="0.0001"):
    first = stamp(date(2026, 12, 13))
    return [{"fundingTime": (first + i * 8 * 3600) * 1000, "fundingRate": rate} for i in range(symbol_days * 3)]


def test_funding_is_scaled_to_a_year():
    got = oc.funding("BTC", None, source({"symbol=BTCUSDT": rates()}))["funding"]
    assert got[0][0] == MONDAY and got[0][1] == pytest.approx(0.1095)  # 0.01 % three times a day, 365 days


def test_a_cheap_coins_perpetual_is_quoted_by_the_thousand():
    assert oc.funding("PEPE", None, source({"symbol=1000PEPEUSDT": rates()}))["funding"]
    assert oc.funding("NOPE", None, source({})) == {}


def test_a_figure_that_ended_long_ago_is_left_out():
    get = source({"assets=btc&": metrics(AdrActCnt="600000")})
    assert "wallets" in oc.fetch("BTC", 50000.0, get, today=date(2027, 1, 26))
    assert oc.fetch("BTC", 50000.0, get, today=date(2027, 4, 26)) == {}


def test_offline_is_empty_and_never_raises():
    assert oc.fetch("BTC", 50000.0, source({}), today=date(2026, 12, 26)) == {}


def test_the_companies_that_hold_a_coin():
    row = {"name": "Big Corp", "country": "US", "total_holdings": 9e5, "percentage_of_total_supply": 4.5}
    got = oc.owners("WBTC", source({"public_treasury/bitcoin": {"total_holdings": 9e5, "companies": [row, {"name": "", "total_holdings": 1}]}}))
    assert got == {"coins": 9e5, "companies": [["Big Corp", "US", 9e5, 0.045]], "count": 1}
    assert oc.owners("PEPE", source({})) == {}
