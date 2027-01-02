package com.noop.biohack

import com.noop.domain.GooseSessionClocks
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSteadyState
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.stability.DbMaintenanceResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class StackCompound(
    val id: String,
    val name: String,
    val defaultDoseMg: Double,
    val halfLifeHours: Double,
    val timingLabel: String,
    val active: Boolean = true,
    /** The row in the store, when another one has the compound's id already. The core gives it; [id] is always the compound. */
    val rowId: String? = null,
)

/**
 * Explicit wearer-supplied per-compound personal half-life override (`PkProvenanceTier.USER_OVERRIDE`).
 * Never fabricated from population CYP multipliers.
 */
data class PkCompoundOverride(
    val compoundId: String,
    val overrideHalfLifeHours: Double,
    val note: String = "",
    val updatedAtEpochSec: Long = 0L,
) {
    init {
        require(compoundId.isNotBlank()) { "compoundId must not be blank" }
        require(overrideHalfLifeHours.isFinite() && overrideHalfLifeHours > 0.0) {
            "overrideHalfLifeHours must be finite and > 0"
        }
    }
}

data class MetabolicDayLog(
    val date: String,
    val lastMealEpochSec: Long? = null,
    val bedtimeEpochSec: Long? = null,
    val alcoholUnits: Double = 0.0,
    val electrolytesMg: Double = 0.0,
    val rhrNadirOffsetHours: Double? = null,
    val confounders: Set<ConfounderType> = emptySet(),
    val notes: String = "",
)

data class StoredSailingSession(
    val report: SailingSessionReport,
    val hrProfilePreviewBpm: List<Double> = emptyList(),
)

data class PkFoodSuppression(
    val externalRefId: String,
    val reason: String,
    val suppressedAtEpochSec: Long,
) {
    init {
        require(externalRefId.isNotBlank()) { "externalRefId must not be blank" }
        require(reason.isNotBlank()) { "reason must not be blank" }
    }
}

data class ScheduledDoseConfirmation(
    val scheduleId: String,
    val slotKey: String,
    val doseEvent: DoseEvent,
    /** When the dose was due on the card that was tapped. */
    val dueAtEpochSec: Long? = null,
    /**
     * The user's yes to "Was it taken from this vial?". False on a card that asks it and has no yes yet: the core then refuses with
     * `asksIfTaken`. Null where nobody can be asked, and there the dose is stored.
     */
    val takenFromVial: Boolean? = null,
) {
    init {
        require(scheduleId.isNotBlank()) { "scheduleId must not be blank" }
        require(slotKey.isNotBlank()) { "slotKey must not be blank" }
    }
}

/** Exact identity of one newly inserted scheduled dose returned by [BiohackStore.confirmScheduledStackWithReceipts] (`3C`). */
data class ScheduledDoseCommitReceipt(
    val scheduleId: String,
    val slotKey: String,
    val doseId: String,
)

/** What one Take stored: only the doses that were not already there, and the core's name for their one Undo. */
data class DueTakeReceipt(val takeId: String?, val doses: List<ScheduledDoseCommitReceipt>, val widget: WidgetTakeKey? = null) {
    val isEmpty: Boolean get() = doses.isEmpty()
}

/** Opaque request identity for the journal's existing scheduled-stack receipt. */
data class WidgetTakeKey(
    val requestId: String, val payloadHash: String, val generation: Long, val revision: Long, val committedAtMs: Long,
)

sealed interface WidgetTakeLookup {
    data object Missing : WidgetTakeLookup
    data object Stale : WidgetTakeLookup
    data class Matched(val receipt: DueTakeReceipt) : WidgetTakeLookup
}

/**
 * Reusable reconstitution / capsule / click-pen preset stored in `pk_presets` (schema v4).
 * Strictly arithmetic conversion metadata — zero medical or dosing advice.
 */
