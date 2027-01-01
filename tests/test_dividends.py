# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Dividends of the portfolio (#270): received, next and calendar dates.

Synthetic data, no network."""

from datetime import date, datetime, timedelta

import pandas as pd
import pytest
from typer.testing import CliRunner

from tradebot import dividends as dv
from tradebot import fundamentals as fund
from tradebot import isin as isin_mod
from tradebot.brokers.scalable_csv import is_scalable_export, parse_scalable
from tradebot.brokers.stocks import ScalableCapitalBroker
from tradebot.fundamentals import Event, Fundamentals, Snapshot

#: Scalable's export format (semicolons, comma decimals, dot thousands, newest first); made-up rows
HEADER = (
    "date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;currency"
)
EXPORT = "\ufeff" + HEADER + """
2024-12-16;02:00:00;Executed;D5;Acme Corp;Cash;Distribution;US0000000001;;;1.234,50;0,00;-185,18;EUR
2024-11-20;02:00:00;Executed;R1;Fund;Security;Reinvestment_Distribution;IE0000000002;0,5;20,00;-10,00;0,00;0,00;EUR
2024-11-20;02:00:00;Executed;D4;Fund;Cash;Distribution;IE0000000002;;;10,00;0,00;0,00;EUR
2024-09-16;02:00:00;Executed;D3;Acme Corp;Cash;Distribution;US0000000001;;;40,00;0,00;6,00;EUR
2024-09-10;02:00:00;Pending;D9;Acme Corp;Cash;Distribution;US0000000001;;;99,00;0,00;0,00;EUR
2024-06-17;02:00:00;Executed;D2;Acme Corp;Cash;Distribution;US0000000001;;;40,00;0,00;6,00;EUR
2024-06-01;09:00:00;Executed;B1;Acme Corp;Security;Buy;US0000000001;100;30,00;-3.000,00;0,99;;EUR
2023-12-15;02:00:00;Executed;D1;Acme Corp;Cash;Distribution;US0000000001;;;35,00;0,00;5,25;EUR
2023-07-31;02:00:00;Executed;DEP;Deposit;Cash;Deposit;;;;5.000,00;0,00;;EUR
"""


def test_the_export_is_read_with_german_numbers_and_its_header_recognised():
    rows = parse_scalable(EXPORT)
    assert is_scalable_export(EXPORT)
    assert not is_scalable_export("symbol,quantity\nAAPL,1\n")
    first = rows[0]
    assert (first.line, first.time, first.isin, first.amount, first.tax) == (
        2,
        datetime(2024, 12, 16, 2),
        "US0000000001",
        1234.5,
        -185.18,
    )
    assert rows[5].shares is None and rows[6].shares == 100 and rows[6].amount == -3000.0


def test_a_cell_that_is_not_a_number_names_its_line():
    bad = EXPORT.replace("40,00;0,00;6,00", "forty;0,00;6,00", 1)
    with pytest.raises(ValueError, match="Line 5: amount 'forty'"):
        parse_scalable(bad)


def test_only_executed_cash_distributions_count_as_received():
    d = dv.distributions(parse_scalable(EXPORT))
    # the pending one, the reinvestment (a buy of shares), the buy and the deposit are left out
    assert [x.day for x in d] == [
        date(2023, 12, 15),
        date(2024, 6, 17),
        date(2024, 9, 16),
        date(2024, 11, 20),
        date(2024, 12, 16),
    ]
    last = d[-1]
    # the booked amount is what was paid out; the tax was taken before it (a reinvestment buys exactly it)
    assert (last.net, last.tax, last.gross) == (1234.5, 185.18, pytest.approx(1234.5 + 185.18))


def test_received_is_summed_by_year_month_and_holding():
    d = dv.distributions(parse_scalable(EXPORT))
    years = dv.received_by(d, "year")
    assert [(r.key, r.count) for r in years] == [("2023", 1), ("2024", 4)]
    assert years[1].net == pytest.approx(40 + 40 + 10 + 1234.5)
    assert years[1].tax == pytest.approx(6 + 6 + 185.18)
    assert years[1].gross == pytest.approx(years[1].net + years[1].tax)
    assert [r.key for r in dv.received_by(d, "month")] == [
        "2023-12",
        "2024-06",
        "2024-09",
        "2024-11",
        "2024-12",
    ]
    holdings = dv.received_by(d, "holding")
    assert [r.key for r in holdings] == ["Acme Corp", "Fund"], "largest net first"
    assert holdings[0].count == 4
    with pytest.raises(ValueError):
        dv.received_by(d, "week")


TODAY = date(2025, 3, 1)


def snap(days_and_values, *, pay=None, currency="USD", symbol="ACME"):
    events = [
        Event(day, "dividend", f"Ex-dividend {v}" if v else "Ex-dividend", v)
        for day, v in days_and_values
    ]
    return Snapshot(symbol, Fundamentals(currency=currency), events, dividend_pay=pay)


QUARTERLY = [
    (date(2024, 2, 9), 0.24),
    (date(2024, 5, 10), 0.25),
    (date(2024, 8, 12), 0.25),
    (date(2024, 11, 8), 0.25),
]


def test_an_announced_ex_date_comes_with_its_payment_date_and_the_last_amount_when_it_has_none():
    s = snap(
        [*QUARTERLY, (date(2025, 2, 7), 0.25), (date(2025, 5, 9), None)], pay=date(2025, 5, 15)
    )
    n = dv.next_dividend(s, TODAY)
    assert n == dv.NextDividend(date(2025, 5, 9), date(2025, 5, 15), 0.25, False)


def test_a_payment_date_before_the_next_ex_date_is_the_last_payment_and_not_shown():
    s = snap([*QUARTERLY, (date(2025, 3, 10), 0.26)], pay=date(2025, 2, 14))
    assert dv.next_dividend(s, TODAY) == dv.NextDividend(date(2025, 3, 10), None, 0.26, False)


def test_without_an_announcement_the_next_ex_date_is_estimated_from_the_gaps():
    n = dv.next_dividend(snap(QUARTERLY), TODAY)
    # gaps 91, 94, 88 days: median 91 -> 2024-11-08 + 91 = 2025-02-07, which has passed,
    # + 91 = 2025-05-09
    assert n == dv.NextDividend(date(2025, 5, 9), None, 0.25, True)


def test_a_payer_that_stopped_or_has_paid_once_has_no_next_dividend():
    assert dv.next_dividend(snap(QUARTERLY), date(2025, 9, 1)) is None  # 297 days > 2 x 91 + 30
    assert dv.next_dividend(snap([(date(2024, 11, 8), 0.25)]), TODAY) is None
    assert dv.next_dividend(snap([]), TODAY) is None


def test_upcoming_lists_the_holdings_paying_within_the_horizon_with_the_expected_amount():
    snaps = {
        "ACME": snap(QUARTERLY),
        "SOON": snap([(date(2025, 3, 5), 1.5)], symbol="SOON", currency="EUR"),
        "NONE": snap([], symbol="NONE"),
    }
    up = dv.upcoming(
        [("ACME", 10), ("SOON", 4), ("NONE", 1), ("MISSING", 1)], snaps, TODAY, days=30
    )
    assert [(u.symbol, u.amount, u.currency) for u in up] == [("SOON", 6.0, "EUR")]
    assert [u.symbol for u in dv.upcoming([("ACME", 10), ("SOON", 4)], snaps, TODAY)] == [
        "SOON",
        "ACME",
    ]


def test_the_calendar_has_past_and_estimated_ex_dates_and_the_payment_date():
    snaps = {
        "ACME": snap(QUARTERLY),
        "PAYS": snap([(date(2025, 3, 3), 0.5)], pay=date(2025, 3, 20), symbol="PAYS"),
    }
    rows = dv.calendar_rows(snaps, date(2024, 11, 1), date(2025, 6, 1), TODAY)
    assert [(r.day, r.symbol, r.kind, r.estimated) for r in rows] == [
        (date(2024, 11, 8), "ACME", "ex", False),
        (date(2025, 3, 3), "PAYS", "ex", False),
        (date(2025, 3, 20), "PAYS", "pay", False),
        (date(2025, 5, 9), "ACME", "ex", True),
    ]
    assert rows[-1].label == "Ex-dividend 0.25 USD (estimated)"
    assert rows[2].label == "Dividend paid 0.5 USD"


def test_the_calendar_adds_earnings_when_asked_and_fills_an_announced_amount():
    s = snap([*QUARTERLY, (date(2025, 2, 7), 0.25), (date(2025, 5, 9), None)])
    s.events.append(Event(date(2025, 4, 24), "earnings", "Earnings"))
    rows = dv.calendar_rows({"ACME": s}, date(2025, 3, 1), date(2025, 6, 1), TODAY,
                            kinds=("dividends", "earnings"))
    assert [(r.day, r.kind, r.label) for r in rows] == [
        (date(2025, 4, 24), "earnings", "Earnings"),
        (date(2025, 5, 9), "ex", "Ex-dividend 0.25 USD"),  # announced without its amount
    ]
    only = dv.calendar_rows({"ACME": s}, date(2025, 3, 1), date(2025, 6, 1), TODAY,
                            kinds=("earnings",))
    assert [r.kind for r in only] == ["earnings"]


@pytest.fixture
def config(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))
    path = tmp_path / "config.toml"
    monkeypatch.setenv("TRADEBOT_CONFIG", str(path))
    return path


def test_the_payment_date_survives_the_cache(config):
    raw = {
        "info": {"longName": "Acme", "dividendRate": 1.0, "currentPrice": 50.0},
        "dividends": {date(2024, 11, 8): 0.25},
        "ex_dividend": date(2025, 5, 9),
        "dividend_date": date(2025, 5, 15),
    }
    assert fund.load("ACME", lambda s: raw).dividend_pay == date(2025, 5, 15)
    assert fund.load("ACME", lambda s: pytest.fail("served from the cache")).dividend_pay == date(
        2025, 5, 15
    )


def test_the_scalable_broker_reads_the_received_dividends_from_its_transactions_file(tmp_path):
    assert ScalableCapitalBroker().distributions() == []
    f = tmp_path / "transactions.csv"
    f.write_text(EXPORT, encoding="utf-8")
    assert len(ScalableCapitalBroker({"transactions_csv": str(f)}).distributions()) == 5
    with pytest.raises(FileNotFoundError, match="transactions_csv"):
        ScalableCapitalBroker({"transactions_csv": str(tmp_path / "gone.csv")}).distributions()


def _offline_cli(monkeypatch, snaps):
    from tradebot import data, portfolio
    from tradebot.portfolio import DividendInfo

    class Engine:
        def latest_price(self, symbol):
            return 50.0

    monkeypatch.setattr(data, "MarketDataEngine", Engine)
    monkeypatch.setattr(portfolio, "cached_dividends", lambda s: DividendInfo(1.0, 0.9))
    monkeypatch.setattr("tradebot.symbols.kept_currency", lambda sym, ask: "EUR")  # offline
    monkeypatch.setattr(portfolio, "yf_describe", lambda s: ("", ""))
    monkeypatch.setattr(
        fund, "load_many", lambda symbols, *a, **k: {s: snaps[s] for s in symbols if s in snaps}
    )


def test_the_dividends_command_shows_income_received_and_upcoming(config, tmp_path, monkeypatch):
    from tradebot.cli.main import app

    holdings, tx = tmp_path / "h.csv", tmp_path / "t.csv"
    holdings.write_text(
        "symbol,quantity,avg_cost\nACME,10,40\nBTC/USDT,0.1,90000\n", encoding="utf-8"
    )
    tx.write_text(EXPORT, encoding="utf-8")
    config.write_text(
        f'[brokers.scalable]\nholdings_csv = "{holdings.as_posix()}"\n'
        f'transactions_csv = "{tx.as_posix()}"\n',
        encoding="utf-8",
    )
    soon = date.today() + timedelta(days=10)
    _offline_cli(
        monkeypatch, {"ACME": snap([(date.today() - timedelta(days=80), 0.25), (soon, 0.3)])}
    )
    out = CliRunner().invoke(app, ["dividends", "--by", "year"], terminal_width=200)
    assert out.exit_code == 0, out.output
    assert "ACME" in out.output and "10.00" in out.output, "income per year: 10 shares x 1.0"
    assert "2024" in out.output and "1,324.50" in out.output, "the year's net received (the amount booked)"
    assert out.output.count(f"{soon:%Y-%m-%d}") == 2, "in full in the income table and upcoming"
    assert "3.00" in out.output, "expected: 10 x 0.3"
    assert CliRunner().invoke(app, ["dividends", "--by", "week"]).exit_code != 0
    out = CliRunner().invoke(app, ["dividends", "--by", "month", "--split"], terminal_width=200).output
    part = out[out.index("who paid, by month"):]
    assert "2024-11" in part and "Fund" in part and "1,234.50 EUR" in part and "100%" in part


def test_calendar_dividends_lists_the_watchlist_stocks_dates(config, monkeypatch):
    from tradebot import economic
    from tradebot.cli.main import app

    config.write_text('[watchlists]\nMain = ["ACME", "BTC/USDT"]\n', encoding="utf-8")
    monkeypatch.setattr(economic, "load", lambda *a, **k: [])
    soon = date.today() + timedelta(days=3)
    acme = snap([(soon, 0.3)], pay=soon + timedelta(days=7))
    acme.events.append(Event(soon + timedelta(days=2), "earnings", "Earnings"))
    _offline_cli(monkeypatch, {"ACME": acme})
    out = CliRunner().invoke(app, ["calendar", "--dividends"], terminal_width=200)
    assert "earnings" not in out.output
    both = CliRunner().invoke(app, ["calendar", "--dividends", "--earnings"], terminal_width=200)
    assert f"{soon + timedelta(days=2):%Y-%m-%d}" in both.output and "earnings" in both.output
    assert out.exit_code == 0, out.output
    assert f"{soon:%Y-%m-%d}" in out.output and "ex-dividend" in out.output
    assert f"{soon + timedelta(days=7):%Y-%m-%d}" in out.output and "payment" in out.output
    assert "BTC/USDT" not in out.output


def test_received_so_far_compares_the_same_days_of_last_year():
    d = dv.distributions(parse_scalable(EXPORT))
    # to 16 Sep 2024: D2 (40.00) and D3 (40.00), the amounts booked;
    # the year before to 16 Sep 2023: nothing (D1 is in December)
    assert dv.received_so_far(d, date(2024, 9, 16)) == (pytest.approx(80.0), 0.0)
    now, before = dv.received_so_far(d, date(2024, 12, 31))
    assert now == pytest.approx(40 + 40 + 10 + 1234.5) and before == pytest.approx(35)
    assert dv.received_so_far(d, date(2024, 2, 29)) == (0.0, 0.0)  # a leap day compares with 28 Feb


# -- history, growth, projection (#270) ----------------------------------------------------------

TRADES = HEADER + """
2024-09-02;09:00:00;Executed;S2;Acme Corp;Security;Sell;US0000000001;100;45,00;4.500,00;0,99;;EUR
2024-03-01;09:00:00;Executed;B2;Acme Corp;Security;Savings plan;US0000000001;50;31;-1.550;0;;EUR
2024-01-10;09:00:00;Executed;B1;Acme Corp;Security;Buy;US0000000001;50;30,00;-1.500,00;0,99;;EUR
2024-01-10;09:00:00;Executed;B3;Other Co;Security;Buy;US0000000002;10;10,00;-100,00;0,99;;EUR
"""


def test_share_changes_keep_sold_securities_and_count_shares_before_the_ex_date():
    ch = dv.share_changes(parse_scalable(TRADES))
    assert [(c.day, c.shares) for c in ch if c.isin == "US0000000001"] == [
        (date(2024, 1, 10), 50), (date(2024, 3, 1), 50), (date(2024, 9, 2), -100)]
    # bought on the ex-date: no dividend for those shares
    assert dv.shares_on(ch, "US0000000001", date(2024, 3, 1)) == 50
    assert dv.shares_on(ch, "US0000000001", date(2024, 3, 2)) == 100
    assert dv.shares_on(ch, "US0000000001", date(2024, 12, 1)) == 0, "sold out"


def test_entitlements_follow_the_shares_held_on_each_ex_date_including_sold_ones():
    ch = dv.share_changes(parse_scalable(TRADES))
    snaps = {"ACME": snap(QUARTERLY, currency="EUR")}  # 9 Feb, 10 May, 12 Aug, 8 Nov 2024
    ents = dv.entitlements(ch, {"US0000000001": "ACME"}, snaps, date(2025, 1, 1))
    assert [(e.day, e.shares, e.amount) for e in ents] == [
        (date(2024, 2, 9), 50, pytest.approx(12.0)), (date(2024, 5, 10), 100, pytest.approx(25.0)),
        (date(2024, 8, 12), 100, pytest.approx(25.0))], "none after the sale in September"
    assert dv.unresolved(ch, {"US0000000001": "ACME"}, snaps) == ["Other Co"]
    rows = dv.history(ents, dv.distributions(parse_scalable(EXPORT)))
    assert [(r.year, round(r.entitled, 2)) for r in rows] == [(2023, 0.0), (2024, 62.0)]
    assert rows[1].received_net == pytest.approx(40 + 40 + 10 + 1234.5)


def yearly(first, values, symbol="ACME"):
    events = [Event(date(first + i, 6, 1), "dividend", "", v) for i, v in enumerate(values) if v]
    return Snapshot(symbol, Fundamentals(currency="USD"), events)


def test_growth_is_the_average_yearly_rate_over_5_10_and_15_years():
    # 2009..2025: 1.00 growing 10 % a year, the current year (2026) not counted
    s = yearly(2009, [1.1 ** i for i in range(18)])
    g = dv.growth(s, date(2026, 11, 30))
    assert min(g.dps) == 2009 and max(g.dps) == 2025, "complete years only"
    for n in (5, 10, 15):
        assert g.rates[n] == pytest.approx(0.10)
    assert g.yearly[2025] == pytest.approx(0.10)
    short = dv.growth(yearly(2019, [1, 1, 1, 1, 1, 2, 2]), date(2026, 1, 1))
    assert short.rates[5] == pytest.approx(2 ** (1 / 5) - 1)
    assert short.rates[10] is None and short.rates[15] is None, "not enough history"
    cut = dv.growth(yearly(2015, [1] * 6 + [0] + [1] * 4), date(2026, 1, 1))
    assert cut.dps[2021] == 0 and cut.yearly[2022] is None


def test_the_projection_grows_each_holding_at_its_own_rate_or_the_portfolio_average():
    today = date(2026, 11, 30)
    growths = {"G10": dv.growth(yearly(2015, [1.1 ** i for i in range(11)], "G10"), today),
               "NEW": dv.growth(yearly(2023, [1, 1, 1], "NEW"), today)}
    income = {"G10": 100.0, "NEW": 50.0, "NOHIST": 10.0}
    years, assumed = dv.projection(income, growths, 5, years=3, today=today)
    assert assumed == ["NEW", "NOHIST"]
    assert [y.year for y in years] == [2027, 2028, 2029]
    assert years[0].total == pytest.approx(160.0), "next year: today's income"
    # the average over the holdings with 5 years of history is G10's 10 %
    assert years[2].by_symbol["G10"] == pytest.approx(121.0)
    assert years[2].by_symbol["NEW"] == pytest.approx(60.5)
    assert dv.average_growth(growths.values(), income, 5) == pytest.approx(0.10)
    flat, _ = dv.projection({"X": 10.0}, {}, 10, years=2, today=today)
    assert [y.total for y in flat] == [10.0, 10.0], "no history anywhere: no growth"


def test_isin_tickers_prefer_a_euro_listing_and_are_cached(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    calls = []

    def search(i):
        calls.append(i)
        if i == "BAD":
            raise OSError("offline")
        return {"IE00B3RBWM25": ["VWRL.L", "VWRL.AS", "VGWL.DE"], "US1912161007": ["KO"]}.get(i, [])

    got = isin_mod.resolve(["IE00B3RBWM25", "US1912161007", "XF000BTC0017", "BAD", "NONE"],
                           known={"US1912161007": "KO.X"}, search=search, figi=lambda i: {},
                           span=lambda s: None)
    assert got == {"IE00B3RBWM25": "VGWL.DE", "US1912161007": "KO.X", "XF000BTC0017": "BTC/EUR"}
    assert calls == ["IE00B3RBWM25", "BAD", "NONE"]
    assert isin_mod.resolve(["IE00B3RBWM25"], search=lambda i: pytest.fail("cached")) == {
        "IE00B3RBWM25": "VGWL.DE"}


def test_the_dividends_command_shows_history_growth_and_a_projection(config, tmp_path, monkeypatch):
    from tradebot.cli.main import app

    holdings, tx = tmp_path / "h.csv", tmp_path / "t.csv"
    holdings.write_text("symbol;quantity;avg_cost;isin\nACME;10;40;US0000000001\n",
                        encoding="utf-8")
    tx.write_text(TRADES, encoding="utf-8")
    config.write_text(f'[brokers.scalable]\nholdings_csv = "{holdings.as_posix()}"\n'
                      f'transactions_csv = "{tx.as_posix()}"\n', encoding="utf-8")
    monkeypatch.setattr(isin_mod, "yahoo_search", lambda i: [])  # Other Co: nothing found
    monkeypatch.setattr(isin_mod, "openfigi_listings", lambda isins: {})
    acme = yearly(2009, [1.1 ** i for i in range(18)])
    acme.events.append(Event(date(2024, 5, 10), "dividend", "", 0.25))
    _offline_cli(monkeypatch, {"ACME": acme})
    out = CliRunner().invoke(app, ["dividends", "--history", "--growth", "--project", "3",
                                   "--period", "5"], terminal_width=200)
    assert out.exit_code == 0, out.output
    assert "dividend history" in out.output and "Other Co" in out.output, "unresolved named"
    assert "▲ +10.0 %" in out.output, "ACME's growth"
    assert "projected dividends" in out.output and "+10.0 %" in out.output
    assert CliRunner().invoke(app, ["dividends", "--project", "3", "--period", "7"]).exit_code != 0


def test_isin_tickers_take_openfigis_euro_listing_over_yahoos_pence_line(tmp_path, monkeypatch):
    """#283: Yahoo's search knew only the London line (pence); OpenFIGI's Xetra line wins, and a
    euro listing Yahoo has no price for is passed over."""
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    listings = {
        "GB0000000001": [("LN", "ACME"), ("GF", "AC1"), ("GY", "AC2"), ("US", "ACMEY")],
        "GB0000000002": [("GY", "GONE")],
        "GB0000000003": [("LN", "ONLY")],
    }
    asked = []

    def figi(isins):
        asked.append(list(isins))
        return {i: listings[i] for i in isins if i in listings}

    got = isin_mod.resolve(
        ["GB0000000001", "GB0000000002", "GB0000000003"], figi=figi,
        priced=lambda s: s != "GONE.DE", span=lambda s: None,
        search=lambda i: {"GB0000000001": ["ACME.L"], "GB0000000002": ["GONE.L", "GONE.F"],
                          "GB0000000003": ["ONLY.L"]}[i])
    assert got == {"GB0000000001": "AC2.DE", "GB0000000002": "GONE.F",
                   "GB0000000003": "ONLY.L"}, "Xetra first; else the search, as before"
    assert asked == [["GB0000000001", "GB0000000002", "GB0000000003"]], "one batch for all"
    assert isin_mod.resolve(["GB0000000001"], figi=lambda i: pytest.fail("cached")) == {
        "GB0000000001": "AC2.DE"}


def test_the_listing_with_the_history_wins_over_a_thin_one_with_a_quote(tmp_path, monkeypatch):
    """#309: the Munich line has a quote but one day of chart, the Xetra line the years before it."""
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    spans = {"ETP.DE": (date(2023, 1, 2), date(2025, 6, 2)), "ETP.MU": (date(2025, 6, 2), date(2025, 6, 2)),
             "NEW.DE": (date(2025, 5, 1), date(2025, 6, 2)), "NEW.F": (date(2022, 1, 3), date(2025, 6, 2)),
             "OLD.DE": (date(2020, 1, 2), date(2024, 1, 5)), "OLD.F": (date(2020, 1, 2), date(2025, 6, 2))}
    listings = {"AA0000000001": [("GM", "ETP"), ("GY", "ETP")],
                "AA0000000002": [("GY", "NEW"), ("GF", "NEW")],
                "AA0000000003": [("GY", "OLD"), ("GF", "OLD")]}
    got = isin_mod.resolve(
        list(listings), figi=lambda isins: listings, span=spans.get, priced=lambda s: True,
        first_trade={"AA0000000001": date(2024, 3, 1), "AA0000000002": date(2024, 3, 1),
                     "AA0000000003": date(2021, 3, 1)})
    assert got["AA0000000001"] == "ETP.DE", "the quote alone does not make a listing"
    assert got["AA0000000002"] == "NEW.F", "Xetra starts after the first trade, Frankfurt covers it"
    assert got["AA0000000003"] == "OLD.F", "Xetra stopped in 2024: the current listing"
    only = {"ETP.MU": (date(2025, 6, 2), date(2025, 6, 2))}
    assert isin_mod.pick_by_history(["ETP.MU"], date(2024, 1, 1), only.get) == "ETP.MU", "better than none"
    assert isin_mod.pick_by_history(["X.DE"], date(2024, 1, 1), lambda s: None) is None


