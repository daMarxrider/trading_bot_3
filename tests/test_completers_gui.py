# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Completion in fields that hold several entries (#448): symbols at the caret, fields that feed a list, words."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")

from PyQt6 import sip  # noqa: E402
from PyQt6.QtCore import QEvent, Qt  # noqa: E402
from PyQt6.QtTest import QTest  # noqa: E402
from PyQt6.QtWidgets import QApplication, QLineEdit, QMainWindow  # noqa: E402

import tradebot.gui.common as common  # noqa: E402
import tradebot.gui.symbol_dialog as sd  # noqa: E402
from tradebot.config import Settings  # noqa: E402
from tradebot.gui.common import SymbolCompleter, Word, WordCompleter, split_entries  # noqa: E402
from tradebot.gui.symbol_dialog import SymbolContext  # noqa: E402
from tradebot.symbols import SymbolMatch, SymbolSearch  # noqa: E402

OWN = ["AAPL", "KO", "MSFT", "PEP"]


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def window(app, tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CACHE_DIR", str(tmp_path / "cache"))
    for module in (common, sd):
        monkeypatch.setattr(module, "run_async", lambda fn, done, fail=None: done(fn()))
    win = QMainWindow()
    win.resize(1000, 700)
    win.symbol_context = SymbolContext(None, Settings(tmp_path / "s.json"), None, lambda: {"Main": ["KO", "PEP"]})
    win.search = SymbolSearch(lambda: OWN, remote=[lambda q: []])
    win.edit = QLineEdit(win)
    win.edit.resize(400, 30)
    win.show()
    win.edit.setFocus()
    yield win
    win.close()
    win.deleteLater()
    QApplication.processEvents()


def write(window, text: str, caret: int | None = None):
    """Type ``text`` with the keyboard, then put the caret at ``caret``."""
    window.edit.clear()
    QTest.keyClicks(window.edit, text)
    if caret is not None:
        window.edit.setCursorPosition(caret)


def test_split_entries():
    assert split_entries("AAPL, KO\nPEP,,AAPL ") == ["AAPL", "KO", "PEP"]
    assert split_entries("AAPL KO, BTC/USDT / ETH/USDT, list:My list") == ["AAPL", "KO", "BTC/USDT:ETH/USDT", "list:My list"]


def test_the_dialog_replaces_the_half_typed_entry(window):
    comp = SymbolCompleter(window.edit, window.search, multi=True)
    write(window, "KO, app")
    d = comp.open_dialog()
    assert list(d.chosen) == ["KO"] and d.query.text() == "app"  # it goes on where the field was
    d.pick("AAPL")
    d.use()
    assert window.edit.text() == "KO, AAPL"


def test_the_dialog_puts_the_pick_where_the_half_typed_entry_was(window):
    comp = SymbolCompleter(window.edit, window.search, multi=True)
    write(window, "KO, app, PEP", 6)
    d = comp.open_dialog()
    d.pick("AAPL")
    d.pick("MSFT")
    d.use()
    assert window.edit.text() == "KO, AAPL, MSFT, PEP"


def test_the_dialog_keeps_what_was_typed_when_nothing_is_picked(window):
    comp = SymbolCompleter(window.edit, window.search, multi=True)
    write(window, "KO, PEP, XYZ")  # not known here: a symbol of its own, or half of one
    comp.open_dialog().use()
    assert window.edit.text() == "KO, PEP, XYZ"
    d = comp.open_dialog()
    d.pick("KO")
    d.use()
    assert window.edit.text() == "PEP, XYZ"
    write(window, "KO, MSFT")  # known: a whole symbol
    assert list(comp.open_dialog().chosen) == ["KO", "MSFT"]
    comp.dialog.clear_chosen()
    comp.dialog.use()
    assert window.edit.text() == ""


def test_enter_ends_an_entry(window):
    comp = SymbolCompleter(window.edit, window.search, multi=True)
    write(window, "KO, XYZ")
    QTest.keyClick(window.edit, Qt.Key.Key_Return)
    assert list(comp.open_dialog().chosen) == ["KO", "XYZ"]
    comp.dialog.reject()


def test_completion_works_on_the_entry_at_the_caret(window):
    comp = SymbolCompleter(window.edit, window.search, multi=True)
    write(window, "KO, , PEP", 4)
    QTest.keyClicks(window.edit, "ms")
    assert comp._query() == "ms" and comp.model.rowCount() == 1
    QTest.keyClick(comp.popup, Qt.Key.Key_Down)
    entered = []
    window.edit.returnPressed.connect(lambda: entered.append(window.edit.text()))
    QTest.keyClick(comp.popup, Qt.Key.Key_Return)
    assert window.edit.text() == "KO, MSFT, PEP" and window.edit.cursorPosition() == len("KO, MSFT")
    assert entered == []  # the pick only: Enter in the field would act on the half-typed text


def test_a_listed_symbol_is_not_added_again(window):
    comp = SymbolCompleter(window.edit, window.search, multi=True)
    for text, caret in (("KO, ko", None), ("k, KO", 1), ("KO, k", None)):
        write(window, text, caret)
        comp._chosen("KO")
        assert window.edit.text() == "KO"


def test_alt_down_opens_the_dialog(window):
    comp = SymbolCompleter(window.edit, window.search, multi=True)
    write(window, "KO")
    QTest.keyClick(window.edit, Qt.Key.Key_Down, Qt.KeyboardModifier.AltModifier)
    assert comp.dialog.isVisible() and list(comp.dialog.chosen) == ["KO"]
    comp.dialog.reject()


def test_typing_goes_on_after_a_dialog_that_is_not_kept(window, monkeypatch):
    errors = []
    monkeypatch.setattr("sys.excepthook", lambda *exc: errors.append(exc))  # where PyQt sends an event filter's
    window.symbol_context = None  # without the main window's context the dialog is deleted once it closes
    comp = SymbolCompleter(window.edit, window.search, multi=True)
    comp.open_dialog().use()
    QApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)
    assert sip.isdeleted(comp.dialog)
    QTest.keyClicks(window.edit, "KO")
    assert window.edit.text() == "KO" and errors == []


