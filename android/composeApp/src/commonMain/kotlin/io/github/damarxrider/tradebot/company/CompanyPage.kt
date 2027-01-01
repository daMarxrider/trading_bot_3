// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.company

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SearchTarget
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.theme.TradebotColors
import io.github.damarxrider.tradebot.ui.BackgroundLoad
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.ScrollTabs
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.TipIconButton
import io.github.damarxrider.tradebot.ui.Triangle
import io.github.damarxrider.tradebot.ui.chartReadout
import io.github.damarxrider.tradebot.ui.drawReadout
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** What the Company page shows: the chart's symbol ([MarketsState.symbol]), which a pick here changes too (#449). */
class CompanyState(private val client: CompanyClient) {
    var symbol by mutableStateOf("")
        private set
    var company by mutableStateOf<Company?>(null)
        private set

    /** The figures that take longer are on their way. */
    var loadingMore by mutableStateOf(false)
        private set

    /** A chart without a page of its own (a ratio, a currency) leaves what is shown. */
    fun follow(charted: String) {
        if (companySupported(charted) || symbol.isEmpty()) show(charted)
    }

    private fun show(wanted: String) {
        if (wanted == symbol) return
        symbol = wanted
        company = null
        loadingMore = false
    }

    /** Searched for here, or asked for from elsewhere (Start, the chart's Info sheet): the chart's symbol too, if it has a page. */
    fun open(wanted: SymbolInfo, markets: MarketsState) {
        if (companySupported(wanted.symbol) && wanted.symbol != markets.symbol.symbol) markets.chart(wanted)
        show(wanted.symbol)
    }

    suspend fun load() {
        val wanted = symbol.ifEmpty { return }
        val c = client.load(wanted)
        if (symbol != wanted) return
        val known = company
        // what took longer stays while the prices are renewed
        company = if (known == null) c else (if (known.others.isNotEmpty()) c.copy(others = known.others, network = known.network, owners = known.owners) else c)
            .withOlder(if (known.older.isEmpty()) emptyList() else known.years)
        if (c.kind == null) return
        loadingMore = true
        try {
            val more = client.loadMore(c)
            if (symbol == wanted) company = more
        } finally {
            if (symbol == wanted) loadingMore = false
        }
    }
}

/** A bar of the staircase: [start] and [value] in the flow's unit, [depth] steps in. */
data class Stair(val node: Node, val start: Double, val depth: Int)

/**
 * The flow as bars under each other, every one where its part of the bar before lies. Of a company the costs come
 * first and then what is left; a fund and a coin go from the largest part to the smallest.
 */
fun stairs(flow: Flow, costsFirst: Boolean): List<Stair> {
    val out = mutableListOf<Stair>()
    val placed = mutableSetOf<String>()
    fun place(node: Node, start: Double, depth: Int) {
        if (!placed.add(node.id)) return
        out += Stair(node, start, depth)
        // what comes in from outside at this step continues the bar
        val at = flow.nodes.indexOf(node)
        val extra = flow.nodes.getOrNull(at + 1)?.takeIf { it.kind == NodeKind.Extra && it.column == node.column }
        if (extra != null && placed.add(extra.id)) out += Stair(extra, start + node.value, depth)
        var cursor = start
        val children = flow.nodes.mapNotNull { n ->
            val own = flow.links.filter { it.second == n.id && (it.first == node.id || it.first == extra?.id) }.sumOf { it.third }
            if (own <= 0) null else (n to cursor).also { cursor += own }
        }
        val (ends, goesOn) = children.partition { (n, _) -> flow.links.none { it.first == n.id } }
        val order = if (!costsFirst) children else if (goesOn.isNotEmpty()) ends + goesOn else children.filter { it.first.kind != NodeKind.Money } + children.filter { it.first.kind == NodeKind.Money }
        order.forEach { (n, s) -> place(n, s, depth + 1) }
    }
    place(flow.nodes.first(), 0.0, 0)
    return out
}

