# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Syncing the user's settings between the desktop and the phone (#345): watchlists, wallets,
alerts, the portfolio setup, chart layouts and drawings, news sources.

Each item is a record ``set:<kind>:<id>`` whose one field ``json`` is the item as canonical JSON
(:func:`canonical`: keys sorted, no spaces, every number written as Python writes a float), so
both apps hash the same bytes for the same item. The phone's port is
``android/.../sync/SyncSettings.kt``; ``tests/data``-style goldens in
``android/tools/sync_goldens.py`` check that they agree.

Three rules on top of :func:`tradebot.sync.plan`:

* **Deletions** need no tombstones of their own: a ``set:`` key of a known kind that was in the
  base of the last sync with that device and is gone now was deleted here.
* **Held** values: the two apps don't keep the same things (an alert with two conditions on the
  desktop, a layout's per-indicator timeframe). What a device received is kept as it came
  (``held``); while the device's own version of the item is still what it made of the received
  one, the received one is offered back, so nothing is lost on the way back and the item doesn't
  look changed. An item the device can't keep at all (``normal`` gives None) is only held.
* A key of a kind this version doesn't know is held too, never deleted.
"""

from __future__ import annotations

import json
import logging
import math
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from tradebot.sync import DELETED, Record, number

log = logging.getLogger(__name__)

SETTING = "set:"


def _string(s: str) -> str:
    out = ['"']
    for ch in s:
        if ch in '"\\':
            out.append("\\" + ch)
        elif ch == "\n":
            out.append("\\n")
        elif ch == "\r":
            out.append("\\r")
        elif ch == "\t":
            out.append("\\t")
        elif ord(ch) < 0x20:
            out.append(f"\\u{ord(ch):04x}")
        else:
            out.append(ch)
    out.append('"')
    return "".join(out)


_LITERALS = {None: "null", True: "true", False: "false"}


def canonical(value: Any) -> str:
    """``value`` as the JSON both apps write the same way: objects with sorted keys, no spaces,
    numbers as Python's ``repr`` of the float (``20.0``, ``1e-05``), text unescaped but for
    quotes, backslashes and control characters."""
    if value is None or isinstance(value, bool):
        return _LITERALS[value]
    if isinstance(value, (int, float)):
        if not math.isfinite(value):
            raise ValueError(f"not a finite number: {value!r}")
        return number(value)
    if isinstance(value, str):
        return _string(value)
    if isinstance(value, (list, tuple)):
        return "[" + ",".join(canonical(v) for v in value) + "]"
    if not isinstance(value, dict):
        raise ValueError(f"can't sync a {type(value).__name__}")
    return "{" + ",".join(_string(str(k)) + ":" + canonical(value[k])
                          for k in sorted(value, key=str)) + "}"


def setting(key: str, value: Any) -> Record:
    return Record(key, {"json": canonical(value)})


@dataclass
class Kind:
    """One kind of setting on this device. ``items`` gives key -> value of what the device has;
    ``write`` saves a received value (None: deletes the item; a kind that never deletes ignores
    it); ``normal`` is what the device keeps of a value (the value made local and back), None
    when it can't keep it at all. Kinds are applied in their order in the list."""

    prefix: str
    items: Callable[[], dict[str, Any]]
    write: Callable[[str, Any], None]
    normal: Callable[[Any], Any] = lambda v: v


def _kind_of(kinds: list[Kind], key: str) -> Kind | None:
    return next((k for k in kinds if key.startswith(k.prefix)), None)


def _normal_text(kind: Kind, text: str) -> str | None:
    try:
        n = kind.normal(json.loads(text))
        return None if n is None else canonical(n)
    except (ValueError, TypeError, KeyError) as e:
        log.warning("sync: a held %s value doesn't read: %s", kind.prefix, e)
        return None


