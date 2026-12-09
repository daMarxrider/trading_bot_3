// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.sync.Tombstones
import io.github.damarxrider.tradebot.sync.fillData
import io.github.damarxrider.tradebot.sync.fillKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.time.Instant

/*
 * The trade journal (desktop #159, src/tradebot/journal.py): every fill with broker, mode (live / paper / dry), symbol,
 * side, amount, price, fee, a note and tags. Realised P&L comes from matching fills first-in-first-out per symbol and
 * mode; every closed piece is a tax lot. A sell without holdings opens a short lot. Fees are split over the lots in
 * proportion to the amount. On the phone the fills are kept in the settings store (a phone places few orders); the
 * desktop's CSV export can be imported to see its fills here.
 */

const val LONG_TERM_DAYS = 365

val FILL_COLUMNS = listOf("id", "time", "mode", "broker", "bot", "symbol", "side", "amount", "price", "fee", "order_id", "status", "note", "tags")
val LOT_COLUMNS = listOf("year", "symbol", "mode", "direction", "amount", "open_time", "close_time", "open_price", "close_price", "cost", "proceeds", "fees", "pnl", "days", "term")

data class Fill(
    val id: Int,
    /** Epoch milliseconds, UTC. */
    val time: Long,
    val mode: String,
    val broker: String,
    val bot: String,
    val symbol: String,
    val side: String,
    val amount: Double,
    val price: Double,
    val fee: Double,
    val orderId: String = "",
    val status: String = "",
    val note: String = "",
    val tags: String = "",
) {
    val tagList: List<String> get() = tagList(tags)
}

fun tagList(tags: String): List<String> = tags.split(',').map { it.trim() }.filter { it.isNotEmpty() }

/** A closed (matched) piece of a position. */
data class Lot(
    val symbol: String,
    val mode: String,
    val direction: String,
    val amount: Double,
    val openTime: Long,
    val closeTime: Long,
    val openPrice: Double,
    val closePrice: Double,
    val fees: Double,
    val closeId: Int = 0,
) {
    val cost: Double get() = amount * (if (direction == "long") openPrice else closePrice)
    val proceeds: Double get() = amount * (if (direction == "long") closePrice else openPrice)
    val pnl: Double get() = proceeds - cost - fees
    val days: Double get() = (closeTime - openTime) / 86_400_000.0
    val term: String get() = if (days > LONG_TERM_DAYS) "long" else "short"
    val year: Int get() = Day.ofMillis(closeTime).year
}

/** A still open piece: [fee] is what is still to be charged for it. */
data class OpenPiece(val symbol: String, val mode: String, val direction: String, val amount: Double, val price: Double, val time: Long, val fee: Double)

private class Book(val sign: Int, var amount: Double, val price: Double, val time: Long, var fee: Double)

/** Match fills FIFO per (symbol, mode): the closed lots (oldest close first) and the open pieces. */
fun fifoLots(fills: List<Fill>): Pair<List<Lot>, List<OpenPiece>> {
    val books = LinkedHashMap<Pair<String, String>, MutableList<Book>>()
    val lots = mutableListOf<Lot>()
    for (f in fills.sortedWith(compareBy({ it.time }, { it.id }))) {
        val book = books.getOrPut(f.symbol to f.mode) { mutableListOf() }
        val sign = if (f.side == "buy") 1 else -1
        var left = f.amount
        val total = f.amount
        while (left > 1e-12 && book.isNotEmpty() && book[0].sign != sign) {
            val o = book[0]
            val q = minOf(left, o.amount)
            val share = q / o.amount
            val fee = f.fee * q / total + o.fee * share
            lots += Lot(f.symbol, f.mode, if (o.sign > 0) "long" else "short", q, o.time, f.time, o.price, f.price, fee, f.id)
            o.fee -= o.fee * share
            o.amount -= q
            left -= q
            if (o.amount <= 1e-12) book.removeAt(0)
        }
        if (left > 1e-12) book += Book(sign, left, f.price, f.time, f.fee * left / total)
    }
    val opens = books.flatMap { (k, book) -> book.map { OpenPiece(k.first, k.second, if (it.sign > 0) "long" else "short", it.amount, it.price, it.time, it.fee) } }
    return lots.sortedBy { it.closeTime } to opens
}

/** Unrealised P&L per symbol of the open pieces at [prices] (symbols without a price are left out). */
fun unrealised(opens: List<OpenPiece>, prices: Map<String, Double>): Map<String, Double> {
    val out = LinkedHashMap<String, Double>()
    for (o in opens) {
        val px = prices[o.symbol] ?: continue
        out[o.symbol] = (out[o.symbol] ?: 0.0) + (px - o.price) * o.amount * (if (o.direction == "long") 1 else -1) - o.fee
    }
    return out
}

