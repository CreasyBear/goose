package com.noop.ui.biohack

import android.app.Application
import com.noop.biohack.ConfounderType
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.PkDoseNightContext
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.DoseNightOnsetSource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreRead
import com.noop.data.DailyMetric
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.field.EffectSignalTone
import com.noop.ui.designsystem.field.FIELD_SAMPLE_COUNT
import com.noop.ui.designsystem.field.FIELD_WEEKLY_WEIGHT
import com.noop.ui.designsystem.field.INTERFEROMETER_MIN_NIGHTS
import com.noop.ui.goose.GooseDarkTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BiohackInterferometerAndClearanceTest {

    private class StubTelemetry(
        private val meals: List<Long> = emptyList(),
    ) : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = meals
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
    }

    @After
    fun restoreClock() {
        ModelClock.formats = GooseDateFormats(is24Hour = true, locale = Locale.UK)
    }

    @Test
    fun withoutCompoundOutcomesExcludesActiveDaysCarryoverAndConfounders() {
        val zone = ZoneOffset.UTC
        val doseDay = LocalDate.of(2026, 12, 7)

        // Build 10 trailing days before doseDay (day -10 .. day -1), plus doseDay for next-day sleep row mapping.
        val rows = (-10L..0L).map { offset ->
            val d = doseDay.plusDays(offset)
            DailyMetric(
                deviceId = "strap",
                day = d.toString(),
                deepMin = 80.0,
                restingHr = 54,
                avgHrv = 70.0 + offset, // day(d) night row (used when next-day offset maps cursor -> d.plusDays(1))
                recovery = 75.0,
                strain = if (offset == -4L) 19.5 else 9.0, // -4 is extreme strain day
                skinTempDevC = if (offset == -5L) 1.1 else 0.0, // -5 is fever day
            )
        }

        val doses = listOf(
            // Acute caffeine day (-2): excludes -2 only
            DoseEvent(
                id = "caf-2",
                compoundId = "caffeine",
                compoundName = "Caffeine",
                doseMg = 100.0,
                takenAtEpochSec = doseDay.minusDays(2).atTime(9, 0).atZone(zone).toEpochSecond(),
                halfLifeHours = 5.0,
            ),
            // Heavy alcohol day (-3): excludes -3 for caffeine comparisons (>= 10 g ethanol)
            DoseEvent(
                id = "eth-3",
                compoundId = PkCompoundCatalog.ETHANOL.id,
                compoundName = "Ethanol",
                doseMg = 28_000.0,
                takenAtEpochSec = doseDay.minusDays(3).atTime(20, 0).atZone(zone).toEpochSecond(),
                halfLifeHours = 0.0,
                doseAmount = 28.0,
                doseUnit = DoseUnit.G,
            ),
        )
        val metabolic = listOf(
            MetabolicDayLog(date = doseDay.minusDays(6).toString(), confounders = setOf(ConfounderType.LATE_MEAL)),
        )

        val cleanCaffeineWithout = buildWithoutCompoundOutcomes(
            compound = PkCompoundCatalog.CAFFEINE,
            catalog = PkCompoundCatalog.ALL,
            doseDay = doseDay,
            isPostMidnightPreSleep = false,
            dailyRows = rows,
            doses = doses,
            metabolicLogs = metabolic,
            zone = zone,
            lookbackDays = 10L,
        )
        val keptIsos = cleanCaffeineWithout.map { it.dayIso }.toSet()
        assertFalse("Day with compound taken must be excluded", doseDay.minusDays(2).toString() in keptIsos)
        assertFalse("Day with >=10g alcohol must be excluded", doseDay.minusDays(3).toString() in keptIsos)
        assertFalse("Day with extreme strain must be excluded", doseDay.minusDays(4).toString() in keptIsos)
        assertFalse("Day with fever temp dev must be excluded", doseDay.minusDays(5).toString() in keptIsos)
        assertFalse("Day with metabolic confounder must be excluded", doseDay.minusDays(6).toString() in keptIsos)
        assertTrue("Clean day -1 must be kept", doseDay.minusDays(1).toString() in keptIsos)
        // Day -1 outcome reads night row of doseDay (offset 0 -> avgHrv = 70.0)
        val dayMinus1 = cleanCaffeineWithout.first { it.dayIso == doseDay.minusDays(1).toString() }
        assertEquals(70.0, dayMinus1.hrvMs!!, 1e-6)

        // Post-midnight dose maps sleep outcome to same calendar day instead of next day
        val sameDayMapped = buildWithoutCompoundOutcomes(
            compound = PkCompoundCatalog.CAFFEINE,
            catalog = PkCompoundCatalog.ALL,
            doseDay = doseDay,
            isPostMidnightPreSleep = true,
            dailyRows = rows,
            doses = emptyList(),
            metabolicLogs = emptyList(),
            zone = zone,
            lookbackDays = 3L,
        )
        val minus1SameDay = sameDayMapped.first { it.dayIso == doseDay.minusDays(1).toString() }
        assertEquals(69.0, minus1SameDay.hrvMs!!, 1e-6)

        // Long-acting weekly depot (Semaglutide, t½=168h) taken on day -10 excludes trailing active days through -1
        val weeklyDose = listOf(
            DoseEvent(
                id = "sema-10",
                compoundId = PkCompoundCatalog.SEMAGLUTIDE_SC.id,
                compoundName = "Semaglutide",
                doseMg = 0.5,
                takenAtEpochSec = doseDay.minusDays(10).atTime(8, 0).atZone(zone).toEpochSecond(),
                halfLifeHours = 168.0,
                doseAmount = 0.5,
                doseUnit = DoseUnit.MG,
            ),
        )
        val semaglutideWithout = buildWithoutCompoundOutcomes(
            compound = PkCompoundCatalog.SEMAGLUTIDE_SC,
            catalog = PkCompoundCatalog.ALL,
            doseDay = doseDay,
            isPostMidnightPreSleep = false,
            dailyRows = rows,
            doses = weeklyDose,
            metabolicLogs = emptyList(),
            zone = zone,
            lookbackDays = 10L,
        )
        assertTrue("Long-acting weekly depot carryover must exclude all active days in horizon", semaglutideWithout.isEmpty())
    }

    @Test
    fun extractDoseImpactSeriesRespectsPolaritiesAndNeutralCrossZero() {
        val withBadHrvGoodRhr = listOf(
            PkDayBodyOutcome("2026-12-01", deepMinutes = 80.0, restingHrBpm = 50.0, hrvMs = 52.0),
            PkDayBodyOutcome("2026-12-02", deepMinutes = 82.0, restingHrBpm = 51.0, hrvMs = 54.0),
            PkDayBodyOutcome("2026-12-03", deepMinutes = 81.0, restingHrBpm = 50.0, hrvMs = 53.0),
            PkDayBodyOutcome("2026-12-04", deepMinutes = 79.0, restingHrBpm = 52.0, hrvMs = 51.0),
        )
        val without = listOf(
            PkDayBodyOutcome("2026-11-20", deepMinutes = 78.0, restingHrBpm = 58.0, hrvMs = 74.0),
            PkDayBodyOutcome("2026-11-21", deepMinutes = 81.0, restingHrBpm = 57.0, hrvMs = 76.0),
            PkDayBodyOutcome("2026-11-22", deepMinutes = 80.0, restingHrBpm = 59.0, hrvMs = 75.0),
            PkDayBodyOutcome("2026-11-23", deepMinutes = 82.0, restingHrBpm = 58.0, hrvMs = 77.0),
        )

        val hrv = extractDoseImpactSamples(DoseImpactMetric.HRV, withBadHrvGoodRhr, without).third
        assertEquals(EffectSignalTone.UNFAVORABLE_AMBER, hrv.tone)
        assertTrue(hrv.meanDiff < -20f)

        val rhr = extractDoseImpactSamples(DoseImpactMetric.RHR, withBadHrvGoodRhr, without).third
        assertEquals(EffectSignalTone.FAVORABLE_EMERALD, rhr.tone)
        assertTrue(rhr.meanDiff < -5f)

        val deep = extractDoseImpactSamples(DoseImpactMetric.DEEP_SLEEP, withBadHrvGoodRhr, without).third
        assertEquals(EffectSignalTone.NEUTRAL_SILVER, deep.tone)

        assertEquals("+4", formatSignedImpactDelta(4.02f))
        assertEquals("\u22122.5", formatSignedImpactDelta(-2.5f))
        assertEquals("0", formatSignedImpactDelta(0.01f))
    }

    @Test
    fun sevenDayClearanceFieldSeriesSpansFullWeekForKineticAndSkipsNonKinetic() = runBlocking {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)
        val takenAt = day.atTime(8, 0).atZone(zone).toEpochSecond()
        val store = InMemoryBiohackStore()
        val dose = createDoseEventForSpec(
            id = "caf-week",
            spec = PkCompoundCatalog.CAFFEINE,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = takenAt,
        )
        store.logDose(dose)
        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val snapshot = loader.loadDoseActivityDetail(dose.id, day, zone)!!

        val fieldSeries = buildSevenDayClearanceFieldSeries(snapshot, GooseDarkTokens)
        assertNotNull(fieldSeries)
        assertEquals(takenAt, fieldSeries!!.windowStartEpochSec)
        // Caffeine (t1/2 = 5.5h) uses half-life-tailored 36h window instead of blank 7-day tail.
        assertEquals(36L, resolveClearanceHorizonHours(snapshot))
        assertEquals("36h clearance", formatClearanceSectionTitle(snapshot))
        assertEquals(takenAt + 36L * 3_600L, fieldSeries.windowEndEpochSec)
        assertEquals(FIELD_SAMPLE_COUNT, fieldSeries.sampleEpochsSec.size)
        assertEquals(1, fieldSeries.channels.size)
        assertEquals(
            GooseCompoundColors.forCompound(PkCompoundCatalog.CAFFEINE.id, GooseDarkTokens),
            fieldSeries.channels.single().color,
        )

        // Future dose before takenAt must report Scheduled, never clamped to peak.
        val futureSummary = formatSevenDayClearanceSummary(snapshot, fieldSeries, takenAt - 1_800L)
        assertTrue("Expected Scheduled in '$futureSummary'", futureSummary!!.contains("Scheduled · not taken yet"))

        // Active dose inside window shows explicit scope-labelled "This dose now: ≈ ... est.".
        val summaryAtPeak = formatSevenDayClearanceSummary(snapshot, fieldSeries, takenAt + 3_600L)
        assertNotNull(summaryAtPeak)
        assertTrue("Expected This dose now in '$summaryAtPeak'", summaryAtPeak!!.contains("This dose now: ≈"))
        assertTrue("Expected half-life ≈ in '$summaryAtPeak'", summaryAtPeak.contains("half-life ≈"))
        assertFalse("Never emit banned symbol", summaryAtPeak.contains("t½"))

        // Past dose beyond window end shows "This dose cleared" instead of clamping to window end.
        val clearedSummary = formatSevenDayClearanceSummary(snapshot, fieldSeries, takenAt + 40L * 3_600L)
        assertTrue("Expected This dose cleared in '$clearedSummary'", clearedSummary!!.contains("This dose cleared"))

        val nonKineticSnapshot = snapshot.copy(curve = PkCurveResult.NonKinetic("caffeine", "Journal only"))
        assertNull(buildSevenDayClearanceFieldSeries(nonKineticSnapshot, GooseDarkTokens))
        val unknownSnapshot = snapshot.copy(dose = snapshot.dose.copy(doseUnknown = true))
        assertNull(buildSevenDayClearanceFieldSeries(unknownSnapshot, GooseDarkTokens))
    }

    @Test
    fun weeklyClearanceKeepsSevenDayHorizonAndCountActiveExcludesFutureDosesAndOverdueSchedulesLabelOverdue() = runBlocking {
        ModelClock.formats = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 5)
        val store = InMemoryBiohackStore()

        val sema = createDoseEventForSpec(
            id = "sema-1",
            spec = PkCompoundCatalog.SEMAGLUTIDE_SC,
            quantity = DoseQuantity(0.5, DoseUnit.MG),
            takenAtEpochSec = day.atTime(9, 0).atZone(zone).toEpochSecond(),
        )
        store.logDose(sema)
        val cafMorning = createDoseEventForSpec(
            id = "caf-am",
            spec = PkCompoundCatalog.CAFFEINE,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(8, 15).atZone(zone).toEpochSecond(),
        )
        store.logDose(cafMorning)
        val theanineFuture = createDoseEventForSpec(
            id = "thea-pm",
            spec = PkCompoundCatalog.L_THEANINE,
            quantity = DoseQuantity(200.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(21, 30).atZone(zone).toEpochSecond(),
        )
        store.logDose(theanineFuture)

        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val semaSnap = loader.loadDoseActivityDetail(sema.id, day, zone)!!
        assertEquals(168L, resolveClearanceHorizonHours(semaSnap))
        assertEquals("7-day clearance", formatClearanceSectionTitle(semaSnap))

        // At 12:00, only Caffeine (08:15) & Semaglutide (09:00) have been taken; 21:30 L-Theanine is future.
        val noonSec = day.atTime(12, 0).atZone(zone).toEpochSecond()
        val snap24h = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val model = GoosePkVerticalWaterfallMath.buildDayModel(snap24h, zone, noonSec)
        assertEquals(3, model.lanes.size) // all 3 plotted in 24h day view
        assertEquals(2, countActiveOnBoardCompounds(snap24h, model, noonSec))

        // At 11:36 AM, a 08:00 AM unlogged daily schedule must label "Overdue ...".
        val schedule = DoseSchedule(
            id = "sched-creatine",
            compoundId = PkCompoundCatalog.CREATINE_MONOHYDRATE.id,
            startEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            active = true,
            steps = listOf(TitrationStep(0, DoseQuantity(5.0, DoseUnit.G), 24.0, 28, "5 g daily")),
        )
        val now1136 = day.atTime(11, 36).atZone(zone).toEpochSecond()
        val suggestion = resolveNextScheduledDose(
            schedule = schedule,
            compoundName = PkCompoundCatalog.CREATINE_MONOHYDRATE.name,
            confirmedDoses = emptyList(),
            nowEpochSec = now1136,
            zone = zone,
        )!!
        assertTrue("Expected Overdue label at 11:36 for 08:00 schedule, got '${suggestion.dueLabel}'", suggestion.dueLabel.startsWith("Overdue "))

        // At 03:16 AM (before the 4 AM logical rollover), an unlogged 08:00 AM daily schedule on the logical day must also label "Overdue ...".
        val now0316 = day.plusDays(1).atTime(3, 16).atZone(zone).toEpochSecond()
        val preRolloverSuggestion = resolveNextScheduledDose(
            schedule = schedule,
            compoundName = PkCompoundCatalog.CREATINE_MONOHYDRATE.name,
            confirmedDoses = emptyList(),
            nowEpochSec = now0316,
            zone = zone,
        )!!
        assertTrue(
            "Expected Overdue label at 03:16 AM logical-day boundary, got '${preRolloverSuggestion.dueLabel}'",
            preRolloverSuggestion.dueLabel.startsWith("Overdue "),
        )
    }

    @Test
    fun computeDoseAdjustedEffectsEnforcesMinNightsPowerGateAndNeutralSilver() {
        val withFew = (1L..4L).map { idx ->
            PkDayBodyOutcome("2026-12-0$idx", deepMinutes = 50.0, restingHrBpm = 62.0, hrvMs = 45.0)
        }
        val without = (10L..29L).map { idx ->
            PkDayBodyOutcome("2026-11-$idx", deepMinutes = 90.0, restingHrBpm = 52.0, hrvMs = 78.0)
        }
        val adjusted = computeDoseAdjustedEffects(withFew, without)
        assertEquals(3, adjusted.size)
        assertTrue(adjusted.values.all { !it.isPowered && it.tone == EffectSignalTone.NEUTRAL_SILVER })
        assertTrue(adjusted.values.all { it.welch.nWith < INTERFEROMETER_MIN_NIGHTS })
    }

    @Test
    fun substancesDayFieldSeriesCombinesDepotAndFastClearerOnSharedAxisAndKeepsEveningTicks() = runBlocking {
        ModelClock.formats = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 5)
        val meal1915 = day.atTime(19, 15).atZone(zone).toEpochSecond()
        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "sema-carry",
                spec = PkCompoundCatalog.SEMAGLUTIDE_SC,
                quantity = DoseQuantity(0.5, DoseUnit.MG),
                takenAtEpochSec = day.minusDays(2).atTime(9, 0).atZone(zone).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "caf-morning",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(95.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(meals = listOf(meal1915)), Dispatchers.Unconfined)
        val snapshot = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val model = GoosePkVerticalWaterfallMath.buildDayModel(snapshot, zone, day.atTime(18, 0).atZone(zone).toEpochSecond())

        val fieldSeries = buildSubstancesDayFieldSeries(snapshot, model, GooseDarkTokens)
        val cafCh = fieldSeries.channels.firstOrNull { it.compoundId == PkCompoundCatalog.CAFFEINE.id }
        val semaCh = fieldSeries.channels.firstOrNull { it.compoundId == PkCompoundCatalog.SEMAGLUTIDE_SC.id }
        assertNotNull(cafCh)
        assertNotNull(semaCh)
        assertEquals(1.0f, cafCh!!.weight, 1e-4f)
        assertEquals(FIELD_WEEKLY_WEIGHT, semaCh!!.weight, 1e-4f)

        val fitted130 = GoosePkVerticalWaterfallMath.fitModelToMajorViewport(model, zone, targetPlotHeightDp = 520f)
        val tickLabels = fitted130.hourTicks.mapNotNull { it.second }
        assertTrue("Expected 8:00\u00A0PM tick in $tickLabels", tickLabels.contains("8:00\u00A0PM"))
        assertTrue("Expected Meal 7:15\u00A0PM event", fitted130.events.any { it.title == "Meal 7:15\u00A0PM" })
    }

    @Test
    fun usualLinesFilterDueSchedulesAndNocturnalSummaryBehaveCleanly() {
        val baseline = PkSevenDayUsualBaseline(
            deepMinutes = 88.0,
            restingHrBpm = 53.0,
            hrvMs = 68.0,
            recoveryPct = 80.0,
        )
        assertEquals("Usual: Deep sleep 88m · Resting HR 53 · HRV 68 ms · Recovery 80%", formatSevenDayUsualLine(baseline))
        assertEquals(
            listOf("Deep sleep 88m · Resting HR 53", "HRV 68 ms · Recovery 80%"),
            formatSevenDayUsualLines(baseline),
        )
        assertTrue(formatSevenDayUsualLines(PkSevenDayUsualBaseline()).isEmpty())

        val schedules = listOf(
            PkScheduledDoseSuggestion(
                scheduleId = "s1", compoundId = "caffeine", compoundName = "Caffeine",
                stepIndex = 0, stepLabel = "Morning", quantity = DoseQuantity(95.0, DoseUnit.MG),
                route = Route.ORAL, formulation = Formulation.IMMEDIATE_RELEASE,
                intervalHours = 24.0, dueLabel = "Due now", isDue = true,
            ),
            PkScheduledDoseSuggestion(
                scheduleId = "s2", compoundId = "semaglutide_sc", compoundName = "Semaglutide",
                stepIndex = 0, stepLabel = "Weekly", quantity = DoseQuantity(0.5, DoseUnit.MG),
                route = Route.SUBCUTANEOUS, formulation = Formulation.IMMEDIATE_RELEASE,
                intervalHours = 168.0, dueLabel = "Next in 7 days", isDue = false,
            ),
        )
        val filtered = filterDueSchedules(schedules)
        assertEquals(listOf("s1"), filtered.map { it.scheduleId })

        val night = PkDoseNightContext(
            sleepStartEpochSec = 1_700_000_000L,
            restingHrBpm = 53.0,
            rhrNadirOffsetHours = 3.0,
            onsetSource = DoseNightOnsetSource.MEASURED,
        )
        val hrSeries = listOf(
            1_700_000_000L to 62.0,
            1_700_010_800L to 52.0,
            1_700_020_000L to 58.0,
        )
        val lowestSummary = resolveNocturnalLowestHrSummary(
            measuredSleepHrSeries = hrSeries,
            rhrNadirEpochSec = 1_700_010_800L,
            night = night,
            formatTime = { ts -> "T${ts - 1_700_000_000L}" },
        )
        assertEquals("52 bpm · T10800 · avg 57", lowestSummary)
    }

    @Test
    fun ethanolClearanceWindowFitsEliminationSuppressesBolusPeakAndJoinsBacUnit() = runBlocking {
        ModelClock.formats = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 6)
        val takenAt = day.atTime(20, 15).atZone(zone).toEpochSecond()
        val store = InMemoryBiohackStore()
        val ethDose = createDoseEventForSpec(
            id = "eth-bolus",
            spec = PkCompoundCatalog.ETHANOL,
            quantity = DoseQuantity(28.0, DoseUnit.G),
            takenAtEpochSec = takenAt,
            utcOffsetSeconds = 0,
        )
        store.logDose(ethDose)

        val loader = PkSnapshotLoader(store, StubTelemetry(), Dispatchers.Unconfined)
        val ethSnap = loader.loadDoseActivityDetail(ethDose.id, day, zone)!!

        val ethHorizon = resolveClearanceHorizonHours(ethSnap)
        assertTrue("Expected tight ethanol clearance window <= 16h, got $ethHorizon", ethHorizon in 8L..16L)
        assertEquals("Dose taken", formatConsumerCurveHeader(ethSnap.curve))

        val daySnap = loader.load24hSnapshot(day, zone, stepSec = 900L, plannedBedtimeHour = 22)
        val dayModel = GoosePkVerticalWaterfallMath.buildDayModel(daySnap, zone, takenAt + 1_800L)
        val doseEvent = dayModel.events.first { it.doseId == ethDose.id }
        assertEquals("8:15\u00A0PM Alcohol 28\u00A0g", doseEvent.title)
        assertNull("Bolus ethanol dose must not repeat taken time as peak", doseEvent.detail)

        val bedHeadline = GoosePkVerticalWaterfallMath.bedtimeHeadlineRounded(dayModel)
        assertNotNull(bedHeadline)
        assertTrue(
            "Expected non-breaking word-joined g\u2060/\u2060dL unit in '${bedHeadline!!.second}'",
            bedHeadline.second.contains("\u00A0g\u2060/\u2060dL"),
        )

        val cafStore = InMemoryBiohackStore()
        val cafDose = createDoseEventForSpec(
            id = "caf-dose",
            spec = PkCompoundCatalog.CAFFEINE,
            quantity = DoseQuantity(120.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            utcOffsetSeconds = 0,
        )
        cafStore.logDose(cafDose)
        val cafSnap = PkSnapshotLoader(cafStore, StubTelemetry(), Dispatchers.Unconfined)
            .loadDoseActivityDetail(cafDose.id, day, zone)!!
        assertEquals("Dose taken", formatConsumerCurveHeader(cafSnap.curve))
    }
}
