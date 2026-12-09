package com.noop.ui.today

import androidx.compose.ui.graphics.Color
import com.noop.analytics.ChargeProvenance
import com.noop.biohack.PkPendingScheduleItem
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.designsystem.field.PkFieldSeries
import com.noop.ui.designsystem.field.PkFieldSleepArc
import com.noop.ui.designsystem.field.PkMilestoneKind
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.GooseLogic
import com.noop.ui.biohack.GoosePkActivityRowModel
import com.noop.ui.RecoveryUiState
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.formatConsumerCompoundName
import com.noop.ui.sleep.HypnogramStage
import com.noop.ui.sleep.resolveHypnogramStage
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.math.roundToInt

internal const val SLOT_SKIPPED = "SKIPPED"
internal const val SLOT_SKIP_UNDONE = "SKIP_UNDONE"
internal const val UNDO_STRIP_TAP_GUARD_MS = 300L

internal fun buildDueUndoReceipt(
    selectedDate: LocalDate,
    loggedDue: List<PkPendingScheduleItem>,
    skippedDue: PkPendingScheduleItem?,
): UndoableCommitReceipt? {
    val items = skippedDue?.let { listOf(it) } ?: loggedDue
    if (items.isEmpty()) return null
    return UndoableCommitReceipt(
        receiptId = UUID.randomUUID().toString(),
        dayKey = selectedDate.toString(),
        committedAtEpochMs = System.currentTimeMillis(),
        undoWindowMs = 8_000L,
        summaryLabel = when {
            skippedDue != null -> dueLabel(skippedDue) + " skipped"
            items.size == 1 -> dueLabel(items.first()) + " logged"
            else -> "${items.size} doses logged"
        },
        insertedDoseIds = items.map { it.slotKey },
        insertedFoodIds = emptyList(),
    )
}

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

internal data class TodayPkSummaryModel(
    val title: String,
    val subtitle: String?,
    val trailingText: String?,
)

internal fun buildTodayPkSummaryRow(
    todayPkActivities: List<GoosePkActivityRowModel>,
    activeCarryoverSummary: String?,
): TodayPkSummaryModel? {
    val carryover = activeCarryoverSummary?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return TodayPkSummaryModel(GooseGlossary.ON_BOARD, carryover, "${carriedCompoundCount(carryover)} carried")
}

internal fun carriedCompoundCount(carryover: String?): Int =
    Regex(" est\\.| now").findAll(carryover.orEmpty()).count().coerceAtLeast(if (carryover.isNullOrBlank()) 0 else 1)

internal fun dueLabel(item: PkPendingScheduleItem): String =
    "${formatConsumerCompoundName(item.compoundId, item.compoundName)} ${item.doseQuantity.formatCompact()}"

internal fun formatTodayDueStatus(
    item: PkPendingScheduleItem,
    nowEpochSec: Long,
    timeLabel: String,
    capitalize: Boolean = true,
): String {
    val word = when {
        item.scheduledEpochSec < nowEpochSec -> if (capitalize) "Overdue" else "overdue"
        else -> if (capitalize) "Due" else "due"
    }
    return "$word $timeLabel"
}

internal fun resolveProvisionalCharge(
    state: RecoveryUiState,
    day: CoreRead.Day?,
    provenance: ChargeProvenance?,
): Double? = if (state !is RecoveryUiState.Settling) null else {
    listOf(day?.charge, provenance?.scoreRaw).firstOrNull { it != null && it.isFinite() }?.coerceIn(0.0, 100.0)
}

internal fun chargeComparisonLine(yesterday: Double?, sevenDay: Double?): String? = listOfNotNull(
    yesterday?.let { "Yesterday ${GooseLogic.formatPercent(it)}" },
    sevenDay?.let { "prior 7d ${GooseLogic.formatPercent(it)}" },
).takeIf { it.isNotEmpty() }?.joinToString(" · ")

