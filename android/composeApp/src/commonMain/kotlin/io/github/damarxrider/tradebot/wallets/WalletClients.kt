// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.pow
import kotlin.time.Instant

/*
 * The explorer clients, one per chain family (src/tradebot/wallets/clients/): each describes what it asks as a plan.
 * The tables below mirror core.EVM, clients.ENDPOINTS and clients.INTERVALS of the Python side, one entry per line, so
 * a test there can compare them. Tests point every endpoint at a fake through `endpoints`.
 */

class EvmSpec(val id: Int, val rpc: String, val blockscout: String?)

/** The EVM chains share one address and one client class; the one source of their endpoints. */
val EVM: Map<Chain, EvmSpec> = mapOf(
    Chain.ETH to EvmSpec(1, "https://ethereum-rpc.publicnode.com", "https://eth.blockscout.com/api/v2"),
    Chain.BSC to EvmSpec(56, "https://bsc-rpc.publicnode.com", null),
    Chain.POL to EvmSpec(137, "https://polygon-bor-rpc.publicnode.com", null),
    Chain.ARB to EvmSpec(42161, "https://arbitrum-one-rpc.publicnode.com", null),
    Chain.BASE to EvmSpec(8453, "https://base-rpc.publicnode.com", null),
    Chain.OP to EvmSpec(10, "https://optimism-rpc.publicnode.com", "https://explorer.optimism.io/api/v2"),
)

val ENDPOINTS: Map<String, String> = mapOf(
    "mempool" to "https://mempool.space/api",
    "blockstream" to "https://blockstream.info/api",
    "routescan" to "https://api.routescan.io/v2/network/mainnet/evm/1/etherscan/api",
    "etherscan" to "https://api.etherscan.io/v2/api",
    "nodereal" to "https://bsc-mainnet.nodereal.io/v1/{key}",
    "solana" to "https://api.mainnet.solana.com",
    "solana-publicnode" to "https://solana-rpc.publicnode.com",
    "trongrid" to "https://api.trongrid.io",
    "tron-node" to "https://tron-rpc.publicnode.com",
    "koios" to "https://api.koios.rest/api/v1",
)

/** Seconds between two requests to one host, below the documented limits. */
val INTERVALS: Map<String, Double> = mapOf(
    "mempool" to 1.0, "blockstream" to 1.0, "blockscout" to 0.5, "routescan" to 0.6,
    "etherscan" to 0.4, "rpc" to 0.2, "solana" to 0.3, "trongrid" to 2.7, "trongrid-key" to 0.6,
    "koios" to 0.3,
)

/** The optional keys the user can enter. */
val KEY_NAMES = listOf("etherscan", "nodereal", "trongrid")

/** Whose explorers is the user's key for, in words. */
val KEY_HELP = mapOf(
    "etherscan" to "Etherscan key (optional): a backup for Ethereum history, and for history on Polygon, Arbitrum and Base if your plan covers them.",
    "nodereal" to "NodeReal key (optional): the only way to read BNB Smart Chain history. Balances need no key.",
    "trongrid" to "TronGrid key (optional): without it Tron requests are slow, and so are Tron decoys.",
)

private fun evmClients(chain: Chain, keys: Map<String, String>, tokens: List<Triple<String, String, Int>>, url: Map<String, String>): List<ChainClient> {
    val spec = EVM.getValue(chain)
    val out = ArrayList<ChainClient>()
    spec.blockscout?.let { default ->
        out += BlockscoutClient(chain, url["${chain.value}-blockscout"] ?: default, interval = INTERVALS.getValue("blockscout"), name = "Blockscout")
    }
    if (chain == Chain.ETH) out += EtherscanClient(chain, url.getValue("routescan"), interval = INTERVALS.getValue("routescan"), name = "Routescan")
    val history = if (chain == Chain.BSC && !keys["nodereal"].isNullOrEmpty()) url.getValue("nodereal").replace("{key}", keys.getValue("nodereal")) else ""
    out += EvmRpcClient(chain, url["${chain.value}-rpc"] ?: spec.rpc, tokens, history, interval = INTERVALS.getValue("rpc"))
    keys["etherscan"]?.takeIf { it.isNotEmpty() }?.let {
        out += EtherscanClient(chain, url.getValue("etherscan"), it, INTERVALS.getValue("etherscan"), chainId = spec.id)
    }
    return out
}

/**
 * The clients of [chain] in the order they are tried: keyless ones first, key-based ones only when the user entered a
 * key, a public RPC node last. [tokens] are the vetted (contract, symbol, decimals) the EVM RPC client reads.
 */