data class PkPreset(
    val id: String,
    val compoundId: String,
    val label: String,
    val mode: PkPresetMode,
    val unitStrengthMg: Double? = null,
    val vialMg: Double? = null,
    val diluentMl: Double? = null,
    val defaultCountOrDose: Double,
    val unit: DoseUnit = DoseUnit.MG,
    val createdAtEpochSec: Long = 0L,
) {
    init {
        require(id.isNotBlank()) { "preset id must not be blank" }
        require(compoundId.isNotBlank()) { "preset compoundId must not be blank" }
        require(label.isNotBlank()) { "preset label must not be blank" }
        require(defaultCountOrDose.isFinite() && defaultCountOrDose > 0.0) {
            "defaultCountOrDose must be finite and > 0"
        }
        if (unitStrengthMg != null) {
            require(unitStrengthMg.isFinite() && unitStrengthMg > 0.0) {
                "unitStrengthMg must be finite and > 0"
            }
        }
        if (vialMg != null) {
            require(vialMg.isFinite() && vialMg > 0.0) { "vialMg must be finite and > 0" }
        }
        if (diluentMl != null) {
            require(diluentMl.isFinite() && diluentMl > 0.0) { "diluentMl must be finite and > 0" }
        }
    }
}

/**
 * Remaining supply counter per compound stored in `pk_inventory` (schema v4).
 * Auto-decrements (clamped `>= 0`) when confirmed doses are inserted for [compoundId].
 */
data class PkInventoryItem(
    val compoundId: String,
    val unitLabel: String,
    val remainingAmount: Double,
    val lowThreshold: Double = 0.0,
    val updatedAtEpochSec: Long = 0L,
    /**
     * What a page says beside the count, from the core and never stored: `cannotFollow` when it is in a unit that no dose of the compound
     * can lower, `mayBeOff` when a dose drew on it and nobody can say how much. Null when the count can be trusted.
     */
    val note: String? = null,
) {
    init {
        require(compoundId.isNotBlank()) { "inventory compoundId must not be blank" }
        require(unitLabel.isNotBlank()) { "inventory unitLabel must not be blank" }
        require(remainingAmount.isFinite() && remainingAmount >= 0.0) {
            "remainingAmount must be finite and >= 0"
        }
        require(lowThreshold.isFinite() && lowThreshold >= 0.0) {
            "lowThreshold must be finite and >= 0"
        }
    }

    val isLowSupply: Boolean get() = lowThreshold > 0.0 && remainingAmount <= lowThreshold
}

internal val DoseSourceKind.isFoodDerived: Boolean
    get() = this == DoseSourceKind.FOOD_LOG_MEASURED || this == DoseSourceKind.FOOD_LOG_ESTIMATED

data class BiohackRestoreSummary(
    val schemaVersion: Int,
    val exportedAtMs: Long,
    val stackCount: Int,
    val doseCount: Int,
    val protocolCount: Int,
    val observationCount: Int,
    val evidenceCount: Int,
    val metabolicCount: Int,
    val sailingCount: Int,
    val biomarkerPanelCount: Int,
    val scheduleCount: Int = 0,
    val customCompoundCount: Int = 0,
    val compoundOverrideCount: Int = 0,
    val doseNoteCount: Int = 0,
    val foodSuppressionCount: Int = 0,
    val presetCount: Int = 0,
    val inventoryCount: Int = 0,
) {
    val totalRecords: Int
        get() = stackCount + doseCount + protocolCount + evidenceCount +
            metabolicCount + sailingCount + biomarkerPanelCount +
            scheduleCount + customCompoundCount + compoundOverrideCount +
            doseNoteCount + foodSuppressionCount + presetCount + inventoryCount
}

class BiohackBackupException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

/**
 * One tap that can still be undone, whatever it changed: [kind] is what it did (`vial.deleted`, `dose.taken`), [name] the thing
 * (`Vial B`, or a dose with its amount), [counts] the numbers for the notice (`loggedDoses`, `programs`, `vials`, `doses`).
 */
data class UndoableOperation(
    val id: String,
    val kind: String,
    val name: String,
    val counts: Map<String, Int>,
    val madeAtMs: Long,
    val endsAtMs: Long,
    /** The day whose scores it changes. Null for anything in the dose journal. */
    val day: String? = null,
)

/** What became of one [BiohackStore.undo]. */
sealed interface UndoAnswer {
    data object Done : UndoAnswer
    data object TooLate : UndoAnswer
    data object NotFound : UndoAnswer
    /** Nothing was put back: something the tap changed was changed again, by this, at [atMs]. That has to be undone first. */
    data class ChangedSince(val kind: String, val name: String, val atMs: Long) : UndoAnswer
}

/**
 * 100% local, zero-network persistence contract for Goose Biohack Lab:
 * stacks, dose logs, timestamped session notes, food-sync suppressions, recurring PK schedules,
 * custom compounds, personal half-life overrides, N-of-1 protocols, preserved Evidence Ledger,
 * metabolic timestamps, sailing telemetry sessions, and bloodwork biomarker panels.
 */
