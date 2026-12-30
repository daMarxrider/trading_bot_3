# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Graphite redesign (#191): themes, drawn icons, bundled fonts, nav rail, status-bar mode chip and kill banner."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
from PyQt6.QtGui import QFont, QFontDatabase, QRawFont  # noqa: E402
from PyQt6.QtWidgets import QApplication, QLabel, QPushButton  # noqa: E402

from tradebot.config import Settings  # noqa: E402
from tradebot.gui import app as gui  # noqa: E402
from tradebot.gui.icons import PATHS, icon, pixmap  # noqa: E402
from tradebot.gui.theme import BUILTIN, FONT_DIR, ThemeManager, load_fonts  # noqa: E402


@pytest.fixture(scope="module")
def qapp():
    return QApplication.instance() or QApplication([])


def _contrast(a: str, b: str) -> float:
    def lum(h: str) -> float:
        c = [int(h[i:i + 2], 16) / 255 for i in (1, 3, 5)]
        c = [v / 12.92 if v <= .03928 else ((v + .055) / 1.055) ** 2.4 for v in c]
        return .2126 * c[0] + .7152 * c[1] + .0722 * c[2]
    hi, lo = sorted((lum(a), lum(b)), reverse=True)
    return (hi + .05) / (lo + .05)


@pytest.mark.parametrize("key", ["graphite", "paper"])
def test_new_themes_are_readable(key):
    t = BUILTIN[key]
    assert _contrast(t.text, t.panel) >= 7 and _contrast(t.muted, t.panel) >= 4.5
    assert _contrast(t.accent_ink, t.accent) >= 4.5 and _contrast("#ffffff", t.live) >= 4.5
    assert t.up != t.down and not t.glass


def test_graphite_is_the_default_theme(tmp_path):
    assert ThemeManager(user_dir=tmp_path).current.name == "Graphite"
    assert next(iter(BUILTIN)) == "graphite"


def test_icons_render_in_a_given_colour(qapp):
    assert all(not icon(n, "#c4b2ff").isNull() for n in ("chart", "settings", "power"))
    px = pixmap("chart", "#ff0000").toImage()
    assert any(px.pixelColor(x, y).alpha() > 0 for x in range(px.width()) for y in range(px.height()))


def test_bundled_fonts_register(qapp):
    load_fonts()
    assert sorted(p.name for p in FONT_DIR.glob("*.ttf")) == [
        "Anton-Regular.ttf", "IBMPlexMono-Bold.ttf", "IBMPlexMono-Regular.ttf", "IBMPlexSans-Medium.ttf", "IBMPlexSans-Regular.ttf",
        "IBMPlexSans-SemiBold.ttf", "Inter-Bold.ttf", "Inter-Medium.ttf", "Inter-Regular.ttf",
        "Inter-SemiBold.ttf"]
    assert "IBM Plex Sans" in QFontDatabase.families() and (FONT_DIR / "OFL.txt").is_file()
    assert "IBM Plex Mono" in QFontDatabase.families()
    # each weight the themes ask for is drawn, not a thickened Regular (blurry, #373)
    assert {"Regular", "Medium", "SemiBold", "Bold"} <= set(QFontDatabase.styles("Inter"))
    for weight in (400, 500, 600, 700):  # the face drawn has that weight (bold isn't made up)
        font = QFont("Inter")
        font.setWeight(QFont.Weight(weight))
        assert QRawFont.fromFont(font).weight() == weight
    assert (FONT_DIR / "Inter-OFL.txt").is_file()
    assert "Anton" in QFontDatabase.families() and (FONT_DIR / "Anton-OFL.txt").is_file()
    assert PATHS  # the icon set ships with the package


def test_rail_groups_and_kill_banner(qapp, tmp_path, monkeypatch):
    monkeypatch.setattr(gui.ChartView, "load", lambda self: None)
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "xdg"))
    win = gui.MainWindow(ThemeManager(user_dir=tmp_path / "themes"), "graphite", Settings(tmp_path / "s.json"))
    try:
        heads = [w.text() for w in win.findChildren(QLabel) if w.objectName() == "NavGroup"]
        assert heads == ["Markets", "Strategies", "Account"]
        navs = [b for b in win.findChildren(QPushButton) if b.objectName() == "Nav"]
        assert all(not b.icon().isNull() for b in navs)
        assert win.mode_chip.text() == "RESEARCH · NO ORDERS" and win.kill_banner.isHidden()
        win.kill_btn.click()
        assert not win.kill_banner.isHidden() and win.mode_chip.text() == "KILL SWITCH ON"
        assert win.kill_btn.text() == "Kill switch ON"
        win.kill_btn.click()
        assert win.kill_banner.isHidden() and win.mode_chip.text() == "RESEARCH · NO ORDERS"
    finally:
        win.close()
        win.deleteLater()


