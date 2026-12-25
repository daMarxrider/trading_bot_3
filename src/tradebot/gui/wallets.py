# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The Wallets tab of the Portfolio page (#312): watch-only crypto wallets, their balances in the
portfolio currency (#347), the optional decoy queries and the explorer keys. The logic is in
:mod:`tradebot.wallets`."""

from __future__ import annotations

import time

import pandas as pd
from PyQt6.QtCore import QRect, Qt, pyqtSignal
from PyQt6.QtGui import QColor, QFont, QPainter
from PyQt6.QtWidgets import (
    QCheckBox,
    QComboBox,
    QDialog,
    QDialogButtonBox,
    QFormLayout,
    QHBoxLayout,
    QHeaderView,
    QLabel,
    QLineEdit,
    QPushButton,
    QSpinBox,
    QStyledItemDelegate,
    QTableView,
    QVBoxLayout,
    QWidget,
)

from tradebot.gui import dialogs
from tradebot.gui.common import DataFrameModel, TableWithEmpty, run_async
from tradebot.gui.theme import ThemeManager
from tradebot.wallets.core import DECOY_MAX, DECOY_MIN, Chain, WalletError
from tradebot.wallets.service import (
    Position,
    WalletService,
    default_service,
    latest_eur,
    wallet_fills,
)

DASH = chr(0x2013)
EVM_ENTRY = "evm"  #: one 0x address on every enabled EVM chain
NAMES = {"BTC": "Bitcoin", "ETH": "Ether", "BNB": "BNB", "POL": "Polygon", "SOL": "Solana",
         "TRX": "Tron", "ADA": "Cardano"}
DECOY_COPY = (
    "With this on, every query for your wallet goes out together with the same query for the "
    "decoy wallets of that chain, in random order. That is plausible deniability among N+1 "
    "wallets, not anonymity: the explorer still sees your IP address and the timing. The decoys "
    "are chosen once and only ever added to.")
KEY_HELP = {
    "etherscan": "Etherscan key (optional): a backup for Ethereum history, and for history on "
                 "Polygon, Arbitrum and Base if your plan covers them.",
    "nodereal": "NodeReal key (optional): the only way to read BNB Smart Chain history. "
                "Balances need no key.",
    "trongrid": "TronGrid key (optional): without it Tron requests are slow, and so are Tron "
                "decoys.",
}


class TwoLineDelegate(QStyledItemDelegate):
    """``TICKER`` with the product name beneath in the muted colour (the #310 row style)."""

    def __init__(self, themes: ThemeManager, parent=None):
        super().__init__(parent)
        self.themes = themes

    def paint(self, painter: QPainter, option, index):
        top, _, below = str(index.data() or "").partition("\n")
        painter.save()
        if option.state & option.state.State_Selected:
            painter.fillRect(option.rect, option.palette.highlight())
        area = option.rect.adjusted(8, 3, -4, -3)
        painter.setPen(QColor(self.themes.current.text))
        font = QFont(option.font)
        font.setBold(True)
        painter.setFont(font)
        painter.drawText(QRect(area.left(), area.top(), area.width(), area.height() // 2),
                         Qt.AlignmentFlag.AlignVCenter, top)
        small = QFont(option.font)
        small.setPointSizeF(max(option.font.pointSizeF() - 1.5, 7.0))
        painter.setFont(small)
        painter.setPen(QColor(self.themes.current.muted))
        painter.drawText(QRect(area.left(), area.top() + area.height() // 2, area.width(),
                               area.height() // 2), Qt.AlignmentFlag.AlignVCenter, below)
        painter.restore()


def frame(positions: list[Position]) -> pd.DataFrame:
    rows = []
    for p in positions:
        name = NAMES.get(p.symbol, "token" if p.listed else "not on a vetted list")
        rows.append({"asset": f"{p.symbol}\n{name}",
                     "wallet": f"{p.label or short(p.address)} {chr(0xB7)} {p.chain.title}",
                     "quantity": p.amount, "price": p.price, "value": p.value})
    cols = ["asset", "wallet", "quantity", "price", "value"]
    return pd.DataFrame(rows, columns=cols)


def short(address: str) -> str:
    return address if len(address) <= 14 else f"{address[:6]}{chr(0x2026)}{address[-4:]}"


class AddWalletDialog(QDialog):
    """Chain, address and a label. One entry covers every enabled EVM chain."""

    def __init__(self, service: WalletService, parent=None):
        super().__init__(parent)
        self.setWindowTitle("Add wallet")
        self.chain = _chain_combo(service)
        self.address = QLineEdit(placeholderText="Address (a public address, never a key)")
        self.label = QLineEdit(placeholderText="Name, e.g. Cold storage")
        note = QLabel("Watch-only: only the address is stored, in your own settings folder. "
                      "Single addresses; xpub is not supported yet.", wordWrap=True,
                      objectName="Muted")
        self.decoys = QLabel(wordWrap=True, objectName="Muted")
        self.chain.currentIndexChanged.connect(lambda _: self._sync(service))
        form = QFormLayout()
        form.addRow("Chain", self.chain)
        form.addRow("Address", self.address)
        form.addRow("Name", self.label)
        buttons = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok
                                   | QDialogButtonBox.StandardButton.Cancel)
        buttons.accepted.connect(self.accept)
        buttons.rejected.connect(self.reject)
        lay = QVBoxLayout(self)
        lay.addLayout(form)
        for part in (note, self.decoys, buttons):
            lay.addWidget(part)
        self.setMinimumWidth(420)
        self._sync(service)

    def _sync(self, service: WalletService) -> None:
        chains = self.chains()
        n = sum(service.store.decoy_count(c) for c in chains if service.store.decoy_on(c))
        self.decoys.setText(
            f"Decoys are on: {n} more decoy wallets are picked first, which can take a minute."
            if n else "")

    def chains(self) -> list[Chain]:
        data = self.chain.currentData()
        if data == EVM_ENTRY:
            return [c for c in Chain if c.is_evm and self._enabled(c)]
        return [Chain(data)]

    def _enabled(self, chain: Chain) -> bool:
        return self.chain.enabled_chains.get(chain.value, False)

    def result_values(self) -> tuple[str, str, str]:
        return self.chain.currentData(), self.address.text().strip(), self.label.text().strip()


def _chain_combo(service: WalletService):
    box = QComboBox()
    enabled = {c.value: service.store.enabled(c) for c in Chain}
    box.enabled_chains = enabled
    for chain in Chain:
        if chain.is_evm or not enabled[chain.value]:
            continue
        box.addItem(chain.title, chain.value)
    evm = [c.title for c in Chain if c.is_evm and enabled[c.value]]
    if evm:
        box.insertItem(1, "Ethereum and other EVM chains", EVM_ENTRY)
        box.setItemData(1, "One 0x address, watched on: " + ", ".join(evm),
                        Qt.ItemDataRole.ToolTipRole)
    return box


class WalletSettingsDialog(QDialog):
    """Which optional chains are on, the decoys per chain and the explorer keys."""

    def __init__(self, service: WalletService, parent=None):
        super().__init__(parent)
        self.setWindowTitle("Wallet settings")
        self.store = service.store
        self.service = service
        self.enabled = {c: QCheckBox(c.title) for c in Chain if c.optional}
        self.decoy_on = {c: QCheckBox(c.title) for c in Chain}
        self.decoy_n = {c: QSpinBox(minimum=DECOY_MIN, maximum=DECOY_MAX) for c in Chain}
        self.keys = {k: QLineEdit(self.store.key(k), placeholderText="not set",
                                  echoMode=QLineEdit.EchoMode.Password) for k in KEY_HELP}
        lay = QVBoxLayout(self)
        lay.addWidget(QLabel("Chains that are off until you switch them on"))
        for c, box in self.enabled.items():
            box.setChecked(self.store.enabled(c))
            lay.addWidget(box)
        lay.addWidget(QLabel("Hide among decoy wallets, per chain"))
        lay.addWidget(QLabel(DECOY_COPY, wordWrap=True, objectName="Muted"))
        for c in Chain:
            self.decoy_on[c].setChecked(self.store.decoy_on(c))
            self.decoy_n[c].setValue(self.store.decoy_count(c))
            self.decoy_n[c].setToolTip(f"Decoys per wallet, {DECOY_MIN} to {DECOY_MAX}")
            row = QHBoxLayout()
            row.addWidget(self.decoy_on[c], 1)
            row.addWidget(self.decoy_n[c])
            lay.addLayout(row)
        lay.addWidget(QLabel(self._tron_note(), wordWrap=True, objectName="Muted"))
        lay.addWidget(QLabel("Explorer keys, all optional"))
        for name, edit in self.keys.items():
            lay.addWidget(QLabel(KEY_HELP[name], wordWrap=True, objectName="Muted"))
            lay.addWidget(edit)
        buttons = QDialogButtonBox(QDialogButtonBox.StandardButton.Save
                                   | QDialogButtonBox.StandardButton.Cancel)
        buttons.accepted.connect(self.accept)
        buttons.rejected.connect(self.reject)
        lay.addWidget(buttons)

    def _tron_note(self) -> str:
        n = self.decoy_n[Chain.TRX].value()
        return (f"Tron without a key is throttled to TronGrid's keyless limit: a refresh with "
                f"{n} decoys per wallet takes minutes. Add a key to speed it up, or leave Tron's "
                f"decoys off.")

    def save(self) -> None:
        for c, box in self.enabled.items():
            if box.isChecked() != self.store.enabled(c):
                if box.isChecked():
                    self.service.enable_chain(c)
                else:
                    self.store.set_enabled(c, False)
        for c in Chain:
            self.store.set_decoys(c, self.decoy_on[c].isChecked(), self.decoy_n[c].value())
        for name, edit in self.keys.items():
            self.store.set_key(name, edit.text())


class WalletsView(QWidget):
    status = pyqtSignal(str)
    changed = pyqtSignal()  #: wallets were added or removed: reload the portfolio

    def __init__(self, engine, themes: ThemeManager, service: WalletService | None = None):
        super().__init__()
        self.engine, self.themes = engine, themes
        self.service = service or default_service()
        self.currency = "EUR"  #: of the prices :meth:`fetch` gave last (#347)
        self.model = DataFrameModel(formats={
            "quantity": lambda v: f"{v:,.6g}", "price": lambda v: f"{v:,.2f}",
            "value": lambda v: f"{v:,.2f}"})
        table = QTableView()
        table.setModel(self.model)
        table.setItemDelegateForColumn(0, TwoLineDelegate(themes, table))
        table.verticalHeader().setVisible(False)
        table.verticalHeader().setDefaultSectionSize(44)
        table.horizontalHeader().setSectionResizeMode(QHeaderView.ResizeMode.Stretch)
        table.setSortingEnabled(True)
        table.setEditTriggers(QTableView.EditTrigger.NoEditTriggers)
        table.setSelectionBehavior(QTableView.SelectionBehavior.SelectRows)
        self.total = QLabel(DASH, objectName="KpiValue")
        self.note = QLabel("", wordWrap=True, objectName="Muted")
        self.hidden_tokens = QCheckBox("Show hidden tokens")
        self.hidden_tokens.setToolTip("Tokens that are on no vetted list or have no market price "
                                      "are hidden: most of them are airdrop spam.")
        self.hidden_tokens.setChecked(self.service.store.show_hidden_tokens)
        self.hidden_tokens.setMinimumHeight(24)
        self.hidden_tokens.toggled.connect(self._toggle_hidden)
        self.add_btn = QPushButton("Add wallet")
        self.add_btn.setObjectName("Primary")
        self.add_btn.clicked.connect(self.add)
        self.refresh_btn = QPushButton("Refresh")
        self.refresh_btn.clicked.connect(self.refresh)
        self.settings_btn = QPushButton("Settings")
        self.settings_btn.clicked.connect(self.edit_settings)
        bar = QHBoxLayout()
        bar.addWidget(QLabel("Total"))
        bar.addWidget(self.total)
        bar.addStretch()
        for w in (self.hidden_tokens, self.settings_btn, self.refresh_btn, self.add_btn):
            bar.addWidget(w)
        self.empty = TableWithEmpty(table, self.model, themes, "wallet", "No wallets watched",
                                    "Add a public address to see its balance in the portfolio. "
                                    "Nothing here can move your funds.")
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 12, 0, 0)
        lay.addLayout(bar)
        lay.addWidget(self.empty, 1)
        lay.addWidget(self.note)

    # ------------------------------------------------------------ data (blocking, run in a worker)
    def _close(self, symbol: str):
        start = pd.Timestamp.now(tz="UTC") - pd.Timedelta(days=10)
        return self.engine.get_ohlc(symbol, "1d", start=start)["close"]

    def fetch(self) -> tuple[list[Position], list[str]]:
        """The positions priced in the portfolio currency (#347: euros converted at today's rate)
        and a note for every chain that failed."""
        from tradebot.portfolio_account import price_rules

        rules = price_rules(self.engine, {})
        self.currency = rules.base
        store, notes, balances = self.service.store, [], []
        for chain in Chain:
            if not (store.enabled(chain) and store.wallets(chain)):
                continue
            try:
                balances += self.service.balances(chain)
            except WalletError as exc:
                notes.append(f"{chain.title}: {exc}")
        notes += [b.note for b in balances if b.note]
        cache: dict[str, float | None] = {}

        def price(symbol: str):
            if symbol not in cache:
                cache[symbol] = rules.amount(latest_eur(self._close, symbol), "EUR")
            return cache[symbol]

        return self.service.positions(balances, price, store.show_hidden_tokens), notes

    def fetch_fills(self, get_close) -> tuple[list[dict], list[str]]:
        """The wallets' history as fills for the performance chart, and a note per chain without
        one (BNB Smart Chain without a NodeReal key, for example)."""
        store, notes, fills = self.service.store, [], []
        positions, _ = self.fetch()
        amounts: dict[str, float] = {}
        for p in positions:
            if p.listed and p.price is not None:
                amounts[p.symbol] = amounts.get(p.symbol, 0.0) + p.amount
        for chain in Chain:
            if not (store.enabled(chain) and store.wallets(chain)):
                continue
            try:
                moves = [m for ms in self.service.history(chain).values() for m in ms]
            except WalletError as exc:
                notes.append(f"{chain.title}: history unavailable ({exc})")
                continue
            fills += wallet_fills(moves, amounts, self._price_at(get_close))
        return fills, notes

    @staticmethod
    def _price_at(get_close):
        from tradebot.wallets.service import eur_series

        cache: dict[str, pd.Series] = {}

        def price(symbol: str, when: float):
            if symbol not in cache:
                try:
                    cache[symbol] = eur_series(get_close, symbol)
                except Exception:
                    cache[symbol] = pd.Series(dtype=float)
            series = cache[symbol]
            if series.empty:
                return None
            at = series[series.index <= pd.Timestamp(when, unit="s", tz="UTC")]
            return float(at.iloc[-1] if len(at) else series.iloc[0])

        return price

    # ------------------------------------------------------------ actions
    def refresh(self) -> None:
        self.status.emit("reading wallet balances …")
        run_async(self.fetch, self._shown, lambda e: self.status.emit(f"wallets failed: {e}"))

    def _shown(self, result) -> None:
        positions, notes = result
        self.model.set_frame(frame(positions).sort_values("value", ascending=False,
                                                          na_position="last"))
        total = sum(p.value or 0.0 for p in positions)
        self.total.setText(f"{total:,.2f} {self.currency}")
        self.note.setText("\n".join(notes))
        self.status.emit(f"wallets: {len(positions)} positions")

    def _toggle_hidden(self, on: bool) -> None:
        self.service.store.show_hidden_tokens = on
        self.refresh()

    def add(self) -> None:
        dialog = AddWalletDialog(self.service, self)
        if dialogs.exec_dialog(dialog) != QDialog.DialogCode.Accepted:
            return
        chain, address, label = dialog.result_values()
        self.status.emit("adding the wallet" + (" and choosing decoys …"
                                                if self._decoys_for(dialog) else " …"))

        def work():
            if chain == EVM_ENTRY:
                return self.service.add_evm_wallet(address, label)
            return self.service.add_wallet(Chain(chain), address, label)

        run_async(work, self._added, lambda e: self._failed(e))

    def _decoys_for(self, dialog: AddWalletDialog) -> bool:
        return any(self.service.store.decoy_on(c) for c in dialog.chains())

    def _added(self, _result) -> None:
        self.changed.emit()
        self.refresh()

    def _failed(self, message: str) -> None:
        self.note.setText(message)
        self.status.emit("wallet not added")

    def edit_settings(self) -> None:
        dialog = WalletSettingsDialog(self.service, self)
        if dialogs.exec_dialog(dialog) != QDialog.DialogCode.Accepted:
            return
        dialog.save()
        started = time.monotonic()
        self.status.emit("choosing decoys …")

        def work():
            return sum(self.service.ensure_decoys(c) for c in Chain
                       if self.service.store.decoy_on(c))

        run_async(work, lambda n: self._decoyed(n, started), self._failed)

    def _decoyed(self, added: int, _started: float) -> None:
        self.status.emit(f"{added} decoy wallets added" if added else "wallet settings saved")
        self.changed.emit()

