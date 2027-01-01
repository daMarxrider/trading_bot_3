# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Theme manager: built-in Graphite / Paper (the #191 redesign) and the older Glass / Dark / Light themes, plus user themes from JSON.

A theme is a palette of tokens; one QSS template turns it into a stylesheet,
and the same tokens style the pyqtgraph charts, so every widget follows the
active theme. User themes live in ``~/.config/tradebot/themes/*.json``::

    {"name": "Midnight", "base": "dark", "accent": "#ff6ad5", "bg": "#0b0b1a"}

Any token omitted falls back to the ``base`` theme.

The *Liquid* theme (#373) is glass too, but its panels are real lenses: :mod:`tradebot.gui.liquid`
puts a GLSL lens under each panel that refracts the backdrop behind it. Without OpenGL the panels
keep a tinted fill.

The *glass* theme renders translucent, rounded "frosted" panels above a soft,
blurred-light gradient backdrop drawn by :class:`GlassBackdrop`. It is painted
by the app itself, so it looks the same on every OS and needs no compositor.
"""

from __future__ import annotations

import json
import logging
import math
from collections.abc import Callable
from dataclasses import asdict, dataclass, replace
from pathlib import Path

import numpy as np
from PyQt6.QtCore import QObject, QPointF, QRectF, Qt, pyqtSignal
from PyQt6.QtGui import (
    QBrush,
    QColor,
    QFont,
    QFontDatabase,
    QImage,
    QPainter,
    QRadialGradient,
    QTransform,
)
from PyQt6.QtWidgets import QApplication, QWidget

log = logging.getLogger(__name__)


@dataclass(frozen=True)
class Theme:
    name: str
    bg: str  #: window background (behind panels)
    panel: str  #: card/panel fill, may be translucent rgba
    panel_border: str
    text: str
    muted: str
    accent: str
    up: str  #: rising candles / positive numbers
    down: str  #: falling candles / negative numbers
    grid: str
    input_bg: str
    selection: str
    radius: int = 10
    glass: bool = False
    font: str = "Inter, 'Segoe UI', 'SF Pro Text', 'Noto Sans', sans-serif"
    series: tuple[str, ...] = ("#4cc9f0", "#f72585", "#ffd166", "#06d6a0", "#b388ff", "#ff9f1c")
    accent_ink: str = "#ffffff"  #: text on an accent-filled button
    rail: str = ""  #: navigation rail; empty = the panel colour
    warn: str = "#e9c14c"
    live: str = "#cc2438"  #: fill of the kill-switch / live state; white text on it
    liquid: bool = False  #: panels are glass lenses over the backdrop (#373); implies ``glass``
    rune: bool = False  #: Rune Vibrancy (#376): its own rules on top, shadows under the panels
    radius_sm: int = 0  #: controls' corner radius; 0: half of ``radius``
    menu: str = ""  #: the opaque fill of menus and popups; empty: derived from ``panel``
    num_font: str = ""  #: the family of figures in tables; empty: the theme's font
    #: lights behind a glass theme's panels, as (x, y, x radius, y radius, colour), the centre and
    #: radii a share of the window's width and height; empty: :attr:`GlassBackdrop.BLOBS`
    lights: tuple[tuple[float, float, float, float, str], ...] = ()
    #: the edge style of popups, menus, dropdown lists, dialogs and tooltips: a name in
    #: :data:`tradebot.gui.distress.STYLES` (torn, chipped, ...); empty: plain rectangles (#391)
    edge: str = ""
    edge_ink: str = ""  #: the colour of a distressed edge; empty: ``panel_border``
    headline: str = ""  #: the font stack of titles, navigation and headers; empty: ``font``
    caps: bool = False  #: titles, navigation and table headers in capitals
    qss: str = ""  #: the theme's own style rules, appended last (the same tokens as :data:`QSS`)
    #: the text and icon of the current page's navigation button; empty: ``accent``. A theme
    #: that fills that button with its accent (Extra Edition's ink block) needs another colour
    nav_ink: str = ""
    #: the text size of every widget; 0: :data:`WIDGET_FONT_PX`. A monospace face runs wider and
    #: needs a smaller size to fit the same labels
    font_px: int = 0

    @property
    def nav_on(self) -> str:
        return self.nav_ink or self.accent


PLEX = "'IBM Plex Sans', Inter, 'Segoe UI', 'SF Pro Text', 'Noto Sans', sans-serif"
INTER = "Inter, 'IBM Plex Sans', 'Segoe UI', 'SF Pro Text', 'Noto Sans', sans-serif"
#: a narrow newspaper body face from the system, then the bundled ones: IBM Plex Sans first, as
#: in the other themes (Inter runs wider and cut text off at 1024x640 where no narrow face is)
NARROW = "'Liberation Sans Narrow', 'Nimbus Sans Narrow', 'Arial Narrow', 'IBM Plex Sans', Inter, sans-serif"
#: typewriter figures from the system, then the bundled mono
TYPEWRITER = "'Nimbus Mono PS', 'Courier Prime', 'Liberation Mono', 'Courier New', 'IBM Plex Mono'"
#: Anton is bundled (OFL): a heavy condensed headline face, as Impact is on Windows
ANTON = "Anton, Impact, 'Arial Black', sans-serif"

#: Extra Edition's own rules (#391): ink blocks (the current page, the hovered row, the tables'
#: headers inverted), heavy rules under the navigation and over the page, red as the spot colour
EXTRA_QSS = """
QLabel#Title, QLabel#Brand, QLabel#SidebarTitle {{ font-family: {headline}; font-weight: 400; }}
QLabel#Title {{ font-size: 22px; }}
QLabel#Brand {{ font-size: 21px; }}
QLabel#SidebarTitle {{ font-size: 17px; }}
QLabel#NavGroup {{ color: {text}; font-weight: 700; padding: 2px 8px 0 8px; }}
QPushButton#Nav {{ border-radius: 0; border-bottom: 2px solid {text}; color: {text};
    font-weight: 600; padding: 1px 10px; }}
QPushButton#Nav:hover {{ background: {selection}; color: {text}; }}
QPushButton#Nav:checked {{ background: {text}; color: {menu_bg}; font-weight: 700;
    border-bottom: 2px solid {text}; }}
QHeaderView::section {{ background: {text}; color: {menu_bg}; font-weight: 700; border: none;
    border-right: 1px solid {menu_bg}; }}
QComboBox QAbstractItemView::item:selected, QAbstractItemView#SymbolPopup::item:selected,
QMenu::item:selected {{ background: {text}; color: {menu_bg}; }}
QPushButton#Primary {{ background: {live}; border-color: {live}; color: #ffffff; }}
QTabBar::tab:selected {{ border-bottom: 3px solid {live}; }}
QWidget#Sidebar, #Root > QStackedWidget {{ border-top: 6px solid {text}; }}
"""

#: Letterpress Gazette's own rules (#391): its serif runs taller, so the navigation is tighter
#: to keep every page on the rail at 1024x640
GAZETTE_QSS = """
QPushButton#Nav {{ padding: 1px 10px; }}
QLabel#NavGroup {{ padding: 5px 8px 1px 8px; }}
QLabel#Title, QLabel#Brand, QLabel#SidebarTitle {{ font-weight: 700; }}
"""

#: IBM Plex Mono is bundled (OFL): a terminal's face for everything, figures and all
MONO = "'IBM Plex Mono', 'DejaVu Sans Mono', 'Liberation Mono', monospace"

#: The terminal themes' own rules (#391): inverse video for the current page and the hovered
#: row of a list or menu, titles and table headers lit in the accent; the navigation and buttons
#: tighter, the chart's corner buttons smaller, for the monospace face to fit at 1024x640
TERMINAL_QSS = """
QLabel#Title, QLabel#Brand, QLabel#SidebarTitle {{ color: {accent}; font-weight: 700; }}
QPushButton#Nav {{ border-radius: 0; padding: 3px 10px; }}
QLabel#NavGroup {{ padding: 8px 8px 2px 8px; }}
QToolButton#ChartCorner {{ font-size: 11px; }}
QPushButton {{ padding: 6px 10px; }}
QPushButton#Nav:checked {{ background: {accent}; color: {menu_bg}; font-weight: 700; }}
QHeaderView::section {{ color: {accent}; font-weight: 700; }}
QComboBox QAbstractItemView::item:selected, QAbstractItemView#SymbolPopup::item:selected,
QMenu::item:selected {{ background: {accent}; color: {menu_bg}; }}
"""

#: an old book face from the system (nothing serif is bundled): Noto Serif, Liberation Serif ...
SERIF = "'Noto Serif', 'Liberation Serif', 'DejaVu Serif', 'Droid Serif', Georgia, serif"

BUILTIN: dict[str, Theme] = {
    # the #191 redesign: solid warm-graphite panels, one violet accent, blue-teal up / vermilion down
    "graphite": Theme(
        name="Graphite", bg="#121211", panel="#1a1a18", panel_border="#2d2c28", text="#ece9e1", muted="#a09c91",
        accent="#c4b2ff", up="#43c2d4", down="#ff8453", grid="rgba(255, 255, 255, 0.055)", input_bg="#21211e",
        selection="#2b2740", radius=8, font=PLEX, accent_ink="#17122b", rail="#0d0d0c", warn="#e9c14c", live="#cc2438",
        series=("#43c2d4", "#ff8453", "#e9c14c", "#c4b2ff", "#7ee0a8", "#f08fc0"),
    ),
    "paper": Theme(
        name="Paper", bg="#f1efe8", panel="#fbf9f3", panel_border="#dcd8cb", text="#1d1c18", muted="#5f5c52",
        accent="#5a3fd1", up="#0a7a8c", down="#bf4515", grid="rgba(0, 0, 0, 0.06)", input_bg="#f4f1e9",
        selection="#e4def8", radius=8, font=PLEX, accent_ink="#ffffff", rail="#e8e5db", warn="#916d00", live="#c8203a",
        series=("#0a7a8c", "#bf4515", "#916d00", "#5a3fd1", "#1c7f55", "#b0357f"),
    ),
    # #373: clear chromatic lenses over a near-black backdrop with three coloured lights. ``panel``
    # is the fill a panel keeps when there is no lens (no OpenGL); with one, the lens is the panel
    "liquid": Theme(
        name="Liquid", bg="#05070d", panel="rgba(12, 15, 30, 0.66)",
        panel_border="rgba(255, 255, 255, 0.14)", text="#f4f6ff", muted="#a6acc2", accent="#9db7ff",
        up="#4fe3b0", down="#ff7a93", grid="rgba(255, 255, 255, 0.07)",
        input_bg="rgba(255, 255, 255, 0.08)", selection="rgba(255, 255, 255, 0.12)", radius=20,
        glass=True, liquid=True, font=INTER, accent_ink="#0b1030", rail="rgba(12, 15, 30, 0.66)",
        warn="#ffd27a", live="#cc2438",
        series=("#8fb4ff", "#ffd27a", "#4fe3b0", "#ff7a93", "#c4b2ff", "#7ee0ff"),
    ),
    # #376: Rune's dark tokens (cool neutrals at oklch hue 265) as translucent cards over three
    # coloured lights, Inter for text and Plex Mono for figures. The values are the sketch's
    # (.impeccable/mocks/rune-glass/rune-vibrancy.html), converted from oklch
    "rune": Theme(
        name="Rune Vibrancy", bg="#101218", panel="rgba(23, 24, 27, 0.82)",
        panel_border="rgba(255, 255, 255, 0.06)", text="#eff0f2", muted="#a2a5aa", accent="#4392f7",
        up="#42c070", down="#f75c61", grid="rgba(255, 255, 255, 0.055)",
        input_bg="rgba(255, 255, 255, 0.045)", selection="rgba(255, 255, 255, 0.075)", radius=12,
        radius_sm=8, glass=True, rune=True, font=INTER, num_font="IBM Plex Mono",
        accent_ink="#0b1020", rail="rgba(21, 22, 25, 0.55)", menu="#1b1c20", warn="#ebbd57",
        live="#cc2438", series=("#4392f7", "#f48d2f", "#42c070", "#f75c61", "#b59cf5", "#4fc3d6"),
        lights=((0.08, 0.20, 0.60, 0.70, "#3b3fb0"), (0.30, 0.95, 0.50, 0.60, "#9a3d79"),
                (0.95, 0.10, 0.70, 0.70, "#1d5a73")),
    ),
    # #391: a 1920s "EXTRA!" ticker-tape edition. Yellowed newsprint, black ink, blue up and red
    # down (the accent is the ink itself, so it never reads as either), typewriter figures; popups
    # are torn, crumpled sheets (.../scratchpad/news/extra-edition.html)
    "extra": Theme(
        name="Extra Edition", bg="#d9c582", panel="#ecdca6", panel_border="#9c8650",
        text="#17130c", muted="#4f4128", accent="#17130c", up="#14407f", down="#961c12",
        grid="rgba(23, 19, 12, 0.13)", input_bg="#f6edc8", selection="#d8c47e", radius=2,
        radius_sm=2, font=NARROW, num_font=TYPEWRITER, accent_ink="#f0e2aa", rail="#d9c582",
        menu="#f0e2aa", warn="#6b4500", live="#b3241a", edge="torn", edge_ink="#17130c",
        headline=ANTON, caps=True, qss=EXTRA_QSS, nav_ink="#f0e2aa",
        series=("#14407f", "#b3241a", "#17130c", "#8a5a00", "#2d6a3a", "#6a2c70"),
    ),
    # #391: an 1890s letterpress gazette. Aged paper, brown-black ink, green up, oxblood down, a
    # deep blue accent, a book serif; popups are old cards, cracked and chipped, foxed with age
    # (.../scratchpad/news/gazette-1890.html)
    "gazette": Theme(
        name="Letterpress Gazette", bg="#c8b385", panel="#dccb9f", panel_border="#8a6a3a",
        text="#2a1f14", muted="#54432c", accent="#1f3a63", up="#23472b", down="#74220f",
        grid="rgba(42, 31, 20, 0.13)", input_bg="#eadcb0", selection="#cdb98a", radius=3,
        radius_sm=2, font=SERIF, accent_ink="#f3e9cc", rail="#c8b385", menu="#e8d9ad",
        warn="#5e3810", live="#8a2c1c", edge="chipped", qss=GAZETTE_QSS,
        series=("#1f3a63", "#8a2c1c", "#2d5a37", "#8a5a22", "#5a3f6e", "#2f6b6b"),
    ),
    # #391: a green phosphor CRT. Near-black glass, phosphor green as accent and up, hot pink
    # down, pale green text, monospace throughout; scanlines on the panels, and popups whose edges
    # glitch: chamfered, a corner dropped, bands of rows torn sideways (.../scratchpad/h4x/phosphor.html)
    "phosphor": Theme(
        name="Green Phosphor", bg="#030703", panel="#071107", panel_border="#14361a",
        text="#b6ffc0", muted="#5fb36c", accent="#39ff6a", up="#39ff6a", down="#ff3d6e",
        grid="rgba(57, 255, 106, 0.09)", input_bg="#0a180b", selection="#0a2610", radius=1,
        radius_sm=1, font=MONO, num_font="IBM Plex Mono", accent_ink="#030703", rail="#071107",
        menu="#061006", warn="#e8d44d", live="#b3002d", edge="glitch", edge_ink="#39ff6a",
        qss=TERMINAL_QSS, nav_ink="#061006", font_px=12,
        series=("#39ff6a", "#ff3d6e", "#e8d44d", "#4fd8ff", "#b6ffc0", "#c08cff"),
    ),
    # #391: a cyberpunk deck. Black, cyan as accent and up, magenta down, cool white text,
    # monospace in capitals for the titles; a grid on the panels, popups with cut HUD corners,
    # notched, broken neon borders (.../scratchpad/h4x/neon.html)
    "neon": Theme(
        name="Neon Cyberdeck", bg="#06060c", panel="#0d0d18", panel_border="#26264a",
        text="#e6e6ff", muted="#8a8ab8", accent="#00f0ff", up="#00f0ff", down="#ff2bd6",
        grid="rgba(0, 240, 255, 0.08)", input_bg="#11112a", selection="#1e1e44", radius=1,
        radius_sm=1, font=MONO, num_font="IBM Plex Mono", accent_ink="#06060c", rail="#0d0d18",
        menu="#0b0b16", warn="#ffd166", live="#c0007a", edge="notched", edge_ink="#00f0ff",
        caps=True, qss=TERMINAL_QSS, nav_ink="#0b0b16", font_px=12,
        series=("#00f0ff", "#ff2bd6", "#ffd166", "#7dff8a", "#a78bff", "#ff8a3d"),
    ),
    "glass": Theme(
        name="Glass", bg="#0d1022", panel="rgba(255, 255, 255, 0.07)", panel_border="rgba(255, 255, 255, 0.16)",
        text="#eef1ff", muted="#9aa3c7", accent="#7c9cff", up="#2ee6a6", down="#ff5c8a",
        grid="rgba(255, 255, 255, 0.07)", input_bg="rgba(255, 255, 255, 0.08)", selection="rgba(124, 156, 255, 0.35)",
        radius=16, glass=True,
        accent_ink="#0b1030",  # white on the light accent is 2.6:1, too faint on a checked button
    ),
    "dark": Theme(
        name="Modern Dark", bg="#0f1115", panel="#171a21", panel_border="#262b36", text="#e6e8ee", muted="#8b93a7",
        accent="#3d8bfd", up="#26a69a", down="#ef5350", grid="#232733", input_bg="#1d212a", selection="#2b4a7d",
        radius=8, accent_ink="#0b1020",  # white on this blue is 3.3:1, faint on a checked button
    ),
    "light": Theme(
        name="Light", bg="#f3f5f9", panel="#ffffff", panel_border="#dde2ec", text="#1b2130", muted="#667089",
        accent="#2563eb", up="#0f9d76", down="#dc3545", grid="#e7ebf2", input_bg="#f7f9fc", selection="#cfe0ff",
        radius=8, series=("#2563eb", "#db2777", "#d97706", "#059669", "#7c3aed", "#ea580c"),
    ),
}

QSS = """
* {{ color: {text}; }}
QMainWindow, #Root {{ background: {root_bg}; }}
QDialog {{ background: {bg}; }}
QWidget#Sidebar {{ background: {rail_bg}; border-right: 1px solid {panel_border}; }}
QLabel#NavGroup {{ color: {muted}; font-size: 11px; font-weight: 500; padding: 12px 8px 3px 8px; }}
QFrame#StateOverlay {{ background: {panel}; border: none; }}
QLabel#EmptyTitle {{ font-size: 14px; font-weight: 600; }}
QLabel#Brand {{ font-size: 16px; font-weight: 600; }}
QFrame#Card, QGroupBox {{ background: {panel}; border: 1px solid {panel_border}; border-radius: {radius}px; }}
QGroupBox {{ margin-top: 14px; padding: 10px; }}
QGroupBox::title {{ subcontrol-origin: margin; left: 12px; padding: 0 4px; color: {muted}; }}
QLabel#Title {{ font-size: 18px; font-weight: 600; }}
QFrame#Strip {{ background: {panel}; border: 1px solid {panel_border}; border-radius: {radius}px; }}
QFrame#Stat {{ background: transparent; border: none; border-right: 1px solid {panel_border}; border-radius: 0; }}
QFrame#Stat[last="true"] {{ border-right: none; }}
QLabel#KpiValue {{ font-size: 16px; font-weight: 600; }}
QLabel#KpiText {{ font-size: 13px; font-weight: 500; }}
QLabel#ModeChip[state="bots"] {{ border-color: {warn}; color: {warn}; }}
QLabel#Muted, QLabel#KpiLabel {{ color: {muted}; }}
QLabel#KpiNote {{ color: {muted}; font-size: 12px; }}
/* the ticker strip's pills, in every theme (#373); Liquid's float as lenses */
QFrame#TickerLens {{ background: {input_bg}; border: 1px solid {panel_border};
    border-radius: {radius_sm}px; }}