def test_openfigi_answers_and_euro_venues_parse_as_android_does():
    payload = [{"data": [{"exchCode": "LN", "ticker": "VOD"}, {"exchCode": "GY", "ticker": "VODI"},
                         {"exchCode": "GF", "ticker": "VODI"}, {"exchCode": "GY"}]},
               {"warning": "No identifier found."}]
    got = isin_mod.parse_openfigi(["GB00BH4HKS39", "XX0000000000"], payload)
    assert got == {"GB00BH4HKS39": [("LN", "VOD"), ("GY", "VODI"), ("GF", "VODI")],
                   "XX0000000000": []}
    assert isin_mod.euro_candidates(got["GB00BH4HKS39"]) == ["VODI.DE", "VODI.F"]


def test_the_journals_live_stock_fills_are_a_dated_source():
    """#277: bought and sold through the app; paper, dry runs and crypto pairs don't count."""
    def fill(day, symbol, side, amount, mode="live"):
        return {"time": f"{day}T15:00:00+00:00", "symbol": symbol, "side": side, "amount": amount,
                "mode": mode}

    fills = [fill("2024-03-01", "KO", "buy", 10), fill("2024-01-05", "KO", "buy", 5),
             fill("2024-06-01", "KO", "sell", 4), fill("2024-02-01", "PEP", "buy", 9, "paper"),
             fill("2024-02-01", "BTC/USDT", "buy", 1)]
    changes, tickers = dv.journal_changes(fills)
    assert [(c.day, c.isin, c.shares) for c in changes] == [
        (date(2024, 1, 5), "KO", 5.0), (date(2024, 3, 1), "KO", 10.0),
        (date(2024, 6, 1), "KO", -4.0)]
    assert tickers == {"KO": "KO"}, "the symbol is its own ticker: no ISIN lookup"
    assert dv.shares_on(changes, "KO", date(2024, 5, 1)) == 15.0
    assert dv.shares_on(changes, "KO", date(2024, 7, 1)) == 11.0
    imported = [f | {"broker": "scalable"} for f in fills]
    assert dv.journal_changes(imported, {"scalable"}) == ([], {}), "its export has the same trades already"
    assert len(dv.journal_changes(imported, {"traderepublic"})[0]) == 3


