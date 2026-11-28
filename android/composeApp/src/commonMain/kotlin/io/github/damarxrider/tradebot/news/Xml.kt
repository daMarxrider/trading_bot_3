// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.news

/** The document is not well-formed enough to read, or declares entities (expansion bombs). */
class XmlException(message: String) : Exception(message)

/**
 * One element of a parsed document. [name] is the local name (`dc:date` -> `date`), as the desktop app matches
 * tags without their namespace; [text] is the element's own text and CDATA, entities decoded.
 */
class XmlElement(val name: String, val attributes: Map<String, String>, val children: List<XmlElement>, val text: String) {
    /** This element and every element below it, document order. */
    fun descendants(): Sequence<XmlElement> = sequence {
        val stack = ArrayDeque(listOf(this@XmlElement))
        while (stack.isNotEmpty()) {
            val el = stack.removeLast()
            yield(el)
            for (i in el.children.indices.reversed()) stack.addLast(el.children[i])
        }
    }

    /** The trimmed text of the first child named one of [names] that has any text, else "". */
    fun childText(vararg names: String): String =
        children.firstOrNull { it.name in names && it.text.isNotBlank() }?.text?.trim().orEmpty()
}

private const val MAX_DEPTH = 256

private class Builder(val name: String, val attributes: Map<String, String>) {
    val children = mutableListOf<XmlElement>()
    val text = StringBuilder()
    fun build() = XmlElement(name, attributes, children, text.toString())
}

/**
 * A small XML reader for RSS and Atom feeds, written for KMP (no platform parser in common code). It reads
 * elements, attributes, text, CDATA and character references, and skips comments, processing instructions and
 * the DOCTYPE. Throws [XmlException] for anything it can't read; it never throws anything else.
 */
fun parseXml(input: String): XmlElement {
    val s = input.removePrefix("﻿")
    val stack = ArrayList<Builder>()
    var root: XmlElement? = null
    var i = 0
    fun fail(what: String): Nothing = throw XmlException("$what at offset $i")
    fun skipPast(end: String, what: String) {
        val at = s.indexOf(end, i)
        if (at < 0) fail("unterminated $what")
        i = at + end.length
    }
    while (i < s.length) {
        val lt = s.indexOf('<', i)
        val textEnd = if (lt < 0) s.length else lt
        if (textEnd > i) {
            val text = s.substring(i, textEnd)
            if (stack.isEmpty()) {
                if (text.isNotBlank()) fail(if (root == null) "text before the root element" else "text after the root element")
            } else {
                stack.last().text.append(decodeXmlEntities(text))
            }
            i = textEnd
            continue
        }
        // s[i] == '<'
        when {
            s.startsWith("<?", i) -> skipPast("?>", "processing instruction")
            s.startsWith("<!--", i) -> skipPast("-->", "comment")
            s.startsWith("<![CDATA[", i) -> {
                if (stack.isEmpty()) fail("CDATA outside the root element")
                val start = i + 9
                val end = s.indexOf("]]>", start)
                if (end < 0) fail("unterminated CDATA")
                stack.last().text.append(s, start, end)
                i = end + 3
            }
            s.startsWith("<!DOCTYPE", i, ignoreCase = true) -> {
                // Real feeds never declare entities; refusing them rules out expansion bombs (desktop does the same).
                var depth = 0
                var j = i + 9
                while (j < s.length) {
                    when (s[j]) {
                        '[' -> depth++
                        ']' -> depth--
                        '>' -> if (depth <= 0) break
                    }
                    j++
                }
                if (j >= s.length) fail("unterminated DOCTYPE")
                if (s.substring(i, j).contains("<!ENTITY", ignoreCase = true)) throw XmlException("the document declares entities")
                i = j + 1
            }
            s.startsWith("</", i) -> {
                val end = s.indexOf('>', i)
                if (end < 0) fail("unterminated end tag")
                val name = s.substring(i + 2, end).trim()
                val open = stack.removeLastOrNull() ?: fail("end tag </$name> without a start tag")
                if (localName(name) != open.name) fail("end tag </$name> does not close <${open.name}>")
                i = end + 1
                val el = open.build()
                if (stack.isEmpty()) root = el else stack.last().children += el
            }
            else -> {
                if (stack.isEmpty() && root != null) fail("second root element")
                i++
                val tag = readTag(s, i) ?: fail("malformed start tag")
                i = tag.end
                val builder = Builder(localName(tag.name), tag.attributes)
                if (tag.selfClosing) {
                    val el = builder.build()
                    if (stack.isEmpty()) root = el else stack.last().children += el
                } else {
                    if (stack.size >= MAX_DEPTH) fail("elements nested deeper than $MAX_DEPTH")
                    stack += builder
                }
            }
        }
    }
    if (stack.isNotEmpty()) throw XmlException("unclosed element <${stack.last().name}> at end of document")
    return root ?: throw XmlException("no root element")
}

private class Tag(val name: String, val attributes: Map<String, String>, val selfClosing: Boolean, val end: Int)

private fun Char.isNameChar() = isLetterOrDigit() || this == ':' || this == '_' || this == '-' || this == '.'

/** Reads `name attr="v" ... >` or `/>` starting at [from] (just after `<`); null if it isn't a tag. */
private fun readTag(s: String, from: Int): Tag? {
    var i = from
    while (i < s.length && s[i].isNameChar()) i++
    if (i == from) return null
    val name = s.substring(from, i)
    val attributes = LinkedHashMap<String, String>()
    while (true) {
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length) return null
        when {
            s[i] == '>' -> return Tag(name, attributes, false, i + 1)
            s.startsWith("/>", i) -> return Tag(name, attributes, true, i + 2)
        }
        val keyStart = i
        while (i < s.length && s[i].isNameChar()) i++
        if (i == keyStart) return null
        val key = s.substring(keyStart, i)
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length || s[i] != '=') return null
        i++
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length || (s[i] != '"' && s[i] != '\'')) return null
        val quote = s[i]
        val end = s.indexOf(quote, i + 1)
        if (end < 0) return null
        attributes[localName(key)] = decodeXmlEntities(s.substring(i + 1, end))
        i = end + 1
    }
}

private fun localName(name: String) = name.substringAfterLast(':')

/** Decodes the five XML entities and character references; anything else (e.g. `&nbsp;`) is kept as written. */
fun decodeXmlEntities(text: String): String = decodeEntities(text, XML_ENTITIES)

private val XML_ENTITIES = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'")

internal fun decodeEntities(text: String, named: Map<String, String>): String {
    if ('&' !in text) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        val semi = if (c == '&') text.indexOf(';', i + 1) else -1
        if (semi < 0 || semi - i > 12) {
            out.append(c)
            i++
            continue
        }
        val ref = text.substring(i + 1, semi)
        val decoded = when {
            ref.startsWith("#x") || ref.startsWith("#X") -> ref.substring(2).toIntOrNull(16)?.let(::codePointString)
            ref.startsWith("#") -> ref.substring(1).toIntOrNull()?.let(::codePointString)
            else -> named[ref]
        }
        if (decoded == null) {
            out.append(c)
            i++
        } else {
            out.append(decoded)
            i = semi + 1
        }
    }
    return out.toString()
}

private fun codePointString(cp: Int): String? = when {
    cp == 0 || cp in 0xD800..0xDFFF || cp > 0x10FFFF -> null
    cp < 0x10000 -> cp.toChar().toString()
    else -> {
        val v = cp - 0x10000
        charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
    }
}