@Composable
fun CompanyPage(state: CompanyState, markets: MarketsState, today: Day, onOpenChart: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    LaunchedEffect(markets.symbol.symbol) { state.follow(markets.symbol.symbol) }
    BackgroundLoad("company", state, state.symbol) { state.load() }
    val c = state.company
    val search = { markets.openSearch(SearchTarget.Pick("Company, fund or coin") { state.open(it, markets) }) }
    if (c?.kind == null) {
        Column(modifier.fillMaxSize().padding(horizontal = 32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (c == null) "Loading ${state.symbol} …" else "Nothing to show for ${c.symbol}", color = colors.text, style = type.title,
            )
            if (c != null) {
                Text(c.error.ifEmpty { "Yahoo Finance has no figures for it." }, Modifier.padding(vertical = 8.dp), color = colors.muted, style = type.secondary)
                TextButton(onClick = search) { Text("Search") }
            }
        }
        return
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        Header(c, today, search) { onOpenChart(c.symbol) }
        FlowSection(c)
        var group: String? = null
        val shown = remember(c, today) { shownQuestions(c, today) }
        for (q in shown) {
            if (q.group != group) {
                group = q.group
                if (q.group.isNotEmpty()) Heading(q.group)
            }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.border)
            QuestionItem(c.symbol, q)
        }
        val sources = if (c.network.isEmpty()) "Yahoo Finance" else "Yahoo Finance, Coin Metrics, DefiLlama, blockchain.info, Binance, alternative.me and CoinGecko"
        val before = if (c.older.isEmpty()) "" else ", the SEC for the years before ${c.older}"
        val waiting = if (!state.loadingMore) "" else when (c.kind) {
            Kind.Coin -> "Loading its network … "
            Kind.Company -> "Loading its older years … "
            else -> "Loading what it moves with … "
        }
        val old = if (c.error.isEmpty()) "" else " Not up to date: ${c.error}."
        Text("$waiting$sources$before.$old Not investment advice.", Modifier.padding(horizontal = 16.dp, vertical = 12.dp), color = colors.muted, style = type.label)
    }
}

@Composable
private fun Heading(text: String) = Text(
    text, Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp).semantics { heading() },
    color = LocalTradebotColors.current.text, style = LocalTradebotType.current.title,
)

@Composable
private fun Header(c: Company, today: Day, onSearch: () -> Unit, onChart: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(c.name, Modifier.semantics { heading() }, color = colors.text, style = type.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val what = listOf(c.symbol, c.text("industry"), c.text("country"), mapOf(Kind.Fund to "Fund", Kind.Coin to "Crypto")[c.kind].orEmpty())
            Text(what.filter { it.isNotEmpty() }.joinToString(" · "), color = colors.muted, style = type.secondary)
        }
        TipIconButton(TbIcons.Chart, "Open chart", null, onChart)
        TipIconButton(TbIcons.Search, "Another company, fund or coin", null, onSearch)
    }
    val price = c.num("regularMarketPrice") ?: return
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(perShare(price, c.currency, priceDigits(price)), Modifier.padding(end = 12.dp), color = colors.text, style = type.title.copy(fontWeight = FontWeight.SemiBold))
        c.num("regularMarketChangePercent")?.let { ChangeText(it, decimals = 1) }
    }
    val next = c.nextResults(today)
    val cap = c.num("marketCap")?.takeIf { it > 0 && c.kind == Kind.Company }
    val facts = listOfNotNull(cap?.let { "Worth ${big(it, if (c.currency == "GBp") "GBP" else c.currency)}" }, next?.let { "Next results ${it.full}" })
    if (facts.isNotEmpty()) Text(facts.joinToString(" · "), Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
}

private fun colourOf(kind: NodeKind, c: TradebotColors): Color = when (kind) {
    NodeKind.Money -> c.accent
    NodeKind.Paid -> c.series[1 % c.series.size]
    NodeKind.Extra -> c.warn
    NodeKind.Cost -> c.muted
}

