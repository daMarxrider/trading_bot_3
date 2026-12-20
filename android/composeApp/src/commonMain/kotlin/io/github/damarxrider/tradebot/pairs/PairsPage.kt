// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalLayoutApi::class)

package io.github.damarxrider.tradebot.pairs

import io.github.damarxrider.tradebot.theme.panel
import io.github.damarxrider.tradebot.ui.rememberAppScope
import io.github.damarxrider.tradebot.ui.BackgroundLoad
import androidx.compose.foundation.Canvas
import io.github.damarxrider.tradebot.symbols.rememberSymbolNames
import io.github.damarxrider.tradebot.ui.symbolChipTip
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import io.github.damarxrider.tradebot.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.indicators.PairSearch
import io.github.damarxrider.tradebot.studies.ScreenBar
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SearchTarget
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.FixedTabs
import io.github.damarxrider.tradebot.ui.LineChart
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlinx.coroutines.launch
import kotlin.math.abs
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.TimeStyle

/**
 * The Pairs page: mockup B's candidate list (search a group or a watchlist), which opens mockup A's analysis of one
 * pair, with C's two legs as a second tab. [onOpenSymbol] charts a leg.
 */
@Composable
fun PairsPage(state: PairsState, markets: MarketsState, onOpenSymbol: (String) -> Unit, modifier: Modifier = Modifier) {
    if (state.analysisOpen) {
        PairAnalysis(state, markets, onOpenSymbol, modifier)
        return
    }
    val scope = rememberAppScope()
    val universes = PairGroups + markets.watchlists.lists.filter { it.entries.size >= 2 }.map { PairUniverse(it.name, it.symbols) }
    Box(modifier) {
        Column(Modifier.fillMaxSize()) {
            LegsRow(state, markets, onAnalyse = { state.open(state.legA, state.legB) })
            ListChips(state, universes)
            SearchStatus(state)
            val shown = state.shown
            when {
                state.searching && state.scan == null -> Busy()
                shown.isNotEmpty() -> LazyColumn(Modifier.weight(1f)) {
                    items(shown, key = { "${it.a}/${it.b}" }) { c -> CandidateRow(c, onClick = { state.open(c.a, c.b) }) }
                    item { Spacer(Modifier.height(88.dp)) }
                }
                else -> Note(
                    when {
                        state.searchError != null -> state.searchError!!
                        state.scan == null -> "Search a group for pairs whose gap keeps coming back, or pick two legs above."
                        state.onlyWide && state.scan!!.found.isNotEmpty() -> "No pair's gap is wide right now. Turn off the |z| filter to see all."
                        else -> "No pair held up. Most groups have none: the search is strict on purpose."
                    },
                    Modifier.weight(1f),
                )
            }
        }
        Tip(
            "Tests every pair of symbols in the group for cointegration on daily closes and lists those that pass, strongest first. A big group takes a while.",
            Modifier.align(Alignment.BottomEnd).padding(16.dp),
        ) {
            ExtendedFloatingActionButton(
                onClick = { if (!state.searching) scope.launch { state.search() } },
                icon = { if (state.searching) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Icon(TbIcons.Search, null) },
                text = { Text(if (state.searching) "Searching…" else "Search pairs") },
            )
        }
    }
}

/** Mockup A's top row: leg A ⇄ leg B and Analyse. A leg opens the symbol search. */
@Composable
private fun LegsRow(state: PairsState, markets: MarketsState, onAnalyse: () -> Unit) {
    rememberSymbolNames(listOf(state.legA, state.legB))
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LegChip(state.legA, Modifier.weight(1f), "The first symbol of the pair. Tap to pick another.") {
            markets.openSearch(SearchTarget.Pick("First leg") { state.legA = it.symbol })
        }
        Icon(TbIcons.Pairs, contentDescription = null, tint = LocalTradebotColors.current.muted, modifier = Modifier.size(20.dp))
        LegChip(state.legB, Modifier.weight(1f), "The second symbol of the pair. Tap to pick another.") {
            markets.openSearch(SearchTarget.Pick("Second leg") { state.legB = it.symbol })
        }
        Tip("Tests these two symbols: whether their gap returns to normal, how far it is from normal now, and how fast it closes.") {
            FilledTonalButton(onClick = onAnalyse, enabled = state.legA.isNotBlank() && state.legB.isNotBlank() && state.legA != state.legB) {
                Text("Analyse", style = LocalTradebotType.current.tab)
            }
        }
    }
}