QFrame#TickerLens:hover {{ background: {selection}; }}
QFrame#TickerLens QLabel {{ background: transparent; }}
QLabel#TickerName {{ font-weight: 650; }}
QLabel#TickerPrice, QLabel#TickerChange {{ font-family: 'IBM Plex Mono'; font-size: 12px; }}
QLabel#DateTile {{ border: 1px solid {panel_border}; border-radius: {radius_sm}px; }}
QLabel#DateTile[estimated="true"] {{ border-style: dashed; }}
QFrame#Segmented {{ border: 1px solid {panel_border}; border-radius: {radius_sm}px; }}
QFrame#Segmented QToolButton {{ background: transparent; border: none; border-radius: 0;
    padding: 3px 10px; color: {muted}; }}
QFrame#Segmented QToolButton:checked {{ background: {selection}; color: {text}; font-weight: 500; }}
QFrame#SegmentKnob {{ background: transparent; border: none; }}
QPushButton {{ background: {input_bg}; border: 1px solid {panel_border}; border-radius: {radius_sm}px; padding: 6px 14px; }}
QPushButton:hover {{ border-color: {accent}; }}
QPushButton:checked, QPushButton#Primary {{ background: {accent}; color: {accent_ink}; border-color: {accent}; }}
QPushButton#Primary {{ font-weight: 600; }}
QPushButton:disabled, QToolButton:disabled {{ color: {muted}; background: transparent; }}
QLabel:disabled, QCheckBox:disabled, QRadioButton:disabled {{ color: {muted}; }}
QLineEdit:disabled, QComboBox:disabled, QAbstractSpinBox:disabled {{ color: {muted}; background: transparent; border-color: {panel_border}; }}
QPushButton#Nav {{ background: transparent; border: none; text-align: left; padding: 7px 10px; border-radius: {radius_sm}px; color: {muted}; }}
QPushButton#Nav:hover {{ background: {nav_hover}; color: {text}; }}
QPushButton#Nav:checked {{ background: {selection}; color: {text}; font-weight: 500; border: none; }}
QPushButton#Kill {{ background: transparent; border: 1px solid {panel_border}; border-radius: 4px; padding: 1px 8px; color: {muted}; min-height: 0; }}
QPushButton#Kill:hover {{ border-color: {live}; color: {text}; }}
QPushButton#Kill:checked {{ background: {live}; border-color: {live}; color: #ffffff; font-weight: 600; }}
QLabel#ModeChip {{ border: 1px solid {panel_border}; border-radius: 4px; padding: 1px 8px; font-weight: 600; font-size: 11px; background: {input_bg}; }}
QLabel#ModeChip[state="kill"] {{ background: {live}; border-color: {live}; color: #ffffff; }}
QFrame#KillBanner {{ background: {live}; }}
QFrame#KillBanner QLabel {{ color: #ffffff; font-weight: 500; }}
QFrame#UpdateBanner, QFrame#LauncherBanner {{ background: {panel}; border: none; border-bottom: 1px solid {panel_border}; }}
QToolButton {{ background: {input_bg}; border: 1px solid {panel_border}; border-radius: {radius_sm}px; padding: 5px 9px; }}
QToolButton:checked {{ background: {accent}; color: {accent_ink}; }}
QToolButton::menu-indicator {{ image: none; }}
/* the icons inside a field (the search of symbol fields) are no buttons of their own: the button
   rules, and touch mode's size and padding, pushed them out of the text's row (#226) */
