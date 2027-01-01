# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Screener page (#448): places to look, conditions, the run. Offline."""

import inspect
import os
import threading
import time
from types import SimpleNamespace

import pandas as pd
import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtCore import QObject, Qt, QThreadPool
from PyQt6.QtGui import QIcon
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import QApplication

from tradebot import screener, universes
from tradebot.gui import common
from tradebot.gui import screener as gs
from tradebot.gui.theme import ThemeManager
from tradebot.names import NAMES
from tradebot.symbols import SymbolSearch

from .conftest import assert_usable, make_ohlc

LISTS = {"Main": ["KO", "PEP", "AAPL"], "Coins": ["BTC/USDT", "KO"]}
UP, DOWN = make_ohlc(300).assign(close=range(1, 301)), make_ohlc(300).assign(close=range(300, 0, -1))


class Field(QObject):
    """Stands in for the completer of a symbol field: Enter hands over what was typed."""

    def __init__(self, edit, search, multi=False, *, groups=False, ratios=True, on_entry=None):
        super().__init__(edit)
        self.dialog_action = edit.addAction(QIcon(), edit.ActionPosition.LeadingPosition)
        self.dialog_action.triggered.connect(lambda: self.open_dialog())

        def enter():
            text = edit.text()
            edit.clear()
            for part in text.replace("\n", ",").split(","):
                on_entry(part)

        edit.returnPressed.connect(enter)


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def world(app, tmp_path, monkeypatch):
    w = SimpleNamespace(lists={k: list(v) for k, v in LISTS.items()}, members=([], "new"), asked=[], caps=[], caps_ok=True,
                        frames={}, gate=None, dialogs=[], status=[], charted=[])

    def get_ohlc(symbol, timeframe, start=None):
        w.asked.append(symbol)
        if w.gate is not None and len(w.asked) > 3:
            w.gate.wait(20)
        frame = w.frames.get(symbol, UP)
        if frame is None:
            raise ValueError("no data")
        return frame

    def members(key, cache_dir=None, now=None):
        found, origin = w.members
        if isinstance(found, threading.Event):
            found.wait(20)
            found = []
        return found, origin

    def caps(symbols):
        w.caps.append(list(symbols))
        return dict.fromkeys(symbols, 5e10), w.caps_ok

    def entry_text(entry, lists):
        kind = universes.split_group(entry)
        if kind is None:
            return entry, ""
        return (kind[1], f"{len(lists.get(kind[1], []))} symbols") if kind[0] == "list" else (universes.INDICES[kind[1]].title, "40 symbols")

    monkeypatch.setattr(universes, "index_members", members)
    monkeypatch.setattr(screener, "market_caps", caps)
    monkeypatch.setattr(screener, "yf_market_cap", lambda s: pytest.fail("asked one by one"))
    monkeypatch.setattr(gs, "SymbolCompleter", Field)
    monkeypatch.setattr(gs.symbol_dialog, "entry_text", entry_text, raising=False)
    monkeypatch.setattr(gs.symbol_dialog, "open_symbol_dialog", lambda *a, **k: w.dialogs.append(k))
    monkeypatch.setattr(gs, "request_names", lambda symbols: None)
    made = []

    def page(width=1232, height=850):
        themes = ThemeManager(user_dir=tmp_path / "themes")
        themes.apply("graphite")
        p = gs.ScreenerView(SimpleNamespace(get_ohlc=get_ohlc), themes, SymbolSearch(list), lambda: w.lists)
        p.status.connect(w.status.append)
        p.open_symbol.connect(w.charted.append)
        made.append(p)
        p.resize(width, height)
        p.show()
        QApplication.processEvents()
        return p

    w.page = page
    yield w
    if w.gate is not None:
        w.gate.set()
    for p in made:
        p._abandon()
        p.close()
    QThreadPool.globalInstance().waitForDone(5000)
    QApplication.processEvents()
    for p in made:
        p.deleteLater()
    app.setStyleSheet("")


