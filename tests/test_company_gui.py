# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Company page (#435) and the way to it from the chart's Fundamentals panel, offline."""

import os
import sys
import time
from datetime import date, timedelta
from types import SimpleNamespace

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtCore import QEvent, QPoint, QPointF, Qt
from PyQt6.QtGui import QMouseEvent
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import QApplication

from tradebot import alerts
from tradebot import company as co
from tradebot.config import Settings
from tradebot.data import MarketDataEngine
from tradebot.gui import app as app_module
from tradebot.gui import chart
from tradebot.gui import common
from tradebot.gui import company as gui
from tradebot.gui.chart_panels import FOLLOW_SYMBOL_KEY
from tradebot.gui.info import InfoPanel
from tradebot.gui.theme import ThemeManager

from .conftest import assert_usable, make_ohlc
from .test_company import raw_coin, raw_company, raw_fund

RAW = {"EX.DE": raw_company(dividendRate=12.0), "FUND.DE": raw_fund(), "BTC/USDT": raw_coin(),
       "GOLD.DE": {"info": {"quoteType": "EQUITY", "currency": "EUR", "regularMarketPrice": 3.0}}}


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def page(app, tmp_path, monkeypatch):
    waiting = []

    def load(symbol, **_):
        return co.parse(symbol, RAW[symbol], 1.8e9) if symbol in RAW else co.Company(symbol, error="offline")

    def run(work, done, err=None):
        waiting.append(lambda: done(work())) if p.slow else done(work())

    monkeypatch.setattr(co, "load", load)
    monkeypatch.setattr(co, "fetch_older", lambda c: {})
    monkeypatch.setattr(gui, "run_async", run)
    monkeypatch.setattr(alerts, "alerts_path", lambda: tmp_path / "alerts.json")
    p = gui.CompanyPage(None, ThemeManager(user_dir=tmp_path / "themes"), None, lambda: p.charted_symbol)
    p.charted_symbol, p.slow, p.waiting = "", False, waiting
    p.resize(1200, 800)
    p.show()
    yield p
    p.close()
    p.deleteLater()


def labels(page):
    return [n.label for n in page.flow.flow.nodes]


def test_a_company_shows_its_flow_and_six_questions(page):
    page.load("EX.DE")
    assert page.name.text() == "Example AG" and "€480.00" in page.price.text() and "▲ 20.0%" in page.price.text()
    assert labels(page)[0] == "Sales" and "in 2025" in page.flow_title.text()
    assert [r.q.question for r in page.rows] == [q.question for q in co.questions(page.company)]
    assert_usable(page.chart_btn)


def test_another_year_changes_the_flow(page):
    page.load("EX.DE")
    page.year_group.button(0).click()
    assert "in 2024" in page.flow_title.text() and page.flow.flow.nodes[0].value == 80e9


def test_older_years_join_the_open_page_and_the_chosen_year_stays(page, monkeypatch):
    def more(c):
        c.years = [co.Year(date(y, 12, 31), sales=y * 1e7, profit=1e9) for y in range(2015, 2024)] + c.years
        c.older = "2024"
        return True

    monkeypatch.setattr(co, "load_more", more)
    page.slow = True
    page.load("EX.DE")
    page.waiting.pop(0)()
    page.year_group.button(0).click()
    assert "in 2024" in page.flow_title.text() and "Loading its older years" in page.source.text()
    page.waiting.pop(0)()
    assert "in 2024" in page.flow_title.text() and page.year_group.checkedButton().text() == "2024"
    assert "the SEC for the years before 2024" in page.source.text()
    page.resize(832, 616)
    QApplication.processEvents()
    assert page.years.width() <= page.scroll.viewport().width() and page.scroll.horizontalScrollBar().maximum() == 0
    for button in page.year_group.buttons():
        assert_usable(button)


