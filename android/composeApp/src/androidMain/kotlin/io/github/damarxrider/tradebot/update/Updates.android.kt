// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.update

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

@Composable
actual fun rememberUpdateInstaller(): UpdateInstaller? {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { _ ->
        val granted = canInstallPackages(context)
        pending?.invoke(granted)
        pending = null
    }
    return remember(context) {
        object : UpdateInstaller {
            override val automatic: Boolean =
                context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0

            override fun canInstall(): Boolean = canInstallPackages(context)

            override fun requestPermission(onResult: (Boolean) -> Unit) {
                if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return onResult(true)
                pending = onResult
                launcher.launch(
                    android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:${context.packageName}"),
                    ),
                )
            }

            override suspend fun install(
                release: Release,
                onProgress: (Float) -> Unit,
            ): String? {
                val file = try {
                    downloadUpdate(context, release, onProgress)
                } catch (e: java.io.IOException) {
                    return "The download failed: ${e.message}"
                }
                signatureProblem(context, file)?.let { file.delete(); return it }
                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                return try {
                    context.startActivity(intent)
                    null
                } catch (e: android.content.ActivityNotFoundException) {
                    "No installer on this device opened the update."
                }
            }
        }
    }
}

private fun canInstallPackages(context: android.content.Context): Boolean =
    android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

/** The APK into the cache's updates/ folder (the FileProvider's only path); earlier downloads are removed first. */
private suspend fun downloadUpdate(
    context: android.content.Context,
    release: Release,
    onProgress: (Float) -> Unit,
): java.io.File = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val dir = java.io.File(context.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
    val file = java.io.File(dir, release.apkName.replace(Regex("[^A-Za-z0-9._-]"), "_"))
    val connection = java.net.URL(release.apkUrl).openConnection() as java.net.HttpURLConnection // HTTPS: parseRelease
    connection.instanceFollowRedirects = true // GitHub hands the asset to its storage host over HTTPS
    connection.connectTimeout = 15_000
    connection.readTimeout = 30_000
    try {
        if (connection.responseCode !in 200..299) throw java.io.IOException("HTTP ${connection.responseCode}")
        val total = connection.contentLengthLong
        connection.inputStream.use { input ->
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var done = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    done += n
                    if (total > 0) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { onProgress(done.toFloat() / total) }
                }
            }
        }
    } finally {
        connection.disconnect()
    }
    file
}

/** Why [apk] may not replace the installed app (another package, or another signing certificate); null if it may. */
@Suppress("DEPRECATION") // GET_SIGNATURES is the only way before Android 9
private fun signatureProblem(context: android.content.Context, apk: java.io.File): String? {
    val pm = context.packageManager
    val modern = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
    val flags = if (modern) android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES else android.content.pm.PackageManager.GET_SIGNATURES
    val archive = pm.getPackageArchiveInfo(apk.path, flags) ?: return "The download isn't an app package."
    if (archive.packageName != context.packageName) return "The download is another app (${archive.packageName})."
    val installed = pm.getPackageInfo(context.packageName, flags)
    fun signers(info: android.content.pm.PackageInfo): Set<String> = (
        if (modern) info.signingInfo?.apkContentsSigners?.toList() else info.signatures?.toList()
    ).orEmpty().map { it.toCharsString() }.toSet()
    val mine = signers(installed)
    val theirs = signers(archive)
    return if (mine.isEmpty() || theirs != mine) "The download isn't signed like this app, so it wasn't installed." else null
}
