# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Portfolio page's Dividends tab (#270), offline."""

import os
from datetime import UTC, date, datetime, timedelta

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

import pyqtgraph as pg
from PyQt6.QtCore import Qt
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import QApplication

from tradebot import dividends as dv
from tradebot import fundamentals as fund
from tradebot import isin as isin_mod
from tradebot.core.models import AssetClass
from tradebot.fundamentals import Event, Fundamentals, Snapshot
from tradebot.gui.theme import ThemeManager
from tradebot.gui.views import PortfolioView
from tradebot.portfolio import DividendInfo, Holding, PortfolioSummary

from .conftest import assert_usable
from .test_dividends import EXPORT, TRADES

TODAY = date.today()
SOON = TODAY + timedelta(days=10)
PF = PortfolioSummary([
    Holding("ACME", 10, 50.0, 40.0, DividendInfo(2.0, 1.8), AssetClass.STOCK),
    Holding("BTC", 0.1, 90000.0, 80000.0, DividendInfo(), AssetClass.CRYPTO)])
SNAPS = {"ACME": Snapshot("ACME", Fundamentals(currency="USD"),
                          [Event(TODAY - timedelta(days=80), "dividend", "", 0.5),
                           Event(SOON, "dividend", "", 0.5)],
                          dividend_pay=SOON + timedelta(days=7))}


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


def make_view(tmp_path, monkeypatch, theme="graphite", transactions=True):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))
    config = tmp_path / "config.toml"
    monkeypatch.setenv("TRADEBOT_CONFIG", str(config))
    if transactions:
        tx = tmp_path / "t.csv"
        tx.write_text(EXPORT + TRADES.split("\n", 1)[1], encoding="utf-8")
        config.write_text(f'[brokers.scalable]\ntransactions_csv = "{tx.as_posix()}"\n',
                          encoding="utf-8")
    monkeypatch.setattr("tradebot.gui.views.run_async", lambda work, done, err=None: done(work()))
    monkeypatch.setattr(fund, "load_many",
                        lambda symbols, *a, **k: {s: SNAPS[s] for s in symbols if s in SNAPS})
    monkeypatch.setattr(isin_mod, "yahoo_search", lambda i: {"US0000000001": ["ACME"]}.get(i, []))
    monkeypatch.setattr(isin_mod, "openfigi_listings", lambda isins: {})
    themes = ThemeManager(user_dir=tmp_path / "themes")
    themes.apply(theme)
    v = PortfolioView(object(), themes)
    for name, cb in v.checks.items():
        cb.setChecked(name == "scalable")
    v._loaded(PF)
    return v


def test_the_portfolio_page_has_holdings_dividends_and_analytics_tabs(app, tmp_path, monkeypatch):
    v = make_view(tmp_path, monkeypatch)
    try:
        assert [v.pages.tabText(i) for i in range(v.pages.count())] == [
            "Holdings", "Dividends", "Analytics", "X-ray", "Wallets"]
        assert v.kpis["value"].value.text() == "9,500.00"
        # cost 400 + 8000, value of those 500 + 9000: a gain of 1,100.00 with an up triangle
        assert "▲ +1,100.00" in v.kpis["gain"].value.text()
        assert v.themes.current.up in v.kpis["gain"].value.text()
    finally:
        v.deleteLater()


def test_the_dividends_tab_shows_income_received_and_upcoming(app, tmp_path, monkeypatch):
    v = make_view(tmp_path, monkeypatch)
    d = v.dividends
    try:
        assert d.kpis["income"].value.text() == "20.00"  # 10 shares x 2.0
        # the portfolio's yield on cost: over the cost of every holding, crypto too (20 / 8400)
        assert d.kpis["yoc"].value.text() == "0.24%"
        assert d.received_stack.currentIndex() == 1, "the chart, not the empty state"
        assert list(d.income_model.df["holding"]) == ["ACME"], "only stocks"
        assert d.income_model.df.at[0, "next ex-date"] == f"{SOON:%Y-%m-%d}"
        assert d.income_model.df.at[0, "expected"] == "5.00 USD"
        assert [u.symbol for u in d.upcoming.items] == ["ACME"]
        assert set(d.holding_model.df["holding"]) == {"Acme Corp", "Fund"}
        labels, bars = d.chart.bars()
        assert labels[0] == "Jan" and len(bars) == 12
        d.by.button(1).click()
        labels, bars = d.chart.bars()
        assert labels == ["2023", "2024"]
        assert bars[1][1] == pytest.approx(40 + 40 + 10 + 1234.5), "2024's net: the amounts booked"
        assert "per year" in d.received_note.text()
    finally:
        v.deleteLater()


