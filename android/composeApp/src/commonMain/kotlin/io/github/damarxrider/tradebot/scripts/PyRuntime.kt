// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scripts

import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.indicators.Ohlc
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * The values and evaluation of phone scripts. Numbers follow Python (ints stay ints, / is true division, // and % floor
 * toward minus infinity), arrays follow numpy for what scripts use (elementwise maths with broadcasting of scalars,
 * comparisons giving boolean arrays, & | ~ on them, NaN as NumPy treats it), and `ops` is the desktop's
 * tradebot.core.ops function for function.
 */

/** A numpy array: float values, or booleans stored as 1.0 / 0.0 when [bool]. */
internal class PyArr(val v: DoubleArray, val bool: Boolean = false) {
    val size: Int get() = v.size
}

internal class PyTuple(val items: List<Any?>)
internal class PyList(val items: MutableList<Any?>)
internal class PyDict(val map: LinkedHashMap<Any?, Any?> = LinkedHashMap())

internal fun interface PyCallable {
    fun call(args: List<Any?>, kw: Map<String, Any?>, line: Int): Any?
}

internal class PyModule(val name: String, val attrs: Map<String, Any?>)

/** A class defined in a script: its namespace, and whether it is an indicator or an algorithm. */
internal class PyClass(val name: String, val bases: List<Any?>, val attrs: LinkedHashMap<String, Any?>) {
    fun lookup(n: String): Any? = attrs[n] ?: bases.firstNotNullOfOrNull { (it as? PyClass)?.lookup(n) }
    fun has(n: String): Boolean = n in attrs || bases.any { (it as? PyClass)?.has(n) == true }
    fun isA(base: Marker): Boolean = bases.any { it === base || (it as? PyClass)?.isA(base) == true }
}

internal class PyObject(val cls: PyClass, val attrs: LinkedHashMap<String, Any?> = LinkedHashMap())

/** The base classes and markers the desktop modules provide. */
internal class Marker(val name: String)

internal val BASE_INDICATOR = Marker("BaseIndicator")
internal val BASE_ALGORITHM = Marker("BaseAlgorithm")

/** A desktop `Param` / `IntParam`. */
internal data class PyParam(val default: Double, val low: Double, val high: Double, val description: String, val integer: Boolean, val share: Boolean)

/** A built-in indicator class used from a script (`RSI.compute(o, period=14)["value"]`). */
internal class BuiltinIndicator(val id: String)

/** The candles as scripts see them (`o.close`, `o.data("funding_rate")`). */
internal class PyOhlc(val o: Ohlc)

/** A function defined in the script; [self] is bound for methods. */
internal class PyFunction(val def: St.Def, val globals: MutableMap<String, Any?>, val bound: Any? = null, val boundCount: Int = 0)

internal class Bound(val fn: Any?, val self: Any?)

internal class ClassMethod(val fn: PyFunction)
internal class StaticMethod(val fn: PyFunction)

private object Unset

// -------------------------------------------------------------------------------------------------------------
// Conversions

internal fun typeName(v: Any?): String = when (v) {
    null -> "None"
    is Boolean -> "bool"
    is Long -> "int"
    is Double -> "float"
    is String -> "str"
    is PyArr -> "array"
    is PyTuple -> "tuple"
    is PyList -> "list"
    is PyDict -> "dict"
    is PyOhlc -> "OHLC"
    is PyClass -> "class ${v.name}"
    else -> v::class.simpleName ?: "object"
}

internal fun err(msg: String, line: Int?): Nothing = throw ScriptError(msg, line)

internal fun num(v: Any?, line: Int): Double = when (v) {
    is Double -> v
    is Long -> v.toDouble()
    is Boolean -> if (v) 1.0 else 0.0
    else -> err("expected a number, got ${typeName(v)}", line)
}

internal fun isNum(v: Any?) = v is Double || v is Long || v is Boolean

internal fun toInt(v: Any?, line: Int): Long = when (v) {
    is Long -> v
    is Boolean -> if (v) 1 else 0
    is Double -> if (v == floor(v) && v.isFinite()) v.toLong() else err("expected a whole number, got $v", line)
    else -> err("expected a whole number, got ${typeName(v)}", line)
}

internal fun truthy(v: Any?, line: Int): Boolean = when (v) {
    null -> false
    is Boolean -> v
    is Long -> v != 0L
    is Double -> v != 0.0
    is String -> v.isNotEmpty()
    is PyTuple -> v.items.isNotEmpty()
    is PyList -> v.items.isNotEmpty()
    is PyDict -> v.map.isNotEmpty()
    is PyArr -> if (v.size == 1) v.v[0] != 0.0 else err("the truth value of an array is ambiguous: use ops.where, & or |", line)
    else -> true
}

/** Dict keys: numbers by value, so 1 and 1.0 are the same key, as in Python. */
internal fun key(v: Any?): Any? = when (v) {
    is Long -> v.toDouble()
    is Boolean -> if (v) 1.0 else 0.0
    else -> v
}