fun buildClients(
    chain: Chain,
    keys: Map<String, String> = emptyMap(),
    tokens: List<Triple<String, String, Int>> = emptyList(),
    endpoints: Map<String, String> = emptyMap(),
): List<ChainClient> {
    val url = ENDPOINTS + endpoints
    return when {
        chain.isEvm -> evmClients(chain, keys, tokens, url)
        chain == Chain.BTC -> listOf(
            EsploraClient(chain, url.getValue("mempool"), interval = INTERVALS.getValue("mempool"), name = "mempool.space"),
            EsploraClient(chain, url.getValue("blockstream"), interval = INTERVALS.getValue("blockstream"), name = "blockstream.info"),
        )
        chain == Chain.SOL -> listOf(
            SolanaClient(chain, url.getValue("solana"), interval = INTERVALS.getValue("solana"), name = "Solana RPC"),
            SolanaClient(chain, url.getValue("solana-publicnode"), interval = INTERVALS.getValue("solana"), name = "PublicNode"),
        )
        chain == Chain.TRX -> {
            val key = keys["trongrid"].orEmpty()
            listOf(TronGridClient(chain, url.getValue("trongrid"), key, INTERVALS.getValue(if (key.isNotEmpty()) "trongrid-key" else "trongrid"), node = url.getValue("tron-node")))
        }
        else -> listOf(KoiosClient(chain, url.getValue("koios"), interval = INTERVALS.getValue("koios"), name = "Koios"))
    }
}

private fun JsonElement?.long() = amt().toLong()

// ---------------------------------------------------------------- Bitcoin (Esplora)

private const val SAT = 1e8
private const val BTC_PAGE = 25
private const val BTC_MAX_PAGES = 8

class EsploraClient(chain: Chain, base: String, interval: Double = 1.0, name: String = "explorer") : ChainClient(chain, base, "", interval, name) {
    private fun get(route: String, address: String = "", vararg fill: Pair<String, String>): Request {
        var path = route.replace("{addr}", address)
        for ((k, v) in fill) path = path.replace("{$k}", v)
        return Request("GET", base + path, route)
    }

    /** Satoshi the address gained (+) or lost (-) in [tx]. */
    private fun netFlow(tx: JsonElement, address: String): Double {
        val got = tx.at("vout").items().filter { it.at("scriptpubkey_address").text() == address }.sumOf { it.at("value").amt() }
        val spent = tx.at("vin").items().filter { it.at("prevout").at("scriptpubkey_address").text() == address }.sumOf { it.at("prevout").at("value").amt() }
        return got - spent
    }

    private fun balanceSat(stats: JsonElement): Double =
        listOf("chain_stats", "mempool_stats").sumOf { stats.at(it).at("funded_txo_sum").amt() - stats.at(it).at("spent_txo_sum").amt() }

    override fun balances(address: String): Plan<List<Holding>> = Plan {
        val stats = ask(get("/address/{addr}", address))
        listOf(Holding("BTC", balanceSat(stats), 8))
    }

    override fun history(address: String): Plan<List<Transfer>> = Plan {
        val txs = ArrayList<JsonElement>()
        var req = get("/address/{addr}/txs", address)
        for (i in 0 until BTC_MAX_PAGES) {
            val page = ask(req)
            val confirmed = page.items().filter { it.at("status").at("confirmed").truthy() }
            txs += confirmed
            if (confirmed.size < BTC_PAGE) break
            req = get("/address/{addr}/txs/chain/{last}", address, "last" to confirmed.last().at("txid").text().orEmpty())
        }
        txs.filter { netFlow(it, address) != 0.0 }.map {
            Transfer(it.at("status").at("block_time").long(), "BTC", netFlow(it, address) / SAT, it.at("txid").text().orEmpty())
        }
    }

    override fun candidates(depth: Int): Plan<List<Candidate>> = Plan {
        var block = ask(get("/blocks/tip/hash")).text().orEmpty().trim()
        repeat(depth) {
            val info = ask(get("/block/{h}", "", "h" to block))
            block = info.at("previousblockhash").text().orEmpty()
        }
        val txs = ask(get("/block/{h}/txs/{start}", "", "h" to block, "start" to "0"))
        txs.items().filter { !it.at("vin").at(0).at("is_coinbase").truthy() }.flatMap { t ->
            t.at("vout").items().filter { it.at("scriptpubkey_address") != null }.map {
                Candidate(it.at("scriptpubkey_address").text()!!, it.at("scriptpubkey_type").text().orEmpty(), t.at("status").at("block_time").long())
            }
        }
    }

    override fun probe(address: String): Plan<Probe> = Plan {
        val stats = ask(get("/address/{addr}", address))
        Probe(balanceSat(stats) / SAT, stats.at("chain_stats").at("tx_count").amt().toInt())
    }
}

// ---------------------------------------------------------------- Solana

private const val LAMPORTS = 1e9
private const val SYSTEM_PROGRAM = "11111111111111111111111111111111"
private val TOKEN_PROGRAMS = listOf("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA", "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")
private const val SOL_MAX_TXS = 50
/** getBlock needs this: version 0 fails since transactions of version 1 exist (error -32015). */
private const val MAX_TX_VERSION = 1
private const val SKIPPED_SLOTS = 5

private fun rpc(base: String, method: String, vararg params: JsonElement) =
    Request("POST", base, "rpc:$method", json = rpcBody(method, jsonArrayOf(*params)))

