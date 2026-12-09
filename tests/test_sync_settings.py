# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Settings sync (#345): canonical JSON, deletions without tombstones, held values, and the
desktop's kinds read and written on a private config."""

import json

import pytest

from tradebot import alerts, config
from tradebot.config import Settings
from tradebot.journal import Journal
from tradebot.sync import DELETED, DesktopSide, Record, SyncState, plan
from tradebot.sync_settings import (
    DesktopSettings,
    Kind,
    apply_settings,
    canonical,
    describe_setting,
    setting,
    setting_records,
    with_defaults,
)

ETH = "0x1111111111111111111111111111111111111111"


def test_canonical_json_sorts_keys_and_writes_numbers_as_python_floats():
    value = {"b": [1, 2.5, 1e-05, 1e16], "a": {"z": None, "y": True}, "t": 'say "hi"\n\u00e4\x01'}
    assert canonical(value) == ('{"a":{"y":true,"z":null},"b":[1.0,2.5,1e-05,1e+16],'
                                '"t":"say \\"hi\\"\\n\u00e4\\u0001"}')
    assert json.loads(canonical(value))["t"] == value["t"], "it is JSON any reader takes"


def test_canonical_json_refuses_what_json_cannot_hold():
    with pytest.raises(ValueError, match="finite"):
        canonical(float("nan"))
    with pytest.raises(ValueError, match="set"):
        canonical({1, 2})


class Memory:
    """A kind over a dict; ``keep`` is what this device can keep of a value."""

    def __init__(self, prefix="set:x:", keep=lambda v: v):
        self.items: dict = {}
        self.keep = keep
        self.kind = Kind(prefix, lambda: {prefix + k: v for k, v in self.items.items()},
                         self.write, keep)
        self.prefix = prefix

    def write(self, key, value):
        name = key.removeprefix(self.prefix)
        if value is None:
            self.items.pop(name, None)
        else:
            self.items[name] = self.keep(value)


def test_an_item_gone_since_the_last_sync_is_a_deletion():
    m = Memory()
    m.items["a"] = {"v": 1}
    base = {"set:x:a": setting("set:x:a", {"v": 1}).digest, "set:x:b": "digest of b"}
    recs = setting_records([m.kind], {}, base)
    assert recs["set:x:b"].data is None, "b was synced and is gone: deleted here"
    assert recs["set:x:a"].data == {"json": '{"v":1.0}'}
    p = plan({k: r.digest for k, r in recs.items()}, {"set:x:b": "digest of b"}, base)
    assert "set:x:b" in p.give, "the deletion goes to the other side"


def test_a_key_of_an_unknown_kind_is_held_never_deleted():
    m = Memory()
    held = {}
    errors = apply_settings([m.kind], held, [setting("set:future:1", {"v": 1})])
    assert errors == {}
    recs = setting_records([m.kind], held, {"set:future:1": "whatever"})
    assert recs["set:future:1"].data == {"json": '{"v":1.0}'}, "offered back as it came"


def test_a_value_the_device_keeps_only_in_part_comes_back_whole():
    # this device drops "extra"; while its item is what it made of the received value, the
    # received value is offered, so the other side sees no change and keeps its extra
    m = Memory(keep=lambda v: {"v": v["v"]})
    held = {}
    received = setting("set:x:a", {"v": 1, "extra": "kept elsewhere"})
    apply_settings([m.kind], held, [received])
    assert m.items == {"a": {"v": 1}}
    assert setting_records([m.kind], held, {})["set:x:a"].digest == received.digest
    m.items["a"] = {"v": 2}  # edited here: now this device's version goes
    assert setting_records([m.kind], held, {})["set:x:a"].data == {"json": '{"v":2.0}'}


def test_a_value_the_device_cannot_keep_is_held_and_not_written():
    m = Memory(keep=lambda v: None if v.get("two") else v)
    held = {}
    apply_settings([m.kind], held, [setting("set:x:a", {"two": True})])
    assert m.items == {}
    assert setting_records([m.kind], held, {"set:x:a": "d"})["set:x:a"].data is not None, \
        "held, so it isn't taken for a deletion"
    apply_settings([m.kind], held, [Record("set:x:a", None)])
    assert held == {}, "deleted on the other side: dropped"