internal fun iterate(v: Any?, line: Int): List<Any?> = when (v) {
    is PyTuple -> v.items
    is PyList -> v.items.toList()
    is PyDict -> v.map.keys.toList()
    is String -> v.map { it.toString() }
    is PyArr -> v.v.map { if (v.bool) it != 0.0 else it }
    is LongRange -> v.map { it }
    is LongProgression -> v.map { it }
    else -> err("${typeName(v)} can't be looped over", line)
}

internal fun arrOf(v: Any?, n: Int, line: Int): DoubleArray = when (v) {
    is PyArr -> if (v.size == n) v.v else err("arrays of different lengths (${v.size} and $n)", line)
    else -> DoubleArray(n) { num(v, line) }
}

/** The common length of the arrays among [vs], or -1 when all are scalars. */
internal fun lengthOf(vararg vs: Any?): Int = vs.filterIsInstance<PyArr>().map { it.size }.maxOrNull() ?: -1

private fun pyMod(a: Double, b: Double): Double {
    if (b == 0.0) return Double.NaN
    val r = a % b
    return if (r != 0.0 && (r < 0) != (b < 0)) r + b else r
}

private fun pyFloorDiv(a: Double, b: Double): Double = if (b == 0.0) (if (a == 0.0 || a.isNaN()) Double.NaN else a / b) else floor(a / b)

/** a op b for scalars, Python semantics. */
private fun scalarBin(op: String, a: Any?, b: Any?, line: Int): Any? {
    if (a is String && b is String && op == "+") return a + b
    if (a is String && op == "%") return pyFormat(a, b)
    if ((a is String && (b is Long || b is Boolean)) && op == "*") return a.repeat(toInt(b, line).toInt())
    if (a is PyTuple && b is PyTuple && op == "+") return PyTuple(a.items + b.items)
    if (a is PyList && b is PyList && op == "+") return PyList((a.items + b.items).toMutableList())
    if (!isNum(a) || !isNum(b)) err("can't use $op on ${typeName(a)} and ${typeName(b)}", line)
    val ints = (a is Long || a is Boolean) && (b is Long || b is Boolean)
    if (ints && op in setOf("&", "|", "^") && a is Boolean && b is Boolean) {
        return when (op) { "&" -> a && b; "|" -> a || b; else -> a != b }
    }
    if (ints) {
        val x = toInt(a, line)
        val y = toInt(b, line)
        return when (op) {
            "+" -> x + y
            "-" -> x - y
            "*" -> x * y
            "/" -> if (y == 0L) err("division by zero", line) else x.toDouble() / y
            "//" -> if (y == 0L) err("integer division by zero", line) else x.floorDiv(y)
            "%" -> if (y == 0L) err("integer modulo by zero", line) else x.mod(y)
            "**" -> if (y >= 0) x.toDouble().pow(y.toDouble()).toLong() else x.toDouble().pow(y.toDouble())
            "&" -> x and y
            "|" -> x or y
            "^" -> x xor y
            "<<" -> x shl y.toInt()
            ">>" -> x shr y.toInt()
            else -> err("unsupported operator $op", line)
        }
    }
    val x = num(a, line)
    val y = num(b, line)
    return when (op) {
        "+" -> x + y
        "-" -> x - y
        "*" -> x * y
        "/" -> if (y == 0.0) err("float division by zero", line) else x / y
        "//" -> if (y == 0.0) err("float floor division by zero", line) else floor(x / y)
        "%" -> if (y == 0.0) err("float modulo by zero", line) else pyMod(x, y)
        "**" -> x.pow(y)
        else -> err("can't use $op on floats", line)
    }
}

/** numpy elementwise: a op b where at least one is an array. */
private fun arrayBin(op: String, a: Any?, b: Any?, line: Int): PyArr {
    val n = lengthOf(a, b)
    val x = arrOf(a, n, line)
    val y = arrOf(b, n, line)
    val bothBool = (a as? PyArr)?.bool ?: (a is Boolean) && ((b as? PyArr)?.bool ?: (b is Boolean))
    return when (op) {
        "&", "|", "^" -> {
            if (!bothBool) err("& | ^ on arrays need true/false arrays (comparisons); for numbers use ops.where", line)
            PyArr(DoubleArray(n) {
                val p = x[it] != 0.0
                val q = y[it] != 0.0
                if (when (op) { "&" -> p && q; "|" -> p || q; else -> p != q }) 1.0 else 0.0
            }, bool = true)
        }
        else -> PyArr(DoubleArray(n) {
            val p = x[it]
            val q = y[it]
            when (op) {
                "+" -> p + q
                "-" -> p - q
                "*" -> p * q
                "/" -> p / q
                "//" -> pyFloorDiv(p, q)
                "%" -> pyMod(p, q)
                "**" -> p.pow(q)
                else -> err("unsupported operator $op on arrays", line)
            }
        })
    }
}

internal fun binop(op: String, a: Any?, b: Any?, line: Int): Any? =
    if (a is PyArr || b is PyArr) arrayBin(op, a, b, line) else scalarBin(op, a, b, line)