def test_an_accumulating_etf_is_told_from_missing_data():
    def snap(name, quote_type="ETF"):
        return Snapshot("X", Fundamentals(name=name, quote_type=quote_type))

    assert dv.is_accumulating("EXA.DE", snap("Example Global Index UCITS ETF USD Accumulating"))
    assert not dv.is_accumulating("EXD.DE", snap("Example Global Index UCITS ETF USD Distributing"))
    assert not dv.is_accumulating("EXU.DE", snap("Example Global Index UCITS ETF")), "class unknown"
    assert not dv.is_accumulating("ACC", snap("Acc Industries", "EQUITY")), "a stock is never Acc"
    assert not dv.is_accumulating("EXA.DE", None)


def test_dividends_and_the_cash_ledger_count_the_same_money_for_a_distribution():
    from tradebot.ledger import ledger_events

    rows = parse_scalable(EXPORT)
    paid = sum(d.net for d in dv.distributions(rows))
    booked = sum(e.cash for e in ledger_events(rows) if e.kind == "income")
    assert paid == pytest.approx(booked), "one source of truth: the booked amount is what was paid"


# -- a trades file as a dated source (#277) ---------------------------------------------------------

def test_a_trades_file_dates_the_shares_and_ignores_the_price_column(tmp_path):
    from tradebot.brokers.stocks import read_trades

    path = tmp_path / "trades.csv"  # semicolons and Excel's BOM, newest first, a blank row
    path.write_text("﻿date;symbol;quantity;price\n2024-06-01;ACME;-15;31.5\n;;;\n"
                    "2024-01-05;ACME;10;30\n2024-03-01;ACME;5;29\n", encoding="utf-8")
    changes = read_trades(path)
    assert [(c.day, c.isin, c.shares) for c in changes] == [
        (date(2024, 1, 5), "ACME", 10.0), (date(2024, 3, 1), "ACME", 5.0),
        (date(2024, 6, 1), "ACME", -15.0)], "oldest first, a sale negative"
    ents = dv.entitlements(changes, {"ACME": "ACME"}, {"ACME": snap(QUARTERLY)}, date(2025, 1, 1))
    assert [(e.day, e.shares) for e in ents] == [(date(2024, 2, 9), 10.0), (date(2024, 5, 10), 15.0)]


