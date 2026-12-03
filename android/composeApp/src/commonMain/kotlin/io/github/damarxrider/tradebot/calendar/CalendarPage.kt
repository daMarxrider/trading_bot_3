// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.calendar

import io.github.damarxrider.tradebot.ui.BackgroundLoad
import androidx.compose.runtime.remember
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.EconActuals
import io.github.damarxrider.tradebot.data.EconDetail
import io.github.damarxrider.tradebot.data.EconMove
import io.github.damarxrider.tradebot.data.EconValues
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.ui.Triangle
import kotlinx.coroutines.delay
import androidx.compose.foundation.background
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.account.CompanyDate
import io.github.damarxrider.tradebot.account.calendarRows
import io.github.damarxrider.tradebot.account.moneyIn
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.EconCalendar
import io.github.damarxrider.tradebot.data.EconEvent
import io.github.damarxrider.tradebot.data.FundamentalsParser
import io.github.damarxrider.tradebot.data.Snapshot
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType

private const val KEY_VIEW = "calendar.view"

/** The stocks whose company dates the Calendar shows: their snapshots, and the shares held (absent for a watched stock). */
data class CompanySymbols(val snapshots: Map<String, Snapshot>, val held: Map<String, Double>)

/** The calendar page's choices, kept while the app runs. */
class CalendarState(val calendar: EconCalendar, private val now: () -> Long) {
    var ahead by mutableStateOf(14)
    var back by mutableStateOf(0)
    var impact by mutableStateOf("high")
    var country by mutableStateOf<String?>(null)
    var events by mutableStateOf<List<EconEvent>?>(null)
        private set
    var loading by mutableStateOf(false)
        private set

    /** The event details (#266): the release open in full, the filter by kind, and what the details are built from. */
    var picked by mutableStateOf<EconEvent?>(null)
    var topic by mutableStateOf("")
    var values by mutableStateOf<EconValues>(emptyMap())
        private set
    var stored by mutableStateOf<List<EconEvent>>(emptyList())
        private set
    var moves by mutableStateOf<Pair<Pair<Triple<Long, String, String>, String>, List<EconMove>>?>(null)
        private set

    /** The official series, and the chart's symbol with its hourly candles; set by the app. */
    var actuals: EconActuals? = null
    var chartSymbol: () -> String = { "" }
    var hourly: (suspend (String) -> List<Candle>)? = null

    /** The month view (#330) beside the list: which month, and the day unfolded in it. The view is remembered. */
    var monthView by mutableStateOf(false)
        private set
    var month by mutableStateOf(Day.ofMillis(now()).firstOfMonth())
        private set
    var selectedDay by mutableStateOf<Day?>(null)

    /** The high-impact releases ahead, for the "next" line, whatever the view shows. */
    var upcoming by mutableStateOf<List<EconEvent>>(emptyList())
        private set

    var prefs: KeyValueStore? = null
        set(value) {
            field = value
            if (value?.get(KEY_VIEW) == "month") showMonth(true)
        }

    fun showMonth(on: Boolean) {
        if (on == monthView) return
        monthView = on
        prefs?.put(KEY_VIEW, if (on) "month" else "list")
        if (on) openMonth(Day.ofMillis(now()))
    }

    fun turnMonth(by: Int) {
        openMonth(month.plusMonths(by))
    }

    private fun openMonth(day: Day) {
        month = day.firstOfMonth()
        val today = Day.ofMillis(now())
        selectedDay = today.takeIf { it.firstOfMonth() == month }
    }

    /** The first and last moment the view shows. */
    private fun range(t: Long): Pair<Long, Long> = if (monthView) {
        val weeks = monthWeeks(month)
        weeks.first().first().epochDay * 86_400_000L to (weeks.last().last().epochDay + 1) * 86_400_000L - 1
    } else {
        t - back * 86_400_000L to t + ahead * 86_400_000L
    }

    fun time(): Long = now()

    /** How [symbol] moved after the earlier releases of [e]; none when there are no candles. */
    suspend fun loadMoves(e: EconEvent, symbol: String) {
        val key = e.key to symbol
        if (moves?.first == key) return
        val times = EconDetail.pastTimes(e, stored, now())
        val candles = if (times.isEmpty()) emptyList() else try {
            hourly?.invoke(symbol).orEmpty()
        } catch (failure: MarketDataException) {
            emptyList()
        }
        moves = key to EconDetail.moves(times, candles)
    }

