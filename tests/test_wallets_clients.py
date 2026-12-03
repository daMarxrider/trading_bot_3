# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""The explorer clients parse the real answer shapes (served by local fakes) into balances,
transfers and decoy candidates (#312). No network."""

import pytest

from tradebot.wallets.clients.cardano import KoiosClient
from tradebot.wallets.clients.esplora import EsploraClient
from tradebot.wallets.clients.evm import (
    BlockscoutClient,
    EtherscanClient,
    EvmRpcClient,
    decode_balances,
    encode_balance_calls,
)
from tradebot.wallets.clients.solana import SolanaClient
from tradebot.wallets.clients.tron import TronGridClient
from tradebot.wallets.core import Chain, UnavailableError, b58check, b58check_encode
from tradebot.wallets.runner import Pacing, Runner, Transport

from . import wallets_fakes as wf

USDC = "0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48"
SPAM = "0x1111111111111111111111111111111111111111"
OTHER = "0x2222222222222222222222222222222222222222"
ME = wf.USER_ETH.lower()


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


@pytest.fixture
def run():
    runner = Runner(Transport(pacing=Pacing(sleep=lambda s: None)))
    return runner.one


def test_bitcoin_balance_history_and_candidates(serve, run):
    user, other = wf.USER_BTC, "bc1qother"
    txs = [wf.btc_tx("t2", wf.NOW - 5 * wf.DAY, [(other, 50_000), (user, 100_000)],
                     ins=[(user, 150_000)]),
           wf.btc_tx("t1", wf.NOW - 10 * wf.DAY, [(user, 150_000)])]
    accounts = {user: {"funded": 250_000, "spent": 150_000, "tx_count": 2, "txs": txs}}
    blocks = {"tip": "h1", "h1": {"prev": "h0", "txs": [
        wf.btc_tx("c", wf.NOW, [("miner", 1)]),
        wf.btc_tx("x", wf.NOW, [("bc1qnew", 9)], ins=[("src", 10)])]},
        "h0": {"prev": "h-1", "txs": [
            wf.btc_tx("y", wf.NOW - 600, [("bc1qold", 7)], ins=[("src", 8)])]}}
    fake = serve(wf.esplora(accounts, blocks))
    client = EsploraClient(Chain.BTC, fake.url)

    held = run(client, "balances", user)
    assert [(h.symbol, h.amount) for h in held] == [("BTC", 0.001)]
    moves = run(client, "history", user)
    assert [(t.txid, t.delta) for t in moves] == [("t2", -0.0005), ("t1", 0.0015)]
    assert [c.address for c in run(client, "candidates", 0)] == ["bc1qnew"]  # coinbase skipped
    assert [(c.address, c.kind) for c in run(client, "candidates", 1)] == [("bc1qold", "v0_p2wpkh")]
    probe = run(client, "probe", user)
    assert (probe.balance, probe.tx_count) == (0.001, 2)


def _token_rows():
    usdc, spam = wf.bs_token(USDC, "USDC", 6), wf.bs_token(SPAM, "FREE")
    return [{"token": usdc, "value": "5000000"}, {"token": spam, "value": "1"}]


def test_blockscout_balances_history_probe_and_candidates(serve, run):
    usdc = wf.bs_token(USDC, "USDC", 6)
    acct = {"balance": 2 * 10**18, "tokens": _token_rows(), "count": 7, "tagged": [],
            "txs": [[wf.bs_tx("0x1", wf.NOW - wf.DAY, (OTHER, ME), 3 * 10**18)],
                    [wf.bs_tx("0x2", wf.NOW - 2 * wf.DAY, (ME, OTHER), 10**18, fee=10**15)]],
            "transfers": [[wf.bs_transfer("0x3", wf.NOW, (OTHER, ME), 2_000_000, usdc)]]}
    recent = [wf.bs_tx("0xa", wf.NOW, (OTHER, ME), 1)]
    fake = serve(wf.blockscout({ME: acct}, recent))
    client = BlockscoutClient(Chain.ETH, fake.url)

    held = run(client, "balances", wf.USER_ETH)
    assert [(h.symbol, h.amount, h.contract) for h in held] == [
        ("ETH", 2.0, None), ("USDC", 5.0, USDC), ("FREE", 1e-18, SPAM)]
    moves = run(client, "history", wf.USER_ETH)
    assert [(t.symbol, round(t.delta, 6)) for t in moves] == [
        ("ETH", 3.0), ("ETH", -1.001), ("USDC", 2.0)]  # followed next_page_params, fee counted
    assert run(client, "probe", wf.USER_ETH).tx_count == 7
    assert [c.address for c in run(client, "candidates", 0)] == [OTHER]


def test_etherscan_style_history_counts_failed_transactions_as_fee_only(serve, run):
    row = {"timeStamp": str(wf.NOW), "hash": "0x1", "from": ME, "to": OTHER, "value": "10",
           "isError": "1", "gasUsed": "21000", "gasPrice": "1000000000"}
    tok = {"timeStamp": str(wf.NOW), "hash": "0x2", "from": OTHER, "to": ME, "value": "2500000",
           "tokenDecimal": "6", "tokenSymbol": "USDC", "contractAddress": USDC}
    fake = serve(wf.etherscan({"balance": "5", "txlist": [row], "tokentx": [tok]}))
    client = EtherscanClient(Chain.ETH, fake.url, key="k", chain_id=1)
    moves = run(client, "history", wf.USER_ETH)
    assert [(t.symbol, t.delta) for t in moves] == [("ETH", -21000e9 / 10**18), ("USDC", 2.5)]
    assert fake.hits[0][2]["apikey"] == "k" and fake.hits[0][2]["chainid"] == "1"
    with pytest.raises(UnavailableError):
        run(client, "probe", wf.USER_ETH)


def test_multicall_abi_round_trip():
    calls = [(USDC, "USDC", 6), (SPAM, "X", 18)]
    owner, tokens = wf.decode_calls(encode_balance_calls(calls, wf.USER_ETH))
    assert (owner, tokens) == (ME, [USDC, SPAM])
    assert decode_balances(wf.encode_results([5, None, 0])) == [5, None, 0]


def test_evm_rpc_balances_candidates_probe_and_keyed_history(serve, run):
    transfer = {"category": "external", "from": OTHER, "to": ME, "value": hex(3 * 10**18),
                "hash": "0x9", "blockTimeStamp": hex(wf.NOW)}
    world = {"balance": {ME: 10**18}, "tokens": {ME: {USDC: 7_000_000}}, "head": 100,
             "block": {"timestamp": hex(wf.NOW), "transactions": [{"from": OTHER}]},
             "code": {OTHER: "0x6080"}, "nonce": {ME: 12},
             "transfers": {ME: {"to": {"transfers": [transfer]}}}}
    fake = serve(wf.evm_rpc(world))
    tokens = [(USDC, "USDC", 6), (SPAM, "X", 18)]
    client = EvmRpcClient(Chain.BSC, fake.url, tokens=tokens)
    held = run(client, "balances", wf.USER_ETH)
    assert [(h.symbol, h.amount) for h in held] == [("BNB", 1.0), ("USDC", 7.0)]
    assert [(c.address, c.kind) for c in run(client, "candidates", 2)] == [(OTHER, "eoa")]
    assert run(client, "probe", OTHER).is_contract
    probe = run(client, "probe", wf.USER_ETH)
    assert (probe.tx_count, probe.is_contract) == (12, False)
    with pytest.raises(UnavailableError, match="NodeReal"):
        run(client, "history", wf.USER_ETH)
    keyed = EvmRpcClient(Chain.BSC, fake.url, history_base=fake.url)
    assert [(t.symbol, t.delta) for t in run(keyed, "history", wf.USER_ETH)] == [("BNB", 3.0)]


def _sol_tx(sig: str, me: str) -> dict:
    keys = [{"pubkey": me, "signer": True}, {"pubkey": "Other"}]
    meta = {"err": None, "preBalances": [5_000_000_000, 0], "postBalances": [3_000_000_000, 1],
            "preTokenBalances": [], "postTokenBalances": [
                {"owner": me, "mint": "MintA",
                 "uiTokenAmount": {"amount": "2500000", "decimals": 6}}]}
    return {"blockTime": wf.NOW, "meta": meta, "transaction": {"message": {"accountKeys": keys}}}


def test_solana_balances_history_candidates_and_probe(serve, run):
    me = wf.USER_SOL
    info = {"mint": "MintA", "tokenAmount": {"amount": "2500000", "decimals": 6}}
    block = {"blockTime": wf.NOW, "transactions": [
        {"meta": {"err": None}, "transaction": {"accountKeys": [{"pubkey": "Payer1"}]}},
        {"meta": {"err": {"x": 1}}, "transaction": {"accountKeys": [{"pubkey": "Payer2"}]}}]}
    world = {"balance": {me: 2_000_000_000}, "slot": 50, "block": block,
             "accounts": {me: {"TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA": [info]}},
             "sigs": {me: [{"signature": "S1"}]}, "txs": {"S1": _sol_tx("S1", me)},
             "owner": {"Prog": "BPFLoader"}}
    client = SolanaClient(Chain.SOL, serve(wf.solana(world)).url)
    assert [(h.symbol, h.amount) for h in run(client, "balances", me)] == [
        ("SOL", 2.0), ("MintA", 2.5)]
    assert [(t.symbol, t.delta) for t in run(client, "history", me)] == [
        ("SOL", -2.0), ("MintA", 2.5)]
    assert [c.address for c in run(client, "candidates", 0)] == ["Payer1"]  # failed tx skipped
    assert run(client, "probe", "Prog").is_contract and not run(client, "probe", me).is_contract


def test_tron_balances_history_probe_and_node_candidates(serve, run):
    me = wf.USER_TRX
    hexme = b58check(me).hex()
    other = "41" + "22" * 20
    ret = [{"contractRet": "SUCCESS", "fee": 0}]
    tx = {"txID": "tx1", "block_timestamp": wf.NOW * 1000, "ret": ret,
          "raw_data": {"contract": [{"type": "TransferContract", "parameter": {"value": {
              "owner_address": other, "to_address": hexme, "amount": 2_000_000}}}]}}
    trc20 = {"transaction_id": "tx2", "block_timestamp": wf.NOW * 1000, "from": me, "to": "Tx",
             "value": "1500000", "token_info": {"symbol": "USDT", "decimals": 6, "address": "TC"}}
    block = {"block_header": {"raw_data": {"timestamp": wf.NOW * 1000, "number": 9}},
             "transactions": [{"ret": [{"contractRet": "SUCCESS"}], "raw_data": {"contract": [
                 {"type": "TransferContract",
                  "parameter": {"value": {"owner_address": other}}}]}}]}
    world = {"accounts": {me: {"balance": 5_000_000, "trc20": [{"TC": "9000000"}, {"TZ": "0"}]}},
             "txs": {me: [[tx]]}, "trc20": {me: [[], [trc20]]}, "block": block}
    fake = serve(wf.trongrid(world))
    client = TronGridClient(Chain.TRX, fake.url, "key1", node=fake.url)
    held = run(client, "balances", me)
    assert [(h.symbol, h.amount, h.decimals) for h in held] == [
        ("TRX", 5.0, 6), ("TC", 9000000.0, None)]
    moves = run(client, "history", me)
    assert [(t.symbol, t.delta) for t in moves] == [("TRX", 2.0), ("USDT", -1.5)]
    assert run(client, "probe", me).balance == 5.0
    expected = b58check_encode(bytes.fromhex(other))  # the node answers hex
    assert [c.address for c in run(client, "candidates", 0)] == [expected]
    assert fake.hits[0][1].startswith("/v1/accounts/")


def test_cardano_balances_history_candidates_and_probe(serve, run):
    me = wf.USER_ADA
    asset = {"policy_id": "ab" * 28, "asset_name": b"MIN".hex(), "fingerprint": "asset1x",
             "decimals": 6, "quantity": "2500000"}
    tx = {"tx_hash": "h1", "tx_timestamp": wf.NOW,
          "inputs": [{"stake_addr": "other", "value": "9"}],
          "outputs": [{"stake_addr": me, "value": "7000000", "asset_list": [asset]},
                      {"stake_addr": "stake1new", "value": "1"}]}
    world = {"info": {me: {"total_balance": "7000000"}}, "assets": {me: [asset]},
             "txs": {me: [{"tx_hash": "h1"}]}, "tx_info": {"h1": tx},
             "blocks": [{"hash": "b1", "block_time": wf.NOW}], "block_txs": [{"tx_hash": "h1"}],
             "address_info": [{"stake_address": me}]}
    fake = serve(wf.koios(world))
    client = KoiosClient(Chain.ADA, fake.url)
    held = run(client, "balances", me)
    assert [(h.symbol, h.amount, h.contract) for h in held] == [
        ("ADA", 7.0, None), ("MIN", 2.5, asset["policy_id"] + b"MIN".hex())]
    assert [(t.symbol, t.delta) for t in run(client, "history", me)] == [("ADA", 7.0), ("MIN", 2.5)]
    assert {c.address for c in run(client, "candidates", 0)} == {me, "stake1new"}
    assert run(client, "probe", me).tx_count == 1
    assert run(client, "resolve_stake", "addr1xyz") == me
    batch = next(h for h in fake.hits if h[1].endswith("/tx_info"))[3]["_tx_hashes"]
    assert len(batch) == 8  # padded to one body size, whatever the number of transactions
