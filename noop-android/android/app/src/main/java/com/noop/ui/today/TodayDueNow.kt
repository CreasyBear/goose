package com.noop.ui.today

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.NoopApplication
import com.noop.biohack.BiohackStore
import com.noop.biohack.DueVial
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.format.GooseDoseAction
import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseVialLeft
import com.noop.biohack.format.button
import com.noop.biohack.format.canBeUsed
import com.noop.biohack.format.chooseVial
import com.noop.biohack.format.doseRow
import com.noop.biohack.format.dosesDue
import com.noop.biohack.format.dueSince
import com.noop.biohack.format.forDose
import com.noop.biohack.format.hasExpired
import com.noop.biohack.format.lastDay
import com.noop.biohack.format.programsNotRead
import com.noop.biohack.format.savedAt
import com.noop.biohack.format.savedInPart
import com.noop.biohack.format.skippedDoses
import com.noop.biohack.format.tooLittleLeft
import com.noop.biohack.format.tookDoses
import com.noop.biohack.format.tookFromButton
import com.noop.biohack.format.undoneDue
import com.noop.biohack.format.vialCanBeUsed
import com.noop.biohack.format.vialExpired
import com.noop.biohack.format.vialsHaveLeft
import com.noop.biohack.format.withUndo
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.core.takesSite
import com.noop.data.GooseStoreGateway
import com.noop.data.InventoryLotDto
import com.noop.domain.GooseSessionClocks
import com.noop.ui.GooseNoticeBoard
import com.noop.ui.biohack.CHOOSE_A_VIAL
import com.noop.ui.biohack.nameAmong
import com.noop.ui.biohack.notSavedWords
import com.noop.ui.biohack.vialNamed
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRowLine
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseVialRow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What the user chose for the doses that are due, a stack that was saved in part, and the writes of the card. The shell holds one and
 * hands it to Today and Journal, so the two never name two vials for one dose, and a write goes on when the page closes.
 *
 * A choice is for that one dose: it goes when the dose is taken or skipped, and counts no more when the vial can no longer give it.
 * [changed] tells the pages to read again.
 */
