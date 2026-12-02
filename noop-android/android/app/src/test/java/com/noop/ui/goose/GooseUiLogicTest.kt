package com.noop.ui.goose

import com.noop.analytics.VitalBands
import com.noop.core.CoreRead
import com.noop.data.DailyMetric
import com.noop.data.DemoSeeder
import com.noop.data.SleepSession
import com.noop.data.WorkoutRow
import com.noop.stability.HealthCheckId
import com.noop.stability.HealthCheckItem
import com.noop.stability.HealthStatus
import com.noop.stability.SystemHealthReport
import com.noop.ui.Vital
import com.noop.ui.VitalDirection
import com.noop.vitals.Spo2HonestyGuard.Spo2NightState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

class GooseUiLogicTest {

    @Test
    fun sharedVitalRowRequiresNightEvidenceBeforeShowingBloodOxygen() {
        val spo2 = Vital(
            key = "spo2", label = "Blood O₂", unit = "%", value = 98.0,
            format = { it.toInt().toString() }, deltaText = "(+1)",
            rangeCaption = "within 95 -- 100 %", missingCaption = "No overnight SpO₂",
            banding = VitalBands.Result(VitalBands.Band.IN_RANGE, VitalBands.Basis.POPULATION, 0),
            metricColor = GooseColors.RecoveryHigh,
        )
        val estimate = spo2.copy(isEstimate = true)
        val unscored = spo2.copy(direction = VitalDirection.NO_DATA)
        val masked = listOf(
            resolveVitalRowDisplay(spo2, null),
            resolveVitalRowDisplay(spo2, "98% · IN RANGE", Spo2NightState.ZERO_VALID),
            resolveVitalRowDisplay(spo2, null, Spo2NightState.ABSENT),
            resolveVitalRowDisplay(spo2, null, Spo2NightState.TOGGLE_OFF),
            resolveVitalRowDisplay(estimate, "98%", Spo2NightState.VALID_CALIBRATED),
            resolveVitalRowDisplay(unscored, null, Spo2NightState.VALID_CALIBRATED),
            resolveVitalRowDisplay(spo2.copy(value = null), null, Spo2NightState.IMPORTED_CSV_ONLY),
        )
        for (display in masked) {
            assertEquals("—", display.valueText)
            assertNull(display.formattedDelta)
            assertFalse(display.captionLine.contains('%'))
            assertTrue(display.statusLabel in setOf("NO DATA", "OFF"))
        }
        assertEquals("OFF", resolveVitalRowDisplay(spo2, null, Spo2NightState.TOGGLE_OFF).statusLabel)
        assertEquals("Uncalibrated SpO₂ estimate", resolveVitalRowDisplay(estimate, null).captionLine)

        for (state in listOf(Spo2NightState.VALID_CALIBRATED, Spo2NightState.IMPORTED_CSV_ONLY)) {
            val display = resolveVitalRowDisplay(spo2, null, state)
            assertEquals("98%", display.valueText)
            assertEquals("+1%", display.formattedDelta)
            assertEquals("within 95–100%", display.captionLine)
            assertEquals("IN RANGE", display.statusLabel)
        }

        val hrv = spo2.copy(
            key = "hrv", label = "HRV", value = 70.0, unit = "ms",
            direction = VitalDirection.FAVORABLE, rangeCaption = "within 45 -- 80 ms",
        )
        val display = resolveVitalRowDisplay(hrv, "Personal baseline")
        assertEquals("70 ms", display.valueText)
        assertEquals("+1 ms", display.formattedDelta)
        assertEquals("Personal baseline", display.captionLine)
        assertEquals("FAVORABLE", display.statusLabel)

        val rhr = hrv.copy(
            key = "rhr", label = "Resting HR", value = 65.0, unit = "bpm",
            direction = VitalDirection.ADVERSE, rangeCaption = "within 40 -- 60 bpm",
        )
        val resting = resolveVitalRowDisplay(rhr, "Personal baseline")
        assertEquals("65 bpm", resting.valueText)
        assertEquals("+1 bpm", resting.formattedDelta)
        assertEquals("OUTSIDE", resting.statusLabel)
    }

    @Test
    fun recoveryTierMatchesWhoopThresholds() {
        assertEquals(RecoveryTier.Calibrating, GooseLogic.recoveryTier(null))
        assertEquals(RecoveryTier.Low, GooseLogic.recoveryTier(0.0))
        assertEquals(RecoveryTier.Low, GooseLogic.recoveryTier(33.9))
        assertEquals(RecoveryTier.Medium, GooseLogic.recoveryTier(34.0))
        assertEquals(RecoveryTier.Medium, GooseLogic.recoveryTier(66.9))
        assertEquals(RecoveryTier.High, GooseLogic.recoveryTier(67.0))
        assertEquals(RecoveryTier.High, GooseLogic.recoveryTier(99.0))
    }

    @Test
    fun strainTargetBandReflectsRecoveryTier() {
        assertEquals(14.0, GooseLogic.strainTargetBand(82.0).min, 0.001)
        assertEquals(10.0, GooseLogic.strainTargetBand(50.0).min, 0.001)
        assertEquals(0.0, GooseLogic.strainTargetBand(22.0).min, 0.001)
        assertEquals(8.0, GooseLogic.strainTargetBand(null).min, 0.001)
    }

    @Test
    fun formattingMatchesEmulatorAndUnitContracts() {
        assertEquals("74 ms", GooseLogic.formatHrvMs(74.2))
        assertEquals("— ms", GooseLogic.formatHrvMs(null))
        assertEquals("49 bpm", GooseLogic.formatBpm(49))
        assertEquals("14.3", GooseLogic.formatStrain(14.28))
        assertEquals("13.7", GooseLogic.formatStrainFromEffort(65.0))
        assertEquals(21.0, GooseLogic.effortToWhoopStrain(100.0)!!, 0.001)
        assertEquals("7h 45m", GooseLogic.formatDurationMinutes(465.0))
        assertEquals("45m", GooseLogic.formatDurationMinutes(45.0))
        assertEquals("—", GooseLogic.formatDurationMinutes(null))
        assertEquals("3.92 V", GooseLogic.formatVoltageMv(3920))
    }