data class YearSummary(
    val year: Int, val lots: Int, val proceeds: Double, val cost: Double, val fees: Double,
    val gains: Double, val losses: Double, val net: Double, val shortTerm: Double, val longTerm: Double,
)

/** Per year of closing: lots, proceeds, cost, fees, gains, losses, net, and the net split short / long term. */
fun yearlySummary(lots: List<Lot>): List<YearSummary> = lots.groupBy { it.year }.toSortedMap().map { (y, ls) ->
    YearSummary(
        y, ls.size, ls.sumOf { it.proceeds }, ls.sumOf { it.cost }, ls.sumOf { it.fees },
        ls.filter { it.pnl > 0 }.sumOf { it.pnl }, ls.filter { it.pnl <= 0 }.sumOf { it.pnl }, ls.sumOf { it.pnl },
        ls.filter { it.term == "short" }.sumOf { it.pnl }, ls.filter { it.term == "long" }.sumOf { it.pnl },
    )
}

data class JournalSummary(val fills: Int, val lots: Int, val realised: Double, val fees: Double, val winRate: Double?, val unrealised: Double, val open: Int)

/** Python's `datetime.isoformat()` of a UTC time ("2026-11-29T10:00:00+00:00", microseconds when not whole). */
fun isoTime(millis: Long): String {
    val d = Day.ofMillis(millis)
    val ms = ((millis % 86_400_000) + 86_400_000) % 86_400_000
    val h = ms / 3_600_000
    val m = ms / 60_000 % 60
    val s = ms / 1000 % 60
    val frac = ms % 1000
    fun two(n: Long) = n.toString().padStart(2, '0')
    return "$d" + "T${two(h)}:${two(m)}:${two(s)}" + (if (frac != 0L) "." + (frac * 1000).toString().padStart(6, '0') else "") + "+00:00"
}

/** An ISO time as the desktop writes it; one without an offset counts as UTC (desktop `_parse`). */
fun parseIsoTime(text: String): Long {
    val t = text.trim().replace(' ', 'T')
    val withZone = if (Regex("([+-]\\d{2}:?\\d{2}|Z)$").containsMatchIn(t.substringAfter('T', ""))) t else t + "Z"
    return Instant.parse(withZone).toEpochMilliseconds()
}

/** Python's `repr(float)` ("0.1", "1.0", "1e-05", "12345678.9", "1e+16"): the shortest digits, Python's layout. */
fun pyFloat(v: Double): String {
    if (v.isNaN()) return "nan"
    if (v.isInfinite()) return if (v > 0) "inf" else "-inf"
    if (v == 0.0) return if (1.0 / v < 0) "-0.0" else "0.0"
    val sign = if (v < 0) "-" else ""
    val k = kotlin.math.abs(v).toString() // the shortest round-trip digits
    var digits: String
    var point: Int // digits before the decimal point
    if ('E' in k) {
        val (m, e) = k.split('E')
        digits = m.replace(".", "")
        point = m.indexOf('.').let { if (it < 0) m.length else it } + e.toInt()
    } else {
        digits = k.replace(".", "")
        point = k.indexOf('.').let { if (it < 0) k.length else it }
    }
    val lead = digits.indexOfFirst { it != '0' }
    digits = digits.substring(lead)
    point -= lead
    digits = digits.trimEnd('0').ifEmpty { "0" }
    val exp = point - 1
    return sign + when {
        exp in -4..15 -> when {
            point <= 0 -> "0." + "0".repeat(-point) + digits
            point >= digits.length -> digits + "0".repeat(point - digits.length) + ".0"
            else -> digits.substring(0, point) + "." + digits.substring(point)
        }
        else -> digits[0] + (if (digits.length > 1) "." + digits.substring(1) else "") + "e" + (if (exp < 0) "-" else "+") + kotlin.math.abs(exp).toString().padStart(2, '0')
    }
}

private fun csvField(s: String): String = if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s

fun csv(columns: List<String>, rows: List<List<String>>): String =
    (listOf(columns) + rows).joinToString("\r\n", postfix = "\r\n") { r -> r.joinToString(",") { csvField(it) } }