@Stable
internal class GooseDueChoices(
    private val context: Context,
    private val scope: CoroutineScope,
    private val notices: GooseNoticeBoard,
    private val changed: () -> Unit,
) {
    sealed interface Vial {
        data class Lot(val id: String) : Vial
        data object NoVial : Vial
    }

    /** The doses of one tap that were stored, while others of it were not. */
    @Immutable
    class Part(val saved: List<Dose>, val of: Int, val at: Long) {
        class Dose(val item: PkPendingScheduleItem, val doseId: String?, val vial: String?)
    }

    /**
     * The core did not draw a dose of a Take from the vial that the card named: its last day is over, or too little is counted in it. The
     * count is an estimate and the dose is what happened, so the card asks. [due], [chosen] and [said] are the Take as it was: by the time
     * of the answer the list is read again, and the vial is not among those that can be used.
     */
    @Immutable
    class FromVial(
        val due: List<TodayDueLayout.Due>, val chosen: Map<String, Vial>, val said: Set<String>, val about: TodayDueLayout.Due, val vial: DueVial,
        val isExpired: Boolean,
    ) {
        val name: String get() = vial.lot.nameAmong(about.item.usableVials)
    }

    var vials by mutableStateOf(emptyMap<String, Vial>())
        private set
    var part by mutableStateOf<Part?>(null)
        private set

    /** A tap that is being stored. */
    var working by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
        private set

    /** What a Take waits for. Nothing of it is stored yet. */
    var asked by mutableStateOf<FromVial?>(null)
        private set

    /** Slots a tap here has settled, until the list is read again without them. */
    var settled by mutableStateOf(emptySet<String>())
        private set

    private val mutex = Mutex()
    private val admission = NoopApplication.writerAdmissionOrNull(context)
    private var writes = TodayDoseWriteState()

    fun choose(slotKey: String, vial: Vial) {
        vials = vials + (slotKey to vial)
    }

    /** The due list was read: these slots are in it. */
    fun wasRead(slotKeys: Set<String>) {
        settled = settled intersect slotKeys
        // One of its doses was taken or skipped somewhere else.
        if (asked?.due?.any { it.id !in slotKeys } == true) asked = null
        // The rest of a stack that was half saved is taken, skipped or over: there is nothing left to say.
        if (part != null && (slotKeys - settled).isEmpty()) part = null
    }

    /** Stores the whole card in one write, drawing from the vials it named and from no other. */
    fun take(due: List<TodayDueLayout.Due>, zone: ZoneId) {
        if (due.any { TodayDueLayout.needsVial(it, vials[it.id]) }) return
        store(due, vials, zone, said = emptySet())
    }

    /** "I already took this dose from Vial A": the same Take again, with the user's word for that dose. */
    fun tookFromVial(zone: ZoneId) {
        val asked = asked ?: return
        store(asked.due, asked.chosen, zone, asked.said + asked.about.id)
    }

    /** The doses stay due as they were. */
    fun leaveVial() {
        if (!working) asked = null
    }

    private fun store(due: List<TodayDueLayout.Due>, chosen: Map<String, Vial>, zone: ZoneId, said: Set<String>) {
        val items = due.map { it.item.drawnFrom(TodayDueLayout.vial(it, chosen[it.id])) }
        run {
            val now = GooseSessionClocks.current().nowSec()
            val outcome = write { state, store, generation ->
                TodayDoseWriteController.confirmScheduleStack(
                    state, items, streamStickySlotKey = null, storeProvider = store, nowEpochSec = now, writerAdmission = admission,
                    expectedGeneration = generation, takenFromVial = said,
                )
            }
            asked = (outcome as? TodayDoseWriteOutcome.Failed)?.refusal?.let { TodayDueLayout.fromVial(it, due, chosen, said) }
            if (asked != null) return@run null
            if (!outcome.committed) return@run outcome.failureMessage ?: "Not saved"
            val saved = outcome.state.loggedDue
            settle(saved)
            if (saved.size < items.size) {
                part = Part(
                    saved.map { Part.Dose(it, outcome.state.committedDoseIdsBySlot[it.slotKey], it.drawLot?.lotId?.let(it::vialNamed)) },
                    of = items.size, at = now,
                )
                return@run null
            }
            part = null
            notices.show(
                title = GooseFormatter.tookDoses(items.size, now, zone), detail = GooseFormatter.withUndo(listOfNotNull(left(items, zone))),
            ) { undo(saved) }
            null
        }
    }

    /** Takes back the doses of a stack that were saved. The whole stack is then due again. */
    fun takeBack(part: Part) = run {
        undo(part.saved.map { it.item }).also { if (it == null) this.part = null }
    }

    fun skip(due: List<TodayDueLayout.Due>) {
        val items = due.map { it.item }
        run {
            for (item in items) {
                val outcome = write { state, store, generation ->
                    TodayDoseWriteController.skipScheduleItem(state, item, store, writerAdmission = admission, expectedGeneration = generation)
                }
                if (!outcome.committed) return@run outcome.failureMessage ?: "Not skipped"
                settle(listOf(item))
            }
            notices.show(
                title = GooseFormatter.skippedDoses(items.size),
                detail = GooseFormatter.withUndo(listOf("Nothing was logged and no vial changed")),
            ) { undoSkip(items) }
            null
        }
    }

    /** One write at a time. [act] gives the words for one that did not work. */
    private fun run(act: suspend () -> String?) {
        if (working) return
        working = true
        problem = null
        scope.launch {
            try {
                problem = act()
            } finally {
                working = false
            }
        }
    }

    private suspend fun write(
        operation: suspend (TodayDoseWriteState, suspend () -> BiohackStore, Long?) -> TodayDoseWriteOutcome,
    ): TodayDoseWriteOutcome = mutex.withLock {
        val generation = admission?.currentGeneration()
        val store: suspend () -> BiohackStore = { withContext(Dispatchers.IO) { GooseStoreGateway.biohackStoreOrShut(context) } }
        // Whatever becomes of the page, a write that has begun ends, and what it did is known.
        val outcome = withContext(NonCancellable) {
            runCatchingCancellable { operation(writes, store, generation) }.getOrElse { error ->
                val words = notSavedWords(error)
                TodayDoseWriteOutcome.Failed(writes.copy(lastError = words), words)
            }
        }
        if (outcome.committed) {
            writes = outcome.state
            CoreReaderState.noteDoseJournalChanged()
            changed()
        }
        outcome
    }

    private fun settle(items: List<PkPendingScheduleItem>) {
        val slots = items.map { it.slotKey }.toSet()
        settled = settled + slots
        vials = vials - slots
    }

    private suspend fun undo(items: List<PkPendingScheduleItem>): String? {
        val outcome = write { state, store, generation ->
            TodayDoseWriteController.undoReceipt(state, undoLogged = items, undoSkipped = null, storeProvider = store, writerAdmission = admission, expectedGeneration = generation)
        }
        if (!outcome.committed) return outcome.failureMessage ?: "Not undone"
        dueAgain(items)
        return null
    }

    private suspend fun undoSkip(items: List<PkPendingScheduleItem>): String? {
        for (item in items) {
            val outcome = write { state, store, generation ->
                TodayDoseWriteController.undoReceipt(state, undoLogged = emptyList(), undoSkipped = item, storeProvider = store, writerAdmission = admission, expectedGeneration = generation)
            }
            if (!outcome.committed) return outcome.failureMessage ?: "Not undone"
        }
        dueAgain(items)
        return null
    }

    private fun dueAgain(items: List<PkPendingScheduleItem>) {
        settled = settled - items.map { it.slotKey }.toSet()
        notices.show(title = GooseFormatter.undoneDue(items.map { TodayDueLayout.Due(it, null).words }))
    }

    /** `Vial A has 9.5 mg left`, by the core's count after the write. Each vial once, in the order of the card. */
    private suspend fun left(items: List<PkPendingScheduleItem>, zone: ZoneId): String? {
        val drawn = items.mapNotNull { item -> item.drawLot?.let { it.lotId to (item.vialNamed(it.lotId) ?: it.label) } }.distinctBy { it.first }
        if (drawn.isEmpty()) return null
        val lots = runCatchingCancellable { TodayDueLayout.lots(context, zone) }.getOrNull() ?: return null
        val left = drawn.mapNotNull { (id, name) ->
            val lot = lots.firstOrNull { it.id == id } ?: return@mapNotNull null
            DoseUnit.fromCode(lot.unitLabel)?.let { GooseVialLeft(name, lot.remainingAmount, it) }
        }
        return if (left.isEmpty()) null else GooseFormatter.vialsHaveLeft(left)
    }
}

