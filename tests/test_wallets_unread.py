# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""A token whose balance could not be read is never silently missing (#404). Local fakes only."""

import json

import pytest

from tradebot.wallets.clients import build_clients
from tradebot.wallets.clients.evm import BlockscoutClient, EvmRpcClient
from tradebot.wallets.core import Chain, TransportError, UnavailableError
from tradebot.wallets.runner import Explorers, Pacing, Runner, Transport
from tradebot.wallets.service import WalletService
from tradebot.wallets.store import WalletStore
from tradebot.wallets.tokens import TokenLists

from . import wallets_fakes as wf

WBTC = "0x2260fac5e5542a773aa44fbcfedf7c193bc2c599"
USDC = "0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48"
ME = wf.USER_ETH.lower()
LIST = {"tokens": [{"chainId": 1, "address": WBTC, "symbol": "WBTC", "decimals": 8},
                   {"chainId": 1, "address": USDC, "symbol": "USDC", "decimals": 6}]}


class World:
    """Every explorer of Ethereum behind one fake server. ``broken`` maps a service to the answer
    (or the StatusError) it gives instead."""

    def __init__(self, tmp_path):
        self.broken: dict = {}
        self.tokens = [{"token": wf.bs_token(WBTC, "WBTC", 8), "value": "150000000"}]
        self.held = {WBTC: 150_000_000}
        self.fake = wf.Fake(self.route)
        url = self.fake.url
        ends = {"eth-blockscout": url + "/blockscout", "routescan": url + "/routescan",
                "eth-rpc": url + "/rpc"}
        transport = Transport(pacing=Pacing(sleep=lambda s: None, retries=0))
        self.lists = TokenLists(transport, tmp_path / "cache", clock=lambda: 1000.0,
                                endpoints={"uniswap": url + "/list"})
        self.store = WalletStore(tmp_path / "w.json")
        self.service = WalletService(self.store, Runner(transport), self.lists, ends)
        self.store.add_wallet(Chain.ETH, wf.USER_ETH, "main")

    def route(self, method, path, query, body):
        service = path.split("/")[1]
        if service in self.broken:
            answer = self.broken[service]
            if isinstance(answer, Exception):
                raise answer
            return answer
        if service == "blockscout":
            acct = {ME: {"balance": 10**18, "tokens": self.tokens}}
            return wf.blockscout(acct, [])(method, path.removeprefix("/blockscout"), query, body)
        if service == "routescan":
            return wf.etherscan({"balance": str(10**18)})(method, path, query, body)
        if service == "rpc":
            world = {"balance": {ME: 10**18}, "tokens": {ME: self.held}}
            return wf.evm_rpc(world)(method, path, query, body)
        return LIST

    def read(self):
        return self.service.balances(Chain.ETH)[0]


@pytest.fixture
def world(tmp_path):
    w = World(tmp_path)
    yield w
    w.fake.stop()


def amounts(balance):
    return {h.symbol: h.amount for h in balance.shown}


@pytest.mark.parametrize("failure", [
    wf.StatusError(403), wf.StatusError(429), wf.StatusError(500), "<html>a text answer</html>",
    {"message": "not the usual shape"}])
def test_tokens_are_found_when_blockscout_fails(world, failure):
    assert amounts(world.read()) == {"ETH": 1.0, "WBTC": 1.5}
    world.broken["blockscout"] = failure
    assert amounts(world.read()) == {"ETH": 1.0, "WBTC": 1.5}


def test_the_reason_is_reported_when_no_explorer_can_read_the_tokens(world):
    world.broken = {"blockscout": wf.StatusError(403), "rpc": wf.StatusError(502)}
    world.store.set_key("etherscan", "k")  # it has no token balances: not the reason to show
    with pytest.raises(TransportError, match="HTTP 502"):
        world.read()


def test_a_failed_token_call_is_reported_as_not_read(world):
    world.broken["blockscout"] = wf.StatusError(403)
    world.held = {WBTC: None, USDC: 5_000_000}
    got = world.read()
    assert amounts(got) == {"ETH": 1.0, "USDC": 5.0}
    assert got.unread == ["WBTC"]
    assert got.note == "Ethereum: could not read WBTC of main"


def test_a_healthy_scan_reports_nothing_and_asks_no_fallback(world):
    got = world.read()
    assert (got.unread, got.note) == ([], "")
    assert not [p for p in world.fake.paths() if p.startswith(("/rpc", "/routescan"))]


def test_a_zero_balance_from_blockscout_is_not_reported_as_unread(world):
    world.tokens = [{"token": wf.bs_token(WBTC, "WBTC", 8), "value": "0"}]
    got = world.read()
    assert (got.unread, got.note) == ([], "")
    assert amounts(got).get("WBTC", 0) == 0


def test_an_unvetted_token_without_a_value_is_not_reported(world):
    spam = "0x" + "11" * 20
    world.tokens = [{"token": wf.bs_token(spam, "FREE"), "value": None}]
    got = world.read()
    assert (got.unread, got.hidden) == ([], [])


