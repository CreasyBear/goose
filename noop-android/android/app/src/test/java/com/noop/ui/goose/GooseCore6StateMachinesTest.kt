package com.noop.ui.goose

import com.noop.domain.DatasetKey
import com.noop.domain.GooseDayProvenance
import com.noop.domain.GooseLogic
import com.noop.domain.RecoveryTier


import com.noop.data.ReducedBehaviourImpact
import com.noop.data.ToolsAndMoreStore
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.HealthMonitorReducer
import com.noop.ui.RecoveryStateReducer
import com.noop.ui.RecoveryUiState
import com.noop.ui.SleepStateReducer
import com.noop.ui.SleepUiState
import com.noop.ui.StressStateReducer
import com.noop.ui.StressUiState
import com.noop.ui.UnscoredRecoveryReason
import com.noop.ui.sleep.HypnogramStage
import com.noop.ui.sleep.resolveHypnogramStage
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.prefs.TemperatureUnit
import androidx.compose.ui.graphics.Color
import com.noop.analytics.Baselines
import com.noop.analytics.DaytimeStress
import com.noop.analytics.IllnessSignalEngine
import com.noop.analytics.VitalBands
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.JournalImpactRow
import com.noop.biohack.JournalImpactStatus
import com.noop.ble.ledger.InMemoryLinkLedger
import com.noop.core.CoreChargeDrivers
import com.noop.core.CoreIntegrity
import com.noop.core.CoreJournal
import com.noop.core.CoreRead
import com.noop.core.CoreRuntime
import com.noop.core.CoreStress
import com.noop.data.DailyMetric
import com.noop.data.GooseBackupPrefsCodec
import com.noop.data.raw.InMemoryRawOutbox
import com.noop.stability.DbMaintenanceResult
import com.noop.stability.GooseMaintenanceEngine
import com.noop.prefs.NoopPrefs
import com.noop.ui.Vital
import com.noop.ui.VitalDirection
import com.noop.ui.VitalMetricKind
import com.noop.ui.classifyVitalDirection
import com.noop.vitals.Spo2HonestyGuard
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import com.noop.ui.today.resolveMatchedTodaySnapshot

class GooseCore6StateMachinesTest {

    private fun sampleDay(
        day: String = "2026-11-24",
        charge: Double? = 72.0,
        effort: Double? = 45.0,
        rest: Double? = 84.0,
        hrv: Double? = 68.0,
        restingHr: Int? = 52,
        sleepMinutes: Double? = 450.0,
        skinTempDev: Double? = 0.0,
        chargeConfidence: String? = "solid",
        chargeBaselineNights: Int? = 21,
        feverFlagged: Boolean = false,
        sleepSettled: Boolean = true,
        editedSleep: Boolean = false,
    ) = CoreRead.Day(
        day = day,
        charge = charge,
        effort = effort,
        rest = rest,
        sleepMinutes = sleepMinutes,
        deepMinutes = 90.0,
        remMinutes = 100.0,
        lightMinutes = 260.0,
        efficiency = 0.91,
        restingHr = restingHr,
        hrv = hrv,
        respRate = 14.5,
        spo2 = null,
        skinTempDev = skinTempDev,
        steps = 8400,
        heroSource = listOf("whoop-mg"),
        editedSleep = editedSleep,
        chargeConfidence = chargeConfidence,
        chargeBaselineNights = chargeBaselineNights,
        feverFlagged = feverFlagged,
        sleepSettled = sleepSettled,
    )

    // =========================================================================
    // SM-17: Recovery / Charge + Fever Never Blanks Recovery
    // =========================================================================

    @Test
    fun oneObservedDailySpo2CannotBecomeACalibratedWindow() {
        val day = LocalDate.of(2026,11,24)
        val row = DailyMetric(deviceId="mg-noop",day=day.toString(),spo2Pct=96.0)
        val model = HealthMonitorReducer.evaluate(day,listOf(row),emptyList(),true, temp = TemperatureUnit.CELSIUS)
        assertEquals("Observed daily SpO2",model.spo2Caption)
        assertEquals(0,model.spo2HonestyState.totalInputRecords)
        assertTrue(model.spo2HonestyState.windows.isEmpty())
        assertNull(model.spo2HonestyState.provenance)
    }