QLineEdit QToolButton {{ background: transparent; border: none; padding: 0; min-height: 0; }}
QToolButton#ChartCorner {{ padding: 0; min-height: 0; }}
/* the chart's corner buttons sit on its time axis: always an opaque fill (a see-through one shows
   the dates under it), so they read in every theme checked or not, enabled or not */
QToolButton#ChartCorner:!checked {{ background: {corner_bg}; }}
QToolButton#ChartCorner:!checked:hover {{ border-color: {accent}; }}
QToolButton#ChartCorner:disabled {{ background: {corner_bg}; color: {muted}; border-color: {panel_border}; }}
QToolButton#ChartCorner:checked:disabled {{ border-color: {accent}; }}
QTabWidget::pane {{ border: none; }}
QTabBar::tab {{ background: transparent; color: {muted}; border: none; border-bottom: 2px solid transparent; padding: 7px 12px; margin-right: 2px; }}
QTabBar::tab:hover {{ color: {text}; }}
QTabBar::tab:selected {{ color: {text}; font-weight: 500; border-bottom: 2px solid {accent}; }}
QFrame#Chip {{ border: 1px solid {panel_border}; border-radius: {radius_sm}px; }}
QFrame#Chip QToolButton {{ background: transparent; border: none; padding: 3px 6px; }}
QFrame#ChartFrame {{ background: {panel}; border: none; }}
QFrame#ChartFrame[state="idle"] {{ border: 1px solid {panel_border}; }}
QFrame#ChartFrame[state="active"] {{ border: 2px solid {accent}; }}
QFrame#ChartFrame[drop="true"] {{ border: 2px dashed {accent}; background: {selection}; }}
QToolButton#GridCell {{ background: {input_bg}; border: 1px solid {panel_border};
    border-radius: {radius_sm}px; padding: 0; min-height: 0; }}
