package com.noop.biohack

import android.content.Context
import com.noop.NoopApplication
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.DoseWikiCatalogParser
import com.noop.biohack.pk.FoodLogEntryInput
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkBiometricOverlaySummary
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.PkDoseInput
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkEthanolModel
import com.noop.biohack.pk.PkForecast
import com.noop.biohack.pk.PkForecastTail
import com.noop.biohack.pk.PkMultiCompoundChartData
import com.noop.biohack.pk.PkOverlapNote
import com.noop.biohack.pk.PkOverlapNotes
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSimilarDayMatch
import com.noop.biohack.pk.PkSimilarDayMatcher
import com.noop.biohack.pk.PkSteadyState
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreBody
import com.noop.core.CoreDailyRows
import com.noop.core.CoreFood
import com.noop.core.CoreJournal
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreSleepSessions
import com.noop.core.CoreStress
import com.noop.core.CoreWorkoutRows
import com.noop.prefs.ProfileStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/**
 * Nocturnal sleep + RHR nadir context paired with `CoreFood` / `MetabolicDayLog` meal timing.
 */
data class PkNocturnalNadirContext(
    val sleepStartEpochSec: Long?,
    val sleepEndEpochSec: Long?,
    val rhrNadirOffsetHours: Double?,
    val nadirDelayed: Boolean?,
    val lastMealEpochSec: Long?,
    val mealTimingSource: MealTimingSource?,
    val mealTimingAssessment: MealTimingAssessment?,
)

/**
 * Complete off-main 24-hour pharmacokinetics snapshot consumed by Layer B PK instruments.
 */
data class Pk24hSnapshot(
    val day: LocalDate,
    val windowStartEpochSec: Long,
    val windowEndEpochSec: Long,
    val bodyContext: PkBodyContext,
    val mealEpochsSec: List<Long>,
    val allCompounds: List<PkCompoundSpec>,
    val overrides: Map<String, PkCompoundOverride>,
    val activeSchedules: List<DoseSchedule>,
    val todayDoses: List<DoseEvent>,
    val lookbackDoses: List<DoseEvent>,
    val curvesByCompoundId: Map<String, PkCurveResult>,
    val multiCompoundChart: PkMultiCompoundChartData,
    val caffeineBedtime: CaffeineBatemanAssessment?,
    val nocturnalNadir: PkNocturnalNadirContext,
    val doseInputsByCompoundId: Map<String, List<PkDoseInput>> = emptyMap(),
    val plannedBedtimeEpochSec: Long? = null,
)

/**
 * Complete off-main 30d/90d longitudinal accumulation & WHOOP MG biometric overlay snapshot.
 */
data class PkOverlaySnapshot(
    val compound: PkCompoundSpec,
    val windowStartDayIso: String,
    val windowEndDayIso: String,
    val windowDays: Int,
    val lookbackStartEpochSec: Long,
    val confirmedDoses: List<DoseEvent>,
    val overlay: PkBiometricOverlaySummary,
    val forecastTail: PkForecastTail?,
    val activeSchedule: DoseSchedule?,
    val saturationTimeline: PkCurveResult.SaturationTimeline? = null,
    val nonKineticResult: PkCurveResult.NonKinetic? = null,
    val linkedBiomarkerReading: BiomarkerReading? = null,
)

/**
 * Canonical factual context / confounder tag codes shared across Dose Detail, Pre-Sleep,
 * Recovery, Sleep, and Multi-Week Trends ("Also that day"). Strictly factual — zero causal claims.
 */
object PkDayContextTag {
    const val LATE_MEAL = "LATE_MEAL"
    const val ALCOHOL = "ALCOHOL"
    const val HIGH_STRAIN = "HIGH_STRAIN"
    const val SICK = "SICK"

    fun displayLabel(tag: String): String = when (tag.uppercase(Locale.US)) {
        LATE_MEAL -> "Late meal"
        ALCOHOL -> "Alcohol"
        HIGH_STRAIN -> "High strain"
        SICK -> "Rest mode"
        else -> tag.replace('_', ' ').lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }
    }
}

/**
 * Neutral daily wearable summary bridged from `CoreRead.day` / `CoreDailyRows.rows`.
 */
data class PkDaySummaryRaw(
    val dayIso: String,
    val sleepPerfPct: Double? = null,
    val asleepMinutes: Double? = null,
    val deepMinutes: Double? = null,
    val remMinutes: Double? = null,
    val restingHrBpm: Double? = null,
    val hrvMs: Double? = null,
    val recoveryPct: Double? = null,
    val dayStrain: Double? = null,
    val feverFlagged: Boolean = false,
)

/**
 * Neutral workout summary bridged from `CoreWorkoutRows.rows` for active-window overlap display.
 */
data class PkWorkoutSummaryRaw(
    val id: String,
    val sport: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val strain: Double? = null,
    val avgHr: Int? = null,
    val maxHr: Int? = null,
    val record: com.noop.data.WorkoutRow? = null,
)

/**
 * Active compound load evaluated across a bounded time window (`[startEpochSec, endEpochSec]`),
 * consumed by Workout Detail (`ACTIVE DURING SESSION`), Sleep (`ACTIVE OVERNIGHT`), and Recovery.
 */
data class PkActiveCompoundWindowItem(
    val compoundId: String,
    val compoundName: String,
    val displayUnit: DoseUnit?,
    val unitLabel: String,
    val primaryDoseId: String,
    val primaryDoseTakenAtEpochSec: Long,
    val primaryDoseAmount: Double,
    val primaryDoseUnit: DoseUnit,
    val isKinetic: Boolean,
    val isEthanol: Boolean,
    val isPhaseEnvelope: Boolean,
    val isLongActingWeekly: Boolean,
    val postDoseDay: Int?,
    val isRibbonCollapsed: Boolean,
    val provenanceTier: PkProvenanceTier,
    val halfLifeRangeHours: ClosedFloatingPointRange<Double>?,
    val startLow: Double,
    val startNominal: Double,
    val startHigh: Double,
    val peakLow: Double,
    val peakNominal: Double,
    val peakHigh: Double,
    val peakEpochSec: Long,
    val endLow: Double,
    val endNominal: Double,
    val endHigh: Double,
    val curve: PkCurveResult,
    val disclaimer: String? = null,
)

/**
 * Snapshot of compounds active during a workout or bounded session window.
 */
data class PkActiveWindowSnapshot(
    val windowStartEpochSec: Long,
    val windowEndEpochSec: Long,
    val chartStartEpochSec: Long,
    val chartEndEpochSec: Long,
    val activeCompounds: List<PkActiveCompoundWindowItem>,
    val useNormalizedPercentOfPeak: Boolean,
)

/**
 * Calm weekly depot status for long-acting compounds (`t½ > 24h`, e.g., Semaglutide/Tirzepatide)
 * surfaced on Hours surfaces without fake intraday waves.
 */
data class PkWeeklyDepotStatus(
    val compoundId: String,
    val compoundName: String,
    val primaryDoseId: String,
    val lastDoseAmount: Double,
    val lastDoseUnit: DoseUnit,
    val postDoseDay: Int,
    val isPeakWindow: Boolean,
    val estimatedLow: Double,
    val estimatedNominal: Double,
    val estimatedHigh: Double,
    val displayUnit: DoseUnit,
)

/**
 * Pre-sleep & overnight pharmacokinetic context strictly anchored to `[nightStartEpochSec, nightEndEpochSec]`,
 * consumed by `GooseRecoveryDetailScreen` (`LAST NIGHT'S ACTIVE LOAD`) and `GooseSleepScreen` (`ACTIVE OVERNIGHT`).
 */
data class PkPreSleepContextSnapshot(
    val day: LocalDate,
    val priorEveningDay: LocalDate,
    val nightStartEpochSec: Long,
    val nightEndEpochSec: Long,
    val activeCompounds: List<PkActiveCompoundWindowItem>,
    val ethanolAtSleepOnsetLowGdL: Double? = null,
    val ethanolAtSleepOnsetNominalGdL: Double? = null,
    val ethanolAtSleepOnsetHighGdL: Double? = null,
    val ethanolClearedFastEpochSec: Long? = null,
    val ethanolClearedNominalEpochSec: Long? = null,
    val ethanolClearedSlowEpochSec: Long? = null,
    val ethanolActiveDuringSleep: Boolean = false,
    val ethanolDisclaimer: String? = null,
    val weeklyDepots: List<PkWeeklyDepotStatus> = emptyList(),
    val lastMealEpochSec: Long? = null,
    val lastMealToBedMinutes: Long? = null,
    val isLateMeal: Boolean = false,
    val rhrNadirOffsetHours: Double? = null,
    val contextTags: Set<String> = emptySet(),
    /** Doses taken after sleep onset and before wake: listed as taken during the night, never as bedtime load. */
    val nightDoses: List<DoseEvent> = emptyList(),
    /** Bedtime load: only doses at or before onset, read at onset. [activeCompounds] keeps every dose for the curves. */
    val bedtimeLoad: List<PkActiveCompoundWindowItem> = emptyList(),
)

/**
 * That-night wearable & pharmacokinetic summary attached to [PkDoseActivityDetailSnapshot].
 */
data class PkDoseNightContext(
    val sleepStartEpochSec: Long? = null,
    val sleepEndEpochSec: Long? = null,
    val sleepPerfPct: Double? = null,
    val asleepMinutes: Double? = null,
    val deepMinutes: Double? = null,
    val remMinutes: Double? = null,
    val restingHrBpm: Double? = null,
    val hrvMs: Double? = null,
    val recoveryPct: Double? = null,
    val rhrNadirOffsetHours: Double? = null,
    val lastMealEpochSec: Long? = null,
    val lastMealToBedMinutes: Long? = null,
    val estimatedAtSleepOnsetLow: Double? = null,
    val estimatedAtSleepOnsetNominal: Double? = null,
    val estimatedAtSleepOnsetHigh: Double? = null,
    val estimatedAtSleepOnsetUnitLabel: String? = null,
    val ethanolClearedFastEpochSec: Long? = null,
    val ethanolClearedNominalEpochSec: Long? = null,
    val ethanolClearedSlowEpochSec: Long? = null,
    val contextTags: Set<String> = emptySet(),
    /** The night's name: its local wake date in the loader's zone ([com.noop.biohack.pk.DoseNight]). */
    val wakeDate: LocalDate? = null,
    /** Where [sleepStartEpochSec] and the at-onset estimate came from; null when nothing was known. */
    val onsetSource: com.noop.biohack.pk.DoseNightOnsetSource? = null,
)

/**
 * Complete off-main Dose Activity Detail snapshot consumed by `GoosePkDoseDetailScreen`.
 */
data class PkDoseActivityDetailSnapshot(
    val dose: DoseEvent,
    val compound: PkCompoundSpec,
    val isLongActingWeekly: Boolean,
    val windowStartEpochSec: Long,
    val windowEndEpochSec: Long,
    val activeWindowStartEpochSec: Long,
    val activeWindowEndEpochSec: Long,
    val curve: PkCurveResult,
    val mealEpochsSec: List<Long>,
    val sessionNotes: List<DoseSessionNote>,
    val activeWorkouts: List<PkWorkoutSummaryRaw>,
    val activeWindowMeanHrBpm: Double?,
    val activeWindowPeakHrBpm: Double?,
    val daytimeStressMean: Double?,
    val thatNight: PkDoseNightContext,
    val thisDayOutcome: PkDayBodyOutcome,
    val similarDays: List<PkSimilarDayMatch>,
    val disclaimer: String? = null,
    val impactWithOutcomes: List<PkDayBodyOutcome> = listOf(thisDayOutcome) + similarDays.map { it.outcome },
)

enum class PkStepMarkerKind {
    PROTOCOL_START,
    DOSE_STEP_UP,
    DOSE_STEP_DOWN,
}

/**
 * Multi-week titration step or protocol start marker for Weeks-timescale biometric charts
 * (`GooseMetricDrilldownScreen`, `GooseTrendsHealthScreen`, `GooseRecoveryTrendPanels`).
 */
data class PkStepMarker(
    val dayIso: String,
    val epochSec: Long,
    val compoundId: String,
    val compoundName: String,
    val shortLabel: String,
    val detailLabel: String,
    val kind: PkStepMarkerKind,
    val isWarning: Boolean = false,
    val previousDoseAmount: Double? = null,
    val newDoseAmount: Double,
    val doseUnit: DoseUnit,
)

/**
 * Multi-week step markers and per-day factual context tags (Weeks timescale — zero hourly spikes).
 */
data class PkMultiWeekStepMarkersSnapshot(
    val windowStartDayIso: String,
    val windowEndDayIso: String,
    val windowDays: Int,
    val markers: List<PkStepMarker>,
    val dayContextTagsByIso: Map<String, Set<String>>,
    val activeRegimenSummaryByDayIso: Map<String, String>,
    val hasMultiWeekRegimen: Boolean,
)

/**
 * One due daily or weekly schedule slot ready for 1-tap atomic confirmation (`PkPendingScheduleStrip`).
 */
data class PkPendingScheduleItem(
    val scheduleId: String,
    val slotKey: String,
    val compoundId: String,
    val compoundName: String,
    val doseQuantity: DoseQuantity,
    val scheduledEpochSec: Long,
    val stepIndex: Int,
    val stepLabel: String,
    val isWeeklyOrMultiDay: Boolean,
    val route: Route,
    val formulation: Formulation,
    val halfLifeHours: Double,
) {
    fun toConfirmDoseEvent(
        takenAtEpochSec: Long = scheduledEpochSec,
        zone: ZoneId = ZoneId.systemDefault(),
    ): DoseEvent {
        val canonicalMg = if (doseQuantity.family == UnitFamily.MASS) doseQuantity.toCanonical() else 0.0
        return DoseEvent(
            id = slotKey,
            compoundId = compoundId,
            compoundName = compoundName,
            doseMg = canonicalMg,
            takenAtEpochSec = takenAtEpochSec,
            halfLifeHours = halfLifeHours,
            doseAmount = doseQuantity.amount,
            doseUnit = doseQuantity.unit,
            route = route,
            formulation = formulation,
            scheduleId = scheduleId,
            note = stepLabel,
            sourceKind = DoseSourceKind.SCHEDULE,
            externalRefId = slotKey,
            userModified = false,
            utcOffsetSeconds = captureOffsetSeconds(takenAtEpochSec, zone),
        )
    }

    fun toConfirmation(
        takenAtEpochSec: Long = scheduledEpochSec,
        zone: ZoneId = ZoneId.systemDefault(),
    ): ScheduledDoseConfirmation =
        ScheduledDoseConfirmation(
            scheduleId = scheduleId,
            slotKey = slotKey,
            doseEvent = toConfirmDoseEvent(takenAtEpochSec, zone),
        )
}

/**
 * Blocking local-only telemetry boundary read strictly inside `Dispatchers.IO` by [PkSnapshotLoader].
 * Abstracted for deterministic JVM testing without JNI or Android framework coupling.
 */
interface PkTelemetrySource {
    /** Reads wearer weight (preferring latest `CoreBody` weigh-in, falling back to `ProfileStore`) and sex. */
    fun readBodyContext(): PkBodyContext

    /** Reads logged meal epoch seconds across the requested ISO day keys (`YYYY-MM-DD`). */
    fun readMealEpochsForDays(dayKeys: List<String>): List<Long>

    /** Reads daily biometric series (`RestingHr` or `Hrv`) over `[fromDayIso, toDayIso]` inclusive. */
    fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double>

    /** Reads the primary night sleep window `(startTs, endTs)` and nocturnal HR `(epochSec, bpm)` samples for [day]. */
    fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw?

    /**
     * Reads raw `CoreFood` entries for [dayKey] (`YYYY-MM-DD`) for 0-tap Food->PK reconciliation.
     * Returns `null` when `CoreFood` is unavailable so offline/test callers never treat missing core
     * as deleted meals; returns an empty list when the day was read cleanly and has 0 food entries.
     */
    fun readFoodEntriesForDay(dayKey: String): List<FoodLogEntryInput>? = null

    /**
     * Combined single-read `CoreFood` snapshot for [dayKey] returning both reconcilable entries and
     * meal epoch timestamps from one JNI/SQLite call. Returns `null` when unsupported or unavailable,
     * falling back to [readFoodEntriesForDay] + [readMealEpochsForDays].
     */
    fun readFoodDaySnapshot(dayKey: String): PkFoodDaySnapshot? = null

    /**
     * Optional revision token for memoizing Food -> PK reconciliation across repeated read passes
     * on the same core revision. Returns `null` by default (never skips reconciliation in unit tests).
     */
    fun foodReconcileRevisionToken(): String? = null

