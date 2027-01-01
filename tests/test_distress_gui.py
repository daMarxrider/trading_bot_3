# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Distressed edges (#391): the outline holds still as a popup resizes, the sheets carry their
marks, the painted sheets are bounded, a dialog trades the system's title bar for its own, a
theme can't break on a tile or an edge style that isn't there."""

import json
import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")

from PyQt6.QtCore import QEvent, QPoint, QPointF, QSize, Qt
from PyQt6.QtGui import QColor, QKeyEvent
from PyQt6.QtWidgets import QApplication, QDialog, QLabel, QToolButton, QVBoxLayout

from tradebot.gui import distress
from tradebot.gui.theme import BUILTIN, ThemeManager, stylesheet

EDGES = sorted(distress.STYLES)


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.mark.parametrize("style", EDGES)
def test_a_growing_popup_keeps_the_edge_it_had(style):
    """Seeded by style and kind, walked in pixels from each side's start: a popup 60 px wider
    has the same top edge over its first part, so a resize doesn't reshuffle the tear."""
    small = distress._polygon(style, "menu", 200, 120)
    wide = distress._polygon(style, "menu", 260, 120)
    top = [p for p in small if p[1] < 20 and 40 < p[0] < 150]
    assert top and all(p in wide for p in top)


@pytest.mark.parametrize("style", EDGES)
def test_no_side_folds_back_over_a_corner(style):
    """Every point of the outline lies inside the window and the outline doesn't cross itself
    (an uncut corner made a loop there, its ink a stray fleck outside the sheet)."""
    for w, h in ((120, 80), (300, 200), (90, 30)):
        for kind in ("menu", "tip", "dialog"):
            pts = distress._polygon(style, kind, w, h)
            assert all(0 <= x <= w and 0 <= y <= h for x, y in pts)
            path = distress.outline(style, kind, w, h)
            assert path.simplified().elementCount() <= path.elementCount() + 1


@pytest.mark.parametrize("key", [k for k, t in BUILTIN.items() if t.edge and k != "extra"])
def test_a_sheet_carries_its_styles_marks(app, key):
    """Cracks, scanlines, noise: well inside the outline a good share of the sheet
    differs from the plain paper, and most of it stays paper to read on. 16 levels: Neon's noise
    (its only mark since the crosses went, #391) is fainter than the others' marks."""
    t = BUILTIN[key]
    image = distress.sheet(distress.look(t), "menu", (240, 180), 1.0)
    paper = QColor(t.menu)
    marked = total = 0
    for y in range(30, 150, 2):
        for x in range(30, 210, 2):
            c = image.pixelColor(x, y)
            total += 1
            marked += max(abs(c.red() - paper.red()), abs(c.green() - paper.green()),
                          abs(c.blue() - paper.blue())) > 16
    assert 0.002 < marked / total < 0.6, f"{marked / total:.2%} of the sheet is marked"


@pytest.mark.parametrize("kind, w, h", [("menu", 240, 180), ("dialog", 520, 420), ("tip", 300, 120)])
def test_extra_editions_dots_keep_to_the_top_right_corner(app, kind, w, h):
    """Behind the rows they hid the prices."""
    t = BUILTIN["extra"]
    image = distress.sheet(distress.look(t), kind, (w, h), 1.0)
    paper = QColor(t.menu).lightness()

    def inked(x0, x1, y0, y1):
        return sum(paper - image.pixelColor(x, y).lightness() > 40 for y in range(y0, y1) for x in range(x0, x1))

    top = int(h * 0.12) + 4
    assert inked(16, w - 16, max(top, 16), h - 16) == 0
    assert inked(int(w * 0.8), w - 16, 6, top) > inked(16, int(w * 0.2) + 1, 6, top)


def test_the_painted_sheets_kept_are_bounded(app, monkeypatch):
    monkeypatch.setattr(distress, "SHEET_BYTES", 4 << 20)
    monkeypatch.setattr(distress, "_SHEETS", type(distress._SHEETS)())
    look = distress.look(BUILTIN["extra"])
    for width in range(400, 1400, 50):
        distress.sheet(look, "dialog", (width, 700), 2.0)
    kept = sum(i.sizeInBytes() for i in distress._SHEETS.values())
    assert kept <= 4 << 20 or len(distress._SHEETS) == 1


def test_a_tile_that_cannot_be_written_leaves_the_panels_plain(app, monkeypatch, tmp_path):
    blocked = tmp_path / "file"
    blocked.write_text("not a folder")
    monkeypatch.setenv("XDG_CACHE_HOME", str(blocked))
    t = BUILTIN["gazette"]
    assert distress.tile(t) == ""
    assert "background-image" not in stylesheet(t)


def test_the_tile_is_in_the_users_cache_and_quoted(app, monkeypatch, tmp_path):
    monkeypatch.setenv("XDG_CACHE_HOME", str(tmp_path / "cache dir"))
    qss = stylesheet(BUILTIN["extra"])
    assert f'url("{(tmp_path / "cache dir").as_posix()}' in qss  # forward slashes on Windows too


def test_a_user_theme_with_an_unknown_edge_loads_with_plain_edges(app, tmp_path):
    (tmp_path / "mine.json").write_text(json.dumps({"name": "Mine", "base": "paper",
                                                     "edge": "shredded"}))
    themes = ThemeManager(user_dir=tmp_path)
    assert themes.themes["mine"].edge == ""
    themes.apply("mine")


def _dialog():
    dialog = QDialog()
    dialog.setWindowTitle("Add alert")
    layout = QVBoxLayout(dialog)
    layout.addWidget(QLabel("Notify me when the price moves."))
    return dialog


