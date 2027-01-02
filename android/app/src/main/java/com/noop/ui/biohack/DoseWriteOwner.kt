package com.noop.ui.biohack

import android.content.Context
import androidx.compose.runtime.Composable
import com.noop.NoopApplication
import com.noop.biohack.BiohackStore
import com.noop.core.CoreReaderState
import com.noop.data.GooseStoreGateway
import com.noop.data.ToolsAndMoreStore
import com.noop.biohack.UnknownSupplyHistory
import com.noop.biohack.journalNotWrittenWords
import com.noop.biohack.orSay
import com.noop.biohack.sayUnless
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.GooseIntakeGateway
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.toProcessSampleDose
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class JournalFailureKind { Busy, Storage, Rejected }

internal fun Exception.journalFailureKind(): JournalFailureKind =
    when {
        ToolsAndMoreStore.isSqliteBusyThrowable(this) -> JournalFailureKind.Busy
        !ToolsAndMoreStore.isSqliteThrowable(this) -> JournalFailureKind.Rejected
        else -> JournalFailureKind.Storage
    }

internal fun Exception.undoFailure(fallback: String) = IntakeUndoResult.Failed(
    doseNotSaved(this)
        ?: journalNotWrittenWords(this, otherwise = fallback, busy = "The journal is busy. Undo did not finish. Retry to finish the change."),
    journalFailureKind(),
)

internal class DoseWriteOwner {
    private val current = MutableStateFlow<DoseWriteState>(DoseWriteState.Ready)
    val state = current.asStateFlow()

    fun dismissFailure() {
        val shown = current.value
        if (shown is DoseWriteState.Failed) current.compareAndSet(shown, DoseWriteState.Ready)
    }

    fun rejectReadOnlySample(message: String) {
        current.value = DoseWriteState.Failed(
            reason = message,
            canDeleteJournalOnly = false,
            kind = JournalFailureKind.Rejected,
        )
    }

    suspend fun submit(write: suspend () -> Unit, acknowledged: () -> Unit) {
        val before = current.value
        if (before == DoseWriteState.Pending || !current.compareAndSet(before, DoseWriteState.Pending)) return
        try {
            write()
        } catch (e: CancellationException) {
            current.value = DoseWriteState.Ready
            throw e
        } catch (e: Exception) {
            val reason = doseNotSaved(e) ?: journalNotWrittenWords(e)
            current.value = DoseWriteState.Failed(reason, e is UnknownSupplyHistory, e.journalFailureKind())
            return
        }
        current.value = DoseWriteState.Ready
        acknowledged()
    }
}

@Composable
internal fun DoseWriteStatus(state: DoseWriteState, onJournalOnly: (() -> Unit)? = null) {
    val label = when (state) {
        DoseWriteState.Ready -> return
        DoseWriteState.Pending -> "Saving…"
        is DoseWriteState.Failed -> state.reason
    }
    CoreText(label, size = 12, color = GooseTheme.colors.contentPrimary)
    if (state is DoseWriteState.Failed && state.canDeleteJournalOnly && onJournalOnly != null) {
        GooseCoreActionPill(label = "Delete journal entry only", onClick = onJournalOnly)
    }
}

/** The one way a screen deletes a dose: delete under the writer, then hand back the Undo receipt. */
internal suspend fun DoseWriteOwner.deleteDose(
    context: Context,
    id: String,
    day: String,
    journalOnly: Boolean = false,
    ticket: String = UUID.randomUUID().toString(),
    onDeleted: (UndoableCommitReceipt) -> Unit,
) {
    if (GooseSampleSandbox.isSampleActive(context)) {
        val admission = NoopApplication.writerAdmissionOrNull(context)
        val existingSampleDose = admission?.sampleSession?.value?.loggedDoses?.firstOrNull { it.id == id }
        val wasSeededFixtureDose = existingSampleDose == null
        submit({
            val activeAdmission = admission.orSay { "Sample session unavailable." }
            sayUnless(activeAdmission.removeSampleDose(id)) { "The sample dose could not be deleted." }
        }) {
            val receipt = UndoableCommitReceipt(
                receiptId = ticket,
                dayKey = day,
                committedAtEpochMs = System.currentTimeMillis(),
                summaryLabel = "Deleted dose",
                insertedDoseIds = emptyList(),
                insertedFoodIds = emptyList(),
            )
            receipt.boundRollback = { now, enforce ->
                if (enforce && !receipt.isUndoWindowOpen(now)) {
                    IntakeUndoResult.WindowExpired
                } else {
                    val activeAdmission = admission
                    val restored = activeAdmission?.restoreSampleDoses(
                        doses = listOfNotNull(existingSampleDose),
                        unremoveIds = if (wasSeededFixtureDose) setOf(id) else emptySet(),
                    ) == true
                    if (restored) {
                        CoreReaderState.noteDoseJournalChanged()
                        IntakeUndoResult.Undone(0, 0, 0)
                    } else {
                        IntakeUndoResult.Failed("The deleted sample dose could not be restored.")
                    }
                }
            }
            onDeleted(receipt)
        }
        return
    }
    submit({ GooseStoreGateway.deleteDose(context, id, ticket, journalOnly) }) {
        onDeleted(deletedDoseReceipt(id, day, ticket, context))
    }
}

internal fun deletedDoseReceipt(
    id: String,
    day: String,
    ticket: String,
    context: Context,
): UndoableCommitReceipt = deletedDoseReceipt(id, day, ticket, System.currentTimeMillis()) { action ->
    GooseStoreGateway.changeJournal(context, action)
}

internal fun deletedDoseReceipt(
    id: String,
    day: String,
    ticket: String,
    at: Long,
    withStore: suspend ((BiohackStore) -> IntakeUndoResult) -> IntakeUndoResult,
): UndoableCommitReceipt {
    val receipt = UndoableCommitReceipt(
        ticket, day, at, summaryLabel = "Deleted dose",
        insertedDoseIds = emptyList(), insertedFoodIds = emptyList(),
    )
    receipt.boundRollback = { now, enforce ->
        if (enforce && !receipt.isUndoWindowOpen(now)) IntakeUndoResult.WindowExpired
        else withStore { store ->
            val pending = JSONObject()
                .put("kind", IntakeRecoveryKind.RestoreDose.wire)
                .put("day", day)
                .put("at", at)
                .put("dose", id)
            store.saveRecovery(ticket, pending.toString())
            if (store.restoreDeletedDose(id, ticket) || (store.getDoseById(id) != null && !store.doseRetired(id))) {
                store.deleteRecovery(ticket)
                IntakeUndoResult.Undone(0, 0, 0)
            } else IntakeUndoResult.Failed("The deleted dose could not be restored.")
        }
    }
    return receipt
}
