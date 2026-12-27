# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The chart's collapsible sidebar and its news for the charted symbol (#41)."""

import os
from datetime import datetime, timedelta, timezone

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtCore import QEvent, QPoint, QPointF, Qt, QThreadPool  # noqa: E402
from PyQt6.QtGui import QMouseEvent  # noqa: E402
from PyQt6.QtTest import QTest  # noqa: E402
from PyQt6.QtWidgets import QApplication, QHBoxLayout, QLabel, QWidget  # noqa: E402

import tradebot.news as news  # noqa: E402
from tradebot.config import Settings  # noqa: E402
from tradebot.gui.chart import ChartView  # noqa: E402
from tradebot.gui.news import NewsPanel, ago  # noqa: E402
from tradebot.gui.sidebar import MIN_WIDTH, PANEL_WIDTH, ChartSidebar  # noqa: E402
from tradebot.gui.theme import ThemeManager  # noqa: E402

from .conftest import assert_usable, make_ohlc, wait_for  # noqa: E402

NOW = datetime.now(timezone.utc)


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def themes(app, tmp_path):
    t = ThemeManager(user_dir=tmp_path / "themes")
    t.apply("dark")
    return t


@pytest.fixture
def fetched(monkeypatch):
    """Records the symbols news is fetched for; returns one headline per symbol."""
    calls = []

    def fetch(symbols, limit=50):
        calls.append(list(symbols))
        return [news.NewsItem(s, f"{s} headline", "Reuters", f"https://example.com/{s}", NOW - timedelta(hours=2))
                for s in symbols]

    monkeypatch.setattr(news, "fetch_news", fetch)
    return calls


def settle():
    """The background work done and its results delivered. A pool still busy after the wait fails loudly
    instead of letting the test check results that haven't arrived yet."""
    assert QThreadPool.globalInstance().waitForDone(30000), "background work still running after 30 s"
    QApplication.processEvents()


def close_window(window):
    """Gone for good, with its timers: a window that's only hidden keeps its startup work (the symbol
    dialog's price requests) running into the next tests and fills the thread pool."""
    window.close()
    window.deleteLater()
    QApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)


def make_chart(themes, settings=None):
    c = ChartView(None, themes, ["TEST"], settings)
    c.resize(1200, 700)
    c.show()
    QApplication.processEvents()
    return c


# -- the sidebar -------------------------------------------------------------------------------------------
def test_open_by_default_and_the_topmost_entry_collapses_it(themes, tmp_path):
    settings = Settings(tmp_path / "s.json")
    chart = make_chart(themes, settings)
    bar = chart.sidebar
    assert bar.is_open and bar.panel.isVisible() and bar.toggle.toolTip() == "Hide the sidebar"
    assert_usable(bar.toggle)
    wide, room = bar.width(), chart.canvas.width()
    bar.toggle.click()
    for _ in range(3):  # the layout settles over a couple of event rounds
        QApplication.processEvents()
    assert not bar.is_open and not bar.panel.isVisible() and bar.toggle.toolTip() == "Show the sidebar"
    assert bar.width() < wide and chart.canvas.width() > room  # the chart takes the room
    again = make_chart(themes, Settings(tmp_path / "s.json"))  # a new session
    assert not again.sidebar.is_open
    again.sidebar.toggle.click()
    assert again.sidebar.is_open and again.sidebar.toggle.toolTip() == "Hide the sidebar"


def test_categories(themes, tmp_path):
    settings = Settings(tmp_path / "s.json")
    bar = ChartSidebar(settings)
    shown = []
    bar.shown.connect(shown.append)
    bar.add_category("news", "📰", "News", QLabel("n"))
    bar.add_category("other", "⭐", "Other", QLabel("o"))
    assert bar.current == "news" and bar.title.text() == "News"
    bar.set_open(False)
    bar.group.buttons()[1].click()  # a category button opens a collapsed sidebar on it
    assert bar.is_open and bar.current == "other" and bar.title.text() == "Other" and shown[-1] == "other"
    restored = ChartSidebar(Settings(tmp_path / "s.json"))
    restored.add_category("news", "📰", "News", QLabel("n"))
    restored.add_category("other", "⭐", "Other", QLabel("o"))
    assert restored.current == "other"  # remembered


@pytest.mark.parametrize("touch", [False, True])
def test_strip_buttons_are_usable_and_finger_sized_in_touch_mode(app, tmp_path, touch):
    themes = ThemeManager(user_dir=tmp_path, touch=touch)  # the theme's min-height must not squash them
    themes.apply("light")
    chart = ChartView(None, themes, ["TEST"])
    chart.resize(1200, 700)
    chart.show()
    QApplication.processEvents()
    for button in [chart.sidebar.toggle, *chart.sidebar.group.buttons()]:  # the theme's min-height can't squash them
        assert_usable(button, touch=touch)