def test_the_etherscan_style_clients_still_take_over_the_history(world):
    row = {"timeStamp": str(wf.NOW), "hash": "0x1", "from": "0x" + "22" * 20, "to": ME,
           "value": str(2 * 10**18), "tokenSymbol": "WBTC", "tokenDecimal": "18",
           "contractAddress": WBTC}
    world.broken["blockscout"] = wf.StatusError(403)
    world.broken["routescan"] = {"status": "1", "message": "OK", "result": [row]}
    moves = world.service.history(Chain.ETH)[wf.USER_ETH]
    assert [(m.symbol, m.delta) for m in moves] == [("ETH", 2.0), ("WBTC", 2.0)]


def test_a_failed_history_names_the_failure_and_not_the_missing_nodereal_key(world):
    world.broken = {"blockscout": wf.StatusError(403), "routescan": wf.StatusError(502)}
    with pytest.raises(TransportError, match="HTTP 502"):
        world.service.history(Chain.ETH)


def test_a_decoy_with_an_unexpected_answer_does_not_fail_or_mark_the_wallet(world):
    decoy = "0x" + "33" * 20
    world.store.set_decoys(Chain.ETH, True, 5)
    world.store.add_decoys(Chain.ETH, [{"address": decoy, "kind": "eoa"}])
    healthy = world.fake.route
    world.fake.route = lambda method, path, query, body: (
        "<html></html>" if decoy in path else healthy(method, path, query, body))
    got = world.read()
    assert (amounts(got), got.note) == ({"ETH": 1.0, "WBTC": 1.5}, "")


def test_a_token_that_is_not_held_is_not_reported_as_unread(world):
    world.broken["blockscout"] = wf.StatusError(403)
    world.held = {WBTC: 0, USDC: 0}
    got = world.read()
    assert (got.unread, got.note, amounts(got)) == ([], "", {"ETH": 1.0})


def test_blockscout_rows_without_a_value_or_decimals_are_not_dropped(world):
    usdc = {**wf.bs_token(USDC, "USDC"), "decimals": None}
    world.tokens = [{"token": wf.bs_token(WBTC, "WBTC", 8), "value": None},
                    {"token": usdc, "value": "5000000"}]
    got = world.read()
    assert got.unread == ["WBTC"]
    assert amounts(got) == {"ETH": 1.0, "USDC": 5.0}  # the decimals come from the vetted list


@pytest.mark.parametrize("answer", [
    {"jsonrpc": "2.0", "id": 1, "result": "0x"}, {"jsonrpc": "2.0", "id": 1, "result": None},
    {"jsonrpc": "2.0", "id": 1}])
def test_a_token_chunk_without_an_answer_fails_the_client(answer):
    client = EvmRpcClient(Chain.ETH, "http://x", tokens=[(WBTC, "WBTC", 8)])
    plan = client.balances(wf.USER_ETH)
    next(plan)
    plan.send({"result": "0x1"})
    with pytest.raises(UnavailableError):
        plan.send(answer)


def test_blockscout_without_a_token_list_fails_the_client():
    plan = BlockscoutClient(Chain.ETH, "http://x").balances(wf.USER_ETH)
    next(plan)
    plan.send({"coin_balance": "1"})
    with pytest.raises(UnavailableError):
        plan.send({"message": "try later"})


def test_a_missing_token_list_is_an_error_even_if_it_comes_back_during_the_scan(world):
    """The RPC client used to read the coin only, and the retry of the list hid that."""
    world.broken["blockscout"] = wf.StatusError(403)
    asked = []
    healthy = world.fake.route

    def route(method, path, query, body):
        if path == "/list":
            asked.append(path)
            if len(asked) == 1:
                raise wf.StatusError(503)
        return healthy(method, path, query, body)

    world.fake.route = route
    with pytest.raises(TransportError, match="HTTP 503"):
        world.read()
    assert amounts(world.read()) == {"ETH": 1.0, "WBTC": 1.5}


@pytest.mark.parametrize("answer", [{"tokens": []}, {}, "<html></html>"])
def test_an_empty_token_list_is_an_error_and_is_not_cached(world, answer):
    world.broken["list"] = answer
    with pytest.raises(TransportError, match="no tokens"):
        world.read()
    del world.broken["list"]
    assert "WBTC" in amounts(world.read())


def test_an_empty_list_in_the_cache_is_fetched_again(world):
    path = world.lists.cache / "tokens-uniswap.json"
    path.parent.mkdir(parents=True)
    path.write_text(json.dumps({"time": 1000.0, "tokens": []}), encoding="utf-8")
    assert "WBTC" in amounts(world.read())


def test_a_client_that_cannot_do_it_does_not_hide_the_failure_of_another():
    class Failing(Runner):
        def batch(self, client, op, addresses, users):
            if client.name == "public RPC":
                raise UnavailableError("RPC error: overloaded")
            next(getattr(client, op)(addresses[0]))

    clients = build_clients(Chain.BSC, {"etherscan": "k"})
    with pytest.raises(UnavailableError, match="overloaded"):
        Explorers(clients, Failing(None)).batch("balances", [wf.USER_ETH], {wf.USER_ETH})


def test_an_unsupported_call_is_the_error_when_nothing_else_failed():
    clients = build_clients(Chain.ETH)[1:2]  # Routescan alone
    with pytest.raises(UnavailableError, match="cannot read balances"):
        Explorers(clients, Runner(None)).batch("balances", [wf.USER_ETH], {wf.USER_ETH})
