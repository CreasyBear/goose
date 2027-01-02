package com.noop.ui

import com.noop.data.CoreDay
import com.noop.data.CoreHeartPoint
import com.noop.data.CoreNight

import com.noop.domain.GooseLogic
import com.noop.domain.GooseSleepBreakdown
import com.noop.domain.GooseSleepSummary
import com.noop.domain.RecoveryTier

import com.noop.analytics.Baselines
import com.noop.analytics.DaytimeStress
import com.noop.analytics.IllnessSignalEngine
import com.noop.analytics.VitalBands
import com.noop.analytics.ChargeFlags
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReason
import com.noop.core.CoreChargeDrivers
import com.noop.data.CoreStressDay
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitSystem
import com.noop.data.DailyMetric
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.ui.sleep.HypnogramStage
import com.noop.ui.sleep.resolveHypnogramStage
import com.noop.ui.trends.GooseMetricKey
import com.noop.vitals.Spo2HonestyGuard
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure, Compose-free state machines and chart geometry helpers for Goose Core-6 (`SM-16..SM-19`).
 * Every reducer is deterministic and JVM unit-tested with zero Android framework dependencies.
 */

// =============================================================================
// SM-17 — RECOVERY / CHARGE STATE MACHINE (FEVER NEVER BLANKS RECOVERY)
// =============================================================================

enum class ChargeConfidenceLevel {
    SOLID,
    BUILDING,
    CALIBRATING,
}

enum class UnscoredRecoveryReason {
    MISSING_SLEEP,
    LOW_COVERAGE,
    OFF_WRIST,
    HRV_MISSING,
    HRV_REFUSED_OVERCOUNT,
    RHR_MISSING,
    INVALID_INPUT,
    REFUSED_OTHER,
}

sealed interface RecoveryUiState {
    data object Loading : RecoveryUiState
    data class Settling(val message: String = "Syncing overnight sleep") : RecoveryUiState
    data class WarmingUp(val validNights: Int, val target: Int = 14) : RecoveryUiState
    data class Unscored(val reason: UnscoredRecoveryReason) : RecoveryUiState
    data class Scored(
        val score: Double,
        val tier: RecoveryTier,
        val confidence: ChargeConfidenceLevel,
        val baselineNights: Int,
        val feverFlagged: Boolean,
        val skinTempDevC: Double?,
        val temp: TemperatureUnit,
    ) : RecoveryUiState {
        /** Quiet suffix appended only while building (< 14 valid baseline nights); omitted when SOLID. */
        val confidenceSuffix: String?
            get() = when (confidence) {
                ChargeConfidenceLevel.BUILDING -> "· Building (${baselineNights.coerceIn(0, 14)}/14)"
                ChargeConfidenceLevel.SOLID, ChargeConfidenceLevel.CALIBRATING -> null
            }

        /** Calm fever banner text; non-null iff [feverFlagged] is true. */
        val feverBannerTitle: String?
            get() {
                if (!feverFlagged) return null
                val delta = skinTempDevC?.let {
                    GooseMetricKey.SkinTemp.formatValue(it, system = UnitSystem.METRIC, temp = temp)
                } ?: "elevated"
                return "Elevated skin temp ($delta)"
            }

        val feverBannerDetail: String?
            get() = if (feverFlagged) "Excluded from baseline & journal stats" else null
    }
}

object RecoveryStateReducer {
    const val WARMUP_TARGET_NIGHTS: Int = 14
    const val SEED_TARGET_NIGHTS: Int = 4

    fun parseConfidence(raw: String?, baselineNights: Int?): ChargeConfidenceLevel = when (raw?.trim()?.lowercase()) {
        "solid" -> ChargeConfidenceLevel.SOLID
        "building" -> ChargeConfidenceLevel.BUILDING
        "calibrating" -> ChargeConfidenceLevel.CALIBRATING
        "low" -> if (baselineNights != null && baselineNights < WARMUP_TARGET_NIGHTS) {
            ChargeConfidenceLevel.BUILDING
        } else {
            ChargeConfidenceLevel.SOLID
        }
        else -> when {
            baselineNights == null -> ChargeConfidenceLevel.SOLID
            baselineNights >= WARMUP_TARGET_NIGHTS -> ChargeConfidenceLevel.SOLID
            baselineNights >= SEED_TARGET_NIGHTS -> ChargeConfidenceLevel.BUILDING
            else -> ChargeConfidenceLevel.CALIBRATING
        }
    }

