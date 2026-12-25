// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.Fund
import kotlin.math.max
import kotlin.math.min

/*
 * ETF X-ray (#421, desktop `tradebot.xray`): the companies inside the funds of a portfolio, and what the funds share.
 * Yahoo lists only a fund's ten largest holdings, so every share is a minimum and [XRay.seen] says how much of the money
 * could be looked into. A stock held directly counts towards the same company; crypto and cash are left out.
 */

/** A holding: a [fund], or a stock held directly. [failed]: the fund's holdings could not be asked for. */
data class XRaySource(val symbol: String, val name: String, val value: Double, val fund: Boolean, val failed: Boolean = false)

/** A company and the money in it, by the holding it comes through. */
data class XRayCompany(val key: String, val name: String, val symbol: String, val parts: Map<String, Double>) {
    val value: Double get() = parts.values.sum()
}

/** A company two funds list, with its weight in each. */
data class XRayShared(val company: XRayCompany, val a: Double, val b: Double)

class XRay(
    /** Largest first, as the [companies]. */
    val sources: List<XRaySource>,
    val companies: List<XRayCompany>,
    /** Fund -> company key -> fraction of the fund. */
    val weights: Map<String, Map<String, Double>>,
) {
    val total: Double get() = sources.sumOf { it.value }
    val funds: List<XRaySource> get() = sources.filter { it.fund }

    /** The fraction of the money that could be followed into a company. */
    val seen: Double get() = if (total > 0) companies.sumOf { it.value } / total else 0.0

    /** The companies both funds list, the largest overlap first. */
    fun shared(a: String, b: String): List<XRayShared> {
        val wa = weights[a].orEmpty()
        val wb = weights[b].orEmpty()
        return companies.mapNotNull { c -> wa[c.key]?.let { x -> wb[c.key]?.let { y -> XRayShared(c, x, y) } } }
            .sortedByDescending { min(it.a, it.b) }
    }

    /** What both funds hold in common, as a fraction: the sum of the smaller weights. */
    fun overlap(a: String, b: String): Double = shared(a, b).sumOf { min(it.a, it.b) }

    /** The two funds that share the most, null with fewer than two. */
    fun closestPair(among: List<XRaySource> = funds): Pair<String, String>? =
        among.indices.flatMap { i -> (i + 1 until among.size).map { j -> among[i].symbol to among[j].symbol } }.maxByOrNull { overlap(it.first, it.second) }
}

/** Words of a company's name that differ between Yahoo's fund lists and its quotes. */
private val LEGAL = setOf(
    "inc", "incorporated", "corp", "corporation", "co", "company", "plc", "ltd", "limited", "llc", "lp", "se", "ag", "sa", "nv", "spa", "ab",
    "asa", "oyj", "kgaa", "holding", "holdings", "group", "the", "ordinary", "ord", "common", "preferred", "registered", "shares", "share",
    "stock", "new", "class", "adr", "ads", "sponsored", "depositary", "receipt", "reg", "shs",
)
private val SPACES = Regex("\\s+")
private fun words(text: String) = text.split(SPACES).filter { it.isNotEmpty() }

/** The same key for `Apple Inc`, `Apple Inc.` and for both of Alphabet's share classes. */
fun companyKey(name: String): String {
    val text = name.lowercase().replace("&", " and ").replace(Regex("\\bclass [a-c]\\b"), " ").replace(Regex("[.,'()/-]"), " ")
    val all = words(text)
    return all.filter { it !in LEGAL }.ifEmpty { all }.joinToString(" ")
}

/** `Meta Platforms Inc Class A` -> `Meta Platforms`: without the legal form and a leading "The". */
fun shortCompanyName(name: String): String {
    val all = words(name.replace(Regex("\\s*\\(?\\bclass [a-c]\\b\\)?", RegexOption.IGNORE_CASE), "").replace(",", "")).toMutableList()
    while (all.size > 1 && all.last().lowercase().trim('.').let { it in LEGAL || it == "and" || it == "&" }) all.removeAt(all.lastIndex)
    if (all.size > 1 && all[0].equals("the", ignoreCase = true)) all.removeAt(0)
    return all.joinToString(" ")
}