    @Test
    fun w55WorkoutEffortFormattersOmitWhenNullAndNeverFabricateZero() {
        // PEAK HR · HELD
        assertNull(GooseLogic.formatPeakHeld(null))
        assertEquals("172 bpm", GooseLogic.formatPeakHeld(172))

        // HRR 60 S: null -> null (never "0 bpm"); measured 0 -> "0 bpm"; negative -> "−5 bpm"
        assertNull(GooseLogic.formatHrr60(null))
        assertNull(GooseLogic.formatHrr60(Double.NaN))
        assertEquals("+28 bpm", GooseLogic.formatHrr60(28.0))
        assertEquals("0 bpm", GooseLogic.formatHrr60(0.0))
        assertEquals("−5 bpm", GooseLogic.formatHrr60(-5.0))
        assertEquals("−0.5 bpm", GooseLogic.formatHrr60(-0.5))
        assertEquals("+0.5 bpm", GooseLogic.formatHrr60(0.5))

        // ACTIVE trim window: emitted only when trimmed == true
        val utc = java.time.ZoneOffset.UTC
        val untrimmed = com.noop.analytics.WorkoutTrim.Result(start = 25_320L, end = 28_080L, trimmed = false)
        val trimmed = com.noop.analytics.WorkoutTrim.Result(start = 25_320L, end = 28_080L, trimmed = true)
        assertNull(GooseLogic.formatTrimWindow(null, utc))
        assertNull(GooseLogic.formatTrimWindow(untrimmed, utc))
        assertEquals("07:02 – 07:48", GooseLogic.formatTrimWindow(trimmed, utc))

        // HR COVERAGE: emitted only when lowCoverage == true
        assertNull(GooseLogic.formatCoveragePercent(0.85, lowCoverage = false))
        assertNull(GooseLogic.formatCoveragePercent(null, lowCoverage = true))
        assertEquals("43%", GooseLogic.formatCoveragePercent(0.43, lowCoverage = true))

        val stop = com.noop.data.WorkoutRow("synthetic", 1_000L, 1_600L, "Running", "manual")
        assertTrue(GooseLogic.matchesTrackedStop(stop.copy(avgHr = 160), stop))
        assertFalse(GooseLogic.matchesTrackedStop(stop, null))
        assertFalse(GooseLogic.matchesTrackedStop(stop.copy(endTs = 1_601L), stop))
        assertFalse(GooseLogic.matchesTrackedStop(stop.copy(deviceId = "other"), stop))
        assertFalse(GooseLogic.matchesTrackedStop(stop.copy(source = "whoop-csv"), stop))
    }

    @Test
    fun signedDeltaHandlesZeroBandAndSign() {
        assertNull(GooseLogic.formatSignedDelta(null, 50.0))
        assertEquals("±0 ms", GooseLogic.formatSignedDelta(70.2, 70.0, 0, "ms"))
        assertEquals("+8 ms", GooseLogic.formatSignedDelta(78.0, 70.0, 0, "ms"))
        assertEquals("-4 bpm", GooseLogic.formatSignedDelta(46.0, 50.0, 0, "bpm"))
        assertEquals("-9%", GooseLogic.formatSignedDelta(36.0, 45.0, 0, "%"))
        assertEquals("±0%", GooseLogic.formatSignedDelta(50.2, 50.0, 0, "%"))
        assertEquals("+0.8 rpm", GooseLogic.formatSignedDelta(15.8, 15.0, 1, "rpm"))
    }

    @Test
    fun pass4HelpersFormatSessionsStorageDayTitlesHealthDotsAndVitals() {
        // Pluralization
        assertEquals("0 SESSIONS", GooseLogic.formatSessionCount(0))
        assertEquals("1 SESSION", GooseLogic.formatSessionCount(1))
        assertEquals("3 SESSIONS", GooseLogic.formatSessionCount(3))

        // MB / GB storage formatting
        assertEquals("1.7 MB", GooseLogic.formatStorageMb(1.72))
        assertEquals("240 MB", GooseLogic.formatStorageMb(240.4))
        assertEquals("1.0 GB", GooseLogic.formatStorageMb(1024.0))
        assertEquals("7.6 GB", GooseLogic.formatStorageMb(7804.0))

        // Historical day section title
        val today = LocalDate.of(2026, 11, 24)
        assertEquals("TODAY", GooseLogic.formatDaySectionTitle(today, today))
        assertEquals("YESTERDAY", GooseLogic.formatDaySectionTitle(today.minusDays(1), today))
        assertEquals("NOV 22", GooseLogic.formatDaySectionTitle(today.minusDays(2), today))

        // System Health dot severity: unpaired strap & BT off are Neutral, never Ok
        val unpairedSync = HealthCheckItem(
            id = HealthCheckId.SYNC_FRESHNESS,
            title = "Sync Freshness",
            status = HealthStatus.OK,
            summary = "No strap paired yet",
            detail = "Pair when ready",
        )
        assertEquals(GooseHealthDotTone.Neutral, GooseLogic.systemHealthDotTone(unpairedSync))
        val synced = unpairedSync.copy(summary = "Synced 2h ago")
        assertEquals(GooseHealthDotTone.Ok, GooseLogic.systemHealthDotTone(synced))
        val warnBackup = HealthCheckItem(
            id = HealthCheckId.BACKUP_FRESHNESS,
            title = "Local Backup",
            status = HealthStatus.WARN,
            summary = "Not configured",
            detail = "",
        )
        assertEquals(GooseHealthDotTone.Warn, GooseLogic.systemHealthDotTone(warnBackup))
        val dbItem = HealthCheckItem(
            id = HealthCheckId.DB_INTEGRITY_STORAGE,
            title = "Database & Storage",
            status = HealthStatus.OK,
            summary = "1.7 MB DB · 7804 MB free",
            detail = "",
        )
        assertEquals("1.7 MB DB · 7.6 GB free", GooseLogic.formatDbStorageSummary(dbItem, 1.7, 7804.0))
        val report = SystemHealthReport(
            overall = HealthStatus.WARN,
            checks = listOf(unpairedSync, dbItem, warnBackup),
            combinedDbMb = 1.7,
            freeDiskMb = 7804.0,
            lastMaintenanceAtMs = null,
        )
        assertEquals("3 CHECKS · 1 WARN", GooseLogic.formatSystemHealthSummary(report))

        // Health Monitor vital normalization & explicit delta units
        assertEquals("Skin Temp", GooseLogic.formatVitalTitle("Skin Temp Δ"))
        assertEquals("HRV", GooseLogic.formatVitalTitle("HRV"))
        assertEquals("97%", GooseLogic.formatVitalValue("97 %"))
        assertEquals("68 ms", GooseLogic.formatVitalValue("68 ms"))
        assertEquals("-0.6 °C", GooseLogic.formatVitalValue("-0.6 Δ°C"))
        assertEquals("—", GooseLogic.formatVitalValue(null))
        assertEquals("within 45–122 ms", GooseLogic.normalizeVitalRangeCaption("within 45 -- 122 ms"))
        assertEquals("within 95–98%", GooseLogic.normalizeVitalRangeCaption("within 95 -- 98 %"))
        assertEquals(
            "within -0.6 to +0.8 °C",
            GooseLogic.normalizeVitalRangeCaption("vs baseline · within -0.6 -- +0.8 Δ°C"),
        )
        assertEquals("-31 ms", GooseLogic.formatVitalDelta("(-31)", "ms"))
        assertEquals("±0 bpm", GooseLogic.formatVitalDelta("(+0)", "bpm"))
        assertEquals("+0.5 rpm", GooseLogic.formatVitalDelta("(+0.5)", "rpm"))
        assertEquals("+1%", GooseLogic.formatVitalDelta("(+1)", "%"))
        assertEquals("-0.8 °C", GooseLogic.formatVitalDelta("(-0.8)", "°C"))
        assertEquals("-0.8 °C", GooseLogic.formatVitalDelta("(-0.8)", "Δ°C"))
        assertNull(GooseLogic.formatVitalDelta(null, "ms"))
    }

