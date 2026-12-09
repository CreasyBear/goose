package com.noop.biohack

import com.noop.BuildConfig
import com.noop.biohack.pk.DoseNoteMood
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.FoodLogEntryInput
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreRead
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * Scripted synthetic comprehension scenarios defined in `RC-H10` Section 5.
 * Strictly gated behind [BuildConfig.ENABLE_DEMO] — zero personal data, 100% deterministic.
 */
enum class DemoPkScenario {
    /** Scenario A: Late Afternoon Caffeine + 0-tap Espresso vs Deep Sleep & "Other times like this". */
    CAFFEINE_DEEP_SLEEP,

    /** Scenario B: Evening Alcohol (2x Craft IPA 0-tap) + Late Dinner vs Overnight HR & Recovery. */
    ALCOHOL_LATE_DINNER,

    /** Scenario C: 6-Week Tirzepatide SC Titration (2.5 -> 5.0 mg) vs RHR Trend & Tempo Run. */
    TIRZEPATIDE_TITRATION,

    /** Scenario D: NULL / No-Effect L-Theanine 200 mg with flat clean nights & confounded outliers. */
    NULL_L_THEANINE,

    /** Seeds all 4 comprehension scenarios together without ID collisions. */
    ALL,
}

/**
 * Deterministic handles to the seeded scenario dose IDs and timestamps for emulator capture and
 * comprehension verification tests.
 */
data class DemoPkSeedHandles(
    val anchorDay: LocalDate,
    val scenarioAEspressoFoodRef: String,
    val scenarioAAfternoonCaffeineDoseId: String,
    val scenarioBEthanolFoodRef: String,
    val scenarioCTirzepatideScheduleId: String,
    val scenarioCTempoRunDay: LocalDate,
    val scenarioCTempoRunStartEpochSec: Long,
    val scenarioCTempoRunEndEpochSec: Long,
    val scenarioDLTheanineDoseId: String,
    val dailyPendingScheduleIds: List<String>,
)

/**
 * Scripted synthetic comprehension fixture seeder for `RC-H10` Scenarios A, B, C, and D.
 *
 * Hard guardrails:
 * - Strictly gated behind [BuildConfig.ENABLE_DEMO] — a no-op in `full` / production builds.
 * - Zero personal user data; 100% synthetic deterministic fixtures.
 * - Zero `com.noop.ui.*` imports and zero network calls.
 */
object DemoPkScenarios {

    const val SCENARIO_A_ESPRESSO_ENTRY_ID = "demo_h10_food_espresso_am"
    const val SCENARIO_A_AFTERNOON_CAFFEINE_ID = "demo_h10_caff_pm_0"
    const val SCENARIO_B_IPA_ENTRY_ID = "demo_h10_food_craft_ipa_prev"
    const val SCENARIO_C_TIRZ_SCHEDULE_ID = "demo_h10_sched_tirzepatide"
    const val SCENARIO_D_THEANINE_ID = "demo_h10_theanine_0"
    const val DEMO_DAILY_CREATINE_SCHEDULE_ID = "demo_h10_sched_creatine_daily"
    const val DEMO_DAILY_VITD_SCHEDULE_ID = "demo_h10_sched_vitd_daily"

