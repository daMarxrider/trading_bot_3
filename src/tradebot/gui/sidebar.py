# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Collapsible sidebar at the right of the chart (#41), with one page per category.

A strip at the right edge holds the toggle on top (» collapses the sidebar to the right, « expands it) and
one button per category below it; the open category's page sits to the left of the strip. A new category
is one :meth:`ChartSidebar.add_category` call. Open/closed, the category and the width are remembered in
settings.json, under ``name`` for a sidebar of another page (the Heat map's list, #439). The left edge drags the width (#437).
"""

from __future__ import annotations

from PyQt6.QtCore import QEvent, QSize, Qt, pyqtSignal
from PyQt6.QtGui import QPainter
from PyQt6.QtWidgets import QButtonGroup, QFrame, QHBoxLayout, QLabel, QStackedWidget, QToolButton, QVBoxLayout, QWidget

from tradebot.config import Settings
from tradebot.gui.icons import PATHS, bind_icon
from tradebot.gui.theme import qcolor

PANEL_WIDTH = 340
MIN_WIDTH = 260
MIN_CHART = 420  #: px a drag always leaves to the chart, its drawing rail included


class _Panel(QWidget):
    """The open page's place: as wide as was asked for, narrower where the window has no room."""

    def __init__(self):
        super().__init__(objectName="SidebarPanel")
        self.room = 10_000  # until the window is known
        self.set_width(PANEL_WIDTH)

    def set_width(self, width: int):
        self.wanted = width
        self._fit()

    def set_room(self, room: int):
        """The most it may take of the window as it is now."""
        if room != self.room:
            self.room = room
            self._fit()

    def _fit(self):
        self.setFixedWidth(max(MIN_WIDTH, min(self.wanted, self.room)))
        self.updateGeometry()

    def sizeHint(self) -> QSize:
        return QSize(self.minimumWidth(), super().sizeHint().height())


class _Grip(QWidget):
    """The sidebar's left edge: drag it, or use the arrow keys; a double click takes the default width back."""

    def __init__(self, sidebar: ChartSidebar, touch: bool):
        super().__init__(sidebar)
        self.sidebar = sidebar
        self.setFixedWidth(14 if touch else 8)
        self.setCursor(Qt.CursorShape.SplitHCursor)
        self.setToolTip("Drag to resize · double-click to reset")
        self.setAccessibleName("Width of the sidebar")
        self.setFocusPolicy(Qt.FocusPolicy.TabFocus)
        self._from: tuple[float, int] | None = None  # where the drag began, and the width then

    def mousePressEvent(self, event):
        if event.button() == Qt.MouseButton.LeftButton:
            self._from = event.globalPosition().x(), self.sidebar.panel.width()
            self.update()

    def mouseMoveEvent(self, event):
        if self._from:
            self.sidebar.set_width(self._from[1] + round(self._from[0] - event.globalPosition().x()))

    def mouseReleaseEvent(self, event):
        if self._from:
            self._from = None
            self.sidebar.save_width()
            self.update()

    def mouseDoubleClickEvent(self, event):
        self._from = None
        self.sidebar.reset_width()

    def keyPressEvent(self, event):
        step = {Qt.Key.Key_Left: 20, Qt.Key.Key_Right: -20}.get(event.key())
        if step is None:
            super().keyPressEvent(event)
            return
        self.sidebar.set_width(self.sidebar.panel.width() + step)
        self.sidebar.save_width()

    def enterEvent(self, event):
        self.update()

    def leaveEvent(self, event):
        self.update()

    def focusInEvent(self, event):
        super().focusInEvent(event)
        self.update()

    def focusOutEvent(self, event):
        super().focusOutEvent(event)
        self.update()

    def paintEvent(self, event):
        if self.sidebar.themes is not None and (self._from or self.underMouse() or self.hasFocus()):
            p = QPainter(self)
            p.fillRect(0, 0, 2, self.height(), qcolor(self.sidebar.themes.current.accent))
            p.end()


class ChartSidebar(QFrame):
    #: a category's page became visible (opened, or switched to while open): the key
    shown = pyqtSignal(str)
    opened = pyqtSignal(bool)  #: open or collapsed, by the toggle or a category button
    resized = pyqtSignal()  #: another width, dragged at the edge

    def __init__(self, settings: Settings | None = None, touch: bool = False, parent=None, themes=None,
                 name: str = "chart.sidebar", spare: int = MIN_CHART):
        super().__init__(parent, objectName="ChartSidebar")
        self.open_key, self.category_key, self.width_key = f"{name}.open", f"{name}.category", f"{name}.width"
        self.settings = settings
        self.spare = spare  # px a drag always leaves to what is beside it
        self.themes = themes  # with a theme manager the buttons get drawn icons, otherwise plain text (#191)
        self.keys: list[str] = []
        self.button_size = 52 if touch else 42  # the strip's square buttons; finger-sized in touch mode
        self.toggle = QToolButton(objectName="SidebarToggle", toolTip="Hide the sidebar")
        self._square(self.toggle)
        self.toggle.clicked.connect(lambda: self.set_open(not self.is_open))
        self.group = QButtonGroup(self)
        self.title = QLabel(objectName="SidebarTitle")
        self.pages = QStackedWidget()

        self.strip = QVBoxLayout()
        self.strip.setContentsMargins(4, 6, 4, 6)
        self.strip.setSpacing(4)
        self.strip.addWidget(self.toggle)
        self.strip.addStretch()
        self.panel = _Panel()
        saved = settings.get(self.width_key) if settings else None
        if isinstance(saved, int) and not isinstance(saved, bool):
            self.panel.set_width(max(MIN_WIDTH, min(saved, 2000)))
        panel = QVBoxLayout(self.panel)
        panel.setContentsMargins(12, 10, 6, 10)
        panel.addWidget(self.title)
        panel.addWidget(self.pages, 1)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        lay.addWidget(self.panel)
        lay.addLayout(self.strip)
        self.grip = _Grip(self, touch)
        self._open = bool(settings.get(self.open_key, True)) if settings else True
        self._apply()

    def add_category(self, key: str, icon: str, name: str, page: QWidget):
        drawn = self.themes is not None and icon in PATHS
        btn = QToolButton(text="" if drawn else icon, objectName="SidebarTab", checkable=True, toolTip=name)
        if drawn:
            bind_icon(btn, icon, self.themes, off="muted", on="accent", size=20)
        self._square(btn)
        btn.clicked.connect(lambda: self.show_category(key))
        self.group.addButton(btn)
        self.strip.insertWidget(len(self.keys) + 1, btn)  # below the toggle, in the order added
        self.keys.append(key)
        page.setProperty("sidebar_name", name)
        self.pages.addWidget(page)
        saved = self.settings.get(self.category_key) if self.settings else None
        if len(self.keys) == 1 or key == saved:
            self._select(key)

    @property
    def is_open(self) -> bool:
        return self._open

    @property
    def current(self) -> str | None:
        return self.keys[self.pages.currentIndex()] if self.keys else None

    def set_open(self, on: bool):
        self._open = on
        if self.settings:
            self.settings.set(self.open_key, on)
        self._apply()
        self.opened.emit(on)
        if on and self.current:
            self.shown.emit(self.current)

    def set_width(self, width: int):
        """The page's width, between what its controls need and what the chart can spare."""
        width = max(MIN_WIDTH, min(width, self.panel.room))
        if width != self.panel.wanted:
            self.panel.set_width(width)
            self.resized.emit()

    def event(self, event):
        if event.type() == QEvent.Type.ParentAboutToChange and self.parentWidget():
            self.parentWidget().removeEventFilter(self)
        elif event.type() == QEvent.Type.ParentChange and self.parentWidget():
            self.parentWidget().installEventFilter(self)
            self._measure()
        return super().event(event)

    def eventFilter(self, obj, event):
        if event.type() == QEvent.Type.Resize and obj is self.parentWidget():
            self._measure()  # before the page lays itself out in its new size
        return False

    def _measure(self):
        self.panel.set_room(max(MIN_WIDTH, self.parentWidget().width() - self.spare - self.button_size - 8))

    def save_width(self):
        if self.settings:
            self.settings.set(self.width_key, self.panel.wanted)

    def reset_width(self):
        self.set_width(PANEL_WIDTH)
        if self.settings:
            self.settings.set(self.width_key, None)

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self.grip.setGeometry(0, 0, self.grip.width(), self.height())
        self.grip.raise_()

    def show_category(self, key: str):
        """Open the sidebar on that category (a category button also opens a collapsed sidebar)."""
        self._select(key)
        if self.settings:
            self.settings.set(self.category_key, key)
        if not self._open:
            self.set_open(True)
        else:
            self.shown.emit(key)

    def page(self, key: str) -> QWidget:
        return self.pages.widget(self.keys.index(key))

    def _select(self, key: str):
        i = self.keys.index(key)
        self.pages.setCurrentIndex(i)
        self.group.buttons()[i].setChecked(True)
        self.title.setText(self.pages.widget(i).property("sidebar_name"))

    def _square(self, button: QToolButton):
        """A fixed square: set on the button itself, since the theme's min-height would override setFixedSize."""
        n = self.button_size
        button.setStyleSheet(f"min-width: {n}px; max-width: {n}px; min-height: {n}px; max-height: {n}px;")

    def _apply(self):
        self.panel.setVisible(self._open)
        self.grip.setVisible(self._open)
        if self.themes is not None:
            bind_icon(self.toggle, "chevr" if self._open else "chevl", self.themes, off="muted", size=20)  # pushes it closed / pulls it open
        else:
            self.toggle.setText("»" if self._open else "«")
        self.toggle.setToolTip("Hide the sidebar" if self._open else "Show the sidebar")
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
