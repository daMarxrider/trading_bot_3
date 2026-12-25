# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Portfolio page's X-ray tab (#421), offline."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtCore import QPointF, Qt
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import QApplication

from tradebot import fundamentals, xray
from tradebot.core.models import AssetClass
from tradebot.gui import xray as gui
from tradebot.gui.theme import ThemeManager
from tradebot.portfolio import DividendInfo, Holding, PortfolioSummary
from tradebot.xray import Fund

from .conftest import assert_usable


def holding(symbol, value, kind="etf", asset=AssetClass.STOCK):
    return Holding(symbol, 1, value, None, DividendInfo(), asset, kind)


# World 1000: Apple 100, Chips 50, 850 unseen. Tech 500: Apple 100, 400 unseen. Bonds 200: nothing listed.
FUNDS = {
    "WORLD": Fund("WORLD", [("AAPL", "Apple Inc", 0.10), ("CHIP", "Chips Corp", 0.05)]),
    "TECH": Fund("TECH", [("AAPL", "Apple Inc", 0.20)]),
    "BONDS": Fund("BONDS", []),
}
PF = PortfolioSummary([holding("WORLD", 1000.0), holding("TECH", 500.0), holding("BONDS", 200.0)])


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture
def view(app, tmp_path, monkeypatch):
    monkeypatch.setattr(gui, "run_async", lambda work, done, err=None: done(work()))
    monkeypatch.setattr(xray, "load_many", lambda symbols: {s: FUNDS.get(s) for s in symbols})
    monkeypatch.setattr(fundamentals, "load_many", lambda symbols: {})
    v = gui.XRayView(ThemeManager(user_dir=tmp_path / "themes"))
    v.resize(1000, 640)
    v.show()
    yield v
    v.close()
    v.deleteLater()


def right(view, name):
    return next(n for n in view.flow.right if n.name == name)


def test_the_flow_shows_companies_and_the_unseen_rest(view):
    view.set_portfolio(PF)
    assert [(n.name, round(n.value)) for n in view.flow.right] == [
        ("Apple", 200), ("Chips", 50), ("Not visible", 1450)]


def test_ribbons_carry_all_the_money(view):
    view.set_portfolio(PF)
    assert sum(r[3] for r in view.flow.ribbons) == pytest.approx(1700)


def test_the_note_says_how_much_is_seen(view):
    view.set_portfolio(PF)
    assert "Looks inside 14.7% of your stocks and funds" in view.note.text()  # 250 of 1700


def test_the_note_names_no_failed_fund_when_all_loaded(view):
    view.set_portfolio(PF)
    assert "Not loaded" not in view.note.text()


def test_a_fund_that_failed_is_named(view):
    view.set_portfolio(PortfolioSummary([*PF.holdings, holding("LOST", 100.0)]))
    assert "Not loaded: LOST" in view.note.text()


def test_the_switch_changes_the_view(view):
    view.set_portfolio(PF)
    assert view.flow.isVisible()
    view.views.button(1).click()
    assert view.grid.isVisible() and not view.flow.isVisible()


def test_the_pair_that_shares_the_most_is_chosen_first(view):
    view.set_portfolio(PF)
    assert view.pair_title.text() == "<b>WORLD</b> and <b>TECH</b> share at least 10.0%"
    assert list(view.shared.df["company"]) == ["Apple"]


def test_a_click_on_a_pair_without_overlap_lists_nothing(view):
    view.set_portfolio(PF)
    view.views.button(1).click()
    QTest.mouseClick(view.grid, Qt.MouseButton.LeftButton, pos=view.grid.cell(0, 2).center().toPoint())
    assert view.pair_title.text() == "<b>WORLD</b> and <b>BONDS</b>"
    assert view.shared.rowCount() == 0


def test_a_click_on_the_diagonal_keeps_the_pair(view):
    view.set_portfolio(PF)
    view.views.button(1).click()
    QTest.mouseClick(view.grid, Qt.MouseButton.LeftButton, pos=view.grid.cell(1, 1).center().toPoint())
    assert view.grid.pair == (0, 1)


def test_the_diagonal_shows_the_share_held(view):
    view.set_portfolio(PF)
    assert view.grid._label(0, 0, 0.0) == "59% held"  # 1000 of 1700


def test_a_pair_without_overlap_shows_no_figure(view):
    view.set_portfolio(PF)
    assert view.grid._label(0, 2, 0.0) == "none seen"


