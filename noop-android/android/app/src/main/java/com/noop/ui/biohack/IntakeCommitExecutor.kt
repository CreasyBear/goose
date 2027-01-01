package com.noop.ui.biohack

import com.noop.food.FoodEditRecoveryCore
import com.noop.food.removeMeals
import com.noop.core.CoreFood
import com.noop.biohack.orSay
import com.noop.biohack.sayUnless
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseDockSize
import com.noop.ui.designsystem.components.GooseNotice
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreValidation
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.StackRecipe
import com.noop.biohack.StackUndoOutcome
import com.noop.biohack.StackUndoStatus
import com.noop.biohack.whyNotUndone
import com.noop.biohack.pk.DoseSourceKind
import com.noop.core.CoreBiohack
import com.noop.core.CoreBiohackException
import com.noop.core.CoreGooseWire
import com.noop.domain.GooseSessionClocks
import com.noop.core.runCatchingCancellable
import com.noop.data.JournalFoodCartLine
import com.noop.data.JournalFoodEdit
import com.noop.data.JournalFoodEntry
import com.noop.data.JournalFoodReversal
import com.noop.data.JournalStore
import com.noop.ui.capture.CaptureReversal
import com.noop.ui.capture.CaptureSaveFailure
import com.noop.ui.designsystem.rememberUndoTouchGuard
import com.noop.ui.capture.stackRecipe
import com.noop.ui.presenter.doseWhenWire
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Measured foods already include the count in totalGrams. A portion needs its own count. */
internal fun StagedIntakeItem.Food.toCartLine(): JournalFoodCartLine {
    val selected = requireNotNull(item)
    return JournalFoodCartLine(
        selected, totalGrams, if (count == 1) portionLabel else null, origin,
        portions = if (selected.portionTotals != null) count else 1,
    )
}

/** Pure JVM testable storage adapter over [CoreFood] and [FoodHealthConnect]. */
interface IntakeFoodBackend {
    fun logCart(lines: List<JournalFoodCartLine>, atEpochSec: Long, mealSlot: String?, origin: String): List<JournalFoodEntry>
    fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String): List<JournalFoodEntry>
    /** Removes meals, and with them the doses they gave. */
    fun deleteEntries(ids: List<String>): CoreFood.Removed
    /** The Undo of one save, its meals and typed [doses] together. It is no removal: nothing offers them again. */
    fun takeBack(ids: List<String>, doses: List<String>): CoreFood.TakenBack
    fun editEntry(id: String, grams: Double?, atEpochSec: Long?, mealSlot: String?, changeMeal: Boolean): JournalFoodEdit? = null
    fun revertEdit(expected: String, previous: String, recovering: Boolean): JournalFoodReversal? = null
    fun entriesForDay(dayKey: String): List<JournalFoodEntry>
    suspend fun onEntriesWritten(entries: List<JournalFoodEntry>) {}
    suspend fun onEntriesDeleted(entries: List<JournalFoodEntry>) {}
    suspend fun onEntryReplaced(old: JournalFoodEntry, new: JournalFoodEntry) {}
    suspend fun mirrorEdit(edit: JournalFoodEdit): JournalFoodEdit {
        onEntryReplaced(edit.previous, edit.updated)
        return edit
    }
}

interface RecoverableIntakeFoodBackend : IntakeFoodBackend {
    fun snapshotEntries(ids: List<String>): String
    fun restoreEntries(snapshot: String): List<JournalFoodEntry>
}