internal fun compare(op: String, a: Any?, b: Any?, line: Int): Any? {
    if (a is PyArr || b is PyArr) {
        if (op !in setOf("<", ">", "<=", ">=", "==", "!=")) err("can't use '$op' with arrays", line)
        val n = lengthOf(a, b)
        val x = arrOf(a, n, line)
        val y = arrOf(b, n, line)
        return PyArr(DoubleArray(n) { i -> if (cmp(op, x[i], y[i])) 1.0 else 0.0 }, bool = true)
    }
    return when (op) {
        "==" -> eq(a, b)
        "!=" -> !eq(a, b)
        "is" -> a === b || (a == null && b == null) || (a is Boolean && a == b)
        "is not" -> !(a === b || (a == null && b == null) || (a is Boolean && a == b))
        "in" -> contains(b, a, line)
        "not in" -> !contains(b, a, line)
        else -> when {
            isNum(a) && isNum(b) -> cmp(op, num(a, line), num(b, line))
            a is String && b is String -> cmp(op, a.compareTo(b).toDouble(), 0.0)
            else -> err("can't compare ${typeName(a)} and ${typeName(b)} with $op", line)
        }
    }
}

private fun cmp(op: String, x: Double, y: Double) = when (op) {
    "<" -> x < y
    ">" -> x > y
    "<=" -> x <= y
    ">=" -> x >= y
    "==" -> x == y
    else -> x != y
}

internal fun eq(a: Any?, b: Any?): Boolean = when {
    isNum(a) && isNum(b) -> num(a, 0) == num(b, 0)
    a is PyTuple && b is PyTuple -> a.items.size == b.items.size && a.items.zip(b.items).all { (x, y) -> eq(x, y) }
    a is PyList && b is PyList -> a.items.size == b.items.size && a.items.zip(b.items).all { (x, y) -> eq(x, y) }
    else -> a == b
}

private fun contains(container: Any?, item: Any?, line: Int): Boolean = when (container) {
    is PyDict -> key(item) in container.map.keys.map { key(it) }
    is String -> item is String && item in container
    is PyTuple, is PyList, is PyArr -> iterate(container, line).any { eq(it, item) }
    else -> err("'in' needs a list, tuple, dict or string, got ${typeName(container)}", line)
}

/** Python's `%` string formatting, for the common cases (%s %d %f %.2f). */
internal fun pyFormat(fmt: String, args: Any?): String {
    val values = (args as? PyTuple)?.items ?: listOf(args)
    var k = 0
    return Regex("%(\\.(\\d+))?([sdfgr%])").replace(fmt) { m ->
        if (m.groupValues[3] == "%") return@replace "%"
        val v = values.getOrNull(k++)
        when (m.groupValues[3]) {
            "d" -> (v as? Number)?.toLong()?.toString() ?: str(v)
            "f" -> io.github.damarxrider.tradebot.ui.formatFixed((v as? Number)?.toDouble() ?: 0.0, m.groupValues[2].toIntOrNull() ?: 6)
            else -> str(v)
        }
    }
}

internal fun str(v: Any?): String = when (v) {
    null -> "None"
    is Boolean -> if (v) "True" else "False"
    is Double -> io.github.damarxrider.tradebot.account.pyFloat(v)
    is String -> v
    is PyTuple -> v.items.joinToString(", ", "(", if (v.items.size == 1) ",)" else ")") { repr(it) }
    is PyList -> v.items.joinToString(", ", "[", "]") { repr(it) }
    is PyDict -> v.map.entries.joinToString(", ", "{", "}") { "${repr(it.key)}: ${repr(it.value)}" }
    is PyArr -> "array(${v.size})"
    else -> v.toString()
}

internal fun repr(v: Any?): String = if (v is String) "'$v'" else str(v)

// -------------------------------------------------------------------------------------------------------------
// Execution

private sealed class Flow {
    object Normal : Flow()
    object Break : Flow()
    object Continue : Flow()
    class Return(val value: Any?) : Flow()
}

/** Runs a script's statements; [modules] resolves imports (see [ScriptModules]). */
internal class Interpreter(private val modules: (String, Int) -> PyModule) {
    val globals = LinkedHashMap<String, Any?>()
    private var steps = 0L

    fun run(stmts: List<St>) {
        exec(stmts, globals, null)
    }

    private fun tick(line: Int) {
        if (++steps > MAX_STEPS) err("the script runs too long (more than $MAX_STEPS steps): is there an endless loop?", line)
    }

    private fun lookup(name: String, locals: MutableMap<String, Any?>, cls: MutableMap<String, Any?>?, line: Int): Any? {
        if (name in locals) return locals[name]
        if (cls != null && name in cls) return cls[name]
        if (name in globals) return globals[name]
        BUILTINS[name]?.let { return it }
        err("name '$name' is not defined", line)
    }

    private fun exec(stmts: List<St>, locals: MutableMap<String, Any?>, cls: LinkedHashMap<String, Any?>?): Flow {
        for (s in stmts) {
            tick(s.line)
            val f = execOne(s, locals, cls)
            if (f !== Flow.Normal) return f
        }
        return Flow.Normal
    }