private fun solOk(answer: JsonElement): JsonElement {
    answer.at("error")?.takeIf { it.truthy() }?.let { throw UnavailableException("Solana RPC: ${it.at("message").text()}") }
    return answer.at("result") ?: JsonNull
}

class SolanaClient(chain: Chain, base: String, interval: Double = 1.0, name: String = "explorer") : ChainClient(chain, base, "", interval, name) {
    private fun txMoves(tx: JsonElement, address: String, sig: String): List<Transfer> {
        val meta = tx.at("meta")
        if (meta.at("err").truthy()) return emptyList()
        val keys = tx.at("transaction").at("message").at("accountKeys").items().map { it.at("pubkey").text() ?: it.text().orEmpty() }
        val time = tx.at("blockTime").long()
        val out = ArrayList<Transfer>()
        val i = keys.indexOf(address)
        if (i >= 0) out += Transfer(time, "SOL", (meta.at("postBalances").at(i).amt() - meta.at("preBalances").at(i).amt()) / LAMPORTS, sig)
        out += tokenMoves(time, meta, address, sig)
        return out.filter { it.delta != 0.0 }
    }

    private fun tokenMoves(time: Long, meta: JsonElement?, address: String, sig: String): List<Transfer> {
        val totals = LinkedHashMap<String, Double>()
        for ((sign, rows) in listOf(1 to meta.at("postTokenBalances").items(), -1 to meta.at("preTokenBalances").items())) {
            for (row in rows) {
                if (row.at("owner").text() != address) continue
                val amt = row.at("uiTokenAmount")
                val mint = row.at("mint").text().orEmpty()
                totals[mint] = (totals[mint] ?: 0.0) + sign * (amt.at("amount").amt() / 10.0.pow(amt.at("decimals").amt().toInt()))
            }
        }
        return totals.map { (mint, delta) -> Transfer(time, mint, delta, sig, mint) }
    }

    override fun balances(address: String): Plan<List<Holding>> = Plan {
        val lamports = solOk(ask(rpc(base, "getBalance", s(address)))).at("value").amt()
        val out = arrayListOf(Holding("SOL", lamports, 9))
        val mints = LinkedHashMap<String, Pair<Double, Int>>()
        for (program in TOKEN_PROGRAMS) {
            val accounts = solOk(
                ask(rpc(base, "getTokenAccountsByOwner", s(address), jsonObjectOf("programId" to s(program)), jsonObjectOf("encoding" to s("jsonParsed")))),
            ).at("value").items()
            for (acc in accounts) {
                val info = acc.at("account").at("data").at("parsed").at("info")
                val mint = info.at("mint").text().orEmpty()
                val (raw, dec) = mints[mint] ?: (0.0 to info.at("tokenAmount").at("decimals").amt().toInt())
                mints[mint] = (raw + info.at("tokenAmount").at("amount").amt()) to dec
            }
        }
        out += mints.filter { it.value.first != 0.0 }.map { (mint, v) -> Holding(mint, v.first, v.second, mint) }
        out
    }

    override fun history(address: String): Plan<List<Transfer>> = Plan {
        val sigs = solOk(ask(rpc(base, "getSignaturesForAddress", s(address), jsonObjectOf("limit" to n(SOL_MAX_TXS))))).items()
        sync()
        val out = ArrayList<Transfer>()
        for (item in sigs) {
            val sig = item.at("signature").text().orEmpty()
            val tx = solOk(
                ask(rpc(base, "getTransaction", s(sig), jsonObjectOf("encoding" to s("jsonParsed"), "maxSupportedTransactionVersion" to n(MAX_TX_VERSION)))),
            )
            if (tx.truthy()) out += txMoves(tx, address, sig)
        }
        out
    }

    override fun candidates(depth: Int): Plan<List<Candidate>> = Plan {
        var slot = solOk(ask(rpc(base, "getSlot", jsonObjectOf("commitment" to s("finalized"))))).long() - depth
        val options = jsonObjectOf("transactionDetails" to s("accounts"), "rewards" to JsonPrimitive(false), "maxSupportedTransactionVersion" to n(MAX_TX_VERSION))
        var answer: JsonElement = JsonNull
        for (i in 0 until SKIPPED_SLOTS) { // a slot can have no block
            answer = ask(rpc(base, "getBlock", n(slot), options))
            if (!answer.at("error").truthy()) break
            slot -= 1
        }
        val block = solOk(answer)
        block.at("transactions").items().filter { !it.at("meta").at("err").truthy() }.map {
            Candidate(it.at("transaction").at("accountKeys").at(0).at("pubkey").text().orEmpty(), "system", block.at("blockTime").long())
        }
    }

    override fun probe(address: String): Plan<Probe> = Plan {
        val lamports = solOk(ask(rpc(base, "getBalance", s(address)))).at("value").amt()
        val info = solOk(ask(rpc(base, "getAccountInfo", s(address), jsonObjectOf("encoding" to s("base64")))))
        val sigs = solOk(ask(rpc(base, "getSignaturesForAddress", s(address), jsonObjectOf("limit" to n(100))))).items()
        val owner = info.at("value").at("owner").text()
        Probe(lamports / LAMPORTS, sigs.size, isContract = owner != SYSTEM_PROGRAM)
    }
}

