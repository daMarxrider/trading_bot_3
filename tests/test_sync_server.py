# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Sync Devices (#336): the desktop's server, driven over real TLS on localhost by a client that
does what the phone does (pins the certificate, commits to its nonce, polls)."""

import http.client
import json
import os
import secrets
import socket
import ssl
import threading
from datetime import UTC, datetime

import pytest

from tradebot.journal import Journal
from tradebot.sync import (
    REBUILT,
    SCALABLE_HEADER,
    DesktopSide,
    SyncState,
    digest,
    fill_data,
    fill_key,
    pack,
    plan,
)
from tradebot.sync_server import (
    DISCOVERY_ASK,
    Identity,
    SyncServer,
    SyncService,
    commitment,
    fingerprint,
    pairing_code,
    qr_payload,
)

T0 = datetime(2026, 3, 2, 9, 15, tzinfo=UTC)


class Phone:
    """The phone's side of the protocol, pinned to ``pin``."""

    def __init__(self, port: int, pin: str):
        self.port, self.pin, self.token = port, pin, ""
        self.device = "phone-" + secrets.token_hex(4)

    def call(self, method: str, path: str, body: dict | None = None) -> tuple[int, dict]:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE  # pinned below instead
        conn = http.client.HTTPSConnection("127.0.0.1", self.port, context=ctx, timeout=10)
        try:
            conn.connect()
            seen = fingerprint(conn.sock.getpeercert(binary_form=True))
            assert seen == self.pin, "the desktop's certificate is pinned"
            headers = {"Content-Type": "application/json"}
            if self.token:
                headers["Authorization"] = f"Bearer {self.token}"
            conn.request(method, path, json.dumps(body) if body is not None else None, headers)
            r = conn.getresponse()
            return r.status, json.loads(r.read())
        finally:
            conn.close()

    def pair_by_code(self, svc) -> str:
        nonce = secrets.token_hex(16)
        status, out = self.call("POST", "/pair/start", {"device": self.device, "name": "Pixel",
                                                         "commit": commitment(nonce)})
        assert status == 200
        assert self.call("POST", "/pair/reveal", {"device": self.device, "nonce": nonce})[0] == 200
        return pairing_code(self.pin, nonce, out["nonce"])


@pytest.fixture
def desk(tmp_path):
    journal = Journal(tmp_path / "j.sqlite")
    state = SyncState(tmp_path / "sync.json")
    brokers = {}
    side = DesktopSide(journal, state, tmp_path / "sync", lambda b: dict(brokers.get(b, {})),
                       lambda k, v, table: brokers.setdefault(table[8:], {}).update({k: v}) or True)
    asked = []
    synced = []
    paired_calls = []
    svc = SyncService(Identity(tmp_path), side, state, asked.append,
                      lambda name, errors: synced.append((name, errors)))
    svc.on_paired = lambda: paired_calls.append(set(state.devices))
    server = SyncServer(svc, host="127.0.0.1", discovery_port=None)
    server.start()
    yield type("Desk", (), {"svc": svc, "server": server, "journal": journal, "state": state,
                            "asked": asked, "synced": synced, "paired": paired_calls,
                            "brokers": brokers, "tmp": tmp_path})
    server.stop()
    journal.close()


def paired(desk) -> Phone:
    phone = Phone(desk.server.port, desk.svc.identity.fingerprint)
    phone.pair_by_code(desk.svc)
    desk.asked[-1].accept()
    phone.token = phone.call("GET", f"/pair/status?device={phone.device}")[1]["token"]
    return phone


def test_the_identity_is_made_once_and_its_key_kept_private(tmp_path):
    a = Identity(tmp_path)
    assert Identity(tmp_path).fingerprint == a.fingerprint
    if os.name == "posix":  # Windows has no such mode bits; the file is in the user's own AppData
        assert (a.key_path.stat().st_mode & 0o777) == 0o600


def test_a_long_host_name_still_makes_a_certificate(tmp_path):
    assert len(Identity(tmp_path, "a-very-long-host-name-" * 4).fingerprint) == 64


def test_pairing_by_code_shows_the_same_code_on_both_screens(desk):
    phone = Phone(desk.server.port, desk.svc.identity.fingerprint)
    code = phone.pair_by_code(desk.svc)
    request = desk.asked[-1]
    assert (request.kind, request.name, request.code) == ("pair", "Pixel", code)
    assert phone.call("GET", f"/pair/status?device={phone.device}")[1] == {"state": "waiting"}
    request.accept()
    out = phone.call("GET", f"/pair/status?device={phone.device}")[1]
    assert out["state"] == "accepted" and out["token"]
    assert desk.state.devices[phone.device]["token"] != out["token"], "only its hash is kept"
    assert phone.call("GET", f"/pair/status?device={phone.device}")[0] == 404, "handed out once"