    @Test
    fun datePillAndRelativeSyncAreClear() {
        val today = LocalDate.of(2026, 11, 23)
        assertEquals("TODAY", GooseLogic.formatDatePill(today, today))
        assertEquals("YESTERDAY", GooseLogic.formatDatePill(today.minusDays(1), today))
        assertEquals("No sync this session", GooseLogic.formatRelativeSync(null, 1_000_000L))
        assertEquals("Synced just now", GooseLogic.formatRelativeSync(999_970L, 1_000_000L))
        assertEquals("Synced 12m ago", GooseLogic.formatRelativeSync(1_000_000L - 720L, 1_000_000L))
        assertEquals("Synced 3h ago", GooseLogic.formatRelativeSync(1_000_000L - 10_800L, 1_000_000L))
    }

    @Test
    fun hrZonesDistributeSamplesIntoFiveBuckets() {
        val pts = listOf(
            CoreRead.HeartPoint(0L, 90.0),    // <50% of 200 -> excluded
            CoreRead.HeartPoint(300L, 110.0), // 55% -> Z1 (5m)
            CoreRead.HeartPoint(600L, 130.0), // 65% -> Z2 (5m)
            CoreRead.HeartPoint(900L, 150.0), // 75% -> Z3 (5m)
            CoreRead.HeartPoint(1200L, 170.0),// 85% -> Z4 (5m)
            CoreRead.HeartPoint(1500L, 190.0),// 95% -> Z5 (5m)
        )
        val zones = GooseLogic.computeHrZones(pts, maxHr = 200)
        assertEquals(5, zones.size)
        zones.forEach { assertEquals(5.0, it.minutes, 0.01) }
        zones.forEach { assertEquals(0.2f, it.fraction, 0.01f) }
    }

    @Test
    fun dayInsightStaysHonestWhenMissing() {
        val msg = GooseLogic.dayInsight(null, emptyMap())
        assertTrue(msg.contains("overnight", ignoreCase = true))
    }

    @Test
    fun canDisconnectStrap_staysTrueWhileScanningOrServiceActive() {
        assertFalse(GooseLogic.canDisconnectStrap(false, false, false, false))
        assertTrue(GooseLogic.canDisconnectStrap(true, false, false, false))
        assertTrue(GooseLogic.canDisconnectStrap(false, true, false, false))
        assertTrue(GooseLogic.canDisconnectStrap(false, false, true, false))
        assertTrue(GooseLogic.canDisconnectStrap(false, false, false, true))
    }

    @Test
    fun progressivePrecisionHelpersFormatDatesTicksAndProvenance() {
        val today = LocalDate.of(2026, 11, 24)
        assertEquals("Tuesday, Nov 24", GooseLogic.formatEditorialDate(today, today))
        assertEquals("Yesterday · Nov 23", GooseLogic.formatEditorialDate(today.minusDays(1), today))
        assertEquals("Sun, Nov 22", GooseLogic.formatEditorialDate(today.minusDays(2), today))

        assertEquals("T", GooseLogic.shortWeekdayTick("2026-11-24"))
        assertEquals("M", GooseLogic.shortWeekdayTick("2026-11-23"))

        assertEquals(0, GooseLogic.microTickActiveCount(null, 20))
        assertEquals(0, GooseLogic.microTickActiveCount(0f, 20))
        assertEquals(1, GooseLogic.microTickActiveCount(0.01f, 20))
        assertEquals(10, GooseLogic.microTickActiveCount(0.5f, 20))
        assertEquals(20, GooseLogic.microTickActiveCount(1.0f, 20))

        assertEquals("WHOOP CSV baseline · Local", GooseLogic.formatQuietProvenance(GooseDayProvenance.WhoopCsvImport))
        assertEquals("MG Live · Local", GooseLogic.formatQuietProvenance(GooseDayProvenance.MgLive))
        assertEquals("Local store", GooseLogic.formatQuietProvenance(null))

        assertTrue(GooseLogic.calmReadinessNote(null).contains("calibrate", ignoreCase = true))
    }

    @Test
    fun dailyRhythmCoversMorningDaytimeAndEveningContextualPrompts() {
        assertEquals(GooseRhythmPhase.Morning, GooseDailyRhythm.phaseForHour(5))
        assertEquals(GooseRhythmPhase.Morning, GooseDailyRhythm.phaseForHour(10))
        assertEquals(GooseRhythmPhase.Daytime, GooseDailyRhythm.phaseForHour(11))
        assertEquals(GooseRhythmPhase.Daytime, GooseDailyRhythm.phaseForHour(19))
        assertEquals(GooseRhythmPhase.Evening, GooseDailyRhythm.phaseForHour(20))
        assertEquals(GooseRhythmPhase.Evening, GooseDailyRhythm.phaseForHour(2))

        val sampleDay = CoreRead.Day(
            day = "2026-11-24",
            charge = 54.0,
            effort = 50.0,
            rest = 90.0,
            sleepMinutes = 420.0,
            deepMinutes = 90.0,
            remMinutes = 100.0,
            lightMinutes = 230.0,
            efficiency = 0.94,
            restingHr = 50,
            hrv = 68.0,
            respRate = 14.5,
            spo2 = null,
            skinTempDev = null,
            steps = null,
            heroSource = listOf("WHOOP"),
        )

        // Historical day -> completely hidden
        assertNull(GooseDailyRhythm.resolve(hourOfDay = 14, day = sampleDay, journalCount = 0, isToday = false))

        // Morning unlogged journal -> crisp journal prompt
        val morningUnlogged = GooseDailyRhythm.resolve(hourOfDay = 7, day = sampleDay, journalCount = 0)
        assertNotNull(morningUnlogged)
        assertEquals(GooseRhythmPhase.Morning, morningUnlogged!!.phase)
        assertEquals(GooseRhythmAction.OpenJournal, morningUnlogged.action)
        assertTrue(morningUnlogged.detail.contains("journal", ignoreCase = true))

        // Morning logged journal -> readiness guidance without nag action
        val morningLogged = GooseDailyRhythm.resolve(hourOfDay = 8, day = sampleDay, journalCount = 4)
        assertNotNull(morningLogged)
        assertEquals(GooseRhythmPhase.Morning, morningLogged!!.phase)
        assertNull(morningLogged.action)
        assertTrue(morningLogged.title.contains("10.0–14.0"))
        assertEquals("Morning · Overnight complete", morningLogged.detail)

        // Daytime inside optimal target band (effort 50 -> strain 10.5 in 10.0..14.0) -> collapsed quietly
        assertNull(GooseDailyRhythm.resolve(hourOfDay = 14, day = sampleDay, journalCount = 4))

        // Daytime below optimal target band -> shown cleanly with zero duplicate Log Activity CTA
        val lowStrainDay = sampleDay.copy(effort = 30.0) // strain 6.3 < 10.0
        val daytimeBelow = GooseDailyRhythm.resolve(hourOfDay = 14, day = lowStrainDay, journalCount = 4)
        assertNotNull(daytimeBelow)
        assertEquals(GooseRhythmPhase.Daytime, daytimeBelow!!.phase)
        assertNull(daytimeBelow.action)
        assertEquals("Below 10.0–14.0 target", daytimeBelow.title)

        // Evening wind-down shows sleep need only (zero redundant/contradictory Caffeine suffix on Today)
        val eveningResidual = GooseDailyRhythm.resolve(
            hourOfDay = 21,
            day = sampleDay,
            journalCount = 4,
            caffeineResidualMg = 42.0,
        )
        assertNotNull(eveningResidual)
        assertEquals(GooseRhythmPhase.Evening, eveningResidual!!.phase)
        assertEquals(GooseRhythmAction.OpenSleep, eveningResidual.action)
        assertTrue(eveningResidual.title.contains("needed"))
        assertFalse(eveningResidual.title.contains("Caffeine", ignoreCase = true))
        assertEquals("Evening · Wind down", eveningResidual.detail)

        val eveningClear = GooseDailyRhythm.resolve(
            hourOfDay = 22,
            day = sampleDay,
            journalCount = 4,
            caffeineResidualMg = 12.0,
        )
        assertNotNull(eveningClear)
        assertEquals(GooseRhythmPhase.Evening, eveningClear!!.phase)
        assertEquals(GooseRhythmAction.OpenSleep, eveningClear.action)
        assertTrue(eveningClear.title.contains("needed"))
        assertFalse(eveningClear.title.contains("Caffeine", ignoreCase = true))
        assertEquals("Evening · Wind down", eveningClear.detail)
    }

