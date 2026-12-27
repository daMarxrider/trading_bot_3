# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Start page (#440) and the choice of the page tradebot opens with, offline."""

import os
import time
from datetime import date, datetime, timedelta, timezone
from types import SimpleNamespace

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

import pandas as pd
from PyQt6.QtCore import QRectF, Qt
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import QApplication

from tradebot import economic, fundamentals, heatmap as hm, markets as mk, news, portfolio_snapshot
from tradebot.config import Settings
from tradebot.gui import app as gui
from tradebot.gui import start as g
from tradebot.gui.theme import ThemeManager
from tradebot.portfolio import AssetClass, DividendInfo, Holding, PortfolioSummary

from .conftest import assert_usable

NOW = datetime(2026, 12, 21, 12, 0, tzinfo=timezone.utc)


def quote(symbol, name="", change=0.01, price=100.0, **kw):
    return mk.Quote(symbol, name or symbol, price, change, date(2026, 12, 21), points=(1.0, 3.0, 2.0), **kw)


def overview(**kw):
    names = {p.symbol: p.name for p in mk.PLACES} | mk.OTHERS
    movers = {"stocks": [quote("UP", "Up Corp", 0.09), quote("DOWN", "Down Corp", -0.08)], "coins": [quote("AAA/USDT", "AAA")]}
    return mk.Overview({s: quote(s, n) for s, n in names.items()}, movers, time.time(), **kw)


def holding(symbol, value, kind="stock"):
    return Holding(symbol, 1.0, value, None, DividendInfo(0.0, 0.0), AssetClass(kind))


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def world(tmp_path, monkeypatch):
    """What the sources say; a test changes it before it makes the page."""
    w = SimpleNamespace(overview=overview(), events=[], news=[], kept=None, watched=[], quotes={}, results={}, calls=0)

    def load(get=None):
        w.calls += 1
        return w.overview

    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path))
    sectors = [hm.Sector(k, label, 100.0 / (i + 1), 0.01) for i, (k, label) in enumerate(hm.SECTORS.items())]
    monkeypatch.setattr(hm, "sectors", lambda: sectors)
    monkeypatch.setattr(hm, "kept_sectors", lambda: [])
    monkeypatch.setattr(mk, "load", load)
    monkeypatch.setattr(mk, "fetch_quotes", lambda names, *_: {s: w.quotes[s] for s in names if s in w.quotes})
    monkeypatch.setattr(economic, "load", lambda *a, **k: w.events)
    monkeypatch.setattr(fundamentals, "load_many", lambda symbols: w.results)
    monkeypatch.setattr(news, "fetch_news_report", lambda *a, **k: (w.news, {}))
    monkeypatch.setattr(portfolio_snapshot, "load", lambda: w.kept)
    monkeypatch.setattr(g, "run_async", lambda work, done, err=None: done(work()))
    made = []

    def page(width=1240, height=860, engine=None):
        p = g.StartPage(engine, ThemeManager(user_dir=tmp_path / "themes"), lambda: w.watched, lambda: NOW)
        made.append(p)
        p.resize(width, height)
        p.show()
        QApplication.processEvents()
        return p

    w.page = page
    yield w
    for p in made:
        p.close()
        p.deleteLater()


def heard(signal):
    out = []
    signal.connect(out.append)
    return out


def test_every_market_is_on_the_map_and_opens_its_chart(app, world):
    p = world.page()
    opened = heard(p.open_symbol)
    assert set(p.world.tags) == {place.symbol for place in mk.PLACES}
    assert p.title.text() == "Stock prices rose everywhere"
    p.world.tags["^N225"].click()
    p.tiles["BTC-USD"].click()  # the coin's chart is the exchange's
    assert opened == ["^N225", "BTC/USDT"]


@pytest.mark.parametrize("width", [832, 1000, 1240, 2300])
def test_labels_stay_apart_and_on_the_map(app, world, width):
    p = world.page(width)
    boxes = [t.geometry() for t in p.world.tags.values()]
    assert all(p.world.rect().contains(b) for b in boxes)
    assert not any(a.intersects(b) for i, a in enumerate(boxes) for b in boxes[i + 1:])


def test_boxes_in_one_place_are_pushed_apart():
    out = g.spread([QRectF(50, 50, 40, 20)] * 4, 300, 200)
    assert not any(a.intersects(b) for i, a in enumerate(out) for b in out[i + 1:])
    assert g.spread([QRectF(0, 0, 40, 20), QRectF(100, 0, 40, 20)], 300, 200) == [QRectF(0, 0, 40, 20), QRectF(100, 0, 40, 20)]