@pytest.mark.parametrize("text, message", [
    ("date,symbol,quantity\n2024-01-05,ACME,10\n10.01.2024,ACME,5\n", "line 3: date '10.01.2024'"),
    ("date,symbol,quantity\n2024-01-05,ACME,1,5\n", None),  # an extra cell is ignored
    ("date,symbol,quantity\n2024-01-05,ACME,ten\n", "line 2: quantity 'ten'"),
    ("symbol,quantity\nACME,10\n", "needs the columns date, symbol and quantity"),
])
def test_a_trades_file_names_what_is_wrong(tmp_path, text, message):
    from tradebot.brokers.stocks import read_trades

    path = tmp_path / "trades.csv"
    path.write_text(text, encoding="utf-8")
    if message is None:
        assert len(read_trades(path)) == 1
    else:
        with pytest.raises(ValueError, match=message):
            read_trades(path)


def test_a_holdings_file_broker_takes_its_dates_and_tickers_from_the_trades_file(tmp_path):
    from tradebot.brokers.stocks import TradeRepublicBroker

    holdings, trades = tmp_path / "h.csv", tmp_path / "t.csv"
    holdings.write_text("symbol,quantity,avg_cost,isin\nACME,10,30,US0000000001\n", encoding="utf-8")
    trades.write_text("date,symbol,quantity\n2024-01-05,ACME,10\n2023-01-05,OLD,3\n2023-09-01,OLD,-3\n",
                      encoding="utf-8")
    b = TradeRepublicBroker({"holdings_csv": str(holdings), "trades_csv": str(trades)})
    assert [(c.day, c.isin) for c in b.share_changes()] == [
        (date(2023, 1, 5), "OLD"), (date(2023, 9, 1), "OLD"), (date(2024, 1, 5), "ACME")]
    assert b.isin_tickers() == {"US0000000001": "ACME", "ACME": "ACME", "OLD": "OLD"}
    assert TradeRepublicBroker({"holdings_csv": str(holdings)}).share_changes() == [], "optional"
    with pytest.raises(FileNotFoundError, match="brokers.traderepublic.trades_csv"):
        TradeRepublicBroker({"trades_csv": str(tmp_path / "gone.csv")}).share_changes()


