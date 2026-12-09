package com.noop.ui.device

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.noop.ble.LiveState
import com.noop.ble.ledger.ClockOffsetCalculator
import com.noop.ble.ledger.ClockOffsetReason
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.PacketInventory
import com.noop.ble.ledger.RrUnitVerdict
import com.noop.ui.StrapTimeBaseReadout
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
        else -> "AWAITING POST-SET_CLOCK READBACK"
    }
    return TimeBaseCellTones(offset = offsetTone, rtt = rttTone, rr = rrTone, rrSub = rrSub, caption = caption)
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
 * How the strap's clock offset moved between its last two connects with a valid reading: (change, span), e.g.
 * ("+1.2 s", "over 14 h"). Null with fewer than two valid readings.
 */
internal fun strapClockOffsetChange(links: List<LinkLedgerRecord>): Pair<String, String>? {
    val valid = links.filter { it.clockOffsetMs != null && (it.clockStatus == null || it.clockStatus == ClockOffsetReason.VALID) }
        .sortedBy { it.startedAtMs }
        .takeLast(2)
    if (valid.size < 2) return null
    val (prev, last) = valid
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


// =============================================================================
// 1. UNIFIED MG STRAP HUB — LAYER B INSTRUMENT DIAGNOSTICS
// =============================================================================

/** Low-frequency link lifecycle slice for Strap Hub root; omits 1 Hz HR/RR and battery telemetry. */
internal data class StrapHubLinkSlice(
    val connected: Boolean,
    val bonded: Boolean,
    val linkState: String,
    val encryptedBond: Boolean,
    val strapFirmware: String?,
    val pairingHint: String?,
    val backfilling: Boolean,
    val advertisingName: String?,
) {
    companion object {
        fun from(live: LiveState): StrapHubLinkSlice = StrapHubLinkSlice(
            connected = live.connected,
            bonded = live.bonded,
            linkState = live.linkState,
            encryptedBond = live.encryptedBond,
            strapFirmware = live.strapFirmware,
            pairingHint = live.pairingHint,
            backfilling = live.backfilling,
            advertisingName = live.advertisingName,
        )
    }
}

/** Leaf telemetry slice for the CONNECTION panel; omits 1 Hz HR/RR fields. */
internal data class StrapConnectionUiSlice(
    val connected: Boolean,
    val scanning: Boolean,
    val bonded: Boolean,
    val advertisingName: String?,
    val linkState: String,
    val batteryPctRounded: Int?,
    val charging: Boolean?,
    val packSocPctRounded: Int?,
    val batteryMv: Int?,
    val wristThisLink: Boolean?,
    val worn: Boolean,
    val historyLayoutVersion: Int?,
    val statusNote: String?,
) {
    companion object {
        fun from(live: LiveState): StrapConnectionUiSlice = StrapConnectionUiSlice(
            connected = live.connected,
            scanning = live.scanning,
            bonded = live.bonded,
            advertisingName = live.advertisingName,
            linkState = live.linkState,
            batteryPctRounded = live.batteryPct?.roundToInt(),
            charging = live.charging,
            packSocPctRounded = live.packSocPct?.roundToInt(),
            batteryMv = live.batteryMv,
            wristThisLink = live.wristThisLink,
            worn = live.worn,
            historyLayoutVersion = live.historyLayoutVersion,
            statusNote = live.statusNote,
        )
    }
}

/** Leaf sync-activity slice for the CONNECTION & SAFETY STATUS panel. */
internal data class StrapSafetySyncSlice(
    val lastSyncAt: Long?,
    val lastPeekAt: Long?,
    val syncChunksThisSession: Int,
    val decodedChunksThisSession: Int,
    val lastSyncError: String?,
) {
    companion object {
        fun from(live: LiveState): StrapSafetySyncSlice = StrapSafetySyncSlice(
            lastSyncAt = live.lastSyncAt,
            lastPeekAt = live.lastPeekAt,
            syncChunksThisSession = live.syncChunksThisSession,
            decodedChunksThisSession = live.decodedChunksThisSession,
            lastSyncError = live.lastSyncError,
        )
    }
}

/** Leaf header status slice for Strap Hub subpage header. */
internal data class StrapHeaderStatusSlice(
    val connected: Boolean,
    val scanning: Boolean,
    val advertisingName: String?,
    val linkState: String,
    val statusNote: String?,
) {
    companion object {
        fun from(live: LiveState): StrapHeaderStatusSlice = StrapHeaderStatusSlice(
            connected = live.connected,
            scanning = live.scanning,
            advertisingName = live.advertisingName,
            linkState = live.linkState,
            statusNote = live.statusNote,
        )
    }
}

internal data class PolledPacketSnapshot(
    val inventory: PacketInventory?,
    val polledAtMs: Long,
)

internal const val PACKETS_POLL_MS = 2_000L

internal fun Context.findComponentActivity(): ComponentActivity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is ComponentActivity) return ctx
        ctx = ctx.baseContext
    }
    return null
}