def test_a_label_says_whether_its_exchange_is_open(app, world):
    world.overview.quotes["^GSPC"] = quote("^GSPC", "S&P 500", opens=0.0, closes=4e9)
    p = world.page()
    assert "open until" in p.world.tags["^GSPC"].accessibleName()
    assert "Tokyo is closed" in p.world.tags["^N225"].accessibleName()


def luminance(colour) -> float:
    parts = [c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4 for c in colour.getRgbF()[:3]]
    return 0.2126 * parts[0] + 0.7152 * parts[1] + 0.0722 * parts[2]


@pytest.mark.parametrize("theme", sorted(ThemeManager().themes))
def test_a_label_is_readable_in_every_theme(app, world, theme):
    p = world.page()
    p.themes.apply(theme)
    tag = p.world.tags["^GSPC"]
    ground, ink = luminance(tag.fill()), luminance(g.qcolor(p.themes.current.text))
    assert (max(ground, ink) + 0.05) / (min(ground, ink) + 0.05) >= 4.5 and tag.fill().alpha() == 255


def test_a_sector_of_the_world_opens_the_heat_map_page(app, world):
    p = world.page()
    opened = heard(p.open_sector)
    assert set(p.sectors.tiles) == set(hm.SECTORS)
    p.sectors.tiles["technology"].click()
    p.sector_box.link.click()
    assert opened == ["technology", ""]


def test_movers_open_the_company_page(app, world):
    p = world.page()
    opened = heard(p.open_company)
    row = p.moved.widgets()[0]
    row.setFocus()
    QTest.keyClick(row, Qt.Key.Key_Return)  # the keyboard works too
    assert opened == ["UP"]


def test_the_sectors_cover_their_field_without_overlapping(app, world):
    p = world.page()
    boxes = [t.geometry() for t in p.sectors.tiles.values()]
    assert all(p.sectors.rect().contains(b) and b.width() > 30 for b in boxes)
    assert not any(a.intersects(b) for i, a in enumerate(boxes) for b in boxes[i + 1:])
    size = {s: t.width() * t.height() for s, t in p.sectors.tiles.items()}
    assert size["technology"] == max(size.values())


def test_what_moved_most_can_be_switched_and_an_empty_kind_cannot(app, world):
    p = world.page()
    assert [w.quote.name for w in p.moved.widgets()] == ["Up Corp", "Down Corp"]
    assert not p.kind_group.button(1).isEnabled()  # no ETFs in the answer
    p.kind_group.button(2).click()
    assert [w.quote.name for w in p.moved.widgets()] == ["AAA"]


def test_the_portfolio_shows_its_value_and_its_day(app, world):
    world.kept = SimpleNamespace(pf=PortfolioSummary([holding("A", 110.0), holding("A", 110.0)], cash=100.0), saved=datetime(2026, 12, 21))
    world.quotes = {"A": quote("A", change=0.10)}
    p = world.page()
    # 220 was 200, with 100 in cash: 20 won on 300
    assert "€320" in p.value.text() and "▲ +6.67%" in p.value.text()
    opened = heard(p.open_page)
    p.portfolio.link.click()
    assert opened == ["Portfolio"]


def test_without_prices_the_portfolio_has_no_change(app, world):
    world.kept = SimpleNamespace(pf=PortfolioSummary([holding("A", 100.0)]), saved=datetime(2026, 12, 21))
    p = world.page()
    assert "€100" in p.value.text() and "%" not in p.value.text()


def test_what_there_is_nothing_for_is_hidden(app, world):
    p = world.page()
    assert not any(s.isVisible() for s in (p.portfolio, p.watchlist, p.dates, p.headlines, p.below))


def test_the_watchlist_mixes_shares_and_coins(app, world):
    world.watched = ["SAP.DE", "BTC/USDT", "GONE"]
    world.quotes = {"SAP.DE": quote("SAP.DE")}
    candles = pd.DataFrame({"close": [40.0, 50.0]})
    p = world.page(engine=SimpleNamespace(get_ohlc=lambda *a, **k: candles))
    opened = heard(p.open_symbol)
    rows = p.watchlist.widgets()
    assert [(r.quote.symbol, r.quote.change) for r in rows] == [("SAP.DE", 0.01), ("BTC/USDT", 0.25)]
    rows[1].click()
    assert opened == ["BTC/USDT"]