class CoreFoodIntakeBackend(private val context: Context) : RecoverableIntakeFoodBackend {
    override fun snapshotEntries(ids: List<String>): String = JournalStore.snapshotFoodEntriesBlocking(ids)
    override fun restoreEntries(snapshot: String): List<JournalFoodEntry> = JournalStore.restoreFoodEntriesBlocking(snapshot)
    override fun logCart(lines: List<JournalFoodCartLine>, atEpochSec: Long, mealSlot: String?, origin: String): List<JournalFoodEntry> =
        JournalStore.logFoodCartBlocking(lines, atEpochSec, mealSlot, origin = origin)
    override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String): List<JournalFoodEntry> =
        JournalStore.logFoodQuickBlocking(name = name, kcal = kcal, proteinG = proteinG, carbsG = carbsG, fatG = fatG, atEpochSec = atEpochSec, mealSlot = mealSlot, origin = origin)
    override fun deleteEntries(ids: List<String>): CoreFood.Removed =
        if (ids.isEmpty()) CoreFood.Removed(emptyList(), null, withDoses = false) else JournalStore.deleteFoodEntriesBlocking(ids)
    override fun takeBack(ids: List<String>, doses: List<String>): CoreFood.TakenBack = JournalStore.takeBackFoodEntriesBlocking(ids, doses)
    override fun editEntry(id: String, grams: Double?, atEpochSec: Long?, mealSlot: String?, changeMeal: Boolean): JournalFoodEdit? =
        JournalStore.editFoodEntryBlocking(id = id, grams = grams, atEpoch = atEpochSec, meal = mealSlot, changeMeal = changeMeal)
    override fun revertEdit(expected: String, previous: String, recovering: Boolean): JournalFoodReversal? =
        JournalStore.revertFoodEditBlocking(expected, previous, recovering)
    override fun entriesForDay(dayKey: String): List<JournalFoodEntry> =
        JournalStore.readFoodDayBlocking(dayKey).orSay { "Could not read the saved meal." }.meals.flatMap { it.entries }
    override suspend fun onEntriesWritten(entries: List<JournalFoodEntry>) {
        JournalStore.applyFoodHealthConnectWroteBlocking(context, entries)
    }
    override suspend fun onEntriesDeleted(entries: List<JournalFoodEntry>) {
        JournalStore.applyFoodHealthConnectRemovedBlocking(context, entries)
    }
    override suspend fun onEntryReplaced(old: JournalFoodEntry, new: JournalFoodEntry) {
        JournalStore.applyFoodHealthConnectReplacedBlocking(context, old = old, new = new)
    }
    override suspend fun mirrorEdit(edit: JournalFoodEdit): JournalFoodEdit {
        onEntryReplaced(edit.previous, edit.updated)
        return JournalStore.versionAfterMirrorBlocking(edit)
    }
}

/** Atomic transactional commit & dual-clock Undo rollback engine (5s monotonic toast vs `[0, 900_000) ms` persisted grace). */
object IntakeCommitExecutor {
    /** In-app toast display timeout — strictly monotonic clock (`uptimeMs`). */
    const val UNDO_WINDOW_MS: Long = 5_000L

    /** Durable backend Undo grace window `[0, 900_000) ms` measured from persisted `commitUtcMs`. */
    const val BACKEND_UNDO_GRACE_MS: Long = 900_000L

    /** Maps every authoritative [StackUndoStatus] explicitly (NEVER infers `ALREADY_UNDONE` from count `0`). */
    fun mapStackUndoOutcome(outcome: StackUndoOutcome, zone: ZoneId = GooseSessionClocks.current().zone): IntakeUndoResult = when (outcome.status) {
        StackUndoStatus.UNDONE -> IntakeUndoResult.Undone(
            deletedDoseCount = outcome.removedCount,
            deletedFoodCount = 0,
            restoredInventoryCount = 0,
        )
        StackUndoStatus.EXPIRED -> IntakeUndoResult.WindowExpired
        StackUndoStatus.ALREADY_UNDONE -> IntakeUndoResult.AlreadyUndone
        StackUndoStatus.OWNERSHIP_MISMATCH ->
            IntakeUndoResult.Failed("Undo refused: ownership mismatch (${StackUndoStatus.OWNERSHIP_MISMATCH.name}).")
        StackUndoStatus.STALE_GENERATION ->
            IntakeUndoResult.Failed("Undo refused: store generation changed (${StackUndoStatus.STALE_GENERATION.name}).")
        StackUndoStatus.CORRUPT_OR_MISSING_RECEIPT ->
            IntakeUndoResult.Failed("Undo refused: missing or corrupt receipt (${StackUndoStatus.CORRUPT_OR_MISSING_RECEIPT.name}).")
        StackUndoStatus.CHANGED_SINCE ->
            IntakeUndoResult.Failed(outcome.whyNotUndone(zone) ?: "Not undone. This dose was changed since.", isChangedSince = true)
    }