/** The shell's one [GooseDueChoices]. Null only where there is no shell, as in a preview. */
internal val LocalGooseDueChoices = compositionLocalOf<GooseDueChoices?> { null }

/** The due doses of a day as the core lists them, each with the vials that can give it. */
internal object TodayDueLayout {
    @Immutable
    data class Due(val item: PkPendingScheduleItem, val snoozedUntil: Long?) {
        val id: String get() = item.slotKey
        val name: String get() = item.compoundName
        val isInjected: Boolean get() = item.route.takesSite || item.route == Route.IV_BOLUS
        val amount: GooseReadout get() = GooseFormatter.amount(item.doseQuantity.amount, item.doseQuantity.unit)

        /** The dose as a sentence names it: `250 µg BPC-157`. */
        val words: String get() = GooseFormatter.dose(amount, name)
    }

    /** What is due by now, the earliest first. A dose set for the evening is not in it, and a snoozed one is. */
    fun due(items: List<PkPendingScheduleItem>, snoozes: Map<String, Long>, now: Long, settled: Set<String> = emptySet()): List<Due> =
        items.filter { it.phase != CoreBiohack.DueSlotPhase.COMING_UP && it.slotKey !in settled }.distinctBy { it.slotKey }
            .sortedWith(compareBy({ it.scheduledEpochSec }, { it.compoundName }))
            .map { item -> Due(item, snoozes[item.slotKey]?.takeIf { it > now }) }