def until(true, seconds=10):
    end = time.monotonic() + seconds
    while not true():
        assert time.monotonic() < end, "waited in vain"
        QTest.qWait(5)


def finish(p):
    until(lambda: p._run is None)


def matches(p):
    return list(p.model.df["symbol"]) if len(p.model.df) else []


def filters(p):
    return [row.filter() for row in p.conditions]


def type_condition(p, text):
    p.new_condition.setFocus()
    QTest.keyClicks(p.new_condition, text)


def press(p, *keys):
    """Keys as they arrive: at the open list of suggestions, else at the field."""
    for key in keys:
        QApplication.processEvents()
        popup = p.new_condition.popup()
        QTest.keyClick(popup if popup.isVisible() else p.new_condition, key)
        QApplication.processEvents()


# -- where to look ------------------------------------------------------------------------------------
def test_it_starts_with_the_watchlists_as_one_entry_each(world):
    p = world.page()
    assert p.entries == ["list:Main", "list:Coins"]
    assert p.total.text() == "4 symbols"  # KO is in both
    world.lists["Main"].append("MSFT")
    p.refresh_lists()
    assert p.total.text() == "5 symbols"
    del world.lists["Coins"]
    p.refresh_lists()
    assert "no longer there" in p.entry_list.item(1).text()


def test_typed_entries_and_removing_them(world):
    p = world.page()
    p.add_entry.setText("AAPL, index:dax40,KO:PEP,, AAPL")
    QTest.keyClick(p.add_entry, Qt.Key.Key_Return)
    assert p.entries == ["list:Main", "list:Coins", "AAPL", "index:dax40", "KO:PEP"]
    assert p.total.text() == "about 45 symbols"
    QTest.mouseClick(p.entry_list.viewport(), Qt.MouseButton.LeftButton, pos=p.entry_list.cross_at(0))
    assert p.entries[0] == "list:Coins"
    p.entry_list.setCurrentRow(1)
    QTest.keyClick(p.entry_list, Qt.Key.Key_Delete)
    assert p.entries == ["list:Coins", "index:dax40", "KO:PEP"]


def test_a_click_beside_the_cross_removes_nothing(world):
    p = world.page()
    pos = p.entry_list.cross_at(0)
    pos.setX(40)
    QTest.mouseClick(p.entry_list.viewport(), Qt.MouseButton.LeftButton, pos=pos)
    assert len(p.entries) == 2


def test_the_button_opens_the_dialog_with_the_entries_and_takes_its_selection(world):
    p = world.page()
    p.show_symbols("Heat map: world", ["A", "B"])
    p.add("KO")
    QTest.mouseClick(p.browse_btn, Qt.MouseButton.LeftButton)
    asked = world.dialogs[0]
    assert asked["chosen"] == ["KO"] and asked["groups"]
    asked["on_done"](["index:sp500", "PEP"])
    assert p.entries == [gs.Named("Heat map: world", ("A", "B")), "index:sp500", "PEP"]
    p.completer.dialog_action.trigger()  # the icon in the field: the same dialog
    assert world.dialogs[1]["chosen"] == ["index:sp500", "PEP"]


def test_the_heat_maps_symbols_are_one_entry(world):
    p = world.page()
    p.show_symbols("Heat map: world, technology", [f"S{i}" for i in range(300)])
    assert p.entry_list.count() == 1 and "Heat map: world, technology" in p.entry_list.item(0).text()
    assert p.total.text() == "300 symbols"


def test_a_long_list_of_symbols_leaves_the_conditions_in_reach(world):
    p = world.page(height=600)
    for i in range(200):
        p.add(f"S{i}")
    QApplication.processEvents()
    assert_usable(p.new_condition)


