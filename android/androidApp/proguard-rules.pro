# R8 rules for the release build (#358). The libraries ship their own consumer rules (Compose, Ktor, OkHttp,
# kotlinx-coroutines, WorkManager, Glance, CameraX); only what they can't know is here.

# kotlinx-serialization: the app uses only the JSON tree API (Json.parseToJsonElement, buildJsonObject), no
# @Serializable classes and no compiler plugin, so no serializer has to be kept.

# Ktor picks its engine with ServiceLoader (HttpClient { } names none): keep the OkHttp engine's container.
-keep class io.ktor.client.engine.okhttp.OkHttpEngineContainer { *; }

# WorkManager stores each worker's class name in its database and creates it by that name: a renamed worker would
# leave the work already scheduled by an earlier version unable to run.
-keepnames class * extends androidx.work.ListenableWorker

# Glance keeps, across updates, which widget each receiver serves by the GlanceAppWidget's canonical class name
# (GlanceAppWidgetManager.getGlanceIds, used by updateAll): a renamed widget would find none of the placed ones.
-keepnames class * extends androidx.glance.appwidget.GlanceAppWidget

# Messages name a class: an exception without a message shows its class name (Http.kt, Brokers.kt, the news), and
# the script interpreter's errors name the type of a value it can't use (PyRuntime.typeName).
-keepnames class * extends java.lang.Throwable
-keepnames class io.github.damarxrider.tradebot.scripts.**

# Crash reports: keep file names and line numbers (decoded with the build's mapping.txt).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