internal fun prepareTodayDayStrip(
    snap: DayTimelineSnapshot,
    date: LocalDate,
    zone: ZoneId,
    workouts: List<WorkoutRow>,
    dates: GooseDateFormats = GooseDateFormats(is24Hour = true),
): PreparedUnifiedDayProfile? {
    val dayChart = GooseDayChartMath.prepareDayChart(
        date = date, zone = zone, hrSamples = snap.hrSamples, hrGrainTag = snap.hrGrainTag,
        mainNight = snap.mainNight, naps = snap.naps, workouts = workouts, dates = dates,
    )
    val prepared = GooseUnifiedDayProfileMath.prepare(
        dayChart = dayChart, pkSnapshot = snap.pk24hSnap, mainNight = snap.mainNight, zone = zone, dates = dates,
    )
    return prepared.takeIf { dayChart.hrSeries.validSamples.isNotEmpty() || it.hasLowerRail }
}

internal const val TODAY_STREAM_WINDOW_SECONDS: Long = 86_400L
/** Today's stream runs midnight to midnight (12 AM to 12 AM); every offset below counts from 00:00. */
internal const val TODAY_STREAM_START_HOUR: Int = 0
internal const val TODAY_GHOST_MIN_HOUR_OFFSET_SEC: Long = 8L * 3_600L // 08:00
internal const val TODAY_GHOST_MAX_HOUR_OFFSET_SEC: Long = 20L * 3_600L // 20:00
internal const val TODAY_DEFAULT_GHOST_OFFSET_SEC: Long = 14L * 3_600L // 14:00 (2:00 pm)
internal const val TODAY_DEFAULT_BEDTIME_OFFSET_SEC: Long = 23L * 3_600L // 23:00 (11:00 pm)
internal const val TODAY_SLEEP_LATENCY_MIN_TAGGED_NIGHTS: Int = 14
internal const val TODAY_WHAT_IF_CAFFEINE_MG: Double = 110.0
internal const val TODAY_WHAT_IF_THEANINE_MG: Double = 200.0
internal const val CAFFEINE_LOOKBACK_SEC: Long = 72L * 3_600L

/** Transient What-If simulator parameters; strictly in-memory and never persisted to storage. */
internal data class WhatIfGhostConfig(
    val enabled: Boolean = false,
    val ghostEpochSec: Long = 0L,
    val caffeineMg: Double = TODAY_WHAT_IF_CAFFEINE_MG,
    val lTheanineMg: Double = TODAY_WHAT_IF_THEANINE_MG,
)

