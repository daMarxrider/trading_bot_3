# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Fundamentals and corporate events (#165). The provider is always replaced: no test touches the network."""

import time
from datetime import date, timedelta

import numpy as np
import pandas as pd
import pytest

from tradebot import fundamentals as fund
from tradebot.screener import run_screen

TODAY = date.today()
INFO = {"longName": "Acme Corp", "sector": "Industrials", "currency": "USD", "trailingPE": 12.5, "forwardPE": 11.0,
        "priceToSalesTrailing12Months": 1.8, "profitMargins": 0.12, "operatingMargins": 0.2, "revenueGrowth": 0.07,
        "earningsGrowth": -0.03, "dividendRate": 2.0, "currentPrice": 100.0, "marketCap": 5e10}
RAW = {"info": INFO,
       "earnings": [TODAY - timedelta(days=90), TODAY + timedelta(days=20)],
       "splits": {pd.Timestamp("2020-08-31", tz="America/New_York"): 4.0},
       "dividends": {pd.Timestamp("2024-02-09"): 0.24},
       "ex_dividend": TODAY + timedelta(days=5)}


@pytest.fixture(autouse=True)
def cache(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))


def counting(raw=RAW):
    calls = []

    def fetch(symbol):
        calls.append(symbol)
        return raw

    fetch.calls = calls
    return fetch


def test_parse_info():
    f = fund.parse_info(INFO)
    assert (f.name, f.pe, f.ps, f.profit_margin, f.market_cap) == ("Acme Corp", 12.5, 1.8, 0.12, 5e10)
    assert f.dividend_yield == pytest.approx(0.02)  # rate / price, whatever scale Yahoo uses for its own field
    assert f.has_data()


def test_parse_info_missing_and_loss_making():
    f = fund.parse_info({"trailingPE": "Infinity", "profitMargins": None, "forwardPE": "x"})
    assert f.pe is None and f.profit_margin is None and f.forward_pe is None and not f.has_data()
    assert fund.parse_info({"trailingPE": -4.0}).pe is None


def test_parse_events():
    ev = fund.parse_events(RAW)
    kinds = [(e.kind, e.label) for e in ev]
    assert ("split", "Split 4:1") in kinds and ("earnings", "Earnings") in kinds
    assert sum(e.kind == "dividend" for e in ev) == 2  # the paid one and the announced ex-dividend date
    assert ev == sorted(ev)
    assert [e.upcoming for e in ev if e.kind == "split"] == [False]


def test_load_caches_and_refreshes():
    fetch = counting()
    first = fund.load("ACME", fetch)
    again = fund.load("ACME", fetch)
    assert len(fetch.calls) == 1 and again.fundamentals.pe == 12.5 and len(again.events) == len(first.events)
    fund.load("ACME", fetch, refresh=True)
    assert len(fetch.calls) == 2
    fund.load("ACME", fetch, max_age=-1)
    assert len(fetch.calls) == 3


def test_load_failure_is_graceful_and_serves_stale_cache():
    def broken(symbol):
        raise ConnectionError("offline")

    snap = fund.load("ACME", broken)
    assert snap.error == "offline" and not snap.fundamentals.has_data() and snap.events == []
    fund.load("ACME", counting())
    stale = fund.load("ACME", broken, max_age=0)
    assert stale.fundamentals.pe == 12.5 and not stale.error


def test_empty_answer_is_an_error_not_cached():
    assert fund.load("ACME", lambda s: {"info": {}}).error
    assert fund.load("ACME", counting()).fundamentals.has_data()


def test_crypto_and_pairs_never_fetch():
    fetch = counting()
    for s in ("BTC/USDT", "KO:PEP", "^GSPC"):
        assert fund.load(s, fetch).error
    assert not fetch.calls


def test_next_earnings_and_screen_values():
    # "today" is passed in, not read from the clock: midnight must not shift the result (#267)
    snap = fund.load("ACME", counting())
    assert snap.next_earnings(TODAY) == TODAY + timedelta(days=20)
    assert snap.next_event("dividend", TODAY).day == TODAY + timedelta(days=5)
    row = fund.screen_values(snap, TODAY)
    assert row["days_to_earnings"] == 20.0 and row["pe"] == 12.5
    empty = fund.screen_values(fund.Snapshot("X"), TODAY)
    assert all(np.isnan(v) for v in empty.values())