@Composable
private fun LegChip(symbol: String, modifier: Modifier, tip: String, onClick: () -> Unit) {
    // variant B of #310: the chip shows the ticker, the name is in the long-press tip
    val named = symbolChipTip(symbol)
    Tip(listOfNotNull(named, tip).joinToString("\n\n"), modifier) {
    val colors = LocalTradebotColors.current
    Box(
        Modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(8.dp)).background(colors.accentContainer)
            .selectable(selected = false, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Leg $symbol. Tap to change." },
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, color = colors.onAccentContainer, style = LocalTradebotType.current.chip, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    }
}

/** Mockup B's chips: the universe, the |z| filter, and the multiple-testing correction. */
@Composable
private fun ListChips(state: PairsState, universes: List<PairUniverse>) {
    var universeMenu by remember { mutableStateOf(false) }
    var correctionMenu by remember { mutableStateOf(false) }
    val type = LocalTradebotType.current
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box {
            FilterChip(
                state.universe.title, true, onClick = { universeMenu = true }, trailing = TbIcons.ChevronDown,
                tip = "The group searched for pairs. Pairs work best within one sector or asset class, where prices share a cause.",
            )
            DropdownMenu(expanded = universeMenu, onDismissRequest = { universeMenu = false }) {
                universes.forEach { u ->
                    DropdownMenuItem(
                        text = { Text("${u.title} · ${u.symbols.size}", style = type.body) },
                        onClick = { state.universe = u; universeMenu = false },
                    )
                }
            }
        }
        FilterChip(
            "|z| ≥ ${formatFixed(state.settings.entry, 0)}", state.onlyWide, onClick = { state.onlyWide = !state.onlyWide },
            tip = "Only pairs whose gap is at least ${formatFixed(state.settings.entry, 0)} standard deviations from normal now: the ones with a trade on.",
        )
        Box {
            FilterChip(
                when (state.correction) {
                    PairSearch.Correction.Fdr -> "FDR"
                    PairSearch.Correction.Bonferroni -> "Bonferroni"
                    PairSearch.Correction.None -> "No correction"
                },
                false,
                onClick = { correctionMenu = true }, trailing = TbIcons.ChevronDown,
                tip = "Testing many pairs lets some pass by luck. False discovery rate keeps about 5 % of the listed pairs false; " +
                    "Bonferroni is stricter, about one false pair in the whole search; None lets many through.",
            )
            DropdownMenu(expanded = correctionMenu, onDismissRequest = { correctionMenu = false }) {
                PairSearch.Correction.entries.forEach { c ->
                    DropdownMenuItem(text = { Text(c.label, style = type.body) }, onClick = { state.correction = c; correctionMenu = false })
                }
            }
        }
    }
}

/** How many pairs were tested and how many a 5 % test would pass by chance: the honest context for the list. */
@Composable
private fun SearchStatus(state: PairsState) {
    val scan = state.scan ?: return
    val parts = buildList {
        add("${scan.found.size} found of ${scan.tested} tested")
        add("${formatFixed(scan.expectedByChance, 1)} expected by chance")
        if (scan.skipped > 0) add("${scan.skipped} skipped (low correlation)")
        if (state.missing.isNotEmpty()) add("no data: ${state.missing.joinToString(", ")}")
    }
    Text(
        parts.joinToString(" · "),
        Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        color = LocalTradebotColors.current.muted,
        style = LocalTradebotType.current.label,
    )
}

