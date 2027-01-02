# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Desktop application entry point and main window."""

from __future__ import annotations

import logging
import os
import sys
from functools import partial

from PyQt6.QtCore import QEvent, QSize, Qt, QTimer
from PyQt6.QtGui import QGuiApplication, QIcon
from PyQt6.QtWidgets import (
    QApplication,
    QButtonGroup,
    QFrame,
    QHBoxLayout,
    QLabel,
    QMainWindow,
    QMessageBox,
    QPushButton,
    QScrollArea,
    QStackedWidget,
    QStatusBar,
    QVBoxLayout,
    QWidget,
)

from tradebot import __version__, updater
from tradebot.config import Settings, config_path, load_config, save_config_value, watchlist
from tradebot.algorithms.combo import load_combos
from tradebot.core.registry import load_plugins
from tradebot.data import MarketDataEngine
from tradebot.data.cache import DiskCache
from tradebot.data.providers import quiet_yfinance
from tradebot.gui import dialogs, plot_hover
from tradebot.gui.about import AboutDialog
from tradebot.gui.alerts import AlertsDialog, AlertWatcher
from tradebot.gui.bots import BotsView
from tradebot.gui.chart import ChartView
from tradebot.gui.chart_panels import ChartPanels
from tradebot.gui.calendar_page import CalendarView
from tradebot.gui.common import run_async
from tradebot.gui.evolve import EvolveView
from tradebot.gui.icons import pixmap
from tradebot.gui.journal import JournalView
from tradebot.gui.launcher import LauncherBanner
from tradebot.gui.pairs import PairView
from tradebot.gui.portfolio_backtest import PortfolioBacktestView
from tradebot.gui.screener import ScreenerView
from tradebot.gui.scripts_page import ScriptsView
from tradebot.gui.settings import SettingsDialog
from tradebot.live.risk import kill_active, set_kill
from tradebot.gui import blur, liquid, motion, ui_scale
from tradebot.gui.liquid import LiquidController
from tradebot.gui.vibrancy import Shadows
from tradebot.gui.theme import GlassBackdrop, ThemeManager
from tradebot.gui.touch import has_touchscreen
from tradebot.gui.updates import UpdateBanner, check_enabled
from tradebot.gui.heatmap import HeatMapPage
from tradebot.gui.scanner import ScannerView
from tradebot.gui.views import BacktestView, NewsView, PortfolioView
from tradebot.gui.company import CompanyPage
from tradebot.gui.start import StartPage
from tradebot.gui.symbol_dialog import SymbolContext
from tradebot.symbols import disk_symbol_search, symbol_name, yahoo_search

log = logging.getLogger(__name__)

RESTART = 75  #: the event loop's exit code that asks :func:`main` to start the app again
REOPEN_SETTINGS = "TRADEBOT_REOPEN_SETTINGS"  #: set for the restarted app: back to where Apply was pressed

START_LAST = "last_page"  #: the settings key of the page that was open last

THEME_CHANGE = QEvent.Type(210)  #: QEvent::ThemeChange, which PyQt6 doesn't name
#: a system theme change, or a new application font reaching the window (Qt hands
#: ApplicationFontChange to event() only; changeEvent sees it as the window's FontChange) (#354).
#: StyleChange in case Qt turns a theme change into one. None of them loops: set_fonts
#: changes nothing when the fonts are already right.
SYSTEM_LOOK_CHANGES = (THEME_CHANGE, QEvent.Type.FontChange, QEvent.Type.StyleChange)


