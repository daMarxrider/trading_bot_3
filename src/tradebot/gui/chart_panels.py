# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The chart page as a grid of chart panels (#334, desktop only).

1 to 3 columns by 1 to 3 rows, each panel a full :class:`~tradebot.gui.chart.ChartView` with its
own symbol, timeframe, indicators and signal. One panel is active: the toolbar, the drawing rail
and the sidebar around the grid are its own, and the symbol and indicator dialogs act on it.
Clicking a panel makes it the active one. Three settings tie the panels together: the crosshair
and the visible time (on by default), and the active panel's symbol and timeframe (off).
"""

from __future__ import annotations

from collections.abc import Callable

from PyQt6.QtCore import QEvent, Qt, QTimer, pyqtSignal
from PyQt6.QtGui import QAction
from PyQt6.QtWidgets import (
    QFrame,
    QGraphicsOpacityEffect,
    QGridLayout,
    QHBoxLayout,
    QLabel,
    QMenu,
    QSizePolicy,
    QSpacerItem,
    QToolButton,
    QVBoxLayout,
    QWidget,
    QWidgetAction,
)

from tradebot.config import Settings
from tradebot.gui.chart import ChartView
from tradebot.gui.icons import bind_icon
from tradebot.gui.theme import ThemeManager
from tradebot.gui.ticker_strip import TickerStrip

PAGE_MARGINS = (16, 16, 16, 16)
SIDE_GAP = 10  #: px between the charts and the sidebar
GAP_POLICY = (QSizePolicy.Policy.Fixed, QSizePolicy.Policy.Minimum)
FLOAT_GAP = 12  #: px around the floating glass of the Liquid theme (#373)

MAX_COLS = MAX_ROWS = 3
TIMES = "\N{MULTIPLICATION SIGN}"
#: settings: {"grid": [cols, rows], "active": i, "panels": [ChartView.session_state(), …]}
LAYOUT_KEY = "chart.panels"
LINK_TIME_KEY = "chart.panels.link_time"  #: crosshair and visible time move together
FOLLOW_SYMBOL_KEY = "chart.panels.follow_symbol"  #: the others chart the active panel's symbol
FOLLOW_TF_KEY = "chart.panels.follow_tf"  #: and its timeframe
DEFAULTS = {LINK_TIME_KEY: True, FOLLOW_SYMBOL_KEY: False, FOLLOW_TF_KEY: False}
LINKS = (
    (LINK_TIME_KEY, "Link crosshair and time",
     "The cursor's time shows in every panel, and scrolling one panel scrolls the others to the "
     "same time (same timeframe: the same range; other timeframes keep their zoom)"),
    (FOLLOW_SYMBOL_KEY, "Follow the active panel's symbol",
     "A symbol opened in the active panel opens in every panel"),
    (FOLLOW_TF_KEY, "Follow the active panel's timeframe",
     "A timeframe picked in the active panel is picked in every panel"),
)

#: builds one panel: ``factory(host=page, shared=first panel or None)``
PanelFactory = Callable[..., ChartView]


def grid_label(cols: int, rows: int) -> str:
    return f"{cols} {TIMES} {rows}"


def _panels(n: int) -> str:
    return f"{n} panel{'s' if n > 1 else ''}"


def _repolish(widget: QWidget, name: str, value) -> None:
    if widget.property(name) != value:
        widget.setProperty(name, value)
        widget.style().unpolish(widget)
        widget.style().polish(widget)


class GridPicker(QWidget):
    """3 × 3 cells, columns by rows: a click on a cell picks that many columns and rows. The cells
    of the current layout are lit; hovering a cell fills the layout it would pick and says so in
    the caption (``hovered``), and ``left`` follows when the cursor leaves the cells."""

    picked = pyqtSignal(int, int)
    hovered = pyqtSignal(int, int)
    left = pyqtSignal()

    def __init__(self, touch: bool = False, parent=None):
        super().__init__(parent)
        self.current = (1, 1)
        self.preview: tuple[int, int] | None = None
        # a button tells its action when the cursor enters it; leaving the cells is polled while
        # the menu is open, so no widget needs its own event handlers
        self._watch = QTimer(self, interval=80)
        self._watch.timeout.connect(self._check_left)
        self.cells: dict[tuple[int, int], QToolButton] = {}
        lay = QVBoxLayout(self)
        lay.setContentsMargins(14, 10, 14, 6)
        lay.setSpacing(8)
        block = QWidget()  # the cells as one compact block, centred in the menu's width
        grid = QGridLayout(block)
        grid.setContentsMargins(0, 0, 0, 0)
        grid.setSpacing(4)
        size = 40 if touch else 28
        for r in range(1, MAX_ROWS + 1):
            for c in range(1, MAX_COLS + 1):
                cell = QToolButton(objectName="GridCell",
                                   toolTip=f"{grid_label(c, r)}: {_panels(c * r)}")
                action = QAction(cell, toolTip=cell.toolTip())
                cell.setDefaultAction(action)
                cell.setAccessibleName(grid_label(c, r))
                cell.setFixedSize(size, size)
                action.hovered.connect(lambda c=c, r=r: self._hover(c, r))
                action.triggered.connect(lambda _, c=c, r=r: self.picked.emit(c, r))
                grid.addWidget(cell, r - 1, c - 1)
                self.cells[(c, r)] = cell
        lay.addWidget(block, 0, Qt.AlignmentFlag.AlignHCenter)
        self.caption = QLabel(objectName="GridCaption", alignment=Qt.AlignmentFlag.AlignCenter)
        lay.addWidget(self.caption)
        self.set_current(1, 1)

    def set_current(self, cols: int, rows: int):
        self.current = (cols, rows)
        self.preview = None
        self._show()

    def watch(self, on: bool):
        """Follow the cursor while the menu is open."""
        if on:
            self._watch.start()
        else:
            self._watch.stop()
            self.preview = None
            self._show()

    def _hover(self, cols: int, rows: int):
        if self.preview != (cols, rows):
            self.preview = (cols, rows)
            self._show()
            self.hovered.emit(cols, rows)

    def _check_left(self):
        if self.preview is not None and not any(c.underMouse() for c in self.cells.values()):
            self.preview = None
            self._show()
            self.left.emit()

    def _show(self):
        cols, rows = self.current
        for (c, r), cell in self.cells.items():
            _repolish(cell, "lit", c <= cols and r <= rows)
            hov = self.preview is not None and c <= self.preview[0] and r <= self.preview[1]
            _repolish(cell, "hov", hov)
        if self.preview is None or self.preview == self.current:
            self.caption.setText(f"{grid_label(cols, rows)} · {_panels(cols * rows)}")
        else:
            pc, pr = self.preview
            self.caption.setText(f"{grid_label(cols, rows)} → {grid_label(pc, pr)} · "
                                 f"{_panels(pc * pr)}")


class ChartPanels(QWidget):
    """The chart page: a grid of :class:`ChartView` panels. Whatever the app asks of "the chart"
    (open a symbol, show a time, set a signal …) goes to the active panel."""

    status = pyqtSignal(str)
    grid_changed = pyqtSignal()  #: panels came or went

    def __init__(self, themes: ThemeManager, settings: Settings | None, factory: PanelFactory):
        super().__init__()
        self.themes, self.settings, self._factory = themes, settings, factory
        self.panels: list[ChartView] = []
        self.grid = (1, 1)
        self._ghosts: list[QFrame] = []  # stand-ins for panels a hovered layout would add
        self._snapshot = None  # the active chart, drawn faintly in those stand-ins
        self._syncing = False  # set while one panel's time is copied to the others
        self._restoring = False
        self._memory = dict(DEFAULTS)  # the link settings without a settings file (tests)
        self._build_menu()

        # the active panel's toolbar above the grid and its drawing rail at the left
        self.bars = QVBoxLayout()
        self.bars.setContentsMargins(0, 0, 0, 0)
        self.rail_frame = QFrame(objectName="ChartFrame")
        self.rails = QVBoxLayout(self.rail_frame)
        self.rails.setContentsMargins(0, 0, 0, 0)
        self.grid_layout = QGridLayout()
        self.grid_layout.setContentsMargins(0, 0, 0, 0)
        self.grid_layout.setSpacing(6)

        # the toolbars' holder: part of the page, or glass floating over the chart (Liquid, #373)
        self.bar_dock = QFrame(objectName="ToolBarDock")
        self.bar_dock.setLayout(self.bars)

        self._drag: ChartView | None = None  # the panel whose grip is being dragged
        self._drop: ChartView | None = None  # the panel it would swap places with
        first = self._new_panel()
        #: the first panel: its sidebar serves every panel, and it is never closed, wherever it
        #: was dragged to
        self.owner = first
        self.active = first
        lay = QVBoxLayout(self)
        lay.setContentsMargins(*PAGE_MARGINS)
        lay.addWidget(self.bar_dock)
        body = self._body = QHBoxLayout()
        body.setSpacing(0)
        body.addWidget(self.rail_frame)
        # the charts with the ticker strip over them; the strip floats instead in Liquid
        self._centre = QVBoxLayout()
        self._centre.setSpacing(6)
        self._centre.addLayout(self.grid_layout, 1)
        body.addLayout(self._centre, 1)
        self._side_gap = QSpacerItem(SIDE_GAP, 0, *GAP_POLICY)
        body.addItem(self._side_gap)
        body.addWidget(first.sidebar)
        lay.addLayout(body, 1)
        self.floating = False
        # the ticker strip: the shown watchlist's first symbols as pills over the charts, in every
        # theme; in Liquid they float as small lenses
        self.ticker = TickerStrip(first.watchlists, themes, self)
        self.ticker.open_symbol.connect(lambda symbol: self.active.open_symbol(symbol))
        self._centre.insertWidget(0, self.ticker)
        first.sidebar.opened.connect(lambda _: QTimer.singleShot(0, self._place_overlays))
        first.sidebar.resized.connect(self._place_overlays)
        themes.changed.connect(lambda t: self.set_floating(t.liquid))
        self.set_floating(themes.current.liquid)
        self._restore()

    # -- the Liquid theme's floating glass (#373) ------------------------------------------------
    def set_floating(self, on: bool):
        """The chart fills the page and the toolbar, the drawing rail and the sidebar float over
        it as glass (``on``), or they sit around it (the other themes)."""
        if on == self.floating:
            return
        self.floating = on
        lay, body, sidebar = self.layout(), self._body, self.owner.sidebar
        if on:
            lay.removeWidget(self.bar_dock)
            body.removeWidget(self.rail_frame)
            body.removeWidget(sidebar)
            self._centre.removeWidget(self.ticker)
            self._side_gap.changeSize(0, 0, *GAP_POLICY)
            self.bars.setContentsMargins(10, 8, 10, 8)
            for widget in (self.bar_dock, self.rail_frame, sidebar, self.ticker):
                widget.show()
            self._raise_overlays()
        else:
            lay.setContentsMargins(*PAGE_MARGINS)
            lay.insertWidget(0, self.bar_dock)
            body.insertWidget(0, self.rail_frame)
            body.addWidget(sidebar)
            self._side_gap.changeSize(SIDE_GAP, 0, *GAP_POLICY)
            self.bars.setContentsMargins(0, 0, 0, 0)
            self._centre.insertWidget(0, self.ticker)
            self.ticker.show()
            for panel in self.panels:
                panel.set_inset(0)
        self.rail_frame.setObjectName("ToolDock" if on else "ChartFrame")
        self.rail_frame.style().unpolish(self.rail_frame)
        self.rail_frame.style().polish(self.rail_frame)
        body.invalidate()
        self._place_overlays()

    def _raise_overlays(self):
        """The floating glass above the charts, also above panels and previews made later."""
        if self.floating:
            for widget in (self.bar_dock, self.rail_frame, self.owner.sidebar, self.ticker):
                widget.raise_()

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._place_overlays()

    def _place_overlays(self):
        """Lay the floating glass out: the toolbar along the top, the sidebar down the right, the
        rail down the left, the ticker strip between them under the toolbar. The chart starts
        below the strip, runs under the rail, and ends left of the sidebar, so the price axis is
        never under glass."""
        if not self.floating:
            return
        g, w, h = FLOAT_GAP, self.width(), self.height()
        sidebar = self.owner.sidebar
        bar_w = max(0, w - 2 * g)
        # the height at this width: the size hint is the wrapping toolbar's at its narrowest,
        # two rows even where one fits (an empty band under the tools on a wide window)
        bar_h = self.bar_dock.heightForWidth(bar_w)
        if bar_h < 0:
            bar_h = self.bar_dock.sizeHint().height()
        self.bar_dock.setGeometry(g, g, bar_w, bar_h)
        top = 2 * g + bar_h
        side_w = sidebar.sizeHint().width()
        sidebar.setGeometry(w - g - side_w, top, side_w, max(0, h - top - g))
        rail_w = self.rail_frame.sizeHint().width()
        self.rail_frame.setGeometry(g, top, rail_w, max(0, h - top - g))
        strip_x, strip_h = 2 * g + rail_w, self.ticker.sizeHint().height()
        self.ticker.setGeometry(strip_x, top, max(0, w - strip_x - 2 * g - side_w), strip_h)
        self.layout().setContentsMargins(0, top + strip_h + g, side_w + 2 * g, g)
        QTimer.singleShot(0, lambda: self._apply_inset(2 * g + rail_w))

    def _apply_inset(self, left: int):
        if not self.floating:
            return
        cols = self.grid[0]
        for i, panel in enumerate(self.visible_panels()):
            panel.set_inset(left if i % cols == 0 else 0)  # only the first column is under the rail

    def _build_menu(self):
        self.picker = GridPicker(self.themes.touch)
        self.picker.picked.connect(self._picked)
        self.picker.hovered.connect(lambda c, r: self.preview_grid((c, r)))
        self.picker.left.connect(lambda: self.preview_grid(None))
        self.menu = QMenu(self)
        holder = QWidgetAction(self.menu)
        holder.setDefaultWidget(self.picker)
        self.menu.addAction(holder)
        self.menu.addSeparator()
        self.link_actions: dict[str, QAction] = {}
        for key, text, tip in LINKS:
            action = QAction(text, self.menu, checkable=True, toolTip=tip)
            action.setChecked(self.link(key))
            action.toggled.connect(lambda on, k=key: self._link_toggled(k, on))
            self.menu.addAction(action)
            self.link_actions[key] = action
        self.menu.setToolTipsVisible(True)
        self.menu.aboutToShow.connect(self._menu_shown)
        self.menu.aboutToHide.connect(self._menu_hidden)

    def _menu_shown(self):
        self.picker.set_current(*self.grid)
        self.picker.watch(True)

    def _menu_hidden(self):
        self.picker.watch(False)
        self.preview_grid(None)
        self._snapshot = None

    # -- the app's view of "the chart" -----------------------------------------------------------
    def __getattr__(self, name):
        panels = self.__dict__.get("panels")  # only reached for names the page itself lacks
        if not panels or name.startswith("__") or name == "active":
            raise AttributeError(name)
        return getattr(self.active, name)

    @property
    def opengl_note(self) -> str:
        return self.owner.opengl_note

    def load(self):
        for panel in self.visible_panels():
            panel.load()

    def reload_indicators(self, names: list[str]):
        for panel in self.panels:
            panel.reload_indicators(names)

    def visible_panels(self) -> list[ChartView]:
        return self.panels[: self.grid[0] * self.grid[1]]

    # -- panels ----------------------------------------------------------------------------------
    def layout_button(self) -> QToolButton:
        """The grid picker button for a panel's toolbar (one per panel: each has its own toolbar)."""
        btn = QToolButton(text="Panels", toolTip="Several charts side by side, and how they're linked")
        btn.setToolButtonStyle(Qt.ToolButtonStyle.ToolButtonTextBesideIcon)
        bind_icon(btn, "grid", self.themes, off="muted", size=14)
        btn.setPopupMode(QToolButton.ToolButtonPopupMode.InstantPopup)
        btn.setMenu(self.menu)
        return btn

    def _new_panel(self) -> ChartView:
        panel = self._factory(host=self, shared=self.owner if self.panels else None)
        panel.status.connect(self.status)
        panel.loading.connect(lambda symbol, tf, p=panel: self._followed(p, symbol, tf))
        panel.hovered.connect(lambda t, y, h, p=panel: self._hovered(p, t, y, h))
        panel.pressed.connect(lambda p=panel: self.activate(p))
        panel.price.vb.sigXRangeChanged.connect(lambda *_, p=panel: self._time_moved(p))
        panel.grip.installEventFilter(self)
        first = not self.panels
        panel.toolbar.setVisible(first)
        panel.tool_rail.setVisible(first)
        self.bars.addWidget(panel.toolbar)
        self.rails.addWidget(panel.tool_rail)
        self.panels.append(panel)
        self.grid_layout.addWidget(panel, 0, 0)
        return panel

    def set_grid(self, cols: int, rows: int):
        """Show ``cols`` × ``rows`` panels. New panels start as a copy of the active one; panels
        that no longer fit are closed (the first panel always stays)."""
        cols, rows = max(1, min(cols, MAX_COLS)), max(1, min(rows, MAX_ROWS))
        n = cols * rows
        while len(self.panels) > n:
            self._close_panel(next(p for p in reversed(self.panels) if p is not self.owner))
        fresh = []
        while len(self.panels) < n:
            panel = self._new_panel()
            panel.restore_state(self.active.session_state())
            fresh.append(panel)
        self.grid = (cols, rows)
        self._clear_ghosts()
        self._place(self.panels, cols, rows)
        self._mark_active()
        self._place_overlays()
        self.grid_changed.emit()
        if not self._restoring:
            for panel in fresh:
                panel.load()
            self.remember()

    def _place(self, widgets: list[QWidget], cols: int, rows: int):
        for widget in [*self.panels, *self._ghosts]:
            self.grid_layout.removeWidget(widget)
        for i, widget in enumerate(widgets):
            self.grid_layout.addWidget(widget, i // cols, i % cols)
            widget.show()
        for panel in self.panels:
            if panel not in widgets:
                panel.hide()
        for k in range(MAX_COLS):
            self.grid_layout.setColumnStretch(k, 1 if k < cols else 0)
        for k in range(MAX_ROWS):
            self.grid_layout.setRowStretch(k, 1 if k < rows else 0)
        self._raise_overlays()

    def preview_grid(self, grid: tuple[int, int] | None):
        """Show the charts as ``cols`` × ``rows`` would arrange them, while the cursor is on a cell
        of the picker: panels that would close are hidden, and new ones are faint copies of the
        active chart marked "new". ``None`` puts the current layout back."""
        had = len(self.visible_panels())
        if grid is None:
            if self._ghosts or any(p.isHidden() for p in self.visible_panels()):
                self._clear_ghosts()
                self._place(self.visible_panels(), *self.grid)
            return
        cols, rows = grid
        n = cols * rows
        self._clear_ghosts()
        if self._snapshot is None:
            self._snapshot = self.active.canvas.grab()
        self._ghosts = [self._ghost() for _ in range(max(0, n - had))]
        self._place([*self.visible_panels()[:n], *self._ghosts], cols, rows)

    def _ghost(self) -> QFrame:
        ghost = QFrame(objectName="PanelGhost")
        lay = QVBoxLayout(ghost)
        lay.setContentsMargins(2, 2, 2, 2)
        picture = QLabel(scaledContents=True)
        picture.setPixmap(self._snapshot)
        picture.setMinimumSize(1, 1)
        faint = QGraphicsOpacityEffect(picture)
        faint.setOpacity(0.4)
        picture.setGraphicsEffect(faint)
        lay.addWidget(picture)
        title = QLabel(f"{self.active._title or self.active.symbol.text()} · new",
                       parent=ghost, objectName="PanelGhostTitle")
        title.move(6, 6)  # over the copied title of the snapshot
        title.adjustSize()
        return ghost

    def _clear_ghosts(self):
        for ghost in self._ghosts:
            self.grid_layout.removeWidget(ghost)
            ghost.hide()
            ghost.deleteLater()
        self._ghosts = []

    def _close_panel(self, panel: ChartView):
        if panel is self.active:
            self.activate(self.panels[0])
        self.panels.remove(panel)
        panel.live.stop()
        self.grid_layout.removeWidget(panel)
        for widget in (panel.toolbar, panel.tool_rail, panel):
            widget.hide()
            widget.setParent(None)
            widget.deleteLater()

    def activate(self, panel: ChartView):
        """Make ``panel`` the one the toolbar, the drawing rail, the sidebar and the dialogs use."""
        if panel is self.active or panel not in self.panels:
            return
        old, self.active = self.active, panel
        old.drives_sidebar = False
        panel.drives_sidebar = True
        for p in self.panels:
            p.toolbar.setVisible(p is panel)
            p.tool_rail.setVisible(p is panel)
        panel.push_sidebar()
        if panel.sidebar.is_open and panel.sidebar.current:
            panel._sidebar_shown(panel.sidebar.current)
        self._mark_active()
        self._place_overlays()  # another toolbar: maybe another height
        if not self._restoring:
            self.remember()

    def _mark_active(self):
        several = len(self.visible_panels()) > 1
        for panel in self.panels:
            panel.grip.setVisible(several)
        for i, panel in enumerate(self.panels):
            active = several and panel is self.active
            _repolish(panel.frame, "state", ("active" if active else "idle") if several else "")
            panel.frame.setAccessibleName(f"Chart panel {i + 1}" + (" (active)" if active else ""))

    def _picked(self, cols: int, rows: int):
        self.set_grid(cols, rows)
        self.menu.close()
        n = cols * rows
        self.status.emit(f"{grid_label(cols, rows)} panels" if n > 1 else "one chart")

    # -- moving a panel by its grip ---------------------------------------------------------------
    def eventFilter(self, obj, event):
        kind = event.type()
        panel = next((p for p in self.panels if p.grip is obj), None)
        if panel is None or kind not in (QEvent.Type.MouseButtonPress, QEvent.Type.MouseMove,
                                         QEvent.Type.MouseButtonRelease):
            return super().eventFilter(obj, event)
        if kind == QEvent.Type.MouseButtonPress and event.button() == Qt.MouseButton.LeftButton:
            self._drag = panel
            obj.setCursor(Qt.CursorShape.ClosedHandCursor)
            self.activate(panel)
        elif kind == QEvent.Type.MouseMove and self._drag is not None:
            self._mark_drop(self.panel_at(event.globalPosition().toPoint()))
        elif kind == QEvent.Type.MouseButtonRelease and self._drag is not None:
            target, dragged = self._drop, self._drag
            self._mark_drop(None)
            self._drag = None
            obj.setCursor(Qt.CursorShape.OpenHandCursor)
            if target is not None:
                self.swap(dragged, target)
        return True

    def panel_at(self, global_pos) -> ChartView | None:
        """The shown panel under ``global_pos``, other than the one being dragged."""
        for panel in self.visible_panels():
            inside = panel.rect().contains(panel.mapFromGlobal(global_pos))
            if panel is not self._drag and panel.isVisible() and inside:
                return panel
        return None

    def _mark_drop(self, target: ChartView | None):
        if target is self._drop:
            return
        for panel in (self._drop, target):
            if panel is not None:
                _repolish(panel.frame, "drop", panel is target)
        self._drop = target

    def swap(self, a: ChartView, b: ChartView):
        """``a`` and ``b`` change places in the grid."""
        i, j = self.panels.index(a), self.panels.index(b)
        self.panels[i], self.panels[j] = b, a
        self._place(self.visible_panels(), *self.grid)
        self._mark_active()
        self._place_overlays()  # the first column is under the floating rail (Liquid)
        self.remember()
        self.status.emit(f"chart moved to place {j + 1}")

    # -- links -----------------------------------------------------------------------------------
    def link(self, key: str) -> bool:
        if self.settings is not None:
            return bool(self.settings.get(key, DEFAULTS[key]))
        return self._memory[key]

    def _link_toggled(self, key: str, on: bool):
        if self.settings is not None:
            self.settings.set(key, bool(on))
        else:
            self._memory[key] = bool(on)
        active = self.active
        if on and key in (FOLLOW_SYMBOL_KEY, FOLLOW_TF_KEY):  # the others catch up now
            self._followed(active, active.symbol.text().strip(), active.tf.currentText())
        elif on:
            self._time_moved(active)
        else:  # unlinked: the other panels' crosshairs go
            for panel in self.visible_panels():
                if panel is not active:
                    panel.clear_cursor()

    def _followed(self, source: ChartView, symbol: str, tf: str):
        """The active panel loads ``symbol`` on ``tf``: the others follow, when set to."""
        if source is not self.active or self._restoring:
            return
        follow_symbol, follow_tf = self.link(FOLLOW_SYMBOL_KEY), self.link(FOLLOW_TF_KEY)
        if not (follow_symbol or follow_tf):
            return
        text = source.symbol.text().strip()
        for panel in self.visible_panels():
            if panel is source:
                continue
            changed = False
            if follow_symbol and panel.symbol.text().strip() != text:
                panel.symbol.setText(text)
                changed = True
            if follow_tf and panel.tf.currentText() != tf:
                panel.tf.blockSignals(True)  # one load below, not one per change
                panel.tf.setCurrentText(tf)
                panel.tf.blockSignals(False)
                changed = True
            if changed:
                panel.load()

    def _hovered(self, source: ChartView, t: float, price: float, height: float):
        if not self.link(LINK_TIME_KEY):
            return
        for panel in self.visible_panels():
            if panel is not source:
                panel.show_cursor_time(t, price, height, source._loaded_symbol)

    def _time_moved(self, source: ChartView):
        """One panel scrolled or zoomed in time: the others show the same time. Panels on the same
        timeframe get the same range; the others keep their zoom and line up their right edge."""
        if self._syncing or not self.link(LINK_TIME_KEY) or source.df is None:
            return
        x0, x1 = source.price.vb.viewRange()[0]
        tf = source.tf.currentText()
        self._syncing = True
        try:
            for panel in self.visible_panels():
                if panel is source or panel.df is None:
                    continue
                if panel.tf.currentText() == tf:
                    panel.price.vb.setXRange(x0, x1, padding=0)
                else:
                    a, b = panel.price.vb.viewRange()[0]
                    panel.price.vb.setXRange(x1 - (b - a), x1, padding=0)
        finally:
            self._syncing = False

    def synced(self):
        """A phone sync changed settings (#345): the watchlists and each panel's drawings are read
        again."""
        self.watchlists.reload()
        for panel in self.panels:
            if panel._loaded_symbol:
                panel._switch_drawings(panel._loaded_symbol)

    def drawings_saved(self, source: ChartView):
        """Drawings belong to the symbol: the other panels on it redraw them, or their next save
        would drop the ones just made."""
        for panel in self.panels:
            if panel is not source and panel._loaded_symbol == source._loaded_symbol:
                panel._switch_drawings(source._loaded_symbol)

    # -- remembered layout -----------------------------------------------------------------------
    def layout_state(self) -> dict:
        return {"grid": list(self.grid), "active": self.panels.index(self.active),
                "panels": [p.session_state() for p in self.visible_panels()]}

    def remember(self):
        """The grid and every panel's chart become the default for the next start."""
        if self.settings is None or self._restoring:
            return
        state = self.layout_state()
        first = state["panels"][0]
        if first.get("symbol") and self.settings.get(ChartView.SESSION_KEY) != first:
            self.settings.set(ChartView.SESSION_KEY, first)  # as before panels: the first one's
        if self.settings.get(LAYOUT_KEY) != state:
            self.settings.set(LAYOUT_KEY, state)

    def _restore(self):
        settings = self.settings
        self._restoring = True
        try:
            self.owner.restore_state(settings.get(ChartView.SESSION_KEY) if settings else None)
            saved = settings.get(LAYOUT_KEY) if settings else None
            if saved:
                self._apply_layout(saved, load=False)
        finally:
            self._restoring = False
        self._mark_active()

    def _apply_layout(self, data: dict, load: bool = True) -> str:
        """Set the grid and every panel's chart from :meth:`layout_state`; returns a note on what
        was skipped."""
        grid = data.get("grid") or [1, 1]
        cols, rows = (int(grid[0]), int(grid[1])) if len(grid) == 2 else (1, 1)
        was, self._restoring = self._restoring, True
        try:
            self.set_grid(cols, rows)
            notes = []
            for panel, state in zip(self.panels, data.get("panels") or [], strict=False):
                panel.restore_state(state)
                notes.append(panel._pending_note)
                if load:
                    panel._pending_note = ""
            active = data.get("active", 0)
            ok = isinstance(active, int) and 0 <= active < len(self.panels)
            self.activate(self.panels[active if ok else 0])
        finally:
            self._restoring = was
        if load:
            for panel in self.visible_panels():
                panel.load()
            self.remember()
        return next((n for n in notes if n), "")

    # -- loadouts (#284) -------------------------------------------------------------------------
    def with_panels(self, loadout: dict) -> dict:
        """A loadout being saved: with more than one panel, the grid and every panel's chart too."""
        if len(self.visible_panels()) > 1:
            loadout = {**loadout, "panels": self.layout_state()}
        return loadout

    def apply_panels(self, data: dict) -> str:
        return self._apply_layout(data)