# -- what must be true --------------------------------------------------------------------------------
def test_a_condition_with_the_keyboard_alone(world):
    p = world.page()
    type_condition(p, "div")
    press(p, Qt.Key.Key_Return)
    assert p.new_condition.text() == "Dividend yield "
    press(p, Qt.Key.Key_Return)  # above
    assert p.new_condition.text() == "Dividend yield above "
    press(p, Qt.Key.Key_Return)  # nothing chosen: no number is made up
    assert p.conditions == [] and "value is missing" in p.condition_problem.text()
    QTest.keyClicks(p.new_condition, "3")
    press(p, Qt.Key.Key_Return)
    assert filters(p) == ["dividend_yield > 0.03"]
    assert p.new_condition.text() == "" and p.conditions[0].value.currentText() == "3%"


def test_a_condition_with_the_mouse_alone(world):
    p = world.page()
    QTest.mouseClick(p.new_condition, Qt.MouseButton.LeftButton)
    for wanted in ("Price", "below", "50-day average"):
        QApplication.processEvents()
        view = p.new_condition.popup()
        assert view.isVisible()
        index = next(view.model().index(r, 0) for r in range(view.model().rowCount()) if view.model().index(r, 0).data() == wanted)
        view.scrollTo(index)
        QTest.mouseClick(view.viewport(), Qt.MouseButton.LeftButton, pos=view.visualRect(index).center())
        QApplication.processEvents()
    assert filters(p) == ["close < sma50"]


def test_filters_typed_or_pasted_as_they_are_written(world):
    p = world.page()
    type_condition(p, "close > sma200")
    press(p, Qt.Key.Key_Return)
    p.new_condition.insert("")
    QApplication.clipboard().setText("change_1m > 0.1; close > sma50 * 1.02;rsi<35")
    p.new_condition.paste()
    press(p, Qt.Key.Key_Return)
    assert filters(p) == ["close > sma200", "change_1m > 0.1", "close > sma50 * 1.02", "rsi < 35"]
    assert p.conditions[2].raw is not None and p.conditions[3].raw is None


def test_down_in_an_empty_field_offers_every_column_but_enter_adds_nothing(world):
    p = world.page()
    p.new_condition.setFocus()
    press(p, Qt.Key.Key_Down)
    assert p.new_condition.popup().isVisible()
    press(p, Qt.Key.Key_Return)
    assert p.conditions == [] and p.condition_problem.isHidden()
    press(p, Qt.Key.Key_Down, Qt.Key.Key_Down, Qt.Key.Key_Return)
    assert p.new_condition.text() == "Price "


def test_changing_a_row(world):
    p = world.page()
    p.set_conditions(["rsi < 35"])
    row = p.conditions[0]
    row.column.setCurrentIndex(row.column.findData("dividend_yield"))
    row.column.activated.emit(row.column.currentIndex())
    assert row.value.currentText() == ""  # 35 meant something else
    row.value.setEditText("4")
    row.op.setCurrentIndex(row.op.findData(">="))
    assert row.filter() == "dividend_yield >= 0.04"
    QTest.mouseClick(row.cross, Qt.MouseButton.LeftButton)
    assert p.conditions == []


@pytest.mark.parametrize("name", list(gs.PRESETS))
def test_presets_fill_the_rows(world, name):
    p = world.page()
    p.add_condition("rsi < 5")
    next(a for a in p.presets_btn.menu().actions() if a.text() == name).trigger()
    want = [gs.sf.parse_filter(f).text for f in gs.PRESETS[name].split(";")]
    assert filters(p) == want and all(row.raw is None for row in p.conditions)


def test_a_broken_condition_is_said_at_its_row_before_anything_loads(world):
    p = world.page()
    p.set_conditions(["rsi < 35", "foo > 3", "close > sma50"])
    p.conditions[0].value.setEditText("abc")
    p.run_btn.click()
    assert p._run is None and world.asked == []
    assert "abc" in p.conditions[0].problem.text() and "foo" in p.conditions[1].problem.text()
    QApplication.processEvents()
    assert not p.conditions[1].problem.visibleRegion().isEmpty()
    assert p.conditions[2].problem.isHidden()


