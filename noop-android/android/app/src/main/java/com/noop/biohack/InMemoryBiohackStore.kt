package com.noop.biohack

import com.noop.domain.GooseSessionClocks
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.stability.DbMaintenanceResult

/**
 * Pure JVM in-memory [BiohackStore] for unit tests and previews.
 */
class InMemoryBiohackStore(
    private val emitMutationSignal: Boolean = true,
) : BiohackStore {
    private val lock = Any()
    private fun notifyCommitted() {
        if (emitMutationSignal) BiohackMutationSignal.noteCommitted()
    }
    private val stack = LinkedHashMap<String, StackCompound>()
    private val doses = LinkedHashMap<String, DoseEvent>()
    private val captures = LinkedHashMap<String, DoseCaptureRecord>()
    private val rawRows = LinkedHashMap<String, String>()
    private val doseNotes = LinkedHashMap<String, DoseSessionNote>()
    private val foodSuppressions = LinkedHashMap<String, PkFoodSuppression>()
    private val schedules = LinkedHashMap<String, DoseSchedule>()
    private val programs = LinkedHashMap<String, PkProgram>()
    private val customBehaviours = LinkedHashMap<String, CustomBehaviourRecord>()
    private val customCompounds = LinkedHashMap<String, PkCompoundSpec>()
    private val compoundOverrides = LinkedHashMap<String, PkCompoundOverride>()
    private val presets = LinkedHashMap<String, PkPreset>()
    private val inventory = LinkedHashMap<String, PkInventoryItem>()
    private val trials = LinkedHashMap<String, TrialRecord>()
    private val evidence = LinkedHashMap<String, EvidenceEntry>()
    private val metabolic = LinkedHashMap<String, MetabolicDayLog>()
    private val sailing = LinkedHashMap<String, StoredSailingSession>()
    private val panels = LinkedHashMap<String, BiomarkerPanel>()
    private val twinStates = LinkedHashMap<String, String>()

    /** What a dose takes from a supply is the core's answer. This store has none, so no count moves here. */
    private fun captureDoseLocked(event: DoseEvent) {
        captures[event.id] = DoseCaptureRecord(event, null, 0.0)
    }

    override fun listStack(): List<StackCompound> = synchronized(lock) { stack.values.toList() }
    override fun upsertStackCompound(item: StackCompound) = upsertStackCompounds(listOf(item))

    /** The rule of the core's store: a row for each dose, and the doses of one stack take the place of those it had of these compounds. */
    override fun upsertStackCompounds(items: List<StackCompound>) = synchronized(lock) {
        // The stack a row is in: the name after `Stack:`, or an older row's whole label (Swift `StackCompound.stackName`).
        fun stackOf(label: String) = if (label.startsWith("stack:", ignoreCase = true)) label.drop(6).substringBefore('|').trim() else label
        fun place(item: StackCompound) = item.id.lowercase() to stackOf(item.timingLabel.trim()).lowercase()
        for ((here, doses) in items.groupBy(::place)) {
            val free = stack.filterValues { place(it) == here }.keys.sorted().toMutableList()
            for (dose in doses) {
                val row = free.removeFirstOrNull()
                    ?: generateSequence(1) { it + 1 }.map { if (it == 1) dose.id else "${dose.id}#$it" }.first { it !in stack }
                stack[row] = dose.copy(rowId = row.takeIf { it != dose.id })
            }
            free.forEach { stack.remove(it) }
        }
        notifyCommitted()
    }
    override fun logDose(event: DoseEvent, takenFromVial: Boolean?) = synchronized(lock) {
        val stamped = stampCaptureOffsetIfMissing(event)
        captures[stamped.id]?.let { record -> record.verifyReplay(stamped); return@synchronized }
        doses[stamped.id]?.let { existing ->
            require(existing == stamped) { "A different dose already uses this ID." }
            return@synchronized
        }
        captureDoseLocked(stamped)
        doses[stamped.id] = stamped
        notifyCommitted()
    }
    override fun originalDose(id: String) = synchronized(lock) { captures[id]?.original }

    override fun logDoseStack(recipe: StackRecipe, events: List<DoseEvent>) = synchronized(lock) {
        val stampedEvents = events.map { stampCaptureOffsetIfMissing(it) }
        val fresh = prepareDoseStack(recipe, stampedEvents, captures::get, doses::get) {
            captures.values.mapNotNull { it.original.stack }
        }
        for (dose in fresh) {
            captureDoseLocked(dose)
            doses[dose.id] = dose
        }
        if (fresh.isNotEmpty()) notifyCommitted()
        fresh.isNotEmpty()
    }

    override fun updateDose(event: DoseEvent, takenFromVial: Boolean?) = synchronized(lock) {
        val existing = requireNotNull(doses[event.id]) { "This dose is no longer saved." }
        val effective = stampCaptureOffsetIfMissing(BiohackStoreValidation.resolveUpdatedDose(existing, event))
        rawRows[event.id]?.let { rawRows[event.id] = correctedDosePayload(it, existing, effective) }
        doses[effective.id] = effective
        notifyCommitted()
    }
    override fun deleteDose(id: String): Boolean = deleteDoseForUndo(id, java.util.UUID.randomUUID().toString())
    override fun deleteDoseForUndo(id: String, operationId: String, journalOnly: Boolean): Boolean = synchronized(lock) {
        val removed = doses[id] ?: return@synchronized false
        val key = BiohackStoreValidation.normalizeCompoundKey(removed.compoundId)
        val capture = captures[id]
        val originalKey = capture?.original?.compoundId?.let(BiohackStoreValidation::normalizeCompoundKey) ?: key
        val credit = if (journalOnly) null else capture?.creditedStock(inventory[originalKey])
        val suppression = removed.externalRefId?.takeIf { removed.sourceKind.isFoodDerived }?.let {
            PkFoodSuppression(it, BiohackStore.SUPPRESSION_REASON_USER_DELETED, GooseSessionClocks.current().nowSec())
        }
        val retired = (capture ?: DoseCaptureRecord(removed, null, 0.0)).copy(
            retirement = operationId, deletedDose = removed, deletedNotes = getDoseNotes(id),
            journalOnly = journalOnly, deletedRaw = rawRows[id], deletionSuppression = suppression,
            previousSuppression = suppression?.let { foodSuppressions[it.externalRefId] },
        )
        captures[id] = retired
        doses.remove(id)
        rawRows.remove(id)
        if (suppression != null) foodSuppressions[suppression.externalRefId] = suppression else {
            if (credit != null) inventory[originalKey] = credit
        }
        val noteIds = doseNotes.values.filter { it.doseId == id }.map { it.id }
        noteIds.forEach { doseNotes.remove(it) }
        notifyCommitted()
        true
    }
    override fun restoreDeletedDose(id: String, operationId: String): Boolean = synchronized(lock) {
        val record = captures[id]?.takeIf { it.retirement == operationId } ?: return@synchronized false
        val dose = checkNotNull(record.deletedDose)
        val key = BiohackStoreValidation.normalizeCompoundKey(record.original.compoundId)
        val debit = record.reappliedStock(inventory[key])
        check(id !in doses && dose.externalRefId?.let { findDoseByExternalRef(it) } == null) { "This dose ID is in use." }
        record.deletionSuppression?.let { owned ->
            check(foodSuppressions[owned.externalRefId] == owned) { "This food dose has a newer removal." }
        }
        if (debit != null) inventory[key] = debit
        doses[id] = dose
        record.deletedRaw?.let { rawRows[id] = it }
        record.deletionSuppression?.let { owned ->
            if (foodSuppressions[owned.externalRefId] == owned) {
                if (record.previousSuppression == null) foodSuppressions.remove(owned.externalRefId)
                else foodSuppressions[owned.externalRefId] = record.previousSuppression
            }
        }
        record.deletedNotes.forEach { doseNotes[it.id] = it }
        captures[id] = record.copy(retirement = null, deletedDose = null, deletedNotes = emptyList(), deletedRaw = null, journalOnly = false, previousSuppression = null, deletionSuppression = null)
        notifyCommitted()
        true
    }
    override fun capturedStock(id: String) = synchronized(lock) { captures[id]?.stockEffect }
    override fun doseRetired(id: String) = synchronized(lock) { captures[id]?.retirement != null }
    private val recoveryRows = mutableMapOf<String, String>()
    override fun saveRecovery(id: String, payload: String) = synchronized(lock) { recoveryRows[id] = payload }
    override fun deleteRecovery(id: String) { synchronized(lock) { recoveryRows.remove(id) } }
    override fun recoveries(): Map<String, String> = synchronized(lock) { recoveryRows.toMap() }

    override fun getDoseById(id: String): DoseEvent? = synchronized(lock) { doses[id] }
    override fun findDoseByExternalRef(externalRefId: String): DoseEvent? = synchronized(lock) {
        if (externalRefId.isBlank()) return@synchronized null
        doses.values.firstOrNull { it.externalRefId == externalRefId }
    }
    override fun suppressExternalRef(externalRefId: String, reason: String, suppressedAtEpochSec: Long) =
        synchronized(lock) {
            val suppression = PkFoodSuppression(externalRefId, reason, suppressedAtEpochSec)
            foodSuppressions[suppression.externalRefId] = suppression
            notifyCommitted()
        }
    override fun unsuppressExternalRef(externalRefId: String): Boolean = synchronized(lock) {
        (foodSuppressions.remove(externalRefId) != null).also { if (it) notifyCommitted() }
    }
    override fun isExternalRefSuppressed(externalRefId: String): Boolean = synchronized(lock) {
        foodSuppressions.containsKey(externalRefId)
    }
    override fun listFoodSuppressions(): List<PkFoodSuppression> = synchronized(lock) {
        foodSuppressions.values.sortedBy { it.externalRefId }
    }
    override fun deleteDosesAtomicallyByIds(doseIds: List<String>): Boolean = synchronized(lock) {
        val uniqueIds = doseIds.distinct()
        if (uniqueIds.isEmpty()) return@synchronized true
        if (uniqueIds.any { !doses.containsKey(it) }) return@synchronized false
        val dosesSnap = HashMap(doses)
        val rawSnap = HashMap(rawRows)
        val capturesSnap = HashMap(captures)
        val invSnap = HashMap(inventory)
        val suppSnap = HashMap(foodSuppressions)
        val notesSnap = HashMap(doseNotes)
        val operationId = java.util.UUID.randomUUID().toString()
        try {
            for (id in uniqueIds) {
                if (!deleteDoseForUndo(id, operationId, journalOnly = false)) {
                    doses.clear(); doses.putAll(dosesSnap)
                    rawRows.clear(); rawRows.putAll(rawSnap)
                    captures.clear(); captures.putAll(capturesSnap)
                    inventory.clear(); inventory.putAll(invSnap)
                    foodSuppressions.clear(); foodSuppressions.putAll(suppSnap)
                    doseNotes.clear(); doseNotes.putAll(notesSnap)
                    return@synchronized false
                }
            }
            true
        } catch (t: Throwable) {
            doses.clear(); doses.putAll(dosesSnap)
            rawRows.clear(); rawRows.putAll(rawSnap)
            captures.clear(); captures.putAll(capturesSnap)
            inventory.clear(); inventory.putAll(invSnap)
            foodSuppressions.clear(); foodSuppressions.putAll(suppSnap)
            doseNotes.clear(); doseNotes.putAll(notesSnap)
            throw t
        }
    }
    override fun confirmScheduledDose(scheduleId: String, slotKey: String, doseEvent: DoseEvent): Boolean =
        confirmScheduledStackWithReceipts(listOf(ScheduledDoseConfirmation(scheduleId, slotKey, doseEvent))).isNotEmpty()
    override fun confirmScheduledStack(items: List<ScheduledDoseConfirmation>): Int =
        confirmScheduledStackWithReceipts(items).size
    override fun confirmScheduledStackWithReceipts(items: List<ScheduledDoseConfirmation>): List<ScheduledDoseCommitReceipt> = synchronized(lock) {
        val receipts = mutableListOf<ScheduledDoseCommitReceipt>()
        for (item in items) {
            // 3C: slot identity (`externalRefId == slotKey`) is strictly separate from per-commit capture identity (`id`).
            // If the slot already has an active dose, skip; if a caller passes the slotKey or a previously-retired ID,
            // mint a fresh unique capture ID so an older Undo receipt can NEVER delete a later retake.
            val activeForSlot = doses.values.any { it.externalRefId == item.slotKey }
            val existingCapture = captures[item.doseEvent.id]
            val activeCaptureMismatch = existingCapture != null && !existingCapture.isUndoneSlot(item.slotKey)
            if (activeForSlot || activeCaptureMismatch || doses.containsKey(item.doseEvent.id)) continue
            // 3C: mint a fresh unique capture ID if caller left ID blank or reused an already-retired capture ID on retake.
            val needsFreshCaptureId = item.doseEvent.id.isBlank() || existingCapture != null
            val captureId = if (needsFreshCaptureId) "dose:${java.util.UUID.randomUUID()}" else item.doseEvent.id
            val confirmed = item.doseEvent.copy(
                id = captureId,
                scheduleId = item.scheduleId,
                sourceKind = DoseSourceKind.SCHEDULE,
                externalRefId = item.slotKey,
            )
            doses[confirmed.id] = confirmed
            captureDoseLocked(confirmed)
            receipts += ScheduledDoseCommitReceipt(item.scheduleId, item.slotKey, confirmed.id)
        }
        receipts.also { if (it.isNotEmpty()) notifyCommitted() }
    }
    override fun insertDoseNote(note: DoseSessionNote) = synchronized(lock) {
        require(doses.containsKey(note.doseId)) { "Cannot insert note for unknown doseId '${note.doseId}'" }
        doseNotes[note.id] = note
        notifyCommitted()
    }
    override fun getDoseNotes(doseId: String): List<DoseSessionNote> = synchronized(lock) {
        doseNotes.values
            .filter { it.doseId == doseId }
            .sortedWith(compareBy<DoseSessionNote> { it.recordedAtEpochSec }.thenBy { it.id })
    }
    override fun listAllDoseNotes(): List<DoseSessionNote> = synchronized(lock) {
        doseNotes.values.sortedWith(compareBy<DoseSessionNote> { it.recordedAtEpochSec }.thenBy { it.id })
    }
    override fun deleteDoseNote(noteId: String): Boolean = synchronized(lock) {
        (doseNotes.remove(noteId) != null).also { if (it) notifyCommitted() }
    }
    override fun dosesForWindow(startEpochSec: Long, endEpochSec: Long): List<DoseEvent> = synchronized(lock) {
        doses.values
            .filter { it.takenAtEpochSec in startEpochSec..endEpochSec }
            .sortedWith(compareBy<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id })
    }
    override fun listAllDoses(): List<DoseEvent> = synchronized(lock) {
        doses.values.sortedWith(compareBy<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id })
    }
    override fun doseExportPayloads(): List<String> = synchronized(lock) {
        listAllDoses().map { rawRows[it.id] ?: BiohackJsonCodec.encodeDose(it) }
    }
    override fun recentDoses(limit: Int): List<DoseEvent> = synchronized(lock) {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0) return@synchronized emptyList()
        doses.values
            .sortedWith(compareByDescending<DoseEvent> { it.takenAtEpochSec }.thenByDescending { it.id })
            .take(safeLimit)
    }
    override fun listSchedules(): List<DoseSchedule> = synchronized(lock) {
        schedules.values.sortedBy { it.id }
    }
    override fun upsertSchedule(schedule: DoseSchedule) = synchronized(lock) {
        val validated = BiohackStoreValidation.validateSchedule(schedule, customCompounds.values.toList())
        schedules[validated.id] = validated
        notifyCommitted()
    }
    override fun deleteSchedule(id: String): Boolean = synchronized(lock) {
        (schedules.remove(id) != null).also { if (it) notifyCommitted() }
    }
    override fun listPrograms(activeOnly: Boolean): List<PkProgram> = synchronized(lock) {
        programs.values.filter { !activeOnly || it.active }.sortedWith(compareBy({ it.startDayIso }, { it.id }))
    }
    override fun upsertProgram(program: PkProgram) = synchronized(lock) {
        programs[program.id] = program
        notifyCommitted()
    }
    override fun listCustomBehaviours(activeOnly: Boolean): List<CustomBehaviourRecord> = synchronized(lock) {
        customBehaviours.values.filter { !activeOnly || it.active }.sortedWith(compareBy({ it.createdAtEpochSec }, { it.id }))
    }
    override fun replaceCustomBehaviours(items: List<CustomBehaviourRecord>) = synchronized(lock) {
        customBehaviours.clear()
        items.forEach { customBehaviours[it.id] = it }
        notifyCommitted()
    }
    override fun listCustomCompounds(): List<PkCompoundSpec> = synchronized(lock) {
        customCompounds.values.sortedBy { it.id }
    }
    override fun upsertCustomCompound(spec: PkCompoundSpec) = synchronized(lock) {
        val validated = BiohackStoreValidation.validateCustomCompound(spec)
        customCompounds[validated.id] = validated
        notifyCommitted()
    }
    override fun deleteCustomCompound(id: String): Boolean = synchronized(lock) {
        (customCompounds.remove(id) != null).also { if (it) notifyCommitted() }
    }
    override fun listCompoundOverrides(): List<PkCompoundOverride> = synchronized(lock) {
        compoundOverrides.values.sortedBy { it.compoundId }
    }
    override fun getCompoundOverride(compoundId: String): PkCompoundOverride? = synchronized(lock) {
        compoundOverrides[BiohackStoreValidation.normalizeCompoundKey(compoundId)]
    }
    override fun upsertCompoundOverride(override: PkCompoundOverride) = synchronized(lock) {
        val validated = BiohackStoreValidation.validateAndNormalizeOverride(override, customCompounds.values.toList())
        compoundOverrides[validated.compoundId] = validated
        notifyCommitted()
    }
    override fun restoreCompoundOverride(id: String, applied: PkCompoundOverride?, previous: PkCompoundOverride?) {
        synchronized(lock) {
            if (getCompoundOverride(id) == applied && applied != previous) {
                if (previous == null) deleteCompoundOverride(id) else upsertCompoundOverride(previous)
            }
        }
    }
    override fun deleteCompoundOverride(compoundId: String): Boolean = synchronized(lock) {
        (compoundOverrides.remove(BiohackStoreValidation.normalizeCompoundKey(compoundId)) != null).also { if (it) notifyCommitted() }
    }
    override fun listPresets(compoundId: String?): List<PkPreset> = synchronized(lock) {
        val filterKey = compoundId?.takeIf { it.isNotBlank() }?.let(BiohackStoreValidation::normalizeCompoundKey)
        presets.values
            .filter { filterKey == null || BiohackStoreValidation.normalizeCompoundKey(it.compoundId) == filterKey }
            .sortedWith(compareBy<PkPreset> { it.compoundId }.thenBy { it.createdAtEpochSec }.thenBy { it.id })
    }
    override fun upsertPreset(preset: PkPreset) = synchronized(lock) {
        val normalized = preset.copy(compoundId = BiohackStoreValidation.normalizeCompoundKey(preset.compoundId))
        presets[normalized.id] = normalized
        notifyCommitted()
    }
    override fun deletePreset(id: String): Boolean = synchronized(lock) {
        (presets.remove(id) != null).also { if (it) notifyCommitted() }
    }
    override fun listInventory(): List<PkInventoryItem> = synchronized(lock) {
        inventory.values.sortedBy { it.compoundId }
    }
    override fun getInventory(compoundId: String): PkInventoryItem? = synchronized(lock) {
        inventory[BiohackStoreValidation.normalizeCompoundKey(compoundId)]
    }
    override fun upsertInventory(item: PkInventoryItem) = synchronized(lock) {
        val key = BiohackStoreValidation.normalizeCompoundKey(item.compoundId)
        if (inventory[key] != item) invalidateStock(key)
        inventory[key] = item.copy(compoundId = key)
        notifyCommitted()
    }
    override fun deleteInventory(compoundId: String): Boolean = synchronized(lock) {
        val key = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        invalidateStock(key)
        (inventory.remove(key) != null).also { if (it) notifyCommitted() }
    }
    private fun invalidateStock(key: String) {
        captures.replaceAll { _, record ->
            if (record.stockBefore?.compoundId == key) record.copy(counterReplaced = true) else record
        }
    }

    override fun listTrials(): List<TrialRecord> = synchronized(lock) {
        trials.values.sortedByDescending { it.protocol.frozenAtEpochSec }
    }
    override fun activeTrial(): TrialRecord? = synchronized(lock) {
        trials.values.firstOrNull { it.state.isActiveTrial }
    }
    internal fun activateTrial(expected: List<TrialRecord>, created: TrialRecord, nowSec: Long) = synchronized(lock) {
        val id = created.protocol.trialId
        if (expected != listTrials() || id in trials ||
            id != "T-${Nof1ProtocolEngine.nextMonotonicIdNumber(expected, evidence.values.toList())}"
        ) {
            throw StaleActiveTrialException(expected.firstOrNull { it.state.isActiveTrial }?.protocol?.trialId,
                activeTrial()?.protocol?.trialId)
        }
        val ended = expected.filter { it.state.isActiveTrial }.map {
            Nof1ProtocolEngine.supersedeActiveTrial(it, nowSec, id)
        }
        for (record in ended) trials[record.protocol.trialId] = record
        trials[id] = created
        notifyCommitted()
    }

    override fun saveTrial(trial: TrialRecord) {
        synchronized(lock) {
            trials[trial.protocol.trialId] = trial
            trial.evidence?.let { evidence[it.evidenceId] = it }
            notifyCommitted()
        }
    }
    override fun listEvidence(): List<EvidenceEntry> = synchronized(lock) {
        evidence.values.sortedByDescending { it.auditedAtEpochSec }
    }
    override fun saveEvidence(entry: EvidenceEntry) = synchronized(lock) {
        evidence[entry.evidenceId] = entry
        notifyCommitted()
    }
    override fun metabolicLog(date: String): MetabolicDayLog? = synchronized(lock) { metabolic[date] }
    override fun listMetabolicLogs(): List<MetabolicDayLog> = synchronized(lock) {
        metabolic.values.sortedBy { it.date }
    }
    override fun saveMetabolicLog(log: MetabolicDayLog) = synchronized(lock) {
        metabolic[log.date] = log
        notifyCommitted()
    }
    override fun listSailingSessions(): List<StoredSailingSession> = synchronized(lock) {
        sailing.values.sortedByDescending { it.report.startedAtSec }
    }
    override fun saveSailingSession(session: StoredSailingSession) = synchronized(lock) {
        sailing[session.report.sessionId] = session
        notifyCommitted()
    }
    override fun listBiomarkerPanels(): List<BiomarkerPanel> = synchronized(lock) {
        panels.values.sortedBy { it.date }
    }
    override fun saveBiomarkerPanel(panel: BiomarkerPanel) = synchronized(lock) {
        panels[panel.panelId] = panel
        notifyCommitted()
    }

    override fun exportBackupJson(nowMs: Long): String = synchronized(lock) {
        val exporter = vaultExporter
            ?: throw UnsupportedOperationException("Kotlin vault encoder retired; use Swift BiohackVaultCodec via biohack.vaultExport.")
        exporter(this, nowMs)
    }

    override fun importBackupJson(json: String): BiohackRestoreSummary {
        val importer = vaultImporter
            ?: throw UnsupportedOperationException("Kotlin vault decoder retired; use Swift BiohackVaultCodec via biohack.vaultImport.")
        return importer(this, json)
    }

    /** Test-only snapshots/restore hooks for [FakeCoreBiohackSeam] (zero production Kotlin vault codec). */
    internal fun snapshotStateForTest(): TestSnapshot = synchronized(lock) {
        TestSnapshot(
            stack = stack.values.toList(),
            doses = doses.values.toList(),
            trials = trials.values.toList(),
            evidence = evidence.values.toList(),
            metabolic = metabolic.values.toList(),
            sailing = sailing.values.toList(),
            panels = panels.values.toList(),
            schedules = schedules.values.toList(),
            customCompounds = customCompounds.values.toList(),
            compoundOverrides = compoundOverrides.values.toList(),
            doseNotes = doseNotes.values.toList(),
            foodSuppressions = foodSuppressions.values.toList(),
            presets = presets.values.toList(),
            inventory = inventory.values.toList(),
            programs = programs.values.toList(),
            customBehaviours = customBehaviours.values.toList(),
            captures = captures.values.sortedBy { it.original.id },
            rawRows = rawRows.toMap(),
            recoveries = recoveryRows.toMap(),
        )
    }

    internal fun applyVaultStateForTest(
        capturesList: List<DoseCaptureRecord>,
        rawDosesMap: Map<String, String>,
        stackList: List<StackCompound>,
        dosesList: List<DoseEvent>,
        doseNotesList: List<DoseSessionNote>,
        suppressionsList: List<PkFoodSuppression>,
        customCompoundsList: List<PkCompoundSpec>,
        schedulesList: List<DoseSchedule>,
        overridesList: List<PkCompoundOverride>,
        presetsList: List<PkPreset>,
        inventoryList: List<PkInventoryItem>,
        trialsList: List<TrialRecord>,
        evidenceList: List<EvidenceEntry>,
        metabolicList: List<MetabolicDayLog>,
        sailingList: List<StoredSailingSession>,
        panelsList: List<BiomarkerPanel>,
        recoveriesMap: Map<String, String>,
    ) = synchronized(lock) {
        val kept = capturesList.mapTo(HashSet()) { it.original.id }
        dosesList.forEach { d -> if (d.id !in kept) captures.remove(d.id) }
        capturesList.filter { it.retirement != null }.forEach { r ->
            doses.remove(r.original.id); rawRows.remove(r.original.id); doseNotes.values.removeAll { it.doseId == r.original.id }
        }
        inventoryList.forEach { invalidateStock(BiohackStoreValidation.normalizeCompoundKey(it.compoundId)) }
        capturesList.forEach { captures[it.original.id] = it }
        rawRows.putAll(rawDosesMap)
        recoveryRows.putAll(recoveriesMap)
        stackList.forEach { stack[it.rowId ?: it.id] = it }
        dosesList.forEach { d ->
            // The core's mark: a dose of a meal that did not come with its meals is kept.
            if (d.sourceKind.isFoodDerived) d.externalRefId?.let { recoveryRows["unresolvedFood:$it"] = """{"kind":"unresolvedFood"}""" }
            doses[d.id] = d
        }
        doseNotesList.forEach { note ->
            if (doses.containsKey(note.doseId)) doseNotes[note.id] = note
        }
        suppressionsList.forEach { foodSuppressions[it.externalRefId] = it }
        customCompoundsList.forEach { customCompounds[it.id] = it }
        schedulesList.forEach { schedules[it.id] = it }
        overridesList.forEach { compoundOverrides[it.compoundId] = it }
        presetsList.forEach { p ->
            val norm = p.copy(compoundId = BiohackStoreValidation.normalizeCompoundKey(p.compoundId))
            presets[norm.id] = norm
        }
        inventoryList.forEach { inv ->
            val key = BiohackStoreValidation.normalizeCompoundKey(inv.compoundId)
            inventory[key] = inv.copy(compoundId = key)
        }
        trialsList.forEach { t ->
            trials[t.protocol.trialId] = t
            t.evidence?.let { evidence[it.evidenceId] = it }
        }
        evidenceList.forEach { evidence[it.evidenceId] = it }
        metabolicList.forEach { metabolic[it.date] = it }
        sailingList.forEach { sailing[it.report.sessionId] = it }
        panelsList.forEach { panels[it.panelId] = it }
        notifyCommitted()
    }

    internal data class TestSnapshot(
        val stack: List<StackCompound>,
        val doses: List<DoseEvent>,
        val trials: List<TrialRecord>,
        val evidence: List<EvidenceEntry>,
        val metabolic: List<MetabolicDayLog>,
        val sailing: List<StoredSailingSession>,
        val panels: List<BiomarkerPanel>,
        val schedules: List<DoseSchedule>,
        val customCompounds: List<PkCompoundSpec>,
        val compoundOverrides: List<PkCompoundOverride>,
        val doseNotes: List<DoseSessionNote>,
        val foodSuppressions: List<PkFoodSuppression>,
        val presets: List<PkPreset>,
        val inventory: List<PkInventoryItem>,
        val programs: List<PkProgram>,
        val customBehaviours: List<CustomBehaviourRecord>,
        val captures: List<DoseCaptureRecord>,
        val rawRows: Map<String, String>,
        val recoveries: Map<String, String>,
    )

    companion object {
        @Volatile
        internal var vaultExporter: ((InMemoryBiohackStore, Long) -> String)? = null

        @Volatile
        internal var vaultImporter: ((InMemoryBiohackStore, String) -> BiohackRestoreSummary)? = null
    }

    override fun runMaintenance(): DbMaintenanceResult = DbMaintenanceResult(
        dbName = "in_memory_biohack_store",
        quickCheckOk = true,
        quickCheckMessage = "ok",
        walCheckpointed = true,
        optimized = true,
        sizeBytes = 0L,
    )

    override fun readTwinStateJson(key: String): String? = synchronized(lock) { twinStates[key] }

    override fun writeTwinStateJson(
        payloadJson: String,
        updatedEpochSec: Long,
        schemaVersion: Int,
        key: String,
    ) {
        synchronized(lock) {
            twinStates[key] = payloadJson
        }
    }

    override fun clearAll() = synchronized(lock) {
        captures.clear()
        recoveryRows.clear()
        rawRows.clear()
        stack.clear()
        doseNotes.clear()
        doses.clear()
        foodSuppressions.clear()
        schedules.clear()
        programs.clear()
        customBehaviours.clear()
        customCompounds.clear()
        compoundOverrides.clear()
        presets.clear()
        inventory.clear()
        trials.clear()
        evidence.clear()
        metabolic.clear()
        sailing.clear()
        panels.clear()
        twinStates.clear()
        notifyCommitted()
    }
}