    @Test
    fun recoverySettlingWarmingUpUnscoredAndConfidenceSuffix() {
        assertEquals(RecoveryUiState.Loading, RecoveryStateReducer.reduce(loading = true, day = null, temp = TemperatureUnit.CELSIUS))

        val settling = RecoveryStateReducer.reduce(loading = false, day = sampleDay(sleepSettled = false), temp = TemperatureUnit.CELSIUS)
        assertTrue(settling is RecoveryUiState.Settling)

        val warming = RecoveryStateReducer.reduce(
            loading = false,
            day = sampleDay(charge = null, chargeConfidence = "calibrating", chargeBaselineNights = 5),
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(RecoveryUiState.WarmingUp(validNights = 5, target = 14), warming)

        val missing = RecoveryStateReducer.reduce(
            loading = false,
            day = sampleDay(charge = null, sleepMinutes = 0.0),
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(RecoveryUiState.Unscored(UnscoredRecoveryReason.MISSING_SLEEP), missing)

        val building = RecoveryStateReducer.reduce(
            loading = false,
            day = sampleDay(charge = 64.0, chargeConfidence = "building", chargeBaselineNights = 9),
            temp = TemperatureUnit.CELSIUS,
        ) as RecoveryUiState.Scored
        assertEquals("· Building (9/14)", building.confidenceSuffix)
        assertFalse(building.feverFlagged)
        assertNull(building.feverBannerTitle)

        val solid = RecoveryStateReducer.reduce(
            loading = false,
            day = sampleDay(charge = 82.0, chargeConfidence = "solid", chargeBaselineNights = 28),
            temp = TemperatureUnit.CELSIUS,
        ) as RecoveryUiState.Scored
        assertNull(solid.confidenceSuffix)
    }

    @Test
    fun todaySnapshotGatingPreventsStaleDateRenderFlashWhileDayBLoads() {
        // Residual P2 #8: Switching from Day A to Day B while IO is pending must NOT render
        // Day A's Recovery/Sleep/Strain/HRV/RHR under Day B's date header.
        val dayA = LocalDate.of(2026, 11, 24)
        val dayB = LocalDate.of(2026, 11, 25)
        val keyA = DatasetKey("strap-1", "today", dayA.toString(), "UTC", 1L)
        val keyB = DatasetKey("strap-1", "today", dayB.toString(), "UTC", 1L)

        val snapA = GooseTodaySnapshot(
            datasetKey = keyA,
            date = dayA,
            day = sampleDay(day = dayA.toString(), charge = 84.0, effort = 55.0, rest = 91.0, hrv = 72.0, restingHr = 50),
            baselines = mapOf(CoreRead.Metric.Hrv to 65.0),
            hrPoints = emptyList(),
            journalCount = 4,
            provenance = GooseDayProvenance.MgLive,
            chargeProvenance = null,
            daytimeStressMean = 1.6,
        )

        // While Day B is loading (snapshot is still snapA): matched snapshot is null -> neutral loading dashes
        val whileLoadingB = resolveMatchedTodaySnapshot(snapA, selectedDate = dayB, expectedKey = keyB)
        assertNull("Day A snapshot must NOT match Day B while IO is pending", whileLoadingB)
        assertEquals(
            RecoveryUiState.Loading,
            RecoveryStateReducer.reduce(loading = whileLoadingB == null, day = whileLoadingB?.day, provenance = whileLoadingB?.chargeProvenance, temp = TemperatureUnit.CELSIUS),
        )
        assertEquals("—", GooseLogic.formatPercent(whileLoadingB?.day?.charge))
        assertEquals("—", GooseLogic.formatPercent(whileLoadingB?.day?.rest))
        assertEquals("—", GooseLogic.formatStrainFromEffort(whileLoadingB?.day?.effort))
        assertEquals("—", GooseLogic.formatHrvMs(whileLoadingB?.day?.hrv))
        assertEquals("—", GooseLogic.formatBpm(whileLoadingB?.day?.restingHr))

        // Same-date, same-strap, same-zone coreRevision updates preserve the matched snapshot
        // (stale-while-revalidate) so active sync/backfill never blanks Charge/Recovery to Loading,
        // while strap or timezone switches STILL gate to null until the new context lands.
        val keyBRev2 = keyB.copy(revision = 2L)
        val keyBOtherStrap = keyB.copy(sourceIdentity = "strap-2")
        val keyBOtherZone = keyB.copy(zoneId = "Asia/Singapore")
        val snapB = snapA.copy(
            datasetKey = keyB,
            date = dayB,
            day = sampleDay(day = dayB.toString(), charge = 61.0, hrv = 58.0, restingHr = 55),
        )
        assertEquals(snapB, resolveMatchedTodaySnapshot(snapB, selectedDate = dayB, expectedKey = keyB))
        assertEquals(snapB, resolveMatchedTodaySnapshot(snapB, selectedDate = dayB, expectedKey = keyBRev2))
        assertNull(resolveMatchedTodaySnapshot(snapB, selectedDate = dayB, expectedKey = keyBOtherStrap))
        assertNull(resolveMatchedTodaySnapshot(snapB, selectedDate = dayB, expectedKey = keyBOtherZone))
    }

    @Test
    fun recoveryFeverNeverBlanksScoreAndPreservesRestorativeTarget() {
        val state = RecoveryStateReducer.reduce(
            loading = false,
            day = sampleDay(
                charge = 22.0,
                skinTempDev = 1.3,
                feverFlagged = true,
                chargeConfidence = "solid",
                chargeBaselineNights = 28,
            ),
            temp = TemperatureUnit.CELSIUS,
        )
        assertTrue("Fever day must remain Scored (never blanked)", state is RecoveryUiState.Scored)
        val scored = state as RecoveryUiState.Scored
        assertEquals(22.0, scored.score, 0.01)
        assertEquals(RecoveryTier.Low, scored.tier)
        assertTrue(scored.feverFlagged)
        assertEquals("Elevated skin temp (+1.3 °C)", scored.feverBannerTitle)
        assertEquals("Excluded from baseline & journal stats", scored.feverBannerDetail)

        val target = requireNotNull(CoreRead.StrainTarget.ofRecovery(scored.score))
        assertEquals(0.0, target.low, 0.01)
        assertEquals(10.0, target.high, 0.01)
    }

    // =========================================================================
    // SM-16: Sleep State Machine, Unknown Stage & CSV Totals-Only
    // =========================================================================

    @Test
    fun sleepSettlingUnwornCsvTotalsAndUnknownStageDistinctFromLight() {
        val date = LocalDate.of(2026, 11, 24)
        assertTrue(SleepStateReducer.reduce(false, date, sampleDay(sleepSettled = false), null) is SleepUiState.Settling)
        assertTrue(SleepStateReducer.reduce(false, date, sampleDay(sleepMinutes = 0.0, rest = null), null) is SleepUiState.Unworn)

        val csvNight = CoreRead.Night(
            startTs = 1_700_000_000L,
            endTs = 1_700_028_800L,
            efficiency = 0.90,
            restingHr = 52,
            hrv = 65.0,
            edited = false,
            stages = emptyList(),
            minutes = mapOf("deep" to 90.0, "rem" to 105.0, "light" to 240.0, "wake" to 45.0),
        )
        val csvScored = SleepStateReducer.reduce(false, date, sampleDay(), csvNight) as SleepUiState.Scored
        assertTrue(csvScored.isTotalsOnlyCsv)
        assertFalse(csvScored.hasHypnogramEpochs)

        assertEquals(HypnogramStage.UNKNOWN, resolveHypnogramStage("unknown"))
        assertEquals(HypnogramStage.UNKNOWN, resolveHypnogramStage("abstained"))
        assertEquals("Unscored", HypnogramStage.UNKNOWN.scrubLabel)
        assertTrue(HypnogramStage.UNKNOWN.lane != HypnogramStage.LIGHT.lane)
    }

    // =========================================================================
    // SM-18: DST Day Bounds, Off-Wrist Gap Splitting, Sleep Ceiling & Stress
    // =========================================================================

    @Test
    fun dstBoundsHandle23hSpringForwardAnd25hFallBack() {
        val ny = ZoneId.of("America/New_York")
        val (s23, e23) = GooseTelemetryMath.localDayBoundsEpoch(LocalDate.of(2026, 3, 8), ny)
        assertEquals(23L * 3600L, e23 - s23)

        val (s25, e25) = GooseTelemetryMath.localDayBoundsEpoch(LocalDate.of(2026, 11, 1), ny)
        assertEquals(25L * 3600L, e25 - s25)
    }

    @Test
    fun heartRateAndStressPolylinesBreakAcrossOffWristGaps() {
        val hr = listOf(
            CoreRead.HeartPoint(1_000L, 60.0),
            CoreRead.HeartPoint(1_300L, 62.0),
            CoreRead.HeartPoint(3_100L, 65.0), // +1800s > 900s gap
            CoreRead.HeartPoint(3_400L, 68.0),
        )
        val segs = GooseTelemetryMath.splitHeartRateByGaps(hr)
        assertEquals(2, segs.size)
        assertEquals(listOf(1_000L, 1_300L), segs[0].map { it.ts })
        assertEquals(listOf(3_100L, 3_400L), segs[1].map { it.ts })
        assertEquals(listOf(1_300L to 3_100L), GooseTelemetryMath.offWristGaps(hr))

        val date = LocalDate.of(2026, 11, 24)
        val zone = ZoneId.of("UTC")
        val t0 = date.atTime(7, 0).atZone(zone).toEpochSecond()
        val stressPoints = listOf(
            DaytimeStress.HourPoint(7, t0, 1.1, 64.0, 48.0, false, null),
            DaytimeStress.HourPoint(8, t0 + 3600L, null, 145.0, null, true, "workout"),
            DaytimeStress.HourPoint(9, t0 + 7200L, 1.8, 72.0, 38.0, false, null),
        )
        val stressDay = CoreStress.Day(
            result = DaytimeStress.Result(
                hours = stressPoints,
                sustainedHigh = false,
                sustainedRun = 0,
                dayMean = 1.45,
                peak = stressPoints[2],
                activityMaskedHours = 1,
                highStressMinutes = 0,
                hrOnlyFallback = false,
                timeline = stressPoints,
            ),
            usesPersonalBaseline = true,
            windowStartTs = t0,
            windowEndTs = t0 + 14 * 3600L,
            windowSource = "sleep_anchored",
            densityMode = "30s_banked",
        )
        val reduced = StressStateReducer.reduce(false, date, zone, stressDay) as StressUiState.Scored
        assertTrue(reduced.isSleepAnchored)
        assertTrue(reduced.isBanked30s)
        assertEquals(2, reduced.scoredSegments.size)
        assertEquals(1, reduced.maskedPoints.size)
        assertEquals("WORKOUT · MASKED", StressStateReducer.maskScrubLabel(reduced.maskedPoints.first()))
    }

    @Test
    fun sleepChartCeilingScalesCleanlyAboveMaxDurationAndNeed() {
        val (ceilNormal, ticksNormal) = GooseTelemetryMath.computeSleepChartCeilingMinutes(460.0, 480.0)
        assertEquals(540.0, ceilNormal, 0.01)
        assertEquals(540.0, ticksNormal.first(), 0.01)

        val (ceilLong, ticksLong) = GooseTelemetryMath.computeSleepChartCeilingMinutes(640.0, 480.0)
        assertTrue("10h40m night must scale ceiling above 640m", ceilLong >= 720.0)
        assertEquals(ceilLong, ticksLong.first(), 0.01)
        assertEquals(0.0, ticksLong.last(), 0.01)
    }

    // =========================================================================
    // SM-19: Health Monitor Directional Bands, SpO2 5-State Honesty & Illness
    // =========================================================================

    @Test
    fun healthMonitorDirectionalBandsSpo2HonestyAndIllnessSignal() {
        val baseDate = LocalDate.of(2026, 11, 24)
        val healthyDays = (19 downTo 1).map { ago ->
            val d = baseDate.minusDays(ago.toLong()).toString()
            DailyMetric(
                day = d,
                deviceId = "whoop-noop",
                avgHrv = 60.0 + (ago % 3),
                restingHr = 55,
                respRateBpm = 14.5,
                skinTempDevC = 0.0,
                spo2Pct = null,
            )
        } + DailyMetric(
            day = baseDate.toString(),
            deviceId = "whoop-noop",
            avgHrv = 92.0, // Favorable high HRV
            restingHr = 48, // Favorable low RHR
            respRateBpm = 14.4,
            skinTempDevC = 0.0,
            spo2Pct = null,
        )

        fun buildVital(
            key: String,
            label: String,
            unit: String,
            kind: VitalMetricKind,
            value: Double?,
            hist: List<Double?>,
            popRange: ClosedFloatingPointRange<Double>,
            cfg: com.noop.analytics.MetricCfg?,
        ): Vital {
            val banding = VitalBands.band(value, hist, popRange, cfg)
            val dir = classifyVitalDirection(kind, value, hist, popRange, cfg)
            return Vital(
                key = key,
                label = label,
                unit = unit,
                value = value,
                format = { "%.0f".format(it) },
                missingCaption = "No data",
                banding = banding,
                metricColor = Color.White,
                direction = dir,
            )
        }

        val priorHrv = healthyDays.dropLast(1).map { it.avgHrv }
        val priorRhr = healthyDays.dropLast(1).map { it.restingHr?.toDouble() }
        val vitals = listOf(
            buildVital("hrv", "HRV", "ms", VitalMetricKind.HRV, 92.0, priorHrv, 40.0..120.0, Baselines.hrvLnCfg),
            buildVital("rhr", "RHR", "bpm", VitalMetricKind.RHR, 48.0, priorRhr, 40.0..60.0, Baselines.restingHRCfg),
        )
        assertEquals(VitalDirection.FAVORABLE, vitals[0].direction)
        assertEquals(VitalDirection.FAVORABLE, vitals[1].direction)

        val modelToggleOff = HealthMonitorReducer.evaluate(
            selectedDate = baseDate,
            days = healthyDays,
            vitals = vitals,
            spo2ToggleEnabled = false,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(0, modelToggleOff.outOfRangeCount)
        assertEquals(Spo2HonestyGuard.Spo2NightState.TOGGLE_OFF, modelToggleOff.spo2HonestyState.state)
        assertEquals("SpO2 disabled on strap", modelToggleOff.spo2Caption)

        val modelZeroValid = HealthMonitorReducer.evaluate(
            selectedDate = baseDate,
            days = healthyDays,
            vitals = vitals,
            spo2ToggleEnabled = true,
            hasRawSpo2Records = true,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.ZERO_VALID, modelZeroValid.spo2HonestyState.state)
        assertEquals("Low overnight signal", modelZeroValid.spo2Caption)

        val sickDays = healthyDays.dropLast(1) + DailyMetric(
            day = baseDate.toString(),
            deviceId = "whoop-noop",
            avgHrv = 34.0,
            restingHr = 66,
            respRateBpm = 17.5,
            skinTempDevC = 1.4,
            spo2Pct = null,
        )
        val sickVitals = listOf(
            buildVital("hrv", "HRV", "ms", VitalMetricKind.HRV, 34.0, priorHrv, 40.0..120.0, Baselines.hrvLnCfg),
            buildVital("rhr", "RHR", "bpm", VitalMetricKind.RHR, 66.0, priorRhr, 40.0..60.0, Baselines.restingHRCfg),
        )
        val sickModel = HealthMonitorReducer.evaluate(
            selectedDate = baseDate,
            days = sickDays,
            vitals = sickVitals,
            spo2ToggleEnabled = true,
            temp = TemperatureUnit.CELSIUS,
        )
        assertTrue(sickModel.outOfRangeCount >= 2)
        assertNotNull(sickModel.illnessResult)
        assertTrue(
            sickModel.illnessResult!!.level in setOf(
                IllnessSignalEngine.Level.RAISED,
                IllnessSignalEngine.Level.MILD,
                IllnessSignalEngine.Level.ALREADY_UNWELL,
            ),
        )
    }

    // =========================================================================
    // SM-20: Journal Impact Reducer (>=10 Ranked vs 1..9 Silent Building)
    // =========================================================================

    @Test
    fun journalImpactReducerSeparatesRankedFromSilentBuilding() {
        val rows = listOf(
            JournalImpactRow(
                canonical = "magnesium",
                displayName = "Magnesium",
                outcome = "HRV (ms)",
                nYes = 14,
                nNo = 16,
                lagDays = 1,
                effectDelta = 5.2,
                ciLow = 1.4,
                ciHigh = 9.0,
                excludesZero = true,
                fdrSignificant = true,
                feverDaysExcluded = 1,
                status = JournalImpactStatus.Ranked,
            ),
            JournalImpactRow(
                canonical = "sauna",
                displayName = "Sauna",
                outcome = "Recovery %",
                nYes = 6,
                nNo = 12,
                lagDays = 1,
                effectDelta = null,
                ciLow = null,
                ciHigh = null,
                excludesZero = false,
                fdrSignificant = false,
                feverDaysExcluded = 0,
                status = JournalImpactStatus.Building(6, 12, 10),
            ),
        )
        val mapped = ToolsAndMoreStore.reduceBehaviourImpact(rows)
        assertEquals(2, mapped.size)
        val ranked = mapped[0] as ReducedBehaviourImpact.Ranked
        assertTrue(ranked.excludesZero)
        assertTrue(ranked.isPositiveForOutcome)
        assertEquals("next morning", ranked.lagLabel)

        val building = mapped[1] as ReducedBehaviourImpact.Building
        assertEquals(6, building.minGroupCount)
        assertEquals(10, building.target)
    }

    // =========================================================================
    // SwiftCore Bridge Wrappers, TimeZone Transitions, Backup Prefs & Integrity
    // =========================================================================

    /**
     * RECOVERY-006: a strap still on after the wake is every ordinary day, and the core settles that night. Android goes by
     * the core's `sleepSettled` alone, never by the reason beside it, so the score and the night both show.
     */
    @Test
    fun aStrapWornAllDayKeepsItsScoreAndACutShortNightDoesNot() {
        fun day(settled: Boolean, verdict: String) = CoreRead.parseDay(
            """{"day":"2026-11-24","charge":64.0,"sleepMinutes":420.0,"chargeConfidence":"solid","chargeBaselineNights":28,
               "sleepSettled":$settled,"sleepVerdict":"$verdict","wakeMayBeEarly":true}""",
        )!!
        val date = LocalDate.of(2026, 11, 24)
        val worn = day(settled = true, verdict = "wakeLooksEarly")
        val recovery = RecoveryStateReducer.reduce(loading = false, day = worn, temp = TemperatureUnit.CELSIUS)
        assertEquals(64.0, (recovery as RecoveryUiState.Scored).score, 0.0)
        assertFalse(SleepStateReducer.reduce(false, date, worn, null) is SleepUiState.Settling)

        val cutShort = day(settled = false, verdict = "awaitingSync")
        assertTrue(RecoveryStateReducer.reduce(loading = false, day = cutShort, temp = TemperatureUnit.CELSIUS) is RecoveryUiState.Settling)
        assertTrue(SleepStateReducer.reduce(false, date, cutShort, null) is SleepUiState.Settling)
    }

    @Test
    fun swiftCoreBridgeWrappersParseAdditiveContractsCleanly() {
        val tzPayload = CoreRuntime.buildTimeZonePayload(
            zoneId = ZoneId.of("America/New_York"),
            now = Instant.parse("2026-06-15T12:00:00Z"),
        )
        assertEquals("America/New_York", tzPayload.getString("tzId"))
        assertTrue(tzPayload.getJSONArray("transitions").length() >= 10)

        val dayJson = """
            {
              "day":"2026-11-24","charge":26.0,"effort":35.0,"rest":81.0,"hrv":42.0,"restingHR":61,
              "sleepMinutes":420.0,"skinTempDev":1.2,"editedSleep":true,
              "chargeConfidence":"building","chargeBaselineNights":8,"feverFlagged":true,"sleepSettled":false
            }
        """.trimIndent()
        val parsedDay = CoreRead.parseDay(dayJson)!!
        assertTrue(parsedDay.editedSleep)
        assertEquals("building", parsedDay.chargeConfidence)
        assertEquals(8, parsedDay.chargeBaselineNights)
        assertTrue(parsedDay.feverFlagged)
        assertFalse(parsedDay.sleepSettled)

        val driversJson = """
            {
              "confidence":"building","baselineNights":9,"feverFlagged":true,"skinTempDev":1.1,
              "drivers":[{"label":"HRV","deltaPoints":-14,"valueText":"42 ms","baselineText":"64 ms","verdict":"Below baseline"}]
            }
        """.trimIndent()
        val drivers = CoreChargeDrivers.parse(driversJson)!!
        assertEquals("building", drivers.confidence)
        assertEquals(9, drivers.baselineNights)
        assertTrue(drivers.feverFlagged)
        assertEquals(1, drivers.drivers.size)
        assertEquals("64 ms", drivers.drivers.first().baselineText)

        val parsedEntries = CoreJournal.parseDayEntries("""{"entries":[{"day":"2026-11-24","question":"Alcohol","answeredYes":false}]}""")!!
        assertEquals(1, parsedEntries.size)
        assertEquals("Alcohol", parsedEntries.first().question)

        val integrity = CoreIntegrity.parse("""{"ok":true,"integrity":"ok","walCheckpointed":true}""")!!
        assertTrue(integrity.ok)
        assertTrue(integrity.walCheckpointed)
        assertEquals("ok", integrity.integrity)

        val encoded = GooseBackupPrefsCodec.encode(
            mapOf(
                NoopPrefs.KEY_BACKGROUND_CONNECTION to true,
                NoopPrefs.KEY_ILLNESS_WATCH to true,
                NoopPrefs.KEY_JOURNAL_REMINDER_ENABLED to false,
                NoopPrefs.KEY_STRESS_PERSONAL_BASELINE to true, // retired Bucket 2 key must be dropped
                NoopPrefs.KEY_POWER_SAVING_BATTERY_PCT to 20, // retired Bucket 1 key must be dropped
                "secret.macAddress" to "AA:BB:CC:DD:EE:FF", // non-whitelisted must be dropped
            ),
        )!!
        val decoded = GooseBackupPrefsCodec.decode(encoded)
        assertEquals(true, decoded[NoopPrefs.KEY_BACKGROUND_CONNECTION])
        assertEquals(true, decoded[NoopPrefs.KEY_ILLNESS_WATCH])
        assertEquals(false, decoded[NoopPrefs.KEY_JOURNAL_REMINDER_ENABLED])
        assertFalse(decoded.containsKey(NoopPrefs.KEY_STRESS_PERSONAL_BASELINE))
        assertFalse(decoded.containsKey(NoopPrefs.KEY_POWER_SAVING_BATTERY_PCT))
        assertFalse(decoded.containsKey("secret.macAddress"))
    }

    @Test
    fun maintenanceEngineSurfacesSwiftCoreIntegrityFailure() = runBlocking {
        val tmpDir = Files.createTempDirectory("goose-maint-core-test").toFile()
        try {
            val cacheDir = tmpDir.resolve("cache").apply { mkdirs() }
            val filesDir = tmpDir.resolve("files").apply { mkdirs() }
            val snapshot = GooseMaintenanceEngine.run(
                nowMs = 1_800_000_000_000L,
                rawOutbox = InMemoryRawOutbox(),
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = cacheDir,
                filesDir = filesDir,
                freeDiskBytesProvider = { 1_024L * 1024L * 1024L },
                extraDbBytesProvider = { 4096L },
                coreIntegrityProvider = {
                    DbMaintenanceResult(
                        dbName = "noop-core.sqlite",
                        quickCheckOk = false,
                        quickCheckMessage = "corrupt btree page 12",
                        walCheckpointed = true,
                        optimized = true,
                    )
                },
            )
            assertFalse(snapshot.allDbIntegrityOk)
            assertTrue(snapshot.dbResults.any { it.dbName == "noop-core.sqlite" && !it.quickCheckOk })
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
