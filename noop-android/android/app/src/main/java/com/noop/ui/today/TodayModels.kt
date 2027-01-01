package com.noop.ui.today

import androidx.compose.ui.graphics.Color
import com.noop.biohack.BiologicalDayWindow
import com.noop.biohack.DueTakeReceipt
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.format.GooseFormatter
import com.noop.core.CoreBiohack
import com.noop.data.CoreNight
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.designsystem.field.PkFieldSeries
import com.noop.ui.designsystem.field.PkFieldSleepArc
import com.noop.ui.designsystem.field.PkMilestoneKind
import com.noop.ui.sleep.HypnogramStage
import com.noop.ui.sleep.resolveHypnogramStage
import kotlin.math.roundToInt

internal const val SLOT_SKIPPED = com.noop.biohack.SCHEDULE_SLOT_SKIPPED

private const val STALE_SYNC_THRESHOLD_SEC = 12L * 3_600L

internal sealed interface TodayStatusState {
    data object SafeMode : TodayStatusState
    data object DayZero : TodayStatusState
    data object BluetoothOff : TodayStatusState
    data class StaleSync(val hoursAgo: Long) : TodayStatusState
    data object BatteryRestricted : TodayStatusState
    data object Healthy : TodayStatusState
}

internal fun resolveTodayStatusState(
    safeModeActive: Boolean,
    storedDayCount: Int,
    hasPairedStrap: Boolean,
    isDemo: Boolean,
    bluetoothOff: Boolean,
    lastSyncSec: Long?,
    nowSec: Long,
    batteryRestricted: Boolean,
): TodayStatusState = when {
    safeModeActive -> TodayStatusState.SafeMode
    storedDayCount <= 0 && !hasPairedStrap && !isDemo -> TodayStatusState.DayZero
    hasPairedStrap && bluetoothOff -> TodayStatusState.BluetoothOff
    hasPairedStrap && !isDemo && lastSyncSec != null && lastSyncSec > 0L && (nowSec - lastSyncSec) >= STALE_SYNC_THRESHOLD_SEC ->
        TodayStatusState.StaleSync(hoursAgo = ((nowSec - lastSyncSec) / 3_600L).coerceAtLeast(12L))
    hasPairedStrap && batteryRestricted -> TodayStatusState.BatteryRestricted
    else -> TodayStatusState.Healthy
}

internal const val TODAY_SLEEP_LATENCY_MIN_TAGGED_NIGHTS: Int = 14
internal const val CAFFEINE_LOOKBACK_SEC: Long = 72L * 3_600L

/** Off-main recomputed time-stream model backing [ApertureDial], [SpectralField], and bedtime odometer. */
internal data class TodayTimeStreamProjection(
    val series: PkFieldSeries,
    val baselineBedtimeCaffeineMg: Double,
    val projectedBedtimeCaffeineMg: Double,
    val bedtimeEpochSec: Long,
    /** The core's `23:00 assumed`, to print beside a figure at bedtime. Null when the bedtime was logged or planned. */
    val bedtimeAssumed: String? = null,
)

/** Resting or reticle-focused telemetry shown by the hero odometer + comparison caption. */
internal data class TodayHeroOdometerDisplay(
    val numeralText: String,
    val tierText: String?,
    val detailText: String?,
    val isFocused: Boolean,
    val snappedMilestoneId: String?,
)

internal fun buildTodaySleepArc(
    mainNight: CoreNight?,
    window: BiologicalDayWindow,
    tokens: GooseTokens,
): PkFieldSleepArc? {
    if (mainNight == null) return null
    val windowStartEpochSec = window.startEpochSec
    val windowEnd = window.endEpochSec
    val prevDayStart = windowStartEpochSec - window.spanSec
    val spans = ArrayList<Triple<Float, Float, Color>>()

    fun addSegment(rawStart: Long, rawEnd: Long, color: Color) {
        if (rawEnd <= rawStart) return
        // A segment before the window opens at 04:00 (the first part of last night) wraps a day forward into the same
        // clock hours at the far end of the dial; the rest runs from 04:00 to wake.
        if (rawStart < windowStartEpochSec) {
            val segEnd = minOf(rawEnd, windowStartEpochSec)
            val segStart = maxOf(rawStart, prevDayStart)
            if (segEnd > segStart) {
                val s0 = window.fractionOf(segStart + window.spanSec)
                val s1 = window.fractionOf(segEnd + window.spanSec)
                if (s1 > s0) spans.add(Triple(s0, s1, color))
            }
        }
        if (rawEnd > windowStartEpochSec) {
            val segStart = maxOf(rawStart, windowStartEpochSec)
            val segEnd = minOf(rawEnd, windowEnd)
            if (segEnd > segStart) {
                val s0 = window.fractionOf(segStart)
                val s1 = window.fractionOf(segEnd)
                if (s1 > s0) spans.add(Triple(s0, s1, color))
            }
        }
    }

    if (mainNight.stages.isNotEmpty()) {
        for (stage in mainNight.stages) {
            val color = when (resolveHypnogramStage(stage.stage)) {
                HypnogramStage.DEEP -> tokens.stageDeep
                HypnogramStage.REM -> tokens.stageRem
                HypnogramStage.LIGHT -> tokens.stageLight
                HypnogramStage.ASLEEP -> tokens.stageAsleep
                HypnogramStage.WAKE -> tokens.stageAwake
                HypnogramStage.UNKNOWN -> tokens.stageUnknown
            }
            addSegment(stage.start, stage.end, color)
        }
    } else {
        addSegment(mainNight.startTs, mainNight.endTs, tokens.stageAsleep)
    }

    if (spans.isEmpty()) return null
    val wrappedStart = if (mainNight.startTs < windowStartEpochSec && mainNight.startTs >= prevDayStart) {
        mainNight.startTs + window.spanSec
    } else {
        mainNight.startTs
    }
    val wrappedEnd = if (mainNight.endTs < windowStartEpochSec && mainNight.endTs >= prevDayStart) {
        mainNight.endTs + window.spanSec
    } else {
        mainNight.endTs
    }
    return PkFieldSleepArc(
        startFraction = window.fractionOf(wrappedStart),
        endFraction = window.fractionOf(wrappedEnd),
        stages = spans,
    )
}