def test_scalable_adds_the_trades_file_to_its_export(tmp_path):
    tx, trades = tmp_path / "t.csv", tmp_path / "f.csv"
    tx.write_text(TRADES, encoding="utf-8")
    trades.write_text("date,symbol,quantity\n2023-12-01,KO,4\n", encoding="utf-8")
    b = ScalableCapitalBroker({"transactions_csv": str(tx), "trades_csv": str(trades)})
    changes = b.share_changes()
    assert changes[0].isin == "KO" and len(changes) == len(dv.share_changes(parse_scalable(TRADES))) + 1


def test_the_history_command_reads_a_trades_file(config, tmp_path, monkeypatch):
    from tradebot.cli.main import app

    holdings, trades = tmp_path / "h.csv", tmp_path / "t.csv"
    holdings.write_text("symbol,quantity\nACME,15\n", encoding="utf-8")
    trades.write_text("date,symbol,quantity\n2024-01-05,ACME,10\n2024-03-01,ACME,5\n", encoding="utf-8")
    config.write_text(f'[brokers.traderepublic]\nholdings_csv = "{holdings.as_posix()}"\n'
                      f'trades_csv = "{trades.as_posix()}"\n', encoding="utf-8")
    _offline_cli(monkeypatch, {"ACME": snap(QUARTERLY)})
    out = CliRunner().invoke(app, ["dividends", "--broker", "traderepublic", "--history"],
                             terminal_width=200)
    assert out.exit_code == 0, out.output
    assert "dividend history" in out.output
    assert "13.65" in out.output, "10 x 0.24 + 3 x 15 x 0.25 in 2024"