class MainWindow(QMainWindow):
    def __init__(self, themes: ThemeManager, theme_key: str = "graphite", settings: Settings | None = None,
                 opengl: bool = False, glass_blur: bool = False, glass_motion: str = "system", start_page: str = "chart"):
        super().__init__()
        plot_hover.install()  # every chart shows its values on hover
        self.setWindowTitle("tradebot")
        self.resize(1440, 900)
        self.themes = themes
        self._app_settings = settings  # a phone sync writes layouts and drawings into it (#345)
        engine = self.engine = MarketDataEngine()
        symbols = watchlist()
        self.portfolio_symbols: list[str] = []

        # own symbols first, then crypto pairs and Yahoo, from the disk cache when they can (#63)
        search = disk_symbol_search(lambda: self.chart.watchlists.all_symbols() + self.portfolio_symbols,
                                    engine.disk.symbols_dir if engine.disk else None, yahoo=yahoo_search)
        # the chart page: one or more chart panels (#334); opengl: #71
        self.chart = ChartPanels(themes, settings, lambda **kw: ChartView(engine, themes, symbols, settings, search,
                                                                          opengl=opengl, **kw))
        # what the symbol dialog shows besides search results: prices, recent symbols, the watchlists (#220)
        self.symbol_context = SymbolContext(engine, settings, themes, lambda: self.chart.watchlists.lists)
        self._search = search
        # ready before the first click; a bound method, so it's dropped with the window (a lambda would fire
        # after a closed window is gone, and keep it alive until then)
        QTimer.singleShot(1500, self._prewarm_symbol_dialog)
        QTimer.singleShot(2000, self.chart.prewarm_studies)  # and the indicator dialog before the first "/" (#230)
        self.company = CompanyPage(engine, themes, search, lambda: self.chart.charted)  # #435, #449
        self.start = StartPage(engine, themes, lambda: self.chart.watchlists.symbols())  # #440
        self.heatmap = HeatMapPage(themes, settings)  # #439
        self.screener = ScreenerView(engine, themes, search, lambda: self.chart.watchlists.lists, settings)
        self.scanner = ScannerView(engine, themes, lambda: self.chart.watchlists.lists, settings)
        self.chart.watchlists.changed.connect(self.scanner.watchlists_changed)
        self.chart.watchlists.changed.connect(self.screener.refresh_lists)
        self.scanner.indicator_reloaded.connect(self.chart.reload_indicators)
        self.news = NewsView(themes, lambda: list(dict.fromkeys(self.chart.watchlists.all_symbols()
                                                                + self.portfolio_symbols)))
        self.calendar = CalendarView(engine, themes, lambda: self.chart.symbol.text().strip(),
                                     settings=settings)  # #266, #330
        self.pairs = PairView(engine, themes, symbols, search, settings)
        self.basket = PortfolioBacktestView(engine, themes, symbols, settings, search)  # #148
        self.portfolio = PortfolioView(engine, themes, settings=settings, symbol_search=search)
        QTimer.singleShot(2500, self._prewarm_portfolio)  # its first click shows data at once
        self.lab = BacktestView(engine, themes, symbols, search, settings, lambda: self.chart.watchlists.lists)
        self.evolve = EvolveView(engine, themes, symbols, search, settings, lambda: self.chart.watchlists.lists)
        self.journal = JournalView(engine, themes)
        from tradebot.journal import Journal

        self.bots = BotsView(themes, settings, symbol_search=search, journal_factory=Journal)  # #157
        self.bots.running_changed.connect(self._bots_running)
        self.scripts_page = ScriptsView(themes)
        self.scripts_page.reloaded.connect(self.scanner._script_reloaded)  # the scanner and the charts follow a reload
        groups = [("", [("Start", "start", self.start)]),
                  ("Markets", [("Chart", "chart", self.chart), ("Heat map", "heatmap", self.heatmap),
                               ("Company", "company", self.company),
                               ("Screener", "screener", self.screener),
                               ("Scanner", "scanner", self.scanner), ("Pairs", "pairs", self.pairs), ("News", "news", self.news),
                               ("Calendar", "calendar", self.calendar)]),
                  ("Strategies", [("Backtest", "flask", self.lab), ("Evolve", "dna", self.evolve), ("Basket", "basket", self.basket),
                                  ("Scripts", "code", self.scripts_page)]),
                  ("Account", [("Bots", "bot", self.bots), ("Portfolio", "wallet", self.portfolio),
                               ("Journal", "journal", self.journal)])]
        pages = [item for _, items in groups for item in items]

        self.stack = QStackedWidget()
        sidebar = QWidget(objectName="Sidebar")
        sidebar.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        sidebar.setFixedWidth(192)
        side = QVBoxLayout(sidebar)
        side.setContentsMargins(10, 16, 10, 12)
        side.setSpacing(2)
        head = QHBoxLayout()
        head.setContentsMargins(8, 0, 8, 6)
        brand = QLabel("tradebot")
        brand.setObjectName("Brand")
        head.addWidget(brand)
        version = QLabel(f"v{__version__.split('+')[0]}")  # the tag only: a checkout's "+3.dirty" won't fit here
        version.setObjectName("Muted")
        version.setToolTip(f"tradebot {__version__}")
        head.addWidget(version)
        head.addStretch()
        side.addLayout(head)
        # the pages scroll under the brand in a window too short for all of them (1024x640)
        nav_list = QWidget()
        nav = QVBoxLayout(nav_list)
        nav.setContentsMargins(0, 0, 0, 0)
        nav.setSpacing(2)
        group = QButtonGroup(self)
        self._nav_buttons: dict[str, QPushButton] = {}
        self._nav_icons: list[tuple[QPushButton, str]] = []
        index = 0
        for title, items in groups:
            if title:
                heading = QLabel(title)
                heading.setObjectName("NavGroup")
                nav.addWidget(heading)
            for name, glyph, page in items:
                n = index
                index += 1
                self.stack.addWidget(page)
                btn = QPushButton(name, objectName="Nav", checkable=True)
                btn.setIconSize(QSize(16, 16))
                btn.clicked.connect(lambda _, n=n: self.stack.setCurrentIndex(n))
                group.addButton(btn)
                nav.addWidget(btn)
                self._nav_icons.append((btn, glyph))
                self._nav_buttons[name] = btn
        nav.addStretch()
        self.alerts_btn = QPushButton("Alerts", objectName="Nav", toolTip="Price/indicator alerts and scheduled scans")
        self.alerts_btn.clicked.connect(self.show_alerts)  # #156
        nav.addWidget(self.alerts_btn)
        self._nav_icons.append((self.alerts_btn, "bell"))
        self.alerts_btn.setIconSize(QSize(16, 16))
        self.alert_watcher = AlertWatcher(self)
        self.alert_watcher.fired.connect(lambda line: self.statusBar().showMessage(line, 15000))
        about = QPushButton("About", objectName="Nav")  # disclaimers and licence (#58)
        about.clicked.connect(self.show_about)
        nav.addWidget(about)
        self._nav_icons.append((about, "info"))
        self.settings_btn = QPushButton("Settings", objectName="Nav", checkable=True,
                                        toolTip="Theme, third-party tools")  # #59
        self.settings_btn.clicked.connect(self.show_settings)
        group.addButton(self.settings_btn)  # one page at a time: opening Settings unchecks the others
        nav.addWidget(self.settings_btn)
        self._settings_dialog = None  # built on first use
        self._nav_icons.append((self.settings_btn, "settings"))
        for btn in (about, self.settings_btn):
            btn.setIconSize(QSize(16, 16))
        nav_scroll = QScrollArea(widgetResizable=True, frameShape=QFrame.Shape.NoFrame)
        nav_scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        nav_scroll.setStyleSheet("QScrollArea { background: transparent; border: none; } "
                                 "QScrollArea > QWidget > QWidget { background: transparent; }")
        nav_scroll.setWidget(nav_list)
        side.addWidget(nav_scroll, 1)
        themes.changed.connect(self._refresh_icons)

        # cross-page navigation
        def chart_symbol(sym):
            self.show_page("Chart")
            self.chart.open_symbol(sym)

        self.screener.open_symbol.connect(chart_symbol)
        self.company.picked.connect(lambda sym: self.chart.open_when_shown(sym))  # the panel active then (#449)

        def company_chart(sym):
            self.chart.open_when_shown(sym)  # nothing to load when it's there already
            self.show_page("Chart")

        self.company.open_symbol.connect(company_chart)

        def company_page(sym):
            self.company.show_symbol(sym)  # first, so showing the page doesn't load the chart's symbol
            self.show_page("Company")

        self.chart.info.open_company.connect(company_page)
        self.start.open_symbol.connect(chart_symbol)
        self.start.open_company.connect(company_page)
        self.start.open_page.connect(self.show_page)

        def sector_map(sector):
            self.heatmap.choose(kind="stock", show="world", sector=sector)
            self.show_page("Heat map")

        def to_scanner(name, syms):
            self.show_page("Scanner")
            self.scanner.show_symbols(name, syms)

        def to_screener(name, syms):
            self.show_page("Screener")
            self.screener.show_symbols(name, syms)

        self.start.open_sector.connect(sector_map)
        self.heatmap.open_symbol.connect(chart_symbol)
        self.heatmap.open_company.connect(company_page)
        self.heatmap.open_scanner.connect(to_scanner)
        self.heatmap.open_screener.connect(to_screener)

        def release_on_chart(when):
            self.show_page("Chart")
            self.chart.show_time(when)

        self.calendar.open_time.connect(release_on_chart)
        self.news.open_symbol.connect(chart_symbol)

        def scanned_symbol(sym, timeframe, indicator, params):
            self.show_page("Chart")
            self.chart.show_scanned(sym, timeframe, indicator, params)

        self.scanner.open_chart.connect(scanned_symbol)
        self.portfolio.open_symbol.connect(chart_symbol)
        self.portfolio.loaded.connect(lambda syms: setattr(self, "portfolio_symbols", syms))
        self.portfolio.loaded.connect(self.chart.watchlists.set_portfolio)

        def lab_to_chart(sym, algo):
            chart_symbol(sym)
            self.chart.set_algorithm(algo)

        self.lab.show_on_chart.connect(lab_to_chart)
        self.evolve.show_on_chart.connect(lab_to_chart)

        def strategy_saved(name):  # an evolved strategy saved as a plugin shows up in the lab at once (#83); the
            if self.lab.algo.findText(name) < 0:  # chart's indicator dialog reads the registry each time it opens
                self.lab.algo.addItem(name)

        self.evolve.saved.connect(strategy_saved)

        root = self.backdrop = GlassBackdrop(themes)
        lay = QHBoxLayout(root)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        lay.addWidget(sidebar)
        self.stack.currentChanged.connect(
            lambda _: self.calendar.set_active(self.stack.currentWidget() is self.calendar))
        # the Liquid theme's glass (#373): a page's panels become lenses once it's shown
        self.liquid = LiquidController(self, root, themes)
        self.liquid.set_motion(glass_motion)
        self.liquid.note.connect(lambda text: self.statusBar().showMessage(text, 15000))
        self.stack.currentChanged.connect(lambda _: self.liquid.rescan(self.stack.currentWidget()))
        self.chart.grid_changed.connect(lambda: self.liquid.rescan(self.chart))  # new charts go under the glass
        # Rune Vibrancy's shadows under the cards (#376), found the same way
        self.shadows = Shadows(root, themes)
        self.stack.currentChanged.connect(lambda _: self.shadows.rescan(self.stack.currentWidget()))
        self.chart.grid_changed.connect(lambda: self.shadows.rescan(self.chart))
        right = QVBoxLayout()
        right.setContentsMargins(0, 0, 0, 0)
        right.setSpacing(0)
        self.kill_banner = self._build_kill_banner()
        right.addWidget(self.kill_banner)
        self.update_banner = UpdateBanner()  # a newer release (#302); hidden until one is found
        self.update_banner.message.connect(lambda text: self.statusBar().showMessage(text, 8000))
        right.addWidget(self.update_banner)
        self.launcher_banner = LauncherBanner()  # the app-launcher entry of a downloaded build (#436)
        self.launcher_banner.message.connect(lambda text: self.statusBar().showMessage(text, 8000))
        right.addWidget(self.launcher_banner)
        right.addWidget(self.stack, 1)
        lay.addLayout(right, 1)
        self.setCentralWidget(root)
        self.setStatusBar(QStatusBar())
        # the desktop app never places real orders, so the chip says so; the kill switch lives next to it (#154, #191)
        self.mode_chip = QLabel("RESEARCH · NO ORDERS", objectName="ModeChip")
        self.kill_btn = QPushButton("Kill switch", objectName="Kill", checkable=True,
                                    toolTip="Stops every running live bot at its next check (same as `tradebot bot kill`)")
        self.kill_btn.setChecked(kill_active())
        self.kill_btn.toggled.connect(self.toggle_kill)  # #154
        self.statusBar().addPermanentWidget(self.mode_chip)
        self.statusBar().addPermanentWidget(self.kill_btn)
        self._kill_ui(self.kill_btn.isChecked())
        for page in pages:
            page[2].status.connect(self.statusBar().showMessage)

        self.theme_key = theme_key if theme_key in themes.themes else "graphite"  # e.g. a deleted user theme
        # real compositor blur behind the Glass theme (#7): opt-in, only where a backend exists
        self.blur_backend = blur.current_backend() if glass_blur else "none"
        blur.prepare(self, self.blur_backend)
        themes.changed.connect(lambda _: self._sync_blur())
        themes.apply(self.theme_key)  # starting with the configured theme isn't a choice to save
        wanted = settings.get(START_LAST, "Chart") if start_page == "last" and settings else {"start": "Start"}.get(start_page, "Chart")
        self.show_page(wanted if wanted in self._nav_buttons else "Chart")
        self.stack.currentChanged.connect(self._remember_page)
        self.chart.load()
        if self.chart.opengl_note:  # GPU rendering is on but OpenGL isn't available (#71)
            self.statusBar().showMessage(self.chart.opengl_note, 15000)
        run_async(partial(warm_up, engine, symbols), lambda _: None, lambda err: None)

    def _prewarm_symbol_dialog(self):
        self.symbol_context.prewarm(self._search, self)

    def _prewarm_portfolio(self):
        self.portfolio.prewarm(self.stack.size())

    def _bots_running(self, _modes=None):
        self._kill_ui(self.kill_btn.isChecked())

    def closeEvent(self, event):
        self.bots.shutdown()  # the bots' state is saved, they resume when started again
        super().closeEvent(event)

    def _restart(self):
        """Close and start again, for a setting only read at startup. Running bots are asked about first."""
        running = self.bots.manager.running()
        if running:
            bots = "1 bot is" if len(running) == 1 else f"{len(running)} bots are"
            answer = dialogs.question(self, "Restart tradebot", f"{bots} running and will stop. Their state is saved; "
                                      "start them again on the Bots page. Restart now?")
            if answer != QMessageBox.StandardButton.Yes:
                self.statusBar().showMessage("The new interface size is saved and applies the next time tradebot starts", 8000)
                return
        if self.close():
            QApplication.exit(RESTART)

    def show_page(self, name: str):
        """A page of the sidebar, by its name."""
        self._nav_buttons[name].click()

    def _remember_page(self, _index: int):
        """For "the last page open" as the first page (#440)."""
        name = next((n for n, b in self._nav_buttons.items() if b.isChecked()), None)
        if name and self._app_settings is not None:
            self._app_settings.set(START_LAST, name)

    def show_about(self):
        dialogs.exec_dialog(AboutDialog(self))

    def _build_kill_banner(self) -> QFrame:
        banner = QFrame(objectName="KillBanner")
        row = QHBoxLayout(banner)
        row.setContentsMargins(16, 6, 16, 6)
        row.addWidget(QLabel("Kill switch is on. Every live bot stops at its next check and no new orders go out."))
        row.addStretch()
        off = QPushButton("Turn off")
        off.clicked.connect(lambda: self.kill_btn.setChecked(False))
        row.addWidget(off)
        banner.hide()
        return banner

    def _kill_ui(self, on: bool):
        self.kill_banner.setVisible(on)
        self.kill_btn.setText("Kill switch ON" if on else "Kill switch")
        modes = self.bots.manager.running() and sorted({self.bots.bots.get(n).mode for n in self.bots.manager.running()})
        if on:
            state, text = "kill", "KILL SWITCH ON"
        elif modes:  # dry-run and paper bots run in the app (#157): still no real order
            state, text = "bots", ("PAPER BOTS" if "paper" in modes else "DRY-RUN BOTS") + " · NO REAL ORDERS"
        else:
            state, text = "", "RESEARCH · NO ORDERS"
        self.mode_chip.setProperty("state", state)
        self.mode_chip.setText(text)
        self.mode_chip.setToolTip("The app runs only dry-run and paper bots (Bots page); live bots run with "
                                  "`tradebot bots run --live` or `tradebot bot run --live`.")
        self.mode_chip.style().unpolish(self.mode_chip)
        self.mode_chip.style().polish(self.mode_chip)

    def _refresh_icons(self, theme=None):
        """Recolour the nav icons for the active theme: muted when idle, accent when the page is open."""
        t = theme or self.themes.current
        for btn, glyph in self._nav_icons:
            ic = QIcon()
            ic.addPixmap(pixmap(glyph, t.muted), QIcon.Mode.Normal, QIcon.State.Off)
            ic.addPixmap(pixmap(glyph, t.nav_on), QIcon.Mode.Normal, QIcon.State.On)
            btn.setIcon(ic)

    def toggle_kill(self, on: bool):
        set_kill(on, "gui")
        self._kill_ui(on)
        self.statusBar().showMessage("kill switch ON: live bots stop trading" if on else "kill switch off", 8000)

    def show_alerts(self):
        dialog = AlertsDialog(self)
        self._alerts_dialog = dialog  # for tests
        dialogs.exec_dialog(dialog)

    def show_settings(self):
        """Settings is a page of the window (#191), built the first time it is opened."""
        if self._settings_dialog is None:
            dialog = self._settings_dialog = SettingsDialog(self.themes, self.theme_key, None, embedded=True,
                                                            app_settings=self._app_settings)
            dialog.theme_chosen.connect(self._theme_chosen)
            dialog.glass_motion_chosen.connect(self._glass_motion_chosen)
            dialog.message.connect(lambda text: self.statusBar().showMessage(text, 8000))
            dialog.cache_changed.connect(self._cache_changed)
            dialog.update_check_requested.connect(lambda: self.update_banner.check(manual=True))
            dialog.synced.connect(self._synced)
            dialog.restart_requested.connect(self._restart)
            self.stack.addWidget(dialog)
        self.stack.setCurrentWidget(self._settings_dialog)
        self.settings_btn.setChecked(True)

    def _synced(self):
        """A phone sync wrote the journal, broker files or settings (#336, #345): show them."""
        self.journal.refresh()
        self.chart.synced()
        self.portfolio.synced()

    def _cache_changed(self):
        """Cache switched on/off, resized or cleared in the settings: use it from now on."""
        self.engine.disk = DiskCache.from_config()
        self.engine.clear_memory()

    def showEvent(self, event):
        super().showEvent(event)
        self._sync_blur()  # the native window only exists once shown

    def changeEvent(self, event):
        """A system theme or font change (e.g. the desktop switching to dark mode in the evening) gets the theme's
        fonts back. Here rather than in an app-wide event filter, which would run Python for every
        event (#353). Deferred, so it runs after Qt has finished its own update."""
        super().changeEvent(event)
        if event.type() in SYSTEM_LOOK_CHANGES:
            QTimer.singleShot(0, self.themes.refresh_fonts)

    def _sync_blur(self):
        """Blur behind the window while the Glass theme is on; other themes stay opaque. Falls back to the
        painted gradient when the compositor can't (``blur_active`` stays False)."""
        if self.blur_backend == "none" or not self.isVisible():
            return
        t = self.themes.current  # Liquid's lenses refract the painted backdrop, never the desktop's
        self.backdrop.blur_active = blur.set_blur(self, self.blur_backend, t.glass and not t.liquid)
        self.backdrop.update()

    def _glass_motion_chosen(self, setting: str):
        """The Liquid theme's Glass motion (#373), from the settings: applied and remembered."""
        self.liquid.set_motion(setting)
        if not save_config_value(motion.CONFIG_KEY, setting):
            note = f"glass motion not saved: couldn't write {config_path()}"
            self.statusBar().showMessage(note, 8000)

    def _theme_chosen(self, key: str):
        """Apply a theme picked in the settings and remember it as ``theme`` in the config file (#49)."""
        self.theme_key = key
        self.themes.apply(key)
        if not save_config_value("theme", key):
            self.statusBar().showMessage(f"theme not saved: couldn't write {config_path()}", 8000)