    /** Executes authoritative millisecond Undo via Swift `biohack.undoStackBatch` with its explicit statuses. */
    suspend fun undoStackBatchAuthoritative(
        dbPath: String,
        stackCaptureId: String,
        zone: ZoneId = GooseSessionClocks.current().zone,
        operationId: String? = null,
        committedAtMs: Long? = null,
        expectedGeneration: Long? = null,
        nowUtcMs: Long = GooseSessionClocks.current().nowMs(),
    ): StackUndoOutcome {
        val zoneWire = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochMilli(nowUtcMs))
        return CoreBiohack.undoStackBatch(
            dbPath = dbPath,
            zone = zoneWire,
            stackCaptureId = stackCaptureId,
            operationId = operationId,
            committedAtMs = committedAtMs,
            expectedGeneration = expectedGeneration,
            nowMs = nowUtcMs,
        )
    }

    private suspend fun <T> runLiveMutationAdmitted(
        biohackStore: BiohackStore,
        foodBackend: IntakeFoodBackend,
        block: suspend () -> T,
    ): T {
        // Fail closed on explicit READ_ONLY store handles regardless of caller path.
        if (JournalStore.isReadOnlyBiohackStore(biohackStore)) {
            throw IllegalStateException("Live intake mutation blocked on READ_ONLY store handle.")
        }
        val touchesLiveStore = JournalStore.isLiveBiohackStore(biohackStore) || foodBackend is CoreFoodIntakeBackend
        if (!touchesLiveStore) return block()
        val ctx = JournalStore.liveBiohackStoreOwnerContext(biohackStore) ?: NoopApplication.instanceOrNull()
        val admission = ctx?.let { NoopApplication.writerAdmissionOrNull(it) } ?: return block()
        if (admission.isSampleMode) {
            throw IllegalStateException("Live intake mutation blocked while Sample Mode is active.")
        }
        if (admission.hasActiveAdmissionLease(kotlin.coroutines.coroutineContext)) {
            return block()
        }
        return when (val result = admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { block() }) {
            is ProcessWriterAdmission.AdmissionResult.Executed -> result.value
            is ProcessWriterAdmission.AdmissionResult.RejectedSampleMode ->
                throw IllegalStateException("Live intake mutation blocked while Sample Mode is active.")
            is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration ->
                throw IllegalStateException("Live intake mutation rejected because store generation changed.")
            is ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry ->
                throw IllegalStateException("Live intake mutation rejected due to nested writer lease (${result.outerKind}).")
        }
    }

    suspend fun commit(
        items: List<StagedIntakeItem>,
        takenAtEpochSec: Long,
        dayKey: String,
        mealSlot: String?,
        biohackStore: BiohackStore,
        foodBackend: IntakeFoodBackend,
        zone: ZoneId = GooseSessionClocks.current().zone,
        nowEpochMs: Long? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        namedStack: String? = null,
        replay: Boolean = false,
        groupDoses: Boolean = false,
    ): UndoableCommitReceipt {
        require(items.isNotEmpty()) { "Cannot commit an empty staging tray" }

        val receipt = withContext(ioDispatcher + GooseSessionClocks.element()) {
            runLiveMutationAdmitted(biohackStore, foodBackend) {
            val committedAtMs = nowEpochMs ?: GooseSessionClocks.current().nowMs()
            val doseItems = items.filterIsInstance<StagedIntakeItem.Dose>()
            val alreadySaved = HashSet<String>()
            // A dose that was saved under the tray's own id: a group, or one that a build before this one stored. The core
            // names a dose of a stack otherwise, so without this an update half way through a save would store it twice.
            for (d in doseItems) {
                sayUnless(!biohackStore.doseRetired(d.occurrenceId)) { "This dose was removed." }
                if (biohackStore.getDoseById(d.occurrenceId) != null) alreadySaved += d.occurrenceId
            }
            val written = if (replay) foodBackend.entriesForDay(dayKey).filter { it.loggedAt == takenAtEpochSec }.map { it.name }.toSet() else emptySet()
            val foodItems = items.filterIsInstance<StagedIntakeItem.Food>().filterNot { f ->
                (f.item?.name ?: f.label) in written && alreadySaved.add(f.key)
            }

            val preOverridesByKey = LinkedHashMap<String, PkCompoundOverride?>()
            for (d in doseItems) {
                val key = BiohackStoreValidation.normalizeCompoundKey(d.compoundSpec.id)
                if (d.overrideHalfLifeHours != null && !preOverridesByKey.containsKey(key)) {
                    preOverridesByKey[key] = biohackStore.getCompoundOverride(key)
                }
            }

            val offset = zone.rules.getOffset(Instant.ofEpochSecond(takenAtEpochSec)).totalSeconds
            val named = namedStack?.takeIf { doseItems.isNotEmpty() && doseItems.all { it.scheduleId == null } }
                ?.let { stackRecipe(it, doseItems) }
            // Doses saved together from the tray are one group, named by what is in it when the wearer gave no name.
            val loose = doseItems.filter { it.scheduleId == null && it.stackRecipe == null && it.sourceKind == DoseSourceKind.MANUAL }
            val together = if (groupDoses && named == null && loose.size > 1) stackRecipe(unnamedStackName(loose), loose) else null
            val recipeByOccurrence = doseItems.filter { it.scheduleId == null }.mapNotNull { d ->
                (named ?: d.stackRecipe ?: together?.takeIf { d in loose })?.let { d.occurrenceId to it }
            }.toMap()
            val groups = doseItems.filter { it.occurrenceId in recipeByOccurrence }
                .groupBy { recipeByOccurrence.getValue(it.occurrenceId) }
            val accepted = (items.singleOrNull() as? StagedIntakeItem.Dose)?.takeIf { it.scheduleId == null && groups.isEmpty() }?.let {
                AcceptedDose.begin(it, takenAtEpochSec, mealSlot, dayKey, committedAtMs, biohackStore, offset, zone.id)
            }

            accepted?.savedOffer()?.let { saved ->
                // The save had happened, and the offer names what it stored.
                val stored = saved.getJSONArray("doses")
                sayUnless((0 until stored.length()).all { biohackStore.getDoseById(stored.getString(it)) != null }) { "This dose was removed." }
                return@runLiveMutationAdmitted CaptureReversal.receipt(
                    "rcpt_${doseItems.single().occurrenceId}", saved, biohackStore, foodBackend, zone, ioDispatcher,
                )
            }
            val appliedOverrides = LinkedHashMap<String, PkCompoundOverride?>()
            val insertedDoseIds = mutableListOf<String>()
            val insertedDoseCompoundKeys = LinkedHashSet<String>()
            val insertedFoodEntries = mutableListOf<JournalFoodEntry>()

            var writing: String? = null
            // The tray's ids of the doses this call stored, so that a retry after they were taken back gives them new ones.
            val storedNow = HashSet<String>()
            try {
                // Everything one tap saves goes to the core in one write, which stores all of it or none.
                val fresh = doseItems.filterNot { it.occurrenceId in alreadySaved }
                if (fresh.isNotEmpty()) {
                    val oneGroup = groups.entries.singleOrNull()?.takeIf { it.value.size == doseItems.size && it.key != together }
                    writing = oneGroup?.key?.name ?: fresh.joinToString(", ") { it.label }
                    val stored = commitStack(biohackStore, fresh, doseItems, recipeByOccurrence, takenAtEpochSec, zone, committedAtMs)
                    if (stored.isEmpty()) {
                        fresh.mapTo(alreadySaved) { it.occurrenceId }
                    } else {
                        insertedDoseIds += stored
                        fresh.mapTo(storedNow) { it.occurrenceId }
                        fresh.mapTo(insertedDoseCompoundKeys) { BiohackStoreValidation.normalizeCompoundKey(it.compoundSpec.id) }
                    }
                }
                for (d in doseItems) {
                    if (d.occurrenceId in alreadySaved) continue
                    writing = d.label
                    val compoundKey = BiohackStoreValidation.normalizeCompoundKey(d.compoundSpec.id)
                    val overrideHours = d.overrideHalfLifeHours
                    if (overrideHours != null && overrideHours.isFinite() && overrideHours > 0.0) {
                        val updated = PkCompoundOverride(d.compoundSpec.id, overrideHours, d.note.trim().ifBlank { "Personal override" }, takenAtEpochSec)
                        if (accepted == null) biohackStore.upsertCompoundOverride(updated) else {
                            preOverridesByKey[compoundKey] = accepted.previousOverride
                            biohackStore.restoreCompoundOverride(compoundKey, accepted.previousOverride, updated)
                        }
                        appliedOverrides[compoundKey] = updated
                    }
                }

                writing = foodItems.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.label }
                val stockCount = insertedDoseCompoundKeys.count { biohackStore.getInventory(it) != null }
                val cartFoods = foodItems.filter { it.item != null }
                val quickFoods = foodItems.filter { it.item == null && it.quickKcal != null }

                if (cartFoods.isNotEmpty()) {
                    val lines = cartFoods.map { it.toCartLine() }
                    val fallbackOrigin = lines.mapNotNull { it.origin }.distinct().singleOrNull() ?: "search"
                    insertedFoodEntries += foodBackend.logCart(lines, takenAtEpochSec, mealSlot, fallbackOrigin)
                }
                for (qf in quickFoods) {
                    val factor = qf.count.toDouble()
                    insertedFoodEntries += foodBackend.logQuick(
                        qf.label, (qf.quickKcal ?: 0.0) * factor, qf.quickProteinG?.let { it * factor },
                        qf.quickCarbsG?.let { it * factor }, qf.quickFatG?.let { it * factor }, takenAtEpochSec, mealSlot, qf.origin,
                    )
                }
                if (insertedFoodEntries.isNotEmpty()) foodBackend.onEntriesWritten(insertedFoodEntries)

                val wholeStack = groups.entries.singleOrNull()?.takeIf { it.value.size == items.size }
                val pinnedGeneration = JournalStore.biohackStoreGeneration(biohackStore)
                UndoableCommitReceipt(
                    receiptId = when {
                        // The record that finishes this save after a kill is kept under this id, and Undo must meet it.
                        accepted != null -> "rcpt_${doseItems.single().occurrenceId}"
                        wholeStack != null -> "rcpt_stack_${wholeStack.value.first().occurrenceId}"
                        items.size == 1 && insertedDoseIds.size == 1 -> "rcpt_${insertedDoseIds.single()}"
                        else -> "rcpt_${UUID.randomUUID()}"
                    },
                    dayKey = dayKey,
                    committedAtEpochMs = committedAtMs,
                    undoWindowMs = if (alreadySaved.size == items.size) 0 else UNDO_WINDOW_MS,
                    summaryLabel = when {
                        alreadySaved.size == items.size -> "Already logged"
                        wholeStack != null && wholeStack.key != together -> wholeStack.key.name
                        else -> IntakeStagingReducer.formatCommittedSummaryLabel(items)
                    },
                    insertedDoseIds = insertedDoseIds,
                    insertedFoodIds = insertedFoodEntries.map { it.id },
                    stockCount = stockCount,
                    previousOverrides = preOverridesByKey.filterKeys(appliedOverrides::containsKey),
                    appliedOverrides = appliedOverrides,
                    commitUtcMs = committedAtMs,
                    undoDeadlineUtcMs = committedAtMs + BACKEND_UNDO_GRACE_MS,
                    toastCreatedUptimeMs = try { android.os.SystemClock.elapsedRealtime() } catch (_: Throwable) { System.nanoTime() / 1_000_000L },
                    expectedGeneration = pinnedGeneration,
                ).also { offer -> accepted?.offer(offer, biohackStore) }
            } catch (t: Throwable) {
                if (accepted != null && insertedDoseIds.isEmpty() && (t as? CoreBiohackException)?.refusal != null) {
                    runCatchingCancellable { accepted.withdraw(biohackStore) }
                }
                if (accepted != null || (insertedDoseIds.isEmpty() && insertedFoodEntries.isEmpty() && appliedOverrides.isEmpty())) throw t
                val partial = UndoableCommitReceipt(
                    receiptId = "rcpt_${UUID.randomUUID()}",
                    dayKey = dayKey,
                    committedAtEpochMs = committedAtMs,
                    summaryLabel = "Intake partly saved",
                    insertedDoseIds = insertedDoseIds.toList(),
                    insertedFoodIds = insertedFoodEntries.map { it.id },
                    previousOverrides = preOverridesByKey.filterKeys(appliedOverrides::containsKey),
                    appliedOverrides = appliedOverrides,
                )
                CaptureReversal.bind(partial, biohackStore, foodBackend, zone, ioDispatcher)
                val takenBack = withContext(NonCancellable) { partial.undo(enforceWindow = false) }
                if (t is CancellationException) throw t
                throw CaptureSaveFailure(partial, t, writing, rolledBack = takenBack is IntakeUndoResult.Undone, takenBackItems = storedNow)
            }
            }
        }

        CaptureReversal.bind(receipt, biohackStore, foodBackend, zone, ioDispatcher)
        return receipt
    }

    suspend fun undo(
        receipt: UndoableCommitReceipt,
        biohackStore: BiohackStore,
        foodBackend: IntakeFoodBackend,
        zone: ZoneId = GooseSessionClocks.current().zone,
        nowEpochMs: Long = GooseSessionClocks.current().nowMs(),
        enforceWindow: Boolean = true,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): IntakeUndoResult = CaptureReversal.reverse(receipt, biohackStore, foodBackend, zone, nowEpochMs, enforceWindow, ioDispatcher)

    suspend fun commitDeleteFoodEntries(
        entriesToDelete: List<JournalFoodEntry>,
        dayKey: String,
        biohackStore: BiohackStore,
        foodBackend: RecoverableIntakeFoodBackend,
        zone: ZoneId = GooseSessionClocks.current().zone,
        summaryLabel: String? = null,
        nowEpochMs: Long? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): UndoableCommitReceipt = withContext(ioDispatcher + GooseSessionClocks.element()) {
        runLiveMutationAdmitted(biohackStore, foodBackend) {
            removeMeals(entriesToDelete, dayKey, biohackStore, foodBackend, zone, summaryLabel, nowEpochMs, ioDispatcher)
        }
    }

    suspend fun commitEditFoodEntry(
        entry: JournalFoodEntry,
        newGrams: Double?,
        newAtEpochSec: Long?,
        newMealSlot: String?,
        changeMeal: Boolean,
        biohackStore: BiohackStore,
        foodBackend: IntakeFoodBackend,
        zone: ZoneId = GooseSessionClocks.current().zone,
        nowEpochMs: Long? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): UndoableCommitReceipt? = withContext(ioDispatcher + GooseSessionClocks.element()) {
        runLiveMutationAdmitted(biohackStore, foodBackend) {
            FoodEditRecoveryCore.writing {
                val edit = foodBackend.editEntry(entry.id, newGrams, newAtEpochSec, newMealSlot, changeMeal) ?: return@writing null
                val mirrored = foodBackend.mirrorEdit(edit)
                val editView = FoodEditRecoveryCore.toEditView(mirrored)
                val receipt = FoodEditRecoveryCore.offer(
                    editView,
                    biohackStore,
                    foodBackend,
                    nowEpochMs ?: GooseSessionClocks.current().nowMs(),
                    ioDispatcher,
                )
                FoodEditRecoveryCore.settleLegacyUndos(biohackStore, setOf(editView.updated.day, editView.previous.day))
                receipt
            }
        }
    }

    /**
     * [fresh] in one `biohack.commitDoseStack`, each in the group [groups] names for it. The ids it stored, none when the
     * same save was answered before.
     */
    private suspend fun commitStack(
        store: BiohackStore,
        fresh: List<StagedIntakeItem.Dose>,
        tray: List<StagedIntakeItem.Dose>,
        groups: Map<String, StackRecipe>,
        takenAtEpochSec: Long,
        zone: ZoneId,
        committedAtMs: Long,
    ): List<String> {
        // The tray's own time and never "now": the save after a kill must send what the first one sent.
        val whenDraft = doseWhenWire(false, takenAtEpochSec, Math.floorDiv(committedAtMs, 1_000L))
        val schedules = if (fresh.any { it.scheduleId != null }) store.activeSchedules() else emptyList()
        val doses = fresh.map { dose ->
            val programId = dose.programId ?: schedules.firstOrNull { it.id == dose.scheduleId }?.programId
            StackDose(
                dose.toDraft(whenDraft, zone.id, programId),
                journalQuantity = dose.journalQuantity?.times(dose.count),
                group = groups[dose.occurrenceId],
                // A dose from a vial has its vial's preset in the draft.
                presetId = dose.presetId?.takeIf { it.isNotBlank() && dose.lotId.isNullOrBlank() },
            )
        }
        val answer = store.saveAsStack(doses, stackRequestId(tray), zone)
        return if (answer.status == "REPLAYED") emptyList() else answer.doseIds
    }

    /** `Caffeine + L-Theanine`, or `Caffeine + 3 more`: what a group is called when the wearer did not name it. */
    internal fun unnamedStackName(doses: List<StagedIntakeItem.Dose>): String =
        if (doses.size <= 2) doses.joinToString(" + ") { it.label } else "${doses.first().label} + ${doses.size - 1} more"
}