    /**
     * Resolves `SM-17` strictly from SwiftCore's canonical `CoreDay`, optional
     * `CoreChargeDrivers.Output`, and optional W5.4 `ChargeProvenance` output.
     *
     * Invariant: `feverFlagged == true` NEVER blanks Recovery — when a computed score exists it
     * transitions to [RecoveryUiState.Scored] with `feverFlagged = true` so the computed Recovery
     * score (and its `0.0–9.9` restorative strain target when Red) stays visible beside one calm
     * skin-temp confounder strip. When provenance is present on an unscored night, the 4-night
     * seed gate (`hrv_baseline_calibrating` / `hrv_baseline_recalibrating`) stays strictly distinct
     * from the 14-night building display suffix.
     */
    fun reduce(
        loading: Boolean,
        day: CoreDay?,
        drivers: CoreChargeDrivers.Output? = null,
        provenance: ChargeProvenance? = null,
        temp: TemperatureUnit,
    ): RecoveryUiState {
        if (loading && day == null) return RecoveryUiState.Loading
        if (day == null && provenance == null) return RecoveryUiState.Unscored(UnscoredRecoveryReason.MISSING_SLEEP)
        if (day != null && !day.sleepSettled) return RecoveryUiState.Settling()

        val provBaselineNights = provenance?.terms?.firstOrNull { it.id == "hrv" }?.baseline?.nightsUsed
        val baselineNights = provBaselineNights ?: drivers?.baselineNights ?: day?.chargeBaselineNights ?: 0
        val confidence = parseConfidence(
            provenance?.confidence?.takeUnless { it == "none" } ?: drivers?.confidence ?: day?.chargeConfidence,
            provBaselineNights ?: drivers?.baselineNights ?: day?.chargeBaselineNights,
        )
        val provFever = provenance != null && (
            (provenance.flagsMask and (ChargeFlags.FEVER_DETECTED or ChargeFlags.FEVER_USER_LOGGED)) != 0
        )
        val fever = if (provenance?.state == "stored") provFever
            else (day?.feverFlagged == true) || (drivers?.feverFlagged == true)
        val skinTempDev = provenance?.terms?.firstOrNull { it.id == "skin" }?.value
            ?: drivers?.skinTempDev
            ?: day?.skinTempDev

        val score = day?.charge ?: provenance?.scoreRaw
        if (score != null && score.isFinite()) {
            val effectiveConf = if (confidence == ChargeConfidenceLevel.CALIBRATING && baselineNights in 1 until WARMUP_TARGET_NIGHTS) {
                ChargeConfidenceLevel.BUILDING
            } else {
                confidence
            }
            return RecoveryUiState.Scored(
                score = score.coerceIn(0.0, 100.0),
                // The band of the number that is printed, so 66.6 is not a mid band 67.
                tier = GooseLogic.recoveryTier(score.roundToInt().toDouble()),
                confidence = effectiveConf,
                baselineNights = baselineNights,
                feverFlagged = fever,
                skinTempDevC = skinTempDev,
                temp = temp,
            )
        }

        if (provenance != null && (provenance.state == "stored" || provenance.state == "none")) {
            return when (ChargeReason.fromStorageCode(provenance.reasonCode)) {
                ChargeReason.SLEEP_UNSETTLED -> RecoveryUiState.Settling()
                ChargeReason.HRV_BASELINE_CALIBRATING,
                ChargeReason.HRV_BASELINE_RECALIBRATING -> RecoveryUiState.WarmingUp(
                    validNights = (provenance.reasonDetail?.have ?: baselineNights).coerceAtLeast(0),
                    target = (provenance.reasonDetail?.need ?: SEED_TARGET_NIGHTS).coerceAtLeast(1),
                )
                ChargeReason.OFF_WRIST -> RecoveryUiState.Unscored(UnscoredRecoveryReason.OFF_WRIST)
                ChargeReason.NO_SLEEP -> RecoveryUiState.Unscored(UnscoredRecoveryReason.MISSING_SLEEP)
                ChargeReason.HRV_REFUSED_OVERCOUNT -> RecoveryUiState.Unscored(UnscoredRecoveryReason.HRV_REFUSED_OVERCOUNT)
                ChargeReason.LOW_CONFIDENCE -> RecoveryUiState.Unscored(UnscoredRecoveryReason.LOW_COVERAGE)
                ChargeReason.HRV_MISSING, ChargeReason.HRV_TOO_FEW_BEATS, ChargeReason.WATCH_ONLY -> RecoveryUiState.Unscored(UnscoredRecoveryReason.HRV_MISSING)
                ChargeReason.RHR_MISSING, ChargeReason.RHR_TOO_FEW_READINGS -> RecoveryUiState.Unscored(UnscoredRecoveryReason.RHR_MISSING)
                ChargeReason.INVALID_INPUT -> RecoveryUiState.Unscored(UnscoredRecoveryReason.INVALID_INPUT)
                ChargeReason.REFUSED_OTHER, ChargeReason.SCORED -> RecoveryUiState.Unscored(UnscoredRecoveryReason.REFUSED_OTHER)
            }
        }

        val hasSleep = (day?.sleepMinutes ?: 0.0) > 0.0
        if (!hasSleep) return RecoveryUiState.Unscored(UnscoredRecoveryReason.MISSING_SLEEP)
        if (confidence == ChargeConfidenceLevel.CALIBRATING || baselineNights < WARMUP_TARGET_NIGHTS) {
            return RecoveryUiState.WarmingUp(validNights = baselineNights.coerceAtLeast(0), target = WARMUP_TARGET_NIGHTS)
        }
        return RecoveryUiState.Unscored(UnscoredRecoveryReason.LOW_COVERAGE)
    }
}

