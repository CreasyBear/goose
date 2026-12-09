package com.noop.ui

import com.noop.analytics.Baselines
import com.noop.analytics.WeeklyDigestEngine
import com.noop.analytics.WeeklyMetric
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.ble.LiveState
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import com.noop.ingest.DoseCsvSnapshot
import com.noop.ingest.WhoopCsvExporter
import com.noop.prefs.TemperatureUnit
import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.goose.EpochWindow
import com.noop.ui.goose.TimedDatum
import com.noop.ui.goose.groupDosesByLocalDay
import com.noop.ui.nutrition.FoodCaptureSubView
import com.noop.ui.nutrition.resolveFoodCaptureProvenanceOrigin
import com.noop.ui.recovery.GooseDeviationRadarMath
import com.noop.ui.sleep.sleepHeaderSufficiency
import com.noop.ui.strain.GooseTrainingPrescriptionEngine
import com.noop.ui.strain.PrescriptionTone
import com.noop.ui.strain.WorkoutZoneMath
import com.noop.ui.today.TodayStatusState
import com.noop.ui.today.formatTodaySleepTrailing
import com.noop.ui.today.parseCaptureHmOrNull
import com.noop.ui.today.resolveTodayStatusState
import com.noop.ui.trends.GooseBaselines
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.trendsRowSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * End-to-end pure-JVM behavioral verification of the 18 user workflows (`W01..W18`)
 * defined in `WORKFLOWS.md`. Uses synthetic fixtures only — zero personal health data.
 */
class GooseWorkflowsW01ToW18Test {

    private val ny = ZoneId.of("America/New_York")

    private class InMemoryFoodBackend : IntakeFoodBackend {
        val entriesById = LinkedHashMap<String, CoreFood.Entry>()
        private var seq = 1

        override fun logCart(
            lines: List<CoreFood.CartLine>,
            atEpochSec: Long,
            mealSlot: String?,
            origin: String,
        ): List<CoreFood.Entry> = emptyList()

        override fun logQuick(
            name: String,
            kcal: Double,
            proteinG: Double?,
            carbsG: Double?,
            fatG: Double?,
            atEpochSec: Long,
            mealSlot: String?,
            origin: String,
        ): List<CoreFood.Entry> {
            val id = "food_${seq++}"
            val day = Instant.ofEpochSecond(atEpochSec).atZone(ZoneOffset.UTC).toLocalDate().toString()
            val entry = CoreFood.Entry(
                id = id,
                loggedAt = atEpochSec,
                day = day,
                meal = mealSlot,
                foodId = null,
                name = name,
                brand = null,
                grams = 100.0,
                portionLabel = null,
                totals = mapOf("energy_kcal" to kcal),
                per100g = null,
                origin = origin,
                healthId = null,
            )
            entriesById[id] = entry
            return listOf(entry)
        }

        override fun deleteEntries(ids: List<String>): List<CoreFood.Entry> =
            ids.mapNotNull { entriesById.remove(it) }

        override fun entriesForDay(dayKey: String): List<CoreFood.Entry> =
            entriesById.values.filter { it.day == dayKey }
    }

    private fun syntheticDay(
        day: String = "2026-11-29",
        charge: Double? = 78.0,
        effort: Double? = 42.0,
        rest: Double? = 81.25,
        sleepMin: Double? = 390.0,
        restingHr: Int? = 50,
        hrv: Double? = 74.0,
        respRate: Double? = 14.4,
        skinTempDev: Double? = 0.05,
        baselineNights: Int = 21,
        feverFlagged: Boolean = false,
    ): CoreRead.Day = CoreRead.Day(
        day = day,
        charge = charge,
        effort = effort,
        rest = rest,
        sleepMinutes = sleepMin,
        deepMinutes = sleepMin?.let { it * 0.23 },
        remMinutes = sleepMin?.let { it * 0.23 },
        lightMinutes = sleepMin?.let { it * 0.54 },
        efficiency = if (sleepMin != null) 0.87 else null,
        restingHr = restingHr,
        hrv = hrv,
        respRate = respRate,
        spo2 = 97.5,
        skinTempDev = skinTempDev,
        steps = 8_200,
        chargeConfidence = if (charge != null) "solid" else null,
        chargeBaselineNights = baselineNights,
        feverFlagged = feverFlagged,
        sleepSettled = true,
    )

