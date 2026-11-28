// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.symbols

import io.github.damarxrider.tradebot.data.SymbolCategory
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.categoryOf
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

data class Watchlist(val name: String, val entries: List<SymbolInfo>) {
    val symbols: List<String> get() = entries.map { it.symbol }
}

/**
 * The user's watchlists (mockup "symbols" B, one tab each) and the recently opened symbols (variant C's sheet).
 * Immutable: every edit returns a new value, which the caller stores. There is always at least one list.
 */
data class Watchlists(val lists: List<Watchlist>, val recent: List<SymbolInfo> = emptyList()) {
    init {
        require(lists.isNotEmpty()) { "at least one watchlist" }
    }

    /** Appends [info] to list [list] unless it's already there. */
    fun add(list: Int, info: SymbolInfo): Watchlists = edit(list) { if (it.any { e -> e.symbol == info.symbol }) it else it + info }

    fun remove(list: Int, symbol: String): Watchlists = edit(list) { entries -> entries.filterNot { it.symbol == symbol } }

    /** Moves the entry at [from] to [to] (both clamped into range). */
    fun move(list: Int, from: Int, to: Int): Watchlists = edit(list) { entries ->
        if (from !in entries.indices) return@edit entries
        val target = to.coerceIn(0, entries.lastIndex)
        entries.toMutableList().apply { add(target, removeAt(from)) }
    }

    /** A new empty list named [name] (trimmed); a blank or taken name changes nothing. */
    fun addList(name: String): Watchlists {
        val clean = name.trim()
        if (clean.isEmpty() || lists.any { it.name.equals(clean, ignoreCase = true) }) return this
        return copy(lists = lists + Watchlist(clean, emptyList()))
    }

    /** Deletes list [index]; the last list stays. */
    fun removeList(index: Int): Watchlists =
        if (lists.size <= 1 || index !in lists.indices) this else copy(lists = lists.filterIndexed { i, _ -> i != index })

    /** Puts [info] at the front of the recent symbols, keeping [MAX_RECENT]. */
    fun opened(info: SymbolInfo): Watchlists =
        copy(recent = (listOf(info) + recent.filterNot { it.symbol == info.symbol }).take(MAX_RECENT))

    private fun edit(list: Int, change: (List<SymbolInfo>) -> List<SymbolInfo>): Watchlists {
        if (list !in lists.indices) return this
        return copy(lists = lists.mapIndexed { i, w -> if (i == list) w.copy(entries = change(w.entries)) else w })
    }

    fun toJson(): String = buildJsonObject {
        put("lists", buildJsonArray {
            lists.forEach { w ->
                add(buildJsonObject {
                    put("name", w.name)
                    put("entries", entriesJson(w.entries))
                })
            }
        })
        put("recent", entriesJson(recent))
    }.toString()

    companion object {
        const val MAX_RECENT = 12

        /** The first-run lists, from the mockup's watchlist. */
        val Default = Watchlists(
            lists = listOf(
                Watchlist(
                    "Main",
                    listOf(
                        SymbolInfo("BTC/USDT", "Bitcoin", "Binance"),
                        SymbolInfo("ETH/USDT", "Ethereum", "Binance"),
                        SymbolInfo("SOL/USDT", "Solana", "Binance"),
                        SymbolInfo("AAPL", "Apple", "Yahoo"),
                        SymbolInfo("NVDA", "NVIDIA", "Yahoo"),
                        SymbolInfo("MSFT", "Microsoft", "Yahoo"),
                        SymbolInfo("SAP.DE", "SAP", "Xetra"),
                    ),
                ),
                Watchlist(
                    "Crypto",
                    listOf(
                        SymbolInfo("BTC/USDT", "Bitcoin", "Binance"),
                        SymbolInfo("ETH/USDT", "Ethereum", "Binance"),
                        SymbolInfo("SOL/USDT", "Solana", "Binance"),
                        SymbolInfo("ADA/USDT", "Cardano", "Binance"),
                    ),
                ),
            ),
        )

        /** Parses [toJson]'s output; anything unreadable gives null, so the caller can fall back to [Default]. */
        fun fromJson(text: String): Watchlists? = try {
            val root = Json.parseToJsonElement(text).jsonObject
            val lists = root["lists"]?.jsonArray.orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                val name = (o["name"] as? JsonPrimitive)?.content?.ifBlank { null } ?: return@mapNotNull null
                Watchlist(name, entries(o["entries"] as? JsonArray))
            }
            if (lists.isEmpty()) null else Watchlists(lists, entries(root["recent"] as? JsonArray))
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) { // wrong JSON shape: jsonObject / jsonArray on another element
            null
        }

        private fun entriesJson(entries: List<SymbolInfo>) = buildJsonArray {
            entries.forEach { e ->
                add(buildJsonObject {
                    put("symbol", e.symbol)
                    put("name", e.name)
                    put("exchange", e.exchange)
                    put("category", e.category.name)
                })
            }
        }

        private fun entries(array: JsonArray?): List<SymbolInfo> = array.orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            fun s(key: String) = (o[key] as? JsonPrimitive)?.content.orEmpty()
            val symbol = s("symbol").ifBlank { return@mapNotNull null }
            val category = SymbolCategory.entries.firstOrNull { it.name == s("category") } ?: categoryOf(symbol)
            SymbolInfo(symbol, s("name"), s("exchange"), category)
        }
    }
}