# -- a field that feeds a list elsewhere -------------------------------------------------------------------------
@pytest.fixture
def feeding(window):
    got = []
    return SymbolCompleter(window.edit, window.search, groups=True, on_entry=got.append), got


def test_enter_a_pick_and_a_pasted_list_each_hand_over_entries(window, feeding):
    comp, got = feeding
    write(window, "XYZ")
    QTest.keyClick(window.edit, Qt.Key.Key_Return)
    assert got == ["XYZ"] and window.edit.text() == ""
    write(window, "aap")
    QTest.keyClick(comp.popup, Qt.Key.Key_Down)
    QTest.keyClick(comp.popup, Qt.Key.Key_Return)
    assert got == ["XYZ", "AAPL"] and window.edit.text() == ""
    QApplication.clipboard().setText("KO\nPEP, MSFT\n")
    window.edit.paste()
    assert got == ["XYZ", "AAPL", "KO", "PEP", "MSFT"] and window.edit.text() == ""
    write(window, "BMW.DE,")  # a comma ends an entry as well
    assert got[-1] == "BMW.DE" and window.edit.text() == ""


def test_groups_are_offered_and_understood_by_name(window, feeding):
    comp, got = feeding
    write(window, "s&p")
    row = comp.model.index(0, 0)
    assert row.data(comp.SYMBOL_ROLE) == "S&P 500" and row.data(comp.NAME_ROLE) == "about 500 symbols"
    QTest.keyClick(comp.popup, Qt.Key.Key_Down)
    QTest.keyClick(comp.popup, Qt.Key.Key_Return)
    write(window, "dax")
    QTest.keyClick(window.edit, Qt.Key.Key_Return)
    write(window, "main")
    QTest.keyClick(window.edit, Qt.Key.Key_Return)
    assert got == ["index:sp500", "index:dax40", "list:Main"]


def test_the_dialog_of_a_feeding_field_hands_over_all_of_them(window, feeding):
    comp, got = feeding
    write(window, "ko")
    d = comp.open_dialog()
    assert d.query.text() == "ko" and d.groups
    d.pick("KO")
    d.pick("index:dow30")
    assert got == []
    d.use()
    assert got == ["KO", "index:dow30"] and window.edit.text() == ""


def test_without_groups_or_ratios_neither_is_suggested(window):
    window.search = SymbolSearch(lambda: ["KO", "KO:PEP"], remote=[lambda q: [SymbolMatch("KO/PEP / X", kind="x")]])
    comp = SymbolCompleter(window.edit, window.search, multi=True, ratios=False)
    write(window, "ko")
    assert [comp.model.index(r, 0).data(comp.SYMBOL_ROLE) for r in range(comp.model.rowCount())] == ["KO"]
    write(window, "s&p")
    assert comp.model.rowCount() == 0


# -- weights: AAPL=40, MSFT=60 -----------------------------------------------------------------------------------
@pytest.fixture
def weights(window):
    return SymbolCompleter(window.edit, window.search, multi=True, ratios=False, weights=True,
                           first=lambda: ["PEP", "AIR.PA"])


