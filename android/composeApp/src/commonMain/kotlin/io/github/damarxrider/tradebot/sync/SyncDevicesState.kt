// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.sync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Where Settings → Sync Devices is: what its dialogs show. */
sealed interface SyncStep {
    data object Idle : SyncStep

    /** The picker: searching, then what answered ([error] when nothing did). */
    data class Picking(val searching: Boolean, val found: List<FoundDesktop> = emptyList(), val error: String? = null) : SyncStep

    data object Scanning : SyncStep

    /** Pairing by code: [code] to compare with the computer's screen, while it waits for the computer. */
    data class Pairing(val desktop: String, val code: String? = null) : SyncStep

    /** Connected; the computer's user has to accept. */
    data class Waiting(val desktop: String) : SyncStep

    /** What a sync would do; [keepDesktop] the conflicts the user settled for the computer's version. */
    data class Review(val desktop: PairedDesktop, val preview: SyncPreview, val keepDesktop: Set<String> = emptySet()) : SyncStep

    data class Applying(val desktop: String) : SyncStep

    data class Done(val message: String, val errors: List<String> = emptyList(), val failed: Boolean = false) : SyncStep
}

/**
 * Settings → Sync Devices on the phone (#336): pairing with a computer (found by the search or by its QR code) and
 * syncing with a paired one. [side] gives the phone's records; [clientFor] a client pinned to a fingerprint (null:
 * the first one seen, reported to the callback).
 */
