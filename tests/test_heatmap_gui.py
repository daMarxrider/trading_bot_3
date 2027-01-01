# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Heat map page (#439) and its ways into the other pages, offline."""

import os
import random
from types import SimpleNamespace

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtCore import QPoint, Qt
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import QApplication

from tradebot import heatmap as hm
from tradebot.config import Settings
from tradebot.gui import heatmap as g
from tradebot.gui.scanner import ScannerView
from tradebot.gui.screener import Named, ScreenerView
from tradebot.gui.theme import ThemeManager
from tradebot.treemap import squarify

from .conftest import assert_usable

NOW = 1_800_000_000.0


def tile(symbol, cap=1e9, change=0.01, group="technology", country="us", **figures):
    return hm.Tile(symbol, f"{symbol} Inc.", symbol, group, country, cap, 1e6, 1e8, {"1d": change, **figures})


TILES = (tile("AAA", 9e11, 0.02), tile("BBB", 5e11, -0.03, "energy", "de"), tile("CCC", 3e11, 0.0), tile("DDD", 1e11, 0.05, "energy", "jp"),
         tile("EEE", None, 0.01, "utilities"))


# -- the layout ---------------------------------------------------------------------------------------
def test_fields_are_as_large_as_their_values_and_fill_the_box():
    rng = random.Random(1)
    values = sorted((rng.lognormvariate(0, 2) for _ in range(300)), reverse=True)
    boxes = squarify(values, (10, 20, 800, 500))
    scale = 800 * 500 / sum(values)
    for v, (x, y, w, h) in zip(values, boxes):
        assert w * h == pytest.approx(v * scale, rel=1e-6)
        assert x >= 10 - 1e-6 and y >= 20 - 1e-6 and x + w <= 810 + 1e-6 and y + h <= 520 + 1e-6
    for i, (x, y, w, h) in enumerate(boxes[:60]):
        for a, b, c, d in boxes[i + 1:60]:
            assert min(x + w, a + c) - max(x, a) < 1e-6 or min(y + h, b + d) - max(y, b) < 1e-6


def test_the_largest_fields_are_nearly_square():
    for _, _, w, h in squarify([6, 6, 4, 3, 2, 2, 1], (0, 0, 600, 400)):
        assert max(w / h, h / w) < 3


@pytest.mark.parametrize("box", [(0, 0, 0, 100), (0, 0, 100, 0)])
def test_no_room_gives_empty_fields(box):
    assert squarify([2, 1], box) == [(0, 0, 0.0, 0.0)] * 2
    assert squarify([], (0, 0, 10, 10)) == []


# -- the page -----------------------------------------------------------------------------------------
@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def world(app, tmp_path, monkeypatch):
    """What the source says; a test changes it before it makes the page."""
    w = SimpleNamespace(tiles=TILES, note="", kept=None, fail="", loads=[], periods=[], pending=[], later=False)

    def load(kind, show="world", sector="", cache_dir=None, progress=None):
        w.loads.append((kind, show, sector))
        if w.fail:
            raise OSError(w.fail)
        return hm.HeatMap(tuple(t for t in w.tiles if not sector or t.group == sector), NOW, w.note)

    def add_period(heat, period, cache_dir=None, progress=None):
        w.periods.append(period)
        return hm.HeatMap(tuple(hm.Tile(**{**t.__dict__, "figures": {**t.figures, period: 0.1}}) for t in heat.tiles), heat.stamp, heat.note)

    def run(work, done, err=None):
        def go():
            try:
                result = work()
            except Exception as exc:
                err(str(exc))
            else:
                done(result)
        w.pending.append(go) if w.later else go()

    monkeypatch.setattr(hm, "PERIODS", ("1w", "1m"))
    monkeypatch.setattr(hm, "load", load)
    monkeypatch.setattr(hm, "kept", lambda *a, **k: w.kept)
    monkeypatch.setattr(hm, "add_period", add_period)
    monkeypatch.setattr(g, "run_async", run)
    made, settings = [], Settings(tmp_path / "settings.json")

    def page(width=1240, height=860, now=NOW, touch=False):
        p = g.HeatMapPage(ThemeManager(user_dir=tmp_path / "themes", touch=touch), settings, clock=lambda: now)
        made.append(p)
        p.resize(width, height)
        p.show()
        QApplication.processEvents()
        return p

    w.page, w.settings = page, settings
    yield w
    app.setStyleSheet("")
    for p in made:
        p.close()
        p.deleteLater()


def emitted(signal):
    got = []
    signal.connect(lambda *a: got.append(a))
    return got


def field_of(page, symbol) -> QPoint:
    return next(box for t, box in page.map.drawn() if t.symbol == symbol).center().toPoint()