// ---------------------------------------------------------------- Tron

private const val SUN = 1e6
private const val TRON_MAX_PAGES = 2
private const val TRON_PAGE = "50"

/** A node answers hex (`41...`) even when asked for `visible`; Base58 passes through. */
internal fun tronBase58(address: String): String =
    if (address.length == 42 && address.startsWith("41")) b58checkEncode(ByteArray(21) { address.substring(it * 2, it * 2 + 2).toInt(16).toByte() }) else address

class TronGridClient(chain: Chain, base: String, key: String, interval: Double, val node: String = "") : ChainClient(chain, base, key, interval, "TronGrid") {
    private fun get(route: String, address: String, params: List<Pair<String, String>> = emptyList()): Request {
        val head = if (key.isNotEmpty()) listOf("TRON-PRO-API-KEY" to key) else emptyList()
        return Request("GET", base + route.replace("{addr}", address), route, params, headers = head)
    }

    private fun transferMoves(tx: JsonElement, me: String): List<Transfer> {
        val contract = tx.at("raw_data").at("contract").at(0)
        val ok = tx.at("ret").at(0).at("contractRet").text() == "SUCCESS"
        val value = contract.at("parameter").at("value")
        val sender = tronBase58(value.at("owner_address").text().orEmpty())
        val fee = if (sender == me) tx.at("ret").at(0).at("fee").amt() else 0.0
        var amount = 0.0
        if (contract.at("type").text() == "TransferContract" && ok) {
            val v = value.at("amount").amt()
            amount = (if (tronBase58(value.at("to_address").text().orEmpty()) == me) v else 0.0) - (if (sender == me) v else 0.0)
        }
        val delta = (amount - fee) / SUN
        return if (delta != 0.0) listOf(Transfer(tx.at("block_timestamp").long() / 1000, "TRX", delta, tx.at("txID").text().orEmpty())) else emptyList()
    }

    private fun trc20Move(item: JsonElement, me: String): Transfer {
        val info = item.at("token_info")
        val amount = item.at("value").amt() / 10.0.pow(info.at("decimals").amt().toInt())
        val delta = (if (item.at("to").text() == me) amount else 0.0) - (if (item.at("from").text() == me) amount else 0.0)
        return Transfer(item.at("block_timestamp").long() / 1000, info.at("symbol").text().orEmpty(), delta, item.at("transaction_id").text().orEmpty(), info.at("address").text())
    }

    override fun balances(address: String): Plan<List<Holding>> = Plan {
        val answer = ask(get("/v1/accounts/{addr}", address))
        val data = answer.at("data").at(0)
        val out = arrayListOf(Holding("TRX", data.at("balance").amt(), 6))
        for (entry in data.at("trc20").items()) {
            for ((contract, raw) in (entry as? JsonObject).orEmpty()) {
                if (raw.amt() != 0.0) out += Holding(contract, raw.amt(), null, contract)
            }
        }
        out
    }

    private suspend fun PlanScope.pages(route: String, address: String): List<JsonElement> {
        val rows = ArrayList<JsonElement>()
        var params = listOf("limit" to TRON_PAGE, "only_confirmed" to "true")
        for (i in 0 until TRON_MAX_PAGES) {
            val page = ask(get(route, address, params))
            rows += page.at("data").items()
            val finger = page.at("meta").at("fingerprint").text()
            if (finger.isNullOrEmpty()) break
            params = listOf("limit" to TRON_PAGE, "only_confirmed" to "true", "fingerprint" to finger)
        }
        return rows
    }

    override fun history(address: String): Plan<List<Transfer>> = Plan {
        val out = ArrayList<Transfer>()
        for (tx in pages("/v1/accounts/{addr}/transactions", address)) out += transferMoves(tx, address)
        sync()
        for (item in pages("/v1/accounts/{addr}/transactions/trc20", address)) out += trc20Move(item, address)
        out.filter { it.delta != 0.0 }
    }

    override fun candidates(depth: Int): Plan<List<Candidate>> = Plan {
        val body = jsonObjectOf("visible" to JsonPrimitive(true))
        var block = ask(Request("POST", "$node/wallet/getnowblock", "/wallet/getnowblock", json = body))
        if (depth > 0) {
            val number = block.at("block_header").at("raw_data").at("number").long() - depth
            block = ask(Request("POST", "$node/wallet/getblockbynum", "/wallet/getblockbynum", json = jsonObjectOf("num" to n(number), "visible" to JsonPrimitive(true))))
        }
        val whenSeen = block.at("block_header").at("raw_data").at("timestamp").long() / 1000
        block.at("transactions").items().mapNotNull { tx ->
            val contract = tx.at("raw_data").at("contract").at(0)
            if (contract.at("type").text() == "TransferContract" && tx.at("ret").at(0).at("contractRet").text() == "SUCCESS") {
                Candidate(tronBase58(contract.at("parameter").at("value").at("owner_address").text().orEmpty()), "account", whenSeen)
            } else null
        }
    }