def test_a_half_typed_condition_or_symbol_is_not_ignored(world):
    p = world.page()
    p.new_condition.setText("close >")
    p.run_btn.click()
    assert p._run is None and "value is missing" in p.condition_problem.text()
    p.new_condition.setText("rsi < 101")
    p.add_entry.setText("dax")
    p.run_btn.click()
    assert p._run is None and "dax" in p.entry_problem.text()
    p.add_entry.clear()
    p.run_btn.click()
    finish(p)
    assert filters(p) == ["rsi < 101"] and p.entry_problem.isHidden()


# -- the run ------------------------------------------------------------------------------------------
def test_a_run_looks_up_the_entries_and_shows_the_columns_of_the_conditions(world):
    world.members = (["SAP.DE", "KO", "GONE"], "new")
    world.frames.update(PEP=DOWN, GONE=None)
    p = world.page()
    p.entries = ["index:dax40", "list:Main"]
    p.set_conditions(["close > sma200"])
    p.run_btn.click()
    finish(p)
    assert matches(p) == ["SAP.DE", "KO", "AAPL"]
    assert sorted(world.asked) == ["AAPL", "GONE", "KO", "PEP", "SAP.DE"]
    assert list(p.model.df.columns) == ["symbol", "close", "change_1d", "sma200"]
    assert p.summary.text() == "3 of 5 symbols match · 1 without data" and "GONE" in p.summary.toolTip()
    assert p.total.text() == "5 symbols"
    assert p.notice.isHidden() and world.caps == []
    p.table.activated.emit(p.model.index(1, 0))
    assert world.charted == ["KO"]


@pytest.mark.parametrize("conditions, extras, asked", [(["rsi < 101"], [], 0), (["market_cap > 1e10"], [], 1),
                                                       (["rsi < 101"], ["market_cap"], 1), (["market_cap > close * 2"], [], 1)])
def test_market_values_are_asked_for_at_once_and_only_when_needed(world, conditions, extras, asked):
    p = world.page()
    p.set_conditions(conditions)
    for key in extras:
        p.set_column(key, True)
    p.run()
    finish(p)
    assert len(world.caps) == asked and len(matches(p)) == 4
    assert ("market_cap" in p.model.df) == bool(asked)


def test_stop_keeps_what_was_found_and_the_next_run_starts_clean(world):
    world.gate = threading.Event()
    p = world.page()
    p.show_symbols("Many", [f"S{i}" for i in range(500)])
    p.run()
    until(lambda: p.progress.value() == 3)
    assert p.run_label.text() == "3 of 500"
    assert_usable(p.stop_btn)
    QTest.mouseClick(p.stop_btn, Qt.MouseButton.LeftButton)
    finish(p)
    assert len(matches(p)) == 3
    assert p.summary.text() == "Stopped after 3 of 500 · 3 match"
    p.entries = ["PEP"]
    p.run()
    assert matches(p) == []  # nothing of the run before while the next one works
    world.gate.set()
    finish(p)
    assert matches(p) == ["PEP"]


def test_stop_while_the_symbols_are_looked_up(world):
    wait = threading.Event()
    world.members = (wait, "new")
    p = world.page()
    p.entries = ["index:sp500"]
    p.run()
    QTest.mouseClick(p.stop_btn, Qt.MouseButton.LeftButton)
    assert p._run is None and p.run_btn.isEnabled()
    wait.set()
    QThreadPool.globalInstance().waitForDone(5000)
    QApplication.processEvents()
    assert p.found is None and world.asked == []


def test_other_symbols_during_a_run_end_it(world):
    world.gate = threading.Event()
    p = world.page()
    p.show_symbols("Many", [f"S{i}" for i in range(50)])
    p.run()
    until(lambda: p.progress.value() == 3)
    p.show_symbols("Heat map: world", ["KO"])
    world.gate.set()
    QThreadPool.globalInstance().waitForDone(5000)
    QApplication.processEvents()
    assert p.found is None and matches(p) == []


