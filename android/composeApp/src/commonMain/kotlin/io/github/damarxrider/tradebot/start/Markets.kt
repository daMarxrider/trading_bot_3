// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.start

import io.github.damarxrider.tradebot.ui.formatFixed
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.roundToLong

/** A stock market on the map; its label sits at [lon], [lat], near the exchange's city (desktop `markets.Place`). */
data class Place(val symbol: String, val name: String, val city: String, val lon: Double, val lat: Double)

val PLACES = listOf(
    Place("^GSPTSE", "Canada", "Toronto", -100.0, 57.0),
    Place("^GSPC", "S&P 500", "New York", -88.0, 41.0),
    Place("^MXX", "Mexico", "Mexico City", -102.0, 22.0),
    Place("^BVSP", "Brazil", "São Paulo", -50.0, -14.0),
    Place("^FTSE", "FTSE 100", "London", -14.0, 62.0),
    Place("^GDAXI", "DAX", "Frankfurt", 14.0, 45.0),
    Place("^NSEI", "India", "Mumbai", 78.0, 21.0),
    Place("000001.SS", "Shanghai", "Shanghai", 102.0, 38.0),
    Place("^HSI", "Hang Seng", "Hong Kong", 118.0, 16.0),
    Place("^N225", "Nikkei 225", "Tokyo", 144.0, 44.0),
    Place("^AXJO", "Australia", "Sydney", 134.0, -25.0),
)
val AMERICAS = setOf("^GSPTSE", "^GSPC", "^MXX", "^BVSP")

/** Currencies, raw materials and rates. */
val OTHERS = linkedMapOf("GC=F" to "Gold", "BZ=F" to "Oil (Brent)", "EURUSD=X" to "EUR/USD", "^TNX" to "US 10-year rate")

/** The largest coins at Yahoo, for the line, and the pair whose price and chart they stand for. */
val COINS = linkedMapOf(
    "BTC-USD" to ("Bitcoin" to "BTC/USDT"), "ETH-USD" to ("Ether" to "ETH/USDT"), "XRP-USD" to ("XRP" to "XRP/USDT"),
    "BNB-USD" to ("BNB" to "BNB/USDT"), "SOL-USD" to ("Solana" to "SOL/USDT"), "DOGE-USD" to ("Dogecoin" to "DOGE/USDT"),
)

/** Quoted in percent: their change is told in points. */
val RATES = setOf("^TNX")

/** Large funds of every kind (desktop `FUNDS`). */
val FUNDS = linkedMapOf(
    "VT" to "World stocks", "QQQ" to "Nasdaq 100", "IWM" to "Small US companies", "VGK" to "Europe", "EWJ" to "Japan",
    "VWO" to "Emerging markets", "MCHI" to "China", "INDA" to "India",
    "SMH" to "Chip makers", "IBB" to "Biotech", "ITA" to "Defence", "KRE" to "US regional banks", "GDX" to "Gold miners", "ICLN" to "Clean energy",
    "VNQ" to "US real estate", "TLT" to "Long US government bonds", "AGG" to "US bonds", "HYG" to "Risky company bonds", "GLD" to "Gold", "SLV" to "Silver",
)

/** [change] on the day as a share of the price; [opens] and [closes] in epoch milliseconds; [points] the last closes. */
data class MarketQuote(
    val symbol: String,
    val name: String,
    val price: Double,
    val change: Double? = null,
    val opens: Long = 0,
    val closes: Long = 0,
    val points: List<Double> = emptyList(),
) {
    fun openAt(now: Long): Boolean = now in opens until closes

    /** What the chart opens. */
    val charted: String get() = COINS[symbol]?.second ?: symbol
}

enum class Movers(val label: String) { Stocks("Stocks"), Funds("ETFs"), Coins("Coins") }

/** [error]: why the figures are not new. */
data class Overview(
    val quotes: Map<String, MarketQuote> = emptyMap(),
    val movers: Map<Movers, List<MarketQuote>> = emptyMap(),
    val fetched: Long = 0,
    val error: String = "",
) {
    fun places(): List<Pair<Place, MarketQuote>> = PLACES.mapNotNull { p -> quotes[p.symbol]?.let { p to it } }
}