def _own_records(kind: Kind, held: dict[str, str]) -> dict[str, Record]:
    """The kind's items as records, each the held value while the item is what this device
    made of it."""
    try:
        items = kind.items()
    except Exception:  # one unreadable file never stops the rest of the sync
        log.exception("sync: %s settings not read", kind.prefix)
        return {}
    out = {}
    for key, value in items.items():
        try:
            text = canonical(value)
        except ValueError as e:
            log.warning("sync: %s not offered: %s", key, e)
            continue
        h = held.get(key)
        if h is not None and _normal_text(kind, h) == text:
            text = h
        out[key] = Record(key, {"json": text})
    return out


def setting_records(kinds: list[Kind], held: dict[str, str],
                    base: dict[str, str]) -> dict[str, Record]:
    """This device's setting records: its items, held items it can't keep, held keys of unknown
    kinds, and a tombstone for each item of a known kind that the last sync had and that is gone
    now."""
    out: dict[str, Record] = {}
    for kind in kinds:
        out.update(_own_records(kind, held))
    for key, h in held.items():
        kind = _kind_of(kinds, key)
        if key not in out and (kind is None or _normal_text(kind, h) is None):
            out[key] = Record(key, {"json": h})
    for key, d in base.items():
        if key.startswith(SETTING) and key not in out and d != DELETED \
                and _kind_of(kinds, key) is not None:
            out[key] = Record(key, None)
    return out


def apply_settings(kinds: list[Kind], held: dict[str, str],
                   records: list[Record]) -> dict[str, str]:
    """Writes received setting records in the order of ``kinds`` and holds them; returns key ->
    why, of those that couldn't be written (not held either, so the next sync offers them
    again)."""
    errors: dict[str, str] = {}
    rank = {k.prefix: i for i, k in enumerate(kinds)}

    def order(r: Record) -> int:
        kind = _kind_of(kinds, r.key)
        return rank[kind.prefix] if kind else len(kinds)

    for r in sorted((r for r in records if r.key.startswith(SETTING)), key=order):
        kind = _kind_of(kinds, r.key)
        try:
            if r.data is None:
                if kind is not None:
                    kind.write(r.key, None)
                held.pop(r.key, None)
                continue
            text = r.data.get("json", "")
            value = json.loads(text)
            if kind is not None and kind.normal(value) is not None:
                kind.write(r.key, value)
            held[r.key] = text
        except (ValueError, TypeError, KeyError, OSError) as e:
            log.warning("sync: %s not written: %s", r.key, e)
            errors[r.key] = f"{describe_setting(r.key, r.data)}: {e}"
    return errors


def defaults() -> dict[str, Any]:
    """The settings every device has before the user changes them (the phone's
    ``settingDefaults``; the goldens check they agree). They stand in for a missing base, so on
    the first sync a device still at the default takes the other's choice instead of asking."""
    from tradebot.config import DEFAULT_WATCHLIST, MAIN_LIST, PORTFOLIO_CURRENCIES
    from tradebot.news import default_sources
    from tradebot.wallets.core import DECOY_DEFAULT, Chain

    out: dict[str, Any] = {f"set:watchlist:{MAIN_LIST}": {"name": MAIN_LIST,
                                                          "symbols": list(DEFAULT_WATCHLIST)}}
    out.update({f"set:chain:{c.value}": {"enabled": not c.optional, "decoys": False,
                                         "decoy_count": DECOY_DEFAULT} for c in Chain})
    out.update({f"set:portfolio:{k}": d for k, d in PORTFOLIO_DEFAULTS.items()})
    out["set:portfolio:currency"] = PORTFOLIO_CURRENCIES[0]
    out["set:news:sources"] = sorted(set(default_sources()) - DESKTOP_ONLY_SOURCES)
    return out


def with_defaults(base: dict[str, str]) -> dict[str, str]:
    """``base`` with the defaults' digests where it has none: what the merge compares with."""
    return {**{k: setting(k, v).digest for k, v in defaults().items()}, **base}


def _label(value, field: str) -> str:
    return str(value.get(field) or "") if isinstance(value, dict) else ""


def _describe_wallet(ident: str, value) -> str:
    chain, _, address = ident.partition(":")
    return f"{chain.upper()} wallet “{_label(value, 'label') or address[:10]}”"


