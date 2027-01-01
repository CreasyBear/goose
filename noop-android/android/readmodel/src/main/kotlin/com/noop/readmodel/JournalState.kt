package com.noop.readmodel

enum class JournalItemKind { Bool, Numeric }

data class JournalRowState(
    val canonical: String,
    val displayName: String,
    val groupKey: String,
    val kind: JournalItemKind,
    val unitLabel: String? = null,
    val answeredYes: Boolean? = null,
    val numericValue: Double? = null,
    val note: String? = null,
    val hidden: Boolean = false,
    val custom: Boolean = false,
)

data class JournalState(
    val dateIso: String,
    val rows: List<JournalRowState>,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val canEdit: Boolean = true,
)

sealed interface JournalIntent {
    data class SetBool(val canonical: String, val value: Boolean?) : JournalIntent
    data class SetNumeric(val canonical: String, val value: Double?) : JournalIntent
    data class SetNote(val canonical: String, val note: String?) : JournalIntent
    data object OpenManage : JournalIntent
}

/** Only the observations needed to explain what a check-in left untouched. */
data class CheckInStored(
    val written: Int,
    val keptDoses: List<KeptDose> = emptyList(),
    val keptAnswers: List<KeptAnswer> = emptyList(),
) {
    data class KeptDose(val compoundName: String, val takenAtEpochSec: Long)
    data class KeptAnswer(val question: String, val numericValue: Double?)
}

enum class JournalFailureReason { Busy, Storage, Rejected }

/** A result for display. It grants no authority to replay a committed write. */
sealed interface IntakeUndoOutcome {
    data class Undone(
        val deletedDoseCount: Int,
        val deletedFoodCount: Int,
        val restoredInventoryCount: Int,
    ) : IntakeUndoOutcome
    data class Recovered(val doseId: String) : IntakeUndoOutcome
    data class Failed(
        val message: String,
        val kind: JournalFailureReason = JournalFailureReason.Rejected,
        val isChangedSince: Boolean = false,
    ) : IntakeUndoOutcome
    data object AlreadyUndone : IntakeUndoOutcome
    data object WindowExpired : IntakeUndoOutcome
    data object NoRollbackBound : IntakeUndoOutcome
}
