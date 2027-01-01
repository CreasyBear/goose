package com.noop.data

import com.noop.biohack.BiohackStore
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.skippedScheduleSlots
import com.noop.core.CoreBiohack
import com.noop.domain.logicalDay
import java.time.Instant
import java.time.ZoneId

/**
 * What the core would answer to `biohack.dueGroups`, for the simplest schedules a test needs: one step, once a day. It
 * stands in for the core and proves nothing about it. The rules themselves are tested in the core (`ScheduleProgress`,
 * `DoseDueSlots`).
 */
internal object CannedDue {
    fun source(store: BiohackStore, zone: ZoneId, vials: Map<String, List<CoreBiohack.DueDoseLotWire>> = emptyMap()): DueSource =
        DueSource { now -> daily(store, zone, now, vials) }

    /** [vials] are the usable ones by schedule id. One of them is the one to draw from; of several, none is. */
    fun daily(
        store: BiohackStore, zone: ZoneId, nowEpochSec: Long, vials: Map<String, List<CoreBiohack.DueDoseLotWire>> = emptyMap(),
    ): CoreBiohack.DueGroupsResponse {
        val day = logicalDay(Instant.ofEpochSecond(nowEpochSec).atZone(zone))
        val skipped = store.skippedScheduleSlots()
        val open = store.activeSchedules().map { s ->
            val clock = Instant.ofEpochSecond(s.startEpochSec).atZone(zone).toLocalTime()
            s to (if (clock.hour < 4) day.plusDays(1) else day).atTime(clock).atZone(zone).toEpochSecond()
        }.filter { (s, at) ->
            val key = "sched:${s.id}:$day"
            at >= s.startEpochSec && key !in skipped && store.findDoseByExternalRef(key) == null
        }
        val groups = open.groupBy { it.second }.map { (at, members) ->
            DueGroupDto(
                id = "due:$at", title = "Due", dayIso = day.toString(), dueAtEpochSec = at, programId = null, stackRecipeId = null,
                items = members.map { (s, _) -> item(s, "sched:${s.id}:$day") },
            )
        }
        val slots = open.map { (s, at) ->
            val usable = vials[s.id].orEmpty()
            CoreBiohack.DueSlotWire(
                slotKey = "sched:${s.id}:$day", scheduleId = s.id, dueAtEpochSec = at,
                phase = when {
                    nowEpochSec < at -> CoreBiohack.DueSlotPhase.COMING_UP
                    nowEpochSec < at + 30L * 60L -> CoreBiohack.DueSlotPhase.DUE
                    else -> CoreBiohack.DueSlotPhase.OVERDUE
                },
                stepIndex = s.steps.first().stepIndex,
                drawLot = usable.singleOrNull(), usableLots = usable,
            )
        }
        return CoreBiohack.DueGroupsResponse(
            dayIso = day.toString(), dueGroups = groups,
            dueCount = slots.count { it.phase != CoreBiohack.DueSlotPhase.COMING_UP },
            overdueCount = slots.count { it.phase == CoreBiohack.DueSlotPhase.OVERDUE },
            comingUpCount = slots.count { it.phase == CoreBiohack.DueSlotPhase.COMING_UP }, slots = slots,
            scheduleStates = store.activeSchedules().map { state(it, day.toString()) },
        )
    }

    fun item(s: DoseSchedule, slotKey: String): DueGroupItemDto {
        val step = s.steps.first()
        return DueGroupItemDto(
            scheduleId = s.id, compoundId = s.compoundId,
            // The name, as the core sends it. This stand-in knows only the catalogue: any other compound is named by its id.
            compoundName = ClinicalCatalog.findByIdOrAlias(s.compoundId)?.name ?: s.compoundId,
            amount = step.doseQuantity.amount,
            unit = DoseUnitCode.valueOf(step.doseQuantity.unit.name), route = RouteCode.valueOf(s.route.name),
            formulation = FormulationCode.valueOf(s.formulation.name), stepLabel = step.label.ifBlank { step.doseQuantity.formatLogged() },
            slotKey = slotKey, recommendedSite = null,
        )
    }

    /** A schedule at its first step. [dosesLogged] of [dosesNeeded] when that step waits for its doses. */
    fun state(s: DoseSchedule, dayIso: String, dosesLogged: Int? = null, dosesNeeded: Int? = null): CoreBiohack.ScheduleStateWire {
        val step = s.steps.first()
        return CoreBiohack.ScheduleStateWire(
            scheduleId = s.id, dayIso = dayIso, kind = CoreBiohack.ScheduleDayKind.ON_DAY, stepIndex = step.stepIndex,
            stepLabel = step.label.ifBlank { step.doseQuantity.formatLogged() }, amount = step.doseQuantity.amount,
            unit = DoseUnitCode.valueOf(step.doseQuantity.unit.name), stepNumber = 1, stepCount = s.steps.size,
            dosesLogged = dosesLogged, dosesNeeded = dosesNeeded,
        )
    }

    fun vial(id: String, label: String, draw: Double = 2.5, remaining: Double = 10.0, units: Double? = 25.0) =
        CoreBiohack.DueDoseLotWire(
            lotId = id, presetId = "preset_$id", label = label, drawAmount = draw, remainingAmount = remaining, unitLabel = "mg", u100Units = units,
        )
}