def test_a_declined_pairing_gives_no_token(desk):
    phone = Phone(desk.server.port, desk.svc.identity.fingerprint)
    phone.pair_by_code(desk.svc)
    desk.asked[-1].decline()
    assert phone.call("GET", f"/pair/status?device={phone.device}")[1] == {"state": "declined"}
    assert desk.state.devices == {}


def test_a_nonce_must_match_its_commitment(desk):
    phone = Phone(desk.server.port, desk.svc.identity.fingerprint)
    phone.call("POST", "/pair/start", {"device": phone.device, "name": "x",
                                       "commit": commitment("a")})
    status = phone.call("POST", "/pair/reveal", {"device": phone.device, "nonce": "b"})[0]
    assert status == 403 and desk.asked == []


def test_a_scanned_qr_code_pairs_without_a_code_once(desk):
    payload = qr_payload(["192.168.1.5", "10.0.0.2"], desk.server.port, desk.svc)
    assert payload.startswith(f"tradebot-sync://192.168.1.5:{desk.server.port}?fp=")
    assert payload.endswith("&a=10.0.0.2")
    secret = payload.split("&s=")[1].split("&")[0]
    phone = Phone(desk.server.port, desk.svc.identity.fingerprint)
    body = {"device": phone.device, "name": "Pixel", "secret": secret}
    assert phone.call("POST", "/pair/start", body)[0] == 200
    assert desk.asked == [], "scanning the screen is the consent"
    assert phone.call("GET", f"/pair/status?device={phone.device}")[1]["state"] == "accepted"
    assert phone.call("POST", "/pair/start", body)[0] == 403, "the secret is used up"


def test_without_a_token_nothing_syncs(desk):
    phone = Phone(desk.server.port, desk.svc.identity.fingerprint)
    assert phone.call("POST", "/sync/start", {"digests": {}})[0] == 401
    phone.token = "made-up"
    assert phone.call("POST", "/sync/start", {"digests": {}})[0] == 401


def test_a_sync_end_to_end(desk):
    phone = paired(desk)
    desk.journal.record("SAP.DE", "buy", 2, 180.5, time=T0, broker="scalable", order_id="X1")
    eth = fill_data({"time": T0, "symbol": "ETH/USDT", "side": "buy", "amount": 1, "price": 3000})
    mine = {fill_key(eth): eth}
    digests = {k: digest(v) for k, v in mine.items()}
    session = phone.call("POST", "/sync/start", {"digests": digests})[1]["session"]
    request = desk.asked[-1]
    assert (request.kind, request.preview) == ("sync", {"give": 1, "take": 1, "conflicts": 0})
    assert phone.call("GET", f"/sync/status?session={session}")[1] == {"state": "waiting"}
    assert phone.call("POST", "/sync/records", {"session": session, "keys": []})[0] == 409
    request.accept()
    theirs = phone.call("GET", f"/sync/status?session={session}")[1]["digests"]
    p = plan(digests, theirs, {})
    got = phone.call("POST", "/sync/records", {"session": session, "keys": p.take})[1]["records"]
    assert [r["data"]["symbol"] for r in got] == ["SAP.DE"]
    merged = {**digests, **theirs}
    give = [{"key": k, "data": mine[k]} for k in p.give]
    give.append({"key": "doc:traderepublic:holdings", "data": {"packed": pack("symbol\nAAPL\n")}})
    out = phone.call("POST", "/sync/apply", {"session": session, "records": give, "base": merged})
    assert out == (200, {"ok": True, "errors": []})
    assert {f["symbol"] for f in desk.journal.fills()} == {"SAP.DE", "ETH/USDT"}
    assert SyncState(desk.tmp / "sync.json").bases[phone.device] == merged, "kept for next time"
    assert desk.synced == [("Pixel", [])]
    assert (desk.tmp / "sync" / "traderepublic-holdings.csv").read_text() == "symbol\nAAPL\n"
    assert phone.call("POST", "/sync/apply", {"session": session, "records": [], "base": {}})[0] \
        == 404, "a session is applied once"


