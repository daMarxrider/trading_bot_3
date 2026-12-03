# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Calendar page's month view (#330, mockup E): the whole month in a grid that names each day's
releases, and a card beside the clicked day with all of them."""

from __future__ import annotations

import calendar as pycalendar
import html
from datetime import date

from PyQt6.QtCore import Qt, QTimer, pyqtSignal
from PyQt6.QtGui import QFontMetrics
from PyQt6.QtWidgets import (
    QAbstractItemView,
    QFrame,
    QHBoxLayout,
    QHeaderView,
    QLabel,
    QListWidget,
    QListWidgetItem,
    QPushButton,
    QTableWidget,
    QVBoxLayout,
    QWidget,
)

from tradebot.economic import EconEvent
from tradebot.gui.theme import ThemeManager

WEEKDAYS = ("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
CARD_WIDTH = 340
LINE_HEIGHT = 17
MOST_LINES = 5


def month_weeks(month: date) -> list[list[date]]:
    """The weeks of ``month``, Monday first, with the neighbouring months' days around it."""
    return pycalendar.Calendar(0).monthdatescalendar(month.year, month.month)


def turn(month: date, by: int) -> date:
    months = month.year * 12 + month.month - 1 + by
    return date(months // 12, months % 12 + 1, 1)


def local_day(e: EconEvent) -> date:
    return e.time.astimezone().date()


class MonthGrid(QWidget):
    picked = pyqtSignal(object)  #: a release clicked in the day card
    turned = pyqtSignal(int)  #: the previous (-1) or next (+1) month was asked for

    def __init__(self, themes: ThemeManager, today):
        super().__init__()
        self.themes, self.today = themes, today
        self.month = today().replace(day=1)
        self.by_day: dict[date, list[EconEvent]] = {}
        self.weeks: list[list[date]] = []
        self.open: date | None = None
        #: one refill for a burst of header resizes
        self._refill = QTimer(self, singleShot=True, interval=0, timeout=self._fill)
        self.title = QLabel(objectName="Title")
        back, on = QPushButton("\u2039"), QPushButton("\u203a")
        back.setToolTip("Previous month")
        on.setToolTip("Next month")
        back.clicked.connect(lambda: self.turned.emit(-1))
        on.clicked.connect(lambda: self.turned.emit(1))
        self.back_button, self.next_button = back, on
        head = QHBoxLayout()
        head.addWidget(back)
        head.addWidget(self.title)
        head.addWidget(on)
        head.addStretch()
        self.table = self._build_table()
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.addLayout(head)
        lay.addWidget(self.table, 1)
        self._build_card()

    def _build_table(self) -> QTableWidget:
        table = QTableWidget(0, 7)
        table.setHorizontalHeaderLabels(WEEKDAYS)
        table.verticalHeader().setVisible(False)
        table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        table.setSelectionMode(QAbstractItemView.SelectionMode.NoSelection)
        table.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        table.setVerticalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        table.horizontalHeader().setSectionResizeMode(QHeaderView.ResizeMode.Stretch)
        table.verticalHeader().setSectionResizeMode(QHeaderView.ResizeMode.Stretch)
        table.cellClicked.connect(self._clicked)
        # the cells' text is cut to their size, so it is written again when the size changes
        # a method, not a lambda: Qt drops the connection when the grid is destroyed
        table.horizontalHeader().sectionResized.connect(self._resized)
        table.verticalHeader().sectionResized.connect(self._resized)
        return table

    def _build_card(self):
        self.card = QFrame(self, objectName="DayCard")
        self.card.setFixedWidth(CARD_WIDTH)
        self.card_title = QLabel()
        self.card_list = QListWidget(objectName="SidebarNews")
        self.card_list.setWordWrap(True)
        self.card_list.setSpacing(4)
        self.card_list.itemClicked.connect(self._chosen)
        box = QVBoxLayout(self.card)
        box.addWidget(self.card_title)
        box.addWidget(self.card_list)
        self.card.hide()

    def show_month(self, month: date, events: list[EconEvent]):
        if month != self.month:
            self.close_card()
        self.month = month
        self.by_day = {}
        for e in events:
            self.by_day.setdefault(local_day(e), []).append(e)
        self.title.setText(f"{month:%B %Y}")
        self.weeks = month_weeks(month)
        self.table.setRowCount(len(self.weeks))
        self._fill()
        if self.open is not None:
            self.show_day(self.open)

    def _resized(self, *_):
        self._refill.start()

    def _fill(self):
        """Write every cell's text. Each cell keeps its one label: new widgets on every resize
        piled up until Qt deleted them, and made restyling crawl."""
        if len(self.weeks) != self.table.rowCount():
            return
        for row, week in enumerate(self.weeks):
            for col, day in enumerate(week):
                label = self.table.cellWidget(row, col) or self._new_cell(row, col)
                text = self._cell_html(day, row, col)
                if label.text() != text:
                    label.setText(text)
                label.setToolTip("\n".join(e.title for e in self.by_day.get(day, [])))

    def _new_cell(self, row: int, col: int) -> QLabel:
        label = QLabel(textFormat=Qt.TextFormat.RichText)
        label.setAlignment(Qt.AlignmentFlag.AlignTop | Qt.AlignmentFlag.AlignLeft)
        label.setContentsMargins(6, 3, 4, 2)
        label.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents)
        self.table.setCellWidget(row, col, label)
        return label

    def _cell_html(self, day: date, row: int, col: int) -> str:
        t = self.themes.current
        inside = day.month == self.month.month
        colour = t.accent if day == self.today() else t.text if inside else t.muted
        out = [f"<b style='color:{colour}'>{day.day}</b>"]
        if not inside:
            return out[0]
        events = self.by_day.get(day, [])
        room = max(1, min((self.table.rowHeight(row) - 24) // LINE_HEIGHT, MOST_LINES))
        shown = events if len(events) <= room else events[: room - 1]
        metrics = QFontMetrics(self.table.font())
        width = max(self.table.columnWidth(col) - 30, 20)
        for e in shown:
            name = metrics.elidedText(e.title, Qt.TextElideMode.ElideRight, width)
            dot = {"high": t.down, "medium": t.warn}.get(e.impact, t.muted)
            weight = "600" if e.impact == "high" else "400"
            out.append(f"<span style='color:{dot}'>●</span> "
                       f"<span style='font-weight:{weight}'>{html.escape(name)}</span>")
        if len(shown) < len(events):
            out.append(f"<span style='color:{t.muted}'>+{len(events) - len(shown)} more</span>")
        return "<br>".join(out)

    def _clicked(self, row: int, col: int):
        day = self.weeks[row][col]
        if day.month != self.month.month or day == self.open:
            self.close_card()
        else:
            self.show_day(day)

    def show_day(self, day: date):
        """The card with ``day``'s releases beside its cell."""
        self.open = day
        events = self.by_day.get(day, [])
        count = "nothing" if not events else f"{len(events)} release{'s' * (len(events) > 1)}"
        self.card_title.setText(f"<b>{day:%A %d %B}</b> · {count}")
        self.card_list.clear()
        for e in events:
            extra = " · ".join(x for x in (e.country, f"{e.impact} impact",
                                           e.forecast and f"forecast {e.forecast}") if x)
            item = QListWidgetItem(f"{e.time.astimezone():%H:%M}  {e.title}\n{extra}")
            item.setData(Qt.ItemDataRole.UserRole, e)
            item.setToolTip("Read its details")
            self.card_list.addItem(item)
        self._place_card(day)

    def _place_card(self, day: date):
        row, col = next((r, week.index(day)) for r, week in enumerate(self.weeks) if day in week)
        cell = self.table.visualRect(self.table.model().index(row, col))
        origin = self.table.viewport().mapTo(self, cell.topLeft())
        height = min(70 + 52 * max(self.card_list.count(), 1), max(self.height() - 8, 120))
        x = origin.x() + cell.width() + 4
        if x + CARD_WIDTH > self.width():
            x = max(origin.x() - CARD_WIDTH - 4, 0)
        y = max(min(origin.y(), self.height() - height - 4), 0)
        self.card.setGeometry(x, y, CARD_WIDTH, height)
        self.card.show()
        self.card.raise_()

    def close_card(self):
        self.open = None
        self.card.hide()

    def _chosen(self, item: QListWidgetItem):
        e = item.data(Qt.ItemDataRole.UserRole)
        self.close_card()
        self.picked.emit(e)