/**
 * The notice of one [receipt], with its Undo. [undoInFlight] is the caller's: [onUndo] starts it, and nothing is taken away
 * while it runs. With [floating] it stands 16 above where the dock is, else where the caller puts it.
 */
@Composable
internal fun IntakeUndoHost(
    receipt: UndoableCommitReceipt,
    undoInFlight: Boolean,
    onUndo: () -> Unit,
    onExpired: () -> Unit,
    modifier: Modifier = Modifier,
    floating: Boolean = false,
) {
    // Strictly monotonic 5,000 ms notice timer (never derived from wall clock or backend 900,000 ms grace).
    val deadline = remember(receipt.receiptId) {
        val baseUptime = if (receipt.toastCreatedUptimeMs > 0L) receipt.toastCreatedUptimeMs else android.os.SystemClock.elapsedRealtime()
        baseUptime + receipt.undoWindowMs.coerceAtLeast(0L)
    }
    val latestExpiry by rememberUpdatedState(onExpired)
    LaunchedEffect(receipt.receiptId, undoInFlight, receipt.recoveryMessage) {
        if (undoInFlight || receipt.recoveryMessage != null) return@LaunchedEffect
        delay((deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        runCatchingCancellable { receipt.releaseExpiredOffer?.invoke() }
        latestExpiry()
    }
    val recovery = receipt.recoveryMessage
    if (recovery != null) {
        val guard = rememberUndoTouchGuard(receipt.receiptId)
        Box(modifier.then(guard.position)) {
            GooseState(StateSpec(StateSpec.Kind.ErrorRetry, recovery, Action(receipt.receiptId, "Retry", !undoInFlight))) {
                guard.claim(onUndo)
            }
        }
        return
    }
    val notice: @Composable () -> Unit = {
        key(receipt.receiptId) {
            GooseNotice(
                title = receipt.summaryLabel,
                detail = receipt.secondaryFailure,
                // This receipt's own clock, above, decides when it goes, and waits for an Undo that runs.
                gone = {},
                undo = GooseAction(label = "Undo", spoken = "Undo, ${receipt.summaryLabel}") {
                    if (!undoInFlight && android.os.SystemClock.elapsedRealtime() < deadline) onUndo()
                }.takeIf { receipt.undoOffered },
            )
        }
    }
    if (floating) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.padding(bottom = GooseDockSize.top)) { notice() }
        }
    } else {
        Box(modifier) { notice() }
    }
}
