// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.headers
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random

/*
 * Sending the plans (src/tradebot/wallets/runner.py): HTTP with per-host throttling and the lock-step run of the
 * wallets and their decoys. [Runner.batch] is the privacy core: every round one request for every address of the set,
 * in a fresh random order, so the explorer sees N+1 requests of one shape in a row. A decoy that has run out of pages
 * repeats its last request; decoy answers are discarded, and a decoy that fails never fails the user's query.
 */

const val WALLET_USER_AGENT = "tradebot-wallets"
private const val MAX_RETRY_WAIT_SECONDS = 60.0

/** Time and randomness, injectable so tests need neither real sleeps nor luck. */
class Pacing(
    val sleep: suspend (Long) -> Unit = { delay(it) },
    /** Milliseconds, monotonic. */
    val clock: () -> Long,
    val rng: Random = Random.Default,
    /** Each gap is the interval times 1 .. 1 + jitter. */
    val jitter: Double = 0.3,
    val retries: Int = 2,
    /** Milliseconds a request may take; Blockscout has taken 51 s for an address with a long history (#339). */
    val timeoutMillis: Long = 90_000,
)

/** HTTP for the clients. The only place the wallets' requests leave the app (a proxy would go here, #315). */
class Transport(http: HttpClient, val pacing: Pacing) {
    /** [http] with the wallets' own timeout instead of the app's 15 s: explorers can be slow on a long history. */
    private val http = http.config {
        install(HttpTimeout) {
            requestTimeoutMillis = pacing.timeoutMillis
            socketTimeoutMillis = pacing.timeoutMillis
        }
    }
    private val nextOk = HashMap<String, Long>()

    private suspend fun waitFor(host: String, intervalSeconds: Double) {
        val wait = (nextOk[host] ?: 0L) - pacing.clock()
        if (wait > 0) pacing.sleep(wait)
        val gap = (intervalSeconds * 1000 * (1.0 + pacing.rng.nextDouble() * pacing.jitter)).toLong()
        nextOk[host] = maxOf(pacing.clock(), nextOk[host] ?: 0L) + gap
    }