def test_signed_columns_get_an_up_or_down_triangle(qapp, tmp_path):
    import pandas as pd
    from PyQt6.QtCore import Qt

    from tradebot.gui.common import DataFrameModel
    from tradebot.gui.theme import qcolor
    from tradebot.gui.views import _signed_color

    themes = ThemeManager(user_dir=tmp_path)
    df = pd.DataFrame({"sym": ["A", "B", "C"], "change_1d": [0.021, -0.013, 0.0], "price": [10.0, 20.0, 30.0]})
    model = DataFrameModel(df, {"change_1d": lambda v: f"{v:+.1%}"}, colors=_signed_color(themes, {"change_1d"}))
    text = [model.data(model.index(r, 1), Qt.ItemDataRole.DisplayRole) for r in range(3)]
    assert text == ["▲ +2.1%", "▼ -1.3%", "+0.0%"]  # zero is neither
    inks = [model.data(model.index(r, 1), Qt.ItemDataRole.ForegroundRole) for r in range(3)]
    t = themes.current
    assert [getattr(i, "color", lambda i=i: i)().name() for i in inks] == [qcolor(c).name() for c in (t.up, t.down, t.muted)]
    assert model.data(model.index(0, 2), Qt.ItemDataRole.DisplayRole) == "10"  # unmarked columns stay plain


def test_a_frame_assigned_to_the_model_is_what_it_shows(qapp):
    """The model keeps the cells as lists for painting; a frame set either way replaces them."""
    import numpy as np
    import pandas as pd
    from PyQt6.QtCore import Qt

    from tradebot.gui.common import DataFrameModel

    model = DataFrameModel(pd.DataFrame({"sym": ["A"], "price": [1.5]}), {"price": lambda v: f"{v:.2f}"})

    def show(r, c):
        return model.data(model.index(r, c), Qt.ItemDataRole.DisplayRole)

    assert show(0, 1) == "1.50"
    model.set_frame(pd.DataFrame({"sym": ["B", "C"], "price": [2.0, np.nan]}, index=[7, 9]))
    assert (show(0, 0), show(0, 1), show(1, 1)) == ("B", "2.00", "–")
    model.df = pd.DataFrame({"sym": ["D", "E"], "price": [3.0, 4.0]})
    assert show(0, 1) == "3.00"
    assert model.data(model.index(0, 1), Qt.ItemDataRole.UserRole) == 3.0
    model.sort(1, Qt.SortOrder.DescendingOrder)
    assert (show(0, 0), show(0, 1)) == ("E", "4.00")


def test_empty_states_swap_for_the_table_once_there_are_rows(qapp, tmp_path):
    import pandas as pd
    from PyQt6.QtWidgets import QTableView

    from tradebot.gui.common import DataFrameModel, TableWithEmpty

    themes = ThemeManager(user_dir=tmp_path)
    model = DataFrameModel()
    table = QTableView()
    box = TableWithEmpty(table, model, themes, "screener", "Nothing yet", "Press Run.")
    assert box.currentWidget() is box.empty
    model.set_frame(pd.DataFrame({"a": [1]}))
    assert box.currentWidget() is table
    model.set_frame(pd.DataFrame({"a": []}))
    assert box.currentWidget() is box.empty
    box.empty.set_message("No match", "Loosen a filter.")
    assert box.empty.title.text() == "No match"


def test_kpi_strip_marks_its_last_cell(qapp):
    from tradebot.gui.common import Kpi, kpi_strip

    cells = [Kpi("a"), Kpi("b")]
    strip = kpi_strip(cells)
    assert strip.objectName() == "Strip" and [c.property("last") for c in cells] == [False, True]


def test_news_reading_pane_shows_the_picked_headline(qapp, tmp_path):
    from datetime import datetime, timezone

    from tradebot.gui.views import NewsView
    from tradebot.news import NewsItem

    themes = ThemeManager(user_dir=tmp_path)
    view = NewsView(themes, lambda: ["NVDA"])
    view.items = [NewsItem("NVDA", "Chip launch moves up", "Reuters", "https://example.com/a",
                           datetime(2026, 11, 20, 12, 0, tzinfo=timezone.utc), "Suppliers ramp faster.")]
    view._render()
    assert view.reader_stack.currentWidget() is view.reader_empty
    got = []
    view.open_symbol.connect(got.append)
    view.list.setCurrentRow(0)
    assert view.reader_stack.currentWidget() is view.reader_page
    assert view.reader_title.text() == "Chip launch moves up" and "Suppliers" in view.reader_body.text()
    view.reader_chart.click()
    assert got == ["NVDA"]
    view.deleteLater()