def test_dates_and_headlines(app, world, monkeypatch):
    world.events = [economic.EconEvent(NOW + timedelta(hours=2), "Rate decision", "USD")]
    world.news = [news.NewsItem("", f"Headline {i}", "Paper", f"https://example.org/{i}", NOW) for i in range(9)]
    visited = []
    monkeypatch.setattr(g.QDesktopServices, "openUrl", lambda url: visited.append(url.toString()))
    p = world.page()
    assert "Rate decision (USD)" in p.dates.widgets()[0].words and len(p.headlines.widgets()) == g.HEADLINES
    p.headlines.widgets()[1].click()
    assert visited == ["https://example.org/1"]


def test_dates_are_the_next_ones_in_order():
    events = [economic.EconEvent(NOW - timedelta(hours=1), "Past"), economic.EconEvent(NOW + timedelta(days=5), "Later")]
    soon = fundamentals.Snapshot("A", fundamentals.Fundamentals(name="Alpha"), [fundamentals.Event(date(2026, 12, 23), "earnings")])
    far = fundamentals.Snapshot("B", events=[fundamentals.Event(date(2027, 2, 23), "earnings")])
    assert [c.text.split(",")[0] for c in g.coming_up(events, {"A": soon, "B": far}, NOW)] == ["Alpha: results", "Later"]


def test_offline_the_first_time_the_page_says_so(app, world):
    world.overview = mk.Overview(error="no network")
    p = world.page()
    assert p.title.text() == "No prices yet" and "can't be reached" in p.hours.text()


def test_offline_later_the_old_figures_are_dated(app, world):
    world.overview = overview(error="no network")
    assert "These figures are from" in world.page().note.text()


def test_it_asks_only_while_it_is_on_screen(app, world):
    world.overview.fetched = 0.0
    p = world.page()
    assert p.timer.isActive() and world.calls == 1
    p.hide()
    assert not p.timer.isActive()


@pytest.mark.parametrize("width, height", [(832, 560), (1248, 820)])
def test_it_fits_the_smallest_and_the_usual_window(app, world, width, height):
    p = world.page(width, height)
    assert p.scroll.widget().width() <= p.scroll.viewport().width()
    p.scroll.ensureWidgetVisible(p.kinds)
    assert_usable(p.kind_group.button(0))
    shown = [t for t in p.tiles.values() if t.isVisible()]
    assert len(shown) >= 4 and all(t.width() >= t.sizeHint().width() for t in shown)


# -- the page tradebot opens with ----------------------------------------------------------------------
@pytest.fixture
def window(app, tmp_path, monkeypatch):
    monkeypatch.setattr(gui.ChartView, "load", lambda self: None)
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    made = []

    def make(**kw):
        win = gui.MainWindow(ThemeManager(user_dir=tmp_path / "themes"), "graphite", Settings(tmp_path / "s.json"), **kw)
        made.append(win)
        return win

    yield make
    for win in made:
        win.close()
        win.deleteLater()


@pytest.mark.parametrize("choice, page", [("start", "start"), ("chart", "chart"), ("nonsense", "chart"), ("last", "chart")])
def test_the_first_page(window, choice, page):
    win = window(start_page=choice)
    assert win.stack.currentWidget() is getattr(win, page)
    assert win._nav_buttons[page.capitalize()].isChecked()


def test_the_last_page_open_comes_back(window):
    window(start_page="last").show_page("News")
    again = window(start_page="last")
    assert again.stack.currentWidget() is again.news


def test_a_last_page_that_no_longer_exists_opens_the_chart(window, tmp_path):
    Settings(tmp_path / "s.json").set(gui.START_LAST, "Gone")
    win = window(start_page="last")
    assert win.stack.currentWidget() is win.chart


def test_the_page_opens_the_others(window, monkeypatch):
    win = window(start_page="start")
    charted = []
    monkeypatch.setattr(win.chart, "open_symbol", charted.append)
    win.start.open_symbol.emit("^N225")
    assert charted == ["^N225"] and win.stack.currentWidget() is win.chart
    win.start.open_page.emit("Calendar")
    assert win.stack.currentWidget() is win.calendar
    win.start.open_company.emit("XLK")
    assert win.stack.currentWidget() is win.company and win.company.symbol == "XLK"


def test_the_choice_is_saved(window):
    from tradebot.config import load_config

    win = window()
    win.show_settings()
    box = win._settings_dialog.start_box
    assert box.currentData() == "start"
    box.setCurrentIndex(box.findData("last"))
    assert load_config()["start_page"] == "last"