    private fun execOne(s: St, locals: MutableMap<String, Any?>, cls: LinkedHashMap<String, Any?>?): Flow {
        val scope = cls ?: locals
        when (s) {
            is St.Expr -> eval(s.e, locals, cls)
            is St.Pass -> Unit
            is St.Break -> return Flow.Break
            is St.Continue -> return Flow.Continue
            is St.Return -> return Flow.Return(s.value?.let { eval(it, locals, cls) })
            is St.Raise -> err(s.e?.let { e -> (eval(e, locals, cls) as? PyObject)?.attrs?.get("message")?.let { str(it) } ?: "an error was raised" } ?: "an error was raised", s.line)
            is St.Assert -> if (!truthy(eval(s.test, locals, cls), s.line)) err("assertion failed" + (s.msg?.let { ": " + str(eval(it, locals, cls)) } ?: ""), s.line)
            is St.Assign -> {
                val v = eval(s.value, locals, cls)
                s.targets.forEach { assign(it, v, locals, cls) }
            }
            is St.AugAssign -> {
                val cur = eval(s.target, locals, cls)
                assign(s.target, binop(s.op, cur, eval(s.value, locals, cls), s.line), locals, cls)
            }
            is St.If -> return if (truthy(eval(s.test, locals, cls), s.line)) exec(s.body, locals, cls) else exec(s.orElse, locals, cls)
            is St.For -> {
                for (item in iterate(eval(s.iter, locals, cls), s.line)) {
                    assign(s.target, item, locals, cls)
                    when (val f = exec(s.body, locals, cls)) {
                        Flow.Break -> break
                        is Flow.Return -> return f
                        else -> Unit
                    }
                }
            }
            is St.While -> {
                while (truthy(eval(s.test, locals, cls), s.line)) {
                    tick(s.line)
                    when (val f = exec(s.body, locals, cls)) {
                        Flow.Break -> break
                        is Flow.Return -> return f
                        else -> Unit
                    }
                }
            }
            is St.Def -> {
                var fn: Any? = PyFunction(s, globals)
                for (d in s.decorators.reversed()) {
                    fn = when ((d as? Ex.Name)?.id ?: (d as? Ex.Attr)?.name) {
                        "classmethod" -> ClassMethod(fn as PyFunction)
                        "staticmethod" -> StaticMethod(fn as PyFunction)
                        "property", "abstractmethod", "lru_cache", "cache" -> fn
                        else -> call(eval(d, locals, cls), listOf(fn), emptyMap(), s.line)
                    }
                }
                scope[s.name] = fn
            }
            is St.ClassDef -> {
                val bases = s.bases.map { eval(it, locals, cls) }
                val ns = LinkedHashMap<String, Any?>()
                exec(s.body, LinkedHashMap(), ns)
                scope[s.name] = PyClass(s.name, bases, ns)
            }
            is St.Import -> {
                val m = modules(s.module, s.line)
                if (s.asName != null) scope[s.asName] = m
                else scope[s.module.substringBefore('.')] = if ('.' in s.module) modules(s.module.substringBefore('.'), s.line) else m
            }
            is St.FromImport -> {
                for ((n, alias) in s.names) {
                    val m = runCatching { modules(s.module, s.line) }.getOrNull()
                    scope[alias] = when {
                        m != null && n in m.attrs -> m.attrs[n]
                        m != null -> runCatching { modules("${s.module}.$n", s.line) }.getOrNull() ?: err("'$n' is not available from ${s.module} on the phone", s.line)
                        else -> modules("${s.module}.$n", s.line)
                    }
                }
            }
        }
        return Flow.Normal
    }

    private fun assign(target: Ex, v: Any?, locals: MutableMap<String, Any?>, cls: MutableMap<String, Any?>?) {
        when (target) {
            is Ex.Name -> (cls ?: locals)[target.id] = v
            is Ex.Tuple, is Ex.ListLit -> {
                val ts = (target as? Ex.Tuple)?.items ?: (target as Ex.ListLit).items
                val vs = iterate(v, target.line)
                if (vs.size != ts.size) err("expected ${ts.size} values to unpack, got ${vs.size}", target.line)
                ts.zip(vs).forEach { (t, x) -> assign(t, x, locals, cls) }
            }
            is Ex.Attr -> {
                when (val o = eval(target.obj, locals, cls)) {
                    is PyObject -> o.attrs[target.name] = v
                    is PyClass -> o.attrs[target.name] = v
                    else -> err("can't set attributes on ${typeName(o)}", target.line)
                }
            }
            is Ex.Item -> setItem(eval(target.obj, locals, cls), target.index, v, locals, cls, target.line)
            else -> err("can't assign to this", target.line)
        }
    }

