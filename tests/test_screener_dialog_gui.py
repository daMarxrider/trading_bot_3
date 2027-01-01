# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Screener page with the real symbol field and dialog (#448); test_screener_gui.py uses stand-ins for both."""

import os
from types import SimpleNamespace

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")

from PyQt6.QtCore import Qt
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import QApplication

from tradebot.gui.screener import Named, ScreenerView
from tradebot.gui.symbol_dialog import SymbolContext
from tradebot.gui.theme import ThemeManager
from tradebot.symbols import SymbolSearch

LISTS = {"Main": ["KO", "PEP", "AAPL", "MSFT"], "Coins": ["BTC/USDT", "ETH/USDT"]}


@pytest.fixture
def page(tmp_path):
    QApplication.instance() or QApplication([])
    themes = ThemeManager(user_dir=tmp_path / "themes")
    themes.apply("graphite")
    search = SymbolSearch(lambda: [s for symbols in LISTS.values() for s in symbols], remote=[])
    p = ScreenerView(SimpleNamespace(), themes, search, lambda: LISTS)
    p.symbol_context = SymbolContext(None, None, themes, lambda: LISTS)  # the main window's, for the watchlists
    p.resize(1232, 850)
    p.show()
    yield p
    p.close()
    p.deleteLater()


def test_an_index_and_a_typed_list_become_entries(page):
    QTest.keyClicks(page.add_entry, "dax")
    QTest.keyClick(QApplication.activePopupWidget() or page.add_entry, Qt.Key.Key_Down)
    QTest.keyClick(QApplication.activePopupWidget() or page.add_entry, Qt.Key.Key_Return)
    assert page.entries == ["list:Main", "list:Coins", "index:dax40"] and not page.add_entry.text()
    QTest.keyClicks(page.add_entry, "AAPL, SAP.DE")
    QTest.keyClick(page.add_entry, Qt.Key.Key_Return)
    assert page.entries[3:] == ["AAPL", "SAP.DE"] and not page.add_entry.text()


def test_the_dialog_opens_with_the_entries_and_gives_back_the_selection(page):
    page.entries = [Named("Heat map: world", ("NVDA",)), "list:Main", "AAPL"]
    dialog = page.browse()
    assert dialog.use_btn.text() == "Use 4 symbols", "AAPL is in the watchlist, too"
    dialog.use_btn.click()
    assert page.entries == [Named("Heat map: world", ("NVDA",)), "list:Main", "AAPL"]
    dialog = page.browse()
    dialog.clear_btn.click()
    dialog.reject()
    assert len(page.entries) == 3, "closed without Use: nothing changes"