/** The X-ray of [holdings]; [funds]: the ETFs' own holdings by symbol, null where the request failed. */
fun xray(holdings: List<Holding>, funds: Map<String, Fund?>, nameOf: (String) -> String = { "" }): XRay {
    val values = LinkedHashMap<String, Double>()
    val isFund = HashMap<String, Boolean>()
    for (h in holdings) {
        if (h.assetClass != AssetClass.Stock || !(h.value > 0)) continue
        values[h.symbol] = (values[h.symbol] ?: 0.0) + h.value // the same security at two brokers
        isFund[h.symbol] = isFund[h.symbol] == true || h.kind == "etf"
    }
    class Acc(val name: String, val symbol: String, val parts: LinkedHashMap<String, Double> = LinkedHashMap())
    val companies = LinkedHashMap<String, Acc>()
    val weights = LinkedHashMap<String, MutableMap<String, Double>>()
    fun add(source: String, symbol: String, name: String, money: Double): String {
        val key = companyKey(name.ifEmpty { symbol })
        val c = companies.getOrPut(key) { Acc(shortCompanyName(name).ifEmpty { symbol }, symbol) }
        c.parts[source] = (c.parts[source] ?: 0.0) + money
        return key
    }
    val order = values.keys.sortedByDescending { values.getValue(it) }
    for (sym in order.sortedBy { isFund[it] != true }) { // funds first: their names are the cleaner ones
        val value = values.getValue(sym)
        if (isFund[sym] != true) {
            add(sym, sym, nameOf(sym), value)
            continue
        }
        val own = weights.getOrPut(sym) { LinkedHashMap() }
        for (h in funds[sym]?.holdings.orEmpty()) {
            val key = add(sym, h.symbol, h.name, value * h.weight)
            own[key] = (own[key] ?: 0.0) + h.weight
        }
    }
    return XRay(
        order.map { XRaySource(it, nameOf(it).ifEmpty { it }, values.getValue(it), isFund[it] == true, isFund[it] == true && funds[it] == null) },
        companies.map { (k, c) -> XRayCompany(k, c.name, c.symbol, c.parts) }.sortedByDescending { it.value },
        weights,
    )
}

/** A bar of the money flow with its label's row, in pixels. [company]: null for a holding and for the rest rows. */
class FlowNode(val name: String, val value: Double, val company: XRayCompany?, val faint: Boolean = false, val sources: List<XRaySource> = emptyList()) {
    var top = 0f
    var bar = 0f
    var row = 0f
}

class FlowRibbon(val from: Int, val to: Int, val fromY: Float, val toY: Float, val thickness: Float, val value: Double)

/** Where the money flow draws its bars and ribbons. */
class FlowPlan(val left: List<FlowNode>, val right: List<FlowNode>, val ribbons: List<FlowRibbon>, val height: Float)

/**
 * The money flow (desktop `FlowView`): the largest [maxSources] holdings and [maxCompanies] companies on their own, the
 * smaller ones in one row, and what can't be seen. Bars are as tall as the money at the largest scale at which both
 * sides fit [height]; a side whose labels alone need more makes the plan taller.
 */
fun flowPlan(x: XRay, height: Float, leftRow: Float, rightRow: Float, gap: Float, maxSources: Int = 6, maxCompanies: Int = 8): FlowPlan {
    val total = x.total
    if (total <= 0) return FlowPlan(emptyList(), emptyList(), emptyList(), height)
    val cut = if (x.sources.size <= maxSources) x.sources.size else maxSources - 1
    val groups = x.sources.take(cut).map { listOf(it) } + listOf(x.sources.drop(cut)).filter { it.isNotEmpty() }
    val left = groups.map { g -> FlowNode(if (g.size == 1) g[0].symbol else "${g.size} smaller", g.sumOf { it.value }, null, sources = g) }
    val shown = x.companies.take(maxCompanies)
    val rest = x.companies.drop(maxCompanies)
    fun through(c: XRayCompany, g: List<XRaySource>) = g.sumOf { c.parts[it.symbol] ?: 0.0 }
    val money = groups.map { g ->
        val row = shown.map { through(it, g) }
        val other = rest.sumOf { through(it, g) }
        row + other + max(0.0, g.sumOf { it.value } - row.sum() - other)
    }
    val all = shown.map { FlowNode(it.name, it.value, it) } +
        FlowNode(if (rest.size == 1) "1 other" else "${rest.size} others", money.sumOf { it[shown.size] }, null) +
        FlowNode("Unknown", money.sumOf { it[shown.size + 1] }, null, faint = true)
    val keep = all.indices.filter { all[it].value > total * 1e-6 }
    val right = keep.map { all[it] }

    fun tall(nodes: List<FlowNode>, scale: Double, least: Float) = nodes.sumOf { max(it.value * scale, least.toDouble()) + gap } - gap
    val room = max(height.toDouble(), max(tall(left, 0.0, leftRow), tall(right, 0.0, rightRow)) * 1.15)
    var low = 0.0
    var high = room / total
    repeat(40) {
        val mid = (low + high) / 2
        if (tall(left, mid, leftRow) <= room && tall(right, mid, rightRow) <= room) low = mid else high = mid
    }
    for ((nodes, least) in listOf(left to leftRow, right to rightRow)) {
        var y = 0f
        for (n in nodes) {
            n.top = y
            n.bar = (n.value * low).toFloat()
            n.row = max(n.bar, least)
            y += n.row + gap
        }
    }
    val out = FloatArray(left.size) { left[it].top }
    val into = FloatArray(right.size) { right[it].top }
    val ribbons = groups.indices.flatMap { i ->
        keep.indices.mapNotNull { j ->
            val v = money[i][keep[j]]
            if (v <= 0) return@mapNotNull null
            val t = (v * low).toFloat()
            FlowRibbon(i, j, out[i], into[j], t, v).also { out[i] += t; into[j] += t }
        }
    }
    return FlowPlan(left, right, ribbons, room.toFloat())
}
