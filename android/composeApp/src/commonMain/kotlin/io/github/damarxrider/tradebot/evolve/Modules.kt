// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.indicators.ParamSpec

/*
 * Evolved building blocks (desktop #100, src/tradebot/evolve/modules.py): subtrees that keep showing up in good
 * programs become named modules. A subtree is compared by its template, the tree with its constants replaced by
 * parameters (equal constants of the same kind become one), so a from-scratch RSI is one template whatever its
 * window. A frequent template becomes a module: one node whose constants still evolve; the population is rewritten
 * to use it and new random subtrees can pick it.
 */

/** A subtree with its constants as parameters (equal constants of the same range share one). */
class Template(val node: Node) {
    val slots: List<List<List<Int>>>
    val specs: List<ParamSpec>
    val values: List<Any?>
    val key: String

    init {
        val groups = LinkedHashMap<Pair<ParamSpec, Any?>, MutableList<List<Int>>>()
        for ((path, n) in node.nodes()) if (n.isConst) groups.getOrPut(n.spec!! to n.value) { mutableListOf() } += path
        slots = groups.values.toList()
        specs = slots.map { node.at(it[0]).spec!! }
        values = slots.map { node.at(it[0]).value }
        val names = HashMap<List<Int>, String>()
        slots.forEachIndexed { i, paths -> paths.forEach { names[it] = "\$$i" } }
        key = keyOf(node, emptyList(), names)
    }

    val operations: Int get() = node.nodes().count { !it.second.isConst }

    private fun keyOf(n: Node, path: List<Int>, names: Map<List<Int>, String>): String = when {
        n.isConst -> names.getValue(path)
        n.args.isEmpty() -> n.prim!!.name
        else -> n.prim!!.name + "(" + n.args.mapIndexed { i, a -> keyOf(a, path + i, names) }.joinToString(",") + ")"
    }
}

/** A numeric subtree (an evolved indicator; conditions stay open to evolution) without trade state. */
private fun eligible(n: Node, minOperations: Int): Boolean =
    !n.isConst && n.args.isNotEmpty() && !n.usesState && n.unit != BOOL && n.nodes().count { !it.second.isConst } >= minOperations

/** Templates in at least [minShare] (and [minCount]) of [programs], not [known]; the [limit] that save the most first. */
fun discover(programs: List<Program>, known: Set<String>, minShare: Double = 0.1, minCount: Int = 3, minOperations: Int = 3, limit: Int = 2): List<Template> {
    val counts = HashMap<String, Int>()
    val templates = LinkedHashMap<String, Template>()
    for (p in programs) {
        val seen = HashSet<String>()
        for (tree in listOf(p.entry, p.exit)) for ((_, n) in tree.nodes()) {
            if (!eligible(n, minOperations)) continue
            val t = Template(n)
            if (seen.add(t.key)) {
                counts[t.key] = (counts[t.key] ?: 0) + 1
                templates.getOrPut(t.key) { t }
            }
        }
    }
    val need = maxOf(minCount.toDouble(), minShare * programs.size)
    val found = templates.values.filter { counts.getValue(it.key) >= need && it.key !in known }
        .sortedWith(compareBy<Template>({ -counts.getValue(it.key) * (it.node.size - 1 - it.slots.size) }, { it.key }))
    val out = mutableListOf<Template>()
    for (t in found) { // not a part of a template already picked this round (the bigger one covers it)
        if (out.none { t.key in it.key }) out += t
        if (out.size == limit) break
    }
    return out
}

fun makeModule(name: String, t: Template): Primitive = modulePrimitive(name, t.node, t.slots, t.specs)

/** [node] with every subtree matching a module's template replaced by that module, outermost first. */
fun rewrite(node: Node, modules: Map<String, Primitive>): Node {
    if (node.isConst || node.args.isEmpty()) return node
    if (modules.isNotEmpty() && !node.usesState) {
        val t = Template(node)
        modules[t.key]?.let { m -> return Node(m, t.specs.zip(t.values).map { (s, v) -> const(s, (v as Number).toDouble()) }) }
    }
    val args = node.args.map { rewrite(it, modules) }
    return if (args.zip(node.args).all { (x, y) -> x === y }) node else Node(node.prim, args, node.value, node.spec)
}

fun rewriteProgram(p: Program, modules: Map<String, Primitive>): Program {
    val e = rewrite(p.entry, modules)
    val x = rewrite(p.exit, modules)
    return if (e === p.entry && x === p.exit) p else Program(e, x)
}

/** The modules of one run, with their templates for [rewrite]. */
class Library(private val prefix: String = "m") {
    var byTemplate: Map<String, Primitive> = emptyMap()
        private set

    val modules: List<Primitive> get() = byTemplate.values.toList()

    /** Promotes the frequent templates of [programs]; the new primitive set and the new modules. */
    fun grow(programs: List<Program>, ps: PrimitiveSet): Pair<PrimitiveSet, List<Primitive>> {
        val map = LinkedHashMap(byTemplate)
        val new = mutableListOf<Primitive>()
        for (t in discover(programs, map.keys)) {
            val m = makeModule("$prefix${map.size + 1}", t)
            map[t.key] = m
            new += m
        }
        if (new.isEmpty()) return ps to emptyList()
        val grown = ps.withModules(new)
        // the set re-weights its modules (new objects); the library hands out the set's own
        byTemplate = map.mapValues { grown[it.value.name] }
        return grown to new.map { grown[it.name] }
    }

    fun rewrite(p: Program): Program = rewriteProgram(p, byTemplate)
}
