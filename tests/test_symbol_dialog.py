# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The symbol dialog (#220): categories, lists, ratios, prices, and how it opens."""

import os

import pandas as pd
import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")

from PyQt6.QtCore import QEvent, QPointF, Qt  # noqa: E402
from PyQt6.QtGui import QKeyEvent, QMouseEvent  # noqa: E402
from PyQt6.QtWidgets import QApplication, QLineEdit, QMainWindow  # noqa: E402

import tradebot.gui.symbol_dialog as sd  # noqa: E402
from tradebot.config import Settings  # noqa: E402
from tradebot.gui.common import SymbolCompleter  # noqa: E402
from tradebot.gui.symbol_dialog import DAY, DIVIDE, SYMBOL, SymbolContext, SymbolDialog, can_divide  # noqa: E402
from tradebot.gui.theme import ThemeManager  # noqa: E402
from tradebot.symbols import SymbolMatch, SymbolSearch, category, rank  # noqa: E402

from .conftest import assert_usable  # noqa: E402

REMOTE = [
    SymbolMatch("ETH/USDT", "ETH / USDT", "binance", "crypto"),
    SymbolMatch("ETH/BTC", "ETH / BTC", "binance", "crypto"),
    SymbolMatch("ETHA", "iShares Ethereum Trust ETF", "NasdaqGM", "ETF"),
    SymbolMatch("ETD", "Ethan Allen Interiors", "NYSE", "stock"),
    SymbolMatch("ETH=F", "Ether Futures", "CME", "future"),
    SymbolMatch("BTC/USD", "Bitcoin USD", "CCC", "crypto"),
    SymbolMatch("AAPL", "Apple Inc.", "NASDAQ", "stock"),
]
LISTS = {"Main": ["BTC/USDT", "AAPL"], "Dividends": ["KO", "PEP"]}


class Engine:
    def __init__(self):
        self.calls = []

    def peek(self, symbol, tf, bars=None):
        return None

    def get_ohlc(self, symbol, tf, bars=None, **kw):
        self.calls.append(symbol)
        if symbol == "BAD":
            raise LookupError("unknown")
        return pd.DataFrame({"close": [100.0, 110.0]}, index=pd.date_range("2026-11-25", periods=2, tz="UTC"))


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def window(app, tmp_path, monkeypatch):
    monkeypatch.setattr(sd, "run_async", lambda fn, done, fail=None: done(fn()))
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("graphite")
    settings = Settings(tmp_path / "settings.json")
    settings.set(sd.RECENT_KEY, ["ETH/USDT", "^GDAXI"])
    win = QMainWindow()
    win.resize(1200, 800)
    win.symbol_context = SymbolContext(Engine(), settings, themes, lambda: LISTS)
    win.search = SymbolSearch(lambda: ["BTC/USDT", "AAPL", "KO", "PEP"], remote=[lambda q: REMOTE])
    win.show()
    yield win
    win.close()
    win.deleteLater()
    QApplication.processEvents()


def dialog(window, initial="", multi=False) -> SymbolDialog:
    d = SymbolDialog(window.search, window, initial=initial, multi=multi)
    d.show()
    if initial:
        d._search_remote()
    QApplication.processEvents()
    return d


def typed(d: SymbolDialog, text: str):
    d.query.setText(text)
    d._edited(text)
    d._search_remote()


def key(d: SymbolDialog, k, text=""):
    d._key(QKeyEvent(QEvent.Type.KeyPress, k, Qt.KeyboardModifier.NoModifier, text))


def shown(d: SymbolDialog) -> list[str]:
    return [m.symbol for m in d.model.rows]


def test_categories():
    assert category(SymbolMatch("SPY", kind="ETF")) == "stocks"  # ETFs and funds count as stocks
    assert category(SymbolMatch("VTSAX", kind="fund")) == "stocks"
    assert category(SymbolMatch("HYG", "iShares High Yield Corporate Bond ETF", kind="ETF")) == "stocks"
    assert category(SymbolMatch("^TNX", "Treasury Yield 10 Years", kind="index")) == "bonds"
    assert category(SymbolMatch("^GDAXI", kind="index")) == "indices"
    assert category(SymbolMatch("EURUSD=X", kind="forex")) == "forex"
    assert category(SymbolMatch("GC=F", kind="future")) == "futures"
    # a watchlist symbol has no kind: its spelling decides
    assert [category(SymbolMatch(s, kind="watchlist")) for s in ("BTC/USDT", "EURUSD=X", "GC=F", "^N225", "^TYX", "SAP.DE")] \
        == ["crypto", "forex", "futures", "indices", "bonds", "stocks"]