    /** Reads single-day summary from `CoreRead.day(dayIso)`, or null if unavailable. */
    fun readDaySummary(dayIso: String): PkDaySummaryRaw? = null

    /** Reads merged daily summaries across `[fromDayIso, toDayIso]` inclusive (180-day lookback). */
    fun readDailySummaries(fromDayIso: String, toDayIso: String): Map<String, PkDaySummaryRaw> = emptyMap()

    /** Reads recorded workouts overlapping `[startEpochSec, endEpochSec]`. */
    fun readWorkoutsInWindow(startEpochSec: Long, endEpochSec: Long): List<PkWorkoutSummaryRaw> = emptyList()

    /** Reads 5-min heart-rate samples `(epochSec, bpm)` over `[startEpochSec, endEpochSec]`. */
    fun readHeartRateWindow(startEpochSec: Long, endEpochSec: Long): List<Pair<Long, Double>> = emptyList()

    /** Reads waking daytime stress mean for [dayIso], or null if unavailable. */
    fun readDaytimeStressMean(dayIso: String): Double? = null

    /** Reads factual day context tags (`LATE_MEAL`, `ALCOHOL`, `SICK`) from `CoreJournal` across `[fromDayIso, toDayIso]`. */
    fun readJournalConfounders(fromDayIso: String, toDayIso: String): Map<String, Set<String>> = emptyMap()
}

data class PkFoodDaySnapshot(
    val entries: List<FoodLogEntryInput>,
    val mealEpochsSec: List<Long>,
)

data class PkNocturnalSleepRaw(
    val sleepStartEpochSec: Long,
    val sleepEndEpochSec: Long,
    val hrPoints: List<Pair<Long, Double>>,
)

/**
 * Default offline Android implementation of [PkTelemetrySource] backed by `ProfileStore`, `CoreBody`,
 * `CoreFood`, `CoreRead`, and `CoreSleepSessions`. Every method is blocking and MUST only be invoked
 * from a worker dispatcher (`Dispatchers.IO`).
 */
class AndroidPkTelemetrySource(context: Context) : PkTelemetrySource {
    private val appContext = context.applicationContext

    private fun ensureCoreOpen(): Boolean = try {
        CoreRead.open(appContext)
        true
    } catch (_: Exception) {
        false
    }