    @Test
    fun behavioralBannerResolverEnforcesStrictSixLevelPriority() {
        val now = 2_000_000L
        val staleSync = now - 18L * 3600L
        val freshSync = now - 2L * 3600L

        // 1. SafeModeActive beats everything else
        assertEquals(
            GooseBehavioralBanner.SafeModeActive,
            GooseBehavioralBannerResolver.resolve(
                GooseBannerInputs(
                    safeModeActive = true,
                    storedDayCount = 0,
                    hasPairedStrap = false,
                    isDemo = false,
                    bluetoothOff = true,
                    lastSyncSec = staleSync,
                    nowSec = now,
                    batteryRestricted = true,
                ),
            ),
        )

        // 2. DayZeroEmpty when zero days, no paired strap, and not demo
        assertEquals(
            GooseBehavioralBanner.DayZeroEmpty,
            GooseBehavioralBannerResolver.resolve(
                GooseBannerInputs(
                    safeModeActive = false,
                    storedDayCount = 0,
                    hasPairedStrap = false,
                    isDemo = false,
                    bluetoothOff = true,
                    lastSyncSec = null,
                    nowSec = now,
                    batteryRestricted = true,
                ),
            ),
        )

        // 3. BluetoothOff beats StaleSync and BatteryRestricted when strap paired
        assertEquals(
            GooseBehavioralBanner.BluetoothOff,
            GooseBehavioralBannerResolver.resolve(
                GooseBannerInputs(
                    safeModeActive = false,
                    storedDayCount = 30,
                    hasPairedStrap = true,
                    isDemo = false,
                    bluetoothOff = true,
                    lastSyncSec = staleSync,
                    nowSec = now,
                    batteryRestricted = true,
                ),
            ),
        )

        // 4. StaleSync (>12h) beats BatteryRestricted
        val staleResult = GooseBehavioralBannerResolver.resolve(
            GooseBannerInputs(
                safeModeActive = false,
                storedDayCount = 30,
                hasPairedStrap = true,
                isDemo = false,
                bluetoothOff = false,
                lastSyncSec = staleSync,
                nowSec = now,
                batteryRestricted = true,
            ),
        )
        assertEquals(GooseBehavioralBanner.StaleSync(18L), staleResult)

        // 5. BatteryRestricted when sync is fresh and BT is on
        assertEquals(
            GooseBehavioralBanner.BatteryRestricted,
            GooseBehavioralBannerResolver.resolve(
                GooseBannerInputs(
                    safeModeActive = false,
                    storedDayCount = 30,
                    hasPairedStrap = true,
                    isDemo = false,
                    bluetoothOff = false,
                    lastSyncSec = freshSync,
                    nowSec = now,
                    batteryRestricted = true,
                ),
            ),
        )

        // 6. Healthy renders nothing
        assertEquals(
            GooseBehavioralBanner.Healthy,
            GooseBehavioralBannerResolver.resolve(
                GooseBannerInputs(
                    safeModeActive = false,
                    storedDayCount = 30,
                    hasPairedStrap = true,
                    isDemo = false,
                    bluetoothOff = false,
                    lastSyncSec = freshSync,
                    nowSec = now,
                    batteryRestricted = false,
                ),
            ),
        )
    }

    @Test
    fun gooseUiEnforcesTwoLayerSemanticTokensNoRawHex() {
        val candidateDirs = listOf(
            File("src/main/java/com/noop/ui/goose"),
            File("app/src/main/java/com/noop/ui/goose"),
            File("android/app/src/main/java/com/noop/ui/goose"),
            File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
        )
        val gooseDir = candidateDirs.firstOrNull { it.isDirectory }
        assertNotNull(
            "Unable to locate src/main/java/com/noop/ui/goose from user.dir=${System.getProperty("user.dir")}",
            gooseDir,
        )

        val ktFiles = gooseDir!!.listFiles { f -> f.isFile && f.extension == "kt" }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected Goose UI Kotlin source files in ${gooseDir.path}", ktFiles.size >= 10)

        val rawHexPattern = Regex("""Color\s*\(\s*0[xX]""")
        val screenViolations = mutableListOf<String>()

        for (file in ktFiles) {
            if (file.name == "GooseTheme.kt") continue
            val lines = file.readLines()
            lines.forEachIndexed { idx, line ->
                if (rawHexPattern.containsMatchIn(line)) {
                    screenViolations += "${file.name}:${idx + 1} raw hex literal: ${line.trim()}"
                }
                if (line.contains("GoosePrimitives")) {
                    screenViolations += "${file.name}:${idx + 1} forbidden GoosePrimitives reference: ${line.trim()}"
                }
            }
        }
        assertTrue(
            "Found raw Color(0x...) or GoosePrimitives references outside GooseTheme.kt:\n${screenViolations.joinToString("\n")}",
            screenViolations.isEmpty(),
        )

        val themeFile = File(gooseDir, "GooseTheme.kt")
        assertTrue("Expected GooseTheme.kt in ${gooseDir.path}", themeFile.isFile)
        val themeSource = themeFile.readText()

        val primitivesDecl = "private object GoosePrimitives"
        val primitivesStart = themeSource.indexOf(primitivesDecl)
        assertTrue("GooseTheme.kt must declare `private object GoosePrimitives`", primitivesStart >= 0)
        assertTrue("GooseTheme.kt must declare `LocalGooseTokens`", themeSource.contains("val LocalGooseTokens"))
        assertTrue("GooseTheme.kt must expose `object GooseTheme`", themeSource.contains("object GooseTheme"))

        val openBraceIdx = themeSource.indexOf('{', startIndex = primitivesStart)
        assertTrue("GoosePrimitives must have an opening brace", openBraceIdx > primitivesStart)
        var depth = 0
        var closeBraceIdx = -1
        for (i in openBraceIdx until themeSource.length) {
            when (themeSource[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        closeBraceIdx = i
                        break
                    }
                }
            }
        }
        assertTrue("GoosePrimitives block must close cleanly", closeBraceIdx > openBraceIdx)