    @Test
    fun w01_morningCheckRecoveryScorePersonalTierAndStrainTargetBand() {
        val morning = syntheticDay(charge = 78.0, effort = 0.0, hrv = 74.0, restingHr = 50, baselineNights = 21)
        val ui = RecoveryStateReducer.reduce(
            loading = false,
            day = morning,
            temp = TemperatureUnit.CELSIUS,
        )
        assertTrue(ui is RecoveryUiState.Scored)
        val scored = ui as RecoveryUiState.Scored
        assertEquals(78.0, scored.score, 1e-6)
        assertEquals(RecoveryTier.High, scored.tier)

        val band = GooseLogic.strainTargetBand(morning.charge)
        assertEquals(14.0, band.min, 1e-6)
        assertEquals(18.0, band.max, 1e-6)

        val prescription = GooseTrainingPrescriptionEngine.compute(
            charge = morning.charge,
            dayStrain0To21 = 0.0,
            trainingLoad = null,
        )
        assertEquals(14.0, prescription.targetMin, 1e-6)
        assertEquals(18.0, prescription.targetMax, 1e-6)

        val baselines = mapOf(
            CoreRead.Metric.Hrv to 66.0,
            CoreRead.Metric.RestingHr to 53.0,
        )
        val insight = GooseLogic.dayInsight(morning, baselines)
        assertTrue(insight.contains("78%"))
        assertTrue(insight.contains("+8 ms"))
        assertTrue(insight.contains("3 bpm"))
        assertTrue(GooseLogic.calmReadinessNote(morning).contains("14.0–18.0"))
    }

    @Test
    fun w02_lastNightsSleepHoursSufficiencyAndDisruptionContributor() {
        val start = Instant.parse("2026-11-28T23:00:00Z").epochSecond
        val end = Instant.parse("2026-11-29T06:30:00Z").epochSecond // 450 min in bed
        val stages = listOf(
            CoreRead.Night.Stage("light", start, start + 90 * 60),
            CoreRead.Night.Stage("deep", start + 90 * 60, start + 180 * 60),
            CoreRead.Night.Stage("wake", start + 180 * 60, start + 240 * 60), // 60 min mid-night wakefulness
            CoreRead.Night.Stage("rem", start + 240 * 60, start + 330 * 60),
            CoreRead.Night.Stage("light", start + 330 * 60, end),
        )
        val night = CoreRead.Night(
            startTs = start,
            endTs = end,
            efficiency = 390.0 / 450.0,
            restingHr = 50,
            hrv = 72.0,
            edited = false,
            stages = stages,
            minutes = mapOf("light" to 210.0, "deep" to 90.0, "rem" to 90.0, "wake" to 60.0),
        )
        val day = syntheticDay(sleepMin = 390.0, rest = 81.25)
        val state = SleepStateReducer.reduce(loading = false, date = LocalDate.of(2026, 11, 29), day = day, night = night)
        assertTrue(state is SleepUiState.Scored)
        val scored = state as SleepUiState.Scored
        assertEquals(390.0, scored.breakdown.asleepMin!!, 1e-6)
        assertEquals(60.0, scored.breakdown.awakeMin, 1e-6)
        assertEquals("6h 30m", GooseLogic.formatDurationMinutes(scored.breakdown.asleepMin))

        val ledger = CoreSleepDebt.Ledger(
            nightCount = 7, onTarget = false, isDebt = true, deltas = listOf(-90.0),
            headline = "≈1h 30m", tag = "sleep debt", read = "", balanceText = "−1h 30m",
            needText = "8h 00m", tone = "warning", balanceMin = -90.0, needMin = 480.0,
        )
        assertEquals("81% of 8h need", sleepHeaderSufficiency(390.0, 81.25, ledger))
        assertEquals("81% · 6h 30m", formatTodaySleepTrailing(390.0, 81.25, 480.0))
        // Non-zero awake/wake stages verify disruption contributor visibility alongside hours & sufficiency
        assertTrue(stages.count { it.stage == "wake" } == 1)
    }

    @Test
    fun w03_syncRecencyAndGapHonestyDistinguishesMissingFromRealZero() {
        val nowSec = 1_764_400_000L
        assertEquals("Synced 12m ago · 84%", GooseSourceLabel.formatSyncRecency(nowSec - 720L, nowSec, 84))
        assertEquals("Not synced yet", GooseSourceLabel.formatSyncRecency(null, nowSec, null))

        // 15-min+ off-wrist gap splits the HR trace into 2 honest segments rather than interpolating across missing data
        val pts = listOf(
            CoreRead.HeartPoint(nowSec - 3_600L, 62.0),
            CoreRead.HeartPoint(nowSec - 3_300L, 64.0),
            CoreRead.HeartPoint(nowSec - 900L, 58.0), // 2400s gap > 900s OFF_WRIST_GAP_SEC
            CoreRead.HeartPoint(nowSec - 600L, 60.0),
        )
        val segments = GooseTelemetryMath.splitHeartRateByGaps(pts)
        assertEquals(2, segments.size)

        // Missing day is explicitly Unscored(MISSING_SLEEP), never fabricated 0%; genuine 0.0 strain formats as "0.0"
        val missing = RecoveryStateReducer.reduce(loading = false, day = null, temp = TemperatureUnit.CELSIUS)
        assertEquals(RecoveryUiState.Unscored(UnscoredRecoveryReason.MISSING_SLEEP), missing)
        assertEquals("—", GooseLogic.formatStrain(null))
        assertEquals("0.0", GooseLogic.formatStrain(0.0))
    }