    override fun probe(address: String): Plan<Probe> = Plan {
        val answer = ask(get("/v1/accounts/{addr}", address))
        val data = answer.at("data").at(0)
        val txs = ask(get("/v1/accounts/{addr}/transactions", address, listOf("limit" to "200")))
        Probe(data.at("balance").amt() / SUN, txs.at("data").items().size, isContract = data.at("type").text() == "Contract")
    }
}

// ---------------------------------------------------------------- Cardano (Koios)

private const val LOVELACE = 1e6
/** Hashes per tx_info call (the public tier limits a body to 1 kB). */
private const val KOIOS_BATCH = 8
private const val ADA_MAX_TXS = 40

internal fun assetSymbol(nameHex: String, fallback: String): String {
    if (nameHex.isEmpty() || nameHex.length % 2 != 0) return fallback
    val text = try {
        nameHex.chunked(2).map { it.toInt(16) }.also { b -> if (b.any { it !in 0x20..0x7e }) return fallback }.map { it.toChar() }.joinToString("")
    } catch (_: NumberFormatException) {
        return fallback
    }
    return text
}

private fun unit(asset: JsonElement) = asset.at("policy_id").text().orEmpty() + asset.at("asset_name").text().orEmpty()

internal fun koiosTxMoves(tx: JsonElement, stake: String): List<Transfer> {
    val totals = LinkedHashMap<Pair<String, String?>, Double>()
    fun add(side: JsonElement?, sign: Int) {
        for (io in side.items()) {
            if (io.at("stake_addr").text() != stake) continue
            val ada = "ADA" to null
            totals[ada] = (totals[ada] ?: 0.0) + sign * io.at("value").amt() / LOVELACE
            for (a in io.at("asset_list").items()) {
                val size = a.at("quantity").amt() / 10.0.pow(a.at("decimals").amt().toInt())
                val k = assetSymbol(a.at("asset_name").text().orEmpty(), a.at("policy_id").text().orEmpty().take(8)) to unit(a)
                totals[k] = (totals[k] ?: 0.0) + sign * size
            }
        }
    }
    add(tx.at("outputs"), 1)
    add(tx.at("inputs"), -1)
    return totals.filter { it.value != 0.0 }.map { (k, d) -> Transfer(tx.at("tx_timestamp").long(), k.first, d, tx.at("tx_hash").text().orEmpty(), k.second) }
}

private fun <T> List<T>.padded(size: Int): List<T> = if (isEmpty()) this else generateSequence { this }.flatten().take(size).toList()

class KoiosClient(chain: Chain, base: String, interval: Double = 1.0, name: String = "explorer") : ChainClient(chain, base, "", interval, name) {
    private fun post(route: String, body: JsonElement, params: List<Pair<String, String>> = emptyList()) =
        Request("POST", base + route, route, params, json = body)

    override fun resolveStake(address: String): Plan<String> = Plan {
        val rows = ask(post("/address_info", jsonObjectOf("_addresses" to jsonArrayOf(s(address)))))
        rows.at(0).at("stake_address").text() ?: throw WalletException("this address has no stake address, so it cannot be watched")
    }

    override fun balances(address: String): Plan<List<Holding>> = Plan {
        val info = ask(post("/account_info", jsonObjectOf("_stake_addresses" to jsonArrayOf(s(address)))))
        val out = arrayListOf(Holding("ADA", info.at(0).at("total_balance").amt(), 6))
        val rows = ask(post("/account_assets", jsonObjectOf("_stake_addresses" to jsonArrayOf(s(address)))))
        for (a in rows.at(0).at("asset_list").items()) {
            val raw = a.at("quantity").amt()
            if (raw != 0.0) {
                out += Holding(assetSymbol(a.at("asset_name").text().orEmpty(), a.at("fingerprint").text().orEmpty()), raw, a.at("decimals").amt().toInt(), unit(a))
            }
        }
        out
    }

    override fun history(address: String): Plan<List<Transfer>> = Plan {
        val txs = ask(post("/account_txs", jsonObjectOf("_stake_address" to s(address)), listOf("limit" to ADA_MAX_TXS.toString())))
        val hashes = txs.items().map { it.at("tx_hash").text().orEmpty() }
        sync()
        val out = ArrayList<Transfer>()
        for (i in hashes.indices step KOIOS_BATCH) {
            val batch = hashes.subList(i, minOf(i + KOIOS_BATCH, hashes.size)).padded(KOIOS_BATCH) // a full batch, so every body has one size
            val infos = ask(post("/tx_info", jsonObjectOf("_tx_hashes" to JsonArrayOf(batch))))
            for (tx in infos.items().associateBy { it.at("tx_hash").text() }.values) out += koiosTxMoves(tx, address)
        }
        out
    }