def test_about_dialog_carries_the_disclaimers(qapp):
    from tradebot import __version__
    from tradebot.gui.about import AboutDialog
    from tradebot.legal import NO_WARRANTY, NOT_AFFILIATED

    dlg = AboutDialog()
    texts = [w.text() for w in dlg.findChildren(QLabel)]
    assert f"v{__version__}" in texts and NOT_AFFILIATED in texts and NO_WARRANTY in texts
    assert any("github.com/daMarxrider/trading_bot_3" in t for t in texts)
    dlg.deleteLater()


@pytest.mark.parametrize("width", [520, 700, 1100])
def test_about_dialog_shows_every_disclaimer_in_full(qapp, width):
    from tradebot.gui.about import AboutDialog

    dlg = AboutDialog()
    dlg.show()
    dlg.resize(width, 100)  # asks for less height than the text needs: the dialog must refuse
    qapp.processEvents()
    for label in dlg.findChildren(QLabel):
        assert label.height() >= label.heightForWidth(label.width()), label.text()[:40]
    dlg.deleteLater()


def test_settings_opens_as_a_page_of_the_window(qapp, tmp_path, monkeypatch):
    monkeypatch.setattr(gui.ChartView, "load", lambda self: None)
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    win = gui.MainWindow(ThemeManager(user_dir=tmp_path / "themes"), "graphite", Settings(tmp_path / "s.json"))
    try:
        win.show_settings()
        page = win._settings_dialog
        assert win.stack.currentWidget() is page and page.parent() is not None and win.settings_btn.isChecked()
        assert not page.isWindow()  # embedded, not a window of its own
        win.stack.setCurrentIndex(0)
        first = [b for b in win.findChildren(QPushButton) if b.objectName() == "Nav" and b.text() == "Chart"][0]
        first.click()
        assert win.stack.currentWidget() is win.chart and not win.settings_btn.isChecked()
        win.show_settings()
        assert win._settings_dialog is page  # built once
    finally:
        win.close()
        win.deleteLater()


def test_chart_says_so_when_a_symbol_cannot_be_loaded(qapp, tmp_path):
    import time

    from PyQt6.QtCore import QThreadPool

    from tradebot.gui.chart import ChartView

    class Engine:
        disk = None

        def peek(self, *a, **k):
            return None

        def get_ohlc(self, *a, **k):
            raise RuntimeError("Binance did not answer")

    chart = ChartView(Engine(), ThemeManager(user_dir=tmp_path), ["BTC/USDT"])
    chart.symbol.setText("BTC/USDT")
    chart.load()
    assert not chart.state.isHidden()  # "Loading BTC/USDT 1d …"
    QThreadPool.globalInstance().waitForDone(3000)
    for _ in range(50):
        qapp.processEvents()
        if chart.state.retry.isVisible() or not chart.state.retry.isHidden():
            break
        time.sleep(0.02)
    assert "Couldn't load BTC/USDT" in chart.state.state.title.text()
    assert "Binance did not answer" in chart.state.state.text.text() and not chart.state.retry.isHidden()
    chart.deleteLater()


def test_scripts_page_lists_scripts_and_opens_them(qapp, tmp_path, monkeypatch):
    from tradebot import scripts
    from tradebot.gui.scripts_page import ScriptsView

    monkeypatch.setattr(scripts, "plugin_dir", lambda: tmp_path)
    (tmp_path / "mine.py").write_text("# script\n", encoding="utf-8")
    (tmp_path / "other.py").write_text("# other\n", encoding="utf-8")
    view = ScriptsView(ThemeManager(user_dir=tmp_path / "themes"))
    assert [view.list.item(i).text() for i in range(view.list.count())] == ["mine.py", "other.py"]
    view.list.setCurrentRow(1)
    assert view.editor.path == tmp_path / "other.py" and view.editor.edit.toPlainText() == "# other\n"
    assert view.editor.close_btn.isHidden()
    view.new_script()  # a template, not written to disk until saved
    assert view.editor.path.parent == tmp_path and not view.editor.path.exists() and view.editor.dirty
    view.editor.saved_text = view.editor.edit.toPlainText()  # as if saved, so tearing down doesn't ask
    view.deleteLater()
