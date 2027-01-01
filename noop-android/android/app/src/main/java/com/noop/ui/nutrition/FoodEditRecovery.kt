package com.noop.ui.nutrition

import com.noop.biohack.BiohackStore
import com.noop.food.FoodEditRecoveryCore
import com.noop.readmodel.JournalFoodEditView
import com.noop.readmodel.JournalFoodSupersededEditView
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.UndoableCommitReceipt
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Thin forwarding façade over [FoodEditRecoveryCore] (`DC-P3FBW-082`, `DC-COREDB-2652..2653`,
 * `w5-cross-lane-contracts.md` §1.3).
 *
 * Durable recovery mutex, persistence, and superseding-version conflict handling live in
 * `com.noop.food.FoodEditRecoveryCore`; `reopen` remains source-compatible for `IntakeRecovery`.
 */
internal object FoodEditRecovery {

    suspend fun <T> writing(block: suspend () -> T): T = FoodEditRecoveryCore.writing(block)

    fun offer(
        edit: JournalFoodEditView,
        store: BiohackStore,
        food: IntakeFoodBackend,
        at: Long,
        io: CoroutineDispatcher,
    ): UndoableCommitReceipt = FoodEditRecoveryCore.offer(edit, store, food, at, io)

    fun settleLegacyUndos(store: BiohackStore, days: Set<String>) =
        FoodEditRecoveryCore.settleLegacyUndos(store, days)

    fun reopen(
        id: String,
        store: BiohackStore,
        food: IntakeFoodBackend,
        now: Long,
        io: CoroutineDispatcher,
    ): UndoableCommitReceipt? = FoodEditRecoveryCore.reopen(id, store, food, now, io)

    fun supersededError(message: String? = null): JournalFoodSupersededEditView =
        if (message.isNullOrBlank()) JournalFoodSupersededEditView() else JournalFoodSupersededEditView(message)
}