    /**
     * Seeds the requested [scenario] into [store] anchored at [today] when [BuildConfig.ENABLE_DEMO]
     * is `true`. Returns `null` in non-demo builds without mutating [store].
     */
    fun seedIntoStore(
        store: BiohackStore,
        today: LocalDate,
        scenario: DemoPkScenario = DemoPkScenario.ALL,
        zone: ZoneId = ZoneId.systemDefault(),
        clearExisting: Boolean = false,
    ): DemoPkSeedHandles? {
        if (!BuildConfig.ENABLE_DEMO) return null
        if (clearExisting) store.clearAll()
        BiohackStoreProvider.ensureDefaultStack(store)

        val includeAll = scenario == DemoPkScenario.ALL
        if (includeAll || scenario == DemoPkScenario.CAFFEINE_DEEP_SLEEP) {
            seedScenarioA(store, today, zone)
        }
        if (includeAll || scenario == DemoPkScenario.ALCOHOL_LATE_DINNER) {
            seedScenarioB(store, today, zone)
        }
        if (includeAll || scenario == DemoPkScenario.TIRZEPATIDE_TITRATION) {
            seedScenarioC(store, today, zone)
        }
        if (includeAll || scenario == DemoPkScenario.NULL_L_THEANINE) {
            seedScenarioD(store, today, zone)
        }
        if (includeAll) {
            seedDailyPendingRoutineSchedules(store, today, zone)
        }

        val tempoRunDay = today.minusDays(11)
        return DemoPkSeedHandles(
            anchorDay = today,
            scenarioAEspressoFoodRef = "food:$SCENARIO_A_ESPRESSO_ENTRY_ID:caffeine",
            scenarioAAfternoonCaffeineDoseId = SCENARIO_A_AFTERNOON_CAFFEINE_ID,
            scenarioBEthanolFoodRef = "food:$SCENARIO_B_IPA_ENTRY_ID:ethanol",
            scenarioCTirzepatideScheduleId = SCENARIO_C_TIRZ_SCHEDULE_ID,
            scenarioCTempoRunDay = tempoRunDay,
            scenarioCTempoRunStartEpochSec = tempoRunDay.atTime(9, 0).atZone(zone).toEpochSecond(),
            scenarioCTempoRunEndEpochSec = tempoRunDay.atTime(9, 45).atZone(zone).toEpochSecond(),
            scenarioDLTheanineDoseId = SCENARIO_D_THEANINE_ID,
            dailyPendingScheduleIds = listOf(
                DEMO_DAILY_CREATINE_SCHEDULE_ID,
                DEMO_DAILY_VITD_SCHEDULE_ID,
            ),
        )
    }

    /**
     * Builds a deterministic offline [PkTelemetrySource] matching the planted wearable summaries,
     * nocturnal HR traces, food entries, and Tempo Run workout of Scenarios A, B, C, and D.
     * Returns `null` in non-demo builds.
     */
    fun buildSyntheticTelemetrySource(
        today: LocalDate,
        scenario: DemoPkScenario = DemoPkScenario.ALL,
        zone: ZoneId = ZoneId.systemDefault(),
    ): PkTelemetrySource? {
        if (!BuildConfig.ENABLE_DEMO) return null
        return SyntheticScenarioTelemetrySource(today, scenario, zone)
    }

