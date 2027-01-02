package com.noop.ui.today

import com.noop.domain.GooseSessionClocks
import com.noop.data.CoreFoodDay
import com.noop.data.CoreFoodEntry
import com.noop.data.CoreFoodMeal

import android.content.Context
import com.noop.NoopApplication
import com.noop.ProcessSampleDose
import com.noop.ProcessSampleFood
import com.noop.ProcessSampleSession
import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackStore
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.seedSyntheticBiohackDemo
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.biohack.twin.TwinStateId
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import com.noop.biohack.logicalDay
import com.noop.biohack.logicalDayNow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseBadgeTag
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GoosePlaybackOutputStore
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.instruments.Core21GraphWell
import com.noop.ui.twin.TwinStateReadout
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun DoseEvent.toProcessSampleDose(): ProcessSampleDose = ProcessSampleDose(
    id = id,
    compoundId = compoundId,
    label = compoundName,
    amountMg = if (doseUnit.family == UnitFamily.MASS) com.noop.biohack.pk.DoseQuantity(doseAmount, doseUnit).toCanonical() else doseMg,
    takenAtEpochSec = takenAtEpochSec,
    doseAmount = doseAmount,
    doseUnitWire = doseUnit.symbol,
    routeWire = route.name,
    formulationWire = formulation.name,
    fedStateWire = fedState.name,
    halfLifeHours = halfLifeHours,
    overrideHalfLifeHours = overrideHalfLifeHours,
    doseUnknown = doseUnknown,
    note = note,
    scheduleId = scheduleId,
    scheduleSlotKey = externalRefId,
)

/** One ephemeral in-memory dose entry created during an isolated Sample session. */
data class SampleDoseEntry(
    val id: String,
    val compoundId: String,
    val label: String,
    val amountMg: Double,
    val takenAtEpochSec: Long,
)

/** One sleep stage slice in pure epoch seconds (`"light"`, `"deep"`, `"rem"`, or `"wake"`). */
data class SampleSleepStage(
    val stage: String,
    val startSec: Long,
    val endSec: Long,
)

/** Deterministic in-memory fixture record for a single Sample day. */
data class SampleDayRecord(
    val date: LocalDate,
    val dayIso: String,
    val charge: Double,
    val effort: Double,
    val rest: Double,
    val sleepMinutes: Double,
    val deepMinutes: Double,
    val remMinutes: Double,
    val lightMinutes: Double,
    val efficiency: Double,
    val restingHr: Int,
    val hrv: Double,
    val respRate: Double,
    val spo2: Double,
    val skinTempDev: Double,
    val steps: Int,
    val sleepStartSec: Long,
    val sleepEndSec: Long,
    val sleepStages: List<SampleSleepStage>,
    val daytimeStressMean: Double? = null,
    val workouts: List<WorkoutRow>,
    val hrPoints: List<Pair<Long, Double>>,
    val rrPointsMs: List<Pair<Long, Double>>,
    val foodDay: CoreFoodDay,
    val journalCount: Int = 2,
) {
    fun toDailyMetric(deviceId: String = SAMPLE_DEVICE_ID): DailyMetric = DailyMetric(
        deviceId = deviceId,
        day = dayIso,
        totalSleepMin = sleepMinutes,
        efficiency = efficiency,
        deepMin = deepMinutes,
        remMin = remMinutes,
        lightMin = lightMinutes,
        disturbances = 2,
        restingHr = restingHr,
        avgHrv = hrv,
        recovery = charge,
        strain = com.noop.domain.GooseLogic.whoopStrainToStoredEffort(effort),
        exerciseCount = workouts.size,
        spo2Pct = spo2,
        skinTempDevC = skinTempDev,
        respRateBpm = respRate,
        steps = steps,
        activeKcalEst = (effort * 58.0 + 1650.0).roundToInt().toDouble(),
    )
}

/**
 * Rich deterministic 90-day in-memory Sample fixture for all 4 Goose doors (`K7`).
 * Zero SQLite, JNI, or SharedPreferences side effects.
 */