def test_screen_values_do_not_depend_on_the_wall_clock(monkeypatch):
    """Midnight passes after import (#267): the pinned day gives 20, the clock's day 19."""
    snap = fund.load("ACME", counting())

    class Tomorrow(date):
        @classmethod
        def today(cls):
            return TODAY + timedelta(days=1)

    monkeypatch.setattr(fund, "date", Tomorrow)
    assert fund.screen_values(snap, TODAY)["days_to_earnings"] == 20.0
    assert fund.screen_values(snap)["days_to_earnings"] == 19.0


def test_format_value():
    assert fund.format_value("pe", 12.46) == "12.5"
    assert fund.format_value("profit_margin", 0.123) == "12.3%"
    assert fund.format_value("market_cap", 5e10) == "50.0B"
    assert fund.format_value("pe", None) == "–" and fund.format_value("pe", float("nan")) == "–"


# -- the earnings rule ----------------------------------------------------------------------------------

def days(n, start="2024-01-01"):
    return pd.date_range(start, periods=n, freq="D", tz="UTC")


def test_blackout_mask_covers_the_days_before_and_including_earnings():
    idx = days(20)
    mask = fund.blackout_mask(idx, [date(2024, 1, 10)], 3)
    assert list(idx[mask.to_numpy()].day) == [7, 8, 9, 10]
    assert not fund.blackout_mask(idx, [date(2024, 1, 10)], 0).any()
    assert not fund.blackout_mask(idx, [], 3).any()


def test_apply_blackout_blocks_entries_but_keeps_open_positions():
    idx = days(8)
    pos = pd.Series([0, 1, 1, 1, 0, 1, 1, 1], index=idx, dtype=float)
    block = pd.Series([False, True, False, True, True, True, False, False], index=idx)
    out = fund.apply_blackout(pos, block)
    # day 1: entry blocked; day 2: entry allowed; day 3: already long, kept; day 5: entry blocked; day 6: free
    assert out.tolist() == [0, 0, 1, 1, 0, 0, 1, 1]
    short = pd.Series([0, -1, -1], index=days(3), dtype=float)
    assert fund.apply_blackout(short, pd.Series([False, True, True], index=short.index)).tolist() == [0, 0, 0]
    flip = pd.Series([1, -1], index=days(2), dtype=float)  # a long turned into a short is a new entry
    assert fund.apply_blackout(flip, pd.Series([False, True], index=flip.index)).tolist() == [1, 0]


class AlwaysLong:
    name, values = "always_long", {}

    def run_fills(self, df):
        return pd.Series(1.0, index=df.index), None


def test_backtest_with_blackout_skips_the_entry():
    from tradebot.backtest import backtest

    n = 60
    idx = days(n)
    close = 100 + np.arange(n, dtype=float)
    df = pd.DataFrame({"open": close, "high": close + 1, "low": close - 1, "close": close, "volume": 1.0}, index=idx)
    algo = AlwaysLong()
    plain = backtest(df, algo)
    mask = fund.blackout_mask(idx, [idx[1].date()], 5)
    blocked = backtest(df, algo, blackout=mask)
    assert plain.positions.iloc[:2].sum() == 2 and blocked.positions.iloc[:2].sum() == 0  # no entry up to the earnings day
    assert blocked.positions.iloc[2] == 1  # the first candle after it enters
    assert blocked.positions.iloc[-1] == plain.positions.iloc[-1]


def test_blackout_days_setting(tmp_path):
    assert fund.blackout_days() == 0
    (tmp_path / "config.toml").write_text("[events]\nearnings_blackout_days = 4\n")
    assert fund.blackout_days() == 4
    (tmp_path / "config.toml").write_text('[events]\nearnings_blackout_days = "x"\n')
    assert fund.blackout_days() == 0


def test_earnings_blackout_off_or_unknown_dates():
    df = pd.DataFrame({"close": [1.0, 2.0]}, index=days(2))
    assert fund.earnings_blackout(df, "ACME", 0, counting()) is None
    assert fund.earnings_blackout(df, "BTC/USDT", 3, counting()) is None
    assert fund.earnings_blackout(df, "ACME", 3, counting({"info": INFO})) is None
    assert fund.earnings_blackout(df, "OTHER", 3, counting()) is not None


# -- screener -------------------------------------------------------------------------------------------

def frame(n=300):
    idx = pd.date_range("2023-01-01", periods=n, freq="D", tz="UTC")
    close = 50 + np.arange(n, dtype=float) * 0.1
    return pd.DataFrame({"open": close, "high": close + 1, "low": close - 1, "close": close, "volume": 1000.0}, index=idx)


