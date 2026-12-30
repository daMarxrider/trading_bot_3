// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.damarxrider.tradebot.PreferencesStore
import io.github.damarxrider.tradebot.alerts.EXTRA_SYMBOL
import io.github.damarxrider.tradebot.data.createHttpClient
import io.github.damarxrider.tradebot.data.createMarketData
import io.github.damarxrider.tradebot.symbols.Watchlists
import io.github.damarxrider.tradebot.theme.GraphiteColors
import io.github.damarxrider.tradebot.theme.PaperColors
import io.github.damarxrider.tradebot.ui.Direction
import io.github.damarxrider.tradebot.ui.formatChange
import io.github.damarxrider.tradebot.ui.formatPrice
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/*
 * The watchlist on the home screen: the first watchlist's symbols with price and the day's change (colour and a
 * triangle, as everywhere in the app). Prices are fetched on the phone about every 30 minutes (Android runs
 * background work at most every 15) and when the widget is added; tapping a row opens that chart.
 */

internal data class WidgetRow(val symbol: String, val price: Double?, val change: Double?)

internal data class WidgetSnapshot(val list: String, val rows: List<WidgetRow>, val updated: Long)

private const val KEY = "widget.snapshot"
private const val MAX_ROWS = 12
private const val WORK = "tradebot-widget"

internal fun readSnapshot(context: Context): WidgetSnapshot? = runCatching {
    val o = Json.parseToJsonElement(PreferencesStore(context).get(KEY) ?: return null).jsonObject
    WidgetSnapshot(
        o.getValue("list").jsonPrimitive.content,
        (o.getValue("rows") as JsonArray).map { r ->
            val x = r.jsonObject
            WidgetRow(x.getValue("s").jsonPrimitive.content, x["p"]?.jsonPrimitive?.content?.toDoubleOrNull(), x["c"]?.jsonPrimitive?.content?.toDoubleOrNull())
        },
        o.getValue("t").jsonPrimitive.content.toLong(),
    )
}.getOrNull()

/** Fetches the first watchlist's prices and stores them for the widget. */
internal suspend fun refreshSnapshot(context: Context) {
    val store = PreferencesStore(context)
    val lists = store.get("markets.watchlists")?.let { Watchlists.fromJson(it) } ?: Watchlists.Default
    val list = lists.lists.first()
    val symbols = list.symbols.take(MAX_ROWS)
    val http = createHttpClient()
    try {
        val quotes = runCatching { createMarketData(http).quotes(symbols) }.getOrDefault(emptyMap())
        val old = readSnapshot(context)?.rows?.associateBy { it.symbol }.orEmpty()
        val rows = symbols.map { s -> quotes[s]?.let { WidgetRow(s, it.price, it.changePercent) } ?: old[s] ?: WidgetRow(s, null, null) }
        val json = JsonObject(mapOf(
            "list" to JsonPrimitive(list.name),
            "t" to JsonPrimitive(System.currentTimeMillis().toString()),
            "rows" to JsonArray(rows.map { r -> JsonObject(listOfNotNull("s" to JsonPrimitive(r.symbol), r.price?.let { "p" to JsonPrimitive(it) }, r.change?.let { "c" to JsonPrimitive(it) }).toMap()) }),
        ))
        store.put(KEY, json.toString())
    } finally {
        http.close()
    }
}

class WatchlistWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        // a new or stale widget fetches its prices first (Glance gives this call time for it); the worker keeps them fresh
        val cached = readSnapshot(context)
        if (cached == null || System.currentTimeMillis() - cached.updated > 30 * 60_000L) runCatching { refreshSnapshot(context) }
        val snapshot = readSnapshot(context)
        ensureScheduled(context)
        provideContent { Content(context, snapshot) }
    }

    @Composable
    private fun Content(context: Context, s: WidgetSnapshot?) {
        val bg = ColorProvider(PaperColors.surface, GraphiteColors.surface)
        val text = ColorProvider(PaperColors.text, GraphiteColors.text)
        val muted = ColorProvider(PaperColors.muted, GraphiteColors.muted)
        val up = ColorProvider(PaperColors.up, GraphiteColors.up)
        val down = ColorProvider(PaperColors.down, GraphiteColors.down)
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)!!
        Column(GlanceModifier.fillMaxSize().background(bg).cornerRadius(16.dp).padding(12.dp)) {
            Row(GlanceModifier.fillMaxWidth().clickable(actionStartActivity(open)), verticalAlignment = Alignment.CenterVertically) {
                Text(s?.list ?: "Watchlist", style = TextStyle(color = text, fontSize = 15.sp, fontWeight = FontWeight.Medium), modifier = GlanceModifier.defaultWeight())
                Text(
                    s?.let { DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(it.updated).atZone(ZoneId.systemDefault())) } ?: "loading…",
                    style = TextStyle(color = muted, fontSize = 12.sp),
                )
            }
            if (s == null) {
                Text("Prices appear after the first update.", style = TextStyle(color = muted, fontSize = 13.sp), modifier = GlanceModifier.padding(top = 6.dp))
            } else {
                LazyColumn(GlanceModifier.defaultWeight().fillMaxWidth().padding(top = 4.dp)) {
                    items(s.rows, itemId = { it.symbol.hashCode().toLong() }) { r ->
                        val intent = Intent(open).putExtra(EXTRA_SYMBOL, r.symbol).setData(android.net.Uri.parse("tradebot://chart/${r.symbol}"))
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        Row(GlanceModifier.fillMaxWidth().padding(vertical = 5.dp).clickable(actionStartActivity(intent)), verticalAlignment = Alignment.CenterVertically) {
                            Text(r.symbol, style = TextStyle(color = text, fontSize = 14.sp), modifier = GlanceModifier.defaultWeight(), maxLines = 1)
                            Text(r.price?.let { formatPrice(it) } ?: "—", style = TextStyle(color = text, fontSize = 14.sp))
                            Spacer(GlanceModifier.width(10.dp))
                            val c = r.change
                            if (c == null) Text("—", style = TextStyle(color = muted, fontSize = 13.sp))
                            else {
                                // colour always pairs with a triangle
                                val f = formatChange(c)
                                val (mark, colour) = when (f.direction) {
                                    Direction.Up -> "▲ " to up
                                    Direction.Down -> "▼ " to down
                                    Direction.Flat, Direction.None -> "" to muted
                                }
                                Text(mark + f.text, style = TextStyle(color = colour, fontSize = 13.sp))
                            }
                        }
                    }
                }
            }
        }
    }
}

class WatchlistWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = WatchlistWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        ensureScheduled(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
    }
}

/** The periodic refresh while a widget exists (kept if already scheduled). */
internal fun ensureScheduled(context: Context) {
    WorkManager.getInstance(context).enqueueUniquePeriodicWork(
        WORK, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<WidgetWorker>(30, TimeUnit.MINUTES).build(),
    )
}

class WidgetWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        refreshSnapshot(applicationContext)
        WatchlistWidget().updateAll(applicationContext)
        return Result.success()
    }
}
