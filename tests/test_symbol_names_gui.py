# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The product name under the ticker (#310): the shared row component and every list that uses it.

Names here are made up. Run this file on its own (one Qt test file per pytest run)."""

import os
from datetime import datetime, timezone

import pandas as pd
import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtCore import QThreadPool  # noqa: E402
from PyQt6.QtGui import QColor, QFont, QFontMetrics  # noqa: E402
from PyQt6.QtWidgets import QApplication, QLineEdit, QMainWindow, QStyleOptionViewItem, QTableView, QWidget  # noqa: E402

import tradebot.symbols  # noqa: E402
from tradebot.gui import symbol_cell as sc  # noqa: E402
from tradebot.gui import symbol_dialog as sd  # noqa: E402
from tradebot.gui.alerts import AlertsDialog  # noqa: E402
from tradebot.gui.common import SymbolCompleter  # noqa: E402
from tradebot.gui.journal import JournalView  # noqa: E402
from tradebot.gui.theme import ThemeManager  # noqa: E402
from tradebot.gui.views import DonutChart, PortfolioView  # noqa: E402
from tradebot.journal import Journal  # noqa: E402
from tradebot.names import NAMES  # noqa: E402
from tradebot.symbols import SymbolMatch, SymbolSearch  # noqa: E402

from .conftest import assert_usable  # noqa: E402
from .test_bots_gui import isolated, make_view as make_bots  # noqa: E402, F401
from .test_dividends_gui import make_view as make_dividends  # noqa: E402
from .test_symbol_dialog import Engine as DialogEngine  # noqa: E402

THEMES = ("graphite", "paper")
SIZES = ((1440, 900), (1024, 640))
LONG = ("Example Index Solutions - Example MSCI Emerging Markets Screened UCITS ETF Dist "
        "(EUR hedged share class), a name much longer than any column")
KNOWN = {"AAA.DE": "Alpha Example ETF 1C", "BBB.DE": "Beta Example AG", "LNG.DE": LONG}


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture(autouse=True)
def names():
    for symbol, name in KNOWN.items():
        NAMES.remember(symbol, name)
    NAMES.remember("TMP.DE", "")  # unknown, but not asked for again
    NAMES._asked.add("TMP.DE")
    yield


def themed(tmp_path, key: str) -> ThemeManager:
    themes = ThemeManager(user_dir=tmp_path / "themes")
    themes.apply(key)
    return themes


def ink_rows(widget: QWidget, background: str) -> tuple[int, int]:
    """First and last pixel row of ``widget`` that differs from its background."""
    image = widget.grab().toImage()
    bg = QColor(background).rgb()
    rows = [y for y in range(image.height()) if any(image.pixel(x, y) != bg for x in range(image.width()))]
    return (rows[0], rows[-1]) if rows else (-1, -1)


def show_label(themes: ThemeManager, symbol: str, width: int = 220, name: str | None = None) -> sc.SymbolLabel:
    label = sc.SymbolLabel(themes, symbol, name)
    label.setAutoFillBackground(True)
    palette = label.palette()
    palette.setColor(palette.ColorRole.Window, QColor(themes.current.panel))
    label.setPalette(palette)
    label.resize(width, sc.LABEL_HEIGHT)
    label.show()
    QApplication.processEvents()
    return label


# -- the row component -------------------------------------------------------------------------------------------
@pytest.mark.parametrize("theme", THEMES)
def test_the_name_sits_under_the_ticker_and_an_unknown_name_leaves_the_ticker_alone(app, tmp_path, theme):
    themes = themed(tmp_path, theme)
    named, bare = show_label(themes, "AAA.DE"), show_label(themes, "TMP.DE")
    try:
        assert_usable(named)
        top, bottom = ink_rows(named, themes.current.panel)
        _, bare_bottom = ink_rows(bare, themes.current.panel)
        bare_top, _ = ink_rows(bare, themes.current.panel)
        assert bottom - top > 22, "two lines of text"
        assert bare_bottom - bare_top < 18, "the ticker alone, one line, no placeholder"
        assert bare.height() == named.height(), "the row keeps its height"
    finally:
        named.close()
        bare.close()


@pytest.mark.parametrize("theme", THEMES)
def test_the_name_colour_is_the_muted_token_with_enough_contrast(app, tmp_path, theme):
    t = themed(tmp_path, theme).current

    def luminance(color: str) -> float:
        c = [v / 255 for v in QColor(color).getRgb()[:3]]
        c = [v / 12.92 if v <= 0.03928 else ((v + 0.055) / 1.055) ** 2.4 for v in c]
        return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]

    for background in (t.panel, t.bg):
        hi, lo = sorted((luminance(t.muted), luminance(background)), reverse=True)
        assert (hi + 0.05) / (lo + 0.05) >= 4.5


def test_a_long_name_is_cut_to_one_line_with_an_ellipsis_never_wrapped(app):
    font = QFont()
    ticker, name = sc.symbol_lines("LNG.DE", LONG, font, 200)
    assert name.endswith("…") and len(name) < len(LONG)
    assert QFontMetrics(QFont(font.family(), -1)).horizontalAdvance(name) < 400
    assert "\n" not in name and ticker == "LNG.DE"
    assert sc.symbol_lines("AAA.DE", "Alpha Example ETF 1C", font, 400)[1] == "Alpha Example ETF 1C"
    assert sc.symbol_lines("TMP.DE", "", font, 200) == ("TMP.DE", "")


def test_a_ratio_shows_both_tickers_and_both_names_on_one_line(app):
    symbol = "AAA.DE:BBB.DE"
    ticker, name = sc.symbol_lines(symbol, NAMES.name(symbol), QFont(), 600)
    assert ticker == "AAA.DE ÷ BBB.DE" and name == "Alpha Example ETF 1C ÷ Beta Example AG"


def test_names_are_looked_up_off_the_ui_thread_and_the_lists_repaint(app, monkeypatch):
    import threading

    threads = []

    def search(query, *args, **kwargs):
        threads.append(threading.current_thread())
        return [SymbolMatch("NEW.DE", "New Example Plc", "Xetra", "stock")]

    monkeypatch.setattr(tradebot.symbols, "yahoo_search_http", search)
    tradebot.symbols.symbol_name.cache_clear()
    arrived = []
    sc.name_feed().changed.connect(lambda: arrived.append(1))
    assert NAMES.name("NEW.DE") == ""
    sc.request_names(["NEW.DE", "NEW.DE"])
    QThreadPool.globalInstance().waitForDone(5000)
    QApplication.processEvents()
    assert NAMES.name("NEW.DE") == "New Example Plc" and arrived
    assert threads and all(t is not threading.main_thread() for t in threads)


# -- the pages -----------------------------------------------------------------------------------------------------
def symbol_column_ok(table: QTableView, column: int, symbol: str, expect: str):
    delegate = table.itemDelegateForColumn(column)
    assert isinstance(delegate, sc.SymbolDelegate)
    assert table.verticalHeader().defaultSectionSize() >= sc.ROW_HEIGHT
    row = next(r for r in range(table.model().rowCount()) if table.model().index(r, column).data() == symbol)
    assert delegate._name(table.model().index(row, column), symbol) == expect
    assert not table.isColumnHidden(column) and table.columnWidth(column) >= 120
    # the column is on screen, whole, at the window size
    shown = table.columnViewportPosition(column) + table.columnWidth(column)
    assert 0 <= table.columnViewportPosition(column) and shown <= table.viewport().width()


@pytest.mark.parametrize("theme", THEMES)
@pytest.mark.parametrize("size", SIZES)
def test_the_holdings_table_shows_names_at_both_window_sizes(app, tmp_path, theme, size):
    view = PortfolioView(None, themed(tmp_path, theme))
    view.resize(*size)
    frame = pd.DataFrame({"symbol": ["AAA.DE", "LNG.DE", "TMP.DE", "AAA.DE:BBB.DE"], "quantity": [1, 2, 3, 4],
                          "price": [1.0] * 4, "value": [1.0] * 4, "weight": [0.25] * 4})
    view.model.set_frame(frame)
    view.show()
    QApplication.processEvents()
    try:
        table = next(t for t in view.findChildren(QTableView) if t.model() is view.model)
        symbol_column_ok(table, 0, "AAA.DE", "Alpha Example ETF 1C")
        assert table.itemDelegateForColumn(0)._name(table.model().index(3, 0), "AAA.DE:BBB.DE") == (
            "Alpha Example ETF 1C ÷ Beta Example AG")
        assert table.itemDelegateForColumn(0)._name(table.model().index(2, 0), "TMP.DE") == ""
    finally:
        view.close()


@pytest.mark.parametrize("theme", THEMES)
def test_the_allocation_legend_names_the_rows_and_folds_rows_before_dropping_a_name(app, tmp_path, theme):
    chart = DonutChart(themed(tmp_path, theme), names=True)
    chart.set_weights(pd.Series({"AAA.DE": 0.4, "BBB.DE": 0.3, "LNG.DE": 0.2, "TMP.DE": 0.1}))
    chart.resize(500, 260)
    assert list(chart.shown().index) == ["AAA.DE", "BBB.DE", "LNG.DE", "TMP.DE"]
    assert chart.legend_name("AAA.DE") == "Alpha Example ETF 1C" and chart.legend_name("TMP.DE") == ""
    many = pd.Series({f"S{i}.DE": 0.1 for i in range(10)})
    chart.set_weights(many)
    chart.resize(500, 100)  # the widget's minimum height, 150 px: four rows, the tail summed into the last
    shown = chart.shown()
    assert len(shown) == 4 and shown.index[-1] == "other" and shown.sum() == pytest.approx(1)
    assert chart.legend_name("other") == ""
    chart.show()
    QApplication.processEvents()
    assert chart.grab().toImage().width() == 500
    chart.close()
    class_donut = DonutChart(themed(tmp_path, theme))  # asset classes have no names
    class_donut.set_weights(pd.Series({"Stock": 0.7, "Crypto": 0.3}))
    assert class_donut.legend_name("Stock") == ""


@pytest.mark.parametrize("theme", THEMES)
def test_the_performance_legend_shows_the_benchmark_with_its_name(app, tmp_path, theme):
    from tradebot.gui.views import _Legend

    legend = _Legend(themed(tmp_path, theme))
    legend.set_entries([("Portfolio (TWR)", "#3f8"), ("AAA.DE", "#f83")], "AAA.DE")
    legend.show()
    QApplication.processEvents()
    labels = legend.findChildren(sc.SymbolLabel)
    assert [(label.symbol, label.name()) for label in labels] == [
        ("Portfolio (TWR)", ""), ("AAA.DE", "Alpha Example ETF 1C")]
    assert_usable(labels[1])
    legend.set_entries([], "")
    assert not legend.isVisible()
    legend.close()


def test_the_benchmark_field_has_the_name_in_its_tooltip_not_beside_it(app, tmp_path):
    view = PortfolioView(None, themed(tmp_path, "graphite"))
    view.benchmark.setText("AAA.DE")
    assert "Alpha Example ETF 1C" in view.benchmark.toolTip()
    view.benchmark.setText("TMP.DE")
    assert view.benchmark.toolTip() == view.benchmark_hint


@pytest.mark.parametrize("theme", THEMES)
@pytest.mark.parametrize("size", SIZES)
def test_the_journal_fills_show_names(app, tmp_path, theme, size, monkeypatch):
    monkeypatch.setattr("tradebot.gui.journal.run_async", lambda *a, **k: None)
    j = Journal(tmp_path / "g.sqlite")
    j.record("AAA.DE", "buy", 1, 100, mode="paper", time=datetime(2025, 1, 1, tzinfo=timezone.utc))
    j.close()
    view = JournalView(None, themed(tmp_path, theme), journal_factory=lambda: Journal(tmp_path / "g.sqlite"))
    view.resize(*size)
    view.show()
    QApplication.processEvents()
    try:
        symbol_column_ok(view.table, list(view.model.df.columns).index("symbol"), "AAA.DE", "Alpha Example ETF 1C")
    finally:
        view.close()


@pytest.mark.parametrize("theme", THEMES)
def test_the_alerts_list_has_a_symbol_column_with_the_name(app, tmp_path, monkeypatch, theme):
    from tradebot import alerts

    monkeypatch.setenv("TRADEBOT_ALERTS", str(tmp_path / "alerts.json"))
    alerts.add(alerts.Alert("price", ["AAA.DE"], op=">=", value=1))
    alerts.add(alerts.Alert("price", ["TMP.DE"], op="<=", value=2))
    dialog = AlertsDialog(themes=themed(tmp_path, theme))
    dialog.show()
    QApplication.processEvents()
    try:
        symbol_column_ok(dialog.table, 0, "AAA.DE", "Alpha Example ETF 1C")
        assert dialog.table.item(0, 2).text() == "1m close >= 1", "the condition no longer repeats the symbol"
        assert dialog.table.itemDelegateForColumn(0)._name(dialog.table.model().index(1, 0), "TMP.DE") == ""
    finally:
        dialog.close()


@pytest.mark.parametrize("theme", THEMES)
def test_the_bots_table_shows_names(app, tmp_path, isolated, theme):  # noqa: F811
    from tradebot.live.manager import AccountLimits, BotSet, BotSpec

    view, _ = make_bots(tmp_path, BotSet([BotSpec("a", "AAA.DE", "sma_cross", timeframe="1d")], AccountLimits()),
                        theme=theme)
    view.resize(1024, 640)
    view.show()
    QApplication.processEvents()
    try:
        from tradebot.gui.bots import COLUMNS

        symbol_column_ok(view.table, COLUMNS.index("symbol"), "AAA.DE", "Alpha Example ETF 1C")
    finally:
        view.close()


@pytest.mark.parametrize("theme", THEMES)
def test_the_dividends_income_table_shows_names(app, tmp_path, monkeypatch, theme):
    NAMES.remember("ACME", "Acme Example Corp.")
    view = make_dividends(tmp_path, monkeypatch, theme=theme)
    view.resize(1024, 640)
    view.show()
    QApplication.processEvents()
    try:
        table = view.dividends.income_table
        delegate = table.itemDelegateForColumn(0)
        assert isinstance(delegate, sc.SymbolDelegate)
        assert table.verticalHeader().defaultSectionSize() >= sc.ROW_HEIGHT
        assert delegate._name(table.model().index(0, 0), "ACME") == "Acme Example Corp."
    finally:
        view.close()


@pytest.mark.parametrize("theme", THEMES)
def test_the_watchlist_rows_use_the_shared_row_with_the_name(app, tmp_path, monkeypatch, theme):
    from tradebot.config import Settings
    from tradebot.gui import watchlists as wl

    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    (tmp_path / "config.toml").write_text('[watchlists]\nMain = ["AAA.DE", "TMP.DE"]\n')
    panel = wl.WatchlistPanel(None, themed(tmp_path, theme), Settings(tmp_path / "s.json"))
    panel.resize(340, 600)
    panel.show()
    QApplication.processEvents()
    try:
        first, second = (panel.list.itemWidget(panel.list.item(i)).label for i in (0, 1))
        assert isinstance(first, sc.SymbolLabel) and first.name() == "Alpha Example ETF 1C"
        assert second.name() == ""
        assert panel.list.item(0).sizeHint().height() >= sc.LABEL_HEIGHT
        assert_usable(first)
    finally:
        panel.close()


@pytest.mark.parametrize("theme", THEMES)
@pytest.mark.parametrize("size", SIZES)
def test_the_symbol_dialog_results_put_the_name_under_the_ticker(app, tmp_path, monkeypatch, theme, size):
    monkeypatch.setattr(sd, "run_async", lambda fn, done, fail=None: done(fn()))
    window = QMainWindow()
    window.resize(*size)
    window.symbol_context = sd.SymbolContext(DialogEngine(), None, themed(tmp_path, theme), lambda: {})
    window.search = SymbolSearch(lambda: [], remote=[lambda q: [
        SymbolMatch("AAA.DE", "Alpha Example ETF 1C", "Xetra", "ETF"), SymbolMatch("TMP.DE", "", "Xetra", "stock")]])
    window.show()
    dialog = sd.SymbolDialog(window.search, window, initial="")
    dialog.show()
    dialog.query.setText("de")
    dialog._edited("de")
    dialog._search_remote()
    QApplication.processEvents()
    try:
        assert dialog.table.isColumnHidden(sd.NAME), "the name moved under the ticker"
        symbol_column_ok(dialog.table, sd.SYMBOL, "AAA.DE", "Alpha Example ETF 1C")
        rows = [m.symbol for m in dialog.model.rows]
        assert dialog.table.itemDelegateForColumn(sd.SYMBOL)._name(
            dialog.model.index(rows.index("TMP.DE"), sd.SYMBOL), "TMP.DE") == ""
    finally:
        dialog.close()
        window.close()


def test_the_symbol_picker_popup_shows_ticker_name_and_exchange_rows(app, tmp_path):
    themed(tmp_path, "graphite")
    edit = QLineEdit()
    completer = SymbolCompleter(edit, SymbolSearch(lambda: []))
    completer._show([SymbolMatch("AAA.DE", "Alpha Example ETF 1C", "Xetra", "ETF"),
                     SymbolMatch("TMP.DE", "", "Xetra", "stock")])
    popup = completer.completer.popup()
    delegate = popup.itemDelegate()
    assert isinstance(delegate, sc.SymbolDelegate)
    first, second = completer.model.index(0, 0), completer.model.index(1, 0)
    assert delegate.symbol_role == SymbolCompleter.SYMBOL_ROLE
    assert delegate.name_of(first, "") == "Alpha Example ETF 1C" and delegate.meta_of(first, "") == "Xetra · ETF"
    assert delegate.name_of(second, "") == ""
    assert delegate.sizeHint(QStyleOptionViewItem(), first).height() >= sc.ROW_HEIGHT