def test_rank_ignores_the_pair_slash():
    assert rank("btcusd", SymbolMatch("BTC/USD")) == 0  # typed the Scalable way
    assert rank("btcus", SymbolMatch("BTC/USDT")) == 1


def test_can_divide():
    assert can_divide("BTC/USDT", "ETH/USDT") and can_divide("KO", "PEP") and can_divide("EURUSD=X", "GC=F")
    assert can_divide("BTC/USDT", "AAPL") and can_divide("AAPL", "BTC/USDT")  # mixed classes (#219)
    assert not can_divide("KO", "KO")


def test_empty_query_shows_recent_then_own_symbols(window):
    d = dialog(window)
    assert shown(d) == ["ETH/USDT", "^GDAXI", "BTC/USDT", "AAPL", "KO", "PEP"]
    d.close()


def test_search_filters_by_category_with_counts(window):
    d = dialog(window, "eth")
    assert shown(d) == ["ETH/USDT", "ETH/BTC", "ETHA", "ETH=F", "ETD"]  # recent ETH/USDT first, then by rank
    assert d.model.rows[0].name == "ETH / USDT"  # the user's own symbol gets the source's details
    assert d._counts["cat:all"].text() == "5" and d._counts["cat:stocks"].text() == "2"
    d.set_source("cat:stocks")
    assert shown(d) == ["ETHA", "ETD"]  # the ETF sits with the stocks
    key(d, Qt.Key.Key_Tab)
    assert d.source == "cat:forex" and shown(d) == [] and "No symbol matches “eth”" in d.empty.text()
    key(d, Qt.Key.Key_Backtab)
    key(d, Qt.Key.Key_Backtab)
    assert d.source == "cat:all"
    d.close()


def test_lists_in_the_rail(window):
    d = dialog(window)
    d.set_source("list:Dividends")
    assert shown(d) == ["KO", "PEP"]
    typed(d, "pe")
    assert shown(d) == ["PEP"]  # the query filters within the list
    d.set_source("list:")
    typed(d, "")
    assert shown(d) == ["ETH/USDT", "^GDAXI"]
    d.close()


def test_enter_picks_and_remembers(window):
    d = dialog(window, "eth")
    picked = []
    d.picked.connect(picked.append)
    key(d, Qt.Key.Key_Down)
    key(d, Qt.Key.Key_Return)
    assert picked == ["ETH/BTC"] and not d.isVisible()
    assert window.symbol_context.recent()[0] == "ETH/BTC"


def test_ratio_with_slash_and_backspace(window):
    d = dialog(window, "btcusd")
    picked = []
    d.picked.connect(picked.append)
    assert shown(d)[0] == "BTC/USD"
    key(d, Qt.Key.Key_Slash, "/")  # "BTCUSD/" names the highlighted row: divide it
    assert d.numerator == "BTC/USD" and d.token.isVisible() and d.query.text() == ""
    typed(d, "a")
    assert "AAPL" in shown(d)  # a stock divides a crypto pair too (#219)
    typed(d, "")
    key(d, Qt.Key.Key_Backspace)
    assert d.numerator is None and d.query.text() == "BTC/USD"
    key(d, Qt.Key.Key_Slash, "/")
    typed(d, "eth")
    key(d, Qt.Key.Key_Return)
    assert picked == ["BTC/USD:ETH/USDT"]  # the engine's spread symbol (#117)


def test_slash_inside_a_pair_is_typed(window):
    d = dialog(window, "eth")
    key(d, Qt.Key.Key_Slash, "/")  # "eth" isn't a whole symbol: the slash belongs to "ETH/…"
    assert d.numerator is None
    d.close()


