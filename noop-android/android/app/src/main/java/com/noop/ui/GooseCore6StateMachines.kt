package com.noop.ui

import com.noop.analytics.Baselines
import com.noop.analytics.DaytimeStress
import com.noop.analytics.IllnessSignalEngine
import com.noop.analytics.VitalBands
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.analytics.ChargeFlags
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReason
import com.noop.core.CoreChargeDrivers
import com.noop.core.CoreRead
import com.noop.core.CoreStress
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
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure, Compose-free state machines and chart geometry helpers for Goose Core-6 (`SM-16..SM-20`).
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
     * Resolves `SM-17` strictly from SwiftCore's canonical `CoreRead.Day`, optional
     * `CoreChargeDrivers.Output`, and optional W5.4 `CoreChargeProvenance.Output`.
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
        day: CoreRead.Day?,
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
                tier = GooseLogic.recoveryTier(score),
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
                ChargeReason.HRV_MISSING -> RecoveryUiState.Unscored(UnscoredRecoveryReason.HRV_MISSING)
                ChargeReason.RHR_MISSING -> RecoveryUiState.Unscored(UnscoredRecoveryReason.RHR_MISSING)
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

/**
 * Pure Goose stage totals summary over a [CoreRead.Night].
 */
data class GooseSleepSummary(
    val asleepMin: Double,
    val inBedMin: Double,
    val minutesByStage: Map<String, Double>,
) {
    companion object {
        fun of(night: CoreRead.Night): GooseSleepSummary {
            val byStage = linkedMapOf("wake" to 0.0, "light" to 0.0, "deep" to 0.0, "rem" to 0.0, "unknown" to 0.0)
            if (night.minutes != null) {
                night.minutes.forEach { (k, v) ->
                    val key = when (k.trim().lowercase()) {
                        "awake", "wake" -> "wake"
                        "light" -> "light"
                        "deep", "sws" -> "deep"
                        "rem" -> "rem"
                        else -> "unknown"
                    }
                    byStage[key] = (byStage[key] ?: 0.0) + v.coerceAtLeast(0.0)
                }
                // The legacy minutes DTO has no unknown bucket; recover only that bucket from timed stages.
                byStage["unknown"] = night.stages.sumOf { stage ->
                    if (resolveHypnogramStage(stage.stage) == HypnogramStage.UNKNOWN) {
                        (stage.end - stage.start).coerceAtLeast(0L) / 60.0
                    } else 0.0
                }
            } else if (night.stages.isNotEmpty()) {
                night.stages.forEach { st ->
                    val mins = (st.end - st.start).coerceAtLeast(0L) / 60.0
                    val key = when (resolveHypnogramStage(st.stage)) {
                        HypnogramStage.WAKE -> "wake"
                        HypnogramStage.REM -> "rem"
                        HypnogramStage.LIGHT -> "light"
                        HypnogramStage.DEEP -> "deep"
                        HypnogramStage.ASLEEP -> "asleep"
                        HypnogramStage.UNKNOWN -> "unknown"
                    }
                    byStage[key] = (byStage[key] ?: 0.0) + mins
                }
            }
            val asleep = (byStage["light"] ?: 0.0) + (byStage["deep"] ?: 0.0) + (byStage["rem"] ?: 0.0) + (byStage["asleep"] ?: 0.0)
            val spanMin = ((night.endTs - night.startTs).coerceAtLeast(0L)) / 60.0
            val sumAll = byStage.values.sum()
            val inBed = if (spanMin > 0.0) spanMin else sumAll
            return GooseSleepSummary(
                asleepMin = asleep,
                inBedMin = inBed,
                minutesByStage = byStage,
            )
        }
    }
}

