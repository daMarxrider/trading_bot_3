// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.account.Fill
import io.github.damarxrider.tradebot.account.Journal
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class Store : KeyValueStore, SecretStore {
    val map = HashMap<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String) { map[key] = value }
    override fun keys() = map.keys.toSet()
    override fun remove(key: String) { map.remove(key) }
}

private const val FP = "ab12000000000000000000000000000000000000000000000000000000000000"
private const val T0 = 1_772_442_900_000L

/** A desktop that answers each path from [answers] in turn (the last answer repeats); records the requests. */
private class FakeDesktop(vararg answers: Pair<String, String>) {
    val requests = mutableListOf<Pair<String, String>>()
    private val queue = answers.groupBy({ it.first }, { it.second }).mapValues { it.value.toMutableList() }
    val client = HttpClient(MockEngine { request ->
        val path = request.url.encodedPath
        requests += path to body(request)
        val list = queue[path]
        val answer = when {
            list == null -> """{"error":"no such path"}"""
            list.size > 1 -> list.removeAt(0)
            else -> list.first()
        }
        val status = if (answer.startsWith("""{"error"""")) HttpStatusCode.Conflict else HttpStatusCode.OK
        respond(answer, status, headersOf(HttpHeaders.ContentType, "application/json"))
    })

    fun bodyOf(path: String) = Json.parseToJsonElement(requests.last { it.first == path }.second).jsonObject

    private fun body(r: HttpRequestData) = (r.body as? TextContent)?.text.orEmpty()
}

class SyncClientTest {
    @Test
    fun aQrCodeIsReadOrRefused() {
        val q = QrPairing.parse("tradebot-sync://192.168.1.5:4433?fp=${FP.uppercase()}&s=abc&a=10.0.0.2")!!
        assertEquals(QrPairing(listOf("192.168.1.5", "10.0.0.2"), 4433, FP, "abc"), q)
        assertNull(QrPairing.parse("https://example.com"))
        assertNull(QrPairing.parse("tradebot-sync://1.2.3.4:99999?fp=$FP&s=a"), "no such port")
        assertNull(QrPairing.parse("tradebot-sync://1.2.3.4:443?fp=short&s=a"), "not a fingerprint")
        assertNull(QrPairing.parse("tradebot-sync://1.2.3.4:443?fp=$FP"), "no secret")
    }

    @Test
    fun pairingByCodeCommitsFirstThenShowsTheDesktopsCode() = runTest {
        val desk = FakeDesktop(
            "/pair/start" to """{"nonce":"d1","name":"desk"}""",
            "/pair/reveal" to """{"ok":true}""",
            "/pair/status" to """{"state":"waiting"}""",
            "/pair/status" to """{"state":"accepted","token":"tok"}""",
        )
        val c = SyncClient(desk.client, "192.168.1.5", 4433, { FP }, poll = {})
        val (code, await) = c.pairByCode("phone-1", "Pixel")
        val commit = desk.bodyOf("/pair/start")["commit"]!!.jsonPrimitive.content
        val revealed = desk.bodyOf("/pair/reveal")["nonce"]!!.jsonPrimitive.content
        assertEquals(commitment(revealed), commit, "the nonce revealed is the one committed to")
        assertEquals(pairingCode(FP, revealed, "d1"), code)
        assertEquals("tok", await())
    }

    @Test
    fun aDeclinedPairingIsNull() = runTest {
        val desk = FakeDesktop("/pair/start" to """{"nonce":"d1","name":"desk"}""", "/pair/reveal" to "{}", "/pair/status" to """{"state":"declined"}""")
        assertNull(SyncClient(desk.client, "h", 1, { FP }, poll = {}).pairByCode("p", "n").second())
    }

    @Test
    fun theDesktopsErrorIsShown() = runTest {
        val desk = FakeDesktop("/pair/start" to """{"error":"the QR code is no longer valid"}""")
        val e = assertFailsWith<SyncException> { SyncClient(desk.client, "h", 1, { FP }, poll = {}).pairByQr("p", "n", "s") }
        assertEquals("the QR code is no longer valid", e.message)
    }

    @Test
    fun aSyncEndToEnd() = runTest {
        val store = Store()
        val journal = Journal(store)
        journal.record("ETH/USDT", "buy", 1.0, 3000.0, T0)
        journal.record("BOTH", "buy", 1.0, 10.0, T0, orderId = "C", broker = "b", note = "phone")
        val side = PhoneSide(journal, store, { T0 }) { _, _, _ -> null }
        val mine = side.records()
        val both = mine.values.first { it.data!!["symbol"] == "BOTH" }
        val sap = fillData(Fill(0, T0, "live", "scalable", "", "SAP.DE", "buy", 2.0, 180.5, 0.0, orderId = "X1"))
        val sapKey = fillKey(sap)
        val desktopBoth = Record(both.key, both.data!! + ("note" to "desktop"))
        val theirs = mapOf(sapKey to digest(sap), both.key to desktopBoth.digest)
        val records = JsonArray(listOf(SyncClient.recordJson(Record(sapKey, sap)), SyncClient.recordJson(desktopBoth)))
        val desk = FakeDesktop(
            "/sync/start" to """{"session":"s1"}""",
            "/sync/status" to """{"state":"waiting"}""",
            "/sync/status" to buildJsonObject { put("state", "accepted"); put("digests", JsonObject(theirs.mapValues { JsonPrimitive(it.value) })) }.toString(),
            "/sync/records" to buildJsonObject { put("records", records) }.toString(),
            "/sync/apply" to """{"ok":true,"errors":[]}""",
        )
        val c = SyncClient(desk.client, "h", 1, { FP }, poll = {})
        val base = mapOf(both.key to "older")
        val (session, preview) = c.start("tok", "desk", mine, base)!!
        assertEquals(listOf(sapKey), preview.take.map { it.key })
        assertEquals(listOf("ETH/USDT"), preview.give.map { it.data!!["symbol"] })
        assertEquals(setOf(both.key), preview.conflicts.keys, "changed differently on both")
        val (newBase, errors) = c.finish("tok", session, preview, keepDesktop = setOf(both.key), side = side, oldBase = base)
        assertEquals(emptyList(), errors)
        assertEquals(setOf("ETH/USDT", "SAP.DE", "BOTH"), journal.fills.map { it.symbol }.toSet())
        assertEquals("desktop", journal.fills.first { it.symbol == "BOTH" }.note, "the desktop's version was chosen")
        val sent = desk.bodyOf("/sync/apply")
        assertEquals(listOf("ETH/USDT"), sent["records"]!!.jsonArray.map { it.jsonObject["data"]!!.jsonObject["symbol"]!!.jsonPrimitive.content })
        assertEquals(newBase, sent["base"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        assertEquals(side.records().mapValues { it.value.digest }, newBase, "both sides now agree")
        assertTrue(desk.requests.first().second.contains("\"digests\""))
    }

    @Test
    fun aRebuiltExportIsSentOnceAndTheComputersOwnReplacesIt() = runTest {
        val store = Store()
        store.put("portfolio.ledger.scalable", """[[0,"deposit",100.0,true,"","",0.0,null,0.0]]""")
        val imported = mutableListOf<String>()
        val side = PhoneSide(Journal(store), store, { T0 }) { _, _, text -> imported += text; null }
        val key = docKey("scalable", "transactions")

        /** One sync with a computer that has [theirs]; what it was sent, and the new base. */
        suspend fun sync(theirs: Record?, base: Map<String, String>): Pair<JsonArray, Map<String, String>> {
            val desk = FakeDesktop(
                "/sync/start" to """{"session":"s1"}""",
                "/sync/status" to buildJsonObject { put("state", "accepted"); put("digests", buildJsonObject { theirs?.let { put(it.key, it.digest) } }) }.toString(),
                "/sync/records" to buildJsonObject { put("records", JsonArray(listOfNotNull(theirs?.let { SyncClient.recordJson(it) }))) }.toString(),
                "/sync/apply" to """{"ok":true,"errors":[]}""",
            )
            val c = SyncClient(desk.client, "h", 1, { FP }, poll = {})
            val (session, preview) = c.start("tok", "desk", side.records(), base)!!
            assertTrue(preview.conflicts.isEmpty())
            val rebuilt = desk.bodyOf("/sync/start")["rebuilt"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(side.records().values.filter { it.rebuilt }.map { it.key }, rebuilt, "the computer is told, for its count")
            val (newBase, errors) = c.finish("tok", session, preview, emptySet(), side, base)
            assertEquals(emptyList(), errors)
            return desk.bodyOf("/sync/apply")["records"]!!.jsonArray to newBase
        }

        val (sent, base) = sync(null, emptyMap())
        val received = SyncClient.recordOf(sent.single())
        assertEquals(key, received.key)
        val (again, sameBase) = sync(received, base)
        assertTrue(again.isEmpty() && imported.isEmpty(), "a second sync does nothing")
        assertEquals(base, sameBase)
        val own = Record(key, mapOf("packed" to pack("the real export")))
        val (none, ownBase) = sync(own, base)
        assertTrue(none.isEmpty(), "the computer's own export isn't written over")
        assertEquals(listOf("the real export"), imported)
        assertEquals(mapOf(key to own.digest), ownBase)
        assertTrue(!side.records().getValue(key).rebuilt, "kept from now on")
    }

    @Test
    fun aRealExportReplacesARebuiltOneOnTheComputer() = runTest {
        val store = Store()
        saveDocument(store, "scalable", "transactions", "the real export")
        val imported = mutableListOf<String>()
        val side = PhoneSide(Journal(store), store, { T0 }) { _, _, text -> imported += text; null }
        val key = docKey("scalable", "transactions")
        val mine = side.records().getValue(key)
        val theirs = Record(key, mapOf("packed" to pack("$SCALABLE_HEADER;rebuilt\n")))
        // never synced (a conflict otherwise), and changed on the computer only (taken otherwise)
        for (base in listOf(emptyMap(), mapOf(key to mine.digest))) {
            val desk = FakeDesktop(
                "/sync/start" to """{"session":"s1"}""",
                "/sync/status" to buildJsonObject { put("state", "accepted"); put("digests", buildJsonObject { put(key, theirs.digest) }) }.toString(),
                "/sync/records" to buildJsonObject { put("records", JsonArray(listOf(SyncClient.recordJson(theirs)))) }.toString(),
                "/sync/apply" to """{"ok":true,"errors":[]}""",
            )
            val c = SyncClient(desk.client, "h", 1, { FP }, poll = {})
            val (session, preview) = c.start("tok", "desk", side.records(), base)!!
            assertEquals(listOf(key), preview.give.map { it.key })
            assertTrue(preview.take.isEmpty() && preview.conflicts.isEmpty())
            val (newBase, _) = c.finish("tok", session, preview, emptySet(), side, base)
            assertEquals(mapOf(key to mine.digest), newBase)
        }
        assertTrue(imported.isEmpty())
        assertEquals(mine.digest, side.records().getValue(key).digest)
    }

    @Test
    fun aDocumentThePhoneCouldNotImportKeepsItsOldBase() = runTest {
        val store = Store()
        val side = PhoneSide(Journal(store), store, { T0 }) { _, _, _ -> "can't read it" }
        val doc = Record(docKey("scalable", "trades"), mapOf("packed" to pack("date;symbol;quantity\n")))
        val desk = FakeDesktop(
            "/sync/start" to """{"session":"s1"}""",
            "/sync/status" to buildJsonObject { put("state", "accepted"); put("digests", buildJsonObject { put(doc.key, doc.digest) }) }.toString(),
            "/sync/records" to buildJsonObject { put("records", JsonArray(listOf(SyncClient.recordJson(doc)))) }.toString(),
            "/sync/apply" to """{"ok":true,"errors":["Trade Republic holdings file: bad"]}""",
        )
        val c = SyncClient(desk.client, "h", 1, { FP }, poll = {})
        val (session, preview) = c.start("tok", "desk", emptyMap(), emptyMap())!!
        val (base, errors) = c.finish("tok", session, preview, emptySet(), side, emptyMap())
        assertEquals(listOf("can't read it", "Trade Republic holdings file: bad"), errors)
        assertTrue(doc.key !in base, "offered again next time")
    }

    @Test
    fun pairingsKeepTheTokenInTheKeystoreAndForgetTheBaseOnRemoval() {
        val store = Store()
        val secrets = Store()
        val p = SyncPairings(store, secrets)
        val id = p.deviceId
        assertEquals(id, SyncPairings(store, secrets).deviceId, "one id per phone")
        p.add(PairedDesktop(FP, "desk", "192.168.1.5", 4433, FP), "tok")
        p.saveBase(FP, mapOf("a" to "1"))
        assertEquals(listOf("desk"), p.all().map { it.name })
        assertEquals("tok", secrets.map["sync.token.$FP"])
        assertTrue(store.map.values.none { "tok" == it }, "the token isn't in the plain store")
        assertEquals(mapOf("a" to "1"), p.base(FP))
        p.remove(FP)
        assertEquals(emptyList(), p.all())
        assertNull(p.token(FP))
        assertEquals(emptyMap(), p.base(FP))
    }

    // A file that ends earlier never replaces a longer one unasked (#412).

    private val export = docKey("scalable", "transactions")

    private fun exportUpTo(vararg days: String) = Record(export, mapOf("packed" to pack(SCALABLE_HEADER + days.joinToString("") { "\n$it;10:00:00;Executed;R;Name;Cash;Deposit;;;;1,00;;;EUR" })))

    /** The preview of a sync between a phone with [phone] and a computer with [computer]; [base] is the digest they last agreed on. */
    private suspend fun preview(phone: Record, computer: Record, base: Record?): SyncPreview {
        val desk = FakeDesktop(
            "/sync/start" to """{"session":"s1"}""",
            "/sync/status" to buildJsonObject { put("state", "accepted"); put("digests", buildJsonObject { put(computer.key, computer.digest) }) }.toString(),
            "/sync/records" to buildJsonObject { put("records", JsonArray(listOf(SyncClient.recordJson(computer)))) }.toString(),
        )
        val c = SyncClient(desk.client, "h", 1, { FP }, poll = {})
        return c.start("tok", "desk", mapOf(phone.key to phone), base?.let { mapOf(it.key to it.digest) }.orEmpty())!!.second
    }

    private val november = exportUpTo("2026-11-30", "2026-11-02")
    private val december = exportUpTo("2026-12-20", "2026-11-30", "2026-11-02")

    @Test
    fun anOlderExportOnTheComputerIsAskedAboutInsteadOfTaken() = runTest {
        val p = preview(phone = december, computer = november, base = december)
        assertEquals(setOf(export) to emptyList(), p.conflicts.keys to p.take)
        assertEquals(emptySet(), p.newerThere, "the phone's is the choice to start from")
    }

    @Test
    fun anOlderExportOnThePhoneIsAskedAboutInsteadOfSent() = runTest {
        val p = preview(phone = november, computer = december, base = december)
        assertEquals(setOf(export) to emptyList(), p.conflicts.keys to p.give)
        assertEquals(setOf(export), p.newerThere, "the computer's is the choice to start from")
    }

    @Test
    fun anOlderExportIsAskedAboutWhenThePhonesIsRebuilt() = runTest {
        val rebuilt = Record(export, december.data, rebuilt = true)
        assertEquals(setOf(export), preview(phone = rebuilt, computer = november, base = null).conflicts.keys)
    }

    @Test
    fun aNewerExportOnTheComputerIsTakenWithoutAQuestion() = runTest {
        val p = preview(phone = november, computer = december, base = november)
        assertEquals(listOf(export) to emptySet(), p.take.map { it.key } to p.conflicts.keys)
    }

    @Test
    fun aNewerExportOnThePhoneIsSentWithoutAQuestion() = runTest {
        val p = preview(phone = december, computer = november, base = november)
        assertEquals(listOf(export) to emptySet(), p.give.map { it.key } to p.conflicts.keys)
    }

    @Test
    fun anExportOfTheSameDaysIsTakenWithoutAQuestion() = runTest {
        val p = preview(phone = november, computer = exportUpTo("2026-11-30"), base = november)
        assertEquals(listOf(export) to emptySet(), p.take.map { it.key } to p.conflicts.keys)
    }

    @Test
    fun theQuestionNamesBothDates() =
        assertEquals(listOf("up to 2026-12-20 on this phone, up to 2026-11-30 on the computer"), differences(december, november))

    @Test
    fun aTradesFileIsReadByItsDateColumn() {
        fun trades(text: String) = Record(docKey("traderepublic", "trades"), mapOf("packed" to pack(text)))
        assertEquals("2026-12-01", newestDay(trades("symbol,date,quantity\nA,2026-12-01,1\nA,2026-03-01,2")).toString())
        assertNull(newestDay(trades("symbol,quantity\nA,1")), "no dates to compare")
        assertNull(newestDay(trades("date,symbol,quantity\nsoon,A,1")))
    }
}