interface BiohackStore {
    fun listStack(): List<StackCompound>
    fun upsertStackCompound(item: StackCompound)

    /**
     * Saves the doses of a stack, all or none, with a row for each. A compound that comes twice is two doses, so all of them come in one
     * call: they take the place of those that this stack had of the same compounds.
     */
    fun upsertStackCompounds(items: List<StackCompound>)
    /**
     * [takenFromVial] is the user's yes to "Was it taken from this vial?". A page that asks it gives false first, and gets a refusal with
     * `asksIfTaken`. Without it nobody can be asked, and the dose is stored whatever Goose counts in its vial.
     */
    fun logDose(event: DoseEvent, takenFromVial: Boolean? = null)
    fun logDoseStack(recipe: StackRecipe, events: List<DoseEvent>): Boolean
    fun originalDose(id: String): DoseEvent?
    /** [takenFromVial] as in [logDose]. */
    fun updateDose(event: DoseEvent, takenFromVial: Boolean? = null)
    fun deleteDose(id: String): Boolean
    fun deleteDoseForUndo(id: String, operationId: String, journalOnly: Boolean = false): Boolean
    fun restoreDeletedDose(id: String, operationId: String): Boolean
    fun doseRetired(id: String): Boolean
    /**
     * Every tap that can still be undone, newest first, the same after a restart. The core keeps the list and the 15 minutes. What was done
     * to a workout, a night, a nap, a recording, an answer or an own food is in it too ([com.noop.core.CoreUndo]).
     */
    fun undoable(nowMs: Long): List<UndoableOperation> =
        throw UnsupportedOperationException("${this::class.simpleName} keeps nothing to undo")
    /** Puts back all that one tap changed, or nothing. */
    fun undo(operationId: String, nowMs: Long): UndoAnswer =
        throw UnsupportedOperationException("${this::class.simpleName} keeps nothing to undo")
    fun capturedStock(id: String): Pair<PkInventoryItem, Double>?
    fun saveRecovery(id: String, payload: String)
    fun deleteRecovery(id: String)
    fun recoveries(): Map<String, String>
    fun getDoseById(id: String): DoseEvent?
    fun findDoseByExternalRef(externalRefId: String): DoseEvent?
    fun suppressExternalRef(
        externalRefId: String,
        reason: String = SUPPRESSION_REASON_USER_DELETED,
        suppressedAtEpochSec: Long = GooseSessionClocks.current().nowSec(),
    )
    /** Removes the mark [suppressExternalRef] left. False when there was none. */
    fun unsuppressExternalRef(externalRefId: String): Boolean
    fun isExternalRefSuppressed(externalRefId: String): Boolean
    fun listFoodSuppressions(): List<PkFoodSuppression>
    /**
     * Every dose of one tap, or none, in one write (`biohack.commitDoseStack`). The core judges them against the journal as it
     * was before the save, so their order does not matter. Only the core's store can.
     */
    fun commitDoseStack(
        items: List<com.noop.core.CoreBiohack.StackDraftWire>, requestId: String, tapMs: Long,
    ): com.noop.core.CoreBiohack.CommitDoseStackResponse =
        throw UnsupportedOperationException("${this::class.simpleName} cannot save a stack")
    /** What [commitDoseStack] would refuse of [drafts] now (`biohack.stackShortfalls`). Only the core's store can say. */
    fun stackShortfalls(
        drafts: List<com.noop.core.CoreBiohack.DoseDraftWire>, nowMs: Long,
    ): com.noop.core.CoreBiohack.StackShortfallsResponse =
        throw UnsupportedOperationException("${this::class.simpleName} cannot check a stack")
    /**
     * Every due dose of the days [fromDayIso] to [toDayIso] with its time and what became of it (`biohack.daySlots`): taken, late, skipped,
     * missed, due or still to come. Only the core's store can say.
     */
    fun daySlots(fromDayIso: String, toDayIso: String, nowEpochSec: Long): com.noop.core.CoreBiohack.DaySlotsResponse =
        throw UnsupportedOperationException("${this::class.simpleName} does not know a day's slots")
    /** Only the names of [daySlots]. */
    fun daySlotKeys(fromDayIso: String, toDayIso: String, nowEpochSec: Long): List<String> =
        daySlots(fromDayIso, toDayIso, nowEpochSec).slots.map { it.slotKey }
    /** The units a form offers for [compoundId], with the vial [lotId] when it names one (`biohack.doseUnits`). */
    fun doseUnits(compoundId: String, lotId: String? = null): com.noop.core.CoreBiohack.DoseUnitsResponse =
        throw UnsupportedOperationException("${this::class.simpleName} does not know a compound's units")
    /** What one use of the preset [presetId] is, or null when the preset does not say (`presetDose`). */
    fun presetDose(presetId: String): com.noop.biohack.pk.DoseQuantity? =
        throw UnsupportedOperationException("${this::class.simpleName} cannot read a preset's dose")
    /** Adds a compound of the wearer's own, and never writes over one (`biohack.addCompound`). */
    fun addCompound(form: com.noop.core.CoreBiohack.NewCompoundArgs): com.noop.core.CoreBiohack.AddCompoundResponse =
        throw UnsupportedOperationException("${this::class.simpleName} cannot add a compound")
    fun confirmScheduledDose(scheduleId: String, slotKey: String, doseEvent: DoseEvent): Boolean
    fun confirmScheduledStack(items: List<ScheduledDoseConfirmation>): Int
    /**
     * Atomically confirms [items] in one transaction and returns ONLY the exact newly-inserted rows
     * (never pre-existing rows skipped due to prior confirmation by another surface) (`3C`).
     */
    fun confirmScheduledStackWithReceipts(items: List<ScheduledDoseConfirmation>): List<ScheduledDoseCommitReceipt> {
        val inserted = mutableListOf<ScheduledDoseCommitReceipt>()
        for (item in items) {
            if (confirmScheduledDose(item.scheduleId, item.slotKey, item.doseEvent)) {
                inserted += ScheduledDoseCommitReceipt(item.scheduleId, item.slotKey, item.doseEvent.id)
            }
        }
        return inserted
    }
    /**
     * Takes due slots, one or a stack, in one write. The app's own store asks the core (`biohack.takeDue`), which stores the
     * amount, unit, route and step the schedule has at [nowMs]; from [items] it takes only the slot, and the vial its row
     * showed. A slot with no vial shown draws from none.
     */
    fun takeDue(items: List<ScheduledDoseConfirmation>, nowMs: Long): DueTakeReceipt =
        DueTakeReceipt(null, confirmScheduledStackWithReceipts(items))

