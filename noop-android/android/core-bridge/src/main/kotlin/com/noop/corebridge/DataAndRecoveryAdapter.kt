package com.noop.corebridge

enum class RecoveryKind { Locked, SafeMode, Update, Crash, Restart, JournalHold, RestoreHold }

data class RecoverySnapshot(val generation: Long, val kind: RecoveryKind, val busy: Boolean = false)

data class RecoveryRead(
    val generation: Long,
    val kind: RecoveryKind,
    val canRetry: Boolean,
    val canRestart: Boolean,
    val nativeHold: Boolean,
)

data class DataSettingsQuery(
    val sample: Boolean,
    val held: Boolean,
    val busy: Boolean = false,
    val available: Boolean = false,
    val selected: Set<String> = emptySet(),
    val granted: Set<String>? = null,
    val requiredWrites: Set<String> = emptySet(),
)

enum class HealthAccess { Unavailable, Unchecked, NoneSelected, NoAccess, Partial, Granted }

data class DataSettingsRead(
    val restriction: String?,
    val canTransfer: Boolean,
    val access: HealthAccess,
    val canWriteHealth: Boolean,
) {
    val canReadHealth: Boolean get() = access == HealthAccess.Granted || access == HealthAccess.Partial
}

/** Snapshot only. Neither permission prompts nor store access belong in this projection. */
object DataAndRecoveryAdapter {
    fun recoveryState(snapshot: RecoverySnapshot): RecoveryRead = with(snapshot) {
        RecoveryRead(generation, kind, !busy && kind == RecoveryKind.Locked,
            !busy && kind in listOf(RecoveryKind.Restart, RecoveryKind.SafeMode, RecoveryKind.Crash),
            kind == RecoveryKind.JournalHold || kind == RecoveryKind.RestoreHold)
    }

    fun dataSettings(request: DataSettingsQuery): DataSettingsRead = with(request) {
        val restriction = when {
            sample -> "Not in sample data"
            held -> "Your data is locked. Finish recovery before continuing."
            else -> null
        }
        val access = when {
            restriction != null || !available -> HealthAccess.Unavailable
            selected.isEmpty() -> HealthAccess.NoneSelected
            granted == null -> HealthAccess.Unchecked
            granted.containsAll(selected) -> HealthAccess.Granted
            granted.any { it in selected } -> HealthAccess.Partial
            else -> HealthAccess.NoAccess
        }
        DataSettingsRead(restriction, restriction == null && !busy, access,
            restriction == null && available && requiredWrites.isNotEmpty() && granted?.containsAll(requiredWrites) == true)
    }
}