def test_no_two_labels_of_the_flow_overlap_at_the_smallest_window(page):
    page.resize(832, 616)
    page.load("EX.DE")
    QApplication.processEvents()
    boxes = list(page.flow.labels.values())
    assert not [1 for i, a in enumerate(boxes) for b in boxes[i + 1:] if a.intersects(b)]
    assert all(b.bottom() <= page.flow.height() + 1 for b in boxes)


def test_a_row_opens_and_closes_by_click_and_by_key(page):
    page.load("EX.DE")
    row = page.rows[0]
    QTest.mouseClick(row, Qt.MouseButton.LeftButton)
    assert row.is_open
    QTest.keyClick(row, Qt.Key.Key_Return)
    assert not row.is_open


def test_a_row_without_details_stays_shut(page):
    page.load("BTC/USDT")
    row = next(r for r in page.rows if r.q.id == "paying")
    QTest.mouseClick(row, Qt.MouseButton.LeftButton)
    assert not row.is_open and row.focusPolicy() == Qt.FocusPolicy.NoFocus


@pytest.fixture
def networked(page, monkeypatch):
    """Bitcoin with three years of wallets and 20 weeks of transactions."""
    def more(c):
        c.network = {"wallets": [(date(2023, 12, 25) + timedelta(weeks=i), 1000.0 + i) for i in range(156)],
                     "transactions": [(date(2026, 8, 10) + timedelta(weeks=i), 5000.0) for i in range(20)]}
        return True

    monkeypatch.setattr(co, "load_more", more)
    page.load("BTC/USDT")
    row = next(r for r in page.rows if r.q.id == "used")
    row.set_open(True)
    return row


def test_an_opened_question_shows_its_history_and_the_time_can_be_chosen(networked):
    view = networked.history
    assert view.isVisible() and len(view.chart.points) == 156  # five years are chosen, there are three
    view.spans.button(0).click()
    assert len(view.chart.points) == 53 and view.chart.points[-1][1] == 1155.0
    assert "1,155" in view.chart.accessibleName()
    assert not view.spans.button(1).isEnabled()


def test_another_series_of_a_question(networked):
    view = networked.history
    view.names.button(1).click()
    assert view.chart.series.name == "Transactions" and "Transactions a day" in view.text.text()
    assert not view.spans.button(0).isEnabled() and len(view.chart.points) == 20


def test_pointing_at_the_history_tells_the_week(networked, app):
    chart = networked.history.chart
    QTest.mouseMove(chart, chart.rect().center())
    chart._at = None
    chart.mouseMoveEvent(QMouseEvent(QEvent.Type.MouseMove, QPointF(1, 50), QPointF(1, 50), Qt.MouseButton.NoButton, Qt.MouseButton.NoButton,
                                     Qt.KeyboardModifier.NoModifier))
    assert chart._at == 0
    chart.leaveEvent(QEvent(QEvent.Type.Leave))
    assert chart._at is None


def test_a_click_in_the_history_does_not_close_it(networked):
    QTest.mouseClick(networked, Qt.MouseButton.LeftButton, pos=networked.history.geometry().center())
    assert networked.is_open
    QTest.mouseClick(networked, Qt.MouseButton.LeftButton, pos=QPoint(20, 20))
    assert not networked.is_open and not networked.history.isVisible()


def test_what_takes_longer_arrives_on_the_open_page_and_keeps_what_is_open(page, monkeypatch):
    monkeypatch.setattr(co, "load_more", lambda c: c.network.update(mood=[(date(2026, 12, 14), 50.0), (date(2026, 12, 21), 13.0)]) or True)
    page.slow = True
    page.load("BTC/USDT")
    page.waiting.pop(0)()
    assert "Loading its network" in page.source.text() and "bets" not in [r.q.id for r in page.rows]
    next(r for r in page.rows if r.q.id == "size").set_open(True)
    page.waiting.pop(0)()
    assert "Loading" not in page.source.text() and "bets" in [r.q.id for r in page.rows]
    assert [r.q.id for r in page.rows if r.is_open] == ["size"]


