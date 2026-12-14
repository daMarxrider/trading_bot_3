# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Rune Vibrancy (#376): its tokens' contrast over the lights, the shadows under the cards, the
figures font, and the chart's buttons in a glass theme."""

import os
from itertools import pairwise

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")

import pandas as pd
from PyQt6.QtCore import QRect, Qt
from PyQt6.QtGui import QColor
from PyQt6.QtWidgets import QApplication, QFrame, QToolButton, QWidget

from tradebot.gui import theme as theming
from tradebot.gui.theme import BUILTIN, GlassBackdrop, ThemeManager, qcolor

RUNE = BUILTIN["rune"]


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


def _luminance(c: QColor) -> float:
    def channel(v: int) -> float:
        x = v / 255
        return x / 12.92 if x <= 0.04045 else ((x + 0.055) / 1.055) ** 2.4

    return 0.2126 * channel(c.red()) + 0.7152 * channel(c.green()) + 0.0722 * channel(c.blue())


def _contrast(a: QColor, b: QColor) -> float:
    hi, lo = sorted((_luminance(a), _luminance(b)), reverse=True)
    return (hi + 0.05) / (lo + 0.05)


def _over(top: str, under: QColor) -> QColor:
    c = qcolor(top)
    a = c.alphaF()
    return QColor(*(round(a * x + (1 - a) * y) for x, y in
                    ((c.red(), under.red()), (c.green(), under.green()), (c.blue(), under.blue()))))


@pytest.mark.parametrize("light", [None, *RUNE.lights], ids=lambda light: light and light[4])
def test_text_on_a_card_reads_even_over_a_lights_centre(light):
    under = QColor(light[4] if light else RUNE.bg)  # a light is at full strength at its centre
    card = _over(RUNE.panel, under)
    assert _contrast(qcolor(RUNE.text), card) >= 4.5
    assert _contrast(qcolor(RUNE.muted), card) >= 4.5
    for figure in (RUNE.up, RUNE.down):  # with their triangle, but text all the same
        assert _contrast(qcolor(figure), card) >= 4.5, figure


def test_labels_on_the_blue_read():
    assert _contrast(qcolor(RUNE.accent_ink), qcolor(RUNE.accent)) >= 4.5


def test_an_unchecked_box_shows_against_a_card():
    """Its outline came from the border colour, which is translucent in a glass theme and was
    left at 6 % white: the box all but vanished (#376)."""
    sheet = theming.stylesheet(RUNE)
    outline = sheet.split("QCheckBox::indicator, QRadioButton::indicator {")[1].split("solid ")[1]
    outline = outline.split(";")[0]
    assert _contrast(qcolor(outline), _over(RUNE.panel, qcolor(RUNE.bg))) >= 3.0


def test_the_chart_s_buttons_keep_their_fill_in_a_glass_theme(app, tmp_path):
    """The chart's see-through rule cleared its corner buttons too, and their dark label on
    nothing vanished (#376)."""
    import pyqtgraph as pg

    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("rune")
    plot = pg.PlotWidget()
    plot.setStyleSheet(theming.GLASS_VIEW)
    button = QToolButton(plot, text="log", checkable=True, checked=True, objectName="ChartCorner")
    button.setGeometry(10, 10, 40, 24)
    plot.resize(200, 120)
    plot.show()
    app.processEvents()
    shot = button.grab().toImage()
    fill = shot.pixelColor(4, shot.height() // 2)
    accent = qcolor(RUNE.accent)
    assert abs(fill.blue() - accent.blue()) < 40 and abs(fill.red() - accent.red()) < 40
    plot.close()
    themes.apply("graphite")


def test_figures_in_tables_are_set_in_plex_mono_in_rune_only(app, tmp_path):
    from tradebot.gui.common import DataFrameModel

    model = DataFrameModel(pd.DataFrame({"sym": ["A"], "price": [12.5]}))
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("rune")
    font = model.data(model.index(0, 1), Qt.ItemDataRole.FontRole)
    assert font is not None and font.families() == ["IBM Plex Mono"]
    assert model.data(model.index(0, 0), Qt.ItemDataRole.FontRole) is None  # a name: the text font
    themes.apply("graphite")
    assert model.data(model.index(0, 1), Qt.ItemDataRole.FontRole) is None


def test_a_card_casts_a_shadow_that_follows_it(app, tmp_path):
    from tradebot.gui.liquid import SHADOW_DROP
    from tradebot.gui.vibrancy import Shadows

    themes = ThemeManager(user_dir=tmp_path)
    window = QWidget()
    window.resize(600, 400)
    root = GlassBackdrop(themes, window)
    root.setGeometry(window.rect())
    card = QFrame(root, objectName="Card")
    card.setGeometry(100, 100, 200, 100)
    inner = QFrame(card, objectName="Card")  # nested: no shadow of its own
    inner.setGeometry(10, 10, 50, 50)
    shadows = Shadows(root, themes)
    window.show()
    themes.apply("rune")
    app.processEvents()
    app.processEvents()
    assert [r.toRect() for r, _ in shadows.rects()] == [QRect(100, 100, 200, 100)]

    below = (200, 100 + 100 + SHADOW_DROP)  # under the card's bottom edge, outside it
    shaded = root.grab().toImage().pixelColor(*below)
    drawn = root.panel_rects
    root.panel_rects = list
    plain = root.grab().toImage().pixelColor(*below)
    root.panel_rects = drawn
    assert shaded.lightness() < plain.lightness()
    card.move(300, 250)  # the shadow goes with it
    app.processEvents()
    app.processEvents()
    assert [r.toRect() for r, _ in shadows.rects()] == [QRect(300, 250, 200, 100)]
    assert [r.toRect() for r, _ in root.panel_rects()] == [QRect(300, 250, 200, 100)]
    themes.apply("graphite")
    assert root.panel_rects is None and not shadows.panels
    window.close()


def test_soft_gradients_have_no_bands(app):
    """A slow fade at 8 bits is flat runs of one value with steps between: rings that glass bends
    into wavy contours (#376). Drawn deep and cut with noise, no run is long and the mean still
    follows the fade."""
    from PyQt6.QtCore import QPointF
    from PyQt6.QtGui import QLinearGradient

    def paint(p):
        grad = QLinearGradient(QPointF(0, 0), QPointF(600, 0))
        grad.setColorAt(0, QColor(20, 20, 20))
        grad.setColorAt(1, QColor(30, 30, 30))  # 10 steps over 600 px: 60 px flat runs at 8 bits
        p.fillRect(0, 0, 600, 40, grad)

    image = theming.smooth_image(600, 40, 1.0, paint)
    row = [image.pixelColor(x, 20).red() for x in range(600)]
    longest, run = 1, 1
    for a, b in pairwise(row):
        run = run + 1 if a == b else 1
        longest = max(longest, run)
    assert longest < 40  # plain 8 bits: 60
    assert abs(sum(row[:100]) / 100 - 20.8) < 1 and abs(sum(row[-100:]) / 100 - 29.2) < 1
