package com.noop.ui.device

// What the link and sync records of the strap say, in words. No page shows them now: they are for Diagnostics. The Strap page has its own
// parts in `StrapPageParts.kt`.

import com.noop.domain.StrapTimeBaseReadout

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import com.noop.ble.ledger.ClockOffsetCalculator
import com.noop.ble.ledger.ClockOffsetReason
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.RrUnitVerdict
import kotlin.math.roundToInt

internal enum class TimeBaseTone { SETTLED, UNSETTLED, WARNING }

internal data class TimeBaseCellTones(
    val offset: TimeBaseTone,
    val rtt: TimeBaseTone,
    val rr: TimeBaseTone,
    val rrSub: String,
    val caption: String,
)

internal fun formatRrCellSubLabel(
    row: LinkLedgerRecord?,
    readoutSub: String,
    rrTone: TimeBaseTone,
): String = when (rrTone) {
    TimeBaseTone.WARNING ->
        if (readoutSub.isNotBlank()) "$readoutSub · INCONCLUSIVE" else "INCONCLUSIVE"
    TimeBaseTone.SETTLED -> {
        val unit = if (row?.rrUnitVerdict == RrUnitVerdict.TICKS_1024) "1024 TICKS" else "MS"
        if (readoutSub.isNotBlank()) "$readoutSub · $unit" else unit
    }
    TimeBaseTone.UNSETTLED -> when {
        readoutSub.isNotBlank() -> "$readoutSub · UNSETTLED"
        row?.rrWindowMs != null && row.rrWindowMs > 0L -> "${row.rrWindowMs / 1_000L} S · ACCUMULATING"
        else -> ""
    }
}

internal fun evaluateTimeBaseTones(
    row: LinkLedgerRecord?,
    readout: StrapTimeBaseReadout,
): TimeBaseCellTones {
    val offsetTone = when {
        row?.clockStatus != null && row.clockStatus != ClockOffsetReason.VALID -> TimeBaseTone.WARNING
        readout.offset.value == "INVALID" -> TimeBaseTone.WARNING
        row?.clockOffsetMs != null && readout.offset.value != "—" -> TimeBaseTone.SETTLED
        else -> TimeBaseTone.UNSETTLED
    }
    val rttTone = when {
        row?.clockStatus == ClockOffsetReason.EXCESSIVE_RTT ||
            row?.clockStatus == ClockOffsetReason.NEGATIVE_RTT -> TimeBaseTone.WARNING
        row?.clockRttMs != null && (row.clockRttMs < 0L || row.clockRttMs > ClockOffsetCalculator.DEFAULT_MAX_RTT_MS) -> TimeBaseTone.WARNING
        row?.clockRttMs != null && readout.rtt.value != "—" -> TimeBaseTone.SETTLED
        else -> TimeBaseTone.UNSETTLED
    }
    val rrTone = when {
        readout.rr.value == "—" -> TimeBaseTone.UNSETTLED
        row?.rrUnitVerdict == RrUnitVerdict.MS_1000 ||
            row?.rrUnitVerdict == RrUnitVerdict.TICKS_1024 -> TimeBaseTone.SETTLED
        row?.rrUnitVerdict == RrUnitVerdict.INCONCLUSIVE -> TimeBaseTone.WARNING
        else -> TimeBaseTone.UNSETTLED
    }
    val rrSub = formatRrCellSubLabel(row, readout.rr.sub, rrTone)
    val rrSegment = when (rrTone) {
        TimeBaseTone.SETTLED -> "300 S R-R SETTLED"
        TimeBaseTone.WARNING -> "300 S R-R INCONCLUSIVE"
        TimeBaseTone.UNSETTLED -> "R-R WINDOW ACCUMULATING"
    }
    val caption = when {
        offsetTone == TimeBaseTone.WARNING || rttTone == TimeBaseTone.WARNING -> {
            val detail = readout.offset.sub.ifBlank { "CLOCK ANOMALY" }
            if (rrTone == TimeBaseTone.WARNING) {
                "CLOCK CHECK ANOMALOUS · $detail · R-R INCONCLUSIVE"
            } else {
                "CLOCK CHECK ANOMALOUS · $detail"
            }
        }
        offsetTone == TimeBaseTone.SETTLED -> "MONOTONIC RTT LOCKED · $rrSegment"
        rrTone == TimeBaseTone.SETTLED -> "CLOCK READBACK PENDING · 300 S R-R SETTLED"
        rrTone == TimeBaseTone.WARNING -> "CLOCK READBACK PENDING · 300 S R-R INCONCLUSIVE"
        else -> "AWAITING CLOCK READBACK"
    }
    return TimeBaseCellTones(offset = offsetTone, rtt = rttTone, rr = rrTone, rrSub = rrSub, caption = caption)
}