    private fun setItem(obj: Any?, index: Ex, v: Any?, locals: MutableMap<String, Any?>, cls: MutableMap<String, Any?>?, line: Int) {
        when (obj) {
            is PyDict -> obj.map[key(eval(index, locals, cls)).let { if (it is Double && obj.map.keys.none { k -> k is Double }) it else it }] = v
            is PyList -> obj.items[normIndex(toInt(eval(index, locals, cls), line), obj.items.size, line)] = v
            is PyArr -> {
                if (index is Ex.Slice) {
                    val (lo, hi, step) = sliceBounds(index, obj.size, locals, cls)
                    val idx = (lo until hi step step).toList()
                    val src = if (v is PyArr) v.v else DoubleArray(idx.size) { num(v, line) }
                    if (src.size != idx.size) err("can't assign ${src.size} values to a slice of ${idx.size}", line)
                    idx.forEachIndexed { k, i -> obj.v[i] = src[k] }
                    return
                }
                val ix = eval(index, locals, cls)
                if (ix is PyArr && ix.bool) {
                    if (ix.size != obj.size) err("the mask has ${ix.size} values, the array ${obj.size}", line)
                    val src = v as? PyArr
                    var k = 0
                    for (i in 0 until obj.size) if (ix.v[i] != 0.0) obj.v[i] = if (src != null) src.v[k++] else num(v, line)
                } else obj.v[normIndex(toInt(ix, line), obj.size, line)] = if (v is Boolean) (if (v) 1.0 else 0.0) else num(v, line)
            }
            else -> err("${typeName(obj)} doesn't support item assignment", line)
        }
    }

    private fun normIndex(i: Long, n: Int, line: Int): Int {
        val k = if (i < 0) i + n else i
        if (k < 0 || k >= n) err("index $i is out of range for length $n", line)
        return k.toInt()
    }

    private fun sliceBounds(s: Ex.Slice, n: Int, locals: MutableMap<String, Any?>, cls: MutableMap<String, Any?>?): Triple<Int, Int, Int> {
        fun bound(e: Ex?, default: Int): Int {
            val v = e?.let { eval(it, locals, cls) } ?: return default
            val i = toInt(v, s.line)
            return (if (i < 0) maxOf(0, n + i.toInt()) else minOf(n.toLong(), i).toInt())
        }
        val step = s.step?.let { toInt(eval(it, locals, cls), s.line).toInt() } ?: 1
        if (step <= 0) err("slices need a positive step on the phone", s.line)
        return Triple(bound(s.lo, 0), bound(s.hi, n), step)
    }

    fun eval(e: Ex, locals: MutableMap<String, Any?>, cls: MutableMap<String, Any?>?): Any? = when (e) {
        is Ex.Num -> if (e.isInt && abs(e.v) < 9e15) e.v.toLong() else e.v
        is Ex.Str -> e.v
        is Ex.Const -> e.v
        is Ex.Name -> lookup(e.id, locals, cls, e.line)
        is Ex.Tuple -> PyTuple(e.items.map { eval(it, locals, cls) })
        is Ex.ListLit -> PyList(e.items.map { eval(it, locals, cls) }.toMutableList())
        is Ex.DictLit -> PyDict(LinkedHashMap<Any?, Any?>().also { m -> e.items.forEach { (k, v) -> m[keyLiteral(eval(k, locals, cls))] = eval(v, locals, cls) } })
        is Ex.Attr -> attr(eval(e.obj, locals, cls), e.name, e.line)
        is Ex.Item -> item(eval(e.obj, locals, cls), e.index, locals, cls, e.line)
        is Ex.Slice -> err("a slice can only be used inside [ ]", e.line)
        is Ex.Call -> {
            val fn = eval(e.fn, locals, cls)
            val args = e.args.map { eval(it, locals, cls) }.toMutableList()
            e.star?.let { args.addAll(iterate(eval(it, locals, cls), e.line)) }
            val kw = LinkedHashMap<String, Any?>()
            e.kwargs.forEach { (k, v) -> kw[k] = eval(v, locals, cls) }
            e.starStar?.let { d -> (eval(d, locals, cls) as? PyDict)?.map?.forEach { (k, v) -> kw[str(k)] = v } ?: err("** needs a dict", e.line) }
            call(fn, args, kw, e.line)
        }
        is Ex.Bin -> binop(e.op, eval(e.a, locals, cls), eval(e.b, locals, cls), e.line)
        is Ex.Unary -> {
            val v = eval(e.a, locals, cls)
            when (e.op) {
                "not" -> !truthy(v, e.line)
                "-" -> when (v) { is PyArr -> PyArr(DoubleArray(v.size) { -v.v[it] }); is Long -> -v; is Boolean -> if (v) -1L else 0L; else -> -num(v, e.line) }
                "+" -> v
                else -> when (v) { // ~
                    is PyArr -> if (v.bool) PyArr(DoubleArray(v.size) { if (v.v[it] != 0.0) 0.0 else 1.0 }, bool = true) else err("~ on a number array; use it on true/false arrays", e.line)
                    is Boolean -> (if (v) 1L else 0L).inv()
                    is Long -> v.inv()
                    else -> err("~ needs an integer or a true/false array", e.line)
                }
            }
        }
        is Ex.Compare -> {
            var left = eval(e.first, locals, cls)
            var result: Any? = true
            for ((k, op) in e.ops.withIndex()) {
                val right = eval(e.rest[k], locals, cls)
                val r = compare(op, left, right, e.line)
                result = if (k == 0) r else if (r is PyArr || result is PyArr) binop("&", result, r, e.line) else (result as Boolean && r as Boolean)
                if (result == false) break
                left = right
            }
            result
        }
        is Ex.BoolOp -> {
            val a = eval(e.a, locals, cls)
            if (e.op == "and") (if (!truthy(a, e.line)) a else eval(e.b, locals, cls)) else (if (truthy(a, e.line)) a else eval(e.b, locals, cls))
        }
        is Ex.IfExp -> if (truthy(eval(e.test, locals, cls), e.line)) eval(e.yes, locals, cls) else eval(e.no, locals, cls)
        is Ex.Lambda -> PyCallable { args, _, line ->
            val l = LinkedHashMap(locals)
            e.params.forEachIndexed { i, p -> l[p] = args.getOrElse(i) { err("missing argument '$p'", line) } }
            eval(e.body, l, cls)
        }
    }

