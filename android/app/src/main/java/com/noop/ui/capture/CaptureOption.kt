package com.noop.ui.capture

import com.noop.data.GooseStoreGateway

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.noop.biohack.BiohackStore
import com.noop.core.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import com.noop.ui.designsystem.GooseConfirmModal
import com.noop.ui.biohack.IntakeRecoveryKind
import com.noop.ui.biohack.IntakeStagingPersistence
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt

internal object CaptureOption {
    suspend fun savePreset(primary: UndoableCommitReceipt, name: String, items: List<StagedIntakeItem.Dose>,
                           epoch: Long, store: BiohackStore, io: CoroutineDispatcher) {
        val draft = IntakeStagingPersistence.encode(IntakeStagingState.Staging(items, epoch))
        save(primary, JSONObject().put("draft", draft), name, store, io)
    }

    suspend fun saveRecipe(primary: UndoableCommitReceipt, name: String, store: BiohackStore, io: CoroutineDispatcher) {
        save(primary, JSONObject().put("food", JSONArray(primary.insertedFoodIds)), name, store, io)
    }

    private suspend fun save(primary: UndoableCommitReceipt, row: JSONObject, name: String, store: BiohackStore, io: CoroutineDispatcher) {
        row.put("kind", IntakeRecoveryKind.CaptureOption.wire).put("name", name).put("at", primary.committedAtEpochMs)
            .put("day", primary.dayKey).put("label", primary.summaryLabel).put("doses", JSONArray(primary.insertedDoseIds))
        val retry = receipt("option_${primary.receiptId}", row, store, io)
        if (retry.finish() is IntakeUndoResult.Failed) {
            primary.secondaryFailure = retry.recoveryMessage
            primary.pendingOption = retry
        }
    }

    fun receipt(id: String, row: JSONObject, store: BiohackStore, io: CoroutineDispatcher): UndoableCommitReceipt {
        val preset = row.has("draft")
        val message = if (preset) "The stack was not saved whole. What it had is still there." else "Recipe was not saved."
        val retry = UndoableCommitReceipt(id, row.getString("day"), row.getLong("at"),
            summaryLabel = row.getString("label"), insertedDoseIds = row.getJSONArray("doses").let { a -> (0 until a.length()).map(a::getString) },
            insertedFoodIds = row.optJSONArray("food")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty())
        retry.recoveryMessage = message
        retry.boundFinish = {
            withContext(io) {
                runCatchingCancellable {
                    store.saveRecovery(id, row.toString())
                    if (preset) {
                        val draft = IntakeStagingPersistence.decode(row.getString("draft")) as IntakeStagingState.Staging
                        val items = draft.items.filterIsInstance<StagedIntakeItem.Dose>()
                        // A draft from before the sheet asked for every amount. No retry can end it, so it is not kept.
                        PkStackBundleResolver.amountMissing(items)?.let { why ->
                            store.deleteRecovery(id)
                            return@runCatchingCancellable IntakeUndoResult.Failed(why)
                        }
                        check(items.isNotEmpty() && items.size == PkStackBundleResolver.saveCustomStackFromStagedDoses(
                            row.getString("name"), items, store, draft.takenAtEpochSec))
                    } else {
                        val ids = row.getJSONArray("food").let { a -> (0 until a.length()).map(a::getString) }
                        checkNotNull(GooseStoreGateway.makeCoreFoodRecipeBlocking(row.getString("name"), ids, 1.0, id))
                    }
                    store.deleteRecovery(id)
                    IntakeUndoResult.Recovered(retry.insertedDoseIds.firstOrNull() ?: id)
                }.getOrElse { IntakeUndoResult.Failed(message) }
            }
        }
        return retry
    }
}

@Composable
internal fun CaptureOptionPrompt(primary: UndoableCommitReceipt?, onFinish: (UndoableCommitReceipt) -> Unit) {
    val retry = primary?.pendingOption ?: return
    val scope = rememberCoroutineScope()
    var busy by remember(retry.receiptId) { mutableStateOf(false) }
    val finish = { onFinish(primary) }
    GooseConfirmModal(
        title = primary.summaryLabel,
        message = retry.recoveryMessage.orEmpty(),
        confirmLabel = if (busy) "Saving…" else "Retry",
        onConfirm = {
            if (!busy) {
                busy = true
                scope.launch {
                    try {
                        if (retry.finish() is IntakeUndoResult.Recovered) {
                            primary.secondaryFailure = null
                            primary.pendingOption = null
                            finish()
                        }
                    } finally {
                        busy = false
                    }
                }
            }
        },
        onDismiss = { if (!busy) finish() },
        dismissLabel = "Later",
    )
}
