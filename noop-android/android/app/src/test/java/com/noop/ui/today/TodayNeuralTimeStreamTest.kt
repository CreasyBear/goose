package com.noop.ui.today

import com.noop.biohack.DailyTrialObservation
import com.noop.biohack.EffectDirection
import com.noop.biohack.FrozenTrialProtocol
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.TrialRecord
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.field.FIELD_SAMPLE_COUNT
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.collidesWithVerticalRule
import com.noop.ui.designsystem.field.fractionToDialAngleDeg
import com.noop.ui.designsystem.field.spectralTimeTicks
import com.noop.ui.designsystem.field.windowStartDayFraction
import com.noop.ui.goose.GooseDarkTokens
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TodayNeuralTimeStreamTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val testDate: LocalDate = LocalDate.of(2026, 12, 5)
    private val windowStartSec: Long = TodayTimeStreamEngine.dayStreamWindowStartEpochSec(testDate, zone)

    @Test
    fun whatIfGhostProjectionRecomputesViaPkSolverWithoutPersistingToStore() {
        val store = InMemoryBiohackStore()
        assertEquals(0, store.listAllDoses().size)

        val afternoonEpochSec = testDate.atTime(14, 0).atZone(zone).toEpochSecond()
        val nowEpochSec = testDate.atTime(12, 0).atZone(zone).toEpochSecond()

        val baseline = TodayTimeStreamEngine.computeProjection(
            windowStartEpochSec = windowStartSec,
            nowEpochSec = nowEpochSec,
            plannedBedtimeEpochSec = null,
            activeDoses = emptyList(),
            historyDoses = emptyList(),
            mealEpochsSec = emptyList(),
            ghostConfig = WhatIfGhostConfig(enabled = false, ghostEpochSec = afternoonEpochSec),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )
        assertEquals(0.0, baseline.baselineBedtimeCaffeineMg, 1e-6)
        assertEquals(0.0, baseline.projectedBedtimeCaffeineMg, 1e-6)

        val withGhost = TodayTimeStreamEngine.computeProjection(
            windowStartEpochSec = windowStartSec,
            nowEpochSec = nowEpochSec,
            plannedBedtimeEpochSec = null,
            activeDoses = emptyList(),
            historyDoses = emptyList(),
            mealEpochsSec = emptyList(),
            ghostConfig = WhatIfGhostConfig(enabled = true, ghostEpochSec = afternoonEpochSec),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )

        // 110 mg caffeine at 14:00 -> 9 hours later at 23:00 (t1/2 ~ 5.5h) ~ 30..45 mg est.
        assertEquals(0.0, withGhost.baselineBedtimeCaffeineMg, 1e-6)
        assertTrue(
            "Expected meaningful bedtime caffeine residual from What-If espresso, got ${withGhost.projectedBedtimeCaffeineMg}",
            withGhost.projectedBedtimeCaffeineMg in 20.0..60.0,
        )
        // Transient ghost doses must NEVER be persisted to BiohackStore.
        assertEquals(0, store.listAllDoses().size)
        assertTrue(
            "Expected Caffeine at 11:00\u00A0PM est. readout",
            TodayTimeStreamEngine.resolveBedtimeCaffeineLine(
                withGhost.bedtimeEpochSec,
                withGhost.projectedBedtimeCaffeineMg,
                zone,
                GooseDateFormats(is24Hour = false, locale = Locale.US),
            ).contains("Caffeine at 11:00\u00A0PM ${withGhost.projectedBedtimeCaffeineMg.roundToInt()} mg est."),
        )
    }

    @Test
    fun whatIfBedtimeCaffeineCombinesActiveDosesWithGhostDose() {
        val morning0800 = testDate.atTime(8, 0).atZone(zone).toEpochSecond()
        val afternoon1400 = testDate.atTime(14, 0).atZone(zone).toEpochSecond()
        val ghost1800 = testDate.atTime(18, 0).atZone(zone).toEpochSecond()
        val now1600 = testDate.atTime(16, 0).atZone(zone).toEpochSecond()

        val activeMorning = PkDoseInput(
            id = "caf_am",
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            quantity = DoseQuantity(150.0, DoseUnit.MG),
            takenAtEpochSec = morning0800,
        )
        val activeAfternoon = PkDoseInput(
            id = "caf_pm",
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            quantity = DoseQuantity(150.0, DoseUnit.MG),
            takenAtEpochSec = afternoon1400,
        )

        val baselineOnly = TodayTimeStreamEngine.computeProjection(
            windowStartEpochSec = windowStartSec,
            nowEpochSec = now1600,
            plannedBedtimeEpochSec = null,
            activeDoses = listOf(activeMorning, activeAfternoon),
            historyDoses = emptyList(),
            mealEpochsSec = emptyList(),
            ghostConfig = WhatIfGhostConfig(enabled = false, ghostEpochSec = ghost1800),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )
        val ghostOnly = TodayTimeStreamEngine.computeProjection(
            windowStartEpochSec = windowStartSec,
            nowEpochSec = now1600,
            plannedBedtimeEpochSec = null,
            activeDoses = emptyList(),
            historyDoses = emptyList(),
            mealEpochsSec = emptyList(),
            ghostConfig = WhatIfGhostConfig(enabled = true, ghostEpochSec = ghost1800),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )
        val combined = TodayTimeStreamEngine.computeProjection(
            windowStartEpochSec = windowStartSec,
            nowEpochSec = now1600,
            plannedBedtimeEpochSec = null,
            activeDoses = listOf(activeAfternoon),
            historyDoses = listOf(activeMorning),
            mealEpochsSec = emptyList(),
            ghostConfig = WhatIfGhostConfig(enabled = true, ghostEpochSec = ghost1800),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )

        assertTrue("Expected significant baseline bedtime caffeine > 50 mg", baselineOnly.baselineBedtimeCaffeineMg > 50.0)
        assertTrue("Expected ghost bedtime caffeine > 40 mg", ghostOnly.projectedBedtimeCaffeineMg > 40.0)
        // Superposition keeps both active+history baseline and ghost dose additive (~baseline + ~ghost).
        assertEquals(
            baselineOnly.baselineBedtimeCaffeineMg + ghostOnly.projectedBedtimeCaffeineMg,
            combined.projectedBedtimeCaffeineMg,
            1.5,
        )
    }

    @Test
    fun todayWindowRunsMidnightToMidnightWithTheGhostClampedEightToEight() {
        val at = { h: Int, m: Int -> testDate.atTime(h, m).atZone(zone).toEpochSecond() }
        assertEquals(at(0, 0), windowStartSec)
        assertEquals(testDate.plusDays(1).atStartOfDay(zone).toEpochSecond(), windowStartSec + TODAY_STREAM_WINDOW_SECONDS)
        assertEquals(0.25f, TodayTimeStreamEngine.epochToWindowFraction(at(6, 0), windowStartSec), 1e-4f)
        assertEquals(0.5f, TodayTimeStreamEngine.epochToWindowFraction(at(12, 0), windowStartSec), 1e-4f)

        assertEquals(8f / 24f, TodayTimeStreamEngine.resolveGhostTrackFraction(at(6, 0), windowStartSec), 1e-4f)
        assertEquals(8f / 24f, TodayTimeStreamEngine.resolveGhostTrackFraction(at(8, 0), windowStartSec), 1e-4f)
        assertEquals(14f / 24f, TodayTimeStreamEngine.resolveGhostTrackFraction(at(14, 0), windowStartSec), 1e-4f)
        assertEquals(20f / 24f, TodayTimeStreamEngine.resolveGhostTrackFraction(at(20, 0), windowStartSec), 1e-4f)
        assertEquals(20f / 24f, TodayTimeStreamEngine.resolveGhostTrackFraction(at(22, 0), windowStartSec), 1e-4f)
        assertEquals(at(14, 0), TodayTimeStreamEngine.defaultGhostDoseEpochSec(windowStartSec))
        assertEquals(at(23, 0), TodayTimeStreamEngine.resolveBedtimeEpochSec(windowStartSec, null))
    }

    @Test
    fun nowPastMidnightBeforeTheLogicalDayTurnsDrawsNoNowRule() {
        val windowEnd = windowStartSec + TODAY_STREAM_WINDOW_SECONDS
        // 02:00 the next morning still belongs to this logical day (it turns at 04:00), but is off today's axis.
        assertEquals(-1f, TodayTimeStreamEngine.windowFractionOrHidden(windowEnd + 2 * 3_600L, windowStartSec), 0f)
        assertEquals(0.75f, TodayTimeStreamEngine.windowFractionOrHidden(windowStartSec + 18 * 3_600L, windowStartSec), 1e-4f)
        // A bed-by of exactly 12:00 AM stays on the axis, at its right edge.
        assertEquals(1f, TodayTimeStreamEngine.windowFractionOrHidden(windowEnd, windowStartSec), 0f)
        assertEquals(-1f, TodayTimeStreamEngine.windowFractionOrHidden(windowStartSec - 1L, windowStartSec), 0f)
    }

    @Test
    fun aPostMidnightPlannedBedtimeIsKeptForBedtimeCaffeine() {
        val windowEnd = windowStartSec + TODAY_STREAM_WINDOW_SECONDS
        val halfPastTwelve = windowEnd + 30 * 60L
        assertEquals(halfPastTwelve, TodayTimeStreamEngine.resolveBedtimeEpochSec(windowStartSec, halfPastTwelve))
        assertEquals(windowEnd + 4 * 3_600L, TodayTimeStreamEngine.resolveBedtimeEpochSec(windowStartSec, windowEnd + 4 * 3_600L))
        val fallback = windowStartSec + 23 * 3_600L
        assertEquals("past 04:00 falls back to 23:00", fallback, TodayTimeStreamEngine.resolveBedtimeEpochSec(windowStartSec, windowEnd + 5 * 3_600L))
        assertEquals("before 16:00 falls back to 23:00", fallback, TodayTimeStreamEngine.resolveBedtimeEpochSec(windowStartSec, windowStartSec + 15 * 3_600L))
        assertEquals(windowStartSec + 16 * 3_600L, TodayTimeStreamEngine.resolveBedtimeEpochSec(windowStartSec, windowStartSec + 16 * 3_600L))
    }

    /** A1: the 23:00 bedtime rule stops above the time axis, so the day's closing 12 AM is drawn beside it. */
    @Test
    fun theTimeAxisDrawsAllFiveMidnightToMidnightTicksBesideTheBedtimeRule() {
        val dates = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val windowEnd = windowStartSec + TODAY_STREAM_WINDOW_SECONDS
        val plotW = 660f // a 720 px phone at 280 dpi, less its page edges
        val labelWidth = 34f
        val ticks = spectralTimeTicks(windowStartSec, windowEnd, zone, dates, plotW, edgePad = 7f, minGap = 14f) { labelWidth }
        assertEquals(listOf("12 AM", "6 AM", "12 PM", "6 PM", "12 AM"), ticks.map { it.first })
        // The closing tick is right-aligned under the 23:00 rule, the overlap that used to drop it.
        val bedX = TodayTimeStreamEngine.resolveBedtimeEpochSec(windowStartSec, null)
            .let { TodayTimeStreamEngine.epochToWindowFraction(it, windowStartSec) * plotW }
        val closing = ticks.last().second
        assertEquals(plotW - labelWidth - 7f, closing, 0.01f)
        assertTrue(
            "the 23:00 rule sits within the old 28 dp rule clearance of the closing label, yet the label is kept",
            collidesWithVerticalRule(closing, labelWidth, listOf(bedX), clearancePx = 28f * 1.75f),
        )
    }

    @Test
    fun apertureDialPutsTheMidnightWindowStartAtTheBottom() {
        val sydney = ZoneId.of("Australia/Sydney")
        val start = TodayTimeStreamEngine.dayStreamWindowStartEpochSec(testDate, sydney)
        val startFraction = windowStartDayFraction(start, sydney)
        assertEquals(0f, startFraction, 0f)
        // 00 bottom, 6 left, 12 top, 18 right (screen angles, y down).
        assertEquals(90f, fractionToDialAngleDeg(0f, startFraction), 1e-3f)
        assertEquals(180f, fractionToDialAngleDeg(0.25f, startFraction), 1e-3f)
        assertEquals(270f, fractionToDialAngleDeg(0.5f, startFraction), 1e-3f)
        assertEquals(0f, fractionToDialAngleDeg(0.75f, startFraction), 1e-3f)
    }

    @Test
    fun lastNightsPreMidnightSleepWrapsIntoTheLateEveningSector() {
        val tokens = GooseDarkTokens
        val bed = windowStartSec - 90 * 60L // 22:30 the evening before
        val wake = windowStartSec + 6 * 3_600L + 30 * 60L // 06:30
        val night = com.noop.core.CoreRead.Night(bed, wake, efficiency = null, restingHr = null, hrv = null, edited = false, stages = emptyList())
        val arc = requireNotNull(buildTodaySleepArc(night, windowStartSec, tokens))
        val spans = arc.stages.map { it.first to it.second }.sortedBy { it.first }
        assertEquals(2, spans.size)
        assertEquals(0f, spans[0].first, 1e-4f)
        assertEquals(6.5f / 24f, spans[0].second, 1e-4f)
        assertEquals(22.5f / 24f, spans[1].first, 1e-4f)
        assertEquals(1f, spans[1].second, 1e-4f)
        assertEquals(22.5f / 24f, arc.startFraction, 1e-4f)
        assertEquals(6.5f / 24f, arc.endFraction, 1e-4f)
    }

    @Test
    fun ghostDoseEpochClampsStrictlyWithin0800To2000Window() {
        val earlyEpoch = testDate.atTime(6, 15).atZone(zone).toEpochSecond()
        val midEpoch = testDate.atTime(13, 30).atZone(zone).toEpochSecond()
        val lateEpoch = testDate.atTime(22, 45).atZone(zone).toEpochSecond()

        val expectedMin = testDate.atTime(8, 0).atZone(zone).toEpochSecond()
        val expectedMax = testDate.atTime(20, 0).atZone(zone).toEpochSecond()

        assertEquals(expectedMin, TodayTimeStreamEngine.clampGhostDoseEpochSec(earlyEpoch, windowStartSec))
        assertEquals(midEpoch, TodayTimeStreamEngine.clampGhostDoseEpochSec(midEpoch, windowStartSec))
        assertEquals(expectedMax, TodayTimeStreamEngine.clampGhostDoseEpochSec(lateEpoch, windowStartSec))

        assertEquals(expectedMin, TodayTimeStreamEngine.fractionToGhostDoseEpochSec(0f, windowStartSec))
        assertEquals(expectedMax, TodayTimeStreamEngine.fractionToGhostDoseEpochSec(1f, windowStartSec))

        val ghostInputs = TodayTimeStreamEngine.buildGhostDoseInputs(
            WhatIfGhostConfig(enabled = true, ghostEpochSec = earlyEpoch),
            windowStartEpochSec = windowStartSec,
        )
        assertEquals(2, ghostInputs.size)
        assertTrue(ghostInputs.all { it.takenAtEpochSec == expectedMin })
    }

    @Test
    fun pkFieldSeriesBindsGhostChannelRowWithoutMutatingActiveRow() {
        val morningCoffee = PkDoseInput(
            id = "coffee_morning",
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = testDate.atTime(8, 0).atZone(zone).toEpochSecond(),
        )
        val afternoonGhostEpoch = testDate.atTime(14, 0).atZone(zone).toEpochSecond()

        val activeOnly = TodayTimeStreamEngine.computeProjection(
            windowStartEpochSec = windowStartSec,
            nowEpochSec = afternoonGhostEpoch,
            plannedBedtimeEpochSec = null,
            activeDoses = listOf(morningCoffee),
            historyDoses = listOf(morningCoffee),
            mealEpochsSec = emptyList(),
            ghostConfig = WhatIfGhostConfig(enabled = false, ghostEpochSec = afternoonGhostEpoch),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )

        val withGhost = TodayTimeStreamEngine.computeProjection(
            windowStartEpochSec = windowStartSec,
            nowEpochSec = afternoonGhostEpoch,
            plannedBedtimeEpochSec = null,
            activeDoses = listOf(morningCoffee),
            historyDoses = listOf(morningCoffee),
            mealEpochsSec = emptyList(),
            ghostConfig = WhatIfGhostConfig(enabled = true, ghostEpochSec = afternoonGhostEpoch),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )

        val activeCaf = activeOnly.series.channels.first { it.compoundId == PkCompoundCatalog.CAFFEINE.id }
        val ghostCaf = withGhost.series.channels.first { it.compoundId == PkCompoundCatalog.CAFFEINE.id }

        assertArrayEquals(activeCaf.rawCanonicalSamples, ghostCaf.rawCanonicalSamples, 1e-6)
        assertTrue(activeCaf.ghostSamples.all { it == 0f })
        assertTrue(ghostCaf.ghostSamples.any { it > 0.05f })
        assertTrue(withGhost.series.jewels.any { it.isGhost })

        val pixels = withGhost.series.encodePixels()
        assertEquals(FIELD_SAMPLE_COUNT * 2, pixels.size)
        val row1HasGhost = (FIELD_SAMPLE_COUNT until pixels.size).any { pixels[it] != 0 }
        assertTrue("Row 1 of encoded shader bitmap must carry ghost delta", row1HasGhost)

        // Focus readout switches cleanly from Recovery at rest to focused compound estimate.
        val restDisplay = TodayTimeStreamEngine.resolveHeroOdometerDisplay(
            focus = FieldFocusState(active = false),
            series = withGhost.series,
            hrSamples = emptyList(),
            restingNumeralText = "64%",
            restingTierText = "Steady",
            restingDetailText = "2 below 7d avg",
            zone = zone,
        )
        assertEquals("64%", restDisplay.numeralText)
        assertFalse(restDisplay.isFocused)

        val focusDisplay = TodayTimeStreamEngine.resolveHeroOdometerDisplay(
            focus = FieldFocusState(active = true, xFraction = 0.5f),
            series = withGhost.series,
            hrSamples = emptyList(),
            restingNumeralText = "64%",
            restingTierText = "Steady",
            restingDetailText = "2 below 7d avg",
            zone = zone,
        )
        assertTrue(focusDisplay.isFocused)
        assertTrue(focusDisplay.tierText?.contains("est.") == true)
    }

    @Test
    fun sleepLatencyLineStaysHonestUntil14TaggedNightsThreshold() {
        val unmodelled = "Sleep latency · not modelled for you yet (needs 14 tagged nights)"
        assertEquals(unmodelled, TodayTimeStreamEngine.resolveSleepLatencyHonestyText(0))
        assertEquals(unmodelled, TodayTimeStreamEngine.resolveSleepLatencyHonestyText(13))
        assertFalse(
            TodayTimeStreamEngine.resolveSleepLatencyHonestyText(14) == unmodelled,
        )

        val protocol = FrozenTrialProtocol(
            trialId = "T-001",
            hypothesisId = "H-001",
            hypothesisStatement = "Morning caffeine and deep sleep onset latency",
            competingHypothesis = "No latency change",
            compound = "Caffeine",
            doseMg = 110.0,
            timingRule = "Before 14:00",
            primaryMetric = PrimaryMetric.DEEP_SLEEP_MIN,
            expectedDirection = EffectDirection.DECREASE,
            frozenAtEpochSec = 1_700_000_000L,
        )
        val thirteenDays = List(7) {
            DailyTrialObservation("2026-11-0${it + 1}", 80.0, doseTaken = false)
        } to List(6) {
            DailyTrialObservation("2026-11-1${it + 1}", 78.0, doseTaken = true)
        }
        val trial13 = TrialRecord(
            protocol = protocol,
            baselineObservations = thirteenDays.first,
            activeObservations = thirteenDays.second,
        )
        assertEquals(13, TodayTimeStreamEngine.countTaggedSleepLatencyNights(listOf(trial13)))

        val trial14 = trial13.copy(
            activeObservations = trial13.activeObservations +
                DailyTrialObservation("2026-11-17", 79.0, doseTaken = true),
        )
        assertEquals(14, TodayTimeStreamEngine.countTaggedSleepLatencyNights(listOf(trial14)))
    }

    @Test
    fun todayPackageHasZeroMonoTypeReferences() {
        val todayDir = File(locateAppDir(), "src/main/java/com/noop/ui/today")
        assertTrue("ui/today directory must exist", todayDir.isDirectory)
        val monoRegex = Regex("""\b(GooseMonoFamily|MonoMetric|MonoValue|MonoValueStrong|MonoLabel|MonoCaption|MonoTick)\b""")
        val hits = todayDir.listFiles { f -> f.extension == "kt" }.orEmpty().flatMap { file ->
            file.readLines().mapIndexedNotNull { idx, line ->
                if (monoRegex.containsMatchIn(line)) "${file.name}:${idx + 1}: $line" else null
            }
        }
        assertEquals("Expected zero Mono* references in ui/today/", emptyList<String>(), hits)
    }

    private fun locateAppDir(): File {
        val candidates = listOf(
            File("."),
            File("app"),
            File("android/app"),
            File("noop-android/android/app"),
        )
        return requireNotNull(candidates.firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }) {
            "Unable to locate noop-android/android/app directory"
        }
    }
}
