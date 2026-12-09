package com.noop.ui.biohack

import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.BiohackStore
import com.noop.ui.today.CaptureReversal
import java.time.ZoneId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The dose writer can finish an accepted occurrence even if Android loses the entire task. */
internal class AcceptedDose private constructor(private val id: String, private val row: JSONObject) {
    fun savedOffer(): JSONObject? = row.takeIf { it.getString("kind") == IntakeRecoveryKind.CaptureOffer.wire }
    val utcOffsetSeconds: Int? get() = if (row.isNull("utcOffsetSeconds")) null else row.getInt("utcOffsetSeconds")
    val previousOverride get() = row.optJSONObject("previousOverride")?.let {
        BiohackJsonCodec.decodeCompoundOverride(it.toString())
    }

    fun offer(receipt: UndoableCommitReceipt, store: BiohackStore) = synchronized(lock) {
        val current = store.recoveries()[id]?.let(::JSONObject) ?: return@synchronized
        if (current.getString("kind") == IntakeRecoveryKind.AcceptedDose.wire) {
            val offer = CaptureReversal.encode(receipt).put("kind", IntakeRecoveryKind.CaptureOffer.wire)
                .put("draft", row.getString("draft"))
            utcOffsetSeconds?.let { offer.put("utcOffsetSeconds", it) }
            store.saveRecovery(id, offer.toString())
        }
    }

    companion object {
        private val lock = Any()

        fun begin(
            dose: StagedIntakeItem.Dose,
            epoch: Long,
            meal: String?,
            day: String,
            now: Long,
            store: BiohackStore,
            utcOffsetSeconds: Int,
        ): AcceptedDose = synchronized(lock) {
            val id = "rcpt_${dose.occurrenceId}"
            val draft = IntakeStagingPersistence.encode(IntakeStagingState.Staging(listOf(dose), epoch, meal))
            val existing = store.recoveries()[id]?.let(::JSONObject)
            if (existing != null) {
                require(existing.optString("draft") == draft && existing.getString("day") == day) {
                    "This dose already has a different saved change."
                }
                return@synchronized AcceptedDose(id, existing)
            }
            check(!store.doseRetired(dose.occurrenceId)) { "This dose was removed." }
            val row = JSONObject()
                .put("kind", IntakeRecoveryKind.AcceptedDose.wire)
                .put("draft", draft)
                .put("day", day)
                .put("at", now)
                .put("utcOffsetSeconds", utcOffsetSeconds)
            if (dose.overrideHalfLifeHours != null) {
                store.getCompoundOverride(dose.compoundSpec.id)?.let { previous ->
                    row.put("previousOverride", JSONObject(BiohackJsonCodec.encodeCompoundOverride(previous)))
                }
            }
            store.saveRecovery(id, row.toString())
            AcceptedDose(id, row)
        }

        fun restore(
            id: String,
            row: JSONObject,
            store: BiohackStore,
            food: IntakeFoodBackend,
            zone: ZoneId,
            io: CoroutineDispatcher,
        ): UndoableCommitReceipt {
            val draft = IntakeStagingPersistence.decode(row.getString("draft")) as IntakeStagingState.Staging
            val day = row.getString("day")
            val dose = draft.items.single() as StagedIntakeItem.Dose
            val receipt = UndoableCommitReceipt(
                id, day, row.getLong("at"), summaryLabel = dose.label,
                insertedFoodIds = emptyList(), insertedDoseIds = emptyList(),
            )
            receipt.recoveryMessage = if (store.getDoseById(dose.occurrenceId) == null) "Finish saving this dose." else "Confirm the saved dose."
            receipt.boundFinish = {
                withContext(io) {
                    val committed = IntakeCommitExecutor.commit(
                        draft.items, draft.takenAtEpochSec, day, draft.mealSlot,
                        store, food, zone, row.getLong("at"), io,
                    )
                    check(committed.insertedDoseIds.single() == dose.occurrenceId)
                    store.deleteRecovery(id)
                    IntakeUndoResult.Recovered(dose.occurrenceId)
                }
            }
            return receipt
        }
    }
}