def test_a_rebuilt_export_is_counted_as_the_phone_will_sync_it(desk):
    """#407: the first sync takes it, the second does nothing, and against the user's own export
    it is no conflict: the phone takes that one."""
    phone = paired(desk)
    key, text = "doc:scalable:transactions", "date;type\n"
    start = {"digests": {key: digest({"text": text})}, "rebuilt": [key]}
    session = phone.call("POST", "/sync/start", start)[1]["session"]
    assert desk.asked[-1].preview == {"give": 0, "take": 1, "conflicts": 0}
    desk.asked[-1].accept()
    phone.call("POST", "/sync/apply", {"session": session, "base": start["digests"],
                                       "records": [{"key": key, "data": {"packed": pack(text)}}]})
    phone.call("POST", "/sync/start", start)
    assert desk.asked[-1].preview == {"give": 0, "take": 0, "conflicts": 0}, "a no-op"
    own = desk.tmp / "own.csv"
    own.write_text("date;type;isin\n")
    desk.brokers["scalable"]["transactions_csv"] = str(own)
    desk.state.bases.clear()
    phone.call("POST", "/sync/start", start)
    assert desk.asked[-1].preview == {"give": 1, "take": 0, "conflicts": 0}
    # the other way round: a phone's real export replaces a rebuilt one here, also one changed since
    own.write_text(f"{SCALABLE_HEADER};{REBUILT}\n")
    for base in ({}, {key: "real"}):
        desk.state.bases[phone.device] = base
        phone.call("POST", "/sync/start", {"digests": {key: "real"}, "rebuilt": []})
        assert desk.asked[-1].preview == {"give": 0, "take": 1, "conflicts": 0}


def test_bad_input_is_refused_not_crashed_on(desk):
    phone = paired(desk)
    session = phone.call("POST", "/sync/start", {"digests": {}})[1]["session"]
    desk.asked[-1].accept()
    bad = {"session": session, "base": {}, "records": [{"key": "fill:x", "data": {"a": 1}}]}
    assert phone.call("POST", "/sync/apply", bad)[0] == 400
    assert phone.call("POST", "/sync/start", {"digests": "no"})[0] == 400
    assert phone.call("GET", "/nothing")[0] == 404


def test_unpairing_revokes_the_token(desk):
    phone = paired(desk)
    assert phone.call("POST", "/unpair", {})[0] == 200
    assert phone.call("POST", "/sync/start", {"digests": {}})[0] == 401
    assert SyncState(desk.tmp / "sync.json").devices == {}


def test_discovery_answers_the_phones_broadcast(tmp_path):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    state = SyncState(tmp_path / "s.json")
    svc = SyncService(Identity(tmp_path), None, state, lambda r: None)
    server = SyncServer(svc, host="127.0.0.1", discovery_port=port)
    server.start()
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.settimeout(5)
            s.sendto(DISCOVERY_ASK, ("127.0.0.1", port))
            reply = json.loads(s.recvfrom(512)[0])
        assert reply["port"] == server.port
        assert reply["fingerprint"] == svc.identity.fingerprint
    finally:
        server.stop()


def test_a_record_the_desktop_cannot_write_keeps_its_old_base(desk):
    phone = paired(desk)
    desk.state.bases[phone.device] = {"doc:scalable:trades": "old"}
    session = phone.call("POST", "/sync/start", {"digests": {}})[1]["session"]
    desk.asked[-1].accept()
    broken = {"key": "doc:scalable:trades", "data": {"packed": "not packed"}}
    body = {"session": session, "records": [broken],
            "base": {"doc:scalable:trades": "new", "fill:a": "1"}}
    status, out = phone.call("POST", "/sync/apply", body)
    assert status == 200 and out["errors"][0].startswith("Scalable Capital trades file")
    assert desk.state.bases[phone.device] == {"doc:scalable:trades": "old", "fill:a": "1"}


def test_the_desktop_hears_of_a_pairing_by_code_once_it_is_saved(desk):
    phone = Phone(desk.server.port, desk.svc.identity.fingerprint)
    phone.pair_by_code(desk.svc)
    desk.asked[-1].accept()
    assert desk.paired == [], "accepted, but the phone hasn't fetched its token yet"
    phone.call("GET", f"/pair/status?device={phone.device}")
    assert desk.paired == [{phone.device}], "told after the device is in the state"


def test_the_desktop_hears_of_a_pairing_by_qr_code(desk):
    secret = qr_payload(["192.168.1.5"], desk.server.port, desk.svc).split("&s=")[1]
    phone = Phone(desk.server.port, desk.svc.identity.fingerprint)
    phone.call("POST", "/pair/start", {"device": phone.device, "name": "Pixel", "secret": secret})
    assert desk.paired == [{phone.device}]


def test_stopping_the_server_ends_discovery_cleanly(tmp_path):
    errors = []
    old = threading.excepthook
    threading.excepthook = errors.append
    try:
        for _ in range(20):  # the old loop read self._udp after stop() had cleared it
            svc = SyncService(Identity(tmp_path), None, SyncState(tmp_path / "s.json"),
                              lambda r: None)
            server = SyncServer(svc, host="127.0.0.1", discovery_port=0)
            server.start()
            thread = server._threads[-1]
            server.stop()
            thread.join(5)
            assert not thread.is_alive()
    finally:
        threading.excepthook = old
    assert errors == []