def test_spaced_slash_and_divide_column(window):
    d = dialog(window)
    typed(d, "ETH/USDT / ")
    assert d.numerator == "ETH/USDT"
    d.clear_ratio()
    typed(d, "eth")
    d._clicked(d.model.index(1, DIVIDE))
    assert d.numerator == "ETH/BTC"
    d.close()


def test_multi_stays_open_and_reports_each_pick_without_on_done(window):
    d = dialog(window, "eth", multi=True)
    picked = []
    d.picked.connect(picked.append)
    key(d, Qt.Key.Key_Return)
    d._clicked(d.model.index(2, 1))
    assert picked == ["ETH/USDT", "ETHA"] and d.isVisible() and list(d.chosen.values()) == picked
    d.close()


def test_prices_load_for_visible_rows(window):
    d = dialog(window, "eth")
    d._load_visible()
    engine = window.symbol_context.engine
    assert set(shown(d)) <= set(engine.calls)
    assert d.model.index(0, DAY).data() == "▲ +10.00%"  # colour and a triangle
    calls = len(engine.calls)
    d._load_visible()
    assert len(engine.calls) == calls  # fresh prices aren't fetched again
    d.close()


def test_completer_opens_the_dialog(window, monkeypatch):
    edit = QLineEdit("AAPL", window)
    comp = SymbolCompleter(edit, window.search)
    chosen = []
    comp.chosen.connect(chosen.append)
    edit.show()
    click = QMouseEvent(QEvent.Type.MouseButtonPress, QPointF(5, 5), QPointF(5, 5), Qt.MouseButton.LeftButton,
                        Qt.MouseButton.LeftButton, Qt.KeyboardModifier.NoModifier)
    QApplication.sendEvent(edit, click)
    assert comp.dialog is not None and comp.dialog.isVisible()
    comp.dialog.pick("KO")
    assert edit.text() == "KO" and chosen == ["KO"]

    multi = QLineEdit("AAPL, MSFT", window)
    comp = SymbolCompleter(multi, window.search, multi=True)
    QApplication.sendEvent(multi, click)
    assert comp.dialog is None  # a click edits the list; the search icon opens the dialog
    comp.dialog_action.trigger()
    assert list(comp.dialog.chosen.values()) == ["AAPL", "MSFT"]  # what the field holds is ticked
    comp.dialog.pick("KO")
    comp.dialog.pick("MSFT")  # a ticked one comes out again
    assert multi.text() == "AAPL, MSFT"  # nothing changes before the selection is taken
    comp.dialog.use()
    assert multi.text() == "AAPL, KO" and not comp.dialog.isVisible()


def test_typing_over_the_chart_opens_the_dialog(window, monkeypatch, tmp_path):
    pytest.importorskip("pyqtgraph")
    from tradebot.gui.chart import ChartView

    chart = ChartView(None, window.symbol_context.themes, ["AAPL"], Settings(tmp_path / "c.json"),
                      symbol_search=window.search)
    window.setCentralWidget(chart)
    QApplication.processEvents()
    opened = []
    monkeypatch.setattr(chart.symbols, "open_dialog", opened.append)
    monkeypatch.setattr(chart.canvas, "underMouse", lambda: True)
    monkeypatch.setattr(window, "isActiveWindow", lambda: True)
    monkeypatch.setattr(QApplication, "focusWidget", staticmethod(lambda: chart.canvas))  # the chart was clicked

    def press(k, text, mods=Qt.KeyboardModifier.NoModifier):
        return chart._type_to_search(QKeyEvent(QEvent.Type.KeyPress, k, mods, text))

    assert press(Qt.Key.Key_E, "e") and opened == ["E"]
    QApplication.sendEvent(chart.canvas, QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_K, Qt.KeyboardModifier.NoModifier, "k"))
    assert opened == ["E", "K"]  # a real key press on the focused chart goes the same way
    opened.clear()
    opened.append("E")
    assert not press(Qt.Key.Key_E, "e", Qt.KeyboardModifier.ControlModifier)  # shortcuts keep their meaning
    assert not press(Qt.Key.Key_Space, " ")
    monkeypatch.setattr(QApplication, "focusWidget", staticmethod(lambda: chart.symbol))
    assert not press(Qt.Key.Key_E, "e")  # a text field has the keyboard
    assert opened == ["E"]