QToolButton#GridCell:hover {{ border-color: {accent}; }}
QToolButton#GridCell[lit="true"] {{ background: {selection}; border-color: {accent}; }}
QToolButton#GridCell[hov="true"] {{ background: {accent}; border-color: {accent}; }}
QLabel#GridCaption {{ color: {muted}; }}
QFrame#PanelGhost {{ background: {panel}; border: 1px dashed {accent}; }}
QLabel#PanelGhostTitle {{ color: {accent}; font-weight: 500; background: {panel};
    padding: 2px 6px; }}
QFrame#ToolRail {{ background: transparent; border: none; border-right: 1px solid {panel_border}; border-radius: 0; }}
QFrame#ToolRail QToolButton {{ background: transparent; border: none; border-radius: {radius_sm}px; padding: 0;
    min-width: 32px; max-width: 32px; min-height: 32px; max-height: 32px; }}
QFrame#ToolRail QToolButton:hover {{ background: {nav_hover}; }}
QFrame#ToolRail QToolButton:checked {{ background: {selection}; }}
QFrame#ChartSidebar {{ background: {panel}; border: 1px solid {panel_border}; border-radius: {radius}px; }}
QFrame#ChartSidebar QToolButton#SidebarToggle, QFrame#ChartSidebar QToolButton#SidebarTab {{
    background: transparent; border: none; border-radius: {radius_sm}px; padding: 0; min-height: 0; font-size: 24px; }}
QFrame#ChartSidebar QToolButton#SidebarToggle:hover, QFrame#ChartSidebar QToolButton#SidebarTab:hover {{ background: {selection}; }}
QFrame#ChartSidebar QToolButton#SidebarTab:checked {{ background: {selection}; color: {text}; }}
QLabel#SidebarTitle {{ font-weight: 600; font-size: 14px; }}
QFrame#DayCard {{ background: {menu_bg}; border: 1px solid {panel_border}; border-radius: {radius}px; }}
QTextBrowser#CalendarDetail {{
    background: {panel}; color: {text}; border: 1px solid {panel_border};
    border-radius: {radius}px; padding: 6px;
}}
QListWidget#SidebarNews {{ background: transparent; border: none; }}
QListWidget#SidebarNews::item:hover {{ background: {selection}; border-radius: {radius_sm}px; }}
QListWidget#Watchlist {{ background: transparent; border: none; }}
QListWidget#Watchlist::item:hover, QListWidget#Watchlist::item:selected {{ background: {selection}; border-radius: {radius_sm}px; }}
QToolButton#WatchlistRemove {{ background: transparent; border: none; color: {muted}; }}
QToolButton#WatchlistRemove:hover {{ color: {down}; }}
QLineEdit, QComboBox, QAbstractSpinBox, QPlainTextEdit {{
    background: {input_bg}; border: 1px solid {panel_border}; border-radius: {radius_sm}px; padding: 5px 8px;
    selection-background-color: {selection};
}}
QLineEdit:focus, QComboBox:focus, QAbstractSpinBox:focus, QPlainTextEdit:focus {{ border-color: {accent}; }}
QComboBox::drop-down {{ subcontrol-origin: padding; subcontrol-position: center right; width: 22px; border: none; background: transparent; }}
QDateEdit::drop-down {{ subcontrol-origin: padding; subcontrol-position: center right; width: 22px; border: none; background: transparent; }}
QDateEdit::down-arrow {{ image: url({spin_down}); width: 10px; height: 10px; }}
QComboBox::down-arrow {{ image: url({spin_down}); width: 10px; height: 10px; }}
QAbstractSpinBox::up-button {{ subcontrol-origin: border; subcontrol-position: top right; width: 18px; border: none; background: transparent; }}
QAbstractSpinBox::down-button {{ subcontrol-origin: border; subcontrol-position: bottom right; width: 18px; border: none; background: transparent; }}
QAbstractSpinBox::up-arrow {{ image: url({spin_up}); width: 10px; height: 10px; }}
QAbstractSpinBox::down-arrow {{ image: url({spin_down}); width: 10px; height: 10px; }}
QAbstractSpinBox::up-button:hover, QAbstractSpinBox::down-button:hover {{ background: {selection}; }}
QCalendarWidget QWidget {{ background: {menu_bg}; color: {text}; alternate-background-color: {menu_bg}; }}
QCalendarWidget QWidget#qt_calendar_navigationbar {{ border-bottom: 1px solid {panel_border}; }}
QCalendarWidget QToolButton {{ background: transparent; border: none; color: {text}; font-weight: 600; padding: 4px 8px; }}
QCalendarWidget QToolButton:hover {{ background: {selection}; }}
QCalendarWidget QToolButton#qt_calendar_prevmonth, QCalendarWidget QToolButton#qt_calendar_nextmonth {{ font-size: 18px; }}
QCalendarWidget QAbstractItemView {{ selection-background-color: {accent}; selection-color: {accent_ink}; outline: 0; }}
QCalendarWidget QAbstractItemView:disabled {{ color: {muted}; }}
/* a dropdown's list drops below its box. In the style's default (combobox-popup: 1) Qt pads the
   list with a margin above and below that the style paints from the system palette: a white band
   at both ends of every list, in every theme. The list's own rule never reaches that margin */
QComboBox {{ combobox-popup: 0; }}
QComboBox QAbstractItemView, QMenu, QAbstractItemView#SymbolPopup {{ background: {menu_bg}; border: 1px solid {panel_border}; selection-background-color: {selection}; }}
/* the hovered item: the theme's selection fill under the theme's text (the system's highlighted
   text is white, unreadable on a light theme's selection), no focus frame around it; the items
   as roomy as a menu's, their text in line with the box's */
