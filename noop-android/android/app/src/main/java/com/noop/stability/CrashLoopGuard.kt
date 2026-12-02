package com.noop.stability

/**
 * Pure crash-loop breaker and explicit `SM-15` Stability & Maintenance lifecycle state machine
 * (Item #24, Part 4).
 *
 * Used directly by [com.noop.CrashCapture] (no duplicate uncaught exception handler!) to detect
 * rapid crash loops (`>= 3` crashes within `60 s`) and drop Goose into calm Safe Mode until the
 * owner backs up, inspects the crash trace, and exits Safe Mode.
 */
object CrashLoopGuard {
    const val DEFAULT_WINDOW_MS: Long = 60_000L
    const val DEFAULT_THRESHOLD: Int = 3
    private const val MAX_RETAINED_TIMESTAMPS: Int = 12

    data class Evaluation(
        val retainedTimestampsMs: List<Long>,
        val enterSafeMode: Boolean,
    )

    /**
     * Pure predicate: given prior crash timestamps and a new crash at [nowMs], returns `true` when
     * at least [threshold] crashes have occurred within [windowMs] (inclusive).
     */
    fun recordCrash(
        timestampsMs: List<Long>,
        nowMs: Long,
        windowMs: Long = DEFAULT_WINDOW_MS,
        threshold: Int = DEFAULT_THRESHOLD,
    ): Boolean = evaluateCrash(timestampsMs, nowMs, windowMs, threshold).enterSafeMode

    /**
     * Pure sliding-window evaluation returning both the pruned timestamp history to persist and
     * whether Safe Mode must be entered.
     */
    fun evaluateCrash(
        timestampsMs: List<Long>,
        nowMs: Long,
        windowMs: Long = DEFAULT_WINDOW_MS,
        threshold: Int = DEFAULT_THRESHOLD,
    ): Evaluation {
        val safeWindow = windowMs.coerceAtLeast(0L)
        val safeThreshold = threshold.coerceAtLeast(1)
        val cutoff = nowMs - safeWindow
        val retained = timestampsMs
            .asSequence()
            .filter { ts -> ts in cutoff..nowMs }
            .plus(nowMs)
            .sorted()
            .toList()
            .takeLast(MAX_RETAINED_TIMESTAMPS)
        return Evaluation(
            retainedTimestampsMs = retained,
            enterSafeMode = retained.size >= safeThreshold,
        )
    }

    fun encodeTimestamps(timestampsMs: List<Long>): String =
        timestampsMs.joinToString(",")

    fun decodeTimestamps(raw: String?): List<Long> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(",")
            .mapNotNull { it.trim().toLongOrNull() }
            .sorted()
            .takeLast(MAX_RETAINED_TIMESTAMPS)
    }
}

/**
 * Explicit typed `SM-15` state machine governing Crash-Loop Safe Mode and Daily Maintenance.
 */
sealed interface StabilityLifecycleState {
    data class Normal(
        val recentCrashTimestampsMs: List<Long> = emptyList(),
        val lastMaintenanceAtMs: Long? = null,
        val maintenanceRunning: Boolean = false,
        val lastSnapshotHealthy: Boolean = true,
    ) : StabilityLifecycleState

    data class SafeMode(
        val recentCrashTimestampsMs: List<Long>,
        val enteredAtMs: Long,
    ) : StabilityLifecycleState
}

sealed interface StabilityEvent {
    data class CrashObserved(val atMs: Long) : StabilityEvent
    data object ExitSafeMode : StabilityEvent
    data class MaintenanceRequested(val atMs: Long) : StabilityEvent
    data class MaintenanceCompleted(val atMs: Long, val allHealthy: Boolean) : StabilityEvent
}

data class StabilityTransition(
    val nextState: StabilityLifecycleState,
    val shouldRunMaintenance: Boolean = false,
    val refusedReason: String? = null,
)

object StabilityLifecycleReducer {
    fun step(
        state: StabilityLifecycleState,
        event: StabilityEvent,
        windowMs: Long = CrashLoopGuard.DEFAULT_WINDOW_MS,
        threshold: Int = CrashLoopGuard.DEFAULT_THRESHOLD,
    ): StabilityTransition = when (event) {
        is StabilityEvent.CrashObserved -> {
            val prior = when (state) {
                is StabilityLifecycleState.Normal -> state.recentCrashTimestampsMs
                is StabilityLifecycleState.SafeMode -> state.recentCrashTimestampsMs
            }
            val eval = CrashLoopGuard.evaluateCrash(prior, event.atMs, windowMs, threshold)
            if (eval.enterSafeMode || state is StabilityLifecycleState.SafeMode) {
                val enteredAt = (state as? StabilityLifecycleState.SafeMode)?.enteredAtMs ?: event.atMs
                StabilityTransition(
                    nextState = StabilityLifecycleState.SafeMode(
                        recentCrashTimestampsMs = eval.retainedTimestampsMs,
                        enteredAtMs = enteredAt,
                    ),
                )
            } else {
                StabilityTransition(
                    nextState = (state as StabilityLifecycleState.Normal).copy(
                        recentCrashTimestampsMs = eval.retainedTimestampsMs,
                        maintenanceRunning = false,
                    ),
                )
            }
        }

        StabilityEvent.ExitSafeMode -> StabilityTransition(
            nextState = StabilityLifecycleState.Normal(
                recentCrashTimestampsMs = emptyList(),
                lastMaintenanceAtMs = (state as? StabilityLifecycleState.Normal)?.lastMaintenanceAtMs,
                maintenanceRunning = false,
                lastSnapshotHealthy = (state as? StabilityLifecycleState.Normal)?.lastSnapshotHealthy ?: true,
            ),
        )

        is StabilityEvent.MaintenanceRequested -> when (state) {
            is StabilityLifecycleState.SafeMode -> StabilityTransition(
                nextState = state,
                shouldRunMaintenance = false,
                refusedReason = "maintenance suppressed in safe mode",
            )
            is StabilityLifecycleState.Normal -> if (state.maintenanceRunning) {
                StabilityTransition(
                    nextState = state,
                    shouldRunMaintenance = false,
                    refusedReason = "maintenance already running",
                )
            } else {
                StabilityTransition(
                    nextState = state.copy(maintenanceRunning = true),
                    shouldRunMaintenance = true,
                )
            }
        }

        is StabilityEvent.MaintenanceCompleted -> when (state) {
            is StabilityLifecycleState.SafeMode -> StabilityTransition(nextState = state)
            is StabilityLifecycleState.Normal -> StabilityTransition(
                nextState = state.copy(
                    lastMaintenanceAtMs = event.atMs,
                    maintenanceRunning = false,
                    lastSnapshotHealthy = event.allHealthy,
                ),
            )
        }
    }
}