def test_the_dialog_is_reused_and_reset(window):
    from tradebot.gui.symbol_dialog import open_symbol_dialog

    edit = QLineEdit(window)
    first, second = [], []
    d = open_symbol_dialog(window.search, edit, first.append, "btcusd")
    d._search_remote()
    key(d, Qt.Key.Key_Slash, "/")
    assert d.numerator == "BTC/USD"
    d.reject()
    LISTS["Swing"] = ["NVDA"]
    try:
        again = open_symbol_dialog(window.search, edit, second.append, "k")
        assert again is d and again.numerator is None and not again.token.isVisible() and again.query.text() == "k"
        assert "list:Swing" in again._counts  # a watchlist made meanwhile is in the rail
        QApplication.processEvents()  # the rows come right after the window
        assert shown(again)[0] == "KO"
        key(again, Qt.Key.Key_Return)
        assert first == [] and second == ["KO"]  # only the field it was opened for gets the pick
    finally:
        del LISTS["Swing"]


def test_prices_show_loading_until_they_come(window, monkeypatch):
    pending = []
    monkeypatch.setattr(sd, "run_async", lambda fn, done, fail=None: pending.append((fn, done, fail)))
    d = SymbolDialog(window.search, window, initial="")
    d.show()
    d._load_visible()
    assert d.model.index(0, DAY).data() == "…"
    for fn, done, fail in pending:
        try:
            done(fn())
        except Exception as exc:
            fail and fail(str(exc))
    assert d.model.index(0, DAY).data() == "▲ +10.00%"
    d.close()


def test_a_typed_ratio_is_offered_as_one_row_shown_with_a_division_sign(window):
    d = dialog(window, "BTCUSD/ETHUSD")
    picked = []
    d.picked.connect(picked.append)
    assert shown(d)[0] == "BTC/USD:ETH/USD"
    assert d.model.data(d.model.index(0, SYMBOL)) == "BTC/USD ÷ ETH/USD"
    key(d, Qt.Key.Key_Return)
    assert picked == ["BTC/USD:ETH/USD"]


def test_the_type_cell_explains_the_class_and_names_the_other_one(window):
    window.search = SymbolSearch(lambda: [], remote=[lambda q: [
        SymbolMatch("EXA.DE", "Example Global UCITS ETF USD Accumulating", "XETRA", "ETF"),
        SymbolMatch("EXD.DE", "Example Global UCITS ETF USD Distributing", "XETRA", "ETF")]])
    d = dialog(window, "example")
    rows = shown(d)
    tip = d.model.data(d.model.index(rows.index("EXA.DE"), sd.TYPE), Qt.ItemDataRole.ToolTipRole)
    assert "no payouts" in tip and "EXD.DE" in tip
    assert d.model.data(d.model.index(rows.index("EXA.DE"), sd.TYPE)) == "ETF · Acc"
    d.close()


# -- several symbols (#448) --------------------------------------------------------------------------------------
@pytest.fixture
def no_cache(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))
    return tmp_path / "cache" / "symbols"


def choose(window, chosen=(), **options):
    """The window's dialog for several symbols; returns it and the list ``on_done`` writes to."""
    done = []
    d = sd.open_symbol_dialog(window.search, window, None, options.pop("initial", ""), True, chosen=list(chosen),
                              on_done=done.append, **options)
    QApplication.processEvents()
    return d, done


def ctrl(d, k):
    d._key(QKeyEvent(QEvent.Type.KeyPress, k, Qt.KeyboardModifier.ControlModifier, ""))


def chips(d) -> list[str]:
    from PyQt6.QtWidgets import QLabel

    return [chip.findChild(QLabel).text() for chip in d._chips.values()]


def test_it_opens_with_the_chosen_ones_ticked_and_ticks_with_the_keyboard(window):
    d, done = choose(window, ["KO", "BTC/USD:ETH/USD"])
    assert chips(d) == ["KO", "BTC/USD ÷ ETH/USD"] and d.count.text() == "2 chosen"
    assert d.ticked("KO") and not d.ticked("AAPL")
    typed(d, "aapl")
    key(d, Qt.Key.Key_Return)
    assert d.isVisible() and d.ticked("AAPL") and d.use_btn.text() == "Use 3 symbols"
    typed(d, "ko")
    key(d, Qt.Key.Key_Return)  # ticked: it comes out
    assert not d.ticked("KO") and done == []
    ctrl(d, Qt.Key.Key_Return)
    assert done == [["BTC/USD:ETH/USD", "AAPL"]] and not d.isVisible()
    assert window.symbol_context.recent()[0] == "AAPL"