    /** Which rows show (#270): the economic releases, and the dividend and earnings dates of held and watched stocks. */
    var economic by mutableStateOf(true)
    var dividends by mutableStateOf(true)
    var earnings by mutableStateOf(false)

    /** Loads the held and watched stocks' snapshots; set by the app (portfolio, watchlists, fundamentals). */
    var companySource: (suspend () -> CompanySymbols)? = null
    var company by mutableStateOf<List<CompanyDate>>(emptyList())
        private set
    var held by mutableStateOf<Map<String, Double>>(emptyMap())
        private set

    suspend fun load() {
        loading = true
        try {
            val t = now()
            val (from, to) = range(t)
            events = calendar.load(from, to, impact)
            upcoming = calendar.load(t, t + 30 * 86_400_000L, "high")
            stored = calendar.stored()
            val kinds = setOfNotNull("dividends".takeIf { dividends }, "earnings".takeIf { earnings })
            val source = companySource
            if (kinds.isEmpty() || source == null) {
                company = emptyList()
            } else {
                val today = Day.ofMillis(t)
                val c = source()
                held = c.held
                company = calendarRows(c.snapshots, Day.ofMillis(from), Day.ofMillis(to), today, kinds)
            }
            actuals?.let { values = it.load(events.orEmpty()) } // last: the list shows while the sources answer
        } finally {
            loading = false
        }
    }

    val shown: List<EconEvent>
        get() = if (!economic) {
            emptyList()
        } else {
            events.orEmpty().filter {
                (country == null || it.country.equals(country, ignoreCase = true)) && (topic.isEmpty() || EconDetail.topic(it.title) == topic)
            }
        }
}

/** A row of the merged list: an economic release, or a company date placed at midday UTC (the same local date everywhere). */
internal sealed class CalRow(val time: Long) {
    class Econ(val e: EconEvent) : CalRow(e.time)
    class Company(val c: CompanyDate) : CalRow(c.day.epochDay * 86_400_000L + 12 * 3_600_000L)
}

/**
 * The economic calendar (#167, Android): CPI, rate decisions, jobs data and other releases with their impact, from the
 * Forex Factory weekly feed (kept, so it grows) plus the Fed's decision days and the jobs report rule (marked ~); and
 * the dividend and earnings dates of the held and watched stocks (#270), marked with the chart's letters D and E.
 * Tapping a company date opens the symbol's daily chart at that date.
 */
@Composable
fun CalendarPage(
    state: CalendarState,
    modifier: Modifier = Modifier,
    onOpenAt: (String, Day) -> Unit = { _, _ -> },
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    BackgroundLoad("calendar", state.ahead, state.back, state.impact, state.dividends, state.earnings, state.monthView, state.month) { state.load() }
    Column(modifier) {
        if (state.economic) NextRelease(state)
        ViewSwitch(state)
        FilterLine(state)
        if (state.loading && state.events == null) CircularProgressIndicator(Modifier.padding(24.dp).size(28.dp), strokeWidth = 2.dp)
        val rows = (state.shown.map { CalRow.Econ(it) } + state.company.map { CalRow.Company(it) }).sortedBy { it.time }
        if (state.monthView) {
            MonthView(state, rows, Modifier.weight(1f), onOpenAt)
            return@Column
        }
        if (state.events != null && rows.isEmpty()) {
            Text("Nothing in this period.", Modifier.padding(16.dp), color = colors.muted, style = type.secondary)
        }
        // the company rows arrive after the releases; without this the list would keep the first release in view and
        // hide today's company dates above it
        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        LaunchedEffect(state.company, state.events) { listState.scrollToItem(0) }
        LazyColumn(Modifier.weight(1f), state = listState) {
            rows.groupBy { formatTime(it.time, TimeStyle.Date) }.forEach { (day, items) ->
                item(key = "d$day") {
                    Text(day, Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp), color = colors.accent, style = type.tab)
                }
                items(items, key = { r -> rowKey(r) }) { r ->
                    when (r) {
                        is CalRow.Econ -> EconRow(r.e, state) { state.picked = r.e }
                        is CalRow.Company -> CompanyRow(r.c, state.held[r.c.symbol]) { onOpenAt(r.c.symbol, r.c.day) }
                    }
                }
            }
            item {
                Text(
                    "From the Forex Factory weekly feed (each fetch is kept, so the calendar grows) plus the Fed's decision days and the US jobs report rule; ~ marks a date that may shift. Dividends and earnings are those of your holdings and watchlists, from Yahoo; an ex-date marked ~ is estimated from the payment history. Stay flat around releases in Backtest with the event blackout.",
                    Modifier.padding(16.dp), color = colors.muted, style = type.label,
                )
            }
        }
    }
}