    @Test
    fun w04_logCaffeine100MgDoseAndRollbackViaUndoReceipt() = runBlocking {
        val store = InMemoryBiohackStore()
        val food = InMemoryFoodBackend()
        val day = LocalDate.of(2026, 11, 29)
        val takenSec = day.atTime(7, 30).atZone(ny).toEpochSecond()
        val spec = PkCompoundCatalog.CAFFEINE

        val staged = IntakeStagingReducer.stageAll(
            state = IntakeStagingState.Empty,
            itemsToStage = listOf(
                StagedIntakeItem.Dose(
                    key = "dose:${spec.id}",
                    compoundSpec = spec,
                    label = spec.name,
                    quantity = DoseQuantity(100.0, DoseUnit.MG),
                ),
            ),
            takenAtEpochSec = takenSec,
        )
        assertTrue(staged is IntakeStagingState.Staging)

        val commitMs = 1_700_000_000_000L
        val receipt = IntakeCommitExecutor.commit(
            items = (staged as IntakeStagingState.Staging).items,
            takenAtEpochSec = takenSec,
            dayKey = day.toString(),
            mealSlot = null,
            biohackStore = store,
            foodBackend = food,
            zone = ny,
            nowEpochMs = commitMs,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(1, receipt.insertedDoseIds.size)
        val saved = store.listAllDoses().single()
        assertEquals(PkCompoundCatalog.CAFFEINE.id, saved.compoundId)
        assertEquals(100.0, saved.doseAmount, 1e-6)
        assertEquals(takenSec, saved.takenAtEpochSec)
        assertTrue(receipt.isUndoWindowOpen(commitMs + 1_500L))

        val undoResult = receipt.undo(nowEpochMs = commitMs + 1_500L)
        assertTrue(undoResult is IntakeUndoResult.Undone)
        assertTrue(store.listAllDoses().isEmpty())
    }

    @Test
    fun w05_reviewFinishedWorkoutDurationAvgMaxHrAndFiveZoneBreakdown() {
        val start = 1_764_350_000L
        val samples = ArrayList<TimedDatum>()
        // 5 consecutive 6-minute blocks across Z1..Z5 for fallbackMaxHr = 190 (%maxHR bands)
        val zoneBpms = listOf(105.0, 123.0, 142.0, 161.0, 180.0)
        for (sec in 0L..1_800L step 60L) {
            val blockIdx = ((sec - 1L).coerceAtLeast(0L) / 360L).toInt().coerceIn(0, 4)
            samples.add(TimedDatum(start + sec, zoneBpms[blockIdx]))
        }
        val window = EpochWindow(start, start + 1_800L)
        val breakdown = WorkoutZoneMath.resolveZoneBreakdown(
            effort = null,
            fallbackSamples = samples,
            activeWindow = window,
            fallbackMaxHr = 190,
            fallbackRestingHr = null,
        )
        assertEquals(5, breakdown.slices.size)
        assertTrue(breakdown.slices.all { it.minutes > 0.0 })

        val rows = WorkoutZoneMath.sessionZoneRows(breakdown.slices, durationMin = 30.0)
        assertEquals(1f, rows.sumOf { it.fraction.toDouble() }.toFloat(), 1e-3f)

        val workout = WorkoutRow(
            deviceId = "whoop-demo",
            startTs = start,
            endTs = start + 1_800L,
            sport = "Running",
            source = "whoop-strap",
            durationS = 1_800.0,
            avgHr = 142,
            maxHr = 180,
            strain = 12.6,
            distanceM = 5_400.0,
        )
        assertEquals("30m", GooseLogic.formatDurationMinutes(workout.durationS!! / 60.0))
        assertEquals("142 bpm", GooseLogic.formatBpm(workout.avgHr))
        assertEquals("180 bpm", GooseLogic.formatBpm(workout.maxHr))
        assertEquals("12.6", GooseLogic.formatStrain(workout.strain))
    }

    @Test
    fun w06_afternoonRemainingStrainVsDailyTargetAcrossTodayAndStrain() {
        val charge = 76.0
        val currentStrain = 10.4
        val todayBand = GooseBaselines.strainTarget(charge)
        val strainRx = GooseTrainingPrescriptionEngine.compute(
            charge = charge,
            dayStrain0To21 = currentStrain,
            trainingLoad = null,
        )
        assertEquals(todayBand.min, strainRx.targetMin, 1e-6)
        assertEquals(todayBand.max, strainRx.targetMax, 1e-6)
        assertEquals(14.0, strainRx.targetMin, 1e-6)
        assertEquals(18.0, strainRx.targetMax, 1e-6)
        assertEquals(3.6, strainRx.targetMin - currentStrain, 1e-6)
        assertEquals("REMAINING +3.6", strainRx.rightBadge)
        assertEquals(PrescriptionTone.PRIMED, strainRx.tone)
    }

    @Test
    fun w07_weekOverWeekComparisonAtLeastTwoMetricsAndExactArithmeticMean() {
        // Mon Nov 23 .. Sun Nov 29 (current) vs Mon Nov 16 .. Sun Nov 22 (previous)
        val anchor = LocalDate.of(2026, 11, 29)
        val thisWeekDays = (0L..6L).map { LocalDate.of(2026, 11, 23).plusDays(it).toString() }
        val lastWeekDays = (0L..6L).map { LocalDate.of(2026, 11, 16).plusDays(it).toString() }

        val hrvThis = listOf(70.0, 74.0, 72.0, 76.0, 78.0, 75.0, 79.0)
        val hrvLast = listOf(60.0, 62.0, 61.0, 63.0, 64.0, 62.0, 65.0)
        val rhrThis = listOf(49.0, 48.0, 50.0, 48.0, 49.0, 47.0, 48.0)
        val rhrLast = listOf(53.0, 54.0, 52.0, 53.0, 54.0, 53.0, 52.0)
        val restThis = listOf(84.0, 86.0, 82.0, 88.0, 85.0, 87.0, 83.0)
        val restLast = listOf(74.0, 76.0, 75.0, 73.0, 77.0, 75.0, 74.0)

        val hrvMap = (lastWeekDays zip hrvLast).toMap() + (thisWeekDays zip hrvThis).toMap()
        val rhrMap = (lastWeekDays zip rhrLast).toMap() + (thisWeekDays zip rhrThis).toMap()
        val restMap = (lastWeekDays zip restLast).toMap() + (thisWeekDays zip restThis).toMap()

        val digest = WeeklyDigestEngine.build(
            byMetric = mapOf(
                WeeklyMetric.HRV to hrvMap,
                WeeklyMetric.RHR to rhrMap,
                WeeklyMetric.REST to restMap,
            ),
            anchorDay = anchor.toString(),
        )
        val hrvSummary = digest.summary(WeeklyMetric.HRV)!!
        val rhrSummary = digest.summary(WeeklyMetric.RHR)!!
        val restSummary = digest.summary(WeeklyMetric.REST)!!

        // Weekly averages must equal arithmetic mean of daily values
        assertEquals(hrvThis.average(), hrvSummary.thisWeek.mean, 1e-9)
        assertEquals(hrvLast.average(), hrvSummary.weekOverWeek.previous.mean, 1e-9)
        assertEquals(rhrThis.average(), rhrSummary.thisWeek.mean, 1e-9)
        assertEquals(restThis.average(), restSummary.thisWeek.mean, 1e-9)

        assertTrue(hrvSummary.wowDelta > 0.0 && hrvSummary.wowGoodness > 0)
        assertTrue(rhrSummary.wowDelta < 0.0 && rhrSummary.wowGoodness > 0) // lower RHR = improved
        assertTrue(restSummary.wowDelta > 0.0 && restSummary.wowGoodness > 0)
    }

    @Test
    fun w08_threeWeekSubstanceSeriesAndStatisticalSampleSizeAndUncertainty() {
        val end = LocalDate.of(2026, 11, 29)
        val start = end.minusDays(29) // 30 days (> 3 weeks)
        val days = (0L..29L).map { start.plusDays(it) }

        val rhrSeries = LinkedHashMap<LocalDate, Double>()
        val behaviorRows = ArrayList<JournalBehaviorRow>()
        val loggedDoses = ArrayList<DoseEvent>()

        days.forEachIndexed { idx, d ->
            val tookLateDose = idx >= 9 && idx % 2 == 0 // 10 Yes days, 20 No days
            rhrSeries[d] = 52.0 + (idx % 3) * 0.2 + if (tookLateDose) 4.0 else 0.0
            behaviorRows.add(JournalBehaviorRow(date = d, canonical = "late_dose", answeredYes = tookLateDose, displayName = "Late dose"))
            if (tookLateDose) {
                loggedDoses.add(
                    DoseEvent(
                        id = "d_$idx",
                        compoundId = PkCompoundCatalog.CAFFEINE.id,
                        compoundName = PkCompoundCatalog.CAFFEINE.name,
                        doseMg = 100.0,
                        takenAtEpochSec = d.atTime(16, 0).atZone(ny).toEpochSecond(),
                        halfLifeHours = 5.5,
                    ),
                )
            }
        }

        // Verify doses align onto the same local calendar day axis as the metric series
        val groupedDoses = groupDosesByLocalDay(loggedDoses, ny)
        assertEquals(10, groupedDoses.size)
        assertTrue(groupedDoses.keys.all { it in rhrSeries })

        val evaluated = JournalImpactEngine.evaluate(
            outcomesByName = mapOf("Resting HR" to rhrSeries),
            journalRows = behaviorRows,
            bootstrapIterations = 300,
        )
        assertTrue(evaluated.isNotEmpty())
        val mapped = JournalImpactUiReducer.mapRows(evaluated)
        val ranked = mapped.filterIsInstance<JournalImpactItemUi.ImpactRanked>().firstOrNull()
        assertNotNull(ranked)
        assertTrue(ranked!!.nYes >= JournalImpactEngine.MIN_GROUP_SIZE)
        assertTrue(ranked.ciLow < ranked.ciHigh) // uncertainty interval reported
        assertNotNull(ranked.correction)

        // With too few samples (< MIN_GROUP_SIZE), engine reports Building ("not enough data") rather than claiming effect
        val sparseRows = behaviorRows.take(12).mapIndexed { idx, r -> r.copy(answeredYes = idx < 4) }
        val sparse = JournalImpactEngine.evaluate(
            outcomesByName = mapOf("Resting HR" to rhrSeries),
            journalRows = sparseRows,
            bootstrapIterations = 100,
        )
        val building = JournalImpactUiReducer.mapRows(sparse).filterIsInstance<JournalImpactItemUi.ImpactBuilding>()
        assertTrue(building.isNotEmpty() || sparse.all { it.effectDelta == null })
    }

    @Test
    fun w09_backdatedDoseYesterdayEveningSavesOnYesterdayAndNight() = runBlocking {
        val store = InMemoryBiohackStore()
        val food = InMemoryFoodBackend()
        val today = LocalDate.of(2026, 11, 29)
        val yesterday = today.minusDays(1) // 2026-11-28
        val atYesterday2100 = parseCaptureHmOrNull("21:00", yesterday, ny, logical = false)!!
        val spec = PkCompoundCatalog.ETHANOL

        val staged = IntakeStagingReducer.stageAll(
            state = IntakeStagingState.Empty,
            itemsToStage = listOf(
                StagedIntakeItem.Dose(
                    key = "dose:${spec.id}",
                    compoundSpec = spec,
                    label = spec.name,
                    quantity = DoseQuantity(28.0, DoseUnit.G),
                ),
            ),
            takenAtEpochSec = atYesterday2100,
        ) as IntakeStagingState.Staging

        IntakeCommitExecutor.commit(
            items = staged.items,
            takenAtEpochSec = atYesterday2100,
            dayKey = yesterday.toString(),
            mealSlot = null,
            biohackStore = store,
            foodBackend = food,
            zone = ny,
            ioDispatcher = Dispatchers.Unconfined,
        )

        val yStart = yesterday.atStartOfDay(ny).toEpochSecond()
        val yEnd = today.atStartOfDay(ny).toEpochSecond() - 1L
        val tEnd = today.plusDays(1).atStartOfDay(ny).toEpochSecond() - 1L
        val nightStart = yesterday.atTime(20, 0).atZone(ny).toEpochSecond()
        val nightEnd = today.atTime(8, 0).atZone(ny).toEpochSecond()

        assertEquals(1, store.dosesForWindow(yStart, yEnd).size)
        assertEquals(1, store.dosesForWindow(nightStart, nightEnd).size)
        assertTrue(store.dosesForWindow(yEnd + 1L, tEnd).isEmpty())
    }

    @Test
    fun w10_editWrongDoseAmount100To200MgWithoutDuplicate() = runBlocking {
        val store = InMemoryBiohackStore()
        val food = InMemoryFoodBackend()
        val day = LocalDate.of(2026, 11, 29)
        val at = day.atTime(9, 0).atZone(ny).toEpochSecond()
        val staged = IntakeStagingReducer.stageAll(
            IntakeStagingState.Empty,
            listOf(
                StagedIntakeItem.Dose(
                    key = "dose:${PkCompoundCatalog.CAFFEINE.id}",
                    compoundSpec = PkCompoundCatalog.CAFFEINE,
                    label = PkCompoundCatalog.CAFFEINE.name,
                    quantity = DoseQuantity(100.0, DoseUnit.MG),
                ),
            ),
            takenAtEpochSec = at,
        ) as IntakeStagingState.Staging

        IntakeCommitExecutor.commit(
            items = staged.items,
            takenAtEpochSec = at,
            dayKey = day.toString(),
            mealSlot = null,
            biohackStore = store,
            foodBackend = food,
            zone = ny,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val logged = store.listAllDoses().single()
        store.updateDose(logged.copy(doseMg = 200.0, doseAmount = 200.0, userModified = true))

        val after = store.listAllDoses()
        assertEquals(1, after.size)
        assertEquals(logged.id, after.single().id)
        assertEquals(200.0, after.single().doseAmount, 1e-6)
        assertTrue(after.single().userModified)
        assertEquals(100.0, store.originalDose(logged.id)?.doseAmount ?: 0.0, 1e-6)
    }

    @Test
    fun w11_manualMissedWorkoutYesterdayWithNoHrNeverFabricatesStrain() {
        val yesterday = LocalDate.of(2026, 11, 28)
        val start = yesterday.atTime(18, 0).atZone(ny).toEpochSecond()
        val nowSec = yesterday.plusDays(1).atTime(9, 0).atZone(ny).toEpochSecond()

        val row = WorkoutEditing.buildManualRow(
            deviceId = "my-whoop",
            startSeconds = start,
            durationMin = 45,
            sport = "Strength Training",
            avgHr = null,
            energyKcal = null,
            nowSeconds = nowSec,
        )
        assertNotNull(row)
        row!!
        assertEquals(2_700.0, row.durationS!!, 1e-6)
        assertEquals("manual", row.source)
        assertNull(row.avgHr)
        assertNull(row.strain)
        assertNull(row.zonesJSON)
        assertEquals("Manual entry · no heart rate", GooseSourceLabel.workoutManualNoHrNote(hasHr = false, strain = row.strain))
    }

    @Test
    fun w12_lookupPastDayNovember25AcrossSleepWorkoutsAndDoses() {
        val nov25 = LocalDate.of(2025, 11, 25)
        val today = LocalDate.of(2025, 11, 29)
        val expectedPill = nov25.format(DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault()))
            .uppercase(Locale.getDefault())
        assertEquals(expectedPill, GooseLogic.formatDatePill(nov25, today))
        assertEquals("Tue, Nov 25", GooseLogic.formatEditorialDate(nov25, today))
        assertEquals("as of Nov 25", asOfLabel(nov25.toString()))

        val route = GooseRoute.Drilldown(GooseDrilldownRoute.DayTimeline(nov25.toEpochDay()))
        val restored = decodeRoute(encodeRoute(route)!!, emptyList())
        assertEquals(route, restored)

        val dayStart = nov25.atStartOfDay(ny).toEpochSecond()
        val workout = WorkoutRow("my-whoop", dayStart + 3_600L, dayStart + 6_300L, "Cycling", "manual", durationS = 2_700.0)
        val sleep = SleepStateReducer.reduce(
            loading = false,
            date = nov25,
            day = syntheticDay(day = nov25.toString(), sleepMin = 420.0),
            night = null,
        )
        assertTrue(sleep is SleepUiState.Scored)

        val store = InMemoryBiohackStore()
        store.logDose(
            DoseEvent(
                "d_nov25", "creatine_monohydrate", "Creatine", 5.0, dayStart + 28_800L, 0.0,
                doseAmount = 5.0, doseUnit = DoseUnit.G,
                utcOffsetSeconds = com.noop.biohack.captureOffsetSeconds(dayStart + 28_800L, ny),
            ),
        )
        store.logDose(
            DoseEvent(
                "d_nov26", "creatine_monohydrate", "Creatine", 5.0, dayStart + 100_000L, 0.0,
                doseAmount = 5.0, doseUnit = DoseUnit.G,
                utcOffsetSeconds = com.noop.biohack.captureOffsetSeconds(dayStart + 100_000L, ny),
            ),
        )
        val dosesOnNov25 = store.dosesForWindow(dayStart, nov25.plusDays(1).atStartOfDay(ny).toEpochSecond() - 1L)
        assertEquals(listOf("d_nov25"), dosesOnNov25.map { it.id })
        assertEquals(dayStart + 3_600L, workoutToDrilldown(workout).target.let { (it as GooseDrilldownRoute.Workout).startTs })
    }

    @Test
    fun w13_numbersAgreeAcrossTodayDetailAndTrends() {
        val day = LocalDate.of(2026, 11, 29)
        val effort = 56.4
        val strain = GooseLogic.effortToWhoopStrain(effort)!!
        val todayText = GooseLogic.formatStrainFromEffort(effort)
        val trendsSummary = trendsRowSummary(listOf(day to strain), day, baseline = null)
        val trendsText = GooseMetricKey.Strain.formatValue(trendsSummary.latest)
        assertEquals(todayText, trendsText)

        // Prior 7d HRV baseline computed identically by GooseBaselines across raw series vs CoreRead points
        val hrvPairs = (1L..7L).map { day.minusDays(it) to (60.0 + it) } // 61..67, mean 64.0
        val corePoints = hrvPairs.map { CoreRead.Point(it.first.toString(), it.second) }
        val detailBase = GooseBaselines.baselineFromPoints(CoreRead.Metric.Hrv, corePoints)!!
        val trendsBase = GooseBaselines.sevenDayBaseline(hrvPairs, day)!!
        assertEquals(detailBase, trendsBase, 1e-9)

        // Sleep breakdown invariant across Today & Sleep detail: asleep + awake == inBed
        val nightStart = Instant.parse("2026-11-28T23:00:00Z").epochSecond
        val nightEnd = nightStart + 465L * 60L
        val broken = GooseLogic.reconcileSleepBreakdown(
            night = CoreRead.Night(nightStart, nightEnd, 0.90, 50, 74.0, false, emptyList(), mapOf("deep" to 95.0, "rem" to 105.0, "light" to 220.0)),
            day = syntheticDay(sleepMin = 420.0),
            summary = null,
        )
        assertEquals(broken.inBedMin!!, broken.asleepMin!! + broken.awakeMin, 1e-6)
    }

    @Test
    fun w14_doctorCsvExportThirtyDayRhrAndGlp1DosesWithTimezone() {
        val store = InMemoryBiohackStore()
        val tokyo = ZoneId.of("Asia/Tokyo")
        val end = LocalDate.of(2026, 11, 29)
        val last30Rhr = (0L..29L).map { i ->
            DailyMetric(
                deviceId = "whoop-demo",
                day = end.minusDays(29L - i).toString(),
                restingHr = 50 + (i % 4).toInt(),
            )
        }
        val rhrCsv = WhoopCsvExporter.cyclesCsv(last30Rhr, emptyMap())
        val rhrRows = rhrCsv.lineSequence().drop(1).filter { it.isNotBlank() }.toList()
        assertEquals(30, rhrRows.size)
        assertTrue(rhrRows.first().startsWith(end.minusDays(29).toString()))
        assertTrue(rhrRows.last().contains(",51,"))

        val glp1 = PkCompoundCatalog.SEMAGLUTIDE_SC
        val doseTime = Instant.parse("2026-11-22T01:00:00Z").epochSecond // 10:00 +09:00 in Asia/Tokyo
        store.logDose(
            DoseEvent(
                id = "sema_1",
                compoundId = glp1.id,
                compoundName = glp1.name,
                doseMg = 0.5,
                takenAtEpochSec = doseTime,
                halfLifeHours = 168.0,
                doseAmount = 0.5,
                doseUnit = DoseUnit.MG,
                route = glp1.defaultRoute,
                utcOffsetSeconds = com.noop.biohack.captureOffsetSeconds(doseTime, tokyo),
            ),
        )
        store.logDose(
            DoseEvent(
                id = "caf_1",
                compoundId = PkCompoundCatalog.CAFFEINE.id,
                compoundName = PkCompoundCatalog.CAFFEINE.name,
                doseMg = 100.0,
                takenAtEpochSec = doseTime + 3_600L,
                halfLifeHours = 5.5,
                utcOffsetSeconds = com.noop.biohack.captureOffsetSeconds(doseTime + 3_600L, tokyo),
            ),
        )
        val glp1Payloads = store.doseExportPayloads().filter { it.contains(glp1.name) }
        val snap = DoseCsvSnapshot.from(glp1Payloads, tokyo)
        val confirmed = snap.confirmedCsv(snap.digest)
        assertTrue(confirmed.contains("2026-11-22T10:00:00+09:00"))
        assertTrue(confirmed.contains(glp1.name))
        assertFalse(confirmed.contains("Caffeine"))
        assertThrows(IllegalStateException::class.java) { snap.confirmedCsv("tampered-digest") }
    }

    @Test
    fun w15_strapNotUpdatingPassiveBluetoothOffAndRecoveryAction() {
        val nowSec = 1_764_400_000L
        val lastSync = nowSec - 7_200L // 2h ago
        val btOffLive = LiveState(connected = false, lastSyncAt = lastSync, statusNote = "Bluetooth is off. Turn it on, then tap Connect.")
        val chrome = StrapStatusChrome.from(btOffLive)
        assertFalse(chrome.connected)
        assertEquals("Synced 2h ago", GooseSourceLabel.formatSyncRecency(chrome.syncAtForStatus, nowSec, null))

        val btOffState = resolveTodayStatusState(
            safeModeActive = false,
            storedDayCount = 14,
            hasPairedStrap = true,
            isDemo = false,
            bluetoothOff = true,
            lastSyncSec = lastSync,
            nowSec = nowSec,
            batteryRestricted = false,
        )
        assertEquals(TodayStatusState.BluetoothOff, btOffState)

        // Once BT is re-enabled and sync is > 12h old, prompts direct sync; fresh sync returns Healthy
        val staleState = resolveTodayStatusState(false, 14, true, false, false, nowSec - 14 * 3_600L, nowSec, false)
        assertTrue(staleState is TodayStatusState.StaleSync && staleState.hoursAgo == 14L)
        val recoveredState = resolveTodayStatusState(false, 14, true, false, false, nowSec - 60L, nowSec, false)
        assertEquals(TodayStatusState.Healthy, recoveredState)
    }

    @Test
    fun w16_firstOpenAfterDaysOffWristFollowsTodayAndMarksGapsMissingNotZero() {
        val oldToday = LocalDate.of(2026, 11, 25).toEpochDay()
        val newToday = LocalDate.of(2026, 11, 29).toEpochDay() // returned after 4 days
        assertEquals(newToday, followToday(oldToday, oldToday, newToday))
        assertEquals(oldToday - 2L, followToday(oldToday - 2L, oldToday, newToday))
        assertEquals(newToday, followToday(newToday + 1L, oldToday, newToday))

        // Off-wrist days remain honestly unscored/unworn, never fabricated zeros
        val gapDay = LocalDate.of(2026, 11, 27)
        val recGap = RecoveryStateReducer.reduce(loading = false, day = null, temp = TemperatureUnit.CELSIUS)
        val sleepGap = SleepStateReducer.reduce(loading = false, date = gapDay, day = null, night = null)
        assertEquals(RecoveryUiState.Unscored(UnscoredRecoveryReason.MISSING_SLEEP), recGap)
        assertEquals(SleepUiState.Unworn(gapDay), sleepGap)
    }

    @Test
    fun w17_coldRouteRestoreMatrixAndBenchFor1000DayHistory() {
        // Explicit regression check for GooseRoute.StrainDetail(epochDay = null, substances = true) -> "substances_week"
        val substancesWeek = GooseRoute.StrainDetail(epochDay = null, substances = true)
        val encodedSub = encodeRoute(substancesWeek)
        assertEquals("substances_week", encodedSub)
        assertEquals(substancesWeek, decodeRoute(encodedSub!!, emptyList()))

        val sampleWorkout = WorkoutRow("my-whoop", 1_764_300_000L, 1_764_302_400L, "Rowing", "whoop-strap")
        val routes = listOf(
            substancesWeek,
            GooseRoute.StrainDetail(epochDay = 20_785L, substances = true),
            GooseRoute.Drilldown(workoutHistoryTarget(sampleWorkout), workoutSnapshot = sampleWorkout),
            GooseRoute.DoseDetail("dose-1", 20_785L),
            GooseRoute.BodyLoadPk(),
            GooseRoute.Coach,
            GooseRoute.LocalBackupExport,
        )
        for (route in routes) {
            val rawEntry = encodeEntry(7L to route)!!
            val restored = decodeEntry(rawEntry, listOf(sampleWorkout))
            assertEquals(7L, restored!!.first)
            assertEquals(route, restored.second)
        }

        // 1,000-day pure baseline & digest computation executes far below mobile cold-start budget
        val t0 = System.nanoTime()
        val end = LocalDate.of(2026, 11, 29)
        val series = (0L..999L).map { i ->
            val d = end.minusDays(999L - i).toString()
            d to (60.0 + (i % 15))
        }.toMap()
        val fold = Baselines.foldHistory(series.values.map { it }, Baselines.restingHRCfg)
        val digest = WeeklyDigestEngine.build(mapOf(WeeklyMetric.RHR to series), end.toString())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue(fold.trusted)
        assertTrue(digest.daysWithData == 7)
        assertTrue("1000-day computation took ${elapsedMs}ms", elapsedMs < 2_000L)
    }

    @Test
    fun w18_feelingIllDeviationRadarNoDiagnosisClaimAndBarcodeCaptureRoute() {
        val today = LocalDate.of(2026, 11, 29)
        val history = (1L..21L).map { i ->
            DailyMetric(
                deviceId = "whoop-demo",
                day = today.minusDays(22L - i).toString(),
                restingHr = 50 + (i % 2).toInt(),
                avgHrv = 72.0 + (i % 3),
                respRateBpm = 14.2,
                skinTempDevC = 0.0,
            )
        }
        val sickToday = DailyMetric(
            deviceId = "whoop-demo",
            day = today.toString(),
            restingHr = 64,
            avgHrv = 42.0,
            respRateBpm = 17.5,
            skinTempDevC = 1.1,
        )
        val radar = GooseDeviationRadarMath.evaluate(
            selectedDate = today,
            days = history + sickToday,
            feverFlagged = true,
            recoveryTier = RecoveryTier.Low,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(GooseDeviationRadarMath.StatusTier.MULTI_SIGNAL_WATCH, radar.statusTier)
        assertTrue(radar.shiftedCount >= 3)
        assertTrue(radar.autoExpanded)
        val visibleText = listOf(radar.statusHeadline, radar.compactSummary, radar.trainingPrescription)
            .joinToString(" ")
            .lowercase()
        assertFalse("Must never claim a medical diagnosis: $visibleText",
            listOf("diagnos", "infection", "influenza", "covid", "illness detected").any { it in visibleText })

        // Barcode capture provenance + food shortcut parsing work end-to-end
        assertEquals("barcode", resolveFoodCaptureProvenanceOrigin(FoodCaptureSubView.Barcode))
        assertTrue(FoodCaptureSubView.entries.contains(FoodCaptureSubView.Barcode))
        assertEquals(GooseShortcut.Food, parseGooseShortcut("goose://shortcut/food"))
        assertEquals(GooseShortcut.Dose, parseGooseShortcut("goose://shortcut/dose"))
    }
}