class SyncDevicesState(
    private val pairings: SyncPairings,
    private val side: () -> PhoneSide,
    private val deviceName: String,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val clientFor: (pin: String?, seen: (String) -> Unit) -> HttpClient = ::createPinnedHttpClient,
    private val discover: suspend () -> List<FoundDesktop> = { discoverDesktops() },
    private val poll: suspend () -> Unit = { kotlinx.coroutines.delay(1_000) },
    /** The Scalable ledger is here without its export, and can't be rebuilt ([scalableExportMissing]): the screen asks for the export again. */
    private val exportMissing: () -> Boolean = { false },
    /** The brokers whose trades file is here only as parsed data that can't be rebuilt ([tradesFilesMissing]). */
    private val tradesMissing: () -> List<String> = { emptyList() },
) {
    val tradesFilesMissing: List<String> get() = tradesMissing()
    val scalableExportMissing: Boolean get() = exportMissing()

    var paired by mutableStateOf(pairings.all())
        private set
    var step by mutableStateOf<SyncStep>(SyncStep.Idle)
        private set
    /** Set after a sync wrote something: the Portfolio and the Journal reload. */
    var revision by mutableStateOf(0)
        private set

    private var job: Job? = null

    private fun run(block: suspend () -> Unit) {
        job?.cancel()
        job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: SyncException) {
                step = SyncStep.Done(e.message ?: "The sync failed.", failed = true)
            }
        }
    }

    /** Closes whatever dialog is open and stops what it was doing. */
    fun cancel() {
        job?.cancel()
        job = null
        step = SyncStep.Idle
    }

    // ---- adding a computer ----

    fun search() = run {
        step = SyncStep.Picking(searching = true)
        val found = try {
            discover()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            step = SyncStep.Picking(false, error = "The search couldn't run: ${e.message ?: "no network"}. Use the QR code instead.")
            return@run
        }
        step = SyncStep.Picking(false, found, if (found.isEmpty()) NOT_FOUND else null)
    }

    fun scan() {
        job?.cancel()
        step = SyncStep.Scanning
    }

    /** Pairs with a computer the search found: the code both screens show is compared by the user. */
    fun pair(d: FoundDesktop) = run {
        step = SyncStep.Pairing(d.name)
        var seen: String? = null
        val client = clientFor(null) { seen = it }
        val c = SyncClient(client, d.address, d.port, { seen }, poll)
        val (code, await) = c.pairByCode(pairings.deviceId, deviceName)
        step = SyncStep.Pairing(d.name, code)
        val token = await() ?: throw SyncException("${d.name} didn't accept the pairing.")
        val fp = seen ?: throw SyncException("The computer's certificate wasn't seen.")
        added(PairedDesktop(fp, d.name, d.address, d.port, fp), token)
    }

    /** A scanned QR code: pins the computer it names, tries its addresses in turn. */
    fun scanned(text: String) = run {
        val q = QrPairing.parse(text) ?: throw SyncException("That isn't a tradebot QR code. Scan the one under Sync Devices on the computer.")
        step = SyncStep.Pairing("your computer")
        var last: SyncException? = null
        for (address in q.addresses) {
            try {
                val c = SyncClient(clientFor(q.fingerprint) {}, address, q.port, { q.fingerprint }, poll)
                val token = c.pairByQr(pairings.deviceId, deviceName, q.secret)
                added(PairedDesktop(q.fingerprint, "", address, q.port, q.fingerprint), token)
                return@run
            } catch (e: SyncException) {
                last = e
            }
        }
        throw last ?: SyncException("The QR code names no address.")
    }

    private fun added(d: PairedDesktop, token: String) {
        val named = if (d.name.isEmpty()) d.copy(name = "Computer") else d
        pairings.add(named, token)
        paired = pairings.all()
        step = SyncStep.Done("Paired with ${named.name}. Sync whenever you like.")
    }

    fun remove(d: PairedDesktop) = run {
        val token = pairings.token(d.id)
        pairings.remove(d.id)
        paired = pairings.all()
        step = SyncStep.Idle
        // tell the computer too, when it's reachable; it forgets the phone on its own Remove anyway
        if (token != null) runCatching { SyncClient(clientFor(d.fingerprint) {}, d.address, d.port, { d.fingerprint }, poll).unpair(token) }
    }

    // ---- syncing ----

    /** Finds the computer again (its address may have changed), asks it, and shows the preview. */
    fun sync(d: PairedDesktop) = run {
        val token = pairings.token(d.id) ?: throw SyncException("This phone has no key for ${d.name} any more; pair it again.")
        step = SyncStep.Waiting(d.name)
        val here = runCatching { discover() }.getOrDefault(emptyList()).firstOrNull { it.fingerprint == d.fingerprint }
        val desktop = if (here != null && (here.address != d.address || here.port != d.port)) d.copy(address = here.address, port = here.port).also { pairings.update(it) } else d
        val c = SyncClient(clientFor(desktop.fingerprint) {}, desktop.address, desktop.port, { desktop.fingerprint }, poll)
        val started = try {
            // settings still at their defaults take the other side's choice (#345)
            val base = withDefaults(pairings.base(desktop.id))
            c.start(token, desktop.name, side().records(base), base)
        } catch (e: SyncException) {
            throw SyncException("${desktop.name} can't be reached. Open Settings → Sync Devices on it, on the same network, and try again. (${e.message})", e)
        } ?: throw SyncException("${desktop.name} didn't accept the sync.")
        val (session, preview) = started
        sessions[desktop.id] = session to c
        step = SyncStep.Review(desktop, preview, preview.newerThere)
        if (preview.isEmpty) apply() // nothing to review: only the agreed state is recorded
    }

    private val sessions = HashMap<String, Pair<String, SyncClient>>()

    /** The user settled a conflict: the computer's version ([desktop] true) or the phone's. */
    fun choose(key: String, desktop: Boolean) {
        val s = step as? SyncStep.Review ?: return
        step = s.copy(keepDesktop = if (desktop) s.keepDesktop + key else s.keepDesktop - key)
    }

    /** Writes the reviewed sync on both sides (after the device unlock, which the screen asks for). */
    fun apply() {
        val s = step as? SyncStep.Review ?: return
        val (session, c) = sessions.remove(s.desktop.id) ?: return
        run {
            step = SyncStep.Applying(s.desktop.name)
            val token = pairings.token(s.desktop.id) ?: throw SyncException("Pair ${s.desktop.name} again.")
            val (base, errors) = c.finish(token, session, s.preview, s.keepDesktop, side(), withDefaults(pairings.base(s.desktop.id)))
            pairings.saveBase(s.desktop.id, base)
            pairings.update(s.desktop.copy(synced = now()))
            paired = pairings.all()
            revision++
            val p = s.preview
            val summary = if (p.isEmpty) "Already in sync with ${s.desktop.name}." else
                "Synced with ${s.desktop.name}: this phone got ${count(p.take.size + s.keepDesktop.size, "change")}, the computer ${count(p.give.size + p.conflicts.size - s.keepDesktop.size, "change")}."
            step = SyncStep.Done(summary, errors)
        }
    }

    companion object {
        const val NOT_FOUND = "No computer answered. Open Settings → Sync Devices on the computer, on the same Wi-Fi, and search again, or use the QR code."

        fun count(n: Int, one: String) = "$n $one" + if (n == 1) "" else "s"
    }
}
