# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""ETF X-ray (#421): companies across funds, overlap, and what stays unseen."""

import json

import pytest

from tradebot import xray
from tradebot.core.models import AssetClass
from tradebot.portfolio import DividendInfo, Holding
from tradebot.xray import Fund, company_key, short_name


def holding(symbol, value, kind="stock", asset=AssetClass.STOCK):
    return Holding(symbol, 1, value, None, DividendInfo(), asset, kind)


WORLD = Fund("WORLD.DE", [("AAPL", "Apple Inc", .06), ("GOOGL", "Alphabet Inc Class A", .02),
                          ("GOOG", "Alphabet Inc Class C", .01), ("SAP.DE", "SAP SE", .01)])
TECH = Fund("TECH.DE", [("AAPL", "Apple Inc", .25), ("GOOGL", "Alphabet Inc Class A", .05)])
HELD = [holding("WORLD.DE", 1000, "etf"), holding("TECH.DE", 500, "etf"), holding("SAP.F", 100),
        holding("BTC", 900, "crypto", AssetClass.CRYPTO)]


@pytest.fixture
def x():
    return xray.xray(HELD, {"WORLD.DE": WORLD, "TECH.DE": TECH}, lambda s: {"SAP.F": "SAP SE"}.get(s, ""))


def test_a_company_adds_up_over_funds_and_direct_holdings(x):
    got = {c.name: c.parts for c in x.companies}
    assert got["Apple"] == pytest.approx({"WORLD.DE": 60, "TECH.DE": 125})
    assert got["SAP"] == pytest.approx({"SAP.F": 100, "WORLD.DE": 10})
    assert got["Alphabet"] == pytest.approx({"WORLD.DE": 30, "TECH.DE": 25})  # both share classes
    assert [c.name for c in x.companies] == ["Apple", "SAP", "Alphabet"]


def test_seen_counts_stocks_and_funds_only(x):
    assert x.total == 1600  # no crypto
    assert x.seen == pytest.approx((185 + 110 + 55) / 1600)


def test_overlap_is_the_sum_of_the_smaller_weights(x):
    assert x.overlap("WORLD.DE", "TECH.DE") == pytest.approx(.06 + .03)
    assert x.overlap("WORLD.DE", "TECH.DE") == x.overlap("TECH.DE", "WORLD.DE")
    assert [c.name for c, _, _ in x.shared("WORLD.DE", "TECH.DE")] == ["Apple", "Alphabet"]


def test_a_failed_fund_is_unseen_money_not_missing_money():
    x = xray.xray(HELD, {"WORLD.DE": WORLD, "TECH.DE": None})
    assert [s.symbol for s in x.sources if s.failed] == ["TECH.DE"]
    assert x.total == 1600
    assert x.overlap("WORLD.DE", "TECH.DE") == 0


def test_the_same_fund_at_two_brokers_is_one_source():
    x = xray.xray([holding("TECH.DE", 100, "etf"), holding("TECH.DE", 300, "etf")], {"TECH.DE": TECH})
    assert [(s.symbol, s.value) for s in x.sources] == [("TECH.DE", 400)]


def test_no_holdings():
    x = xray.xray([], {})
    assert (x.total, x.seen, x.companies) == (0, 0, [])


@pytest.mark.parametrize("a,b", [("Apple Inc", "Apple Inc."), ("Amazon.com Inc", "Amazon.com, Inc."),
                                 ("Taiwan Semiconductor Manufacturing Co Ltd",
                                  "Taiwan Semiconductor Manufacturing Company Limited"),
                                 ("Roche Holding AG Ordinary Shares new", "Roche Holding AG"),
                                 ("Meta Platforms Inc Class A", "Meta Platforms, Inc.")])
def test_spellings_of_one_company_meet(a, b):
    assert company_key(a) == company_key(b)


def test_different_companies_stay_apart():
    names = ["Deutsche Bank AG", "Deutsche Telekom AG", "Micron Technology Inc", "Micro Focus plc", "Group Holding Co"]
    assert len({company_key(n) for n in names}) == len(names)
    assert company_key("Group Holding Co")  # never empty


def test_short_names():
    assert short_name("Meta Platforms Inc Class A") == "Meta Platforms"
    assert short_name("SAP SE") == "SAP"
    assert short_name("AG") == "AG"
    assert short_name("Eli Lilly and Co") == "Eli Lilly"
    assert short_name("The Coca-Cola Company") == "Coca-Cola"
    assert short_name("The Company") == "The"
    assert short_name("Thermo Fisher Scientific Inc") == "Thermo Fisher Scientific"
    assert short_name("Marks and Spencer Group plc") == "Marks and Spencer"


def test_holdings_are_kept_and_an_old_copy_outlives_a_failure(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    calls = []

    def fetch(symbol):
        calls.append(symbol)
        return [("AAPL", "Apple Inc", .1)]

    def fail(symbol):
        raise ConnectionError("offline")

    assert xray.load("X.DE", fail) is None
    first = xray.load("X.DE", fetch)
    assert xray.load("X.DE", fetch) == first and calls == ["X.DE"]
    path = xray._path("X.DE")
    path.write_text(json.dumps({**json.loads(path.read_text(encoding="utf-8")), "fetched": 0}), encoding="utf-8")
    assert xray.load("X.DE", fail).holdings == first.holdings
    path.write_text("{", encoding="utf-8")
    assert xray.load_many(["X.DE"], fetch)["X.DE"].holdings == first.holdings