def test_kinds_are_applied_in_their_order():
    done = []
    a = Kind("set:a:", dict, lambda k, v: done.append(k))
    b = Kind("set:b:", dict, lambda k, v: done.append(k))
    apply_settings([a, b], {}, [setting("set:b:1", 1), setting("set:a:1", 1)])
    assert done == ["set:a:1", "set:b:1"]


def test_a_value_that_cannot_be_written_is_reported_and_not_held():
    def fail(key, value):
        raise OSError("disk full")

    held = {}
    errors = apply_settings([Kind("set:watchlist:", dict, fail)], held,
                            [setting("set:watchlist:Main", {"name": "Main", "symbols": []})])
    assert errors == {"set:watchlist:Main": "Watchlist “Main”: disk full"}
    assert held == {}


def test_describe_names_the_item():
    assert describe_setting("set:drawings:AAPL", None) == "Drawings on AAPL (deleted)"
    assert describe_setting("set:wallet:eth:" + ETH, {"json": '{"label":"cold"}'}) == \
        "ETH wallet “cold”"
    assert describe_setting("set:portfolio:targets", {"json": '""'}) == "Target allocation"


# -- the desktop's kinds ------------------------------------------------------------------------

class Device:
    """One computer: its own config.toml, settings.json, wallets.json, alerts.json and sync
    state; ``use()`` makes its config the current one (the kinds read config.toml by path)."""

    def __init__(self, folder, monkeypatch):
        folder.mkdir()
        self.folder, self.mp = folder, monkeypatch
        self.use()
        self.settings = Settings(folder / "settings.json")
        self.kinds = DesktopSettings(self.settings, folder / "wallets.json", folder / "alerts.json")
        self.journal = Journal(folder / "j.sqlite")
        self.side = DesktopSide(self.journal, SyncState(folder / "sync.json"), folder / "sync",
                                lambda b: {}, lambda *a, **k: True, settings=self.kinds)

    def use(self):
        self.mp.setenv("TRADEBOT_CONFIG", str(self.folder / "config.toml"))
        return self

    def digests(self, base=None):
        self.use()
        return {k: r.digest for k, r in self.side.records(base).items() if k.startswith("set:")}


@pytest.fixture
def devices(tmp_path, monkeypatch):
    out = [Device(tmp_path / name, monkeypatch) for name in ("a", "b")]
    yield out
    for d in out:
        d.journal.close()


def sync(a: Device, b: Device, base: dict) -> dict:
    """What the two would agree on: each takes what the plan says, the base is the merge."""
    base = with_defaults(base)
    ra = {k: r for k, r in a.use().side.records(base).items() if k.startswith("set:")}
    rb = {k: r for k, r in b.use().side.records(base).items() if k.startswith("set:")}
    p = plan({k: r.digest for k, r in ra.items()}, {k: r.digest for k, r in rb.items()}, base)
    assert not p.conflicts, p.conflicts
    a.use().side.apply([rb[k] for k in p.take])
    b.use().side.apply([ra[k] for k in p.give])
    merged = {k: r.digest for k, r in {**ra, **rb}.items()}
    merged.update({k: rb[k].digest for k in p.take})
    return merged


def test_two_fresh_desktops_are_already_in_sync(devices):
    a, b = devices
    assert a.digests() == b.digests()
    assert "set:watchlist:Main" in a.digests() and "set:portfolio:benchmark" in a.digests()