    /**
     * The vial that a Take draws from: the only one that can, or the one the user chose. Null when there is none, when the user chose
     * none, and while the choice is open.
     */
    fun vial(due: Due, chosen: GooseDueChoices.Vial?): DueVial? {
        if (chosen == GooseDueChoices.Vial.NoVial) return null
        val picked = (chosen as? GooseDueChoices.Vial.Lot)?.let { lot -> due.item.usableVials.firstOrNull { it.lot.lotId == lot.id } }
        return picked ?: due.item.drawLot?.let { lot -> due.item.usableVials.firstOrNull { it.lot.lotId == lot.lotId } ?: DueVial(lot) }
    }

    /** Several vials can give it and the user has not said which. Take is off until then. */
    fun needsVial(due: Due, chosen: GooseDueChoices.Vial?): Boolean =
        chosen != GooseDueChoices.Vial.NoVial && due.item.usableVials.size > 1 && vial(due, chosen) == null

    /**
     * What to ask when the core refused one of [due]: null when its reason is not one that a yes to "Was it taken from this vial?" answers.
     * [said] has the slots with a yes already. The core names those two reasons (Swift `DoseRefusal.Reason.asksIfTaken`) and no others.
     */
    fun fromVial(
        refusal: CoreBiohack.DoseRefusalWire, due: List<Due>, chosen: Map<String, GooseDueChoices.Vial>, said: Set<String>,
    ): GooseDueChoices.FromVial? {
        val isExpired = refusal.reason == "expiredLot"
        if (!isExpired && refusal.reason != "lotTooSmall") return null
        val about = due.firstOrNull { one ->
            one.id !in said && vial(one, chosen[one.id])?.lot?.lotId == refusal.lotId &&
                refusal.compoundId?.let { TodayLevels.canonical(it) == TodayLevels.canonical(one.item.compoundId) } != false
        } ?: return null
        return GooseDueChoices.FromVial(due, chosen, said, about, vial(about, chosen[about.id]) ?: return null, isExpired)
    }

    /**
     * A vial and what to draw from it. Units never stand here without their vial and its strength. The core sends the draw in units of a
     * U-100 syringe, of which 100 are 1 mL.
     */
    fun draw(vial: DueVial, among: List<DueVial>): GooseDraw = GooseFormatter.vialDraw(
        units = vial.lot.u100Units, milliliters = vial.lot.u100Units?.div(100), vial = vial.lot.nameAmong(among),
        strength = vial.lot.strength?.perMl, strengthUnit = vial.lot.strength?.let { DoseUnit.valueOf(it.unit.name) } ?: DoseUnit.MG,
    )

    /** Every vial, as the core counts it now. */
    suspend fun lots(context: Context, zone: ZoneId): List<InventoryLotDto> {
        val now = GooseSessionClocks.current().nowSec()
        return CoreBiohack.vialLots(
            CoreBiohack.VialLotsArgs(
                dbPath = CoreBiohack.defaultDbPath(context.applicationContext), nowEpochSec = now,
                zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(now)),
            ),
        ).lots
    }
}

