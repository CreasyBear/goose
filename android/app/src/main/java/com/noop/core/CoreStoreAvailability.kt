package com.noop.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update

/**
 * Whether this process has the core's store, and how often it may be opened again after an open failed.
 *
 * **States.** [State.Opening] until an open succeeds or every open has failed for long enough. [State.Open] once an open
 * succeeded, by any path: the core cannot close its store again, so nothing leaves it. [State.Unavailable] once the opens
 * made through [open] have all failed for [unavailableAfterMs] (10 s) since the first failure, with no success between and
 * none still running; never while the restore latch refuses writes ([CoreStoreLatch]: the restart surface owns that case).
 * A slow open has not failed: while it runs the state stays [State.Opening], however long a migration takes; after the
 * state reached [State.Unavailable], an open that has run longer than the last failed open plus [SLOW_OPEN_MS] (1 s)
 * reads [State.Opening] until it ends. A retry that fails as slowly as the last one never gets there, so the screen does
 * not blink to the shell on a full disk whose copy fails after many seconds.
 *
 * **Pacing.** Every opener of the store goes through [open] (`CoreShadowHost.openStore`). Before any failure every caller
 * opens, exactly as before this existed (they queue on the core's own start-up lock); a caller still queued there behind
 * an open that failed does not start another one (the `mayStart` check). After a failure, one open runs at a time and a new one
 * starts only [cooldownMs] (30 s) after the last failure ended, or at once after [allowAttemptNow]: every other caller is
 * refused at once and gets "no store" without opening. The start-up identity's warm read calls [allowAttemptNow] before
 * each of its retries (250 ms … 8 s, then every 30 s), so its own attempts are the ones that re-open; a full disk is asked
 * for a copy of the store at that rate, not on every read or strap connect; and any other caller still gets one open per
 * cooldown once the warm read has stopped.
 *
 * **Cost.** `CoreShadowHost.openStore` touches this only when the store is not running: one volatile read and one
 * compare-and-set before the open, one compare-and-set inside the core's start-up lock, and one after. A call with the
 * store running never reads or writes it. Each change is one atomic compare-and-set of an
 * immutable record; nothing here waits, sleeps or takes a lock, and the clock and latch are read before the write.
 */
