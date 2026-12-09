// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.account.Journal
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class Mem : KeyValueStore, SecretStore {
    val map = HashMap<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String) { map[key] = value }
    override fun keys() = map.keys.toSet()
    override fun remove(key: String) { map.remove(key) }
}

private const val FP = "cd34000000000000000000000000000000000000000000000000000000000000"
private const val NOW = 1_772_442_900_000L

/** A desktop answering by path (each answer once, the last repeating), as [FakeDesktop] in SyncClientTest. */
private fun desktop(vararg answers: Pair<String, String>): (String?, (String) -> Unit) -> HttpClient {
    val queue = answers.groupBy({ it.first }, { it.second }).mapValues { it.value.toMutableList() }
    return { _, seen ->
        seen(FP)
        HttpClient(MockEngine { request ->
            val list = queue[request.url.encodedPath]
            val answer = when {
                list == null -> """{"error":"no such path"}"""
                list.size > 1 -> list.removeAt(0)
                else -> list.first()
            }
            val status = if (answer.startsWith("""{"error"""")) HttpStatusCode.Conflict else HttpStatusCode.OK
            respond(answer, status, headersOf(HttpHeaders.ContentType, "application/json"))
        })
    }
}

/**
 * Runs the state's coroutine until it settles: the mock engine answers on real threads, which the test's virtual time
 * doesn't wait for, so this polls in real time (up to 5 s) until [settled].
 */
private suspend fun TestScope.settle(settled: () -> Boolean) {
    repeat(500) {
        advanceUntilIdle()
        if (settled()) return
        withContext(Dispatchers.Default) { delay(10) }
    }
    advanceUntilIdle()
}

private fun SyncDevicesState.busy() = step is SyncStep.Waiting || step is SyncStep.Applying || (step as? SyncStep.Picking)?.searching == true ||
    (step is SyncStep.Pairing)

class SyncDevicesStateTest {
    private val store = Mem()
    private val secrets = Mem()
    private val pairings = SyncPairings(store, secrets)
    private val journal = Journal(store)
    private val found = FoundDesktop("desk", "192.168.1.5", 47812, FP)

    private fun TestScope.state(client: (String?, (String) -> Unit) -> HttpClient, discovered: List<FoundDesktop> = listOf(found)) =
        SyncDevicesState(pairings, { PhoneSide(journal, store, { NOW }) { _, _, _ -> null } }, "Pixel", this, { NOW }, client, { discovered }, poll = {})

    @Test
    fun theSearchListsWhatAnsweredOrSaysWhy() = runTest {
        val s = state(desktop())
        s.search()
        settle { !s.busy() }
        assertEquals(SyncStep.Picking(false, listOf(found)), s.step)
        val none = state(desktop(), discovered = emptyList())
        none.search()
        settle { !none.busy() }
        assertEquals(SyncDevicesState.NOT_FOUND, (none.step as SyncStep.Picking).error)
    }

    @Test
    fun pairingByCodeShowsTheCodeAndKeepsTheComputer() = runTest {
        val s = state(desktop(
            "/pair/start" to """{"nonce":"d1","name":"desk"}""", "/pair/reveal" to "{}",
            "/pair/status" to """{"state":"waiting"}""", "/pair/status" to """{"state":"accepted","token":"tok"}""",
        ))
        s.pair(found)
        settle { !s.busy() }
        assertIs<SyncStep.Done>(s.step)
        assertEquals(listOf(PairedDesktop(FP, "desk", "192.168.1.5", 47812, FP)), s.paired)
        assertEquals("tok", pairings.token(FP))
    }

    @Test
    fun aDeclinedPairingKeepsNothing() = runTest {
        val s = state(desktop("/pair/start" to """{"nonce":"d1","name":"desk"}""", "/pair/reveal" to "{}", "/pair/status" to """{"state":"declined"}"""))
        s.pair(found)
        settle { !s.busy() }
        val done = assertIs<SyncStep.Done>(s.step)
        assertTrue(done.failed && "didn't accept" in done.message)
        assertEquals(emptyList(), s.paired)
    }

    @Test
    fun aScannedCodePairsWithoutComparing() = runTest {
        val s = state(desktop("/pair/start" to """{"nonce":"d1","name":"desk"}""", "/pair/status" to """{"state":"accepted","token":"tok"}"""))
        s.scanned("tradebot-sync://10.0.0.9:47812?fp=$FP&s=one")
        settle { !s.busy() }
        assertEquals("10.0.0.9", s.paired.single().address)
        s.scanned("https://example.com")
        settle { !s.busy() }
        assertTrue((s.step as SyncStep.Done).failed)
    }

    @Test
    fun aSyncReviewsThenWritesAndRemembersWhen() = runTest {
        pairings.add(PairedDesktop(FP, "desk", "192.168.1.4", 1, FP), "tok")
        journal.record("ETH/USDT", "buy", 1.0, 3000.0, NOW)
        val s = state(desktop(
            "/sync/start" to """{"session":"s1"}""",
            "/sync/status" to """{"state":"accepted","digests":{}}""",
            "/sync/apply" to """{"ok":true,"errors":[]}""",
        ))
        s.sync(s.paired.single())
        settle { !s.busy() }
        val review = assertIs<SyncStep.Review>(s.step)
        assertEquals("192.168.1.5", review.desktop.address, "found again at its new address")
        assertEquals(1, review.preview.give.size)
        s.apply()
        settle { !s.busy() }
        val done = assertIs<SyncStep.Done>(s.step)
        assertTrue("the computer 1 change" in done.message, done.message)
        assertEquals(NOW, s.paired.single().synced)
        assertEquals(1, s.revision)
        assertEquals(1, pairings.base(FP).size)
    }

    @Test
    fun nothingToSyncFinishesWithoutAReview() = runTest {
        pairings.add(PairedDesktop(FP, "desk", "192.168.1.5", 47812, FP), "tok")
        val s = state(desktop("/sync/start" to """{"session":"s1"}""", "/sync/status" to """{"state":"accepted","digests":{}}""", "/sync/apply" to """{"ok":true,"errors":[]}"""))
        s.sync(s.paired.single())
        settle { !s.busy() }
        assertEquals("Already in sync with desk.", (s.step as SyncStep.Done).message)
    }

    @Test
    fun anUnreachableComputerIsExplained() = runTest {
        pairings.add(PairedDesktop(FP, "desk", "192.168.1.5", 47812, FP), "tok")
        val s = state(desktop(), discovered = emptyList())
        s.sync(s.paired.single())
        settle { !s.busy() }
        val done = assertIs<SyncStep.Done>(s.step)
        assertTrue(done.failed && "can't be reached" in done.message, done.message)
    }

    @Test
    fun removingForgetsTheComputer() = runTest {
        pairings.add(PairedDesktop(FP, "desk", "192.168.1.5", 47812, FP), "tok")
        val s = state(desktop("/unpair" to """{"ok":true}"""))
        s.remove(s.paired.single())
        settle { !s.busy() }
        assertEquals(emptyList(), s.paired)
        assertEquals(null, pairings.token(FP))
    }
}
