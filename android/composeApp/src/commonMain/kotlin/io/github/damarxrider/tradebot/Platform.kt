// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import androidx.compose.runtime.Composable

/** Small string settings that survive restarts (Android: SharedPreferences). */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String)

    /** Every key (the cache screen counts and clears cached entries). */
    fun keys(): Set<String> = emptySet()
    fun remove(key: String) {}
}

/**
 * Secrets (broker API keys), kept apart from [KeyValueStore]: on Android each value is encrypted with an AES key that
 * lives in the Android Keystore and never leaves it.
 */
interface SecretStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

@Composable
expect fun rememberSecretStore(): SecretStore

/** HMAC-SHA256 of [data] with [key] (broker request signing). */
expect fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray

/** SHA-256 of [data] (address checksums of the watched wallets). */
expect fun sha256(data: ByteArray): ByteArray

/** zlib (RFC 1950, Python's `zlib.compress`) at the best ratio: the synced documents (#336). */
expect fun zlibCompress(data: ByteArray): ByteArray

/** The bytes of [zlibCompress]'s output; throws [IllegalArgumentException] on anything else. */
expect fun zlibDecompress(data: ByteArray): ByteArray

/** Confirms an action with the fingerprint, face or screen lock (every order placed from the phone). */
interface Authenticator {
    /** Why confirming isn't possible here (no screen lock, Android too old), or null. */
    val unavailable: String?

    /** Shows the system prompt; [onResult] gets true when the user confirmed, else false and the reason. */
    fun confirm(title: String, subtitle: String, onResult: (Boolean, String?) -> Unit)
}

@Composable
expect fun rememberAuthenticator(): Authenticator

/** Opens the system file picker for a text file (CSV); [onText] gets its contents, or null when cancelled. */
@Composable
expect fun rememberOpenTextFile(onText: (String?) -> Unit): () -> Unit

/** Asks the launcher to add the watchlist widget to the home screen; null where the launcher can't. */
@Composable
expect fun rememberPinWidget(): (() -> Unit)?

/** The app's version name ("2.21.0"). */
@Composable
expect fun rememberAppVersion(): String

/** The app's [KeyValueStore]. */
@Composable
expect fun rememberKeyValueStore(): KeyValueStore

/** Calls [onBack] on the system back gesture while [enabled]. */
@Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)

/**
 * [epochMillis] in the device's time zone: "HH:mm" for [TimeStyle.Clock], "d MMM" for [TimeStyle.Day],
 * "d MMM HH:mm" for [TimeStyle.DayClock], "d MMM yyyy" for [TimeStyle.Date], "MMM yyyy" for [TimeStyle.Month].
 */
expect fun formatTime(epochMillis: Long, style: TimeStyle): String

enum class TimeStyle { Clock, Day, DayClock, Date, Month }

/**
 * Hides the status and navigation bars while [hidden] (the full-screen landscape chart, mockup "chart" B); a swipe from
 * the edge shows them for a moment. They come back when it leaves the composition.
 */
@Composable
expect fun SystemBars(hidden: Boolean)
