# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Calendar page (#266), offline."""

import os
from datetime import UTC, datetime

import pandas as pd
import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("pyqtgraph")

from PyQt6.QtWidgets import QApplication

from tradebot import econ_detail, economic
from tradebot.economic import EconEvent
from tradebot.gui.calendar_page import CalendarView
from tradebot.gui.theme import ThemeManager

from .conftest import assert_usable

NOW = datetime(2026, 12, 3, 15, 50, tzinfo=UTC)
NFP = EconEvent(datetime(2026, 12, 4, 13, 30, tzinfo=UTC), "Non-Farm Employment Change", "USD",
                "high", "jobs", "92K", "165K")
OCTOBER = EconEvent(datetime(2026, 11, 6, 13, 30, tzinfo=UTC), NFP.title, "USD", "high", "jobs",
                    "130K", "60K")
ISM = EconEvent(datetime(2026, 12, 2, 15, 0, tzinfo=UTC), "ISM Services PMI", "EUR", "medium",
                "other", "52.1", "51.0")
VALUES = {"CES0000000001": {"2026-09": 159_015.0, "2026-10": 159_180.0}}


class Engine:
    def get_ohlc(self, symbol, timeframe, start=None, **kw):
        index = pd.date_range(start, NOW, freq="h")
        return pd.DataFrame({"open": 100.0, "close": 101.0}, index=index)


@pytest.fixture(scope="module")
def app():
    return QApplication.instance() or QApplication([])


@pytest.fixture(params=["graphite", "paper"])
def view(app, tmp_path, monkeypatch, request):
    monkeypatch.setattr("tradebot.gui.calendar_page.run_async",
                        lambda work, done, err=None: done(work()))
    monkeypatch.setattr(economic, "load", lambda lo, hi, **kw: [OCTOBER, ISM, NFP])
    monkeypatch.setattr(economic, "stored", lambda: [OCTOBER, ISM, NFP])
    monkeypatch.setattr(econ_detail, "load_values", lambda events, now=None: VALUES)
    themes = ThemeManager(user_dir=tmp_path / "themes")
    themes.apply(request.param)
    v = CalendarView(Engine(), themes, lambda: "BTC/USDT", clock=lambda: NOW)
    v.set_active(True)
    yield v
    v.set_active(False)
    v.close()
    v.deleteLater()


def cells(view, row):
    return [view.table.item(row, c).text() for c in range(view.table.columnCount())]


def test_released_rows_show_actual_and_surprise_with_a_triangle(view):
    assert [view.table.item(r, 1).text() for r in range(2)] == [NFP.title] * 2, "high impact only"
    assert cells(view, 0)[3:] == ["165K", "130K", "▲ +35K"]
    assert cells(view, 1)[3:] == ["—", "92K", "—"]


def test_the_next_release_is_picked_and_explained_with_history_and_moves(view):
    assert view.picked == NFP
    text = view.detail.toPlainText()
    for part in ("in 21 h 40 min", "13:30 UTC", "jobs US employers", "Last releases", "+35K",
                 "How BTC/USDT moved", "Typical size", "US Bureau of Labor Statistics"):
        assert part in text, part
    assert "Next high impact" in view.next_label.text()


def test_filters_by_kind_and_impact(view):
    view.impact.setCurrentIndex(view.impact.findData("low"))
    assert view.table.rowCount() == 3
    growth = next(b for b in view.topics.buttons() if b.property("topic") == "growth")
    growth.click()
    assert view.table.rowCount() == 1 and view.picked == ISM
    assert "No official series" in view.detail.toPlainText()


def test_show_on_chart_hands_over_the_releases_time(view):
    asked = []
    view.open_time.connect(asked.append)
    view.chart_btn.click()
    assert asked == [NFP.time]


@pytest.mark.parametrize("size", [(1440, 900), (1024 - 192, 640 - 40)])
def test_the_page_fits(view, app, size):
    view.resize(*size)
    view.show()
    app.processEvents()
    for button in (*view.topics.buttons(), view.chart_btn):
        assert_usable(button)
    for box in (view.range, view.impact, view.currency):
        assert box.isVisible() and box.width() >= box.minimumSizeHint().width(), box.currentText()
    assert view.table.horizontalScrollBar().maximum() == 0 or size[0] < 1000


def test_resizing_the_month_reuses_the_cells(view, app):
    """Rebuilding the cell widgets on every resize piled them up and made restyling crawl (#330)."""
    view.show()
    view.month_button.click()
    app.processEvents()
    cells = [view.grid.table.cellWidget(0, c) for c in range(7)]
    for width in (900, 1200, 1000, 1300):
        view.resize(width, 700)
        app.processEvents()
    assert [view.grid.table.cellWidget(0, c) for c in range(7)] == cells


def test_the_month_view_names_the_days_and_a_clicked_day_opens_a_card(view, app):
    view.resize(1248, 860)
    view.show()
    view.month_button.click()
    app.processEvents()
    assert view.views.currentWidget() is view.grid and not view.range.isVisible()
    assert view.grid.title.text() == "December 2026" and not view.panel.isVisible()
    row, col = next((r, week.index(NFP.time.date())) for r, week in enumerate(view.grid.weeks)
                    if NFP.time.date() in week)
    assert "Non-Farm" in view.grid.table.cellWidget(row, col).toolTip()
    view.grid.table.cellClicked.emit(row, col)
    app.processEvents()
    assert view.grid.card.isVisible() and view.grid.card_list.count() == 1
    assert view.grid.rect().contains(view.grid.card.geometry()), "the card stays on the page"
    view.grid.card_list.itemClicked.emit(view.grid.card_list.item(0))
    assert view.picked == NFP and view.panel.isVisible() and not view.grid.card.isVisible()
    view.close_btn.click()
    assert view.picked is None and not view.panel.isVisible()
    view.grid.next_button.click()
    assert view.grid.title.text() == "January 2027"
    view.list_button.click()
    assert view.views.currentWidget() is view.table and view.panel.isVisible()
