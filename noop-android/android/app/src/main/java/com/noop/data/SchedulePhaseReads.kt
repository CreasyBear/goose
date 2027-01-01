package com.noop.data

import com.noop.biohack.PkStepMarker
import com.noop.biohack.PkStepMarkerKind
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.domain.ReadContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

/** One day of a schedule: whether it doses, is a cycle's day off or a washout, and the step it is in when that is known. */
data class SchedulePhaseDay(val day: LocalDate, val kind: CoreBiohack.ScheduleDayKind, val stepLabel: String?)

/**
 * The phases and step changes of a schedule over a span of days, read off the core's adherence calendar
 * (`biohack.adherenceCalendar`): its cycle-off and washout days, and the day each step begins. A step that waits for logged
 * doses begins when they were logged, so no date is worked out here.
 */
object SchedulePhaseReads {
    /** [state] is the step in force now, which names the days of a span no step begins in. */
    suspend fun load(
        dbPath: String, schedule: DoseSchedule, from: LocalDate, to: LocalDate, nowEpochSec: Long, zone: ZoneId,
        state: CoreBiohack.ScheduleStateWire? = null,
    ): List<SchedulePhaseDay> {
        val now = Instant.ofEpochSecond(nowEpochSec)
        val calendar = CoreBiohack.adherenceCalendar(
            CoreBiohack.AdherenceCalendarArgs(
                dbPath = dbPath, scheduleId = schedule.id, fromDayIso = from.toString(), toDayIso = to.toString(),
                todayIso = ReadContext(now, zone).logicalDay.toString(), nowEpochSec = nowEpochSec, zone = CoreGooseWire.ZoneRecord.of(zone, now),
            ),
        )
        return of(schedule, calendar.days, zone, state?.stepLabel)
    }

    fun of(schedule: DoseSchedule, days: List<AdherenceDayDto>, zone: ZoneId, currentStepLabel: String? = null): List<SchedulePhaseDay> {
        val start = startDay(schedule)
        val end = schedule.endEpochSec?.let { ReadContext(Instant.ofEpochSecond(it), zone).logicalDay }
        val steps = schedule.steps.sortedBy { it.stepIndex }
        val firstChange = days.firstNotNullOfOrNull { it.titrationStepUpLabel }
        var label = when {
            firstChange != null -> steps.getOrNull(steps.indexOfFirst { stepName(it) == firstChange } - 1)?.let(::stepName)
            steps.count { it.doses } == 1 -> stepName(steps.first { it.doses })
            else -> currentStepLabel
        }
        var kind = CoreBiohack.ScheduleDayKind.ON_DAY
        return days.mapNotNull { d ->
            val day = LocalDate.parse(d.dayIso)
            if ((start != null && day < start) || (end != null && day > end)) return@mapNotNull null
            kind = when (d.stateCode) {
                AdherenceState.CYCLE_OFF -> CoreBiohack.ScheduleDayKind.CYCLE_OFF
                AdherenceState.CLEAN_WASHOUT -> CoreBiohack.ScheduleDayKind.WASHOUT
                // A dose logged on a day that planned none does not say what kind of day it was.
                AdherenceState.UNSCHEDULED_EXTRA -> kind
                else -> CoreBiohack.ScheduleDayKind.ON_DAY
            }
            d.titrationStepUpLabel?.let { label = it }
            SchedulePhaseDay(day, kind, label)
        }
    }

    /** Runs of days alike, counted from [windowStart]: what Trends draws behind a compound. */
    fun bands(days: List<SchedulePhaseDay>, windowStart: LocalDate): List<ProgramPhaseBandDto> {
        val out = mutableListOf<ProgramPhaseBandDto>()
        for (d in days) {
            val idx = ChronoUnit.DAYS.between(windowStart, d.day).toInt()
            val off = d.kind == CoreBiohack.ScheduleDayKind.CYCLE_OFF
            val label = when (d.kind) {
                CoreBiohack.ScheduleDayKind.CYCLE_OFF -> "Cycle off"
                CoreBiohack.ScheduleDayKind.WASHOUT -> "Washout"
                CoreBiohack.ScheduleDayKind.ON_DAY -> d.stepLabel ?: "On"
            }
            val last = out.lastOrNull()
            if (last != null && last.endDayIdx + 1 == idx && last.label == label && last.isCycleOff == off) {
                out[out.lastIndex] = last.copy(endDayIdx = idx)
            } else {
                out += ProgramPhaseBandDto(startDayIdx = idx, endDayIdx = idx, label = label, isCycleOff = off)
            }
        }
        return out
    }

    /** The day a schedule started and each day its dose changed, for the markers over a compound's curve. */
    fun stepMarkers(schedule: DoseSchedule, spec: PkCompoundSpec, days: List<SchedulePhaseDay>, zone: ZoneId): List<PkStepMarker> {
        val steps = schedule.steps.filter { it.doses }.sortedBy { it.stepIndex }
        val clock = Instant.ofEpochSecond(schedule.startEpochSec).atZone(zone).toLocalTime()
        var previous: TitrationStep? = null
        val out = mutableListOf<PkStepMarker>()
        for (d in days) {
            if (d.kind != CoreBiohack.ScheduleDayKind.ON_DAY) continue
            val step = steps.firstOrNull { stepName(it) == d.stepLabel } ?: continue
            val before = previous
            previous = step
            if (step == before || (before == null && d.day != startDay(schedule))) continue
            val kind = when {
                before == null -> PkStepMarkerKind.PROTOCOL_START
                step.doseQuantity.toCanonical() > before.doseQuantity.toCanonical() -> PkStepMarkerKind.DOSE_STEP_UP
                else -> PkStepMarkerKind.DOSE_STEP_DOWN
            }
            val dose = step.doseQuantity.formatLogged()
            out += PkStepMarker(
                dayIso = d.day.toString(),
                epochSec = d.day.atTime(clock).atZone(zone).toEpochSecond(),
                compoundId = spec.id,
                compoundName = spec.name,
                shortLabel = "${spec.name} $dose",
                detailLabel = "${spec.name} $dose (${kind.name.lowercase(Locale.US)})",
                kind = kind,
                previousDoseAmount = before?.doseQuantity?.toCanonical(),
                newDoseAmount = step.doseQuantity.amount,
                doseUnit = step.doseQuantity.unit,
            )
        }
        return out
    }

    /** The stored day of the first dose, which the core gave it. Null for a schedule without one: none is worked out here. */
    private fun startDay(schedule: DoseSchedule): LocalDate? = schedule.startDayIso?.let(LocalDate::parse)

    /** The name the core gives a step: its label, else its exact dose. */
    private fun stepName(step: TitrationStep): String = step.label.ifBlank { step.doseQuantity.formatLogged() }
}