def test_a_dialog_gets_its_own_title_strip_and_closes_from_it(app, tmp_path):
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("extra")
    dialog = _dialog()
    dialog.show()
    app.processEvents()
    try:
        assert dialog.windowFlags() & Qt.WindowType.FramelessWindowHint
        close = dialog.findChild(QToolButton, "DistressClose")
        assert close is not None and close.isVisible()
        assert distress.title_rect(dialog).contains(close.geometry().center())
        label = dialog.findChild(QLabel)
        assert label.geometry().top() >= distress.title_rect(dialog).bottom()
        close.click()
        app.processEvents()
        assert not dialog.isVisible() and dialog.result() == QDialog.DialogCode.Rejected
    finally:
        dialog.close()
        themes.apply("graphite")


def test_escape_still_closes_a_framed_dialog(app, tmp_path):
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("gazette")
    dialog = _dialog()
    dialog.show()
    app.processEvents()
    try:
        QApplication.sendEvent(dialog, QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_Escape,
                                                 Qt.KeyboardModifier.NoModifier))
        app.processEvents()
        assert not dialog.isVisible()
    finally:
        dialog.close()
        themes.apply("graphite")


def test_the_title_strip_moves_the_dialog(app, tmp_path):
    """Pressing on the strip and moving moves the window (where the platform can't move it
    itself, as offscreen: the app follows the pointer)."""
    from PyQt6.QtGui import QMouseEvent

    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("extra")
    dialog = _dialog()
    dialog.show()
    app.processEvents()
    try:
        start = dialog.pos()
        at = QPointF(distress.title_rect(dialog).center())
        glob = QPointF(dialog.mapToGlobal(at.toPoint()))

        def send(kind, where, buttons):
            QApplication.sendEvent(dialog, QMouseEvent(kind, dialog.mapFromGlobal(where), where,
                                                       Qt.MouseButton.LeftButton, buttons,
                                                       Qt.KeyboardModifier.NoModifier))

        left = Qt.MouseButton.LeftButton
        send(QEvent.Type.MouseButtonPress, glob, left)
        send(QEvent.Type.MouseMove, glob + QPointF(40, 25), left)
        send(QEvent.Type.MouseButtonRelease, glob + QPointF(40, 25), Qt.MouseButton.NoButton)
        assert dialog.pos() - start == QPoint(40, 25)
    finally:
        dialog.close()
        themes.apply("graphite")


def test_a_plain_theme_gives_the_dialog_its_system_frame_back(app, tmp_path):
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("extra")
    dialog = _dialog()
    dialog.show()
    app.processEvents()
    margins = dialog.contentsMargins()
    themes.apply("paper")
    app.processEvents()
    try:
        assert not dialog.windowFlags() & Qt.WindowType.FramelessWindowHint
        assert dialog.findChild(QToolButton, "DistressClose") is None
        assert dialog.contentsMargins().top() < margins.top()
        assert dialog.mask().isEmpty()
    finally:
        dialog.close()


def _press_move_release(dialog, at: QPointF, by: QPointF):
    from PyQt6.QtGui import QMouseEvent

    def send(kind, where, button, buttons):
        QApplication.sendEvent(dialog, QMouseEvent(kind, dialog.mapFromGlobal(where), where,
                                                   button, buttons,
                                                   Qt.KeyboardModifier.NoModifier))

    left, none = Qt.MouseButton.LeftButton, Qt.MouseButton.NoButton
    glob = QPointF(dialog.mapToGlobal(at.toPoint()))
    send(QEvent.Type.MouseButtonPress, glob, left, left)
    send(QEvent.Type.MouseMove, glob + by, none, left)
    send(QEvent.Type.MouseButtonRelease, glob + by, left, none)


def test_a_framed_dialog_resizes_from_its_sides_and_corners(app, tmp_path):
    """Its sides grab within the torn edge's depth: the bottom right corner grows it both ways,
    the left side moves its left edge (where the platform can't resize it itself, as
    offscreen: the app follows the pointer); never below its minimum."""
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("extra")
    dialog = _dialog()
    dialog.resize(360, 220)
    dialog.show()
    app.processEvents()
    try:
        before = dialog.geometry()
        corner = QPointF(dialog.width() - 3, dialog.height() - 3)
        assert distress.edges_at(dialog, corner) == Qt.Edge.RightEdge | Qt.Edge.BottomEdge
        _press_move_release(dialog, corner, QPointF(40, 30))
        assert dialog.size() == before.size() + QSize(40, 30)
        grown = dialog.geometry()
        _press_move_release(dialog, QPointF(3, dialog.height() / 2), QPointF(25, 0))
        assert dialog.geometry().left() == grown.left() + 25
        assert dialog.geometry().right() == grown.right()
        _press_move_release(dialog, QPointF(3, dialog.height() / 2), QPointF(2000, 0))
        assert dialog.width() >= dialog.minimumSizeHint().width()
        assert distress.edges_at(dialog, QPointF(dialog.width() / 2, dialog.height() / 2)) == \
            Qt.Edge(0)
    finally:
        dialog.close()
        themes.apply("graphite")


def test_a_fixed_size_dialog_stays_fixed(app, tmp_path):
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("gazette")
    dialog = _dialog()
    dialog.setFixedSize(300, 180)
    dialog.show()
    app.processEvents()
    try:
        corner = QPointF(dialog.width() - 3, dialog.height() - 3)
        assert distress.edges_at(dialog, corner) == Qt.Edge(0)
    finally:
        dialog.close()
        themes.apply("graphite")
