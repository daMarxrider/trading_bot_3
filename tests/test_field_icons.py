# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The icon inside a symbol field sits in the text's row, also in tall and touch fields (#226)."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")

from PyQt6.QtWidgets import QApplication, QLineEdit, QToolButton

from tradebot.gui.common import SymbolCompleter
from tradebot.gui.theme import ThemeManager


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.mark.parametrize("theme", ["graphite", "paper"])
@pytest.mark.parametrize("touch", [False, True])
@pytest.mark.parametrize("height", [0, 40, 48])
def test_the_search_icon_is_centred_inside_the_field(app, tmp_path, theme, touch, height):
    before = app.styleSheet()
    ThemeManager(user_dir=tmp_path, touch=touch).apply(theme)
    edit = QLineEdit("AAPL")
    completer = SymbolCompleter(edit, ["AAPL"])
    if height:
        edit.setFixedHeight(height)
    edit.resize(220, edit.sizeHint().height() if not height else height)
    edit.show()
    app.processEvents()
    try:
        [button] = [b for b in edit.findChildren(QToolButton) if b.isVisible()]
        box = button.geometry()
        assert box.top() >= 0 and box.bottom() < edit.height(), f"{box} leaves {edit.size()}"
        assert abs((box.top() + box.height() / 2) - edit.height() / 2) <= 1.5, "centred"
    finally:
        completer.setParent(None)
        edit.close()
        edit.deleteLater()
        app.setStyleSheet(before)
