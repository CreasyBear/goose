package com.noop.ui.device

import com.noop.domain.GooseSessionClocks

import com.noop.domain.GooseLogic
import com.noop.domain.StrapIdentityValue

import android.content.Context
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.ble.offload.HistoryServedLatchState
import com.noop.ble.offload.HistoryServedVerdict
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadEnd
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.OffloadSummary
import com.noop.ble.offload.SqliteHistoryOffloadLedger
import com.noop.core.DayKey
import com.noop.data.StoreFile
import com.noop.data.mg.MgWaveIndexStore
import com.noop.data.raw.SqliteRawOutbox
import java.util.Locale

/** Pure Strap Hub HISTORY instrument panel readout (W3.3). */
data class StrapHistoryReadout(
    val trailing: String,
    val mode: StrapIdentityValue,
    val decoded: StrapIdentityValue,
    val backlog: StrapIdentityValue,
    val served: StrapIdentityValue,
    val trim: StrapIdentityValue,
    val end: StrapIdentityValue,
    /** Exact [OffloadSummary] string in peek mode only; null for ACK mode or no attempt. */
    val peekFooter: String?,
)

/** Pure key/value/delta projection for the `LAST PEEK` / `LAST SYNC` row in Strap Hub. */
data class StrapLastActivity(
    val key: String,
    val value: String,
    val delta: String,
)

/** A record of Goose's about the strap that was found damaged at [atMs] and put aside. A new one began then. */
internal data class DamagedRecord(val name: String, val of: String, val atMs: Long) {
    fun line(at: String) = "Goose's record of $of was found damaged on $at. The damaged file is still on this phone, and a new one began then."
}

/** Reads the folder of the stores, so not on the main thread. */
internal fun damagedStrapRecords(context: Context): List<DamagedRecord> = listOf(
    SqliteHistoryOffloadLedger.DEFAULT_DB_NAME to "earlier syncs",
    SqliteLinkLedger.DEFAULT_DB_NAME to "earlier connections",
    SqliteRawOutbox.DEFAULT_DB_NAME to "the raw data of earlier syncs",
    MgWaveIndexStore.DATABASE to "the strap's own settings",
).mapNotNull { (name, of) -> StoreFile.putAsideAtMs(context, name)?.let { DamagedRecord(name, of, it) } }

object GooseStrapHistory {

    fun readout(
        attempt: OffloadAttempt?,
        latch: HistoryServedLatchState?,
        /** The record of the syncs could not be read: that is not "no sync", and none is called zero. */
        unreadable: Boolean = false,
        /** The record of earlier syncs was damaged and put aside, so an empty one says nothing of them. */
        damaged: Boolean = false,
    ): StrapHistoryReadout {
        if (unreadable) {
            val unknown = StrapIdentityValue("—", "Cannot be read now")
            return StrapHistoryReadout(trailing = "CANNOT BE READ NOW", mode = unknown, decoded = unknown, backlog = unknown,
                served = unknown, trim = unknown, end = unknown, peekFooter = null)
        }
        val servedCell = when (latch?.verdict) {
            HistoryServedVerdict.YES -> StrapIdentityValue("YES", latch.firmware)
            HistoryServedVerdict.NO -> {
                val dateSuffix = latch.sinceMs?.takeIf { it > 0L }?.let { " · ${formatUtcDate(it)}" }.orEmpty()
                StrapIdentityValue("NO", "${latch.firmware}$dateSuffix")
            }
            HistoryServedVerdict.UNKNOWN, null -> StrapIdentityValue("—", latch?.firmware ?: "Unsettled")
        }
        if (attempt == null && damaged) {
            val unknown = StrapIdentityValue("—", "Not known")
            return StrapHistoryReadout(trailing = "EARLIER RECORD DAMAGED", mode = unknown, decoded = unknown, backlog = unknown,
                served = if (latch == null) unknown else servedCell, trim = unknown, end = unknown, peekFooter = null)
        }
        if (attempt == null) {
            return StrapHistoryReadout(
                trailing = "NO ATTEMPT",
                mode = StrapIdentityValue("—", "No offload"),
                decoded = StrapIdentityValue("—", "0 ch"),
                backlog = StrapIdentityValue("—", "Unavailable"),
                served = servedCell,
                trim = StrapIdentityValue("—", "No sample"),
                end = StrapIdentityValue("—", "Idle"),
                peekFooter = null,
            )
        }

        val modeCell = when (attempt.mode) {
            OffloadMode.PEEK -> StrapIdentityValue("PEEK", "ACK off")
            OffloadMode.ACK -> StrapIdentityValue("ACK", "ACK 23")
        }
        val decodedCell = StrapIdentityValue(
            value = String.format(Locale.US, "%,d", attempt.recordsDecoded),
            sub = "${attempt.chunks} ch",
        )
        val pages = attempt.backlogPagesAfter ?: attempt.backlogPagesBefore
        val estMin = if (attempt.backlogPagesAfter != null) attempt.estMinAfter else attempt.estMinBefore
        val backlogCell = if (pages != null) {
            StrapIdentityValue(
                value = "$pages PG",
                sub = estMin?.let { "~$it min" } ?: "Estimate n/a",
            )
        } else {
            StrapIdentityValue("—", "Unavailable")
        }
        val trimCell = formatTrimCell(attempt)
        val endCell = formatEndCell(attempt)
        val peekFooter = if (attempt.mode == OffloadMode.PEEK) {
            OffloadSummary.formatPeek(
                recordsDecoded = attempt.recordsDecoded,
                backlogPagesBefore = attempt.backlogPagesBefore,
                estMinBefore = attempt.estMinBefore,
                backlogPagesAfter = attempt.backlogPagesAfter,
                estMinAfter = attempt.estMinAfter,
            )
        } else {
            null
        }
        val trailing = when (attempt.mode) {
            OffloadMode.PEEK -> "PEEK"
            OffloadMode.ACK -> "ACK 23"
        }
        return StrapHistoryReadout(
            trailing = trailing,
            mode = modeCell,
            decoded = decodedCell,
            backlog = backlogCell,
            served = servedCell,
            trim = trimCell,
            end = endCell,
            peekFooter = peekFooter,
        )
    }

