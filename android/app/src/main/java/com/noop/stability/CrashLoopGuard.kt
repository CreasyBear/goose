package com.noop.stability

/**
 * Pure crash-loop breaker: the crash-window predicate and timestamp codec of `SM-15` Stability & Maintenance
 * (Item #24, Part 4). Daily maintenance runs in `GooseMaintenanceEngine` and `GooseSchedulerPolicy`.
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