    override fun candidates(depth: Int): Plan<List<Candidate>> = Plan {
        val params = listOf("tx_count" to "gt.0", "limit" to "1", "offset" to depth.toString(), "select" to "hash,block_time")
        val block = ask(Request("GET", "$base/blocks", "/blocks", params)).at(0)
        val txs = ask(post("/block_txs", jsonObjectOf("_block_hashes" to jsonArrayOf(block.at("hash")!!))))
        val hashes = txs.items().map { it.at("tx_hash").text().orEmpty() }.take(KOIOS_BATCH).padded(KOIOS_BATCH)
        val infos = ask(post("/tx_info", jsonObjectOf("_tx_hashes" to JsonArrayOf(hashes))))
        infos.items().flatMap { tx ->
            tx.at("outputs").items().filter { it.at("stake_addr") != null }.map { Candidate(it.at("stake_addr").text()!!, "stake", block.at("block_time").long()) }
        }
    }

    override fun probe(address: String): Plan<Probe> = Plan {
        val info = ask(post("/account_info", jsonObjectOf("_stake_addresses" to jsonArrayOf(s(address)))))
        val txs = ask(post("/account_txs", jsonObjectOf("_stake_address" to s(address)), listOf("limit" to "100")))
        Probe(info.at(0).at("total_balance").amt() / LOVELACE, txs.items().size)
    }
}

@Suppress("FunctionName")
private fun JsonArrayOf(items: List<String>) = kotlinx.serialization.json.JsonArray(items.map { JsonPrimitive(it) })

// ---------------------------------------------------------------- the EVM chains

private const val AGGREGATE3 = "82ad56cb"
private const val BALANCE_OF = "70a08231"
private const val WEI = 1e18
private const val EVM_MAX_PAGES = 4
/** Tokens per Multicall3 call. */
private const val CHUNK = 150

private fun word(v: Int) = v.toString(16).padStart(64, '0')

/** `aggregate3` calldata asking every token's `balanceOf(owner)` in one `eth_call`. */
fun encodeBalanceCalls(tokens: List<Triple<String, String, Int>>, owner: String): String {
    val inner = BALANCE_OF + owner.lowercase().removePrefix("0x").padStart(64, '0')
    val size = 32 * 3 + 32 + 64 // target, allowFailure, offset, length, padded data
    val n = tokens.size
    val head = word(32) + word(n) + (0 until n).joinToString("") { word(n * 32 + it * size) }
    val body = tokens.joinToString("") { t ->
        t.first.lowercase().removePrefix("0x").padStart(64, '0') + word(1) + word(96) + word(inner.length / 2) + inner.padEnd(128, '0')
    }
    return "0x$AGGREGATE3$head$body"
}

/** The `balanceOf` of each call of an `aggregate3` answer, null where the call failed. */
fun decodeBalances(result: String): List<Double?> {
    val raw = result.removePrefix("0x")
    fun w(at: Int) = raw.substring(at * 2, minOf(at * 2 + 64, raw.length))
    fun i(at: Int) = hexToDouble(w(at)).toInt()
    val base = i(0)
    return (0 until i(base)).map { k ->
        val item = base + 32 + i(base + 32 + k * 32)
        val dataAt = item + i(item + 32)
        val ok = i(item)
        val size = i(dataAt)
        if (ok != 0 && size >= 32) hexToDouble(w(dataAt + 32)) else null
    }
}

private fun evmResult(answer: JsonElement): JsonElement {
    answer.at("error")?.takeIf { it.truthy() }?.let { throw UnavailableException("RPC error: ${it.at("message").text() ?: it}") }
    return answer.at("result") ?: throw UnavailableException("RPC error: an answer without a result")
}

/**
 * Public JSON-RPC: native balance, vetted-token balances through Multicall3, recent senders for decoys. History only
 * through NodeReal's `nr_getAssetTransfers` and only with a key ([historyBase] carries it).
 */