    private fun seedScenarioA(store: BiohackStore, today: LocalDate, zone: ZoneId) {
        // 0-tap Food Log Espresso (double, 56.6 g -> ~120 mg caffeine) at 08:15 on Day 0.
        val espressoEntry = FoodLogEntryInput(
            entryId = SCENARIO_A_ESPRESSO_ENTRY_ID,
            loggedAtEpochSec = today.atTime(8, 15).atZone(zone).toEpochSecond(),
            name = "Espresso (double)",
            grams = 56.6,
        )
        PkFoodSyncEngine.reconcileDayInputs(today.toString(), listOf(espressoEntry), store, zone)

        // Manual Afternoon Coffee / Matcha 110 mg at 16:15 + session note at +30m (16:45).
        val pmTs = today.atTime(16, 15).atZone(zone).toEpochSecond()
        store.logDose(
            DoseEvent(
                id = SCENARIO_A_AFTERNOON_CAFFEINE_ID,
                compoundId = "caffeine",
                compoundName = "Caffeine",
                doseMg = 110.0,
                takenAtEpochSec = pmTs,
                halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                doseAmount = 110.0,
                doseUnit = DoseUnit.MG,
                route = Route.ORAL,
                formulation = Formulation.IMMEDIATE_RELEASE,
                fedState = FedState.AUTO,
                note = "Afternoon coffee",
                sourceKind = DoseSourceKind.MANUAL,
                utcOffsetSeconds = captureOffsetSeconds(pmTs, zone),
            ),
        )
        store.insertDoseNote(
            DoseSessionNote(
                id = "demo_h10_note_caff_pm_1",
                doseId = SCENARIO_A_AFTERNOON_CAFFEINE_ID,
                recordedAtEpochSec = pmTs + 30L * 60L,
                mood = DoseNoteMood.FOCUSED,
                intensity = 4,
                tags = listOf("clean focus"),
                text = "Clean focus, zero jitters",
            ),
        )
        store.saveMetabolicLog(
            MetabolicDayLog(
                date = today.toString(),
                lastMealEpochSec = today.atTime(19, 15).atZone(zone).toEpochSecond(),
                bedtimeEpochSec = today.atTime(23, 0).atZone(zone).toEpochSecond(),
                rhrNadirOffsetHours = 4.9,
                confounders = emptySet(),
            ),
        )

        // 3 historical matching late-afternoon caffeine days (zero confounders) for "Other times like this".
        data class PastCaff(val daysAgo: Long, val hour: Int, val min: Int, val mg: Double, val nadir: Double)
        val pastEntries = listOf(
            PastCaff(6L, 16, 0, 100.0, 4.8),
            PastCaff(12L, 15, 45, 120.0, 4.5),
            PastCaff(19L, 16, 30, 95.0, 4.7),
        )
        for ((idx, item) in pastEntries.withIndex()) {
            val d = today.minusDays(item.daysAgo)
            val ts = d.atTime(item.hour, item.min).atZone(zone).toEpochSecond()
            store.logDose(
                DoseEvent(
                    id = "demo_h10_caff_hist_${idx + 1}",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = item.mg,
                    takenAtEpochSec = ts,
                    halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                    doseAmount = item.mg,
                    doseUnit = DoseUnit.MG,
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.AUTO,
                    note = "Afternoon coffee",
                    utcOffsetSeconds = captureOffsetSeconds(ts, zone),
                ),
            )
            store.saveMetabolicLog(
                MetabolicDayLog(
                    date = d.toString(),
                    lastMealEpochSec = d.atTime(19, 0).atZone(zone).toEpochSecond(),
                    bedtimeEpochSec = d.atTime(23, 0).atZone(zone).toEpochSecond(),
                    rhrNadirOffsetHours = item.nadir,
                    confounders = emptySet(),
                ),
            )
        }
    }

    private fun seedScenarioB(store: BiohackStore, today: LocalDate, zone: ZoneId) {
        val prevDay = today.minusDays(1)
        // 0-tap Food Log: 2x Craft IPA (28 g ethanol measured) at 20:15 on Day -1.
        val ipaEntry = FoodLogEntryInput(
            entryId = SCENARIO_B_IPA_ENTRY_ID,
            loggedAtEpochSec = prevDay.atTime(20, 15).atZone(zone).toEpochSecond(),
            name = "2 x Craft IPA",
            grams = 710.0,
            alcoholGrams = 28.0,
        )
        PkFoodSyncEngine.reconcileDayInputs(prevDay.toString(), listOf(ipaEntry), store, zone)

        // Late dinner at 21:15 (1h 45m before 23:00 sleep onset -> LATE_MEAL confounder).
        store.saveMetabolicLog(
            MetabolicDayLog(
                date = prevDay.toString(),
                lastMealEpochSec = prevDay.atTime(21, 15).atZone(zone).toEpochSecond(),
                bedtimeEpochSec = prevDay.atTime(23, 0).atZone(zone).toEpochSecond(),
                alcoholUnits = 2.0,
                rhrNadirOffsetHours = 5.4,
                confounders = setOf(ConfounderType.ALCOHOL, ConfounderType.LATE_MEAL),
                notes = "2 x Craft IPA + late dinner",
            ),
        )
    }