/** The [n] largest rises, largest first, then the [n] largest falls, largest last. */
fun pickMovers(quotes: Collection<MarketQuote>, n: Int = 3): List<MarketQuote> {
    val known = quotes.filter { (it.change ?: 0.0) != 0.0 }.sortedByDescending { it.change }
    return known.filter { it.change!! > 0 }.take(n) + known.filter { it.change!! < 0 }.takeLast(n)
}

/** How the world's stock markets did, in one sentence. */
fun headline(o: Overview): String {
    val changes = o.places().mapNotNull { it.second.change }
    if (changes.isEmpty()) return "The markets"
    for ((n, word) in listOf(changes.count { it > 0 } to "rose", changes.count { it < 0 } to "fell")) {
        when {
            n == changes.size -> return "Stock prices $word everywhere"
            n >= 0.8 * changes.size -> return "Stock prices $word nearly everywhere"
            n >= 0.6 * changes.size -> return "Stock prices $word in most markets"
        }
    }
    return "Stock prices went both ways"
}

private fun listed(names: List<String>, most: Int = 4): String = when {
    names.size > most -> names.take(most).joinToString() + " and ${names.size - most} more"
    names.size > 1 -> names.dropLast(1).joinToString() + " and " + names.last()
    else -> names.first()
}

/** Which exchanges are open, or which opens next as far as the source says: it knows today's hours only. [clock] writes a time. */
fun hours(o: Overview, now: Long, clock: (Long) -> String): String {
    val places = o.places().ifEmpty { return "" }
    val trading = places.filter { it.second.openAt(now) }.map { it.first.city }
    if (trading.isNotEmpty()) return "Open now: ${listed(trading)}"
    val next = places.filter { it.second.opens > now }.minWithOrNull(compareBy({ it.second.opens }, { it.first.city }))
        ?: return "These exchanges are closed. The figures are from each one's last trading day"
    return "These exchanges are closed. ${next.first.city} opens at ${clock(next.second.opens)}"
}

/** Up 1, down -1, unchanged at the shown decimals or unknown 0, with the text: "+0.7%", or the points a rate moved by. */
fun changeText(q: MarketQuote): Pair<Int, String> {
    val change = q.change ?: return 0 to "–"
    val rate = q.symbol in RATES
    val value = if (rate) q.price - q.price / (1 + change) else change * 100
    val digits = if (rate) 2 else 1
    val size = formatFixed(kotlin.math.abs(value), digits)
    val unit = if (rate) " points" else "%"
    return when {
        size.none { it in '1'..'9' } -> 0 to if (rate) "unchanged" else "0.0%"
        value > 0 -> 1 to "+$size$unit"
        else -> -1 to "−$size$unit"
    }
}

fun priceText(q: MarketQuote): String = when {
    q.symbol in RATES -> formatFixed(q.price, 2) + "%"
    q.symbol.endsWith("=X") -> formatFixed(q.price, if (q.price < 20) 4 else 2)
    q.price >= 1000 -> formatFixed(q.price, 0)
    q.price >= 1 -> formatFixed(q.price, 2)
    else -> formatFixed(q.price, (3 - floor(log10(q.price)).toInt()).coerceAtMost(9)) // four figures
}

/**
 * What a portfolio gained on the day, in percent, from each holding's value and its change in percent. Null when less
 * than nine tenths of the holdings' value has a change: the rest could turn the sign.
 */
fun dayPercent(holdings: List<Pair<Double, Double?>>, total: Double): Double? {
    val known = holdings.mapNotNull { (value, change) -> change?.takeIf { it.isFinite() && it > -100 }?.let { value to it } }
    val invested = holdings.sumOf { it.first }
    if (invested <= 0 || total <= 0 || known.sumOf { it.first } < 0.9 * invested) return null
    val gained = known.sumOf { (value, change) -> value - value / (1 + change / 100) }
    return gained / (total - gained) * 100
}