class CoreStoreAvailability(
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val refusesWrites: () -> Boolean = { CoreStoreLatch.process.refusesWrites },
    private val isOpen: () -> Boolean = { CoreRuntime.running },
    private val cooldownMs: Long = COOLDOWN_MS,
    private val unavailableAfterMs: Long = UNAVAILABLE_AFTER_MS,
) {
    enum class State { Opening, Open, Unavailable }

    private data class Record(
        val state: State = State.Opening,
        /** When the first counted failure ended (the [now] clock); null before any. */
        val firstFailureAt: Long? = null,
        /** After a failure, no new open starts before this ([now] clock). */
        val nextAttemptAt: Long = Long.MIN_VALUE,
        /** Opens begun with [beginAttempt] that have not ended. */
        val inFlight: Int = 0,
        /** Whole-store opens started so far, counted inside the core's start-up lock ([open]'s `mayStart`). */
        val starts: Int = 0,
        /** When the oldest open still in flight began ([now] clock); null while none is. */
        val attemptStartedAt: Long? = null,
        /** How long the last counted failed open ran, in ms: a re-open must outlast it to read as working. */
        val lastFailedMs: Long = 0L,
    )

    private val record = MutableStateFlow(Record())

    /** JVM unit tests only ([quietForTest]): every open runs as the plain call, neither paced nor counted. */
    @Volatile private var quiet = false

    /** The state now. */
    val state: State get() = reading(record.value)

    private fun reading(r: Record): State = when (r.state) {
        State.Open -> State.Open
        State.Opening -> if (isOpen()) State.Open else State.Opening
        State.Unavailable -> when {
            isOpen() -> State.Open
            refusesWrites() -> State.Opening
            // A re-open that has run longer than the last failed open plus [SLOW_OPEN_MS] is working (a migration after
            // the person freed space must write the whole store, so it outruns the copy that failed when the disk filled):
            // the screen must not say the data can't be opened over it, nor offer a restart that would kill it. A retry
            // that fails as the last one did, fast or slow, stays under the bound, so the screen never blinks to the shell.
            r.slowOpenRunning(now()) -> State.Opening
            else -> State.Unavailable
        }
    }

    private fun Record.slowOpenRunning(t: Long): Boolean {
        val due = workingFrom() ?: return false
        return t >= due
    }

    /** When an open in flight after Unavailable starts to read as working; null while none is in flight. */
    private fun Record.workingFrom(): Long? {
        val startedAt = attemptStartedAt ?: return null
        return if (inFlight > 0) startedAt + lastFailedMs + SLOW_OPEN_MS else null
    }

    /**
     * Runs one open of the store, paced. Every opener comes here (`CoreShadowHost.openStore`, when the store is not
     * running). [attempt] opens the store and must call the `mayStart` it is given inside the core's start-up lock, just
     * before the whole-store open starts, and open nothing when it answers false. False means another caller started a
     * whole-store open after this one was let in; holding the lock with the store still not open, that open failed, and
     * this caller (queued on the lock behind it) must not run another. Refused here or there, the caller gets false, the
     * answer a failed open gives. Each check is one non-blocking compare-and-set: no lock of its own, no wait.
     */
    fun open(attempt: (mayStart: () -> Boolean) -> Boolean): Boolean {
        if (quiet) return attempt { true }
        val ticket = begin() ?: return false
        var skipped = false
        val opened = try {
            attempt { mayStart(ticket).also { if (!it) skipped = true } }
        } catch (failure: Throwable) {
            endAttempt(opened = null)
            throw failure
        }
        // A caller stopped inside the lock opened nothing: it is not a failure of the store and starts no cooldown.
        endAttempt(if (skipped) null else opened)
        return opened
    }

    /**
     * Before an open of the store that is not running. True: this caller opens now and must then call [endAttempt]. False:
     * a failed open is cooling down or another open is running, and the caller has no store.
     */
    fun beginAttempt(): Boolean = begin() != null

    /** Inside the core's start-up lock: true, and counted, when no whole-store open started since [ticket]. */
    private fun mayStart(ticket: Int): Boolean {
        while (true) {
            val r = record.value
            if (r.starts != ticket) return false
            if (record.compareAndSet(r, r.copy(starts = r.starts + 1))) return true
        }
    }

    /** [beginAttempt], answering the count of opens started when it let the caller in (null: refused). */
    private fun begin(): Int? {
        val t = now()
        val latched = refusesWrites()
        while (true) {
            val r = record.value
            val letIn = r.state == State.Open || r.firstFailureAt == null || (r.inFlight == 0 && t >= r.nextAttemptAt)
            val next = if (letIn) {
                r.copy(inFlight = r.inFlight + 1, attemptStartedAt = r.attemptStartedAt ?: t)
            } else {
                r.promoted(t, latched)
            }
            if (record.compareAndSet(r, next)) return if (letIn) r.starts else null
        }
    }

    /**
     * Ends an open begun with [beginAttempt]: [opened] true when the store opened, false when the open failed, null when it
     * threw (not counted as a failure of the store: the caller rethrows it as it always did). A failure refused by the
     * restore latch is not counted either.
     */
    fun endAttempt(opened: Boolean?) {
        val t = now()
        val latched = refusesWrites()
        record.update { r ->
            val left = (r.inFlight - 1).coerceAtLeast(0)
            val ended = r.copy(inFlight = left, attemptStartedAt = if (left == 0) null else r.attemptStartedAt)
            when {
                opened == true || r.state == State.Open -> ended.copy(state = State.Open)
                opened == null || latched -> ended
                else -> ended.copy(
                    firstFailureAt = r.firstFailureAt ?: t,
                    nextAttemptAt = t + cooldownMs,
                    lastFailedMs = (t - (r.attemptStartedAt ?: t)).coerceAtLeast(0L),
                ).promoted(t, latched = false)
            }
        }
    }

    /** The next open may start now, whatever the cooldown: the start-up identity's warm read, before each retry. */
    fun allowAttemptNow() {
        record.update { r -> if (r.firstFailureAt == null || r.state == State.Open) r else r.copy(nextAttemptAt = Long.MIN_VALUE) }
    }

    /** Opening becomes Unavailable when 10 s of failures ran out with nothing in flight and the latch open. */
    private fun Record.promoted(t: Long, latched: Boolean): Record {
        val since = firstFailureAt ?: return this
        val due = state == State.Opening && inFlight == 0 && !latched && t - since >= unavailableAfterMs
        return if (due) copy(state = State.Unavailable) else this
    }

    private fun promote() {
        val t = now()
        val latched = refusesWrites()
        record.update { it.promoted(t, latched) }
    }

    /** Suspends until the [now] clock reaches [at]. */
    private suspend fun waitUntil(at: Long) {
        while (true) {
            val wait = at - now()
            if (wait <= 0L) return
            delay(wait)
        }
    }

    /**
     * The state as a screen reads it: again whenever the record or [signals] change (the store's revision, which every
     * open ticks, and the restore latch); once more when the 10 s since the first failure run out, so the change to
     * [State.Unavailable] does not wait for the next caller; and once more when a re-open after it has outlasted the last
     * failed open by [SLOW_OPEN_MS], so a working migration reads [State.Opening].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun states(signals: Flow<Any?>): Flow<State> =
        combine(record, signals) { r, _ -> r }
            .transformLatest { r ->
                emit(reading(r))
                val since = r.firstFailureAt
                val working = r.workingFrom()
                if (r.state == State.Opening && since != null && r.inFlight == 0) {
                    waitUntil(since + unavailableAfterMs)
                    promote()
                    emit(reading(record.value))
                } else if (r.state == State.Unavailable && working != null) {
                    waitUntil(working)
                    emit(reading(record.value))
                }
            }
            .distinctUntilChanged()

    /**
     * What the arrival gate draws: true only while the state reads [State.Unavailable], each change once. It ends once the
     * store is open (nothing leaves Open), so after that no revision tick runs anything for it on Main. On a normal start it
     * emits only false, the value the gate starts from, and completes.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun unavailable(signals: Flow<Any?>): Flow<Boolean> = states(signals)
        .transformWhile { state ->
            emit(state == State.Unavailable)
            state != State.Open
        }
        .distinctUntilChanged()

    /** JVM tests only: back to a fresh process's state, so a failure one test recorded does not pace the next test. */
    internal fun resetForTest() {
        record.value = Record()
    }

    /**
     * JVM unit tests only, from the application they run on, before its start-up. They have no core, so every open fails
     * at once; counted in [process], those failures (every test's start-up makes some) would turn it Unavailable 10 s
     * into the suite, and every later test that draws the shell would get the unavailable screen. Quiet, [open] runs each
     * attempt as the plain call it was before any pacing, nothing is counted, and the state starts afresh: it reads
     * Opening for the whole run.
     */
    internal fun quietForTest() {
        quiet = true
        resetForTest()
    }

    companion object {
        /** Every open has failed for this long, with none running: the store is unavailable. */
        const val UNAVAILABLE_AFTER_MS = 10_000L

        /**
         * A re-open after the state reached Unavailable that has run this much longer than the last failed open reads
         * Opening: it is working, not failing.
         */
        const val SLOW_OPEN_MS = 1_000L

        /** After a failed open, the next open by a caller other than the warm read's retry waits this long. */
        const val COOLDOWN_MS = 30_000L

        /** The process's state for `files/core/noop-core.sqlite`, fed by every open (`CoreShadowHost.openStore`). */
        val process = CoreStoreAvailability()

        /** Whether the arrival gate shows the unavailable screen now: the value to start [processUnavailable] from. */
        fun processUnavailableNow(): Boolean = process.state == State.Unavailable

        /** [unavailable] for [process]: what the arrival gate draws, from [processUnavailableNow]. */
        fun processUnavailable(): Flow<Boolean> =
            process.unavailable(merge(CoreRuntime.dataRevision, CoreStoreLatch.process.state))
    }
}