QComboBox QAbstractItemView {{ selection-color: {text}; outline: 0; }}
QComboBox QAbstractItemView::item {{ padding: 4px 8px; }}
QMenu::item {{ padding: 5px 22px; }}
QFrame#PaneDropLine {{ background: {accent}; border: none; }}
QFrame#Popover {{ background: {menu_bg}; border: 1px solid {border_strong}; }}
QFrame#Popover QScrollArea, QWidget#PopoverBody {{ background: transparent; }}
QLabel#GroupHead {{ color: {muted}; font-size: 11px; font-weight: 600; padding: 4px 0 2px 0; }}
QFrame#Popover QCheckBox, QLabel#Names {{ font-family: 'IBM Plex Mono'; font-size: 12px; }}
QLabel#Names {{ color: {muted}; background: transparent; }}
QLabel#Names[none="true"] {{ color: {warn}; }}
QLabel#LinkText {{ color: {accent}; background: transparent; }}
QLabel#Count {{ color: {muted}; font-family: 'IBM Plex Mono'; font-size: 12px; }}
QPushButton#IndicatorSummary {{ text-align: left; padding: 0; }}
QToolButton#Link {{ background: transparent; border: none; color: {accent}; padding: 2px 4px; }}
QToolButton#Link:hover {{ color: {accent_hover}; }}
QMenu QPushButton#LoadoutName {{ background: transparent; border: none; border-radius: 0; text-align: left; padding: 5px 22px; }}
QMenu QPushButton#LoadoutName:hover {{ background: {selection}; }}
QMenu QToolButton#LoadoutDelete {{ background: transparent; border: none; color: {muted}; padding: 2px 8px; }}
QMenu QToolButton#LoadoutDelete:hover {{ color: {down}; }}
QMenu::item:selected {{ background: {selection}; }}
QTableView, QListWidget {{ background: {panel}; border: 1px solid {panel_border}; border-radius: {radius}px;
    gridline-color: {grid}; selection-background-color: {selection}; selection-color: {text}; alternate-background-color: {alt_row}; }}
QHeaderView {{ background: transparent; }}
QHeaderView::section {{ background: transparent; color: {muted}; border: none; border-bottom: 1px solid {panel_border}; padding: 6px; }}
QTableCornerButton::section {{ background: transparent; border: none; }}
QSplitter::handle {{ background: transparent; }}
QSplitter::handle:hover, QSplitter::handle:pressed {{ background: {selection}; border-radius: 3px; }}
QScrollArea#Pane {{ background: transparent; border: none; }}
QScrollArea#Pane > QWidget#qt_scrollarea_viewport {{ background: transparent; }}
QScrollBar:vertical, QScrollBar:horizontal {{ background: transparent; width: 10px; height: 10px; }}
QScrollBar::handle {{ background: {panel_border}; border-radius: 5px; min-height: 24px; min-width: 24px; }}
QScrollBar::add-line, QScrollBar::sub-line {{ width: 0; height: 0; }}
QProgressBar {{ background: {input_bg}; border: none; border-radius: 4px; height: 8px; text-align: center; }}
QProgressBar::chunk {{ background: {accent}; border-radius: 4px; }}
QStatusBar {{ color: {muted}; background: {status_bg}; border-top: 1px solid {panel_border}; }}
QStatusBar::item {{ border: none; }}
QProgressBar {{ text-align: center; }}
QToolTip {{ background: {menu_bg}; color: {text}; border: 1px solid {panel_border}; }}
QDialog#SymbolDialog, QDialog#StudyDialog {{ background: {menu_bg}; border: 1px solid {border_strong}; }}
QFrame#SymbolSearchBar {{ border: none; border-bottom: 1px solid {panel_border}; }}
QLineEdit#SymbolQuery {{ background: transparent; border: none; padding: 0; font-size: 15px; font-weight: 500; }}
QFrame#RatioToken {{ background: {selection}; border-radius: {radius_sm}px; }}
QFrame#RatioToken QLabel {{ background: transparent; font-weight: 600; }}
QFrame#SymbolChips {{ border: none; border-bottom: 1px solid {panel_border}; }}
QScrollArea#SymbolChipScroll, QWidget#SymbolChipBody {{ background: transparent; border: none; }}
QFrame#SymbolChip {{ background: {nav_hover}; border: 1px solid {panel_border}; border-radius: {radius_sm}px; }}
QFrame#SymbolChip QLabel {{ background: transparent; font-weight: 500; }}
QFrame#SymbolChip QLabel#Muted {{ font-weight: 400; font-size: 12px; }}
QToolButton#SymbolIconButton {{ background: transparent; border: none; border-radius: {radius_sm}px; padding: 4px; }}
QToolButton#SymbolIconButton:hover {{ background: {nav_hover}; }}
QLabel#RatioNote {{ background: {selection}; color: {text}; padding: 7px 14px; }}
QListWidget#SymbolRail {{ background: {rail_bg}; border: none; border-right: 1px solid {panel_border}; border-radius: 0; padding: 8px; outline: 0; }}
QListWidget#SymbolRail::item {{ border-radius: {radius_sm}px; color: {muted}; padding-left: 10px; }}
QListWidget#SymbolRail::item:hover {{ background: {nav_hover}; }}
QListWidget#SymbolRail::item:selected {{ background: {selection}; }}
QTableView#SymbolTable {{ background: transparent; border: none; border-radius: 0; outline: 0; }}
QTableView#SymbolTable::item {{ padding: 0 6px; border: none; }}
QTableView#SymbolTable::item:selected {{ background: {selection}; color: {text}; }}
QTableView#SymbolTable QHeaderView::section {{ padding: 6px 6px; }}
QLabel#SymbolEmpty {{ color: {muted}; padding: 40px; }}
QFrame#SymbolFooter {{ border: none; border-top: 1px solid {panel_border}; }}
"""

#: Appended for the Liquid theme (#373): a panel with a lens under it ("lensed") draws no fill or
#: border of its own, the lens is its surface; lists and tables inside it stay clear so the glass
#: shows through.
LIQUID_QSS = """
QFrame#Card[lensed="true"], QFrame#Strip[lensed="true"], QFrame#ChartSidebar[lensed="true"],
QWidget#Sidebar[lensed="true"], QFrame#ToolBarDock[lensed="true"],
QFrame#ToolDock[lensed="true"] {{ background: transparent; border-color: transparent; }}
QFrame#ToolBarDock, QFrame#ToolDock {{ background: {panel}; border: 1px solid {panel_border};
    border-radius: {radius}px; }}
QFrame#ChartFrame {{ background: transparent; }}
QFrame#ToolDock QFrame#ToolRail {{ border: none; }}
QFrame#TickerLens[lensed="true"] {{ background: transparent; border-color: transparent; }}
QMenu {{ background: transparent; border: none; padding: 6px; }}
QMenu::item {{ border-radius: 8px; padding: 5px 22px; }}
QMenu::separator {{ height: 1px; background: {panel_border}; margin: 4px 10px; }}
QComboBox QAbstractItemView, QAbstractItemView#SymbolPopup {{ background: transparent; border: none;
    padding: 4px; outline: 0; }}
QComboBox QAbstractItemView::item, QAbstractItemView#SymbolPopup::item {{ border-radius: 8px;
    padding: 4px 8px; }}
QComboBox QAbstractItemView::item:selected, QAbstractItemView#SymbolPopup::item:selected {{
    background: {selection}; color: {text}; }}
QToolTip {{ background: transparent; border: none; padding: 5px 9px; }}
QDialog, QDialog#SymbolDialog, QDialog#StudyDialog {{ background: transparent; border: none; }}
QFrame[lensed="true"] QTableView, QFrame[lensed="true"] QListWidget {{
    background: transparent; border-color: transparent; }}
QPushButton:hover {{ background: {selection}; border-color: {panel_border}; }}
"""


#: Appended for a theme with distressed edges (#391): the popups draw no fill or border of their
#: own (:mod:`tradebot.gui.distress` paints the sheet under them, shaped) and keep their content
#: ``edge_pad`` px clear of the torn edge; the panels get a paper tile with its grain and stains.
EDGE_QSS = """
QMenu {{ background: transparent; border: none; padding: {edge_pad}px; }}
QMenu::item {{ background: transparent; padding: 5px 22px; }}
QMenu::item:selected {{ background: {selection}; }}
QMenu::separator {{ height: 1px; background: {panel_border}; margin: 4px 10px; }}
QComboBox QAbstractItemView, QAbstractItemView#SymbolPopup {{ background: transparent; border: none;
    padding: {edge_pad}px; outline: 0; }}