def test_dividends_are_converted_into_the_portfolio_currency_at_their_own_dates():
    # #347: paid on the pay date's rate, entitled on the ex-date's, upcoming at today's
    from tradebot.ledger import Realisation
    from tradebot.portfolio_account import realisations_in
    from tradebot.portfolio_prices import PriceRules

    rates = pd.Series([0.5, 0.8], index=pd.to_datetime(["2025-01-01", "2025-06-01"], utc=True))
    rules = PriceRules(fx=lambda unit: rates if unit == "EUR" else None, base="USD")
    paid = dv.Distribution(date(2025, 2, 1), "IE0001", "Fund", 8.0, 2.0, 0.0, "EUR")
    entitled = dv.Entitlement(date(2025, 7, 1), "IE0001", "F", "Fund", 10, 0.8, "EUR")
    soon = dv.Upcoming("F", 10, "EUR", dv.NextDividend(date(2025, 8, 1), None, 0.4, True))
    unknown = dv.Upcoming("G", 5, "EUR", dv.NextDividend(date(2025, 8, 1), None, None, True))
    yen = dv.Distribution(date(2025, 2, 1), "JP0001", "Yen Co", 100.0, 0.0, 0.0, "JPY")
    d, e, u, n, y = dv.in_currency([paid, entitled, soon, unknown, yen], rules, date(2025, 7, 2))
    assert (d.paid, d.tax, d.currency) == (16.0, 4.0, "USD"), "at February's rate"
    assert (e.amount, e.currency) == (pytest.approx(10.0), "USD"), "at July's rate"
    assert (u.amount, u.currency) == (pytest.approx(5.0), "USD")
    assert n.amount is None, "an unknown amount stays unknown"
    assert y is yen, "no rate: as booked, not guessed"
    sold = Realisation(date(2025, 2, 1), "IE0001", "Fund", 1, 40.0, 30.0)
    [sale] = realisations_in(rules, [sold])
    assert (sale.proceeds, sale.cost) == (80.0, 60.0)
    assert realisations_in(rules, None) is None