// =============================================================================
// SM-16 — SLEEP STATE MACHINE & PURE SLEEP SUMMARY (ZERO FORGE DEPENDENCY)
// =============================================================================

// Sleep stage summary type lives in com.noop.domain.GooseSleepSummary.

sealed interface SleepUiState {
    data object Loading : SleepUiState
    data class Settling(
        val date: LocalDate,
        val message: String = "Syncing overnight sleep",
    ) : SleepUiState
    data class Unworn(val date: LocalDate) : SleepUiState
    data class Scored(
        val date: LocalDate,
        val day: CoreDay?,
        val night: CoreNight?,
        val breakdown: GooseSleepBreakdown,
        val hasHypnogramEpochs: Boolean,
        val isTotalsOnlyCsv: Boolean,
        val unknownMinutes: Double,
        val edited: Boolean,
    ) : SleepUiState
}

object SleepStateReducer {
    fun reduce(
        loading: Boolean,
        date: LocalDate,
        day: CoreDay?,
        night: CoreNight?,
    ): SleepUiState {
        if (loading && day == null && night == null) return SleepUiState.Loading
        if (day != null && !day.sleepSettled) return SleepUiState.Settling(date = date)

        val summary = night?.let { GooseSleepSummary.of(it) }
        val breakdown = GooseLogic.reconcileSleepBreakdown(night = night, day = day, summary = summary)
        val hasAnySleep = (breakdown.asleepMin ?: 0.0) > 0.0 ||
            (breakdown.inBedMin ?: 0.0) > 0.0 ||
            (night != null && (night.endTs - night.startTs) > 0L)
        if (!hasAnySleep) return SleepUiState.Unworn(date = date)

        val hasEpochs = night != null && night.stages.isNotEmpty()
        val unknownMin = night?.stages.orEmpty()
            .filter { resolveHypnogramStage(it.stage) == HypnogramStage.UNKNOWN }
            .sumOf { ((it.end - it.start).coerceAtLeast(0L)) / 60.0 }
        val isTotalsOnlyCsv = !hasEpochs && (
            breakdown.deepMin > 0.0 || breakdown.remMin > 0.0 || breakdown.lightMin > 0.0 || (breakdown.asleepMin ?: 0.0) > 0.0
        )

        return SleepUiState.Scored(
            date = date,
            day = day,
            night = night,
            breakdown = breakdown,
            hasHypnogramEpochs = hasEpochs,
            isTotalsOnlyCsv = isTotalsOnlyCsv,
            unknownMinutes = unknownMin,
            edited = (night?.edited == true) || (day?.editedSleep == true),
        )
    }
}

