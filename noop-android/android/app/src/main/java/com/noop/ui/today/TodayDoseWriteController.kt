package com.noop.ui.today

import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackStore
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.ScheduledDoseConfirmation
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreBiohackException
import com.noop.core.CoreReaderState
import com.noop.domain.GooseSessionClocks
import com.noop.biohack.journalNotWrittenWords
import com.noop.ui.biohack.doseNotSaved
import com.noop.ui.biohack.vialNamed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

internal object TodayDoseWriteController {
    private fun logSampleScheduleItem(
        admission: ProcessWriterAdmission,
        item: PkPendingScheduleItem,
        nowEpochSec: Long,
    ): String? {
        val qty = item.doseQuantity
        val canonicalMg = if (qty.unit.family == UnitFamily.MASS) qty.toCanonical() else qty.amount
        return admission.logSampleDose(
            compoundId = item.compoundId,
            label = item.compoundName,
            amountMg = canonicalMg,
            takenAtEpochSec = nowEpochSec,
            doseAmount = qty.amount,
            doseUnitWire = qty.unit.symbol,
            routeWire = item.route.name,
            formulationWire = item.formulation.name,
            halfLifeHours = item.halfLifeHours,
            note = item.stepLabel,
            scheduleId = item.scheduleId,
            scheduleSlotKey = item.slotKey,
        )?.id
    }

    private fun checkSampleGeneration(
        state: TodayDoseWriteState,
        writerAdmission: ProcessWriterAdmission,
        expectedGeneration: Long?,
    ): TodayDoseWriteOutcome? {
        if (expectedGeneration != null && !writerAdmission.isGenerationCurrent(expectedGeneration)) {
            val msg = "Dose change was superseded by a store update; please retry."
            return TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
        }
        return null
    }