data class SampleDayFixture(
    val anchorDate: LocalDate,
    val zone: ZoneId,
    val days: List<SampleDayRecord>,
    val biohackStore: InMemoryBiohackStore,
    val baselines: Map<String, Double>,
) {
    private val daysByIso: Map<String, SampleDayRecord> = days.associateBy { it.dayIso }
    val anchorRecord: SampleDayRecord = dayFor(anchorDate) ?: days.last()
    val dailyMetrics: List<DailyMetric> = days.map { it.toDailyMetric() }
    val workouts: List<WorkoutRow> = days.flatMap { it.workouts }.sortedByDescending { it.startTs }
    val foodDaysByIso: Map<String, CoreFoodDay> = days.associate { it.dayIso to it.foodDay }

    fun dayFor(date: LocalDate): SampleDayRecord? = daysByIso[date.toString()]

    fun dayForIso(dayIso: String): SampleDayRecord? = daysByIso[dayIso]

    fun heartRateInRange(startSec: Long, endSec: Long): List<Pair<Long, Double>> =
        days.asSequence()
            .flatMap { it.hrPoints.asSequence() }
            .filter { (ts, _) -> ts in startSec..endSec }
            .sortedBy { it.first }
            .toList()

    fun workoutsInRange(startSec: Long, endSec: Long): List<WorkoutRow> =
        workouts.filter { it.endTs >= startSec && it.startTs <= endSec }
            .sortedBy { it.startTs }

    fun mealEpochsForDays(dayKeys: List<String>): List<Long> =
        dayKeys.flatMap { key ->
            foodDaysByIso[key]?.meals?.map { it.start } ?: emptyList()
        }.sorted()
}

/** Ephemeral in-memory state of an isolated Sample session (`M1` #10 / `R1-05`). */
data class SampleSessionSnapshot(
    val active: Boolean = false,
    val sessionGeneration: Long = 0L,
    val selectedDate: LocalDate = logicalDayNow(),
    val themeVariant: String = DEFAULT_THEME,
    val loggedDoses: List<SampleDoseEntry> = emptyList(),
    val removedDoseIds: Set<String> = emptySet(),
    val loggedFoods: List<ProcessSampleFood> = emptyList(),
    val resumeCount: Int = 0,
    val calibrationStatus: GooseCalibrationStatus = GooseCalibrationStatus(validNights = 14, nightsSinceUpdate = 0),
    val twinReadout: TwinStateReadout = TwinStateReadout.live(
        TwinStateId.IDLE_PERCH,
        TwinStateReadout.Signals(heartRateBpm = 56, sleepMinutes = 468.0),
    ),
    val recoveryPct: Double? = 78.0,
    val hrvRmssdMs: Double? = 64.0,
    val restingHrBpm: Int? = 52,
    val sleepMinutes: Double? = 468.0,
    val spo2Pct: Double? = 98.0,
) {
    companion object {
        const val DEFAULT_THEME = ProcessSampleSession.DEFAULT_THEME
    }
}

private class MappedSampleStateFlow(
    private val source: StateFlow<ProcessSampleSession>,
) : StateFlow<SampleSessionSnapshot> {
    override val value: SampleSessionSnapshot
        get() = mapSession(source.value)

    override val replayCache: List<SampleSessionSnapshot>
        get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<SampleSessionSnapshot>): Nothing {
        source.map(::mapSession).distinctUntilChanged().collect(collector)
        throw IllegalStateException("StateFlow collection never completes")
    }

    companion object {
        internal fun mapDose(d: ProcessSampleDose): SampleDoseEntry = SampleDoseEntry(
            id = d.id,
            compoundId = d.compoundId,
            label = d.label,
            amountMg = d.amountMg,
            takenAtEpochSec = d.takenAtEpochSec,
        )

        internal fun mapSession(s: ProcessSampleSession): SampleSessionSnapshot {
            val calibration = GooseCalibrationStatus(validNights = 14, nightsSinceUpdate = 0)
            val readout = calibration.twinReadout(
                isPastDay = false,
                liveState = TwinStateId.IDLE_PERCH,
                signals = TwinStateReadout.Signals(heartRateBpm = 56, sleepMinutes = 468.0),
            )
            return SampleSessionSnapshot(
                active = s.active,
                sessionGeneration = s.sessionGeneration,
                selectedDate = s.selectedDate,
                themeVariant = s.themeVariant,
                loggedDoses = s.loggedDoses.map(::mapDose),
                removedDoseIds = s.removedDoseIds,
                loggedFoods = s.loggedFoods,
                resumeCount = s.resumeCount,
                calibrationStatus = calibration,
                twinReadout = readout,
                recoveryPct = calibration.displayedRecoveryPct(78.0),
                hrvRmssdMs = 64.0,
                restingHrBpm = 52,
                sleepMinutes = 468.0,
                spo2Pct = 98.0,
            )
        }
    }
}

