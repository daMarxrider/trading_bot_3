// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.indicators.Atr
import io.github.damarxrider.tradebot.indicators.ElliottWaveMath
import io.github.damarxrider.tradebot.indicators.ElliottWaves
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import io.github.damarxrider.tradebot.indicators.intParam
import io.github.damarxrider.tradebot.indicators.param
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Trades Elliott wave 3 (and optionally wave 5) of bullish impulses (desktop `elliott_wave`): enter when the close
 * breaks the wave-1 (wave-3) high, stop below the wave-2 (wave-4) low minus an ATR buffer, target a Fibonacci
 * extension; out at the stop, the target, a newly confirmed swing high, or a bearish structure. Each setup once.
 */
object ElliottWaveTrader : Strategy(
    "elliott_wave", "Elliott wave", "Trade Elliott wave 3 (and 5) breakouts with wave-based stops and Fibonacci targets",
    listOf(
        intParam("atr_period", 14, 5, 50, "ATR period for swing size and stop buffer"),
        param("swing_atr", 4.0, 1.5, 10.0, "minimum swing size in ATRs (zigzag sensitivity)"),
        param("wave2_min", 0.382, 0.1, 0.618, "minimum wave-2 retracement of wave 1"),
        param("wave2_max", 0.786, 0.5, 0.99, "maximum wave-2 retracement of wave 1"),
        param("target_ext", 1.618, 1.0, 3.0, "wave-3 target as multiple of wave 1"),
        param("stop_atr", 0.5, 0.0, 3.0, "stop buffer below the invalidation level, in ATRs"),
        param("min_score", 0.3, 0.0, 0.9, "minimum Fibonacci conformity score of the setup"),
        intParam("trade_wave5", 1, 0, 1, "also trade wave-5 breakouts"),
    ),
) {
    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray {
        val n = o.size
        val atr = Atr.line(o, p.getValue("atr_period").toInt())
        val pivots = ElliottWaveMath.zigzag(o.high, o.low, atr, p.getValue("swing_atr"))
        val ws = ElliottWaveMath.waveStatesFull(pivots, n)
        val pos = DoubleArray(n)
        var holding = false
        var stop = 0.0
        var target = 0.0
        var entryT = -1
        var setup: Pair<String, List<io.github.damarxrider.tradebot.indicators.WavePivot>>? = null
        val traded = HashSet<Int>()
        var setupT = -1
        val byConfirmed = pivots.associateBy { it.confirmed }
        for (t in 0 until n) {
            ws.setups[t]?.let { (seq, score) -> // pivots changed at this bar: re-evaluate the armed setup
                val state = ws.state[t]
                setup = null
                setupT = t
                if (state == ElliottWaveMath.STATE_WAVE3 && score >= p.getValue("min_score")) {
                    val w1 = seq[1].price - seq[0].price
                    val retrace = (seq[1].price - seq[2].price) / w1
                    if (retrace >= p.getValue("wave2_min") && retrace <= p.getValue("wave2_max")) setup = "w3" to seq
                } else if (state == ElliottWaveMath.STATE_WAVE5 && p.getValue("trade_wave5") != 0.0 && score >= p.getValue("min_score")) {
                    setup = "w5" to seq
                }
            }
            if (holding) {
                val newTop = byConfirmed[t]?.let { it.kind == 1 && it.index > entryT } ?: false
                if (o.low[t] <= stop || o.high[t] >= target || newTop || ws.state[t] < 0) holding = false
            } else {
                val s = setup
                if (s != null && setupT !in traded && !atr[t].isNaN()) { // ATR warmed up
                    val (kind, seq) = s
                    val trigger = if (kind == "w3") seq[1].price else seq[3].price
                    if (o.close[t] > trigger) {
                        val w1 = seq[1].price - seq[0].price
                        val base = if (kind == "w3") seq[2].price else seq[4].price
                        stop = base - p.getValue("stop_atr") * atr[t]
                        target = base + (if (kind == "w3") p.getValue("target_ext") else 1.0) * w1
                        if (o.close[t] < target) {
                            holding = true
                            entryT = t
                            traded += setupT
                        }
                    }
                }
            }
            pos[t] = if (holding) 1.0 else 0.0
        }
        return pos
    }

    override fun studies(p: Map<String, Double>) =
        listOf(ElliottWaves to mapOf("atr_period" to p.getValue("atr_period"), "swing_atr" to p.getValue("swing_atr")))
}

