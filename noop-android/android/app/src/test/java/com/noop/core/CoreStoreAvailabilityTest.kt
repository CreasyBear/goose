package com.noop.core

import com.noop.core.CoreStoreAvailability.State
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The state of the core's store and the pacing of every open of it after a failure ([CoreStoreAvailability]). Plain JVM:
 * the real class with an injected clock, restore latch and "opened by another path"; the screen's flow runs in virtual
 * time on that same clock, so time alone decides, never a sleep.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoreStoreAvailabilityTest {

    private var latched = false
    private var openElsewhere = false

    private fun availability(clock: () -> Long, cooldownMs: Long = CoreStoreAvailability.COOLDOWN_MS) =
        CoreStoreAvailability(
            now = clock,
            refusesWrites = { latched },
            isOpen = { openElsewhere },
            cooldownMs = cooldownMs,
        )

    private fun CoreStoreAvailability.failOnce() {
        assertTrue("the open was allowed", beginAttempt())
        endAttempt(false)
    }

    private fun TestScope.screen(a: CoreStoreAvailability, signals: MutableStateFlow<Long>): MutableList<State> {
        val seen = mutableListOf<State>()
        backgroundScope.launch { a.states(signals).collect { seen += it } }
        runCurrent()
        return seen
    }

    @Test
    fun unavailableOnlyAfterTenSecondsOfFailuresAndOpenOnTheFirstSuccess() {
        var t = 0L
        val a = availability({ t }, cooldownMs = 0L)
        assertEquals(State.Opening, a.state)
        a.failOnce()
        assertEquals("one failure", State.Opening, a.state)
        t = 9_999L
        a.failOnce()
        assertEquals("failing for 9,999 ms", State.Opening, a.state)
        t = 10_000L
        a.failOnce()
        assertEquals("failing for 10 s", State.Unavailable, a.state)
        t = 10_500L
        assertTrue(a.beginAttempt())
        a.endAttempt(true)
        assertEquals(State.Open, a.state)
        // The core cannot close its store: nothing leaves Open.
        t = 60_000L
        a.endAttempt(false)
        assertEquals(State.Open, a.state)
    }

    @Test
    fun aFailureRefusedByTheRestoreLatchIsNeverUnavailable() {
        var t = 0L
        latched = true
        val a = availability({ t }, cooldownMs = 0L)
        a.failOnce()
        t = 20_000L
        a.failOnce()
        t = 60_000L
        a.failOnce()
        assertEquals("latch refusals are the restart surface's case", State.Opening, a.state)

        latched = false
        t = 0L
        val b = availability({ t }, cooldownMs = 0L)
        b.failOnce()
        t = 10_000L
        b.failOnce()
        assertEquals(State.Unavailable, b.state)
        latched = true
        assertEquals("not while the latch is set", State.Opening, b.state)
    }

    @Test
    fun beforeAnyFailureEveryCallerOpensThenOnePerCooldownAndTheOthersAtOnceGetNoStore() {
        var t = 0L
        val a = availability({ t })
        // The normal start: callers that arrive together all open, as they did before this existed.
        assertTrue(a.beginAttempt())
        assertTrue(a.beginAttempt())
        assertTrue(a.beginAttempt())
        a.endAttempt(false)
        a.endAttempt(false)
        a.endAttempt(false)
        t = 1_000L
        assertFalse("cooling down", a.beginAttempt())
        t = 29_999L
        assertFalse("still cooling down", a.beginAttempt())
        t = 30_000L
        assertTrue("one caller opens", a.beginAttempt())
        assertFalse("a second is refused while it runs", a.beginAttempt())
        t = 45_000L
        assertFalse("past the cooldown, still refused while the open runs", a.beginAttempt())
        a.endAttempt(false)
        assertEquals(State.Unavailable, a.state)
        t = 74_999L
        assertFalse("the cooldown runs from the end of the last failure", a.beginAttempt())
        t = 75_000L
        assertTrue(a.beginAttempt())
    }

    @Test
    fun theWarmRetryOpensWhateverTheCooldown() {
        var t = 0L
        val a = availability({ t })
        a.allowAttemptNow()
        a.failOnce()
        t = 250L
        assertFalse(a.beginAttempt())
        a.allowAttemptNow()
        assertTrue("the retry opens at 250 ms", a.beginAttempt())
        a.endAttempt(false)
        t = 251L
        assertFalse("and the cooldown starts again from its failure", a.beginAttempt())
    }

    @Test
    fun twoOpenersInsideOneCooldownAfterAFailureMakeOneAttempt() {
        var t = 0L
        val a = availability({ t })
        var attempts = 0
        // An opener as `CoreShadowHost.openStore` runs one: the check inside the lock, then the whole-store open (failing).
        val failingOpen: (() -> Boolean) -> Boolean = { mayStart -> if (!mayStart()) false else { attempts += 1; false } }
        assertFalse(a.open(failingOpen))
        assertEquals("the first open ran", 1, attempts)
        // Inside the cooldown: a strap connect, then a screen read. Neither opens; both get "no store".
        t = 5_000L
        assertFalse(a.open(failingOpen))
        assertFalse(a.open(failingOpen))
        assertEquals("no open inside the cooldown", 1, attempts)
        // The warm retry re-opens, and a second opener right after it is inside the new cooldown: one more attempt.
        t = 7_750L
        a.allowAttemptNow()
        assertFalse(a.open(failingOpen))
        assertFalse(a.open(failingOpen))
        assertEquals("one attempt for the two openers", 2, attempts)
    }

    @Test
    fun aCallerQueuedOnTheStartupLockBehindAFailedOpenOpensNothing() {
        var t = 0L
        val a = availability({ t })
        val startupLock = Any()
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val secondLetIn = java.util.concurrent.CountDownLatch(1)
        val secondAnswer = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        // Both are let in before any failure (the normal start); the second then waits on the lock the first holds, as a
        // caller of `CoreShadowHost.openStore` waits on `CoreShadow.startupLock`.
        val second = Thread {
            secondAnswer.set(
                a.open { mayStart ->
                    secondLetIn.countDown()
                    synchronized(startupLock) { if (!mayStart()) false else { attempts.incrementAndGet(); false } }
                },
            )
        }
        val first = a.open { mayStart ->
            synchronized(startupLock) {
                second.start()
                secondLetIn.await()
                assertTrue(mayStart())
                attempts.incrementAndGet()
                false
            }
        }
        second.join()
        assertFalse(first)
        assertEquals("the queued caller gets the answer of a failed open", false, secondAnswer.get())
        // Without the check inside the lock the second ran its own whole-store open right after the first failed: 2.
        assertEquals("one whole-store open for the two", 1, attempts.get())
        // The second opened nothing, so it restarted no cooldown: the first failure's window ends at 30 s.
        t = 29_999L
        assertFalse(a.beginAttempt())
        t = 30_000L
        assertTrue(a.beginAttempt())
    }

    @Test
    fun aResetForTestsForgetsARecordedFailure() {
        var t = 0L
        val a = availability({ t })
        a.failOnce()
        t = 10_000L
        assertFalse("cooling down", a.beginAttempt())
        a.resetForTest()
        // Fails if the reset kept the failure: the next test in the same JVM would be refused for 30 s.
        assertEquals(State.Opening, a.state)
        assertTrue(a.beginAttempt())
    }

    @Test
    fun aCoreThatDidNotLoadCountsAsAStoreThatCannotOpen() {
        var t = 0L
        val a = availability({ t })
        // With no core `CoreShadow.openStore` answers false before the start-up lock: `mayStart` is never asked.
        val noCore: (() -> Boolean) -> Boolean = { false }
        assertFalse(a.open(noCore))
        t = 10_000L
        assertFalse("refused at once inside the cooldown: nothing to copy, nothing to pace", a.open(noCore))
        // Before this, an open with no core was neither counted nor paced: the person saw an empty shell for ever.
        assertEquals("the screen after the usual 10 s", State.Unavailable, a.state)
    }

    @Test
    fun aQuietStateForJvmTestsRunsEveryOpenUncountedAndStaysOpening() {
        var t = 0L
        val a = availability({ t })
        a.failOnce()
        a.quietForTest()
        var attempts = 0
        val noCore: (() -> Boolean) -> Boolean = { mayStart -> attempts++; assertTrue(mayStart()); false }
        assertFalse(a.open(noCore))
        t = 10_000L
        assertFalse(a.open(noCore))
        t = 20_000L
        assertFalse(a.open(noCore))
        // Fails if quiet still paced: the opens at 10 s and 20 s would be refused inside the cooldown (attempts 1).
        assertEquals("every open runs, none refused", 3, attempts)
        // Fails if quiet still counted or kept the earlier failure: the state would read Unavailable from 10 s.
        assertEquals("never the unavailable screen", State.Opening, a.state)
        assertTrue("the earlier failure was forgotten: no cooldown", a.beginAttempt())
    }

    @Test
    fun anOpenThatThrowsIsNotCountedAgainstTheStore() {
        var t = 0L
        val a = availability({ t })
        assertTrue(a.beginAttempt())
        a.endAttempt(null)
        t = 20_000L
        assertTrue("no cooldown: nothing failed", a.beginAttempt())
        a.endAttempt(null)
        assertEquals(State.Opening, a.state)
    }

    @Test
    fun aSlowOpenStaysOpeningHoweverLongItRuns() = runTest {
        val a = availability({ testScheduler.currentTime })
        val seen = screen(a, MutableStateFlow(0L))
        // The first open is a migration of five minutes on a large store.
        assertTrue(a.beginAttempt())
        advanceTimeBy(300_000L)
        runCurrent()
        assertEquals(listOf(State.Opening), seen)
        a.endAttempt(true)
        runCurrent()
        assertEquals(listOf(State.Opening, State.Open), seen)
    }

    @Test
    fun aSlowRetryAfterAFailureStaysOpeningWhileItRuns() = runTest {
        val a = availability({ testScheduler.currentTime })
        val seen = screen(a, MutableStateFlow(0L))
        a.failOnce()
        advanceTimeBy(250L)
        a.allowAttemptNow()
        assertTrue(a.beginAttempt())
        advanceTimeBy(300_000L)
        runCurrent()
        assertEquals("an open still running has not failed", listOf(State.Opening), seen)
        a.endAttempt(true)
        runCurrent()
        assertEquals(listOf(State.Opening, State.Open), seen)
    }

    @Test
    fun afterFastFailuresAReOpenStillRunningAt2SecondsReadsOpeningAndOpenWhenItSucceeds() = runTest {
        val a = availability({ testScheduler.currentTime })
        val seen = screen(a, MutableStateFlow(0L))
        a.failOnce()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(listOf(State.Opening, State.Unavailable), seen)

        // The warm retry at 15.75 s fails in 250 ms: the screen stays.
        advanceTimeBy(5_750L)
        a.allowAttemptNow()
        assertTrue(a.beginAttempt())
        advanceTimeBy(250L)
        runCurrent()
        a.endAttempt(false)
        runCurrent()
        assertEquals(listOf(State.Opening, State.Unavailable), seen)

        // The person frees space at 30 s; the retry at 45.75 s starts a migration of three minutes. It reads as working
        // once it has outlasted the last failed open (250 ms) by SLOW_OPEN_MS: at 1.25 s.
        advanceTimeBy(45_750L - 16_000L)
        a.allowAttemptNow()
        assertTrue(a.beginAttempt())
        advanceTimeBy(250L + CoreStoreAvailability.SLOW_OPEN_MS - 1L)
        runCurrent()
        assertEquals("under the bound", listOf(State.Opening, State.Unavailable), seen)
        advanceTimeBy(1L)
        runCurrent()
        // Before F2, "Your data can't be opened" and Restart stayed over the working migration until it ended.
        assertEquals("a working re-open reads Opening", listOf(State.Opening, State.Unavailable, State.Opening), seen)
        advanceTimeBy(2_000L - 1_250L)
        runCurrent()
        assertEquals("still running at 2 s", State.Opening, a.state)
        advanceTimeBy(180_000L - 2_000L)
        runCurrent()
        assertEquals(State.Opening, a.state)
        a.endAttempt(true)
        runCurrent()
        assertEquals(listOf(State.Opening, State.Unavailable, State.Opening, State.Open), seen)
    }

    @Test
    fun opensThatEachFailAfter20SecondsKeepTheScreenThroughThreeRetriesAndNeverBlinkToTheShell() = runTest {
        val a = availability({ testScheduler.currentTime })
        val seen = screen(a, MutableStateFlow(0L))
        // A full disk: every open copies the store until the disk fills, and fails after 20 s.
        assertTrue(a.beginAttempt())
        advanceTimeBy(20_000L)
        runCurrent()
        a.endAttempt(false)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(listOf(State.Opening, State.Unavailable), seen)
        repeat(3) { retry ->
            a.allowAttemptNow()
            assertTrue(a.beginAttempt())
            // 21 s is the bound (the last failure's 20 s plus 1 s): each retry fails just before it, at 20 s.
            advanceTimeBy(19_999L)
            runCurrent()
            assertEquals("retry ${retry + 1}, mid-copy", State.Unavailable, a.state)
            advanceTimeBy(1L)
            runCurrent()
            a.endAttempt(false)
            runCurrent()
            advanceTimeBy(250L)
            runCurrent()
        }
        // Before this, each retry read Opening after 1 s: the screen and the empty shell took turns, every retry.
        assertEquals("never Opening: no blink", listOf(State.Opening, State.Unavailable), seen)
        assertEquals(State.Unavailable, a.state)
    }

    @Test
    fun onANormalStartTheGateGetsOnlyFalseAndTheFlowEndsOnceTheStoreIsOpen() = runTest {
        val a = availability({ testScheduler.currentTime })
        val drawn = mutableListOf<Boolean>()
        val gate = backgroundScope.launch { a.unavailable(MutableStateFlow(0L)).collect { drawn += it } }
        runCurrent()
        assertTrue(a.beginAttempt())
        a.endAttempt(true)
        runCurrent()
        // The value the gate starts from is false too, so the screen above it never recomposes for this.
        assertEquals(listOf(false), drawn)
        // Fails if the flow kept running after Open: every revision tick would restart work on Main.
        assertTrue("the flow ended once the store opened", gate.isCompleted)
    }

    @Test
    fun theGateGetsTrueWhileUnavailableAndFalseOnceTheStoreOpens() = runTest {
        val a = availability({ testScheduler.currentTime })
        val drawn = mutableListOf<Boolean>()
        val gate = backgroundScope.launch { a.unavailable(MutableStateFlow(0L)).collect { drawn += it } }
        runCurrent()
        a.failOnce()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(listOf(false, true), drawn)
        a.allowAttemptNow()
        assertTrue(a.beginAttempt())
        a.endAttempt(true)
        runCurrent()
        assertEquals(listOf(false, true, false), drawn)
        assertTrue(gate.isCompleted)
    }

    @Test
    fun theScreenTurnsUnavailableTenSecondsAfterTheFirstFailureAndOpenWhenTheStoreOpensElsewhere() = runTest {
        val revision = MutableStateFlow(0L)
        val a = availability({ testScheduler.currentTime })
        val seen = screen(a, revision)
        a.failOnce()
        runCurrent()
        advanceTimeBy(9_999L)
        runCurrent()
        assertEquals(listOf(State.Opening), seen)
        // No caller comes: time alone turns it.
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(State.Opening, State.Unavailable), seen)
        // Another path (Today's own open) opens the store; its open ticks the revision.
        openElsewhere = true
        revision.value = 1L
        runCurrent()
        assertEquals(listOf(State.Opening, State.Unavailable, State.Open), seen)
    }
}
