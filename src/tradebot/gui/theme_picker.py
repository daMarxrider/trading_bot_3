# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The theme picker in Settings → Appearance, as on Android: every theme a card with a small
preview of its colours (a distressed theme's card shows its edge), grouped under muted heads.
Picking a card applies the theme at once.
"""

from __future__ import annotations

from PyQt6.QtCore import QPointF, QRectF, QSize, Qt, pyqtSignal
from PyQt6.QtGui import QColor, QFont, QFontMetrics, QPainter, QPainterPath, QPen, QRadialGradient
from PyQt6.QtWidgets import QAbstractButton, QButtonGroup, QGridLayout, QLabel, QVBoxLayout, QWidget

from tradebot.gui.theme import GlassBackdrop, Theme, ThemeManager, qcolor

#: (head, theme keys) in order; themes in none of them (the user's own) go under "Your themes"
GROUPS = (
    ("Everyday", ("graphite", "paper", "dark", "light")),
    ("Glass · panels over coloured light", ("liquid", "rune", "glass")),
    (
        "Period pieces · popups with torn, chipped or glitched edges",
        ("extra", "gazette", "phosphor", "neon"),
    ),
)
COLUMNS = 4
#: what each card says, as its tooltip
TIPS = {
    "graphite": "Dark grey, easy on the eyes at night.",
    "paper": "Light and warm, for daylight.",
    "dark": "A cooler dark, blue-grey panels.",
    "light": "Plain light grey and white.",
    "liquid": "Dark glass over coloured light. The chart fills the page and the panels "
    "float over it as lenses; how much they move is under Glass motion.",
    "rune": "Frosted dark glass with springy switches and segmented buttons.",
    "glass": "Translucent panels over coloured light.",
    "extra": "A 1920s special edition: yellowed newsprint, ink-black headlines in capitals, red as "
    "the spot colour. Menus and dialogs are torn sheets.",
    "gazette": "An 1890s gazette: aged paper and a book serif. Menus and dialogs are old cards, "
    "chipped and cracked, with foxing.",
    "phosphor": "A green CRT terminal in monospace. Menus and dialogs have chamfered edges, "
    "a dropped corner, scanline tears and a glowing border.",
    "neon": "A cyan and magenta HUD in monospace. Menus and dialogs have cut and notched "
    "corners and a glowing border.",
}
PREVIEW_H = 84
CARD_PAD = 8
BARS = (0.3, 0.5, 0.4, 0.7, 0.55, 0.8, 0.65)


class ThemeCard(QAbstractButton):
    """One theme: its preview, and its name under it, ticked while it is the one in use."""

    def __init__(self, key: str, theme: Theme, themes: ThemeManager, parent=None):
        super().__init__(parent)
        self.key, self.theme, self.themes = key, theme, themes
        self.setCheckable(True)
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        self.setAttribute(Qt.WidgetAttribute.WA_Hover)
        self.setText(theme.name)
        self.setAccessibleName(theme.name)
        self.setToolTip(TIPS.get(key, f"Your theme {theme.name}."))

    def sizeHint(self) -> QSize:
        return QSize(170, PREVIEW_H + 2 * CARD_PAD + self.fontMetrics().height() + 10)

    def minimumSizeHint(self) -> QSize:
        """Room for the whole name, bold and ticked (a monospace theme's names run wide)."""
        bold = QFont(self.font())
        bold.setWeight(QFont.Weight.DemiBold)
        name = QFontMetrics(bold).horizontalAdvance(self.theme.name)
        return QSize(max(130, name + 2 * CARD_PAD + 8 + 17 + 4), self.sizeHint().height())

    def paintEvent(self, _event):
        ui, t = self.themes.current, self.theme  # the card's frame in the theme in use
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        frame = QRectF(self.rect()).adjusted(1, 1, -1, -1)
        on, hover = self.isChecked(), self.underMouse() or self.hasFocus()
        p.setPen(
            QPen(
                qcolor(ui.accent if on else ui.muted if hover else ui.panel_border), 2 if on else 1
            )
        )
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.drawRoundedRect(frame, 12, 12)
        preview = QRectF(CARD_PAD, CARD_PAD, self.width() - 2 * CARD_PAD, PREVIEW_H)
        self._paint_preview(p, preview, t)
        title = QRectF(
            CARD_PAD + 4,
            preview.bottom() + 4,
            preview.width() - 8,
            self.height() - preview.bottom() - 8,
        )
        if on:
            p.setPen(QPen(qcolor(ui.accent), 2))
            y = title.center().y()
            p.drawPolyline(
                [
                    QPointF(title.left(), y),
                    QPointF(title.left() + 4, y + 4),
                    QPointF(title.left() + 11, y - 4),
                ]
            )
            title.setLeft(title.left() + 17)
        p.setPen(qcolor(ui.text))
        f = self.font()
        f.setWeight(600 if on else 500)
        p.setFont(f)
        name = self.fontMetrics().elidedText(
            t.name, Qt.TextElideMode.ElideRight, int(title.width())
        )
        p.drawText(title, Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter, name)
        p.end()

    @staticmethod
    def _paint_preview(p: QPainter, r: QRectF, t: Theme):
        """The theme in miniature: its ground, an accent bar, a panel with up and down bars."""
        corner = min(t.radius, 8)
        clip = QPainterPath()
        clip.addRoundedRect(r, corner, corner)
        p.save()
        p.setClipPath(clip)
        p.fillRect(r, qcolor(t.bg))
        if t.glass:  # the coloured light under the glass
            lights = t.lights or tuple((x, y, rad, rad, c) for x, y, rad, c in GlassBackdrop.BLOBS)
            for x, y, rx, _ry, color in lights:
                centre = QPointF(r.left() + x * r.width(), r.top() + y * r.height())
                grad = QRadialGradient(centre, rx * max(r.width(), r.height()))
                c = qcolor(color)
                c.setAlpha(110)
                grad.setColorAt(0.0, c)
                c.setAlpha(0)
                grad.setColorAt(1.0, c)
                p.fillRect(r, grad)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(qcolor(t.accent))
        p.drawRoundedRect(
            QRectF(r.left() + 10, r.top() + 10, r.width() / 2, 8), min(corner, 4), min(corner, 4)
        )
        panel = QRectF(r.left() + 10, r.top() + 26, r.width() - 20, r.height() - 36)
        if t.edge:  # a distressed theme: the panel is one of its popups' sheets in miniature
            from tradebot.gui import distress

            sheet = distress.sheet(
                distress.look(t),
                "tip",
                (int(panel.width()), int(panel.height())),
                p.device().devicePixelRatioF(),
            )
            p.drawImage(panel.topLeft(), sheet)
        else:
            p.setBrush(qcolor(t.panel))
            p.setPen(QPen(qcolor(t.panel_border), 1))
            p.drawRoundedRect(panel, min(corner, 6), min(corner, 6))
        inner = panel.adjusted(8, 7, -8, -7)
        gap, n = 3.0, len(BARS)
        w = (inner.width() - gap * (n - 1)) / n
        p.setPen(Qt.PenStyle.NoPen)
        for i, h in enumerate(BARS):
            p.setBrush(QColor(qcolor(t.down if i % 3 == 2 else t.up)))
            p.drawRect(
                QRectF(
                    inner.left() + i * (w + gap),
                    inner.bottom() - h * inner.height(),
                    w,
                    h * inner.height(),
                )
            )
        p.restore()


class ThemePicker(QWidget):
    """The cards under their heads; :attr:`chosen` with the key of a card the user picks."""

    chosen = pyqtSignal(str)

    def __init__(self, themes: ThemeManager, current: str, parent=None):
        super().__init__(parent)
        self.themes = themes
        self.group = QButtonGroup(self)
        self.group.setExclusive(True)
        self.cards: dict[str, ThemeCard] = {}
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(6)
        placed = {k for _, keys in GROUPS for k in keys}
        groups = [(head, [k for k in keys if k in themes.themes]) for head, keys in GROUPS]
        groups.append(("Your themes", [k for k in themes.themes if k not in placed]))
        for head, keys in groups:
            if not keys:
                continue
            lay.addWidget(QLabel(head, objectName="Muted"))
            grid = QGridLayout()
            grid.setSpacing(10)
            for i, key in enumerate(keys):
                card = self.cards[key] = ThemeCard(key, themes.themes[key], themes, self)
                self.group.addButton(card)
                grid.addWidget(card, i // COLUMNS, i % COLUMNS)
            for col in range(COLUMNS):
                grid.setColumnStretch(col, 1)
            lay.addLayout(grid)
            lay.addSpacing(6)
        self.select(current)
        self.group.buttonClicked.connect(lambda card: self.chosen.emit(card.key))
        themes.changed.connect(lambda _: self.update_cards())

    def current(self) -> str | None:
        card = self.group.checkedButton()
        return card.key if card else None

    def select(self, key: str):
        """Tick ``key``'s card without applying it."""
        card = self.cards.get(key) or next(iter(self.cards.values()))
        card.setChecked(True)

    def pick(self, key: str):
        """As if the user clicked ``key``'s card."""
        self.cards[key].click()

    def update_cards(self):
        for card in self.cards.values():
            card.update()