    /** The parsed JSON (or the text as a string primitive); a 429 waits for `Retry-After` and tries again. */
    suspend fun send(req: Request, interval: Double = 1.0): JsonElement {
        val host = Url(req.url).host
        for (attempt in 0..pacing.retries) {
            waitFor(host, interval)
            val response = try {
                http.request {
                    method = HttpMethod.parse(req.method)
                    url(req.url)
                    req.params.forEach { (k, v) -> url.parameters.append(k, v) }
                    headers {
                        set(HttpHeaders.UserAgent, WALLET_USER_AGENT)
                        req.headers.forEach { (k, v) -> set(k, v) }
                    }
                    if (req.json != null) {
                        contentType(ContentType.Application.Json)
                        setBody(req.json.toString())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw TransportException("$host: ${e.message ?: e::class.simpleName}")
            }
            val code = response.status.value
            if ((code == 429 || code == 503) && attempt < pacing.retries) {
                pacing.sleep((retryAfter(response.headers["Retry-After"]) * 1000).toLong())
                continue
            }
            if (code >= 400) throw TransportException("$host: HTTP $code")
            val text = response.bodyAsText()
            return try {
                Json.parseToJsonElement(text)
            } catch (e: Exception) {
                JsonPrimitive(text)
            }
        }
        throw TransportException("$host: still rate limited")
    }

    private fun retryAfter(header: String?): Double = (header?.toDoubleOrNull() ?: 5.0).coerceAtMost(MAX_RETRY_WAIT_SECONDS)
}

/** One address's plan: its next request and, when finished, its result. */
private class Run<T>(val address: String, val plan: Plan<T>, val isUser: Boolean) {
    var request: Request? = null
    var done = false
    var failed = false
    var waiting = false
    var result: T? = null

    fun start() = step { plan.start() }
    fun advance(answer: JsonElement) = step { plan.advance(answer) }

    /** Leave the barrier the plan stopped at. */
    fun release() {
        waiting = false
        step { plan.release() }
    }

    /** End a decoy that is still paging after the wallet's own phase ended. */
    fun stop() {
        done = true
    }

    private fun step(go: () -> Plan<T>) {
        try {
            val p = go()
            if (p.done) {
                done = true
                result = p.result
            } else {
                request = p.request
                waiting = p.request === SYNC
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // an answer of another shape: the next explorer may do better
            if (isUser) throw e as? WalletException ?: UnavailableException("unexpected answer (${e::class.simpleName}: ${e.message})")
            done = true
            failed = true
        }
    }
}

class Runner(val transport: Transport, private val rng: Random = Random.Default) {
    /**
     * Run `op(address)` for every address in lock step; the users' results. Plans mark the end of each variable-length
     * phase with a sync: everyone waits there, repeating its last request, until the wallets' own phase is over.
     */
    suspend fun <T> batch(client: ChainClient, addresses: List<String>, users: Set<String>, op: (ChainClient, String) -> Plan<T>): Map<String, T?> {
        val runs = addresses.map { Run(it, op(client, it), it in users) }
        runs.forEach { it.start() }
        val last = HashMap<String, Request>()
        while (runs.any { it.isUser && !it.done }) {
            val due = runs.filter { !it.failed }.shuffled(rng)
            for (run in due) turn(client, run, last)
            if (runs.filter { it.isUser }.all { it.waiting || it.done }) release(runs)
        }
        return runs.filter { it.isUser }.associate { it.address to it.result }
    }

    private fun <T> release(runs: List<Run<T>>) {
        for (run in runs) {
            if (run.waiting) run.release() else if (!run.done && !run.isUser) run.stop()
        }
    }

    private suspend fun <T> turn(client: ChainClient, run: Run<T>, last: HashMap<String, Request>) {
        if (run.done || run.waiting) { // padding: the same request again, the answer is not used
            last[run.address]?.let { pad(client, it) }
            return
        }
        last[run.address] = run.request!!
        val answer = try {
            transport.send(run.request!!, client.interval)
        } catch (e: TransportException) {
            if (run.isUser) throw e
            run.done = true
            run.failed = true
            return
        }
        run.advance(answer)
    }

    private suspend fun pad(client: ChainClient, req: Request) {
        try {
            transport.send(req, client.interval)
        } catch (_: TransportException) {
            // a failed padding request changes nothing for the wallet
        }
    }

    /** A plan that belongs to no wallet (decoy discovery): no companions needed. */
    suspend fun <T> one(client: ChainClient, plan: Plan<T>): T {
        var p = plan.start()
        while (!p.done) {
            val req = p.request!!
            p = p.advance(if (req === SYNC) JsonPrimitive("") else transport.send(req, client.interval))
        }
        @Suppress("UNCHECKED_CAST")
        return p.result as T
    }
}

/** The clients of one chain in the order they are tried: the first that answers wins. */
class Explorers(val clients: List<ChainClient>, private val runner: Runner) {
    private suspend fun <R> first(call: suspend (ChainClient) -> R): R {
        var problem: WalletException? = null
        for (client in clients) {
            try {
                return call(client)
            } catch (e: UnavailableException) {
                if (problem == null || e !is UnsupportedException) problem = e // "cannot do that" must not hide why another one failed
            } catch (e: TransportException) {
                problem = e
            }
        }
        throw problem ?: UnavailableException("no explorer is configured for this chain")
    }

    suspend fun <T> batch(addresses: List<String>, users: Set<String>, op: (ChainClient, String) -> Plan<T>): Map<String, T?> =
        first { runner.batch(it, addresses, users, op) }

    suspend fun <T> one(op: (ChainClient) -> Plan<T>): T = first { c -> runner.one(c, op(c)) }
}