/** Mockup B's row: the pair, p-value and the gap's half-life; z now and which side a trade would take. */
@Composable
private fun CandidateRow(c: PairSearch.Candidate, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).selectable(selected = false, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("${c.a} / ${c.b}", color = colors.text, style = type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Tip("p: $P_TIP\nHalf-life: $HALF_LIFE_TIP\nCorr: $CORR_TIP") {
                Text(
                    "p ${formatP(c.test.p)} · half-life ${c.halfLife?.let { formatFixed(it, 1) + " d" } ?: "—"} · corr ${formatFixed(c.correlation, 2)}",
                    color = colors.muted,
                    style = type.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Tip("$Z_TIP ${if (c.zscore > 0) "Short spread: sell ${c.a}, buy ${c.b}." else "Long spread: buy ${c.a}, sell ${c.b}."}", title = "z ${signed(c.zscore, 2)}") {
            Column(horizontalAlignment = Alignment.End) {
                Text("z ${signed(c.zscore, 2)}", color = colors.text, style = type.listPrice)
                Text(if (c.zscore > 0) "short spread" else "long spread", color = colors.muted, style = type.secondary)
            }
        }
    }
}

private const val Z_TIP = "How many standard deviations the gap between the two prices is from its normal level. Far from 0 means the gap is unusually wide."
private const val P_TIP = "The cointegration test's p-value: the chance of a link this strong between two unrelated prices. Lower is better; below 0.05 is the usual bar."
private const val HALF_LIFE_TIP = "How many candles the gap typically takes to close halfway. Short half-lives mean quick trades."
private const val CORR_TIP = "How alike the two prices' daily returns are, from −1 to 1. High correlation alone doesn't make a pair; cointegration does."

/** The date of common day [i] of the legs, for the chart readouts; z-score and chance end on the last day too. */
private fun PairReport.dayAt(i: Int, n: Int = analysis.zscore.size): String {
    val t = legs.times
    val k = i + (t.size - n).coerceAtLeast(0)
    return t.getOrNull(k)?.let { formatTime(it, if (settings.timeframe.intraday) TimeStyle.DayClock else TimeStyle.Date) } ?: ""
}

/** "+2.14", "−2.14" with a real minus. */
internal fun signed(v: Double, decimals: Int): String =
    if (v.isNaN()) "—" else (if (v > 0) "+" else if (v < 0) "−" else "") + formatFixed(abs(v), decimals)

/** "0.012", "< 0.001". */
internal fun formatP(p: Double): String = if (p < 0.001) "< 0.001" else formatFixed(p, 3)

@Composable
private fun Busy() = Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

@Composable
private fun Note(text: String, modifier: Modifier) {
    Box(modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.TopCenter) {
        Text(text, color = LocalTradebotColors.current.muted, style = LocalTradebotType.current.secondary, textAlign = TextAlign.Center)
    }
}

/** Mockup A (Analysis tab) and C (Legs tab) for [PairsState.legA] / [PairsState.legB]. */
@Composable
private fun PairAnalysis(state: PairsState, markets: MarketsState, onOpenSymbol: (String) -> Unit, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    BackgroundLoad("pairs.analysis", state.legA, state.legB, state.settings) { state.analyse() }
    PlatformBackHandler(enabled = true) { state.analysisOpen = false }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column(modifier) {
        ScreenBar(
            "${state.legA} / ${state.legB}",
            lead = { TipIconButton(TbIcons.Back, "Back to the pairs list", "Back to the list of candidate pairs.", { state.analysisOpen = false }) },
            actions = {},
        )
        FixedTabs(
            listOf("Analysis", "Legs"), tab, onSelect = { tab = it },
            tips = listOf(
                "The gap's z-score over time with the entry and stop bands, the key figures, and the chance a trade closes before the stop.",
                "Both prices from 100 (the second times the hedge ratio) and the gap between them.",
            ),
        )
        val report = state.report
        when {
            // each tab keeps its own scroll position: Legs shouldn't open scrolled past its legend
            report != null -> key(tab) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    if (tab == 0) AnalysisTab(state, report) else LegsTab(report, onOpenSymbol)
                }
            }
            state.analysing -> Busy()
            else -> Note(state.analysisError ?: "", Modifier.weight(1f))
        }
    }
}

