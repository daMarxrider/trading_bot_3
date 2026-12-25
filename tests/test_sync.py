# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""Device sync (#336): record keys and digests, the three-way merge, the desktop's records."""

import json
import math
from datetime import UTC, date, datetime
from pathlib import Path

import pytest

from tradebot.brokers.scalable_csv import parse_scalable, read_scalable
from tradebot.brokers.stocks import read_trades
from tradebot.dividends import ShareChange, distributions, share_changes
from tradebot.journal import Journal
from tradebot.ledger import Ledger, ledger_events
from tradebot.sync import (
    DELETED,
    SCALABLE_HEADER,
    DesktopSide,
    Record,
    SyncState,
    digest,
    doc_key,
    fill_data,
    fill_key,
    is_rebuilt,
    pack,
    plan,
    reads_back,
    rebuilt_export,
    rebuilt_trades,
    unpack,
    yield_rebuilt,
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


def _rebuilt(name: str) -> dict:
    return next(g for g in json.loads(GOLDEN.read_text(encoding="utf-8"))["rebuilt"]
                if g["name"] == name)


def _kept(rows) -> tuple:
    """What the phone keeps of an import: ledger, distributions, realisations, share changes."""
    return (ledger_events(rows), distributions(rows), Ledger(rows).realisations,
            share_changes(rows))


def _shares(rows) -> dict[str, float]:
    return {h.isin: h.quantity for h in Ledger(rows).holdings}


def _same(a: tuple, b: tuple) -> bool:
    """Two results of :func:`_kept` say the same (the phone's ``readsBack``): numbers to nine
    digits, a sale's cost to half a cent, one day's dividends and share changes in any order."""
    def rows(items, ordered):
        out = [tuple(vars(x).values()) for x in items]
        return out if ordered else sorted(out)

    def near(p, q, abs_tol=1e-9):
        if isinstance(p, float) and isinstance(q, float):
            return math.isclose(p, q, rel_tol=1e-9, abs_tol=abs_tol)
        return p == q

    for i, (x, y) in enumerate(zip(a, b, strict=True)):
        x, y = rows(x, i in (0, 2)), rows(y, i in (0, 2))
        if len(x) != len(y):
            return False
        for r, s in zip(x, y, strict=True):
            tols = [1e-9] * len(r)
            if i == 2:
                tols[-1] = 0.005
            if not all(near(p, q, t) for p, q, t in zip(r, s, tols, strict=True)):
                return False
    return True


@pytest.mark.parametrize("name", ["export", "patterns", "rebuild", "transfer"])
def test_an_export_rebuilt_from_what_the_import_kept_reads_back_the_same(name):
    """#407: a phone that imported the export before it kept the file sends one rebuilt from the
    parsed data; the desktop's parser turns it into the same ledger, dividends, realised gains
    and share changes, and the phone writes the same bytes (the golden)."""
    g = _rebuilt(name)
    rows = parse_scalable(g["csv"])
    kept = _kept(rows)
    text = rebuilt_export(*kept)
    assert text == g["text"], "rerun android/tools/sync_goldens.py"
    assert digest({"text": text}) == g["digest"]
    assert kept[0] and kept[3], "the case has events and share changes"
    assert _same(_kept(parse_scalable(text)), kept)
    assert _shares(parse_scalable(text)) == pytest.approx(_shares(rows)), "the same holdings"
    assert is_rebuilt(text) and not is_rebuilt(g["csv"])
    assert rebuilt_export(*kept) == text, "deterministic: a re-sync changes nothing"


def _export(*rows: str) -> str:
    return "\n".join([SCALABLE_HEADER, *rows]) + "\n"


@pytest.mark.parametrize("rows", [
    # an order filled in two parts at one second: each its own fee and tax
    ["2024-03-02;10:00:00;Executed;;Ex;Security;Sell;DE00TEST0001;2;12.01;24.02;0.0;2.2;EUR",
     "2024-03-02;10:00:00;Executed;;Ex;Security;Sell;DE00TEST0001;2;12.0;24.0;0.99;1.1;EUR",
     "2024-03-01;10:00:00;Executed;;Ex;Security;Buy;DE00TEST0001;4;10.0;-40.0;0.99;;EUR"],
    # two buys on one day, newest first
    ["2024-03-01;15:00:00;Executed;;Ex;Security;Buy;DE00TEST0001;1;10.0;-10.0;0.99;;EUR",
     "2024-03-01;10:00:00;Executed;;Ex;Security;Buy;DE00TEST0001;4;10.0;-40.0;0.99;;EUR"],
    # nine shares moved out, four came back
    ["2024-03-03;02:00:00;Executed;;Ex;Security;Transfer;DE00TEST0001;4;12.0;48.0;;;EUR",
     "2024-03-02;02:00:00;Executed;;Ex;Security;Transfer;DE00TEST0001;-9;12.0;-108.0;;;EUR",
     "2024-03-01;10:00:00;Executed;;Ex;Security;Buy;DE00TEST0001;9;10.0;-90.0;0.99;;EUR"],
    # more tax than interest
    ["2024-03-01;10:00:00;Executed;;Interest;Cash;Interest;;;;0.1;;0.3;EUR"],
], ids=["split sale", "two buys a day", "partial transfer", "negative interest"])
def test_rows_an_export_really_has_are_rebuilt(rows):
    kept = _kept(parse_scalable(_export(*rows)))
    assert _same(_kept(parse_scalable(rebuilt_export(*kept))), kept)


def test_a_file_that_implies_other_holdings_does_not_read_back():
    """The transfer out before the day's buy instead of after it: ledger, sales and changes are the
    same, and five shares too many are left."""
    g = _rebuilt("transfer")
    kept = _kept(parse_scalable(g["csv"]))
    head, first, buy, out, back = g["text"].splitlines()
    text = "\n".join([head, first, out.replace("23:59:59", "00:00:00"), buy, back]) + "\n"
    assert _same(_kept(parse_scalable(text)), kept)
    assert _shares(parse_scalable(text)) == {"DE00TEST0080": 30.0}
    assert not reads_back(text, *kept)
    assert reads_back(g["text"], *kept)


def test_a_trades_file_rebuilt_from_its_share_changes_reads_back_the_same(tmp_path):
    g = _rebuilt("trades")
    changes = [ShareChange(date.fromisoformat(d), i, n, s) for d, i, n, s in g["changes"]]
    assert rebuilt_trades(changes) == g["text"]
    path = tmp_path / "trades.csv"
    path.write_text(g["text"], encoding="utf-8")
    assert read_trades(path) == changes


def test_a_received_rebuilt_export_is_kept_and_offered_back_unchanged(journal, tmp_path):
    g = _rebuilt("rebuild")
    settings = Settings()
    s = side(journal, tmp_path, settings)
    key = doc_key("scalable", "transactions")
    assert s.apply([Record(key, {"packed": pack(g["text"])})]) == {}
    path = Path(settings.brokers["scalable"]["transactions_csv"])
    got = _kept(read_scalable(path))
    assert _same(got, _kept(parse_scalable(g["csv"]))), "imported like a real one"
    assert s.records()[key].digest == g["digest"], "the next sync has nothing to do"
    assert s.records()[key].rebuilt
    # an export the user sets later replaces it, on the phone too
    own = tmp_path / "own.csv"
    own.write_text(g["csv"], encoding="utf-8")
    settings.brokers["scalable"]["transactions_csv"] = str(own)
    assert not s.records()[key].rebuilt
    mine, theirs, base = digests(s.records()), {key: g["digest"]}, {key: g["digest"]}
    assert plan(mine, yield_rebuilt(theirs, [key], mine), base).give == [key]


def test_a_rebuilt_export_yields_to_another_file_here():
    key = doc_key("scalable", "transactions")
    phone = {key: "rebuilt", "fill:a": "1"}
    assert yield_rebuilt(phone, [key], {key: "own"}) == {"fill:a": "1"}
    assert yield_rebuilt(phone, [key], {key: "rebuilt"}) == phone, "the same file: nothing to do"
    assert yield_rebuilt(phone, [key], {}) == phone, "none here: the phone's is taken"
    assert yield_rebuilt(phone, [], {key: "own"}) == phone, "a kept export doesn't yield"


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
