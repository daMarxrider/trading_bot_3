# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Glass popups for the Liquid theme (#373): menus, the lists of combo boxes and completers,
tooltips, calendar popups and dialogs get the same glass as the panels.

A popup is its own window, so no lens of the main window can reach under it. Instead:

* :class:`LiquidStyle`, a proxy of the app's style, sees every widget once when Qt polishes it
  and hands the popup windows to :class:`PopupGlass` (no filter on every event of the app).
* :class:`PopupGlass` gives such a window a translucent background and watches that window
  alone. When it's shown, moved or resized, the window under it is grabbed (with the backdrop's
  lights where no window of the app is), and :class:`GlassRenderer` draws the glass from that
  image offscreen, with the same shader as the lenses. The popup paints it below its own content.
* Without OpenGL the popup gets a tinted, rounded panel.

A theme with distressed edges (#391, :attr:`Theme.edge`) takes the same path: its popups are
made translucent here too, and :mod:`tradebot.gui.distress` shapes them and paints their sheet.

In the other themes the popups paint as the stylesheet says; only a dropdown's list is widened
to its items (:func:`widen_list`).
"""

from __future__ import annotations

import logging
from dataclasses import replace
from functools import partial

from PyQt6 import sip
from PyQt6.QtCore import QEvent, QObject, QPoint, QPointF, QRect, QRectF, QSize, Qt, QTimer
from PyQt6.QtGui import (
    QColor,
    QCursor,
    QFont,
    QGuiApplication,
    QImage,
    QOffscreenSurface,
    QOpenGLContext,
    QPainter,
    QPainterPath,
    QPen,
)
from PyQt6.QtOpenGL import QOpenGLFramebufferObject
from PyQt6.QtWidgets import (
    QAbstractItemView,
    QApplication,
    QCheckBox,
    QComboBox,
    QGroupBox,
    QHeaderView,
    QMainWindow,
    QProxyStyle,
    QPushButton,
    QStyle,
    QWidget,
)

from tradebot.gui import distress, liquid, springs
from tradebot.gui.theme import qcolor

log = logging.getLogger(__name__)

POPUP_TYPES = (Qt.WindowType.Popup, Qt.WindowType.ToolTip, Qt.WindowType.Dialog,
               Qt.WindowType.Sheet)
MENU_RADIUS, TIP_RADIUS = 12, 8  #: px corner radius of popups, tooltips
DIALOG_RADIUS = 20  #: of a dialog without a title bar; one with a title bar has square corners
MENU_TINT, DIALOG_TINT = 0.62, 0.74  #: darker glass than a panel's, for text on a busy chart
POPUP_FROST = 0.8  #: and frosted, so what's under it doesn't read through the text
FALLBACK_FILL = "#0e1124"  #: a popup without OpenGL
MOVE_MS = 60  #: a moved dialog's glass is drawn again this long after the last move
_ADOPTED = "liquidPopup"  #: property on the popups that have glass
_MADE_CLEAR = "liquidPopupClear"  #: the glass made it translucent (to undo on release)


def popup_kind(widget: QWidget) -> str | None:
    """``"menu"``, ``"tip"`` or ``"dialog"`` for a window that gets glass, else None."""
    if not widget.isWindow() or isinstance(widget, QMainWindow):
        return None
    kind = widget.windowType()
    if kind == Qt.WindowType.ToolTip:
        return "tip"
    if kind == Qt.WindowType.Popup:
        return "menu"
    if kind in (Qt.WindowType.Dialog, Qt.WindowType.Sheet):
        return "dialog"
    return None


def popup_radius(widget: QWidget, kind: str) -> float:
    if kind == "tip":
        return TIP_RADIUS
    if kind == "menu":
        return MENU_RADIUS
    frameless = bool(widget.windowFlags() & Qt.WindowType.FramelessWindowHint)
    return DIALOG_RADIUS if frameless else 0.0


def popup_optics(kind: str, square: bool = False) -> liquid.Optics:
    """Popup glass: darker than a panel's, for reading, and still (no ripples, no swell). A
    ``square`` one (a dialog in the system's frame) has no bevel: its edges are the frame's."""
    base = liquid.Optics()
    alpha = DIALOG_TINT if kind == "dialog" else MENU_TINT
    optics = replace(base, ripple=0.0, frost=POPUP_FROST, tint=(*base.tint[:3], alpha))
    return replace(optics, bevel_depth=0.0, aberration=0.0, rim=0.0) if square else optics


class GlassRenderer:
    """Draws glass into an image, without a window, through one offscreen OpenGL context."""

    def __init__(self):
        self._context: QOpenGLContext | None = None
        self._surface: QOffscreenSurface | None = None
        self._program: liquid.GlassProgram | None = None
        self.failed = False

    def _ready(self) -> bool:
        if self._program is not None:
            return self._context.makeCurrent(self._surface)
        if self.failed or not liquid.gl_available():
            self.failed = True
            return False
        context, surface = QOpenGLContext(), QOffscreenSurface()
        surface.create()
        if not (surface.isValid() and context.create() and context.makeCurrent(surface)):
            self.failed = True
            return False
        program, why = liquid.GlassProgram.build(context)
        if program is None:
            log.warning("no glass popups, the shader didn't build: %s", why)
            context.doneCurrent()
            self.failed = True
            return False
        self._context, self._surface, self._program = context, surface, program
        return True

    def render(self, scene: QImage, size: QSize, glass: liquid.Glass) -> QImage | None:
        """``glass`` drawn from ``scene`` into a ``size`` image (device px), or None without
        OpenGL."""
        if size.isEmpty() or not self._ready():
            return None
        try:
            fbo = QOpenGLFramebufferObject(size)
            fbo.bind()
            self._program.funcs.glViewport(0, 0, size.width(), size.height())
            tex = liquid.make_texture(scene)
            tex.bind(0)
            self._program.draw(glass)
            tex.release()
            tex.destroy()
            image = fbo.toImage()
            fbo.release()
            return image
        except Exception:  # a driver problem must not take the popup down: it gets the plain panel
            log.warning("glass popup failed", exc_info=True)
            self.failed = True
            return None
        finally:
            self._context.doneCurrent()

    def close(self):
        if self._context is not None and self._context.makeCurrent(self._surface):
            self._program = None
            self._context.doneCurrent()


def _set_translucent(widget: QWidget, on: bool):
    created = widget.testAttribute(Qt.WidgetAttribute.WA_WState_Created)
    widget.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, on)
    if not on:  # set along with translucency, and left set by Qt when it's turned off
        widget.setAttribute(Qt.WidgetAttribute.WA_NoSystemBackground, False)
    handle = widget.windowHandle()
    if created and handle is not None and not widget.isVisible():
        # its native window keeps the old format: made again when shown. (QWidget.destroy() is
        # protected, and PyQt refuses it on the popups Qt makes itself: a combo box's list)
        handle.destroy()


class PopupGlass(QObject):
    """Glass under the app's popups while the Liquid theme is on."""

    def __init__(self, theme):
        super().__init__()
        self._theme = theme  #: () -> the theme that styles the app now
        self.renderer = GlassRenderer()
        # by the popup's C++ address: a Python reference to a popup that Qt deletes itself (a combo
        # box's list) would keep its wrapper, and PyQt would hand that wrapper, of the wrong type,
        # to the next widget made at that address
        self._glass: dict[int, tuple[tuple, QImage | None]] = {}
        self._moved: dict[int, QTimer] = {}
        app = QGuiApplication.instance()
        if app is not None:
            app.aboutToQuit.connect(self.renderer.close)

    def adopt(self, widget: QWidget):
        """Give ``widget`` glass if it's a popup window (once)."""
        kind = popup_kind(widget)
        if kind is None or widget.property(_ADOPTED):
            return
        widget.setProperty(_ADOPTED, kind)
        if not widget.testAttribute(Qt.WidgetAttribute.WA_TranslucentBackground):
            widget.setProperty(_MADE_CLEAR, True)
            _set_translucent(widget, True)
        widget.installEventFilter(self)
        if widget.isVisible():  # open as the theme changed: no Show to come
            # later: this runs inside the theme's stylesheet change, the window still in the old
            # theme and without its backdrop
            self._later(widget)

    def release(self, widget: QWidget):
        """Take the glass off ``widget`` again: another theme is on (it is polished again then),
        and with nothing painting under it a translucent popup would come out black."""
        if not widget.property(_ADOPTED):
            return
        widget.setProperty(_ADOPTED, None)
        widget.removeEventFilter(self)
        distress.unframe(widget)
        distress.unshape(widget)
        self._forget(sip.unwrapinstance(widget))
        if widget.property(_MADE_CLEAR):
            widget.setProperty(_MADE_CLEAR, None)
            _set_translucent(widget, False)

    def _forget(self, address: int):
        """Drop a popup's glass once it's hidden: popups hide before they go, and nothing
        listens for ``destroyed`` (a Python slot on it crashed during garbage collection)."""
        self._glass.pop(address, None)
        timer = self._moved.pop(address, None)
        if timer is not None:
            timer.stop()

    def eventFilter(self, obj, event):
        if not isinstance(obj, QWidget):
            return False
        kind = event.type()
        if kind == QEvent.Type.Hide:
            self._forget(sip.unwrapinstance(obj))
            return False
        theme = self._theme()  # None once no theme manager is active (it never raises: see install)
        if theme is None or not (theme.liquid or theme.edge):
            return False
        if theme.edge:
            return self._distress(obj, event, theme)
        if kind == QEvent.Type.Paint:
            self._paint(obj)
        elif kind in (QEvent.Type.Show, QEvent.Type.Resize) and obj.isVisible():
            self._refresh(obj)
        elif kind == QEvent.Type.Move and obj.isVisible():
            self._later(obj)
        return False

    @staticmethod
    def _distress(widget: QWidget, event, theme) -> bool:
        """A popup in a theme with distressed edges: its shape follows its size, its sheet is
        painted under its content, a framed dialog moves by its title strip."""
        popup, kind = widget.property(_ADOPTED), event.type()
        if kind == QEvent.Type.Paint:
            distress.paint(widget, theme, popup)
        elif kind in (QEvent.Type.Show, QEvent.Type.Resize, QEvent.Type.Polish):
            distress.shape(widget, theme.edge, popup)
            if kind == QEvent.Type.Resize:
                distress.place_close(widget)
        elif kind == QEvent.Type.ChildAdded:
            distress.keep_clip_on_top(widget)
        elif kind in (QEvent.Type.MouseButtonPress, QEvent.Type.MouseMove,
                      QEvent.Type.MouseButtonRelease):
            return distress.drag(widget, event)
        return False

    def fit(self, widget: QWidget, theme):
        """An adopted popup in ``theme``: in a distressed one a dialog gets its own title strip
        and an open popup its shape now (a switch between two such themes changes it); in
        another, both come off again."""
        kind = widget.property(_ADOPTED)
        if kind is None:
            return
        if theme.edge:
            if kind == "dialog":
                distress.frame(widget, theme.edge)
            if widget.isVisible():
                distress.shape(widget, theme.edge, kind)
                widget.update()
        else:
            distress.unframe(widget)
            distress.unshape(widget)

    def _later(self, widget: QWidget):
        address = sip.unwrapinstance(widget)
        timer = self._moved.get(address)
        if timer is None:
            timer = self._moved[address] = QTimer(self, singleShot=True, interval=MOVE_MS)
            timer.timeout.connect(partial(self._moved_done, address))
        timer.start()

    def _moved_done(self, address: int):
        if address in self._moved:  # still there: its timer goes when it does
            widget = sip.wrapinstance(address, QWidget)
            if widget.isVisible():
                self._refresh(widget)

    def _refresh(self, widget: QWidget):
        """Draw the glass of ``widget`` again from what is under it now."""
        theme = self._theme()
        if theme is not None and theme.edge:  # open as a distressed theme came on: its shape
            distress.shape(widget, theme.edge, widget.property(_ADOPTED))
            widget.update()
            return
        distress.unshape(widget)  # from a distressed theme to Liquid
        dpr = widget.devicePixelRatioF()
        key = (widget.size().width(), widget.size().height(), dpr,
               widget.mapToGlobal(QPoint(0, 0)).x(), widget.mapToGlobal(QPoint(0, 0)).y())
        address = sip.unwrapinstance(widget)
        if address in self._glass and self._glass[address][0] == key:
            return
        self._glass[address] = (key, self._render(widget, dpr))
        widget.update()

    def _render(self, widget: QWidget, dpr: float) -> QImage | None:
        kind = widget.property(_ADOPTED)
        margin = liquid.MARGIN
        scene = self._behind(widget, margin, dpr)
        size = QSize(round(widget.width() * dpr), round(widget.height() * dpr))
        pointer = widget.mapFromGlobal(QPointF(QCursor.pos()))
        optics = popup_optics(kind, square=popup_radius(widget, kind) == 0)
        glass = liquid.Glass(size=(size.width(), size.height()),
                             origin=(margin * dpr, margin * dpr),
                             tex_size=(scene.width(), scene.height()),
                             light=(pointer.x() * dpr, pointer.y() * dpr),
                             radius=popup_radius(widget, kind) * dpr, dpr=dpr, optics=optics,
                             outside=0.0)
        image = self.renderer.render(scene, size, glass)
        if image is not None:
            image.setDevicePixelRatio(dpr)
        return image

    def _behind(self, widget: QWidget, margin: int, dpr: float) -> QImage:
        """What is under ``widget`` and ``margin`` px around it: the app's window there, the
        backdrop's lights elsewhere."""
        area = QRect(widget.mapToGlobal(QPoint(0, 0)), widget.size())
        area = area.adjusted(-margin, -margin, margin, margin)
        image = QImage(round(area.width() * dpr), round(area.height() * dpr),
                       QImage.Format.Format_ARGB32_Premultiplied)
        image.setDevicePixelRatio(dpr)
        p = QPainter(image)
        liquid.paint_backdrop(p, area.width(), area.height(), [])
        # on Wayland an app doesn't know where its windows are: a dialog would frost the main
        # window's top left wherever it sits, so it frosts the lights alone (#373)
        wayland = QGuiApplication.platformName().startswith("wayland")
        placed = not (wayland and popup_kind(widget) == "dialog")
        below = self._window_below(widget, area) if placed else None
        if below is not None:
            top_left = below.mapToGlobal(QPoint(0, 0))
            local = area.translated(-top_left).intersected(below.rect())
            if not local.isEmpty():
                p.drawPixmap(local.topLeft() + top_left - area.topLeft(), below.grab(local))
        p.end()
        return image

    @staticmethod
    def _window_below(widget: QWidget, area: QRect) -> QWidget | None:
        """The app's window under ``widget``: the one it belongs to, else the active one, else
        any shown window of the app that isn't a popup."""
        parent = widget.parentWidget()
        candidates = [parent.window() if parent is not None else None, QApplication.activeWindow(),
                      *QApplication.topLevelWidgets()]
        for window in candidates:
            if (window is None or window is widget or not window.isVisible()
                    or popup_kind(window) in ("menu", "tip")):
                continue
            if QRect(window.mapToGlobal(QPoint(0, 0)), window.size()).intersects(area):
                return window
        return None

    def _paint(self, widget: QWidget):
        """The glass below whatever the popup paints itself (this runs first)."""
        entry = self._glass.get(sip.unwrapinstance(widget))
        image = entry[1] if entry else None
        kind = widget.property(_ADOPTED)
        radius = popup_radius(widget, kind)
        p = QPainter(widget)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setCompositionMode(QPainter.CompositionMode.CompositionMode_Source)
        p.fillRect(widget.rect(), Qt.GlobalColor.transparent)
        p.setCompositionMode(QPainter.CompositionMode.CompositionMode_SourceOver)
        if radius == 0:  # the system's frame meets it: no see-through edge
            p.fillRect(widget.rect(), QColor(FALLBACK_FILL))
        if image is not None:
            p.drawImage(QPoint(0, 0), image)
        else:
            path = QPainterPath()
            edge = QRectF(widget.rect()).adjusted(0.5, 0.5, -0.5, -0.5)
            path.addRoundedRect(edge, radius, radius)
            p.fillPath(path, QColor(FALLBACK_FILL))
            theme = self._theme()
            p.setPen(QPen(qcolor(theme.panel_border if theme else "#ffffff24"), 1))
            p.drawPath(path)
        p.end()


def widen_list(popup: QWidget) -> None:
    """The open list ``popup`` of a dropdown at least as wide as its widest item, on its screen.
    The list starts at its box's width (``combobox-popup: 0``), and a box narrower than its
    items cut them off with an ellipsis."""
    box = popup.parentWidget()
    if not isinstance(box, QComboBox):
        return
    view = box.view()
    need = view.sizeHintForColumn(box.modelColumn()) + 2 * view.frameWidth()
    need += popup.width() - view.width()  # the frame around the list
    if box.count() > box.maxVisibleItems():  # its scroll bar takes from the items' width
        need += view.verticalScrollBar().sizeHint().width()
    if need <= popup.width():
        return
    screen = popup.screen().availableGeometry()
    rect = QRect(popup.geometry())
    rect.setWidth(min(need, screen.width()))
    if rect.right() > screen.right():
        rect.moveRight(screen.right())
    popup.setGeometry(rect)


class ListWidth(QObject):
    """Widens the open lists of dropdowns as they're shown (:func:`widen_list`), in every theme."""

    def eventFilter(self, obj, event):
        if event.type() == QEvent.Type.Show and isinstance(obj, QWidget):
            try:  # an exception here would abort the app
                widen_list(obj)
            except Exception:
                log.exception("dropdown list width")
        return False


class LiquidStyle(QProxyStyle):
    """The app's own style, plus: every popup window that Qt polishes goes to ``glass`` (Liquid),
    checkboxes are switches (Rune Vibrancy, #376), and a dropdown's list gets as wide as its
    items (every theme)."""

    def __init__(self, key: str, glass: PopupGlass):
        super().__init__(key)
        self.glass = glass
        self.lists = ListWidth(glass)

    def polish(self, target):
        """Qt polishes every widget again when the stylesheet changes: a theme switch puts the
        glass on the popups, or takes it off."""
        result = super().polish(target)
        if isinstance(target, QWidget):
            try:  # an exception here would abort the app
                theme = self.glass._theme()
                if theme is not None and (theme.liquid or theme.edge):
                    self.glass.adopt(target)
                    self.glass.fit(target, theme)
                else:
                    self.glass.release(target)
                _capitals(target, theme)
                if popup_kind(target) == "menu" and isinstance(target.parentWidget(), QComboBox):
                    target.removeEventFilter(self.lists)  # polished again on a theme switch
                    target.installEventFilter(self.lists)
            except Exception:
                log.exception("popup glass: %s", type(target).__name__)
        return result

    def _rune(self):
        theme = self.glass._theme()
        return theme if theme is not None and theme.rune else None

    def drawPrimitive(self, element, option, painter, widget=None):
        theme = self._rune()
        if theme is not None:
            try:  # an exception here would abort the app
                if element == QStyle.PrimitiveElement.PE_IndicatorCheckBox and not isinstance(
                        widget, QAbstractItemView):
                    springs.draw_switch(painter, option, widget, theme)
                    return
                if element in (QStyle.PrimitiveElement.PE_IndicatorItemViewItemCheck,
                               QStyle.PrimitiveElement.PE_IndicatorCheckBox):
                    springs.draw_item_check(painter, option, theme)
                    return
            except Exception:
                log.exception("switch")
        super().drawPrimitive(element, option, painter, widget)

    def pixelMetric(self, metric, option=None, widget=None):
        if self._rune() is not None and isinstance(widget, (QCheckBox, QGroupBox)):
            if metric == QStyle.PixelMetric.PM_IndicatorWidth:
                return springs.SWITCH_W
            if metric == QStyle.PixelMetric.PM_IndicatorHeight:
                return springs.SWITCH_H
            if metric == QStyle.PixelMetric.PM_CheckBoxLabelSpacing:
                return 8
        return super().pixelMetric(metric, option, widget)


#: the labels a theme with :attr:`Theme.caps` sets in capitals, by object name; the navigation's
#: buttons and the tables' headers too
CAPS_NAMES = ("Title", "Brand", "SidebarTitle", "NavGroup", "GroupHead")
_CAPS = "tradebotCaps"  #: property: the widget's capitals are the theme's (to take off again)


def _capitals(widget: QWidget, theme) -> None:
    """Headings, navigation and table headers in capitals in a theme that wants them (a style
    sheet has no text-transform). Only the capitalization is set on the widget's font, so it
    still takes its family and size from the theme."""
    name = widget.objectName()
    if not (name in CAPS_NAMES or (name == "Nav" and isinstance(widget, QPushButton))
            or isinstance(widget, QHeaderView)):
        return
    want = theme is not None and theme.caps
    if not want and not widget.property(_CAPS):
        return  # never set: the widget's font stays its own
    font = QFont()
    font.setCapitalization(QFont.Capitalization.AllUppercase if want
                           else QFont.Capitalization.MixedCase)
    widget.setFont(font)
    widget.setProperty(_CAPS, want or None)


_STYLE_KEY = "tradebot_style"  #: app property: the name of the app's own style


def remember_style() -> None:
    """Note the name of the app's own style while it can still be read: once a stylesheet is set,
    ``app.style()`` is Qt's stylesheet style, which has no name."""
    app = QApplication.instance()
    if app is not None and not app.property(_STYLE_KEY) and app.style().name():
        app.setProperty(_STYLE_KEY, app.style().name())


def install(theme) -> PopupGlass | None:
    """Put :class:`LiquidStyle` in front of the app's style, once per application; ``theme()`` is
    the theme that styles the app now, or None. It must never raise: it runs in an event filter,
    and an exception there aborts the app."""
    app = QApplication.instance()
    if app is None:
        return None
    existing = app.findChild(PopupGlass)
    if existing is not None:
        return existing
    remember_style()
    key = app.property(_STYLE_KEY) or "fusion"
    glass = PopupGlass(theme)
    glass.setParent(app)
    app.setStyle(LiquidStyle(key, glass))  # polishes every widget again, adopting the popups
    return glass
