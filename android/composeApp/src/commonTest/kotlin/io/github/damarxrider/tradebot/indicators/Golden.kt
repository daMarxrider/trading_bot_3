// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.math.abs
import kotlin.math.max
import kotlin.test.assertEquals
import kotlin.test.fail

/** The text of `commonTest/resources/<path>`, e.g. the golden files the scripts in `android/tools/` write. */
expect fun readTestResource(path: String): String

/** Parsed JSON: null for JSON null, Double for numbers, List, Map, String, Boolean. */
fun parseJson(text: String): Any? = Json(text).parse()

/** The parsed `resources/indicators/golden.json`, written by `android/tools/indicator_goldens.py`. */
val golden: Map<String, Any?> by lazy { parseJson(readTestResource("indicators/golden.json")).obj() }

@Suppress("UNCHECKED_CAST")
fun Any?.obj(): Map<String, Any?> = this as Map<String, Any?>

@Suppress("UNCHECKED_CAST")
fun Any?.list(): List<Any?> = this as List<Any?>

/** A JSON array of numbers and nulls as a DoubleArray, null as NaN. */
fun Any?.doubles(): DoubleArray = list().map { (it as Double?) ?: Double.NaN }.toDoubleArray()

/**
 * Asserts [actual] matches [expected] bar by bar: NaN exactly where expected is NaN, values within [relative] of the
 * expected value (absolute below 1).
 */
fun assertSeries(expected: DoubleArray, actual: DoubleArray, what: String, relative: Double = 1e-9) {
    assertEquals(expected.size, actual.size, "$what: length")
    for (t in expected.indices) {
        val e = expected[t]
        val a = actual[t]
        if (e.isNaN() || a.isNaN()) {
            if (e.isNaN() != a.isNaN()) fail("$what[$t]: expected $e, got $a")
            continue
        }
        if (abs(a - e) > relative * max(1.0, abs(e))) fail("$what[$t]: expected $e, got $a (off by ${abs(a - e)})")
    }
}

/** A small JSON reader, enough for the golden file (no dependency for one test file). */
private class Json(private val text: String) {
    private var pos = 0

    fun parse(): Any? = value().also {
        skipSpace()
        check(pos == text.length) { "trailing data at $pos" }
    }

    private fun skipSpace() {
        while (pos < text.length && text[pos].isWhitespace()) pos++
    }

    private fun value(): Any? {
        skipSpace()
        return when (val c = text[pos]) {
            '{' -> obj()
            '[' -> array()
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> if (c == '-' || c.isDigit()) number() else error("unexpected '$c' at $pos")
        }
    }

    private fun literal(word: String, v: Any?): Any? {
        check(text.startsWith(word, pos)) { "bad literal at $pos" }
        pos += word.length
        return v
    }

    private fun number(): Double {
        val start = pos
        while (pos < text.length && (text[pos].isDigit() || text[pos] in "+-.eE")) pos++
        return text.substring(start, pos).toDouble()
    }

    private fun string(): String {
        pos++ // opening quote
        val sb = StringBuilder()
        while (true) {
            val c = text[pos++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> {
                    when (val e = text[pos++]) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            sb.append(text.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(e) // \" \\ \/
                    }
                }
                else -> sb.append(c)
            }
        }
    }

    private fun array(): List<Any?> {
        pos++
        val out = ArrayList<Any?>()
        skipSpace()
        if (text[pos] == ']') {
            pos++
            return out
        }
        while (true) {
            out.add(value())
            skipSpace()
            if (text[pos++] == ']') return out
        }
    }

    private fun obj(): Map<String, Any?> {
        pos++
        val out = LinkedHashMap<String, Any?>()
        skipSpace()
        if (text[pos] == '}') {
            pos++
            return out
        }
        while (true) {
            skipSpace()
            val key = string()
            skipSpace()
            check(text[pos++] == ':') { "expected ':' at ${pos - 1}" }
            out[key] = value()
            skipSpace()
            if (text[pos++] == '}') return out
        }
    }
}
