# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Liquid theme's glass (#373): lenses on the panels, the backdrop and its shadows, the
fallback without OpenGL."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")

from PyQt6.QtCore import QPoint, QRect, QRectF
from PyQt6.QtGui import QColor, QImage, QPainter
from PyQt6.QtWidgets import QApplication, QFrame, QVBoxLayout, QWidget

from tradebot.gui import liquid
from tradebot.gui.theme import BUILTIN, GlassBackdrop, ThemeManager, stylesheet


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


def _window(tmp_path):
    """A window like the app's: the backdrop behind a page with a card holding a card."""
    themes = ThemeManager(user_dir=tmp_path)
    window = QWidget()
    window.resize(600, 400)
    root = GlassBackdrop(themes, window)
    root.setGeometry(window.rect())
    outer = QFrame(root, objectName="Card")
    outer.setGeometry(40, 40, 300, 200)
    inner = QFrame(objectName="Card")
    QVBoxLayout(outer).addWidget(inner)
    controller = liquid.LiquidController(window, root, themes)
    return themes, window, root, outer, inner, controller


def test_liquid_is_a_glass_theme_with_its_own_rules():
    t = BUILTIN["liquid"]
    assert t.liquid and t.glass
    assert 'lensed="true"' in stylesheet(t)
    assert 'lensed="true"' not in stylesheet(BUILTIN["glass"])


def test_crop_stays_inside_the_scene_and_keeps_the_lens_origin():
    crop, origin = liquid.crop_for(QRect(10, 100, 50, 40), QRect(0, 0, 400, 300), 32)
    assert crop == QRect(0, 68, 92, 104)  # clipped on the left, full margin elsewhere
    assert origin == QPoint(10, 32)


def test_trail_ages_mark_dead_ripples_and_empty_slots():
    ages = liquid.trail_ages([0.0, 9.0], now=10.0)
    assert len(ages) == liquid.TRAIL
    assert ages[0] == -1.0  # 10 s old: past its life
    assert ages[1] == pytest.approx(1.0)
    assert set(ages[2:]) == {-1.0}


def _backdrop(panels):
    image = QImage(400, 300, QImage.Format.Format_ARGB32_Premultiplied)
    p = QPainter(image)
    liquid.paint_backdrop(p, 400, 300, panels)
    p.end()
    return image


def test_shadow_falls_below_a_panel_but_never_inside_it(app):
    plain = _backdrop([])
    shaded = _backdrop([(QRectF(100, 100, 150, 80), 20.0)])
    below = (175, 100 + 80 + liquid.SHADOW_DROP)  # just under the bottom edge
    assert QColor(shaded.pixel(*below)).lightness() < QColor(plain.pixel(*below)).lightness()
    assert shaded.pixel(175, 140) == plain.pixel(175, 140)  # inside: the glass shows the lights
    far = (10, 10)
    assert shaded.pixel(*far) == plain.pixel(*far)


def test_no_opengl_keeps_the_tinted_panels(app, tmp_path, monkeypatch):
    monkeypatch.setattr(liquid, "gl_available", lambda: False)
    themes, window, _root, outer, _inner, controller = _window(tmp_path)
    window.show()
    themes.apply("liquid")
    app.processEvents()
    assert controller.panels == [outer]  # the inner card is part of the outer one's glass
    assert controller.lenses == {}
    assert not outer.property("lensed")
    assert controller.scene is not None  # the backdrop and its shadows still are there
    window.close()


def test_lenses_come_and_go_with_the_theme(app, tmp_path):
    if not liquid.gl_available():
        pytest.skip("no OpenGL here")
    themes, window, _root, outer, _inner, controller = _window(tmp_path)
    window.show()
    themes.apply("liquid")
    app.processEvents()
    lens = controller.lenses[outer]
    assert outer.property("lensed") is True
    assert lens.geometry() == outer.rect()
    outer.resize(320, 220)
    assert lens.geometry() == outer.rect()  # follows its panel
    shot = window.grab().toImage()  # the shader built and drew: no fallback
    assert not controller._gl_broken
    assert not shot.isNull()
    themes.apply("graphite")
    app.processEvents()
    assert controller.lenses == {} and controller.panels == []
    assert outer.property("lensed") is False
    window.close()


def test_what_is_under_the_glass_is_painted_into_the_scene(app, tmp_path):
    if not liquid.gl_available():
        pytest.skip("no OpenGL here")
    themes = ThemeManager(user_dir=tmp_path)
    window = QWidget()
    window.resize(600, 400)
    root = GlassBackdrop(themes, window)
    root.setGeometry(window.rect())
    chart = QWidget(root)  # stands in for the chart: a solid red widget under the card
    chart.setGeometry(root.rect())
    chart.setStyleSheet("background: #ff0000;")
    chart.setProperty("underGlass", True)
    card = QFrame(root, objectName="Card")
    card.setGeometry(40, 40, 200, 120)
    controller = liquid.LiquidController(window, root, themes)
    window.show()
    themes.apply("liquid")
    app.processEvents()
    assert controller._paint_sources()
    under = QColor(controller.scene.pixel(140, 100))
    assert under.red() > 200 and under.green() < 40  # the chart, where the card refracts it
    away = (560, 360)  # no lens near it: the backdrop stays as it was
    assert controller.scene.pixel(*away) == controller._base.pixel(*away)
    crop = QRect(0, 0, 300, 220)
    assert controller.version_for(crop) > controller._base_serial
    assert controller.version_for(QRect(500, 300, 50, 50)) == controller._base_serial
    window.close()
