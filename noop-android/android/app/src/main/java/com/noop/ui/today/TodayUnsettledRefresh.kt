package com.noop.ui.today

/**
 * When Today re-reads the hero core while today's main sleep is unsettled.
 *
 * The core decides settledness from data (the night, the newest heart-rate sample, a confirmed wake, the 60-day
 * habit) and from the clock in one direction only: a settled night can turn `awaitingSync` 45 min after its wake,
 * but an unsettled one never turns settled by time alone (`SleepWindowSettledness.verdict`). So a clock poll
 * while unsettled only re-reads the same answer. What can settle it is new data. The scoring pass that follows
 * an offload (`CoreShadow.committedAnalysis`), a rescore, a typed Swift sleep edit or wake confirmation through `StorePort`
 * and UI-context store writes all move `CoreReaderState.dataRevision`, which is part of Today's snapshot key, so
 * Today re-reads on them without this rule (and the core's read cache is keyed by that revision).
 *
 * What is left is data that lands without moving the revision: live strap frames after waking
 * (`CoreShadow.liveFrame` and strap-transport writes do not note a change) can move the newest heart-rate sample
 * and settle the night. For that, Today re-reads once each time it returns to STARTED, the old poll's own
 * "return to the foreground" read, and while it stays STARTED it falls back to one re-read every
 * [FALLBACK_INTERVAL_MS] after its last hero read. Neither comes sooner than [TODAY_UNSETTLED_POLL_INTERVAL_MS]
 * after the last hero read, so each read misses the core's 60 s read cache. A settled day, or a Today below
 * STARTED, re-reads nothing.
 */
internal object TodayUnsettledRefresh {
    /** The fallback while unsettled and STARTED: data that moves no revision shows within this. */
    const val FALLBACK_INTERVAL_MS: Long = 10L * 60_000L

    /**
     * The delay before the re-read owed at a STARTED entry, or null when none is owed (the first entry of a
     * page: its hero read has just run). [lastHeroReadAtMs] and [nowMs] are on one monotonic clock.
     */
    fun rereadDelayMs(
        firstStart: Boolean,
        lastHeroReadAtMs: Long?,
        nowMs: Long,
        minSpacingMs: Long = TODAY_UNSETTLED_POLL_INTERVAL_MS,
    ): Long? {
        if (firstStart) return null
        val last = lastHeroReadAtMs ?: return 0L
        return (last + minSpacingMs - nowMs).coerceIn(0L, minSpacingMs)
    }

    /**
     * How long until the fallback re-read is due: 0 when [FALLBACK_INTERVAL_MS] has passed since the last hero read
     * (or none is known), otherwise the time left. Any hero read, data-driven or not, restarts the wait.
     */
    fun fallbackDelayMs(lastHeroReadAtMs: Long?, nowMs: Long, intervalMs: Long = FALLBACK_INTERVAL_MS): Long {
        val last = lastHeroReadAtMs ?: return 0L
        return (last + intervalMs - nowMs).coerceIn(0L, intervalMs)
    }
}

/** The monotonic time of Today's last hero-core read; plain (not snapshot state), so writing it recomposes nothing. */
internal class TodayHeroReadMark {
    @Volatile var atMs: Long? = null
}