    /** Dict literal keys: numbers keep their value (labels use {1: "...", -1: "..."}). */
    private fun keyLiteral(k: Any?): Any? = key(k)

    private fun item(obj: Any?, index: Ex, locals: MutableMap<String, Any?>, cls: MutableMap<String, Any?>?, line: Int): Any? {
        if (index is Ex.Slice) {
            return when (obj) {
                is PyArr -> { val (lo, hi, st) = sliceBounds(index, obj.size, locals, cls); PyArr((lo until hi step st).map { obj.v[it] }.toDoubleArray(), obj.bool) }
                is PyList -> { val (lo, hi, st) = sliceBounds(index, obj.items.size, locals, cls); PyList((lo until hi step st).map { obj.items[it] }.toMutableList()) }
                is PyTuple -> { val (lo, hi, st) = sliceBounds(index, obj.items.size, locals, cls); PyTuple((lo until hi step st).map { obj.items[it] }) }
                is String -> { val (lo, hi, st) = sliceBounds(index, obj.length, locals, cls); (lo until hi step st).map { obj[it] }.joinToString("") }
                else -> err("${typeName(obj)} can't be sliced", line)
            }
        }
        val ix = eval(index, locals, cls)
        return when (obj) {
            is PyDict -> {
                val k = key(ix)
                obj.map.entries.firstOrNull { key(it.key) == k }?.value ?: if (obj.map.keys.any { key(it) == k }) null else err("key ${repr(ix)} is not in the dict", line)
            }
            is PyList -> obj.items[normIndex(toInt(ix, line), obj.items.size, line)]
            is PyTuple -> obj.items[normIndex(toInt(ix, line), obj.items.size, line)]
            is String -> obj[normIndex(toInt(ix, line), obj.length, line)].toString()
            is PyArr -> when {
                ix is PyArr && ix.bool -> {
                    if (ix.size != obj.size) err("the mask has ${ix.size} values, the array ${obj.size}", line)
                    PyArr(obj.v.filterIndexed { i, _ -> ix.v[i] != 0.0 }.toDoubleArray(), obj.bool)
                }
                else -> obj.v[normIndex(toInt(ix, line), obj.size, line)].let { if (obj.bool) it != 0.0 else it }
            }
            is BuiltinIndicatorsRegistry -> BuiltinIndicator(builtinId(str(ix), line))
            else -> err("${typeName(obj)} can't be indexed", line)
        }
    }

    fun attr(obj: Any?, name: String, line: Int): Any? = when (obj) {
        is PyModule -> if (name in obj.attrs) obj.attrs[name] else err("${obj.name}.$name is not available on the phone", line)
        is PyOhlc -> when (name) {
            "open" -> PyArr(obj.o.open)
            "high" -> PyArr(obj.o.high)
            "low" -> PyArr(obj.o.low)
            "close" -> PyArr(obj.o.close)
            "volume" -> PyArr(obj.o.volume)
            "data" -> PyCallable { a, _, l -> PyArr(obj.o.data(str(a.getOrNull(0) ?: err("data() needs a column name", l)))) }
            else -> err("the candles have no '$name' (open, high, low, close, volume, data())", line)
        }
        is PyArr -> arrayAttr(obj, name, line)
        is PyClass -> when (val v = obj.lookup(name)) {
            is ClassMethod -> Bound(v.fn, obj)
            is StaticMethod -> v.fn
            null -> if (obj.has(name)) null else baseClassAttr(obj, name, line)
            else -> v
        }
        is PyObject -> obj.attrs[name] ?: when (val v = obj.cls.lookup(name)) {
            is ClassMethod -> Bound(v.fn, obj.cls)
            is StaticMethod -> v.fn
            is PyFunction -> Bound(v, obj)
            null -> if (obj.cls.has(name)) null else baseClassAttr(obj.cls, name, line)
            else -> v
        }
        is BuiltinIndicator -> when (name) {
            "compute" -> PyCallable { a, kw, l -> computeBuiltin(obj.id, a, kw, l) }
            "name" -> obj.id
            "outputs" -> PyTuple(Indicators[obj.id].outputs)
            else -> err("${obj.id}.$name is not available on the phone", line)
        }
        is PyDict -> when (name) {
            "get" -> PyCallable { a, _, _ -> val k = key(a[0]); obj.map.entries.firstOrNull { key(it.key) == k }?.value ?: a.getOrNull(1) }
            "keys" -> PyCallable { _, _, _ -> PyList(obj.map.keys.toMutableList()) }
            "values" -> PyCallable { _, _, _ -> PyList(obj.map.values.toMutableList()) }
            "items" -> PyCallable { _, _, _ -> PyList(obj.map.entries.map { PyTuple(listOf(it.key, it.value)) }.toMutableList()) }
            "update" -> PyCallable { a, kw, _ -> (a.getOrNull(0) as? PyDict)?.let { obj.map.putAll(it.map) }; kw.forEach { (k, v) -> obj.map[k] = v }; null }
            else -> err("dict has no '$name'", line)
        }
        is PyList -> when (name) {
            "append" -> PyCallable { a, _, _ -> obj.items.add(a[0]); null }
            "pop" -> PyCallable { a, _, l -> obj.items.removeAt(normIndex(a.getOrNull(0)?.let { toInt(it, l) } ?: -1L, obj.items.size, l)) }
            else -> err("list has no '$name'", line)
        }
        is String -> when (name) {
            "format" -> PyCallable { a, kw, _ -> var k = 0; Regex("\\{(\\w*)(:[^}]*)?\\}").replace(obj) { m -> str(if (m.groupValues[1].isEmpty()) a.getOrNull(k++) else kw[m.groupValues[1]] ?: a.getOrNull(m.groupValues[1].toIntOrNull() ?: -1)) } }
            "upper" -> PyCallable { _, _, _ -> obj.uppercase() }
            "lower" -> PyCallable { _, _, _ -> obj.lowercase() }
            "startswith" -> PyCallable { a, _, _ -> obj.startsWith(str(a[0])) }
            "endswith" -> PyCallable { a, _, _ -> obj.endsWith(str(a[0])) }
            else -> err("str has no '$name'", line)
        }
        is BuiltinIndicatorsRegistry -> when (name) {
            "get" -> PyCallable { a, _, l -> BuiltinIndicator(builtinId(str(a[0]), l)) }
            else -> err("INDICATORS.$name is not available on the phone", line)
        }
        else -> err("${typeName(obj)} has no attribute '$name'", line)
    }