def test_what_arrives_after_another_symbol_was_opened_is_dropped(page, monkeypatch):
    monkeypatch.setattr(co, "load_more", lambda c: True)
    page.slow = True
    page.load("BTC/USDT")
    page.waiting.pop(0)()
    page.load("EX.DE")
    page.waiting.pop()()
    rows = page.rows
    page.waiting.pop(0)()  # the coin's network
    assert page.company.symbol == "EX.DE" and page.rows is rows


def test_a_network_that_cannot_be_loaded_leaves_the_page_as_it_is(page):
    page.load("BTC/USDT")  # fetch_more is offline here
    assert page.rows and "Loading" not in page.source.text() and "Coin Metrics" not in page.source.text()


def test_a_fund_and_a_coin_have_their_own_content(page):
    page.load("FUND.DE")
    assert page.flow_title.text() == "<b>What is inside</b>" and "Technology" in labels(page) and not page.years.isVisible()
    page.load("BTC/USDT")
    assert page.name.text() == "Bitcoin" and "In circulation" in labels(page)
    assert "Is it expensive?" not in [r.q.question for r in page.rows]


def test_what_is_not_known_about_a_note_is_left_out(page):
    page.load("GOLD.DE")
    assert page.no_flow.isVisible() and not page.flow.isVisible()
    assert all(r.q.answer != "Not known" for r in page.rows) or len(page.rows) == len(co.questions(page.company))


def test_a_failure_says_why_and_hides_the_old_company(page):
    page.load("EX.DE")
    page.load("NOPE")
    assert "offline" in page.empty.text.text() and page.pages.currentWidget() is page.empty
    assert not page.name.isVisible() and page.search_btn.isVisible()


def test_an_answer_for_a_symbol_left_meanwhile_is_dropped(page):
    page.slow = True
    page.load("EX.DE")
    page.load("FUND.DE")
    for done in reversed(page.waiting):  # the older request answers last
        done()
    assert page.company.symbol == "FUND.DE"


def test_the_page_follows_the_chart(page):
    page.charted_symbol = "EX.DE"
    page.follow_chart()
    assert page.symbol == "EX.DE"
    page.charted_symbol = "FUND.DE"
    page.follow_chart()
    assert page.symbol == "FUND.DE"


@pytest.mark.parametrize("charted", ["KO:PEP", "EURUSD=X", "^GSPC", ""])
def test_a_chart_without_a_page_of_its_own_leaves_the_company_shown(page, charted):
    picked = []
    page.picked.connect(picked.append)
    page.load("EX.DE")
    page.charted_symbol = charted
    page.follow_chart()
    assert page.symbol == "EX.DE" and picked == []  # nor does it push its own to the chart


def test_what_is_picked_is_told_unless_it_has_no_page(page):
    picked = []
    page.picked.connect(picked.append)
    page.show_symbol("EX.DE")
    page.show_symbol("KO:PEP")
    assert picked == ["EX.DE"]


def test_a_symbol_on_its_way_is_not_asked_for_again(page):
    page.slow = True
    page.load("EX.DE")
    page.charted_symbol = "EX.DE"
    page.hide()
    page.show()
    page.show_symbol("EX.DE")
    assert len(page.waiting) == 1


@pytest.mark.parametrize(("text", "op"), [("500", ">="), ("450,5", "<=")])
def test_an_alert_fires_from_the_side_the_price_is_on(page, text, op):
    page.load("EX.DE")
    page.add_alert(text)
    (alert,) = alerts.load()
    assert (alert.symbols, alert.op, alert.value) == (["EX.DE"], op, float(text.replace(",", ".")))


@pytest.mark.parametrize("text", ["", "cheap", "-3", "0", "nan"])
def test_an_alert_needs_a_price(page, text):
    page.load("EX.DE")
    said = []
    page.status.connect(said.append)
    page.add_alert(text)
    assert alerts.load() == [] and "not saved" in said[0]


def test_every_theme_draws_the_page(page):
    page.load("EX.DE")
    for key in page.themes.themes:
        page.themes.apply(key)
        assert not page.grab().isNull()