def warm_up(engine: MarketDataEngine, symbols: list[str]) -> None:
    """In the background after startup: the daily cache cleanup, then the watchlist's names and daily
    candles, so opening them later doesn't wait for the network (#63)."""
    if engine.disk is None:
        return
    engine.disk.maybe_cleanup()
    for symbol in symbols:
        try:
            symbol_name(symbol)
            engine.get_ohlc(symbol, "1d", bars=500)
        except Exception as exc:  # offline or unknown symbol: nothing to warm
            log.debug("warm-up of %s failed: %s", symbol, exc)


def app_icon() -> QIcon:
    from tradebot.desktop import ASSETS, ICON_SIZES

    icon = QIcon()
    for size in ICON_SIZES:
        icon.addFile(str(ASSETS / f"tradebot-{size}.png"), QSize(size, size))
    return icon


def main(argv: list[str] | None = None) -> int:
    if updater.apply_pending():  # a downloaded update (#302): swapped in before anything loads from the install
        updater.restart()
    # Qt calls into Python thousands of times for one relayout, and each call waits this long for the GIL while a worker
    # thread computes: with Python's default of 5 ms the window froze for seconds (#352, scripts/bench_gui.py)
    sys.setswitchinterval(0.001)
    quiet_yfinance()
    load_plugins()
    load_combos()
    config = load_config()
    scaled = ui_scale.apply(config)  # Qt reads its scale factors once, when the application starts
    if scaled:
        log.info("interface size: %s", scaled)
    liquid.use_true_colour()  # before the application: its windows' surfaces use it
    app = QApplication(argv if argv is not None else sys.argv)
    app.setApplicationName("tradebot")
    # matches the launcher entry (#213): Wayland shows the entry's icon and name via this id; the dev entry
    # (`tradebot desktop install --dev`) sets TRADEBOT_DESKTOP_ID=tradebot-dev
    QGuiApplication.setDesktopFileName(os.environ.get("TRADEBOT_DESKTOP_ID") or "tradebot")
    app.setWindowIcon(app_icon())
    # touch_mode: "auto" (default, on when a touchscreen is present), "on" or "off"
    mode = str(config.get("touch_mode", "auto")).lower()
    themes = ThemeManager(touch=mode == "on" or (mode == "auto" and has_touchscreen()))
    window = MainWindow(themes, config.get("theme", "graphite"), Settings(), opengl=bool(config.get("gpu_rendering", False)),
                        glass_blur=blur.wants_blur(config),
                        glass_motion=str(config.get(motion.CONFIG_KEY, motion.DEFAULT)),
                        start_page=str(config.get("start_page", "start")))
    window.show()
    if getattr(sys, "frozen", False) and check_enabled():  # a source install's version number says nothing (#302)
        QTimer.singleShot(3000, window.update_banner.check)  # in the background, after the window is up
    if getattr(sys, "frozen", False):
        QTimer.singleShot(1000, window.launcher_banner.start)  # #436
    window.alert_watcher.start()  # price/indicator alerts and scheduled scans while the app is open (#156)
    if os.environ.pop(REOPEN_SETTINGS, None):
        window.show_settings()
    code = app.exec()
    if code == RESTART:
        ui_scale.undo()
        os.environ[REOPEN_SETTINGS] = "1"
        updater.restart()
    return code


if __name__ == "__main__":
    sys.exit(main())