def test_a_narrow_cell_shows_a_whole_shorter_word(view):
    view.set_portfolio(PF)
    assert view.grid._label(0, 2, 0.0, width=40) == "none"
    assert view.grid._label(0, 0, 0.0, width=40) == "59%"


def test_the_shared_table_fits_at_the_smallest_window(view):
    view.set_portfolio(PF)
    view.views.button(1).click()
    view.resize(800, 400)
    QApplication.processEvents()
    assert view.shared_table.horizontalScrollBar().maximum() == 0


def test_arrow_keys_step_over_the_diagonal(view):
    view.set_portfolio(PF)
    QTest.keyClick(view.grid, Qt.Key.Key_Down)
    assert view.grid.pair == (2, 1)


def test_arrow_keys_stop_at_the_edge(view):
    view.set_portfolio(PF)
    QTest.keyClick(view.grid, Qt.Key.Key_Up)
    assert view.grid.pair == (0, 1)


def test_a_chosen_pair_survives_a_reload(view):
    view.set_portfolio(PF)
    view.grid.pick(1, 2)
    view.set_portfolio(PortfolioSummary(list(PF.holdings)))
    assert view.grid.pair == (1, 2)


def test_a_double_click_on_a_company_opens_it(view):
    opened = []
    view.open_symbol.connect(opened.append)
    view.set_portfolio(PF)
    QTest.mouseDClick(view.flow, Qt.MouseButton.LeftButton, pos=right(view, "Apple").row.center().toPoint())
    assert opened == ["AAPL"]


def test_a_double_click_on_the_unseen_part_opens_nothing(view):
    opened = []
    view.open_symbol.connect(opened.append)
    view.set_portfolio(PF)
    QTest.mouseDClick(view.flow, Qt.MouseButton.LeftButton, pos=right(view, "Not visible").row.center().toPoint())
    assert opened == []


def test_a_company_tip_names_every_way_it_is_held(view):
    view.set_portfolio(PF)
    assert view.flow.tip_at(right(view, "Apple").row.center()) == (
        "Apple: at least €200.00, 11.8%\n€100.00 through WORLD\n€100.00 through TECH")


def test_an_empty_spot_has_no_tip(view):
    view.set_portfolio(PF)
    assert view.flow.tip_at(QPointF(-5, -5)) == ""


def test_a_portfolio_without_funds_says_so(view):
    view.set_portfolio(PortfolioSummary([holding("ACME", 100.0, "stock")]))
    assert view.stack.currentWidget() is view.empty
    assert view.empty.title.text() == "No funds in this portfolio"


def test_an_answer_for_an_older_portfolio_is_dropped(view):
    view.set_portfolio(PF)
    older = PortfolioSummary([holding("TECH", 1.0)])
    view.show_data(xray.xray(older.holdings, FUNDS), older)
    assert view.data.total == 1700


def test_a_hidden_tab_asks_for_no_fund(view, monkeypatch):
    asked = []
    monkeypatch.setattr(xray, "load_many", lambda symbols: asked.append(symbols) or {})
    view.hide()
    view.set_portfolio(PF)
    assert asked == []


def test_many_small_holdings_share_a_row(view):
    many = PortfolioSummary([holding(f"S{i}", 100.0 - i, "stock") for i in range(12)] + PF.holdings)
    view.set_portfolio(many)
    assert len(view.flow.left) == gui.MAX_SOURCES
    assert view.flow.left[-1].name == "8 smaller holdings"
    assert sum(n.value for n in view.flow.left) == pytest.approx(sum(h.value for h in many.holdings))


@pytest.mark.parametrize("size", [(1230, 640), (820, 400)])  # the tab at 1440x900 and at 1024x640
def test_rows_stay_inside_and_apart(view, size):
    view.set_portfolio(PF)
    view.resize(*size)
    QApplication.processEvents()
    for nodes in (view.flow.left, view.flow.right):
        assert nodes[-1].row.bottom() <= view.flow.height() + 1
        assert all(a.row.bottom() <= b.row.top() for a, b in zip(nodes, nodes[1:], strict=False))
    assert_usable(view.views.button(0))
    assert_usable(view.views.button(1))


@pytest.mark.parametrize("share", [0.01, 0.15, 0.3, 0.6, 1.0])
def test_overlap_figures_are_readable_in_every_theme(app, tmp_path, share):
    themes = ThemeManager(user_dir=tmp_path / "themes").themes
    bad = {n for n, t in themes.items() if gui.contrast(*gui.cell_colours(t, share)) < 4.5}
    assert not bad