internal fun buildTodayMilestones(
    window: BiologicalDayWindow,
    nowEpochSec: Long,
    bedtimeEpochSec: Long,
    mainNight: CoreNight?,
    nadirEpochSec: Long?,
    nadirBpm: Double?,
    tokens: GooseTokens,
): List<PkFieldMilestone> = buildTodayMilestonesAt(
    window = window,
    nowEpochSec = nowEpochSec,
    bedtimeEpochSec = bedtimeEpochSec,
    wakeEpochSec = mainNight?.endTs,
    nadirEpochSec = nadirEpochSec,
    nadirBpm = nadirBpm,
    tokens = tokens,
)

/** Today's wake, now, bedtime and overnight-low rules, each drawn only inside the window (bedtime always). */
internal fun buildTodayMilestonesAt(
    window: BiologicalDayWindow,
    nowEpochSec: Long,
    bedtimeEpochSec: Long,
    wakeEpochSec: Long?,
    nadirEpochSec: Long?,
    nadirBpm: Double?,
    tokens: GooseTokens,
): List<PkFieldMilestone> {
    val out = ArrayList<PkFieldMilestone>(4)
    val wakeAt = wakeEpochSec
    if (wakeAt != null && wakeAt in window) {
        out.add(
            PkFieldMilestone(
                id = "milestone_wake_$wakeAt",
                kind = PkMilestoneKind.WAKE,
                epochSec = wakeAt,
                xFraction = window.fractionOf(wakeAt),
                label = "Wake",
                color = tokens.signalSleep,
            ),
        )
    }
    if (nowEpochSec in window) {
        out.add(
            PkFieldMilestone(
                id = "milestone_now",
                kind = PkMilestoneKind.NOW,
                epochSec = nowEpochSec,
                xFraction = window.fractionOf(nowEpochSec),
                label = "Now",
                color = tokens.lineNow,
            ),
        )
    }
    out.add(
        PkFieldMilestone(
            id = "milestone_bedtime",
            kind = PkMilestoneKind.BEDTIME,
            epochSec = bedtimeEpochSec,
            xFraction = window.fractionOf(bedtimeEpochSec),
            label = "Bedtime",
            color = tokens.signalSleep,
            isFuture = bedtimeEpochSec > nowEpochSec,
        ),
    )
    if (nadirEpochSec != null && nadirEpochSec in window) {
        val lowTimeSec = nadirEpochSec
        out.add(
            PkFieldMilestone(
                id = "milestone_hr_low_$lowTimeSec",
                kind = PkMilestoneKind.HR_NADIR,
                epochSec = nadirEpochSec,
                xFraction = window.fractionOf(nadirEpochSec),
                label = "Sleep low",
                detail = nadirBpm?.let { "${it.roundToInt()} bpm" },
                color = tokens.signalRecoveryHigh,
            ),
        )
    }
    return out
}

internal data class TodayDoseWriteState(
    val loggedSlots: Set<String> = emptySet(),
    val committedDoseIdsBySlot: Map<String, String> = emptyMap(),
    /** The Take each logged slot was stored by, which is what Undo takes back. Sample Mode has none. */
    val takesBySlot: Map<String, DueTakeReceipt> = emptyMap(),
    val loggedDue: List<PkPendingScheduleItem> = emptyList(),
    val skippedDue: PkPendingScheduleItem? = null,
    val dismissedScheduleSlots: Set<String> = emptySet(),
    val streamUndoSlotKey: String? = null,
    val streamPulseTick: Int = 0,
    val streamPulseActive: Boolean = false,
    val lastError: String? = null,
)

internal sealed interface TodayDoseWriteOutcome {
    val state: TodayDoseWriteState
    val committed: Boolean get() = this is Confirmed
    val failureMessage: String? get() = when (this) {
        is Confirmed -> null
        is Rejected -> message
        is Failed -> message
    }

    data class Confirmed(override val state: TodayDoseWriteState) : TodayDoseWriteOutcome
    data class Rejected(override val state: TodayDoseWriteState, val message: String) : TodayDoseWriteOutcome
    /** [refusal]: the core did not take one of the doses, and says which and why. Null when the store itself failed. */
    data class Failed(
        override val state: TodayDoseWriteState, val message: String, val refusal: CoreBiohack.DoseRefusalWire? = null,
    ) : TodayDoseWriteOutcome
}

enum class GooseQuickAction {
    StartActivity,
    LogMeal,
    LogDoseBodyLoad,
    AddPastActivity,
    AddNap,
    DailyJournal,
    LiveHrStress,
}
