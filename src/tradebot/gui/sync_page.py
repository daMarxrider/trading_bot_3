# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Settings → Sync Devices (#336): the phones paired with this computer, and the server they
connect to, which runs only while this page is open (:mod:`tradebot.sync_server`)."""

from __future__ import annotations

import logging
import socket
from datetime import datetime

from PyQt6.QtCore import Qt, QTimer, pyqtSignal
from PyQt6.QtGui import QPixmap
from PyQt6.QtWidgets import (
    QGroupBox,
    QHBoxLayout,
    QLabel,
    QMessageBox,
    QPushButton,
    QVBoxLayout,
    QWidget,
)

from tradebot.gui import dialogs
from tradebot.gui.theme import ThemeManager
from tradebot.journal import Journal
from tradebot.sync import DesktopSide, SyncState
from tradebot.sync_settings import DesktopSettings

log = logging.getLogger(__name__)

PORT = 47812  #: the server's port when it is free (the phone finds it again by the search anyway)


def _when(ms: int | None) -> str:
    if not ms:
        return "never"
    d = datetime.fromtimestamp(ms / 1000)
    return f"{d.day} {d:%b %Y, %H:%M}"


def _count(n: int, one: str, many: str | None = None) -> str:
    return f"{n} {one if n == 1 else (many or one + 's')}"


class SyncPage(QWidget):
    message = pyqtSignal(str)  #: for the status bar
    synced = pyqtSignal()  #: a sync wrote the journal or a broker file: reload what shows them
    _incoming = pyqtSignal(object)  # a Request, from a server thread
    _finished = pyqtSignal(str, list)  # device name, errors, from a server thread
    _paired = pyqtSignal()  # a phone was saved as paired, from a server thread

    def __init__(self, state: SyncState | None = None, journal_factory=Journal, side_factory=None,
                 server_factory=None, parent=None, app_settings=None):
        super().__init__(parent)
        self.state = state or SyncState()
        self._journal_factory = journal_factory
        # settings sync (#345) only with the window's Settings: a second instance of
        # settings.json would be overwritten by the window's next save
        kinds = DesktopSettings(app_settings) if app_settings is not None else None
        self._side_factory = side_factory or (lambda j, s: DesktopSide(j, s, settings=kinds))
        self._server_factory = server_factory or _start_server
        self._server = None
        self._journal = None
        self._failed = False  # didn't start: not retried until the page is shown again
        self._incoming.connect(self._answer)
        self._finished.connect(self._done)
        self._paired.connect(self._list_devices)
        self._watch = QTimer(self, interval=500)
        self._watch.timeout.connect(self._follow_visibility)
        self._watch.start()

        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 4, 0)
        lay.addWidget(self._this_computer())
        self.devices_box = QGroupBox("Paired phones")
        self.devices_lay = QVBoxLayout(self.devices_box)
        lay.addWidget(self.devices_box)
        lay.addWidget(QLabel(
            "A sync exchanges the Journal's trades, the broker files set under Integrations, and "
            "your setup: watchlists, wallets, alerts, portfolio targets and benchmark, chart "
            "layouts and drawings, news sources. Compressed and encrypted, over your own network "
            "only. Keys, passwords and this computer's look and layout stay here. Both devices "
            "ask before anything is written.", objectName="Muted", wordWrap=True))
        lay.addStretch()
        self._list_devices()

    # -- layout ----------------------------------------------------------------------------
    def _this_computer(self) -> QGroupBox:
        box = QGroupBox("This computer")
        col = QVBoxLayout(box)
        self.status = QLabel("", wordWrap=True)
        col.addWidget(self.status)
        self.qr_link = QLabel()
        self.qr_link.setTextInteractionFlags(Qt.TextInteractionFlag.LinksAccessibleByMouse
                                             | Qt.TextInteractionFlag.LinksAccessibleByKeyboard)
        self.qr_link.linkActivated.connect(lambda _: self.hide_qr() if self.qr.isVisible()
                                           else self.show_qr())
        self.qr_link.setMinimumHeight(24)  # a target, not only a line of text
        self._link_text = "Use a QR code instead"
        self._paint_link()
        if ThemeManager.active is not None:
            ThemeManager.active.changed.connect(lambda _: self._paint_link())
        col.addWidget(self.qr_link)
        self.qr = QLabel(alignment=Qt.AlignmentFlag.AlignLeft)
        self.qr.setVisible(False)
        col.addWidget(self.qr)
        self.qr_note = QLabel("Scan it under Sync Devices on the phone. It pairs once; a new code "
                              "is made each time this page opens.", objectName="Muted",
                              wordWrap=True)
        self.qr_note.setVisible(False)
        col.addWidget(self.qr_note)
        return box

    def _list_devices(self):
        while self.devices_lay.count():
            w = self.devices_lay.takeAt(0).widget()
            if w is not None:
                w.deleteLater()
        if not self.state.devices:
            self.devices_lay.addWidget(QLabel("No phone yet. Pair one from its Sync Devices "
                                              "settings.", objectName="Muted", wordWrap=True))
            return
        for device, info in sorted(self.state.devices.items(), key=lambda d: d[1].get("name", "")):
            row = QWidget()
            h = QHBoxLayout(row)
            h.setContentsMargins(0, 0, 0, 0)
            text = QVBoxLayout()
            text.addWidget(QLabel(info.get("name") or "A phone"))
            text.addWidget(QLabel(f"Paired {_when(info.get('paired'))} · last synced "
                                  f"{_when(info.get('synced'))}", objectName="Muted"))
            h.addLayout(text, 1)
            remove = QPushButton("Remove", toolTip="Unpair: the phone can't sync with this "
                                 "computer until it is paired again")
            remove.clicked.connect(lambda _, d=device: self._remove(d))
            h.addWidget(remove)
            self.devices_lay.addWidget(row)

    # -- the server's life: while the page shows -------------------------------------------
    def _follow_visibility(self):
        """Polled: the server runs while this page is on screen, and stops when the user moves
        to another settings page, another page of the window, or closes it."""
        if self.isVisible() and self._server is None and not self._failed:
            self._start()
        elif not self.isVisible():
            self._failed = False
            if self._server is not None:
                self.stop()

    def _start(self):
        if self._server is not None:
            return
        self.hide_qr()
        try:
            self._journal = self._journal_factory()
            side = self._side_factory(self._journal, self.state)
            self._server = self._server_factory(side, self.state, self._incoming.emit,
                                                lambda name, errors: self._finished.emit(name,
                                                                                         errors),
                                                self._paired.emit)
        except Exception as e:  # the page still lists the devices; say why syncing can't start
            log.exception("sync server didn't start")
            self.status.setText(f"Syncing isn't available right now: {e}")
            self.qr_link.setVisible(False)
            self.stop()
            self._failed = True
            return
        self.qr_link.setVisible(True)
        self.status.setText(f"Ready. On your phone, open Settings → Sync Devices and pick "
                            f"<b>{socket.gethostname()}</b>. This computer can be found while "
                            f"this page is open.")

    def stop(self):
        if self._server is not None:
            server, self._server = self._server, None
            server.stop()
        if self._journal is not None:
            journal, self._journal = self._journal, None
            journal.close()

    def show_qr(self):
        if self._server is None:
            return
        from tradebot.sync_server import local_addresses, qr_payload
        payload = qr_payload(local_addresses(), self._server.port, self._server.service)
        self.qr.setPixmap(qr_pixmap(payload))
        self.qr.setVisible(True)
        self.qr_note.setVisible(True)
        self._link_text = "Hide the QR code"
        self._paint_link()

    def hide_qr(self):
        self.qr.setVisible(False)
        self.qr_note.setVisible(False)
        self._link_text = "Use a QR code instead"
        self._paint_link()

    def _paint_link(self):
        """The link in the theme's accent: Qt's own link blue is unreadable on the dark themes."""
        theme = ThemeManager.active.current if ThemeManager.active is not None else None
        colour = getattr(theme, "accent", None)
        style = f" style='color:{colour}'" if colour else ""
        self.qr_link.setText(f"<a href='qr'{style}>{self._link_text}</a>")

    # -- requests from the phone ---------------------------------------------------------------
    def _answer(self, request):
        name = request.name or "A phone"
        if request.kind == "pair":
            text = (f"<b>{name}</b> wants to pair with this computer.<br><br>Pair only if the "
                    f"phone shows <b>{request.code[:3]} {request.code[3:]}</b>.")
            ok = self._ask("Pair a phone", text, "Pair", "Don't pair")
        else:
            p = request.preview
            text = (f"<b>{name}</b> wants to sync.<br><br>This computer receives "
                    f"{_count(p.get('take', 0), 'change')}, the phone receives "
                    f"{_count(p.get('give', 0), 'change')}.")
            if p.get("conflicts"):
                text += (f" {_count(p['conflicts'], 'record')} changed on both; you choose "
                         f"which version to keep on the phone.")
            ok = self._ask("Sync with a phone", text, "Sync", "Not now")
        if request.expired:
            self.message.emit("The phone stopped waiting; start again from the phone.")
            return
        request.accept() if ok else request.decline()  # a pairing is listed once it is saved

    def _ask(self, title: str, text: str, yes: str, no: str) -> bool:
        box = QMessageBox(QMessageBox.Icon.Question, title, text, parent=self)
        box.setTextFormat(Qt.TextFormat.RichText)
        accept = box.addButton(yes, QMessageBox.ButtonRole.AcceptRole)
        box.addButton(no, QMessageBox.ButtonRole.RejectRole)
        dialogs.exec_dialog(box)
        return box.clickedButton() is accept

    def _done(self, name: str, errors: list):
        self._list_devices()
        self.synced.emit()
        if errors:
            dialogs.warning(self, "Sync", f"Synced with {name}, but not everything could be "
                                "written:\n\n" + "\n".join(errors))
        else:
            self.message.emit(f"Synced with {name}")

    def _remove(self, device: str):
        name = self.state.devices.get(device, {}).get("name") or "this phone"
        if self._ask("Remove phone", f"Unpair <b>{name}</b>? It can't sync with this computer "
                     "until you pair it again.", "Remove", "Keep"):
            self.state.forget(device)
            self._list_devices()


def qr_pixmap(payload: str) -> QPixmap:
    """The QR code, dark on white whatever the theme (scanners want that), with its quiet zone."""
    import io

    import segno
    buf = io.BytesIO()
    segno.make(payload, error="m").save(buf, kind="png", scale=5, border=4)
    pix = QPixmap()
    pix.loadFromData(buf.getvalue(), "PNG")
    return pix


def _start_server(side, state, on_request, on_synced, on_paired):
    from tradebot.config import os_config_dir
    from tradebot.sync_server import Identity, SyncServer, SyncService
    service = SyncService(Identity(os_config_dir() / "sync"), side, state, on_request, on_synced)
    service.on_paired = on_paired
    try:
        server = SyncServer(service, port=PORT)
    except OSError:  # taken: any port, the phone finds it by the search
        server = SyncServer(service)
    server.start()
    return server
