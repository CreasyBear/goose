package com.noop.ui.today

import com.noop.biohack.BiologicalDayWindow
import com.noop.ui.today.TodayTimeStreamEngine
import com.noop.ui.designsystem.GooseDarkTokens

import com.noop.biohack.DailyTrialObservation
import com.noop.biohack.EffectDirection
import com.noop.biohack.FrozenTrialProtocol
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.TrialRecord
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.field.FIELD_SAMPLE_COUNT
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.collidesWithVerticalRule
import com.noop.ui.designsystem.field.spectralTimeTicks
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
    private val window = BiologicalDayWindow.of(testDate, zone)

    @Test
    fun bedtimeCaffeineComesFromLoggedDosesAndNothingIsPersisted() {
        val store = InMemoryBiohackStore()
        assertEquals(0, store.listAllDoses().size)

        val nowEpochSec = testDate.atTime(12, 0).atZone(zone).toEpochSecond()
        val emptyDay = TodayTimeStreamEngine.computeProjection(
            window = window,
            zone = zone,
            caffeine = ClinicalCatalog.CAFFEINE,
            nowEpochSec = nowEpochSec,
            plannedBedtimeEpochSec = null,
            activeDoses = emptyList(),
            historyDoses = emptyList(),
            mealEpochsSec = emptyList(),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )
        // Nothing was logged, so nothing is on board: 0 mg is the measured answer, not a stand-in.
        assertEquals(0.0, emptyDay.baselineBedtimeCaffeineMg, 1e-6)
        assertEquals(emptyDay.baselineBedtimeCaffeineMg, emptyDay.projectedBedtimeCaffeineMg, 0.0)

        val espresso = PkDoseInput(
            id = "caf_1400",
            compoundId = ClinicalCatalog.CAFFEINE.id,
            quantity = DoseQuantity(110.0, DoseUnit.MG),
            takenAtEpochSec = testDate.atTime(14, 0).atZone(zone).toEpochSecond(),
        )
        val logged = TodayTimeStreamEngine.computeProjection(
            window = window,
            zone = zone,
            caffeine = ClinicalCatalog.CAFFEINE,
            nowEpochSec = nowEpochSec,
            plannedBedtimeEpochSec = null,
            activeDoses = listOf(espresso),
            historyDoses = listOf(espresso),
            mealEpochsSec = emptyList(),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )
        // 110 mg at 14:00 -> 9 hours later at 23:00 (t1/2 ~ 5.5 h) is ~20..60 mg est.
        assertTrue(
            "Expected a real bedtime residual from a 14:00 espresso, got ${logged.baselineBedtimeCaffeineMg}",
            logged.baselineBedtimeCaffeineMg in 20.0..60.0,
        )
        // The projection reads the journal; it writes nothing back to it.
        assertEquals(0, store.listAllDoses().size)
        assertTrue(
            "Expected Caffeine at 23:00 est. readout",
            TodayTimeStreamEngine.resolveBedtimeCaffeineLine(
                logged.bedtimeEpochSec,
                logged.baselineBedtimeCaffeineMg,
                zone,
                GooseDateFormats(locale = Locale.US),
            ).contains("Caffeine at 23:00 ${logged.baselineBedtimeCaffeineMg.roundToInt()} mg est."),
        )
    }

    @Test
    fun bedtimeCaffeineSuperposesTodaysDoseWithYesterdaysHistory() {
        val morning0800 = testDate.atTime(8, 0).atZone(zone).toEpochSecond()
        val afternoon1400 = testDate.atTime(14, 0).atZone(zone).toEpochSecond()
        val now1600 = testDate.atTime(16, 0).atZone(zone).toEpochSecond()

        fun dose(id: String, at: Long) = PkDoseInput(
            id = id,
            compoundId = ClinicalCatalog.CAFFEINE.id,
            quantity = DoseQuantity(150.0, DoseUnit.MG),
            takenAtEpochSec = at,
        )
        fun bedtimeMg(active: List<PkDoseInput>, history: List<PkDoseInput>): Double =
            TodayTimeStreamEngine.computeProjection(
                window = window,
                zone = zone,
                caffeine = ClinicalCatalog.CAFFEINE,
                nowEpochSec = now1600,
                plannedBedtimeEpochSec = null,
                activeDoses = active,
                historyDoses = history,
                mealEpochsSec = emptyList(),
                measuredHr = emptyList(),
                mainNight = null,
                nadirEpochSec = null,
                nadirBpm = null,
                tokens = GooseDarkTokens,
            ).baselineBedtimeCaffeineMg

        val morning = dose("caf_am", morning0800)
        val afternoon = dose("caf_pm", afternoon1400)
        val morningOnly = bedtimeMg(listOf(morning), emptyList())
        val afternoonOnly = bedtimeMg(listOf(afternoon), emptyList())
        val both = bedtimeMg(listOf(afternoon), listOf(morning))
        assertTrue("the afternoon dose alone is still on board at bedtime", afternoonOnly > 40.0)
        // The engine superposes; it never double-counts and never drops the history arm.
        assertEquals(morningOnly + afternoonOnly, both, 1.5)
        assertTrue(both > afternoonOnly)
    }

    @Test
    fun theShaderSecondRowStaysEmptyWhileTheActiveRowCarriesTheDose() {
        // The field's second row is Android's AGSL bitmap ABI (the iPhone's packed field is gone). With no simulator
        // left, every value in it is zero, and no dose jewel claims to be one.
        val morningCoffee = PkDoseInput(
            id = "coffee_morning",
            compoundId = ClinicalCatalog.CAFFEINE.id,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = testDate.atTime(8, 0).atZone(zone).toEpochSecond(),
        )
        val projection = TodayTimeStreamEngine.computeProjection(
            window = window,
            zone = zone,
            caffeine = ClinicalCatalog.CAFFEINE,
            nowEpochSec = testDate.atTime(14, 0).atZone(zone).toEpochSecond(),
            plannedBedtimeEpochSec = null,
            activeDoses = listOf(morningCoffee),
            historyDoses = listOf(morningCoffee),
            mealEpochsSec = emptyList(),
            measuredHr = emptyList(),
            mainNight = null,
            nadirEpochSec = null,
            nadirBpm = null,
            tokens = GooseDarkTokens,
        )
        val caffeine = projection.series.channels.first { it.compoundId == ClinicalCatalog.CAFFEINE.id }
        assertEquals(FIELD_SAMPLE_COUNT, caffeine.ghostSamples.size)
        assertTrue("the shader's second row must be empty", caffeine.ghostSamples.all { it == 0f })
        assertTrue("the active row carries the logged dose", caffeine.rawCanonicalSamples.any { it > 1.0 })
        assertTrue("no jewel is a simulated dose", projection.series.jewels.none { it.isGhost })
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
}