def test_every_tile_with_a_size_is_on_the_map_and_all_are_in_the_list(app, world):
    p = world.page()
    assert {t.symbol for t, _ in p.map.drawn()} == {"AAA", "BBB", "CCC", "DDD"}
    assert [t.symbol for t in p.ranked.model.tiles] == ["DDD", "AAA", "EEE", "CCC", "BBB"]
    assert p.ranked.counts.text() == "3 up, 1 down"
    assert "1 without a known size" in p.note.text()


def test_groups_are_headed_by_name_with_the_average_weighted_by_value(app, world):
    p = world.page()
    energy = next(group for group in p.map.groups if group.name == "Energy")
    assert energy.change == pytest.approx((5 * -0.03 + 1 * 0.05) / 6)
    p.choose(group="country")
    assert {group.name for group in p.map.groups} == {"USA", "Germany", "Japan"}
    p.choose(group="none")
    assert [group.name for group in p.map.groups] == [""]


def test_a_click_marks_the_same_company_in_the_list_and_the_other_way(app, world):
    p = world.page()
    QTest.mouseClick(p.map, Qt.MouseButton.LeftButton, pos=field_of(p, "BBB"))
    assert p.ranked.list.currentIndex().data(Qt.ItemDataRole.UserRole).symbol == "BBB"
    p.ranked.list.setCurrentIndex(p.ranked.model.index(0))
    assert p.map.current.symbol == "DDD"


def test_a_double_click_and_enter_open_the_chart_and_the_menu_the_company_page(app, world):
    p = world.page()
    charted, company = emitted(p.open_symbol), emitted(p.open_company)
    QTest.mouseDClick(p.map, Qt.MouseButton.LeftButton, pos=field_of(p, "AAA"))
    p.map.select(TILES[1])
    QTest.keyClick(p.map, Qt.Key.Key_Return)
    assert charted == [("AAA",), ("BBB",)]
    menu = p.menu_of(TILES[1])
    next(a for a in menu.actions() if a.text() == "Open Company page").trigger()
    assert company == [("BBB",)]
    next(a for a in menu.actions() if a.text() == "Show only Energy").trigger()
    assert p.view.sector == "energy"


def test_the_arrow_keys_reach_every_field(app, world):
    p = world.page()
    seen, todo = set(), [p.map._next(1, 0)]
    while todo:
        t = todo.pop()
        if t is None or t.symbol in seen:
            continue
        seen.add(t.symbol)
        p.map.current = t
        for way in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            p.map.current = t
            todo.append(p.map._next(*way))
    assert seen == {"AAA", "BBB", "CCC", "DDD"}


def test_a_groups_heading_narrows_the_map_to_it(app, world):
    p = world.page()
    head = next(group.head for group in p.map.groups if group.name == "Energy")
    QTest.mouseClick(p.map, Qt.MouseButton.LeftButton, pos=head.center().toPoint())
    assert world.loads[-1] == ("stock", "world", "energy")
    assert {t.symbol for t in p.shown()} == {"BBB", "DDD"}
    assert p.name() == "Heat map: Whole world, Energy"


def test_the_choices_are_remembered_and_wrong_ones_forgotten(app, world):
    world.page().choose(show="country:de", colour="rvol", group="none", size="volume")
    p = world.page()
    assert (p.view.show, p.view.colour, p.view.group, p.view.size) == ("country:de", "rvol", "none", "volume")
    world.settings.set("heatmap.view", {"kind": "tulips", "show": "country:atlantis", "sector": 7, "colour": "yes", "old": "x"})
    assert world.page().view == g.View()


@pytest.mark.parametrize("kind", ["etf", "coin"])
def test_another_kind_has_no_countries(app, world, kind):
    p = world.page()
    p.choose(show="country:de", group="country")
    p.choose(kind=kind)
    assert p.view.show == "world" and p.view.group != "country"
    assert not p.choices["show"].isVisibleTo(p)
    assert "country" not in p.choices["group"].options
    first = p.choices["sector"]
    QTest.qWait(20)
    assert first.x() == 0  # the hidden choice leaves no gap


def test_coins_begin_without_groups_and_stocks_get_theirs_back(app, world):
    p = world.page()
    p.choose(kind="coin")
    assert p.view.group == "none"
    p.choose(kind="stock")
    assert p.view.group == "group"


def test_a_longer_change_is_loaded_once_when_it_is_chosen(app, world):
    p = world.page()
    assert not world.periods
    p.choose(colour="1m")
    p.choose(colour="1d")
    p.choose(colour="1m")
    assert world.periods == ["1m"] and len(world.loads) == 1
    assert p.shown()[0].figures["1m"] == 0.1