/** Deterministic SplitMix64 generator (`seed = 0x6007_5EEDL`) for Sample Mode telemetry. */
private class SampleRng(seed: Long = 0x6007_5EEDL) {
    private var state = seed

    fun nextUnit(): Double {
        state += -0x61c8864680b583ebL
        var z = state
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        z = z xor (z ushr 31)
        return ((z ushr 11) and 0x1F_FFFF_FFFF_FFFFL).toDouble() / 9007199254740992.0
    }

    fun nextSigned(): Double = nextUnit() * 2.0 - 1.0
}

internal const val SAMPLE_DEVICE_ID = "sample-goose-01"

private const val TOTAL_SAMPLE_DAYS = 90

internal fun buildSampleFixture(
    anchorDate: LocalDate,
    zone: ZoneId = GooseSessionClocks.current().zone,
    session: ProcessSampleSession = ProcessSampleSession(),
): SampleDayFixture {
    val rng = SampleRng()
    val loggedFoodsByDay = session.loggedFoods.groupBy { food ->
        logicalDay(Instant.ofEpochSecond(food.loggedAtEpochSec).atZone(zone)).toString()
    }
    val days = (0 until TOTAL_SAMPLE_DAYS).map { idx ->
        val date = anchorDate.minusDays((TOTAL_SAMPLE_DAYS - 1 - idx).toLong())
        val dayIso = date.toString()
        val isAnchor = date == anchorDate
        val phase = idx * 0.42
        val charge = if (isAnchor) 78.0 else (76.0 + sin(phase) * 9.0 + rng.nextSigned() * 4.0).coerceIn(48.0, 94.0)
        val effort = if (isAnchor) 12.6 else (11.8 + cos(phase * 0.8) * 2.6 + rng.nextSigned() * 0.9).coerceIn(5.4, 17.8)
        val rest = if (isAnchor) 84.0 else (82.0 + sin(phase + 0.5) * 6.0 + rng.nextSigned() * 2.5).coerceIn(66.0, 96.0)
        val sleepMin = if (isAnchor) 468.0 else (452.0 + sin(phase) * 28.0 + rng.nextSigned() * 14.0).coerceIn(365.0, 520.0)
        val deepMin = (sleepMin * (0.19 + rng.nextSigned() * 0.015)).roundToInt().toDouble()
        val remMin = (sleepMin * (0.23 + rng.nextSigned() * 0.015)).roundToInt().toDouble()
        val lightMin = (sleepMin - deepMin - remMin).coerceAtLeast(140.0)
        val efficiency = if (isAnchor) 92.4 else (91.4 + rng.nextSigned() * 2.2).coerceIn(84.0, 96.8)
        val rhr = if (isAnchor) 52 else (53.0 - sin(phase) * 2.2 + rng.nextSigned() * 1.4).roundToInt().coerceIn(47, 61)
        val hrv = if (isAnchor) 64.0 else (63.5 + sin(phase) * 6.8 + rng.nextSigned() * 3.0).coerceIn(46.0, 88.0)
        val respRate = 14.4 + rng.nextSigned() * 0.5
        val spo2 = (98.0 + rng.nextSigned() * 0.6).coerceIn(96.4, 99.5)
        val skinTemp = rng.nextSigned() * 0.22
        val steps = if (isAnchor) 8940 else (8400 + (cos(phase * 0.7) * 2200 + rng.nextSigned() * 900).roundToInt()).coerceIn(4200, 14800)

        val wakeTarget = date.atTime(6, 52).atZone(zone).toEpochSecond()
        val sleepLenSec = (sleepMin * 60.0).roundToInt().toLong()
        val sleepStartSec = wakeTarget - sleepLenSec - 18 * 60L
        val sleepEndSec = wakeTarget
        val spanSec = sleepEndSec - sleepStartSec
        val t1 = sleepStartSec + (spanSec * 0.14).toLong()
        val t2 = sleepStartSec + (spanSec * 0.34).toLong()
        val t3 = sleepStartSec + (spanSec * 0.50).toLong()
        val t4 = sleepStartSec + (spanSec * 0.64).toLong()
        val t5 = sleepStartSec + (spanSec * 0.80).toLong()
        val t6 = sleepStartSec + (spanSec * 0.84).toLong()
        val sleepStages = listOf(
            SampleSleepStage("light", sleepStartSec, t1),
            SampleSleepStage("deep", t1, t2),
            SampleSleepStage("rem", t2, t3),
            SampleSleepStage("light", t3, t4),
            SampleSleepStage("deep", t4, t5),
            SampleSleepStage("wake", t5, t6),
            SampleSleepStage("rem", t6, sleepEndSec),
        )

        val workouts = buildList {
            if (isAnchor || idx % 2 == 0) {
                val wStart = date.atTime(17, 15).atZone(zone).toEpochSecond()
                val durationMin = if (idx % 4 == 0) 48 else 36
                add(
                    WorkoutRow(
                        deviceId = SAMPLE_DEVICE_ID,
                        startTs = wStart,
                        endTs = wStart + durationMin * 60L,
                        sport = when {
                            idx % 4 == 0 -> "Running"
                            idx % 3 == 0 -> "Strength Trainer"
                            else -> "Cycling"
                        },
                        source = "sample-sandbox",
                        durationS = durationMin * 60.0,
                        energyKcal = 310.0 + (idx % 5) * 35.0,
                        avgHr = 138 + (idx % 12),
                        maxHr = 166 + (idx % 10),
                        strain = com.noop.domain.GooseLogic.whoopStrainToStoredEffort((effort * 0.82).coerceIn(6.5, 16.2)),
                        distanceM = if (idx % 3 == 0) null else 6400.0 + (idx % 4) * 850.0,
                        steps = if (idx % 3 == 0) null else 6100,
                    ),
                )
            }
        }

        // Dense 5-min HR curve on recent 6 days so 36h timeline, Sleep, DayTimeline & HealthMonitor all show traces.
        val includeDenseCurve = idx >= TOTAL_SAMPLE_DAYS - 6
        val dayStartSec = date.atStartOfDay(zone).toEpochSecond()
        val hrPoints = if (!includeDenseCurve) {
            emptyList()
        } else {
            (0 until 24 * 60 step 5).map { minute ->
                val ts = dayStartSec + minute * 60L
                val hour = minute / 60.0
                val inSleep = ts in sleepStartSec..sleepEndSec
                val activePeak = if (workouts.any { ts in it.startTs..it.endTs }) 78.0 else 0.0
                val circadian = 14.0 * sin(((hour - 9.0) / 24.0) * Math.PI * 2.0)
                val bpm = if (inSleep) {
                    rhr.toDouble() + 2.0 + sin(minute / 45.0) * 3.5
                } else {
                    rhr.toDouble() + 18.0 + circadian + activePeak + sin(minute / 22.0) * 4.5
                }
                ts to bpm.coerceIn(44.0, 178.0)
            }
        }
        val rrPointsMs = if (idx >= TOTAL_SAMPLE_DAYS - 2) {
            (0 until 120).map { beat ->
                val ts = wakeTarget - 1800L + beat * 15L
                val rr = 1040.0 + sin(beat * 0.28) * 58.0 + cos(beat * 0.11) * 26.0
                ts to rr.coerceIn(680.0, 1320.0)
            }
        } else {
            emptyList()
        }

        val dayFood = buildSampleFoodDay(
            date = date,
            dayIso = dayIso,
            zone = zone,
            loggedFoods = loggedFoodsByDay[dayIso].orEmpty(),
            removedFoodIds = session.removedFoodIds,
        )

        SampleDayRecord(
            date = date,
            dayIso = dayIso,
            charge = charge,
            effort = effort,
            rest = rest,
            sleepMinutes = sleepMin,
            deepMinutes = deepMin,
            remMinutes = remMin,
            lightMinutes = lightMin,
            efficiency = efficiency,
            restingHr = rhr,
            hrv = hrv,
            respRate = respRate,
            spo2 = spo2,
            skinTempDev = skinTemp,
            steps = steps,
            sleepStartSec = sleepStartSec,
            sleepEndSec = sleepEndSec,
            sleepStages = sleepStages,
            daytimeStressMean = null,
            workouts = workouts,
            hrPoints = hrPoints,
            rrPointsMs = rrPointsMs,
            foodDay = dayFood,
            journalCount = if (isAnchor) 3 else if (idx % 3 == 0) 0 else 2,
        )
    }

    val bioStore = InMemoryBiohackStore(emitMutationSignal = false)
    seedSyntheticBiohackDemo(bioStore, anchorDate, skipClockFilter = true)

    // Add 21 days of sample Mg L-Threonate + AM Caffeine so Trends & Journal dose history feel alive.
    for (offset in 1..21) {
        val day = anchorDate.minusDays(offset.toLong())
        val cafId = "sample_caf_$day"
        if (cafId !in session.removedDoseIds) {
            bioStore.logDose(
                DoseEvent(
                    id = cafId,
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 100.0,
                    takenAtEpochSec = day.atTime(8, 25).atZone(zone).toEpochSecond(),
                    halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                    doseAmount = 100.0,
                    doseUnit = DoseUnit.MG,
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.AUTO,
                ),
            )
        }
        val mgId = "sample_mg_$day"
        if (mgId !in session.removedDoseIds) {
            bioStore.logDose(
                DoseEvent(
                    id = mgId,
                    compoundId = "magnesium_l_threonate",
                    compoundName = "Mg L-Threonate",
                    doseMg = 144.0,
                    takenAtEpochSec = day.atTime(21, 40).atZone(zone).toEpochSecond(),
                    halfLifeHours = 6.0,
                    doseAmount = 144.0,
                    doseUnit = DoseUnit.MG,
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.AUTO,
                ),
            )
        }
    }

    // Apply session removals, dismissed schedule slots & append/update ephemeral logged doses inside InMemoryBiohackStore.
    session.removedDoseIds.forEach(bioStore::deleteDose)
    session.dismissedScheduleSlots.forEach { bioStore.suppressExternalRef(it, SLOT_SKIPPED) }
    session.loggedDoses.forEach { d ->
        val spec = ClinicalCatalog.ALL.firstOrNull { it.id == d.compoundId }
        val unit = requireNotNull(DoseUnit.fromCode(d.doseUnitWire)) { "Unrecognized DoseUnit: '${d.doseUnitWire}'" }
        val route = Route.fromCodeOrDefault(d.routeWire)
        val formulation = Formulation.entries.firstOrNull { it.name.equals(d.formulationWire, ignoreCase = true) }
            ?: Formulation.IMMEDIATE_RELEASE
        val fedState = FedState.entries.firstOrNull { it.name.equals(d.fedStateWire, ignoreCase = true) }
            ?: FedState.AUTO
        val event = DoseEvent(
            id = d.id,
            compoundId = d.compoundId,
            compoundName = d.label,
            doseMg = d.amountMg,
            takenAtEpochSec = d.takenAtEpochSec,
            halfLifeHours = d.halfLifeHours ?: spec?.halfLifeHours ?: 0.0,
            doseAmount = d.doseAmount,
            doseUnit = unit,
            route = route,
            formulation = formulation,
            fedState = fedState,
            scheduleId = d.scheduleId,
            doseUnknown = d.doseUnknown,
            note = d.note,
            overrideHalfLifeHours = d.overrideHalfLifeHours,
            sourceKind = if (d.scheduleId != null) DoseSourceKind.SCHEDULE else DoseSourceKind.MANUAL,
            externalRefId = d.scheduleSlotKey,
        )
        if (bioStore.getDoseById(event.id) != null) {
            bioStore.updateDose(event)
        } else {
            bioStore.logDose(event)
        }
    }

    val baselines = mapOf(
        "recovery" to 75.0,
        "strain" to 11.8,
        "sleepMinutes" to 452.0,
        "restingHr" to 53.0,
        "hrv" to 63.5,
        "respRate" to 14.4,
        "spo2" to 98.0,
        "skinTempDev" to 0.0,
        "steps" to 8400.0,
    )

    return SampleDayFixture(
        anchorDate = anchorDate,
        zone = zone,
        days = days,
        biohackStore = bioStore,
        baselines = baselines,
    )
}