/** Off-main recomputed time-stream model backing [ApertureDial], [SpectralField], and bedtime odometer. */
internal data class TodayTimeStreamProjection(
    val series: PkFieldSeries,
    val baselineBedtimeCaffeineMg: Double,
    val projectedBedtimeCaffeineMg: Double,
    val bedtimeEpochSec: Long,
    val clampedGhostEpochSec: Long,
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
    mainNight: CoreRead.Night?,
    windowStartEpochSec: Long,
    tokens: GooseTokens,
): PkFieldSleepArc? {
    if (mainNight == null) return null
    val prevDayStart = windowStartEpochSec - TODAY_STREAM_WINDOW_SECONDS
    val windowEnd = windowStartEpochSec + TODAY_STREAM_WINDOW_SECONDS
    val spans = ArrayList<Triple<Float, Float, Color>>()

    fun addSegment(rawStart: Long, rawEnd: Long, color: Color) {
        if (rawEnd <= rawStart) return
        // A segment before today's 00:00 (last night's pre-midnight sleep) wraps a day forward into the late-evening
        // sector (~22:00-24:00); the post-midnight part runs 00:00 to wake.
        if (rawStart < windowStartEpochSec) {
            val segEnd = minOf(rawEnd, windowStartEpochSec)
            val segStart = maxOf(rawStart, prevDayStart)
            if (segEnd > segStart) {
                val s0 = TodayTimeStreamEngine.epochToWindowFraction(segStart + TODAY_STREAM_WINDOW_SECONDS, windowStartEpochSec)
                val s1 = TodayTimeStreamEngine.epochToWindowFraction(segEnd + TODAY_STREAM_WINDOW_SECONDS, windowStartEpochSec)
                if (s1 > s0) spans.add(Triple(s0, s1, color))
            }
        }
        if (rawEnd > windowStartEpochSec) {
            val segStart = maxOf(rawStart, windowStartEpochSec)
            val segEnd = minOf(rawEnd, windowEnd)
            if (segEnd > segStart) {
                val s0 = TodayTimeStreamEngine.epochToWindowFraction(segStart, windowStartEpochSec)
                val s1 = TodayTimeStreamEngine.epochToWindowFraction(segEnd, windowStartEpochSec)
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
        mainNight.startTs + TODAY_STREAM_WINDOW_SECONDS
    } else {
        mainNight.startTs
    }
    val wrappedEnd = if (mainNight.endTs < windowStartEpochSec && mainNight.endTs >= prevDayStart) {
        mainNight.endTs + TODAY_STREAM_WINDOW_SECONDS
    } else {
        mainNight.endTs
    }
    return PkFieldSleepArc(
        startFraction = TodayTimeStreamEngine.epochToWindowFraction(wrappedStart, windowStartEpochSec),
        endFraction = TodayTimeStreamEngine.epochToWindowFraction(wrappedEnd, windowStartEpochSec),
        stages = spans,
    )
}

internal fun buildTodayMilestones(
    windowStartEpochSec: Long,
    nowEpochSec: Long,
    bedtimeEpochSec: Long,
    mainNight: CoreRead.Night?,
    nadirEpochSec: Long?,
    nadirBpm: Double?,
    tokens: GooseTokens,
): List<PkFieldMilestone> {
    val windowEnd = windowStartEpochSec + TODAY_STREAM_WINDOW_SECONDS
    val out = ArrayList<PkFieldMilestone>(4)
    if (mainNight != null && mainNight.endTs in windowStartEpochSec..windowEnd) {
        out.add(
            PkFieldMilestone(
                id = "milestone_wake_${mainNight.endTs}",
                kind = PkMilestoneKind.WAKE,
                epochSec = mainNight.endTs,
                xFraction = TodayTimeStreamEngine.epochToWindowFraction(mainNight.endTs, windowStartEpochSec),
                label = "Wake",
                color = tokens.signalSleep,
            ),
        )
    }
    if (nowEpochSec in windowStartEpochSec..windowEnd) {
        out.add(
            PkFieldMilestone(
                id = "milestone_now",
                kind = PkMilestoneKind.NOW,
                epochSec = nowEpochSec,
                xFraction = TodayTimeStreamEngine.epochToWindowFraction(nowEpochSec, windowStartEpochSec),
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
            xFraction = TodayTimeStreamEngine.epochToWindowFraction(bedtimeEpochSec, windowStartEpochSec),
            label = "Bedtime",
            color = tokens.signalSleep,
            isFuture = bedtimeEpochSec > nowEpochSec,
        ),
    )
    if (nadirEpochSec != null && nadirEpochSec in windowStartEpochSec..windowEnd) {
        val lowTimeSec = nadirEpochSec
        out.add(
            PkFieldMilestone(
                id = "milestone_hr_low_$lowTimeSec",
                kind = PkMilestoneKind.HR_NADIR,
                epochSec = nadirEpochSec,
                xFraction = TodayTimeStreamEngine.epochToWindowFraction(nadirEpochSec, windowStartEpochSec),
                label = "Sleep low",
                detail = nadirBpm?.let { "${it.roundToInt()} bpm" },
                color = tokens.signalRecoveryHigh,
            ),
        )
    }
    return out
}