def _describe_alert(ident: str, value) -> str:
    if isinstance(value, dict):
        from tradebot.alerts import Alert
        try:
            return "Alert " + Alert(**_alert_fields(value)).describe()
        except (TypeError, ValueError, KeyError, IndexError):
            pass
    return "An alert"


def _describe_news(ident: str, value) -> str:
    if ident == "sources":
        return "News sources switched on"
    return f"News feed “{_label(value, 'name') or ident.partition(':')[2]}”"


_PORTFOLIO_TITLES = {"benchmark": "Portfolio benchmark", "targets": "Target allocation",
                     "etps_by_coin": "Crypto ETP pricing", "currency": "Portfolio currency"}
_DESCRIBE: dict[str, Callable[[str, Any], str]] = {
    "watchlist": lambda ident, _: f"Watchlist “{ident}”",
    "wallet": _describe_wallet,
    "decoy": lambda ident, _: f"A {ident.partition(':')[0].upper()} decoy address",
    "chain": lambda ident, _: f"{ident.upper()} wallet settings",
    "alert": _describe_alert,
    "portfolio": lambda ident, _: _PORTFOLIO_TITLES.get(ident, f"Portfolio {ident}"),
    "layout": lambda ident, _: f"Chart layout “{ident}”",
    "drawings": lambda ident, _: f"Drawings on {ident}",
    "news": _describe_news,
}


def describe_setting(key: str, data: dict[str, str] | None) -> str:
    """One line for the preview: ``Watchlist “Main”``, ``Drawings on AAPL (deleted)``."""
    _, kind, ident = [*key.split(":", 2), "", ""][:3]
    value = None
    if data is not None:
        try:
            value = json.loads(data.get("json", ""))
        except ValueError:
            value = None
    text = _DESCRIBE[kind](ident, value) if kind in _DESCRIBE else f"{kind} {ident}".strip()
    return text if data is not None else text + " (deleted)"


# -- the desktop's kinds -----------------------------------------------------------------------

ALERT_FIELDS = ("kind", "symbols", "timeframe", "op", "value", "indicator", "params", "filters",
                "every", "repeat", "enabled", "note")


def alert_value(a) -> dict:
    """An alert as it syncs: what the user set, not when it last ran or fired."""
    return {"kind": a.kind, "symbols": list(a.symbols), "timeframe": a.timeframe, "op": a.op,
            "value": float(a.value), "indicator": a.indicator,
            "params": {k: float(v) for k, v in a.params.items()},
            "filters": [_filter_value(f) for f in a.filters],
            "every": a.every if a.every == "close" else int(a.every), "repeat": bool(a.repeat),
            "enabled": bool(a.enabled), "note": a.note or ""}


def _filter_value(f: dict) -> dict:
    if "alert" in f:
        return {"alert": str(f["alert"]), "state": bool(f.get("state", True))}
    return {"output": str(f["output"]), "op": str(f["op"]), "value": float(f["value"])}


def _alert_fields(value: dict) -> dict:
    out = {k: value[k] for k in ALERT_FIELDS if k in value}
    if "every" in out and out["every"] != "close":
        out["every"] = int(out["every"])
    return out


#: news sources the phone doesn't have (yfinance is no feed): left out of the synced list, so a
#: phone never switches them off, and kept as they are here
DESKTOP_ONLY_SOURCES = {"yfinance"}
#: the portfolio setup's settings (``[portfolio]`` in config.toml) and their defaults
PORTFOLIO_DEFAULTS = {"benchmark": "SPY", "targets": "", "etps_by_coin": False}