/** Splits CSV text into rows (quotes, doubled quotes, CRLF), with the delimiter given. */
fun parseCsv(text: String, delimiter: Char = ','): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false
    var i = 0
    val s = text.removePrefix("﻿")
    while (i < s.length) {
        val c = s[i]
        when {
            quoted && c == '"' && i + 1 < s.length && s[i + 1] == '"' -> { cell.append('"'); i++ }
            c == '"' -> quoted = !quoted
            !quoted && c == delimiter -> { row += cell.toString(); cell.clear() }
            !quoted && (c == '\n' || c == '\r') -> {
                if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') i++
                row += cell.toString(); cell.clear()
                rows += row; row = mutableListOf()
            }
            else -> cell.append(c)
        }
        i++
    }
    if (cell.isNotEmpty() || row.isNotEmpty()) { row += cell.toString(); rows += row }
    return rows.filter { r -> r.any { it.isNotBlank() } }
}

/** The journal: fills kept under [KEY] in the store. */
class Journal(private val store: KeyValueStore) {
    var fills: List<Fill> = load()
        private set

    private fun load(): List<Fill> = runCatching {
        (Json.parseToJsonElement(store.get(KEY) ?: return emptyList()) as JsonArray).map { e ->
            val o = e.jsonObject
            fun s(k: String) = o[k]?.jsonPrimitive?.content.orEmpty()
            fun d(k: String) = s(k).toDoubleOrNull() ?: 0.0
            Fill(s("id").toInt(), s("time").toLong(), s("mode"), s("broker"), s("bot"), s("symbol"), s("side"), d("amount"), d("price"), d("fee"), s("order_id"), s("status"), s("note"), s("tags"))
        }
    }.getOrDefault(emptyList())

    private fun save() {
        store.put(KEY, JsonArray(fills.map { f ->
            buildJsonObject {
                put("id", f.id); put("time", f.time.toString()); put("mode", f.mode); put("broker", f.broker); put("bot", f.bot)
                put("symbol", f.symbol); put("side", f.side); put("amount", f.amount); put("price", f.price); put("fee", f.fee)
                put("order_id", f.orderId); put("status", f.status); put("note", f.note); put("tags", f.tags)
            }
        }).toString())
    }

    /** Stores one fill; returns its id. */
    fun record(symbol: String, side: String, amount: Double, price: Double, time: Long, fee: Double = 0.0, mode: String = "live", broker: String = "", bot: String = "", orderId: String = "", status: String = "", note: String = "", tags: String = ""): Int {
        val id = (fills.maxOfOrNull { it.id } ?: 0) + 1
        fills = fills + Fill(id, time, mode, broker, bot, symbol, side, amount, price, fee, orderId, status, note, tags)
        save()
        return id
    }

    /**
     * Adds broker fills, skipping those already here: same broker and order id (a re-imported export), or with no
     * id the same time, symbol, side, amount and price. Returns how many were added.
     */
    fun addFills(new: List<Fill>): Int {
        val ids = fills.filter { it.orderId.isNotEmpty() }.map { it.broker to it.orderId }.toMutableSet()
        val keys = fills.map { listOf(it.time, it.symbol, it.side, it.amount, it.price) }.toMutableSet()
        var next = (fills.maxOfOrNull { it.id } ?: 0) + 1
        val out = fills.toMutableList()
        var added = 0
        for (f in new) {
            if (f.orderId.isNotEmpty() && !ids.add(f.broker to f.orderId)) continue
            if (f.orderId.isEmpty() && !keys.add(listOf(f.time, f.symbol, f.side, f.amount, f.price))) continue
            out += f.copy(id = next++)
            added++
        }
        if (added > 0) {
            fills = out
            save()
        }
        return added
    }

    /** Sets the note and / or the tags of a fill; false when there is no such fill. */
    fun annotate(id: Int, note: String? = null, tags: String? = null): Boolean {
        if (fills.none { it.id == id }) return false
        fills = fills.map { f -> if (f.id != id) f else f.copy(note = note ?: f.note, tags = tags?.let { tagList(it).joinToString(", ") } ?: f.tags) }
        save()
        return true
    }

    /** Removes a fill; [keepTombstone] remembers the deletion so a sync takes it to the desktop (#336). */
    fun delete(id: Int, keepTombstone: Boolean = true) {
        val gone = fills.firstOrNull { it.id == id } ?: return
        fills = fills.filter { it.id != id }
        save()
        if (keepTombstone) {
            Tombstones(store).add(fillKey(fillData(gone)), kotlin.time.Clock.System.now().toEpochMilliseconds())
        }
    }

    /** Fills oldest first; [mode] live, paper, dry, or "real" for everything but dry runs. */
    fun fills(mode: String? = null, symbol: String? = null, tag: String? = null): List<Fill> = fills
        .filter { mode == null || (if (mode == "real") it.mode != "dry" else it.mode == mode) }
        .filter { symbol == null || it.symbol == symbol }
        .filter { tag == null || tag in it.tagList }
        .sortedWith(compareBy({ it.time }, { it.id }))