/**
 * A vote over a pool of strategies and indicator filters whose members the optimizer switches on and off (desktop
 * `pool`, #21): every member gets a use.<member> gene next to its parameters; [canonical] enforces
 * [minMembers] / [maxMembers] and at least one strategy, and resets unused members' parameters, so equivalent subsets
 * share one score; [penalty] per active member is subtracted from the fitness.
 */
class PoolEnsemble(
    memberIds: List<String>? = null,
    val minMembers: Int = 1,
    val maxMembers: Int? = null,
    val penalty: Double = 0.01,
) : Strategy(
    "pool", "Pool", "Vote over a pool of strategies and indicator filters; the optimizer picks which ones to use",
    poolSpace(memberIds ?: defaultPool()),
) {
    /** Member names: strategies vote, indicators (with a [RULES] rule) filter entries. */
    val members: List<String> = memberIds ?: defaultPool()
    private val strategies = members.filter { RULES[it] == null || Strategies.find(it) != null }
    private val filters = members - strategies.toSet()

    init {
        require(members.distinct().size == members.size) { "pool members must be unique" }
        require(strategies.isNotEmpty()) { "the pool needs at least one strategy; indicators only filter entries" }
        require(maxMembers == null || (maxMembers >= 1 && minMembers <= maxMembers)) { "need 1 <= max_members and min_members <= max_members" }
    }

    /** Members switched on in [p], after the constraints (desktop `active`). */
    fun active(p: Map<String, Double>): List<String> {
        fun score(m: String) = if ((p["use.$m"] ?: 1.0) != 0.0) 2.0 else -1.0
        val on = members.filter { (p["use.$it"] ?: 1.0) != 0.0 }.toMutableList()
        if (on.none { it in strategies }) on += strategies.maxBy { score(it) }
        for (m in on.sortedBy { score(it) }) { // too many: drop the weakest, never the last strategy
            if (on.size <= (maxMembers ?: members.size)) break
            if (m in filters || on.count { it in strategies } > 1) on.remove(m)
        }
        for (m in members.sortedByDescending { score(it) }) { // too few: add the strongest
            if (on.size >= minMembers) break
            if (m !in on) on += m
        }
        return members.filter { it in on }
    }

    override fun canonical(p: Map<String, Double>): Map<String, Double> {
        val act = active(p)
        val out = HashMap(p)
        for (m in members) {
            out["use.$m"] = if (m in act) 1.0 else 0.0
            if (m !in act) memberSpace(m).forEach { out["$m.${it.name}"] = it.default }
        }
        if (act.count { it in strategies } == 1) out["threshold"] = 0.7 // a single voter makes the threshold irrelevant
        return out
    }

    override fun complexity(p: Map<String, Double>): Double = penalty * active(p).size

    override fun signals(o: Ohlc, p: Map<String, Double>): DoubleArray {
        val act = active(p)
        val voters = act.filter { it in strategies }
        val votes = DoubleArray(o.size)
        val entry = BooleanArray(o.size) { true }
        for (m in act) {
            val mp = memberSpace(m).associate { it.name to (p["$m.${it.name}"] ?: it.default) }
            if (m in strategies) {
                val pos = Strategies[m].positions(o, mp)
                for (t in votes.indices) if (pos[t] > 0.5) votes[t] += 1.0
            } else {
                val held = RULES.getValue(m).condition(o, mp)
                for (t in entry.indices) entry[t] = entry[t] && held[t]
            }
        }
        val thr = p.getValue("threshold")
        val share = DoubleArray(o.size) { votes[it] / voters.size }
        return latch(BooleanArray(o.size) { share[it] >= thr && entry[it] }, BooleanArray(o.size) { 1 - share[it] >= thr })
    }

    companion object {
        /** Every poolable strategy and every indicator with a rule (desktop `default_pool`). */
        fun defaultPool(): List<String> =
            listOf("rsi_threshold", "macd_cross", "ichimoku_cloud", "sma_cross", "bollinger_reversion", "halving_cycle", "elliott_wave") +
                Strategies.savedCombos.map { it.id } + RULES.keys.filter { Indicators.find(it) != null }

        private var cached: Pair<List<String>, PoolEnsemble>? = null

        /** The pool over [defaultPool], rebuilt when the saved combos change. */
        val default: PoolEnsemble
            get() {
                val names = defaultPool()
                cached?.let { (n, p) -> if (n == names) return p }
                return PoolEnsemble(names).also { cached = names to it }
            }

        private fun memberSpace(m: String): List<ParamSpec> = Strategies.find(m)?.params ?: RULES.getValue(m).params

        private fun poolSpace(members: List<String>): List<ParamSpec> =
            listOf(param("threshold", 0.7, 0.5, 1.0, "The share of member strategies that must agree before buying or selling: 0.7 means 70%.", share = true)) +
                members.flatMap { m ->
                    listOf(ParamSpec("use.$m", 1.0, 0.0, 1.0, "1 = use $m, 0 = leave it out. The optimizer decides.", integer = true)) +
                        memberSpace(m).map { it.copy(name = "$m.${it.name}") }
                }
    }
}