@Composable
private fun AnalysisTab(state: PairsState, r: PairReport) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val s = r.settings
    Legend(listOf("z-score" to colors.series[3], "entry ±${formatFixed(s.entry, 0)}" to colors.up, "stop ±${formatFixed(s.stop, 0)}" to colors.down))
    LineChart(
        listOf(r.analysis.zscore to colors.series[3]),
        Modifier.fillMaxWidth().height(200.dp),
        bands = listOf(s.entry to colors.up, -s.entry to colors.up, s.stop to colors.down, -s.stop to colors.down, 0.0 to colors.muted),
        description = "z-score of the gap, now ${signed(r.zNow, 2)}",
        names = listOf("z"), xLabel = { r.dayAt(it) }, valueText = { signed(it, 2) },
    )
    val chance = r.chanceNow
    val inside = abs(r.zNow) <= s.exit
    Kpis(
        listOf(
            "z now" to signed(r.zNow, 2),
            "Half-life" to if (r.halfLifeNow.isNaN()) "—" else formatFixed(r.halfLifeNow, 1) + " ${s.unitShort}",
            "Hedge ratio" to formatFixed(r.betaNow, 2),
            "Coint. p" to (r.cointegration?.let { formatP(it.p) } ?: "—"),
            "Close before stop" to when {
                inside -> "inside exit"
                chance.isNaN() -> "—"
                else -> formatFixed(chance * 100, 0) + " %"
            },
            "Correlation" to formatFixed(r.stats.correlation, 2),
        ),
        tips = mapOf(
            "z now" to "$Z_TIP Trades open beyond ±${formatFixed(s.entry, 0)} and stop out beyond ±${formatFixed(s.stop, 0)}.",
            "Half-life" to HALF_LIFE_TIP,
            "Hedge ratio" to "How many units of ${r.b}'s log price match one of ${r.a}'s (β). A trade holds β times as much of ${r.b} as of ${r.a}.",
            "Coint. p" to P_TIP,
            "Close before stop" to "The chance that a trade opened now closes to the exit before it hits the stop, within ${formatFixed(s.horizon, 0)} ${s.unit}.",
            "Correlation" to CORR_TIP,
        ),
    )
    Text(
        "Chance that a trade opened now closes to ±${formatFixed(s.exit, 1)} σ before ±${formatFixed(s.stop, 0)} σ within " +
            "${formatFixed(s.horizon, 0)} ${s.unit}, from how fast the gap reverted over the last ${2 * s.window} ${s.unit}. " +
            "It comes from the fitted process; it is not a forecast.",
        Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        color = colors.muted,
        style = type.label,
    )
    Text("Chance to close before the stop, %", Modifier.padding(start = 16.dp, top = 10.dp), color = colors.muted, style = type.label)
    LineChart(
        listOf(DoubleArray(r.analysis.probability.size) { r.analysis.probability[it] * 100 } to colors.accent),
        Modifier.fillMaxWidth().height(110.dp),
        fixed = 0.0 to 100.0,
        description = "Chance to close before the stop over time",
        names = listOf("Chance"), xLabel = { r.dayAt(it) }, valueText = { formatFixed(it, 0) + " %" },
    )
    SettingsRow(state)
    Text(
        "${r.legs.times.size} common ${s.unit} · ${s.timeframe.label} · method ${if (s.kalman) "Kalman" else "rolling ${s.window}"}",
        Modifier.padding(16.dp),
        color = colors.muted,
        style = type.label,
    )
}

/**
 * What to load (the timeframe and the number of candles, as the desktop's two fields) and how to read it (the method
 * and the window). The rest keep the desktop defaults.
 */
@Composable
private fun SettingsRow(state: PairsState) {
    val s = state.settings
    FlowRow(
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Timeframe.entries.forEach { tf ->
            FilterChip(tf.label, s.timeframe == tf, onClick = { state.settings = s.copy(timeframe = tf) }, tip = tf.tip)
        }
    }
    BarsField(s.bars) { state.settings = state.settings.copy(bars = it) }
    FlowRow(
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(
            "Rolling", !s.kalman, onClick = { state.settings = s.copy(kalman = false) },
            tip = "Fits the hedge ratio and the gap's mean over a moving window of candles. Simple and steady.",
        )
        FilterChip(
            "Kalman", s.kalman, onClick = { state.settings = s.copy(kalman = true) },
            tip = "A Kalman filter updates the hedge ratio on every candle. It follows a changing relationship faster, with more noise.",
        )
        listOf(20, 60, 120).forEach { w ->
            FilterChip(
                "$w ${s.unitShort}", s.window == w, onClick = { state.settings = s.copy(window = w) },
                tip = "Measures the gap's mean and spread over the last $w ${s.unit}. Shorter reacts faster; longer is steadier.",
            )
        }
    }
}

