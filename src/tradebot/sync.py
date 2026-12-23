# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Syncing the portfolio between the desktop and the phone (#336): what is exchanged and how it
merges.

Two kinds of records cross, each under a key both apps compute the same way (the phone's port is
``android/.../sync/SyncRecords.kt``; ``tests/data/sync/golden.json`` checks that they agree):

* **Journal fills**, ``fill:<id>``, row by row. The id comes from what identifies a fill: the
  broker and order id, else its time, symbol, side, amount and price (the duplicate check of the
  phone's journal import). Note, tags and status may change and are compared; a deleted fill
  leaves a tombstone, so the deletion travels too.
* **Broker documents**, ``doc:<broker>:<kind>``, whole files: Scalable's transaction export, a
  holdings file, a trades file, sent packed (:func:`pack`). An export is the full history and
  an import replaces the last one, so the file is the record; the receiving app imports it as
  if the user had (holdings, cost, dividends are rebuilt, not copied). A sync never deletes a
  document: one side not having it only means the other side gives it.

The merge is three-way per record against what the two devices agreed on at their last sync
(``base``): changed on one side only takes that side's version, the same on both is left alone,
changed differently on both is a conflict the user settles. Nothing here touches the network.
"""

from __future__ import annotations

import base64
import hashlib
import json
import logging
import os
import zlib
from dataclasses import dataclass, field
from datetime import UTC, datetime, time
from pathlib import Path

log = logging.getLogger(__name__)

DELETED = "deleted"  #: the digest of a tombstone
#: broker -> its document kinds, each the ``<kind>_csv`` setting of that broker on the desktop
DOCUMENTS = {"scalable": ("transactions", "holdings", "trades"),
             "traderepublic": ("holdings", "trades")}
BROKER_TITLES = {"scalable": "Scalable Capital", "traderepublic": "Trade Republic"}
FILL_FIELDS = ("time", "mode", "broker", "bot", "symbol", "side", "amount", "price", "fee",
               "order_id", "status", "note", "tags")


def number(x) -> str:
    """A number as both apps write it into a record: Python's ``repr`` of the float (Kotlin's
    ``pyFloat``)."""
    return repr(float(x))


def millis(t) -> int:
    """Epoch milliseconds of a journal time (ISO text, naive meaning UTC), a datetime, or a
    record's time (milliseconds, as a number or digits)."""
    if isinstance(t, (int, float)) or (isinstance(t, str) and t.isdigit()):
        return int(t)
    d = t if isinstance(t, datetime) else datetime.fromisoformat(str(t))
    d = d if d.tzinfo else d.replace(tzinfo=UTC)
    return round(d.timestamp() * 1000)


def _now() -> int:
    return millis(datetime.now(UTC))


