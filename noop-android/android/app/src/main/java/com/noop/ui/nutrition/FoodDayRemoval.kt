package com.noop.ui.nutrition

import com.noop.ui.biohack.UndoableCommitReceipt
import kotlinx.coroutines.CancellationException

internal class FoodRemovalRefused(cause: Exception) :
    IllegalStateException("Nothing was deleted. Your meal and notes are still saved.", cause)

internal class FoodRemovalIncomplete(val receipt: UndoableCommitReceipt, cause: Exception) :
    IllegalStateException("Removal was interrupted. Retry to restore the original meal.", cause)

internal suspend fun submitFoodDayRemoval(
    remove: suspend () -> UndoableCommitReceipt?,
    committed: (UndoableCommitReceipt) -> Unit,
    failed: (Exception) -> Unit,
) {
    val receipt = try {
        checkNotNull(remove()) { "The meal could not be removed." }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        failed(e)
        return
    }
    committed(receipt)
}
