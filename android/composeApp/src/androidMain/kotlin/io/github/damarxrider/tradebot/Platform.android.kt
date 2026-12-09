// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The app's settings file; the background alert worker reads the same one. */
internal class PreferencesStore(context: Context) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences("tradebot", Context.MODE_PRIVATE)
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String) = prefs.edit().putString(key, value).apply()
    override fun keys(): Set<String> = prefs.all.keys.toSet()
    override fun remove(key: String) = prefs.edit().remove(key).apply()
}

/** Values encrypted with AES-GCM under a Keystore key (alias [ALIAS]); the IV is stored in front of each value. */
internal class KeystoreSecretStore(context: Context) : SecretStore {
    private val prefs = context.applicationContext.getSharedPreferences("tradebot.secrets", Context.MODE_PRIVATE)

    private fun key(): javax.crypto.SecretKey {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? java.security.KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                ALIAS, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
            ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build(),
        )
        return gen.generateKey()
    }

    override fun get(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        return try {
            val bytes = android.util.Base64.decode(stored, android.util.Base64.NO_WRAP)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key(), javax.crypto.spec.GCMParameterSpec(128, bytes, 0, 12))
            String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        } catch (e: java.security.GeneralSecurityException) {
            null // the Keystore key is gone (e.g. restored onto another phone): the value can't be read, so ask again
        }
    }

    override fun put(key: String, value: String) {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key())
        val out = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(key, android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)).apply()
    }

    override fun remove(key: String) = prefs.edit().remove(key).apply()

    private companion object {
        const val ALIAS = "tradebot.secrets"
    }
}

@Composable
actual fun rememberSecretStore(): SecretStore {
    val context = LocalContext.current
    return remember(context) { KeystoreSecretStore(context) }
}

actual fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
    javax.crypto.Mac.getInstance("HmacSHA256").run {
        init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

actual fun sha256(data: ByteArray): ByteArray = java.security.MessageDigest.getInstance("SHA-256").digest(data)

actual fun zlibCompress(data: ByteArray): ByteArray {
    val deflater = java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION)
    return try {
        deflater.setInput(data)
        deflater.finish()
        val out = java.io.ByteArrayOutputStream(data.size / 4 + 64)
        val buf = ByteArray(8192)
        while (!deflater.finished()) out.write(buf, 0, deflater.deflate(buf))
        out.toByteArray()
    } finally {
        deflater.end()
    }
}

actual fun zlibDecompress(data: ByteArray): ByteArray {
    val inflater = java.util.zip.Inflater()
    return try {
        inflater.setInput(data)
        val out = java.io.ByteArrayOutputStream(data.size * 4 + 64)
        val buf = ByteArray(8192)
        while (!inflater.finished()) {
            val n = inflater.inflate(buf)
            if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) throw IllegalArgumentException("truncated zlib data")
            out.write(buf, 0, n)
        }
        out.toByteArray()
    } catch (e: java.util.zip.DataFormatException) {
        throw IllegalArgumentException("not zlib data: ${e.message}", e)
    } finally {
        inflater.end()
    }
}

@Composable
actual fun rememberAuthenticator(): Authenticator {
    val context = LocalContext.current
    return remember(context) {
        object : Authenticator {
            override val unavailable: String?
                get() = when {
                    android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P -> "Placing orders needs Android 9 or newer, which can confirm them with your fingerprint or screen lock."
                    !(context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure ?: false) -> "Set a screen lock (PIN, pattern, password or fingerprint) on this phone to place orders: every order is confirmed with it."
                    else -> null
                }

            override fun confirm(title: String, subtitle: String, onResult: (Boolean, String?) -> Unit) {
                unavailable?.let { return onResult(false, it) }
                if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) return
                val builder = android.hardware.biometrics.BiometricPrompt.Builder(context).setTitle(title).setSubtitle(subtitle)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    builder.setAllowedAuthenticators(
                        android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG or
                            android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    builder.setDeviceCredentialAllowed(true)
                }
                builder.build().authenticate(
                    android.os.CancellationSignal(),
                    context.mainExecutor,
                    object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?) = onResult(true, null)
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) = onResult(false, errString?.toString())
                    },
                )
            }
        }
    }
}

@Composable
actual fun rememberOpenTextFile(onText: (String?) -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        onText(uri?.let { u -> runCatching { context.contentResolver.openInputStream(u)?.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull() })
    }
    return { launcher.launch(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "application/csv", "application/octet-stream")) }
}

@Composable
actual fun rememberPinWidget(): (() -> Unit)? {
    val context = LocalContext.current
    return remember(context) {
        val manager = context.getSystemService(android.appwidget.AppWidgetManager::class.java)
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O || manager?.isRequestPinAppWidgetSupported != true) null
        else ({ manager.requestPinAppWidget(android.content.ComponentName(context, io.github.damarxrider.tradebot.widget.WatchlistWidgetReceiver::class.java), null, null) })
    }
}

@Composable
actual fun rememberAppVersion(): String {
    val context = LocalContext.current
    return remember(context) { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "" }
}

@Composable
actual fun rememberKeyValueStore(): KeyValueStore {
    val context = LocalContext.current
    return remember(context) { appStore(context) }
}

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) = BackHandler(enabled, onBack)

private val formatters = TimeStyle.entries.associateWith { style ->
    val pattern = when (style) {
        TimeStyle.Clock -> "HH:mm"
        TimeStyle.Day -> "d MMM"
        TimeStyle.DayClock -> "d MMM HH:mm"
        TimeStyle.Date -> "d MMM yyyy"
        TimeStyle.Month -> "MMM yyyy"
    }
    DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH) // the app's copy is English, so are month names
}

actual fun formatTime(epochMillis: Long, style: TimeStyle): String =
    formatters.getValue(style).format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))

@Composable
actual fun SystemBars(hidden: Boolean) {
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(view, hidden) {
        var context = view.context
        while (context is android.content.ContextWrapper && context !is android.app.Activity) context = context.baseContext
        val window = (context as? android.app.Activity)?.window
        val controller = window?.let { androidx.core.view.WindowCompat.getInsetsController(it, view) }
        val bars = androidx.core.view.WindowInsetsCompat.Type.systemBars()
        if (controller != null) {
            controller.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (hidden) controller.hide(bars) else controller.show(bars)
        }
        onDispose { controller?.show(bars) }
    }
}
