package com.noop.ui.goose

import com.noop.ble.offload.HistoryServedLatchState
import com.noop.ble.offload.HistoryServedVerdict
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadEnd
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.OffloadSummary
import com.noop.core.DayKey
import java.util.Locale

/** Pure Strap Hub HISTORY instrument panel readout (W3.3, zero Android framework deps). */
data class StrapHistoryReadout(
    val trailing: String,
    val mode: StrapIdentityCell,
    val decoded: StrapIdentityCell,
    val backlog: StrapIdentityCell,
    val served: StrapIdentityCell,
    val trim: StrapIdentityCell,
    val end: StrapIdentityCell,
    /** Exact [OffloadSummary] string in peek mode only; null for ACK mode or no attempt. */
    val peekFooter: String?,
)

/** Pure key/value/delta projection for the `LAST PEEK` / `LAST SYNC` row in Strap Hub. */
data class StrapLastActivityRow(
    val key: String,
    val value: String,
    val delta: String,
)

object GooseStrapHistory {

    fun readout(
        attempt: OffloadAttempt?,
        latch: HistoryServedLatchState?,
    ): StrapHistoryReadout {
        val servedCell = when (latch?.verdict) {
            HistoryServedVerdict.YES -> StrapIdentityCell("YES", latch.firmware)
            HistoryServedVerdict.NO -> {
                val dateSuffix = latch.sinceMs?.takeIf { it > 0L }?.let { " · ${formatUtcDate(it)}" }.orEmpty()
                StrapIdentityCell("NO", "${latch.firmware}$dateSuffix")
            }
            HistoryServedVerdict.UNKNOWN, null -> StrapIdentityCell("—", latch?.firmware ?: "Unsettled")
        }
        if (attempt == null) {
            return StrapHistoryReadout(
                trailing = "NO ATTEMPT",
                mode = StrapIdentityCell("—", "No offload"),
                decoded = StrapIdentityCell("—", "0 ch"),
                backlog = StrapIdentityCell("—", "Unavailable"),
                served = servedCell,
                trim = StrapIdentityCell("—", "No sample"),
                end = StrapIdentityCell("—", "Idle"),
                peekFooter = null,
            )
        }

        val modeCell = when (attempt.mode) {
            OffloadMode.PEEK -> StrapIdentityCell("PEEK", "ACK off")
            OffloadMode.ACK -> StrapIdentityCell("ACK", "ACK 23")
        }
        val decodedCell = StrapIdentityCell(
            value = String.format(Locale.US, "%,d", attempt.recordsDecoded),
            sub = "${attempt.chunks} ch",
        )
        val pages = attempt.backlogPagesAfter ?: attempt.backlogPagesBefore
        val estMin = if (attempt.backlogPagesAfter != null) attempt.estMinAfter else attempt.estMinBefore
        val backlogCell = if (pages != null) {
            StrapIdentityCell(
                value = "$pages PG",
                sub = estMin?.let { "~$it min" } ?: "Estimate n/a",
            )
        } else {
            StrapIdentityCell("—", "Unavailable")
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
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): StrapLastActivityRow {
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
            StrapLastActivityRow(
                key = "LAST PEEK",
                value = formatRelativePeek(effectivePeek, nowSec),
                delta = "$chunks chunks",
            )
        } else {
            StrapLastActivityRow(
                key = "LAST SYNC",
                value = GooseLogic.formatRelativeSync(lastSyncAt, nowSec),
                delta = "$syncChunks chunks",
            )
        }
    }

    fun formatRelativePeek(lastPeekSec: Long?, nowSec: Long = System.currentTimeMillis() / 1000L): String {
        if (lastPeekSec == null || lastPeekSec <= 0L) return "No peek yet"
        val delta = (nowSec - lastPeekSec).coerceAtLeast(0L)
        return when {
            delta < 60L -> "Peeked just now"
            delta < 3600L -> "Peeked ${delta / 60L}m ago"
            delta < 86400L -> "Peeked ${delta / 3600L}h ago"
            else -> "Peeked ${delta / 86400L}d ago"
        }
    }

    private fun formatTrimCell(attempt: OffloadAttempt): StrapIdentityCell {
        val extDelta = attempt.externalTrimDeltaPages
        if (extDelta != null && extDelta > 0L) {
            return StrapIdentityCell("MOVED +$extDelta PG", "0 Goose ACKs")
        }
        if (attempt.acksSent == 0) {
            val trimBefore = attempt.rangeBefore?.takeIf { it.isValidStructuredRing() }?.trimPage
            val trimAfter = attempt.rangeAfter?.takeIf { it.isValidStructuredRing() }?.trimPage
            return StrapIdentityCell(if (trimBefore != null && trimBefore == trimAfter) "HELD" else "—", "0 ACKs")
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
                return StrapIdentityCell("+$moved PG", "${attempt.acksSent} ACKs")
            }
        }
        return StrapIdentityCell("—", "${attempt.acksSent} ACKs")
    }

    private fun formatEndCell(attempt: OffloadAttempt): StrapIdentityCell = when (attempt.end) {
        OffloadEnd.HISTORY_COMPLETE -> StrapIdentityCell("COMPLETE", attempt.trigger)
        OffloadEnd.STRAP_ENDED -> StrapIdentityCell("STRAP ENDED", "${attempt.endRepeats}x END")
        OffloadEnd.APP_TIMEOUT -> StrapIdentityCell("APP TIMEOUT", "60s idle")
        OffloadEnd.ABORTED -> StrapIdentityCell("ABORTED", "Stopped")
        OffloadEnd.STORE_FAILURE -> StrapIdentityCell("STORE FAIL", "Held ACK")
        OffloadEnd.LINK_LOST -> StrapIdentityCell("LINK LOST", "Dropped")
        OffloadEnd.PEEK_REPEAT_LIMIT -> StrapIdentityCell("PEEK ENDED", "Repeated END")
        OffloadEnd.HEAD_DEFERRED -> StrapIdentityCell("DEFERRED", "Head already sampled")
        OffloadEnd.NO_START -> StrapIdentityCell("NO START", "0 frames")
        OffloadEnd.ORPHANED -> StrapIdentityCell("ORPHANED", "Restarted")
        null -> StrapIdentityCell("IN FLIGHT", attempt.trigger)
    }

    private fun formatUtcDate(epochMs: Long): String = DayKey.formatUtc(epochMs)
}