class EvmRpcClient(
    chain: Chain,
    base: String,
    private val tokens: List<Triple<String, String, Int>> = emptyList(),
    private val historyBase: String = "",
    interval: Double = 1.0,
    name: String = "public RPC",
) : ChainClient(chain, base, "", interval, name) {
    override fun balances(address: String): Plan<List<Holding>> = Plan {
        val native = evmResult(ask(rpc(base, "eth_getBalance", s(address), s("latest")))).amt()
        val out = arrayListOf(Holding(chain.native, native, 18))
        for (i in tokens.indices step CHUNK) {
            val chunk = tokens.subList(i, minOf(i + CHUNK, tokens.size))
            val call = jsonObjectOf("to" to s(MULTICALL3), "data" to s(encodeBalanceCalls(chunk, address)))
            val raw = evmResult(ask(rpc(base, "eth_call", call, s("latest")))).text().orEmpty()
            val amounts = decodeBalances(raw)
            if (amounts.size != chunk.size) throw UnavailableException("RPC error: ${amounts.size} of ${chunk.size} token balances answered")
            chunk.zip(amounts).forEach { (t, amount) ->
                // null: the call failed, not the same as holding none
                if (amount != 0.0) out += Holding(t.second, amount ?: 0.0, t.third, t.first.lowercase(), unread = amount == null)
            }
        }
        out
    }

    override fun history(address: String): Plan<List<Transfer>> = Plan {
        if (historyBase.isEmpty()) throw UnavailableException("history on this chain needs a NodeReal key")
        val moves = ArrayList<Transfer>()
        for (side in listOf("toAddress", "fromAddress")) {
            val spec = jsonObjectOf(
                "category" to jsonArrayOf(s("external"), s("internal"), s("20")), side to s(address), "order" to s("desc"), "maxCount" to s("0x64"),
            )
            val answer = evmResult(ask(rpc(historyBase, "nr_getAssetTransfers", spec)))
            val sign = if (side == "toAddress") 1 else -1
            moves += answer.at("transfers").items().map { transfer(it, sign) }
        }
        moves.filter { it.delta != 0.0 }
    }

    private fun transfer(t: JsonElement, sign: Int): Transfer {
        val token = t.at("category").text() == "20"
        val decimals = if (token) t.at("decimal").amt().toInt() else 18
        val contract = t.at("contractAddress").text().orEmpty().lowercase().ifEmpty { null }
        return Transfer(
            t.at("blockTimeStamp").long(), (if (token) t.at("asset").text() else chain.native) ?: "?",
            sign * t.at("value").amt() / 10.0.pow(if (decimals == 0) 18 else decimals), t.at("hash").text().orEmpty(), if (token) contract else null,
        )
    }

    override fun candidates(depth: Int): Plan<List<Candidate>> = Plan {
        val head = evmResult(ask(rpc(base, "eth_blockNumber"))).amt().toLong()
        val block = evmResult(ask(rpc(base, "eth_getBlockByNumber", s("0x" + (head - depth).toString(16)), JsonPrimitive(true))))
        val whenSeen = block.at("timestamp").long()
        block.at("transactions").items().map { Candidate(it.at("from").text().orEmpty(), "eoa", whenSeen) }
    }

    override fun probe(address: String): Plan<Probe> = Plan {
        val bal = evmResult(ask(rpc(base, "eth_getBalance", s(address), s("latest")))).amt()
        val code = evmResult(ask(rpc(base, "eth_getCode", s(address), s("latest")))).text()
        val nonce = evmResult(ask(rpc(base, "eth_getTransactionCount", s(address), s("latest")))).amt()
        Probe(bal / WEI, nonce.toInt(), isContract = code !in listOf("0x", "0x0"))
    }
}

private fun nextPage(answer: JsonElement): List<Pair<String, String>> =
    (answer.at("next_page_params") as? JsonObject).orEmpty().entries.sortedBy { it.key }.map { it.key to (it.value.text() ?: it.value.toString()) }

private fun iso(stamp: String): Long = Instant.parse(stamp).epochSeconds

/** Blockscout's `/api/v2`: plain JSON, no key. */
class BlockscoutClient(chain: Chain, base: String, interval: Double = 1.0, name: String = "Blockscout") : ChainClient(chain, base, "", interval, name) {
    private fun get(route: String, address: String = "", params: List<Pair<String, String>> = emptyList()) =
        Request("GET", base + route.replace("{addr}", address), route, params)

    override fun balances(address: String): Plan<List<Holding>> = Plan {
        val info = ask(get("/addresses/{addr}", address))
        val out = arrayListOf(Holding(chain.native, info.at("coin_balance").amt(), 18))
        val tokens = ask(get("/addresses/{addr}/token-balances", address)) as? JsonArray ?: throw UnavailableException("$name: no token list in the answer")
        for (item in tokens) {
            val tok = item.at("token")
            if (tok.at("type").text() == "ERC-20") {
                val value = item.at("value")
                out += Holding(tok.at("symbol").text() ?: "?", value.amt(), tok.at("decimals")?.amt()?.toInt(), tok.at("address_hash").text().orEmpty().lowercase(), unread = value == null)
            }
        }
        out
    }

    private suspend fun PlanScope.pages(route: String, address: String): List<JsonElement> {
        val items = ArrayList<JsonElement>()
        var params = emptyList<Pair<String, String>>()
        for (i in 0 until EVM_MAX_PAGES) {
            val page = ask(get(route, address, params))
            items += page.at("items").items()
            params = nextPage(page)
            if (params.isEmpty()) break
        }
        return items
    }

    override fun history(address: String): Plan<List<Transfer>> = Plan {
        val me = address.lowercase()
        val out = ArrayList<Transfer>()
        for (tx in pages("/addresses/{addr}/transactions", address)) out += native(tx, me, chain.native)
        sync()
        for (tr in pages("/addresses/{addr}/token-transfers", address)) out += token(tr, me)
        out.filter { it.delta != 0.0 }
    }

    override fun candidates(depth: Int): Plan<List<Candidate>> = Plan {
        val params = listOf("filter" to "validated")
        var page = ask(get("/transactions", "", params))
        repeat(depth) { page = ask(get("/transactions", "", nextPage(page).ifEmpty { params })) }
        page.at("items").items().filter { !it.at("from").at("is_contract").truthy() }.map {
            Candidate(it.at("from").at("hash").text().orEmpty(), "eoa", iso(it.at("timestamp").text().orEmpty()))
        }
    }