    fun lots(mode: String? = null, year: Int? = null): List<Lot> = fifoLots(fills(mode)).first.filter { year == null || it.year == year }

    /** The fills, each with the realised P&L of the lots it closed (null for a fill that only opened). */
    fun trades(mode: String? = null, symbol: String? = null, tag: String? = null): List<Pair<Fill, Double?>> {
        val realised = HashMap<Int, Double>()
        fifoLots(fills(mode)).first.forEach { realised[it.closeId] = (realised[it.closeId] ?: 0.0) + it.pnl }
        return fills(mode, symbol, tag).map { it to realised[it.id] }
    }

    fun summary(mode: String? = null, prices: Map<String, Double> = emptyMap()): JournalSummary {
        val fs = fills(mode)
        val (lots, opens) = fifoLots(fs)
        return JournalSummary(
            fs.size, lots.size, lots.sumOf { it.pnl }, fs.sumOf { it.fee }, if (lots.isEmpty()) null else lots.count { it.pnl > 0 }.toDouble() / lots.size,
            unrealised(opens, prices).values.sum(), opens.size,
        )
    }

    /** All fills with notes, tags and realised P&L, as the desktop's `export_trades` writes them. */
    fun exportTrades(mode: String? = null): String = csv(FILL_COLUMNS + "pnl", trades(mode).map { (f, pnl) ->
        listOf("${f.id}", isoTime(f.time), f.mode, f.broker, f.bot, f.symbol, f.side, pyFloat(f.amount), pyFloat(f.price), pyFloat(f.fee), f.orderId, f.status, f.note, f.tags, pnl?.let { pyFloat(it) } ?: "")
    })

    /** FIFO tax lots, one row per closed piece, as the desktop's `export_lots`. */
    fun exportLots(mode: String? = null, year: Int? = null): String = csv(LOT_COLUMNS, lots(mode, year).map { l ->
        listOf("${l.year}", l.symbol, l.mode, l.direction, pyFloat(l.amount), isoTime(l.openTime), isoTime(l.closeTime), pyFloat(l.openPrice), pyFloat(l.closePrice),
            pyFloat(l.cost), pyFloat(l.proceeds), pyFloat(l.fees), pyFloat(l.pnl), pyFloat(kotlin.math.round(l.days * 100) / 100), l.term)
    })

    /**
     * Imports the desktop's trades CSV (`journal export`): fills not yet here (same time, symbol, side, amount and
     * price) are added with new ids. Returns (added, skipped as already present); a malformed file throws naming the line.
     */
    fun importTrades(text: String): Pair<Int, Int> {
        val rows = parseCsv(text)
        require(rows.isNotEmpty()) { "The file is empty." }
        val head = rows[0].map { it.trim().lowercase() }
        val need = listOf("time", "symbol", "side", "amount", "price")
        val missing = need.filter { it !in head }
        require(missing.isEmpty()) { "Not a trades export: missing the column${if (missing.size > 1) "s" else ""} ${missing.joinToString()}." }
        fun col(r: List<String>, name: String) = head.indexOf(name).let { if (it < 0 || it >= r.size) "" else r[it].trim() }
        val seen = fills.map { listOf(it.time, it.symbol, it.side, it.amount, it.price) }.toMutableSet()
        var added = 0
        var skipped = 0
        val out = fills.toMutableList()
        var next = (fills.maxOfOrNull { it.id } ?: 0) + 1
        rows.drop(1).forEachIndexed { i, r ->
            val line = i + 2
            val time = runCatching { parseIsoTime(col(r, "time")) }.getOrElse { throw IllegalArgumentException("Line $line: '${col(r, "time")}' is not a time.") }
            fun num(name: String) = col(r, name).ifEmpty { "0" }.toDoubleOrNull() ?: throw IllegalArgumentException("Line $line: $name '${col(r, name)}' is not a number.")
            val side = col(r, "side").lowercase()
            require(side == "buy" || side == "sell") { "Line $line: side must be buy or sell." }
            val key = listOf(time, col(r, "symbol"), side, num("amount"), num("price"))
            if (!seen.add(key)) {
                skipped++
                return@forEachIndexed
            }
            out += Fill(next++, time, col(r, "mode").ifEmpty { "live" }, col(r, "broker"), col(r, "bot"), col(r, "symbol"), side, num("amount"), num("price"), num("fee"), col(r, "order_id"), col(r, "status"), col(r, "note"), col(r, "tags"))
            added++
        }
        fills = out
        save()
        return added to skipped
    }

    companion object {
        const val KEY = "journal.fills"
    }
}