    fun lastSyncOrPeekRow(
        lastAttempt: OffloadAttempt?,
        lastSyncAt: Long?,
        lastPeekAt: Long?,
        ackEnabled: Boolean,
        syncChunks: Int,
        decodedChunks: Int,
        nowSec: Long = GooseSessionClocks.current().nowSec(),
    ): StrapLastActivity {
        val showPeek = when {
            lastAttempt?.mode == OffloadMode.PEEK -> true
            lastAttempt?.mode == OffloadMode.ACK && lastSyncAt != null -> false
            !ackEnabled -> true
            lastSyncAt == null && lastPeekAt != null -> true
            else -> false
        }
        return if (showPeek) {
            val peekAttempt = lastAttempt?.takeIf { it.mode == OffloadMode.PEEK }
            val effectivePeek = lastPeekAt ?: peekAttempt?.endedAtMs?.div(1000L)
            val chunks = peekAttempt?.chunks ?: decodedChunks
            StrapLastActivity(
                key = "LAST PEEK",
                value = formatRelativePeek(effectivePeek, nowSec),
                delta = if (broughtNothing(lastAttempt)) NOTHING_CAME else "$chunks chunks",
            )
        } else {
            StrapLastActivity(
                key = "LAST SYNC",
                value = GooseLogic.formatRelativeSync(lastSyncAt, nowSec),
                delta = if (broughtNothing(lastAttempt)) NOTHING_CAME else "$syncChunks chunks",
            )
        }
    }

    private const val NOTHING_CAME = "the last try brought nothing"

    /** The last attempt has ended and no record came. Then the time beside it is not the time anything was read. */
    private fun broughtNothing(attempt: OffloadAttempt?) = attempt?.end != null && attempt.recordsDecoded <= 0

    fun formatRelativePeek(lastPeekSec: Long?, nowSec: Long = GooseSessionClocks.current().nowSec()): String =
        if (lastPeekSec == null || lastPeekSec <= 0L) "No peek yet"
        else com.noop.ui.glossary.GooseSourceLabel.formatHistoryRecency(null, lastPeekSec, nowSec)

    private fun formatTrimCell(attempt: OffloadAttempt): StrapIdentityValue {
        val extDelta = attempt.externalTrimDeltaPages
        if (extDelta != null && extDelta > 0L) {
            return StrapIdentityValue("MOVED +$extDelta PG", "0 Goose ACKs")
        }
        if (attempt.acksSent == 0) {
            val trimBefore = attempt.rangeBefore?.takeIf { it.isValidStructuredRing() }?.trimPage
            val trimAfter = attempt.rangeAfter?.takeIf { it.isValidStructuredRing() }?.trimPage
            return StrapIdentityValue(if (trimBefore != null && trimBefore == trimAfter) "HELD" else "—", "0 ACKs")
        }
        val before = attempt.rangeBefore?.takeIf { it.isValidStructuredRing() }
        val after = attempt.rangeAfter?.takeIf { it.isValidStructuredRing() }
        if (before != null && after != null && before.capacityPages == after.capacityPages) {
            val cap = before.capacityPages!!
            val moved = if (after.trimPage!! >= before.trimPage!!) {
                after.trimPage - before.trimPage
            } else {
                (cap - before.trimPage) + after.trimPage
            }
            if (moved > 0L) {
                return StrapIdentityValue("+$moved PG", "${attempt.acksSent} ACKs")
            }
        }
        return StrapIdentityValue("—", "${attempt.acksSent} ACKs")
    }

    private fun formatEndCell(attempt: OffloadAttempt): StrapIdentityValue = when (attempt.end) {
        OffloadEnd.HISTORY_COMPLETE -> StrapIdentityValue("COMPLETE", attempt.trigger)
        OffloadEnd.STRAP_ENDED -> StrapIdentityValue("STRAP ENDED", "${attempt.endRepeats}x END")
        OffloadEnd.APP_TIMEOUT -> StrapIdentityValue("APP TIMEOUT", "60s idle")
        OffloadEnd.ABORTED -> StrapIdentityValue("ABORTED", "Stopped")
        OffloadEnd.STORE_FAILURE -> StrapIdentityValue("STORE FAIL", "Held ACK")
        OffloadEnd.LINK_LOST -> StrapIdentityValue("LINK LOST", "Dropped")
        OffloadEnd.PEEK_REPEAT_LIMIT -> StrapIdentityValue("PEEK ENDED", "Repeated END")
        OffloadEnd.HEAD_DEFERRED -> StrapIdentityValue("DEFERRED", "Head already sampled")
        OffloadEnd.NO_START -> StrapIdentityValue("NO START", "0 frames")
        OffloadEnd.ORPHANED -> StrapIdentityValue("ORPHANED", "Restarted")
        null -> StrapIdentityValue("IN FLIGHT", attempt.trigger)
    }

    private fun formatUtcDate(epochMs: Long): String = DayKey.formatUtc(epochMs)
}
