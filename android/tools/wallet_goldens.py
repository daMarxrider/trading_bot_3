# SPDX-License-Identifier: GPL-3.0-or-later
"""Golden values for the Android wallet clients (#312), computed by the desktop clients.

Run from the repository root with the desktop venv:

    PYTHONPATH=$PWD/src:$PWD .venv/bin/python android/tools/wallet_goldens.py

Each case is a client, an operation and the canned answers the explorer gives per request route
(in order); the expected result is what the Python client makes of them. ``WalletParityTest``
feeds the same answers to the Kotlin client and must get the same result. Only public
documentation addresses are used.
"""

from __future__ import annotations

import json
from pathlib import Path

from tests import wallets_fakes as wf
from tradebot.wallets.clients.cardano import KoiosClient
from tradebot.wallets.clients.esplora import EsploraClient
from tradebot.wallets.clients.evm import BlockscoutClient, EtherscanClient, EvmRpcClient
from tradebot.wallets.clients.solana import SolanaClient
from tradebot.wallets.clients.tron import TronGridClient
from tradebot.wallets.core import SYNC, Chain, Holding, Transfer, b58check

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "composeApp/src/commonTest/resources/wallets/golden.json"
ME = wf.USER_ETH.lower()
OTHER = "0x" + "22" * 20
USDC = "0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48"


def drive(plan, answers: dict[str, list]):
    queue = {k: list(v) for k, v in answers.items()}
    req = next(plan)
    try:
        while True:
            reply = None if req is SYNC else queue[req.route].pop(0)
            req = plan.send(reply)
    except StopIteration as stop:
        return stop.value


def shown(result):
    out = []
    for r in result:
        if isinstance(r, Holding):
            out.append([r.symbol, round(r.amount, 9), r.contract])
        elif isinstance(r, Transfer):
            out.append([r.symbol, round(r.delta, 9), r.time, r.txid, r.contract])
        else:
            out.append(r)
    return out


def case(name, client, op, address, answers):
    kind = type(client).__name__
    result = drive(getattr(client, op)(address), answers)
    return {"name": name, "client": kind, "op": op, "address": address, "answers": answers,
            "expected": shown(result)}