def test_without_a_transactions_file_received_explains_where_it_comes_from(app, tmp_path,
                                                                          monkeypatch):
    v = make_view(tmp_path, monkeypatch, transactions=False)
    d = v.dividends
    try:
        assert d.received_stack.currentIndex() == 0
        assert "Transactions CSV" in d.no_received.text.text()
        assert "no transactions file" in d.kpis["received"].note.text()
        assert d.kpis["income"].value.text() == "20.00", "income works without it"
    finally:
        v.deleteLater()


@pytest.mark.parametrize("theme", ["graphite", "paper"])
@pytest.mark.parametrize("size", [(1440, 900), (1024, 640)])
def test_the_dividends_tab_fits_in_both_themes(app, tmp_path, monkeypatch, theme, size):
    v = make_view(tmp_path, monkeypatch, theme)
    d = v.dividends
    try:
        v.resize(size[0] - 192, size[1])  # next to the sidebar
        v.pages.setCurrentWidget(d)
        v.show()
        app.processEvents()
        assert v.minimumSizeHint().width() <= size[0] - 192
        for k in d.kpis.values():
            for label in (k.label, k.value, k.note):
                assert label.isVisible() and label.width() >= label.sizeHint().width(), label.text()
        for i in (0, 1):
            assert_usable(d.by.button(i))
    finally:
        v.close()
        v.deleteLater()


def history_page(v):
    v.dividends.views.button(1).click()
    return v.dividends.history


def pick(combo, data):
    combo.setCurrentIndex(combo.findData(data))


def test_the_history_shows_what_each_holding_paid_in_a_year_and_in_all(app, tmp_path, monkeypatch):
    v = make_view(tmp_path, monkeypatch)
    h = history_page(v)
    try:
        assert v.dividends.stack.currentIndex() == 1 and h.currentIndex() == 1
        assert h.years.currentData() == TODAY.year, "opens on the running year"
        pick(h.years, 2024)
        df = h.model.df.set_index("holding")
        assert list(df.index) == ["ACME", "Fund"], "the largest payer first, by its ticker where it has one"
        assert df.at["ACME", "net"] == pytest.approx(40 + 40 + 1234.5) and df.at["ACME", "payments"] == 3
        assert df.at["ACME", "gross"] == pytest.approx(46 + 46 + 1234.5 + 185.18)
        assert df["share"].sum() == pytest.approx(1.0) and df.at["ACME", "year before"] == pytest.approx(35)
        assert h.total.text() == "1,324.50" and "▲" in h.headline.text()
        h.kind.button(1).click()
        assert h.total.text() == "1,521.68"
        pick(h.years, None)
        assert [y for y, _ in h.plot.parts][:2] == [2023, 2024], "a bar for every year"
        assert "year before" not in h.model.df.columns
    finally:
        v.deleteLater()


def test_a_line_marks_the_same_month_of_the_year_before(app, tmp_path, monkeypatch):
    """Ends with the line on screen: the tooltip check looks at what a test leaves there."""
    v = make_view(tmp_path, monkeypatch)
    h = history_page(v)
    try:
        pick(h.years, 2024)
        assert h.plot.before[11] == pytest.approx(35) and not any(h.plot.before[:11])
        assert "Same month of 2023: 35.00" in h.plot.tip(pg.Point(11, 1))
        assert [i.name() for i in h.plot.plotItem.listDataItems() if isinstance(i, pg.PlotDataItem)] \
            == ["Same month of 2023"]
    finally:
        v.deleteLater()


