// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A watched address. */
data class Wallet(val chain: Chain, val address: String, val label: String)

/** A decoy: only its address and type are kept. */
data class Decoy(val address: String, val kind: String)

fun clampCount(count: Int) = count.coerceIn(DECOY_MIN, DECOY_MAX)

/**
 * The user's wallets, decoys and wallet settings (src/tradebot/wallets/store.py), kept in the app's private store
 * ([KeyValueStore] key [KEY]: app-private SharedPreferences, never backed up to the repo or sent anywhere). The optional
 * explorer keys go to the [SecretStore] (Android Keystore) like the broker keys. Decoys are only ever added: removing a
 * wallet or lowering the count keeps them, so the set an explorer has seen never changes.
 */
class WalletStore(private val store: KeyValueStore, private val secrets: SecretStore) {
    private var enabledSet: Set<String>? = null
    private val walletRows = ArrayList<Wallet>()
    private val decoyOnMap = HashMap<String, Boolean>()
    private val decoyCountMap = HashMap<String, Int>()
    private val decoyRows = HashMap<String, ArrayList<Decoy>>()
    private var hidden = false

    init {
        read()
    }

    private fun read() {
        enabledSet = null
        walletRows.clear()
        decoyOnMap.clear()
        decoyCountMap.clear()
        decoyRows.clear()
        hidden = false
        store.get(KEY)?.let { text ->
            val root = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw WalletException("cannot read the saved wallets: ${e.message}")
            }
            (root["enabled"] as? JsonArray)?.let { a -> enabledSet = a.map { it.jsonPrimitive.content }.toSet() }
            (root["wallets"] as? JsonArray)?.forEach {
                val o = it.jsonObject
                walletRows += Wallet(Chain.of(o.getValue("chain").jsonPrimitive.content), o.getValue("address").jsonPrimitive.content, o["label"]?.jsonPrimitive?.content.orEmpty())
            }
            root["decoy_on"]?.jsonObject?.forEach { (k, v) -> decoyOnMap[k] = v.jsonPrimitive.booleanOrNull == true }
            root["decoy_count"]?.jsonObject?.forEach { (k, v) -> v.jsonPrimitive.intOrNull?.let { decoyCountMap[k] = it } }
            root["decoys"]?.jsonObject?.forEach { (k, v) ->
                decoyRows[k] = ArrayList(v.jsonArray.map { Decoy(it.jsonObject.getValue("address").jsonPrimitive.content, it.jsonObject.getValue("kind").jsonPrimitive.content) })
            }
            hidden = root["show_hidden_tokens"]?.jsonPrimitive?.booleanOrNull == true
        }
    }

    private fun save() {
        val text = buildJsonObject {
            enabledSet?.let { e -> put("enabled", buildJsonArray { e.sorted().forEach { add(JsonPrimitive(it)) } }) }
            put("wallets", buildJsonArray { walletRows.forEach { add(buildJsonObject { put("chain", it.chain.value); put("address", it.address); put("label", it.label) }) } })
            put("decoy_on", buildJsonObject { decoyOnMap.forEach { (k, v) -> put(k, v) } })
            put("decoy_count", buildJsonObject { decoyCountMap.forEach { (k, v) -> put(k, v) } })
            put(
                "decoys",
                buildJsonObject {
                    decoyRows.forEach { (k, rows) -> put(k, buildJsonArray { rows.forEach { add(buildJsonObject { put("address", it.address); put("kind", it.kind) }) } }) }
                },
            )
            put("show_hidden_tokens", hidden)
        }.toString()
        store.put(KEY, text)
    }

    // ---------------------------------------------------------------- chains
    fun enabled(chain: Chain): Boolean = chain.value in (enabledSet ?: Chain.entries.filter { !it.optional }.map { it.value }.toSet())

    fun setEnabled(chain: Chain, on: Boolean) {
        val now = Chain.entries.filter { enabled(it) }.toMutableSet()
        if (on) now += chain else now -= chain
        enabledSet = now.map { it.value }.toSet()
        save()
    }

    // ---------------------------------------------------------------- wallets
    fun wallets(chain: Chain? = null): List<Wallet> = walletRows.filter { chain == null || it.chain == chain }

    /** Saves a wallet and its new decoys in one write, so the explorer never sees a new address alone. Returns the canonical address. */
    fun addWallet(chain: Chain, address: String, label: String = "", decoys: List<Decoy> = emptyList()): String {
        val canonical = validate(chain, address)
        if (walletRows.any { it.chain == chain && it.address.equals(canonical, ignoreCase = true) }) throw WalletException("$canonical is already watched on ${chain.title}")
        walletRows += Wallet(chain, canonical, label)
        addDecoysQuietly(chain, decoys)
        save()
        return canonical
    }

    /** Adds a wallet or relabels the one with that address (a synced wallet, #345: its decoys came before it). */
    fun putWallet(chain: Chain, address: String, label: String): String {
        val canonical = validate(chain, address)
        val at = walletRows.indexOfFirst { it.chain == chain && it.address.equals(canonical, ignoreCase = true) }
        if (at < 0) return addWallet(chain, canonical, label)
        walletRows[at] = walletRows[at].copy(label = label)
        save()
        return walletRows[at].address
    }

    /** Reads the store again (a sync wrote it). */
    fun reload() = read()

    fun removeWallet(chain: Chain, address: String) {
        walletRows.removeAll { it.chain == chain && it.address == address }
        save()
    }

    // ---------------------------------------------------------------- decoys
    fun decoyOn(chain: Chain) = decoyOnMap[chain.value] == true
    fun decoyCount(chain: Chain) = clampCount(decoyCountMap[chain.value] ?: DECOY_DEFAULT)

    fun setDecoys(chain: Chain, on: Boolean, count: Int? = null) {
        decoyOnMap[chain.value] = on
        if (count != null) decoyCountMap[chain.value] = clampCount(count)
        save()
    }

    fun decoys(chain: Chain): List<Decoy> = decoyRows[chain.value].orEmpty().toList()

    private fun addDecoysQuietly(chain: Chain, new: List<Decoy>) {
        val have = decoys(chain).map { it.address.lowercase() }.toMutableSet()
        val rows = decoyRows.getOrPut(chain.value) { ArrayList() }
        for (d in new) if (have.add(d.address.lowercase())) rows += Decoy(d.address, d.kind)
    }

    fun addDecoys(chain: Chain, new: List<Decoy>) {
        addDecoysQuietly(chain, new)
        save()
    }

    /**
     * How many more decoys of each address type the saved wallets (plus the [extra] addresses about to be added) need:
     * the chain's count for every wallet, none removed.
     */
    fun missingDecoys(chain: Chain, extra: List<String> = emptyList()): Map<String, Int> {
        if (!decoyOn(chain)) return emptyMap()
        val kinds = wallets(chain).map { addressKind(chain, it.address) } + extra.map { addressKind(chain, it) }
        val have = decoys(chain).map { it.kind }
        return kinds.toSet().mapNotNull { k ->
            val need = kinds.count { it == k } * decoyCount(chain)
            val short = need - have.count { it == k }
            if (short > 0) k to short else null
        }.toMap()
    }

    // ---------------------------------------------------------------- keys and display
    fun key(name: String): String = secrets.get("wallets.key.$name").orEmpty()
    fun keys(): Map<String, String> = KEY_NAMES.associateWith { key(it) }.filterValues { it.isNotEmpty() }

    fun setKey(name: String, value: String) {
        if (value.isBlank()) secrets.remove("wallets.key.$name") else secrets.put("wallets.key.$name", value.trim())
    }

    var showHiddenTokens: Boolean
        get() = hidden
        set(on) {
            hidden = on
            save()
        }

    companion object {
        const val KEY = "wallets.data"
    }
}