def test_settings_travel_between_two_desktops(devices):
    a, b = devices
    a.use()
    config.save_watchlist("Tech", ["AAPL", "MSFT"])
    config.save_config_value("benchmark", "URTH", table="portfolio")
    config.save_config_value("targets", "AAPL=60, MSFT=40", table="portfolio")
    from tradebot.wallets.core import Chain
    from tradebot.wallets.store import WalletStore
    store = WalletStore(a.folder / "wallets.json")
    store.set_decoys(Chain.ETH, True, 7)
    store.add_decoys(Chain.ETH, [{"address": "0x" + "3" * 40, "kind": "evm"}])
    store.add_wallet(Chain.ETH, ETH, "cold")
    alerts.add(alerts.Alert("price", ["BTC/USDT"], "1h", op=">=", value=100000.0, every=5),
               a.folder / "alerts.json")
    a.settings.set("chart.loadouts", {"trend": {"indicators": [
        {"name": "sma", "params": {"period": 20}, "tf": "1d"}], "signal": None, "line": False}})
    a.settings.set("chart.drawings", {"AAPL": [{"kind": "hline", "price": 180, "color": "#fff"}]})

    base = sync(a, b, {})
    b.use()
    assert config.watchlists()["Tech"] == ["AAPL", "MSFT"]
    assert config.load_config()["portfolio"]["benchmark"] == "URTH"
    got = WalletStore(b.folder / "wallets.json")
    assert [w["label"] for w in got.wallets(Chain.ETH)] == ["cold"]
    assert len(got.decoys(Chain.ETH)) == 1 and got.decoy_count(Chain.ETH) == 7
    assert alerts.load(b.folder / "alerts.json")[0].value == 100000.0
    assert b.settings.get("chart.loadouts")["trend"]["indicators"][0]["tf"] == "1d"
    assert b.settings.get("chart.drawings")["AAPL"][0]["price"] == 180
    assert a.digests(base) == b.digests(base), "both now hold the same"

    # a deletion travels too
    a.use()
    config.delete_watchlist("Tech")
    base = sync(a, b, base)
    b.use()
    assert "Tech" not in config.watchlists()
    assert a.digests(base) == b.digests(base)


def test_an_alert_this_computer_cannot_run_is_held(devices):
    a, _ = devices
    rec = setting("set:alert:abc", {"kind": "indicator", "symbols": ["AAPL"], "timeframe": "1h",
                                    "op": ">=", "value": 0.0, "indicator": "no_such_indicator",
                                    "params": {}, "filters": [], "every": 15, "repeat": False,
                                    "enabled": True, "note": ""})
    assert a.use().side.apply([rec]) == {}
    assert alerts.load(a.folder / "alerts.json") == []
    assert a.side.records({"set:alert:abc": rec.digest})["set:alert:abc"].digest == rec.digest


def test_a_received_wallet_relabels_the_same_address(devices):
    a, _ = devices
    from tradebot.wallets.core import Chain
    from tradebot.wallets.store import WalletStore
    WalletStore(a.folder / "wallets.json").add_wallet(Chain.ETH, ETH, "old")
    a.use().side.apply([setting(f"set:wallet:eth:{ETH}",
                                {"chain": "eth", "address": ETH, "label": "new"})])
    assert [w["label"] for w in WalletStore(a.folder / "wallets.json").wallets()] == ["new"]


def test_the_last_watchlist_is_never_deleted(devices):
    a, _ = devices
    a.use().side.apply([Record("set:watchlist:Main", None)])
    assert list(config.watchlists()) == ["Main"]


def test_deleted_marker_is_never_a_digest_of_a_value():
    assert setting("set:x:a", "deleted").digest != DELETED


def test_the_phones_goldens_are_current():
    """The phone checks its bytes against ``golden.json``; it must hold what this code writes now
    (regenerate with ``android/tools/sync_goldens.py``)."""
    from pathlib import Path

    from tradebot.sync_settings import defaults
    golden = json.loads((Path(__file__).resolve().parents[1] / "android/composeApp/src/commonTest"
                         "/resources/sync/golden.json").read_text(encoding="utf-8"))["settings"]
    assert golden["defaults"] == {k: setting(k, v).digest for k, v in defaults().items()}
    for g in golden["canonical"]:
        assert canonical(json.loads(g["json"])) == g["text"]
