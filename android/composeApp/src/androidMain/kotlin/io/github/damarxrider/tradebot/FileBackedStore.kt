// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import android.content.Context
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * [base] with the large cached values (price histories, fundamentals, indicator series) in a file each: SharedPreferences
 * loads every value at start and rewrites its whole file on each change (#324). A file nobody wrote for [UNUSED_MS] is
 * deleted (a symbol no longer looked at; entries in use are rewritten as they grow or expire), as the desktop's cache
 * drops what wasn't used for 60 days. Values an earlier version left in [base] move over when first read.
 */
class FileBackedStore(private val base: KeyValueStore, private val dir: File, now: Long = System.currentTimeMillis()) : KeyValueStore {
    init {
        dir.listFiles()?.filter { now - it.lastModified() > UNUSED_MS }?.forEach { it.delete() }
    }

    private fun isLarge(key: String) = LARGE.any { key.startsWith(it) }

    private fun file(key: String) = File(dir, URLEncoder.encode(key, "UTF-8"))

    override fun get(key: String): String? {
        if (!isLarge(key)) return base.get(key)
        val f = file(key)
        if (f.isFile) return f.readText()
        return base.get(key)?.also { put(key, it) }
    }

    override fun put(key: String, value: String) {
        if (!isLarge(key)) return base.put(key, value)
        dir.mkdirs()
        val tmp = File.createTempFile("write", TEMP, dir)
        tmp.writeText(value)
        if (!tmp.renameTo(file(key))) tmp.delete() // a cache: the next load fetches it again
        base.remove(key)
    }

    override fun keys(): Set<String> =
        base.keys() + dir.listFiles().orEmpty().filter { !it.name.endsWith(TEMP) }.map { URLDecoder.decode(it.name, "UTF-8") }

    override fun remove(key: String) {
        if (isLarge(key)) file(key).delete()
        base.remove(key)
    }

    companion object {
        val LARGE = listOf("hist.", "fund.", "extra.", "heat.")
        const val UNUSED_MS = 60 * 86_400_000L
        private const val TEMP = ".tmp"
    }
}

/** The app's store: settings in SharedPreferences, large cached values in files outside the backup. */
internal fun appStore(context: Context): KeyValueStore =
    FileBackedStore(PreferencesStore(context), File(context.applicationContext.noBackupFilesDir, "cache-values"))
