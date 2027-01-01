package com.noop.data

import android.content.Context
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DueVial
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.runCatchingCancellable
import com.noop.domain.ReadContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * One day's open slots, soonest first, and the step each active schedule is in. A slot that is logged or skipped is not
 * here.
 */
/** The core's own count of the day's open doses, and when it next changes on its own. */
data class DueCounts(val due: Int = 0, val comingUp: Int = 0, val wakeAtEpochSec: Long? = null)

data class DueDay(
    val dayIso: String,
    val items: List<PkPendingScheduleItem> = emptyList(),
    val states: Map<String, CoreBiohack.ScheduleStateWire> = emptyMap(),
    /** What the core says one tap takes together: a program, a recipe, or a dose by itself. */
    val groups: List<DueGroupDto> = emptyList(),
    val counts: DueCounts = DueCounts(),
    /** When the reminder comes again, by slot key, for each of [items] that is due and snoozed. It is still due. */
    val snoozedUntil: Map<String, Long> = emptyMap(),
    /** The programs that cannot be read. A dose of theirs may be due and is not in [items], so a page says so. */
    val unreadable: List<String> = emptyList(),
)

/** Asks the core which slots the day of an instant has. The tests answer with a canned day. */
fun interface DueSource {
    suspend fun at(nowEpochSec: Long): CoreBiohack.DueGroupsResponse
}

/**
 * What is due, from the core's one schedule resolver (`biohack.dueGroups`). Today, Doses, Log dose, the widget and the
 * reminder all read it here. The step, the slot, the vial and the site are the core's. When the core cannot answer this
 * throws, and the screen says it could not read: a guess could offer the wrong dose.
 */
object DueReads {
    /** How far ahead [next] asks. A schedule with a longer gap is looked for again on the last day asked. */
    const val NEXT_DAYS = 14L

    fun source(context: Context, zone: ZoneId): DueSource {
        val dbPath = CoreBiohack.defaultDbPath(context.applicationContext ?: context)
        return DueSource { now ->
            CoreBiohack.dueGroups(
                CoreBiohack.DueGroupsArgs(dbPath, CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(now)), now),
            )
        }
    }

    suspend fun day(source: DueSource, specs: List<PkCompoundSpec>, nowEpochSec: Long): DueDay = day(source.at(nowEpochSec), specs)

    fun day(answer: CoreBiohack.DueGroupsResponse, specs: List<PkCompoundSpec>): DueDay {
        val items = answer.dueGroups.flatMap { it.items }.associateBy { it.slotKey }
        val states = answer.scheduleStates.associateBy { it.scheduleId }
        return DueDay(
            dayIso = answer.dayIso,
            items = answer.slots.map { slot ->
                val item = checkNotNull(items[slot.slotKey]) { "The core named a slot with no dose: ${slot.slotKey}" }
                val spec = specs.firstOrNull { it.id.equals(item.compoundId, ignoreCase = true) }
                val quantity = DoseQuantity(item.amount, DoseUnit.valueOf(item.unit.name))
                PkPendingScheduleItem(
                    scheduleId = item.scheduleId,
                    slotKey = item.slotKey,
                    compoundId = item.compoundId,
                    // The core has no name for a compound of the app's library that was never logged. The library has.
                    compoundName = spec?.name ?: item.compoundName,
                    doseQuantity = quantity,
                    scheduledEpochSec = slot.dueAtEpochSec,
                    stepIndex = slot.stepIndex,
                    phase = slot.phase,
                    stepLabel = item.stepLabel.ifBlank { GooseFormatter.amount(quantity.amount, quantity.unit).text },
                    route = Route.valueOf(item.route.name),
                    formulation = Formulation.valueOf(item.formulation.name),
                    halfLifeHours = spec?.halfLifeHours ?: 0.0,
                    site = item.recommendedSite,
                    drawLot = slot.drawLot,
                    usableVials = slot.usableLots.map { DueVial(it) },
                    loggedByHand = slot.loggedByHand,
                )
            }.sortedWith(compareBy({ it.scheduledEpochSec }, { it.scheduleId })),
            states = states,
            groups = answer.dueGroups,
            counts = DueCounts(answer.dueCount, answer.comingUpCount, answer.wakeAtEpochSec),
            snoozedUntil = answer.slots.mapNotNull { slot -> slot.snoozedUntilEpochSec?.let { slot.slotKey to it } }.toMap(),
            unreadable = answer.unreadable,
        )
    }

    /**
     * The first slot after the day of [nowEpochSec], asked of the core a day at a time because its answer covers one day.
     * Null when no schedule has one in the next [NEXT_DAYS] days.
     */
    suspend fun next(source: DueSource, specs: List<PkCompoundSpec>, nowEpochSec: Long, zone: ZoneId): PkPendingScheduleItem? {
        val today = ReadContext(Instant.ofEpochSecond(nowEpochSec), zone).logicalDay
        for (ahead in 1..NEXT_DAYS) {
            val found = day(source.at(noon(today.plusDays(ahead), zone)), specs)
                .items.firstOrNull { it.scheduledEpochSec > nowEpochSec }
            if (found != null) return found
        }
        return null
    }

    fun noon(day: LocalDate, zone: ZoneId): Long = day.atTime(12, 0).atZone(zone).toEpochSecond()

    /** The wearer's own due list, now. Without a schedule there is nothing to ask the core. */
    suspend fun load(context: Context, specs: List<PkCompoundSpec>, nowEpochSec: Long, zone: ZoneId): DueDay = withContext(Dispatchers.IO) {
        val emptyDay = DueDay(ReadContext(Instant.ofEpochSecond(nowEpochSec), zone).logicalDay.toString())
        val store = BiohackStoreProvider.openOrNull(context.applicationContext ?: context, "the due list")
            ?: return@withContext emptyDay
        if (store.activeSchedules().isEmpty()) return@withContext emptyDay
        val day = day(source(context, zone), specs, nowEpochSec)
        withUseFirstOnTop(day, CoreBiohack.defaultDbPath(context.applicationContext ?: context), zone, nowEpochSec)
    }

    /**
     * Where a dose has several vials, the one to use first on top: the first to expire, then the one with least left. The
     * core lists them newest first and does not send when each expires, so that is read from the vials themselves.
     */
    private suspend fun withUseFirstOnTop(day: DueDay, dbPath: String, zone: ZoneId, nowEpochSec: Long): DueDay {
        val expiry = HashMap<String, Long?>()
        day.items.filter { it.usableVials.size > 1 }.map { it.compoundId }.distinct().forEach { compoundId ->
            runCatchingCancellable {
                CoreBiohack.vialBench(dbPath, CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowEpochSec)), nowEpochSec, compoundId)
            }.getOrNull()?.lots?.forEach { expiry[it.id] = it.expiresAtEpochSec }
        }
        return day.copy(items = day.items.map { item ->
            if (item.usableVials.size < 2) item else item.copy(usableVials = useFirstOnTop(item.usableVials.map { it.copy(expiresAtEpochSec = expiry[it.lot.lotId]) }))
        })
    }

    internal fun useFirstOnTop(vials: List<DueVial>): List<DueVial> =
        vials.sortedWith(compareBy({ it.expiresAtEpochSec ?: Long.MAX_VALUE }, { it.lot.remainingAmount }))
}
