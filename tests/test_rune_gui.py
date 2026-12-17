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
    """Its outline came from the border colour, which is translucent in a glass theme: the box
    all but vanished (#376). (Rune draws switches instead, below.)"""
    liquid = BUILTIN["liquid"]
    sheet = theming.stylesheet(liquid)
    outline = sheet.split("QCheckBox::indicator, QRadioButton::indicator {")[1].split("solid ")[1]
    outline = outline.split(";")[0]
    assert _contrast(qcolor(outline), _over(liquid.panel, qcolor(liquid.bg))) >= 3.0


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


@pytest.mark.parametrize("dpr", [1.0, 1.25, 1.5, 2.0])
def test_a_card_paints_the_backdrop_where_it_is_at_any_scale(app, tmp_path, dpr):
    """A card's fill is its part of the root's picture, which is in device pixels. Qt lays the
    picture out by its pixel ratio and applies the ratio to the brush's transform too: scaled or
    moved by a transform, the cards showed it shrunk and tiled (a hard edge across them) or from
    the wrong place on HiDPI (#376). Here the picture is red down and green across, so each card,
    a card in a card and a card scrolled in a scroll area must show the colours of where they are."""
    from PyQt6.QtCore import QPointF
    from PyQt6.QtGui import QLinearGradient, QPainter
    from PyQt6.QtWidgets import QScrollArea

    from tradebot.gui.vibrancy import Shadows

    themes = ThemeManager(user_dir=tmp_path)
    root = GlassBackdrop(themes)
    root.resize(400, 300)
    card = QFrame(root, objectName="Card")
    card.setGeometry(150, 150, 240, 140)
    inner = QFrame(card, objectName="Card")  # depth 2
    inner.setGeometry(40, 40, 120, 60)
    scroll = QScrollArea(root)
    scroll.setGeometry(10, 10, 130, 280)
    scroll.setFrameShape(QFrame.Shape.NoFrame)
    content = QWidget()
    content.resize(110, 600)
    scrolled = QFrame(content, objectName="Card")
    scrolled.setGeometry(0, 300, 110, 200)
    scroll.setWidget(content)
    shadows = Shadows(root, themes)

    def ramp(t, depth):  # the panels' picture; the root's own (depth 0) black, so it can't stand in
        def paint(p):
            p.fillRect(0, 0, 400, 300, QColor(0, 0, 0))
            if depth:
                down = QLinearGradient(QPointF(0, 0), QPointF(0, 300))
                down.setColorAt(0, QColor(0, 0, 0))
                down.setColorAt(1, QColor(255, 0, 0))
                p.fillRect(0, 0, 400, 300, down)
                across = QLinearGradient(QPointF(0, 0), QPointF(400, 0))
                across.setColorAt(0, QColor(0, 0, 0))
                across.setColorAt(1, QColor(0, 255, 0))
                p.setCompositionMode(QPainter.CompositionMode.CompositionMode_Plus)
                p.fillRect(0, 0, 400, 300, across)

        return theming.smooth_image(400, 300, dpr, paint)

    root.tinted_image = ramp
    themes.apply("rune")
    root.show()
    app.processEvents()
    scroll.verticalScrollBar().setValue(250)  # the scrolled card: at y 10 + 300 - 250 = 60
    app.processEvents()
    shot = root.grab().toImage()
    for panel, points in ((card, [(20, y) for y in range(20, 130, 10)] + [(x, 120) for x in range(20, 230, 10)]),
                          (inner, [(x, y) for x in (20, 60, 100) for y in (20, 40)]),
                          (scrolled, [(x, y) for x in (20, 55, 90) for y in range(20, 190, 20)])):
        at = panel.mapTo(root, panel.rect().topLeft())
        for x, y in points:
            rx, ry = at.x() + x, at.y() + y
            c = shot.pixelColor(rx, ry)
            want = (255 * (ry + 0.5) / 300, 255 * (rx + 0.5) / 400)
            assert abs(c.red() - want[0]) <= 3 and abs(c.green() - want[1]) <= 3, (
                panel is card, panel is inner, rx, ry, c.red(), c.green(), want)
    themes.apply("graphite")
    assert not shadows.panels
    root.close()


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


def test_the_spring_overshoots_once_and_settles():
    from tradebot.gui import springs

    values = [springs.spring(i / 100) for i in range(101)]
    assert values[0] == 0 and values[-1] == 1
    assert 1.03 < max(values) < 1.15  # past the end a little, as the sketch's bezier
    assert springs.travel("full")[0] > springs.travel("calm")[0] > springs.travel("off")[0] == 0