internal fun rowKey(r: CalRow): String = when (r) {
    is CalRow.Econ -> "e${r.e.time}|${r.e.title}|${r.e.country}"
    is CalRow.Company -> "c${r.c.day}|${r.c.symbol}|${r.c.kind}"
}

/** The next high-impact release and how long until it, in one line; tapping opens it. */
@Composable
private fun NextRelease(state: CalendarState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var now by remember { mutableStateOf(state.time()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = state.time()
        }
    }
    val next = EconDetail.nextHigh(state.upcoming, now) ?: return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
            .background(colors.accentContainer).clickable(onClickLabel = "Open ${next.title}, the next high-impact release") { state.picked = next }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("${next.country} ${next.title}", Modifier.weight(1f), color = colors.onAccentContainer, style = type.body.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(EconDetail.countdown(next.time, now), color = colors.onAccentContainer, style = type.secondary.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
    }
}

@Composable
internal fun EconRow(e: EconEvent, state: CalendarState, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val unit = EconDetail.seriesFor(e)?.unit.orEmpty()
    val actual = EconDetail.actual(e, state.values, state.time())
    val diff = EconDetail.surprise(actual, e.forecast, unit)
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = "Open ${e.title}", onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(formatTime(e.time, TimeStyle.Clock) + if (e.approx) "~" else "", Modifier.width(56.dp), color = colors.muted, style = type.figure)
        Column(Modifier.weight(1f)) {
            Text(e.title, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium))
            val extra = listOfNotNull(actual?.let { "actual ${EconDetail.text(it, unit)}" }, e.forecast.takeIf { it.isNotEmpty() }?.let { "forecast $it" }, e.previous.takeIf { it.isNotEmpty() }?.let { "previous $it" })
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val c = when (e.impact) { "high" -> colors.down; "medium" -> colors.warn; else -> colors.muted }
                Box(Modifier.size(8.dp).clip(CircleShape).background(c))
                Text((listOf(e.country, "${e.impact} impact") + extra).filter { it.isNotEmpty() }.joinToString(" · "), color = colors.muted, style = type.secondary)
            }
        }
        if (diff != null && diff != 0.0) Box(Modifier.padding(start = 8.dp, top = 6.dp)) { Triangle(pointsUp = diff > 0, color = if (diff > 0) colors.up else colors.down) }
    }
}

/** A dividend or earnings date: the chart's letter, what, and for a holding the expected payment. */
@Composable
internal fun CompanyRow(c: CompanyDate, shares: Double?, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val earnings = c.kind == "earnings"
    val letter = FundamentalsParser.LETTERS.getValue(if (earnings) "earnings" else "dividend")
    val tint: Color = if (earnings) colors.warn else colors.accent
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = "Open the chart of ${c.symbol}", onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.width(56.dp)) {
            Text(
                letter,
                Modifier.padding(top = 2.dp).size(18.dp).border(1.dp, tint, RoundedCornerShape(4.dp)),
                color = tint, style = type.label.copy(fontWeight = FontWeight.SemiBold), textAlign = TextAlign.Center,
            )
        }
        Column(Modifier.weight(1f)) {
            val what = when (c.kind) { "earnings" -> "earnings"; "pay" -> "dividend paid"; else -> "ex-dividend" }
            Text("${c.symbol} $what" + if (c.estimated) "~" else "", color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium))
            val per = c.perShare?.let { "${FundamentalsParser.formatG(it, 4)} ${c.currency}".trimEnd() }
            val whose = if (shares != null) "${FundamentalsParser.formatG(shares)} held" else "watchlist"
            val detail = when {
                earnings || per == null -> whose
                shares != null -> "$per · $whose → ${moneyIn(shares * (c.perShare ?: 0.0), c.currency)}"
                else -> "$per · $whose"
            } + if (c.estimated) " · estimated" else ""
            Text(detail, color = colors.muted, style = type.secondary)
        }
    }
}