/**
 * Saved combos, in the store under `combos` (a JSON object name → entry, exit, description, params, fills; the
 * desktop keeps the same in combos.toml), registered as strategies named after them.
 */
class ComboStore(private val store: KeyValueStore) {
    private fun all(): JsonObject = store.get(KEY)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: JsonObject(emptyMap())

    /** Registers every saved combo; a broken one is skipped. Combos may use each other, so all names are tried twice. */
    fun loadAll(): List<String> {
        val entries = all()
        val ok = mutableListOf<String>()
        repeat(2) {
            for ((name, e) in entries) {
                if (name in ok) continue
                val o = e as? JsonObject ?: continue
                fun s(k: String) = (o[k] as? JsonPrimitive)?.content.orEmpty()
                val params = (o["params"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.doubleOrNull ?: Double.NaN }?.filterValues { it.isFinite() }.orEmpty()
                runCatching { Combo.build(s("entry"), s("exit"), s("fills").ifEmpty { "close" }, name, s("description").ifEmpty { null }, params) }
                    .onSuccess { Strategies.register(it); ok += name }
            }
        }
        return ok
    }

    /** Checks, saves and registers a combo; IllegalArgumentException when the rules or the name are bad. */
    fun save(name: String, entry: String, exit: String, fills: String, description: String = "", params: Map<String, Double> = emptyMap()): Combo {
        require(NAME.matches(name)) { "'$name' can't be a combo name: use lower-case letters, digits and _" }
        require(name !in RESERVED && Indicators.find(name) == null && (Strategies.find(name) == null || Strategies.savedCombos.any { it.id == name })) {
            "'$name' is already taken by a strategy, indicator or keyword"
        }
        val combo = Combo.build(entry, exit, fills, name, description.ifEmpty { null }, params)
        Strategies.register(combo)
        val map = all().toMutableMap()
        map[name] = buildJsonObject {
            put("entry", entry)
            put("exit", exit)
            put("fills", combo.fills)
            put("description", description)
            put("params", buildJsonObject { params.filterKeys { k -> combo.params.any { it.name == k } }.forEach { (k, v) -> put(k, v) } })
        }
        store.put(KEY, JsonObject(map).toString())
        return combo
    }

    fun delete(name: String): Boolean {
        val map = all().toMutableMap()
        val found = map.remove(name) != null
        if (found) store.put(KEY, JsonObject(map).toString())
        Strategies.unregister(name)
        return found
    }

    companion object {
        const val KEY = "combos"
        private val NAME = Regex("[a-z_][a-z0-9_]*")
        private val RESERVED = (PRICES + RISK.keys + LIMITS.keys + GROUPS + listOf("and", "or", "not", "entry", "combo", "pool")).toSet()
    }
}