/** The due card as a value: what stands in each of its places. Today and Journal draw the same one. */
@Immutable
internal class TodayDueCard(
    val title: String,
    /** With a middle mark: overdue, and true of every dose here. */
    val status: String?,
    val lines: List<String>,
    val rows: List<Row>,
    /** What Take will save, or what it waits for. */
    val saved: String,
    val skip: String,
    val take: String,
    val canTake: Boolean,
) {
    @Immutable
    class Row(
        val id: String,
        val name: String,
        val mark: GooseMark,
        /** `0.25 mg, subcutaneous`, or `Saved 22:36, 0.25 mg from Vial A`. */
        val detail: String,
        /** The part of [detail] in primary. */
        val amount: GooseReadout? = null,
        /** Since when, where the doses differ in that. */
        val since: String? = null,
        /** What was logged by hand of the same compound today. It is seen before the tap. */
        val byHand: String? = null,
        val vial: Vial? = null,
        val problem: String? = null,
        val isSaved: Boolean = false,
    )

    /** [draw] is null while the user has to choose. [reason]: why there is none. */
    @Immutable
    data class Vial(val draw: GooseDraw?, val canBeUsed: Int, val reason: String? = null)

    companion object {
        const val NOT_SAVED = "Not saved. The phone could not write it"

        /** Null when no dose is due. [lots] names a vial that has expired. */
        fun make(
            due: List<TodayDueLayout.Due>, choices: Map<String, GooseDueChoices.Vial>, part: GooseDueChoices.Part?, lots: List<InventoryLotDto>,
            now: Long, today: LocalDate, zone: ZoneId, mark: (String) -> GooseMark,
        ): TodayDueCard? {
            if (due.isEmpty()) return null
            fun isOverdue(one: TodayDueLayout.Due) = one.item.phase == CoreBiohack.DueSlotPhase.OVERDUE
            fun since(one: TodayDueLayout.Due): String = one.snoozedUntil?.let { GooseFormatter.doseSnoozed(one.item.scheduledEpochSec, it, zone) }
                ?: GooseFormatter.dueSince(one.item.scheduledEpochSec, zone, isOverdue(one))
            // One line speaks for all only when it is true of each of them.
            val common = due.first().takeIf { part == null && due.map(::since).toSet().size == 1 }
            val isStatus = common != null && isOverdue(common) && common.snoozedUntil == null

            val waiting = due.filter { TodayDueLayout.needsVial(it, choices[it.id]) }
            val open = due.map { one ->
                Row(
                    id = one.id, name = one.name, mark = mark(one.item.compoundId), detail = GooseFormatter.doseRow(one.amount, one.item.route),
                    amount = one.amount, since = if (common == null && part == null) since(one) else null,
                    byHand = loggedByHandLine(one.item.loggedByHand, today, zone),
                    vial = if (one.isInjected) vial(one, choices[one.id], lots, today) else null,
                    problem = if (part == null) null else NOT_SAVED,
                )
            }
            val stored = part?.saved.orEmpty().map { dose ->
                val one = TodayDueLayout.Due(dose.item, null)
                Row(
                    id = one.id, name = one.name, mark = mark(dose.item.compoundId),
                    detail = GooseFormatter.savedAt(part?.at ?: now, one.amount, dose.vial, zone), isSaved = true,
                )
            }
            val siteMissing = due.any { it.item.route.takesSite }
            val single = due.singleOrNull()
            return TodayDueCard(
                title = part?.let { GooseFormatter.savedInPart(it.saved.size, it.of) } ?: GooseFormatter.dosesDue(due.size),
                status = common?.takeIf { isStatus }?.let(::since),
                lines = if (common == null || isStatus) emptyList() else listOf(since(common)),
                rows = stored + open,
                saved = when {
                    waiting.isNotEmpty() -> GooseFormatter.chooseVial(waiting.map { it.name }, due.size)
                    part != null && single != null -> GooseFormatter.takeLine(single.amount, single.name, now, zone, siteMissing)
                    else -> GooseFormatter.takeLine(due.size, now, zone, siteMissing)
                },
                skip = when {
                    part != null -> GooseFormatter.button(GooseDoseAction.Undo, part.saved.size)
                    single != null -> "Skip"
                    else -> GooseFormatter.button(GooseDoseAction.Skip, due.size)
                },
                take = when {
                    waiting.isNotEmpty() -> CHOOSE_A_VIAL
                    single != null -> GooseFormatter.button(GooseDoseAction.Take, single.amount)
                    else -> GooseFormatter.button(GooseDoseAction.Take, due.size)
                },
                canTake = waiting.isEmpty(),
            )
        }

        private fun vial(due: TodayDueLayout.Due, chosen: GooseDueChoices.Vial?, lots: List<InventoryLotDto>, today: LocalDate): Vial {
            val usable = due.item.usableVials
            TodayDueLayout.vial(due, chosen)?.let { return Vial(TodayDueLayout.draw(it, usable), maxOf(usable.size, 1)) }
            val none = GooseFormatter.draw(units = null, milliliters = null, vial = null, strength = null)
            if (chosen == GooseDueChoices.Vial.NoVial && usable.isNotEmpty()) {
                val reason = if (usable.size == 1) GooseFormatter.vialCanBeUsed(usable.single().lot.nameAmong(usable)) else GooseFormatter.canBeUsed(usable.size)
                return Vial(none, usable.size, reason)
            }
            if (usable.isNotEmpty()) return Vial(null, usable.size)
            // The core says which vials have expired.
            val id = TodayLevels.canonical(due.item.compoundId)
            val expired = lots.lastOrNull { it.isExpired && TodayLevels.canonical(it.compoundId) == id }
            val reason = expired?.lastDayIso?.let { GooseFormatter.vialExpired(expired.label, LocalDate.parse(it), today) }
            return Vial(none, 0, reason)
        }
    }
}

