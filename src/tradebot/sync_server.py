# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The desktop's side of Sync Devices (#336): it hosts, the phone connects. Runs only while the
Sync Devices settings are open.

* **Discovery**: the phone broadcasts ``tradebot-sync?`` on UDP :data:`DISCOVERY_PORT`; the
  desktop answers with its name, HTTPS port and certificate fingerprint. The answer is a hint for
  the device list, never trusted: the certificate is pinned by the QR code or the pairing code.
* **HTTPS** with the desktop's own self-signed certificate (:class:`Identity`, kept beside the
  config). The phone pins its SHA-256 fingerprint.
* **Pairing**: the phone sends a hash of its nonce (``/pair/start``), gets the desktop's nonce,
  then reveals its own (``/pair/reveal``); both screens show :func:`pairing_code` of the
  certificate and the two nonces, and the desktop user accepts. A device in the middle has its
  own certificate, so the codes differ; the commitment keeps it from searching for nonces that
  make them match. A scanned QR code carries the fingerprint and a one-time secret instead, so
  pairing by QR needs no code. The phone then gets a token; the desktop keeps only its hash.
* **Sync**: the phone sends its digests (``/sync/start``); the desktop user accepts with the
  preview; the phone fetches what it takes (``/sync/records``), resolves conflicts, applies, and
  sends what it gives (``/sync/apply``), after which both keep the merged digests as the base.