private fun buildSampleFoodDay(
    date: LocalDate,
    dayIso: String,
    zone: ZoneId,
    loggedFoods: List<ProcessSampleFood>,
    removedFoodIds: Set<String> = emptySet(),
): CoreFoodDay {
    val breakfastAt = date.atTime(8, 15).atZone(zone).toEpochSecond()
    val lunchAt = date.atTime(12, 45).atZone(zone).toEpochSecond()
    val dinnerAt = date.atTime(19, 10).atZone(zone).toEpochSecond()
    val baseEntries = (listOf(
        CoreFoodEntry(
            id = "sample_food_b_$dayIso",
            loggedAt = breakfastAt,
            day = dayIso,
            meal = "Breakfast",
            foodId = "sample_oats_yogurt",
            name = "Greek yogurt & berries",
            brand = "Sample Kitchen",
            grams = 240.0,
            portionLabel = "1 bowl",
            totals = mapOf("energy_kcal" to 380.0, "protein_g" to 28.0, "carbs_g" to 44.0, "fat_g" to 9.0, "kcal" to 380.0, "protein" to 28.0, "carbs" to 44.0, "fat" to 9.0, "fiber" to 6.5),
            per100g = null,
            origin = "sample",
            healthId = null,
        ),
        CoreFoodEntry(
            id = "sample_food_l_$dayIso",
            loggedAt = lunchAt,
            day = dayIso,
            meal = "Lunch",
            foodId = "sample_salmon_bowl",
            name = "Wild salmon & rice bowl",
            brand = "Sample Kitchen",
            grams = 380.0,
            portionLabel = "1 plate",
            totals = mapOf("energy_kcal" to 680.0, "protein_g" to 46.0, "carbs_g" to 68.0, "fat_g" to 24.0, "kcal" to 680.0, "protein" to 46.0, "carbs" to 68.0, "fat" to 24.0, "fiber" to 8.0),
            per100g = null,
            origin = "sample",
            healthId = null,
        ),
        CoreFoodEntry(
            id = "sample_food_d_$dayIso",
            loggedAt = dinnerAt,
            day = dayIso,
            meal = "Dinner",
            foodId = "sample_chicken_greens",
            name = "Roasted chicken & greens",
            brand = "Sample Kitchen",
            grams = 340.0,
            portionLabel = "1 plate",
            totals = mapOf("energy_kcal" to 590.0, "protein_g" to 48.0, "carbs_g" to 32.0, "fat_g" to 26.0, "kcal" to 590.0, "protein" to 48.0, "carbs" to 32.0, "fat" to 26.0, "fiber" to 7.0),
            per100g = null,
            origin = "sample",
            healthId = null,
        ),
    ) + loggedFoods.map { extra ->
        CoreFoodEntry(
            id = extra.id,
            loggedAt = extra.loggedAtEpochSec,
            day = dayIso,
            meal = extra.mealSlot?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.titlecase(java.util.Locale.US) } ?: "Snack",
            foodId = extra.id,
            name = extra.name,
            brand = "Sample Capture",
            grams = extra.grams,
            portionLabel = null,
            totals = mapOf(
                "energy_kcal" to extra.kcal,
                "protein_g" to extra.proteinG,
                "carbs_g" to extra.carbsG,
                "fat_g" to extra.fatG,
                "kcal" to extra.kcal,
                "protein" to extra.proteinG,
                "carbs" to extra.carbsG,
                "fat" to extra.fatG,
            ),
            per100g = null,
            origin = "sample",
            healthId = null,
        )
    }).filterNot { it.id in removedFoodIds }

    val meals = baseEntries.groupBy { it.meal ?: "Snack" }.map { (kind, entries) ->
        CoreFoodMeal(
            kind = kind,
            start = entries.minOf { it.loggedAt },
            entries = entries,
            totals = sumNutrients(entries.map { it.totals }),
        )
    }.sortedBy { it.start }

    return CoreFoodDay(
        day = dayIso,
        meals = meals,
        totals = sumNutrients(baseEntries.map { it.totals }),
        otherKcal = 1860.0,
        otherSource = "sample-estimate",
    )
}