def test_a_theme_change_leaves_the_rows_of_an_earlier_company_alone(page, monkeypatch):
    failed = []
    monkeypatch.setattr(sys, "excepthook", lambda *e: failed.append(e))
    page.load("EX.DE")
    page.load("FUND.DE")
    QApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)
    page.themes.apply("paper")
    assert not failed


@pytest.mark.parametrize("price", [(0.00001234, 8), (0.5, 4), (12.0, 2), (None, 2)])
def test_a_cheap_coins_price_keeps_its_figures(price):
    assert gui._digits(price[0]) == price[1]


# -- the way there ---------------------------------------------------------------------------------


def test_the_fundamentals_panel_opens_the_charted_symbol(app, tmp_path):
    panel, asked = InfoPanel(ThemeManager(user_dir=tmp_path)), []
    panel.open_company.connect(asked.append)
    panel.set_symbol("BTC/USDT")
    assert not panel.company_btn.isHidden()
    panel.company_btn.click()
    assert asked == ["BTC/USDT"]


def test_the_button_is_missing_where_there_is_no_page(app, tmp_path):
    panel = InfoPanel(ThemeManager(user_dir=tmp_path))
    assert panel.company_btn.isHidden()
    panel.set_symbol("KO:PEP")
    assert panel.company_btn.isHidden()


# -- the chart and this page show the same symbol (#449) ----------------------------------------------
@pytest.fixture
def window(app, tmp_path, monkeypatch):
    """The app's window with its chart on EX.DE. ``loads`` has the symbols the chart loaded, ``companies`` those of
    the page; candles come at once, but those of a symbol in ``slow`` only by calling ``waiting[-1]``."""
    w = SimpleNamespace(loads=[], companies=[], slow=set(), waiting=[])

    def peek(self, symbol, *_, **__):
        w.loads.append(symbol)
        return None if symbol in w.slow else make_ohlc(60)

    def company(symbol, **_):
        w.companies.append(symbol)
        return co.parse(symbol, RAW.get(symbol, RAW["EX.DE"]), time.time())

    def show(name):
        w.win.show_page(name)
        app.processEvents()

    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))
    monkeypatch.setattr(MarketDataEngine, "peek", peek)
    monkeypatch.setattr(co, "load", company)
    monkeypatch.setattr(gui.CompanyPage, "_more", lambda self, c: None)
    monkeypatch.setattr(gui, "run_async", lambda work, done, err=None: done(work()))
    monkeypatch.setattr(chart, "run_async", lambda work, done, err=None: w.waiting.append((done, err)))  # offline
    pool = SimpleNamespace(start=lambda task: None)
    monkeypatch.setattr(common, "QThreadPool", SimpleNamespace(globalInstance=lambda: pool))  # nor any other page
    settings = Settings(tmp_path / "s.json")
    settings.set("chart.sidebar.open", False)
    settings.set(chart.ChartView.SESSION_KEY, {"indicators": [], "signal": None, "line": False, "symbol": "EX.DE"})
    w.win = app_module.MainWindow(ThemeManager(user_dir=tmp_path / "themes"), "graphite", settings)
    w.win.show()
    app.processEvents()
    w.show, w.chart, w.page, w.settings = show, w.win.chart, w.win.company, settings
    assert w.loads == ["EX.DE"]
    yield w
    w.win.close()
    w.win.deleteLater()
    app.processEvents()


def test_the_chart_symbol_shows_on_the_company_page(window):
    window.show("Company")
    assert window.page.symbol == "EX.DE"
    window.show("Chart")
    window.chart.open_symbol("FUND.DE")
    window.show("Company")
    assert window.page.symbol == "FUND.DE"


def test_a_symbol_picked_on_the_company_page_loads_in_the_chart_once_that_is_shown(window):
    window.show("Company")
    window.page.show_symbol("FUND.DE")
    QApplication.processEvents()
    assert window.loads == ["EX.DE"] and window.win.stack.currentWidget() is window.page  # nothing in the background
    window.show("Chart")
    assert window.loads == ["EX.DE", "FUND.DE"] and window.chart._loaded_symbol == "FUND.DE"
    assert window.chart.symbol.text() == "FUND.DE"