def test_a_clicked_month_and_a_chosen_holding_list_the_single_payments(app, tmp_path, monkeypatch):
    v = make_view(tmp_path, monkeypatch)
    h = history_page(v)
    try:
        pick(h.years, 2024)
        h.plot._pick(12)
        assert h.model.df["day"].tolist() == ["2024-12-16"] and "December 2024: 1,234.50" in h.title.text()
        assert not h.back.isHidden()
        h.back.click()
        assert h.plot.slot is None and h.back.isHidden()
        h.table.doubleClicked.emit(h.model.index(1, 0))
        assert h.holding.currentData() == "Fund" and h.total.text() == "10.00"
        assert h.model.df["day"].tolist() == ["2024-11-20"]
        assert "Fund paid: 10.00" in h.plot.tip(pg.Point(10, 1)), "the hover names who paid"
    finally:
        v.deleteLater()


def test_the_arrow_keys_walk_the_months(app, tmp_path, monkeypatch):
    v = make_view(tmp_path, monkeypatch)
    h = history_page(v)
    try:
        for key, slot in ((Qt.Key.Key_Right, 1), (Qt.Key.Key_Right, 2), (Qt.Key.Key_Left, 1), (Qt.Key.Key_Escape, None)):
            QTest.keyClick(h.plot, key)
            assert h.plot.slot == slot
    finally:
        v.deleteLater()


def test_entitled_counts_the_shares_held_on_each_ex_date_and_names_unknown_securities(app, tmp_path, monkeypatch):
    v = make_view(tmp_path, monkeypatch)
    h = history_page(v)
    try:
        h.kind.button(2).click()
        pick(h.years, (TODAY - timedelta(days=80)).year)
        # the trades leave 100 ACME shares (50 + 50 + 100 - 100); the ex-date 80 days ago pays 0.5
        assert h.model.df.set_index("holding").at["ACME", "entitled"] == pytest.approx(50.0)
        assert "tax" not in h.model.df.columns
        assert "Other Co" in h.note.text(), "a security without a ticker is named"
    finally:
        v.deleteLater()


def test_trades_both_in_the_export_and_in_the_journal_count_once(app, tmp_path, monkeypatch):
    from tradebot.journal import Journal

    monkeypatch.setenv("TRADEBOT_JOURNAL", str(tmp_path / "j.sqlite"))
    j = Journal()
    for broker in ("scalable", "alpaca"):  # the phone's import records the export's trades here too
        j.record("ACME", "buy", 100, 30.0, mode="live", broker=broker,
                 time=datetime.combine(TODAY - timedelta(days=400), datetime.min.time(), UTC))
    j.close()
    v = make_view(tmp_path, monkeypatch)
    h = history_page(v)
    try:
        h.kind.button(2).click()
        pick(h.years, (TODAY - timedelta(days=80)).year)
        assert h.model.df.set_index("holding").at["ACME", "entitled"] == pytest.approx(100.0), "100 of each broker"
    finally:
        v.deleteLater()


def test_a_payment_without_a_rate_is_named_and_not_added_in(app):
    from tradebot.gui.dividend_history import HistoryPage

    h = HistoryPage(ThemeManager())
    ps = [dv.Payment(date(2024, 5, 1), "A", "", 10, 8, "EUR"), dv.Payment(date(2024, 5, 2), "B", "", 900, 900, "XYZ")]
    h.set_data(ps, [], [], date(2024, 6, 1), "EUR")
    assert h.total.text() == "8.00" and "B (XYZ)" in h.note.text()
    assert not h.kind.button(2).isEnabled(), "nothing entitled is known"
    h.deleteLater()


def test_growth_and_projection(app, tmp_path, monkeypatch):
    v = make_view(tmp_path, monkeypatch)
    g = v.dividends.growth
    try:
        v.dividends.views.button(2).click()
        assert list(g.model.df["symbol"]) == ["ACME", "Portfolio"]
        assert "since" in g.model.df.columns and "10 years" in g.model.df.columns
        assert "Load the portfolio" not in g.summary.text()
        assert "not a forecast" in g.summary.text()
        g.years.setValue(3)
        g.period.button(0).click()
        assert str(TODAY.year + 3) in g.summary.text()
    finally:
        v.deleteLater()