def _hash(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def digest(data: dict[str, str]) -> str:
    """A record's version: SHA-256 of its fields sorted by name, one ``name=value`` line each
    (backslashes and line breaks escaped, so no value can fake a line)."""
    esc = {k: v.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")
           for k, v in data.items()}
    return _hash("\n".join(f"{k}={esc[k]}" for k in sorted(esc)))


def fill_data(f: dict) -> dict[str, str]:
    """A journal row (desktop columns) as a record's fields: every value text, the time in epoch
    milliseconds."""
    out = {k: str(f.get(k) or "") for k in FILL_FIELDS}
    out["time"] = str(millis(f["time"]))
    for k in ("amount", "price", "fee"):
        out[k] = number(f.get(k) or 0.0)
    return out


def fill_key(data: dict[str, str]) -> str:
    """``fill:`` and 20 hex digits of what identifies the fill: broker and order id, else time,
    symbol, side, amount and price. The same fill imported on both devices is one record."""
    if data["order_id"]:
        basis = f"order\n{data['broker']}\n{data['order_id']}"
    else:
        basis = "\n".join(("fill", data["time"], data["symbol"], data["side"], data["amount"],
                           data["price"]))
    return "fill:" + _hash(basis)[:20]


def pack(text: str) -> str:
    """A document as it is sent and as the phone keeps it: zlib at level 9, base64 (an export
    shrinks five- to tenfold). Its digest is the plain text's, so it doesn't matter which zlib
    packed it."""
    return base64.b64encode(zlib.compress(text.encode("utf-8"), 9)).decode("ascii")


def unpack(packed: str) -> str:
    """The text of :func:`pack`; raises ``ValueError`` on anything that isn't one."""
    try:
        return zlib.decompress(base64.b64decode(packed, validate=True)).decode("utf-8")
    except (zlib.error, UnicodeDecodeError, ValueError) as e:
        raise ValueError(f"not a packed document: {e}") from e


def doc_key(broker: str, kind: str) -> str:
    return f"doc:{broker}:{kind}"


def doc_digest(text: str) -> str:
    """A document's version: the digest of its plain text."""
    return digest({"text": text})


@dataclass(frozen=True)
class Record:
    """A record; ``data`` None is a tombstone. A document's data is ``{"packed": …}`` and its
    digest the plain text's, taken from ``known`` when the side already has it; ``rebuilt`` when
    it is an export a phone rebuilt (:func:`is_rebuilt`)."""

    key: str
    data: dict[str, str] | None
    known: str | None = None
    rebuilt: bool = False

    @property
    def digest(self) -> str:
        if self.data is None:
            return DELETED
        if self.known is not None:
            return self.known
        if self.key.startswith("doc:"):
            return doc_digest(unpack(self.data["packed"]))
        return digest(self.data)


@dataclass
class Plan:
    """What a sync would do: the keys this side gives, takes, and the conflicts (changed
    differently on both sides since the last sync)."""

    give: list[str] = field(default_factory=list)
    take: list[str] = field(default_factory=list)
    conflicts: list[str] = field(default_factory=list)

    def __bool__(self) -> bool:
        return bool(self.give or self.take or self.conflicts)


def plan(mine: dict[str, str], theirs: dict[str, str], base: dict[str, str]) -> Plan:
    """The three-way merge of two sides' ``key -> digest`` against the digests they agreed on at
    the last sync.

    A key on one side only goes to the other (a tombstone the other never knew of has nothing to
    delete). On both: unchanged here since the last sync takes theirs, unchanged there gives
    mine, changed to different versions on both is a conflict."""
    out = Plan()
    for key in sorted(set(mine) | set(theirs)):
        m, t, b = mine.get(key), theirs.get(key), base.get(key)
        if m == t:
            continue
        if m is None:
            if t != DELETED:
                out.take.append(key)
        elif t is None:
            if m != DELETED:
                out.give.append(key)
        elif m == b:
            out.take.append(key)
        elif t == b:
            out.give.append(key)
        else:
            out.conflicts.append(key)
    return out


def yield_rebuilt(digests: dict[str, str], rebuilt, others: dict[str, str]) -> dict[str, str]:
    """One side's ``digests`` without its ``rebuilt`` documents (#407) that the other side has
    another file of: it takes that one (the phone's ``yieldRebuilt``), so a rebuilt file never
    replaces an export nor counts as a conflict with one."""
    return {k: d for k, d in digests.items()
            if k not in rebuilt or others.get(k) is None or others[k] == d}


#: the columns of Scalable's transaction export, as a rebuilt one writes them
SCALABLE_HEADER = ("date;time;status;reference;description;assetType;type;isin;shares;price;"
                   "amount;fee;tax;currency")
#: the extra last column that marks an export as rebuilt (:func:`rebuilt_export`); every parser
#: reads the columns by name and passes over it
REBUILT = "rebuilt"


def is_rebuilt(text: str) -> bool:
    """Whether ``text`` is an export a phone rebuilt, not one from Scalable."""
    return text.split("\n", 1)[0].rstrip("\r") == f"{SCALABLE_HEADER};{REBUILT}"


def _cell(value, delimiter: str = ";") -> str:
    """A CSV cell: a number as :func:`number` writes it, None empty, text quoted when it must be."""
    if value is None:
        return ""
    if isinstance(value, float):
        return number(value)
    text = str(value)
    if any(c in text for c in (delimiter, '"', "\n", "\r")):
        return '"' + text.replace('"', '""') + '"'
    return text


def _pop(pool: list, key, want):
    """Takes the first item of ``pool`` whose ``key`` is ``want``; None without one."""
    for i, x in enumerate(pool):
        if key(x) == want:
            return pool.pop(i)
    return None


def _is_transfer(flow, trade) -> bool:
    """A valued custody transfer as the ledger books it: a deposit and a buy (a withdrawal and a
    sale) at one time, the flow nameless, the trade without a fee and of the flow's value."""
    return (flow.kind in ("deposit", "withdrawal") and not flow.name and trade is not None
            and trade.kind == ("buy" if flow.kind == "deposit" else "sell")
            and trade.time == flow.time and bool(trade.isin) and not trade.fee
            and trade.cash == -flow.cash)


class _Rebuild:
    """The rows of :func:`rebuilt_export`: what an event doesn't say comes from the distributions
    and realisations, each used once, and the share changes left unexplained."""

    def __init__(self, distributions, realisations, changes, currency: str):
        self.dists, self.sales, self.left = list(distributions), list(realisations), list(changes)
        self.currency = currency

    def _explained(self, ev) -> None:
        _pop(self.left, lambda c: (c.day, c.isin, c.name, c.shares),
             (ev.time.date(), ev.isin, ev.name, ev.shares))

    def _moved(self, ev) -> float:
        """The shares of the transfer or corporate action behind ``ev``: the event's, or more when
        the opposite transfer cancelled a part of it (the share change has them all)."""
        what = (ev.time.date(), ev.isin, ev.name)
        same = [c for c in self.left if (c.day, c.isin, c.name) == what
                and c.shares * ev.shares > 0 and abs(c.shares) >= abs(ev.shares)]
        if not same:
            return ev.shares
        change = min(same, key=lambda c: abs(c.shares))
        self.left.remove(change)
        return change.shares

    def transfer(self, flow, trade) -> tuple:
        shares = self._moved(trade)
        return (trade.name, "Security", "Transfer", trade.isin, shares, trade.price,
                flow.cash * shares / trade.shares, None, None, self.currency)

    def _sale(self, ev, shares: float):
        """The realisation of a sale: of that day's of the security, one of as many shares before
        one of fewer (more sold than held), then the nearest to the sale's price (an order filled
        in parts books several at one time)."""
        same = [s for s in self.sales if (s.day, s.isin, s.name) ==
                (ev.time.date(), ev.isin, ev.name) and s.shares <= shares * (1 + 1e-9)]
        if not same:
            return None
        worth = (ev.price or 0.0) * shares - ev.fee
        sale = min(same, key=lambda s: (s.shares < shares * (1 - 1e-9),
                                        abs(s.proceeds * shares / s.shares - worth)))
        self.sales.remove(sale)
        return sale

    def _income(self, ev) -> tuple:
        d = _pop(self.dists, lambda d: (d.day, d.isin, d.name, d.paid),
                 (ev.time.date(), ev.isin, ev.name, ev.cash))
        if d is None and not ev.isin:  # below zero: more tax than interest
            return (ev.name, "Cash", "Interest", "", None, None, max(ev.cash, 0.0), None,
                    -ev.cash if ev.cash < 0 else None, self.currency)
        return (ev.name, "Cash", "Distribution", ev.isin, None, None, ev.cash,
                d.fee if d else None, d.tax if d else None, d.currency if d else self.currency)

    def _trade(self, ev) -> tuple:
        self._explained(ev)
        shares = abs(ev.shares)
        if ev.kind == "buy":
            paid, tax = -ev.cash - ev.fee, 0.0
            amount = -paid
        else:
            s = self._sale(ev, shares)
            paid = s.proceeds * shares / s.shares + ev.fee if s else ev.cash + ev.fee
            tax = paid - ev.fee - ev.cash
            amount = paid
        return (ev.name, "Security", ev.kind.title(), ev.isin, shares, ev.price, amount, ev.fee,
                tax, self.currency)

    def row(self, ev) -> tuple | None:
        if ev.kind in ("deposit", "withdrawal"):
            return (ev.name, "Cash", ev.kind.title(), "", None, None, ev.cash, None, None,
                    self.currency)
        if ev.kind == "income":
            return self._income(ev)
        if ev.kind == "cost":
            return (ev.name, "Cash", "Taxes", ev.isin, None, None, ev.cash, None, None,
                    self.currency)
        if ev.kind in ("buy", "sell"):
            return self._trade(ev)
        if ev.kind == "move":
            shares = self._moved(ev)
            kind = "Corporate action" if shares == ev.shares else "Transfer"  # only those cancel
            return (ev.name, "Security", kind, ev.isin, shares, ev.price, None, None, None,
                    self.currency)
        return None

    def unexplained(self, late: bool) -> list[tuple[datetime, tuple]]:
        """Transfers cancelled by their counterpart: only their day is known. At its start, or
        when ``late`` the outgoing ones at its end, after the day's trades."""
        return [(datetime.combine(c.day, time(23, 59, 59) if late and c.shares < 0 else time.min),
                 (c.name, "Security", "Transfer", c.isin, c.shares, None, None, None, None,
                  self.currency)) for c in self.left]


def _rebuild(events, distributions, realisations, changes, currency: str, late: bool) -> str:
    build = _Rebuild(distributions, realisations, changes, currency)
    rows: list[tuple[datetime, tuple]] = []
    i = 0
    while i < len(events):
        ev, nxt = events[i], events[i + 1] if i + 1 < len(events) else None
        if _is_transfer(ev, nxt):
            rows.append((ev.time, build.transfer(ev, nxt)))
            i += 2
            continue
        if (row := build.row(ev)) is not None:
            rows.append((ev.time, row))
        i += 1
    lines = [f"{SCALABLE_HEADER};{REBUILT}"]
    for when, (name, asset, kind, isin, *numbers, cur) in sorted(build.unexplained(late) + rows,
                                                                 key=lambda r: r[0]):
        cells = [when.strftime("%Y-%m-%d"), when.strftime("%H:%M:%S"), "Executed", "", name,
                 asset, kind, isin, *(None if v is None else float(v) for v in numbers), cur, "1"]
        lines.append(";".join(_cell(c) for c in cells))
    return "\n".join(lines) + "\n"


def _near(a, b) -> bool:
    if isinstance(a, float) and isinstance(b, float):
        return abs(a - b) <= 1e-9 * max(1.0, abs(a), abs(b))
    return a == b


def _same(a, b) -> bool:
    """Two lists of records the same, numbers to nine significant digits."""
    a, b = ([tuple(vars(x).values()) for x in items] for items in (a, b))
    return len(a) == len(b) and all(_near(p, q) for x, y in zip(a, b, strict=True)
                                    for p, q in zip(x, y, strict=True))


def reads_back(text: str, events, distributions, realisations, changes) -> bool:
    """Whether the parser turns ``text`` into the same ledger, distributions, realisations and
    share changes, and into holdings of as many shares as the changes add up to. The order of one
    day's distributions and changes is the file's and says nothing; a sale's cost may be half a
    cent off (a corporate action's comes from its price, not its booked amount).

    What an import didn't keep can't be compared: the average cost of what is still held (a buy's
    own tax counts as cost here), and whether shares that moved without a value were a corporate
    action or a custody transfer. The rebuilt row says corporate action, so
    :func:`tradebot.ledger.isin_relations` may link two ISINs whose transfers without a value
    crossed on one day. Hence :data:`REBUILT`: a phone keeps its own holdings against such a
    file."""
    from tradebot import dividends as dv
    from tradebot.brokers.scalable_csv import parse_scalable
    from tradebot.ledger import Ledger, ledger_events

    def by_day(items, *fields):
        fields = ("day", "isin", "name", *fields)
        return sorted(items, key=lambda x: [getattr(x, f) for f in fields])

    rows = parse_scalable(text)
    book = Ledger(rows)
    sales = book.realisations
    held = {h.isin: h.quantity for h in book.holdings}
    net: dict[str, float] = {}
    for c in changes:
        net[c.isin] = net.get(c.isin, 0.0) + c.shares  # below zero: sold more than bought
    return (_same(ledger_events(rows), events)
            and _same(by_day(dv.distributions(rows), "paid", "tax", "fee"),
                      by_day(distributions, "paid", "tax", "fee"))
            and len(sales) == len(realisations)
            and all((a.day, a.isin, a.name) == (b.day, b.isin, b.name)
                    and _near(a.shares, b.shares) and _near(a.proceeds, b.proceeds)
                    and abs(a.cost - b.cost) <= 0.005
                    for a, b in zip(sales, realisations, strict=True))
            and _same(by_day(dv.share_changes(rows), "shares"), by_day(changes, "shares"))
            and all(_near(held.get(i, 0.0), max(net.get(i, 0.0), 0.0))
                    for i in held.keys() | net.keys()))


def rebuilt_export(events, distributions, realisations, changes, currency: str = "EUR"
                   ) -> str | None:
    """Scalable's transaction export rebuilt from what an import kept (#407): the ledger events,
    distributions, realisations and share changes of a phone that imported the export before it
    kept the file; None when it wouldn't read back the same (:func:`reads_back`). The phone's port
    (``RebuiltDocuments.kt``) writes the same bytes.

    One row per event, oldest first: a buy's tax is taken as nil, a sale's from its realisation,
    a distribution's tax, fee and currency from the distribution; a deposit right before a buy (a
    withdrawal right before a sale) of the same value is one valued custody transfer, a move a
    corporate action. A transfer partly cancelled by its counterpart has the share change's shares.
    The share changes no event explains are transfers cancelled by their counterpart, booked at the
    start of their day; when that doesn't read back, the outgoing ones at its end."""
    for late in (False, True):
        text = _rebuild(events, distributions, realisations, changes, currency, late)
        if reads_back(text, events, distributions, realisations, changes):
            return text
    return None


def rebuilt_trades(changes) -> str:
    """A trades file rebuilt from the share changes an import kept (#407): ``date,symbol,quantity``,
    oldest first, as :func:`tradebot.brokers.stocks.read_trades` and the phone read it."""
    return "".join(["date,symbol,quantity\n"] + [
        f"{c.day.isoformat()},{_cell(c.isin, ',')},{number(c.shares)}\n" for c in changes])


def describe(record: Record) -> str:
    """One line for the preview: ``buy 2 SAP.DE · 2026-03-02``, ``Scalable Capital trades file``,
    ``Watchlist “Main”``."""
    if record.key.startswith("set:"):
        from tradebot.sync_settings import describe_setting
        return describe_setting(record.key, record.data)
    if record.key.startswith("doc:"):
        _, broker, kind = record.key.split(":", 2)
        return f"{BROKER_TITLES.get(broker, broker)} {kind} file"
    if record.data is None:
        return "a deleted trade"
    d = record.data
    day = datetime.fromtimestamp(int(d["time"]) / 1000, UTC).date().isoformat()
    return f"{d['side']} {float(d['amount']):g} {d['symbol']} · {day}"


class SyncState:
    """What sync remembers on this device, in ``sync.json`` beside the config: the tombstones of
    deleted fills, the paired ``devices`` (id -> name, the hash of its token, when it was paired
    and last synced) and, per device, the digests both had after the last sync (the base)."""

    def __init__(self, path: Path | str | None = None):
        if path is None:
            from tradebot.config import os_config_dir
            path = os_config_dir() / "sync.json"
        self.path = Path(path)
        raw = {}
        if self.path.is_file():
            try:
                raw = json.loads(self.path.read_text(encoding="utf-8"))
            except (OSError, ValueError) as e:
                log.warning("sync state %s unreadable, starting over: %s", self.path, e)
        self.tombstones: dict[str, int] = dict(raw.get("tombstones", {}))
        bases = raw.get("bases", {})
        self.bases: dict[str, dict[str, str]] = {k: dict(v) for k, v in bases.items()}
        self.devices: dict[str, dict] = {k: dict(v) for k, v in raw.get("devices", {}).items()}
        #: setting key -> the JSON it was received as (#345, :mod:`tradebot.sync_settings`)
        self.held: dict[str, str] = {str(k): str(v) for k, v in raw.get("held", {}).items()}

    def forget(self, device: str) -> None:
        """Unpairs a device: its token stops working and the next pairing starts from scratch."""
        self.devices.pop(device, None)
        self.bases.pop(device, None)
        self.save()

    def save(self) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(".tmp")
        data = {"tombstones": self.tombstones, "bases": self.bases, "devices": self.devices,
                "held": self.held}
        # the paired devices' token hashes: readable by the user only
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(json.dumps(data, indent=1, sort_keys=True))
        tmp.replace(self.path)


class DesktopSide:
    """The desktop's records: the journal's fills and tombstones, and the documents its broker
    settings point at. A received document is written into ``sync/`` beside the config and the
    broker's setting pointed at it; the user's own file is left as it was."""

    def __init__(self, journal, state: SyncState, folder: Path | None = None, credentials=None,
                 save_setting=None, settings=None):
        from tradebot import config
        self.journal = journal
        #: the setting kinds (#345): a :class:`tradebot.sync_settings.DesktopSettings`, or None
        self.settings = settings
        self.state = state
        self.folder = Path(folder) if folder else config.os_config_dir() / "sync"
        self._credentials = credentials or config.broker_credentials
        self._save_setting = save_setting or config.save_config_value

    def records(self, base: dict[str, str] | None = None) -> dict[str, Record]:
        """Every record; ``base``, the last sync's digests with the device asking, tells which
        settings were deleted here since."""
        out: dict[str, Record] = {}
        for f in self.journal.fills():
            data = fill_data(f)
            out[fill_key(data)] = Record(fill_key(data), data)
        for key in self.state.tombstones:
            out.setdefault(key, Record(key, None))
        for broker, kinds in DOCUMENTS.items():
            creds = self._credentials(broker)
            for kind in kinds:
                path = Path(creds.get(f"{kind}_csv") or "").expanduser()
                if creds.get(f"{kind}_csv") and path.is_file():
                    text = path.read_text(encoding="utf-8-sig")
                    key = doc_key(broker, kind)
                    out[key] = Record(key, {"packed": pack(text)}, doc_digest(text),
                                      is_rebuilt(text))
        if self.settings is not None:
            from tradebot.sync_settings import setting_records
            out.update(setting_records(self.settings.kinds(), self.state.held, base or {}))
        return out

    def delete_fill(self, fill_id: int) -> None:
        """Deletes a fill and keeps its tombstone, so the deletion reaches the other device."""
        row = next((f for f in self.journal.fills() if f["id"] == fill_id), None)
        if row is None:
            return
        self.journal.delete(fill_id)
        self.state.tombstones[fill_key(fill_data(row))] = _now()
        self.state.save()

    def apply(self, records: list[Record]) -> dict[str, str]:
        """Writes received records: fills added, replaced or deleted by key; documents saved and
        the broker's setting pointed at them. Returns key -> why, of those that couldn't be
        written (their base stays as it was, so the next sync offers them again)."""
        local = {fill_key(fill_data(f)): f["id"] for f in self.journal.fills()}
        errors = {}
        for r in records:
            if r.key.startswith("fill:"):
                self._apply_fill(r, local.get(r.key))
            elif r.key.startswith("doc:") and r.data is not None:
                error = self._apply_doc(r)
                if error:
                    errors[r.key] = error
        if self.settings is not None:
            from tradebot.sync_settings import apply_settings
            errors.update(apply_settings(self.settings.kinds(), self.state.held, records))
        self.state.save()
        return errors

    def _apply_fill(self, r: Record, local_id: int | None) -> None:
        if local_id is not None:
            self.journal.delete(local_id)
        if r.data is None:
            self.state.tombstones[r.key] = _now()
            return
        self.state.tombstones.pop(r.key, None)
        d = r.data
        self.journal.record(
            d["symbol"], d["side"], float(d["amount"]), float(d["price"]), fee=float(d["fee"]),
            mode=d["mode"], broker=d["broker"], bot=d["bot"], order_id=d["order_id"],
            status=d["status"], note=d["note"], tags=d["tags"],
            time=datetime.fromtimestamp(int(d["time"]) / 1000, UTC))

    def _apply_doc(self, r: Record) -> str | None:
        _, broker, kind = r.key.split(":", 2)
        if kind not in DOCUMENTS.get(broker, ()):
            log.warning("sync: ignoring unknown document %s", r.key)
            return None
        title = describe(r)
        try:
            text = unpack(r.data.get("packed", ""))
        except ValueError as e:
            log.warning("sync: %s not written: %s", r.key, e)
            return f"{title}: {e}"
        self.folder.mkdir(parents=True, exist_ok=True)
        path = self.folder / f"{broker}-{kind}.csv"
        path.write_text(text, encoding="utf-8")
        current = self._credentials(broker).get(f"{kind}_csv") or ""
        if Path(current).expanduser() != path:
            if not self._save_setting(f"{kind}_csv", str(path), table=f"brokers.{broker}"):
                return f"{title}: saved as {path}, but the settings couldn't point at it"
        return None
