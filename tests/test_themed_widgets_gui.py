# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""What every theme must get right on every page: plots that show the card under them, buttons
on a plot that read in every state, the chart toolbar sized to its tools (#376).

One window per built-in theme with every page opened; the widgets under test are found in it,
not listed, so a plot or a button added later is covered too.
"""

import pytest

QtCore = pytest.importorskip("PyQt6.QtCore")  # conftest has made Qt draw offscreen
QtGui = pytest.importorskip("PyQt6.QtGui")
QtWidgets = pytest.importorskip("PyQt6.QtWidgets")
pg = pytest.importorskip("pyqtgraph")
theme_mod = pytest.importorskip("tradebot.gui.theme")
liquid_popups = pytest.importorskip("tradebot.gui.liquid_popups")
distress = pytest.importorskip("tradebot.gui.distress")

QPoint, QPointF, QRect = QtCore.QPoint, QtCore.QPointF, QtCore.QRect
QColor, QImage, QPainter, QRegion = QtGui.QColor, QtGui.QImage, QtGui.QPainter, QtGui.QRegion
QAbstractButton, QApplication = QtWidgets.QAbstractButton, QtWidgets.QApplication
QAbstractSpinBox, QComboBox, QLineEdit = (QtWidgets.QAbstractSpinBox, QtWidgets.QComboBox,
                                          QtWidgets.QLineEdit)
QFrame, QPushButton, QWidget = QtWidgets.QFrame, QtWidgets.QPushButton, QtWidgets.QWidget
BUILTIN, qcolor = theme_mod.BUILTIN, theme_mod.qcolor

THEMES = list(BUILTIN)


@pytest.fixture(scope="module")
def qapp():
    return QApplication.instance() or QApplication([])


@pytest.fixture(scope="module", params=THEMES)
def window(request, qapp, tmp_path_factory):
    """The main window in one theme, offline, every page opened once (as a user would)."""
    import socket

    import tradebot.economic
    import tradebot.news
    from tradebot.config import Settings
    from tradebot.gui import app as gui
    from tradebot.gui import motion
    from tradebot.gui.theme import ThemeManager

    def offline(*args, **kwargs):
        raise OSError("tests stay offline")

    home = tmp_path_factory.mktemp(f"window-{request.param}")
    with pytest.MonkeyPatch.context() as mp:
        # conftest's offline guards run per test; this window outlives them
        mp.setattr(socket.socket, "connect", offline)
        mp.setattr(gui, "warm_up", lambda engine, symbols: None)
        mp.setattr(gui.ChartView, "load", lambda self: None)
        mp.setattr(tradebot.news, "fetch_news", lambda *a, **k: [])
        mp.setattr(tradebot.news, "fetch_news_report", lambda *a, **k: ([], {}))
        mp.setattr(tradebot.economic, "fetch_feed", lambda: [])
        mp.setattr(motion, "reduced_motion", lambda *a, **k: False)  # not the test machine's bus
        mp.setattr(motion, "watch", lambda on_change: None)
        mp.setenv("TRADEBOT_CONFIG", str(home / "config.toml"))
        mp.setenv("XDG_CONFIG_HOME", str(home / "xdg"))
        win = gui.MainWindow(ThemeManager(user_dir=home / "themes"), request.param,
                             Settings(home / "settings.json"))
        win.resize(1440, 900)
        win.show()
        for nav in _pages(win):
            nav.click()
            qapp.processEvents()
        try:
            yield win
        finally:
            win.close()
            win.deleteLater()
            qapp.processEvents()


def _pages(win) -> list[QPushButton]:
    return [b for b in win.findChildren(QPushButton, "Nav") if b.isCheckable()]


def _open(win, page: str):
    next(b for b in _pages(win) if b.text() == page).click()
    QApplication.processEvents()


def _theme(win):
    return win.themes.current


def _card(t) -> QColor:
    """The colour a card shows: its (maybe translucent) fill over the window background."""
    panel, bg = qcolor(t.panel), QColor(t.bg)
    a = panel.alphaF()
    pairs = ((panel.red(), bg.red()), (panel.green(), bg.green()), (panel.blue(), bg.blue()))
    return QColor(*(round(c * a + b * (1 - a)) for c, b in pairs))


def _render(widget: QWidget, under: QColor) -> QImage:
    """``widget`` as it paints itself over a surface of colour ``under``."""
    image = QImage(widget.size(), QImage.Format.Format_ARGB32)
    image.fill(under)
    painter = QPainter(image)
    # QWidget's render: a plot's own (QGraphicsView's) draws only the scene
    QWidget.render(widget, painter, QPoint(), QRegion(), QWidget.RenderFlag.DrawChildren)
    painter.end()
    return image


def _pixels(image: QImage, rect: QRect, step: int = 3) -> list[QColor]:
    return [image.pixelColor(x, y) for y in range(rect.top(), rect.bottom() + 1, step)
            for x in range(rect.left(), rect.right() + 1, step)]


def _median(colors: list[QColor]) -> QColor:
    def mid(values):
        return sorted(values)[len(values) // 2]

    return QColor(mid([c.red() for c in colors]), mid([c.green() for c in colors]),
                  mid([c.blue() for c in colors]))


def _luminance(c: QColor) -> float:
    def lin(v):
        v /= 255
        return v / 12.92 if v <= 0.03928 else ((v + 0.055) / 1.055) ** 2.4

    return 0.2126 * lin(c.red()) + 0.7152 * lin(c.green()) + 0.0722 * lin(c.blue())


def _contrast(a: QColor, b: QColor) -> float:
    hi, lo = sorted((_luminance(a), _luminance(b)), reverse=True)
    return (hi + 0.05) / (lo + 0.05)


def _distance(a: QColor, b: QColor) -> int:
    return max(abs(a.red() - b.red()), abs(a.green() - b.green()), abs(a.blue() - b.blue()))


def _name(widget: QWidget) -> str:
    chain, w = [], widget
    while w is not None and len(chain) < 4:
        chain.append(type(w).__name__)
        w = w.parentWidget()
    return " < ".join(chain)


# -- plots ---------------------------------------------------------------------------------------


def test_the_window_has_the_plots_this_suite_checks(window):
    # the chart, depth, pairs (3), backtest, evolve, the basket, dividends: if this drops, the
    # window stopped building a page's plot and the checks below lost it without failing
    assert len(window.findChildren(pg.GraphicsView)) >= 15


def test_every_plot_shows_the_card_under_it(window):
    """A plot's background is its card's: the panel's fill, or see-through in a glass theme. A
    plot with neither gets Qt's light-grey default (the Pairs page in Rune Vibrancy and Liquid)."""
    t = _theme(window)
    card = _card(t)
    wrong = []
    for plot in window.findChildren(pg.GraphicsView):
        image = _render(plot, card)
        seen = _median(_pixels(image, image.rect(), step=5))
        if _distance(seen, card) > 24:
            wrong.append(f"{_name(plot)}: {seen.name()} on a {card.name()} card")
    assert not wrong, f"{t.name}: " + "; ".join(wrong)


# -- buttons on a plot ---------------------------------------------------------------------------


def _floating_buttons(win) -> list[QAbstractButton]:
    """Buttons drawn straight onto a plot (the chart's ↕ / log / vol, the backtest's)."""
    views = win.findChildren(pg.GraphicsView)
    return [b for view in views for b in view.findChildren(QAbstractButton)
            if b.parentWidget() is view]


def _states(button: QAbstractButton):
    checks = (False, True) if button.isCheckable() else (False,)
    return [(checked, enabled) for checked in checks for enabled in (True, False)]


def _inner(button: QAbstractButton) -> QRect:
    """The button minus its rounded corners and border, where only fill and label are."""
    inset = max(4, min(button.width(), button.height()) // 4)
    return button.rect().adjusted(inset, inset, -inset, -inset)


def test_buttons_on_a_plot_are_opaque_and_readable_in_every_state(window):
    """On, off, disabled, disabled while on: an opaque fill (a see-through one shows the dates on
    the axis under it) and a label at 3:1 against it."""
    t = _theme(window)
    buttons = _floating_buttons(window)
    assert len(buttons) >= 5  # the chart's three, the backtest's two
    wrong = []
    for button in buttons:
        before = (button.isChecked(), button.isEnabled())
        try:
            for checked, enabled in _states(button):
                button.blockSignals(True)
                button.setChecked(checked)
                button.setEnabled(enabled)
                button.blockSignals(False)
                state = f"{button.text()!r} {'on' if checked else 'off'}"
                state += "" if enabled else " disabled"
                inner = _inner(button)
                over_black = _pixels(_render(button, QColor("black")), inner, step=1)
                over_white = _pixels(_render(button, QColor("white")), inner, step=1)
                if any(_distance(a, b) > 2 for a, b in zip(over_black, over_white, strict=True)):
                    wrong.append(f"{state}: see-through")
                    continue
                # the fill from the button without its label: a label can cover most of the
                # patch (Georgia, the Gazette's serif on Windows), and its median is no fill
                text = button.text()
                button.setText("")
                fill = _median(_pixels(_render(button, QColor("black")), inner, step=1))
                button.setText(text)
                label = max(over_black, key=lambda c: _contrast(c, fill))
                ratio = _contrast(label, fill)
                if ratio < 3.0:
                    wrong.append(f"{state}: label {label.name()} on {fill.name()} is {ratio:.1f}:1")
        finally:
            button.blockSignals(True)
            button.setChecked(before[0])
            button.setEnabled(before[1])
            button.blockSignals(False)
    assert not wrong, f"{t.name}: " + "; ".join(wrong)


# -- the chart's toolbar -------------------------------------------------------------------------


def _toolbar_controls(dock: QFrame) -> list[QWidget]:
    kinds = (QAbstractButton, QComboBox, QLineEdit, QAbstractSpinBox)
    return [w for w in dock.findChildren(QWidget) if isinstance(w, kinds) and w.isVisibleTo(dock)
            and not isinstance(w.parentWidget(), (QLineEdit, QAbstractSpinBox, QComboBox))]


@pytest.mark.parametrize("width", [3000, 1440, 1024])
def test_the_chart_toolbar_fits_its_tools_without_an_empty_band(window, width):
    """Wide enough for one row, the toolbar is one row tall; narrower, it wraps and grows. Never
    a tool cut off, never a band of empty glass under the tools (Liquid on a 4K monitor)."""
    _open(window, "Chart")
    window.resize(width, 900)
    QApplication.processEvents()
    QApplication.processEvents()  # Liquid places its floating glass one event later
    dock = window.findChild(QFrame, "ToolBarDock")
    controls = _toolbar_controls(dock)
    assert controls
    rects = [QRect(c.mapTo(dock, QPoint(0, 0)), c.size()) for c in controls]
    top, bottom = min(r.top() for r in rects), max(r.bottom() for r in rects)
    assert all(dock.rect().contains(r) for r in rects), f"{width}: a tool is cut off"
    band_above, band_below = top, dock.height() - 1 - bottom
    assert band_below <= band_above + 4, f"{width}: {band_below} px empty under the tools"
    if width == 3000:
        row = max(r.height() for r in rects)
        assert bottom - top < 2 * row, "one row fits, but the tools wrapped"


# -- dropdowns -----------------------------------------------------------------------------------


def _dropdowns(win) -> list:
    return [b for b in win.findChildren(QComboBox) if b.isVisible() and b.count()]


def _bring_near_the_corner(box):
    """Moves the window so ``box`` sits near the screen's top left: the test screen is 800 px
    square, and Qt rightly keeps a list that would leave it on it, away from its box."""
    win = box.window()
    win.move(win.pos() - box.mapToGlobal(QPoint(0, 0)) + QPoint(40, 40))
    QApplication.processEvents()


def _list_rect(box) -> QRect:
    """Where the open list of ``box`` is, in global coordinates."""
    box.showPopup()
    QApplication.processEvents()
    popup = box.view().window()
    rect = QRect(popup.mapToGlobal(QPoint(0, 0)), popup.size())
    box.hidePopup()
    return rect


def _dropdowns_on_every_page(win):
    """(page, box) for every dropdown narrower than the test screen (a wider one's list is the
    screen's width, wherever it starts)."""
    for nav in _pages(win):
        nav.click()
        QApplication.processEvents()
        for box in _dropdowns(win):
            if box.width() < box.screen().availableGeometry().width() - 80:
                yield nav.text(), box


def test_every_dropdown_opens_its_list_at_its_box(window):
    """The list starts at the box's left edge and touches or covers the box: under Qt's scaling on
    Wayland it opened two thirds of the way from the window's corner instead."""
    wrong, checked = [], 0
    for page, box in _dropdowns_on_every_page(window):
        _bring_near_the_corner(box)
        at = QRect(box.mapToGlobal(QPoint(0, 0)), box.size())
        listed = _list_rect(box)
        checked += 1
        touches = listed.top() <= at.bottom() + 2 and listed.bottom() >= at.top() - 2
        if abs(listed.left() - at.left()) > 2 or not touches:
            wrong.append(f"{page} {_name(box)}: box {at.getRect()}, list {listed.getRect()}")
    assert checked >= 15  # chart, pairs, calendar, backtest, evolve, bots ...
    assert not wrong, "; ".join(wrong)


def _every_dropdown(win):
    """(page, box) for every dropdown shown on every page, the wide ones too (the theme picker)."""
    for nav in _pages(win):
        nav.click()
        QApplication.processEvents()
        for box in _dropdowns(win):
            yield nav.text().replace("&&", "&"), box


def _label(box) -> str:
    """What the user reads for ``box``: its form label, else its object name, else its text."""
    for w in [box.parentWidget()] if box.parentWidget() else []:
        for label in w.findChildren(QtWidgets.QLabel):
            if label.buddy() is box and label.text():
                return label.text().replace("&", "")
    form = box.parentWidget().layout() if box.parentWidget() else None
    if isinstance(form, QtWidgets.QFormLayout):
        label = form.labelForField(box)
        if label is not None and getattr(label, "text", lambda: "")():
            return label.text().replace("&", "")
    return box.objectName() or box.toolTip()[:40] or repr(box.currentText())


def _open_list(box) -> QWidget:
    """The open list's window of ``box``: Qt's frame around the list, with whatever it paints."""
    box.showPopup()
    QApplication.processEvents()
    QApplication.processEvents()  # the glass of a Liquid popup is drawn on its Show
    return box.view().window()


def _composite(popup: QWidget, under: QColor) -> QImage:
    """``popup`` as the compositor shows it over a surface of colour ``under``: what it leaves
    transparent shows that colour."""
    shot = popup.grab()
    shot.setDevicePixelRatio(1)  # one image pixel per device pixel, at any scale
    image = QImage(shot.size(), QImage.Format.Format_ARGB32)
    image.fill(under)
    p = QPainter(image)
    if not popup.mask().isEmpty():  # grab() ignores the mask; the window shows only what's in it
        dpr = popup.devicePixelRatioF()
        p.setClipRegion(QtGui.QTransform.fromScale(dpr, dpr).map(popup.mask()))
    p.drawPixmap(0, 0, shot)
    p.end()
    return image


def _blend(a: QColor, b: QColor, f: float) -> QColor:
    return QColor(*(round(x * (1 - f) + y * f) for x, y in
                    ((a.red(), b.red()), (a.green(), b.green()), (a.blue(), b.blue()))))


#: one entry per list whose edges were checked: whether it scrolls
EDGES_CHECKED: list[bool] = []


def _list_faults(popup: QWidget, box, t) -> list[str]:
    """What is wrong with the open list ``popup`` of ``box`` in theme ``t``: see-through, a band
    or stripe at its edges, unreadable items."""
    faults = []
    dpr = popup.devicePixelRatioF()
    dark, light = _composite(popup, QColor("black")), _composite(popup, QColor("white"))
    w, h = dark.width(), dark.height()
    corner = round(liquid_popups.MENU_RADIUS * dpr) if popup.property("liquidPopup") else 2
    inside = QRect(corner, corner, w - 2 * corner, h - 2 * corner)
    seen = sum(_distance(a, b) > 8 for a, b in
               zip(_pixels(dark, inside), _pixels(light, inside), strict=True))
    if seen and not t.edge:  # a distressed edge is checked against its outline below
        faults.append(f"see-through ({seen} px show what is under it)")
    view = box.view()
    at = view.mapTo(popup, QPoint(0, 0)) + view.viewport().pos()
    # an item row, plain and then hovered (the current item): the top one in view, so a list
    # that scrolls and a list of one are checked too
    row = view.indexAt(QPoint(1, 1))

    def shots() -> tuple[QImage, QImage]:
        view.selectionModel().clear()
        QApplication.processEvents()
        plain = _composite(popup, QColor("black"))
        view.setCurrentIndex(row)
        QApplication.processEvents()
        return plain, _composite(popup, QColor("black"))

    plain, hovered = shots()
    # the same rows without their text, for the ground under it: the text can cover most of a
    # row's few px (Georgia, the Gazette's serif on Windows), and their median is no ground
    text = box.itemText(row.row())
    box.blockSignals(True)
    try:
        box.setItemText(row.row(), "")
        bare = shots()
    finally:
        box.setItemText(row.row(), text)
        box.blockSignals(False)
    rect = view.visualRect(row).translated(at)
    rect = QRect(round(rect.x() * dpr), round(rect.y() * dpr), round(rect.width() * dpr),
                 round(rect.height() * dpr)).intersected(inside).adjusted(2, 2, -2, -2)
    fill = None
    for what, image, under in (("item", plain, bare[0]), ("hovered item", hovered, bare[1])):
        colours = _pixels(image, rect, step=1)
        ground = _median(_pixels(under, rect, step=1))
        ink = max(colours, key=lambda c: _contrast(c, ground))
        fill = fill or ground
        if _contrast(ink, ground) < 4.5:
            faults.append(f"{what} {row.data()!r}: text {ink.name()} on {ground.name()} is "
                          f"{_contrast(ink, ground):.1f}:1")
    if t.edge:  # a distressed edge (#391): checked against the shape the theme declares
        EDGES_CHECKED.append(box.count() > box.maxVisibleItems())
        return faults + _shape_faults(popup, t, dark, light)
    if popup.property("liquidPopup"):
        return faults  # glass: its edge is the lens's bevel, drawn by the shader
    EDGES_CHECKED.append(box.count() > box.maxVisibleItems())
    # the outermost rows and columns: the list's fill, its border or a blend of the two (an
    # edge on a fractional pixel), never a band or stripe of anything else
    border = _over(t.panel_border, fill)
    allowed = [_blend(fill, border, f / 4) for f in range(5)]
    allowed += [_blend(view_fill, border, f / 4) for view_fill in
                [_over(t.selection, fill)] for f in range(5)]
    band = round(3 * dpr)  # inside, an item's text may start 4 px from the edge
    lines = {"top": [QRect(corner, y, w - 2 * corner, 1) for y in range(band)],
             "bottom": [QRect(corner, h - 1 - y, w - 2 * corner, 1) for y in range(band)],
             "left": [QRect(x, corner, 1, h - 2 * corner) for x in range(band)],
             "right": [QRect(w - 1 - x, corner, 1, h - 2 * corner) for x in range(band)]}
    for side, edge in lines.items():
        # each line's median: a band or stripe fills its line, an item's text only crosses it
        odd = [m for m in (_median(_pixels(dark, line, step=1)) for line in edge)
               if min(_distance(m, a) for a in allowed) > 24]
        if odd:
            faults.append(f"a band at its {side} edge ({odd[0].name()} on a {fill.name()} list)")
    return faults


def _shape_faults(popup: QWidget, t, dark: QImage, light: QImage) -> list[str]:
    """A popup in a theme with distressed edges against its declared outline: opaque everywhere
    well inside it, transparent everywhere well outside it (the edge really is torn), the outline
    itself no rectangle."""
    kind = popup.property("liquidPopup")
    path = distress.outline(t.edge, kind, popup.width(), popup.height())
    dpr = popup.devicePixelRatioF()
    faults, holes, solid, outside = [], 0, 0, 0
    near = [QPointF(dx, dy) for dx in (-1.5, 0, 1.5) for dy in (-1.5, 0, 1.5)]
    for y in range(0, dark.height(), 2):
        for x in range(0, dark.width(), 2):
            at = QPointF((x + 0.5) / dpr, (y + 0.5) / dpr)
            inside = [path.contains(at + d) for d in near]
            shows = _distance(dark.pixelColor(x, y), light.pixelColor(x, y)) > 8
            if all(inside):
                holes += shows
            elif not any(inside):
                outside += 1
                solid += not shows
    if holes:
        faults.append(f"see-through inside its {t.edge} edge ({holes} px)")
    if solid:
        faults.append(f"painted outside its {t.edge} edge ({solid} px)")
    if not outside:
        faults.append(f"no {t.edge} edge: it fills its whole rectangle")
    return faults + _buffer_faults(popup, path, near)


def _buffer_faults(popup: QWidget, path, near) -> list[str]:
    """What the window's own buffer holds outside the outline. The platform may ignore the mask
    (Wayland takes it for input only, as the offscreen platform here does): then this buffer, as
    Qt painted it, is what the compositor shows, and outside the outline it must be clear."""
    buffer = popup.screen().grabWindow(popup.winId()).toImage()
    dpr = buffer.devicePixelRatio()
    painted = 0
    for y in range(0, buffer.height(), 2):
        for x in range(0, buffer.width(), 2):
            at = QPointF((x + 0.5) / dpr, (y + 0.5) / dpr)
            if not any(path.contains(at + d) for d in near):
                painted += buffer.pixelColor(x, y).alpha() > 8
    return [f"its buffer is painted outside the outline ({painted} px)"] if painted else []


def test_every_dropdown_list_is_opaque_edge_clean_and_readable(window):
    """Every dropdown on every page, opened: nothing under it shows through, no band or stripe of
    another colour at its edges (the system palette's white above and below every list, #381),
    its items' text at 4.5:1, the hovered one too, every item whole (a list as narrow as a narrow
    box cut its items off with an ellipsis), the list on the screen."""
    t = _theme(window)
    wrong, checked = [], 0
    EDGES_CHECKED.clear()
    for page, box in _every_dropdown(window):
        _bring_near_the_corner(box)
        popup = _open_list(box)
        try:
            faults = _list_faults(popup, box, t)
            view = box.view()
            need, room = view.sizeHintForColumn(box.modelColumn()), view.viewport().width()
            if need > room:
                faults.append(f"items cut off: they need {need} px, the list shows {room} px")
            at, screen = QRect(popup.mapToGlobal(QPoint(0, 0)), popup.size()), box.screen()
            # (a box wider than the test screen is Qt's to fit: it overshoots by 2 px)
            if box.width() < screen.geometry().width() and not screen.geometry().contains(at):
                faults.append(f"off the screen: {at.getRect()}")
        finally:
            box.hidePopup()
        checked += 1
        wrong += [f"{page} / {_label(box)}: {f}" for f in faults]
    assert checked >= 15
    if not t.liquid:  # the edges are checked on lists that scroll too
        assert any(EDGES_CHECKED) and len(EDGES_CHECKED) == checked
    assert not wrong, f"{t.name}: " + "; ".join(wrong)


# -- text at the smallest window ------------------------------------------------------------------


def _text_field(box) -> QRect:
    """Where a dropdown draws its current text: its width minus padding and arrow."""
    QStyle, QStyleOptionComboBox = QtWidgets.QStyle, QtWidgets.QStyleOptionComboBox
    opt = QStyleOptionComboBox()
    box.initStyleOption(opt)
    return box.style().subControlRect(QStyle.ComplexControl.CC_ComboBox, opt,
                                      QStyle.SubControl.SC_ComboBoxEditField, box)


def _button_chrome(button) -> int:
    """What a button needs beside its text: a check box's box, an icon, a little air (a push
    button may give up some of its padding: its text is centred and still whole)."""
    E = QtWidgets.QStyle.SubElement
    kinds = ((QtWidgets.QCheckBox, QtWidgets.QStyleOptionButton, E.SE_CheckBoxContents),
             (QtWidgets.QRadioButton, QtWidgets.QStyleOptionButton, E.SE_RadioButtonContents))
    for kind, option, element in kinds:
        if isinstance(button, kind):
            opt = option()
            button.initStyleOption(opt)
            inside = button.style().subElementRect(element, opt, button).width()
            icon = 0 if button.icon().isNull() else button.iconSize().width() + 4
            return button.width() - inside + icon
    icon = 0 if button.icon().isNull() else button.iconSize().width() + 4
    return 8 + icon  # a push or tool button: its text clear of the border


def _icon_only(button) -> bool:
    """A button that shows its icon and keeps its text for the tooltip (the drawing tools)."""
    return (isinstance(button, QtWidgets.QToolButton)
            and button.toolButtonStyle() == QtCore.Qt.ToolButtonStyle.ToolButtonIconOnly
            and not button.icon().isNull())


def _cut_text(win) -> list[str]:
    """Visible buttons, dropdowns and one-line labels narrower than their text needs."""
    QLabel = QtWidgets.QLabel
    cut = []
    for w in win.findChildren(QWidget):
        if not w.isVisible() or w.window() is not win:
            continue
        if isinstance(w, QLabel) and not w.wordWrap() and w.text() and not w.pixmap():
            need, text = w.minimumSizeHint().width(), w.text()
        elif isinstance(w, QComboBox):
            text = w.currentText()
            need = w.fontMetrics().horizontalAdvance(text) + w.width() - _text_field(w).width()
        elif isinstance(w, QAbstractButton) and not _icon_only(w):
            text = w.text().replace("&&", "&")
            need = w.fontMetrics().horizontalAdvance(text) + _button_chrome(w)
        else:
            continue
        if text and w.width() + 1 < need:
            cut.append(f"{_name(w)} {text[:30]!r}: {w.width()} < {need}")
    return cut


def test_no_text_is_cut_off_at_the_smallest_window(window):
    """1024x640, the smallest the window gets: every button, dropdown and one-line label on every
    page has the width its text needs."""
    window.resize(1024, 640)
    wrong = []
    for nav in _pages(window):
        nav.click()
        QApplication.processEvents()
        wrong += [f"{nav.text()}: {c}" for c in _cut_text(window)]
    window.resize(1440, 900)
    assert not wrong, "; ".join(wrong)



def test_an_edge_themes_rail_shows_every_page_at_the_smallest_window(window):
    """At 1024x640 a theme with distressed edges (#391) shows every navigation button without
    scrolling the rail: their heavier rules and faces cost height the older themes' rails don't
    have to give (those scroll a little there)."""
    if not _theme(window).edge:
        pytest.skip("the older themes' rails may scroll at 640 px")
    window.resize(1024, 640)
    QApplication.processEvents()
    rail = next(a for a in window.findChildren(QtWidgets.QScrollArea)
                if a.widget() is not None and a.widget().findChildren(QPushButton, "Nav"))
    scrolls = rail.verticalScrollBar().maximum()
    window.resize(1440, 900)
    assert scrolls == 0, f"{_theme(window).name}: the rail scrolls by {scrolls} px"


def test_the_current_pages_icon_shows_on_its_button(window):
    """The icon of the current page's navigation button stands out from that button's fill
    (Extra Edition fills it with ink, the accent, which the icon was drawn in). Checked in the
    themes with distressed edges (#391); a glass theme's translucent fill over its lights defeats
    this simple probe."""
    if not _theme(window).edge:
        pytest.skip("probed in the #391 themes")
    current = next(b for b in _pages(window) if b.isChecked())
    image = current.grab().toImage()
    size = current.iconSize()
    # the icon leads the button, inside its left padding (the text, the same colour as the
    # fill's opposite, starts after it)
    box = QRect(6, (image.height() - size.height()) // 2, size.width() + 6, size.height())
    colours = _pixels(image, box, step=1)
    ground = image.pixelColor(2, image.height() // 2)
    best = max(_contrast(c, ground) for c in colours)
    assert best >= 3.0, f"{_theme(window).name}: icon at {best:.1f}:1 on {ground.name()}"


def _bot_form_at(win, width: int):
    """The Bot tab's grid, with the window ``width`` wide."""
    _open(win, "Bots")
    page = next(w for w in win.findChildren(QWidget) if type(w).__name__ == "_FormPage")
    win.resize(width, 900)
    QApplication.processEvents()
    return page.form


def _used_columns(grid) -> int:
    return len({grid.getItemPosition(i)[1] for i in range(grid.count())})


def test_the_bot_editor_puts_one_pair_per_row_when_narrow_and_two_when_wide(window):
    narrow = _used_columns(_bot_form_at(window, 1024))  # label + field
    wide = _used_columns(_bot_form_at(window, 3000))  # two of each
    window.resize(1440, 900)
    assert (narrow, wide) == (2, 4)



# -- the themes' own colours ---------------------------------------------------------------------


def _over(colour: str, under: QColor) -> QColor:
    """``colour`` (maybe translucent, as the glass themes' fills are) as drawn over ``under``."""
    c = qcolor(colour)
    a = c.alphaF()
    return QColor(*(round(f * a + b * (1 - a)) for f, b in
                    ((c.red(), under.red()), (c.green(), under.green()), (c.blue(), under.blue()))))


def _pairs(t) -> dict[str, tuple[QColor, QColor, float]]:
    """name: (ink, ground, the contrast it needs): 4.5 for text, 3 for figures that also carry a
    triangle and for the accent as a control's colour."""
    card = _card(t)
    return {"text on a card": (_over(t.text, card), card, 4.5),
            "muted text on a card": (_over(t.muted, card), card, 4.5),
            "text in a field": (_over(t.text, card), _over(t.input_bg, card), 4.5),
            "text on a selected row": (_over(t.text, card), _over(t.selection, card), 4.5),
            "text on an accent button": (QColor(t.accent_ink), QColor(t.accent), 4.5),
            "accent on a card": (QColor(t.accent), card, 3.0),
            "up figures": (QColor(t.up), card, 3.0),
            "down figures": (QColor(t.down), card, 3.0)}


#: the themes held to :func:`test_figures_and_notes_read_on_every_ground` (#391); the older ones
#: miss it on their selected rows and are not changed here
READ_ON_EVERY_GROUND = ("extra", "gazette", "phosphor", "neon")


@pytest.mark.parametrize("key", READ_ON_EVERY_GROUND)
def test_figures_and_notes_read_on_every_ground(key):
    """Up, down and warning figures and muted text at 4.5:1 on the window, on a panel and on a
    selected row: they are text, the triangle beside a figure doesn't make it readable."""
    t = BUILTIN[key]
    bg = QColor(t.bg)
    grounds = {"bg": bg, "panel": _over(t.panel, bg), "selection": _over(t.selection, _card(t))}
    weak = [f"{ink} on {name} {_contrast(_over(getattr(t, ink), ground), ground):.1f}:1"
            for ink in ("up", "down", "warn", "muted") for name, ground in grounds.items()
            if _contrast(_over(getattr(t, ink), ground), ground) < 4.5]
    assert not weak, f"{t.name}: " + "; ".join(weak)


@pytest.mark.parametrize("key", THEMES)
def test_every_theme_keeps_its_colour_pairs_readable(key):
    t = BUILTIN[key]
    weak = [f"{name} {_contrast(ink, ground):.1f}:1 < {need}"
            for name, (ink, ground, need) in _pairs(t).items() if _contrast(ink, ground) < need]
    assert not weak, f"{t.name}: " + "; ".join(weak)


# -- the smallest window -------------------------------------------------------------------------


def test_the_window_still_shrinks_to_1024x640_with_every_page_opened(window):
    """No page may need more: a long one-line title or a row of fields that doesn't wrap made
    the window's minimum 1400x703, so a 1024x640 window got no smaller than that."""
    hint = window.minimumSizeHint()
    assert hint.width() <= 1024 and hint.height() <= 640, hint


def test_the_bot_editor_fits_its_pane_at_the_smallest_window(window):
    """Every tab of the editor fits the pane's width, so it never scrolls sideways (a long
    check box on Shared limits made all of it 505 px wide in a 360 px pane)."""
    _bot_form_at(window, 1024)
    tabs = next(w for w in window.findChildren(QtWidgets.QTabWidget)
                if w.tabText(0) == "Bot" and w.isVisible())
    widest = max(tabs.widget(i).minimumSizeHint().width() for i in range(tabs.count()))
    window.resize(1440, 900)
    assert widest <= tabs.width() - 8, f"{widest} px in a {tabs.width()} px editor"


# -- distressed edges (#391) ---------------------------------------------------------------------

EDGE_THEMES = [k for k, t in BUILTIN.items() if t.edge]


def _popups(qapp):
    """One of each popup kind, made and shown: a menu, a tooltip, a dialog, a dropdown's list."""
    menu = QtWidgets.QMenu()
    for i in range(5):
        menu.addAction(f"Item {i}")
    menu.popup(QPoint(40, 40))
    dialog = QtWidgets.QDialog()
    dialog.resize(300, 160)
    # a child that fills the whole window, as a dialog's own bars do: only the mask keeps it
    # inside the outline
    filler = QWidget(dialog, styleSheet="background: #808080;")
    filler.setAttribute(QtCore.Qt.WidgetAttribute.WA_StyledBackground, True)
    dialog.show()
    qapp.processEvents()
    filler.setGeometry(dialog.rect())
    filler.lower()
    holder = QWidget()
    box = QComboBox(holder)
    box.addItems(["1D", "1W", "1M", "3M", "Year to date"])
    holder.show()
    box.showPopup()
    qapp.processEvents()
    QtWidgets.QToolTip.showText(QPoint(60, 60), "A tooltip, long enough to see its edge", holder)
    for _ in range(3):
        qapp.processEvents()
    tip = next(w for w in QApplication.topLevelWidgets()
               if w.isVisible() and w.windowType() == QtCore.Qt.WindowType.ToolTip)
    shown = {"menu": menu, "tip": tip, "dialog": dialog, "dropdown list": box.view().window()}
    return shown, [menu, dialog, holder]


@pytest.mark.parametrize("key", EDGE_THEMES)
def test_every_popup_kind_has_its_themes_distressed_edge(qapp, key, tmp_path):
    """In a theme with distressed edges no popup is a plain rectangle: its window is masked to
    the declared outline, and its painted sheet is opaque inside that outline and transparent
    outside it, at the corners too."""
    from tradebot.gui.theme import ThemeManager

    themes = ThemeManager(user_dir=tmp_path)
    themes.apply(key)
    t = themes.current
    shown, keep = _popups(qapp)
    wrong = []
    try:
        for name, popup in shown.items():
            mask = popup.mask()
            if mask.isEmpty() or mask == QRegion(popup.rect()):
                wrong.append(f"{name}: no mask, a plain rectangle")
            dark, light = _composite(popup, QColor("black")), _composite(popup, QColor("white"))
            wrong += [f"{name}: {f}" for f in _shape_faults(popup, t, dark, light)]
    finally:
        QtWidgets.QToolTip.hideText()
        for w in keep:
            w.close()
        themes.apply("graphite")  # the next tests' popups in a plain theme
        qapp.processEvents()
    assert not wrong, f"{t.name}: " + "; ".join(wrong)


def test_a_popup_takes_its_distressed_shape_off_in_a_plain_theme(qapp, tmp_path):
    """Back in a theme without an edge style the popups are whole rectangles again."""
    from tradebot.gui.theme import ThemeManager

    themes = ThemeManager(user_dir=tmp_path)
    themes.apply(EDGE_THEMES[0])
    menu = QtWidgets.QMenu()
    menu.addAction("Item")
    menu.popup(QPoint(40, 40))
    qapp.processEvents()
    assert not menu.mask().isEmpty()
    themes.apply("paper")
    qapp.processEvents()
    try:
        assert menu.mask().isEmpty()
    finally:
        menu.close()
