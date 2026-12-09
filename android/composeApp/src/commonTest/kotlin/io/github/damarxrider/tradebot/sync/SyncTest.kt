// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.account.Fill
import io.github.damarxrider.tradebot.account.Journal
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class MapStore : KeyValueStore {
    val map = HashMap<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String) { map[key] = value }
    override fun keys() = map.keys.toSet()
    override fun remove(key: String) { map.remove(key) }
}

private const val T0 = 1_772_442_900_000L // 2026-03-02 09:15 UTC

class SyncTest {
    private val golden = parseJson(readTestResource("sync/golden.json")).obj()

    @Suppress("UNCHECKED_CAST")
    private fun strings(v: Any?) = v.obj() as Map<String, String>

    @Test
    fun keysAndDigestsAreTheDesktops() {
        for (g in golden["fills"].list().map { it.obj() }) {
            val data = strings(g["data"])
            val d = data
            val fill = Fill(0, d.getValue("time").toLong(), d.getValue("mode"), d.getValue("broker"), d.getValue("bot"), d.getValue("symbol"), d.getValue("side"),
                d.getValue("amount").toDouble(), d.getValue("price").toDouble(), d.getValue("fee").toDouble(), d.getValue("order_id"), d.getValue("status"), d.getValue("note"), d.getValue("tags"))
            assertEquals(data, fillData(fill), "the phone's fill writes the same fields")
            assertEquals(g["key"], fillKey(data))
            assertEquals(g["digest"], digest(data))
        }
        for (g in golden["docs"].list().map { it.obj() }) {
            assertEquals(g["digest"], docDigest(g["text"] as String), g["key"] as String)
            assertEquals(g["text"], unpack(g["packed"] as String), "the phone unpacks what the desktop packed")
            assertEquals(g["digest"], Record(g["key"] as String, mapOf("packed" to g["packed"] as String)).digest)
        }
    }

    @Test
    fun theMergeIsTheDesktops() {
        for (g in golden["merges"].list().map { it.obj() }) {
            val p = plan(strings(g["mine"]), strings(g["theirs"]), strings(g["base"]))
            assertEquals(listOf(g["give"], g["take"], g["conflicts"]), listOf(p.give, p.take, p.conflicts), g["name"] as String)
        }
    }

    @Test
    fun thePairingCodeIsTheDesktops() {
        for (g in golden["pairing"].list().map { it.obj() }) {
            assertEquals(g["code"], pairingCode(g["fingerprint"] as String, g["phone"] as String, g["desktop"] as String))
            assertEquals(g["commit"], commitment(g["phone"] as String))
        }
    }

    @Test
    fun aDeletedFillLeavesATombstoneThatIsSent() = runTest {
        val store = MapStore()
        val journal = Journal(store)
        val id = journal.record("SAP.DE", "buy", 2.0, 180.5, T0)
        val side = PhoneSide(journal, store, { T0 }) { _, _, _ -> null }
        val key = side.records().keys.single()
        journal.delete(id)
        assertNull(side.records().getValue(key).data)
        assertEquals(listOf(key), plan(side.records().mapValues { it.value.digest }, mapOf(key to "v1"), mapOf(key to "v1")).give)
    }

    @Test
    fun receivedFillsAndDocumentsAreApplied() = runTest {
        val store = MapStore()
        val journal = Journal(store)
        journal.record("SAP.DE", "buy", 2.0, 180.5, T0, broker = "scalable", orderId = "X1")
        journal.record("ETH/USDT", "buy", 1.0, 3000.0, T0)
        val imported = mutableListOf<Triple<String, String, String>>()
        val side = PhoneSide(journal, store, { T0 }) { b, k, t -> imported += Triple(b, k, t); if (k == "trades") "bad file" else null }
        val records = side.records().values
        val sap = records.first { it.data!!["symbol"] == "SAP.DE" }
        val eth = records.first { it.data!!["symbol"] == "ETH/USDT" }
        val errors = side.apply(listOf(
            Record(sap.key, sap.data!! + ("note" to "edited there")),
            Record(eth.key, null),
            Record("fill:new", fillData(Fill(0, T0, "live", "", "", "AAPL", "sell", 1.0, 200.0, 0.0))),
            Record(docKey("traderepublic", "holdings"), mapOf("packed" to pack("symbol,quantity\nAAPL,1\n"))),
            Record(docKey("scalable", "trades"), mapOf("packed" to pack("x"))),
            Record(docKey("scalable", "transactions"), mapOf("packed" to pack("the export"))),
            Record(docKey("traderepublic", "trades"), mapOf("packed" to "broken")),
            Record(docKey("scalable", "passwords"), mapOf("packed" to pack("no"))),
        ))
        assertEquals("bad file", errors.getValue("doc:scalable:trades"))
        assertTrue(errors.getValue("doc:traderepublic:trades").startsWith("doc:traderepublic:trades: not a packed document"))
        assertEquals(2, errors.size)
        assertEquals(docDigest("the export"), side.records().getValue(docKey("scalable", "transactions")).digest, "kept for the next sync")
        assertTrue(docKey("scalable", "trades") !in side.records(), "a file the import refused isn't kept")
        assertEquals(listOf("SAP.DE" to "edited there", "AAPL" to ""), journal.fills.map { it.symbol to it.note })
        assertNull(side.records().getValue(eth.key).data, "the deletion is remembered, not sent back")
        assertEquals(listOf("traderepublic" to "holdings", "scalable" to "trades", "scalable" to "transactions"), imported.map { it.first to it.second }, "only the known documents")
    }

    @Test
    fun documentsAreTheImportsAsTheyCame() {
        val store = MapStore()
        store.put("holdings.scalable", "symbol;quantity\nSAP.DE;2\n")
        val export = "date;type\n" + "2026-03-02;Buy\n".repeat(400)
        saveDocument(store, "scalable", "transactions", export)
        assertTrue(store.get(documentStoreKey("scalable", "transactions"))!!.length * 5 < export.length, "kept packed, not as text")
        store.put(documentStoreKey("traderepublic", "trades"), " ")
        val records = PhoneSide(Journal(store), store, { T0 }) { _, _, _ -> null }.records()
        assertEquals(setOf("doc:scalable:holdings", "doc:scalable:transactions"), records.keys)
        val sent = records.getValue("doc:scalable:transactions")
        assertEquals(export, unpack(sent.data!!.getValue("packed")))
        assertEquals(docDigest(export), sent.digest)
        assertTrue(documentStoreKey("traderepublic", "holdings") == "holdings.traderepublic", "where the Portfolio reads it")
    }
}