def test_screener_filters_on_fundamentals_without_the_network():
    cheap = {**RAW, "info": {**INFO, "trailingPE": 9.0}}
    snaps = {"CHEAP": fund.load("CHEAP", counting(cheap)), "DEAR": fund.load("DEAR", counting()),
             "BTC/USDT": fund.load("BTC/USDT", counting())}
    data = {s: frame() for s in snaps}
    table = run_screen(list(data), data.__getitem__, ["pe < 10", "days_to_earnings < 30"], market_cap=lambda s: None,
                       fundamentals=snaps.__getitem__)
    assert list(table.symbol) == ["CHEAP"]
    assert {"pe", "dividend_yield", "days_to_earnings"} <= set(table.columns)
    assert table.market_cap.iloc[0] == 5e10  # filled from the fundamentals when the market-cap source has none


def test_screener_columns_only_when_wanted():
    data = {"A": frame()}
    fund.load("A", counting())
    plain = run_screen(["A"], data.__getitem__, ["close > 0"], market_cap=lambda s: None)  # no filter on one: not asked
    assert "pe" not in plain.columns
    auto = run_screen(["A"], data.__getitem__, ["pe < 20"], market_cap=lambda s: None)  # served from the cache
    assert len(auto) == 1 and "pe" in auto.columns
    none = run_screen(["A"], data.__getitem__, ["close > 0"], market_cap=lambda s: None, fundamentals=False)
    assert "pe" not in none.columns


def test_screener_without_provider_data_has_nan(monkeypatch):
    monkeypatch.setattr(fund, "fetch_raw", lambda s: (_ for _ in ()).throw(ConnectionError("down")))
    monkeypatch.setattr(fund, "load", lambda s, fetch=fund.fetch_raw, **k: fund.Snapshot(s, error="down"))
    data = {"A": frame()}
    t = run_screen(["A"], data.__getitem__, market_cap=lambda s: None, fundamentals=True)
    assert np.isnan(t.pe.iloc[0])
    assert run_screen(["A"], data.__getitem__, ["pe < 20"], market_cap=lambda s: None, fundamentals=True).empty


def test_cache_file_is_json_in_the_cache_folder(tmp_path):
    fund.load("ACME", counting())
    files = list((tmp_path / "cache" / "fundamentals").glob("*.json"))
    assert [f.name for f in files] == ["ACME.json"]
    assert time.time() - fund._read("ACME").fetched < 60


def test_cli_fundamentals_command(monkeypatch):
    from typer.testing import CliRunner

    from tradebot.cli.main import app

    monkeypatch.setattr(fund, "fetch_raw", counting())
    out = CliRunner().invoke(app, ["fundamentals", "ACME", "BTC/USDT"]).output
    assert "12.5" in out and "Split 4:1" in out and "no fundamentals for crypto" in out


def test_cached_dividends_come_from_the_snapshot_without_asking_yahoo(monkeypatch):
    """The portfolio's dividend figures are the fundamentals cache's: no extra request per stock (#324)."""
    from datetime import date, timedelta

    from tradebot.portfolio import DividendInfo, cached_dividends

    today = date.today()
    events = [fund.Event(today - timedelta(days=400), "dividend", "old", 1.0),
              fund.Event(today - timedelta(days=100), "dividend", "recent", 0.5),
              fund.Event(today - timedelta(days=10), "dividend", "recent", 0.5),
              fund.Event(today + timedelta(days=5), "earnings", "Earnings")]
    snaps = {"PAY": fund.Snapshot("PAY", fund.Fundamentals(dividend_rate=1.5), events, 1.0),
             "OLD": fund.Snapshot("OLD", fund.Fundamentals(), events, 1.0),  # no rate cached yet: trailing
             "BAD": fund.Snapshot("BAD", error="down")}
    monkeypatch.setattr(fund, "load", lambda s, **k: snaps[s])
    assert cached_dividends("PAY") == DividendInfo(1.5, 1.0)
    assert cached_dividends("OLD") == DividendInfo(1.0, 1.0)
    assert cached_dividends("BTC/USDT") == DividendInfo(0.0, 0.0)
    with pytest.raises(RuntimeError):
        cached_dividends("BAD")



