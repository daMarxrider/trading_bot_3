# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The decoy queries (#312): every query for a wallet goes out with the same query for every decoy
of its chain, in random order, with one request shape, throttled; the decoy set is chosen once and
only grows; decoys are active, same-type, not contracts, not exchanges. Against local fakes."""

import itertools
import random

import pytest

from tradebot.wallets.clients.esplora import EsploraClient
from tradebot.wallets.clients.evm import BlockscoutClient
from tradebot.wallets.core import Chain, TransportError, WalletError
from tradebot.wallets.decoys import DecoyPicker, is_eligible
from tradebot.wallets.runner import Explorers, Pacing, Runner, Transport
from tradebot.wallets.service import WalletService
from tradebot.wallets.store import WalletStore
from tradebot.wallets.tokens import TokenLists

from . import wallets_fakes as wf

ME = wf.USER_ETH.lower()
DECOYS = [f"0x{i:040x}" for i in range(1, 6)]
USER2_BTC = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"  # BIP173 documentation address


@pytest.fixture
def serve():
    servers = []

    def start(route):
        fake = wf.Fake(route)
        servers.append(fake)
        return fake

    yield start
    for s in servers:
        s.stop()


def runner(seed=1):
    return Runner(Transport(pacing=Pacing(sleep=lambda s: None)), random.Random(seed))


def shape(hit):
    path = hit[1]
    for a in (ME, *DECOYS):
        path = path.lower().replace(a.lower(), "<a>")
    return (hit[0], path, tuple(sorted(hit[2])))


def eth_world(pages=1):
    def acct(i):
        txs = [[wf.bs_tx(f"0x{i}{p}", wf.NOW - p, (DECOYS[0], ME), 10**18)] for p in range(pages)]
        return {"balance": i * 10**18, "tokens": [], "txs": txs}
    return {a: acct(i + 1) for i, a in enumerate([ME, *DECOYS])}


def test_every_query_comes_with_all_decoy_queries_in_random_order(serve):
    fake = serve(wf.blockscout(eth_world(), []))
    client = BlockscoutClient(Chain.ETH, fake.url)
    everyone = [wf.USER_ETH, *DECOYS]
    result = runner().batch(client, "balances", everyone, {wf.USER_ETH})
    assert list(result) == [wf.USER_ETH] and result[wf.USER_ETH][0].amount == 1.0  # decoys dropped
    rounds = [fake.hits[:6], fake.hits[6:]]
    for hits in rounds:
        assert len({shape(h) for h in hits}) == 1  # one request shape
        assert sorted(h[1].split("/")[2].lower() for h in hits) == sorted([ME, *DECOYS])
    orders = [[h[1].split("/")[2].lower() for h in hits] for hits in rounds]
    assert orders[0] != orders[1]  # a fresh order every round
    assert orders[0][0] != ME or orders[1][0] != ME


def test_a_decoy_with_fewer_pages_repeats_its_last_request_so_shapes_stay_equal(serve):
    world = eth_world()
    world[ME]["txs"] = [[wf.bs_tx(f"0x{p}", wf.NOW - p, (DECOYS[0], ME), 1)] for p in range(2)]
    fake = serve(wf.blockscout(world, []))
    client = BlockscoutClient(Chain.ETH, fake.url)
    runner().batch(client, "history", [wf.USER_ETH, *DECOYS], {wf.USER_ETH})
    tx_hits = [h for h in fake.hits if h[1].endswith("/transactions")]
    per_address = {}
    for h in tx_hits:
        per_address[h[1].split("/")[2].lower()] = per_address.get(h[1].split("/")[2].lower(), 0) + 1
    assert set(per_address.values()) == {2}  # decoys asked twice as well
    assert {tuple(sorted(h[2])) for h in tx_hits} == {(), ("page_no",)}


def test_a_failing_decoy_never_fails_the_wallet_but_a_failing_wallet_does(serve):
    world = eth_world()
    del world[DECOYS[2]]  # the fake answers this decoy with an error
    fake = serve(wf.blockscout(world, []))
    client = BlockscoutClient(Chain.ETH, fake.url)
    assert runner().batch(client, "balances", [wf.USER_ETH, *DECOYS], {wf.USER_ETH})
    with pytest.raises(TransportError):
        runner().batch(client, "balances", [DECOYS[2], *DECOYS[:2]], {DECOYS[2]})


def test_requests_to_one_host_are_spaced_by_the_interval_plus_jitter(serve):
    now = [0.0]
    pacing = Pacing(sleep=lambda s: now.__setitem__(0, now[0] + s), clock=lambda: now[0],
                    rng=random.Random(3), jitter=0.5)
    fake = serve(wf.blockscout(eth_world(), []))
    client = BlockscoutClient(Chain.ETH, fake.url, interval=2.0)
    stamps = []
    transport = Transport(pacing=pacing)
    orig = transport.session.request
    transport.session.request = lambda *a, **k: (stamps.append(now[0]), orig(*a, **k))[1]
    everyone = [wf.USER_ETH, *DECOYS]
    Runner(transport, random.Random(1)).batch(client, "balances", everyone, {wf.USER_ETH})
    gaps = [b - a for a, b in itertools.pairwise(stamps)]
    assert len(stamps) == 12 and all(2.0 <= g <= 3.0 + 1e-9 for g in gaps)
    assert len({round(g, 3) for g in gaps}) > 3  # jittered, not a metronome


def test_a_429_waits_for_retry_after_and_tries_again(serve):
    state = {"n": 0}

    def route(method, path, query, body):
        state["n"] += 1
        if state["n"] == 1:
            raise wf.StatusError(429, {"Retry-After": "7"})
        return {"ok": True}

    slept = []
    transport = Transport(pacing=Pacing(sleep=slept.append))
    from tradebot.wallets.core import Request

    assert transport.send(Request("GET", serve(route).url + "/x"), 0.0) == {"ok": True}
    assert 7.0 in slept


def test_a_slow_explorer_gets_90_seconds():
    """#339: Blockscout took 51 s for an address with a long history; 30 s cut it off."""
    from tradebot.wallets.core import Request

    seen = {}

    class Session:
        def request(self, method, url, **kw):
            seen.update(kw)

            class Response:
                status_code, headers, text = 200, {}, "{}"

                def json(self):
                    return {}

            return Response()

    Transport(Session(), Pacing(sleep=lambda s: None)).send(Request("GET", "https://x.test/a"), 0.0)
    assert seen["timeout"] == 90.0