def test_a_weight_follows_the_symbol(window, weights):
    write(window, "KO=40, aap")
    weights._chosen("AAPL")
    QTest.keyClicks(window.edit, "60")
    assert window.edit.text() == "KO=40, AAPL=60"
    write(window, "KO=40, pe=60", 9)
    weights._chosen("PEP")
    assert window.edit.text() == "KO=40, PEP=60"  # the number stays with its place
    write(window, "KO=4")
    assert weights._query() == ""  # a number is no symbol
    write(window, "GC=F")
    assert weights._query() == "GC=F"  # and this is no weight


def test_the_dialog_keeps_the_weights_and_starts_with_the_holdings(window, weights):
    write(window, "KO=40; MSFT:30%")
    d = weights.open_dialog()
    QApplication.processEvents()
    assert list(d.chosen) == ["KO", "MSFT"]
    assert [m.symbol for m in d.model.rows][:2] == ["PEP", "AIR.PA"]
    d.pick("KO")
    d.pick("AIR.PA")
    d.use()
    assert window.edit.text() == "MSFT=30%, AIR.PA="
    QTest.keyClicks(window.edit, "70")
    assert window.edit.text() == "MSFT=30%, AIR.PA=70"


def test_holdings_lead_the_suggestions(window, weights):
    write(window, "p")
    assert weights.model.index(0, 0).data(weights.SYMBOL_ROLE) == "PEP"
    write(window, "air")  # not among the search's own symbols
    assert weights.model.index(0, 0).data(weights.SYMBOL_ROLE) == "AIR.PA"


# -- words -------------------------------------------------------------------------------------------------------
PARAMS = [Word("fast", "default 10", "fast=10", 2), Word("slow", "default 30", "slow=30", 2)]


def offered(comp) -> list[str]:
    return [comp.model.index(r, 0).data() for r in range(comp.model.rowCount())] if comp.popup.isVisible() else []


def test_a_word_is_completed_at_the_caret_with_its_value_selected(window):
    comp = WordCompleter(window.edit, lambda: PARAMS, not_after=r"=\S*", once=True, joint=", ")
    write(window, "f, slow=5", 1)
    QTest.keyClicks(window.edit, "a")
    assert offered(comp) == ["fast"]
    QTest.keyClick(comp.popup, Qt.Key.Key_Down)
    QTest.keyClick(comp.popup, Qt.Key.Key_Return)
    assert window.edit.text() == "fast=10, slow=5" and window.edit.selectedText() == "10"
    QTest.keyClicks(window.edit, "12")
    assert window.edit.text() == "fast=12, slow=5" and offered(comp) == []  # a number follows, no name


def test_the_list_button_adds_what_is_not_there_yet(window):
    comp = WordCompleter(window.edit, lambda: PARAMS, not_after=r"=\S*", once=True, joint=", ")
    comp.list_action.trigger()
    assert offered(comp) == ["fast", "slow"]
    comp.popup.clicked.emit(comp.model.index(1, 0))
    assert window.edit.text() == "slow=30"
    comp.popup.hide()
    QTest.keyClick(window.edit, Qt.Key.Key_Down)
    assert offered(comp) == ["fast"]
    comp._chosen("fast")
    assert window.edit.text() == "slow=30, fast=10"
    comp.popup.hide()


def test_a_click_into_the_empty_field_opens_the_list(window):
    comp = WordCompleter(window.edit, lambda: PARAMS, once=True, joint=", ")
    QTest.mouseClick(window.edit, Qt.MouseButton.LeftButton)
    assert offered(comp) == ["fast", "slow"]
    comp.popup.hide()
    window.edit.setText("slow=30")
    QTest.mouseClick(window.edit, Qt.MouseButton.LeftButton)
    assert offered(comp) == []  # it puts the caret there


def test_a_name_with_its_value_already_there_keeps_it(window):
    comp = WordCompleter(window.edit, lambda: PARAMS, not_after=r"=\S*", once=True, joint=", ")
    write(window, "f=7", 1)
    QTest.keyClicks(window.edit, "a")
    comp._chosen("fast")
    assert window.edit.text() == "fast=7"
    comp.popup.hide()


def test_a_field_for_one_word_is_replaced_and_tags_may_have_spaces_and_colons(window):
    tags = [Word("setup:break out"), Word("swing")]
    comp = WordCompleter(window.edit, lambda: tags, ".")
    window.edit.setText("swing")
    comp.show_all()
    comp._chosen("setup:break out")
    assert window.edit.text() == "setup:break out"
    several = QLineEdit("swing, break o", window)
    comp = WordCompleter(several, lambda: tags, "[^,]", once=True, joint=", ")
    comp._edited("")
    assert offered(comp) == ["setup:break out"]
    comp._chosen("setup:break out")
    assert several.text() == "swing, setup:break out"
    comp.popup.hide()