def test_switching_back_and_forth_loads_nothing_again(window):
    window.show("Company")
    window.page.show_symbol("FUND.DE")
    for page in ("Chart", "Company") * 3:
        window.show(page)
    window.page.chart_btn.click()
    QApplication.processEvents()
    assert window.win.stack.currentWidget() is window.chart
    assert (window.loads, window.companies) == (["EX.DE", "FUND.DE"],) * 2


def test_going_back_to_the_symbol_the_chart_still_has_loads_nothing(window):
    window.show("Company")
    window.page.show_symbol("FUND.DE")
    window.page.show_symbol("EX.DE")
    window.show("Chart")
    assert window.loads == ["EX.DE"] and window.chart.symbol.text() == "EX.DE"


def test_a_symbol_sent_to_the_company_page_is_the_charts_too(window):
    window.win.start.open_company.emit("FUND.DE")
    assert window.win.stack.currentWidget() is window.page and window.page.symbol == "FUND.DE"
    window.show("Chart")
    assert window.chart._loaded_symbol == "FUND.DE"
    window.chart.info.open_company.emit("BTC/USDT")
    window.show("Chart")
    assert window.chart._loaded_symbol == "BTC/USDT"


def test_another_page_opening_the_chart_loads_only_its_own_symbol(window):
    window.show("Company")
    window.page.show_symbol("FUND.DE")
    window.win.screener.open_symbol.emit("GOLD.DE")
    QApplication.processEvents()
    assert window.loads == ["EX.DE", "GOLD.DE"]
    window.show("Company")
    assert window.page.symbol == "GOLD.DE"


def test_only_the_active_panel_takes_the_picked_symbol(window):
    window.settings.set(FOLLOW_SYMBOL_KEY, False)
    window.chart.set_grid(2, 1)
    first, second = window.chart.panels
    window.chart.activate(second)
    window.show("Company")
    window.page.show_symbol("FUND.DE")
    window.show("Chart")
    assert (first._loaded_symbol, second._loaded_symbol) == ("EX.DE", "FUND.DE")
    window.chart.activate(first)
    window.show("Company")
    assert window.page.symbol == "EX.DE"


def test_a_ratio_on_the_chart_stays_and_so_does_the_company(window):
    window.show("Company")
    window.show("Chart")
    window.chart.open_symbol("KO:PEP")
    window.show("Company")
    assert window.page.symbol == "EX.DE"
    window.show("Chart")
    assert window.chart._loaded_symbol == "KO:PEP" and window.loads == ["EX.DE", "KO:PEP"]


def test_a_half_typed_symbol_is_not_the_charts(window):
    window.show("Company")
    window.show("Chart")
    window.chart.symbol.setText("FUND.D")
    window.show("Company")
    assert window.page.symbol == "EX.DE" and window.companies == ["EX.DE"]


def test_candles_that_come_after_another_symbol_was_picked_are_dropped(window):
    window.slow = {"GOLD.DE"}
    window.chart.open_symbol("GOLD.DE")
    done, failed = window.waiting[-1]
    window.show("Company")
    assert window.page.symbol == "GOLD.DE"  # asked for, though not there yet
    window.page.show_symbol("FUND.DE")
    done(make_ohlc(60))
    failed("too late")
    window.show("Chart")
    assert window.chart._loaded_symbol == window.chart.charted == "FUND.DE" and window.chart.state.isHidden()


def test_an_error_on_the_chart_goes_when_its_old_symbol_is_picked(window):
    window.slow = {"NOPE"}
    window.chart.open_symbol("NOPE")
    window.waiting[-1][1]("no data")
    assert window.chart.state.isVisible()
    window.show("Company")
    window.page.show_symbol("EX.DE")
    window.show("Chart")
    assert window.chart.state.isHidden() and window.chart.charted == "EX.DE"