    /** Only a live journal with atomic request receipts can accept an external Take. */
    fun widgetRevision(): Long = error("No widget journal")
    fun takeWidget(item: ScheduledDoseConfirmation, key: WidgetTakeKey): DueTakeReceipt = error("No widget journal")
    fun lookupWidgetTake(key: WidgetTakeKey, nowMs: Long): WidgetTakeLookup = WidgetTakeLookup.Stale

    /**
     * Takes one [takeDue] back whole: every dose, and each vial's draw. False when it could not. When one of the doses was changed,
     * deleted or given a note since, nothing goes, and the [SaidRefusal] says what came after.
     */
    fun undoTake(receipt: DueTakeReceipt, nowMs: Long): Boolean = deleteDosesAtomicallyByIds(receipt.doses.map { it.doseId })
    /**
     * Atomically deletes ALL [doseIds] by exact row ID inside a single transaction (`3C`).
     * Returns `true` ONLY if every requested ID existed and was deleted; rolls back all deletes if any ID is missing or fails.
     */
    fun deleteDosesAtomicallyByIds(doseIds: List<String>): Boolean {
        val unique = doseIds.distinct()
        if (unique.isEmpty()) return true
        for (id in unique) {
            if (!deleteDose(id)) return false
        }
        return true
    }
    fun insertDoseNote(note: DoseSessionNote)
    fun getDoseNotes(doseId: String): List<DoseSessionNote>
    fun listAllDoseNotes(): List<DoseSessionNote>
    fun deleteDoseNote(noteId: String): Boolean
    fun dosesForWindow(startEpochSec: Long, endEpochSec: Long): List<DoseEvent>