    /** What the desktop's BaseIndicator / BaseAlgorithm give a class that doesn't set it. */
    private fun baseClassAttr(c: PyClass, name: String, line: Int): Any? = when (name) {
        "description", "category" -> ""
        "params", "alerts", "labels", "zones", "shades", "styles", "units", "label_help", "level_styles" -> PyDict()
        "outputs" -> PyTuple(listOf("value"))
        "overlay" -> true
        "levels", "hidden", "fills", "market_data" -> PyTuple(emptyList())
        "label_anchor" -> null
        "label_signs", "uses_volume" -> false
        "screenable" -> true
        "__name__" -> c.name
        else -> err("${c.name} has no attribute '$name'", line)
    }

    private fun arrayAttr(a: PyArr, name: String, line: Int): Any? = when (name) {
        "shape" -> PyTuple(listOf(a.size.toLong()))
        "size" -> a.size.toLong()
        "ndim" -> 1L
        "dtype" -> if (a.bool) "bool" else "float64"
        "copy" -> PyCallable { _, _, _ -> PyArr(a.v.copyOf(), a.bool) }
        "astype" -> PyCallable { args, _, _ -> val t = args.getOrNull(0); if (t == "bool" || t === BOOL_TYPE) PyArr(DoubleArray(a.size) { if (a.v[it] != 0.0 && !a.v[it].isNaN()) 1.0 else if (a.v[it].isNaN()) 1.0 else 0.0 }, true) else PyArr(a.v.copyOf()) }
        "sum" -> PyCallable { _, _, _ -> a.v.sum() }
        "mean" -> PyCallable { _, _, _ -> a.v.average() }
        "max" -> PyCallable { _, _, _ -> if (a.v.any { it.isNaN() }) Double.NaN else a.v.maxOrNull() ?: err("max of an empty array", line) }
        "min" -> PyCallable { _, _, _ -> if (a.v.any { it.isNaN() }) Double.NaN else a.v.minOrNull() ?: err("min of an empty array", line) }
        "std" -> PyCallable { _, _, _ -> val m = a.v.average(); sqrt(a.v.sumOf { (it - m) * (it - m) } / a.size) }
        "any" -> PyCallable { _, _, _ -> a.v.any { it != 0.0 } }
        "all" -> PyCallable { _, _, _ -> a.v.all { it != 0.0 } }
        "tolist" -> PyCallable { _, _, _ -> PyList(a.v.map { if (a.bool) it != 0.0 else it }.toMutableList()) }
        "fill" -> PyCallable { args, _, l -> a.v.fill(num(args[0], l)); null }
        else -> err("arrays have no '$name' on the phone", line)
    }

    fun call(fn: Any?, args: List<Any?>, kw: Map<String, Any?>, line: Int): Any? {
        tick(line)
        return when (fn) {
            is PyCallable -> fn.call(args, kw, line)
            is PyFunction -> invoke(fn, args, kw, line)
            is Bound -> call(fn.fn, listOf(fn.self) + args, kw, line)
            is ClassMethod -> err("call a classmethod through its class", line)
            is PyClass -> {
                val obj = PyObject(fn)
                val init = fn.lookup("__init__")
                if (init is PyFunction) invoke(init, listOf(obj) + args, kw, line)
                else if (fn.isA(BASE_INDICATOR) || fn.isA(BASE_ALGORITHM)) obj.attrs["values"] = resolveValues(fn, kw, line)
                obj
            }
            is BuiltinIndicator -> PyObject(PyClass(fn.id, emptyList(), linkedMapOf()), linkedMapOf("values" to PyDict(LinkedHashMap(kw))))
            is Marker -> PyObject(PyClass(fn.name, listOf(fn), linkedMapOf()))
            else -> err("${typeName(fn)} is not callable", line)
        }
    }

