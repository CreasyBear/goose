package com.noop.ui.goose


import com.noop.ui.ChargeConfidenceLevel
import com.noop.ui.HealthMonitorReducer
import com.noop.ui.RecoveryTier
import com.noop.ui.RecoveryUiState
import com.noop.ui.Vital
import com.noop.ui.spo2BandForDisplay
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.prefs.TemperatureUnit
import com.noop.analytics.CircadianEngine
import com.noop.analytics.IllnessSignalEngine
import com.noop.analytics.SleepRegularity
import com.noop.core.CoreEcg
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.data.DailyMetric
import com.noop.data.JournalEntry
import com.noop.data.WorkoutRow
import com.noop.ecg.CoreEcgAnalysisParser
import com.noop.ecg.EcgClinicalPdfRenderer
import com.noop.mg.ecg.EcgPoincareAnalysis
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.EcgSignalAnalysis
import com.noop.ui.HealthVitalsLogic
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.logicalDay
import com.noop.ui.mergeJournalEntries
import com.noop.ui.device.buildEcgDualLensUiModel
import com.noop.ui.device.deriveEcgStripContextChips
import com.noop.ui.trends.buildHealthMonitorBulletMap
import com.noop.vitals.Spo2HonestyGuard
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import com.noop.ui.sleep.GooseSleepCircadianMath

/**
 * Pure-JVM verification suite for RC-H13 Lane B:
 * - Workstream A: `CoreEcgAnalysisParser`, `EcgDualLensUiModel`, and passive ECG context chips.
 * - Workstream B: `Spo2HonestyGuard` (`IMPORTED_HEALTH_CONNECT`), `GooseSpo2Data`, `HealthVitalsLogic`,
 *   `GooseMetricSeriesLoader` provenance tags, and `HealthMonitorReducer` (`SM-19`).
 * - Workstream C: `GooseDeviationRadarMath`, `resolveTodayAnomalyBanner`, and `GooseSleepCircadianMath`.
 */
class GooseCardiacVitalsCircadianTest {

    private fun syntheticEcgSamples(seconds: Int = 12, hz: Int = 100, rrSamples: Int = 90): List<Int?> {
        val total = seconds * hz
        return List(total) { i ->
            val phase = i % rrSamples
            val pWave = 85.0 * exp(-((phase - 14.0) * (phase - 14.0)) / 10.0)
            val qDip = -110.0 * exp(-((phase - 27.0) * (phase - 27.0)) / 2.5)
            val rSpike = 950.0 * exp(-((phase - 30.0) * (phase - 30.0)) / 2.2)
            val sDip = -190.0 * exp(-((phase - 33.5) * (phase - 33.5)) / 3.0)
            val tWave = 210.0 * exp(-((phase - 54.0) * (phase - 54.0)) / 32.0)
            (pWave + qDip + rSpike + sDip + tWave).toInt()
        }
    }

    private fun makeReading(
        id: String = "ecg-1",
        startTs: Long = 1_760_000_000L,
        averageHr: Int? = 67,
        seconds: Int = 12,
        wrist: String = "left",
        resultCode: Int = 0,
    ): CoreEcg.Reading = CoreEcg.Reading(
        id = id,
        startTs = startTs,
        category = "recorded",
        title = "Recorded",
        tone = "neutral",
        averageHr = averageHr,
        variability = 28,
        seconds = seconds,
        wrist = wrist,
        resultCode = resultCode,
        quality = 100,
        missingSegments = 0,
        interruptions = 0,
        status = "ok",
        unreadable = emptyList(),
    )

