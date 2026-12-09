# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Settings → Sync Devices on the desktop (#336)."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PyQt6")
pytest.importorskip("segno")
from PyQt6.QtWidgets import QApplication, QLabel, QPushButton

from tradebot.gui.settings import SettingsDialog
from tradebot.gui.sync_page import SyncPage
from tradebot.gui.theme import ThemeManager
from tradebot.sync import SyncState
from tradebot.sync_server import Request

from .conftest import assert_usable


class FakeServer:
    def __init__(self, calls):
        self.calls, self.port = calls, 47812
        self.service = type("S", (), {"identity": type("I", (), {"fingerprint": "ab" * 32})(),
                                      "qr_secret": "one-time"})()

    def stop(self):
        self.calls.append("stop")


@pytest.fixture
def page(tmp_path):
    app = QApplication.instance() or QApplication([])
    calls = []

    def start(side, state, on_request, on_synced, on_paired):
        calls.append("start")
        return FakeServer(calls)

    state = SyncState(tmp_path / "sync.json")
    p = SyncPage(state, journal_factory=lambda: type("J", (), {"close": lambda self: None})(),
                 side_factory=lambda j, s: None, server_factory=start)
    p._app, p.calls = app, calls
    p.resize(760, 560)
    yield p
    p._watch.stop()
    p.stop()


def test_the_server_runs_only_while_the_page_shows(page):
    page._follow_visibility()
    assert page.calls == [], "not shown yet"
    page.show()
    page._follow_visibility()
    page._follow_visibility()
    assert page.calls == ["start"]
    assert "Ready" in page.status.text()
    page.hide()
    page._follow_visibility()
    assert page.calls == ["start", "stop"]


def test_a_server_that_cannot_start_is_said_and_not_retried(page):
    def broken(*a):
        page.calls.append("try")
        raise OSError("address in use")

    page._server_factory = broken
    page.show()
    page._follow_visibility()
    page._follow_visibility()
    assert page.calls == ["try"]
    assert "isn't available" in page.status.text() and "address in use" in page.status.text()
    assert page.qr_link.isHidden()


def test_the_qr_code_shows_on_request(page):
    page.show()
    page._follow_visibility()
    assert page.qr.isHidden()
    page.show_qr()
    assert not page.qr.isHidden() and not page.qr.pixmap().isNull()
    assert page.qr.pixmap().width() >= 150, "big enough for a phone camera"


@pytest.mark.parametrize("answer", [True, False])
def test_a_pairing_is_asked_with_the_code(page, monkeypatch, answer):
    asked = []
    monkeypatch.setattr(page, "_ask", lambda title, text, yes, no: asked.append(text) or answer)
    r = Request("pair", "phone-1", "Pixel", code="123456")
    page._answer(r)
    assert "Pixel" in asked[0] and "123 456" in asked[0]
    assert r.state == ("accepted" if answer else "declined")


def test_a_sync_is_asked_with_what_each_side_gets(page, monkeypatch):
    asked = []
    monkeypatch.setattr(page, "_ask", lambda title, text, yes, no: asked.append(text) or True)
    r = Request("sync", "phone-1", "Pixel", preview={"give": 1, "take": 3, "conflicts": 2})
    page._answer(r)
    assert "receives 3 changes, the phone receives 1 change" in asked[0]
    assert "2 records changed on both" in asked[0]
    assert r.state == "accepted"


def test_paired_phones_are_listed_and_removed(page, monkeypatch):
    page.state.devices["phone-1"] = {"name": "Pixel", "token": "h", "paired": 1_772_442_900_000}
    page._list_devices()
    page.show()
    QApplication.processEvents()
    remove = [b for b in page.devices_box.findChildren(QPushButton) if b.text() == "Remove"]
    assert len(remove) == 1
    assert_usable(remove[0])
    monkeypatch.setattr(page, "_ask", lambda *a: True)
    remove[0].click()
    assert page.state.devices == {}
    assert SyncState(page.state.path).devices == {}


def test_settings_has_the_page_and_it_fits_the_smallest_window(tmp_path, monkeypatch):
    monkeypatch.setenv("TRADEBOT_CONFIG", str(tmp_path / "config.toml"))
    app = QApplication.instance() or QApplication([])
    dlg = SettingsDialog(ThemeManager(user_dir=tmp_path / "themes"), "graphite", embedded=True)
    dlg._app = app
    try:
        assert "Sync Devices" in dlg.page_names
        dlg.sync_page._server_factory = lambda *a: FakeServer([])
        dlg.resize(1024 - 200, 640 - 60)  # the window's minimum, less the navigation
        dlg.show()
        dlg.show_page("Sync Devices")
        QApplication.processEvents()
        dlg.sync_page._follow_visibility()
        QApplication.processEvents()
        assert_usable(dlg.sync_page.qr_link)
    finally:
        dlg.sync_page._watch.stop()
        dlg.sync_page.stop()
        dlg.close()


def test_the_link_hides_the_qr_code_again(page):
    page.show()
    page._follow_visibility()
    page.qr_link.linkActivated.emit("qr")
    assert not page.qr.isHidden() and "Hide" in page.qr_link.text()
    page.qr_link.linkActivated.emit("qr")
    assert page.qr.isHidden() and "Use a QR code instead" in page.qr_link.text()


def test_a_phone_is_listed_as_soon_as_its_pairing_is_saved(page, monkeypatch):
    monkeypatch.setattr(page, "_ask", lambda *a: True)
    page._answer(Request("pair", "phone-1", "Pixel", code="123456"))
    page.state.devices["phone-1"] = {"name": "Pixel", "token": "h", "paired": 1_772_442_900_000}
    page._paired.emit()  # what the server does once the phone has fetched its token
    QApplication.processEvents()
    shown = [page.devices_lay.itemAt(i).widget() for i in range(page.devices_lay.count())]
    names = [lab.text() for w in shown
             for lab in ([w] if isinstance(w, QLabel) else w.findChildren(QLabel))]
    assert "Pixel" in names
    assert not any("No phone yet" in n for n in names)
