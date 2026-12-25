# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Device sync (#336): record keys and digests, the three-way merge, the desktop's records."""

import json
from datetime import UTC, datetime
from pathlib import Path

import pytest

from tradebot.journal import Journal
from tradebot.sync import (
    DELETED,
    DesktopSide,
    Record,
    SyncState,
    digest,
    doc_key,
    fill_data,
    fill_key,
    pack,
    plan,
    unpack,
)

ROOT = Path(__file__).resolve().parents[1]
GOLDEN = ROOT / "android/composeApp/src/commonTest/resources/sync/golden.json"
T0 = datetime(2026, 3, 2, 9, 15, tzinfo=UTC)


@pytest.fixture
def journal(tmp_path):
    j = Journal(tmp_path / "j.sqlite")
    yield j
    j.close()


class Settings:
    """The broker settings: ``broker -> {"<kind>_csv": path}``, written as the config would be."""

    def __init__(self, **brokers):
        self.brokers = brokers

    def credentials(self, broker):
        return dict(self.brokers.get(broker, {}))

    def save(self, key, value, table):
        self.brokers.setdefault(table.removeprefix("brokers."), {})[key] = value
        return True


def side(journal, tmp_path, settings=None):
    settings = settings or Settings()
    return DesktopSide(journal, SyncState(tmp_path / "sync.json"), tmp_path / "sync",
                       settings.credentials, settings.save)


def digests(records):
    return {k: r.digest for k, r in records.items()}


def test_the_golden_file_is_current():
    """The phone's tests read android/.../sync/golden.json; rerun android/tools/sync_goldens.py
    after changing how records are keyed."""
    g = json.loads(GOLDEN.read_text(encoding="utf-8"))
    for f in g["fills"]:
        data = fill_data(f["row"])
        assert (data, fill_key(data), digest(data)) == (f["data"], f["key"], f["digest"])
    for m in g["merges"]:
        p = plan(m["mine"], m["theirs"], m["base"])
        assert (p.give, p.take, p.conflicts) == (m["give"], m["take"], m["conflicts"]), m["name"]


def test_a_fill_is_known_by_its_order_id_else_by_what_it_was():
    a = fill_data({"time": T0, "broker": "scalable", "order_id": "X1", "symbol": "SAP.DE",
                   "side": "buy", "amount": 2, "price": 180.5})
    moved = fill_data({**a, "time": "2026-03-05T00:00:00", "note": "edited"})
    assert fill_key(a) == fill_key(moved), "an order id is the identity"
    assert digest(a) != digest(moved), "but the version changed"
    b = fill_data({"time": T0, "symbol": "SAP.DE", "side": "buy", "amount": 2, "price": 180.5})
    assert fill_key(b) != fill_key(fill_data({**b, "amount": 3}))
    assert fill_key(b) == fill_key(fill_data({**b, "note": "only the note"}))


def test_a_value_cannot_fake_another_field():
    assert digest({"a": "1\nb=2"}) != digest({"a": "1", "b": "2"})


def test_the_merge():
    p = plan({"same": "1", "mine": "1", "edited": "2", "both": "2", "gone": DELETED},
             {"same": "1", "theirs": "1", "edited": "1", "both": "3", "gone": "1"},
             {"edited": "1", "both": "1", "gone": "1"})
    assert (p.give, p.take, p.conflicts) == (["edited", "gone", "mine"], ["theirs"], ["both"])
    assert not plan({"a": "1"}, {"a": "1"}, {}), "nothing to do is no plan"


def test_two_desktops_sync_fills_both_ways_and_then_agree(tmp_path):
    a_dir, b_dir = tmp_path / "a", tmp_path / "b"
    a_dir.mkdir(), b_dir.mkdir()
    ja, jb = Journal(a_dir / "j.sqlite"), Journal(b_dir / "j.sqlite")
    try:
        a, b = side(ja, a_dir), side(jb, b_dir)
        ja.record("SAP.DE", "buy", 2, 180.5, time=T0, broker="scalable", order_id="X1")
        jb.record("BTC/USDT", "sell", 0.1, 64000, time=T0, mode="paper", note="from b")
        ra, rb = a.records(), b.records()
        p = plan(digests(ra), digests(rb), {})
        a.apply([rb[k] for k in p.take])
        b.apply([ra[k] for k in p.give])
        assert digests(a.records()) == digests(b.records())
        assert {f["symbol"] for f in jb.fills()} == {"SAP.DE", "BTC/USDT"}
    finally:
        ja.close(), jb.close()


def test_a_deletion_travels_as_a_tombstone(journal, tmp_path):
    s = side(journal, tmp_path)
    fid = journal.record("SAP.DE", "buy", 2, 180.5, time=T0)
    key = next(iter(s.records()))
    s.delete_fill(fid)
    assert journal.fills() == []
    assert s.records()[key].data is None
    assert SyncState(tmp_path / "sync.json").tombstones.keys() == {key}, "kept across restarts"
    # the other side's copy, unchanged since the last sync, is deleted by it
    theirs = {key: "v1"}
    assert plan(digests(s.records()), theirs, {key: "v1"}).give == [key]