# -- single payments: by month and holding (#462) ----------------------------------------------------
def _dist(day, net, tax=0.0, isin="I1", name="Acme Corp", currency="USD"):
    return dv.Distribution(date.fromisoformat(day), isin, name, net, tax, 0.0, currency)


def _snap(rows, **kw):
    return snap([(date.fromisoformat(d), v) for d, v in rows], **kw)


def _ent(day, shares, per, isin="I1", symbol="ACME", currency="USD"):
    return dv.Entitlement(date.fromisoformat(day), isin, symbol, "Acme Corp", shares, per, currency)


def test_a_booking_gets_the_shares_of_the_ex_date_whose_amount_it_fits():
    ents = [_ent("2025-02-10", 10, 1.0), _ent("2025-05-10", 20, 1.0), _ent("2024-05-10", 20, 1.0)]
    booked = [_dist("2025-05-20", 17.0, 3.0), _dist("2025-06-01", 50.0), _dist("2025-05-20", 5.0, isin="I2", name="Fund")]
    acme, odd, fund = dv.received_payments(booked, {"I1": "ACME"}, ents)
    assert (acme.key, acme.shares, acme.per_share, acme.gross, acme.net, acme.tax) == ("ACME", 20, 1.0, 20.0, 17.0, 3.0)
    assert odd.shares is None, "no ex-date's amount is near it"
    assert fund.key == "Fund", "without a ticker the broker's name stands"