// =============================================================================
// SM-18 — STRAIN, OFF-WRIST GAP SPLITTING, DST DAY BOUNDS & DAYTIME STRESS
// =============================================================================

/**
 * Pure chart/trace geometry helpers fixing:
 * - `T-07`: break HR & Stress polylines strictly across off-wrist / missing gaps (`dt > 900s`)
 * - `T-08`: DST-safe local day bounds (23h / 24h / 25h from `ZoneId`, never hardcoded `86_400f`)
 * - `T-10`/`T-12`: Sleep chart Y-axis ceiling scaling cleanly above `max(duration, sleepNeed)`
 */
object GooseTelemetryMath {
    const val OFF_WRIST_GAP_SEC: Long = 900L

    /** Half-open local calendar day bounds `[startSec, endSec)` respecting DST (23h / 24h / 25h). */
    fun localDayBoundsEpoch(date: LocalDate, zone: ZoneId): Pair<Long, Long> {
        val start = date.atStartOfDay(zone).toEpochSecond()
        val end = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
        return start to max(start + 1L, end)
    }

    /**
     * Splits time-ordered [CoreHeartPoint] samples into contiguous polyline segments separated
     * wherever `next.ts - prev.ts > maxGapSec` (default `900s` = 15 min off-wrist gap).
     */
    fun splitHeartRateByGaps(
        points: List<CoreHeartPoint>,
        maxGapSec: Long = OFF_WRIST_GAP_SEC,
    ): List<List<CoreHeartPoint>> {
        if (points.isEmpty()) return emptyList()
        val sorted = points.sortedBy { it.ts }
        val segments = ArrayList<MutableList<CoreHeartPoint>>()
        var current = mutableListOf(sorted.first())
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1]
            val cur = sorted[i]
            if (cur.ts - prev.ts > maxGapSec) {
                segments.add(current)
                current = mutableListOf(cur)
            } else {
                current.add(cur)
            }
        }
        segments.add(current)
        return segments
    }

    /**
     * Returns explicit off-wrist gap intervals `(prevEndSec, nextStartSec)` where consecutive
     * heart-rate points are separated by `> maxGapSec`.
     */
    fun offWristGaps(
        points: List<CoreHeartPoint>,
        maxGapSec: Long = OFF_WRIST_GAP_SEC,
    ): List<Pair<Long, Long>> {
        if (points.size < 2) return emptyList()
        val sorted = points.sortedBy { it.ts }
        val gaps = ArrayList<Pair<Long, Long>>()
        for (i in 1 until sorted.size) {
            if (sorted[i].ts - sorted[i - 1].ts > maxGapSec) {
                gaps.add(sorted[i - 1].ts to sorted[i].ts)
            }
        }
        return gaps
    }

    /**
     * Splits stress timeline points into contiguous scored polyline segments, breaking across any
     * masked hour, null-level hour, or timestamp gap exceeding [maxGapSec].
     */
    fun splitStressTimelineByGaps(
        points: List<DaytimeStress.HourPoint>,
        maxGapSec: Long = 3_600L + OFF_WRIST_GAP_SEC,
    ): List<List<DaytimeStress.HourPoint>> {
        if (points.isEmpty()) return emptyList()
        val sorted = points.sortedBy { it.startTs }
        val segments = ArrayList<MutableList<DaytimeStress.HourPoint>>()
        var current: MutableList<DaytimeStress.HourPoint>? = null
        var prevTs: Long? = null
        for (pt in sorted) {
            val scorable = pt.level != null && !pt.maskedForActivity
            if (!scorable) {
                if (current != null) {
                    segments.add(current)
                    current = null
                }
                prevTs = null
                continue
            }
            if (current == null || (prevTs != null && pt.startTs - prevTs > maxGapSec)) {
                if (current != null) segments.add(current)
                current = mutableListOf(pt)
            } else {
                current.add(pt)
            }
            prevTs = pt.startTs
        }
        if (current != null) segments.add(current)
        return segments
    }

    /**
     * Computes Sleep Trends Y-axis ceiling in minutes so bars never clip against a fixed 9h roof:
     * ceiling is rounded up to whole hours cleanly above `max(maxDurationMin, sleepNeedMin)` with
     * at least 60 minutes headroom (minimum `540.0` = 9h).
     */
    fun computeSleepChartCeilingMinutes(
        maxDurationMin: Double?,
        sleepNeedMin: Double = 480.0,
    ): Pair<Double, List<Double>> {
        val peak = max(maxDurationMin ?: 0.0, sleepNeedMin)
        val rawCeiling = max(540.0, ceil((peak + 60.0) / 60.0) * 60.0)
        val midHours = ((rawCeiling / 60.0) * 0.55).roundToInt().coerceAtLeast(1)
        val midMin = midHours * 60.0
        return rawCeiling to listOf(rawCeiling, midMin, 0.0)
    }
}