    override fun probe(address: String): Plan<Probe> = Plan {
        val info = ask(get("/addresses/{addr}", address))
        val count = ask(get("/addresses/{addr}/counters", address))
        val tagged = info.at("public_tags").truthy() || info.at("name").truthy()
        Probe(info.at("coin_balance").amt() / WEI, count.at("transactions_count").amt().toInt(), info.at("is_contract").truthy(), tagged)
    }

    private fun native(tx: JsonElement, me: String, symbol: String): Transfer {
        val sender = tx.at("from").at("hash").text().orEmpty().lowercase()
        val ok = tx.at("status").text() == "ok" || tx.at("result").text() == "success"
        val value = if (ok) tx.at("value").amt() else 0.0
        val fee = if (sender == me) tx.at("fee").at("value").amt() else 0.0
        val to = tx.at("to").at("hash").text().orEmpty().lowercase()
        val delta = (if (to == me) value else 0.0) - (if (sender == me) value else 0.0) - fee
        return Transfer(iso(tx.at("timestamp").text().orEmpty()), symbol, delta / WEI, tx.at("hash").text().orEmpty())
    }

    private fun token(tr: JsonElement, me: String): List<Transfer> {
        val tok = tr.at("token")
        val total = tr.at("total")
        if (tok.at("type").text() != "ERC-20" || total.at("value") == null) return emptyList()
        val decimals = (total.at("decimals") ?: tok.at("decimals")).amt().toInt()
        val amount = total.at("value").amt() / 10.0.pow(decimals)
        val from = tr.at("from").at("hash").text().orEmpty().lowercase()
        val to = tr.at("to").at("hash").text().orEmpty().lowercase()
        val delta = (if (to == me) amount else 0.0) - (if (from == me) amount else 0.0)
        return listOf(Transfer(iso(tr.at("timestamp").text().orEmpty()), tok.at("symbol").text() ?: "?", delta, tr.at("transaction_hash").text().orEmpty(), tok.at("address_hash").text().orEmpty().lowercase()))
    }
}

/**
 * The Etherscan API shape. Routescan answers it without a key (2 requests a second); Etherscan V2 needs the user's key,
 * takes a `chainid` and covers only the chains of its plan. History only: its balance call knows the coin but no tokens,
 * so as a fallback for a failed Blockscout it made every token vanish without an error (#404).
 */
class EtherscanClient(chain: Chain, base: String, key: String = "", interval: Double = 1.0, val chainId: Int? = null, name: String = "Etherscan API") :
    ChainClient(chain, base, key, interval, name) {
    private fun query(action: String, address: String, extra: List<Pair<String, String>> = emptyList()): Request {
        val params = ArrayList<Pair<String, String>>()
        params += "module" to "account"
        params += "action" to action
        params += "address" to address
        params += extra
        if (chainId != null) params.add(0, "chainid" to chainId.toString())
        if (key.isNotEmpty()) params += "apikey" to key
        return Request("GET", base, "etherscan:$action", params)
    }

    private fun rows(answer: JsonElement): List<JsonElement> {
        val result = answer.at("result")
        if (answer.at("status").text() == "1" && result is JsonArray) return result.toList()
        if (answer.at("message").text() == "No transactions found") return emptyList()
        throw UnavailableException("Etherscan API: ${answer.at("message").text()} ${result.text() ?: result}")
    }

    override fun history(address: String): Plan<List<Transfer>> = Plan {
        val me = address.lowercase()
        val page = listOf("page" to "1", "offset" to "100", "sort" to "desc")
        val txs = rows(ask(query("txlist", address, page)))
        val toks = rows(ask(query("tokentx", address, page)))
        (txs.map { scanNative(it, me, chain.native) } + toks.map { scanToken(it, me) }).filter { it.delta != 0.0 }
    }

    private fun scanNative(t: JsonElement, me: String, symbol: String): Transfer {
        val value = if ((t.at("isError").text() ?: "0") == "0") t.at("value").amt() else 0.0
        val sender = t.at("from").text().orEmpty().lowercase()
        val fee = if (sender == me) t.at("gasUsed").amt() * t.at("gasPrice").amt() else 0.0
        val delta = (if (t.at("to").text().orEmpty().lowercase() == me) value else 0.0) - (if (sender == me) value else 0.0) - fee
        return Transfer(t.at("timeStamp").long(), symbol, delta / WEI, t.at("hash").text().orEmpty())
    }

    private fun scanToken(t: JsonElement, me: String): Transfer {
        val amount = t.at("value").amt() / 10.0.pow(t.at("tokenDecimal").amt().toInt())
        val delta = (if (t.at("to").text().orEmpty().lowercase() == me) amount else 0.0) - (if (t.at("from").text().orEmpty().lowercase() == me) amount else 0.0)
        return Transfer(t.at("timeStamp").long(), t.at("tokenSymbol").text() ?: "?", delta, t.at("hash").text().orEmpty(), t.at("contractAddress").text().orEmpty().lowercase())
    }
}