The user's answers come from the GUI through :class:`Request` objects: the server calls
``on_request`` with one and the phone polls until it is accepted or declined.
"""

from __future__ import annotations

import datetime as dt
import hashlib
import json
import logging
import os
import secrets
import socket
import ssl
import threading
from collections.abc import Callable
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from tradebot.sync import DesktopSide, Record, SyncState, plan, yield_rebuilt
from tradebot.sync_settings import with_defaults

log = logging.getLogger(__name__)

DISCOVERY_PORT = 47811
DISCOVERY_ASK = b"tradebot-sync?"
MAX_BODY = 64 * 1024 * 1024  #: a sync with every export packed stays far below this
REQUEST_TTL_S = 300  #: an unanswered request is dropped after this


def fingerprint(der: bytes) -> str:
    """SHA-256 of a DER certificate, lowercase hex: what the phone pins."""
    return hashlib.sha256(der).hexdigest()


def pairing_code(cert_fingerprint: str, phone_nonce: str, desktop_nonce: str) -> str:
    """The six digits both screens show when pairing without a QR code."""
    h = hashlib.sha256(f"tradebot-pair\n{cert_fingerprint}\n{phone_nonce}\n{desktop_nonce}"
                       .encode())
    return f"{int.from_bytes(h.digest()[:8], 'big') % 1_000_000:06d}"


def commitment(nonce: str) -> str:
    return hashlib.sha256(f"tradebot-commit\n{nonce}".encode()).hexdigest()


def token_hash(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


class Identity:
    """The desktop's TLS key and self-signed certificate (EC P-256), created once in ``folder``
    (the key readable by the user only)."""

    def __init__(self, folder: Path, name: str | None = None):
        self.cert_path = Path(folder) / "sync-cert.pem"
        self.key_path = Path(folder) / "sync-key.pem"
        if not (self.cert_path.is_file() and self.key_path.is_file()):
            self._create(name or socket.gethostname())
        from cryptography import x509
        cert = x509.load_pem_x509_certificate(self.cert_path.read_bytes())
        from cryptography.hazmat.primitives.serialization import Encoding
        self.fingerprint = fingerprint(cert.public_bytes(Encoding.DER))

    def _create(self, name: str) -> None:
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.x509.oid import NameOID
        key = ec.generate_private_key(ec.SECP256R1())
        # a common name holds at most 64 characters; host names can be longer (a Mac's often is)
        common = f"tradebot sync {name}"[:64]
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, common)])
        now = dt.datetime.now(dt.UTC)
        cert = (x509.CertificateBuilder().subject_name(subject).issuer_name(subject)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now - dt.timedelta(days=1))
                .not_valid_after(now + dt.timedelta(days=365 * 30))
                .sign(key, hashes.SHA256()))
        self.cert_path.parent.mkdir(parents=True, exist_ok=True)
        pem = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                serialization.NoEncryption())
        fd = os.open(self.key_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "wb") as fh:
            fh.write(pem)
        self.cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))

    def context(self) -> ssl.SSLContext:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(self.cert_path, self.key_path)
        return ctx


@dataclass
class Request:
    """Something the desktop user answers: ``kind`` "pair" (``code`` to compare; empty for a
    scanned QR code) or "sync" (``preview``: counts of what each side gets). The GUI calls
    :meth:`accept` or :meth:`decline`."""

    kind: str
    device: str
    name: str
    code: str = ""
    preview: dict = field(default_factory=dict)
    state: str = "waiting"  #: waiting, accepted, declined
    created: float = field(default_factory=lambda: dt.datetime.now(dt.UTC).timestamp())
    answered: threading.Event = field(default_factory=threading.Event)

    def accept(self) -> None:
        self.state = "accepted"
        self.answered.set()

    def decline(self) -> None:
        self.state = "declined"
        self.answered.set()

    @property
    def expired(self) -> bool:
        return dt.datetime.now(dt.UTC).timestamp() - self.created > REQUEST_TTL_S


@dataclass
class _Pairing:
    name: str
    commit: str
    nonce: str
    request: Request | None = None
    token: str = ""


@dataclass
class _Session:
    device: str
    request: Request
    theirs: dict[str, str]
    mine: dict[str, Record] = field(default_factory=dict)


class ApiError(Exception):
    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status


class SyncService:
    """What the HTTPS handler calls; owns the pairing and sync sessions. ``on_request`` is called
    (from a server thread) with each :class:`Request` the user has to answer; ``on_synced`` after a
    sync was applied, with the device name and the errors; ``on_paired`` (an attribute) once a
    phone is saved as paired (by code, after the phone fetches its token; by QR code, at once)."""

    def __init__(self, identity: Identity, side: DesktopSide, state: SyncState,
                 on_request: Callable[[Request], None],
                 on_synced: Callable[[str, list[str]], None] | None = None):
        self.identity = identity
        self.side = side
        self.state = state
        self.on_request = on_request
        self.on_synced = on_synced or (lambda name, errors: None)
        self.on_paired: Callable[[], None] = lambda: None  #: set by whoever shows the list
        self.qr_secret = secrets.token_urlsafe(16)  #: one-time, in the QR code; new per window
        self._pairings: dict[str, _Pairing] = {}
        self._sessions: dict[str, _Session] = {}
        self._lock = threading.Lock()

    # ---- pairing ----

    def pair_start(self, body: dict) -> dict:
        device, name = _text(body, "device"), _text(body, "name")[:60]
        nonce = secrets.token_hex(16)
        if body.get("secret"):
            if not secrets.compare_digest(str(body["secret"]), self.qr_secret):
                raise ApiError(403, "the QR code is no longer valid")
            self.qr_secret = secrets.token_urlsafe(16)  # used up
            pairing = _Pairing(name, "", nonce, token=self._paired(device, name))
        else:
            pairing = _Pairing(name, _text(body, "commit"), nonce)
        with self._lock:
            self._pairings[device] = pairing
        return {"nonce": nonce, "name": socket.gethostname()}

    def pair_reveal(self, body: dict) -> dict:
        device, nonce = _text(body, "device"), _text(body, "nonce")
        with self._lock:
            pairing = self._pairings.get(device)
        if pairing is None or pairing.request is not None or not pairing.commit:
            raise ApiError(409, "no pairing to continue; start again")
        if not secrets.compare_digest(commitment(nonce), pairing.commit):
            raise ApiError(403, "the nonce doesn't match its commitment")
        code = pairing_code(self.identity.fingerprint, nonce, pairing.nonce)
        pairing.request = Request("pair", device, pairing.name, code=code)
        self.on_request(pairing.request)
        return {"ok": True}

    def pair_status(self, device: str) -> dict:
        with self._lock:
            pairing = self._pairings.get(device)
        if pairing is None:
            raise ApiError(404, "no pairing for this device")
        if pairing.token:
            with self._lock:
                self._pairings.pop(device, None)
            return {"state": "accepted", "token": pairing.token}
        r = pairing.request
        if r is None or r.state == "waiting":
            return {"state": "declined" if r and r.expired else "waiting"}
        with self._lock:
            self._pairings.pop(device, None)
        if r.state == "accepted":
            return {"state": "accepted", "token": self._paired(device, pairing.name)}
        return {"state": "declined"}

    def _paired(self, device: str, name: str) -> str:
        token = secrets.token_urlsafe(32)
        now = int(dt.datetime.now(dt.UTC).timestamp() * 1000)
        self.state.devices[device] = {"name": name, "token": token_hash(token), "paired": now}
        self.state.bases.pop(device, None)
        self.state.save()
        self.on_paired()
        return token

    def device_of(self, token: str) -> str:
        """The paired device a bearer token belongs to; ApiError 401 for none."""
        want = token_hash(token)
        for device, info in self.state.devices.items():
            if secrets.compare_digest(info.get("token", ""), want):
                return device
        raise ApiError(401, "this phone isn't paired with this desktop (any more)")

    def unpair(self, device: str) -> dict:
        self.state.forget(device)
        return {"ok": True}

    # ---- sync ----

    def sync_start(self, device: str, body: dict) -> dict:
        theirs = body.get("digests")
        if not isinstance(theirs, dict):
            raise ApiError(400, "digests missing")
        base = with_defaults(self.state.bases.get(device, {}))  # settings at their defaults (#345)
        mine = self.side.records(base)
        digests = {k: r.digest for k, r in mine.items()}
        # counted as the phone will sync: a rebuilt export yields to a real one on either side
        rebuilt = body.get("rebuilt")  # absent from a phone before #407
        phones = rebuilt if isinstance(rebuilt, list) else []
        own = [k for k, r in mine.items() if r.rebuilt and k not in phones]
        p = plan(yield_rebuilt(digests, own, theirs), yield_rebuilt(theirs, phones, digests), base)
        name = self.state.devices[device].get("name", "")
        preview = {"give": len(p.give), "take": len(p.take), "conflicts": len(p.conflicts)}
        request = Request("sync", device, name, preview=preview)
        session = secrets.token_hex(16)
        with self._lock:
            self._sessions[session] = _Session(device, request, theirs, mine)
        self.on_request(request)
        return {"session": session}

    def _session(self, device: str, session: str) -> _Session:
        with self._lock:
            s = self._sessions.get(session)
        if s is None or s.device != device:
            raise ApiError(404, "no such sync; start again")
        return s

    def sync_status(self, device: str, session: str) -> dict:
        s = self._session(device, session)
        if s.request.state == "waiting":
            return {"state": "declined" if s.request.expired else "waiting"}
        if s.request.state == "declined":
            with self._lock:
                self._sessions.pop(session, None)
            return {"state": "declined"}
        return {"state": "accepted", "digests": {k: r.digest for k, r in s.mine.items()}}

    def sync_records(self, device: str, body: dict) -> dict:
        s = self._accepted(device, body)
        keys = body.get("keys") or []
        return {"records": [_record_json(s.mine[k]) for k in keys if k in s.mine]}

    def sync_apply(self, device: str, body: dict) -> dict:
        s = self._accepted(device, body)
        records = [_record_of(r) for r in body.get("records") or []]
        base = body.get("base")
        if not isinstance(base, dict):
            raise ApiError(400, "base missing")
        errors = self.side.apply(records)
        old = self.state.bases.get(device, {})
        new = {str(k): str(v) for k, v in base.items()}
        for key in errors:  # not written here: as it was, so the next sync offers it again
            if key in old:
                new[key] = old[key]
            else:
                new.pop(key, None)
        self.state.bases[device] = new
        now = int(dt.datetime.now(dt.UTC).timestamp() * 1000)
        self.state.devices[device]["synced"] = now
        self.state.save()
        with self._lock:
            self._sessions.pop(_text(body, "session"), None)
        self.on_synced(s.request.name, list(errors.values()))
        return {"ok": True, "errors": list(errors.values())}

    def _accepted(self, device: str, body: dict) -> _Session:
        s = self._session(device, _text(body, "session"))
        if s.request.state != "accepted":
            raise ApiError(409, "the sync wasn't accepted on the desktop")
        return s


def _text(body: dict, key: str) -> str:
    v = body.get(key)
    if not isinstance(v, str) or not v:
        raise ApiError(400, f"{key} missing")
    return v


def _record_json(r: Record) -> dict:
    return {"key": r.key, "data": r.data}


def _record_of(o) -> Record:
    if not isinstance(o, dict) or not isinstance(o.get("key"), str):
        raise ApiError(400, "a record without a key")
    data = o.get("data")
    if data is not None and not (isinstance(data, dict)
                                 and all(isinstance(v, str) for v in data.values())):
        raise ApiError(400, f"{o['key']}: fields must be text")
    return Record(o["key"], data)


class _Handler(BaseHTTPRequestHandler):
    service: SyncService  # set per server
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # the server's own access log, quieter
        log.debug("sync %s: " + fmt, self.client_address[0], *args)

    def do_GET(self):  # http.server's naming
        self._answer(self._route_get)

    def do_POST(self):
        self._answer(self._route_post)

    def _route_get(self) -> dict:
        path, _, query = self.path.partition("?")
        args = dict(p.split("=", 1) for p in query.split("&") if "=" in p)
        if path == "/pair/status":
            return self.service.pair_status(args.get("device", ""))
        if path == "/sync/status":
            return self.service.sync_status(self._device(), args.get("session", ""))
        if path == "/hello":
            return {"service": "tradebot-sync", "version": 1}
        raise ApiError(404, "no such path")

    def _route_post(self) -> dict:
        body = self._body()
        svc = self.service
        routes = {"/pair/start": lambda: svc.pair_start(body),
                  "/pair/reveal": lambda: svc.pair_reveal(body),
                  "/unpair": lambda: svc.unpair(self._device()),
                  "/sync/start": lambda: svc.sync_start(self._device(), body),
                  "/sync/records": lambda: svc.sync_records(self._device(), body),
                  "/sync/apply": lambda: svc.sync_apply(self._device(), body)}
        if self.path not in routes:
            raise ApiError(404, "no such path")
        return routes[self.path]()

    def _device(self) -> str:
        auth = self.headers.get("Authorization", "")
        if not auth.startswith("Bearer "):
            raise ApiError(401, "not paired")
        return self.service.device_of(auth[7:])

    def _body(self) -> dict:
        n = int(self.headers.get("Content-Length") or 0)
        if n > MAX_BODY:
            raise ApiError(413, "too large")
        try:
            body = json.loads(self.rfile.read(n) or b"{}")
        except ValueError:
            raise ApiError(400, "not JSON") from None
        if not isinstance(body, dict):
            raise ApiError(400, "not a JSON object")
        return body

    def _answer(self, route) -> None:
        try:
            status, out = 200, route()
        except ApiError as e:
            status, out = e.status, {"error": str(e)}
        except Exception as e:  # a bug here must not kill the server thread silently
            log.exception("sync request %s failed", self.path)
            status, out = 500, {"error": f"the desktop failed: {e}"}
        data = json.dumps(out).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


class SyncServer:
    """The HTTPS server and the discovery responder, running while :meth:`start`\\ ed. ``port``
    0 takes any free port (:attr:`port` says which)."""

    def __init__(self, service: SyncService, port: int = 0, host: str = "0.0.0.0",
                 discovery_port: int | None = DISCOVERY_PORT):
        handler = type("Handler", (_Handler,), {"service": service})
        self.service = service
        self.http = ThreadingHTTPServer((host, port), handler)
        self.http.daemon_threads = True
        self.http.socket = service.identity.context().wrap_socket(self.http.socket,
                                                                   server_side=True)
        self.port = self.http.server_address[1]
        self.discovery_port = discovery_port
        self._udp: socket.socket | None = None
        self._threads: list[threading.Thread] = []

    def start(self) -> None:
        t = threading.Thread(target=self.http.serve_forever, name="sync-https", daemon=True)
        t.start()
        self._threads.append(t)
        if self.discovery_port is not None:
            self._udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            self._udp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                self._udp.bind(("", self.discovery_port))
            except OSError as e:  # another app holds the port: found by QR code only
                log.warning("sync discovery unavailable on UDP %s: %s", self.discovery_port, e)
                self._udp.close()
                self._udp = None
                return
            self._udp.settimeout(0.5)  # closing it doesn't wake recvfrom on Linux: look again
            u = threading.Thread(target=self._answer_discovery, args=(self._udp,),
                                 name="sync-discovery", daemon=True)
            u.start()
            self._threads.append(u)

    def _answer_discovery(self, udp: socket.socket) -> None:
        reply = json.dumps({"service": "tradebot-sync", "name": socket.gethostname(),
                            "port": self.port, "fingerprint": self.service.identity.fingerprint})
        while self._udp is udp:  # stop() clears it
            try:
                data, addr = udp.recvfrom(512)
            except TimeoutError:
                continue
            except OSError:
                return  # closed by stop()
            if data.strip() == DISCOVERY_ASK:
                try:
                    udp.sendto(reply.encode(), addr)
                except OSError as e:
                    log.debug("sync discovery reply to %s failed: %s", addr, e)

    def stop(self) -> None:
        if self._udp is not None:
            udp, self._udp = self._udp, None
            udp.close()
            for t in self._threads:
                if t.name == "sync-discovery":
                    t.join(2)
        self.http.shutdown()
        self.http.server_close()


def local_addresses() -> list[str]:
    """This computer's LAN addresses (for the QR code): the one the default route uses first."""
    out = []
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("192.0.2.1", 9))  # TEST-NET: nothing is sent, it only picks the interface
        out.append(s.getsockname()[0])
    except OSError:
        pass
    finally:
        s.close()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            if info[4][0] not in out and not info[4][0].startswith("127."):
                out.append(info[4][0])
    except OSError:
        pass
    return out


def qr_payload(addresses: list[str], port: int, service: SyncService) -> str:
    """What the QR code says: ``tradebot-sync://<address>:<port>?fp=<fingerprint>&s=<secret>``
    (the other addresses as ``&a=``)."""
    first, *rest = addresses or ["127.0.0.1"]
    extra = "".join(f"&a={a}" for a in rest)
    return (f"tradebot-sync://{first}:{port}?fp={service.identity.fingerprint}"
            f"&s={service.qr_secret}{extra}")