sealed interface StressUiState {
    data object Loading : StressUiState
    data class Empty(val date: LocalDate) : StressUiState
    data class Scored(
        val date: LocalDate,
        val day: CoreStressDay,
        val windowStartTs: Long,
        val windowEndTs: Long,
        val windowSource: String,
        val densityMode: String,
        val scoredSegments: List<List<DaytimeStress.HourPoint>>,
        val maskedPoints: List<DaytimeStress.HourPoint>,
        val gapIntervals: List<Pair<Long, Long>>,
    ) : StressUiState {
        val isSleepAnchored: Boolean get() = windowSource == "sleep_anchored"
        val isBanked30s: Boolean get() = densityMode == "30s_banked"
    }
}

object StressStateReducer {
    fun reduce(
        loading: Boolean,
        date: LocalDate,
        zone: ZoneId,
        stressDay: CoreStressDay?,
    ): StressUiState {
        if (loading && stressDay == null) return StressUiState.Loading
        val timeline = stressDay?.result?.timeline.orEmpty()
        val hours = stressDay?.result?.hours.orEmpty()
        val points = if (timeline.isNotEmpty()) timeline else hours
        if (stressDay == null || points.isEmpty()) return StressUiState.Empty(date)

        val (dayStart, dayEnd) = GooseTelemetryMath.localDayBoundsEpoch(date, zone)
        val fallbackStart = date.atTime(DaytimeStress.wakingStartHour, 0).atZone(zone).toEpochSecond()
        val fallbackEnd = date.atTime(DaytimeStress.wakingEndHour, 0).atZone(zone).toEpochSecond()
        val windowStart = stressDay.windowStartTs ?: minOf(fallbackStart, points.minOf { it.startTs }).coerceAtLeast(dayStart)
        val windowEnd = (stressDay.windowEndTs ?: maxOf(fallbackEnd, points.maxOf { it.startTs } + 3_600L))
            .coerceAtMost(dayEnd)
            .coerceAtLeast(windowStart + 3_600L)

        val sorted = points.sortedBy { it.startTs }
        val segments = GooseTelemetryMath.splitStressTimelineByGaps(sorted)
        val masked = sorted.filter { it.maskedForActivity }
        val gaps = ArrayList<Pair<Long, Long>>()
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1]
            val cur = sorted[i]
            val dt = cur.startTs - prev.startTs
            if (dt > 3_600L + GooseTelemetryMath.OFF_WRIST_GAP_SEC) {
                gaps.add((prev.startTs + 1_800L) to cur.startTs)
            }
        }
        return StressUiState.Scored(
            date = date,
            day = stressDay,
            windowStartTs = windowStart,
            windowEndTs = windowEnd,
            windowSource = stressDay.windowSource,
            densityMode = stressDay.densityMode,
            scoredSegments = segments,
            maskedPoints = masked,
            gapIntervals = gaps,
        )
    }

    fun maskScrubLabel(point: DaytimeStress.HourPoint): String = when (point.maskReason?.lowercase()) {
        "workout" -> "WORKOUT · MASKED"
        "post_workout", "post_workout_shadow" -> "POST-WORKOUT · MASKED"
        "motion", "gravity" -> "ACTIVITY · MASKED"
        else -> reasonWords(point.maskReason).uppercase(java.util.Locale.US)
    }

    /** Why an hour or a day has no level, in words, for each reason the core gives. */
    fun reasonWords(reason: String?): String = when (reason) {
        "asleep" -> "Asleep"
        "not_worn" -> "Strap not worn"
        "no_readings" -> "Nothing from the strap yet"
        "not_enough_heart_rate" -> "Too little heart rate"
        "night_hours" -> "Night hours, no sleep recorded"
        "workout" -> "Workout"
        "post_workout_shadow" -> "Just after a workout"
        "gravity" -> "Moving"
        "not_yet" -> "This day has not begun"
        else -> "Not scored"
    }
}