@pytest.mark.parametrize("level", ["full", "calm", "off"])
def test_a_switch_knob_travels_as_the_motion_setting_says(app, monkeypatch, level):
    from tradebot.gui import motion, springs

    monkeypatch.setattr(motion, "current", level)
    box = QWidget()
    assert springs.knob_position(box, False, now=0.0) == 0.0  # first drawn: where it is
    assert springs.knob_position(box, True, now=10.0) == (1.0 if level == "off" else 0.0)
    duration = springs.travel(level)[0]
    if duration:
        mid = springs.knob_position(box, True, now=10.0 + duration * 0.5)
        assert 0.3 < mid < 1.2
    assert springs.knob_position(box, True, now=11.0) == 1.0  # arrived


def test_rune_draws_checkboxes_as_switches(app, tmp_path):
    from PyQt6.QtWidgets import QCheckBox

    from tradebot.gui import springs

    assert "QCheckBox::indicator" not in theming.stylesheet(RUNE)  # the style draws them
    assert "QCheckBox::indicator" in theming.stylesheet(BUILTIN["graphite"])
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("rune")
    on, off = QCheckBox("Show volume", checked=True), QCheckBox("Log scale")
    for box in (on, off):
        box.show()
    app.processEvents()
    assert on.sizeHint().width() > springs.SWITCH_W
    accent = qcolor(RUNE.accent)

    def track(box):  # left of the knob when on, right of it when off
        image = box.grab().toImage()
        mid = image.height() // 2
        return image.pixelColor(5, mid), image.pixelColor(springs.SWITCH_W - 5, mid)

    lit, _ = track(on)
    assert abs(lit.blue() - accent.blue()) < 30 and abs(lit.red() - accent.red()) < 30
    _, dark = track(off)
    assert abs(dark.blue() - dark.red()) < 12  # a neutral track, not the accent
    themes.apply("graphite")
    for box in (on, off):
        box.close()


def test_the_segment_knob_goes_to_the_button_picked(app, tmp_path, monkeypatch):
    from tradebot.gui import motion
    from tradebot.gui.dividends import segmented

    monkeypatch.setattr(motion, "current", "off")  # no slide: there at once
    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("rune")
    frame, group = segmented("Month", "Year")
    frame.show()
    app.processEvents()
    knob = frame.findChild(QFrame, "SegmentKnob")
    assert knob.geometry() == group.button(0).geometry()
    group.button(1).setChecked(True)
    assert knob.geometry() == group.button(1).geometry()
    themes.apply("graphite")
    frame.close()


def test_a_card_s_fill_keeps_the_dither(app, tmp_path):
    """A translucent card painted at 8 bits over the dithered lights let through too little of the
    noise: in the chart's card, fades showed as rings again, flat runs over 100 px (#376). The card
    now paints its part of the backdrop with its fill blended in at 16 bits, dithered."""
    from tradebot.gui.vibrancy import Shadows

    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("rune")
    root = theming.GlassBackdrop(themes)
    root.resize(900, 600)
    card = QFrame(root, objectName="Card")
    card.setGeometry(40, 40, 600, 400)
    shadows = Shadows(root, themes)
    root.show()
    app.processEvents()
    assert card.property("tinted") is True
    image = root.grab().toImage()

    def runs(y):
        row = [image.pixelColor(x, y).red() for x in range(60, 620)]
        longest = run = 1
        for a, b in pairwise(row):
            run = run + 1 if a == b else 1
            longest = max(longest, run)
        return longest

    assert max(runs(y) for y in range(80, 420, 40)) < 60  # at 8 bits: 96 to 311
    # where the card is, the fill shows: darker than the lights beside it
    inside, outside = image.pixelColor(600, 100), image.pixelColor(700, 100)
    assert inside.lightness() < outside.lightness()
    themes.apply("graphite")
    assert card.property("tinted") is False
    root.close()
    del shadows


def test_a_page_rescan_finds_the_new_cards_on_that_page(app, tmp_path):
    """A page switch looks only at the page shown, not at every page of the window."""
    from tradebot.gui.vibrancy import Shadows

    themes = ThemeManager(user_dir=tmp_path)
    window = QWidget()
    window.resize(600, 400)
    root = GlassBackdrop(themes, window)
    root.setGeometry(window.rect())
    page, other = QWidget(root), QWidget(root)
    page.setGeometry(0, 0, 600, 400)
    shadows = Shadows(root, themes)
    window.show()
    themes.apply("rune")
    card = QFrame(page, objectName="Card")
    card.setGeometry(100, 100, 200, 100)
    elsewhere = QFrame(other, objectName="Card")
    shadows.rescan(page)
    app.processEvents()
    assert shadows.panels == [card] and elsewhere not in shadows.tinted
    shadows.rescan()  # the whole window, as a theme change does
    assert elsewhere in shadows.panels
    window.close()