/**
 * What is due now, on Today and in Journal: one card, or nothing at all. It takes, skips and takes back. What happened is said by the
 * shell's notice. The twin of `TodayDueNow.swift`. Not here: "Was this the dose that was due?", which needs the near dose from the core's
 * due list.
 *
 * [open] opens a due dose on the Log sheet, where its site, its amount and its time can be set, and [openSaved] one that is stored. With
 * [programsNotRead] above 0 the list may be short, and a line says so, also when nothing is due.
 */
@Composable
internal fun TodayDueNow(
    due: List<TodayDueLayout.Due>,
    choices: GooseDueChoices,
    lots: List<InventoryLotDto>,
    now: Long,
    today: LocalDate,
    zone: ZoneId,
    mark: (String) -> GooseMark,
    open: (PkPendingScheduleItem) -> Unit,
    openSaved: (String) -> Unit,
    modifier: Modifier = Modifier,
    programsNotRead: Int = 0,
) {
    var choosing by remember { mutableStateOf<String?>(null) }
    val part = choices.part
    val card = TodayDueCard.make(due, choices.vials, part, lots, now, today, zone, mark)
    if (card == null) {
        TodayProgramsNotRead(programsNotRead)
        return
    }
    val isBusy = choices.working
    val fromVial = choices.asked?.takeIf { question -> due.any { it.id == question.about.id } }
    Column(modifier.fillMaxWidth().testTag("today.due")) {
        if (fromVial != null) TodayFromVial(
            fromVial, lots, now, today, zone, mark(fromVial.about.item.compoundId), isBusy, took = { choices.tookFromVial(zone) },
            another = {
                choices.leaveVial()
                choosing = fromVial.about.id
            },
        ) else GooseCard(
            title = card.title, status = card.status, lines = card.lines, saved = listOf(card.saved), working = isBusy,
            buttons = listOf(
                GooseSheetButton(
                    GooseAction(card.skip, enabled = !isBusy) { if (part != null) choices.takeBack(part) else choices.skip(due) },
                    GooseButtonKind.Secondary,
                ),
                GooseSheetButton(GooseAction(card.take, enabled = card.canTake && !isBusy) { choices.take(due, zone) }, GooseButtonKind.Main),
            ),
            rows = {
                card.rows.forEachIndexed { index, row ->
                    val one = due.firstOrNull { it.id == row.id }
                    if (index > 0) GooseRowLine(inSheet = true)
                    GooseListRow(
                        title = row.name, kind = GooseRowKind.Link(), detail = row.detail, detailAmount = row.amount, note = row.since,
                        mark = row.mark, inSheet = true, problem = row.problem,
                        open = {
                            if (one != null) open(one.item) else part?.saved?.firstOrNull { it.item.slotKey == row.id }?.doseId?.let(openSaved)
                        },
                    )
                    if (row.byHand != null) {
                        GooseText(row.byHand, GooseType.Detail, Modifier.padding(start = GooseSpacing.S16, bottom = GooseSpacing.S8))
                    }
                    if (row.vial != null) {
                        GooseVialRow(
                            draw = row.vial.draw, canBeUsed = row.vial.canBeUsed, reason = row.vial.reason,
                            open = { if (!isBusy) choosing = row.id }, modifier = Modifier.padding(start = GooseSpacing.S16),
                        )
                    }
                }
            },
        )
        choices.problem?.let { GooseProblemLine(it, Modifier.padding(top = GooseSpacing.S8)) }
        TodayProgramsNotRead(programsNotRead, Modifier.padding(top = GooseSpacing.S8))
    }
    val asked = due.firstOrNull { it.id == choosing }
    LaunchedEffect(asked == null) { if (asked == null) choosing = null }
    if (asked != null) {
        TodayVialSheet(
            asked, choices.vials[asked.id], mark(asked.item.compoundId),
            choose = {
                choices.choose(asked.id, it)
                choosing = null
            },
            close = { choosing = null },
        )
    }
}