class DesktopSettings:
    """The desktop's setting kinds. ``settings`` is the app's :class:`tradebot.config.Settings`
    (layouts and drawings live there, and the app keeps it in memory: a second instance would be
    overwritten by its next save)."""

    LOADOUTS, DRAWINGS = "chart.loadouts", "chart.drawings"

    def __init__(self, settings=None, wallets_path: Path | None = None,
                 alerts_path: Path | None = None):
        self._settings = settings
        self.wallets_path = wallets_path
        self.alerts_path = alerts_path

    @property
    def settings(self):
        if self._settings is None:
            from tradebot.config import Settings
            self._settings = Settings()
        return self._settings

    def kinds(self) -> list[Kind]:
        # decoys and chain settings before the wallets, so no new address reaches an explorer
        # alone; feeds before the switched-on list that names them
        return [
            Kind("set:watchlist:", self._watchlists, self._write_watchlist),
            Kind("set:chain:", self._chains, self._write_chain),
            Kind("set:decoy:", self._decoys, self._write_decoy),
            Kind("set:wallet:", self._wallets, self._write_wallet),
            Kind("set:alert:", self._alerts, self._write_alert, self._normal_alert),
            Kind("set:portfolio:", self._portfolio, self._write_portfolio),
            Kind("set:layout:", self._layouts, self._write_layout),
            Kind("set:drawings:", self._drawings, self._write_drawings),
            Kind("set:news:feed:", self._feeds, self._write_feed),
            Kind("set:news:sources", self._sources, self._write_sources),
        ]

    # -- watchlists
    def _watchlists(self) -> dict:
        from tradebot import config
        return {f"set:watchlist:{name}": {"name": name, "symbols": symbols}
                for name, symbols in config.watchlists().items()}

    def _write_watchlist(self, key: str, value) -> None:
        from tradebot import config
        name = key.removeprefix("set:watchlist:")
        if value is None:
            if name in config.watchlists() and len(config.watchlists()) > 1:  # one list stays
                _saved(config.delete_watchlist(name), "config.toml")
            return
        _saved(config.save_watchlist(name, [str(s) for s in value["symbols"]]), "config.toml")

    # -- wallets
    def _wallet_store(self):
        from tradebot.wallets.store import WalletStore
        return WalletStore(self.wallets_path)

    def _chains(self) -> dict:
        from tradebot.wallets.core import Chain
        s = self._wallet_store()
        return {f"set:chain:{c.value}": {"enabled": s.enabled(c), "decoys": s.decoy_on(c),
                                         "decoy_count": s.decoy_count(c)} for c in Chain}

    def _write_chain(self, key: str, value) -> None:
        from tradebot.wallets.core import Chain
        if value is None:
            return
        chain, s = Chain(key.removeprefix("set:chain:")), self._wallet_store()
        if s.enabled(chain) != bool(value["enabled"]):
            s.set_enabled(chain, bool(value["enabled"]))
        s.set_decoys(chain, bool(value["decoys"]), int(value["decoy_count"]))

    def _decoys(self) -> dict:
        from tradebot.wallets.core import Chain
        s = self._wallet_store()
        return {f"set:decoy:{c.value}:{d['address'].lower()}":
                {"chain": c.value, "address": d["address"], "kind": d["kind"]}
                for c in Chain for d in s.decoys(c)}

    def _write_decoy(self, key: str, value) -> None:
        from tradebot.wallets.core import Chain
        if value is None:  # decoys are only ever added: the set an explorer saw never changes
            return
        self._wallet_store().add_decoys(Chain(value["chain"]), [
            {"address": value["address"], "kind": value["kind"]}])

    def _wallets(self) -> dict:
        return {f"set:wallet:{w['chain']}:{w['address'].lower()}":
                {"chain": w["chain"], "address": w["address"], "label": w.get("label", "")}
                for w in self._wallet_store().wallets()}

    def _write_wallet(self, key: str, value) -> None:
        from tradebot.wallets.core import Chain
        chain, _, address = key.removeprefix("set:wallet:").partition(":")
        s = self._wallet_store()
        if value is None:
            for w in s.wallets(Chain(chain)):
                if w["address"].lower() == address:
                    s.remove_wallet(Chain(chain), w["address"])
            return
        s.put_wallet(Chain(value["chain"]), value["address"], value.get("label", ""))

    # -- alerts
    def _alerts(self) -> dict:
        from tradebot import alerts
        return {f"set:alert:{a.id}": alert_value(a) for a in alerts.load(self.alerts_path)}

    def _normal_alert(self, value) -> dict | None:
        from tradebot import alerts
        try:
            a = alerts.validate(alerts.Alert(**_alert_fields(value)))
        except (TypeError, ValueError, KeyError):
            return None  # e.g. an indicator this computer doesn't have: held, not written
        return alert_value(a)

    def _write_alert(self, key: str, value) -> None:
        from tradebot import alerts
        alert_id = key.removeprefix("set:alert:")
        if value is None:
            alerts.remove(alert_id, self.alerts_path)
            return
        a = alerts.validate(alerts.Alert(id=alert_id, **_alert_fields(value)))
        fields = alert_value(a)
        if any(x.id == alert_id for x in alerts.load(self.alerts_path)):
            # an edit: the run state (armed, last run) stays; a switched-on alert starts armed
            alerts.update(alert_id, self.alerts_path, **fields,
                          **({"armed": True} if fields["enabled"] else {}))
        else:
            alerts.add(a, self.alerts_path)

    # -- the portfolio setup
    def _portfolio(self) -> dict:
        from tradebot import config
        table = config.load_config().get("portfolio", {})
        out = {f"set:portfolio:{k}": type(d)(table.get(k, d))
               for k, d in PORTFOLIO_DEFAULTS.items()}
        out["set:portfolio:currency"] = config.portfolio_currency()
        return out

    def _write_portfolio(self, key: str, value) -> None:
        from tradebot import config
        name = key.removeprefix("set:portfolio:")
        if value is None or (name not in PORTFOLIO_DEFAULTS and name != "currency"):
            return
        if name == "currency" and value not in config.PORTFOLIO_CURRENCIES:
            raise ValueError(f"unknown currency {value!r}")
        _saved(config.save_config_value(name, value, table="portfolio"), "config.toml")

    # -- chart layouts and drawings (settings.json)
    def _layouts(self) -> dict:
        return {f"set:layout:{name}": layout
                for name, layout in dict(self.settings.get(self.LOADOUTS, {})).items()}

    def _write_layout(self, key: str, value) -> None:
        from tradebot.loadouts import LoadoutStore
        store, name = LoadoutStore(self.settings), key.removeprefix("set:layout:")
        if value is None:
            store.delete(name)
        else:
            store.save(name, value)

    def _drawings(self) -> dict:
        return {f"set:drawings:{symbol}": specs
                for symbol, specs in dict(self.settings.get(self.DRAWINGS, {})).items() if specs}

    def _write_drawings(self, key: str, value) -> None:
        stored = dict(self.settings.get(self.DRAWINGS, {}))
        symbol = key.removeprefix("set:drawings:")
        if value:
            stored[symbol] = value
        else:
            stored.pop(symbol, None)
        self.settings.set(self.DRAWINGS, stored)

    # -- news
    def _feeds(self) -> dict:
        from tradebot.news import custom_sources
        return {f"set:news:feed:{s.url}": {"name": s.name, "url": s.url}
                for s in custom_sources().values()}

    def _write_feed(self, key: str, value) -> None:
        from tradebot import config
        url = key.removeprefix("set:news:feed:")
        entries = [e for e in config.load_config().get("news", {}).get("custom", [])
                   if not str(e).endswith("| " + url)]
        if value is not None:
            name = " ".join(str(value.get("name", "")).replace("|", " ").split())
            entries.append(f"{name or url} | {url}")
        _saved(config.save_config_value("custom", entries, table="news"), "config.toml")

    def _sources(self) -> dict:
        from tradebot.news import enabled_sources
        return {"set:news:sources": sorted(set(enabled_sources()) - DESKTOP_ONLY_SOURCES)}

    def _write_sources(self, key: str, value) -> None:
        from tradebot import config
        from tradebot.news import enabled_sources
        if value is not None:
            own = [i for i in enabled_sources() if i in DESKTOP_ONLY_SOURCES]
            _saved(config.save_config_value("sources", own + [str(v) for v in value],
                                            table="news"), "config.toml")


def _saved(ok: bool, where: str) -> None:
    if not ok:
        raise OSError(f"{where} couldn't be written")