QComboBox QAbstractItemView::item:selected, QAbstractItemView#SymbolPopup::item:selected {{
    background: {selection}; color: {text}; }}
QToolTip {{ background: transparent; border: none; padding: 6px 10px; }}
QDialog, QDialog#SymbolDialog, QDialog#StudyDialog {{ background: transparent; border: none; }}
QFrame#Popover {{ background: transparent; border: none; padding: {edge_pad}px; }}
QHeaderView::section {{ font-weight: 600; }}
QToolButton#DistressClose {{ background: transparent; border: none; padding: 0; }}
QToolButton#DistressClose:hover {{ background: {selection}; }}
QScrollBar:vertical {{ width: 8px; }}
QScrollBar:horizontal {{ height: 8px; }}
QScrollBar::handle {{ margin: 2px; border-radius: 2px; }}
"""


#: The checkbox and radio indicators, appended in every theme but Rune Vibrancy, whose style
#: draws them as switches (#376): a rule here would take the drawing back from the style.
CHECK_QSS = """
QCheckBox::indicator, QRadioButton::indicator {{ width: 14px; height: 14px; border: 1.5px solid {border_strong}; background: {input_bg}; }}
QCheckBox::indicator {{ border-radius: 3px; }}
QRadioButton::indicator {{ border-radius: 8px; }}
QCheckBox::indicator:hover, QRadioButton::indicator:hover {{ border-color: {accent}; }}
QCheckBox::indicator:checked {{ background: {accent}; border-color: {accent}; image: url({check_img}); }}
QRadioButton::indicator:checked {{ background: {accent}; border-color: {accent}; }}
QCheckBox::indicator:disabled, QRadioButton::indicator:disabled {{ border-color: {panel_border}; }}
"""


#: Appended for Rune Vibrancy (#376): quiet fills instead of outlines for hover and press, the
#: navigation as a translucent pane over the lights.
RUNE_QSS = """
QPushButton {{ background: {input_bg}; border: 1px solid {panel_border}; font-weight: 500; }}
QPushButton:hover, QToolButton:hover {{ background: {hover}; border-color: {panel_border}; }}
QPushButton:pressed, QToolButton:pressed {{ background: {press}; }}
QPushButton:checked, QPushButton#Primary, QToolButton:checked {{ background: {accent};
    color: {accent_ink}; border-color: {accent}; }}
QPushButton#Primary:hover {{ background: {accent_hover}; border-color: {accent_hover}; }}
QPushButton#Nav {{ font-weight: 400; }}
QPushButton#Nav:hover {{ background: {hover}; }}
QPushButton#Nav:checked {{ background: {press}; }}
QFrame#Segmented {{ background: {input_bg}; border: none; padding: 2px; }}
QFrame#Segmented QToolButton {{ border-radius: 6px; padding: 3px 10px; }}
QFrame#Segmented QToolButton:checked {{ background: transparent; color: {text}; }}
QFrame#SegmentKnob {{ background: {indicator}; border-radius: 6px; }}
QTabBar::tab:selected {{ border-bottom-color: {accent}; }}
QHeaderView::section {{ font-weight: 500; }}
QFrame#Card[tinted="true"], QFrame#Strip[tinted="true"], QFrame#ChartSidebar[tinted="true"] {{
    background: transparent; }}
"""


#: CHECK_QSS's boxes in touch mode
TOUCH_CHECK = "QCheckBox::indicator {{ width: 24px; height: 24px; }}\n"

#: Appended in touch mode: finger-sized hit targets (~40 px) and grabbable scrollbars.
TOUCH_QSS = """
QPushButton, QToolButton {{ min-height: 30px; padding: 8px 16px; }}
QPushButton#Nav {{ min-height: 34px; padding: 12px 16px; }}
QFrame#ToolRail QToolButton {{ min-width: 44px; max-width: 44px; min-height: 44px; max-height: 44px; padding: 0; }}
QLineEdit, QComboBox, QAbstractSpinBox {{ min-height: 30px; }}
QSpinBox::up-button, QSpinBox::down-button, QDoubleSpinBox::up-button, QDoubleSpinBox::down-button {{ width: 28px; }}
QComboBox QAbstractItemView::item, QMenu::item, QAbstractItemView#SymbolPopup::item {{ min-height: 36px; padding: 6px 24px; }}
QTableView {{ font-size: 14px; }}
QHeaderView::section {{ padding: 10px 6px; }}
QScrollBar:vertical, QScrollBar:horizontal {{ width: 18px; height: 18px; }}
QScrollBar::handle {{ border-radius: 9px; min-height: 48px; min-width: 48px; }}
"""


def _luma(color: str) -> float:
    c = QColor(color)
    return (0.299 * c.red() + 0.587 * c.green() + 0.114 * c.blue()) / 255


def _mix(base: str, other: str, amount: float) -> str:
    """``base`` moved ``amount`` of the way towards ``other``; a translucent (rgba) base is returned as it is."""
    if base.startswith("rgba") or other.startswith("rgba"):
        return base
    a, b = QColor(base), QColor(other)
    return QColor(*(round(x + (y - x) * amount) for x, y in ((a.red(), b.red()), (a.green(), b.green()), (a.blue(), b.blue())))).name()


def _opaque(color: str, fallback: str) -> str:
    return fallback if color.startswith("rgba") else color


def stylesheet(t: Theme, touch: bool = False) -> str:
    extra = (LIQUID_QSS if t.liquid else "") + (RUNE_QSS if t.rune else CHECK_QSS)
    extra += EDGE_QSS if t.edge else ""
    extra += _tile_rule(t) + t.qss
    touch_qss = TOUCH_QSS + ("" if t.rune else TOUCH_CHECK)
    menu_bg = t.menu or _opaque(t.panel, "#0e1124" if t.liquid else "#1a1e36")
    return (QSS + extra + (touch_qss if touch else "")).format(
        **{**asdict(t), "radius_sm": t.radius_sm or max(4, t.radius // 2)},
        root_bg="transparent" if t.glass else t.bg,
        hover="rgba(255, 255, 255, 0.045)", press="rgba(255, 255, 255, 0.075)",
        indicator="#4e5053", accent_hover=_mix(t.accent, "#ffffff", 0.12),
        # a control's outline (unchecked boxes): 3:1 against the panels. A translucent border
        # can't be mixed, so a glass theme's comes from its (solid) background
        border_strong=_mix(t.bg if t.panel_border.startswith("rgba") else t.panel_border, t.text,
                           0.4 if t.panel_border.startswith("rgba") else 0.3),
        check_img=(ICON_DIR / ("check-light.svg" if _luma(t.accent_ink) > 0.5 else "check-dark.svg")).as_posix(),
        spin_up=(ICON_DIR / "spin-up.svg").as_posix(),
        spin_down=(ICON_DIR / "spin-down.svg").as_posix(),
        rail_bg=t.rail or (t.bg if t.glass else t.panel),
        nav_hover=t.selection if t.glass else t.input_bg,
        status_bg=t.bg if t.glass else (t.rail or t.panel),  # the status bar sits outside the glass backdrop
        menu_bg=menu_bg,
        corner_bg=_opaque(t.input_bg, menu_bg),  # a glass theme's input fill is see-through
        alt_row="rgba(255,255,255,0.025)" if t.glass else t.input_bg,
        **_edge_tokens(t),
    )


def _edge_tokens(t: Theme) -> dict[str, str | int]:
    """EDGE_QSS's tokens for a theme with distressed edges (#391), else none."""
    if not t.edge:
        return {}
    from tradebot.gui import distress

    pad = math.ceil(distress.depth(t.edge, "menu")) + 1  # the popups' content clear of the edge
    return {"edge_pad": pad}