def test_collapsed_or_expanded_is_restored_when_the_app_starts(app, tmp_path, monkeypatch):
    from tradebot.gui import app as gui

    monkeypatch.setattr(gui.ChartView, "load", lambda self: None)
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    def themes():  # one per start, as in the app: a closed window leaves no listeners on the next one's
        return ThemeManager(user_dir=tmp_path / "themes")
    path = tmp_path / "settings.json"
    first = gui.MainWindow(themes(), "dark", Settings(path))
    assert first.chart.sidebar.is_open  # expanded on the very first start
    first.chart.sidebar.toggle.click()
    close_window(first)
    second = gui.MainWindow(themes(), "dark", Settings(path))  # the app starts again
    assert not second.chart.sidebar.is_open and not second.chart.sidebar.panel.isVisibleTo(second)
    second.chart.sidebar.toggle.click()
    close_window(second)
    third = gui.MainWindow(themes(), "dark", Settings(path))
    assert third.chart.sidebar.is_open
    close_window(third)


# -- news for the charted symbol ------------------------------------------------------------------------------
def test_news_follows_the_charted_symbol(themes, fetched):
    chart = make_chart(themes)
    chart._loaded("AAPL", make_ohlc(100))
    assert wait_for(lambda: fetched and chart.news.list.count() == 1, 30000), fetched  # as long as settle()
    assert fetched == [["AAPL"]]
    assert "AAPL headline" in chart.news.list.itemWidget(chart.news.list.item(0)).text()
    chart._loaded("BTC/USDT", make_ohlc(100))
    settle()
    assert fetched[-1] == ["BTC/USDT"]
    chart._loaded("BTC/USDT", make_ohlc(120), refresh=True)  # newer candles of the same symbol: no refetch
    settle()
    assert len(fetched) == 2


def test_no_news_is_fetched_while_collapsed(themes, fetched):
    chart = make_chart(themes)
    chart.sidebar.toggle.click()  # collapse
    chart._loaded("AAPL", make_ohlc(100))
    settle()
    assert fetched == []
    chart.sidebar.toggle.click()  # expanding fetches it
    settle()
    assert fetched == [["AAPL"]]


def test_late_news_for_a_previous_symbol_is_dropped(themes):
    panel = NewsPanel(themes)
    panel.set_visible(True)
    panel.symbol = "NEW"
    panel._loaded("OLD", [news.NewsItem("OLD", "old", "x", "u", NOW)])
    assert panel.items == [] and panel.list.count() == 0


def test_empty_and_error_states(themes, monkeypatch):
    panel = NewsPanel(themes)
    panel.set_visible(True)
    panel.set_symbol("XYZ")
    settle()  # conftest: fetch_news returns nothing
    assert panel.body.currentWidget() is panel.message and "No news for XYZ" in panel.message.text()

    def down(symbols, limit=50):
        raise ConnectionError("offline")

    monkeypatch.setattr(news, "fetch_news", down)
    panel.set_symbol("ABC")
    settle()
    assert "unavailable" in panel.message.text() and "ABC" in panel.message.text()


def test_clicking_a_headline_opens_it(themes, fetched, monkeypatch):
    from PyQt6.QtGui import QDesktopServices

    opened = []
    monkeypatch.setattr(QDesktopServices, "openUrl", lambda url: opened.append(url.toString()))
    panel = NewsPanel(themes)
    panel.resize(340, 500)
    panel.set_visible(True)
    panel.set_symbol("AAPL", "Apple Inc.")
    settle()
    assert panel.header.text() == "Apple Inc. (AAPL)"
    panel.list.itemClicked.emit(panel.list.item(0))  # one click, not a double-click
    assert opened == ["https://example.com/AAPL"]


def test_refreshes_while_visible(themes, fetched):
    panel = NewsPanel(themes)
    panel.set_symbol("AAPL")
    panel.set_visible(True)
    assert panel.timer.isActive()
    settle()
    panel.refresh_btn.click()
    settle()
    assert fetched == [["AAPL"], ["AAPL"]]
    panel.set_visible(False)
    assert not panel.timer.isActive()


@pytest.mark.parametrize("key", ["glass", "dark", "light"])
def test_readable_in_every_theme(app, tmp_path, key, fetched):
    themes = ThemeManager(user_dir=tmp_path)
    t = themes.apply(key)
    panel = NewsPanel(themes)
    panel.set_visible(True)
    panel.set_symbol("AAPL")
    settle()
    html = panel.list.itemWidget(panel.list.item(0)).text()
    assert t.muted in html  # time and publisher in the theme's muted colour; the title in its text colour