def main() -> None:
    cases = []
    user = wf.USER_BTC
    txs = [wf.btc_tx("t2", wf.NOW - 5 * wf.DAY, [("bc1qother", 50_000), (user, 100_000)],
                     ins=[(user, 150_000)]),
           wf.btc_tx("t1", wf.NOW - 10 * wf.DAY, [(user, 150_000)])]
    stats = {"address": user, "mempool_stats": {"funded_txo_sum": 0, "spent_txo_sum": 0},
             "chain_stats": {"funded_txo_sum": 250_000, "spent_txo_sum": 150_000, "tx_count": 2}}
    esplora = EsploraClient(Chain.BTC, "http://x")
    cases.append(case("bitcoin balance", esplora, "balances", user,
                      {"/address/{addr}": [stats]}))
    cases.append(case("bitcoin history", esplora, "history", user,
                      {"/address/{addr}/txs": [txs]}))

    usdc = wf.bs_token(USDC, "USDC", 6)
    bs = BlockscoutClient(Chain.ETH, "http://x")
    cases.append(case("blockscout balances", bs, "balances", wf.USER_ETH, {
        "/addresses/{addr}": [{"coin_balance": str(2 * 10**18)}],
        "/addresses/{addr}/token-balances": [[{"token": usdc, "value": "5000000"},
                                              {"token": wf.bs_token("0x" + "11" * 20, "FREE"),
                                               "value": "1"}]]}))
    pages_tx = [{"items": [wf.bs_tx("0x1", wf.NOW - wf.DAY, ("0x" + "22" * 20, ME), 3 * 10**18)],
                 "next_page_params": {"page_no": 1}},
                {"items": [wf.bs_tx("0x2", wf.NOW - 2 * wf.DAY, (ME, OTHER), 10**18, fee=10**15)]}]
    pages_tr = [{"items": [wf.bs_transfer("0x3", wf.NOW, (OTHER, ME), 2_000_000, usdc)]}]
    cases.append(case("blockscout history", bs, "history", wf.USER_ETH, {
        "/addresses/{addr}/transactions": pages_tx, "/addresses/{addr}/token-transfers": pages_tr}))

    ether = EtherscanClient(Chain.ETH, "http://x", key="k", chain_id=1)
    row = {"timeStamp": str(wf.NOW), "hash": "0x1", "from": ME, "to": OTHER, "value": "10",
           "isError": "1", "gasUsed": "21000", "gasPrice": "1000000000"}
    tok = {"timeStamp": str(wf.NOW), "hash": "0x2", "from": OTHER, "to": ME, "value": "2500000",
           "tokenDecimal": "6", "tokenSymbol": "USDC", "contractAddress": USDC}
    ok = {"status": "1", "message": "OK"}
    cases.append(case("etherscan history", ether, "history", wf.USER_ETH, {
        "etherscan:txlist": [{**ok, "result": [row]}],
        "etherscan:tokentx": [{**ok, "result": [tok]}]}))

    me = wf.USER_TRX
    hexme = b58check(me).hex()
    other = "41" + "22" * 20
    ret = [{"contractRet": "SUCCESS", "fee": 0}]
    tx = {"txID": "tx1", "block_timestamp": wf.NOW * 1000, "ret": ret,
          "raw_data": {"contract": [{"type": "TransferContract", "parameter": {"value": {
              "owner_address": other, "to_address": hexme, "amount": 2_000_000}}}]}}
    trc20 = {"transaction_id": "tx2", "block_timestamp": wf.NOW * 1000, "from": me, "to": "Tx",
             "value": "1500000", "token_info": {"symbol": "USDT", "decimals": 6, "address": "TC"}}
    tron = TronGridClient(Chain.TRX, "http://x", "k", node="http://n")
    cases.append(case("tron history", tron, "history", me, {
        "/v1/accounts/{addr}/transactions": [{"data": [tx], "meta": {}}],
        "/v1/accounts/{addr}/transactions/trc20": [{"data": [trc20], "meta": {}}]}))

    stake = wf.USER_ADA
    asset = {"policy_id": "ab" * 28, "asset_name": b"MIN".hex(), "fingerprint": "asset1x",
             "decimals": 6, "quantity": "2500000"}
    ktx = {"tx_hash": "h1", "tx_timestamp": wf.NOW,
           "inputs": [{"stake_addr": "other", "value": "9"}],
           "outputs": [{"stake_addr": stake, "value": "7000000", "asset_list": [asset]},
                       {"stake_addr": "stake1new", "value": "1"}]}
    koios = KoiosClient(Chain.ADA, "http://x")
    cases.append(case("cardano history", koios, "history", stake, {
        "/account_txs": [[{"tx_hash": "h1"}]], "/tx_info": [[ktx]]}))

    sol = wf.USER_SOL
    stx = {"blockTime": wf.NOW,
           "meta": {"err": None, "preBalances": [5_000_000_000, 0],
                    "postBalances": [3_000_000_000, 1],
                    "preTokenBalances": [], "postTokenBalances": [
                        {"owner": sol, "mint": "MintA",
                         "uiTokenAmount": {"amount": "2500000", "decimals": 6}}]},
           "transaction": {"message": {"accountKeys": [{"pubkey": sol}, {"pubkey": "Other"}]}}}
    solana = SolanaClient(Chain.SOL, "http://x")
    cases.append(case("solana history", solana, "history", sol, {
        "rpc:getSignaturesForAddress": [{"result": [{"signature": "S1"}]}],
        "rpc:getTransaction": [{"result": stx}]}))

    rpc = EvmRpcClient(Chain.BSC, "http://x", tokens=[(USDC, "USDC", 6)])
    cases.append(case("evm rpc balances", rpc, "balances", wf.USER_ETH, {
        "rpc:eth_getBalance": [{"result": hex(10**18)}],
        "rpc:eth_call": [{"result": wf.encode_results([7_000_000])}]}))

    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(cases, indent=1, sort_keys=True) + "\n", encoding="utf-8")
    print(f"wrote {len(cases)} cases to {OUT}")


if __name__ == "__main__":
    main()