@Composable
private fun FlowSection(c: Company) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val flows = remember(c) { if (c.kind == Kind.Company) c.years.mapNotNull { y -> flowOf(c, y)?.let { y.label to it } } else listOfNotNull(flowOf(c, null)?.let { "" to it }) }
    // the year by its name: older ones come in before it
    var chosen by remember(c.symbol) { mutableStateOf<String?>(null) }
    val at = flows.indexOfFirst { it.first == chosen }.takeIf { it >= 0 } ?: flows.lastIndex
    val (label, flow) = flows.getOrNull(at) ?: run {
        Heading(TITLES.getValue(c.kind!!))
        Text(
            when (c.kind) {
                Kind.Fund -> "The source doesn't say what this fund holds."
                Kind.Coin -> "The source has no number of coins for this one."
                else -> "The source has no accounts for this company."
            },
            Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary,
        )
        return
    }
    val first = flow.nodes.first()
    Heading(if (c.kind == Kind.Company) "Where the ${big(first.value, c.books)} of ${first.label.lowercase()} went" else TITLES.getValue(c.kind!!))
    if (flows.size > 1) ScrollTabs(flows.map { it.first }, at, { chosen = flows[it].first })
    val rows = remember(flow) { stairs(flow, costsFirst = c.kind == Kind.Company) }
    val end = rows.maxOf { it.start + it.node.value }
    fun amount(v: Double) = when (c.kind) {
        Kind.Fund -> pct(v, 1)
        Kind.Coin -> count(v)
        else -> big(v, c.books)
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        for (s in rows) {
            val share = if (c.kind == Kind.Fund || s.node === first) "" else " · ${pct(s.node.value / first.value)}"
            Column(
                Modifier.fillMaxWidth().padding(vertical = 5.dp).semantics(mergeDescendants = true) {
                    if (label.isNotEmpty()) stateDescription = label
                },
            ) {
                Row {
                    Text(
                        s.node.label, Modifier.weight(1f), color = if (s.node.kind == NodeKind.Cost) colors.muted else colors.text,
                        style = if (s.node.kind == NodeKind.Money) type.body.copy(fontWeight = FontWeight.Medium) else type.body, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(amount(s.node.value) + share, color = colors.text, style = type.figure)
                }
                val fill = colourOf(s.node.kind, colors)
                Canvas(Modifier.fillMaxWidth().padding(top = 3.dp).height(8.dp)) {
                    val width = max((size.width * s.node.value / end).toFloat(), 2.dp.toPx())
                    drawRect(fill, Offset(min((size.width * s.start / end).toFloat(), size.width - width), 0f), Size(width, size.height))
                }
            }
        }
    }
}

private val TITLES = mapOf(Kind.Company to "Where the sales went", Kind.Fund to "What is inside", Kind.Coin to "How many coins there are")

@Composable
private fun QuestionItem(symbol: String, q: Question) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var open by remember(symbol, q.id) { mutableStateOf(false) }
    val more = q.chart != null || q.details.isNotEmpty() || q.history.isNotEmpty()
    Column(Modifier.fillMaxWidth()) {
        val head = if (!more) Modifier else Modifier.clickable(onClickLabel = if (open) "Hide the details" else "Show the details") { open = !open }
        Row(head.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(q.question, color = colors.muted, style = type.secondary)
                Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (q.trend != 0) {
                        Box(Modifier.semantics { contentDescription = if (q.trend > 0) "up" else "down" }) { Triangle(q.trend > 0, if (q.trend > 0) colors.up else colors.down) }
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(q.answer, color = colors.text, style = type.title)
                }
                Text(q.text, color = colors.muted, style = type.secondary)
            }
            if (more) Icon(if (open) TbIcons.ChevronDown else TbIcons.ChevronRight, null, Modifier.padding(start = 12.dp).size(18.dp), tint = colors.muted)
        }
        if (open) {
            if (q.history.isNotEmpty()) History(q.history, q.text)
            if (q.chart != null && (q.history.isEmpty() || q.chart.kind != ChartKind.Line)) Mini(q.chart)
            q.details.forEach { (name, value) ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)) {
                    Text(name, Modifier.weight(1f).padding(end = 12.dp), color = colors.muted, style = type.secondary)
                    Text(value, color = colors.text, style = type.secondary)
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

private val SPANS = listOf("1 year" to 1, "5 years" to 5, "All" to 0)

/** The points of [years] back from the end; all of them for 0 or when there are none that old. */
fun span(points: List<Point>, years: Int): List<Point> {
    val end = points.last().first.epochDay
    return if (years == 0) points else points.filter { end - it.first.epochDay <= years * 366 }
}

/** The history of an opened question: its series, the time, the chart and what it is, unless the answer [said] so. Hold and drag tells a week's figure. */
@Composable
private fun History(series: List<Series>, said: String) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var which by remember(series.size) { mutableIntStateOf(0) }
    val s = series.getOrElse(which) { series[0] }
    if (series.size > 1) ScrollTabs(series.map { it.name }, which, { which = it })
    else Text(s.name, Modifier.padding(horizontal = 16.dp), color = colors.text, style = type.body)
    val long = s.points.last().first.epochDay - s.points.first().first.epochDay
    // a stretch longer than what there is says nothing new
    val spans = SPANS.filter { (_, years) -> years == 0 || long > years * 300 }
    var years by remember { mutableIntStateOf(5) }
    val chosen = spans.indexOfFirst { it.second == years }.takeIf { it >= 0 } ?: spans.lastIndex
    val points = remember(s, chosen) { span(s.points, spans[chosen].second) }
    Line(s, points)
    if (spans.size > 1) ScrollTabs(spans.map { it.first }, chosen, { years = spans[it].second })
    val text = ((if (s.text in said) "" else s.text) + if (s.weekly) " Averages of a week, until the one from ${s.points.last().first.full}." else "").trim()
    if (text.isNotEmpty()) Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.muted, style = type.label)
}

