// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.github.damarxrider.tradebot.KeyValueStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/*
 * The token reputation filter (src/tradebot/wallets/tokens.py): only tokens on a vetted list are shown, like MetaMask.
 * The lists are fetched at runtime and cached for a day on the device; they are never bundled with the app (CoinGecko's
 * terms forbid redistribution): Uniswap's default list for the EVM chains, CoinGecko's for Solana and Tron, Minswap's
 * verified tokens for Cardano.
 */

private const val MAX_AGE_SECONDS = 24 * 3600
val TOKEN_SOURCES: Map<String, String> = mapOf(
    "uniswap" to "https://tokens.uniswap.org",
    "coingecko-solana" to "https://tokens.coingecko.com/solana/all.json",
    "coingecko-tron" to "https://tokens.coingecko.com/tron/all.json",
    "minswap" to "https://raw.githubusercontent.com/minswap/minswap-tokens/main/src/tokens/{unit}.yaml",
)

data class Token(val contract: String, val symbol: String, val decimals: Int, val name: String = "")

private fun fold(contract: String, chain: Chain) = if (chain.isEvm) contract.lowercase() else contract

/** The vetted tokens per chain, cached a day in [cache] (key `wallets.tokens.<source>`); [clock] returns unix seconds. */
class TokenLists(
    private val transport: Transport,
    private val cache: KeyValueStore,
    endpoints: Map<String, String> = emptyMap(),
    private val clock: () -> Long,
) {
    private val urls = TOKEN_SOURCES + endpoints
    private val memory = HashMap<String, List<JsonObject>>()

    private suspend fun fetch(source: String): List<JsonObject> {
        memory[source]?.let { return it }
        val key = "wallets.tokens.$source"
        val saved = cache.get(key)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        val savedRows = saved?.get("tokens")?.jsonArray?.map { it.jsonObject }?.takeIf { it.isNotEmpty() }
        val savedTime = saved?.get("time")?.jsonPrimitive?.content?.toLongOrNull()
        if (savedRows != null && savedTime != null && clock() - savedTime < MAX_AGE_SECONDS) return savedRows.also { memory[source] = it }
        val rows = try {
            transport.send(Request("GET", urls.getValue(source)), 1.0).at("tokens").items().map { it as JsonObject }
                .ifEmpty { throw TransportException("${urls.getValue(source)}: no tokens in the list") } // an empty list would hide every token for a day
        } catch (e: WalletException) {
            if (savedRows != null) return savedRows // a stale list beats none
            throw e
        } catch (e: ClassCastException) {
            if (savedRows != null) return savedRows
            throw TransportException("${urls.getValue(source)}: unreadable token list")
        }
        // only what the filter needs, on the chains the app knows: a Uniswap list carries thousands of other rows
        val ids = EVM.values.map { it.id }
        val keep = rows.filter { r -> source != "uniswap" || r.at("chainId").amt().toInt() in ids }
            .map { r -> buildJsonObject { for (f in listOf("chainId", "address", "symbol", "decimals", "name")) r[f]?.let { put(f, it) } } }
        cache.put(key, buildJsonObject { put("time", clock()); put("tokens", JsonArray(keep)) }.toString())
        memory[source] = keep
        return keep
    }

    /** Contract -> token for [chain] (empty for Cardano: see [cardano]). */
    suspend fun vetted(chain: Chain): Map<String, Token> {
        val rows = when {
            chain.isEvm -> fetch("uniswap").filter { it.at("chainId").amt().toInt() == EVM.getValue(chain).id }
            chain == Chain.SOL -> fetch("coingecko-solana")
            chain == Chain.TRX -> fetch("coingecko-tron")
            else -> return emptyMap()
        }
        return rows.filter { it.at("address").truthy() && it.at("symbol").truthy() }.associate { t ->
            val c = fold(t.at("address").text()!!, chain)
            c to Token(c, t.at("symbol").text()!!, t.at("decimals").amt().toInt(), t.at("name").text().orEmpty())
        }
    }

    /** What the EVM RPC client reads the balances of. */
    suspend fun rpcTokens(chain: Chain): List<Triple<String, String, Int>> = vetted(chain).values.map { Triple(it.contract, it.symbol, it.decimals) }

    /** A Cardano native asset, if Minswap lists it as verified. */
    suspend fun cardano(unit: String): Token? {
        val text = try {
            transport.send(Request("GET", urls.getValue("minswap").replace("{unit}", unit)), 1.0).text()
        } catch (_: TransportException) {
            return null
        } ?: return null
        if (!Regex("^verified:\\s*true\\s*$", RegexOption.MULTILINE).containsMatchIn(text)) return null
        val ticker = field(text, "ticker")
        val decimals = field(text, "decimals")
        return Token(unit, ticker?.trim('\'', '"') ?: unit.take(8), decimals?.toIntOrNull() ?: 0)
    }

    private fun field(text: String, name: String): String? = Regex("^$name:\\s*(.+?)\\s*$", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)
}

/** `(shown, hidden)`: the coin and vetted tokens are shown (symbol and decimals from the list when the explorer did not say), everything else is hidden. */
suspend fun splitHoldings(chain: Chain, holdings: List<Holding>, lists: TokenLists): Pair<List<Holding>, List<Holding>> {
    val vetted = if (chain == Chain.ADA) emptyMap() else lists.vetted(chain)
    val shown = ArrayList<Holding>()
    val hidden = ArrayList<Holding>()
    for (h in holdings) {
        if (h.contract == null) {
            shown += h
            continue
        }
        val tok = if (chain == Chain.ADA) lists.cardano(h.contract) else vetted[fold(h.contract, chain)]
        if (tok == null) hidden += h else shown += h.copy(symbol = tok.symbol, decimals = h.decimals ?: tok.decimals)
    }
    return shown to hidden
}