# trimmed answers of 2026-12-25: dividendRate is in the listing's main unit, the trailing rate in the accounts' currency
SUBUNIT_INFO = {
    "ULVR.L": {"currency": "GBp", "financialCurrency": "EUR", "currentPrice": 5111.0, "dividendRate": 1.56,
               "trailingAnnualDividendRate": 1.886, "trailingAnnualDividendYield": 0.0003679282},
    "SHEL.L": {"currency": "GBp", "financialCurrency": "USD", "currentPrice": 3836.0, "dividendRate": 1.2,
               "trailingAnnualDividendRate": 1.544, "trailingAnnualDividendYield": 0.00040402985},
    "NPN.JO": {"currency": "ZAc", "financialCurrency": "USD", "currentPrice": 73551.0, "dividendRate": 6.48,
               "trailingAnnualDividendRate": 0.0, "trailingAnnualDividendYield": 0.0},
    "POLI.TA": {"currency": "ILA", "financialCurrency": "ILS", "currentPrice": 7580.0, "dividendRate": 2.9,
                "trailingAnnualDividendRate": 2.89, "trailingAnnualDividendYield": 0.00038528198},
}


@pytest.mark.parametrize("symbol, rate, dividend_yield", [
    ("ULVR.L", 156.0, 0.0305), ("SHEL.L", 120.0, 0.0313), ("NPN.JO", 648.0, 0.0088), ("POLI.TA", 290.0, 0.0383)])
def test_a_dividend_rate_is_in_the_subunit_the_price_is_in(symbol, rate, dividend_yield):
    f = fund.parse_info(SUBUNIT_INFO[symbol])
    assert f.dividend_rate == pytest.approx(rate)
    assert f.dividend_yield == pytest.approx(dividend_yield, abs=5e-5)


@pytest.mark.parametrize("currency", ["USD", "EUR", "GBP"])
def test_a_dividend_in_a_main_unit_is_not_scaled(currency):
    f = fund.parse_info({"currency": currency, "financialCurrency": currency, "currentPrice": 100.0, "dividendRate": 2.0})
    assert (f.dividend_rate, f.dividend_yield) == (2.0, 0.02)


def without_rate(symbol, **more):
    return fund.parse_info({**SUBUNIT_INFO[symbol], "dividendRate": None, **more})


def test_the_trailing_rate_stands_in_for_a_missing_one():
    assert without_rate("POLI.TA").dividend_yield == pytest.approx(0.03812665)  # 289 / 7580 agorot


def test_yahoos_trailing_yield_is_scaled_when_it_is_all_there_is():
    assert without_rate("POLI.TA", trailingAnnualDividendRate=None).dividend_yield == pytest.approx(0.038528198)


def test_a_trailing_rate_in_another_currency_is_not_used():
    assert without_rate("ULVR.L").dividend_yield is None, "1.886 is euros, the price is pence"


PENCE = {"info": {**SUBUNIT_INFO["ULVR.L"], "trailingPE": 13.9}}


def down(symbol):
    raise OSError("offline")


@pytest.fixture
def cached_before_the_fix():
    """ULVR.L and a dollar share as an older version cached them a moment ago."""
    import json

    for symbol, currency in (("ULVR.L", "GBp"), ("KO", "USD")):
        fund.load(symbol, counting(PENCE))
        path = fund._path(symbol)
        old = json.loads(path.read_text(encoding="utf-8"))
        del old["version"]
        old["fundamentals"] |= {"currency": currency, "dividend_rate": 1.56, "dividend_yield": 0.000305}
        path.write_text(json.dumps(old), encoding="utf-8")


def test_a_pence_dividend_cached_before_the_fix_is_fetched_again(cached_before_the_fix):
    assert fund.load("ULVR.L", counting(PENCE)).fundamentals.dividend_rate == pytest.approx(156.0)


def test_a_pence_dividend_cached_before_the_fix_is_unknown_offline(cached_before_the_fix):
    f = fund.load("ULVR.L", down).fundamentals
    assert (f.dividend_rate, f.dividend_yield) == (None, None)


def test_the_other_figures_of_an_old_pence_entry_are_kept_offline(cached_before_the_fix):
    assert fund.load("ULVR.L", down).fundamentals.pe == 13.9


def test_a_dollar_dividend_cached_before_the_fix_is_not_fetched_again(cached_before_the_fix):
    fetch = counting(PENCE)
    assert fund.load("KO", fetch).fundamentals.dividend_rate == 1.56
    assert fetch.calls == []


def test_a_pence_dividend_cached_now_is_not_fetched_again():
    fund.load("ULVR.L", counting(PENCE))
    fetch = counting(PENCE)
    assert fund.load("ULVR.L", fetch).fundamentals.dividend_rate == pytest.approx(156.0)
    assert fetch.calls == []