def test_without_transactions_history_explains_where_the_dates_come_from(app, tmp_path,
                                                                        monkeypatch):
    v = make_view(tmp_path, monkeypatch, transactions=False)
    try:
        assert v.dividends.history.currentIndex() == 0
        text = v.dividends.history.empty.text
        assert "Transactions CSV" in text.text() and "Trades CSV" in text.text()
        v.resize(1024, 640)
        v.show()
        v.pages.setCurrentWidget(v.dividends)
        v.dividends.views.button(1).click()
        QApplication.processEvents()
        assert text.height() >= text.heightForWidth(text.width()), "the whole sentence shows, none cut off"
    finally:
        v.deleteLater()


@pytest.mark.parametrize("theme", ["graphite", "paper"])
@pytest.mark.parametrize("size", [(1440, 900), (1024, 640)])
def test_the_history_and_growth_pages_fit(app, tmp_path, monkeypatch, theme, size):
    v = make_view(tmp_path, monkeypatch, theme)
    d = v.dividends
    try:
        v.resize(size[0] - 192, size[1])
        v.pages.setCurrentWidget(d)
        v.show()
        for i in (1, 2):
            d.views.button(i).click()
            app.processEvents()
            assert v.minimumSizeHint().width() <= size[0] - 192
            for b in d.views.buttons() + d.growth.period.buttons() + d.history.kind.buttons():
                if b.isVisible():
                    assert_usable(b)
    finally:
        v.close()
        v.deleteLater()


def test_total_return_since_purchase_adds_open_sold_and_dividends(app, tmp_path, monkeypatch):
    from tradebot.brokers.scalable_csv import parse_scalable
    from tradebot.dividends import distributions
    from tradebot.ledger import Ledger

    v = make_view(tmp_path, monkeypatch)
    try:
        rows = parse_scalable(EXPORT + TRADES.split("\n", 1)[1])
        realised = Ledger(rows).realised
        dividends = sum(d.net for d in distributions(rows))
        # open: ACME 10 x (50 - 40) and BTC 0.1 x (90,000 - 80,000)
        total = 100.0 + 1000.0 + realised + dividends
        kpi = v.kpis["total"]
        assert f"{total:+,.2f}" in kpi.value.text()
        assert ("▲" if total > 0 else "▼") in kpi.value.text()
        assert f"{1100:+,.0f} open" in kpi.note.text()
        assert f"{realised:+,.0f} sold" in kpi.note.text()
    finally:
        v.deleteLater()


def test_total_return_needs_the_transactions(app, tmp_path, monkeypatch):
    v = make_view(tmp_path, monkeypatch, transactions=False)
    try:
        assert "needs the transactions CSV" in v.kpis["total"].note.text()
    finally:
        v.deleteLater()


@pytest.mark.parametrize("theme", ["graphite", "paper"])
@pytest.mark.parametrize("size", [(1440, 900), (1024, 640)])
def test_the_holdings_kpis_fit(app, tmp_path, monkeypatch, theme, size):
    v = make_view(tmp_path, monkeypatch, theme)
    try:
        v.resize(size[0] - 192, size[1])
        v.show()
        app.processEvents()
        for k in v.kpis.values():
            for label in (k.label, k.value, k.note):
                if label is not None:
                    assert label.width() >= label.sizeHint().width(), label.text()
    finally:
        v.close()
        v.deleteLater()


def test_an_accumulating_holding_says_so_instead_of_showing_dashes():
    from tradebot.gui.dividends import DASH, income_row

    h = Holding("EXA.DE", 5, 100.0, 90.0, DividendInfo(), AssetClass.STOCK, "etf")
    row = income_row(h, None, accumulating=True)
    assert (row["next ex-date"], row["expected"]) == ("accumulating", "no payouts")
    plain = income_row(h, None)
    assert (plain["next ex-date"], plain["expected"]) == (DASH, DASH), "a payer without a date stays a dash"


