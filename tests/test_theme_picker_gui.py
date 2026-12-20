# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The grouped theme picker in Settings (as on Android, #391)."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")

from PyQt6.QtWidgets import QApplication, QLabel  # noqa: E402

from tradebot.gui.theme import ThemeManager  # noqa: E402
from tradebot.gui.theme_picker import GROUPS, ThemePicker  # noqa: E402


@pytest.fixture
def themes(tmp_path):
    app = QApplication.instance() or QApplication([])
    yield ThemeManager(user_dir=tmp_path / "themes")
    del app


def test_every_theme_is_a_card_under_its_group(themes):
    picker = ThemePicker(themes, "graphite")
    assert set(picker.cards) == set(themes.themes)
    heads = [label.text() for label in picker.findChildren(QLabel)]
    assert heads == [head for head, _ in GROUPS]  # no user themes: no "Your themes" head
    assert all(picker.cards[k].toolTip() for k in picker.cards)


def test_picking_a_card_ticks_it_alone_and_says_which(themes):
    picker = ThemePicker(themes, "graphite")
    chosen = []
    picker.chosen.connect(chosen.append)
    assert picker.current() == "graphite" and chosen == []  # opening picks nothing
    picker.pick("neon")
    assert chosen == ["neon"] and picker.current() == "neon"
    assert [k for k, c in picker.cards.items() if c.isChecked()] == ["neon"]


def test_a_users_own_theme_gets_its_own_group(themes, tmp_path):
    (tmp_path / "themes").mkdir(exist_ok=True)
    (tmp_path / "themes" / "mine.json").write_text('{"name": "Mine", "base": "graphite"}', "utf-8")
    themes = ThemeManager(user_dir=tmp_path / "themes")
    picker = ThemePicker(themes, "unknown")  # an unknown key ticks the first card
    assert "Your themes" in [label.text() for label in picker.findChildren(QLabel)]
    assert picker.current() == next(iter(picker.cards))


@pytest.mark.parametrize("key", ["graphite", "liquid", "extra", "neon"])
def test_every_card_paints_in_every_theme(themes, key):
    themes.apply(key)
    picker = ThemePicker(themes, key)
    picker.resize(760, picker.sizeHint().height())
    image = picker.grab().toImage()
    assert not image.isNull()
    card = picker.cards["extra"]  # the distressed preview draws its sheet
    assert not card.grab().isNull() and card.width() >= card.minimumSizeHint().width()
