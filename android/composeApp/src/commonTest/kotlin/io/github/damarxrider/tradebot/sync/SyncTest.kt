// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.account.Fill
import io.github.damarxrider.tradebot.account.Journal
import io.github.damarxrider.tradebot.account.PortfolioState
import io.github.damarxrider.tradebot.account.ScalableImport
import io.github.damarxrider.tradebot.account.distributions
import io.github.damarxrider.tradebot.account.ledgerEvents
import io.github.damarxrider.tradebot.account.parseScalable
import io.github.damarxrider.tradebot.account.parseTrades
import io.github.damarxrider.tradebot.account.readDistributions
import io.github.damarxrider.tradebot.account.readLedger
import io.github.damarxrider.tradebot.account.readRealisations
import io.github.damarxrider.tradebot.account.readShareChanges
import io.github.damarxrider.tradebot.account.shareChanges
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    /** The golden's rebuild cases (#407): what an import kept, in the phone's own stored JSON, and the file rebuilt from it. */
    private val rebuilt = Json.parseToJsonElement(readTestResource("sync/golden.json")).jsonObject.getValue("rebuilt").jsonArray
        .map { it.jsonObject }.associateBy { it.getValue("name").jsonPrimitive.content }

    private fun JsonObject.raw(key: String) = getValue(key).toString()
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    /** A store holding only what an import before v2.46.0 kept of [case]: no export. */
    private fun keptOnly(case: JsonObject) = MapStore().apply {
        put(PortfolioState.KEY_LEDGER, case.raw("ledger"))
        put(PortfolioState.KEY_DISTRIBUTIONS, case.raw("distributions"))
        put(PortfolioState.KEY_REALISED, case.raw("realised"))
        put(PortfolioState.KEY_CHANGES, case.raw("changes"))
    }

    private fun shares(csv: String) = ScalableImport(parseScalable(csv)).holdings.associate { it.isin to it.quantity }

    @Test
    fun aFileThatImpliesOtherHoldingsDoesNotReadBack() {
        val g = rebuilt.getValue("transfer")
        val (head, first, buy, out, back) = g.text("text").trimEnd().lines()
        val early = listOf(head, first, out.replace("23:59:59", "00:00:00"), buy, back).joinToString("\n", postfix = "\n")
        assertEquals(mapOf("DE00TEST0080" to 30.0), shares(early), "moved out before the day's buy: five shares too many")
        fun reads(text: String) = readsBack(text, readLedger(g.raw("ledger")), readDistributions(g.raw("distributions")), readRealisations(g.raw("realised")), readShareChanges(g.raw("changes")))
        assertTrue(!reads(early))
        assertTrue(reads(g.text("text")))
    }

    @Test
    fun aPhoneWithItsOwnImportKeepsItAgainstARebuiltFile() = runTest {
        val key = docKey("scalable", "transactions")
        val store = keptOnly(rebuilt.getValue("transfer"))
        store.put("holdings.scalable", "symbol;quantity;avg_cost;isin\nMOV.DE;25;10.4;DE00TEST0080\n")
        val before = store.map.toMap()
        val imported = mutableListOf<String>()
        val side = PhoneSide(Journal(store), store, { T0 }) { _, _, text -> imported += text; null }
        // the file an older version of this app rebuilt from the same import, or another phone's
        val older = rebuilt.getValue("transfer").text("text").replace("23:59:59", "23:00:00")
        assertTrue(isRebuilt(older))
        assertEquals(emptyMap(), side.apply(listOf(Record(key, mapOf("packed" to pack(older))))))
        assertTrue(imported.isEmpty())
        assertEquals(before, store.map - documentStoreKey("scalable", "transactions"), "holdings, ledger and history as they were")
        val now = side.records().getValue(key)
        assertEquals(docDigest(older), now.digest, "the next sync has nothing to do")
        assertTrue(now.rebuilt, "but it is no real export: it yields to one")
        assertEquals(listOf(key), plan(yieldRebuilt(mapOf(key to now), mapOf(key to "real")).mapValues { it.value.digest }, mapOf(key to "real"), mapOf(key to now.digest)).take)
        assertTrue(!scalableExportMissing(store))
        store.put(PortfolioState.KEY_CHANGES, "[]")
        assertTrue(scalableExportMissing(store), "a rebuilt file from elsewhere doesn't stand for this phone's own history")
    }

    @Test
    fun aTradesFileThatCantBeRebuiltIsNamed() {
        val store = MapStore()
        assertEquals(emptyList(), tradesFilesMissing(store))
        store.put(PortfolioState.KEY_TRADES + "traderepublic", rebuilt.getValue("trades").raw("changes"))
        assertEquals(emptyList(), tradesFilesMissing(store), "rebuilt")
        store.put(PortfolioState.KEY_TRADES + "traderepublic", """[["2024-01-10"," ACME "," ACME ",2.0]]""")
        assertEquals(listOf("Trade Republic"), tradesFilesMissing(store), "a file can't say the spaces")
        saveDocument(store, "traderepublic", "trades", "the file")
        assertEquals(emptyList(), tradesFilesMissing(store))
    }

    @Test
    fun theRebuiltExportIsTheDesktopsAndReadsBackTheSame() {
        for (name in listOf("export", "patterns", "rebuild", "transfer")) {
            val g = rebuilt.getValue(name)
            val events = readLedger(g.raw("ledger"))
            val dists = readDistributions(g.raw("distributions"))
            val sales = readRealisations(g.raw("realised"))
            val changes = readShareChanges(g.raw("changes"))
            assertTrue(events.isNotEmpty() && changes.isNotEmpty(), name)
            val text = rebuiltExport(events, dists, sales, changes)!!
            assertEquals(g.text("text"), text, "$name: the desktop's bytes")
            assertTrue(readsBack(text, events, dists, sales, changes), "$name: the phone's parser reads back what it was rebuilt from")
            val rows = parseScalable(g.text("csv"))
            assertEquals(shares(g.text("csv")), shares(text), "$name: the same holdings")
            assertTrue(isRebuilt(text) && !isRebuilt(g.text("csv")), name)
            assertEquals(text, rebuiltExport(ledgerEvents(rows), distributions(rows), ScalableImport(rows).realisations, shareChanges(rows)), "$name: from this phone's own import of the export")
        }
        val trades = rebuilt.getValue("trades")
        val changes = readShareChanges(trades.raw("changes"))
        assertEquals(trades.text("text"), rebuiltTrades(changes))
        assertEquals(changes, parseTrades(rebuiltTrades(changes)))
    }

    @Test
    fun aPhoneWithOnlyTheParsedDataSendsTheRebuiltFiles() {
        val g = rebuilt.getValue("rebuild")
        val store = keptOnly(g)
        store.put(PortfolioState.KEY_TRADES + "traderepublic", rebuilt.getValue("trades").raw("changes"))
        val side = PhoneSide(Journal(store), store, { T0 }) { _, _, _ -> null }
        val sent = side.records().getValue(docKey("scalable", "transactions"))
        assertEquals(g.text("text"), unpack(sent.data!!.getValue("packed")))
        assertEquals(g.text("digest"), sent.digest, "the desktop's digest: a second sync has nothing to do")
        assertTrue(sent.rebuilt)
        assertEquals(sent.digest, side.records().getValue(sent.key).digest, "deterministic")
        assertTrue(!scalableExportMissing(store), "nothing to ask for")
        assertEquals(rebuilt.getValue("trades").text("digest"), side.records().getValue(docKey("traderepublic", "trades")).digest)
        saveDocument(store, "scalable", "transactions", "the real export")
        val real = side.records().getValue(sent.key)
        assertEquals(docDigest("the real export"), real.digest, "an export imported later replaces the rebuilt one")
        assertTrue(!real.rebuilt)
    }

    @Test
    fun parsedDataThatDoesntReadBackIsNotSent() {
        val store = keptOnly(rebuilt.getValue("export"))
        store.put(PortfolioState.KEY_REALISED, "[]") // the sales' realised gains lost: a rebuild would make them up
        assertTrue(docKey("scalable", "transactions") !in PhoneSide(Journal(store), store, { T0 }) { _, _, _ -> null }.records())
        assertTrue(scalableExportMissing(store), "the export is asked for instead")
    }

    @Test
    fun aRebuiltFileYieldsToAnotherFileOfTheComputers() {
        val key = docKey("scalable", "transactions")
        val mine = mapOf(key to Record(key, mapOf("packed" to pack("rebuilt")), rebuilt = true))
        val own = mapOf(key to "theirs")
        val synced = mapOf(key to mine.getValue(key).digest)
        fun plan(theirs: Map<String, String>, base: Map<String, String>) = plan(yieldRebuilt(mine, theirs).mapValues { it.value.digest }, theirs, base)
        assertEquals(Plan(take = listOf(key)), plan(own, emptyMap()), "never synced: no conflict")
        assertEquals(Plan(take = listOf(key)), plan(own, own), "never written over the file both last agreed on")
        assertEquals(Plan(take = listOf(key)), plan(own, synced), "an export set on the computer later")
        assertEquals(Plan(give = listOf(key)), plan(emptyMap(), emptyMap()), "the computer has none: sent")
        assertTrue(plan(synced, synced).isEmpty, "a second sync does nothing")
        assertTrue(plan(synced, emptyMap()).isEmpty, "nor does one after pairing again")
        val kept = mapOf(key to Record(key, mapOf("packed" to pack("an export"))))
        assertEquals(kept.keys, yieldRebuilt(kept, own).keys, "a kept export never yields")
    }
}