@Composable
private fun Line(s: Series, points: List<Point>) {
    val colors = LocalTradebotColors.current
    val style = LocalTradebotType.current.label.copy(color = colors.muted)
    val measurer = rememberTextMeasurer()
    var picked by remember(points) { mutableStateOf<Int?>(null) }
    val values = points.map { it.second }
    val marks = remember(points) {
        val lo = values.min()
        val hi = values.max()
        when {
            hi == lo -> listOf(lo - (abs(lo).takeIf { it > 0 } ?: 1.0) / 2, hi + (abs(hi).takeIf { it > 0 } ?: 1.0) / 2)
            else -> roundMarks(if (lo >= 0 && lo < hi * 0.5) 0.0 else lo, hi)
        }
    }
    val words = remember(s, marks, style) { marks.map { measurer.measure(s.say(it), style, maxLines = 1) } }
    val side = words.maxOf { it.size.width }.toFloat()
    val first = points.first()
    val last = points.last()
    Canvas(
        Modifier.fillMaxWidth().height(200.dp).padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { contentDescription = "${s.name} from ${first.first.monthYear}, ${s.say(first.second)}, to ${last.first.monthYear}, ${s.say(last.second)}" }
            .chartReadout(points.size, slots = false, plotWidth = { it - side - 20f }) { picked = it },
    ) {
        val line = words[0].size.height
        val width = size.width - side - 8.dp.toPx()
        val top = line / 2f
        val bottom = size.height - line * 1.6f
        fun y(v: Double) = (bottom - (v - marks.first()) / (marks.last() - marks.first()) * (bottom - top)).toFloat()
        marks.forEachIndexed { i, m ->
            drawLine(colors.grid, Offset(0f, y(m)), Offset(width, y(m)))
            drawText(words[i], topLeft = Offset(size.width - words[i].size.width, y(m) - line / 2f))
        }
        plot(values, colors.accent, width, ::y)
        val years = last.first.epochDay - first.first.epochDay > 3 * 366
        listOf(first, points[points.size / 2], last).forEachIndexed { i, (day, _) ->
            val word = measurer.measure(if (years) day.year.toString() else day.shortMonthYear, style)
            drawText(word, topLeft = Offset((width - word.size.width) * i / 2f, size.height - line))
        }
        picked?.let { i ->
            val (day, v) = points[i]
            drawReadout(i * width / max(points.size - 1, 1), listOf(day.full to null, s.say(v) to colors.accent), measurer, style, colors)
        }
    }
}

private fun DrawScope.plot(values: List<Double>, colour: Color, width: Float, y: (Double) -> Float) {
    val path = Path()
    values.forEachIndexed { i, v -> (i * width / max(values.size - 1, 1)).let { x -> if (i == 0) path.moveTo(x, y(v)) else path.lineTo(x, y(v)) } }
    drawPath(path, colour, style = Stroke(1.5.dp.toPx()))
}

/** The small chart of an answer. */
@Composable
private fun Mini(c: MiniChart) {
    val colors = LocalTradebotColors.current
    val style = LocalTradebotType.current.label.copy(color = colors.text)
    val measurer = rememberTextMeasurer()
    val height = if (c.kind == ChartKind.Pair) (c.values.size * 30).dp else 120.dp
    val said = if (c.kind == ChartKind.Line) "" else c.labels.zip(c.texts).joinToString { (a, b) -> "$a $b" }
    Canvas(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).height(height).semantics { contentDescription = said }) {
        when (c.kind) {
            ChartKind.Bars -> bars(c, colors, measurer, style)
            ChartKind.Pair -> pair(c, colors, measurer, style)
            else -> path(c, colors, measurer, style)
        }
    }
}

/**
 * Which bars of a chart have room for their words, given how wide those are, and the bars each one's figure reaches over:
 * all of them, else every second, third, ... back from the newest (desktop `spoken_bars`).
 */
internal fun spokenBars(texts: List<Float>, labels: List<Float>, step: Float, gap: Float): Map<Int, IntRange> {
    val n = texts.size
    val widest = (texts + labels).max() + gap
    val every = (1 until n).firstOrNull { widest <= it * step } ?: max(n, 1)
    return ((n - 1) % every until n step every).associateWith { i ->
        val reach = max(ceil((texts[i] - step) / 2 / step).toInt(), 0)
        max(i - reach, 0)..min(i + reach, n - 1)
    }
}

