# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A company's older years from the SEC (#445), offline."""

import json
import os
import time
from datetime import date

import pytest

from tradebot import sec


@pytest.fixture(autouse=True)
def cache(tmp_path, monkeypatch):
    monkeypatch.setattr(sec, "os_cache_dir", lambda: tmp_path)
    return tmp_path / "sec"


def rows(values: dict, form="10-K", day="12-31", filed=None):
    return [{"start": f"{y - 1}-{day}", "end": f"{y}-{day}", "val": v, "form": form, "filed": filed or f"{y + 1}-02-20"} for y, v in values.items()]


def facts(unit="USD", rules="us-gaap", **names):
    return {"facts": {rules: {n: {"units": {unit: r}} for n, r in names.items()}}}


def older(raw, years, currency="USD", splits=()):
    return sec.older(years, [sec.yearly(r, currency) for r in (raw if isinstance(raw, list) else [raw])], splits)


YAHOO = {f"{y}-12-31": {"sales": float(s), "profit": float(p)} for y, s, p in ((2022, 100, 10), (2023, 110, 11), (2024, 120, 12))}
SALES = {2019: 70, 2020: 80, 2021: 90, 2022: 100, 2023: 110, 2024: 120}
PROFIT = {y: v / 10 for y, v in SALES.items()}


def test_the_years_before_yahoos_go_back_to_the_first_one_known():
    got = older(facts(Revenues=rows(SALES), NetIncomeLoss=rows(PROFIT)), YAHOO)
    assert {end: r["sales"] for end, r in got.items()} == {"2021-12-31": 90, "2020-12-31": 80, "2019-12-31": 70}
    assert got["2020-12-31"]["profit"] == 8


def test_a_name_that_means_only_a_part_of_the_sales_is_left_out():
    part = {y: v * 0.6 for y, v in {**SALES, 2018: 60}.items()}
    got = older(facts(Revenues=rows(part), RevenueFromContractWithCustomerExcludingAssessedTax=rows(SALES), NetIncomeLoss=rows(PROFIT)), YAHOO)
    assert got["2021-12-31"]["sales"] == 90 and "2018-12-31" not in got


def test_a_name_that_ended_earlier_continues_the_one_that_agrees_with_it():
    now = {y: v for y, v in SALES.items() if y >= 2021}
    before = {2018: 60, 2019: 70, 2020: 80, 2021: 90.5}
    got = older(facts(Revenues=rows(now), SalesRevenueNet=rows(before), SalesRevenueGoodsNet=rows({2017: 1, 2021: 50}),
                      NetIncomeLoss=rows({2018: 6, **PROFIT})), YAHOO)
    assert [r["sales"] for r in got.values()] == [90, 80, 70, 60]


@pytest.mark.parametrize("names", [
    {"Revenues": rows({y: v * 3 for y, v in SALES.items()}), "NetIncomeLoss": rows(PROFIT)},  # another company
    {"Revenues": rows(SALES), "NetIncomeLoss": rows({y: 1 for y in SALES})},
    {"NetIncomeLoss": rows(PROFIT)},
])
def test_figures_that_are_not_this_companys_give_nothing(names):
    assert older(facts(**names), YAHOO) == {}


def test_a_gap_ends_the_history():
    got = older(facts(Revenues=rows({y: v for y, v in {**SALES, 2018: 60}.items() if y != 2020}), NetIncomeLoss=rows(PROFIT)), YAHOO)
    assert list(got) == ["2021-12-31"]


def test_no_more_than_ten_years_back():
    long = {y: 100 + y - 2022 for y in range(2008, 2025)}
    yahoo = {e: {"sales": float(long[int(e[:4])]), "profit": r["profit"]} for e, r in YAHOO.items()}
    got = older(facts(Revenues=rows(long), NetIncomeLoss=rows(PROFIT)), yahoo)
    assert min(got) == "2014-12-31"


def test_quarters_other_forms_and_older_versions_of_a_year_do_not_count():
    quarter = [{**r, "start": f"{r['end'][:4]}-10-01", "val": 1} for r in rows(SALES)]
    first = rows({2021: 70}, filed="2022-02-01")
    raw = facts(Revenues=[*first, *rows(SALES), *quarter, *rows({2021: 5}, form="8-K", filed="2030-01-01")], NetIncomeLoss=rows(PROFIT))
    assert older(raw, YAHOO)["2021-12-31"]["sales"] == 90


