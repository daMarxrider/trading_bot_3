// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.heatmap

data class Field(val x: Float, val y: Float, val w: Float, val h: Float)

/** How far from square the worst field of a row along [side] is; 1 is a square. */
private fun worst(row: List<Double>, side: Double): Double {
    val total = row.sum()
    return row.maxOf { maxOf(side * side * it / (total * total), total * total / (side * side * it)) }
}

/** A field for each of [values] inside [width] x [height], as large as its value and as square as possible (desktop `treemap.squarify`). Largest first looks best. */
fun squarify(values: List<Double>, width: Double, height: Double): List<Field> {
    if (values.isEmpty() || width <= 0 || height <= 0) return values.map { Field(0f, 0f, 0f, 0f) }
    val scale = width * height / values.sum()
    val areas = values.map { it * scale }
    val out = mutableListOf<Field>()
    var x = 0.0
    var y = 0.0
    var w = width
    var h = height
    var i = 0
    while (i < areas.size) {
        val side = minOf(w, h)
        if (side <= 1e-6) { // rounding used the last of the room up
            while (out.size < areas.size) out += Field(x.toFloat(), y.toFloat(), 0f, 0f)
            break
        }
        val row = mutableListOf(areas[i])
        while (i + row.size < areas.size && worst(row + areas[i + row.size], side) <= worst(row, side)) row += areas[i + row.size]
        val thick = row.sum() / side
        var along = 0.0
        for (area in row) {
            val long = area / thick
            out += if (w >= h) Field(x.toFloat(), (y + along).toFloat(), thick.toFloat(), long.toFloat()) else Field((x + along).toFloat(), y.toFloat(), long.toFloat(), thick.toFloat())
            along += long
        }
        if (w >= h) { x += thick; w -= thick } else { y += thick; h -= thick }
        i += row.size
    }
    return out
}

/** [values] as shares of the whole, none smaller than [least]; the others keep their proportions. */
internal fun atLeast(values: List<Double>, least: Double): List<Double> {
    if (values.size * least >= 1) return values.map { 1.0 / values.size }
    var small = emptySet<Int>()
    while (true) {
        val rest = values.filterIndexed { i, _ -> i !in small }.sum()
        val room = 1 - small.size * least
        val shares = values.mapIndexed { i, v -> if (i in small) least else v / rest * room }
        val more = shares.indices.filter { it !in small && shares[it] < least }
        if (more.isEmpty()) return shares
        small = small + more
    }
}

/**
 * The fields of the first screen, one for each sector: as large as [values] say as far as each has room for its words
 * ([wide] x [tall]). The small ones grow first, then all become alike, and at last the map gets higher than [height] (the
 * second result), which the page scrolls.
 */
internal fun roomyFields(values: List<Double>, width: Float, height: Float, wide: Float, tall: Float): Pair<List<Field>, Float> {
    var h = maxOf(height, tall)
    if (values.isEmpty() || width <= 0) return values.map { Field(0f, 0f, 0f, 0f) } to h
    repeat(40) {
        var least = 0.055
        while (true) {
            val fields = squarify(atLeast(values, least), width.toDouble(), h.toDouble())
            if (fields.all { it.w >= minOf(wide, width) - 0.5f && it.h >= tall - 0.5f }) return fields to h
            if (least * values.size >= 1) break
            least += 0.01
        }
        h *= 1.1f
    }
    return squarify(values.map { 1.0 }, width.toDouble(), h.toDouble()) to h
}
