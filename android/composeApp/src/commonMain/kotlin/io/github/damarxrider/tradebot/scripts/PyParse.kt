// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scripts

/*
 * A parser for the part of Python that indicator and strategy scripts use (desktop #115 scripts and plugins):
 * imports, classes with attributes and methods, functions, assignments (also augmented and to items), if / elif /
 * else, for over range or a list, while, return, pass, break, continue, and expressions with numbers, strings,
 * tuples, lists, dicts, calls with keywords, attributes, items and slices, arithmetic, comparisons (chained),
 * boolean and bitwise operators, and the conditional expression. Anything else is a [ScriptError] naming the line.
 */

class ScriptError(message: String, val line: Int?) : Exception(if (line != null) "Line $line: $message" else message)

internal enum class T { Name, Number, Str, Op, Newline, Indent, Dedent, End }

internal data class Tok(val type: T, val text: String, val line: Int)

internal fun tokenize(source: String): List<Tok> {
    val out = mutableListOf<Tok>()
    val indents = ArrayDeque<Int>().apply { addLast(0) }
    var depth = 0 // open brackets: newlines inside them don't count
    val lines = source.replace("\r\n", "\n").replace('\r', '\n').replace("\t", "    ")
    var i = 0
    var line = 1
    var atLineStart = true
    val ops3 = setOf("**=", "//=", ">>=", "<<=", "...")
    val ops2 = setOf("**", "//", "==", "!=", "<=", ">=", "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "->", "<<", ">>", ":=")
    while (i < lines.length) {
        if (atLineStart && depth == 0) {
            var col = 0
            var j = i
            while (j < lines.length && lines[j] == ' ') { col++; j++ }
            if (j >= lines.length || lines[j] == '\n' || lines[j] == '#') {
                // blank or comment-only line: no indentation change
                while (j < lines.length && lines[j] != '\n') j++
                i = j + 1
                line++
                continue
            }
            if (col > indents.last()) { indents.addLast(col); out += Tok(T.Indent, "", line) }
            while (col < indents.last()) {
                indents.removeLast()
                out += Tok(T.Dedent, "", line)
            }
            if (col != indents.last()) throw ScriptError("the indentation doesn't match any outer block", line)
            i = j
            atLineStart = false
        }
        val c = lines[i]
        when {
            c == '\n' -> {
                if (depth == 0 && out.isNotEmpty() && out.last().type != T.Newline) out += Tok(T.Newline, "", line)
                line++
                i++
                atLineStart = depth == 0 // inside brackets a new line continues the statement
            }
            c == ' ' -> i++
            c == '#' -> while (i < lines.length && lines[i] != '\n') i++
            c == '\\' && i + 1 < lines.length && lines[i + 1] == '\n' -> { i += 2; line++ }
            c.isLetter() || c == '_' -> {
                val s = i
                while (i < lines.length && (lines[i].isLetterOrDigit() || lines[i] == '_')) i++
                val word = lines.substring(s, i)
                // string prefixes: r"", f"" (f-strings are kept as plain text), b""
                if (i < lines.length && (lines[i] == '"' || lines[i] == '\'') && word.lowercase() in setOf("r", "f", "b", "rb", "br", "fr", "rf", "u")) {
                    val (text, end, newLines) = readString(lines, i, line, raw = 'r' in word.lowercase())
                    out += Tok(T.Str, text, line)
                    line += newLines
                    i = end
                } else out += Tok(T.Name, word, line)
            }
            c.isDigit() || (c == '.' && i + 1 < lines.length && lines[i + 1].isDigit()) -> {
                val s = i
                while (i < lines.length && (lines[i].isLetterOrDigit() || lines[i] == '.' || lines[i] == '_' ||
                        ((lines[i] == '+' || lines[i] == '-') && (lines[i - 1] == 'e' || lines[i - 1] == 'E')))) i++
                out += Tok(T.Number, lines.substring(s, i).replace("_", ""), line)
            }
            c == '"' || c == '\'' -> {
                val (text, end, newLines) = readString(lines, i, line, raw = false)
                out += Tok(T.Str, text, line)
                line += newLines
                i = end
            }
            else -> {
                val three = if (i + 3 <= lines.length) lines.substring(i, i + 3) else ""
                val two = if (i + 2 <= lines.length) lines.substring(i, i + 2) else ""
                val op = when {
                    three in ops3 -> three
                    two in ops2 -> two
                    c in "+-*/%<>=!&|^~()[]{},:.;@" -> c.toString()
                    else -> throw ScriptError("unexpected character '$c'", line)
                }
                if (op in setOf("(", "[", "{")) depth++
                if (op in setOf(")", "]", "}")) depth = maxOf(0, depth - 1)
                out += Tok(T.Op, op, line)
                i += op.length
            }
        }
    }
    if (out.isNotEmpty() && out.last().type != T.Newline) out += Tok(T.Newline, "", line)
    while (indents.size > 1) { indents.removeLast(); out += Tok(T.Dedent, "", line) }
    out += Tok(T.End, "", line)
    return out
}

private fun readString(s: String, start: Int, line: Int, raw: Boolean): Triple<String, Int, Int> {
    val q = s[start]
    val triple = s.startsWith("$q$q$q", start)
    var i = start + if (triple) 3 else 1
    val sb = StringBuilder()
    var newLines = 0
    while (true) {
        if (i >= s.length) throw ScriptError("a string is never closed", line)
        val c = s[i]
        if (triple && s.startsWith("$q$q$q", i)) return Triple(sb.toString(), i + 3, newLines)
        if (!triple && c == q) return Triple(sb.toString(), i + 1, newLines)
        if (!triple && c == '\n') throw ScriptError("a string is never closed", line)
        if (c == '\n') newLines++
        if (c == '\\' && !raw && i + 1 < s.length) {
            val n = s[i + 1]
            sb.append(when (n) { 'n' -> '\n'; 't' -> '\t'; '\\' -> '\\'; '\'' -> '\''; '"' -> '"'; '\n' -> { newLines++; null }; else -> { sb.append('\\'); n } } ?: "")
            i += 2
            continue
        }
        sb.append(c)
        i++
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The syntax tree

internal sealed class Ex(val line: Int) {
    class Num(val v: Double, val isInt: Boolean, line: Int) : Ex(line)
    class Str(val v: String, line: Int) : Ex(line)
    class Name(val id: String, line: Int) : Ex(line)
    class Const(val v: Any?, line: Int) : Ex(line) // True, False, None
    class Tuple(val items: List<Ex>, line: Int) : Ex(line)
    class ListLit(val items: List<Ex>, line: Int) : Ex(line)
    class DictLit(val items: List<Pair<Ex, Ex>>, line: Int) : Ex(line)
    class Attr(val obj: Ex, val name: String, line: Int) : Ex(line)
    class Item(val obj: Ex, val index: Ex, line: Int) : Ex(line)
    class Slice(val lo: Ex?, val hi: Ex?, val step: Ex?, line: Int) : Ex(line)
    class Call(val fn: Ex, val args: List<Ex>, val kwargs: List<Pair<String, Ex>>, val star: Ex?, val starStar: Ex?, line: Int) : Ex(line)
    class Bin(val op: String, val a: Ex, val b: Ex, line: Int) : Ex(line)
    class Unary(val op: String, val a: Ex, line: Int) : Ex(line)
    class Compare(val first: Ex, val ops: List<String>, val rest: List<Ex>, line: Int) : Ex(line)
    class BoolOp(val op: String, val a: Ex, val b: Ex, line: Int) : Ex(line)
    class IfExp(val test: Ex, val yes: Ex, val no: Ex, line: Int) : Ex(line)
    class Lambda(val params: List<String>, val body: Ex, line: Int) : Ex(line)
}

internal class Param(val name: String, val default: Ex?, val star: Int = 0) // star: 1 = *args, 2 = **kwargs

internal sealed class St(val line: Int) {
    class Expr(val e: Ex, line: Int) : St(line)
    class Assign(val targets: List<Ex>, val value: Ex, line: Int) : St(line)
    class AugAssign(val target: Ex, val op: String, val value: Ex, line: Int) : St(line)
    class Return(val value: Ex?, line: Int) : St(line)
    class If(val test: Ex, val body: List<St>, val orElse: List<St>, line: Int) : St(line)
    class For(val target: Ex, val iter: Ex, val body: List<St>, line: Int) : St(line)
    class While(val test: Ex, val body: List<St>, line: Int) : St(line)
    class Def(val name: String, val params: List<Param>, val body: List<St>, val decorators: List<Ex>, line: Int) : St(line)
    class ClassDef(val name: String, val bases: List<Ex>, val body: List<St>, line: Int) : St(line)
    class Import(val module: String, val asName: String?, line: Int) : St(line)
    class FromImport(val module: String, val names: List<Pair<String, String>>, line: Int) : St(line)
    class Pass(line: Int) : St(line)
    class Break(line: Int) : St(line)
    class Continue(line: Int) : St(line)
    class Raise(val e: Ex?, line: Int) : St(line)
    class Assert(val test: Ex, val msg: Ex?, line: Int) : St(line)
}

internal class Parser(private val toks: List<Tok>) {
    private var p = 0
    private val tok get() = toks[p]

    private fun fail(msg: String, t: Tok = tok): Nothing = throw ScriptError(msg, t.line)
    private fun isOp(s: String) = tok.type == T.Op && tok.text == s
    private fun isName(s: String) = tok.type == T.Name && tok.text == s
    private fun accept(s: String): Boolean = if ((tok.type == T.Op || tok.type == T.Name) && tok.text == s) { p++; true } else false
    private fun expect(s: String) {
        if (!accept(s)) fail("expected '$s'" + if (tok.text.isNotEmpty()) " but found '${tok.text}'" else "")
    }
    private fun name(): String = if (tok.type == T.Name) toks[p++].text else fail("expected a name")

    fun module(): List<St> {
        val out = mutableListOf<St>()
        while (tok.type != T.End) {
            if (tok.type == T.Newline) { p++; continue }
            out += statement()
        }
        return out
    }

    private fun block(): List<St> {
        if (tok.type != T.Newline) return simpleLine()
        p++
        if (tok.type != T.Indent) fail("expected an indented block")
        p++
        val out = mutableListOf<St>()
        while (tok.type != T.Dedent && tok.type != T.End) {
            if (tok.type == T.Newline) { p++; continue }
            out += statement()
        }
        if (tok.type == T.Dedent) p++
        return out
    }

    private fun statement(): List<St> {
        val line = tok.line
        if (tok.type == T.Indent) fail("unexpected indentation")
        if (isOp("@")) {
            val decos = mutableListOf<Ex>()
            while (accept("@")) { decos += expr(); if (tok.type == T.Newline) p++ }
            val st = statement().single()
            return listOf(when (st) {
                is St.Def -> St.Def(st.name, st.params, st.body, decos, st.line)
                is St.ClassDef -> st
                else -> fail("a decorator must come before def or class")
            })
        }
        return when {
            isName("def") -> { p++; listOf(funcDef(line)) }
            isName("class") -> {
                p++
                val n = name()
                val bases = mutableListOf<Ex>()
                if (accept("(")) {
                    while (!isOp(")")) { bases += expr(); if (!accept(",")) break }
                    expect(")")
                }
                expect(":")
                listOf(St.ClassDef(n, bases, block(), line))
            }
            isName("if") -> { p++; listOf(ifRest(line)) }
            isName("for") -> {
                p++
                val target = targetList()
                expect("in")
                val iter = exprList()
                expect(":")
                listOf(St.For(target, iter, block(), line))
            }
            isName("while") -> { p++; val t = expr(); expect(":"); listOf(St.While(t, block(), line)) }
            isName("try") || isName("with") || isName("async") || isName("global") || isName("nonlocal") || isName("del") || isName("yield") ->
                fail("'${tok.text}' is not supported in phone scripts")
            else -> simpleLine()
        }
    }

    private fun funcDef(line: Int): St.Def {
        val n = name()
        expect("(")
        val params = mutableListOf<Param>()
        while (!isOp(")")) {
            when {
                accept("**") -> params += Param(name(), null, 2)
                accept("*") -> if (isOp(",")) Unit else params += Param(name(), null, 1)
                accept("/") -> Unit
                else -> {
                    val pn = name()
                    if (accept(":")) expr() // annotation, ignored
                    params += Param(pn, if (accept("=")) expr() else null)
                }
            }
            if (!accept(",")) break
        }
        expect(")")
        if (accept("->")) expr()
        expect(":")
        return St.Def(n, params, block(), emptyList(), line)
    }

    private fun ifRest(line: Int): St.If {
        val test = expr()
        expect(":")
        val body = block()
        val orElse = when {
            isName("elif") -> { val l = tok.line; p++; listOf(ifRest(l)) }
            isName("else") -> { p++; expect(":"); block() }
            else -> emptyList()
        }
        return St.If(test, body, orElse, line)
    }

    /** Small statements separated by ';' up to the end of the line. */
    private fun simpleLine(): List<St> {
        val out = mutableListOf<St>()
        do {
            if (tok.type == T.Newline) break
            out += small()
        } while (accept(";"))
        if (tok.type == T.Newline) p++ else if (tok.type != T.End && tok.type != T.Dedent) fail("unexpected '${tok.text}'")
        return out
    }

    private fun small(): St {
        val line = tok.line
        when {
            accept("pass") -> return St.Pass(line)
            accept("break") -> return St.Break(line)
            accept("continue") -> return St.Continue(line)
            accept("return") -> return St.Return(if (tok.type == T.Newline || isOp(";")) null else exprList(), line)
            accept("raise") -> return St.Raise(if (tok.type == T.Newline) null else expr(), line)
            accept("assert") -> { val t = expr(); return St.Assert(t, if (accept(",")) expr() else null, line) }
            accept("import") -> {
                val m = dotted()
                return St.Import(m, if (accept("as")) name() else null, line)
            }
            accept("from") -> {
                val m = dotted()
                expect("import")
                val paren = accept("(")
                val names = mutableListOf<Pair<String, String>>()
                if (accept("*")) fail("'from $m import *' is not supported; import the names you use")
                do {
                    if (paren && isOp(")")) break
                    val n = name()
                    names += n to (if (accept("as")) name() else n)
                } while (accept(","))
                if (paren) expect(")")
                return St.FromImport(m, names, line)
            }
        }
        val first = exprList()
        if (tok.type == T.Op && tok.text in setOf("+=", "-=", "*=", "/=", "//=", "%=", "**=", "&=", "|=", "^=")) {
            val op = toks[p++].text.dropLast(1)
            return St.AugAssign(first, op, exprList(), line)
        }
        if (accept(":")) { // annotated assignment: x: float = 1
            expr()
            return if (accept("=")) St.Assign(listOf(first), exprList(), line) else St.Pass(line)
        }
        if (isOp("=")) {
            val targets = mutableListOf(first)
            var value: Ex = first
            while (accept("=")) { value = exprList(); targets += value }
            targets.removeAt(targets.lastIndex)
            return St.Assign(targets, value, line)
        }
        return St.Expr(first, line)
    }

    private fun dotted(): String {
        val sb = StringBuilder()
        while (accept(".")) sb.append('.')
        sb.append(name())
        while (accept(".")) sb.append('.').append(name())
        return sb.toString()
    }

    private fun targetList(): Ex {
        val line = tok.line
        // targets stop before 'in': parsing them as expressions would read `i in range(n)` as a comparison
        val items = mutableListOf(bitOr())
        while (accept(",")) { if (isName("in")) break; items += bitOr() }
        return if (items.size == 1) items[0] else Ex.Tuple(items, line)
    }

    /** Expressions separated by commas: a tuple when there is more than one (or a trailing comma). */
    fun exprList(): Ex {
        val line = tok.line
        val first = expr()
        if (!isOp(",")) return first
        val items = mutableListOf(first)
        while (accept(",")) {
            if (tok.type == T.Newline || isOp("=") || isOp(")") || isOp(":") || isOp(";") || tok.type == T.End) break
            items += expr()
        }
        return Ex.Tuple(items, line)
    }

    fun expr(): Ex {
        val line = tok.line
        if (accept("lambda")) {
            val ps = mutableListOf<String>()
            while (!isOp(":")) { ps += name(); if (!accept(",")) break }
            expect(":")
            return Ex.Lambda(ps, expr(), line)
        }
        val a = orExpr()
        if (isName("if")) {
            p++
            val test = orExpr()
            expect("else")
            return Ex.IfExp(test, a, expr(), line)
        }
        return a
    }

    private fun orExpr(): Ex {
        var a = andExpr()
        while (isName("or")) { val l = tok.line; p++; a = Ex.BoolOp("or", a, andExpr(), l) }
        return a
    }

    private fun andExpr(): Ex {
        var a = notExpr()
        while (isName("and")) { val l = tok.line; p++; a = Ex.BoolOp("and", a, notExpr(), l) }
        return a
    }

    private fun notExpr(): Ex {
        if (isName("not")) { val l = tok.line; p++; return Ex.Unary("not", notExpr(), l) }
        return comparison()
    }

    private fun comparison(): Ex {
        val line = tok.line
        val first = bitOr()
        val ops = mutableListOf<String>()
        val rest = mutableListOf<Ex>()
        while (true) {
            val op = when {
                tok.type == T.Op && tok.text in setOf("<", ">", "==", "!=", "<=", ">=") -> toks[p++].text
                isName("in") -> { p++; "in" }
                isName("not") && toks[p + 1].text == "in" -> { p += 2; "not in" }
                isName("is") -> { p++; if (accept("not")) "is not" else "is" }
                else -> break
            }
            ops += op
            rest += bitOr()
        }
        return if (ops.isEmpty()) first else Ex.Compare(first, ops, rest, line)
    }

    private fun binary(next: () -> Ex, vararg ops: String): Ex {
        var a = next()
        while (tok.type == T.Op && tok.text in ops) {
            val t = toks[p++]
            a = Ex.Bin(t.text, a, next(), t.line)
        }
        return a
    }

    private fun bitOr(): Ex = binary(::bitXor, "|")
    private fun bitXor(): Ex = binary(::bitAnd, "^")
    private fun bitAnd(): Ex = binary(::shiftExpr, "&")
    private fun shiftExpr(): Ex = binary(::arith, "<<", ">>")
    private fun arith(): Ex = binary(::term, "+", "-")
    private fun term(): Ex = binary(::factor, "*", "/", "//", "%", "@")

    private fun factor(): Ex {
        if (tok.type == T.Op && tok.text in setOf("-", "+", "~")) {
            val t = toks[p++]
            return Ex.Unary(t.text, factor(), t.line)
        }
        return power()
    }

    private fun power(): Ex {
        val a = primary()
        if (isOp("**")) { val l = tok.line; p++; return Ex.Bin("**", a, factor(), l) }
        return a
    }

    private fun primary(): Ex {
        var a = atom()
        while (true) {
            val line = tok.line
            a = when {
                accept(".") -> Ex.Attr(a, name(), line)
                accept("(") -> call(a, line)
                accept("[") -> {
                    val idx = subscript()
                    expect("]")
                    Ex.Item(a, idx, line)
                }
                else -> return a
            }
        }
    }

    private fun subscript(): Ex {
        val line = tok.line
        val items = mutableListOf<Ex>()
        do {
            if (isOp("]")) break
            items += sliceOrExpr()
        } while (accept(","))
        return if (items.size == 1) items[0] else Ex.Tuple(items, line)
    }

    private fun sliceOrExpr(): Ex {
        val line = tok.line
        val lo = if (isOp(":")) null else expr()
        if (!accept(":")) return lo!!
        val hi = if (isOp(":") || isOp("]") || isOp(",")) null else expr()
        val step = if (accept(":")) (if (isOp("]") || isOp(",")) null else expr()) else null
        return Ex.Slice(lo, hi, step, line)
    }

    private fun call(fn: Ex, line: Int): Ex {
        val args = mutableListOf<Ex>()
        val kwargs = mutableListOf<Pair<String, Ex>>()
        var star: Ex? = null
        var starStar: Ex? = null
        while (!isOp(")")) {
            when {
                accept("**") -> starStar = expr()
                accept("*") -> star = expr()
                tok.type == T.Name && toks[p + 1].type == T.Op && toks[p + 1].text == "=" -> {
                    val k = name()
                    p++
                    kwargs += k to expr()
                }
                else -> {
                    val e = expr()
                    if (isName("for")) fail("comprehensions are not supported in phone scripts")
                    args += e
                }
            }
            if (!accept(",")) break
        }
        expect(")")
        return Ex.Call(fn, args, kwargs, star, starStar, line)
    }

    private fun atom(): Ex {
        val t = tok
        val line = t.line
        when (t.type) {
            T.Number -> {
                p++
                val s = t.text.lowercase()
                val isInt = s.none { it == '.' || it == 'e' } && !s.startsWith("0x")
                val v = when {
                    s.startsWith("0x") -> s.drop(2).toLong(16).toDouble()
                    s.endsWith("j") -> fail("complex numbers are not supported")
                    else -> s.toDoubleOrNull() ?: fail("'${t.text}' is not a number")
                }
                return Ex.Num(v, isInt, line)
            }
            T.Str -> {
                val sb = StringBuilder()
                while (tok.type == T.Str) sb.append(toks[p++].text) // implicit concatenation
                return Ex.Str(sb.toString(), line)
            }
            T.Name -> {
                p++
                return when (t.text) {
                    "True" -> Ex.Const(true, line)
                    "False" -> Ex.Const(false, line)
                    "None" -> Ex.Const(null, line)
                    else -> Ex.Name(t.text, line)
                }
            }
            T.Op -> when (t.text) {
                "(" -> {
                    p++
                    if (accept(")")) return Ex.Tuple(emptyList(), line)
                    val e = exprList()
                    if (isName("for")) fail("comprehensions are not supported in phone scripts")
                    expect(")")
                    return e
                }
                "[" -> {
                    p++
                    val items = mutableListOf<Ex>()
                    while (!isOp("]")) {
                        items += expr()
                        if (isName("for")) fail("list comprehensions are not supported in phone scripts")
                        if (!accept(",")) break
                    }
                    expect("]")
                    return Ex.ListLit(items, line)
                }
                "{" -> {
                    p++
                    val items = mutableListOf<Pair<Ex, Ex>>()
                    while (!isOp("}")) {
                        val k = expr()
                        if (!accept(":")) fail("sets are not supported; a dict needs key: value")
                        items += k to expr()
                        if (isName("for")) fail("dict comprehensions are not supported in phone scripts")
                        if (!accept(",")) break
                    }
                    expect("}")
                    return Ex.DictLit(items, line)
                }
                "..." -> { p++; return Ex.Const(null, line) }
                else -> fail("unexpected '${t.text}'")
            }
            T.Newline, T.End -> fail("the line ends too early")
            T.Indent -> fail("unexpected indentation")
            T.Dedent -> fail("unexpected end of block")
        }
    }
}

internal fun parseScript(source: String): List<St> = Parser(tokenize(source)).module()