def test_a_trades_file_dates_the_history_of_a_broker_without_an_export(app, tmp_path, monkeypatch):
    """#277: Trade Republic's trades file counts like Scalable's export."""
    holdings, trades = tmp_path / "h.csv", tmp_path / "f.csv"
    holdings.write_text("symbol,quantity\nACME,10\n", encoding="utf-8")
    trades.write_text(f"date,symbol,quantity\n{TODAY - timedelta(days=400)},ACME,10\n", encoding="utf-8")
    v = make_view(tmp_path, monkeypatch, transactions=False)
    try:
        (tmp_path / "config.toml").write_text(
            f'[brokers.traderepublic]\nholdings_csv = "{holdings.as_posix()}"\n'
            f'trades_csv = "{trades.as_posix()}"\n', encoding="utf-8")
        v._load_dividends(PF, ["traderepublic"])
        h = v.dividends.history
        assert h.currentIndex() == 1, "dated: the history shows"
        assert h.kind.checkedId() == 2 and not h.kind.button(0).isEnabled(), "no bookings: by the shares held"
        pick(h.years, (TODAY - timedelta(days=80)).year)
        assert h.model.df.set_index("holding").at["ACME", "entitled"] == pytest.approx(5.0)
    finally:
        v.deleteLater()


class _UsdEngine:
    """Two dollars per euro on every day (#347); no other rate."""

    def get_ohlc(self, symbol, timeframe):
        import pandas as pd

        if symbol != "USDEUR=X":
            raise LookupError(symbol)
        days = pd.date_range("2020-01-01", periods=2600, freq="D", tz="UTC")
        return pd.DataFrame({"close": [0.5] * len(days)}, index=days)


def test_in_a_dollar_portfolio_the_booked_euro_dividends_are_shown_in_dollars(
        app, tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))
    config = tmp_path / "config.toml"
    tx = tmp_path / "t.csv"
    tx.write_text(EXPORT + TRADES.split("\n", 1)[1], encoding="utf-8")
    config.write_text(f'[portfolio]\ncurrency = "USD"\n\n[brokers.scalable]\n'
                      f'transactions_csv = "{tx.as_posix()}"\n', encoding="utf-8")
    monkeypatch.setenv("TRADEBOT_CONFIG", str(config))
    monkeypatch.setattr("tradebot.gui.views.run_async", lambda work, done, err=None: done(work()))
    monkeypatch.setattr(fund, "load_many",
                        lambda symbols, *a, **k: {s: SNAPS[s] for s in symbols if s in SNAPS})
    monkeypatch.setattr(isin_mod, "yahoo_search", lambda i: {"US0000000001": ["ACME"]}.get(i, []))
    monkeypatch.setattr(isin_mod, "openfigi_listings", lambda isins: {})
    themes = ThemeManager(user_dir=tmp_path / "themes")
    v = PortfolioView(_UsdEngine(), themes)
    for name, cb in v.checks.items():
        cb.setChecked(name == "scalable")
    pf = PortfolioSummary(PF.holdings, currency="USD")
    try:
        v._loaded(pf)
        d = v.dividends
        assert d.kpis["income"].label.text() == "Income per year (USD)"
        d.by.button(1).click()
        _, bars = d.chart.bars()
        assert bars[1][1] == pytest.approx(2 * (40 + 40 + 10 + 1234.5)), "2024's net, in dollars"
        assert "(USD)" in v.kpis["value"].label.text()
    finally:
        v.deleteLater()


def test_a_new_page_shows_the_last_loaded_portfolio_before_it_loads(app, tmp_path, monkeypatch):
    """The Holdings tab is filled from the kept portfolio as soon as the window runs, and opening
    the page loads the brokers again behind it, once."""
    first = make_view(tmp_path, monkeypatch)
    first.deleteLater()
    themes = ThemeManager(user_dir=tmp_path / "themes")
    v = PortfolioView(object(), themes)
    try:
        for cb in v.checks.values():
            cb.setChecked(False)
        loads, statuses = [], []
        monkeypatch.setattr(v, "load", lambda: loads.append(1) or PortfolioView.load(v))
        monkeypatch.setattr(PortfolioView, "_loaded", lambda self, pf: None)  # the refresh's result
        v.status.connect(statuses.append)
        symbols = []
        v.loaded.connect(symbols.append)
        assert v.kpis["value"].value.text() == "–"
        app.processEvents()  # the restore runs once the event loop does
        assert v.kpis["value"].value.text() == "9,500.00"
        assert v.model.rowCount() == 2
        assert symbols == [["ACME", "BTC/USDT"]]
        assert [n for n, cb in v.checks.items() if cb.isChecked()] == ["scalable"]
        assert "open" in v.kpis["total"].note.text()  # the kept total return
        assert loads == []  # nothing loads before the page is opened
        v.show()
        app.processEvents()
        v.hide()
        v.show()
        app.processEvents()
        assert loads == [1]
        assert any(s.startswith("portfolio from ") and "loading portfolio from scalable" in s
                   for s in statuses)
    finally:
        v.deleteLater()