// =============================================================================
// SM-19 — HEALTH MONITOR (DIRECTIONAL VITALS + SPO2 HONESTY + ILLNESS SIGNAL)
// =============================================================================

internal data class HealthMonitorUiModel(
    val selectedDate: LocalDate,
    val vitals: List<Vital>,
    val outOfRangeCount: Int,
    val inRangeOrFavorableCount: Int,
    val warmingUpBaselineNights: Int?,
    val spo2HonestyState: Spo2HonestyGuard.Spo2NightResult,
    val spo2Caption: String,
    val illnessResult: IllnessSignalEngine.Result?,
)

internal object HealthMonitorReducer {
    fun evaluate(
        selectedDate: LocalDate,
        days: List<DailyMetric>,
        vitals: List<Vital>,
        spo2ToggleEnabled: Boolean,
        hasRawSpo2Records: Boolean = false,
        userLoggedFeverOrSick: Boolean = false,
        confounderAlcohol: Boolean = false,
        confounderStress: Boolean = false,
        hcSpo2ByDay: Map<String, Double> = emptyMap(),
        temp: TemperatureUnit,
    ): HealthMonitorUiModel {
        val dayKey = selectedDate.toString()
        val eligible = days.filter { it.day <= dayKey }.sortedBy { it.day }
        val scoredVitals = vitals.filter { it.direction != VitalDirection.NO_DATA }
        val outOfRange = scoredVitals.count { it.direction == VitalDirection.ADVERSE }
        val inRangeOrFavorable = scoredVitals.count { it.direction.inRangeOrBetter }

        // Warmup detection (< 14 nights personal baseline on HRV/RHR)
        val personalCounts = vitals
            .filter { it.key in setOf("hrv", "rhr", "resp", "skin") && it.banding.basis == VitalBands.Basis.POPULATION }
            .map { it.banding.nights }
        val warmingUpNights = personalCounts.maxOrNull()?.takeIf { it < 14 }

        val todayRow = eligible.lastOrNull { it.day == dayKey }
        val resolvedSpo2 = GooseSpo2Data.resolveNightSpo2(selectedDate, eligible, hcSpo2ByDay)
        val csv = resolvedSpo2 as? GooseSpo2Data.ResolvedDaySpo2.WhoopCsv
        val hc = resolvedSpo2 as? GooseSpo2Data.ResolvedDaySpo2.HealthConnect
        val observed = todayRow?.takeIf { it.deviceId.endsWith("-noop") }?.spo2Pct
        val evidence = Spo2HonestyGuard.evaluateNight(
            strapSamples = emptyList(),
            spo2ToggleEnabled = spo2ToggleEnabled,
            importedCsvSpo2Pct = csv?.spo2Pct,
            importedCsvAgeDays = csv?.ageDays,
            healthConnectSpo2Pct = hc?.spo2Pct,
            healthConnectAgeDays = hc?.ageDays,
        )
        val spo2Result = if (evidence.state == Spo2HonestyGuard.Spo2NightState.ABSENT &&
            (hasRawSpo2Records || observed != null)) {
            evidence.copy(state = Spo2HonestyGuard.Spo2NightState.ZERO_VALID)
        } else evidence
        val spo2Caption = when (spo2Result.state) {
            Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED -> "Calibrated overnight SpO2"
            Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT -> {
                val age = spo2Result.ageDays
                if (age != null && age > 0) "Health Connect · ${age}d ago" else "Health Connect"
            }
            Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY -> {
                val age = spo2Result.ageDays
                if (age != null && age > 0) "WHOOP CSV · ${age}d ago" else "WHOOP CSV import"
            }
            Spo2HonestyGuard.Spo2NightState.TOGGLE_OFF -> "SpO2 disabled on strap"
            Spo2HonestyGuard.Spo2NightState.ZERO_VALID -> if (observed != null) "Observed daily SpO2" else "Low overnight signal"
            Spo2HonestyGuard.Spo2NightState.ABSENT -> "No overnight SpO2 · Connect Health Connect oximeter or WHOOP CSV"
        }

        // IllnessSignalEngine multi-signal early warning strictly as of selectedDate
        val illness = computeIllnessSignal(
            selectedRow = todayRow,
            historyBefore = eligible.filter { it.day < dayKey },
            alreadyUnwell = userLoggedFeverOrSick,
            alcohol = confounderAlcohol,
            stress = confounderStress,
            temp = temp,
        )

        return HealthMonitorUiModel(
            selectedDate = selectedDate,
            vitals = vitals,
            outOfRangeCount = outOfRange,
            inRangeOrFavorableCount = inRangeOrFavorable,
            warmingUpBaselineNights = warmingUpNights,
            spo2HonestyState = spo2Result,
            spo2Caption = spo2Caption,
            illnessResult = illness,
        )
    }

