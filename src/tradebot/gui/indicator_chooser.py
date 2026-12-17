"""The Evolve page's indicator pick: one summary row that opens a popover (#191 redesign).

The card shows how many indicators are ticked and their names on one elided line; the popover
has a filter, All · None, and every indicator under its category. Nothing ticked is allowed:
the Evolve page says so when a run starts.
"""

from __future__ import annotations

from PyQt6.QtCore import QPoint, Qt, pyqtSignal
from PyQt6.QtGui import QFont, QGuiApplication
from PyQt6.QtWidgets import (
    QCheckBox,
    QFrame,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QPushButton,
    QScrollArea,
    QSizePolicy,
    QToolButton,
    QVBoxLayout,
    QWidget,
)

from tradebot.gui.common import tooltip

POPOVER_HEIGHT = 380  #: the popover's most height; longer lists scroll
POPOVER_WIDTH = 300  #: its least width; it is as wide as the summary row when that is wider


def _link(text: str, tip: str) -> QToolButton:
    button = QToolButton(text=text, objectName="Link", toolTip=tooltip(tip))
    button.setCursor(Qt.CursorShape.PointingHandCursor)
    return button


class _Popover(QFrame):
    """The popup: filter, All · None, the grouped checkboxes. Closes on a click outside or Esc."""

    def __init__(self, chooser: IndicatorChooser, groups: dict[str, list[tuple[str, str]]]):
        super().__init__(chooser, Qt.WindowType.Popup)
        self.setObjectName("Popover")
        self.filter = QLineEdit(placeholderText="Filter indicators", clearButtonEnabled=True)
        self.filter.textChanged.connect(self._filter)
        self.all_btn = _link("All", "Let the rules use every indicator, plugins included.")
        self.none_btn = _link("None", "Untick every indicator, then tick the ones to use.")
        self.all_btn.clicked.connect(lambda: chooser.set_selected(list(chooser.boxes)))
        self.none_btn.clicked.connect(lambda: chooser.set_selected([]))
        links = QHBoxLayout()
        links.setContentsMargins(0, 0, 0, 0)
        links.addStretch(1)
        links.addWidget(self.all_btn)
        links.addWidget(QLabel("·", objectName="Muted"))
        links.addWidget(self.none_btn)
        body = QWidget(objectName="PopoverBody")
        rows = QVBoxLayout(body)
        rows.setContentsMargins(0, 0, 0, 0)
        rows.setSpacing(0)
        self.heads: dict[str, QLabel] = {}
        self.members: dict[str, list[str]] = {}
        for group, items in groups.items():
            head = self.heads[group] = QLabel(group, objectName="GroupHead")
            font = QFont(head.font())
            font.setCapitalization(QFont.Capitalization.AllUppercase)
            font.setLetterSpacing(QFont.SpacingType.PercentageSpacing, 106)
            head.setFont(font)
            rows.addSpacing(6)
            rows.addWidget(head)
            self.members[group] = [name for name, _ in items]
            for name, _ in items:
                rows.addWidget(chooser.boxes[name])
        self.empty = QLabel(objectName="Muted", alignment=Qt.AlignmentFlag.AlignCenter)
        self.empty.hide()
        rows.addWidget(self.empty)
        rows.addStretch(1)
        self.scroll = QScrollArea(widgetResizable=True, frameShape=QFrame.Shape.NoFrame)
        self.scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.scroll.setWidget(body)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(10, 10, 10, 10)
        lay.setSpacing(6)
        lay.addWidget(self.filter)
        lay.addLayout(links)
        lay.addWidget(self.scroll, 1)
        self.chooser = chooser

    def _filter(self, text: str):
        query = text.strip().lower()
        shown = 0
        for group, names in self.members.items():
            hits = [n for n in names if query in n.lower()
                    or query in self.chooser.boxes[n].toolTip().lower()]
            for name in names:
                self.chooser.boxes[name].setVisible(name in hits)
            self.heads[group].setVisible(bool(hits))
            shown += len(hits)
        self.empty.setText(f'No indicators match "{text.strip()}".')
        self.empty.setVisible(not shown)

    def open_below(self, anchor: QWidget):
        """Shown under ``anchor`` (over it when the screen has no room below), as wide as it."""
        self.filter.clear()
        width = max(POPOVER_WIDTH, anchor.width())
        self.resize(width, min(POPOVER_HEIGHT, self.sizeHint().height()))
        below = anchor.mapToGlobal(QPoint(0, anchor.height() + 4))
        screen = QGuiApplication.screenAt(below) or QGuiApplication.primaryScreen()
        room = screen.availableGeometry()
        if below.y() + self.height() > room.bottom():
            below = anchor.mapToGlobal(QPoint(0, -self.height() - 4))
        below.setX(min(below.x(), room.right() - width))
        self.move(below)
        self.show()
        self.filter.setFocus()


class IndicatorChooser(QWidget):
    """Which indicators the rules may use. ``choices`` maps name -> (category label, description),
    in the order to list them; every one starts ticked."""

    changed = pyqtSignal()

    def __init__(self, choices: dict[str, tuple[str, str]]):
        super().__init__()
        self.boxes: dict[str, QCheckBox] = {}
        groups: dict[str, list[tuple[str, str]]] = {}
        for name, (group, tip) in choices.items():
            box = self.boxes[name] = QCheckBox(name, checked=True)
            box.setToolTip(tooltip(tip))
            box.toggled.connect(self._update)
            groups.setdefault(group, []).append((name, tip))
        self.count = QLabel(objectName="Count")
        self.names = QLabel(objectName="Names")
        self.names.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Preferred)
        self.names.setMinimumWidth(1)  # elided, never wider than the card
        choose = QLabel("Choose…", objectName="LinkText")
        self.summary = QPushButton(objectName="IndicatorSummary")
        self.summary.setToolTip(tooltip("Pick the indicators the rules may use."))
        row = QHBoxLayout(self.summary)
        row.setContentsMargins(10, 0, 10, 0)
        row.setSpacing(8)
        for label in (self.names, choose):
            label.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents)
        row.addWidget(self.names, 1)
        row.addWidget(choose)
        self.summary.setMinimumHeight(self.summary.sizeHint().height() + 10)
        self.summary.clicked.connect(self.open)
        self.popover = _Popover(self, groups)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.addWidget(self.summary)
        self._update()

    def selected(self) -> list[str]:
        return [name for name, box in self.boxes.items() if box.isChecked()]

    def set_selected(self, names):
        for name, box in self.boxes.items():
            box.blockSignals(True)
            box.setChecked(name in names)
            box.blockSignals(False)
        self._update()

    def open(self):
        self.popover.open_below(self.summary)

    def _update(self, *_):
        picked = self.selected()
        self.count.setText(f"{len(picked)} of {len(self.boxes)}")
        if len(picked) == len(self.boxes):
            self._text = "All, plugins included"
        else:
            self._text = ", ".join(picked) or "None ticked: choose at least one"
        self.names.setProperty("none", not picked)
        self.names.style().polish(self.names)
        self._elide()
        self.changed.emit()

    def _elide(self):
        width = max(1, self.names.width())
        self.names.setText(self.names.fontMetrics().elidedText(
            self._text, Qt.TextElideMode.ElideRight, width))
        self.names.setToolTip(tooltip(self._text) if self.names.text() != self._text else "")

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._elide()