    private fun seedScenarioC(store: BiohackStore, today: LocalDate, zone: ZoneId) {
        val scheduleStart = today.minusDays(42).atTime(8, 0).atZone(zone).toEpochSecond()
        store.upsertSchedule(
            DoseSchedule(
                id = SCENARIO_C_TIRZ_SCHEDULE_ID,
                compoundId = "tirzepatide_sc",
                startEpochSec = scheduleStart,
                active = true,
                steps = listOf(
                    TitrationStep(0, DoseQuantity(2.5, DoseUnit.MG), 168.0, 28, "2.5 mg weekly"),
                    TitrationStep(1, DoseQuantity(5.0, DoseUnit.MG), 168.0, 28, "5.0 mg weekly"),
                ),
                route = Route.SUBCUTANEOUS,
                formulation = Formulation.IMMEDIATE_RELEASE,
                note = "Synthetic 6-week Tirzepatide titration (Scenario C)",
            ),
        )
        // 4 weekly doses at 2.5 mg (Days -42, -35, -28, -21) + 2 weekly doses at 5.0 mg (Days -14, -7).
        for (week in 0 until 6) {
            val doseMg = if (week < 4) 2.5 else 5.0
            val doseDay = today.minusDays((42 - week * 7).toLong())
            val ts = doseDay.atTime(8, 0).atZone(zone).toEpochSecond()
            val slotKey = PkSnapshotLoader.multiDayScheduleSlotKey(SCENARIO_C_TIRZ_SCHEDULE_ID, week.toLong())
            store.confirmScheduledDose(
                scheduleId = SCENARIO_C_TIRZ_SCHEDULE_ID,
                slotKey = slotKey,
                doseEvent = DoseEvent(
                    id = "demo_h10_tirz_w${week + 1}",
                    compoundId = "tirzepatide_sc",
                    compoundName = "Tirzepatide (SC Weekly)",
                    doseMg = doseMg,
                    takenAtEpochSec = ts,
                    halfLifeHours = 120.0,
                    doseAmount = doseMg,
                    doseUnit = DoseUnit.MG,
                    route = Route.SUBCUTANEOUS,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.FASTED,
                    scheduleId = SCENARIO_C_TIRZ_SCHEDULE_ID,
                    note = if (week == 4) "Step-up 2.5 -> 5.0 mg" else "Weekly scheduled dose",
                    sourceKind = DoseSourceKind.SCHEDULE,
                    externalRefId = slotKey,
                    utcOffsetSeconds = captureOffsetSeconds(ts, zone),
                ),
            )
        }

        // Day -11 (Day 3 peak post-5.0 mg shot): Morning Caffeine 100 mg at 07:30 before 09:00 Tempo Run.
        val tempoDay = today.minusDays(11)
        val tempoCaffTs = tempoDay.atTime(7, 30).atZone(zone).toEpochSecond()
        store.logDose(
            DoseEvent(
                id = "demo_h10_caff_tempo_day",
                compoundId = "caffeine",
                compoundName = "Caffeine",
                doseMg = 100.0,
                takenAtEpochSec = tempoCaffTs,
                halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                doseAmount = 100.0,
                doseUnit = DoseUnit.MG,
                route = Route.ORAL,
                formulation = Formulation.IMMEDIATE_RELEASE,
                fedState = FedState.FASTED,
                note = "Pre-run espresso",
                utcOffsetSeconds = captureOffsetSeconds(tempoCaffTs, zone),
            ),
        )
    }