/** A label's place on the map, in pixels. */
data class Box(val x: Float, val y: Float, val width: Float, val height: Float)

/** [boxes] pushed apart until none overlaps another, inside [width] by [height], each as near to its place as that allows. */
fun spread(boxes: List<Box>, width: Float, height: Float, gap: Float): List<Box> {
    fun inside(b: Box) = b.copy(x = b.x.coerceIn(0f, maxOf(width - b.width, 0f)), y = b.y.coerceIn(0f, maxOf(height - b.height, 0f)))
    val out = boxes.map(::inside).toMutableList()
    repeat(200) {
        var moved = false
        for (i in out.indices) for (j in i + 1..out.lastIndex) {
            val a = out[i]
            val b = out[j]
            val dx = minOf(a.x + a.width, b.x + b.width) - maxOf(a.x, b.x) + gap
            val dy = minOf(a.y + a.height, b.y + b.height) - maxOf(a.y, b.y) + gap
            if (dx <= 0 || dy <= 0) continue
            moved = true
            if (dx < dy) {
                val d = (dx / 2 + 0.5f) * if (a.x + a.width / 2 <= b.x + b.width / 2) 1 else -1
                out[i] = inside(a.copy(x = a.x - d))
                out[j] = inside(b.copy(x = b.x + d))
            } else {
                val d = (dy / 2 + 0.5f) * if (a.y + a.height / 2 <= b.y + b.height / 2) 1 else -1
                out[i] = inside(a.copy(y = a.y - d))
                out[j] = inside(b.copy(y = b.y + d))
            }
        }
        if (!moved) return out
    }
    return out
}

/** Where there is land, a sign every three degrees from 168° west, 76° north (from Natural Earth's coastlines, public domain). */
private val LAND = """
..................#...##.#..........##############..........................###.........######........##............
...............##...#..###.##.#.......###########.........................#........##############.#.................
..#######........######.##..######....###########..............####............###############################...#..
..###########################...###....######................#########.#############################################
...########################.##..###....####......##.........###.####################################################
.########################......##.......##................####..#############################################..###..
....#.......##############.....#####........................##...######################################......##.....
.............################.#######..................#...##..#######################################......##......
..............###############.########...............#.##.##############################################............
................###################..##.................###############################################.............
...............######################...................###########..#################################..............
...............##################....................#####..#.####....##############################...##...........
...............#################.....................####..#...#################################.##....#............
................###############.......................##...#.#....###############################..#..#.............
.................##############.......................######........#############################...#...............
...................##########........................#########.##################################...................
..................######.....#......................#####################.#######################...................
...................#####......#.....................################.#####.....#################....................
.....................###......#....................##################.######....##############......................
......................##..#.....#..................##################.######.....####...####........................
........................###........................###################.###.......##......####...#...................
...........................##......................#####################.........##......####.......................
............................#..#####................#####################.........#......#.#.....#..................
...............................######................####################..........#..............#.................
...............................########....................#############..................#...##....................
..............................##########....................###########..................##..###....................
..............................############..................##########....................#..##.#.....#.............
.............................###############................##########.....................#....##....###...........
..............................###############................#########.......................##.......##.#...#......
...............................#############.................#########..............................................
...............................#############.................#########..#...........................##..............
................................###########.................#########..##........................######.#...........
.................................##########..................#######...##.......................##########..........
.................................#########...................#######...#......................#############.........
.................................#######.....................######............................#############........
.................................#######......................#####............................#############........
.................................######........................###.............................####..######.........
................................#####..........................................................#.......####.........
................................#####..................................................................###.........#
................................####.....................................................................#..........
................................###..............................................................................#..
................................##..................................................................................
""".trim('\n').lines()
internal const val LAND_STEP = 3.0

/** The map's dots as longitude and latitude. */
val LAND_DOTS: List<Pair<Double, Double>> by lazy {
    LAND.flatMapIndexed { j, row -> row.mapIndexedNotNull { i, c -> if (c == '#') (-168.0 + LAND_STEP * i) to (76.0 - LAND_STEP * j) else null } }
}