    /** `self.values` of an indicator or algorithm instance: the defaults with the given ones on top. */
    fun resolveValues(c: PyClass, kw: Map<String, Any?>, line: Int): PyDict {
        val params = attr(c, "params", line) as? PyDict ?: PyDict()
        val out = LinkedHashMap<Any?, Any?>()
        params.map.forEach { (k, p) ->
            val spec = p as? PyParam ?: err("params of ${c.name}: '$k' is not a Param", line)
            val v = kw[str(k)] ?: spec.default
            out[k] = if (spec.integer) toInt(v, line) else num(v, line)
        }
        return PyDict(out)
    }

    fun invoke(fn: PyFunction, args: List<Any?>, kw: Map<String, Any?>, line: Int): Any? {
        val l = LinkedHashMap<String, Any?>()
        val ps = fn.def.params
        var ai = 0
        val extraKw = LinkedHashMap(kw)
        for (p in ps) {
            when (p.star) {
                1 -> { l[p.name] = PyTuple(args.drop(ai)); ai = args.size }
                2 -> Unit
                else -> l[p.name] = when {
                    ai < args.size -> args[ai++]
                    p.name in extraKw -> extraKw.remove(p.name)
                    p.default != null -> eval(p.default, LinkedHashMap(), null)
                    else -> err("${fn.def.name}() is missing the argument '${p.name}'", line)
                }
            }
        }
        val kwParam = ps.firstOrNull { it.star == 2 }
        if (kwParam != null) l[kwParam.name] = PyDict(LinkedHashMap<Any?, Any?>(extraKw))
        else if (extraKw.isNotEmpty()) err("${fn.def.name}() got an unexpected argument '${extraKw.keys.first()}'", line)
        if (ai < args.size && ps.none { it.star == 1 }) err("${fn.def.name}() takes ${ps.size} arguments but got ${args.size}", line)
        return when (val f = exec(fn.def.body, l, null)) {
            is Flow.Return -> f.value
            else -> null
        }
    }

    private fun computeBuiltin(id: String, args: List<Any?>, kw: Map<String, Any?>, line: Int): PyDict {
        val ind = Indicators[id]
        val o = (args.getOrNull(0) as? PyOhlc)?.o ?: err("$id.compute needs the candles first", line)
        val given = LinkedHashMap<String, Double>()
        args.drop(1).forEachIndexed { i, v -> given[ind.params.getOrNull(i)?.name ?: err("$id.compute got too many arguments", line)] = num(v, line) }
        kw.forEach { (k, v) -> given[k] = num(v, line) }
        val out = try {
            ind.compute(o, given)
        } catch (e: IllegalArgumentException) {
            err("$id: ${e.message}", line)
        }
        return PyDict(LinkedHashMap<Any?, Any?>(out.mapValues { PyArr(it.value) }))
    }

    companion object {
        const val MAX_STEPS = 20_000_000L
    }
}

internal object BuiltinIndicatorsRegistry

internal val BOOL_TYPE = Marker("bool")

/** Desktop indicator class names (tradebot.indicators.*) to their ids, for `from tradebot.indicators.builtin import RSI`. */
internal val DESKTOP_CLASSES = mapOf(
    "ActiveAddresses" to "active_addresses", "ADX" to "adx", "ATR" to "atr", "AnchoredVWAP" to "avwap", "Bollinger" to "bbands", "Candles" to "candles",
    "CCI" to "cci", "ChartPatterns" to "chart_patterns", "Donchian" to "donchian", "ElliottWaves" to "elliott", "EMA" to "ema",
    "ExchangeNetFlow" to "exchange_netflow", "FearGreed" to "fear_greed", "Funding" to "funding", "Halving" to "halving", "Ichimoku" to "ichimoku",
    "Keltner" to "keltner", "MACross" to "ma_cross", "MACD" to "macd", "MFI" to "mfi", "Momentum" to "momentum", "MVRV" to "mvrv",
    "NewsSentiment" to "news_sentiment", "OBV" to "obv", "OpenInterestChange" to "oi_change", "OpenInterest" to "open_interest", "Pivots" to "pivots",
    "ParabolicSAR" to "psar", "Regime" to "regime", "ROC" to "roc", "RSI" to "rsi", "SMA" to "sma", "StochasticShortWaves" to "ssw",
    "Stochastic" to "stoch", "Supertrend" to "supertrend", "SupportResistance" to "support_resistance", "Volume" to "volume",
    "VolumeLevels" to "volume_levels", "VolumeProfile" to "volume_profile", "VolumeRatio" to "volume_ratio", "VWAP" to "vwap", "WilliamsR" to "williams_r",
)

internal fun builtinId(name: String, line: Int): String =
    Indicators.find(name)?.id ?: err("there is no indicator '$name' on the phone", line)