private fun DrawScope.bars(c: MiniChart, colors: TradebotColors, measurer: TextMeasurer, style: TextStyle) {
    val line = measurer.measure("Ag", style).size.height.toFloat()
    val top = max(c.values.max(), 0.0)
    val low = min(c.values.min(), 0.0)
    val room = size.height - 2 * line - 4.dp.toPx() - if (low < 0) line else 0f
    val scale = room / (if (top > low) top - low else 1.0)
    val base = line + 1 + (top * scale).toFloat()
    val step = size.width / c.values.size
    fun words(texts: List<String>, ink: Color) = texts.map { measurer.measure(it, style.copy(color = ink), softWrap = false, maxLines = 1) }
    val texts = words(c.texts, colors.text)
    val labels = words(c.labels, colors.muted)
    c.values.forEachIndexed { i, v ->
        val h = max(abs(v) * scale, 1.0).toFloat()
        val fill = if (!c.stress || i == c.values.lastIndex) colors.accent else colors.accent.copy(alpha = 0.42f)
        drawRect(fill, Offset(i * step + step * 0.14f, if (v >= 0) base - h else base), Size(step * 0.72f, h))
    }
    for ((i, near) in spokenBars(texts.map { it.size.width.toFloat() }, labels.map { it.size.width.toFloat() }, step, 4.dp.toPx())) {
        val up = c.values[i] >= 0
        // clear of the bars its words reach over, on its own side of the line
        val h = near.maxOf { max(c.values[it] * (if (up) 1 else -1) * scale, 1.0) }.toFloat()
        for ((m, y) in listOf(texts[i] to if (up) base - h - line - 1 else base + h + 1, labels[i] to size.height - line)) {
            drawText(m, topLeft = Offset(((i + 0.5f) * step - m.size.width / 2).coerceIn(0f, max(size.width - m.size.width, 0f)), y))
        }
    }
}

private fun DrawScope.pair(c: MiniChart, colors: TradebotColors, measurer: TextMeasurer, style: TextStyle) {
    val gap = 8.dp.toPx()
    val words = c.labels.zip(c.texts).map { (a, b) ->
        measurer.measure("$a  $b", style, TextOverflow.Ellipsis, softWrap = false, maxLines = 1, constraints = Constraints(maxWidth = (size.width * 0.6f).toInt()))
    }
    val room = size.width - words.maxOf { it.size.width } - gap
    val step = size.height / c.values.size
    c.values.forEachIndexed { i, v ->
        val w = max((room * v / max(c.values.max(), 1e-12)).toFloat(), 2.dp.toPx())
        drawRect(if (c.values.size == 2 && i == 1) colors.muted else colors.accent, Offset(0f, i * step), Size(w, step - gap))
        drawText(words[i], topLeft = Offset(w + gap, i * step + (step - gap - words[i].size.height) / 2))
    }
}

private fun DrawScope.path(c: MiniChart, colors: TradebotColors, measurer: TextMeasurer, style: TextStyle) {
    val line = measurer.measure("Ag", style).size.height.toFloat()
    val words = if (c.ends.isEmpty()) emptyList() else c.ends.indices.map { measurer.measure("${c.texts[it]} ${c.labels[it]}", style, maxLines = 1) }
    val fan = if (words.isEmpty()) 0f else 40.dp.toPx()
    val side = words.maxOfOrNull { it.size.width + 8.dp.toPx() } ?: 0f
    val lo = (c.values + c.ends).min()
    val hi = (c.values + c.ends).max()
    val bottom = size.height - if (words.isEmpty()) line * 1.4f else line / 2
    fun y(v: Double) = (bottom - (v - lo) / (if (hi > lo) hi - lo else 1.0) * (bottom - line / 2)).toFloat()
    val width = size.width - side - fan
    plot(c.values, colors.accent, width, ::y)
    if (words.isEmpty()) {
        c.labels.forEachIndexed { i, text ->
            val m = measurer.measure(text, style.copy(color = colors.muted))
            drawText(m, topLeft = Offset(if (i == 0) 0f else size.width - m.size.width, size.height - line))
        }
        return
    }
    // the words kept apart, from the highest down
    val places = FloatArray(3)
    for (i in 2 downTo 0) places[i] = max(y(c.ends[i]) - line / 2, if (i == 2) 0f else places[i + 1] + line)
    val over = max(places[0] - (size.height - line), 0f)
    for (i in 0..2) {
        val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))
        drawLine(colors.muted, Offset(width, y(c.values.last())), Offset(size.width - side, y(c.ends[i])), pathEffect = dash)
        drawText(words[i], topLeft = Offset(size.width - side + 8.dp.toPx(), max(places[i] - over, 0f)))
    }
}
