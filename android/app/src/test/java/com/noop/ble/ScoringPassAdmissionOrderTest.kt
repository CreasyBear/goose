package com.noop.ble

import com.noop.ProcessWriterAdmission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scoring pass waits for the start-up identity before it takes writer admission ([admitScoringPass], the order
 * `maintainSelectedStrap` runs). An identity that never arrives (a failed warm read) then holds no writer behind it.
 * Plain JVM, the real [ProcessWriterAdmission], virtual time: idleness, not a clock, decides each result.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScoringPassAdmissionOrderTest {

    @Test
    fun aPassWaitingForTheIdentityHoldsNoAdmissionAndRunsOnceTheIdentityArrives() = runTest {
        val admission = ProcessWriterAdmission()
        val identity = CompletableDeferred<Unit>()
        var scored = false
        val pass = async {
            admitScoringPass(admission, awaitIdentity = { identity.await() }) {
                scored = true
                "scored"
            }
        }
        advanceUntilIdle()
        // In the old order (admit SCORING, then await the identity inside the block) the pass holds admission here:
        // activeWriter is SCORING and the write below never completes.
        assertNull("a pass waiting for the identity holds no admission", admission.activeWriter.value)
        assertFalse(pass.isCompleted)

        val live = async { admission.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { "saved" } }
        advanceUntilIdle()
        assertTrue("another writer is not queued behind the waiting pass", live.isCompleted)
        assertEquals(
            ProcessWriterAdmission.AdmissionResult.Executed("saved", admission.currentGeneration()),
            live.await(),
        )
        assertFalse("the pass has not run before its identity", scored)

        identity.complete(Unit)
        advanceUntilIdle()
        assertTrue(scored)
        assertEquals(
            ProcessWriterAdmission.AdmissionResult.Executed("scored", admission.currentGeneration()),
            pass.await(),
        )
        assertNull(admission.activeWriter.value)
    }

    @Test
    fun aRestoreThatFinishesWhileThePassWaitsForTheIdentityMakesThePassStale() = runTest {
        val admission = ProcessWriterAdmission()
        val before = admission.currentGeneration()
        val identity = CompletableDeferred<Unit>()
        var scored = false
        val pass = async {
            admitScoringPass(admission, awaitIdentity = { identity.await() }) { scored = true }
        }
        advanceUntilIdle()
        assertTrue(admission.admit(ProcessWriterAdmission.Kind.RESTORE) { } is ProcessWriterAdmission.AdmissionResult.Executed)
        val after = admission.currentGeneration()
        assertTrue("a restore bumps the generation", after > before)

        identity.complete(Unit)
        advanceUntilIdle()
        // Capturing the generation after the wait instead of before it would admit this pass over the restored store.
        assertEquals(
            ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration(ProcessWriterAdmission.Kind.SCORING, before, after),
            pass.await(),
        )
        assertFalse(scored)
    }
}