def test_what_is_still_expected_this_year_runs_on_at_the_usual_gap_and_ends_with_the_year():
    s = _snap([("2025-01-10", 0.5), ("2025-04-10", 0.5), ("2025-07-10", 0.5)])
    paid = [dv.Payment(date(2025, 7, 20), "ACME", "", 10.0, 8.0, "USD")]
    due = dv.expected_payments([("ACME", 10), ("ACME", 10)], {"ACME": s}, paid, date(2025, 8, 1))
    assert [p.day.month for p in due] == [10] and due[0].expected
    assert due[0].gross == pytest.approx(10.0) and due[0].net == pytest.approx(8.0), "both lots, taxed as the last payment"
    monthly = _snap([(f"2025-{m:02d}-05", 0.1) for m in range(1, 8)])
    assert [p.day.month for p in dv.expected_payments([("ACME", 1)], {"ACME": monthly}, (), date(2025, 7, 20))] == [8, 9, 10, 11, 12]


def test_a_dividend_past_its_ex_date_but_not_yet_paid_is_expected_on_its_payment_date():
    s = _snap([("2025-01-10", 0.5), ("2025-04-10", 0.5), ("2025-07-10", 0.5)], pay=date(2025, 8, 14))
    days = [p.day for p in dv.expected_payments([("ACME", 1)], {"ACME": s}, (), date(2025, 8, 1))]
    assert days[0] == date(2025, 8, 14) and len(days) == 2
    assert date(2025, 8, 14) not in [p.day for p in dv.expected_payments([("ACME", 1)], {"ACME": s}, (), date(2025, 8, 1), True)]


def test_payers_compare_the_running_year_with_the_same_days_and_a_past_year_with_the_whole_one():
    ps = dv.received_payments([_dist("2024-03-01", 10), _dist("2024-11-01", 10), _dist("2025-03-01", 15, 5),
                               _dist("2023-03-01", 5), _dist("2024-06-01", 99, isin="I2", name="Sold")], {"I1": "ACME"})
    ps += [dv.Payment(date(2025, 11, 1), "ACME", "", 20, 15, "USD", expected=True)]
    today = date(2025, 6, 15)
    acme, sold = dv.payers(ps, 2024, today)
    assert (acme.key, sold.key) == ("Sold", "ACME") and sold.before == 5
    (now,) = dv.payers(ps, 2025, today)
    assert (now.count, now.net, now.expected, now.before) == (1, 15, 15, 10), "November 2024 is still to come"
    assert dv.payers(ps, 2025, today, gross=True)[0].expected == 20
    assert {p.key: p.count for p in dv.payers(ps, None, today)} == {"Sold": 1, "ACME": 4}


def test_the_bars_are_the_months_of_a_year_or_every_year_without_a_hole():
    ps = dv.received_payments([_dist("2022-03-01", 10), _dist("2024-03-01", 7), _dist("2024-03-20", 3)], {"I1": "ACME"})
    months = dv.bar_parts(ps, 2024)
    assert [m for m, _ in months] == list(range(1, 13)) and months[2][1] == {"ACME": (10, 0)} and months[3][1] == {}
    assert [(y, sum(a for a, _ in b.values())) for y, b in dv.bar_parts(ps, None)] == [(2022, 10), (2023, 0), (2024, 10)]
    assert dv.bar_parts([], None) == []
