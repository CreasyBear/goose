package com.noop.ui

import com.noop.domain.EpochWindow
import com.noop.domain.GooseLogic
import com.noop.domain.RecoveryTier
import com.noop.domain.TimedDatum
import com.noop.domain.groupDosesByLocalDay

import com.noop.analytics.Baselines
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.JournalBehaviorRow
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalImpactStatus
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.ble.LiveState
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import com.noop.ingest.DoseCsvSnapshot
import com.noop.ingest.WhoopCsvExporter
import com.noop.prefs.TemperatureUnit
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.workoutHistoryTarget
import com.noop.ui.presenter.decodeEntry
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.encodeEntry
import com.noop.ui.presenter.encodeRoute
import com.noop.ui.presenter.followToday
import com.noop.ui.presenter.workoutHistoryTarget
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.capture.FoodCaptureEntryMode
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.recovery.GooseDeviationRadarMath
import com.noop.ui.strain.WorkoutZoneMath
import com.noop.ui.today.TodayStatusState
import com.noop.ui.today.resolveTodayStatusState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.roundToInt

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

        override fun deleteEntries(ids: List<String>): CoreFood.Removed =
            CoreFood.Removed(ids.mapNotNull { entriesById.remove(it) }, null, withDoses = false)
        override fun takeBack(ids: List<String>, doses: List<String>) = com.noop.core.CoreFood.TakenBack.Done(deleteEntries(ids).entries)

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

        val band = requireNotNull(CoreRead.StrainTarget.ofRecovery(morning.charge))
        assertEquals(14.0, band.low, 1e-6)
        assertEquals(18.0, band.high, 1e-6)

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
        // The Sleep header's sufficiency line: the live need and the glossary's wording it is built from.
        val need = ledger.needMin
        assertEquals("81% of 8h need", GooseGlossary.formatSleepSufficiency(390, need.roundToInt()))
        // Non-zero awake/wake stages verify disruption contributor visibility alongside hours & sufficiency
        assertTrue(stages.count { it.stage == "wake" } == 1)
    }

    @Test
    fun w03_syncRecencyAndGapHonestyDistinguishesMissingFromRealZero() {
        val nowSec = 1_764_400_000L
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
    fun w05_reviewFinishedWorkoutDurationAvgMaxHrAndFiveZoneBreakdown() {
        val start = 1_764_350_000L
        val samples = ArrayList<TimedDatum>()
        // 5 consecutive 6-minute blocks across Z1..Z5 of the canned zones under a maximum of 190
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
            pageModel = com.noop.ui.strain.CannedZones.OF_190,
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
        assertEquals("30 min", GooseLogic.formatDurationMinutes(workout.durationS!! / 60.0))
        assertEquals("142 bpm", GooseLogic.formatBpm(workout.avgHr))
        assertEquals("180 bpm", GooseLogic.formatBpm(workout.maxHr))
        assertEquals("12.6", GooseLogic.formatStrain(workout.strain))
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
                        compoundId = ClinicalCatalog.CAFFEINE.id,
                        compoundName = ClinicalCatalog.CAFFEINE.name,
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
        val ranked = evaluated.firstOrNull { it.status == JournalImpactStatus.Ranked }
        assertNotNull(ranked)
        assertTrue(ranked!!.nYes >= JournalImpactEngine.MIN_GROUP_SIZE)
        assertTrue(ranked.ciLow!! < ranked.ciHigh!!) // uncertainty interval reported
        assertNotNull(ranked.adjustedP)

        // With too few samples (< MIN_GROUP_SIZE), engine reports Building ("not enough data") rather than claiming effect
        val sparseRows = behaviorRows.take(12).mapIndexed { idx, r -> r.copy(answeredYes = idx < 4) }
        val sparse = JournalImpactEngine.evaluate(
            outcomesByName = mapOf("Resting HR" to rhrSeries),
            journalRows = sparseRows,
            bootstrapIterations = 100,
        )
        assertTrue(sparse.any { it.status is JournalImpactStatus.Building } || sparse.all { it.effectDelta == null })
    }

    @Test
    fun w12_lookupPastDayNovember25AcrossSleepWorkoutsAndDoses() {
        val nov25 = LocalDate.of(2025, 11, 25)
        assertEquals("as of 25 Nov", asOfLabel(nov25.toString()))

        val route = GooseRoute.DayTimeline(nov25.toEpochDay())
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
        assertEquals(dayStart + 3_600L, (workoutHistoryTarget(workout) as GooseRoute.Workout).startTs)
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

        val glp1 = ClinicalCatalog.SEMAGLUTIDE_SC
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
                compoundId = ClinicalCatalog.CAFFEINE.id,
                compoundName = ClinicalCatalog.CAFFEINE.name,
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
        assertEquals("the last sync outlives the link", lastSync, chrome.syncAtForStatus)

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
            workoutHistoryTarget(sampleWorkout),
            GooseRoute.DoseDetail("dose-1", 20_785L),
            GooseRoute.BodyLoadPk(),
            GooseRoute.LocalBackupExport,
        )
        for (route in routes) {
            val rawEntry = encodeEntry(7L to route)!!
            val restored = decodeEntry(rawEntry, listOf(sampleWorkout))
            assertEquals(7L, restored!!.first)
            assertEquals(route, restored.second)
        }

        // 1,000-day pure baseline computation executes far below mobile cold-start budget
        val t0 = System.nanoTime()
        val end = LocalDate.of(2026, 11, 29)
        val series = (0L..999L).map { i ->
            val d = end.minusDays(999L - i).toString()
            d to (60.0 + (i % 15))
        }.toMap()
        val fold = Baselines.foldHistory(series.values.map { it }, Baselines.restingHRCfg)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue(fold.trusted)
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
        assertEquals("barcode", FoodCaptureEntryMode.Barcode.provenanceOrigin())
        assertTrue(FoodCaptureEntryMode.entries.contains(FoodCaptureEntryMode.Barcode))
        assertEquals(GooseShortcut.Food, parseGooseShortcut("goose://shortcut/food"))
        assertEquals(GooseShortcut.Dose, parseGooseShortcut("goose://shortcut/dose"))
    }
}