    /** Inclusive millisecond bounds over the journal's indexed, second-resolution timestamps. */
    fun listDosesInWindow(startEpochMs: Long, endEpochMs: Long, compoundSlug: String? = null): List<DoseEvent> {
        if (startEpochMs > endEpochMs) return emptyList()
        val start = Math.floorDiv(startEpochMs, 1000L) + if (Math.floorMod(startEpochMs, 1000L) == 0L) 0 else 1
        val end = Math.floorDiv(endEpochMs, 1000L)
        if (start > end) return emptyList()
        return dosesForWindow(start, end).filter { compoundSlug == null || it.compoundId.equals(compoundSlug, ignoreCase = true) }
    }
    /**
     * Queries doses over `[startEpochSec - recommendedLookbackSec(maxHalfLifeHours), endEpochSec]`
     * so long-acting depots (e.g., weekly GLP-1s) never start artificially zeroed at the left edge.
     */
    fun dosesForWindowWithLookback(
        startEpochSec: Long,
        endEpochSec: Long,
        maxHalfLifeHours: Double,
    ): List<DoseEvent> {
        val lookbackSec = PkSteadyState.recommendedLookbackSec(maxHalfLifeHours)
        val queryStart = if (startEpochSec < Long.MIN_VALUE + lookbackSec) {
            Long.MIN_VALUE
        } else {
            startEpochSec - lookbackSec
        }
        return dosesForWindow(queryStart, endEpochSec)
    }
    fun listAllDoses(): List<DoseEvent>
    /** F2: live doses whose external ref starts with [prefix], in (takenAt, id) order; an index range on SQLite. */
    fun dosesWithExternalRefPrefix(prefix: String): List<DoseEvent> =
        listAllDoses().filter { it.externalRefId?.startsWith(prefix) == true }
    /** Live rows in (takenAt, id) order, preserving literal units and absent historical fields. */
    fun doseExportPayloads(): List<String>
    /**
     * Returns up to [limit] most recent doses ordered newest-first (`takenAt DESC, id DESC`),
     * backed by `idx_doses_takenAt` on SQLite so callers never scan a full lifetime table.
     */
    fun recentDoses(limit: Int): List<DoseEvent> {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0) return emptyList()
        return listAllDoses().asReversed().take(safeLimit)
    }
    fun listSchedules(): List<DoseSchedule>
    fun activeSchedules(): List<DoseSchedule> = listSchedules().filter { it.active }
    fun upsertSchedule(schedule: DoseSchedule)
    fun deleteSchedule(id: String): Boolean

    /** Schema v6 `pk_programs`: Program Studio's programs (stack, titration, On/Off cycle, N-of-1 trial). */
    fun listPrograms(activeOnly: Boolean = false): List<PkProgram> = emptyList()
    fun upsertProgram(program: PkProgram): Unit =
        throw UnsupportedOperationException("${this::class.simpleName} does not store programs")

    /**
     * Ends a program now: no dose of it falls after [nowEpochSec], and everything it has done stays, with the day it ended on.
     * One operation, so one Undo takes the whole end back. False when there is no such program and no such schedule. A schedule
     * that belongs to no program is one by itself. The core owns this: no store works it out for itself.
     */
    fun endProgram(id: String, nowEpochSec: Long): Boolean =
        throw UnsupportedOperationException("${this::class.simpleName} does not end programs")

    /**
     * Saves the doses a program's form holds (`saveProgramDraft`). The core works the program's own row out of them, and keeps
     * what the form does not send, such as a title and a note. A store without the core keeps the doses only.
     */
    fun saveProgramDraft(programId: String, schedules: List<DoseSchedule>, timezoneId: String) {
        schedules.forEach { upsertSchedule(it.copy(programId = programId)) }
    }

    /** Schema v6 `pk_custom_behaviours`: the wearer's own behaviour questions. */
    fun listCustomBehaviours(activeOnly: Boolean = false): List<CustomBehaviourRecord> = emptyList()

    /** Replaces the whole custom-behaviour set (a catalogue save): rows not in [items] are deleted. */
    fun replaceCustomBehaviours(items: List<CustomBehaviourRecord>): Unit =
        throw UnsupportedOperationException("${this::class.simpleName} does not store custom behaviours")
    fun listCustomCompounds(): List<PkCompoundSpec>
    fun upsertCustomCompound(spec: PkCompoundSpec)
    fun deleteCustomCompound(id: String): Boolean
    /** The compounds in [listCustomCompounds] that were deleted and stay for the doses that name them. No picker offers them. */
    fun deletedCompoundIds(): Set<String> = emptySet()
    fun listCompoundOverrides(): List<PkCompoundOverride>
    fun getCompoundOverride(compoundId: String): PkCompoundOverride?
    fun upsertCompoundOverride(override: PkCompoundOverride)
    fun deleteCompoundOverride(compoundId: String): Boolean
    fun restoreCompoundOverride(id: String, applied: PkCompoundOverride?, previous: PkCompoundOverride?)
    fun listPresets(compoundId: String? = null): List<PkPreset>
    fun upsertPreset(preset: PkPreset)
    fun deletePreset(id: String): Boolean
    fun listInventory(): List<PkInventoryItem>
    fun getInventory(compoundId: String): PkInventoryItem?
    fun upsertInventory(item: PkInventoryItem)
    fun deleteInventory(compoundId: String): Boolean
    fun listTrials(): List<TrialRecord>
    fun activeTrial(): TrialRecord?
    fun saveTrial(trial: TrialRecord)
    fun listEvidence(): List<EvidenceEntry>
    fun saveEvidence(entry: EvidenceEntry)
    fun metabolicLog(date: String): MetabolicDayLog?
    fun listMetabolicLogs(): List<MetabolicDayLog>
    fun saveMetabolicLog(log: MetabolicDayLog)
    fun listSailingSessions(): List<StoredSailingSession>
    fun saveSailingSession(session: StoredSailingSession)
    fun listBiomarkerPanels(): List<BiomarkerPanel>
    fun saveBiomarkerPanel(panel: BiomarkerPanel)
    fun exportBackupJson(nowMs: Long = GooseSessionClocks.current().nowMs()): String
    fun importBackupJson(json: String): BiohackRestoreSummary
    fun runMaintenance(): DbMaintenanceResult
    /** Writes a transactionally consistent standalone SQLite snapshot to [staged] via `VACUUM INTO`. */
    fun snapshotTo(staged: File): Boolean = false
    fun readTwinStateJson(key: String = TWIN_STATE_SINGLETON_KEY): String? = null
    fun writeTwinStateJson(
        payloadJson: String,
        updatedEpochSec: Long,
        schemaVersion: Int = GooseTwinPersistedState.CURRENT_SCHEMA_VERSION,
        key: String = TWIN_STATE_SINGLETON_KEY,
    ) {}
    fun readTwinState(key: String = TWIN_STATE_SINGLETON_KEY): GooseTwinPersistedState? =
        readTwinStateJson(key)?.let(GooseTwinStateJsonCodec::decodeOrNull)
    fun writeTwinState(
        state: GooseTwinPersistedState,
        key: String = TWIN_STATE_SINGLETON_KEY,
    ) {
        writeTwinStateJson(
            payloadJson = GooseTwinStateJsonCodec.encode(state),
            updatedEpochSec = state.updatedEpochSec,
            schemaVersion = state.schemaVersion,
            key = key,
        )
    }
    fun clearAll()
    fun hasPendingRecovery(): Boolean = false

    companion object {
        const val SUPPRESSION_REASON_USER_DELETED = "USER_DELETED"
        const val SUPPRESSION_REASON_MANUAL_OVERLAP = "MANUAL_OVERLAP"
        const val TWIN_STATE_SINGLETON_KEY = "twin_vault_v1"
    }
}

/** Off-Main `Dispatchers.IO` helper reading [GooseTwinPersistedState] from `goose_twin_state`. */
suspend fun BiohackStore.loadTwinState(
    key: String = BiohackStore.TWIN_STATE_SINGLETON_KEY,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): GooseTwinPersistedState? = withContext(ioDispatcher) {
    readTwinState(key)
}

/** Off-Main `Dispatchers.IO` helper writing [GooseTwinPersistedState] to `goose_twin_state`. */
suspend fun BiohackStore.saveTwinState(
    state: GooseTwinPersistedState,
    key: String = BiohackStore.TWIN_STATE_SINGLETON_KEY,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) = withContext(ioDispatcher) {
    writeTwinState(state, key)
}

/** The reason a skipped schedule slot is stored under. */
internal const val SCHEDULE_SLOT_SKIPPED = "SKIPPED"

/**
 * The schedule slots the wearer skipped and did not bring back. Any mark on a slot is a skip, as the core reads it
 * (`DoseDueSlots.skippedSlotKeys`): the two apps write different reasons.
 */
internal fun BiohackStore.skippedScheduleSlots(): Set<String> =
    listFoodSuppressions().map { it.externalRefId }.filter { it.startsWith("sched:") }.toSet()