def test_a_year_of_whole_weeks_is_named_as_yahoo_does():
    weeks = {"2019": "2020-01-03", "2020": "2021-01-01", "2021": "2021-12-31"}
    def in_weeks(values):
        return rows({y: v for y, v in values.items() if y >= 2022}) + [
            {"start": f"{int(y)}-01-03", "end": end, "val": values[int(y)], "form": "10-K", "filed": "2023-01-20"} for y, end in weeks.items()]
    got = older(facts(Revenues=in_weeks(SALES), NetIncomeLoss=in_weeks(PROFIT)), YAHOO)
    assert list(got) == ["2021-12-31", "2020-12-31", "2019-12-31"]


def test_the_reports_under_an_earlier_number_are_joined():
    late, early = ({y: v for y, v in SALES.items() if keep(y)} for keep in (lambda y: y >= 2022, lambda y: y <= 2022))
    both = [facts(Revenues=rows(s), NetIncomeLoss=rows({y: PROFIT[y] for y in s})) for s in (late, early)]
    assert older(both, YAHOO) == {}, "one shared year is too few to be sure"
    early[2023] = 110
    both[1] = facts(Revenues=rows(early), NetIncomeLoss=rows({y: PROFIT[y] for y in early}))
    assert len(older(both, YAHOO)) == 3


def test_money_paid_out_is_negative_and_shares_count_later_splits():
    raw = facts(Revenues=rows(SALES), NetIncomeLoss=rows(PROFIT), PaymentsOfDividends=rows({y: 5 for y in SALES}))
    raw["facts"]["us-gaap"]["CommonStockSharesOutstanding"] = {"units": {"shares": [
        {"end": f"{y}-12-31", "val": 10 if y < 2022 else 40, "form": "10-K", "filed": f"{y + 1}-02-20"} for y in SALES]}}
    yahoo = {e: {**r, "dividends": -5.0, "shares": 40.0} for e, r in YAHOO.items()}
    got = older(raw, yahoo, splits=[(date(2022, 6, 1), 4.0)])["2021-12-31"]
    assert (got["dividends"], got["shares"]) == (-5, 40)


def test_the_international_rules_and_another_currency():
    raw = facts("EUR", "ifrs-full", Revenue=rows(SALES, form="20-F"), ProfitLoss=rows(PROFIT, form="20-F"))
    assert len(older(raw, YAHOO, "EUR")) == 3
    assert older(raw, YAHOO, "USD") == {}


TICKERS = [[1, "SAN", "Banco Santander, S.A."], [2, "SNY", "Sanofi"], [3, "NVO", "NOVO NORDISK A S"], [4, "SAP", "SAP SE"]]


@pytest.mark.parametrize("symbol, name, found", [
    ("SAN", "Banco Santander, S.A.", [1]), ("SAN.PA", "Sanofi", [2, 1]), ("NOVO-B.CO", "Novo Nordisk A/S", [3]), ("SAP.DE", "SAP SE", [4]), ("BMW.DE", "BMW AG", [])])
def test_a_company_is_looked_for_by_ticker_and_by_name(symbol, name, found):
    assert sec.numbers(symbol, name, TICKERS) == found


def test_the_answers_are_kept_and_an_old_one_is_better_than_none(cache, monkeypatch):
    asked = []

    def get(url):
        asked.append(url)
        return {"0": {"cik_str": 7, "ticker": "EX", "title": "Example Inc"}} if url == sec.TICKERS_URL else \
            facts(Revenues=rows(SALES), NetIncomeLoss=rows(PROFIT))

    monkeypatch.setattr(sec, "_get", get)
    first = sec.fetch("EX", "Example Inc", "USD", YAHOO)
    assert len(first) == 3 and len(asked) == 2
    assert sec.fetch("EX", "Example Inc", "USD", YAHOO) == first and len(asked) == 2

    def down(url):
        raise OSError("offline")

    monkeypatch.setattr(sec, "_get", down)
    for path in cache.iterdir():
        os.utime(path, (0, time.time() - 30 * 86400))
    assert sec.fetch("EX", "Example Inc", "USD", YAHOO) == first
    for path in cache.iterdir():
        path.write_text(json.dumps([]) if path.stem == "tickers" else "{broken", encoding="utf-8")
        os.utime(path, (0, 0))
    with pytest.raises(OSError):
        sec.fetch("EX", "Example Inc", "USD", YAHOO)