/** "Was it taken from this vial?", in the due card's place. Nothing of the Take is stored, and both ways on leave the doses due until then. */
@Composable
private fun TodayFromVial(
    asked: GooseDueChoices.FromVial, lots: List<InventoryLotDto>, now: Long, today: LocalDate, zone: ZoneId, mark: GooseMark, isBusy: Boolean,
    took: () -> Unit, another: () -> Unit,
) {
    val lastDay = lots.firstOrNull { it.id == asked.vial.lot.lotId }?.lastDayIso?.let(LocalDate::parse)?.takeIf { asked.isExpired }
    val siteMissing = asked.due.any { it.item.route.takesSite }
    GooseCard(
        title = if (asked.isExpired) GooseFormatter.hasExpired(asked.name) else GooseFormatter.tooLittleLeft(asked.name),
        lines = listOfNotNull(lastDay?.let { "${GooseFormatter.lastDay(it, today)}." }, "Nothing is saved yet."),
        // What the yes saves: the whole Take, as the card had it.
        saved = listOf(
            asked.due.singleOrNull()?.let { GooseFormatter.takeLine(it.amount, it.name, now, zone, siteMissing) }
                ?: GooseFormatter.takeLine(asked.due.size, now, zone, siteMissing),
        ),
        working = isBusy,
        buttons = listOf(
            GooseSheetButton(GooseAction(GooseFormatter.tookFromButton(asked.name), enabled = !isBusy, run = took), GooseButtonKind.Secondary),
            GooseSheetButton(GooseAction("Choose another vial", enabled = !isBusy, run = another), GooseButtonKind.Main),
        ),
        modifier = Modifier.testTag("today.due.fromVial"),
        rows = {
            GooseListRow(
                title = asked.about.name, kind = GooseRowKind.Fact(), mark = mark, inSheet = true,
                detail = GooseFormatter.doseRow(asked.about.amount, asked.about.item.route), detailAmount = asked.about.amount,
            )
        },
    )
}

/** A program that cannot be read may have a dose that is due. Nothing while each was read. */
@Composable
internal fun TodayProgramsNotRead(count: Int, modifier: Modifier = Modifier) {
    GooseFormatter.programsNotRead(count)?.let { GooseProblemLine(it, modifier.testTag("today.programsNotRead")) }
}

/** The Vial pane from a due card: one tap chooses and closes it. Closing it changes nothing. */
@Composable
private fun TodayVialSheet(
    due: TodayDueLayout.Due, chosen: GooseDueChoices.Vial?, mark: GooseMark, choose: (GooseDueChoices.Vial) -> Unit, close: () -> Unit,
) {
    val current = TodayDueLayout.vial(due, chosen)?.lot?.lotId
    val usable = due.item.usableVials
    GooseSheet(
        title = "Vial", dismiss = close, footer = {}, paneLine = GooseFormatter.forDose(due.amount, due.name), paneMark = mark,
        modifier = Modifier.testTag("screen.dueVial"),
    ) {
        GooseRows(inSheet = true) {
            for (vial in usable) {
                val draw = TodayDueLayout.draw(vial, usable)
                GooseListRow(
                    title = draw.vial, kind = GooseRowKind.Pick(vial.lot.lotId == current),
                    detail = draw.detail, inSheet = true,
                    open = { choose(GooseDueChoices.Vial.Lot(vial.lot.lotId)) },
                )
            }
            GooseListRow(
                title = "No vial", kind = GooseRowKind.Pick(chosen == GooseDueChoices.Vial.NoVial || usable.isEmpty()),
                detail = "No draw is shown and no vial goes down", inSheet = true, open = { choose(GooseDueChoices.Vial.NoVial) },
            )
        }
    }
}