private fun sumNutrients(maps: List<Map<String, Double>>): Map<String, Double> {
    val result = linkedMapOf<String, Double>()
    maps.forEach { m ->
        m.forEach { (k, v) ->
            result[k] = (result[k] ?: 0.0) + v
        }
    }
    return result
}

/**
 * Zero-write in-memory Sample sandbox (`R1-05` / `M1` #10 / `K7`).
 *
 * Stateless adapter over the process-wide [ProcessSampleSession] owned atomically by
 * [ProcessWriterAdmission]:
 * - Multiple ViewModels sharing the same [ProcessWriterAdmission] observe the exact same active
 *   session, logged doses, removed doses, logged foods, theme, and generation synchronously
 *   without per-VM divergence.
 * - Enters and exits atomically inside [ProcessWriterAdmission.enterSampleMode] /
 *   [ProcessWriterAdmission.exitSampleMode] under `NonCancellable`, so cancellation between
 *   admission and session publication can never leave Sample mode and session state out of sync.
 * - Every simulated action mutates ONLY process in-memory state and drops cleanly on [exit].
 */
class GooseSampleSandbox internal constructor(
    private val writerAdmission: ProcessWriterAdmission,
) {
    init {
        registerStoreProviders()
    }

    val state: StateFlow<SampleSessionSnapshot> = MappedSampleStateFlow(writerAdmission.sampleSession)

    val isActive: Boolean
        get() = writerAdmission.isSampleMode && writerAdmission.sampleSession.value.active

    val currentGeneration: Long
        get() = writerAdmission.currentGeneration()

    fun fixture(
        anchorDate: LocalDate = logicalDayNow(),
        zone: ZoneId = GooseSessionClocks.current().zone,
    ): SampleDayFixture = buildSampleFixture(
        anchorDate = anchorDate,
        zone = zone,
        session = writerAdmission.sampleSession.value,
    )

    /**
     * Drains in-flight live writers via [ProcessWriterAdmission.enterSampleMode], advances writer
     * generation, and atomically activates a fresh process-wide in-memory Sample session.
     */
    suspend fun enter(initialDate: LocalDate = logicalDayNow()): Long =
        writerAdmission.enterSampleMode(initialDate).also { GoosePlaybackOutputStore.clearEphemeralSample() }

    /**
     * Atomically drops all ephemeral in-memory session state and returns [writerAdmission] to live mode.
     * Idempotent across repeated calls: a second exit after returning to live mode does not throw
     * or write anything.
     */
    suspend fun exit(): Long =
        writerAdmission.exitSampleMode().also { GoosePlaybackOutputStore.clearEphemeralSample() }

    /** Pure in-memory dose log while Sample is active; returns null and does nothing outside Sample. */
    fun logDose(
        compoundId: String,
        label: String,
        amountMg: Double,
        takenAtEpochSec: Long,
    ): SampleDoseEntry? = writerAdmission.logSampleDose(
        compoundId = compoundId,
        label = label,
        amountMg = amountMg,
        takenAtEpochSec = takenAtEpochSec,
    )?.let(MappedSampleStateFlow::mapDose)

    /** Pure in-memory dose delete while Sample is active; zero DB or prefs touches. */
    fun removeDose(doseId: String): Boolean =
        writerAdmission.removeSampleDose(doseId)

    /** Pure in-memory undo of the most recent Sample dose; zero DB or prefs touches. */
    fun undoLastDose(): SampleDoseEntry? =
        writerAdmission.undoLastSampleDose()?.let(MappedSampleStateFlow::mapDose)

    /** Pure in-memory food log while Sample is active; zero DB or prefs touches. */
    fun logFood(
        name: String,
        grams: Double,
        kcal: Double,
        proteinG: Double = 0.0,
        carbsG: Double = 0.0,
        fatG: Double = 0.0,
        loggedAtEpochSec: Long = GooseSessionClocks.current().nowSec(),
        mealSlot: String? = null,
    ): Boolean = writerAdmission.logSampleFood(
        name = name,
        grams = grams,
        kcal = kcal,
        proteinG = proteinG,
        carbsG = carbsG,
        fatG = fatG,
        loggedAtEpochSec = loggedAtEpochSec,
        mealSlot = mealSlot,
    ) != null

    /** Pure in-memory food delete while Sample is active; zero DB or prefs touches. */
    fun removeFood(foodId: String): Boolean =
        writerAdmission.removeSampleFood(foodId)

    /** Pure in-memory theme switch while Sample is active; never writes SharedPreferences. */
    fun setThemeVariant(variant: String): Boolean =
        writerAdmission.setSampleThemeVariant(variant)

    /** Pure in-memory lifecycle resume hook while Sample is active; triggers zero live sync/writes. */
    fun onLifecycleResume(): Boolean =
        writerAdmission.recordSampleLifecycleResume()

    /**
     * Returns true ONLY when the process is in live mode AND (if supplied) [expectedGeneration]
     * still matches [writerAdmission]'s current generation. Callers should check this both before
     * and after any suspend point to prevent queued pre-Sample writes from landing after entry.
     */
    fun isLiveEffectPermitted(expectedGeneration: Long? = null): Boolean {
        if (writerAdmission.isSampleMode) return false
        return expectedGeneration == null || writerAdmission.isGenerationCurrent(expectedGeneration)
    }

    /**
     * Executes [block] through [writerAdmission] only when in live mode and [expectedGeneration]
     * is still current. While Sample is active (or when [expectedGeneration] was invalidated by
     * Sample entry/exit or restore), [block] is NEVER invoked.
     */
    suspend fun <T> admitLiveWrite(
        kind: ProcessWriterAdmission.Kind = ProcessWriterAdmission.Kind.LIVE_MUTATION,
        expectedGeneration: Long? = null,
        block: suspend () -> T,
    ): ProcessWriterAdmission.AdmissionResult<T> = writerAdmission.admit(
        kind = kind,
        expectedGeneration = expectedGeneration,
        block = block,
    )

    companion object {
        const val GOALS_DISABLED_MESSAGE = "Goals are disabled in Sample Mode."

        init {
            registerStoreProviders()
        }

        private fun registerStoreProviders() {
            com.noop.data.GooseStoreGateway.sampleBioStoreProvider = { ctx, day ->
                fixtureFor(ctx, day ?: logicalDayNow()).biohackStore
            }
            com.noop.data.GooseStoreGateway.samplePondSeriesTripletProvider = { ctx, fromIso, toIso ->
                val days = fixtureFor(ctx).days.filter { it.dayIso in fromIso..toIso }
                Triple(
                    days.map { com.noop.data.CorePoint(it.dayIso, it.sleepMinutes) },
                    days.map { com.noop.data.CorePoint(it.dayIso, it.charge) },
                    days.map { com.noop.data.CorePoint(it.dayIso, it.effort) },
                )
            }
        }

        fun isSampleActive(context: Context): Boolean =
            NoopApplication.writerAdmissionOrNull(context)?.isSampleMode == true

        fun fixtureFor(
            context: Context,
            anchorDate: LocalDate = logicalDayNow(),
            zone: ZoneId = GooseSessionClocks.current().zone,
        ): SampleDayFixture {
            val admission = NoopApplication.writerAdmissionOrNull(context)
            return buildSampleFixture(
                anchorDate = anchorDate,
                zone = zone,
                session = admission?.sampleSession?.value ?: ProcessSampleSession(),
            )
        }
    }
}

/** Observe transitions too. Reading just once at entry can leave a live observer mounted in Sample. */
@Composable
internal fun rememberVitalsSource(): com.noop.corebridge.VitalsAdapter.Source {
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = context.applicationContext as? NoopApplication
        ?: return com.noop.corebridge.VitalsAdapter.Source.Unavailable
    if (app.isGoldenFixtureProcess) return com.noop.corebridge.VitalsAdapter.Source.Unavailable
    if (app.isSampleProcess) return com.noop.corebridge.VitalsAdapter.Source.Sample
    val mode = app.writerAdmission.sessionMode.collectAsStateWithLifecycle().value
    return if (mode == ProcessWriterAdmission.SessionMode.EPHEMERAL_SAMPLE) {
        com.noop.corebridge.VitalsAdapter.Source.Sandbox
    } else {
        com.noop.corebridge.VitalsAdapter.Source.Live
    }
}