    private fun seedScenarioD(store: BiohackStore, today: LocalDate, zone: ZoneId) {
        // Day 0: L-Theanine 200 mg at 21:30.
        val day0Ts = today.atTime(21, 30).atZone(zone).toEpochSecond()
        store.logDose(
            DoseEvent(
                id = SCENARIO_D_THEANINE_ID,
                compoundId = "l_theanine",
                compoundName = "L-Theanine",
                doseMg = 200.0,
                takenAtEpochSec = day0Ts,
                halfLifeHours = 1.1,
                doseAmount = 200.0,
                doseUnit = DoseUnit.MG,
                route = Route.ORAL,
                formulation = Formulation.IMMEDIATE_RELEASE,
                fedState = FedState.AUTO,
                note = "Evening L-Theanine",
                utcOffsetSeconds = captureOffsetSeconds(day0Ts, zone),
            ),
        )

        // 4 historical L-Theanine 200 mg nights (2 clean flat baseline + 2 visibly confounded).
        data class PastTheanine(
            val daysAgo: Long,
            val hour: Int,
            val min: Int,
            val confounders: Set<ConfounderType>,
            val lastMealHour: Int,
            val lastMealMin: Int,
            val alcoholUnits: Double = 0.0,
        )
        val past = listOf(
            PastTheanine(4L, 21, 20, emptySet(), 19, 0),
            PastTheanine(9L, 21, 40, setOf(ConfounderType.EXTREME_STRAIN, ConfounderType.LATE_MEAL), 21, 30),
            PastTheanine(15L, 21, 15, emptySet(), 18, 45),
            PastTheanine(21L, 21, 50, setOf(ConfounderType.ALCOHOL), 19, 15, alcoholUnits = 2.0),
        )
        for ((idx, item) in past.withIndex()) {
            val d = today.minusDays(item.daysAgo)
            val histTs = d.atTime(item.hour, item.min).atZone(zone).toEpochSecond()
            store.logDose(
                DoseEvent(
                    id = "demo_h10_theanine_hist_${idx + 1}",
                    compoundId = "l_theanine",
                    compoundName = "L-Theanine",
                    doseMg = 200.0,
                    takenAtEpochSec = histTs,
                    halfLifeHours = 1.1,
                    doseAmount = 200.0,
                    doseUnit = DoseUnit.MG,
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.AUTO,
                    note = "Synthetic historical L-Theanine",
                    utcOffsetSeconds = captureOffsetSeconds(histTs, zone),
                ),
            )
            store.saveMetabolicLog(
                MetabolicDayLog(
                    date = d.toString(),
                    lastMealEpochSec = d.atTime(item.lastMealHour, item.lastMealMin).atZone(zone).toEpochSecond(),
                    bedtimeEpochSec = d.atTime(23, 0).atZone(zone).toEpochSecond(),
                    alcoholUnits = item.alcoholUnits,
                    rhrNadirOffsetHours = if (item.confounders.isEmpty()) 3.4 else 5.1,
                    confounders = item.confounders,
                ),
            )
        }
    }

    private fun seedDailyPendingRoutineSchedules(store: BiohackStore, today: LocalDate, zone: ZoneId) {
        val startEpoch = today.minusDays(14).atTime(8, 0).atZone(zone).toEpochSecond()
        store.upsertSchedule(
            DoseSchedule(
                id = DEMO_DAILY_CREATINE_SCHEDULE_ID,
                compoundId = "creatine_monohydrate",
                startEpochSec = startEpoch,
                active = true,
                steps = listOf(TitrationStep(0, DoseQuantity(5.0, DoseUnit.G), 24.0, 365, "5 g daily")),
                route = Route.ORAL,
                note = "Synthetic daily morning stack",
            ),
        )
        store.upsertSchedule(
            DoseSchedule(
                id = DEMO_DAILY_VITD_SCHEDULE_ID,
                compoundId = "vitamin_d3",
                startEpochSec = startEpoch,
                active = true,
                steps = listOf(TitrationStep(0, DoseQuantity(4_000.0, DoseUnit.IU), 24.0, 365, "4000 IU daily")),
                route = Route.ORAL,
                note = "Synthetic daily morning stack",
            ),
        )
    }