def test_mouse_alone_ticks_unticks_clears_and_uses(window):
    d, done = choose(window, ["KO", "PEP"])
    d._clicked(d.model.index(shown(d).index("AAPL"), sd.STAR))
    d._chips["PEP"].close_btn.click()
    assert chips(d) == ["KO", "AAPL"]
    d.use_btn.click()
    assert done == [["KO", "AAPL"]]
    d, done = choose(window, ["KO"])
    d.clear_btn.click()
    assert chips(d) == [] and d.use_btn.text() == "Use no symbols" and not d.no_chips.isHidden()
    d.use_btn.click()
    assert done == [[]]


def test_backspace_takes_the_last_one_out_and_a_held_one_stops(window):
    d, done = choose(window, ["KO", "PEP", "AAPL"])
    key(d, Qt.Key.Key_Backspace)
    assert chips(d) == ["KO", "PEP"]
    d._key(QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_Backspace, Qt.KeyboardModifier.NoModifier, "", True))
    assert chips(d) == ["KO", "PEP"]
    ctrl(d, Qt.Key.Key_Backspace)
    assert chips(d) == []
    d.close()


def test_escape_and_the_cross_change_nothing(window):
    before = window.symbol_context.recent()
    for leave in (lambda d: d.reject(), lambda d: d.close_btn.click()):
        d, done = choose(window, ["KO"])
        d.pick("AAPL")
        leave(d)
        assert done == [] and not d.isVisible() and window.symbol_context.recent() == before


def test_a_selection_never_carries_over_to_the_next_field(window):
    d, first = choose(window, ["KO", "PEP"], groups=True, ratios=False)
    d.pick("AAPL")
    d.reject()
    again, second = choose(window, ["MSFT"])
    assert again is d and chips(d) == ["MSFT"] and not d.groups and d.ratios and "index:sp500" not in d._counts
    d.use()
    assert first == [] and second == [["MSFT"]]
    picked = []  # and a field for one symbol gets the dialog it always had
    d = sd.open_symbol_dialog(window.search, window, picked.append)
    QApplication.processEvents()
    assert not (d.multi or d.chosen or d._chips)
    assert d.chip_bar.isHidden() and d.use_btn.isHidden() and d.count.isHidden() and d.hints.text() == sd.HINTS
    assert not d.table.isColumnHidden(DIVIDE) and "list:Main" in d._counts and d._counts["list:Main"].text() == ""
    d.set_source("list:Main")
    assert shown(d) == LISTS["Main"]
    d.pick("KO")
    assert picked == ["KO"] and second == [["MSFT"]] and not d.isVisible()


def test_a_whole_watchlist_is_added_symbol_by_symbol_without_groups(window):
    d, done = choose(window, ["PEP"])
    assert d._counts["list:Main"].text() == "2"
    for _ in range(len(d._counts)):  # Tab reaches the lists too
        if d.source == "list:Main":
            break
        key(d, Qt.Key.Key_Tab)
    assert shown(d) == ["list:Main", "BTC/USDT", "AAPL"]
    assert d.model.index(0, SYMBOL).data() == "Main" and d.model.index(0, sd.TYPE).data() == "List"
    key(d, Qt.Key.Key_Return)
    assert chips(d) == ["PEP", "BTC/USDT", "AAPL"] and d.ticked("list:Main") and d.ticked("AAPL")
    key(d, Qt.Key.Key_Return)
    assert chips(d) == ["PEP"]
    d.pick("list:Main")
    d.use()
    assert done == [["PEP", "BTC/USDT", "AAPL"]]