def test_an_answer_for_an_earlier_choice_is_dropped(app, world):
    world.later = True
    p = world.page()
    p.choose(sector="energy")
    first, second = world.pending
    second()
    first()
    assert {t.symbol for t in p.shown()} == {"BBB", "DDD"}


def test_kept_figures_show_at_once_and_stay_when_loading_fails(app, world):
    world.kept, world.fail = hm.HeatMap(TILES, NOW - 7200), "offline"
    p = world.page()
    assert len(p.shown()) == 5 and "new ones can't be loaded" in p.note.text()
    assert p.overlay.isHidden()


def test_recent_kept_figures_are_not_loaded_again(app, world):
    world.kept = hm.HeatMap(TILES, NOW - 60)
    p = world.page()
    assert not world.loads and "Loading" not in p.note.text()


def test_without_any_figures_it_says_so_and_can_try_again(app, world):
    world.fail = "offline"
    p = world.page()
    assert not p.overlay.isHidden() and not p.to_scanner.isEnabled()
    world.fail = ""
    p.overlay.retry.click()
    assert p.overlay.isHidden() and len(p.shown()) == 5


def test_an_incomplete_map_says_what_is_missing(app, world):
    world.note = "Only the short built-in list."
    assert "Only the short built-in list." in world.page().note.text()


def test_the_figure_decides_the_triangle_and_the_text():
    assert [g.direction(v, "1d") for v in (0.01, -0.01, 0.0002, None)] == [1, -1, 0, 0]
    assert g.direction(2.5, "rvol") == 0
    assert [g.figure_text(v, "1d") for v in (0.0123, -0.0123, -0.0002)] == ["+1.2%", "−1.2%", "0.0%"]
    assert g.figure_text(2.5, "rvol") == "2.5×"


def test_the_menu_is_searched_and_enter_takes_the_first(app, world):
    from PyQt6.QtWidgets import QLineEdit

    p = world.page()
    menu = p.choices["show"].menu_for()
    box = menu.findChild(QLineEdit)
    box.setText("germ")
    assert [a.text() for a in menu.actions() if a.isVisible() and a.isCheckable()] == ["Germany"]
    box.returnPressed.emit()
    assert p.view.show == "country:de"


def test_the_list_folds_away_and_the_chart_keeps_its_own_sidebar(app, world):
    p = world.page()
    wide = p.map.width()
    p.side.toggle.click()
    QTest.qWait(20)
    assert p.map.width() > wide
    assert not world.page().side.is_open
    assert world.settings.get("chart.sidebar.open") is None


@pytest.mark.parametrize("size, touch", [((1248, 876), False), ((832, 616), False), ((832, 616), True)])
def test_the_controls_fit(app, world, size, touch):
    p = world.page(*size, touch=touch)
    p.themes.apply("graphite")  # with the sizes for fingers
    QTest.qWait(20)
    kinds = [] if touch else p.kind_group.buttons()  # 39 px high in touch mode, as every switch of this style
    for w in (*kinds, p.to_screener, p.to_scanner, *p.choices.values(), p.side.toggle):
        assert_usable(w, touch)
    assert p.map.width() >= 300 and p.map.height() >= 240


# -- into the other pages -----------------------------------------------------------------------------
def test_the_scanner_gets_exactly_the_symbols_shown_and_keeps_them(app, world, tmp_path):
    p = world.page()
    p.choose(sector="energy")
    got = emitted(p.open_scanner)
    p.to_scanner.click()
    assert got == [("Heat map: Whole world, Energy", ["BBB", "DDD"])]
    settings, themes = Settings(tmp_path / "scan.json"), ThemeManager(user_dir=tmp_path / "themes")
    scanner = ScannerView(None, themes, lambda: {"Mine": ["KO"]}, settings)
    scanner.show_symbols(*got[0])
    assert scanner.symbols == ["BBB", "DDD"] and "Heat map: Whole world, Energy" in scanner.source_btn.text()
    scanner.watchlists_changed()
    again = ScannerView(None, themes, lambda: {"Mine": ["KO"]}, settings)
    assert again.symbols == ["BBB", "DDD"]
    again._set_source("watchlist", "Mine")
    assert again.symbols == ["KO"] and "symbols" not in settings.get("scanner.source")
    for w in (scanner, again):
        w.deleteLater()


def test_the_screener_gets_the_symbols(app, world, tmp_path):
    p = world.page()
    got = emitted(p.open_screener)
    p.to_screener.click()
    screener = ScreenerView(None, ThemeManager(user_dir=tmp_path / "themes"), lists=lambda: {"Main": ["KO"]})
    screener.show_symbols(*got[0])
    assert screener.entries == [Named(p.name(), ("AAA", "BBB", "CCC", "DDD", "EEE"))]
    screener.deleteLater()