def test_a_received_deletion_and_edit_are_applied(journal, tmp_path):
    s = side(journal, tmp_path)
    journal.record("SAP.DE", "buy", 2, 180.5, time=T0, order_id="X1", broker="scalable")
    journal.record("ETH/USDT", "buy", 1, 3000, time=T0)
    rec = s.records()
    sap = next(r for r in rec.values() if r.data["symbol"] == "SAP.DE")
    eth = next(r for r in rec.values() if r.data["symbol"] == "ETH/USDT")
    s.apply([Record(sap.key, {**sap.data, "note": "edited there"}), Record(eth.key, None)])
    assert [(f["symbol"], f["note"]) for f in journal.fills()] == [("SAP.DE", "edited there")]
    assert s.records()[eth.key].data is None, "the deletion is remembered, not sent back"
    assert len(s.records()) == 2


def test_documents_are_read_from_the_settings_and_received_into_the_sync_folder(journal, tmp_path):
    own = tmp_path / "mine.csv"
    own.write_text("﻿symbol,quantity\nAAPL,1\n", encoding="utf-8")
    settings = Settings(traderepublic={"holdings_csv": str(own)})
    s = side(journal, tmp_path, settings)
    got = s.records()[doc_key("traderepublic", "holdings")]
    assert unpack(got.data["packed"]) == "symbol,quantity\nAAPL,1\n", "without the BOM"
    assert got.digest == Record(got.key, got.data).digest, "the digest is the plain text's"
    holdings = pack("symbol,quantity\nAAPL,2\n")
    s.apply([Record(doc_key("traderepublic", "holdings"), {"packed": holdings}),
             Record(doc_key("scalable", "transactions"), {"packed": pack("date;type\n")}),
             Record(doc_key("scalable", "trades"), {"packed": "broken"}),
             Record(doc_key("scalable", "passwords"), {"packed": pack("no")})])
    received = tmp_path / "sync" / "traderepublic-holdings.csv"
    assert received.read_text(encoding="utf-8") == "symbol,quantity\nAAPL,2\n"
    assert own.read_text(encoding="utf-8") == "﻿symbol,quantity\nAAPL,1\n", "the user's file stays"
    assert settings.brokers["traderepublic"]["holdings_csv"] == str(received)
    path = tmp_path / "sync" / "scalable-transactions.csv"
    assert settings.brokers["scalable"] == {"transactions_csv": str(path)}
    assert not (tmp_path / "sync" / "scalable-passwords.csv").exists(), "only the known documents"
    assert not (tmp_path / "sync" / "scalable-trades.csv").exists(), "nor a broken one"


def test_a_document_travels_packed():
    text = "date;symbol;quantity\n" + "2026-03-02;SAP.DE;2\n" * 500 + "Ä€\r\n"
    packed = pack(text)
    assert unpack(packed) == text
    assert len(packed) * 5 < len(text.encode("utf-8"))
    for g in json.loads(GOLDEN.read_text(encoding="utf-8"))["docs"]:
        assert unpack(g["packed"]) == g["text"]
    with pytest.raises(ValueError):
        unpack("not base64 at all!")
    with pytest.raises(ValueError):
        unpack("aGVsbG8=")  # base64, but not zlib


# -- paper fills after a reset (#419) --------------------------------------------------------------------

def paper_record(symbol, day, order_id="paper-1"):
    data = fill_data({"time": datetime(2026, 3, day, tzinfo=UTC), "mode": "paper", "broker": "paper", "symbol": symbol,
                      "side": "buy", "amount": 1, "price": 10, "order_id": order_id})
    return Record(fill_key(data), data)


@pytest.fixture
def reset_journal(tmp_path):
    """A journal of an older version: two paper accounts whose first orders are both ``paper-1``."""
    j = Journal(tmp_path / "old.sqlite")
    j.record("OLD", "buy", 1, 10, broker="paper", order_id="paper-1", time=datetime(2026, 3, 2, tzinfo=UTC))
    j.record("NEW", "buy", 1, 10, broker="paper", order_id="paper-1", time=datetime(2026, 3, 9, tzinfo=UTC))
    j.close()
    j = Journal(tmp_path / "old.sqlite")
    yield j
    j.close()


def test_both_paper_fills_that_shared_an_id_are_records(reset_journal, tmp_path):
    assert sorted(r.data["symbol"] for r in side(reset_journal, tmp_path).records().values()) == ["NEW", "OLD"]


def test_the_other_device_is_given_only_the_fill_it_lacks(reset_journal, tmp_path):
    mine = side(reset_journal, tmp_path).records()
    theirs = {r.key: r.digest for r in [paper_record("NEW", 9)]}  # what an older version sent
    todo = plan(digests(mine), theirs, theirs)
    assert [mine[k].data["symbol"] for k in todo.give] == ["OLD"]
    assert (todo.take, todo.conflicts) == ([], [])


def test_a_second_sync_after_the_ids_were_separated_has_nothing_to_do(reset_journal, tmp_path):
    mine = side(reset_journal, tmp_path).records()
    phone_journal = Journal(tmp_path / "phone.sqlite")
    phone = side(phone_journal, tmp_path / "phone")
    phone.apply(list(mine.values()))
    assert not plan(digests(mine), digests(phone.records()), {})
    assert len(phone_journal.fills()) == 2
    phone_journal.close()