def test_a_page_already_loaded_keeps_its_own_portfolio(app, tmp_path, monkeypatch):
    v = make_view(tmp_path, monkeypatch)
    try:
        pf = v._pf
        app.processEvents()  # the restore finds a portfolio and leaves it
        assert v._pf is pf and v._kept is None
    finally:
        v.deleteLater()


def test_prewarming_the_hidden_page_draws_it_without_loading(app, tmp_path, monkeypatch):
    from PyQt6.QtCore import QSize

    first = make_view(tmp_path, monkeypatch)
    first.deleteLater()
    v = PortfolioView(object(), ThemeManager(user_dir=tmp_path / "themes"))
    try:
        loads = []
        monkeypatch.setattr(v, "load", lambda: loads.append(1))
        app.processEvents()  # the kept portfolio is restored: a show would load it again
        assert v._kept is not None
        v.prewarm(QSize(1024, 640))
        app.processEvents()
        assert v.size() == QSize(1024, 640) and not v.isVisible()
        assert loads == []
    finally:
        v.deleteLater()


def _page(tmp_path, monkeypatch, config_text):
    """A page nothing was kept for, with ``config_text`` as the config, and the loads it starts."""
    config = tmp_path / "config.toml"
    config.write_text(config_text, encoding="utf-8")
    monkeypatch.setenv("TRADEBOT_CONFIG", str(config))
    monkeypatch.setattr("tradebot.gui.views.run_async", lambda work, done, err=None: None)
    v = PortfolioView(object(), ThemeManager(user_dir=tmp_path / "themes"))
    loads = []
    monkeypatch.setattr(v, "load", lambda: loads.append([n for n, cb in v.checks.items() if cb.isChecked()]))
    return v, loads


def test_the_first_start_loads_the_brokers_that_are_set_up_without_a_click(app, tmp_path, monkeypatch):
    v, loads = _page(tmp_path, monkeypatch, '[brokers.kraken_or_other]\nx = "y"\n[brokers.scalable]\ntransactions_csv = "a.csv"\n')
    try:
        app.processEvents()
        assert loads == []  # not before the page is opened
        for _ in range(2):  # opening it again does not load it again
            v.show()
            app.processEvents()
            v.hide()
        assert loads == [["scalable"]]
    finally:
        v.deleteLater()


def test_a_page_without_a_broker_waits_and_says_what_to_do(app, tmp_path, monkeypatch):
    v, loads = _page(tmp_path, monkeypatch, "[brokers.scalable]\n")
    try:
        v.show()
        app.processEvents()
        assert loads == []
    finally:
        v.deleteLater()


def test_a_failed_load_is_tried_again_when_the_page_is_next_opened(app, tmp_path, monkeypatch):
    v, loads = _page(tmp_path, monkeypatch, '[brokers.scalable]\ntransactions_csv = "a.csv"\n')
    monkeypatch.setattr("tradebot.gui.views.run_async", lambda work, done, err=None: err("offline"))
    try:
        PortfolioView.load(v)
        v.show()
        app.processEvents()
        assert loads == [["scalable"]]
    finally:
        v.deleteLater()


def test_the_analytics_tab_fills_itself_once_for_each_load(app, tmp_path, monkeypatch):
    v = make_view(tmp_path, monkeypatch)
    try:
        monkeypatch.setattr("tradebot.gui.views.run_async", lambda work, done, err=None: runs.append(1))
        runs = []
        for page in (v.analytics_page, v.dividends, v.analytics_page):
            v.pages.setCurrentWidget(page)
        assert runs == [1]
    finally:
        v.deleteLater()