/** What the hub says of the history transfer: a few words, and how much of the strap's store is cleared where that is known. */
internal data class StrapSyncStatus(val label: String, val fraction: Float?)

/**
 * The one answer to "how did the sync go". A look clears nothing on the strap, so it has no percentage and is never called
 * synced, and an attempt that brought no record says so. [recency] is what stands there when nothing was tried.
 */
internal fun strapSyncStatus(
    attempt: com.noop.ble.offload.OffloadAttempt?,
    failed: Boolean,
    backfilling: Boolean,
    syncChunks: Int,
    decodedChunks: Int,
    recency: String,
): StrapSyncStatus {
    val clears = attempt?.mode == com.noop.ble.offload.OffloadMode.ACK
    val cleared = if (!clears) null else
        historyBacklogRemainingFraction(attempt?.backlogPagesBefore, attempt?.backlogPagesAfter)?.let { 1f - it }
    return when {
        backfilling -> StrapSyncStatus("${if (clears) syncChunks else maxOf(syncChunks, decodedChunks)} ch", null)
        attempt?.end == com.noop.ble.offload.OffloadEnd.STORE_FAILURE -> StrapSyncStatus("Not all stored", null)
        failed -> StrapSyncStatus("Interrupted", cleared)
        attempt?.end == null -> StrapSyncStatus(recency, null)
        attempt.recordsDecoded <= 0 -> StrapSyncStatus("Nothing came", null)
        !clears -> StrapSyncStatus("Read, not cleared", null)
        cleared != null -> StrapSyncStatus("${(cleared * 100f).roundToInt()}% cleared", cleared)
        else -> StrapSyncStatus(recency, null)
    }
}

internal fun historyBacklogRemainingFraction(before: Long?, after: Long?): Float? {
    if (before == null || after == null || before <= 0L) return null
    val raw = after.toDouble() / before.toDouble()
    if (!raw.isFinite()) return null
    return raw.toFloat().coerceIn(0f, 1f)
}

/** C14: how full the strap's history ring is, from the last attempt's valid structured range read. */
internal data class StrapMemoryHeadroom(val usedPages: Long, val capacityPages: Long) {
    val usedFraction: Float get() = usedPages.toFloat() / capacityPages.toFloat()

    /** Calm warning band: the ring nears wrapping while history ACK (23) stays off and never trims it. */
    val nearWrap: Boolean get() = usedFraction >= NEAR_WRAP_FRACTION

    companion object {
        const val NEAR_WRAP_FRACTION = 0.8f
    }
}

/** Null without a valid structured range read: no headroom is claimed from a fault or a legacy reply. */
internal fun strapMemoryHeadroom(attempt: com.noop.ble.offload.OffloadAttempt?): StrapMemoryHeadroom? {
    val range = listOfNotNull(attempt?.rangeAfter, attempt?.rangeBefore).firstOrNull { it.isValidStructuredRing() } ?: return null
    return StrapMemoryHeadroom(range.backlogPages ?: return null, range.capacityPages ?: return null)
}