    private fun computeIllnessSignal(
        selectedRow: DailyMetric?,
        historyBefore: List<DailyMetric>,
        alreadyUnwell: Boolean,
        alcohol: Boolean,
        stress: Boolean,
        temp: TemperatureUnit,
    ): IllnessSignalEngine.Result? {
        if (selectedRow == null) return null
        val rhrState = Baselines.foldHistory(historyBefore.map { it.restingHr?.toDouble() }, Baselines.restingHRCfg)
        val hrvState = Baselines.foldHistory(
            historyBefore.map { it.avgHrv?.let(Baselines::hrvLn) },
            Baselines.hrvLnCfg,
            rejectHardOutliers = false,
        )
        val respState = Baselines.foldHistory(historyBefore.map { it.respRateBpm }, Baselines.respCfg)
        val tempState = Baselines.foldHistory(historyBefore.map { it.skinTempDevC }, VitalBands.skinTempDeviationCfg)
        val trusted = rhrState.trusted || hrvState.trusted
        if (!trusted) return null

        val rhrReading = selectedRow.restingHr?.toDouble()?.takeIf { rhrState.trusted }?.let { v ->
            IllnessSignalEngine.SignalReading(zIllnessward = Baselines.deviation(v, rhrState).z)
        }
        val hrvReading = selectedRow.avgHrv?.let(Baselines::hrvLn)?.takeIf { hrvState.trusted }?.let { lnV ->
            IllnessSignalEngine.SignalReading(zIllnessward = -Baselines.deviation(lnV, hrvState).z)
        }
        val respReading = selectedRow.respRateBpm?.takeIf { respState.trusted }?.let { v ->
            IllnessSignalEngine.SignalReading(zIllnessward = Baselines.deviation(v, respState).z)
        }
        val tempReading = selectedRow.skinTempDevC?.let { dev ->
            val z = if (tempState.trusted) Baselines.deviation(dev, tempState).z else dev / 0.3
            IllnessSignalEngine.SignalReading(zIllnessward = z)
        }
        val labels = buildMap {
            selectedRow.restingHr?.let { put("restingHR", "RHR $it bpm") }
            selectedRow.avgHrv?.let { put("hrv", "HRV ${it.roundToInt()} ms") }
            selectedRow.respRateBpm?.let { put("respiration", String.format(Locale.US, "Resp %.1f rpm", it)) }
            selectedRow.skinTempDevC?.let { put("skinTemp", "Temp ${GooseMetricKey.SkinTemp.formatValue(it, system = UnitSystem.METRIC, temp = temp)}") }
        }
        return IllnessSignalEngine.evaluate(
            inputs = IllnessSignalEngine.Inputs(
                restingHR = rhrReading,
                skinTemp = tempReading,
                hrv = hrvReading,
                respiration = respReading,
            ),
            context = IllnessSignalEngine.Context(
                alcohol = alcohol,
                stress = stress,
                alreadyUnwell = alreadyUnwell,
                baselineTrusted = true,
            ),
            firedLabels = labels,
        )
    }
}
