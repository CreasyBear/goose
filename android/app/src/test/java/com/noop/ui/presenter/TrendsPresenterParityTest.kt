package com.noop.ui.presenter

import com.noop.biohack.PkStepMarkerKind
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.ScheduleStepKind
import com.noop.biohack.pk.TitrationStep
import com.noop.core.Float32Base64
import com.noop.data.AdherenceDayDto
import com.noop.data.AdherenceState
import com.noop.data.ProgramPhaseBandDto
import com.noop.data.SchedulePhaseReads
import com.noop.data.TrendLane
import com.noop.data.TrendLaneDto
import com.noop.data.TrendLaneSummaryDto
import com.noop.data.TrendMetric
import com.noop.data.TrendSeriesDto
import com.noop.data.TrendSummaryDto
import com.noop.data.TrendsDto
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrendsPresenterParityTest {

    @Test
    fun buildTrendsInputsPassesSpo2DosesPhaseBandsAndDeterministicZone() {
        val anchor = LocalDate.of(2026, 3, 10)
        val raw = mapOf(
            "Hrv" to listOf(anchor to 62.0),
            "SpO2" to listOf(anchor to 97.5),
        )
        val bands = mapOf(
            "bpc157_sc" to listOf(ProgramPhaseBandDto(0, 4, "250 mcg", isCycleOff = false)),
        )
        val inputs = TrendsPresenter.buildTrendsInputs(
            rawByMetricId = raw,
            anchor = anchor,
            zone = ZoneOffset.UTC,
            nowEpochSec = 1_773_150_000L,
            programPhaseBandsByCompound = bands,
        )
        assertEquals(1, inputs.days.size)
        assertEquals(62.0, inputs.days.single().hrvMs!!, 0.0)
        assertEquals(97.5, inputs.days.single().spo2Pct!!, 0.0)
        assertEquals(bands, inputs.programPhaseBandsByCompound)
    }

    @Test
    fun rowSummaryReadsTrendsDtoIncludingSpo2() {
        val dto = TrendsDto(
            endDayIso = "2026-03-10",
            series = listOf(
                TrendSeriesDto(
                    metric = TrendMetric.HRV,
                    days = 2,
                    startDayIso = "2026-03-09",
                    values = Float32Base64.encode(floatArrayOf(58f, 64f)),
                    rolling7 = Float32Base64.encode(floatArrayOf(58f, 61f)),
                ),
            ),
            summaries = listOf(TrendSummaryDto(TrendMetric.HRV, 61.0, 55.0, 6.0, 2)),
            overlays = emptyList(),
            spo2Lanes = listOf(
                TrendLaneDto(
                    lane = TrendLane.SPO2,
                    days = 2,
                    startDayIso = "2026-03-09",
                    values = Float32Base64.encode(floatArrayOf(97f, 98f)),
                    rolling7 = Float32Base64.encode(floatArrayOf(97f, 97.5f)),
                ),
            ),
            spo2Summary = TrendLaneSummaryDto(TrendLane.SPO2, 97.5, 97.0, 0.5, 2),
            biomarkerDeltas = emptyList(),
            similarDayMatches = emptyList(),
        )
        val hrv = TrendsPresenter.rowSummary(dto, "Hrv")
        assertNotNull(hrv)
        assertEquals(64.0, hrv!!.latest!!, 1e-4)
        assertEquals(6.0, hrv.delta!!, 1e-4)

        val spo2 = TrendsPresenter.rowSummary(dto, "SpO2")
        assertNotNull(spo2)
        assertEquals(98.0, spo2!!.latest!!, 1e-4)
        assertEquals(0.5, spo2.delta!!, 1e-4)
    }

    /** The core's calendar for a span: [states] by day from [from], with a step's name on the day it begins. */
    private fun calendar(from: LocalDate, states: List<AdherenceState>, steps: Map<Int, String> = emptyMap()) = states.mapIndexed { i, state ->
        AdherenceDayDto(from.plusDays(i.toLong()).toString(), state, 0, 0, 0, null, emptyList(), steps[i])
    }

    private fun schedule(start: LocalDate, vararg steps: TitrationStep, cycleOn: Int? = null, cycleOff: Int? = null) = DoseSchedule(
        id = "s", compoundId = "bpc157_sc", startEpochSec = start.atTime(8, 0).toEpochSecond(ZoneOffset.UTC), steps = steps.toList(),
        route = Route.SUBCUTANEOUS, cycleOnDays = cycleOn, cycleOffDays = cycleOff, startDayIso = start.toString(),
    )

    private fun step(index: Int, amount: Double, label: String, unit: DoseUnit = DoseUnit.MG) =
        TitrationStep(index, DoseQuantity(amount, unit), 24.0, 7, label, ScheduleStepKind.ACTIVE)

    /** PROGRAMS-009: a band changes on the day the core says the step began, not after `durationDays`. */
    @Test
    fun phaseBandsFollowTheCoresCalendarAndNotTheStepsLength() {
        val start = LocalDate.of(2026, 3, 1)
        val titration = schedule(start, step(0, 0.25, "0.25 mg"), step(1, 0.5, "0.5 mg"))
        // Seven days long by the form, but its doses were late: the core begins step two on day ten.
        val days = SchedulePhaseReads.of(titration, calendar(start, List(14) { AdherenceState.COMPLETE }, mapOf(10 to "0.5 mg")), ZoneOffset.UTC)
        assertEquals(
            listOf(ProgramPhaseBandDto(0, 9, "0.25 mg", false), ProgramPhaseBandDto(10, 13, "0.5 mg", false)),
            SchedulePhaseReads.bands(days, start),
        )
        val markers = SchedulePhaseReads.stepMarkers(titration, ClinicalCatalog.SEMAGLUTIDE_SC, days, ZoneOffset.UTC)
        assertEquals(listOf("2026-03-01", "2026-03-11"), markers.map { it.dayIso })
        assertEquals(listOf(PkStepMarkerKind.PROTOCOL_START, PkStepMarkerKind.DOSE_STEP_UP), markers.map { it.kind })
        // A span no step begins in is named by the step in force now, and the days before it are not marked as its start.
        val later = SchedulePhaseReads.of(titration, calendar(start.plusDays(20), List(3) { AdherenceState.COMPLETE }), ZoneOffset.UTC, "0.5 mg")
        assertEquals("0.5 mg", SchedulePhaseReads.bands(later, start.plusDays(20)).single().label)
        assertTrue(SchedulePhaseReads.stepMarkers(titration, ClinicalCatalog.SEMAGLUTIDE_SC, later, ZoneOffset.UTC).isEmpty())
    }

    /** PROGRAMS-008: days off and washouts are the core's, and a stray dose on a day off does not turn it on. */
    @Test
    fun phaseBandsMarkCycleOffOnlyWhereTheCoreSaysSo() {
        val start = LocalDate.of(2026, 3, 1)
        val on = AdherenceState.COMPLETE
        val off = AdherenceState.CYCLE_OFF
        val cycle = schedule(start, step(0, 250.0, "250 µg", DoseUnit.MCG), cycleOn = 5, cycleOff = 2)
        val days = SchedulePhaseReads.of(cycle, calendar(start, listOf(on, on, on, on, on, off, AdherenceState.UNSCHEDULED_EXTRA, on)), ZoneOffset.UTC)
        assertEquals(
            listOf(ProgramPhaseBandDto(0, 4, "250 µg", false), ProgramPhaseBandDto(5, 6, "Cycle off", true), ProgramPhaseBandDto(7, 7, "250 µg", false)),
            SchedulePhaseReads.bands(days, start),
        )
        val daily = SchedulePhaseReads.of(schedule(start, step(0, 100.0, "100 mg")), calendar(start, List(14) { on }), ZoneOffset.UTC)
        assertFalse(SchedulePhaseReads.bands(daily, start).any { it.isCycleOff })
    }
}
