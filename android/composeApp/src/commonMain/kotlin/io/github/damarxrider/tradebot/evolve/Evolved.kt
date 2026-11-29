// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.backtest.Strategies
import io.github.damarxrider.tradebot.backtest.Strategy
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A tree as nested lists: [primitive name, sub-rules and constants...] (the format of the golden tests). */
fun treeToJson(node: Node): JsonElement =
    if (node.isConst) JsonPrimitive((node.value as Number).toDouble()) else buildJsonArray { add(JsonPrimitive(node.prim!!.name)); node.args.forEach { add(treeToJson(it)) } }

fun treeFromJson(ps: PrimitiveSet, e: JsonElement): Node {
    val a = e.jsonArray
    val prim = ps[a[0].jsonPrimitive.content]
    val args = prim.args.mapIndexed { i, spec -> if (spec is String) treeFromJson(ps, a[i + 1]) else const(spec as ParamSpec, a[i + 1].jsonPrimitive.double) }
    return Node(prim, args)
}

/**
 * An evolved program as a strategy (the desktop writes it as a plugin file): its rules have no tunable parameters,
 * it trades long only, and it works everywhere a strategy does (Backtest, pools, combos).
 */
class EvolvedStrategy(id: String, val program: Program, val scratch: Boolean, description: String) :
    Strategy(id, id, description, emptyList(), searchable = false) {
    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray = Evaluator(o).positions(program)

    override fun studies(p: Map<String, Double>) = program.let { prog ->
        (prog.entry.nodes() + prog.exit.nodes()).mapNotNull { (_, n) -> n.prim?.indicator?.let { (name, _, keys) -> Indicators[name] to keys.zip(n.args).associate { (k, c) -> k to (c.value as Number).toDouble() } } }
            .distinctBy { it.first.id to it.second }.toList()
    }
}

/** Saved evolved strategies under `evolved` (name → set, entry, exit, description), registered as strategies. */
class EvolvedStore(private val store: KeyValueStore) {
    private fun all(): JsonObject = store.get(KEY)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: JsonObject(emptyMap())

    fun loadAll(): List<String> = all().mapNotNull { (name, e) ->
        runCatching {
            val o = e.jsonObject
            val scratch = o["set"]?.jsonPrimitive?.content == "scratch"
            val ps = if (scratch) PrimitiveSet.fromScratch() else PrimitiveSet.default()
            val prog = Program(treeFromJson(ps, o.getValue("entry")), treeFromJson(ps, o.getValue("exit")))
            Strategies.register(EvolvedStrategy(name, prog, scratch, o["description"]?.jsonPrimitive?.content.orEmpty().ifEmpty { "Evolved: $prog" }))
            name
        }.getOrNull()
    }

    fun save(name: String, evolved: Program, scratch: Boolean, description: String): EvolvedStrategy {
        val program = expandModules(evolved) // the run's modules are gone once it ends; their bodies stay
        require(Regex("[a-z_][a-z0-9_]*").matches(name)) { "'$name' can't be a name: use lower-case letters, digits and _" }
        require(Strategies.find(name)?.let { it is EvolvedStrategy } ?: (Indicators.find(name) == null)) { "'$name' is already taken by a strategy or indicator" }
        val s = EvolvedStrategy(name, program, scratch, description.ifEmpty { "Evolved: entry ${program.entry}, exit ${program.exit}" })
        Strategies.register(s)
        val map = all().toMutableMap()
        map[name] = buildJsonObject {
            put("set", if (scratch) "scratch" else "default")
            put("entry", treeToJson(program.entry))
            put("exit", treeToJson(program.exit))
            put("description", description)
        }
        store.put(KEY, JsonObject(map).toString())
        return s
    }

    fun delete(name: String) {
        val map = all().toMutableMap()
        map.remove(name)
        store.put(KEY, JsonObject(map).toString())
        Strategies.unregister(name)
    }

    companion object {
        const val KEY = "evolved"
    }
}