sealed interface SleepUiState {
    data object Loading : SleepUiState
    data class Settling(
        val date: LocalDate,
        val message: String = "Syncing overnight sleep",
    ) : SleepUiState
    data class Unworn(val date: LocalDate) : SleepUiState
    data class Scored(
        val date: LocalDate,
        val day: CoreRead.Day?,
        val night: CoreRead.Night?,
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
        day: CoreRead.Day?,
        night: CoreRead.Night?,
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
     * Splits time-ordered [CoreRead.HeartPoint] samples into contiguous polyline segments separated
     * wherever `next.ts - prev.ts > maxGapSec` (default `900s` = 15 min off-wrist gap).
     */
    fun splitHeartRateByGaps(
        points: List<CoreRead.HeartPoint>,
        maxGapSec: Long = OFF_WRIST_GAP_SEC,
    ): List<List<CoreRead.HeartPoint>> {
        if (points.isEmpty()) return emptyList()
        val sorted = points.sortedBy { it.ts }
        val segments = ArrayList<MutableList<CoreRead.HeartPoint>>()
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
        points: List<CoreRead.HeartPoint>,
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
        val day: CoreStress.Day,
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
        stressDay: CoreStress.Day?,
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
        "motion" -> "ACTIVITY · MASKED"
        else -> "WORKOUT · MASKED"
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
        val inRangeOrFavorable = scoredVitals.count {
            it.direction == VitalDirection.IN_RANGE || it.direction == VitalDirection.FAVORABLE
        }

        // Warmup detection (< 14 nights personal baseline on HRV/RHR)
        val personalCounts = vitals
            .filter { it.key in setOf("hrv", "rhr", "resp", "skin") && it.banding.basis == VitalBands.Basis.POPULATION }
            .map { it.banding.nights }
        val warmingUpNights = personalCounts.maxOrNull()?.takeIf { it < 14 }

        // SpO2 6-state honesty guard (distinguishing Health Connect `HC` from WHOOP CSV `CSV`)
        val todayRow = eligible.lastOrNull { it.day == dayKey }
        val carryCutoffKey = selectedDate.minusDays(7).toString()
        val freshestHcEntry = hcSpo2ByDay.entries
            .filter { (d, v) -> d in carryCutoffKey..dayKey && v.isFinite() && v in 50.0..100.0 }
            .maxByOrNull { it.key }
        val hcAgeDays = freshestHcEntry?.let { entry ->
            runCatching {
                ChronoUnit.DAYS.between(LocalDate.parse(entry.key), selectedDate).toInt().coerceAtLeast(0)
            }.getOrNull()
        }

        // Exclude days whose non-noop spo2Pct was actually backfilled or superseded by valid Health Connect
        val freshestCsvRow = eligible.asReversed().firstOrNull { row ->
            val csvPct = row.spo2Pct
            val validHcOnDay = hcSpo2ByDay[row.day]?.let { it.isFinite() && it in 50.0..100.0 } == true
            csvPct != null &&
                csvPct.isFinite() &&
                csvPct in 50.0..100.0 &&
                !row.deviceId.endsWith("-noop") &&
                row.deviceId != GooseSpo2Data.HC_DEVICE_ID &&
                !validHcOnDay
        }
        val csvAgeDays = freshestCsvRow?.let { row ->
            runCatching {
                ChronoUnit.DAYS.between(LocalDate.parse(row.day), selectedDate).toInt().coerceAtLeast(0)
            }.getOrNull()
        }
        val preferHc = freshestHcEntry != null && (freshestCsvRow == null || freshestHcEntry.key >= freshestCsvRow.day)
        val observed = todayRow?.takeIf { it.deviceId.endsWith("-noop") }?.spo2Pct
        val allowImportedFallback = observed == null
        val evidence = Spo2HonestyGuard.evaluateNight(
            strapSamples = emptyList(),
            spo2ToggleEnabled = spo2ToggleEnabled,
            importedCsvSpo2Pct = if (allowImportedFallback && !preferHc && freshestCsvRow != null) freshestCsvRow.spo2Pct else null,
            importedCsvAgeDays = if (allowImportedFallback && !preferHc && freshestCsvRow != null) csvAgeDays else null,
            healthConnectSpo2Pct = if (allowImportedFallback && preferHc) freshestHcEntry?.value else null,
            healthConnectAgeDays = if (allowImportedFallback && preferHc) hcAgeDays else null,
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

// =============================================================================
// SM-20 — JOURNAL IMPACT PRESENTATION REDUCER (RANKED >=10 vs BUILDING 1..9)
// =============================================================================

sealed interface JournalImpactItemUi {
    val canonical: String
    val displayName: String
    val outcome: String

    data class ImpactRanked(
        override val canonical: String,
        override val displayName: String,
        override val outcome: String,
        val effectDelta: Double,
        val ciLow: Double,
        val ciHigh: Double,
        val excludesZero: Boolean,
        val fdrSignificant: Boolean,
        val nYes: Int,
        val nNo: Int,
        val lagLabel: String,
        val isPositiveForOutcome: Boolean,
        val balanceBadge: String? = null,
        val correction: String? = null,
    ) : JournalImpactItemUi

    /** Silent progress state for `min(nYes, nNo) in 1..9`: zero delta, zero CI, zero prose. */
    data class ImpactBuilding(
        override val canonical: String,
        override val displayName: String,
        override val outcome: String,
        val minGroupCount: Int,
        val target: Int = 10,
    ) : JournalImpactItemUi
}

object JournalImpactUiReducer {
    fun correction(row: JournalImpactRow): String? = row.adjustedP?.let { adjusted ->
        val verdict = if (row.byRejected) "passes" else "does not pass"
        val value = String.format(java.util.Locale.US, "%.3g", adjusted)
        "Multiple-check correction $verdict · adjusted p = $value"
    }

    fun balanceBadge(row: JournalImpactRow): String? {
        val driver = row.balance.driver ?: return null
        val direction = if (driver.smd!! > 0) "higher" else "lower"
        return "Yes days had $direction ${driver.covariate.label} · observational"
    }

    fun lagLabel(lagDays: Int): String = when (lagDays) {
        0 -> "same day"
        1 -> "next morning"
        else -> "+${lagDays}d lag"
    }

    /** Whether a positive numeric delta is physiologically favorable for [outcome]. */
    fun isPositiveFavorable(outcome: String, delta: Double): Boolean {
        val lower = outcome.lowercase()
        val lowerIsBetter = lower.contains("rhr") || lower.contains("resting")
        return if (lowerIsBetter) delta < 0.0 else delta > 0.0
    }

    fun mapRows(rows: List<JournalImpactRow>): List<JournalImpactItemUi> = rows.mapNotNull { row ->
        val minN = minOf(row.nYes, row.nNo)
        when (row.status) {
            is JournalImpactStatus.Ranked -> {
                val delta = row.effectDelta ?: return@mapNotNull null
                val lo = row.ciLow ?: return@mapNotNull null
                val hi = row.ciHigh ?: return@mapNotNull null
                if (minN < 10) return@mapNotNull null
                JournalImpactItemUi.ImpactRanked(
                    canonical = row.canonical,
                    displayName = row.displayName,
                    outcome = row.outcome,
                    effectDelta = delta,
                    ciLow = lo,
                    ciHigh = hi,
                    excludesZero = row.excludesZero,
                    fdrSignificant = row.fdrSignificant,
                    nYes = row.nYes,
                    nNo = row.nNo,
                    lagLabel = lagLabel(row.lagDays),
                    balanceBadge = balanceBadge(row),
                    correction = correction(row),
                    isPositiveForOutcome = isPositiveFavorable(row.outcome, delta),
                )
            }
            is JournalImpactStatus.Building -> {
                if (minN <= 0) return@mapNotNull null
                JournalImpactItemUi.ImpactBuilding(
                    canonical = row.canonical,
                    displayName = row.displayName,
                    outcome = row.outcome,
                    minGroupCount = minN.coerceIn(1, 9),
                    target = 10,
                )
            }
        }
    }
}