/** The candles per leg. The analysis reloads once the keyboard's Done is pressed with a number in the desktop's range. */
@Composable
private fun BarsField(bars: Int, onCommit: (Int) -> Unit) {
    var text by rememberSaveable(bars) { mutableStateOf(bars.toString()) }
    val typed = text.toIntOrNull()
    OutlinedTextField(
        text, { text = it.filter(Char::isDigit).take(5) }, label = { Text("Candles per symbol") }, singleLine = true,
        supportingText = { Text("${BARS_RANGE.first} to ${BARS_RANGE.last}; fewer when a symbol has less history") },
        isError = typed == null || typed !in BARS_RANGE,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (typed != null && typed in BARS_RANGE) onCommit(typed) }),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    )
}

/** Mockup C: both legs from 100 (B times the hedge ratio), then the gap beneath. */
@Composable
private fun LegsTab(r: PairReport, onOpenSymbol: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val a = r.legs.a
    val b = r.legs.b
    val beta = r.betaNow
    Legend(listOf(r.a to colors.series[0], "${r.b} × ${formatFixed(beta, 2)}" to colors.series[1]))
    // log prices so the hedge ratio applies as on the z-score: a ≈ α + β · b, rebased to 100 at the first day
    val la = DoubleArray(a.size) { kotlin.math.ln(a[it]) }
    val lb = DoubleArray(b.size) { beta * kotlin.math.ln(b[it]) }
    LineChart(
        listOf(
            DoubleArray(a.size) { 100 * kotlin.math.exp(la[it] - la[0]) } to colors.series[0],
            DoubleArray(b.size) { 100 * kotlin.math.exp(lb[it] - lb[0]) } to colors.series[1],
        ),
        Modifier.fillMaxWidth().height(210.dp),
        description = "${r.a} and ${r.b} rebased to 100",
        names = listOf(r.a, r.b), xLabel = { r.dayAt(it, a.size) }, valueText = { formatFixed(it, 1) },
    )
    Text("Gap (log a − β · log b)", Modifier.padding(start = 16.dp, top = 12.dp), color = colors.muted, style = LocalTradebotType.current.label)
    val gap = DoubleArray(a.size) { la[it] - lb[it] }
    val mean = gap.average()
    LineChart(
        listOf(DoubleArray(gap.size) { gap[it] - mean } to colors.series[3]),
        Modifier.fillMaxWidth().height(130.dp),
        bands = listOf(0.0 to colors.muted),
        description = "The gap around its mean",
        names = listOf("Gap"), xLabel = { r.dayAt(it, gap.size) }, valueText = { signed(it, 3) },
    )
    Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip("Chart ${r.a}", false, onClick = { onOpenSymbol(r.a) }, trailing = TbIcons.Chart, tip = "Opens ${r.a} on the chart.")
        FilterChip("Chart ${r.b}", false, onClick = { onOpenSymbol(r.b) }, trailing = TbIcons.Chart, tip = "Opens ${r.b} on the chart.")
    }
}

@Composable
private fun Legend(items: List<Pair<String, Color>>) {
    FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        items.forEach { (label, color) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(width = 12.dp, height = 3.dp).background(color))
                Text(label, Modifier.padding(start = 6.dp), color = LocalTradebotColors.current.muted, style = LocalTradebotType.current.label)
            }
        }
    }
}

/** Mockup `kpis`: label over value, two per row. */
@Composable
private fun Kpis(items: List<Pair<String, String>>, tips: Map<String, String> = emptyMap()) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (label, value) ->
                    Tip(tips[label], Modifier.weight(1f), label) { Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).panel(12.dp)
                            .border(1.dp, colors.border, RoundedCornerShape(12.dp)).padding(12.dp),
                    ) {
                        Text(label, color = colors.muted, style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(value, color = colors.text, style = type.title.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
                    } }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