    @Test
    fun coreEcgAnalysisParserExtractsSwiftCoreIntervalsAndFallsBackCleanlyWhenAbsent() {
        val samples = syntheticEcgSamples()
        val buffer = EcgBuffer(100, EcgHonestyContract.R17_RATE, samples)
        val sig = EcgSignalAnalysis.analyze(buffer)
        val poincare = EcgPoincareAnalysis.analyzeFromSamplesAndPeaksMs(samples, 100, sig.peaks)

        val templateList = List(70) { i ->
            if (i == 25) 0.92 else 0.05 * cos(i * 0.1)
        }
        val coreAnalysis = CoreEcg.Analysis(
            meanHeartRate = 66.7,
            minHeartRate = 63.0,
            maxHeartRate = 70.0,
            irregularBeats = 0,
            rmssdMs = 28.6,
            sdnnMs = 34.2,
            pnn50 = 14.5,
            template = templateList,
            templateRIndex = 25,
            beatsAveraged = 13,
            beatsDetected = 14,
            fiducialsMs = listOf("P" to -160.0, "Q" to -40.0, "J" to 50.0, "T" to 290.0),
            prMs = 160.0,
            qrsMs = 90.0,
            qtMs = 330.0,
            qtcFridericiaMs = 352.0,
        )

        val detailWithSwift = CoreEcg.Detail(
            reading = makeReading(id = "ecg-1", startTs = 1_760_000_000L, averageHr = 67, seconds = 12),
            samples = samples,
            analysis = coreAnalysis,
        )
        val parsedSwift = CoreEcgAnalysisParser.parse(detailWithSwift, 100, sig, poincare)
        assertTrue(parsedSwift.fromSwiftCore)
        assertEquals(160.0, parsedSwift.prMs ?: -1.0, 0.01)
        assertEquals(90.0, parsedSwift.qrsMs ?: -1.0, 0.01)
        assertEquals(352.0, parsedSwift.qtcFridericiaMs ?: -1.0, 0.01)
        assertEquals(34.2, parsedSwift.sdnnMs ?: -1.0, 0.01)
        assertEquals(28.6, parsedSwift.rmssdMs ?: -1.0, 0.01)
        assertEquals(70, parsedSwift.templateMv.size)

        val uiModel = buildEcgDualLensUiModel(parsedSwift, poincare, sig.mainsFraction, 100)
        assertTrue(uiModel.fromSwiftCore)
        assertEquals("160 ms", uiModel.prText)
        assertEquals("90 ms", uiModel.qrsText)
        assertEquals("352 ms", uiModel.qtcText)
        assertNotNull(uiModel.rPeakFraction)
        val labels = uiModel.fiducialMarkers.map { it.label }
        assertEquals(listOf("P", "Q", "J", "T"), labels)

        // Raw JSON parser path
        val templateArr = JSONArray().apply { templateList.forEach { put(it) } }
        val rawJson = JSONObject()
            .put("meanHeartRate", 66.7)
            .put("sdnnMs", 34.2)
            .put("rmssdMs", 28.6)
            .put("template", templateArr)
            .put("templateRIndex", 25)
            .put("prMs", 158.0)
            .put("qrsMs", 88.0)
            .put("qtcFridericiaMs", 350.0)
        val parsedJson = CoreEcgAnalysisParser.parseJson(rawJson, samples, 100)
        assertTrue(parsedJson.fromSwiftCore)
        assertEquals(158.0, parsedJson.prMs ?: -1.0, 0.01)

        // Pure-JVM fallback when SwiftCore analysis is null: never fabricates PR/QT intervals
        val detailFallback = detailWithSwift.copy(analysis = null)
        val parsedFallback = CoreEcgAnalysisParser.parse(detailFallback, 100, sig, poincare)
        assertFalse(parsedFallback.fromSwiftCore)
        assertNull(parsedFallback.prMs)
        assertNull(parsedFallback.qtcFridericiaMs)
        assertTrue(parsedFallback.templateMv.isNotEmpty())
        assertNotNull(parsedFallback.rmssdMs)
    }

    @Test
    fun spo2HonestyPipelineSurfacesHealthConnectWithoutEverAllowingRawOptical() {
        // 1. Raw optical remains hard-blocked with Spo2CalibrationViolationException
        var threw = false
        try {
            Spo2HonestyGuard.CalibratedSpo2Sample(
                timestampSec = 1_000L,
                spo2Pct = 97.0,
                provenance = Spo2HonestyGuard.Spo2Provenance.UNCALIBRATED_RAW_OPTICAL,
            )
        } catch (_: Spo2HonestyGuard.Spo2CalibrationViolationException) {
            threw = true
        }
        assertTrue("Uncalibrated raw optical SpO2 must remain hard-blocked", threw)

        // 2. Health Connect SpO2 resolves to IMPORTED_HEALTH_CONNECT and allows plot
        val hcNight = Spo2HonestyGuard.evaluateNight(
            strapSamples = emptyList(),
            spo2ToggleEnabled = true,
            healthConnectSpo2Pct = 97.4,
            healthConnectAgeDays = 0,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT, hcNight.state)
        assertEquals(Spo2HonestyGuard.Spo2Provenance.HEALTH_CONNECT, hcNight.provenance)
        assertEquals(97.4, hcNight.spo2Pct ?: -1.0, 0.01)
        assertTrue(
            VitalRangeMath.allowSpo2Plot(
                isEstimate = false,
                isNoData = false,
                state = Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT,
            ),
        )

        // 3. Worn MG strap day (spo2Pct == null) + uncovered backfilled day both badge HC, never WHOOP CSV
        val wornMgDay = DailyMetric(
            deviceId = "whoop-mg-noop",
            day = "2026-11-28",
            restingHr = 52,
            avgHrv = 68.0,
            respRateBpm = 14.4,
            spo2Pct = null,
        )
        val backfilledUncoveredDay = DailyMetric(
            deviceId = "my-whoop",
            day = "2026-11-27",
            spo2Pct = 96.8,
        )
        val pureCsvDay = DailyMetric(
            deviceId = "my-whoop",
            day = "2026-11-26",
            spo2Pct = 96.0,
        )
        val hcMap = mapOf("2026-11-28" to 97.2, "2026-11-27" to 96.8)

        val rWorn = GooseSpo2Data.resolveDaySpo2("2026-11-28", wornMgDay, hcMap)
        assertTrue(rWorn is GooseSpo2Data.ResolvedDaySpo2.HealthConnect)
        assertEquals("HC", rWorn.badge)
        assertEquals("97.2%", rWorn.formattedValue(1))

        val rBackfilled = GooseSpo2Data.resolveDaySpo2("2026-11-27", backfilledUncoveredDay, hcMap)
        assertTrue("Backfilled uncovered HC day must not be mislabeled WHOOP CSV", rBackfilled is GooseSpo2Data.ResolvedDaySpo2.HealthConnect)
        assertEquals("HEALTH CONNECT", rBackfilled.metricDrilldownTag)

        val tags = GooseMetricSeriesLoader.resolveSpo2TagsByDay(
            recentDays = listOf(pureCsvDay, backfilledUncoveredDay, wornMgDay),
            hcSpo2ByDay = hcMap,
        )
        assertEquals("IMPORTED", tags[LocalDate.of(2026, 11, 26)])
        assertEquals("HEALTH CONNECT", tags[LocalDate.of(2026, 11, 27)])
        assertEquals("HEALTH CONNECT", tags[LocalDate.of(2026, 11, 28)])

        // 4. HealthVitalsLogic.mergeHealthConnectSpo2 + HealthMonitorReducer (SM-19) surface HC SpO2 on worn MG day
        val days = listOf(pureCsvDay, backfilledUncoveredDay, wornMgDay)
        val mergedDays = HealthVitalsLogic.mergeHealthConnectSpo2(days, hcMap)
        assertEquals(97.2, mergedDays.first { it.day == "2026-11-28" }.spo2Pct ?: -1.0, 0.01)
        assertEquals("HC", HealthVitalsLogic.Provenance.HC.badge)

        val hmModel = HealthMonitorReducer.evaluate(
            selectedDate = LocalDate.of(2026, 11, 28),
            days = days,
            vitals = emptyList(),
            spo2ToggleEnabled = true,
            hcSpo2ByDay = hcMap,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT, hmModel.spo2HonestyState.state)
        assertEquals("Health Connect", hmModel.spo2Caption)

        val carriedModel = HealthMonitorReducer.evaluate(
            selectedDate = LocalDate.of(2026, 11, 30),
            days = days,
            vitals = emptyList(),
            spo2ToggleEnabled = true,
            hcSpo2ByDay = hcMap,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT, carriedModel.spo2HonestyState.state)
        assertEquals("Health Connect · 2d ago", carriedModel.spo2Caption)
    }