def test_groups_are_single_entries_and_the_button_counts_symbols_once(window, no_cache):
    d, done = choose(window, ["AAPL"], groups=True)
    typed(d, "dax")
    assert shown(d)[0] == "index:dax40" and d.model.index(0, SYMBOL).data() == "DAX 40"
    key(d, Qt.Key.Key_Return)
    d.pick("list:Main")  # holds AAPL as well
    assert chips(d) == ["AAPL", "DAX 40", "Main"] and d.count.text() == "3 chosen"
    assert d.use_btn.text() == "Use 42 symbols"  # 40, BTC/USDT and one AAPL
    d.use()
    assert done == [["AAPL", "index:dax40", "list:Main"]]
    assert "index:dax40" not in window.symbol_context.recent()


def test_an_index_never_loaded_is_about_so_big_and_nothing_is_fetched(window, no_cache, monkeypatch):
    monkeypatch.setattr("tradebot.universes._get", lambda url: pytest.fail("network on the GUI thread"))
    d, _ = choose(window, ["index:sp500", "AAPL"], groups=True)
    assert d._counts["index:sp500"].text() == "~500" and d.use_btn.text() == "Use about 500 symbols"
    d.set_source("index:sp500")
    assert shown(d)[0] == "index:sp500" and "AAPL" in shown(d)
    d._load_visible()
    assert "index:sp500" not in window.symbol_context.engine.calls  # no price of its own
    d.reject()
    no_cache.mkdir(parents=True)
    (no_cache / "index_sp500.json").write_text('{"time": 0, "symbols": ["AAPL", "NEW"]}', encoding="utf-8")
    d, _ = choose(window, ["index:sp500", "AAPL"], groups=True)
    assert d.use_btn.text() == "Use 2 symbols"  # an old list is better than none
    d.reject()


def test_a_list_named_like_a_ticker_never_comes_before_it(window):
    LISTS["Koala"] = ["NVDA"]
    try:
        d, _ = choose(window, initial="ko")
        assert shown(d) == ["KO", "list:Koala"]
        typed(d, "nothing like it")
        assert shown(d) == []
        d.reject()
    finally:
        del LISTS["Koala"]


def test_no_ratios_where_they_make_no_sense(window):
    window.symbol_context.remember("KO:PEP")
    LISTS["Mixed"] = ["NVDA", "KO:PEP"]
    try:
        d, done = choose(window, ratios=False)
        assert d.table.isColumnHidden(DIVIDE) and "KO:PEP" not in shown(d) and "divide" not in d.hints.text()
        typed(d, "ko")
        key(d, Qt.Key.Key_Slash, "/")
        assert d.numerator is None
        typed(d, "BTCUSD/ETHUSD")
        assert "BTC/USD:ETH/USD" not in shown(d)
        d.pick("list:Mixed")
        d.use()
        assert done == [["NVDA"]]
    finally:
        del LISTS["Mixed"]


def test_a_ratio_is_ticked_as_one_entry(window):
    d, done = choose(window, initial="ko")
    d.start_ratio("KO")
    assert not any(m.startswith("list:") for m in shown(d))  # a whole list is no divisor
    typed(d, "pep")
    key(d, Qt.Key.Key_Return)
    assert chips(d) == ["KO ÷ PEP"] and d.numerator is None
    d.reject()


def test_many_chips_scroll_and_leave_the_list_room(window):
    window.resize(1024, 640)
    d, _ = choose(window, [f"SYMBOL{i}" for i in range(80)])
    QApplication.processEvents()
    assert d.width() <= 1024 and d.height() <= 640
    assert d.chip_scroll.verticalScrollBar().maximum() > 0
    assert d.table.viewport().height() >= 4 * sd.ROW_HEIGHT
    for w in (d.use_btn, d.clear_btn, d.hints, d.count):
        assert_usable(w)
    d.reject()


def test_entry_text(no_cache):
    lists = {"Main": ["AAPL", "KO", "KO"], "One": ["KO"]}
    assert sd.entry_text("index:dax40", lists) == ("DAX 40", "40 symbols")
    assert sd.entry_text("index:sp500", lists) == ("S&P 500", "about 500 symbols")
    assert sd.entry_text("list:Main", lists) == ("Main", "2 symbols") and sd.entry_text("list:One", lists)[1] == "1 symbol"
    assert sd.entry_text("list:Gone", lists) == ("Gone", "no longer there")
    assert sd.entry_text("AAPL", lists) == ("AAPL", "") and sd.entry_text("KO:PEP", lists) == ("KO ÷ PEP", "")