    private suspend fun runAdmitted(
        state: TodayDoseWriteState,
        writerAdmission: ProcessWriterAdmission?,
        expectedGeneration: Long? = null,
        block: suspend () -> TodayDoseWriteOutcome,
    ): TodayDoseWriteOutcome {
        if (writerAdmission == null) return block()
        val capturedGeneration = expectedGeneration ?: writerAdmission.currentGeneration()
        return when (val admitted = writerAdmission.admit(
            kind = ProcessWriterAdmission.Kind.LIVE_MUTATION,
            expectedGeneration = capturedGeneration,
            block = block,
        )) {
            is ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
            is ProcessWriterAdmission.AdmissionResult.RejectedSampleMode -> {
                val msg = "Dose changes are disabled in Sample mode."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
            is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration -> {
                val msg = "Dose change was superseded by a store update; please retry."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
            is ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry -> {
                val msg = "Another store write is already in progress."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
        }
    }

    suspend fun confirmStreamDue(
        state: TodayDoseWriteState,
        item: PkPendingScheduleItem,
        store: BiohackStore,
        nowEpochSec: Long,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
    ): TodayDoseWriteOutcome = confirmStreamDue(
        state = state,
        item = item,
        storeProvider = { store },
        nowEpochSec = nowEpochSec,
        ioDispatcher = ioDispatcher,
        writerAdmission = writerAdmission,
        expectedGeneration = expectedGeneration,
    )

    suspend fun confirmStreamDue(
        state: TodayDoseWriteState,
        item: PkPendingScheduleItem,
        storeProvider: suspend () -> BiohackStore,
        nowEpochSec: Long,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
    ): TodayDoseWriteOutcome {
        if (writerAdmission?.isSampleMode == true) {
            checkSampleGeneration(state, writerAdmission, expectedGeneration)?.let { return it }
            val doseId = logSampleScheduleItem(writerAdmission, item, nowEpochSec)
            return if (doseId != null) {
                CoreReaderState.noteDoseJournalChanged()
                TodayDoseWriteOutcome.Confirmed(
                    state.copy(
                        loggedSlots = state.loggedSlots + item.slotKey,
                        committedDoseIdsBySlot = state.committedDoseIdsBySlot + (item.slotKey to doseId),
                        streamUndoSlotKey = item.slotKey,
                        streamPulseTick = state.streamPulseTick + 1,
                        lastError = null,
                    ),
                )
            } else {
                val msg = "Could not log ${item.compoundName}: sample session unavailable."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
        }
        return runAdmitted(state, writerAdmission, expectedGeneration) {
        try {
            val store = storeProvider()
            val take = withContext(ioDispatcher) { store.takeDue(listOf(item.toConfirmation(nowEpochSec)), nowEpochSec * 1_000L) }
            val receipt = take.doses.singleOrNull()
            if (receipt != null) {
                TodayDoseWriteOutcome.Confirmed(
                    state.copy(
                        loggedSlots = state.loggedSlots + item.slotKey,
                        committedDoseIdsBySlot = state.committedDoseIdsBySlot + (item.slotKey to receipt.doseId),
                        takesBySlot = state.takesBySlot + (item.slotKey to take),
                        streamUndoSlotKey = item.slotKey,
                        streamPulseTick = state.streamPulseTick + 1,
                        lastError = null,
                    ),
                )
            } else {
                val msg = "Could not log ${item.compoundName}: slot was not confirmed by storage."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = doseNotSaved(e, nameVial = item::vialNamed) { item.compoundName } ?: "Could not log ${item.compoundName}. ${journalNotWrittenWords(e)}"
            TodayDoseWriteOutcome.Failed(state.copy(lastError = msg), msg)
        }
        }
    }

    suspend fun undoStreamDue(
        state: TodayDoseWriteState,
        item: PkPendingScheduleItem,
        store: BiohackStore,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
        nowMs: Long = GooseSessionClocks.current().nowMs(),
    ): TodayDoseWriteOutcome = undoStreamDue(
        state = state,
        item = item,
        storeProvider = { store },
        ioDispatcher = ioDispatcher,
        writerAdmission = writerAdmission,
        expectedGeneration = expectedGeneration,
        nowMs = nowMs,
    )

    suspend fun undoStreamDue(
        state: TodayDoseWriteState,
        item: PkPendingScheduleItem,
        storeProvider: suspend () -> BiohackStore,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
        nowMs: Long = GooseSessionClocks.current().nowMs(),
    ): TodayDoseWriteOutcome {
        if (writerAdmission?.isSampleMode == true) {
            checkSampleGeneration(state, writerAdmission, expectedGeneration)?.let { return it }
            val ownedDoseId = state.committedDoseIdsBySlot[item.slotKey]
                ?: return TodayDoseWriteOutcome.Rejected(
                    state.copy(lastError = "Could not undo ${item.compoundName}: no committed receipt for this slot."),
                    "Could not undo ${item.compoundName}: no committed receipt for this slot.",
                )
            return if (writerAdmission.removeSampleDose(ownedDoseId)) {
                CoreReaderState.noteDoseJournalChanged()
                TodayDoseWriteOutcome.Confirmed(
                    state.copy(
                        streamUndoSlotKey = null,
                        streamPulseActive = false,
                        loggedSlots = state.loggedSlots - item.slotKey,
                        committedDoseIdsBySlot = state.committedDoseIdsBySlot - item.slotKey,
                        lastError = null,
                    ),
                )
            } else {
                val msg = "Could not undo ${item.compoundName}: sample dose was not removed."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
        }
        return runAdmitted(state, writerAdmission, expectedGeneration) {
        val take = state.takesBySlot[item.slotKey]
            ?: return@runAdmitted TodayDoseWriteOutcome.Rejected(
                state.copy(lastError = "Could not undo ${item.compoundName}: no committed receipt for this slot."),
                "Could not undo ${item.compoundName}: no committed receipt for this slot.",
            )
        try {
            val store = storeProvider()
            val deleted = withContext(ioDispatcher) { store.undoTake(take, nowMs) }
            if (deleted) {
                // One Take, one Undo: a dose taken with a stack is taken back with it.
                val slots = take.doses.map { it.slotKey }.toSet()
                TodayDoseWriteOutcome.Confirmed(
                    state.copy(
                        streamUndoSlotKey = null,
                        streamPulseActive = false,
                        loggedDue = state.loggedDue.filterNot { it.slotKey in slots },
                        loggedSlots = state.loggedSlots - slots,
                        committedDoseIdsBySlot = state.committedDoseIdsBySlot - slots,
                        takesBySlot = state.takesBySlot - slots,
                        lastError = null,
                    ),
                )
            } else {
                val msg = "Could not undo ${item.compoundName}: dose was not removed from storage."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = "Could not undo ${item.compoundName}. ${journalNotWrittenWords(e)}"
            TodayDoseWriteOutcome.Failed(state.copy(lastError = msg), msg)
        }
        }
    }

    suspend fun confirmScheduleItem(
        state: TodayDoseWriteState,
        item: PkPendingScheduleItem,
        streamStickySlotKey: String?,
        store: BiohackStore,
        nowEpochSec: Long,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
    ): TodayDoseWriteOutcome = confirmScheduleItem(
        state = state,
        item = item,
        streamStickySlotKey = streamStickySlotKey,
        storeProvider = { store },
        nowEpochSec = nowEpochSec,
        ioDispatcher = ioDispatcher,
        writerAdmission = writerAdmission,
        expectedGeneration = expectedGeneration,
    )

    suspend fun confirmScheduleItem(
        state: TodayDoseWriteState,
        item: PkPendingScheduleItem,
        streamStickySlotKey: String?,
        storeProvider: suspend () -> BiohackStore,
        nowEpochSec: Long,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
    ): TodayDoseWriteOutcome {
        if (writerAdmission?.isSampleMode == true) {
            checkSampleGeneration(state, writerAdmission, expectedGeneration)?.let { return it }
            val doseId = logSampleScheduleItem(writerAdmission, item, nowEpochSec)
            return if (doseId != null) {
                CoreReaderState.noteDoseJournalChanged()
                val matchesStream = item.slotKey == streamStickySlotKey
                TodayDoseWriteOutcome.Confirmed(
                    state.copy(
                        loggedDue = listOf(item),
                        skippedDue = null,
                        loggedSlots = state.loggedSlots + item.slotKey,
                        committedDoseIdsBySlot = state.committedDoseIdsBySlot + (item.slotKey to doseId),
                        streamUndoSlotKey = if (matchesStream) item.slotKey else state.streamUndoSlotKey,
                        streamPulseTick = if (matchesStream) state.streamPulseTick + 1 else state.streamPulseTick,
                        lastError = null,
                    ),
                )
            } else {
                val msg = "Could not log ${item.compoundName}: sample session unavailable."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
        }
        return runAdmitted(state, writerAdmission, expectedGeneration) {
        try {
            val store = storeProvider()
            val take = withContext(ioDispatcher) { store.takeDue(listOf(item.toConfirmation(nowEpochSec)), nowEpochSec * 1_000L) }
            val receipt = take.doses.singleOrNull()
            if (receipt != null) {
                val matchesStream = item.slotKey == streamStickySlotKey
                TodayDoseWriteOutcome.Confirmed(
                    state.copy(
                        loggedDue = listOf(item),
                        skippedDue = null,
                        loggedSlots = state.loggedSlots + item.slotKey,
                        committedDoseIdsBySlot = state.committedDoseIdsBySlot + (item.slotKey to receipt.doseId),
                        takesBySlot = state.takesBySlot + (item.slotKey to take),
                        streamUndoSlotKey = if (matchesStream) item.slotKey else state.streamUndoSlotKey,
                        streamPulseTick = if (matchesStream) state.streamPulseTick + 1 else state.streamPulseTick,
                        lastError = null,
                    ),
                )
            } else {
                val msg = "Could not log ${item.compoundName}: slot was not confirmed by storage."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = doseNotSaved(e, nameVial = item::vialNamed) { item.compoundName } ?: "Could not log ${item.compoundName}. ${journalNotWrittenWords(e)}"
            TodayDoseWriteOutcome.Failed(state.copy(lastError = msg), msg)
        }
        }
    }

    suspend fun confirmScheduleStack(
        state: TodayDoseWriteState,
        items: List<PkPendingScheduleItem>,
        streamStickySlotKey: String?,
        store: BiohackStore,
        nowEpochSec: Long,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
    ): TodayDoseWriteOutcome = confirmScheduleStack(
        state = state,
        items = items,
        streamStickySlotKey = streamStickySlotKey,
        storeProvider = { store },
        nowEpochSec = nowEpochSec,
        ioDispatcher = ioDispatcher,
        writerAdmission = writerAdmission,
        expectedGeneration = expectedGeneration,
    )

    suspend fun confirmScheduleStack(
        state: TodayDoseWriteState,
        items: List<PkPendingScheduleItem>,
        streamStickySlotKey: String?,
        storeProvider: suspend () -> BiohackStore,
        nowEpochSec: Long,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
        /** The slots of which the user said that the dose was taken from its vial all the same ([ScheduledDoseConfirmation.takenFromVial]). */
        takenFromVial: Set<String> = emptySet(),
    ): TodayDoseWriteOutcome {
        if (writerAdmission?.isSampleMode == true) {
            checkSampleGeneration(state, writerAdmission, expectedGeneration)?.let { return it }
            val confirmed = mutableListOf<Pair<PkPendingScheduleItem, String>>()
            for (item in items) {
                if (item.slotKey in state.loggedSlots) continue
                val doseId = logSampleScheduleItem(writerAdmission, item, nowEpochSec) ?: continue
                confirmed += item to doseId
            }
            return if (confirmed.isNotEmpty()) {
                CoreReaderState.noteDoseJournalChanged()
                val confirmedItems = confirmed.map { it.first }
                val matchesStream = confirmedItems.any { it.slotKey == streamStickySlotKey }
                val partialNote = if (confirmedItems.size < items.size) {
                    "Logged ${confirmedItems.size} of ${items.size} scheduled doses."
                } else null
                TodayDoseWriteOutcome.Confirmed(
                    state.copy(
                        loggedDue = confirmedItems,
                        skippedDue = null,
                        loggedSlots = state.loggedSlots + confirmedItems.map { it.slotKey },
                        committedDoseIdsBySlot = state.committedDoseIdsBySlot + confirmed.associate { it.first.slotKey to it.second },
                        streamUndoSlotKey = if (matchesStream) streamStickySlotKey else state.streamUndoSlotKey,
                        streamPulseTick = if (matchesStream) state.streamPulseTick + 1 else state.streamPulseTick,
                        lastError = partialNote,
                    ),
                )
            } else {
                val msg = "Could not log scheduled stack: sample session unavailable."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
        }
        return runAdmitted(state, writerAdmission, expectedGeneration) {
        try {
            val store = storeProvider()
            val confirmations = items.map { it.toConfirmation(nowEpochSec).copy(takenFromVial = it.slotKey in takenFromVial) }
            val take = withContext(ioDispatcher) { store.takeDue(confirmations, nowEpochSec * 1_000L) }
            val receipts = take.doses
            val receiptBySlot = receipts.associateBy { it.slotKey }
            val confirmedItems = items.filter { it.slotKey in receiptBySlot }
            if (confirmedItems.isNotEmpty()) {
                val matchesStream = confirmedItems.any { it.slotKey == streamStickySlotKey }
                val partialNote = if (confirmedItems.size < items.size) {
                    "Logged ${confirmedItems.size} of ${items.size} scheduled doses."
                } else {
                    null
                }
                TodayDoseWriteOutcome.Confirmed(
                    state.copy(
                        loggedDue = confirmedItems,
                        skippedDue = null,
                        loggedSlots = state.loggedSlots + confirmedItems.map { it.slotKey },
                        committedDoseIdsBySlot = state.committedDoseIdsBySlot + receipts.associate { it.slotKey to it.doseId },
                        takesBySlot = state.takesBySlot + receipts.associate { it.slotKey to take },
                        streamUndoSlotKey = if (matchesStream) streamStickySlotKey else state.streamUndoSlotKey,
                        streamPulseTick = if (matchesStream) state.streamPulseTick + 1 else state.streamPulseTick,
                        lastError = partialNote,
                    ),
                )
            } else {
                val msg = "Could not log scheduled stack: no doses were confirmed by storage."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = doseNotSaved(e, several = items.size > 1, nameVial = { id -> items.firstNotNullOfOrNull { it.vialNamed(id) } }) { id ->
                items.firstOrNull { it.compoundId.equals(id, ignoreCase = true) }?.compoundName
            } ?: "Could not log scheduled stack. ${journalNotWrittenWords(e)}"
            val refusal = generateSequence<Throwable>(e) { it.cause }.take(8).filterIsInstance<CoreBiohackException>().firstNotNullOfOrNull { it.refusal }
            TodayDoseWriteOutcome.Failed(state.copy(lastError = msg), msg, refusal)
        }
        }
    }

    suspend fun skipScheduleItem(
        state: TodayDoseWriteState,
        item: PkPendingScheduleItem,
        store: BiohackStore,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
    ): TodayDoseWriteOutcome = skipScheduleItem(
        state = state,
        item = item,
        storeProvider = { store },
        ioDispatcher = ioDispatcher,
        writerAdmission = writerAdmission,
        expectedGeneration = expectedGeneration,
    )

    suspend fun skipScheduleItem(
        state: TodayDoseWriteState,
        item: PkPendingScheduleItem,
        storeProvider: suspend () -> BiohackStore,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
    ): TodayDoseWriteOutcome {
        if (writerAdmission?.isSampleMode == true) {
            checkSampleGeneration(state, writerAdmission, expectedGeneration)?.let { return it }
            return if (writerAdmission.dismissSampleScheduleSlot(item.slotKey)) {
                CoreReaderState.noteDoseJournalChanged()
                TodayDoseWriteOutcome.Confirmed(
                    state.copy(
                        dismissedScheduleSlots = state.dismissedScheduleSlots + item.slotKey,
                        skippedDue = item,
                        loggedDue = emptyList(),
                        lastError = null,
                    ),
                )
            } else {
                val msg = "Could not skip ${item.compoundName}: sample session unavailable."
                TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
        }
        return runAdmitted(state, writerAdmission, expectedGeneration) {
        try {
            val store = storeProvider()
            withContext(ioDispatcher) {
                store.suppressExternalRef(item.slotKey, SLOT_SKIPPED)
            }
            TodayDoseWriteOutcome.Confirmed(
                state.copy(
                    dismissedScheduleSlots = state.dismissedScheduleSlots + item.slotKey,
                    skippedDue = item,
                    loggedDue = emptyList(),
                    lastError = null,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = "Could not skip ${item.compoundName}. ${journalNotWrittenWords(e)}"
            TodayDoseWriteOutcome.Failed(state.copy(lastError = msg), msg)
        }
        }
    }

    suspend fun undoReceipt(
        state: TodayDoseWriteState,
        undoLogged: List<PkPendingScheduleItem>,
        undoSkipped: PkPendingScheduleItem?,
        store: BiohackStore,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
        nowMs: Long = GooseSessionClocks.current().nowMs(),
    ): TodayDoseWriteOutcome = undoReceipt(
        state = state,
        undoLogged = undoLogged,
        undoSkipped = undoSkipped,
        storeProvider = { store },
        ioDispatcher = ioDispatcher,
        writerAdmission = writerAdmission,
        expectedGeneration = expectedGeneration,
        nowMs = nowMs,
    )

    suspend fun undoReceipt(
        state: TodayDoseWriteState,
        undoLogged: List<PkPendingScheduleItem>,
        undoSkipped: PkPendingScheduleItem?,
        storeProvider: suspend () -> BiohackStore,
        ioDispatcher: CoroutineDispatcher = todayIoDispatcher,
        writerAdmission: ProcessWriterAdmission? = null,
        expectedGeneration: Long? = null,
        nowMs: Long = GooseSessionClocks.current().nowMs(),
    ): TodayDoseWriteOutcome {
        if (writerAdmission?.isSampleMode == true) {
            checkSampleGeneration(state, writerAdmission, expectedGeneration)?.let { return it }
            val ownedPairs = undoLogged.mapNotNull { item ->
                state.committedDoseIdsBySlot[item.slotKey]?.let { doseId -> item to doseId }
            }
            if (undoLogged.isNotEmpty() && ownedPairs.size != undoLogged.size) {
                val msg = "Could not undo: one or more slots belong to another commit."
                return TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
            val removedAll = ownedPairs.all { writerAdmission.removeSampleDose(it.second) }
            if (!removedAll) {
                val msg = "Could not undo ${undoLogged.joinToString(", ") { it.compoundName }}: dose was not removed from sample session."
                return TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
            val skipReverted = undoSkipped != null && writerAdmission.restoreSampleScheduleSlot(undoSkipped.slotKey)
            CoreReaderState.noteDoseJournalChanged()
            val deletedSlots = ownedPairs.map { it.first.slotKey }.toSet()
            return TodayDoseWriteOutcome.Confirmed(
                state.copy(
                    loggedDue = state.loggedDue.filterNot { it.slotKey in deletedSlots },
                    skippedDue = if (skipReverted) null else state.skippedDue,
                    loggedSlots = state.loggedSlots - deletedSlots,
                    committedDoseIdsBySlot = state.committedDoseIdsBySlot - deletedSlots,
                    dismissedScheduleSlots = if (skipReverted && undoSkipped != null) {
                        state.dismissedScheduleSlots - undoSkipped.slotKey
                    } else state.dismissedScheduleSlots,
                    lastError = null,
                ),
            )
        }
        return runAdmitted(state, writerAdmission, expectedGeneration) {
        val takes = undoLogged.mapNotNull { state.takesBySlot[it.slotKey] }
        if (takes.size != undoLogged.size) {
            val msg = "Could not undo: one or more slots belong to another commit."
            return@runAdmitted TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
        }
        try {
            val store = storeProvider()
            val (dosesRemoved, skippedUndone) = withContext(ioDispatcher) {
                val removed = takes.distinct().all { store.undoTake(it, nowMs) }
                if (!removed) return@withContext false to false
                var skipReverted = false
                if (undoSkipped != null) {
                    // The core reads any mark on the slot as a skip, so Undo removes it.
                    store.unsuppressExternalRef(undoSkipped.slotKey)
                    skipReverted = true
                }
                true to skipReverted
            }
            if (!dosesRemoved) {
                val msg = "Could not undo ${undoLogged.joinToString(", ") { it.compoundName }}: dose was not removed from storage."
                return@runAdmitted TodayDoseWriteOutcome.Rejected(state.copy(lastError = msg), msg)
            }
            val deletedSlots = takes.flatMap { it.doses }.map { it.slotKey }.toSet()
            val nextLoggedSlots = state.loggedSlots - deletedSlots
            val nextOwnedMap = state.committedDoseIdsBySlot - deletedSlots
            val remainingLoggedDue = state.loggedDue.filterNot { it.slotKey in deletedSlots }
            val nextDismissed = if (skippedUndone && undoSkipped != null) {
                state.dismissedScheduleSlots - undoSkipped.slotKey
            } else {
                state.dismissedScheduleSlots
            }
            val nextSkippedDue = if (skippedUndone) null else state.skippedDue
            TodayDoseWriteOutcome.Confirmed(
                state.copy(
                    loggedDue = remainingLoggedDue,
                    skippedDue = nextSkippedDue,
                    loggedSlots = nextLoggedSlots,
                    committedDoseIdsBySlot = nextOwnedMap,
                    takesBySlot = state.takesBySlot - deletedSlots,
                    dismissedScheduleSlots = nextDismissed,
                    lastError = null,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = "Could not undo dose change. ${journalNotWrittenWords(e)}"
            TodayDoseWriteOutcome.Failed(state.copy(lastError = msg), msg)
        }
        }
    }
}
