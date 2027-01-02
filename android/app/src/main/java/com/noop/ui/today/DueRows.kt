package com.noop.ui.today

import com.noop.data.DueCounts
import com.noop.biohack.BiohackStore
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.skippedScheduleSlots
import com.noop.core.CoreBiohack
import com.noop.data.DueDay
import com.noop.data.InventoryLotDto
import com.noop.data.LoggedByHandDto
import com.noop.domain.GooseClockText
import com.noop.domain.logicalDay
import com.noop.ui.biohack.PkScheduledDoseSuggestion
import com.noop.ui.biohack.nameAmong
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.ceil

/** How each screen words the core's due list ([com.noop.data.DueReads]), and where Sample Mode's comes from. */
internal object DueRows {
    /**
     * Sample Mode's due list. The sample has no dose file, so `biohack.dueGroups` cannot read it: the same rule answers
     * through `goose.todayCore`, which is handed the sample's schedules and doses. Empty when there is no native core.
     */
    suspend fun sample(store: BiohackStore, specs: List<PkCompoundSpec>, nowEpochSec: Long, zone: ZoneId): DueDay {
        val today = logicalDay(Instant.ofEpochSecond(nowEpochSec).atZone(zone))
        val schedules = store.activeSchedules()
        val doses = store.listAllDoses()
        val core = TodayCoreStream.load(
            day = today, nowEpochSec = nowEpochSec, plannedBedtimeEpochSec = null,
            doses = doses.map { it.toPkDoseInput() },
            externalRefIds = doses.mapNotNull { d -> d.externalRefId?.let { d.id to it } }.toMap(),
            mealEpochsSec = emptyList(), schedules = schedules, mainNight = null, nadirEpochSec = null, zone = zone,
        )?.core ?: return DueDay(today.toString())
        val skipped = store.skippedScheduleSlots()
        val items = TodayCoreStream.pendingSchedules(core, schedules, specs).orEmpty().filter { it.slotKey !in skipped }
        val comingUp = items.count { it.phase == CoreBiohack.DueSlotPhase.COMING_UP }
        return DueDay(today.toString(), items, counts = DueCounts(items.size - comingUp, comingUp))
    }

    /**
     * The phase for the sample person and the golden files, which no core answer gives one: `goose.todayCore`'s
     * check-ins and a golden due group carry none. The core's rule, half an hour. The wearer's own doses never ask this.
     */
    fun phaseWithoutCore(dueAtSec: Long, nowSec: Long): CoreBiohack.DueSlotPhase = when {
        nowSec < dueAtSec -> CoreBiohack.DueSlotPhase.COMING_UP
        nowSec < dueAtSec + 30L * 60L -> CoreBiohack.DueSlotPhase.DUE
        else -> CoreBiohack.DueSlotPhase.OVERDUE
    }

    fun suggestions(due: DueDay, schedules: List<DoseSchedule>, zone: ZoneId): List<PkScheduledDoseSuggestion> =
        due.items.map { item -> suggestion(item, schedules.firstOrNull { it.id == item.scheduleId }, zone) }

    fun suggestion(item: PkPendingScheduleItem, schedule: DoseSchedule?, zone: ZoneId): PkScheduledDoseSuggestion {
        val clock = GooseClockText.of(item.scheduledEpochSec, zone)
        val overdue = item.phase == CoreBiohack.DueSlotPhase.OVERDUE
        return PkScheduledDoseSuggestion(
            scheduleId = item.scheduleId,
            compoundId = item.compoundId,
            compoundName = item.compoundName,
            stepIndex = item.stepIndex,
            stepLabel = item.stepLabel,
            quantity = item.doseQuantity,
            route = item.route,
            formulation = item.formulation,
            intervalHours = schedule?.steps?.firstOrNull { it.stepIndex == item.stepIndex }?.intervalHours ?: 24.0,
            dueLabel = if (overdue) "Overdue $clock" else "Due $clock",
            scheduledEpochSec = item.scheduledEpochSec,
            slot = item,
        )
    }
}

/**
 * What the core says was logged by hand beside a due or missed dose, as one line: `Logged by hand: 2.5 mg at 08:00`. A dose
 * of another day than [day] has its date. [nameOf] gives the compound's name where the line is not beside one compound.
 * Null when nothing was logged.
 */
internal fun loggedByHandLine(
    doses: List<LoggedByHandDto>, day: LocalDate, zone: ZoneId, nameOf: (LoggedByHandDto) -> String? = { null },
): String? {
    if (doses.isEmpty()) return null
    return "Logged by hand: " + doses.distinctBy { it.doseId }.joinToString(" · ") { dose ->
        val amount = GooseFormatter.amount(dose.amount, dose.unit?.let { DoseUnit.valueOf(it.name) })
        val what = nameOf(dose)?.let { GooseFormatter.dose(amount, it) } ?: amount.text
        val takenOn = logicalDay(Instant.ofEpochSecond(dose.takenAtSec).atZone(zone))
        val at = if (takenOn == day) "at ${GooseFormatter.doseTime(dose.takenAtSec, zone)}" else GooseFormatter.doseDateTime(dose.takenAtSec, zone, day)
        "$what $at"
    }
}

/** `Next in 5 days`, `Next in 3 hours`: how long until a dose that has no slot today. */
internal fun nextInWords(nextAtEpochSec: Long, nowEpochSec: Long): String {
    val hours = ceil(((nextAtEpochSec - nowEpochSec) / 3_600.0).coerceAtLeast(0.0)).toInt()
    if (hours < 24) return if (hours == 1) "Next in 1 hour" else "Next in $hours hours"
    val days = ceil((nextAtEpochSec - nowEpochSec) / 86_400.0).toInt()
    return if (days == 1) "Next in 1 day" else "Next in $days days"
}

/** `2 of 4 doses logged` for a step that waits for its doses, else null. */
internal fun CoreBiohack.ScheduleStateWire.stepProgress(): String? {
    val logged = dosesLogged ?: return null
    val needed = dosesNeeded ?: return null
    return "$logged of $needed doses logged"
}

/**
 * The vial line of a due row: the vial's name and what the dose draws from it, `Vial A · 25 U`. With more than one usable
 * vial and none picked it counts them. Null when there is no vial to speak of.
 */
internal fun PkPendingScheduleItem.vialLine(): String? =
    drawLot?.let { "${it.nameAmong(usableVials)} · ${it.drawText()}" }
        ?: if (vialChosen) "No vial" else if (needsVial) "${usableVials.size} vials" else null

/** Keep the actual U-100 draw. If there is none, show only a known debit in the lot's own unit. */
internal fun CoreBiohack.DueDoseLotWire.drawText(): String =
    u100Units?.takeIf { it.isFinite() && it > 0 }?.let { GooseFormatter.vialMeasure(it, "U").text }
        ?: if (drawAmount.isFinite() && drawAmount > 0 && unitLabel.isNotBlank()) {
            GooseFormatter.vialMeasure(drawAmount, unitLabel).text
        } else "No draw"

/** A golden fixture's vial line. Its file has scored vials and no slots, so the one usable vial is found here. */
internal fun fixtureVialLine(compoundId: String, lots: List<InventoryLotDto>): String? {
    val usable = lots.filter { it.compoundId.equals(compoundId, ignoreCase = true) && !it.isEmpty && !it.isExpired }
    return usable.singleOrNull()?.let { lot ->
        lot.u100UnitsPerDose?.takeIf { it.isFinite() && it > 0 }?.let { "${lot.label} · ${GooseFormatter.vialMeasure(it, "U").text}" }
    }
}
