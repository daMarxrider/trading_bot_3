// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.alerts

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.damarxrider.tradebot.PreferencesStore
import io.github.damarxrider.tradebot.data.createHttpClient
import io.github.damarxrider.tradebot.data.createMarketData
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

private const val CHANNEL = "alerts"
private const val WORK = "tradebot-alerts"
private const val EVOLVE_CHANNEL = "evolve"

/** The intent extra MainActivity reads to open a symbol on the chart (a tapped notification). */
const val EXTRA_SYMBOL = "io.github.damarxrider.tradebot.SYMBOL"

private fun ensureChannel(context: Context) {
    val nm = context.getSystemService(NotificationManager::class.java)
    if (nm.getNotificationChannel(CHANNEL) == null) {
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Price and indicator alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "An alert you set fired"
            },
        )
    }
}

internal fun notificationsAllowed(context: Context): Boolean =
    Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

/** Mockup "Alerts" C: title and text, tapping opens the symbol on the chart. */
internal fun showNotification(context: Context, fired: Fired) {
    if (!notificationsAllowed(context)) return
    ensureChannel(context)
    val open = context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply {
        putExtra(EXTRA_SYMBOL, fired.alert.symbol)
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val pending = PendingIntent.getActivity(
        context, fired.alert.id.hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val n = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(android.R.drawable.ic_popup_reminder)
        .setContentTitle(fired.title)
        .setContentText(fired.text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(fired.text))
        .setContentIntent(pending)
        .setAutoCancel(true)
        .setCategory(NotificationCompat.CATEGORY_REMINDER)
        .addAction(0, "Open chart", pending)
        .build()
    context.getSystemService(NotificationManager::class.java).notify(fired.alert.id.hashCode(), n)
}

/** A notification that just opens the app. */
internal fun showTextNotification(context: Context, id: String, title: String, text: String) {
    if (!notificationsAllowed(context)) return
    val nm = context.getSystemService(NotificationManager::class.java)
    if (nm.getNotificationChannel(EVOLVE_CHANNEL) == null) {
        nm.createNotificationChannel(
            NotificationChannel(EVOLVE_CHANNEL, "Evolve runs", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "A search you started has finished"
            },
        )
    }
    val open = context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val pending = PendingIntent.getActivity(context, id.hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val n = NotificationCompat.Builder(context, EVOLVE_CHANNEL)
        .setSmallIcon(android.R.drawable.ic_popup_reminder)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setContentIntent(pending)
        .setAutoCancel(true)
        .build()
    context.getSystemService(NotificationManager::class.java).notify(id.hashCode(), n)
}

/** Background pass: runs the due alerts with the app closed. Android runs periodic work at most every 15 minutes. */
class AlertWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!notificationsAllowed(applicationContext)) return Result.success() // keep alerts armed until allowed
        val http = createHttpClient()
        try {
            val prefs = io.github.damarxrider.tradebot.appStore(applicationContext)
            io.github.damarxrider.tradebot.scripts.ScriptStore.ensureLoaded(prefs) // alerts may use script indicators
            val store = AlertStore(prefs)
            val fired = AlertRunLock.withLock { store.runDue(createMarketData(http), System.currentTimeMillis()) }
            fired.forEach { showNotification(applicationContext, it) }
            if (store.load().none { it.enabled }) scheduleAlerts(applicationContext, false)
        } finally {
            http.close()
        }
        return Result.success()
    }
}

internal fun scheduleAlerts(context: Context, anyEnabled: Boolean) {
    val wm = WorkManager.getInstance(context)
    if (anyEnabled) {
        wm.enqueueUniquePeriodicWork(
            WORK, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<AlertWorker>(15, TimeUnit.MINUTES).build(),
        )
    } else {
        wm.cancelUniqueWork(WORK)
    }
}

@Composable
actual fun rememberAlertDelivery(): AlertDelivery {
    val context = LocalContext.current.applicationContext
    var pending by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        pending?.invoke(granted)
        pending = null
    }
    return remember(context, launcher) {
        object : AlertDelivery {
            override fun notify(fired: Fired) = showNotification(context, fired)
            override fun notifyText(id: String, title: String, text: String) = showTextNotification(context, id, title, text)
            override fun openSettings() {
                context.startActivity(
                    Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            override fun schedule(anyEnabled: Boolean) = scheduleAlerts(context, anyEnabled)
            override val allowed: Boolean get() = notificationsAllowed(context)
            override fun requestPermission(onResult: (Boolean) -> Unit) {
                if (Build.VERSION.SDK_INT < 33 || notificationsAllowed(context)) return onResult(true)
                pending = onResult
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