# ---------------------------------------------------------------- choosing decoys

def btc_world(user_kind_outputs):
    """A block whose outputs are the decoy candidates, with the data the probes need."""
    addresses, txs = {}, []
    for addr, kind, funded, count, age in user_kind_outputs:
        addresses[addr] = {"funded": funded, "spent": 0, "tx_count": count, "txs": []}
        txs.append(wf.btc_tx("t" + addr, wf.NOW - age, [(addr, funded)],
                             ins=[("src", funded)], kind=kind))
    blocks = {"tip": "h1", "h1": {"prev": "h0", "txs": txs}, "h0": {"prev": "h", "txs": []}}
    return addresses, blocks


def picker(serve, rows, seed=1):
    addresses, blocks = btc_world(rows)
    fake = serve(wf.esplora(addresses, blocks))
    ex = Explorers([EsploraClient(Chain.BTC, fake.url)], runner(seed))
    return DecoyPicker(Chain.BTC, ex, random.Random(seed), clock=lambda: wf.NOW)


def test_decoys_are_active_same_type_and_not_exchanges_or_burn_addresses(serve):
    t = "v0_p2wpkh"
    rows = [("bc1qgood1", t, 5000, 3, 3600), ("bc1qgood2", t, 90000, 20, 86400),
            ("bc1qempty", t, 0, 3, 60),  # no balance
            ("bc1qstale", t, 5000, 3, 40 * wf.DAY),  # last transaction too long ago
            ("bc1qbusy", t, 5000, 9000, 60),  # an exchange hot wallet has thousands
            ("1BitcoinEaterAddressDontSendf59kuE", t, 5000, 3, 60),  # burn
            ("1legacy", "p2pkh", 5000, 3, 60),  # other address type
            ("bc1quser", t, 5000, 3, 60)]  # the user's own address
    got = picker(serve, rows).pick(t, 2, exclude={"bc1quser"})
    assert {d["address"] for d in got} == {"bc1qgood1", "bc1qgood2"}
    assert {d["kind"] for d in got} == {t}
    with pytest.raises(WalletError, match="found only 2 of 3"):
        picker(serve, rows).pick(t, 3, exclude={"bc1quser"})


def test_decoys_prefer_a_balance_near_the_users(serve):
    t = "v0_p2wpkh"
    rows = [(f"bc1qd{i}", t, 10 ** (i + 2), 3, 60) for i in range(6)]
    got = picker(serve, rows).pick(t, 2, set(), balance_hint=3e-6)
    assert {d["address"] for d in got} == {"bc1qd0", "bc1qd1"}


