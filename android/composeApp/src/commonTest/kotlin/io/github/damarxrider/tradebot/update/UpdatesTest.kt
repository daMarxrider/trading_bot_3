// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.update

import io.github.damarxrider.tradebot.KeyValueStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The update check (#268): versions, the release asset, the setting. */
class UpdatesTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
    }

    @Test
    fun versionsCompareByPatchMinorAndMajorWithOrWithoutV() {
        assertTrue(isNewer("v2.27.2", "2.27.1"), "patch")
        assertTrue(isNewer("v2.28.0", "2.27.9"), "minor")
        assertTrue(isNewer("3.0.0", "v2.99.99"), "major, either side with or without v")
        assertTrue(isNewer("v2.10.0", "2.9.0"), "numbers, not text: 10 > 9")
        assertFalse(isNewer("v2.27.1", "2.27.1"), "the same")
        assertFalse(isNewer("v2.27.0", "2.27.1"), "older")
        assertFalse(isNewer("v2.28", "2.28.0"), "a missing part is 0")
        assertFalse(isNewer("nightly", "2.27.1"), "not a version")
        assertEquals(listOf(2, 28, 0), parseVersion("v2.28.0-rc1"))
    }

    private fun release(tag: String, assets: String, draft: Boolean = false, pre: Boolean = false) =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$pre,"body":"Fixes.","assets":[$assets]}"""

    private val apk = """{"name":"tradebot-2.28.0.apk","browser_download_url":"https://github.com/x/releases/download/v2.28.0/tradebot-2.28.0.apk"}"""

    @Test
    fun theApkAssetIsChosenAndDraftsOrPreReleasesAreSkipped() {
        val notes = """{"name":"notes.txt","browser_download_url":"https://github.com/x/notes.txt"}"""
        val r = assertNotNull(parseRelease(release("v2.28.0", "$notes,$apk")))
        assertEquals(Release("2.28.0", "Fixes.", "tradebot-2.28.0.apk", "https://github.com/x/releases/download/v2.28.0/tradebot-2.28.0.apk"), r)
        assertNull(parseRelease(release("v2.28.0", notes)), "no APK")
        assertNull(parseRelease(release("v2.28.0", apk, draft = true)))
        assertNull(parseRelease(release("v2.28.0", apk, pre = true)))
        val http = """{"name":"tradebot-2.28.0.apk","browser_download_url":"http://example.com/tradebot-2.28.0.apk"}"""
        assertNull(parseRelease(release("v2.28.0", http)), "HTTPS only")
        assertNull(parseRelease("not json"))
    }

    @Test
    fun theChangelogLinkSpansFromTheInstalledVersion() {
        val notes = "## What's Changed\n* A (#1)\n\n**Full Changelog**: https://github.com/daMarxrider/trading_bot_3/compare/v2.28.0...v2.29.0"
        assertEquals(
            "## What's Changed\n* A (#1)\n\n**Full Changelog**: https://github.com/daMarxrider/trading_bot_3/compare/v2.25.0...v2.29.0",
            changelogSince(notes, "2.25.0", "2.29.0"),
        )
        assertEquals(
            "hand-written\n\n**Full Changelog**: https://github.com/daMarxrider/trading_bot_3/compare/v2.25.0...v2.29.0",
            changelogSince("hand-written", "v2.25.0", "2.29.0"),
        )
    }

    @Test
    fun theSettingIsOnByDefaultAndADenialSwitchesItOffWithANote() {
        val store = MapStore()
        val s = UpdateState(store)
        assertTrue(s.enabled)
        s.offer = Release("2.28.0", "", "tradebot-2.28.0.apk", "https://x")
        s.permissionDenied()
        assertFalse(s.enabled)
        assertNull(s.offer)
        assertTrue(s.notice!!.contains("Settings"), "says where to turn it on again")
        assertFalse(UpdateState(store).enabled, "remembered")
        s.chooseEnabled(true)
        assertTrue(UpdateState(store).enabled)
        assertNull(s.notice)
    }
}