    @Test
    fun deviationRadarClassifiesNominalConfounderMultiSignalAndReboundingTrajectory() {
        val baseDate = LocalDate.of(2026, 11, 1)
        val baselineDays = (0 until 20).map { i ->
            DailyMetric(
                deviceId = "whoop-mg-noop",
                day = baseDate.plusDays(i.toLong()).toString(),
                restingHr = 50 + (i % 2),
                avgHrv = 72.0 + (i % 3),
                respRateBpm = 14.2 + (i % 2) * 0.2,
                skinTempDevC = 0.05 * ((i % 3) - 1),
                strain = 10.5,
            )
        }

        // Nominal day with same-day Health Connect SpO2 -> 5/5 in personal band
        val nominalDate = baseDate.plusDays(20)
        val nominalRow = DailyMetric(
            deviceId = "whoop-mg-noop",
            day = nominalDate.toString(),
            restingHr = 51,
            avgHrv = 73.0,
            respRateBpm = 14.3,
            skinTempDevC = 0.0,
            strain = 11.0,
        )
        val nominalHc = (0..20).associate { i ->
            baseDate.plusDays(i.toLong()).toString() to 97.6
        }
        val nominalRadar = GooseDeviationRadarMath.evaluate(
            selectedDate = nominalDate,
            days = baselineDays + nominalRow,
            hcSpo2ByDay = nominalHc,
            recoveryTier = RecoveryTier.High,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(GooseDeviationRadarMath.StatusTier.ALL_IN_RANGE, nominalRadar.statusTier)
        assertEquals(5, nominalRadar.lanes.size)
        assertEquals("HC", nominalRadar.lanes.last().provenanceBadge)
        assertFalse(nominalRadar.autoExpanded)
        assertNull(resolveTodayAnomalyBanner(
            RecoveryUiState.Scored(82.0, RecoveryTier.High, ChargeConfidenceLevel.SOLID, 20, false, 0.0, temp = TemperatureUnit.CELSIUS),
            nominalRadar,
        ))

        // Multi-signal shift WITHOUT feverFlagged -> surfaces Today banner + restrictive training prescription
        val shiftedRow = nominalRow.copy(
            restingHr = 61,
            avgHrv = 41.0,
            respRateBpm = 17.1,
            skinTempDevC = 0.9,
        )
        val watchRadar = GooseDeviationRadarMath.evaluate(
            selectedDate = nominalDate,
            days = baselineDays + shiftedRow,
            recoveryTier = RecoveryTier.Low,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(GooseDeviationRadarMath.StatusTier.MULTI_SIGNAL_WATCH, watchRadar.statusTier)
        assertTrue(watchRadar.shiftedCount >= 3)
        assertTrue(watchRadar.autoExpanded)
        assertTrue(watchRadar.trainingPrescription.contains("0.0-6.0"))

        val todayBanner = resolveTodayAnomalyBanner(
            RecoveryUiState.Scored(28.0, RecoveryTier.Low, ChargeConfidenceLevel.SOLID, 20, false, 0.9, temp = TemperatureUnit.CELSIUS),
            watchRadar,
        )
        assertNotNull("Multi-signal RAISED shift must surface Today DETAILS strip even without feverFlagged", todayBanner)
        assertEquals(IllnessSignalEngine.Level.RAISED, watchRadar.illnessResult?.level)

        // Logged alcohol dampens into CONFOUNDER_EXPLAINED
        val alcoholRadar = GooseDeviationRadarMath.evaluate(
            selectedDate = nominalDate,
            days = baselineDays + shiftedRow,
            confounderAlcohol = true,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(GooseDeviationRadarMath.StatusTier.CONFOUNDER_EXPLAINED, alcoholRadar.statusTier)
        assertTrue(alcoholRadar.statusHeadline.contains("alcohol"))

        // Rebounding trajectory on Day 3 after Day 2 peak
        val day21Peak = shiftedRow.copy(day = baseDate.plusDays(20).toString(), restingHr = 64, skinTempDevC = 1.4)
        val day22Rebound = shiftedRow.copy(
            day = baseDate.plusDays(21).toString(),
            restingHr = 54,
            avgHrv = 64.0,
            respRateBpm = 14.9,
            skinTempDevC = 0.4,
        )
        val reboundRadar = GooseDeviationRadarMath.evaluate(
            selectedDate = baseDate.plusDays(21),
            days = baselineDays + day21Peak + day22Rebound,
            temp = TemperatureUnit.CELSIUS,
        )
        assertTrue(
            "Expected improving/rebounding trajectory copy, got: ${reboundRadar.trajectoryHeadline}",
            reboundRadar.trajectoryHeadline.contains("improving") ||
                reboundRadar.trajectoryHeadline.contains("rebounding"),
        )
    }

    @Test
    fun sleepCircadianMathComputesMidpointLockStreakSocialJetlagAndOptimalBedtime() {
        val zone = ZoneOffset.UTC
        val anchor = LocalDate.of(2026, 11, 20)

        // 7 nights locked at 23:00 -> 07:00 UTC (midpoint 03:00 = 180 min)
        val lockedNights = (6 downTo 0).map { daysAgo ->
            val wakeDate = anchor.minusDays(daysAgo.toLong())
            val startSec = wakeDate.minusDays(1).atTime(23, 0).toEpochSecond(zone)
            val endSec = wakeDate.atTime(7, 0).toEpochSecond(zone)
            GooseSleepCircadianMath.NightWindowInput(wakeDate, startSec, endSec)
        }
        val reg = SleepRegularity(
            sri = 88.4,
            matchedPairs = 1400,
            dayPairs = 6,
            midsleepMin = 180,
            midsleepMeanMin = 180,
            midsleepSdMin = 12.0,
            nightsUsed = 7,
        )
        val debt = CoreSleepDebt.Ledger(
            nightCount = 7,
            onTarget = false,
            isDebt = true,
            deltas = listOf(-30.0, -30.0, -30.0),
            headline = "≈1h 30m",
            tag = "sleep debt",
            read = "",
            balanceText = "-1h 30m",
            needText = "8h 00m",
            tone = "warning",
            balanceMin = -90.0,
            needMin = 480.0,
        )
        // Synthetic circadian HR profile with acrophase at 16:30 -> nadir at 04:30 (2.5h before 07:00 wake)
        val alignedBins = (0 until 24).map { h ->
            val hour = h + 0.5
            val bpm = 60.0 + 10.0 * cos(2.0 * PI * (hour - 16.5) / 24.0)
            CircadianEngine.ActivityBin(hour, bpm)
        }

        val lockedModel = GooseSleepCircadianMath.evaluate(
            selectedDate = anchor,
            nights = lockedNights,
            zone = zone,
            regularity = reg,
            sleepDebt = debt,
            hrBins = alignedBins,
            hrDaysObserved = 10,
        )
        assertEquals(7, lockedModel.streakNights)
        assertEquals("7 nights in a row on time", lockedModel.streakBadgeText)
        assertEquals("Regularity 88 · High", lockedModel.sriPillText)
        assertEquals("03:00", lockedModel.targetMidpointText)
        assertTrue(lockedModel.nights.all { it.withinTargetBand && !it.shiftedWarning })
        assertTrue(lockedModel.phaseAligned)
        assertNotNull(lockedModel.phaseAlignmentText)
        // 07:00 wake minus (480m base + 30m debt repay = 510m) = 22:30 center -> 22:15–22:45 window
        assertEquals(510, lockedModel.tonightNeedMinutes)
        assertEquals("22:15–22:45", lockedModel.targetBedtimeWindowText)
        // The 30m is tonight's repayment; the debt is the ledger's own 1h 30m.
        assertTrue(lockedModel.targetBedtimeReasonText, lockedModel.targetBedtimeReasonText.contains("+30m toward 1h 30m debt"))

        // Weekend social jetlag (+3h delayed sleep on anchor night: 02:00 -> 10:00, midpoint 06:00)
        val jetlagNights = lockedNights.dropLast(1) + GooseSleepCircadianMath.NightWindowInput(
            wakeDate = anchor,
            startEpochSec = anchor.atTime(2, 0).toEpochSecond(zone),
            endEpochSec = anchor.atTime(10, 0).toEpochSecond(zone),
        )
        val jetlagModel = GooseSleepCircadianMath.evaluate(
            selectedDate = anchor,
            nights = jetlagNights,
            zone = zone,
            regularity = reg.copy(midsleepMin = 360),
        )
        assertEquals(0, jetlagModel.streakNights)
        assertNull(jetlagModel.streakBadgeText)
        assertTrue(jetlagModel.nights.last().shiftedWarning)
    }

    @Test
    fun ecgPassiveContextChipsJoinRecentWorkoutSkinTempJournalAndBaselinePin() {
        val zone = ZoneOffset.UTC
        val startTs = LocalDate.of(2026, 11, 20).atTime(18, 0).toEpochSecond(zone)
        val reading = makeReading(id = "strip-base", startTs = startTs, averageHr = 64, seconds = 30)
        val daysByKey = mapOf(
            "2026-11-20" to DailyMetric(
                deviceId = "whoop-mg-noop",
                day = "2026-11-20",
                skinTempDevC = 0.8,
            ),
        )
        val workouts = listOf(
            WorkoutRow(
                deviceId = "whoop-mg",
                startTs = startTs - 5_400L,
                endTs = startTs - 2_700L, // ended 45m before ECG strip, lasted 45m
                sport = "Running",
                source = "manual",
            ),
        )
        val journalByDay = mapOf(
            "2026-11-20" to listOf(
                JournalEntry("noop-journal", "2026-11-20", "Did you have caffeine late in the day?", true),
            ),
        )

        val chips = deriveEcgStripContextChips(
            reading = reading,
            daysByKey = daysByKey,
            workouts = workouts,
            journalByDay = journalByDay,
            pinnedBaselineId = "strip-base",
            zoneId = zone,
            temp = TemperatureUnit.CELSIUS,
        )
        assertTrue(chips.contains("Baseline"))
        assertTrue(chips.contains("Post-Running · 45m"))
        assertTrue(chips.contains("Temp +0.8 °C"))
        assertTrue(chips.contains("Caffeine"))
    }

    @Test
    fun h1_deviationRadarConvertsStoredEffortToWhoopStrainAndNeverSuppressesFeverOrMultiSignalAlert() {
        val baseDate = LocalDate.of(2026, 11, 1)
        // Stored DailyMetric.strain uses 0..100 Effort scale: 47.62 Effort == 10.0 WHOOP Strain (< 14.0 threshold)
        val baselineDays = (0 until 20).map { i ->
            DailyMetric(
                deviceId = "whoop-mg-noop",
                day = baseDate.plusDays(i.toLong()).toString(),
                restingHr = 50 + (i % 2),
                avgHrv = 72.0 + (i % 3),
                respRateBpm = 14.2 + (i % 2) * 0.2,
                skinTempDevC = 0.05 * ((i % 3) - 1),
                strain = 47.62, // 10.0 WHOOP Strain
            )
        }
        val targetDate = baseDate.plusDays(20)
        val fourShiftedRow = DailyMetric(
            deviceId = "whoop-mg-noop",
            day = targetDate.toString(),
            restingHr = 62,
            avgHrv = 38.0,
            respRateBpm = 17.3,
            skinTempDevC = 1.0,
            strain = 19.0, // ~4.0 WHOOP Strain
        )

        // 1. Moderate prior-day Effort (47.62 = 10.0 WHOOP Strain < 14.0) must NOT trigger workout suppression
        val moderatePriorRadar = GooseDeviationRadarMath.evaluate(
            selectedDate = targetDate,
            days = baselineDays + fourShiftedRow,
            recoveryTier = RecoveryTier.Low,
            temp = TemperatureUnit.CELSIUS,
        )
        assertTrue("10.0 WHOOP strain must not activate strain confounder", moderatePriorRadar.confoundersActive.isEmpty())
        assertEquals(GooseDeviationRadarMath.StatusTier.MULTI_SIGNAL_WATCH, moderatePriorRadar.statusTier)
        assertEquals(IllnessSignalEngine.Level.RAISED, moderatePriorRadar.illnessResult?.level)
        assertNotNull(
            resolveTodayAnomalyBanner(
                RecoveryUiState.Scored(26.0, RecoveryTier.Low, ChargeConfidenceLevel.SOLID, 20, false, 1.0, temp = TemperatureUnit.CELSIUS),
                moderatePriorRadar,
            ),
        )

        // 2. Heavy prior-day Effort (76.19 = 16.0 WHOOP Strain >= 14.0) explains a 2-signal post-workout shift
        //    and formats WHOOP-scale strain ("prior strain 16.0"), never raw 76.2 Effort
        val hardPriorBaseline = baselineDays.dropLast(1) + baselineDays.last().copy(strain = 76.19)
        val twoSignalWorkoutRow = DailyMetric(
            deviceId = "whoop-mg-noop",
            day = targetDate.toString(),
            restingHr = 59,
            avgHrv = 42.0,
            respRateBpm = 14.3,
            skinTempDevC = 0.05,
            strain = 19.0,
        )
        val workoutExplainedRadar = GooseDeviationRadarMath.evaluate(
            selectedDate = targetDate,
            days = hardPriorBaseline + twoSignalWorkoutRow,
            recoveryTier = RecoveryTier.Medium,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(GooseDeviationRadarMath.StatusTier.CONFOUNDER_EXPLAINED, workoutExplainedRadar.statusTier)
        assertTrue(
            "Expected WHOOP-scale 'prior strain 16.0' copy, got: ${workoutExplainedRadar.statusHeadline}",
            workoutExplainedRadar.statusHeadline.contains("prior strain 16.0"),
        )
        assertFalse(workoutExplainedRadar.statusHeadline.contains("76."))

        // 3. Even after 16.0 WHOOP Strain (76.19 Effort), feverFlagged or >= 3 corroborated shifts stay MULTI_SIGNAL_WATCH
        val feverAfterHardStrain = GooseDeviationRadarMath.evaluate(
            selectedDate = targetDate,
            days = hardPriorBaseline + fourShiftedRow,
            feverFlagged = true,
            recoveryTier = RecoveryTier.Low,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(GooseDeviationRadarMath.StatusTier.MULTI_SIGNAL_WATCH, feverAfterHardStrain.statusTier)
        assertEquals(IllnessSignalEngine.Level.RAISED, feverAfterHardStrain.illnessResult?.level)
        assertTrue(feverAfterHardStrain.trainingPrescription.contains("0.0-6.0"))
    }

    @Test
    fun m1_restModeWindowNeverLeaksOntoHistoricalDatesAndSupportsPre4amLogicalToday() {
        val zone = ZoneId.of("UTC")
        val today = LocalDate.of(2026, 11, 28)
        val nowMs = ZonedDateTime.of(today.atTime(12, 0), zone).toInstant().toEpochMilli()
        val liveTodayWindow = RestWindow(activatedAtEpochMs = nowMs - 3_600_000L, expiresAtEpochMs = null)

        // Active today, NEVER leaks onto historical dates before activation
        assertTrue(isRestModeActiveForDate(liveTodayWindow, selectedDate = today, today = today, nowEpochMs = nowMs, zone = zone))
        assertFalse(
            "Today's live RestWindow must never leak onto yesterday",
            isRestModeActiveForDate(liveTodayWindow, selectedDate = today.minusDays(1), today = today, nowEpochMs = nowMs, zone = zone),
        )
        assertFalse(
            "Today's live RestWindow must never leak onto prior months",
            isRestModeActiveForDate(liveTodayWindow, selectedDate = today.minusDays(30), today = today, nowEpochMs = nowMs, zone = zone),
        )

        // Pre-04:00 rollover: at 01:30 on Nov 29, logicalDay is still Nov 28 — enabling Rest Mode must stay active on logical today
        val preRolloverZdt = ZonedDateTime.of(LocalDate.of(2026, 11, 29).atTime(1, 30), zone)
        val logicalToday = logicalDay(preRolloverZdt)
        assertEquals(LocalDate.of(2026, 11, 28), logicalToday)
        val preRolloverMs = preRolloverZdt.toInstant().toEpochMilli()
        val preRolloverWindow = RestWindow(activatedAtEpochMs = preRolloverMs - 60_000L, expiresAtEpochMs = null)
        assertTrue(
            "Rest Mode enabled at 01:30 must be active on logicalDayNow() (Nov 28)",
            isRestModeActiveForDate(preRolloverWindow, selectedDate = logicalToday, today = logicalToday, nowEpochMs = preRolloverMs, zone = zone),
        )
        assertFalse(
            "Rest Mode enabled at 01:30 must not leak onto Nov 27",
            isRestModeActiveForDate(preRolloverWindow, selectedDate = logicalToday.minusDays(1), today = logicalToday, nowEpochMs = preRolloverMs, zone = zone),
        )

        // Multi-day historical window covers strictly [activatedDate..lastActiveDate]
        val nov25StartMs = ZonedDateTime.of(LocalDate.of(2026, 11, 25).atStartOfDay(), zone).toInstant().toEpochMilli()
        val nov27EndExclusiveMs = ZonedDateTime.of(LocalDate.of(2026, 11, 27).atStartOfDay(), zone).toInstant().toEpochMilli()
        val boundedWindow = RestWindow(activatedAtEpochMs = nov25StartMs, expiresAtEpochMs = nov27EndExclusiveMs)
        assertFalse(isRestModeActiveForDate(boundedWindow, LocalDate.of(2026, 11, 24), today, nowMs, zone))
        assertTrue(isRestModeActiveForDate(boundedWindow, LocalDate.of(2026, 11, 25), today, nowMs, zone))
        assertTrue(isRestModeActiveForDate(boundedWindow, LocalDate.of(2026, 11, 26), today, nowMs, zone))
        assertFalse(isRestModeActiveForDate(boundedWindow, LocalDate.of(2026, 11, 27), today, nowMs, zone))

        // Date-aware Unwell toggle copy
        assertEquals("Tag Unwell Today", sickToggleLabel(taggedSick = false, isToday = true))
        assertEquals("Tag Unwell", sickToggleLabel(taggedSick = false, isToday = false))
        assertEquals("Tagged Unwell", sickToggleLabel(taggedSick = true, isToday = false))
    }

    @Test
    fun m2_sameDayWhoopCsvAndHealthConnectSpo2NeverMisattributesCsvNumberToHc() {
        val dayIso = "2026-11-27"
        val day = LocalDate.parse(dayIso)
        // Same day has BOTH WHOOP CSV (95.0%) and Health Connect (98.2%)
        val csvRow = DailyMetric(deviceId = "my-whoop", day = dayIso, spo2Pct = 95.0)
        val calibratedNoopRow = DailyMetric(deviceId = "whoop-mg-noop", day = "2026-11-28", spo2Pct = 96.4)
        val hcMap = mapOf(dayIso to 98.2, "2026-11-28" to 99.0)

        // 1. HealthVitalsLogic merges 98.2% (HC) over non-noop CSV 95.0%, while preserving calibrated -noop 96.4%
        val merged = HealthVitalsLogic.mergeHealthConnectSpo2(listOf(csvRow, calibratedNoopRow), hcMap)
        assertEquals(98.2, merged.first { it.day == dayIso }.spo2Pct ?: -1.0, 0.01)
        assertEquals(96.4, merged.first { it.day == "2026-11-28" }.spo2Pct ?: -1.0, 0.01)
        assertEquals(98.2, HealthVitalsLogic.resolveEffectiveDailyRow(csvRow, hcMap)?.spo2Pct ?: -1.0, 0.01)
        assertEquals(96.4, HealthVitalsLogic.resolveEffectiveDailyRow(calibratedNoopRow, hcMap)?.spo2Pct ?: -1.0, 0.01)

        // 2. Metric Drilldown series points + provenance tags both resolve to 98.2% / HEALTH CONNECT on Nov 27,
        //    and 96.4% / CALIBRATED on Nov 28
        val basePoints = listOf(
            CoreRead.Point(dayIso, 95.0),
            CoreRead.Point("2026-11-28", 96.4),
        )
        val mergedPoints = GooseMetricSeriesLoader.mergeHealthConnectSpo2Points(
            basePoints = basePoints,
            hcSpo2ByDay = hcMap,
            recentDays = listOf(csvRow, calibratedNoopRow),
        )
        val pointsByDay = mergedPoints.associate { it.day to it.value }
        assertEquals(98.2, pointsByDay[dayIso] ?: -1.0, 0.01)
        assertEquals(96.4, pointsByDay["2026-11-28"] ?: -1.0, 0.01)

        val tags = GooseMetricSeriesLoader.resolveSpo2TagsByDay(listOf(csvRow, calibratedNoopRow), hcMap)
        assertEquals("HEALTH CONNECT", tags[day])
        assertEquals("CALIBRATED", tags[LocalDate.of(2026, 11, 28)])

        // 3. HealthMonitorReducer + Invalid HC fallback: invalid HC (NaN) falls back cleanly to CSV 95.0% ("WHOOP CSV import")
        val hmValidHc = HealthMonitorReducer.evaluate(
            selectedDate = day,
            days = listOf(csvRow),
            vitals = emptyList(),
            spo2ToggleEnabled = true,
            hcSpo2ByDay = mapOf(dayIso to 98.2),
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT, hmValidHc.spo2HonestyState.state)
        assertEquals(98.2, hmValidHc.spo2HonestyState.spo2Pct ?: -1.0, 0.01)

        val hmInvalidHc = HealthMonitorReducer.evaluate(
            selectedDate = day,
            days = listOf(csvRow),
            vitals = emptyList(),
            spo2ToggleEnabled = true,
            hcSpo2ByDay = mapOf(dayIso to Double.NaN),
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY, hmInvalidHc.spo2HonestyState.state)
        assertEquals(95.0, hmInvalidHc.spo2HonestyState.spo2Pct ?: -1.0, 0.01)

        // 4. buildHealthMonitorBulletMap resolves HC 98.5% over CSV 91.0% across trailing bullet history
        val baselineDualDays = (1..16).map { idx ->
            DailyMetric(
                deviceId = "my-whoop",
                day = day.minusDays(idx.toLong()).toString(),
                spo2Pct = 91.0,
            )
        }
        val hcHistoryMap = (1..16).associate { idx ->
            day.minusDays(idx.toLong()).toString() to 98.5
        } + (dayIso to 98.2)
        val spo2Vital = com.noop.ui.Vital(
            key = "spo2",
            label = "Blood O2",
            unit = "%",
            value = 98.2,
            format = { String.format(java.util.Locale.US, "%.0f", it) },
            readingDay = dayIso,
            missingCaption = "No SpO2",
            banding = com.noop.ui.spo2BandForDisplay(98.2),
            metricColor = androidx.compose.ui.graphics.Color.Cyan,
        )
        val bulletMap = buildHealthMonitorBulletMap(
            days = baselineDualDays + csvRow,
            selectedDate = day,
            vitals = listOf(spo2Vital),
            spo2State = Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT,
            hcSpo2ByDay = hcHistoryMap,
        )
        val spo2Bullet = bulletMap["spo2"]
        assertNotNull(spo2Bullet)
        assertNotNull(spo2Bullet?.valueFraction)
        assertTrue(
            "Bullet personal band center must reflect HC 98.5% rather than CSV 91.0%, got: ${spo2Bullet?.center}",
            (spo2Bullet?.center ?: 0.0) > 97.0,
        )
    }

    @Test
    fun m3_unwellJournalWordBoundaryIgnoresPillAndChillAndTogglesOffCleanly() {
        val dayIso = "2026-11-27"
        // Substring false-positives ("pill", "chilled", "skill", "vanilla") must NEVER match unwell
        assertFalse(isUnwellJournalQuestion("Did you take a sleeping pill?"))
        assertFalse(isUnwellJournalQuestion("Did you take a birth control pill?"))
        assertFalse(isUnwellJournalQuestion("Did you feel chilled after cold plunge?"))
        assertFalse(isUnwellJournalQuestion("Did you chill out before bed?"))

        // True word-boundary illness questions DO match
        assertTrue(isUnwellJournalQuestion("Did you feel sick or ill?"))
        assertTrue(isUnwellJournalQuestion("Did you experience a fever?"))
        assertTrue(isUnwellJournalQuestion("Report illness symptoms"))

        // ECG strip context chips must not add "Unwell" for sleeping pill / chilled entries
        val zone = ZoneOffset.UTC
        val startTs = LocalDate.parse(dayIso).atTime(18, 0).toEpochSecond(zone)
        val pillJournal = mapOf(
            dayIso to listOf(
                JournalEntry("my-whoop", dayIso, "Did you take a sleeping pill?", true),
                JournalEntry("my-whoop", dayIso, "Did you feel chilled?", true),
            ),
        )
        val chips = deriveEcgStripContextChips(
            reading = makeReading(id = "ecg-pill", startTs = startTs),
            daysByKey = emptyMap(),
            workouts = emptyList(),
            journalByDay = pillJournal,
            pinnedBaselineId = null,
            zoneId = zone,
            temp = TemperatureUnit.CELSIUS,
        )
        assertFalse("Sleeping pill / chilled must never emit Unwell ECG chip", chips.contains("Unwell"))

        // Toggle-off roundtrip when imported CSV has both "fever" = true and "sleeping pill" = true
        val imported = listOf(
            JournalEntry("my-whoop", dayIso, "Did you experience a fever?", true),
            JournalEntry("my-whoop", dayIso, "Did you take a sleeping pill?", true),
        )
        val initialFlags = computeRadarJournalFlags(mergeJournalEntries(imported, emptyList()))
        assertTrue(initialFlags.sick)
        assertEquals(listOf("Did you experience a fever?"), initialFlags.matchedSickQuestions)

        val clearTargets = unwellToggleWriteTargets(nextSick = false, matchedSickQuestions = initialFlags.matchedSickQuestions)
        val nativeAfterOff = clearTargets.map { q ->
            JournalEntry(JOURNAL_DEVICE_ID, dayIso, q, false)
        }
        val afterOffFlags = computeRadarJournalFlags(mergeJournalEntries(imported, nativeAfterOff))
        assertFalse("Toggling off Tagged Unwell must clear imported fever/sick flags without snapping back ON", afterOffFlags.sick)
        assertTrue(afterOffFlags.matchedSickQuestions.isEmpty())

        // PDF cache pruning (L-3) retains newest maxFiles and keepFile
        val tmpDir = Files.createTempDirectory("ecg-pdf-prune").toFile()
        try {
            val created = (1..11).map { idx ->
                java.io.File(tmpDir, "goose-ecg-20261127-1200%02d.pdf".format(idx)).apply {
                    writeText("pdf-$idx")
                    setLastModified(1_700_000_000_000L + idx * 1_000L)
                }
            }
            EcgClinicalPdfRenderer.pruneCachedReportPdfs(tmpDir, keepFile = created.last(), maxFiles = 8)
            val remaining = tmpDir.listFiles()?.filter { it.name.endsWith(".pdf") }.orEmpty()
            assertEquals(8, remaining.size)
            assertTrue(remaining.any { it.name == created.last().name })
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
