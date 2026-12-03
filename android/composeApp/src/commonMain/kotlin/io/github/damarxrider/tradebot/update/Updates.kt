// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.update

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/*
 * The in-app update check (#268): the app is installed from the signed APKs on GitHub Releases, so at a cold start it
 * asks GitHub once for the latest release and offers a newer one. Nothing runs in the background, nothing installs
 * without the system's confirmation, and a failed check is silent until the next start.
 */

/** The latest release of this repository, over HTTPS (GitHub's API: drafts and pre-releases aren't "latest"). */
const val LATEST_RELEASE_URL = "https://api.github.com/repos/daMarxrider/trading_bot_3/releases/latest"

/** A release that can be installed: its version, notes and the APK to download. */
data class Release(val version: String, val notes: String, val apkName: String, val apkUrl: String)

/** "v2.27.1", "2.27.1", "2.28" -> [2, 27, 1]; null when it isn't a version. Anything after a '-' or '+' is ignored. */
fun parseVersion(text: String): List<Int>? {
    val core = text.trim().removePrefix("v").removePrefix("V").substringBefore('-').substringBefore('+')
    val parts = core.split('.')
    if (parts.isEmpty() || parts.any { it.isEmpty() || !it.all(Char::isDigit) }) return null
    return parts.map { it.toInt() }
}

/** Whether [candidate] is a later version than [current]; a missing part counts as 0 (2.28 = 2.28.0). */
fun isNewer(candidate: String, current: String): Boolean {
    val a = parseVersion(candidate) ?: return false
    val b = parseVersion(current) ?: return false
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return false
}

/** The release in GitHub's answer if it is a published (not draft, not pre-release) one with a `tradebot-*.apk`. */
fun parseRelease(json: String): Release? {
    val o = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return null
    fun flag(key: String) = (o[key] as? JsonPrimitive)?.booleanOrNull == true
    if (flag("draft") || flag("prerelease")) return null
    val tag = (o["tag_name"] as? JsonPrimitive)?.content ?: return null
    parseVersion(tag) ?: return null
    val asset = (o["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.firstOrNull { a ->
        val name = (a["name"] as? JsonPrimitive)?.content.orEmpty()
        name.startsWith("tradebot-") && name.endsWith(".apk")
    } ?: return null
    val url = (asset["browser_download_url"] as? JsonPrimitive)?.content?.takeIf { it.startsWith("https://") } ?: return null
    return Release(
        tag.removePrefix("v"),
        (o["body"] as? JsonPrimitive)?.content.orEmpty().trim(),
        (asset["name"] as JsonPrimitive).content,
        url,
    )
}

private const val REPO_URL = "https://github.com/daMarxrider/trading_bot_3"
private val COMPARE_LINK = Regex("""https://github\.com/daMarxrider/trading_bot_3/compare/\S+?\.\.\.\S+""")

/**
 * GitHub's generated notes end in "Full Changelog: .../compare/<previous>...<new>", which only spans the last release.
 * Points that link at the installed version instead, so it shows everything the update brings; adds it if missing.
 */
fun changelogSince(notes: String, current: String, version: String): String {
    val link = "$REPO_URL/compare/v${current.removePrefix("v")}...v${version.removePrefix("v")}"
    return if (COMPARE_LINK.containsMatchIn(notes)) {
        COMPARE_LINK.replace(notes) { link }
    } else {
        listOf(notes, "**Full Changelog**: $link").filter { it.isNotBlank() }.joinToString("\n\n")
    }
}

/** One request for the latest release; null when there is none newer than [current] or the check fails. */
suspend fun checkForUpdate(http: HttpClient, current: String, url: String = LATEST_RELEASE_URL): Release? {
    val text = try {
        val r = http.get(url) { header("Accept", "application/vnd.github+json") }
        if (!r.status.isSuccess()) return null
        r.bodyAsText()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) { // offline, rate limited: try again at the next start
        return null
    }
    return parseRelease(text)?.takeIf { isNewer(it.version, current) }
        ?.let { it.copy(notes = changelogSince(it.notes, current, it.version)) }
}

/** The process has checked already: a rotation or a resume doesn't count as a start. */
object UpdateSession {
    var checked = false
}

/** Settings → "Check for updates at start" (on by default) and what the check found. */
class UpdateState(private val store: KeyValueStore) {
    var enabled by mutableStateOf(store.get(KEY_ENABLED)?.toBooleanStrictOrNull() ?: true)
        private set

    /** The release to offer; null when there is nothing to show. */
    var offer by mutableStateOf<Release?>(null)

    /** A note after the setting was switched off for a denied permission, for the screen to show once. */
    var notice by mutableStateOf<String?>(null)

    fun chooseEnabled(on: Boolean) {
        enabled = on
        store.put(KEY_ENABLED, on.toString())
        if (on) notice = null
    }

    /** The user didn't allow installing apps: stop offering updates, and say where to turn it on again. */
    fun permissionDenied() {
        chooseEnabled(false)
        offer = null
        notice = "tradebot may not install apps, so it no longer looks for new versions. Turn this on again in Settings → Check for updates at start."
    }

    companion object {
        const val KEY_ENABLED = "update.check"
    }
}

/** Downloads and hands an update to the system installer (Android); the system asks the user to confirm. */
interface UpdateInstaller {
    /**
     * Whether the start-up check runs: not in a debug build, which GitHub's release (signed with the release key)
     * could never replace.
     */
    val automatic: Boolean

    /** Whether tradebot may install apps ("Install unknown apps"). */
    fun canInstall(): Boolean

    /** Opens the system screen for that permission; [onResult] gets whether it was granted on the way back. */
    fun requestPermission(onResult: (Boolean) -> Unit)

    /**
     * Downloads [release], checks it is signed like the installed app and opens the system installer. Returns null
     * when the installer is open, else why not. [onProgress] gets 0..1 while downloading.
     */
    suspend fun install(release: Release, onProgress: (Float) -> Unit): String?
}

/** The platform's installer, or null where the app can't update itself. */
@androidx.compose.runtime.Composable
expect fun rememberUpdateInstaller(): UpdateInstaller?
