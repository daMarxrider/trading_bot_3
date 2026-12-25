// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.sync.isRebuilt

/**
 * A broker file received by Sync Devices (#336), imported as if the user had picked it: holdings, the ledger and the
 * dividend history are rebuilt from it, tickers looked up as on an import. [importer] is the sync's own (not the one
 * the import screen shows). The journal syncs on its own, so a Scalable export adds no fills here. Returns an error
 * message or null. A rebuilt export ([isRebuilt]) leaves holdings that are already here as they are.
 */
suspend fun importSynced(importer: ImportState, broker: String, kind: String, text: String): String? {
    val b = ManualBroker.entries.firstOrNull { it.id == broker } ?: return "Unknown broker $broker."
    val want = when (kind) {
        "transactions" -> CsvKind.ScalableTransactions
        "holdings" -> CsvKind.Holdings
        "trades" -> CsvKind.Trades
        else -> return "Unknown file $kind."
    }
    importer.open(text, b)
    try {
        importer.error?.let { return "${b.title} $kind file: $it" }
        if (importer.kind != want) return "${b.title} $kind file: not a ${want.label.lowercase()}."
        importer.addToJournal = false
        importer.keepHoldings = isRebuilt(text)
        if (want == CsvKind.ScalableTransactions) importer.resolve()
        importer.import()
        return importer.error?.let { "${b.title} $kind file: $it" }
    } finally {
        importer.close()
    }
}
