# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Liquid theme's glass (#373): lenses on the panels, the backdrop and its shadows, the
fallback without OpenGL."""

import os
from types import SimpleNamespace

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")

from PyQt6.QtCore import QObject, QPoint, QRect, QRectF, Qt, pyqtSignal
from PyQt6.QtGui import QColor, QImage, QPainter
from PyQt6.QtWidgets import QApplication, QFrame, QVBoxLayout, QWidget

from tradebot.gui import liquid
from tradebot.gui.theme import BUILTIN, GlassBackdrop, ThemeManager, stylesheet


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture(autouse=True)
def _no_system_bus(monkeypatch):
    """The controller asks the desktop about reduced motion: not on the test machine's bus (a
    broken one would hang, one with animations off would make "system" mean calm)."""
    from types import SimpleNamespace

    from tradebot.gui import motion

    monkeypatch.setattr(liquid, "motion", SimpleNamespace(
        DEFAULT=motion.DEFAULT, level=motion.level, reduced_motion=lambda: False,
        watch=lambda on_change: None))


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


@pytest.mark.parametrize("radius", [0.0, 20.0])
def test_shadow_falls_below_a_panel_but_never_inside_it(app, radius):
    plain = _backdrop([])
    shaded = _backdrop([(QRectF(100, 100, 150, 80), radius)])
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


def _chart_under_card(app, tmp_path):
    """A window with a pyqtgraph view (red background, like a chart) under a card."""
    pg = pytest.importorskip("pyqtgraph")
    themes = ThemeManager(user_dir=tmp_path)
    window = QWidget()
    window.resize(600, 400)
    root = GlassBackdrop(themes, window)
    root.setGeometry(window.rect())
    chart = pg.GraphicsView(root)
    chart.setBackground("#ff0000")
    chart.setGeometry(root.rect())
    chart.setProperty("underGlass", True)
    card = QFrame(root, objectName="Card")
    card.setGeometry(40, 40, 200, 120)
    controller = liquid.LiquidController(window, root, themes)
    window.show()
    themes.apply("liquid")
    app.processEvents()
    return window, root, chart, controller


def test_the_window_backdrop_never_shows_the_glass_copy_of_the_chart(app, tmp_path):
    """The chart is drawn over the backdrop with a clear background: a copy of it in the backdrop
    would show through as ghosts of old crosshairs and legends (#373)."""
    if not liquid.gl_available():
        pytest.skip("no OpenGL here")
    window, root, _chart, controller = _chart_under_card(app, tmp_path)
    assert controller._paint_sources()
    painted = QImage(controller.scene.size(), QImage.Format.Format_ARGB32_Premultiplied)
    painted.setDevicePixelRatio(controller.scene.devicePixelRatio())
    p = QPainter(painted)
    root.liquid_painter(p)
    p.end()
    assert QColor(controller.scene.pixel(140, 100)).red() > 200  # the lenses refract the chart …
    assert painted.pixel(140, 100) == controller._base.pixel(140, 100)  # … the window shows none
    window.close()


def test_painting_the_chart_into_the_glass_leaves_its_repaints_alone(app, tmp_path):
    """No paint event goes to the chart's view: one would use up the repaints it has pending on
    screen, and old crosshairs would stay there (#373)."""
    if not liquid.gl_available():
        pytest.skip("no OpenGL here")
    window, _root, chart, controller = _chart_under_card(app, tmp_path)
    seen = []

    class Count(QWidget):
        def eventFilter(self, obj, event):
            if event.type() == event.Type.Paint:
                seen.append(obj)
            return False

    counter = Count()
    chart.viewport().installEventFilter(counter)
    controller._dirty.add(chart)
    assert controller._paint_sources()
    assert seen == []
    window.close()


def test_popups_get_glass_in_liquid_only(app, tmp_path):
    from PyQt6.QtWidgets import QDialog, QMainWindow, QMenu

    from tradebot.gui import liquid_popups

    themes = ThemeManager(user_dir=tmp_path)
    window = QMainWindow()
    window.resize(500, 400)
    window.show()
    assert liquid_popups.popup_kind(window) is None
    assert liquid_popups.popup_kind(QDialog(window)) == "dialog"
    themes.apply("liquid")
    glass = app.findChild(liquid_popups.PopupGlass)
    assert glass is not None
    assert liquid_popups.install(lambda: themes.current) is glass  # once per application
    menu = QMenu(window)
    menu.addAction("Open on chart")
    menu.popup(window.mapToGlobal(window.rect().center()))
    app.processEvents()
    assert menu.property("liquidPopup") == "menu"
    assert menu.testAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
    shot = menu.grab().toImage()
    assert shot.pixelColor(0, 0).alpha() == 0  # round corners: nothing outside them
    middle = shot.pixelColor(shot.width() // 2, shot.height() // 2)
    assert middle.alpha() == 255  # the glass, or without OpenGL the plain panel
    menu.close()
    themes.apply("graphite")
    menu.popup(window.mapToGlobal(window.rect().center()))
    app.processEvents()
    assert menu.grab().toImage().pixelColor(0, 0).alpha() == 255  # the stylesheet's square menu
    menu.close()
    window.close()


def test_glass_motion_follows_the_setting_then_the_system():
    from tradebot.gui import motion

    assert motion.level("system", reduced=False) == "full"
    assert motion.level("system", reduced=True) == "calm"
    assert motion.level("off", reduced=False) == "off"
    assert motion.level("full", reduced=True) == "full"  # asked for: it wins
    assert motion.level("nonsense", reduced=False) == "full"


def test_the_portal_answer_is_unwrapped():
    from tradebot.gui import motion

    class Variant:
        def __init__(self, value):
            self.value = value

        def variant(self):
            return self.value

    assert motion.animations_off(False) is True
    assert motion.animations_off(Variant(Variant(False))) is True  # Read wraps it twice
    assert motion.animations_off(Variant(True)) is False


def test_asking_the_system_never_raises(monkeypatch):
    from tradebot.gui import motion

    def broken():
        raise RuntimeError("no session bus")

    monkeypatch.setattr(motion, "_portal_reduced", broken)
    assert motion.reduced_motion("linux") is False


@pytest.mark.parametrize(
    "case", [("full", True, True), ("calm", True, False), ("off", False, False)])
def test_motion_levels_of_the_pointer(app, tmp_path, monkeypatch, case):
    setting, light, ripples = case  # the light follows the pointer, ripples run behind it
    monkeypatch.setattr(liquid, "gl_available", lambda: False)
    themes, window, _root, _outer, _inner, controller = _window(tmp_path)
    window.show()
    themes.apply("liquid")
    controller.set_motion(setting)
    start = QPoint(controller.cursor)
    inside = window.mapToGlobal(QPoint(300, 200))

    class Cursor:
        @staticmethod
        def pos():
            return inside

    monkeypatch.setattr(liquid, "QCursor", Cursor)
    controller._track_pointer(now=1.0)
    assert (controller.cursor == inside) is light
    assert (controller.cursor == start) is not light
    assert bool(controller.trail) is ripples
    window.close()


class _Lists(QObject):
    """The watchlists, as much as the ticker strip asks of them: one symbol."""

    quoted = pyqtSignal(str)
    changed = pyqtSignal()

    def __init__(self):
        super().__init__()
        self.quotes = {"BTC/USDT": (100.0, 0.01, True)}
        self.selector = SimpleNamespace(currentTextChanged=self.changed)

    def symbols(self):
        return ["BTC/USDT"]

    def load_quote(self, symbol):
        pass


def test_a_tick_tints_its_lens_and_swells_it_only_at_full_motion(app, tmp_path):
    if not liquid.gl_available():
        pytest.skip("no OpenGL here")
    from tradebot.gui.ticker_strip import TickerStrip

    themes, window, root, _outer, _inner, controller = _window(tmp_path)
    lists = _Lists()
    strip = TickerStrip(lists, themes, root)
    strip.setGeometry(20, 300, 500, 40)
    window.show()
    themes.apply("liquid")
    app.processEvents()
    pill = strip.pills[0]
    assert pill.lens() is not None and pill.symbol == "BTC/USDT"
    for setting, swells in (("full", True), ("calm", False)):
        controller.set_motion(setting)
        lists.quoted.emit("BTC/USDT")  # the first price: no tick yet
        lists.quotes["BTC/USDT"] = (lists.quotes["BTC/USDT"][0] + 1, 0.02, True)
        lists.quoted.emit("BTC/USDT")
        assert pill.lens().tint is not None  # up: the up colour
        assert (pill.lens().pulse > 0) is swells
        pill.lens().pulse, pill.lens().tint = 0.0, None
    window.close()


def test_a_shader_that_does_not_build_drops_every_lens(app, tmp_path):
    if not liquid.gl_available():
        pytest.skip("no OpenGL here")
    themes, window, _root, outer, _inner, controller = _window(tmp_path)
    notes = []
    controller.note.connect(notes.append)
    window.show()
    themes.apply("liquid")
    app.processEvents()
    assert controller.lenses
    controller.gl_failed("0:1(1): error: syntax error")
    app.processEvents()
    assert controller.lenses == {} and not outer.property("lensed")  # the tinted panel again
    assert notes == [liquid.NO_GL_NOTE]
    controller.gl_failed("again")
    assert len(notes) == 1  # said once
    window.close()


def test_no_opengl_says_so_once(app, tmp_path, monkeypatch):
    monkeypatch.setattr(liquid, "gl_available", lambda: False)
    themes, window, _root, _outer, _inner, controller = _window(tmp_path)
    notes = []
    controller.note.connect(notes.append)
    themes.apply("liquid")
    themes.apply("graphite")
    themes.apply("liquid")
    assert notes == [liquid.NO_GL_NOTE]
    window.close()


def test_a_popup_leaves_nothing_behind_once_hidden_and_deleted(app, tmp_path):
    """Its glass goes when it hides; nothing listens for it being destroyed (a Python slot on
    ``destroyed`` crashed during garbage collection), and deleting it is safe (#373)."""
    import gc

    from PyQt6 import sip
    from PyQt6.QtWidgets import QMainWindow, QMenu

    from tradebot.gui import liquid_popups

    themes = ThemeManager(user_dir=tmp_path)
    window = QMainWindow()
    window.resize(400, 300)
    window.show()
    themes.apply("liquid")
    glass = app.findChild(liquid_popups.PopupGlass)
    menu = QMenu(window)
    menu.addAction("Remove")
    menu.popup(window.mapToGlobal(window.rect().center()))
    app.processEvents()
    address = sip.unwrapinstance(menu)
    assert address in glass._glass  # its glass, while it shows
    menu.close()
    app.processEvents()
    assert address not in glass._glass
    menu.deleteLater()
    app.processEvents()
    gc.collect()
    themes.apply("graphite")
    window.close()


def test_the_popup_filter_never_raises_without_an_active_theme(app, tmp_path):
    """An exception in an event filter aborts the app (#373): no active manager is "not Liquid"."""
    from PyQt6.QtCore import QEvent
    from PyQt6.QtWidgets import QMenu

    from tradebot.gui import liquid_popups

    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("liquid")
    glass = app.findChild(liquid_popups.PopupGlass)
    menu = QMenu()
    ThemeManager.active = None
    try:
        for kind in (QEvent.Type.Show, QEvent.Type.Paint, QEvent.Type.Move, QEvent.Type.Hide):
            assert glass.eventFilter(menu, QEvent(kind)) is False
    finally:
        ThemeManager.active = themes
        themes.apply("graphite")


def test_popups_lose_the_glass_with_the_theme(app, tmp_path):
    """Back in another theme, a dialog is painted again: translucent with no glass under it, it
    came out black (#373)."""
    from PyQt6.QtWidgets import QDialog

    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("liquid")
    dialog = QDialog()
    dialog.resize(200, 120)
    dialog.show()
    app.processEvents()
    assert dialog.property("liquidPopup") == "dialog"
    dialog.hide()
    t = themes.apply("graphite")
    dialog.show()
    app.processEvents()
    assert not dialog.property("liquidPopup")
    assert not dialog.testAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
    assert dialog.grab().toImage().pixelColor(1, 1).name() == QColor(t.bg).name()
    later = QDialog()  # made after the switch: never adopted
    later.show()
    app.processEvents()
    assert not later.property("liquidPopup")
    dialog.close()
    later.close()


@pytest.mark.parametrize(
    "order", [("graphite", "liquid", "graphite"), ("liquid", "graphite", "liquid")])
def test_switching_theme_after_a_combo_list_was_open(app, tmp_path, order):
    """A combo box's list is a window Qt makes itself: taking its native window down must not
    go through QWidget.destroy(), which PyQt refuses there; that aborted the app (#373)."""
    from PyQt6.QtWidgets import QComboBox, QDateEdit

    themes = ThemeManager(user_dir=tmp_path)
    themes.apply(order[0])
    window = QWidget()
    combo = QComboBox(window)
    combo.addItems(["Graphite", "Liquid"])
    date = QDateEdit(window, calendarPopup=True)
    date.move(0, 40)
    window.show()
    for picker in (combo, date):
        picker.showPopup() if picker is combo else date.calendarWidget().window().show()
        app.processEvents()
        combo.hidePopup()
        date.calendarWidget().window().hide()
        app.processEvents()
    for key in order[1:]:
        themes.apply(key)  # adopts or releases both lists: no abort, no exception
        app.processEvents()
    combo.showPopup()
    app.processEvents()
    view = combo.view().window()
    liquid_now = themes.current.liquid
    assert bool(view.property("liquidPopup")) is liquid_now
    assert view.testAttribute(Qt.WidgetAttribute.WA_TranslucentBackground) is liquid_now
    combo.hidePopup()
    themes.apply("graphite")
    window.close()


def test_a_dialog_open_as_liquid_comes_on_gets_its_glass(app, tmp_path):
    from PyQt6 import sip
    from PyQt6.QtWidgets import QDialog

    from tradebot.gui import liquid_popups

    themes = ThemeManager(user_dir=tmp_path)
    themes.apply("graphite")
    dialog = QDialog()
    dialog.resize(220, 140)
    dialog.show()
    app.processEvents()
    themes.apply("liquid")
    from PyQt6.QtTest import QTest

    QTest.qWait(liquid_popups.MOVE_MS + 60)  # after the theme is in, so it frosts the new one
    glass = app.findChild(liquid_popups.PopupGlass)
    assert dialog.property("liquidPopup") == "dialog"
    assert sip.unwrapinstance(dialog) in glass._glass  # rendered, not left for its next move
    if liquid.gl_available():
        assert glass._glass[sip.unwrapinstance(dialog)][1] is not None  # glass, not the plain fill
    dialog.close()
    themes.apply("graphite")


def test_a_panel_smaller_than_a_shadows_corners_still_casts_one(app):
    plain = _backdrop([])
    shaded = _backdrop([(QRectF(100, 100, 20, 12), 6.0)])
    below = (110, 100 + 12 + liquid.SHADOW_DROP)
    assert QColor(shaded.pixel(*below)).lightness() < QColor(plain.pixel(*below)).lightness()
    assert shaded.pixel(110, 106) == plain.pixel(110, 106)


def test_a_panel_qt_deleted_is_never_touched_again(app, tmp_path):
    """Between two ticks: a slot (the motion setting, a theme switch) must not reach a lens or a
    panel that Qt has deleted; that raised in a slot, which aborts the app (#373)."""
    from PyQt6 import sip

    themes, window, _root, outer, _inner, controller = _window(tmp_path)
    window.show()
    themes.apply("liquid")
    app.processEvents()
    sip.delete(outer)  # in C++, with its lens, and no tick since
    controller.set_motion("calm")
    controller._free_textures()
    themes.apply("graphite")
    assert not controller.panels and not controller.lenses
    window.close()


def test_the_tick_draws_on_a_shown_window_and_rests_on_a_hidden_one(app, tmp_path):
    if not liquid.gl_available():
        pytest.skip("no OpenGL here")
    themes, window, _root, outer, _inner, controller = _window(tmp_path)
    window.show()
    themes.apply("liquid")
    app.processEvents()
    lens = controller.lenses[outer]
    lens.pulse = 1.0
    controller._tick()
    assert 0 < lens.pulse < 1.0  # the swell fades
    assert controller.timer.interval() == liquid.ACTIVE_MS  # while anything moves
    shot = lens.grabFramebuffer()
    middle = shot.pixelColor(shot.width() // 2, shot.height() // 2)
    assert middle.alpha() == 255 and middle.lightness() < 128  # tinted glass, drawn
    window.showMinimized()
    window.hide()
    controller._tick()
    assert controller.timer.interval() == liquid.IDLE_MS  # nothing to draw
    themes.apply("graphite")
    window.close()


def test_a_ticks_tint_ends_even_when_nothing_moves(app, tmp_path):
    """At calm and off nothing else repaints a lens: the end of the tint has to (#373)."""
    if not liquid.gl_available():
        pytest.skip("no OpenGL here")
    from PyQt6.QtTest import QTest

    from tradebot.gui.ticker_strip import TINT_MS, TickerStrip

    themes, window, root, _outer, _inner, controller = _window(tmp_path)
    strip = TickerStrip(_Lists(), themes, root)
    strip.setGeometry(20, 300, 500, 40)
    window.show()
    themes.apply("liquid")
    controller.set_motion("off")
    app.processEvents()
    pill = strip.pills[0]
    strip._tick(pill, 1)
    QTest.qWait(TINT_MS // 2)
    strip._tick(pill, -1)  # a second tick: its tint gets the whole time again
    QTest.qWait(TINT_MS // 2 + 50)
    assert pill.lens().tint is not None
    painted = []
    pill.lens().update = lambda: painted.append(1)
    QTest.qWait(TINT_MS // 2 + 50)
    assert pill.lens().tint is None and pill.price.styleSheet() == ""
    assert painted  # and it is drawn without the tint
    themes.apply("graphite")
    window.close()



def test_overlapping_areas_become_disjoint_rectangles_covering_the_same():
    areas = [QRect(0, 0, 100, 20), QRect(0, 0, 20, 100), QRect(10, 10, 30, 30), QRect(200, 0, 5, 5),
             QRect(50, 50, 0, 0)]
    parts = liquid.disjoint(areas)
    covered = {(x, y) for r in areas for x in range(r.left(), r.right() + 1)
               for y in range(r.top(), r.bottom() + 1)}
    cells = [(x, y) for r in parts for x in range(r.left(), r.right() + 1)
             for y in range(r.top(), r.bottom() + 1)]
    assert len(cells) == len(set(cells))  # no pixel twice
    assert set(cells) == covered
    assert len(parts) <= 4


def test_framed_dialogs_get_glass_without_a_lit_rim():
    from tradebot.gui import liquid_popups

    assert liquid_popups.popup_optics("dialog", square=True).rim == 0
    assert liquid_popups.popup_optics("dialog").rim == 1
    assert liquid_popups.popup_optics("menu").rim == 1


def test_opengl_surfaces_ask_for_8_bit_colour():
    """Asked for nothing, Wayland's drivers gave 16-bit colour (5-6-5), and with a lens in the
    window every fade showed rings 8 shades apart (#376)."""
    from PyQt6.QtGui import QSurfaceFormat

    from tradebot.gui import liquid

    before = QSurfaceFormat.defaultFormat()
    try:
        liquid.use_true_colour()
        fmt = QSurfaceFormat.defaultFormat()
        assert (fmt.redBufferSize(), fmt.greenBufferSize(), fmt.blueBufferSize()) == (8, 8, 8)
    finally:
        QSurfaceFormat.setDefaultFormat(before)


def test_a_page_rescan_adopts_the_new_panels_on_that_page(app, tmp_path, monkeypatch):
    """A page switch looks only at the page shown, not at every page of the window."""
    monkeypatch.setattr(liquid, "gl_available", lambda: False)
    themes, window, root, outer, _inner, controller = _window(tmp_path)
    window.show()
    themes.apply("liquid")
    app.processEvents()
    page, other = QWidget(root), QWidget(root)
    card = QFrame(page, objectName="Card")
    elsewhere = QFrame(other, objectName="Card")
    controller.rescan(page)
    assert controller.panels == [outer, card]
    controller.rescan()
    assert elsewhere in controller.panels
    window.close()