    private class SyntheticScenarioTelemetrySource(
        private val today: LocalDate,
        private val scenario: DemoPkScenario,
        private val zone: ZoneId,
    ) : PkTelemetrySource {

        private val summariesByDay: Map<String, PkDaySummaryRaw> = buildSummaries()
        private val foodEntriesByDay: Map<String, List<FoodLogEntryInput>> = buildFoodEntries()
        private val mealsByDay: Map<String, List<Long>> = buildMeals()
        private val workouts: List<PkWorkoutSummaryRaw> = buildWorkouts()

        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")

        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> =
            dayKeys.flatMap { mealsByDay[it].orEmpty() }.distinct().sorted()

        override fun readFoodEntriesForDay(dayKey: String): List<FoodLogEntryInput>? =
            foodEntriesByDay[dayKey] ?: emptyList()

        override fun readDailySeries(
            metric: CoreRead.Metric,
            fromDayIso: String,
            toDayIso: String,
        ): Map<String, Double> = summariesByDay
            .filterKeys { it in fromDayIso..toDayIso }
            .mapNotNull { (dayIso, row) ->
                val value = when (metric) {
                    CoreRead.Metric.RestingHr -> row.restingHrBpm
                    CoreRead.Metric.Hrv -> row.hrvMs
                    CoreRead.Metric.Charge -> row.recoveryPct
                    CoreRead.Metric.Effort -> row.dayStrain
                    CoreRead.Metric.Rest -> row.sleepPerfPct
                    CoreRead.Metric.SleepMinutes -> row.asleepMinutes
                    else -> null
                }
                value?.let { dayIso to it }
            }
            .toMap()

        override fun readDaySummary(dayIso: String): PkDaySummaryRaw? = summariesByDay[dayIso]

        override fun readDailySummaries(fromDayIso: String, toDayIso: String): Map<String, PkDaySummaryRaw> =
            summariesByDay.filterKeys { it in fromDayIso..toDayIso }

        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw {
            val sleepStart = day.atTime(23, 0).atZone(zone).toEpochSecond()
            val sleepEnd = day.plusDays(1).atTime(6, 40).atZone(zone).toEpochSecond()
            val targetNadirHours = when (day) {
                today.minusDays(1) -> 5.4 // Scenario B: alcohol + late meal delayed nadir
                today -> if (scenario == DemoPkScenario.NULL_L_THEANINE) 3.4 else 4.9
                else -> 3.5
            }
            val baseBpm = if (day == today.minusDays(1)) 60.0 else 54.0
            val hrPoints = (0..15).map { idx ->
                val ts = sleepStart + idx * 1_800L
                val hrs = idx * 0.5
                val bpm = baseBpm + abs(hrs - targetNadirHours) * 2.2
                ts to bpm
            }
            return PkNocturnalSleepRaw(sleepStart, sleepEnd, hrPoints)
        }

        override fun readWorkoutsInWindow(startEpochSec: Long, endEpochSec: Long): List<PkWorkoutSummaryRaw> =
            workouts.filter { it.startEpochSec <= endEpochSec && it.endEpochSec >= startEpochSec }

        override fun readHeartRateWindow(startEpochSec: Long, endEpochSec: Long): List<Pair<Long, Double>> {
            val tempo = workouts.firstOrNull()
            if (tempo != null && startEpochSec <= tempo.endEpochSec && endEpochSec >= tempo.startEpochSec) {
                return (0..9).map { idx ->
                    val ts = tempo.startEpochSec + idx * 300L
                    ts to (156.0 + (idx % 4) * 3.0)
                }
            }
            val span = (endEpochSec - startEpochSec).coerceAtLeast(300L)
            val steps = (span / 1_800L).toInt().coerceIn(2, 16)
            return (0..steps).map { idx ->
                val ts = startEpochSec + idx * 1_800L
                val hrs = idx * 0.5
                val targetNadir = if (startEpochSec >= today.minusDays(1).atTime(22, 0).atZone(zone).toEpochSecond() &&
                    startEpochSec < today.atTime(12, 0).atZone(zone).toEpochSecond()
                ) {
                    5.4
                } else {
                    4.9
                }
                val base = if (targetNadir > 5.0) 60.0 else 55.0
                ts to (base + abs(hrs - targetNadir) * 2.0)
            }
        }

        override fun readDaytimeStressMean(dayIso: String): Double = 1.4

        private fun buildFoodEntries(): Map<String, List<FoodLogEntryInput>> {
            val map = linkedMapOf<String, MutableList<FoodLogEntryInput>>()
            val includeAll = scenario == DemoPkScenario.ALL
            if (includeAll || scenario == DemoPkScenario.CAFFEINE_DEEP_SLEEP) {
                map.getOrPut(today.toString()) { mutableListOf() }.add(
                    FoodLogEntryInput(
                        entryId = SCENARIO_A_ESPRESSO_ENTRY_ID,
                        loggedAtEpochSec = today.atTime(8, 15).atZone(zone).toEpochSecond(),
                        name = "Espresso (double)",
                        grams = 56.6,
                    ),
                )
            }
            if (includeAll || scenario == DemoPkScenario.ALCOHOL_LATE_DINNER) {
                val prev = today.minusDays(1)
                map.getOrPut(prev.toString()) { mutableListOf() }.addAll(
                    listOf(
                        FoodLogEntryInput(
                            entryId = SCENARIO_B_IPA_ENTRY_ID,
                            loggedAtEpochSec = prev.atTime(20, 15).atZone(zone).toEpochSecond(),
                            name = "2 x Craft IPA",
                            grams = 710.0,
                            alcoholGrams = 28.0,
                        ),
                        FoodLogEntryInput(
                            entryId = "demo_h10_food_late_dinner_prev",
                            loggedAtEpochSec = prev.atTime(21, 15).atZone(zone).toEpochSecond(),
                            name = "Dinner Plate",
                            grams = 450.0,
                        ),
                    ),
                )
            }
            return map
        }

        private fun buildMeals(): Map<String, List<Long>> {
            val prev = today.minusDays(1)
            return mapOf(
                prev.toString() to listOf(
                    prev.atTime(13, 0).atZone(zone).toEpochSecond(),
                    prev.atTime(21, 15).atZone(zone).toEpochSecond(),
                ),
                today.toString() to listOf(
                    today.atTime(8, 15).atZone(zone).toEpochSecond(),
                    today.atTime(13, 0).atZone(zone).toEpochSecond(),
                    today.atTime(19, 15).atZone(zone).toEpochSecond(),
                ),
            )
        }

        private fun buildWorkouts(): List<PkWorkoutSummaryRaw> {
            val tempoDay = today.minusDays(11)
            return listOf(
                PkWorkoutSummaryRaw(
                    id = "demo_h10_workout_tempo_run",
                    sport = "Tempo Run",
                    startEpochSec = tempoDay.atTime(9, 0).atZone(zone).toEpochSecond(),
                    endEpochSec = tempoDay.atTime(9, 45).atZone(zone).toEpochSecond(),
                    strain = 63.8, // 0–100 stored Effort -> 13.4/21 Borg strain
                    avgHr = 161,
                    maxHr = 179,
                ),
            )
        }

        private fun buildSummaries(): Map<String, PkDaySummaryRaw> {
            val map = linkedMapOf<String, PkDaySummaryRaw>()
            // Populate 56-day baseline with Scenario C Tirzepatide RHR progression:
            // pre-start (days -56..-43): RHR 52, HRV 68
            // 2.5 mg (days -42..-15): RHR 54, HRV 65
            // 5.0 mg (days -14..0): RHR 57.5, HRV 59
            for (daysAgo in 56 downTo 0) {
                val d = today.minusDays(daysAgo.toLong())
                val (rhr, hrv, rec) = when {
                    daysAgo > 42 -> Triple(52.0, 68.0, 78.0)
                    daysAgo > 14 -> Triple(54.0, 65.0, 74.0)
                    else -> Triple(57.5, 59.0, 68.0)
                }
                map[d.toString()] = PkDaySummaryRaw(
                    dayIso = d.toString(),
                    sleepPerfPct = 82.0,
                    asleepMinutes = 445.0,
                    deepMinutes = 86.0,
                    remMinutes = 98.0,
                    restingHrBpm = rhr,
                    hrvMs = hrv,
                    recoveryPct = rec,
                    dayStrain = 10.5,
                )
            }

            // Scenario B: Day 0 morning wake reflects Day -1 alcohol + late dinner night.
            if (scenario == DemoPkScenario.ALL || scenario == DemoPkScenario.ALCOHOL_LATE_DINNER) {
                map[today.toString()] = PkDaySummaryRaw(
                    dayIso = today.toString(),
                    sleepPerfPct = 66.0,
                    asleepMinutes = 398.0,
                    deepMinutes = 62.0,
                    remMinutes = 54.0,
                    restingHrBpm = 60.0,
                    hrvMs = 44.0,
                    recoveryPct = 38.0,
                    dayStrain = 10.8,
                )
            }

            // Scenario A: Day 0 night (stored on Day +1 wake) & 3 historical caffeine nights (stored on d+1).
            if (scenario == DemoPkScenario.ALL || scenario == DemoPkScenario.CAFFEINE_DEEP_SLEEP) {
                map[today.plusDays(1).toString()] = PkDaySummaryRaw(
                    dayIso = today.plusDays(1).toString(),
                    sleepPerfPct = 68.0,
                    asleepMinutes = 432.0,
                    deepMinutes = 46.0,
                    remMinutes = 84.0,
                    restingHrBpm = 55.0,
                    hrvMs = 51.0,
                    recoveryPct = 54.0,
                    dayStrain = 10.2,
                )
                // Historical caffeine nights (d = -6 -> wake -5, d = -12 -> wake -11, d = -19 -> wake -18).
                map[today.minusDays(5).toString()] = PkDaySummaryRaw(
                    dayIso = today.minusDays(5).toString(),
                    sleepPerfPct = 65.0, asleepMinutes = 420.0, deepMinutes = 44.0, remMinutes = 80.0,
                    restingHrBpm = 56.0, hrvMs = 49.0, recoveryPct = 52.0, dayStrain = 10.0,
                )
                map[today.minusDays(11).toString()] = PkDaySummaryRaw(
                    dayIso = today.minusDays(11).toString(),
                    sleepPerfPct = 71.0, asleepMinutes = 438.0, deepMinutes = 52.0, remMinutes = 86.0,
                    restingHrBpm = 54.0, hrvMs = 54.0, recoveryPct = 58.0, dayStrain = 13.4,
                )
                map[today.minusDays(18).toString()] = PkDaySummaryRaw(
                    dayIso = today.minusDays(18).toString(),
                    sleepPerfPct = 69.0, asleepMinutes = 428.0, deepMinutes = 49.0, remMinutes = 82.0,
                    restingHrBpm = 55.0, hrvMs = 52.0, recoveryPct = 55.0, dayStrain = 10.4,
                )
            }

            // Scenario D: NULL L-Theanine nights (when isolated or overlaid on distinct historical days).
            if (scenario == DemoPkScenario.NULL_L_THEANINE) {
                map[today.plusDays(1).toString()] = PkDaySummaryRaw(
                    dayIso = today.plusDays(1).toString(),
                    sleepPerfPct = 82.0, asleepMinutes = 450.0, deepMinutes = 86.0, remMinutes = 98.0,
                    restingHrBpm = 53.0, hrvMs = 65.0, recoveryPct = 76.0, dayStrain = 10.2,
                )
            }
            if (scenario == DemoPkScenario.ALL || scenario == DemoPkScenario.NULL_L_THEANINE) {
                // Day -4 (wake Day -3): clean flat baseline
                map[today.minusDays(3).toString()] = PkDaySummaryRaw(
                    dayIso = today.minusDays(3).toString(),
                    sleepPerfPct = 85.0, asleepMinutes = 460.0, deepMinutes = 91.0, remMinutes = 102.0,
                    restingHrBpm = 52.0, hrvMs = 70.0, recoveryPct = 82.0, dayStrain = 9.8,
                )
                // Day -9 (HIGH_STRAIN + LATE_MEAL -> wake Day -8): visibly confounded bad night
                map[today.minusDays(9).toString()] = map[today.minusDays(9).toString()]!!.copy(dayStrain = 17.6)
                map[today.minusDays(8).toString()] = PkDaySummaryRaw(
                    dayIso = today.minusDays(8).toString(),
                    sleepPerfPct = 64.0, asleepMinutes = 390.0, deepMinutes = 58.0, remMinutes = 70.0,
                    restingHrBpm = 57.0, hrvMs = 55.0, recoveryPct = 49.0, dayStrain = 9.2,
                )
                // Day -15 (wake Day -14): clean flat baseline
                map[today.minusDays(14).toString()] = PkDaySummaryRaw(
                    dayIso = today.minusDays(14).toString(),
                    sleepPerfPct = 81.0, asleepMinutes = 444.0, deepMinutes = 84.0, remMinutes = 96.0,
                    restingHrBpm = 53.0, hrvMs = 63.0, recoveryPct = 74.0, dayStrain = 10.6,
                )
                // Day -21 (ALCOHOL -> wake Day -20): mildly impacted confounded night
                map[today.minusDays(20).toString()] = PkDaySummaryRaw(
                    dayIso = today.minusDays(20).toString(),
                    sleepPerfPct = 78.0, asleepMinutes = 430.0, deepMinutes = 79.0, remMinutes = 88.0,
                    restingHrBpm = 54.0, hrvMs = 64.0, recoveryPct = 71.0, dayStrain = 10.1,
                )
            }
            return map
        }
    }
}