    override fun readBodyContext(): PkBodyContext {
        val profile = try {
            ProfileStore.from(appContext)
        } catch (_: Exception) {
            null
        }
        val profileWeight = profile?.weightKg?.takeIf { it.isFinite() && it > 0.0 }
        val profileSex = profile?.sex?.takeIf { it.isNotBlank() } ?: "unspecified"
        val manualWeightOverride = profile?.manualWeightOverride == true
        val coreWeight = if (!manualWeightOverride && ensureCoreOpen()) {
            try {
                val snap = CoreBody.snapshot(appContext, days = 90, comparisonDays = 30)
                val latestWeighIn = snap?.weighIns?.maxByOrNull { it.takenAt ?: 0L }?.value
                val latestDayWeight = snap?.weight?.maxByOrNull { it.day }?.value
                (latestWeighIn ?: latestDayWeight)?.takeIf { it.isFinite() && it > 0.0 }
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        val effectiveWeight = if (manualWeightOverride && profileWeight != null) {
            profileWeight
        } else {
            coreWeight ?: profileWeight ?: 75.0
        }
        return PkBodyContext(
            weightKg = effectiveWeight,
            sex = profileSex,
        )
    }

    override fun foodReconcileRevisionToken(): String =
        "${CoreReaderState.readerScopeToken()}:${CoreReaderState.dataRevision.value}:${CoreFood.writeRevision}"

    override fun readFoodDaySnapshot(dayKey: String): PkFoodDaySnapshot? {
        if (!ensureCoreOpen() || dayKey.isBlank()) return null
        val foodDay = try {
            CoreFood.day(dayKey)
        } catch (_: Exception) {
            null
        } ?: return null
        val entries = foodDay.meals
            .flatMap { it.entries }
            .mapNotNull(PkFoodSyncEngine::toFoodLogEntryInput)
        val epochs = buildList {
            for (meal in foodDay.meals) {
                val entryLatest = meal.entries.mapNotNull { it.loggedAt.takeIf { ts -> ts > 0L } }.maxOrNull()
                val mealTs = entryLatest ?: meal.start.takeIf { it > 0L }
                if (mealTs != null) add(mealTs)
            }
        }.distinct().sorted()
        return PkFoodDaySnapshot(entries = entries, mealEpochsSec = epochs)
    }

    override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> {
        if (!ensureCoreOpen() || dayKeys.isEmpty()) return emptyList()
        val epochs = mutableListOf<Long>()
        for (dayKey in dayKeys) {
            readFoodDaySnapshot(dayKey)?.mealEpochsSec?.let(epochs::addAll)
        }
        return epochs.distinct().sorted()
    }

    override fun readDailySeries(
        metric: CoreRead.Metric,
        fromDayIso: String,
        toDayIso: String,
    ): Map<String, Double> {
        if (!ensureCoreOpen()) return emptyMap()
        return try {
            CoreRead.series(metric, fromDayIso, toDayIso)
                .asSequence()
                .filter { it.value.isFinite() }
                .associate { it.day to it.value }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? {
        if (!ensureCoreOpen()) return null
        val windowStart = day.atTime(18, 0).atZone(zone).toEpochSecond()
        val windowEnd = day.plusDays(1).atTime(14, 0).atZone(zone).toEpochSecond()
        val deviceId = (appContext as? NoopApplication)?.activeDeviceId.orEmpty()
        val sessions = try {
            CoreSleepSessions.union(
                computed = true,
                from = windowStart,
                to = windowEnd,
                limit = 8,
                deviceId = deviceId,
            ).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        // Select the longest night sleep block ending in the morning window of [day + 1].
        val mainSleep = sessions
            .filter { it.endTs > it.startTs }
            .maxByOrNull { it.endTs - it.startTs }
            ?: return null
        val hrPoints = try {
            CoreRead.heartRate(mainSleep.startTs, mainSleep.endTs).map { it.ts to it.bpm }
        } catch (_: Exception) {
            emptyList()
        }
        return PkNocturnalSleepRaw(
            sleepStartEpochSec = mainSleep.startTs,
            sleepEndEpochSec = mainSleep.endTs,
            hrPoints = hrPoints,
        )
    }

    override fun readFoodEntriesForDay(dayKey: String): List<FoodLogEntryInput>? =
        readFoodDaySnapshot(dayKey)?.entries

    override fun readDaySummary(dayIso: String): PkDaySummaryRaw? {
        if (!ensureCoreOpen() || dayIso.isBlank()) return null
        val day = try {
            CoreRead.day(dayIso)
        } catch (_: Exception) {
            null
        } ?: return null
        return PkDaySummaryRaw(
            dayIso = day.day,
            sleepPerfPct = day.rest,
            asleepMinutes = day.sleepMinutes,
            deepMinutes = day.deepMinutes,
            remMinutes = day.remMinutes,
            restingHrBpm = day.restingHr?.toDouble(),
            hrvMs = day.hrv,
            recoveryPct = day.charge,
            dayStrain = day.effort,
            feverFlagged = day.feverFlagged,
        )
    }

    override fun readDailySummaries(fromDayIso: String, toDayIso: String): Map<String, PkDaySummaryRaw> {
        if (!ensureCoreOpen() || fromDayIso.isBlank() || toDayIso.isBlank()) return emptyMap()
        val deviceId = (appContext as? NoopApplication)?.activeDeviceId.orEmpty()
        val rows = try {
            CoreDailyRows.rows(fromDayIso, toDayIso, deviceId).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        return rows.associate { m ->
            m.day to PkDaySummaryRaw(
                dayIso = m.day,
                sleepPerfPct = null,
                asleepMinutes = m.totalSleepMin,
                deepMinutes = m.deepMin,
                remMinutes = m.remMin,
                restingHrBpm = m.restingHr?.toDouble(),
                hrvMs = m.avgHrv,
                recoveryPct = m.recovery,
                dayStrain = m.strain,
                feverFlagged = false,
            )
        }
    }

    override fun readWorkoutsInWindow(startEpochSec: Long, endEpochSec: Long): List<PkWorkoutSummaryRaw> {
        if (!ensureCoreOpen() || endEpochSec < startEpochSec) return emptyList()
        val startDate = Instant.ofEpochSecond(startEpochSec).atZone(ZoneId.systemDefault()).toLocalDate()
        val daysBack = ChronoUnit.DAYS.between(startDate, LocalDate.now()).toInt().coerceAtLeast(1) + 7
        val spanDays = daysBack.coerceIn(30, 365)
        val rows = try {
            CoreWorkoutRows.rows(days = spanDays, dismissedWorkouts = emptyList()).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        return rows
            .asSequence()
            .filter { w -> w.startTs <= endEpochSec && w.endTs >= startEpochSec }
            .sortedBy { it.startTs }
            .map { w ->
                PkWorkoutSummaryRaw(
                    id = "workout:${w.deviceId}:${w.startTs}:${w.sport}",
                    sport = w.sport,
                    startEpochSec = w.startTs,
                    endEpochSec = w.endTs,
                    strain = w.strain,
                    avgHr = w.avgHr,
                    maxHr = w.maxHr,
                    record = w,
                )
            }
            .toList()
    }

    override fun readHeartRateWindow(startEpochSec: Long, endEpochSec: Long): List<Pair<Long, Double>> {
        if (!ensureCoreOpen() || endEpochSec < startEpochSec) return emptyList()
        return try {
            CoreRead.heartRate(startEpochSec, endEpochSec).map { it.ts to it.bpm }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun readDaytimeStressMean(dayIso: String): Double? {
        if (!ensureCoreOpen() || dayIso.isBlank()) return null
        return try {
            CoreStress.day(day = dayIso, personalBaseline = true)?.result?.dayMean?.takeIf { it.isFinite() }
        } catch (_: Exception) {
            null
        }
    }

    override fun readJournalConfounders(fromDayIso: String, toDayIso: String): Map<String, Set<String>> {
        if (!ensureCoreOpen() || fromDayIso.isBlank() || toDayIso.isBlank()) return emptyMap()
        val entries = try {
            CoreJournal.day(fromDayIso, toDayIso).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val byDay = linkedMapOf<String, MutableSet<String>>()
        for (entry in entries) {
            if (!entry.answeredYes || entry.day.isBlank()) continue
            val matched = PkSnapshotLoader.classifyJournalQuestionTags(entry.question)
            if (matched.isNotEmpty()) {
                byDay.getOrPut(entry.day) { linkedSetOf() }.addAll(matched)
            }
        }
        return byDay.filterValues { it.isNotEmpty() }
    }
}

/**
 * Pure off-main (`Dispatchers.IO`) loader joining [BiohackStore] v2 (doses with lookback,
 * custom compounds, personal `USER_OVERRIDE` half-lives, recurring titration schedules,
 * biomarkers, metabolic logs) with `CoreFood`, `ProfileStore`/`CoreBody`, `CoreRead`, and
 * `CoreSleepSessions`, feeding directly into [PkEngine].
 *
 * Guarantees:
 * - Zero Main-thread blocking DB/JNI calls (all work executes on [ioDispatcher]).
 * - Automatic `PkSteadyState.recommendedLookbackSec(maxHalfLifeHours)` lookback padding so
 *   30d/90d GLP-1 accumulation curves never start artificially zeroed at `windowStart`.
 * - Zero `com.noop.ui.*` dependencies and zero raw `runCatching` in `suspend` functions.
 */
class PkSnapshotLoader(
    private val store: BiohackStore,
    private val telemetry: PkTelemetrySource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val catalogProvider: () -> List<PkCompoundSpec> = { PkCompoundCatalog.ALL },
) {

    /**
     * Loads the full Tier 1 clinical + bundled CC0 reference catalog merged with user custom compounds
     * and any saved per-compound `USER_OVERRIDE` half-lives off the main thread.
     */
    suspend fun loadCatalogWithOverrides(): List<PkCompoundSpec> = withContext(ioDispatcher) {
        val baseCatalog = catalogProvider()
        val custom = store.listCustomCompounds()
        val overrides = store.listCompoundOverrides().associateBy { it.compoundId.lowercase(Locale.US) }
        resolveAllCompounds(custom, overrides, baseCatalog)
    }

    /**
     * Loads a complete 24-hour pharmacokinetics snapshot for [day] on [ioDispatcher], including:
     * - Full lookback dose history via [BiohackStore.dosesForWindowWithLookback]
     * - `CoreFood` meal timestamps for `FedState.AUTO` absorption lag
     * - `CoreBody`/`ProfileStore` weight & sex for ethanol Widmark/Holford modeling
     * - Per-compound [PkCurveResult] map + [PkMultiCompoundChartData] (exact single vs `% of Peak` multi)
     * - Bateman caffeine bedtime assessment + nocturnal RHR nadir coupling
     */
    suspend fun load24hSnapshot(
        day: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        stepSec: Long = 900L,
        plannedBedtimeHour: Int = 23,
        bodyContextOverride: PkBodyContext? = null,
        /** Doses not yet saved (a draft being confirmed), run through the same model as the stored ones. */
        extraDoses: List<DoseEvent> = emptyList(),
    ): Pk24hSnapshot = withContext(ioDispatcher) {
        val dayWindow = com.noop.ui.today.captureWindowSec(day, zone)
        val windowStart = dayWindow.first
        val windowEnd = dayWindow.last
        val plannedBedtimeSec = bedtimeFor(day, zone, plannedBedtimeHour)
        val dayKey = day.toString()
        val syncDays = listOf(day.minusDays(1), day)

        // 0-tap Food -> PK reconciliation across [day - 1, day] before reading lookback doses.
        val preFetchedMealEpochs = reconcileFoodDays(syncDays, zone)

        val baseCatalog = catalogProvider()
        val customCompounds = store.listCustomCompounds()
        val overridesList = store.listCompoundOverrides()
        val overridesByKey = overridesList.associateBy { it.compoundId.lowercase(Locale.US) }
        val activeSchedules = store.activeSchedules()
        val allCompounds = resolveAllCompounds(customCompounds, overridesByKey, baseCatalog)

        val maxHalfLifeHours = computeMaxHalfLifeHours(allCompounds, overridesList)
        val lookbackDoses = store.dosesForWindowWithLookback(windowStart, windowEnd, maxHalfLifeHours) + extraDoses
        val todayDoses = lookbackDoses.filter { it.takenAtEpochSec in windowStart..windowEnd }

        val bodyContext = bodyContextOverride ?: safeTelemetryCall(PkBodyContext()) { telemetry.readBodyContext() }
        val foodMealEpochs = collectMealEpochs(
            days = syncDays,
            preFetchedMealEpochsByDay = preFetchedMealEpochs,
            includeMetabolicLogs = false,
        )
        val metabolic = store.metabolicLog(dayKey)
        val allMealEpochs = buildList {
            addAll(foodMealEpochs)
            metabolic?.lastMealEpochSec?.takeIf { it > 0L }?.let(::add)
        }.distinct().sorted()

        val dosesByCompoundId = linkedMapOf<String, MutableList<PkDoseInput>>()
        val resolvedSpecsById = linkedMapOf<String, PkCompoundSpec>()

        for (dose in lookbackDoses) {
            val spec = resolveEffectiveCompound(dose.compoundId, customCompounds, overridesByKey, baseCatalog) ?: continue
            val input = dose.toPkDoseInput()
            if (!input.doseUnknown && input.quantity.family != spec.unitFamily) continue
            val minEpochForSpec = compound24hLookbackStartSec(spec, windowStart)
            if (dose.takenAtEpochSec < minEpochForSpec) continue
            resolvedSpecsById.putIfAbsent(spec.id, spec)
            dosesByCompoundId.getOrPut(spec.id) { mutableListOf() }.add(input)
        }
        // Include scheduled compounds so active regimens remain visible even on off-injection days.
        for (schedule in activeSchedules) {
            val spec = resolveEffectiveCompound(schedule.compoundId, customCompounds, overridesByKey, baseCatalog) ?: continue
            resolvedSpecsById.putIfAbsent(spec.id, spec)
            dosesByCompoundId.putIfAbsent(spec.id, mutableListOf())
        }

        val compoundsWithDoses = resolvedSpecsById.values.map { spec ->
            spec to dosesByCompoundId[spec.id].orEmpty()
        }
        val curvesByCompoundId = linkedMapOf<String, PkCurveResult>()
        for ((spec, inputs) in compoundsWithDoses) {
            curvesByCompoundId[spec.id] = PkEngine.evaluateCurve(
                compound = spec,
                doses = inputs,
                startEpochSec = windowStart,
                endEpochSec = windowEnd,
                stepSec = stepSec,
                bodyContext = bodyContext,
                mealEpochsSec = allMealEpochs,
            )
        }
        val multiChart = PkForecast.buildMultiCompoundSeries(
            resolvedSpecsById.values.map { spec -> spec to curvesByCompoundId.getValue(spec.id) },
        )

        val caffeineOverride = overridesByKey[PkCompoundCatalog.CAFFEINE.id]?.overrideHalfLifeHours
        val effectiveCaffeineHalfLife = caffeineOverride
            ?: resolveEffectiveCompound(PkCompoundCatalog.CAFFEINE.id, customCompounds, overridesByKey)?.halfLifeHours
            ?: Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS
        val caffeineBedtimeEpochSec = metabolic?.bedtimeEpochSec ?: plannedBedtimeSec
        val caffeineCarryoverStartSec = windowStart - ceil(6.0 * effectiveCaffeineHalfLife * 3_600.0).toLong()
        val normalizedCaffeineCarryover = lookbackDoses
            .asSequence()
            .filter { it.takenAtEpochSec in caffeineCarryoverStartSec..caffeineBedtimeEpochSec }
            .filter { dose ->
                resolveEffectiveCompound(dose.compoundId, customCompounds, overridesByKey)?.id == PkCompoundCatalog.CAFFEINE.id
            }
            .filter { dose -> dose.doseUnknown || dose.doseUnit.family == UnitFamily.MASS }
            .map { dose ->
                if (dose.compoundId.equals(PkCompoundCatalog.CAFFEINE.id, ignoreCase = true)) {
                    dose
                } else {
                    dose.copy(compoundId = PkCompoundCatalog.CAFFEINE.id)
                }
            }
            .toList()
        val todayCaffeineDoses = normalizedCaffeineCarryover.filter {
            it.takenAtEpochSec in windowStart..caffeineBedtimeEpochSec
        }
        val todayCaffeineTotalMg = todayCaffeineDoses
            .filter { !it.doseUnknown }
            .sumOf { it.toPkDoseInput().quantity.toCanonical() }
        val caffeineBedtime = if (normalizedCaffeineCarryover.isNotEmpty()) {
            val assessed = Pharmacokinetics.assessCaffeineAtBedtimeBateman(
                doses = normalizedCaffeineCarryover,
                bedtimeEpochSec = caffeineBedtimeEpochSec,
                mealEpochsSec = allMealEpochs,
                overrideHalfLifeHours = caffeineOverride,
            )
            if (todayCaffeineDoses.isNotEmpty() || assessed.base.residualMgAtBedtime >= CAFFEINE_CARRYOVER_MIN_MG) {
                assessed.copy(base = assessed.base.copy(totalDailyMg = todayCaffeineTotalMg))
            } else {
                null
            }
        } else {
            null
        }

        val nocturnalSleep = safeTelemetryCall(null) { telemetry.readNocturnalSleepAndHr(day, zone) }
        val computedNadir = nocturnalSleep?.let { raw ->
            computeNocturnalRhrNadirHours(
                sleepStartTs = raw.sleepStartEpochSec,
                sleepEndTs = raw.sleepEndEpochSec,
                hrPoints = raw.hrPoints,
            )
        }
        val effectiveNadir = computedNadir ?: metabolic?.rhrNadirOffsetHours
        val effectiveBedtime = nocturnalSleep?.sleepStartEpochSec ?: metabolic?.bedtimeEpochSec ?: plannedBedtimeSec
        val latestFoodMealToday = foodMealEpochs.filter { it in windowStart..windowEnd }.maxOrNull()
        val resolvedMeal = Pharmacokinetics.resolveMealTiming(
            foodLogLastMealEpochSec = latestFoodMealToday,
            manualOverrideEpochSec = metabolic?.lastMealEpochSec,
            bedtimeEpochSec = effectiveBedtime,
            rhrNadirOffsetHours = effectiveNadir,
        )
        val nocturnalContext = PkNocturnalNadirContext(
            sleepStartEpochSec = nocturnalSleep?.sleepStartEpochSec,
            sleepEndEpochSec = nocturnalSleep?.sleepEndEpochSec,
            rhrNadirOffsetHours = effectiveNadir,
            nadirDelayed = effectiveNadir?.let { it >= 4.5 },
            lastMealEpochSec = resolvedMeal?.lastMealEpochSec,
            mealTimingSource = resolvedMeal?.source,
            mealTimingAssessment = resolvedMeal?.assessment,
        )

        Pk24hSnapshot(
            day = day,
            windowStartEpochSec = windowStart,
            windowEndEpochSec = windowEnd,
            bodyContext = bodyContext,
            mealEpochsSec = allMealEpochs,
            allCompounds = allCompounds,
            overrides = overridesList.associateBy { it.compoundId },
            activeSchedules = activeSchedules,
            todayDoses = todayDoses,
            lookbackDoses = lookbackDoses,
            curvesByCompoundId = curvesByCompoundId,
            multiCompoundChart = multiChart,
            caffeineBedtime = caffeineBedtime,
            nocturnalNadir = nocturnalContext,
            doseInputsByCompoundId = dosesByCompoundId.mapValues { it.value.toList() },
            plannedBedtimeEpochSec = caffeineBedtimeEpochSec,
        )
    }

    suspend fun loadDoseHistory(doseId: String): Pair<PkCompoundSpec?, List<DoseEvent>>? = withContext(ioDispatcher) {
        val all = store.listAllDoses()
        val anchor = all.firstOrNull { it.id == doseId } ?: return@withContext null
        val catalog = catalogProvider()
        val compound = resolveEffectiveCompound(anchor.compoundId, store.listCustomCompounds(), emptyMap(), catalog)
        val matching = all.filter {
            if (compound == null) it.compoundId.equals(anchor.compoundId, ignoreCase = true)
            else matchesCompound(it.compoundId, compound, catalog)
        }
        compound to matching.sortedWith(compareByDescending<DoseEvent> { it.takenAtEpochSec }.thenByDescending { it.id })
    }

    /**
     * Loads a 30d/90d longitudinal accumulation & WHOOP MG RHR/HRV overlay snapshot for [compoundId]
     * on [ioDispatcher], strictly enforcing [PkSteadyState.recommendedLookbackSec] prior to
     * `windowStart` so slow-clearing GLP-1 depots show exact steady-state troughs at the left edge.
     *
     * Day boundaries (`windowStartDayIso`..`windowEndDayIso`) are anchored to [zone] to
     * align identically with [PkForecast.evaluateBiometricOverlay] daily PK sampling.
     */
    suspend fun loadBiometricOverlay(
        compoundId: String,
        endDay: LocalDate,
        windowDays: Int = 30,
        includeForecast: Boolean = true,
        forecastHorizonDays: Int = PkForecast.DEFAULT_FORECAST_HORIZON_DAYS,
        zone: ZoneId = ZoneId.systemDefault(),
    ): PkOverlaySnapshot? = withContext(ioDispatcher) {
        require(windowDays >= 1) { "windowDays must be >= 1" }
        val baseCatalog = catalogProvider()
        val customCompounds = store.listCustomCompounds()
        val overridesList = store.listCompoundOverrides()
        val overridesByKey = overridesList.associateBy { it.compoundId.lowercase(Locale.US) }
        val compound = resolveEffectiveCompound(compoundId, customCompounds, overridesByKey, baseCatalog)
            ?: return@withContext null

        val startDay = endDay.minusDays((windowDays - 1).toLong())
        val startIso = startDay.toString()
        val endIso = endDay.toString()
        val windowStartEpochSec = startDay.atStartOfDay(zone).toEpochSecond()
        val windowEndEpochSec = endDay.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L

        val effectiveMaxHalfLife = maxOf(
            compound.halfLifeHours ?: 0.0,
            overridesByKey[compound.id.lowercase(Locale.US)]?.overrideHalfLifeHours ?: 0.0,
        )
        val lookbackSec = PkSteadyState.recommendedLookbackSec(effectiveMaxHalfLife)
        val lookbackStartEpochSec = windowStartEpochSec - lookbackSec

        val lookbackDoses = store.dosesForWindowWithLookback(
            startEpochSec = windowStartEpochSec,
            endEpochSec = windowEndEpochSec,
            maxHalfLifeHours = effectiveMaxHalfLife,
        )
        val matchingEvents = lookbackDoses.filter { ev ->
            matchesCompound(ev.compoundId, compound, baseCatalog)
        }
        val matchingInputs = matchingEvents
            .map { it.toPkDoseInput() }
            .filter { it.doseUnknown || it.quantity.family == compound.unitFamily }

        val dailyRhr = safeTelemetryCall(emptyMap()) {
            telemetry.readDailySeries(CoreRead.Metric.RestingHr, startIso, endIso)
        }
        val dailyHrv = safeTelemetryCall(emptyMap()) {
            telemetry.readDailySeries(CoreRead.Metric.Hrv, startIso, endIso)
        }

        val overlay = PkEngine.evaluateBiometricOverlay(
            compound = compound,
            confirmedDoses = matchingInputs,
            dailyRhrBpm = dailyRhr,
            dailyHrvMs = dailyHrv,
            windowStartDayIso = startIso,
            windowEndDayIso = endIso,
            zone = zone,
        )

        val activeSchedule = store.activeSchedules().firstOrNull { sched ->
            matchesCompound(sched.compoundId, compound, baseCatalog)
        }
        val forecastTail = if (
            includeForecast &&
            activeSchedule != null &&
            activeSchedule.steps.all { it.doseQuantity.family == compound.unitFamily } &&
            (compound.model is KineticModel.Bateman1Comp || compound.model is KineticModel.BimodalRelease)
        ) {
            PkEngine.projectAdherentForecast(
                compound = compound,
                confirmedDoses = matchingInputs,
                schedule = activeSchedule,
                asOfEpochSec = windowEndEpochSec,
                horizonDays = forecastHorizonDays,
            )
        } else {
            null
        }

        val saturationTimeline = if (compound.model is KineticModel.TissueSaturation) {
            PkEngine.evaluateCurve(
                compound = compound,
                doses = matchingInputs,
                startEpochSec = windowStartEpochSec,
                endEpochSec = windowEndEpochSec,
            ) as? PkCurveResult.SaturationTimeline
        } else {
            null
        }

        val nonKineticResult = when (compound.model) {
            is KineticModel.HomeostaticIntake,
            is KineticModel.TissueStore,
            -> PkEngine.evaluateCurve(
                compound = compound,
                doses = matchingInputs,
                startEpochSec = windowStartEpochSec,
                endEpochSec = windowEndEpochSec,
            ) as? PkCurveResult.NonKinetic
            else -> null
        }

        val linkedBiomarker = nonKineticResult?.linkedBiomarkerKey?.let { markerKey ->
            findLatestLinkedBiomarker(store.listBiomarkerPanels(), markerKey)
        }

        PkOverlaySnapshot(
            compound = compound,
            windowStartDayIso = startIso,
            windowEndDayIso = endIso,
            windowDays = windowDays,
            lookbackStartEpochSec = lookbackStartEpochSec,
            confirmedDoses = matchingEvents,
            overlay = overlay,
            forecastTail = forecastTail,
            activeSchedule = activeSchedule,
            saturationTimeline = saturationTimeline,
            nonKineticResult = nonKineticResult,
            linkedBiomarkerReading = linkedBiomarker,
        )
    }

    /**
     * Loads the complete off-main Dose Activity Detail snapshot for [doseId] on [ioDispatcher]:
     * target [DoseEvent], resolved [PkCompoundSpec] (via [PkCatalogRegistry]), `[t½_low, t½_high]`
     * or [PkCurveResult.PhaseEnvelopeCurve] curve, chronological [DoseSessionNote]s, active-window
     * workouts & HR/stress, that night's sleep/RHR/HRV/Recovery/nadir + factual day context badges,
     * and "Other times like this" ([PkSimilarDayMatcher] 180-day deterministic lookback).
     */
    suspend fun loadDoseActivityDetail(
        doseId: String,
        day: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        stepSec: Long = 300L,
        plannedBedtimeHour: Int = 23,
    ): PkDoseActivityDetailSnapshot? = withContext(ioDispatcher) {
        val preFetchedMealEpochs = linkedMapOf<String, List<Long>>()
        preFetchedMealEpochs.putAll(reconcileFoodDays(listOf(day.minusDays(1), day), zone))

        val dose = store.getDoseById(doseId) ?: return@withContext null
        val doseZone = dose.captureZoneOr(zone)
        val doseZdt = Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(doseZone)
        val doseDay = doseZdt.toLocalDate()
        val isPostMidnightPreSleep = com.noop.biohack.pk.DoseNight.isPostMidnightPreSleep(dose.takenAtEpochSec, doseZone)
        val nightWakeDate = com.noop.biohack.pk.DoseNight.wakeDate(dose.takenAtEpochSec, doseZone)
        if (doseDay != day && doseDay != day.minusDays(1)) {
            preFetchedMealEpochs.putAll(reconcileFoodDays(listOf(doseDay.minusDays(1), doseDay), zone))
        }

        val baseCatalog = catalogProvider()
        val customCompounds = store.listCustomCompounds()
        val overridesList = store.listCompoundOverrides()
        val overridesByKey = overridesList.associateBy { it.compoundId.lowercase(Locale.US) }
        val compound = resolveEffectiveCompound(dose.compoundId, customCompounds, overridesByKey, baseCatalog)
            ?: fallbackUnknownSpec(dose)

        val effectiveHalfLife = dose.overrideHalfLifeHours ?: compound.halfLifeHours
        val isLongActingWeekly = compound.model !is KineticModel.SaturableEthanol &&
            effectiveHalfLife != null &&
            effectiveHalfLife > PkSimilarDayMatcher.WEEKLY_LONG_ACTING_HALF_LIFE_HOURS

        val bodyContext = safeTelemetryCall(PkBodyContext()) { telemetry.readBodyContext() }
        val doseDayIso = doseDay.toString()
        val nextDayIso = doseDay.plusDays(1).toString()
        val mealDates = listOf(doseDay.minusDays(1), doseDay, doseDay.plusDays(1)).distinct()
        val doseDayMetabolic = store.metabolicLog(doseDayIso)
        val allMealEpochs = collectMealEpochs(
            days = mealDates,
            preFetchedMealEpochsByDay = preFetchedMealEpochs,
            extraEpochs = doseDayMetabolic?.lastMealEpochSec?.takeIf { it > 0L }?.let(::listOf).orEmpty(),
            includeMetabolicLogs = false,
        )

        val nocturnalAnchorDay = if (isPostMidnightPreSleep) doseDay.minusDays(1) else doseDay
        val nocturnalSleep = safeTelemetryCall(null) { telemetry.readNocturnalSleepAndHr(nocturnalAnchorDay, zone) }
        val plannedBedtimeSec = bedtimeFor(nocturnalAnchorDay, zone, plannedBedtimeHour)
        val sleepStartSec = nocturnalSleep?.sleepStartEpochSec ?: doseDayMetabolic?.bedtimeEpochSec
        val sleepEndSec = nocturnalSleep?.sleepEndEpochSec

        val doseDayStart = doseDay.atStartOfDay(zone).toEpochSecond()
        val doseDayEnd = doseDay.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
        val provisionalWindowStart = when {
            isLongActingWeekly -> dose.takenAtEpochSec - 6L * 3_600L
            compound.model is KineticModel.PhaseEnvelope -> dose.takenAtEpochSec - 1_800L
            compound.model is KineticModel.Bateman1Comp ||
                compound.model is KineticModel.BimodalRelease ||
                compound.model is KineticModel.SaturableEthanol -> dose.takenAtEpochSec - 3_600L
            else -> doseDayStart
        }
        val provisionalWindowEnd = when {
            isLongActingWeekly -> dose.takenAtEpochSec + 7L * 24L * 3_600L
            compound.model is KineticModel.Bateman1Comp ||
                compound.model is KineticModel.BimodalRelease -> maxOf(
                dose.takenAtEpochSec + 36L * 3_600L,
                sleepEndSec ?: (doseDayEnd + 8L * 3_600L),
            )
            compound.model is KineticModel.SaturableEthanol -> maxOf(
                dose.takenAtEpochSec + 18L * 3_600L,
                sleepEndSec ?: (doseDayEnd + 8L * 3_600L),
            )
            compound.model is KineticModel.PhaseEnvelope -> maxOf(
                dose.takenAtEpochSec + 24L * 3_600L,
                sleepEndSec ?: (doseDayEnd + 8L * 3_600L),
            )
            else -> maxOf(doseDayEnd, sleepEndSec ?: doseDayEnd)
        }

        val maxHalfLife = maxOf(effectiveHalfLife ?: 0.0, computeMaxHalfLifeHours(listOf(compound), overridesList))
        val lookbackDoses = store.dosesForWindowWithLookback(provisionalWindowStart, provisionalWindowEnd, maxHalfLife)
        val sameCompoundInputs = lookbackDoses
            .asSequence()
            .filter { matchesCompound(it.compoundId, compound, baseCatalog) }
            .map { it.toPkDoseInput() }
            .filter { it.doseUnknown || it.quantity.family == compound.unitFamily }
            .toList()

        val initialCurve = PkEngine.evaluateCurve(
            compound = compound,
            doses = sameCompoundInputs,
            startEpochSec = provisionalWindowStart,
            endEpochSec = provisionalWindowEnd,
            stepSec = stepSec,
            bodyContext = bodyContext,
            mealEpochsSec = allMealEpochs,
        )

        val activeWindowStart = dose.takenAtEpochSec
        val activeWindowEnd = when (initialCurve) {
            is PkCurveResult.SystemicMassCurve -> if (isLongActingWeekly) {
                dose.takenAtEpochSec + 72L * 3_600L
            } else {
                val clearHigh = initialCurve.clearBelowHighEpochSec
                    ?: initialCurve.clearBelowThresholdEpochSec
                    ?: (dose.takenAtEpochSec + ceil(3.0 * (effectiveHalfLife ?: 4.0) * 3_600.0).toLong())
                minOf(dose.takenAtEpochSec + 36L * 3_600L, maxOf(dose.takenAtEpochSec + 3_600L, clearHigh))
            }
            is PkCurveResult.EthanolBacCurve -> {
                val clearedSlow = initialCurve.clearedBySlowEpochSec
                    ?: initialCurve.clearedByEpochSec
                    ?: (dose.takenAtEpochSec + 8L * 3_600L)
                maxOf(dose.takenAtEpochSec + 3_600L, clearedSlow)
            }
            is PkCurveResult.PhaseEnvelopeCurve -> {
                val endSlow = initialCurve.offsetEndSlowEpochSec
                    ?: initialCurve.offsetEndNominalEpochSec
                    ?: (dose.takenAtEpochSec + 12L * 3_600L)
                maxOf(dose.takenAtEpochSec + 3_600L, endSlow)
            }
            is PkCurveResult.SaturationTimeline,
            is PkCurveResult.NonKinetic,
            -> maxOf(doseDayEnd, sleepEndSec ?: doseDayEnd)
        }

        val displayWindowEnd = when {
            isLongActingWeekly -> provisionalWindowEnd
            compound.model is KineticModel.Bateman1Comp ||
                compound.model is KineticModel.BimodalRelease ||
                compound.model is KineticModel.SaturableEthanol ||
                compound.model is KineticModel.PhaseEnvelope -> {
                val floorEnd = maxOf(dose.takenAtEpochSec + 12L * 3_600L, sleepEndSec ?: (plannedBedtimeSec + 8L * 3_600L))
                minOf(provisionalWindowEnd, maxOf(floorEnd, activeWindowEnd + 2L * 3_600L))
            }
            else -> provisionalWindowEnd
        }

        val curve = if (displayWindowEnd < provisionalWindowEnd &&
            (initialCurve is PkCurveResult.SystemicMassCurve ||
                initialCurve is PkCurveResult.EthanolBacCurve ||
                initialCurve is PkCurveResult.PhaseEnvelopeCurve)
        ) {
            PkEngine.evaluateCurve(
                compound = compound,
                doses = sameCompoundInputs,
                startEpochSec = provisionalWindowStart,
                endEpochSec = displayWindowEnd,
                stepSec = stepSec,
                bodyContext = bodyContext,
                mealEpochsSec = allMealEpochs,
            )
        } else {
            initialCurve
        }

        val sessionNotes = store.getDoseNotes(dose.id)
        val activeWorkouts = safeTelemetryCall(emptyList()) {
            telemetry.readWorkoutsInWindow(activeWindowStart, activeWindowEnd)
        }
        val windowHrPoints = safeTelemetryCall(emptyList()) {
            telemetry.readHeartRateWindow(activeWindowStart, activeWindowEnd)
        }.filter { (_, bpm) -> bpm.isFinite() && bpm in MIN_VALID_HR_BPM..MAX_VALID_HR_BPM }
        val activeMeanHr = windowHrPoints.takeIf { it.isNotEmpty() }?.map { it.second }?.average()
        val activePeakHr = windowHrPoints.maxOfOrNull { it.second }
        val daytimeStressMean = safeTelemetryCall(null) { telemetry.readDaytimeStressMean(doseDayIso) }

        // Look up 180-day history once for both this-day context & "Other times like this".
        val historyStartDay = doseDay.minusDays(PkSimilarDayMatcher.DEFAULT_LOOKBACK_DAYS.toLong())
        val historyFromIso = historyStartDay.toString()
        val historyToIso = nextDayIso
        val summariesByIso = safeTelemetryCall(emptyMap()) {
            telemetry.readDailySummaries(historyFromIso, historyToIso)
        }.toMutableMap()
        if (doseDayIso !in summariesByIso) {
            safeTelemetryCall(null) { telemetry.readDaySummary(doseDayIso) }?.let { summariesByIso[doseDayIso] = it }
        }
        if (nextDayIso !in summariesByIso) {
            safeTelemetryCall(null) { telemetry.readDaySummary(nextDayIso) }?.let { summariesByIso[nextDayIso] = it }
        }
        val journalConfoundersByIso = safeTelemetryCall(emptyMap()) {
            telemetry.readJournalConfounders(historyFromIso, historyToIso)
        }
        val metabolicByIso = store.listMetabolicLogs().associateBy { it.date }

        val historyStartSec = historyStartDay.atStartOfDay(zone).toEpochSecond()
        val historyEndSec = doseDay.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
        val historyDoses = store.dosesForWindow(historyStartSec, historyEndSec)
        val dosesByLocalDayIso = historyDoses.groupBy { ev ->
            Instant.ofEpochSecond(ev.takenAtEpochSec).atZone(ev.captureZoneOr(zone)).toLocalDate().toString()
        }

        val computedNadir = nocturnalSleep?.let { raw ->
            computeNocturnalRhrNadirHours(raw.sleepStartEpochSec, raw.sleepEndEpochSec, raw.hrPoints)
        }
        val effectiveNadir = computedNadir ?: doseDayMetabolic?.rhrNadirOffsetHours
        val effectiveBedtimeSec = sleepStartSec ?: plannedBedtimeSec
        val lastMealBeforeBed = allMealEpochs
            .filter { it in (effectiveBedtimeSec - 18L * 3_600L)..effectiveBedtimeSec }
            .maxOrNull()
        val mealGapMin = lastMealBeforeBed?.let { ((effectiveBedtimeSec - it) / 60L).coerceAtLeast(0L) }

        val doseDaySummary = summariesByIso[doseDayIso]
        val nextDaySummary = summariesByIso[nextDayIso]
        val nightSummary = selectNightOutcomeSummary(
            sameDay = doseDaySummary,
            nextDay = nextDaySummary,
            isPostMidnightPreSleep = isPostMidnightPreSleep,
        )
        val strain7dMean = computeTrailingStrainMean(doseDay, summariesByIso)
        val doseDayTags = buildDayContextTags(
            daySummary = doseDaySummary,
            nightSummary = nightSummary,
            metabolic = doseDayMetabolic,
            dayDoses = dosesByLocalDayIso[doseDayIso].orEmpty(),
            lastMealEpochSec = lastMealBeforeBed,
            bedtimeEpochSec = effectiveBedtimeSec,
            journalTags = journalConfoundersByIso[doseDayIso].orEmpty(),
            strain7dMean = strain7dMean,
        )

        val sleepOnsetSample = sampleCurveAt(curve, effectiveBedtimeSec)
        val thatNight = PkDoseNightContext(
            sleepStartEpochSec = sleepStartSec,
            sleepEndEpochSec = sleepEndSec,
            sleepPerfPct = nightSummary?.sleepPerfPct,
            asleepMinutes = nightSummary?.asleepMinutes,
            deepMinutes = nightSummary?.deepMinutes,
            remMinutes = nightSummary?.remMinutes,
            restingHrBpm = nightSummary?.restingHrBpm,
            hrvMs = nightSummary?.hrvMs,
            recoveryPct = nightSummary?.recoveryPct,
            rhrNadirOffsetHours = effectiveNadir,
            lastMealEpochSec = lastMealBeforeBed,
            lastMealToBedMinutes = mealGapMin,
            estimatedAtSleepOnsetLow = sleepOnsetSample?.low,
            estimatedAtSleepOnsetNominal = sleepOnsetSample?.nominal,
            estimatedAtSleepOnsetHigh = sleepOnsetSample?.high,
            estimatedAtSleepOnsetUnitLabel = sleepOnsetSample?.unitLabel,
            ethanolClearedFastEpochSec = (curve as? PkCurveResult.EthanolBacCurve)?.clearedByFastEpochSec,
            ethanolClearedNominalEpochSec = (curve as? PkCurveResult.EthanolBacCurve)?.clearedByEpochSec,
            ethanolClearedSlowEpochSec = (curve as? PkCurveResult.EthanolBacCurve)?.clearedBySlowEpochSec,
            contextTags = doseDayTags,
            wakeDate = nightWakeDate,
            onsetSource = when {
                nocturnalSleep?.sleepStartEpochSec != null -> com.noop.biohack.pk.DoseNightOnsetSource.MEASURED
                doseDayMetabolic?.bedtimeEpochSec != null -> com.noop.biohack.pk.DoseNightOnsetSource.LOGGED_BEDTIME
                else -> com.noop.biohack.pk.DoseNightOnsetSource.PLANNED
            },
        )

        val thisDayOutcome = PkDayBodyOutcome(
            dayIso = doseDayIso,
            sleepPerfPct = nightSummary?.sleepPerfPct,
            asleepMinutes = nightSummary?.asleepMinutes,
            deepMinutes = nightSummary?.deepMinutes,
            remMinutes = nightSummary?.remMinutes,
            restingHrBpm = nightSummary?.restingHrBpm,
            hrvMs = nightSummary?.hrvMs,
            recoveryPct = nightSummary?.recoveryPct,
            dayStrain = doseDaySummary?.dayStrain,
            rhrNadirOffsetHours = effectiveNadir,
            confounders = doseDayTags,
        )

        val outcomesByDayIso = linkedMapOf<String, PkDayBodyOutcome>()
        var cursorDay = historyStartDay
        while (cursorDay.isBefore(doseDay)) {
            val iso = cursorDay.toString()
            val nextIso = cursorDay.plusDays(1).toString()
            val curSummary = summariesByIso[iso]
            val curNextSummary = summariesByIso[nextIso]
            val resolvedNight = selectNightOutcomeSummary(
                sameDay = curSummary,
                nextDay = curNextSummary,
                isPostMidnightPreSleep = isPostMidnightPreSleep,
            )
            val meta = metabolicByIso[iso]
            if (resolvedNight != null || curSummary != null || meta != null) {
                val tags = buildDayContextTags(
                    daySummary = curSummary,
                    nightSummary = resolvedNight,
                    metabolic = meta,
                    dayDoses = dosesByLocalDayIso[iso].orEmpty(),
                    lastMealEpochSec = meta?.lastMealEpochSec,
                    bedtimeEpochSec = meta?.bedtimeEpochSec,
                    journalTags = journalConfoundersByIso[iso].orEmpty(),
                    strain7dMean = computeTrailingStrainMean(cursorDay, summariesByIso),
                )
                outcomesByDayIso[iso] = PkDayBodyOutcome(
                    dayIso = iso,
                    sleepPerfPct = resolvedNight?.sleepPerfPct,
                    asleepMinutes = resolvedNight?.asleepMinutes,
                    deepMinutes = resolvedNight?.deepMinutes,
                    remMinutes = resolvedNight?.remMinutes,
                    restingHrBpm = resolvedNight?.restingHrBpm,
                    hrvMs = resolvedNight?.hrvMs,
                    recoveryPct = resolvedNight?.recoveryPct,
                    dayStrain = curSummary?.dayStrain,
                    rhrNadirOffsetHours = meta?.rhrNadirOffsetHours,
                    confounders = tags,
                )
            }
            cursorDay = cursorDay.plusDays(1)
        }

        // Canonicalize target and candidate compound IDs via the full merged catalog (Tier 1 + dose.wiki CC0 + custom)
        // before matching so alias pairs (e.g. "coffee" vs "caffeine", CC0 aliases) match deterministically.
        val normalizedTargetDose = if (dose.compoundId == compound.id) dose else dose.copy(compoundId = compound.id)
        val normalizedCandidates = historyDoses
            .asSequence()
            .filter { ev -> ev.id != dose.id && matchesCompound(ev.compoundId, compound, baseCatalog) }
            .map { ev -> if (ev.compoundId == compound.id) ev else ev.copy(compoundId = compound.id) }
            .toList()

        val impactMatches = PkSimilarDayMatcher.findSimilarDays(
            targetDose = normalizedTargetDose,
            candidateDoses = normalizedCandidates,
            outcomesByDayIso = outcomesByDayIso,
            compoundSpec = compound,
            zoneId = zone,
            maxLookbackDays = PkSimilarDayMatcher.DEFAULT_LOOKBACK_DAYS,
            maxMatches = IMPACT_ARM_MAX_MATCHES,
        )
        val similarDays = impactMatches.take(PkSimilarDayMatcher.DEFAULT_MAX_MATCHES)
        val impactWithOutcomes = listOf(thisDayOutcome) + impactMatches.map { it.outcome }

        val disclaimer = when (curve) {
            is PkCurveResult.EthanolBacCurve -> curve.disclaimer
            is PkCurveResult.PhaseEnvelopeCurve -> curve.disclaimer
            else -> null
        }

        PkDoseActivityDetailSnapshot(
            dose = dose,
            compound = compound,
            isLongActingWeekly = isLongActingWeekly,
            windowStartEpochSec = provisionalWindowStart,
            windowEndEpochSec = displayWindowEnd,
            activeWindowStartEpochSec = activeWindowStart,
            activeWindowEndEpochSec = activeWindowEnd,
            curve = curve,
            mealEpochsSec = allMealEpochs,
            sessionNotes = sessionNotes,
            activeWorkouts = activeWorkouts,
            activeWindowMeanHrBpm = activeMeanHr,
            activeWindowPeakHrBpm = activePeakHr,
            daytimeStressMean = daytimeStressMean,
            thatNight = thatNight,
            thisDayOutcome = thisDayOutcome,
            similarDays = similarDays,
            disclaimer = disclaimer,
            impactWithOutcomes = impactWithOutcomes,
        )
    }

    /**
     * Loads all compounds estimated active during `[startEpochSec, endEpochSec]` on [ioDispatcher],
     * with `[low, high]` ranges at session start and peak plus mini-ribbon curves spanning
     * `[startEpochSec - 2h, endEpochSec + 2h]`. Consumed by `GooseWorkoutDetailScreen` & `GooseSleepScreen`.
     */
    suspend fun loadActiveAtWindow(
        startEpochSec: Long,
        endEpochSec: Long,
        day: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        stepSec: Long = 300L,
    ): PkActiveWindowSnapshot = withContext(ioDispatcher) {
        val safeEnd = maxOf(startEpochSec, endEpochSec)
        val startDate = Instant.ofEpochSecond(startEpochSec).atZone(zone).toLocalDate()
        val endDate = Instant.ofEpochSecond(safeEnd).atZone(zone).toLocalDate()
        val syncDays = listOf(startDate.minusDays(1), startDate, endDate, day.minusDays(1), day).distinct()
        val preFetchedMealEpochs = reconcileFoodDays(syncDays, zone)

        val chartStart = startEpochSec - 2L * 3_600L
        val chartEnd = safeEnd + 2L * 3_600L

        val baseCatalog = catalogProvider()
        val customCompounds = store.listCustomCompounds()
        val overridesList = store.listCompoundOverrides()
        val overridesByKey = overridesList.associateBy { it.compoundId.lowercase(Locale.US) }
        val allCompounds = resolveAllCompounds(customCompounds, overridesByKey, baseCatalog)
        val maxHalfLife = computeMaxHalfLifeHours(allCompounds, overridesList)

        val lookbackDoses = store.dosesForWindowWithLookback(chartStart, chartEnd, maxHalfLife)
        val bodyContext = safeTelemetryCall(PkBodyContext()) { telemetry.readBodyContext() }
        val mealEpochs = collectMealEpochs(syncDays, preFetchedMealEpochs)

        val activeItems = evaluateActiveCompoundsForWindow(
            windowStartEpochSec = startEpochSec,
            windowEndEpochSec = safeEnd,
            chartStartEpochSec = chartStart,
            chartEndEpochSec = chartEnd,
            stepSec = stepSec,
            baseCatalog = baseCatalog,
            customCompounds = customCompounds,
            overridesByKey = overridesByKey,
            lookbackDoses = lookbackDoses,
            bodyContext = bodyContext,
            mealEpochs = mealEpochs,
        )

        PkActiveWindowSnapshot(
            windowStartEpochSec = startEpochSec,
            windowEndEpochSec = safeEnd,
            chartStartEpochSec = chartStart,
            chartEndEpochSec = chartEnd,
            activeCompounds = activeItems,
            useNormalizedPercentOfPeak = activeItems.count { it.isKinetic } > 1,
        )
    }

    /**
     * Loads pre-sleep and overnight pharmacokinetic context strictly anchored to
     * `[nightStartEpochSec, nightEndEpochSec]` on [ioDispatcher]: bedtime load ranges,
     * 1:1 sleep-aligned overnight curves, ethanol clearance vs sleep onset, GLP-1 post-dose day,
     * last-meal-to-bed gap, RHR nadir offset, and factual day context badges.
     * Consumed by `GooseRecoveryDetailScreen` (`LAST NIGHT'S ACTIVE LOAD`) and `GooseSleepScreen`.
     */
    suspend fun loadPreSleepContext(
        nightStartEpochSec: Long,
        nightEndEpochSec: Long,
        day: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        stepSec: Long = 300L,
    ): PkPreSleepContextSnapshot = withContext(ioDispatcher) {
        val safeEnd = maxOf(nightStartEpochSec, nightEndEpochSec)
        val nightStartZdt = Instant.ofEpochSecond(nightStartEpochSec).atZone(zone)
        // If sleep started after midnight (e.g. 00:30), prior evening is the preceding calendar day.
        val priorEveningDay = if (nightStartZdt.hour < 12) {
            nightStartZdt.toLocalDate().minusDays(1)
        } else {
            nightStartZdt.toLocalDate()
        }
        val syncDays = listOf(priorEveningDay.minusDays(1), priorEveningDay, day).distinct()
        val preFetchedMealEpochs = reconcileFoodDays(syncDays, zone)

        val baseCatalog = catalogProvider()
        val customCompounds = store.listCustomCompounds()
        val overridesList = store.listCompoundOverrides()
        val overridesByKey = overridesList.associateBy { it.compoundId.lowercase(Locale.US) }
        val allCompounds = resolveAllCompounds(customCompounds, overridesByKey, baseCatalog)
        val maxHalfLife = computeMaxHalfLifeHours(allCompounds, overridesList)

        val lookbackDoses = store.dosesForWindowWithLookback(nightStartEpochSec, safeEnd, maxHalfLife)
        val bodyContext = safeTelemetryCall(PkBodyContext()) { telemetry.readBodyContext() }
        val mealEpochs = collectMealEpochs(syncDays, preFetchedMealEpochs)

        // Bedtime load is what was taken before onset, read at onset; later doses are listed apart.
        val (bedtimeDoses, nightDoses) = lookbackDoses.partition { it.takenAtEpochSec <= nightStartEpochSec }
        val bedtimeItems = evaluateActiveCompoundsForWindow(
            windowStartEpochSec = nightStartEpochSec,
            windowEndEpochSec = safeEnd,
            chartStartEpochSec = nightStartEpochSec,
            chartEndEpochSec = safeEnd,
            stepSec = stepSec,
            baseCatalog = baseCatalog,
            customCompounds = customCompounds,
            overridesByKey = overridesByKey,
            lookbackDoses = bedtimeDoses,
            bodyContext = bodyContext,
            mealEpochs = mealEpochs,
        )
        // Exact 1:1 [nightStartEpochSec, nightEndEpochSec] curve domain for hypnogram alignment.
        val activeItems = evaluateActiveCompoundsForWindow(
            windowStartEpochSec = nightStartEpochSec,
            windowEndEpochSec = safeEnd,
            chartStartEpochSec = nightStartEpochSec,
            chartEndEpochSec = safeEnd,
            stepSec = stepSec,
            baseCatalog = baseCatalog,
            customCompounds = customCompounds,
            overridesByKey = overridesByKey,
            lookbackDoses = lookbackDoses,
            bodyContext = bodyContext,
            mealEpochs = mealEpochs,
        )

        val ethanolItem = bedtimeItems.firstOrNull { it.isEthanol }
        val ethanolCurve = ethanolItem?.curve as? PkCurveResult.EthanolBacCurve
        val ethanolActiveDuringSleep = ethanolItem != null && (
            ethanolItem.startHigh >= 0.005 ||
                (ethanolCurve?.clearedBySlowEpochSec != null && ethanolCurve.clearedBySlowEpochSec!! > nightStartEpochSec)
            )

        val weeklyDepots = bedtimeItems
            .filter { it.isLongActingWeekly && it.displayUnit != null }
            .map { item ->
                val postDay = item.postDoseDay ?: 0
                PkWeeklyDepotStatus(
                    compoundId = item.compoundId,
                    compoundName = item.compoundName,
                    primaryDoseId = item.primaryDoseId,
                    lastDoseAmount = item.primaryDoseAmount,
                    lastDoseUnit = item.primaryDoseUnit,
                    postDoseDay = postDay,
                    isPeakWindow = postDay in 1..4,
                    estimatedLow = item.startLow,
                    estimatedNominal = item.startNominal,
                    estimatedHigh = item.startHigh,
                    displayUnit = item.displayUnit!!,
                )
            }

        val lastMealEpochSec = mealEpochs
            .filter { it in (nightStartEpochSec - 18L * 3_600L)..nightStartEpochSec }
            .maxOrNull()
        val lastMealToBedMinutes = lastMealEpochSec?.let { ((nightStartEpochSec - it) / 60L).coerceAtLeast(0L) }
        val isLateMeal = lastMealToBedMinutes != null && lastMealToBedMinutes < 120L

        val hrPoints = safeTelemetryCall(emptyList()) {
            telemetry.readHeartRateWindow(nightStartEpochSec, safeEnd)
        }
        val priorEveningIso = priorEveningDay.toString()
        val dayIso = day.toString()
        val metabolic = store.metabolicLog(priorEveningIso) ?: store.metabolicLog(dayIso)
        val rhrNadirOffsetHours = computeNocturnalRhrNadirHours(nightStartEpochSec, safeEnd, hrPoints)
            ?: metabolic?.rhrNadirOffsetHours

        val priorSummary = safeTelemetryCall(null) { telemetry.readDaySummary(priorEveningIso) }
        val wakeSummary = safeTelemetryCall(null) { telemetry.readDaySummary(dayIso) }
        val journalTags = safeTelemetryCall(emptyMap()) {
            telemetry.readJournalConfounders(priorEveningIso, dayIso)
        }.values.flatten().toSet()
        val eveningWindowDoses = lookbackDoses.filter {
            it.takenAtEpochSec in (nightStartEpochSec - 12L * 3_600L)..safeEnd
        }
        val contextTags = buildDayContextTags(
            daySummary = priorSummary,
            nightSummary = wakeSummary,
            metabolic = metabolic,
            dayDoses = eveningWindowDoses,
            lastMealEpochSec = lastMealEpochSec,
            bedtimeEpochSec = nightStartEpochSec,
            journalTags = journalTags,
            strain7dMean = null,
        )

        PkPreSleepContextSnapshot(
            day = day,
            priorEveningDay = priorEveningDay,
            nightStartEpochSec = nightStartEpochSec,
            nightEndEpochSec = safeEnd,
            activeCompounds = activeItems,
            ethanolAtSleepOnsetLowGdL = ethanolItem?.startLow,
            ethanolAtSleepOnsetNominalGdL = ethanolItem?.startNominal,
            ethanolAtSleepOnsetHighGdL = ethanolItem?.startHigh,
            ethanolClearedFastEpochSec = ethanolCurve?.clearedByFastEpochSec,
            ethanolClearedNominalEpochSec = ethanolCurve?.clearedByEpochSec,
            ethanolClearedSlowEpochSec = ethanolCurve?.clearedBySlowEpochSec,
            ethanolActiveDuringSleep = ethanolActiveDuringSleep,
            ethanolDisclaimer = if (ethanolItem != null) PkEthanolModel.EPISTEMIC_DISCLAIMER else null,
            weeklyDepots = weeklyDepots,
            lastMealEpochSec = lastMealEpochSec,
            lastMealToBedMinutes = lastMealToBedMinutes,
            isLateMeal = isLateMeal,
            rhrNadirOffsetHours = rhrNadirOffsetHours,
            contextTags = contextTags,
            nightDoses = nightDoses.filter { it.takenAtEpochSec <= safeEnd }.sortedBy { it.takenAtEpochSec },
            bedtimeLoad = bedtimeItems,
        )
    }

    /** Every logged dose taken inside `[startEpochSec, endEpochSec]`, read on [ioDispatcher]. */
    suspend fun loadDosesForWindow(startEpochSec: Long, endEpochSec: Long): List<DoseEvent> =
        withContext(ioDispatcher) { store.dosesForWindow(startEpochSec, endEpochSec) }

    /**
     * Loads multi-week titration step-ups (`2.5 -> 5.0 mg`), protocol starts, and factual per-day
     * context/confounder badges over `[endDay - (windowDays - 1), endDay]` on [ioDispatcher].
     * Strictly Weeks timescale (zero hourly acute spikes).
     */
    suspend fun loadMultiWeekStepMarkers(
        windowDays: Int,
        endDay: LocalDate,
        compoundIdFilter: String? = null,
        zone: ZoneId = ZoneId.systemDefault(),
    ): PkMultiWeekStepMarkersSnapshot = withContext(ioDispatcher) {
        require(windowDays >= 1) { "windowDays must be >= 1" }
        val startDay = endDay.minusDays((windowDays - 1).toLong())
        val startIso = startDay.toString()
        val endIso = endDay.toString()
        val windowStartSec = startDay.atStartOfDay(zone).toEpochSecond()
        val windowEndSec = endDay.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L

        val baseCatalog = catalogProvider()
        val customCompounds = store.listCustomCompounds()
        val overridesList = store.listCompoundOverrides()
        val overridesByKey = overridesList.associateBy { it.compoundId.lowercase(Locale.US) }
        val allCompounds = resolveAllCompounds(customCompounds, overridesByKey, baseCatalog)
        val schedules = store.listSchedules()
        val scheduledCompoundIds = schedules
            .mapNotNull { s ->
                resolveEffectiveCompound(s.compoundId, customCompounds, overridesByKey, baseCatalog)?.id
                    ?: s.compoundId.trim().lowercase(Locale.US)
            }
            .toSet()

        val maxHalfLife = computeMaxHalfLifeHours(allCompounds, overridesList)
        val lookbackDoses = store.dosesForWindowWithLookback(windowStartSec, windowEndSec, maxHalfLife)

        val filterCanonicalId = compoundIdFilter?.takeIf { it.isNotBlank() }?.let { cid ->
            resolveEffectiveCompound(cid, customCompounds, overridesByKey, baseCatalog)?.id
                ?: cid.trim().lowercase(Locale.US)
        }

        // Group confirmed non-unknown doses by canonical compound ID for multi-week / scheduled regimens.
        val dosesByCanonical = linkedMapOf<String, MutableList<DoseEvent>>()
        val specByCanonical = linkedMapOf<String, PkCompoundSpec>()
        for (dose in lookbackDoses) {
            if (dose.doseUnknown) continue
            val spec = resolveEffectiveCompound(dose.compoundId, customCompounds, overridesByKey, baseCatalog)
            val cid = spec?.id ?: dose.compoundId.trim().lowercase(Locale.US)
            if (filterCanonicalId != null && !cid.equals(filterCanonicalId, ignoreCase = true)) continue
            val isLongActing = spec != null &&
                spec.model !is KineticModel.SaturableEthanol &&
                (spec.halfLifeHours ?: 0.0) > PkSimilarDayMatcher.WEEKLY_LONG_ACTING_HALF_LIFE_HOURS
            val isScheduled = cid in scheduledCompoundIds || dose.scheduleId != null
            if (!isLongActing && !isScheduled && filterCanonicalId == null) continue
            if (spec != null) specByCanonical.putIfAbsent(cid, spec)
            dosesByCanonical.getOrPut(cid) { mutableListOf() }.add(dose)
        }

        val markersByDayAndCompound = linkedMapOf<Pair<String, String>, PkStepMarker>()
        val regimenByDay = linkedMapOf<String, MutableList<String>>()

        for ((cid, rawList) in dosesByCanonical) {
            val sorted = rawList.sortedWith(compareBy<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id })
            if (sorted.isEmpty()) continue
            val spec = specByCanonical[cid]
            val compoundName = spec?.name ?: sorted.first().compoundName
            val shortName = compoundName.substringBefore(" (").trim()

            var prevDose: DoseEvent? = null
            val stepIntervals = mutableListOf<Triple<LocalDate, Double, DoseUnit>>()

            for ((idx, dose) in sorted.withIndex()) {
                val doseDate = Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(dose.captureZoneOr(zone)).toLocalDate()
                val doseIso = doseDate.toString()
                val curCanonical = DoseQuantity(dose.doseAmount, dose.doseUnit).toCanonical()

                if (idx == 0) {
                    stepIntervals.add(Triple(doseDate, dose.doseAmount, dose.doseUnit))
                    if (!doseDate.isBefore(startDay) && !doseDate.isAfter(endDay)) {
                        val fmtAmt = formatStepNumber(dose.doseAmount)
                        markersByDayAndCompound[doseIso to cid] = PkStepMarker(
                            dayIso = doseIso,
                            epochSec = dose.takenAtEpochSec,
                            compoundId = cid,
                            compoundName = compoundName,
                            shortLabel = "Start $fmtAmt ${dose.doseUnit.symbol}",
                            detailLabel = "$shortName started at $fmtAmt ${dose.doseUnit.symbol}",
                            kind = PkStepMarkerKind.PROTOCOL_START,
                            isWarning = false,
                            previousDoseAmount = null,
                            newDoseAmount = dose.doseAmount,
                            doseUnit = dose.doseUnit,
                        )
                    }
                } else {
                    val prev = prevDose!!
                    if (prev.doseUnit.family == dose.doseUnit.family) {
                        val prevCanonical = DoseQuantity(prev.doseAmount, prev.doseUnit).toCanonical()
                        if (prevCanonical > 0.0 && abs(curCanonical - prevCanonical) / prevCanonical > 0.10) {
                            val isStepUp = curCanonical > prevCanonical
                            stepIntervals.add(Triple(doseDate, dose.doseAmount, dose.doseUnit))
                            if (!doseDate.isBefore(startDay) && !doseDate.isAfter(endDay)) {
                                val prevInNewUnit = prevCanonical / dose.doseUnit.toCanonicalFactor
                                val fmtPrev = formatStepNumber(prevInNewUnit)
                                val fmtNew = formatStepNumber(dose.doseAmount)
                                markersByDayAndCompound[doseIso to cid] = PkStepMarker(
                                    dayIso = doseIso,
                                    epochSec = dose.takenAtEpochSec,
                                    compoundId = cid,
                                    compoundName = compoundName,
                                    shortLabel = "$fmtPrev→$fmtNew ${dose.doseUnit.symbol}",
                                    detailLabel = "$shortName ${if (isStepUp) "stepped up" else "stepped down"} $fmtPrev→$fmtNew ${dose.doseUnit.symbol}",
                                    kind = if (isStepUp) PkStepMarkerKind.DOSE_STEP_UP else PkStepMarkerKind.DOSE_STEP_DOWN,
                                    isWarning = isStepUp,
                                    previousDoseAmount = prevInNewUnit,
                                    newDoseAmount = dose.doseAmount,
                                    doseUnit = dose.doseUnit,
                                )
                            }
                        }
                    }
                }
                prevDose = dose
            }

            // Populate factual active regimen summary per day in [startDay, endDay].
            val lastDoseDate = Instant.ofEpochSecond(sorted.last().takenAtEpochSec).atZone(sorted.last().captureZoneOr(zone)).toLocalDate()
            val activeCutoffDate = lastDoseDate.plusDays(14)
            var stepIdx = -1
            var cursor = startDay
            while (!cursor.isAfter(endDay)) {
                while (stepIdx + 1 < stepIntervals.size && !stepIntervals[stepIdx + 1].first.isAfter(cursor)) {
                    stepIdx++
                }
                val activeStep = if (stepIdx >= 0) stepIntervals[stepIdx] else null
                if (activeStep != null && !cursor.isAfter(activeCutoffDate)) {
                    val weekNum = (ChronoUnit.DAYS.between(activeStep.first, cursor) / 7L).toInt() + 1
                    val label = "$shortName ${formatStepNumber(activeStep.second)} ${activeStep.third.symbol} W$weekNum"
                    regimenByDay.getOrPut(cursor.toString()) { mutableListOf() }.add(label)
                }
                cursor = cursor.plusDays(1)
            }
        }

        // Compute factual day context tags across [startDay, endDay].
        val summariesByIso = safeTelemetryCall(emptyMap()) {
            telemetry.readDailySummaries(startDay.minusDays(7).toString(), endIso)
        }
        val journalByIso = safeTelemetryCall(emptyMap()) {
            telemetry.readJournalConfounders(startIso, endIso)
        }
        val metabolicByIso = store.listMetabolicLogs().associateBy { it.date }
        val windowDosesByIso = lookbackDoses
            .filter { it.takenAtEpochSec in windowStartSec..windowEndSec }
            .groupBy { Instant.ofEpochSecond(it.takenAtEpochSec).atZone(it.captureZoneOr(zone)).toLocalDate().toString() }

        val contextTagsByIso = linkedMapOf<String, Set<String>>()
        var dayCursor = startDay
        while (!dayCursor.isAfter(endDay)) {
            val iso = dayCursor.toString()
            val meta = metabolicByIso[iso]
            val tags = buildDayContextTags(
                daySummary = summariesByIso[iso],
                nightSummary = summariesByIso[dayCursor.plusDays(1).toString()],
                metabolic = meta,
                dayDoses = windowDosesByIso[iso].orEmpty(),
                lastMealEpochSec = meta?.lastMealEpochSec,
                bedtimeEpochSec = meta?.bedtimeEpochSec,
                journalTags = journalByIso[iso].orEmpty(),
                strain7dMean = computeTrailingStrainMean(dayCursor, summariesByIso),
            )
            if (tags.isNotEmpty()) {
                contextTagsByIso[iso] = tags
            }
            dayCursor = dayCursor.plusDays(1)
        }

        val sortedMarkers = markersByDayAndCompound.values.sortedWith(
            compareBy<PkStepMarker> { it.epochSec }.thenBy { it.compoundId },
        )

        PkMultiWeekStepMarkersSnapshot(
            windowStartDayIso = startIso,
            windowEndDayIso = endIso,
            windowDays = windowDays,
            markers = sortedMarkers,
            dayContextTagsByIso = contextTagsByIso,
            activeRegimenSummaryByDayIso = regimenByDay.mapValues { (_, list) -> list.joinToString(" · ") },
            hasMultiWeekRegimen = sortedMarkers.isNotEmpty() ||
                schedules.any { it.active } ||
                dosesByCanonical.isNotEmpty(),
        )
    }

    /**
     * Loads due daily and multi-day/weekly active [DoseSchedule] slots for [day] on [ioDispatcher],
     * computing deterministic `slotKey`s (`sched:<id>:<dayIso>` for daily, `sched:<id>:slot_<idx>`
     * for weekly/multi-day within `[-12h, +48h]`) and excluding slots already confirmed.
     */
    suspend fun loadPendingTodaySchedules(
        day: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        referenceEpochSec: Long = day.atTime(12, 0).atZone(zone).toEpochSecond(),
    ): List<PkPendingScheduleItem> = withContext(ioDispatcher) {
        val activeSchedules = store.activeSchedules()
        if (activeSchedules.isEmpty()) return@withContext emptyList()

        val baseCatalog = catalogProvider()
        val customCompounds = store.listCustomCompounds()
        val overridesByKey = store.listCompoundOverrides().associateBy { it.compoundId.lowercase(Locale.US) }

        val dayStart = day.atStartOfDay(zone).toEpochSecond()
        val dayEnd = day.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
        val nearbyDoses = store.dosesForWindow(dayStart - 48L * 3_600L, dayEnd + 48L * 3_600L)
        val dayIso = day.toString()

        val pending = mutableListOf<PkPendingScheduleItem>()
        for (schedule in activeSchedules) {
            val steps = schedule.steps.sortedBy { it.stepIndex }
            if (steps.isEmpty()) continue

            val spec = resolveEffectiveCompound(schedule.compoundId, customCompounds, overridesByKey, baseCatalog)
            val compoundId = spec?.id ?: schedule.compoundId
            val compoundName = spec?.name ?: schedule.compoundId
            val halfLifeHours = spec?.halfLifeHours ?: 0.0

            val activeStep = resolveScheduleStepAt(schedule, steps, referenceEpochSec)
            val intervalHours = activeStep.intervalHours
            val isWeeklyOrMultiDay = intervalHours > 24.0

            if (!isWeeklyOrMultiDay) {
                val schedStartDay = Instant.ofEpochSecond(schedule.startEpochSec).atZone(zone).toLocalDate()
                if (day.isBefore(schedStartDay)) continue

                val slotKey = dailyScheduleSlotKey(schedule.id, dayIso)
                if (store.findDoseByExternalRef(slotKey) != null) continue
                val alreadyLoggedToday = nearbyDoses.any { d ->
                    d.scheduleId == schedule.id && d.takenAtEpochSec in dayStart..dayEnd
                }
                if (alreadyLoggedToday) continue

                val schedTime = Instant.ofEpochSecond(schedule.startEpochSec).atZone(zone).toLocalTime()
                val scheduledEpochSec = maxOf(
                    schedule.startEpochSec,
                    day.atTime(schedTime).atZone(zone).toEpochSecond(),
                )
                pending.add(
                    PkPendingScheduleItem(
                        scheduleId = schedule.id,
                        slotKey = slotKey,
                        compoundId = compoundId,
                        compoundName = compoundName,
                        doseQuantity = activeStep.doseQuantity,
                        scheduledEpochSec = scheduledEpochSec,
                        stepIndex = activeStep.stepIndex,
                        stepLabel = activeStep.label.ifBlank { activeStep.doseQuantity.formatCompact() },
                        isWeeklyOrMultiDay = false,
                        route = schedule.route,
                        formulation = schedule.formulation,
                        halfLifeHours = halfLifeHours,
                    ),
                )
            } else {
                val intervalSec = (intervalHours * 3_600.0).toLong().coerceAtLeast(86_400L)
                if (referenceEpochSec < schedule.startEpochSec - WEEKLY_EARLY_WINDOW_SEC) continue
                val rawIndex = floor(
                    maxOf(0L, referenceEpochSec - schedule.startEpochSec).toDouble() / intervalSec.toDouble(),
                ).toLong()
                // Check floor slot and next slot (handles [-12h] early window before next tick).
                val matchedSlot = listOf(rawIndex, rawIndex + 1L)
                    .firstOrNull { idx ->
                        val tick = schedule.startEpochSec + idx * intervalSec
                        referenceEpochSec in (tick - WEEKLY_EARLY_WINDOW_SEC)..(tick + WEEKLY_LATE_WINDOW_SEC)
                    } ?: continue

                val tickEpochSec = schedule.startEpochSec + matchedSlot * intervalSec
                val stepAtTick = resolveScheduleStepAt(schedule, steps, tickEpochSec)
                val slotKey = multiDayScheduleSlotKey(schedule.id, matchedSlot)
                if (store.findDoseByExternalRef(slotKey) != null) continue
                val alreadyLoggedForSlot = nearbyDoses.any { d ->
                    d.scheduleId == schedule.id &&
                        abs(d.takenAtEpochSec - tickEpochSec) <= WEEKLY_ALREADY_LOGGED_TOLERANCE_SEC
                }
                if (alreadyLoggedForSlot) continue

                pending.add(
                    PkPendingScheduleItem(
                        scheduleId = schedule.id,
                        slotKey = slotKey,
                        compoundId = compoundId,
                        compoundName = compoundName,
                        doseQuantity = stepAtTick.doseQuantity,
                        scheduledEpochSec = tickEpochSec,
                        stepIndex = stepAtTick.stepIndex,
                        stepLabel = stepAtTick.label.ifBlank { stepAtTick.doseQuantity.formatCompact() },
                        isWeeklyOrMultiDay = true,
                        route = schedule.route,
                        formulation = schedule.formulation,
                        halfLifeHours = halfLifeHours,
                    ),
                )
            }
        }

        pending.sortedWith(compareBy<PkPendingScheduleItem> { it.scheduledEpochSec }.thenBy { it.scheduleId })
    }

    /**
     * Evaluates same-day observational overlap notes relevant to [targetCompoundId] without
     * running a full [load24hSnapshot] (avoids redundant sleep/HR/series/chart work on Dose Detail).
     */
    suspend fun loadSameDayOverlapNotes(
        targetCompoundId: String,
        day: LocalDate,
        catalog: List<PkCompoundSpec>,
        bedtimeEpochSec: Long?,
        zone: ZoneId = ZoneId.systemDefault(),
        stepSec: Long = 900L,
    ): List<PkOverlapNote> = withContext(ioDispatcher) {
        val windowStart = day.atStartOfDay(zone).toEpochSecond()
        val windowEnd = maxOf(
            day.plusDays(1).atStartOfDay(zone).toEpochSecond() + 6L * 3_600L,
            bedtimeEpochSec?.plus(8L * 3_600L) ?: 0L,
        )
        val baseCatalog = catalogProvider()
        val customCompounds = store.listCustomCompounds()
        val overridesList = store.listCompoundOverrides()
        val overridesByKey = overridesList.associateBy { it.compoundId.lowercase(Locale.US) }
        val maxHalfLife = computeMaxHalfLifeHours(catalog, overridesList)
        val lookbackDoses = store.dosesForWindowWithLookback(windowStart, windowEnd, maxHalfLife)

        val dosesByCompoundId = linkedMapOf<String, MutableList<PkDoseInput>>()
        val resolvedSpecsById = linkedMapOf<String, PkCompoundSpec>()
        for (dose in lookbackDoses) {
            val spec = resolveEffectiveCompound(dose.compoundId, customCompounds, overridesByKey, baseCatalog) ?: continue
            val input = dose.toPkDoseInput()
            if (!input.doseUnknown && input.quantity.family != spec.unitFamily) continue
            val minEpoch = compound24hLookbackStartSec(spec, windowStart)
            if (dose.takenAtEpochSec < minEpoch) continue
            resolvedSpecsById.putIfAbsent(spec.id, spec)
            dosesByCompoundId.getOrPut(spec.id) { mutableListOf() }.add(input)
        }
        if (resolvedSpecsById.size < 2) return@withContext emptyList()

        val bodyContext = safeTelemetryCall(PkBodyContext()) { telemetry.readBodyContext() }
        val mealEpochs = collectMealEpochs(listOf(day.minusDays(1), day))
        val curvesByCompoundId = linkedMapOf<String, PkCurveResult>()
        for ((cid, spec) in resolvedSpecsById) {
            curvesByCompoundId[cid] = PkEngine.evaluateCurve(
                compound = spec,
                doses = dosesByCompoundId[cid].orEmpty(),
                startEpochSec = windowStart,
                endEpochSec = windowEnd,
                stepSec = stepSec,
                bodyContext = bodyContext,
                mealEpochsSec = mealEpochs,
            )
        }
        PkOverlapNotes.findOverlapsFromCurves(
            doses = lookbackDoses,
            curvesByCompoundId = curvesByCompoundId,
            catalog = catalog,
            bedtimeEpochSec = bedtimeEpochSec,
        ).filter { note ->
            note.compoundIds.any { it.equals(targetCompoundId, ignoreCase = true) }
        }
    }

    private fun reconcileFoodDays(days: List<LocalDate>, zone: ZoneId): Map<String, List<Long>> {
        val mealEpochsByDay = linkedMapOf<String, List<Long>>()
        val revToken = safeTelemetryCall(null) { telemetry.foodReconcileRevisionToken() }
        for (d in days.distinct()) {
            val dayKey = d.toString()
            if (revToken != null && isFoodDayReconciledForRevision(store, dayKey, revToken)) {
                safeTelemetryCall(null) { telemetry.readFoodDaySnapshot(dayKey) }?.let { snap ->
                    mealEpochsByDay[dayKey] = snap.mealEpochsSec
                }
                continue
            }
            val combined = safeTelemetryCall(null) { telemetry.readFoodDaySnapshot(dayKey) }
            val entries = if (combined != null) {
                mealEpochsByDay[dayKey] = combined.mealEpochsSec
                combined.entries
            } else {
                safeTelemetryCall(null) { telemetry.readFoodEntriesForDay(dayKey) }
            } ?: continue
            try {
                synchronized(CoreFood) {
                    if (revToken == null || revToken == telemetry.foodReconcileRevisionToken()) {
                        PkFoodSyncEngine.reconcileDayInputs(dayKey, entries, store, zone)
                        if (revToken != null) markFoodDayReconciledForRevision(store, dayKey, revToken)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Never break read paths if a single food sync pass encounters malformed data.
            }
        }
        return mealEpochsByDay
    }

    private fun collectMealEpochs(
        days: List<LocalDate>,
        preFetchedMealEpochsByDay: Map<String, List<Long>> = emptyMap(),
        extraEpochs: List<Long> = emptyList(),
        includeMetabolicLogs: Boolean = true,
    ): List<Long> {
        val dayKeys = days.map { it.toString() }.distinct()
        val missingDayKeys = dayKeys.filter { it !in preFetchedMealEpochsByDay }
        val missingEpochs = if (missingDayKeys.isNotEmpty()) {
            safeTelemetryCall(emptyList()) { telemetry.readMealEpochsForDays(missingDayKeys) }
        } else {
            emptyList()
        }
        return buildList {
            for (k in dayKeys) {
                preFetchedMealEpochsByDay[k]?.let(::addAll)
            }
            addAll(missingEpochs)
            addAll(extraEpochs)
            if (includeMetabolicLogs) {
                for (k in dayKeys) {
                    store.metabolicLog(k)?.lastMealEpochSec?.takeIf { it > 0L }?.let(::add)
                }
            }
        }.distinct().sorted()
    }

    private fun evaluateActiveCompoundsForWindow(
        windowStartEpochSec: Long,
        windowEndEpochSec: Long,
        chartStartEpochSec: Long,
        chartEndEpochSec: Long,
        stepSec: Long,
        baseCatalog: List<PkCompoundSpec>,
        customCompounds: List<PkCompoundSpec>,
        overridesByKey: Map<String, PkCompoundOverride>,
        lookbackDoses: List<DoseEvent>,
        bodyContext: PkBodyContext,
        mealEpochs: List<Long>,
    ): List<PkActiveCompoundWindowItem> {
        val dosesByCompoundId = linkedMapOf<String, MutableList<DoseEvent>>()
        val resolvedSpecsById = linkedMapOf<String, PkCompoundSpec>()

        for (dose in lookbackDoses) {
            if (dose.takenAtEpochSec > chartEndEpochSec) continue
            val spec = resolveEffectiveCompound(dose.compoundId, customCompounds, overridesByKey, baseCatalog) ?: continue
            val input = dose.toPkDoseInput()
            if (!input.doseUnknown && input.quantity.family != spec.unitFamily) continue
            val minEpoch = when (spec.model) {
                is KineticModel.HomeostaticIntake,
                is KineticModel.TissueStore,
                -> minOf(chartStartEpochSec, windowStartEpochSec - NON_KINETIC_ACTIVE_PRE_WINDOW_SEC)
                else -> compound24hLookbackStartSec(spec, chartStartEpochSec)
            }
            if (dose.takenAtEpochSec < minEpoch) continue
            resolvedSpecsById.putIfAbsent(spec.id, spec)
            dosesByCompoundId.getOrPut(spec.id) { mutableListOf() }.add(dose)
        }

        val items = mutableListOf<PkActiveCompoundWindowItem>()
        for ((cid, spec) in resolvedSpecsById) {
            val rawDoses = dosesByCompoundId[cid].orEmpty().sortedBy { it.takenAtEpochSec }
            if (rawDoses.isEmpty()) continue
            val primaryDose = rawDoses.lastOrNull { it.takenAtEpochSec <= windowEndEpochSec } ?: rawDoses.last()
            val inputs = rawDoses.map { it.toPkDoseInput() }

            val curve = PkEngine.evaluateCurve(
                compound = spec,
                doses = inputs,
                startEpochSec = chartStartEpochSec,
                endEpochSec = chartEndEpochSec,
                stepSec = stepSec,
                bodyContext = bodyContext,
                mealEpochsSec = mealEpochs,
            )

            val effectiveHalfLife = primaryDose.overrideHalfLifeHours ?: spec.halfLifeHours
            val isLongActingWeekly = spec.model !is KineticModel.SaturableEthanol &&
                effectiveHalfLife != null &&
                effectiveHalfLife > PkSimilarDayMatcher.WEEKLY_LONG_ACTING_HALF_LIFE_HOURS
            val postDoseDay = if (isLongActingWeekly && windowStartEpochSec >= primaryDose.takenAtEpochSec) {
                ((windowStartEpochSec - primaryDose.takenAtEpochSec) / 86_400L).toInt()
            } else {
                null
            }

            when (curve) {
                is PkCurveResult.SystemicMassCurve -> {
                    val startS = sampleSystemicAt(curve, windowStartEpochSec)
                    val endS = sampleSystemicAt(curve, windowEndEpochSec)
                    val peakS = peakSystemicInWindow(curve, windowStartEpochSec, windowEndEpochSec)
                    val thresholdCanonical = maxOf(spec.defaultDose.toCanonical() * 0.01, 1e-4)
                    val peakHighCanonical = peakS.high * curve.displayUnit.toCanonicalFactor
                    if (peakHighCanonical < thresholdCanonical) continue
                    items.add(
                        PkActiveCompoundWindowItem(
                            compoundId = spec.id,
                            compoundName = spec.name,
                            displayUnit = curve.displayUnit,
                            unitLabel = curve.displayUnit.symbol,
                            primaryDoseId = primaryDose.id,
                            primaryDoseTakenAtEpochSec = primaryDose.takenAtEpochSec,
                            primaryDoseAmount = primaryDose.doseAmount,
                            primaryDoseUnit = primaryDose.doseUnit,
                            isKinetic = true,
                            isEthanol = false,
                            isPhaseEnvelope = false,
                            isLongActingWeekly = isLongActingWeekly,
                            postDoseDay = postDoseDay,
                            isRibbonCollapsed = curve.isRibbonCollapsed,
                            provenanceTier = curve.provenanceTier,
                            halfLifeRangeHours = curve.halfLifeRangeHoursUsed,
                            startLow = startS.low,
                            startNominal = startS.nominal,
                            startHigh = startS.high,
                            peakLow = peakS.low,
                            peakNominal = peakS.nominal,
                            peakHigh = peakS.high,
                            peakEpochSec = peakS.epochSec,
                            endLow = endS.low,
                            endNominal = endS.nominal,
                            endHigh = endS.high,
                            curve = curve,
                        ),
                    )
                }
                is PkCurveResult.EthanolBacCurve -> {
                    val startS = sampleEthanolAt(curve, windowStartEpochSec)
                    val endS = sampleEthanolAt(curve, windowEndEpochSec)
                    val peakS = peakEthanolInWindow(curve, windowStartEpochSec, windowEndEpochSec)
                    if (peakS.high < 0.005) continue
                    items.add(
                        PkActiveCompoundWindowItem(
                            compoundId = spec.id,
                            compoundName = spec.name,
                            displayUnit = DoseUnit.G,
                            unitLabel = "g/dL",
                            primaryDoseId = primaryDose.id,
                            primaryDoseTakenAtEpochSec = primaryDose.takenAtEpochSec,
                            primaryDoseAmount = primaryDose.doseAmount,
                            primaryDoseUnit = primaryDose.doseUnit,
                            isKinetic = true,
                            isEthanol = true,
                            isPhaseEnvelope = false,
                            isLongActingWeekly = false,
                            postDoseDay = null,
                            isRibbonCollapsed = false,
                            provenanceTier = spec.provenance.sourceTier,
                            halfLifeRangeHours = null,
                            startLow = startS.low,
                            startNominal = startS.nominal,
                            startHigh = startS.high,
                            peakLow = peakS.low,
                            peakNominal = peakS.nominal,
                            peakHigh = peakS.high,
                            peakEpochSec = peakS.epochSec,
                            endLow = endS.low,
                            endNominal = endS.nominal,
                            endHigh = endS.high,
                            curve = curve,
                            disclaimer = curve.disclaimer,
                        ),
                    )
                }
                is PkCurveResult.PhaseEnvelopeCurve -> {
                    val startS = samplePhaseAt(curve, windowStartEpochSec)
                    val endS = samplePhaseAt(curve, windowEndEpochSec)
                    val peakS = peakPhaseInWindow(curve, windowStartEpochSec, windowEndEpochSec)
                    if (peakS.high < 0.01) continue
                    items.add(
                        PkActiveCompoundWindowItem(
                            compoundId = spec.id,
                            compoundName = spec.name,
                            displayUnit = null,
                            unitLabel = "% phase",
                            primaryDoseId = primaryDose.id,
                            primaryDoseTakenAtEpochSec = primaryDose.takenAtEpochSec,
                            primaryDoseAmount = primaryDose.doseAmount,
                            primaryDoseUnit = primaryDose.doseUnit,
                            isKinetic = true,
                            isEthanol = false,
                            isPhaseEnvelope = true,
                            isLongActingWeekly = false,
                            postDoseDay = null,
                            isRibbonCollapsed = false,
                            provenanceTier = spec.provenance.sourceTier,
                            halfLifeRangeHours = null,
                            startLow = startS.low,
                            startNominal = startS.nominal,
                            startHigh = startS.high,
                            peakLow = peakS.low,
                            peakNominal = peakS.nominal,
                            peakHigh = peakS.high,
                            peakEpochSec = peakS.epochSec,
                            endLow = endS.low,
                            endNominal = endS.nominal,
                            endHigh = endS.high,
                            curve = curve,
                            disclaimer = curve.disclaimer,
                        ),
                    )
                }
                is PkCurveResult.SaturationTimeline,
                is PkCurveResult.NonKinetic,
                -> {
                    if (primaryDose.takenAtEpochSec !in (windowStartEpochSec - NON_KINETIC_ACTIVE_PRE_WINDOW_SEC)..windowEndEpochSec) continue
                    items.add(
                        PkActiveCompoundWindowItem(
                            compoundId = spec.id,
                            compoundName = spec.name,
                            displayUnit = primaryDose.doseUnit,
                            unitLabel = primaryDose.doseUnit.symbol,
                            primaryDoseId = primaryDose.id,
                            primaryDoseTakenAtEpochSec = primaryDose.takenAtEpochSec,
                            primaryDoseAmount = primaryDose.doseAmount,
                            primaryDoseUnit = primaryDose.doseUnit,
                            isKinetic = false,
                            isEthanol = false,
                            isPhaseEnvelope = false,
                            isLongActingWeekly = false,
                            postDoseDay = null,
                            isRibbonCollapsed = true,
                            provenanceTier = spec.provenance.sourceTier,
                            halfLifeRangeHours = null,
                            startLow = primaryDose.doseAmount,
                            startNominal = primaryDose.doseAmount,
                            startHigh = primaryDose.doseAmount,
                            peakLow = primaryDose.doseAmount,
                            peakNominal = primaryDose.doseAmount,
                            peakHigh = primaryDose.doseAmount,
                            peakEpochSec = primaryDose.takenAtEpochSec,
                            endLow = primaryDose.doseAmount,
                            endNominal = primaryDose.doseAmount,
                            endHigh = primaryDose.doseAmount,
                            curve = curve,
                        ),
                    )
                }
            }
        }

        return items.sortedWith(
            compareByDescending<PkActiveCompoundWindowItem> { it.isEthanol }
                .thenByDescending { it.isLongActingWeekly }
                .thenByDescending { it.isKinetic }
                .thenByDescending { it.primaryDoseTakenAtEpochSec }
                .thenBy { it.compoundId },
        )
    }

    private data class CurveSampleRange(
        val epochSec: Long,
        val low: Double,
        val nominal: Double,
        val high: Double,
        val unitLabel: String,
    )

    private fun sampleCurveAt(curve: PkCurveResult, targetEpochSec: Long): CurveSampleRange? = when (curve) {
        is PkCurveResult.SystemicMassCurve -> sampleSystemicAt(curve, targetEpochSec)
        is PkCurveResult.EthanolBacCurve -> sampleEthanolAt(curve, targetEpochSec)
        is PkCurveResult.PhaseEnvelopeCurve -> samplePhaseAt(curve, targetEpochSec)
        is PkCurveResult.SaturationTimeline,
        is PkCurveResult.NonKinetic,
        -> null
    }

    private fun sampleSystemicAt(curve: PkCurveResult.SystemicMassCurve, targetEpochSec: Long): CurveSampleRange {
        val factor = curve.displayUnit.toCanonicalFactor
        val pts = curve.points
        if (pts.isEmpty()) return CurveSampleRange(targetEpochSec, 0.0, 0.0, 0.0, curve.displayUnit.symbol)
        val (l, n, h) = interpolateTriple(
            pts = pts,
            targetEpochSec = targetEpochSec,
            epochOf = { it.epochSec },
            lowOf = { (it.centralLowCanonical ?: it.centralCanonical) / factor },
            nomOf = { it.centralCanonical / factor },
            highOf = { (it.centralHighCanonical ?: it.centralCanonical) / factor },
        )
        return CurveSampleRange(targetEpochSec, l, n, h, curve.displayUnit.symbol)
    }

    private fun peakSystemicInWindow(
        curve: PkCurveResult.SystemicMassCurve,
        startEpochSec: Long,
        endEpochSec: Long,
    ): CurveSampleRange {
        val factor = curve.displayUnit.toCanonicalFactor
        val inWin = curve.points.filter { it.epochSec in startEpochSec..endEpochSec }
        if (inWin.isEmpty()) return sampleSystemicAt(curve, startEpochSec)
        val best = inWin.maxBy { it.centralHighCanonical ?: it.centralCanonical }
        return CurveSampleRange(
            epochSec = best.epochSec,
            low = (best.centralLowCanonical ?: best.centralCanonical) / factor,
            nominal = best.centralCanonical / factor,
            high = (best.centralHighCanonical ?: best.centralCanonical) / factor,
            unitLabel = curve.displayUnit.symbol,
        )
    }

    private fun sampleEthanolAt(curve: PkCurveResult.EthanolBacCurve, targetEpochSec: Long): CurveSampleRange {
        val pts = curve.points
        if (pts.isEmpty()) return CurveSampleRange(targetEpochSec, 0.0, 0.0, 0.0, "g/dL")
        val (l, n, h) = interpolateTriple(
            pts = pts,
            targetEpochSec = targetEpochSec,
            epochOf = { it.epochSec },
            lowOf = { it.mmLowGdL ?: it.michaelisMentenGdL },
            nomOf = { it.michaelisMentenGdL },
            highOf = { it.mmHighGdL ?: it.michaelisMentenGdL },
        )
        return CurveSampleRange(targetEpochSec, l, n, h, "g/dL")
    }

    private fun peakEthanolInWindow(
        curve: PkCurveResult.EthanolBacCurve,
        startEpochSec: Long,
        endEpochSec: Long,
    ): CurveSampleRange {
        val inWin = curve.points.filter { it.epochSec in startEpochSec..endEpochSec }
        if (inWin.isEmpty()) return sampleEthanolAt(curve, startEpochSec)
        val best = inWin.maxBy { it.mmHighGdL ?: it.michaelisMentenGdL }
        return CurveSampleRange(
            epochSec = best.epochSec,
            low = best.mmLowGdL ?: best.michaelisMentenGdL,
            nominal = best.michaelisMentenGdL,
            high = best.mmHighGdL ?: best.michaelisMentenGdL,
            unitLabel = "g/dL",
        )
    }

    private fun samplePhaseAt(curve: PkCurveResult.PhaseEnvelopeCurve, targetEpochSec: Long): CurveSampleRange {
        val pts = curve.points
        if (pts.isEmpty()) return CurveSampleRange(targetEpochSec, 0.0, 0.0, 0.0, "% phase")
        val (l, n, h) = interpolateTriple(
            pts = pts,
            targetEpochSec = targetEpochSec,
            epochOf = { it.epochSec },
            lowOf = { it.centralLowCanonical ?: it.centralCanonical },
            nomOf = { it.centralCanonical },
            highOf = { it.centralHighCanonical ?: it.centralCanonical },
        )
        return CurveSampleRange(targetEpochSec, l, n, h, "% phase")
    }

    private fun peakPhaseInWindow(
        curve: PkCurveResult.PhaseEnvelopeCurve,
        startEpochSec: Long,
        endEpochSec: Long,
    ): CurveSampleRange {
        val inWin = curve.points.filter { it.epochSec in startEpochSec..endEpochSec }
        if (inWin.isEmpty()) return samplePhaseAt(curve, startEpochSec)
        val best = inWin.maxBy { it.centralHighCanonical ?: it.centralCanonical }
        return CurveSampleRange(
            epochSec = best.epochSec,
            low = best.centralLowCanonical ?: best.centralCanonical,
            nominal = best.centralCanonical,
            high = best.centralHighCanonical ?: best.centralCanonical,
            unitLabel = "% phase",
        )
    }

    private inline fun <T> interpolateTriple(
        pts: List<T>,
        targetEpochSec: Long,
        epochOf: (T) -> Long,
        lowOf: (T) -> Double,
        nomOf: (T) -> Double,
        highOf: (T) -> Double,
    ): Triple<Double, Double, Double> {
        if (targetEpochSec <= epochOf(pts.first())) {
            val f = pts.first()
            return Triple(lowOf(f), nomOf(f), highOf(f))
        }
        if (targetEpochSec >= epochOf(pts.last())) {
            val l = pts.last()
            return Triple(lowOf(l), nomOf(l), highOf(l))
        }
        var lo = 0
        var hi = pts.lastIndex
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (epochOf(pts[mid]) <= targetEpochSec) lo = mid else hi = mid
        }
        val p0 = pts[lo]
        val p1 = pts[hi]
        val t0 = epochOf(p0)
        val t1 = epochOf(p1)
        val frac = if (t1 > t0) (targetEpochSec - t0).toDouble() / (t1 - t0).toDouble() else 0.0
        val low = lowOf(p0) + (lowOf(p1) - lowOf(p0)) * frac
        val nom = nomOf(p0) + (nomOf(p1) - nomOf(p0)) * frac
        val high = highOf(p0) + (highOf(p1) - highOf(p0)) * frac
        return Triple(low, nom, high)
    }

    private fun selectNightOutcomeSummary(
        sameDay: PkDaySummaryRaw?,
        nextDay: PkDaySummaryRaw?,
        isPostMidnightPreSleep: Boolean = false,
    ): PkDaySummaryRaw? {
        // In Goose/WHOOP, day D's summary holds sleep/RHR/HRV/Recovery for the night ending on morning D.
        // Daytime/evening doses (hour >= 5) must strictly resolve against nextDay (never leaking prior night).
        // Only post-midnight pre-sleep doses (hour < 5) resolve against sameDay (their upcoming morning wake).
        val target = if (isPostMidnightPreSleep) sameDay else nextDay
        return target?.takeIf { s ->
            s.sleepPerfPct != null ||
                s.asleepMinutes != null ||
                s.deepMinutes != null ||
                s.restingHrBpm != null ||
                s.hrvMs != null ||
                s.recoveryPct != null
        }
    }

    private fun computeTrailingStrainMean(
        day: LocalDate,
        summariesByIso: Map<String, PkDaySummaryRaw>,
    ): Double? {
        val vals = (1L..7L).mapNotNull { offset ->
            summariesByIso[day.minusDays(offset).toString()]?.dayStrain?.takeIf { it.isFinite() && it > 0.0 }
        }
        return vals.takeIf { it.isNotEmpty() }?.average()
    }

    private fun buildDayContextTags(
        daySummary: PkDaySummaryRaw?,
        nightSummary: PkDaySummaryRaw?,
        metabolic: MetabolicDayLog?,
        dayDoses: List<DoseEvent>,
        lastMealEpochSec: Long?,
        bedtimeEpochSec: Long?,
        journalTags: Set<String>,
        strain7dMean: Double?,
    ): Set<String> {
        val tags = linkedSetOf<String>()

        val mealBeforeBedSec = if (lastMealEpochSec != null && bedtimeEpochSec != null && bedtimeEpochSec >= lastMealEpochSec) {
            bedtimeEpochSec - lastMealEpochSec
        } else {
            null
        }
        if ((mealBeforeBedSec != null && mealBeforeBedSec < 7_200L) ||
            metabolic?.confounders?.contains(ConfounderType.LATE_MEAL) == true ||
            PkDayContextTag.LATE_MEAL in journalTags
        ) {
            tags.add(PkDayContextTag.LATE_MEAL)
        }

        val totalEthanolCanonicalMg = dayDoses
            .asSequence()
            .filter { d ->
                !d.doseUnknown &&
                    d.doseUnit.family == UnitFamily.MASS &&
                    PkFoodSyncEngine.canonicalCompoundId(d.compoundId) == PkCompoundCatalog.ETHANOL.id
            }
            .sumOf { d -> DoseQuantity(d.doseAmount, d.doseUnit).toCanonical() }
        val hasAlcoholDose = totalEthanolCanonicalMg >= 10_000.0
        if (hasAlcoholDose ||
            (metabolic?.alcoholUnits ?: 0.0) >= 1.0 ||
            metabolic?.confounders?.contains(ConfounderType.ALCOHOL) == true ||
            PkDayContextTag.ALCOHOL in journalTags
        ) {
            tags.add(PkDayContextTag.ALCOHOL)
        }

        val strain = daySummary?.dayStrain?.takeIf { it.isFinite() }
        val highRelativeStrain = strain != null && strain7dMean != null && strain7dMean > 0.0 && strain > strain7dMean * 1.3
        if ((strain != null && strain >= 16.0) ||
            highRelativeStrain ||
            metabolic?.confounders?.contains(ConfounderType.EXTREME_STRAIN) == true
        ) {
            tags.add(PkDayContextTag.HIGH_STRAIN)
        }

        if (daySummary?.feverFlagged == true ||
            nightSummary?.feverFlagged == true ||
            metabolic?.confounders?.contains(ConfounderType.FEVER) == true ||
            metabolic?.confounders?.contains(ConfounderType.ILLNESS) == true ||
            PkDayContextTag.SICK in journalTags
        ) {
            tags.add(PkDayContextTag.SICK)
        }

        return tags
    }

    private fun resolveScheduleStepAt(
        schedule: DoseSchedule,
        sortedSteps: List<com.noop.biohack.pk.TitrationStep>,
        targetEpochSec: Long,
    ): com.noop.biohack.pk.TitrationStep {
        var cursorSec = schedule.startEpochSec
        for (i in sortedSteps.indices) {
            val step = sortedSteps[i]
            val stepEndSec = cursorSec + step.durationDays.toLong() * 86_400L
            if (i == sortedSteps.lastIndex || targetEpochSec < stepEndSec) {
                return step
            }
            cursorSec = stepEndSec
        }
        return sortedSteps.last()
    }

    private fun fallbackUnknownSpec(dose: DoseEvent): PkCompoundSpec = PkCompoundSpec(
        id = dose.compoundId.ifBlank { "unknown_compound" },
        name = dose.compoundName.ifBlank { dose.compoundId.ifBlank { "Logged Compound" } },
        category = PkCompoundCategory.CUSTOM,
        defaultRoute = dose.route,
        defaultFormulation = dose.formulation,
        unitFamily = dose.doseUnit.family,
        defaultDose = DoseQuantity(dose.doseAmount.coerceAtLeast(1.0), dose.doseUnit),
        model = KineticModel.HomeostaticIntake(
            absorptionWindowHours = null,
            refusalReason = "Unrecognized compound profile; logged for history without fabricating a decay curve.",
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.USER_CUSTOM,
            citation = "User-logged compound entry",
        ),
        qualitativeNotes = "",
    )

    private fun formatStepNumber(value: Double): String {
        val rounded = when {
            value >= 100.0 -> String.format(Locale.US, "%.0f", value)
            value >= 10.0 -> String.format(Locale.US, "%.1f", value)
            else -> String.format(Locale.US, "%.2f", value)
        }
        return if (rounded.contains('.')) rounded.trimEnd('0').trimEnd('.') else rounded
    }

    private inline fun <T> safeTelemetryCall(fallback: T, block: () -> T): T = try {
        block()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        fallback
    }

    companion object {
        const val PLANNED_BEDTIME_HOUR = 23

        /** The one planned bedtime for [day]; screens use this instead of their own `atTime(23, 0)`. */
        fun bedtimeFor(day: LocalDate, zone: ZoneId = ZoneId.systemDefault(), hour: Int = PLANNED_BEDTIME_HOUR): Long =
            day.atTime(hour.coerceIn(0, 23), 0).atZone(zone).toEpochSecond()

        private const val RECONCILE_MEMO_MAX_DAYS_PER_STORE = 64
        private val reconcileMemoLock = Any()
        private val reconciledRevisionByStore = WeakHashMap<BiohackStore, LinkedHashMap<String, String>>()

        private fun isFoodDayReconciledForRevision(
            store: BiohackStore,
            dayKey: String,
            revisionToken: String,
        ): Boolean = synchronized(reconcileMemoLock) {
            reconciledRevisionByStore[store]?.get(dayKey) == revisionToken
        }

        private fun markFoodDayReconciledForRevision(
            store: BiohackStore,
            dayKey: String,
            revisionToken: String,
        ) = synchronized(reconcileMemoLock) {
            val perStore = reconciledRevisionByStore.getOrPut(store) {
                object : LinkedHashMap<String, String>(RECONCILE_MEMO_MAX_DAYS_PER_STORE, 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
                        size > RECONCILE_MEMO_MAX_DAYS_PER_STORE
                }
            }
            perStore[dayKey] = revisionToken
        }

        private const val MIN_NADIR_SAMPLES = 6
        private const val MIN_SLEEP_COVERAGE_SEC = 2L * 3_600L
        private const val NADIR_WINDOW_SEC = 15L * 60L
        private const val MIN_VALID_HR_BPM = 25.0
        private const val MAX_VALID_HR_BPM = 220.0
        private const val CAFFEINE_CARRYOVER_MIN_MG = 0.5
        private const val WEEKLY_EARLY_WINDOW_SEC = 12L * 3_600L
        private const val WEEKLY_LATE_WINDOW_SEC = 48L * 3_600L
        private const val WEEKLY_ALREADY_LOGGED_TOLERANCE_SEC = 36L * 3_600L
        private const val NON_KINETIC_ACTIVE_PRE_WINDOW_SEC = 4L * 3_600L
        // BIO-1: Cap similar-day impact arm at 19 matches (+ thisDayOutcome = 20 max); uncapping inflates blocks FWER to 15.6%.
        private const val IMPACT_ARM_MAX_MATCHES = 19
        private val CAFFEINE_FALLBACK_ALIASES = setOf("coffee", "espresso", "matcha")
        private val JOURNAL_SICK_REGEX = Regex("\\b(?:sick|ill|illness|fever|flu|rest\\s+mode)\\b", RegexOption.IGNORE_CASE)
        private val JOURNAL_ALCOHOL_REGEX = Regex("\\b(?:alcohol|alcoholic|beer|wine|liquor|cocktail|spirits)\\b", RegexOption.IGNORE_CASE)
        private val JOURNAL_LATE_MEAL_REGEX = Regex("\\b(?:late\\s+meal|late\\s+dinner|eat\\s+close\\s+to\\s+bed|ate\\s+close\\s+to\\s+bed)\\b", RegexOption.IGNORE_CASE)

        internal fun classifyJournalQuestionTags(question: String): Set<String> {
            val q = question.trim()
            if (q.isEmpty()) return emptySet()
            val tags = linkedSetOf<String>()
            if (JOURNAL_SICK_REGEX.containsMatchIn(q)) tags.add(PkDayContextTag.SICK)
            if (JOURNAL_ALCOHOL_REGEX.containsMatchIn(q)) tags.add(PkDayContextTag.ALCOHOL)
            if (JOURNAL_LATE_MEAL_REGEX.containsMatchIn(q)) tags.add(PkDayContextTag.LATE_MEAL)
            return tags
        }

        fun dailyScheduleSlotKey(scheduleId: String, dayIso: String): String =
            "sched:$scheduleId:$dayIso"

        fun multiDayScheduleSlotKey(scheduleId: String, slotIndex: Long): String =
            "sched:$scheduleId:slot_$slotIndex"

        /**
         * Per-compound lookback cutoff for 24h curve evaluation so short-acting compounds do not
         * superpose 45 days of negligible doses while long-acting depots retain full steady-state carry-over.
         */
        internal fun compound24hLookbackStartSec(spec: PkCompoundSpec, windowStartEpochSec: Long): Long {
            val lookbackSec = when (val m = spec.model) {
                is KineticModel.Bateman1Comp -> ceil(max(86_400.0, 10.0 * m.halfLifeHours * 3_600.0)).toLong()
                is KineticModel.BimodalRelease -> ceil(max(86_400.0, (m.erLagHours + m.erDurationHours + 10.0 * m.halfLifeHours) * 3_600.0)).toLong()
                is KineticModel.SaturableEthanol -> 48L * 3_600L
                is KineticModel.PhaseEnvelope -> ceil(max(86_400.0, (m.totalMaxMin + m.afterEffectsMaxMin) * 60.0)).toLong()
                is KineticModel.TissueSaturation -> return Long.MIN_VALUE
                is KineticModel.HomeostaticIntake,
                is KineticModel.TissueStore,
                -> 0L
            }
            return if (windowStartEpochSec < Long.MIN_VALUE + lookbackSec) {
                Long.MIN_VALUE
            } else {
                windowStartEpochSec - lookbackSec
            }
        }

        /** Creates an offline Android [PkSnapshotLoader] wired to [BiohackStoreProvider], [PkCatalogRegistry], and `Core*` readers. */
        fun create(
            context: Context,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): PkSnapshotLoader {
            val appContext = context.applicationContext ?: context
            return PkSnapshotLoader(
                store = BiohackStoreProvider.get(appContext),
                telemetry = AndroidPkTelemetrySource(appContext),
                ioDispatcher = ioDispatcher,
                catalogProvider = { PkCatalogRegistry.loadAll(appContext) },
            )
        }

        /**
         * Resolves all curated + reference + custom compounds with any stored personal `USER_OVERRIDE`
         * half-life applied to kinetic models.
         */
        fun resolveAllCompounds(
            customCompounds: List<PkCompoundSpec>,
            overridesByLowerId: Map<String, PkCompoundOverride>,
            baseCatalog: List<PkCompoundSpec> = PkCompoundCatalog.ALL,
        ): List<PkCompoundSpec> {
            val merged = LinkedHashMap<String, PkCompoundSpec>()
            for (spec in baseCatalog) {
                merged[spec.id.lowercase(Locale.US)] = applyOverrideIfPresent(spec, overridesByLowerId)
            }
            for (custom in customCompounds) {
                merged[custom.id.lowercase(Locale.US)] = applyOverrideIfPresent(custom, overridesByLowerId)
            }
            return merged.values.toList()
        }

        /**
         * Resolves a compound ID or alias against custom compounds first, then [baseCatalog]
         * (Tier 1 clinical + bundled CC0 reference), applying any stored per-compound
         * [PkCompoundOverride] for kinetic models.
         */
        fun resolveEffectiveCompound(
            compoundIdOrAlias: String,
            customCompounds: List<PkCompoundSpec>,
            overridesByLowerId: Map<String, PkCompoundOverride>,
            baseCatalog: List<PkCompoundSpec> = PkCompoundCatalog.ALL,
        ): PkCompoundSpec? {
            val norm = compoundIdOrAlias.trim().lowercase(Locale.US)
            if (norm.isEmpty()) return null
            val customMatch = customCompounds.firstOrNull { spec ->
                spec.id.equals(norm, ignoreCase = true) ||
                    spec.aliases.any { it.equals(norm, ignoreCase = true) }
            }
            val base = customMatch
                ?: PkCompoundCatalog.findByIdOrAlias(norm)
                ?: DoseWikiCatalogParser.findByIdOrAlias(baseCatalog, norm)
                ?: if (norm in CAFFEINE_FALLBACK_ALIASES) PkCompoundCatalog.CAFFEINE else null
            if (base == null) return null
            return applyOverrideIfPresent(base, overridesByLowerId)
        }

        private fun applyOverrideIfPresent(
            spec: PkCompoundSpec,
            overridesByLowerId: Map<String, PkCompoundOverride>,
        ): PkCompoundSpec {
            val ov = overridesByLowerId[spec.id.lowercase(Locale.US)] ?: return spec
            if (spec.halfLifeHours == null) return spec
            val note = ov.note.ifBlank { "Personal half-life override supplied by wearer." }
            return spec.withUserOverrideHalfLife(ov.overrideHalfLifeHours, note)
        }

        internal fun matchesCompound(
            candidateId: String,
            target: PkCompoundSpec,
            baseCatalog: List<PkCompoundSpec> = PkCompoundCatalog.ALL,
        ): Boolean {
            val norm = candidateId.trim().lowercase(Locale.US)
            if (norm.isEmpty()) return false
            if (DoseWikiCatalogParser.matchesSpec(target, norm)) return true
            if (target.id.equals(PkCompoundCatalog.CAFFEINE.id, ignoreCase = true) && norm in CAFFEINE_FALLBACK_ALIASES) {
                return true
            }
            val resolved = PkCompoundCatalog.findByIdOrAlias(norm)
                ?: DoseWikiCatalogParser.findByIdOrAlias(baseCatalog, norm)
            return resolved != null && resolved.id.equals(target.id, ignoreCase = true)
        }

        private fun computeMaxHalfLifeHours(
            compounds: List<PkCompoundSpec>,
            overrides: List<PkCompoundOverride>,
        ): Double {
            val maxCatalog = compounds.mapNotNull { it.halfLifeHours }.maxOrNull() ?: 0.0
            val maxOverride = overrides.maxOfOrNull { it.overrideHalfLifeHours } ?: 0.0
            return maxOf(maxCatalog, maxOverride)
        }

        private fun findLatestLinkedBiomarker(
            panels: List<BiomarkerPanel>,
            linkedKey: String,
        ): BiomarkerReading? {
            val targetNorm = linkedKey.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
            return panels
                .flatMap { it.readings }
                .filter { r ->
                    val kNorm = r.markerKey.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
                    val nNorm = r.displayName.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")
                    kNorm == targetNorm || nNorm == targetNorm || nNorm.contains(targetNorm)
                }
                .maxByOrNull { it.date }
        }

        /**
         * Pure 15-minute sliding-window nocturnal RHR nadir offset (hours after sleep onset).
         * Kept local to `com.noop.biohack` so non-UI modules never import `com.noop.ui.*`.
         */
        internal fun computeNocturnalRhrNadirHours(
            sleepStartTs: Long,
            sleepEndTs: Long,
            hrPoints: List<Pair<Long, Double>>,
        ): Double? {
            if (sleepEndTs - sleepStartTs < MIN_SLEEP_COVERAGE_SEC) return null
            val valid = hrPoints
                .asSequence()
                .filter { (ts, bpm) ->
                    ts in sleepStartTs..sleepEndTs &&
                        bpm.isFinite() &&
                        bpm in MIN_VALID_HR_BPM..MAX_VALID_HR_BPM
                }
                .sortedBy { it.first }
                .toList()
            if (valid.size < MIN_NADIR_SAMPLES) return null
            if (valid.last().first - valid.first().first < MIN_SLEEP_COVERAGE_SEC) return null

            var hasMultiSampleWindow = false
            var rightCheck = 0
            for (left in valid.indices) {
                while (rightCheck + 1 < valid.size &&
                    valid[rightCheck + 1].first - valid[left].first <= NADIR_WINDOW_SEC
                ) {
                    rightCheck++
                }
                if (rightCheck > left) {
                    hasMultiSampleWindow = true
                    break
                }
            }
            val minWindowSamples = if (hasMultiSampleWindow) 2 else 1

            var bestMean = Double.POSITIVE_INFINITY
            var bestMidTs = 0.0
            var windowSum = 0.0
            var right = -1
            for (left in valid.indices) {
                while (right + 1 < valid.size &&
                    valid[right + 1].first - valid[left].first <= NADIR_WINDOW_SEC
                ) {
                    right++
                    windowSum += valid[right].second
                }
                val count = right - left + 1
                if (count >= minWindowSamples) {
                    val mean = windowSum / count.toDouble()
                    if (mean < bestMean) {
                        bestMean = mean
                        bestMidTs = (valid[left].first + valid[right].first) / 2.0
                    }
                }
                windowSum -= valid[left].second
            }
            if (!bestMean.isFinite()) return null
            return ((bestMidTs - sleepStartTs.toDouble()) / 3_600.0).coerceAtLeast(0.0)
        }
    }
}