def test_eligibility_rules_directly():
    from tradebot.wallets.core import Candidate, Probe

    cand = Candidate("a", "eoa", wf.NOW - 10)
    good = Probe(1.0, 5)
    assert is_eligible(Chain.ETH, cand, good, wf.NOW)
    assert not is_eligible(Chain.ETH, cand, Probe(1.0, 5, is_contract=True), wf.NOW)
    assert not is_eligible(Chain.ETH, cand, Probe(1.0, 5, tagged=True), wf.NOW)
    assert not is_eligible(Chain.ETH, cand, Probe(0.0, 5), wf.NOW)
    assert not is_eligible(Chain.ETH, Candidate("a", "eoa", wf.NOW - 31 * wf.DAY), good, wf.NOW)


# ---------------------------------------------------------------- the store and the service

def make_service(serve, tmp_path, seed=1):
    t = "v0_p2wpkh"
    rows = [(f"bc1qdecoy{i:02d}", t, 10000 + i, 4, 3600) for i in range(40)]
    addresses, blocks = btc_world(rows)
    for a in (wf.USER_BTC, USER2_BTC):
        addresses[a] = {"funded": 200_000, "spent": 50_000, "tx_count": 2, "txs": []}
    fake = serve(wf.esplora(addresses, blocks))
    store = WalletStore(tmp_path / "wallets.json")
    lists = TokenLists(Transport(), tmp_path / "cache")
    svc = WalletService(store, runner(seed), lists, {"mempool": fake.url, "blockstream": fake.url},
                        random.Random(seed))
    svc.clock = lambda: wf.NOW
    return svc, store, fake


def test_decoys_are_off_by_default_and_the_counts_are_per_chain_and_clamped(tmp_path):
    store = WalletStore(tmp_path / "w.json")
    assert not store.decoy_on(Chain.BTC) and store.decoy_count(Chain.TRX) == 10
    store.set_decoys(Chain.TRX, True, 500)
    store.set_decoys(Chain.BTC, True, 1)
    assert (store.decoy_count(Chain.TRX), store.decoy_count(Chain.BTC)) == (100, 5)
    assert store.decoy_count(Chain.ETH) == 10  # untouched chains keep the default


def test_wallets_without_decoys_are_queried_alone(serve, tmp_path):
    svc, _, fake = make_service(serve, tmp_path)
    svc.add_wallet(Chain.BTC, wf.USER_BTC)
    fake.hits.clear()
    got = svc.balances(Chain.BTC)
    assert [h[1] for h in fake.hits] == [f"/address/{wf.USER_BTC}"]
    assert got[0].shown[0].amount == 0.0015


def test_the_decoy_set_is_chosen_once_persisted_and_only_grows(serve, tmp_path):
    svc, store, _ = make_service(serve, tmp_path)
    store.set_decoys(Chain.BTC, True, 5)
    svc.add_wallet(Chain.BTC, wf.USER_BTC, "first")
    first = {d["address"] for d in store.decoys(Chain.BTC)}
    assert len(first) == 5
    svc.add_wallet(Chain.BTC, USER2_BTC, "second")  # the same number of new decoys, at once
    both = {d["address"] for d in WalletStore(tmp_path / "wallets.json").decoys(Chain.BTC)}
    assert len(both) == 10 and first < both  # reloaded from disk; the first five are unchanged
    store.set_decoys(Chain.BTC, True, 5)
    assert svc.ensure_decoys(Chain.BTC) == 0  # nothing to add, nothing re-rolled
    store.set_decoys(Chain.BTC, True, 7)  # raising the count adds two per wallet
    assert svc.ensure_decoys(Chain.BTC) == 4
    store.set_decoys(Chain.BTC, True, 5)
    store.remove_wallet(Chain.BTC, USER2_BTC)
    assert len(store.decoys(Chain.BTC)) == 14  # lowering or removing never drops a decoy


def test_a_refresh_with_decoys_queries_every_wallet_and_decoy_once_per_endpoint(serve, tmp_path):
    svc, store, fake = make_service(serve, tmp_path)
    store.set_decoys(Chain.BTC, True, 5)
    svc.add_wallet(Chain.BTC, wf.USER_BTC)
    fake.hits.clear()
    got = svc.balances(Chain.BTC)
    asked = [h[1].split("/")[2] for h in fake.hits]
    decoys = [d["address"] for d in store.decoys(Chain.BTC)]
    assert sorted(asked) == sorted([wf.USER_BTC, *decoys])
    assert [b.address for b in got] == [wf.USER_BTC]  # the decoys' answers are not reported


def test_a_failed_decoy_search_adds_no_wallet(serve, tmp_path):
    svc, store, _ = make_service(serve, tmp_path)
    store.set_decoys(Chain.BTC, True, 100)  # the fake block has only 40 candidates
    with pytest.raises(WalletError, match="found only"):
        svc.add_wallet(Chain.BTC, wf.USER_BTC)
    assert store.wallets(Chain.BTC) == [] and store.decoys(Chain.BTC) == []