/**
 * How the strap's clock offset moved between its last two connects: (change, span), e.g. ("+1.2 s", "over 14 h"). Null when
 * either of the two has no valid reading. Two older ones say nothing about the previous connect.
 */
internal fun strapClockOffsetChange(links: List<LinkLedgerRecord>): Pair<String, String>? {
    val lastTwo = links.sortedBy { it.startedAtMs }.takeLast(2)
    if (lastTwo.size < 2 || lastTwo.any { it.clockOffsetMs == null || (it.clockStatus != null && it.clockStatus != ClockOffsetReason.VALID) }) return null
    val (prev, last) = lastTwo
    val hours = (last.startedAtMs - prev.startedAtMs) / 3_600_000.0
    if (hours <= 0.0) return null
    val deltaS = (last.clockOffsetMs!! - prev.clockOffsetMs!!) / 1000.0
    return String.format(java.util.Locale.ROOT, "%+.1f s", deltaS) to "over ${hours.roundToInt()} h"
}

internal const val CONNECTION_LOG_COLLAPSED_COUNT = 5

internal fun visibleConnectionLogCount(total: Int, expanded: Boolean): Int {
    val safeTotal = total.coerceAtLeast(0)
    return if (expanded) safeTotal else minOf(safeTotal, CONNECTION_LOG_COLLAPSED_COUNT)
}

/** After a ledger that could not be read, until it is asked again. */
internal const val LEDGER_RETRY_MS = 10_000L

/**
 * B8: why the last ECG raw-data write in this app session was not sent, in plain words, or null when the last attempt
 * went out (or there was none). Only ECG lines count: a command-gate refusal belongs to the ECG write only when the
 * ECG gate's own `writing` line is the newest config write before it, never to a Broadcast HR (#1061) write.
 */
internal fun ecgNotSentReason(lines: List<String>): String? {
    var refusal: String? = null
    for (line in lines.asReversed()) {
        if ("===== current app session" in line) return null
        if ("Broadcast HR" in line) { refusal = null; continue }
        val gate = line.substringAfter("ECG gate (#891): ", "")
        if (gate.isNotEmpty()) {
            return when {
                "ignored" in gate || gate.startsWith("the experiment is off") -> "Not sent: ${ecgRefusalWords(gate.substringBefore(" — "))}"
                gate.startsWith("writing") -> refusal?.let { "Not sent: ${ecgRefusalWords(it)}" }
                else -> null
            }
        }
        if (refusal == null) {
            for (marker in listOf("send(SET_DEVICE_CONFIG) refused by MgCommandGate at enqueue — ", "dropped SET_DEVICE_CONFIG at dispatch — ")) {
                line.substringAfter(marker, "").takeIf { it.isNotEmpty() }?.let { refusal = it.trim() }
            }
        }
    }
    return null
}

/** §9 A14: the gate's codes and log phrases as words a person reads; never the code itself. */
internal fun ecgRefusalWords(reason: String): String = when {
    "connect and bond" in reason || "encrypted-bond" in reason -> "connect and bond the strap first"
    "experiment is off" in reason -> "ECG raw data is off in Experimental settings"
    "WHOOP 5/MG strap" in reason || "wrong-family" in reason -> "this needs a WHOOP 5/MG strap"
    "attested" in reason || "mg-attestation" in reason -> "the strap has not identified itself as an MG"
    "already being verified" in reason -> "another strap setting is still being checked"
    "baseline-snapshot" in reason -> "the strap's current settings have not been saved yet, so nothing could be undone"
    "consent-not-armed" in reason -> "turn on Strap setting writes in Diagnostics"
    "device-swapped" in reason || "family-changed" in reason || "stale-link" in reason -> "the strap connection changed before it went out"
    else -> "the strap's safety checks refused it"
}

internal fun Context.findComponentActivity(): ComponentActivity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is ComponentActivity) return ctx
        ctx = ctx.baseContext
    }
    return null
}