        val primitivesBlock = themeSource.substring(openBraceIdx, closeBraceIdx + 1)
        assertTrue(
            "GoosePrimitives block must hold the raw Color(0x...) primitive definitions",
            rawHexPattern.containsMatchIn(primitivesBlock),
        )

        val outsidePrimitives = themeSource.substring(0, primitivesStart) +
            themeSource.substring(closeBraceIdx + 1)
        val themeViolations = outsidePrimitives.lines().mapIndexedNotNull { idx, line ->
            if (rawHexPattern.containsMatchIn(line)) {
                "GooseTheme.kt outside GoosePrimitives (chunk line ${idx + 1}): ${line.trim()}"
            } else {
                null
            }
        }
        assertTrue(
            "Found raw Color(0x...) literals outside private object GoosePrimitives:\n${themeViolations.joinToString("\n")}",
            themeViolations.isEmpty(),
        )
    }

    @Test
    fun cardiacTraceAlignmentIsTimezoneConsistentAcrossUtcSingaporeAndNewYork() {
        val date = LocalDate.of(2026, 11, 24)
        val zones = listOf(
            ZoneId.of("UTC"),
            ZoneId.of("Asia/Singapore"),
            ZoneId.of("America/New_York"),
        )
        for (zone in zones) {
            val sleepStart = date.minusDays(1).atTime(23, 24).atZone(zone).toEpochSecond()
            val sleepEnd = date.atTime(7, 35).atZone(zone).toEpochSecond()
            val rideStart = date.atTime(18, 23).atZone(zone).toEpochSecond()
            val rideEnd = date.atTime(19, 13).atZone(zone).toEpochSecond()

            val dayRow = DailyMetric(
                deviceId = "my-whoop",
                day = date.toString(),
                totalSleepMin = 422.0,
                efficiency = 86.0,
                deepMin = 92.0,
                remMin = 104.0,
                lightMin = 226.0,
                disturbances = 6,
                restingHr = 53,
                avgHrv = 68.0,
                recovery = 36.0,
                strain = 56.0,
                exerciseCount = 1,
                spo2Pct = 97.0,
                skinTempDevC = -0.1,
                respRateBpm = 14.6,
            )
            val sleepSession = SleepSession(
                deviceId = "my-whoop",
                startTs = sleepStart,
                endTs = sleepEnd,
                efficiency = 86.0,
                restingHr = 53,
                avgHrv = 68.0,
                stagesJSON = "[]",
            )
            val cycling = WorkoutRow(
                deviceId = "my-whoop",
                startTs = rideStart,
                endTs = rideEnd,
                sport = "Cycling",
                source = "my-whoop",
                durationS = (rideEnd - rideStart).toDouble(),
                energyKcal = 450.0,
                avgHr = 139,
                maxHr = 161,
                strain = 52.0,
                distanceM = 18_200.0,
                zonesJSON = null,
                notes = null,
            )

            val hrSamples = DemoSeeder.buildDemoHeartRateSamples(
                deviceId = "my-whoop",
                days = listOf(dayRow),
                sleeps = listOf(sleepSession),
                workouts = listOf(cycling),
                zone = zone,
            )
            val hrPoints = hrSamples.map { CoreRead.HeartPoint(it.ts, it.bpm.toDouble()) }
            val night = CoreRead.Night(
                startTs = sleepStart,
                endTs = sleepEnd,
                efficiency = 0.86,
                restingHr = 53,
                hrv = 68.0,
                edited = false,
                stages = emptyList(),
            )

            val mapped = GooseLogic.mapDayCardiacTrace(
                date = date,
                zone = zone,
                hrPoints = hrPoints,
                night = night,
                workouts = listOf(cycling),
            )
            val sleepWin = mapped.sleepWindow
            assertNotNull("Expected SLEEP window in $zone", sleepWin)
            assertEquals("Expected 1 ACTIVITY window in $zone", 1, mapped.activityWindows.size)
            val actWin = mapped.activityWindows.first()

            val sleepPts = mapped.normalizedPoints.filter { it.first in sleepWin!!.first..sleepWin.second }
            val actPts = mapped.normalizedPoints.filter { it.first in actWin.first..actWin.second }
            val dayPts = mapped.normalizedPoints.filter {
                it.first > sleepWin!!.second + 0.02f && it.first < actWin.first - 0.02f
            }

            assertTrue("Expected HR samples in SLEEP window ($zone)", sleepPts.isNotEmpty())
            assertTrue("Expected HR samples in daytime window ($zone)", dayPts.isNotEmpty())
            assertTrue("Expected HR samples in ACTIVITY window ($zone)", actPts.isNotEmpty())

            val sleepMean = sleepPts.map { it.second }.average()
            val dayMean = dayPts.map { it.second }.average()
            val actMean = actPts.map { it.second }.average()

            assertTrue("Sleep mean HR ($sleepMean) should stay calm (< 62 bpm) in $zone", sleepMean in 45.0..62.0)
            assertTrue("Daytime mean HR ($dayMean) should exceed sleep mean ($sleepMean) in $zone", dayMean > sleepMean + 8.0)
            assertTrue("Activity mean HR ($actMean) should far exceed sleep ($sleepMean) & daytime ($dayMean) in $zone",
                actMean > dayMean + 35.0 && actMean in 120.0..155.0)
            assertTrue("Trace must span through the end of ACTIVITY window in $zone",
                mapped.normalizedPoints.last().first >= actWin.second)
        }
    }

    @Test
    fun sleepBreakdownReconcilesBedtimeToWakeSpanWithDisplayedTotals() {
        val zone = ZoneId.of("Asia/Singapore")
        val date = LocalDate.of(2026, 11, 24)
        // Reproduces the exact 11:24 PM - 7:35 AM (8h 11m = 491 min) bedtime-to-wake window
        val startTs = date.minusDays(1).atTime(23, 24).atZone(zone).toEpochSecond()
        val endTs = date.atTime(7, 35).atZone(zone).toEpochSecond()
        val expectedWindowMin = (endTs - startTs) / 60.0 // 491.0 min (8h 11m)

        // Even if a stored night's stage totals summed to 434 min (7h 14m = 422m asleep + 12m wake),
        // reconciliation guarantees displayed inBedMin matches bedtime-to-wake span and asleep + awake == inBed.
        val mismatchedNight = CoreRead.Night(
            startTs = startTs,
            endTs = endTs,
            efficiency = 0.86,
            restingHr = 53,
            hrv = 68.0,
            edited = false,
            stages = emptyList(),
            minutes = mapOf("deep" to 92.0, "rem" to 104.0, "light" to 226.0, "wake" to 12.0),
        )
        val summary = GooseSleepSummary.of(mismatchedNight)
        val reconciled = GooseLogic.reconcileSleepBreakdown(mismatchedNight, day = null, summary = summary)

        assertEquals(expectedWindowMin, reconciled.inBedMin!!, 0.01)
        assertEquals(422.0, reconciled.asleepMin!!, 0.01)
        assertEquals(expectedWindowMin - 422.0, reconciled.awakeMin, 0.01)
        assertEquals(reconciled.inBedMin!!, reconciled.asleepMin!! + reconciled.awakeMin, 0.01)
        assertEquals("8h 11m", GooseLogic.formatDurationMinutes(reconciled.inBedMin))
        assertEquals("7h 02m", GooseLogic.formatDurationMinutes(reconciled.asleepMin))

        // Consistent night (11:24 PM - 6:38 AM = 7h 14m = 434m = 422m asleep + 12m awake)
        val consistentEnd = startTs + 434L * 60L
        val consistentNight = mismatchedNight.copy(endTs = consistentEnd)
        val consistentReconciled = GooseLogic.reconcileSleepBreakdown(
            consistentNight,
            day = null,
            summary = GooseSleepSummary.of(consistentNight),
        )
        assertEquals(434.0, consistentReconciled.inBedMin!!, 0.01)
        assertEquals(422.0, consistentReconciled.asleepMin!!, 0.01)
        assertEquals(12.0, consistentReconciled.awakeMin, 0.01)
    }

    @Test
    fun sailingBurstPeakSelectionReturnsOnePeakPerContiguousBurst() {
        // 6 distinct bursts including adjacent equal/near-equal peak plateaus on bursts 5 & 6
        val samples = MutableList(72) { 124.0 }
        samples[6] = 171.0
        samples[18] = 173.0
        samples[30] = 170.0
        samples[42] = 174.0
        samples[53] = 174.0
        samples[54] = 174.0
        samples[65] = 172.0
        samples[66] = 174.0

        val peaks = GooseLogic.selectBurstPeakIndices(samples, thresholdBpm = 150.0)
        assertEquals("6 bursts must produce strictly 6 single peak dots", 6, peaks.size)
        assertEquals(listOf(6, 18, 30, 42, 53, 66), peaks)
    }

    @Test
    fun activeBarLabelBelowTargetNeverMovesAboveTargetLine() {
        // Hours Asleep geometry: 9h scale (0..540m), plotH=152, topPad=14 -> 8h target at y=30.89, 7h bar at y=47.78
        val targetY = 30.89f
        val bar7hY = 47.78f
        val labelH = 10f
        val ty7h = GooseLogic.computeActiveBarLabelTopY(
            barTopY = bar7hY,
            labelHeightPx = labelH,
            gapAboveBarPx = 2f,
            targetLineY = targetY,
            value = 420.0,
            targetValue = 480.0,
            clearancePx = 1.5f,
            baselineY = 166f,
        )
        assertTrue("7.0h label top ($ty7h) must sit strictly below 8h target ($targetY)", ty7h > targetY + 1.5f)
        assertTrue("7.0h label bottom (${ty7h + labelH}) must sit cleanly above 7.0h bar cap ($bar7hY)", ty7h + labelH < bar7hY)

        // Even when a bar is 7.7h (close under 8.0h), label must NEVER jump above targetY
        val bar77hY = 35.95f
        val ty77h = GooseLogic.computeActiveBarLabelTopY(
            barTopY = bar77hY,
            labelHeightPx = labelH,
            gapAboveBarPx = 2f,
            targetLineY = targetY,
            value = 462.0,
            targetValue = 480.0,
            clearancePx = 1.5f,
            baselineY = 166f,
        )
        assertTrue("7.7h (< 8h) label top ($ty77h) must remain strictly below 8h target ($targetY)", ty77h >= targetY + 1.5f)

        // When value >= targetValue (e.g. 8.0h), nudging above targetLineY IS allowed
        val ty80h = GooseLogic.computeActiveBarLabelTopY(
            barTopY = targetY,
            labelHeightPx = labelH,
            gapAboveBarPx = 2f,
            targetLineY = targetY,
            value = 480.0,
            targetValue = 480.0,
            clearancePx = 1.5f,
            baselineY = 166f,
        )
        assertTrue("8.0h (>= 8h) label bottom (${ty80h + labelH}) should sit above 8h target ($targetY)", ty80h + labelH <= targetY)
    }

    @Test
    fun demoAlignedHrPreferenceNeverOverridesRealDeviceOrNonDemoBuilds() {
        // Non-demo build: ALWAYS false
        assertFalse(
            GooseLogic.shouldPreferDemoAlignedHr(
                isDemoBuild = false,
                isStrapConnected = false,
                activeStrapId = "my-whoop",
                heroSource = listOf("WHOOP"),
                provenance = GooseDayProvenance.WhoopCsvImport,
            ),
        )
        // Connected real strap on demo build: ALWAYS false
        assertFalse(
            GooseLogic.shouldPreferDemoAlignedHr(
                isDemoBuild = true,
                isStrapConnected = true,
                activeStrapId = "my-whoop",
                heroSource = listOf("WHOOP"),
                provenance = GooseDayProvenance.WhoopCsvImport,
            ),
        )
        // Disconnected physical strap with MgLive provenance: ALWAYS false
        assertFalse(
            GooseLogic.shouldPreferDemoAlignedHr(
                isDemoBuild = true,
                isStrapConnected = false,
                activeStrapId = "whoop-5a1b2c3d",
                heroSource = listOf("WHOOP"),
                provenance = GooseDayProvenance.MgLive,
            ),
        )
        // Demo emulator with DemoSeeder day: true
        assertTrue(
            GooseLogic.shouldPreferDemoAlignedHr(
                isDemoBuild = true,
                isStrapConnected = false,
                activeStrapId = "my-whoop",
                heroSource = listOf("WHOOP"),
                provenance = GooseDayProvenance.WhoopCsvImport,
            ),
        )
    }

    @Test
    fun alignedDemoHeartRateForDayPeaksInsideActivityBandAndBeatsWorkoutAvgHr() {
        val date = LocalDate.of(2026, 11, 24)
        for (zone in listOf(ZoneId.of("Asia/Singapore"), ZoneId.of("UTC"), ZoneId.of("America/New_York"))) {
            val sleepStart = date.minusDays(1).atTime(23, 24).atZone(zone).toEpochSecond()
            val sleepEnd = date.atTime(7, 35).atZone(zone).toEpochSecond()
            val rideStart = date.atTime(18, 23).atZone(zone).toEpochSecond()
            val rideEnd = date.atTime(19, 13).atZone(zone).toEpochSecond()

            val night = CoreRead.Night(
                startTs = sleepStart,
                endTs = sleepEnd,
                efficiency = 0.86,
                restingHr = 53,
                hrv = 68.0,
                edited = false,
                stages = emptyList(),
            )
            val cycling = WorkoutRow(
                deviceId = "my-whoop",
                startTs = rideStart,
                endTs = rideEnd,
                sport = "Cycling",
                source = "my-whoop",
                durationS = (rideEnd - rideStart).toDouble(),
                energyKcal = 450.0,
                avgHr = 139,
                maxHr = 161,
                strain = 52.0,
                distanceM = 18_200.0,
                zonesJSON = null,
                notes = null,
            )

            // Even if current clock is before rideEnd, the trace must still span through the workout window
            val earlyNow = date.atTime(17, 45).atZone(zone).toEpochSecond()
            val pts = DemoSeeder.buildAlignedDemoHeartRateForDay(
                date = date,
                zone = zone,
                rhr = 53,
                night = night,
                workouts = listOf(cycling),
                upToEpochSec = earlyNow,
            )
            assertTrue("Expected populated HR trace in $zone", pts.size >= 100)

            val peak = pts.maxBy { it.bpm }
            assertTrue(
                "Peak HR timestamp (${peak.ts}) must fall strictly inside [rideStart=$rideStart, rideEnd=$rideEnd] in $zone",
                peak.ts in rideStart..rideEnd,
            )
            assertTrue(
                "Peak HR (${peak.bpm}) must be >= workout avgHr (139) in $zone",
                peak.bpm >= 139.0,
            )

            val sleepPts = pts.filter { it.ts in sleepStart..sleepEnd }
            val dayPts = pts.filter { it.ts > sleepEnd + 600 && it.ts < rideStart - 600 }
            val actPts = pts.filter { it.ts in rideStart..rideEnd }
            assertTrue(sleepPts.isNotEmpty() && dayPts.isNotEmpty() && actPts.isNotEmpty())

            val sleepMean = sleepPts.map { it.bpm }.average()
            val dayMean = dayPts.map { it.bpm }.average()
            val actMean = actPts.map { it.bpm }.average()

            assertTrue("Sleep mean ($sleepMean) must be < daytime mean ($dayMean) in $zone", sleepMean < dayMean)
            assertTrue("Daytime mean ($dayMean) must be < activity mean ($actMean) in $zone", dayMean < actMean)
            assertTrue("Trace must cover through rideEnd ($rideEnd) in $zone", pts.last().ts >= rideEnd)
        }
    }

    @Test
    fun chargeProvenanceTextFixesHrvLabelRoutingAndFormatsTelemetryCleanly() {
        // Bug fix: "Heart rate variability" must route to "hrv", never "rhr"
        assertEquals("hrv", GooseChargeProvenanceText.termIdForDriverLabel("Heart rate variability"))
        assertEquals("rhr", GooseChargeProvenanceText.termIdForDriverLabel("Resting heart rate"))
        assertEquals("rest", GooseChargeProvenanceText.termIdForDriverLabel("Sleep quality"))
        assertEquals("resp", GooseChargeProvenanceText.termIdForDriverLabel("Respiratory rate"))
        assertEquals("skin", GooseChargeProvenanceText.termIdForDriverLabel("Skin temperature"))
        assertEquals("", GooseChargeProvenanceText.termIdForDriverLabel("Heart rate trend"))
        assertEquals("sleep", GooseChargeProvenanceText.usualRangeKeyForTermId("rest"))

        val hrvBase = com.noop.analytics.TermBaseline(
            mean = kotlin.math.ln(61.0), spread = 0.10, nValid = 23, nightsSinceUpdate = 0,
            status = com.noop.analytics.BaselineStatusCode.TRUSTED,
            domain = com.noop.analytics.BaselineDomain.LN_MS,
        )
        val rhrBase = com.noop.analytics.TermBaseline(
            mean = 52.0, spread = 2.0, nValid = 23, nightsSinceUpdate = 0,
            status = com.noop.analytics.BaselineStatusCode.TRUSTED,
            domain = com.noop.analytics.BaselineDomain.LINEAR,
        )
        val built = com.noop.analytics.ChargeProvenanceBuilder.build(
            com.noop.analytics.ChargeProvenanceBuilder.Context(
                day = "2026-11-24",
                anchorDay = "2026-11-23",
                inputs = com.noop.analytics.ChargeInputs(
                    hrvMs = 48.0, rhrBpm = 52.0, restQuality = 0.85,
                    hrvBaseline = hrvBase, rhrBaseline = rhrBase,
                ),
                hrvOvercountDiagnostic = true,
                seededByImport = true,
                evidence = com.noop.analytics.ChargeEvidence(
                    hrvWindowsValid = 3,
                    stagingCoverage = 0.62,
                    correctedBeatFrac = 0.22,
                ),
                challengers = com.noop.analytics.ChargeChallengerSummary(
                    lnRmssd7v60 = com.noop.analytics.ChargeChallengerSummary.LnRmssd7v60(
                        z = 0.31, band = "within", bandCode = 0, n7 = 7, n60 = 60, m7 = 4.1, m60 = 4.07, sd60 = 0.10,
                    ),
                    madDeadzone = com.noop.analytics.ChargeChallengerSummary.MadDeadzone(
                        z = -0.84, shadowScore = 44.0, nHrv = 23, nRhr = 23, nResp = 0,
                    ),
                ),
            ),
        ).provenance

        assertEquals("RECOVERY-V1", GooseChargeProvenanceText.versionTag(built))
        val causes = GooseChargeProvenanceText.lowConfidenceCauseLines(built)
        assertEquals(3, causes.size)
        assertEquals("HRV WINDOWS 3 / 5", causes[0])
        assertEquals("STAGING 62% / 80%", causes[1])
        assertEquals("CORRECTED BEATS 22% / 15% +2", causes[2])

        val hrvTerm = built.terms.first { it.id == "hrv" }
        val drawer = GooseChargeProvenanceText.driverTelemetryLines(hrvTerm)
        assertTrue(drawer.baselineLine!!.contains("61 ±"))
        assertTrue(drawer.baselineLine!!.contains("23 NIGHTS · TRUSTED"))
        assertTrue(drawer.zWeightLine!!.contains("WEIGHT"))
        assertTrue(drawer.sensitivityLine!!.contains("±1σ"))
        assertEquals("INPUT  MEASURED", drawer.inputLine)

        val shadow = GooseChargeProvenanceText.shadowStripRows(built)
        assertEquals(2, shadow.size)
        assertEquals("LN RMSSD 7/60", shadow[0].label)
        assertEquals("WITHIN BAND", shadow[0].status)
        assertEquals("+0.31σ", shadow[0].sigmaText)
        assertEquals("MAD DEAD-ZONE", shadow[1].label)
        assertEquals("BELOW", shadow[1].status)
        assertEquals("−0.84σ", shadow[1].sigmaText)
        // Shadow strip must never display a 0-100 score
        shadow.forEach { assertFalse(it.sigmaText.contains("%") || it.sigmaText.contains("44")) }

        val competingHeadline = CoreRead.Day(
            day = built.day, charge = 12.0, effort = null, rest = null,
            sleepMinutes = null, deepMinutes = null, remMinutes = null, lightMinutes = null,
            efficiency = null, restingHr = null, hrv = null, respRate = null, spo2 = null,
            skinTempDev = null, steps = null,
        )
        assertNull(GooseChargeProvenanceText.forHeadline(built, competingHeadline))
        assertEquals(built, GooseChargeProvenanceText.forHeadline(built, competingHeadline.copy(charge = built.scoreRaw)))

        // Baselines panel with recalibration delta
        val withSnap = built.copy(
            recalSnapshot = com.noop.analytics.ChargeRecalSnapshot(
                epochDay = "2026-11-12",
                hrv = com.noop.analytics.ChargeRecalSnapshot.Metric(kotlin.math.ln(58.0), 0.10, 14, "trusted"),
                rhr = com.noop.analytics.ChargeRecalSnapshot.Metric(53.2, 2.0, 14, "trusted"),
                resp = null,
                skin = null,
            ),
        )
        assertEquals("SINCE RESET 12 NOV", GooseChargeProvenanceText.baselinesPanelTrailing(withSnap))
        val panelRows = GooseChargeProvenanceText.baselinesPanelRows(withSnap)
        assertEquals(2, panelRows.size)
        assertEquals("Δ −1.2", panelRows[1].deltaText)
    }

    @Test
    fun chargeProvenanceMissingReasonKeeps4NightSeedDistinctFrom14NightBuildingAndFixesFeverThreshold() {
        val calProv = com.noop.analytics.ChargeProvenanceBuilder.build(
            com.noop.analytics.ChargeProvenanceBuilder.Context(
                day = "2026-11-24",
                anchorDay = "2026-11-23",
                inputs = com.noop.analytics.ChargeInputs(
                    hrvMs = 60.0, rhrBpm = 52.0,
                    hrvBaseline = com.noop.analytics.TermBaseline(
                        4.0, 0.10, 2, 0,
                        com.noop.analytics.BaselineStatusCode.CALIBRATING,
                        com.noop.analytics.BaselineDomain.LN_MS,
                    ),
                ),
                hrvEpochDay = "2026-11-20",
            ),
        ).provenance
        assertEquals(
            "HRV BASELINE" to "2 / 4 NIGHTS · RESET 20 NOV",
            GooseChargeProvenanceText.missingChargeRow(calProv),
        )
        val reduced = RecoveryStateReducer.reduce(
            loading = false,
            day = null,
            drivers = null,
            provenance = calProv,
        )
        assertEquals(RecoveryUiState.WarmingUp(validNights = 2, target = 4), reduced)

        // Fever fallback threshold is >= 1.0 C (not legacy 0.8 C)
        assertFalse(GooseChargeProvenanceText.isFeverConfoundedDay(provenance = null, skinTempDevC = 0.85))
        assertTrue(GooseChargeProvenanceText.isFeverConfoundedDay(provenance = null, skinTempDevC = 1.0))
        assertTrue(GooseChargeProvenanceText.isFeverConfoundedDay(provenance = null, skinTempDevC = 0.1, userLoggedFever = true))
    }

    @Test
    fun sleepProvenanceTextFormatsCoverageUnsureOverlayAndRegularityCalmly() {
        assertEquals(HypnogramStage.ASLEEP, resolveHypnogramStage("asleep"))
        assertEquals(2, HypnogramStage.ASLEEP.lane)
        assertEquals(HypnogramStage.UNKNOWN, resolveHypnogramStage("unscored"))

        val cov = com.noop.analytics.SleepStreamCoverage(
            expectedSeconds = 120,
            hrSeconds = 120,
            gravitySeconds = 30,
            rrSeconds = 60,
            skinTempSeconds = 15,
            bandSeconds = 90,
        )
        assertTrue(cov.isGravitySparse)
        assertEquals("25.0%", GooseSleepProvenanceText.coveragePercentText(cov.gravitySeconds, cov.expectedSeconds))
        assertEquals("—", GooseSleepProvenanceText.coveragePercentText(null, 120))

        val prov = com.noop.analytics.SleepProvenance(
            day = "2026-11-25",
            state = com.noop.analytics.SleepProvenanceState.STORED,
            originCode = 1,
            method = "v3",
            engine = 5300,
            coverage = cov,
            flagsMask = com.noop.analytics.SleepProvenanceFlags.GRAVITY_SPARSE,
            excludedOffWrist = 10,
            excludedHrFlag = 4,
            epochsScored = 884,
            epochsUnscored = 50,
            epochsUnsure = 106,
            confidenceBasis = 1,
            clock = com.noop.analytics.SleepClockSource.STRAP_CLOCK_CORRECTED,
            clockOffsetS = 90,
            bandVeto = com.noop.analytics.SleepBandVeto.OFF,
        )
        assertEquals("V3 · ENGINE 5300", GooseSleepProvenanceText.headerTag(prov))
        assertEquals("12% · 106 OF 884", GooseSleepProvenanceText.unsureRowValue(prov))
        assertEquals("50 · 25m", GooseSleepProvenanceText.unscoredRowValue(prov.epochsUnscored))
        assertEquals("OFF WRIST 10 · HR FLAG 4", GooseSleepProvenanceText.excludedBreakdown(prov))
        assertEquals("STRAP · CORRECTED +90s", GooseSleepProvenanceText.clockText(prov.clock, prov.clockOffsetS))
        assertEquals("OFF", GooseSleepProvenanceText.bandVetoText(prov.bandVeto))

        assertEquals(
            "03:12 · LIGHT · UNSURE",
            GooseSleepProvenanceText.scrubLabel("03:12", HypnogramStage.LIGHT, com.noop.analytics.SleepEpochKind.UNSURE, 52),
        )
        assertEquals(
            "03:12 · UNSCORED",
            GooseSleepProvenanceText.scrubLabel("03:12", HypnogramStage.UNKNOWN, com.noop.analytics.SleepEpochKind.UNSCORED, null),
        )
        assertEquals(
            "03:12 · EXCLUDED · OFF WRIST",
            GooseSleepProvenanceText.scrubLabel("03:12", HypnogramStage.LIGHT, com.noop.analytics.SleepEpochKind.EXCLUDED_OFF_WRIST, null),
        )

        val reg = com.noop.analytics.SleepRegularity(
            sri = 82.0,
            matchedPairs = 960,
            dayPairs = 6,
            midsleepMin = 204,
            midsleepMeanMin = 204,
            midsleepSdMin = 38.0,
            nightsUsed = 7,
        )
        assertEquals("82", GooseSleepProvenanceText.regularityValue(reg))
        assertEquals("SRI · OBSERVED WORN EPOCHS", GooseSleepProvenanceText.regularityCaption(reg))
        assertEquals("03:24", GooseSleepProvenanceText.midsleepValue(reg))
        assertEquals("±38m · 7 NIGHTS", GooseSleepProvenanceText.midsleepCaption(reg))
    }
}
