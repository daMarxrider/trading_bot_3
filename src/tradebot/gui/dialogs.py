# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Dialogs that wait for an answer without the window system's modality.

``QDialog.exec()`` marks the dialog modal for the window manager. With focus following the mouse
(Hyprland's default, an option in KDE and others), moving the pointer off the dialog activates
the main window, the dialog is pulled back to the front, and Hyprland puts the pointer back in
its middle: the user can't move the pointer away from a dialog. The chart's pickers never had
this, as they are not modal (:class:`tradebot.gui.symbol_dialog.Palette`).

:func:`exec_dialog` waits like ``exec()`` but shows the dialog non-modal. The app's other windows
are kept from input meanwhile by an event filter instead: a click or the wheel there does
nothing, and a key typed while the pointer (and so the focus) is over them goes to the dialog.
The pointer goes wherever the user moves it, and the dialog stays open until it's answered.

The helpers below replace ``QMessageBox.question`` and friends, which call ``exec()`` inside Qt.
"""

from __future__ import annotations

import logging
from pathlib import Path

from PyQt6.QtCore import QEvent, QEventLoop, QObject, Qt
from PyQt6.QtGui import QColor, QKeyEvent
from PyQt6.QtWidgets import (
    QApplication,
    QColorDialog,
    QDialog,
    QFileDialog,
    QInputDialog,
    QMessageBox,
    QWidget,
)

log = logging.getLogger(__name__)

_BLOCKED = frozenset({
    QEvent.Type.MouseButtonPress, QEvent.Type.MouseButtonRelease, QEvent.Type.MouseButtonDblClick,
    QEvent.Type.Wheel, QEvent.Type.ContextMenu, QEvent.Type.TouchBegin, QEvent.Type.TouchUpdate,
    QEvent.Type.TouchEnd, QEvent.Type.Shortcut, QEvent.Type.ShortcutOverride,
})
_KEYS = frozenset({QEvent.Type.KeyPress, QEvent.Type.KeyRelease})

_open: list[_Guard] = []  #: the guards of the dialogs waiting now, innermost last


def _belongs_to(widget: QWidget, dialog: QDialog) -> bool:
    """Whether ``widget`` is in ``dialog``, or in a window opened from it (a combo box's list, a
    menu, a dialog of its own)."""
    window = widget.window()
    while window is not None:
        if window is dialog:
            return True
        parent = window.parentWidget()
        window = parent.window() if parent is not None else None
    return False


class _Guard(QObject):
    """Keeps input away from every window but its dialog's, while that dialog is the innermost
    one waiting."""

    def __init__(self, dialog: QDialog):
        super().__init__(dialog)
        self.dialog = dialog

    def eventFilter(self, obj, event):
        try:  # an exception in an application event filter aborts the app
            kind = event.type()
            if (kind not in _BLOCKED and kind not in _KEYS) or not isinstance(obj, QWidget):
                return False
            if not _open or _open[-1] is not self or _belongs_to(obj, self.dialog):
                return False
            if kind in _KEYS:  # typed with the pointer over the main window: meant for the dialog
                target = self.dialog.focusWidget() or self.dialog
                copy = QKeyEvent(event.type(), event.key(), event.modifiers(), event.text(),
                                 event.isAutoRepeat())
                QApplication.sendEvent(target, copy)
            return True
        except Exception:
            log.exception("dialog input guard")
            return False


def active() -> QDialog | None:
    """The innermost dialog :func:`exec_dialog` is waiting on (what ``activeModalWidget()`` was
    before these dialogs stopped being modal), or None."""
    return _open[-1].dialog if _open else None


def exec_dialog(dialog: QDialog) -> int:
    """Show ``dialog`` and wait until it's closed, as ``dialog.exec()`` does; returns its result.
    Not modal to the window system: see the module's notes."""
    app = QApplication.instance()
    dialog.setWindowModality(Qt.WindowModality.NonModal)
    dialog.setResult(0)
    guard = _Guard(dialog)
    loop = QEventLoop()
    dialog.finished.connect(loop.quit)
    _open.append(guard)
    app.installEventFilter(guard)
    try:
        dialog.show()
        dialog.raise_()
        dialog.activateWindow()
        if dialog.isVisible():  # not answered while it showed
            loop.exec()
    finally:
        app.removeEventFilter(guard)
        _open.remove(guard)
        dialog.finished.disconnect(loop.quit)
        guard.deleteLater()
    return dialog.result()


def ask(box: QMessageBox) -> QMessageBox.StandardButton:
    """``box.exec()``: the button pressed (the escape button's for Escape, ``NoButton`` if the
    box was closed some other way)."""
    exec_dialog(box)
    clicked = box.clickedButton()
    if clicked is None:
        return QMessageBox.StandardButton.NoButton
    return box.standardButton(clicked)


_OK = QMessageBox.StandardButton.Ok


def information(parent, title: str, text: str) -> None:
    """``QMessageBox.information``."""
    ask(QMessageBox(QMessageBox.Icon.Information, title, text, _OK, parent))


def warning(parent, title: str, text: str) -> None:
    """``QMessageBox.warning``."""
    ask(QMessageBox(QMessageBox.Icon.Warning, title, text, _OK, parent))


_YES_NO = QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No


def question(parent, title: str, text: str, buttons: QMessageBox.StandardButton = _YES_NO,
             default: QMessageBox.StandardButton = QMessageBox.StandardButton.NoButton
             ) -> QMessageBox.StandardButton:
    """``QMessageBox.question``: the button pressed."""
    box = QMessageBox(QMessageBox.Icon.Question, title, text, buttons, parent)
    if default != QMessageBox.StandardButton.NoButton:
        box.setDefaultButton(default)
    return ask(box)


def get_text(parent, title: str, label: str, text: str = "") -> tuple[str, bool]:
    """``QInputDialog.getText``: the text and whether it was confirmed."""
    dlg = QInputDialog(parent)
    dlg.setWindowTitle(title)
    dlg.setLabelText(label)
    dlg.setTextValue(text)
    ok = exec_dialog(dlg) == QDialog.DialogCode.Accepted
    return dlg.textValue(), ok


def get_color(initial: QColor, parent, title: str) -> QColor:
    """``QColorDialog.getColor``: the colour, invalid if cancelled."""
    dlg = QColorDialog(initial, parent)
    dlg.setWindowTitle(title)
    return dlg.selectedColor() if exec_dialog(dlg) == QDialog.DialogCode.Accepted else QColor()


def _file_dialog(parent, caption: str, path: str, filter: str, mode) -> str:
    dlg = QFileDialog(parent, caption, "", filter)
    dlg.setAcceptMode(mode)
    if mode == QFileDialog.AcceptMode.AcceptOpen:
        dlg.setFileMode(QFileDialog.FileMode.ExistingFile)
    if path:
        p = Path(path).expanduser()
        if p.is_dir():
            dlg.setDirectory(str(p))
        else:  # a file, or only a name: its folder, with the file picked
            if str(p.parent) not in ("", "."):
                dlg.setDirectory(str(p.parent))
            dlg.selectFile(p.name)
    if exec_dialog(dlg) != QDialog.DialogCode.Accepted or not dlg.selectedFiles():
        return ""
    return dlg.selectedFiles()[0]


def get_open_file_name(parent, caption: str = "", path: str = "",
                       filter: str = "") -> tuple[str, str]:
    """``QFileDialog.getOpenFileName``: the file ("" if cancelled) and the filter."""
    return _file_dialog(parent, caption, path, filter, QFileDialog.AcceptMode.AcceptOpen), filter


def get_save_file_name(parent, caption: str = "", path: str = "",
                       filter: str = "") -> tuple[str, str]:
    """``QFileDialog.getSaveFileName``: the file ("" if cancelled) and the filter."""
    return _file_dialog(parent, caption, path, filter, QFileDialog.AcceptMode.AcceptSave), filter