def test_ago():
    now = datetime(2026, 10, 29, 12, 0, tzinfo=timezone.utc)
    cases = [(timedelta(seconds=20), "just now"), (timedelta(minutes=5), "5 min ago"), (timedelta(hours=3), "3 h ago"),
             (timedelta(days=2), "2 d ago"), (timedelta(days=10), "2026-10-19")]
    assert [ago(now - d, now) for d, _ in cases] == [text for _, text in cases]


def test_kill_switch_button_writes_the_shared_kill_file(app, tmp_path, monkeypatch):
    from tradebot.gui import app as gui
    from tradebot.live import risk

    monkeypatch.setattr(gui.ChartView, "load", lambda self: None)
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "xdg"))
    win = gui.MainWindow(ThemeManager(user_dir=tmp_path / "themes"), "dark", Settings(tmp_path / "settings.json"))
    try:
        assert not win.kill_btn.isChecked()
        win.kill_btn.click()
        assert risk.kill_active()
        win.kill_btn.click()
        assert not risk.kill_active()
    finally:
        win.close()
        win.deleteLater()


# -- its width (#437) ----------------------------------------------------------------------------------


def drag(bar, dx):
    """Drag the sidebar's left edge by ``dx`` px (negative: wider)."""
    grip = bar.grip
    start = grip.mapToGlobal(QPoint(2, 50))
    for kind, x, held in ((QEvent.Type.MouseButtonPress, 0, True), (QEvent.Type.MouseMove, dx, True),
                          (QEvent.Type.MouseButtonRelease, dx, False)):
        QApplication.sendEvent(grip, QMouseEvent(
            kind, QPointF(2, 50), QPointF(start) + QPointF(x, 0), Qt.MouseButton.LeftButton,
            Qt.MouseButton.LeftButton if held else Qt.MouseButton.NoButton, Qt.KeyboardModifier.NoModifier))
    QApplication.processEvents()


@pytest.fixture
def wide(app, themes, tmp_path):
    """A sidebar right of a stretching chart in a 1400 px window; call it again for a restart."""
    hosts = []

    def make(width=1400):
        host = QWidget()
        lay = QHBoxLayout(host)
        chart = QWidget()
        lay.addWidget(chart, 1)
        bar = ChartSidebar(Settings(tmp_path / "wide.json"), themes=themes)
        bar.add_category("a", "news", "A", QWidget())
        lay.addWidget(bar)
        bar.chart = chart
        host.resize(width, 600)
        host.show()
        QApplication.processEvents()
        hosts.append(host)
        return bar

    yield make
    for host in hosts:
        host.close()
        host.deleteLater()


def test_dragging_the_edge_gives_the_sidebar_the_charts_room_and_is_remembered(wide):
    bar = wide()
    before, chart = bar.panel.width(), bar.chart.width()
    drag(bar, -150)
    assert (bar.panel.width(), bar.chart.width()) == (before + 150, chart - 150)
    assert wide().panel.width() == before + 150


def test_the_edge_stops_where_the_controls_or_the_chart_need_the_room(wide):
    bar = wide()
    drag(bar, 1000)
    assert bar.panel.width() == MIN_WIDTH
    drag(bar, -3000)
    assert bar.chart.width() >= 380


def test_a_double_click_takes_the_default_width_back(wide):
    bar = wide()
    drag(bar, -150)
    QTest.mouseDClick(bar.grip, Qt.MouseButton.LeftButton)
    QApplication.processEvents()
    assert bar.panel.width() == PANEL_WIDTH and wide().panel.width() == PANEL_WIDTH


def test_a_smaller_window_takes_from_a_wide_sidebar_without_forgetting_its_width(wide):
    drag(wide(), -300)
    assert wide(800).panel.width() < PANEL_WIDTH + 300
    assert wide().panel.width() == PANEL_WIDTH + 300


def test_the_arrow_keys_move_the_edge(wide):
    bar = wide()
    QTest.keyClick(bar.grip, Qt.Key.Key_Left)
    QApplication.processEvents()
    assert bar.panel.width() == PANEL_WIDTH + 20


def test_a_collapsed_sidebar_has_no_edge_to_drag(wide):
    bar = wide()
    bar.set_open(False)
    assert bar.grip.isHidden()


@pytest.mark.parametrize("saved", ["wide", True, None, -5])
def test_a_saved_width_that_makes_no_sense_is_not_used(app, themes, tmp_path, saved):
    settings = Settings(tmp_path / "odd.json")
    settings.set("chart.sidebar.width", saved)
    assert ChartSidebar(settings, themes=themes).panel.wanted in (PANEL_WIDTH, MIN_WIDTH)