def test_quitting_ends_a_run(app, world):
    world.gate = threading.Event()
    p = world.page()
    p.show_symbols("Many", [f"S{i}" for i in range(500)])
    p.run()
    until(lambda: p.progress.value() == 3)
    app.aboutToQuit.emit()
    assert QThreadPool.globalInstance().waitForDone(5000)
    assert len(world.asked) < 50


@pytest.mark.parametrize("origin", ["stale", "bundled"])
def test_an_old_list_of_members_is_said(world, origin):
    world.members = (["KO"], origin)
    p = world.page()
    p.entries = ["index:sp500"]
    p.run()
    finish(p)
    assert "S&P 500" in p.notice.text() and "incomplete" in p.notice.text()
    assert not p.notice.visibleRegion().isEmpty()
    world.members = (["KO"], "new")
    p.run()
    finish(p)
    assert p.notice.isHidden()


def test_missing_market_values_are_said(world):
    world.caps_ok = False
    p = world.page()
    p.set_conditions(["market_cap > 1"])
    p.run()
    finish(p)
    assert "market cap" in p.notice.text()


def test_more_columns(world):
    p = world.page()
    p.run()
    finish(p)
    p._fill_columns()
    actions = {a.text(): a for a in p.columns_btn.menu().actions()}
    assert not actions["Price"].isEnabled()
    actions["RSI"].toggle()
    assert list(p.model.df.columns) == ["symbol", "close", "change_1d", "rsi"]
    actions["Market cap"].toggle()
    assert "next run" in world.status[-1]
    actions["RSI"].toggle()
    assert "rsi" not in p.model.df


# -- the look -----------------------------------------------------------------------------------------
@pytest.mark.parametrize("size", [(1232, 850), (816, 590)])
def test_everything_can_be_used_at_both_window_sizes(world, size):
    p = world.page(*size)
    p.set_conditions(["rsi < 35", "volume_ratio > 2"])
    QApplication.processEvents()
    for w in (p.columns_btn, p.presets_btn, p.run_btn, p.add_entry, p.browse_btn, p.new_condition,
              *(row.cross for row in p.conditions)):
        assert_usable(w)
    for row in p.conditions:
        for box in (row.column, row.op, row.value):
            assert box.visibleRegion().boundingRect() == box.rect()
            assert box is row.column or box.fontMetrics().horizontalAdvance(box.currentText()) + 34 <= box.width()
    assert p.side.horizontalScrollBar().maximum() == 0


def test_tab_goes_down_the_column(world):
    p = world.page()
    p.set_conditions(["rsi < 35", "rsi > 5"])
    p.activateWindow()
    p.browse_btn.setFocus()
    QApplication.processEvents()
    seen = []
    for _ in range(9):
        QTest.keyClick(QApplication.focusWidget(), Qt.Key.Key_Tab)
        seen.append(QApplication.focusWidget())
    row1, row2 = p.conditions
    assert seen == [*row1.fields, *row2.fields, p.new_condition]


def test_names_that_arrive_later_are_shown(world):
    p = world.page()
    p.entries = ["ZZTEST"]
    NAMES.remember("ZZTEST", "A test company")
    gs.name_feed().changed.emit()
    assert "A test company" in p.entry_list.item(0).text()


# -- with the shared field and dialog -----------------------------------------------------------------
@pytest.mark.skipif("on_entry" not in inspect.signature(common.SymbolCompleter.__init__).parameters, reason="needs the dialog for several symbols")
def test_with_the_real_field_and_dialog(world, monkeypatch):
    monkeypatch.undo()
    monkeypatch.setattr(gs, "request_names", lambda symbols: None)
    p = world.page()
    p.add_entry.setFocus()
    QTest.keyClicks(p.add_entry, "dax")
    QTest.keyClick(p.add_entry, Qt.Key.Key_Return)
    QTest.keyClicks(p.add_entry, "MSFT,")
    assert p.entries == ["list:Main", "list:Coins", "index:dax40", "MSFT"]
    before = list(p.entries)
    dialog = p.browse()
    QApplication.processEvents()
    dialog.reject()
    assert p.entries == before