def _tile_rule(t: Theme) -> str:
    """The panels' paper tile (#391) as a style rule, braces doubled for the template; none
    without an edge style or if the tile couldn't be written."""
    if not t.edge:
        return ""
    from tradebot.gui import distress

    path = distress.tile(t)
    if not path:
        return ""
    quoted = json.dumps(path).replace("{", "{{").replace("}", "}}")
    return ("QFrame#Card, QGroupBox, QFrame#Strip, QFrame#ChartSidebar, QWidget#Sidebar, "
            f"QFrame#DayCard {{{{ background-image: url({quoted}); }}}}\n")


#: A chart's own stylesheet in a glass theme: its view is see-through, over the panel. Only the
#: view: a rule with no selector would also clear the buttons in it (the corner buttons' fill,
#: #376)
GLASS_VIEW = "QGraphicsView { background: transparent; }"


def plot_background(plot, t: Theme) -> None:
    """A plot's background in theme ``t``: the panel's fill, or in a glass theme see-through
    over the card it sits in. Both halves are needed: with no background of its own and no
    :data:`GLASS_VIEW`, the view paints the palette's light grey (the Pairs page, #376)."""
    plot.setBackground(None if t.glass else qcolor(t.panel))
    plot.setStyleSheet(GLASS_VIEW if t.glass else "")


def style_plot(plot, t: Theme, axes: tuple[str, ...] = ("left", "bottom")) -> None:
    """:func:`plot_background` and the theme's colours on ``axes``: the labels muted, the lines
    the panel's border."""
    import pyqtgraph as pg

    plot_background(plot, t)
    for name in axes:
        plot.getAxis(name).setTextPen(pg.mkPen(qcolor(t.muted)))
        plot.getAxis(name).setPen(pg.mkPen(qcolor(t.panel_border)))

THEME_COLORS = ("up", "down", "accent", "muted", "text", "grid", "panel_border", "selection")


def resolve_color(t: Theme, spec: str) -> str:
    """A style colour for theme ``t``: theme tokens (``"up"``, ``"series[2]"``, …) or a literal CSS colour."""
    if spec.startswith("series[") and spec.endswith("]"):
        return t.series[int(spec[7:-1]) % len(t.series)]
    return getattr(t, spec) if spec in THEME_COLORS else spec


def qcolor(css: str) -> QColor:
    """Parse ``#rrggbb`` or ``rgba(r, g, b, a)`` (a in 0..1)."""
    if css.startswith("rgba"):
        r, g, b, a = (float(v) for v in css[css.index("(") + 1 : -1].split(","))
        return QColor(int(r), int(g), int(b), int(a * 255))
    return QColor(css)


#: the noise that brings 16-bit gradients down to 8 bits without bands: added below the cut
_NOISE = np.random.default_rng(373).integers(0, 256, (64, 64, 1), dtype=np.uint16)


