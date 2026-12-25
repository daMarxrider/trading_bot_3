// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.github.damarxrider.tradebot.account.Journal
import io.github.damarxrider.tradebot.alerts.AlertStore
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.Watchlists
import io.github.damarxrider.tradebot.wallets.Chain
import io.github.damarxrider.tradebot.wallets.MapStore
import io.github.damarxrider.tradebot.wallets.WalletStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ETH = "0x1111111111111111111111111111111111111111"

class SyncSettingsTest {
    private val golden = parseJson(readTestResource("sync/golden.json")).obj()["settings"].obj()

    private fun kinds(store: MapStore = MapStore()) = PhoneSettings(store, store).kinds()

    private fun side(store: MapStore) = PhoneSide(Journal(store), store, { 0L }, settings = { kinds(store) }) { _, _, _ -> null }

    @Test
    fun canonicalJsonIsTheDesktops() {
        for (g in golden["canonical"].list().map { it.obj() }) {
            assertEquals(g["text"], canonical(Json.parseToJsonElement(g["json"] as String)), g["json"] as String)
        }
    }

    @Test
    fun theDefaultsAreTheDesktops() {
        @Suppress("UNCHECKED_CAST")
        val want = golden["defaults"].obj() as Map<String, String>
        assertEquals(want, settingDefaults().mapValues { (k, v) -> setting(k, v).digest })
        val fresh = side(MapStore()).records()
        for ((key, digest) in want) assertEquals(digest, fresh.getValue(key).digest, "a fresh phone has the default $key")
    }

    @Test
    fun whatThePhoneKeepsWholeComesBackToTheByte() {
        val kinds = kinds()
        for (g in golden["round_trip"].list().map { it.obj() }) {
            val key = g["key"] as String
            val kind = kinds.first { key.startsWith(it.prefix) }
            val kept = assertNotNull(kind.normal(Json.parseToJsonElement(g["text"] as String)), key)
            assertEquals(g["text"], canonical(kept), key)
        }
    }

    @Test
    fun whatThePhoneCantRunIsOnlyHeld() {
        val kinds = kinds()
        for (g in golden["cannot_keep"].list().map { it.obj() }) {
            val key = g["key"] as String
            assertNull(kinds.first { key.startsWith(it.prefix) }.normal(Json.parseToJsonElement(g["text"] as String)), key)
        }
    }

    @Test
    fun receivedSettingsAreWrittenAndOfferedBackUnchanged() = runTest {
        val store = MapStore()
        val side = side(store)
        val received = listOf(
            setting("set:watchlist:Tech", JsonObject(mapOf("name" to JsonPrimitive("Tech"), "symbols" to Json.parseToJsonElement("""["AAPL","MSFT"]""")))),
            setting("set:chain:eth", Json.parseToJsonElement("""{"enabled":true,"decoys":true,"decoy_count":7}""")),
            setting("set:decoy:eth:0x${"3".repeat(40)}", Json.parseToJsonElement("""{"chain":"eth","address":"0x${"3".repeat(40)}","kind":"evm"}""")),
            setting("set:wallet:eth:$ETH", Json.parseToJsonElement("""{"chain":"eth","address":"$ETH","label":"cold"}""")),
            setting("set:portfolio:benchmark", JsonPrimitive("URTH")),
            setting("set:alert:x1", Json.parseToJsonElement(golden["round_trip"].list().first().obj()["text"] as String)),
            setting("set:alert:x2", Json.parseToJsonElement(golden["cannot_keep"].list().first().obj()["text"] as String)),
            setting("set:news:feed:https://example.com/rss", Json.parseToJsonElement("""{"name":"Example","url":"https://example.com/rss"}""")),
        )
        assertEquals(emptyMap(), side.apply(received))
        assertEquals(listOf("AAPL", "MSFT"), Watchlists.fromJson(store.get(MarketsState.KEY_WATCHLISTS)!!)!!.lists.first { it.name == "Tech" }.entries.map { it.symbol })
        val wallets = WalletStore(store, store)
        assertEquals(listOf("cold"), wallets.wallets(Chain.ETH).map { it.label })
        assertEquals(7, wallets.decoyCount(Chain.ETH))
        assertEquals(1, wallets.decoys(Chain.ETH).size)
        assertEquals("URTH", store.get("portfolio.benchmark"))
        assertEquals(listOf("x1"), AlertStore(store).load().map { it.id }, "the alert it can't run is only held")
        val back = side.records(received.associate { it.key to it.digest })
        for (r in received) assertEquals(r.digest, back.getValue(r.key).digest, "${r.key} comes back as it came")
    }

    @Test
    fun aSettingGoneSinceTheLastSyncIsADeletion() = runTest {
        val store = MapStore()
        val side = side(store)
        val list = setting("set:watchlist:Tech", Json.parseToJsonElement("""{"name":"Tech","symbols":["AAPL"]}"""))
        side.apply(listOf(list))
        side.apply(listOf(Record(list.key, null)))
        assertTrue(Watchlists.fromJson(store.get(MarketsState.KEY_WATCHLISTS)!!)!!.lists.none { it.name == "Tech" })
        assertNull(side.records(mapOf(list.key to list.digest)).getValue(list.key).data, "gone since the last sync: deleted here")
    }

    @Test
    fun aKeyOfAnUnknownKindIsHeldNeverDeleted() = runTest {
        val store = MapStore()
        val side = side(store)
        val future = setting("set:future:1", Json.parseToJsonElement("""{"v":1}"""))
        assertEquals(emptyMap(), side.apply(listOf(future)))
        assertEquals(future.digest, side.records(mapOf(future.key to future.digest)).getValue(future.key).digest)
    }

    @Test
    fun theLastWatchlistIsNeverDeleted() = runTest {
        val store = MapStore()
        side(store).apply(listOf(Record("set:watchlist:Main", null)))
        assertEquals(listOf("Main"), (Watchlists.fromJson(store.get(MarketsState.KEY_WATCHLISTS) ?: Watchlists.Default.toJson()) ?: Watchlists.Default).lists.map { it.name })
    }

    @Test
    fun aScalableLedgerWithoutItsExportAsksForTheExportOnlyWhenItCantBeRebuilt() {
        val store = MapStore()
        assertTrue(!scalableExportMissing(store), "nothing imported: nothing to ask")
        store.put("portfolio.ledger.scalable", "[]")
        assertTrue(!scalableExportMissing(store), "an export with nothing in it: nothing to ask")
        store.put("portfolio.ledger.scalable", "[[0,\"deposit\",100.0,true,\"\",\"\",0.0,null,0.0]]")
        assertTrue(!scalableExportMissing(store), "imported before v2.46.0: the export is rebuilt (#407)")
        store.put("portfolio.ledger.scalable", "[[500,\"deposit\",100.0,true,\"\",\"\",0.0,null,0.0]]")
        assertTrue(scalableExportMissing(store), "an export can't say half a second: not rebuilt, so asked for")
        saveDocument(store, "scalable", "transactions", "the export")
        assertTrue(!scalableExportMissing(store))
    }
}
