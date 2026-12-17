# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Dialogs that wait for an answer without window-system modality: the pointer stays free (with
focus following the mouse, a modal dialog pulled it back), the rest of the app stays blocked."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")

from PyQt6.QtCore import Qt, QTimer
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import (
    QApplication,
    QDialog,
    QDialogButtonBox,
    QLineEdit,
    QMessageBox,
    QPushButton,
    QVBoxLayout,
    QWidget,
)

from tradebot.gui import dialogs


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def main(app):
    w = QWidget()
    w.button = QPushButton("main", w)
    w.clicked = []
    w.button.clicked.connect(lambda: w.clicked.append(1))
    w.show()
    yield w
    w.close()
    w.deleteLater()


def _dialog(parent):
    d = QDialog(parent)
    d.field = QLineEdit(d)
    buttons = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel)
    buttons.accepted.connect(d.accept)
    buttons.rejected.connect(d.reject)
    lay = QVBoxLayout(d)
    lay.addWidget(d.field)
    lay.addWidget(buttons)
    return d


def _later(fn):
    QTimer.singleShot(0, fn)


def test_it_waits_for_the_answer_without_being_modal(main):
    d = _dialog(main)
    seen = {}

    def while_open():
        seen["modality"] = d.windowModality()
        seen["modal_widget"] = QApplication.activeModalWidget()
        seen["visible"] = d.isVisible()
        d.accept()

    _later(while_open)
    assert dialogs.exec_dialog(d) == QDialog.DialogCode.Accepted
    assert seen == {"modality": Qt.WindowModality.NonModal, "modal_widget": None, "visible": True}
    d.deleteLater()


def test_the_rest_of_the_app_gets_no_clicks_and_its_keys_go_to_the_dialog(main):
    d = _dialog(main)

    def while_open():
        QTest.mouseClick(main.button, Qt.MouseButton.LeftButton)  # swallowed
        QTest.keyClicks(main.button, "ab")  # typed with the pointer over the main window
        d.field.setFocus()
        seen = (list(main.clicked), d.field.text())
        d.done(0)
        d.seen = seen

    d.field.setFocus()
    _later(while_open)
    assert dialogs.exec_dialog(d) == 0
    assert d.seen[0] == []
    assert d.seen[1] == "ab"
    QTest.mouseClick(main.button, Qt.MouseButton.LeftButton)  # closed: the main window works again
    assert main.clicked == [1]
    d.deleteLater()


def test_the_dialog_itself_and_a_dialog_opened_from_it_get_input(main):
    outer = _dialog(main)
    results = []

    def inner_open():
        inner = _dialog(main)  # parented to the main window, not to the outer dialog

        def type_and_close():
            QTest.keyClicks(inner.field, "x")
            QTest.keyClicks(outer.field, "y")  # the outer dialog waits behind the inner one
            inner.accept()

        _later(type_and_close)
        results.append(dialogs.exec_dialog(inner))
        results.append(inner.field.text())
        QTest.keyClicks(outer.field, "z")  # its turn again
        outer.accept()

    _later(inner_open)
    assert dialogs.exec_dialog(outer) == QDialog.DialogCode.Accepted
    assert results == [QDialog.DialogCode.Accepted, "x"]
    assert outer.field.text() == "z"
    outer.deleteLater()


def test_answered_while_showing_does_not_hang(main):
    d = _dialog(main)
    d.showEvent = lambda _e: d.reject()
    assert dialogs.exec_dialog(d) == QDialog.DialogCode.Rejected
    d.deleteLater()


def test_question_returns_the_button_pressed(main):
    def press_no():
        box = next(w for w in QApplication.topLevelWidgets() if isinstance(w, QMessageBox) and w.isVisible())
        box.button(QMessageBox.StandardButton.No).click()

    _later(press_no)
    assert dialogs.question(main, "Delete", "Delete it?") == QMessageBox.StandardButton.No

    def escape():
        box = next(w for w in QApplication.topLevelWidgets() if isinstance(w, QMessageBox) and w.isVisible())
        QTest.keyClick(box, Qt.Key.Key_Escape)

    _later(escape)
    assert dialogs.question(main, "Delete", "Delete it?") == QMessageBox.StandardButton.No  # Escape: No


def test_get_text_returns_the_text_and_whether_it_was_confirmed(main):
    from PyQt6.QtWidgets import QInputDialog

    def answer(accept):
        def go():
            dlg = next(w for w in QApplication.topLevelWidgets() if isinstance(w, QInputDialog) and w.isVisible())
            assert dlg.textValue() == "start"
            dlg.setTextValue("typed")
            dlg.accept() if accept else dlg.reject()
        return go

    _later(answer(True))
    assert dialogs.get_text(main, "Name", "Name:", text="start") == ("typed", True)
    _later(answer(False))
    assert dialogs.get_text(main, "Name", "Name:", text="start")[1] is False


def test_no_code_calls_a_modal_exec_or_a_static_qt_dialog():
    """Every dialog of the app goes through :mod:`tradebot.gui.dialogs`: a modal ``exec()`` or
    ``QMessageBox.question`` brings the pointer trap back with focus following the mouse."""
    import re
    from pathlib import Path

    gui = Path(dialogs.__file__).parent
    pattern = re.compile(r"\b\w+\.exec\(\)|QMessageBox\.(question|warning|information|critical)\("
                         r"|QInputDialog\.get\w+\(|QColorDialog\.getColor\(|QFileDialog\.get\w+\(")
    found = []
    for path in sorted(gui.glob("*.py")):
        if path.name == "dialogs.py":
            continue
        for n, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            code = line.split("#", 1)[0]
            if pattern.search(code) and "app.exec()" not in code and "menu.exec(" not in code:
                found.append(f"{path.name}:{n}: {line.strip()}")
    assert found == []