def smooth_image(w: float, h: float, dpr: float, paint: Callable[[QPainter], None]) -> QImage:
    """``paint`` (a ``w`` x ``h`` picture of wide, soft gradients) without bands: drawn at 16 bits
    a channel, then cut to 8 with a little noise. At 8 bits a slow fade steps from one value to
    the next in rings, which glass bends into wavy contours (#376); browsers dither theirs."""
    # rounded up: an image a fraction of a pixel short of the window wraps a row at its edge
    width, height = (max(1, math.ceil(round(v * dpr, 6))) for v in (w, h))
    deep = QImage(width, height, QImage.Format.Format_RGBA64_Premultiplied)
    deep.setDevicePixelRatio(dpr)
    p = QPainter(deep)
    paint(p)
    p.end()
    out = QImage(width, height, QImage.Format.Format_RGBA8888_Premultiplied)
    src = np.frombuffer(deep.constBits().asarray(deep.sizeInBytes()), np.uint16)
    src = src.reshape(height, deep.bytesPerLine() // 8, 4)
    dst = np.frombuffer(out.bits().asarray(out.sizeInBytes()), np.uint8)
    dst = dst.reshape(height, out.bytesPerLine() // 4, 4)
    noise = np.tile(_NOISE, (1, width // 64 + 1, 1))[:, :width]
    for y in range(0, height, 64):  # in bands: the whole frame at once took 0.5 s at 2880 px
        band = src[y:y + 64, :width]
        dst[y:y + 64, :width] = np.minimum((band >> 8) + (((band & 255) + noise[:len(band)]) >> 8),
                                           255)
    out = out.convertToFormat(QImage.Format.Format_ARGB32_Premultiplied)
    out.setDevicePixelRatio(dpr)
    return out


FONT_DIR = Path(__file__).with_name("assets") / "fonts"
ICON_DIR = Path(__file__).with_name("assets") / "icons"
_FONTS_LOADED = "tradebot_fonts_loaded"  #: property set on the application that has the bundled fonts


def load_fonts() -> None:
    """Register the bundled IBM Plex fonts with Qt, once per application (#191): a new QApplication starts with an
    empty font database, so a flag for the whole process would leave a second one without them (#361). A missing
    file just means the fallback fonts."""
    app = QApplication.instance()
    if app is None or app.property(_FONTS_LOADED):
        return
    app.setProperty(_FONTS_LOADED, True)
    for path in sorted(FONT_DIR.glob("*.ttf")):
        if QFontDatabase.addApplicationFont(str(path)) < 0:
            log.warning("could not load font %s", path)


WIDGET_FONT_PX = 13  #: the text size of every widget, unless a style rule sets another


def theme_fonts(theme: Theme) -> tuple[QFont, QFont]:
    """The app's default font (the theme's family at the platform's size: what pyqtgraph and painters use)
    and the font of every widget (the same family at :attr:`Theme.font_px`)."""
    default = QFont()
    default.setFamilies([f.strip().strip("'") for f in theme.font.split(",")])
    widget = QFont(default)
    widget.setPixelSize(theme.font_px or WIDGET_FONT_PX)
    return default, widget


def set_fonts(theme: Theme) -> None:
    """The fonts of ``theme``, set only when they change: a new font goes to every widget.

    Widgets get theirs as the application font of the class ``QWidget``, not through a ``* { font }`` style
    rule: that rule made every widget's font change on each theme switch and re-laid out the whole app,
    about a third of the switch (#354). Unlike the rule, it doesn't override a font a widget sets itself."""
    default, widget = theme_fonts(theme)
    if QApplication.font() != default:
        QApplication.setFont(default)  # this also drops the class fonts
    if QApplication.font("QWidget") != widget:
        QApplication.setFont(widget, "QWidget")


_FIGURES: dict[tuple[str, str], QFont] = {}


def figures_font() -> QFont | None:
    """The font of figures in tables in the active theme (Plex Mono in Rune Vibrancy, #376), at
    the widgets' size; None where the theme sets none, so tables keep their own."""
    t = _active_theme()
    if t is None or not t.num_font:
        return None
    widget = QApplication.font("QWidget")
    key = (t.num_font, widget.key())
    if key not in _FIGURES:
        font = QFont(widget)
        font.setFamilies([f.strip().strip("'") for f in t.num_font.split(",")])
        _FIGURES[key] = font
    return _FIGURES[key]


def _active_theme():
    """The theme of the active manager, or None: for the popup glass's event filter, which must
    never raise."""
    return ThemeManager.active.current if ThemeManager.active is not None else None


class ThemeManager(QObject):
    changed = pyqtSignal(object)
    #: the manager that styled the app last: what popups without a manager of their own read colours from
    active: ThemeManager | None = None

    def __init__(self, user_dir: Path | None = None, touch: bool = False):
        super().__init__()
        self.touch = touch
        self.themes: dict[str, Theme] = dict(BUILTIN)
        self.themes.update(self._load_user_themes(user_dir or Path("~/.config/tradebot/themes").expanduser()))
        self.current: Theme = self.themes["graphite"]
        from tradebot.gui import liquid_popups

        liquid_popups.remember_style()  # before any stylesheet hides its name (#373)

    @staticmethod
    def _load_user_themes(directory: Path) -> dict[str, Theme]:
        out = {}
        for path in sorted(directory.glob("*.json")) if directory.is_dir() else []:
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
                base = BUILTIN.get(data.pop("base", "dark"), BUILTIN["dark"])
                if "series" in data:
                    data["series"] = tuple(data["series"])
                if data.get("edge"):
                    from tradebot.gui import distress

                    if data["edge"] not in distress.STYLES:
                        log.warning("theme %s: no edge style %r (there are %s), plain edges",
                                    path, data["edge"], ", ".join(distress.STYLES))
                        data["edge"] = ""
                out[path.stem] = replace(base, **data)
            except Exception:
                log.exception("invalid theme file %s", path)
        return out

    def apply(self, key: str) -> Theme:
        theme = self.themes[key]
        self.current = theme
        ThemeManager.active = self
        app = QApplication.instance()
        load_fonts()
        # glass popups (#373), switches (#376), dropdown lists as wide as their items: from the
        # first theme on, it does nothing else in the other themes
        from tradebot.gui import liquid_popups

        liquid_popups.install(_active_theme)
        app.setStyleSheet(stylesheet(theme, self.touch))
        set_fonts(theme)
        self.changed.emit(theme)
        return theme

    def refresh_fonts(self) -> None:
        """Set the current theme's fonts again after the system changed its theme or fonts (dark
        mode in the evening, another UI font). Qt may rebuild its fonts per class from the platform
        then, which would leave widgets at the platform size until the next theme switch. Nothing
        happens if they're still right. Only the manager that styled the app last does it: another
        window's manager would put its own theme's fonts back, and two would take turns."""
        if ThemeManager.active is self:
            set_fonts(self.current)


class GlassBackdrop(QWidget):
    """Window background: base colour plus large, soft colour blobs.

    Painted with wide radial gradients, which read as heavily blurred light
    behind the translucent panels (the glassmorphism look) at negligible cost.
    For non-glass themes it simply fills the theme background.
    """

    BLOBS = ((0.12, 0.18, 0.55, "#5b5bf7"), (0.85, 0.12, 0.45, "#c13cff"),
             (0.70, 0.90, 0.60, "#00b3c7"), (0.20, 0.95, 0.40, "#ff4f8b"))

    # with real compositor blur behind the window (#7) the gradient is only a tint on top of it
    BLUR_BASE_ALPHA = 150
    BLUR_BLOB_ALPHA = 70

    def __init__(self, manager: ThemeManager, parent=None):
        super().__init__(parent)
        self.manager = manager
        self.blur_active = False
        #: draws the Liquid theme's backdrop (#373), ``paint(painter)`` covers the whole widget;
        #: set by :class:`tradebot.gui.liquid.LiquidController`
        self.liquid_painter = None
        #: the panels' rectangles and corner radii, for their shadows (Rune Vibrancy, #376); set by
        #: :class:`tradebot.gui.vibrancy.Shadows`
        self.panel_rects = None
        self.setObjectName("Root")
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        manager.changed.connect(lambda _: self.update())

    def paintEvent(self, event):
        t = self.manager.current
        p = QPainter(self)
        if t.liquid:
            if self.liquid_painter is not None:
                self.liquid_painter(p)
            else:  # no controller (a test): the lights without the panels' shadows
                from tradebot.gui.liquid import paint_backdrop

                paint_backdrop(p, self.width(), self.height(), [], 0.0)
            p.end()
            return
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        base = QColor(t.bg)
        blurred = self.blur_active and t.glass
        if blurred:
            base.setAlpha(self.BLUR_BASE_ALPHA)
            p.setCompositionMode(QPainter.CompositionMode.CompositionMode_Source)
        p.fillRect(self.rect(), base)
        p.setCompositionMode(QPainter.CompositionMode.CompositionMode_SourceOver)
        if t.lights and not blurred:
            p.drawImage(QPointF(0, 0), self._lights_image(t))
        elif t.lights:
            self._paint_lights(p, t, self.BLUR_BLOB_ALPHA * 2)
        if t.lights:
            if self.panel_rects is not None:
                from tradebot.gui.liquid import _paint_shadows

                _paint_shadows(p, self.width(), self.height(), self.panel_rects())
        elif t.glass:
            p.drawImage(QPointF(0, 0), self._blobs_image(blurred))
        p.end()

    def _blobs_image(self, blurred: bool) -> QImage:
        """The Glass theme's colour blobs on transparent, drawn again only for another size: four
        window-sized gradients on every paint cost ~7 ms, a page switch included."""
        dpr = self.devicePixelRatioF()
        w, h = self.width(), self.height()
        key = (w, h, dpr, blurred)
        cached = getattr(self, "_blobs", None)
        if cached is not None and cached[0] == key:
            return cached[1]
        image = QImage(max(1, round(w * dpr)), max(1, round(h * dpr)),
                       QImage.Format.Format_ARGB32_Premultiplied)
        image.setDevicePixelRatio(dpr)
        image.fill(Qt.GlobalColor.transparent)
        p = QPainter(image)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        for fx, fy, fr, color in self.BLOBS:
            grad = QRadialGradient(QPointF(fx * w, fy * h), fr * max(w, h))
            c = QColor(color)
            c.setAlpha(self.BLUR_BLOB_ALPHA if blurred else 110)
            grad.setColorAt(0.0, c)
            c.setAlpha(0)
            grad.setColorAt(1.0, c)
            p.fillRect(QRectF(0, 0, w, h), grad)
        p.end()
        self._blobs = (key, image)
        return image

    def _lights_image(self, t: Theme) -> QImage:
        """The base and the lights, without bands; drawn again only for another size or theme."""
        return self.tinted_image(t, 0)

    def tinted_image(self, t: Theme, depth: int) -> QImage:
        """The base and the lights under ``depth`` layers of panel (a card: 1, a card in a card:
        2), blended at 16 bits and then cut to 8 with noise (:func:`smooth_image`). Painted over
        the dithered lights at 8 bits, a translucent panel lets through too little of the noise
        and the steps come back as rings (#376), so the panels paint their part of this instead
        (:class:`tradebot.gui.vibrancy.Shadows`). Drawn again only for another size or theme."""
        dpr = self.devicePixelRatioF()
        key = (self.width(), self.height(), dpr, t.lights, t.bg, t.panel)
        cache = getattr(self, "_tinted", None)
        if cache is None or cache[0] != key:
            cache = self._tinted = (key, {})
        images = cache[1]
        if depth not in images:
            def paint(p: QPainter):
                p.fillRect(self.rect(), QColor(t.bg))
                self._paint_lights(p, t, 255)
                for _ in range(depth):
                    p.fillRect(self.rect(), qcolor(t.panel))

            images[depth] = smooth_image(self.width(), self.height(), dpr, paint)
        return images[depth]

    def _paint_lights(self, p: QPainter, t: Theme, alpha: int) -> None:
        """The theme's lights: ellipses of colour fading out by 70 % of their radii, as the CSS
        ``radial-gradient(rx ry at x y, colour 0, transparent 70%)`` of the sketch."""
        w, h = self.width(), self.height()
        for x, y, rx, ry, color in t.lights:
            grad = QRadialGradient(QPointF(0, 0), 1.0)
            c = QColor(color)
            c.setAlpha(alpha)
            grad.setColorAt(0.0, c)
            c.setAlpha(0)
            grad.setColorAt(0.7, c)
            brush = QBrush(grad)
            brush.setTransform(QTransform().translate(x * w, y * h).scale(rx * w, ry * h))
            p.fillRect(self.rect(), brush)
