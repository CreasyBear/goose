package com.noop.biohack

import android.app.Application
import com.noop.ProcessWriterAdmission
import com.noop.WriterGenerationFile
import com.noop.core.CoreBiohack
import com.noop.widget.DoseDueLoop
import com.noop.widget.DoseOffer
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class JournalRestoreSessionTest {
    @get:Rule val directory = TemporaryFolder()
    private val words = CoreBiohack.JournalRestoreOffer("Journal", "Replace?", "Restore", "Cancel")
    private val done = CoreBiohack.JournalRestoreDone("Restored", "Ready", "Open")
    private val shut = CoreBiohack.JournalHoldWire("Journal", "Shut", "Choose", emptyList(), false, "Shut", "Wait")

    private fun reopen(): ProcessWriterAdmission {
        val file = WriterGenerationFile(directory.root)
        return ProcessWriterAdmission(initialGeneration = file.read(), persistGeneration = file::store)
    }

    @Test fun bothRoutesPersistBeforeReplacementAndRetireWidgetAndReminderActionsAcrossRestart() = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication()
        for (hold in listOf(shut, null)) {
            val session = JournalRestoreSession { hold }
            val owner = reopen()
            val old = owner.currentGeneration()
            val widget = DoseOffer(old, "fixture-widget", false)
            val notice = DoseOffer(old, "fixture-reminder", true)
            val checked = session.prepare(owner, hold != null) { words }
            assertEquals(old, reopen().currentGeneration())
            session.restore(owner, checked) {
                assertEquals(ProcessWriterAdmission.Kind.RESTORE, owner.activeWriter.value)
                assertEquals(old + 1, checkNotNull(owner.currentScopedRestoreToken()).nextGeneration)
                assertEquals(old + 1, reopen().currentGeneration())
                done
            }
            assertNull(owner.currentScopedRestoreToken())
            val next = reopen()
            assertEquals(old + 1, next.currentGeneration())
            for (offer in listOf(widget, notice)) {
                assertFalse(DoseDueLoop.admitted(app, offer.generation, false, next) {
                    throw AssertionError("A pre-restore action reached the dose journal")
                })
            }
            assertTrue(DoseDueLoop.admitted(app, next.currentGeneration(), false, next) { true })
            assertTrue(runCatching { session.restore(owner, checked) { done } }.isFailure)
            assertEquals(old + 1, reopen().currentGeneration())
        }
    }

    @Test fun nativeFailureReleasesTheScopeAndASecondCheckCanRecover() = runBlocking {
        val owner = reopen()
        val before = owner.currentGeneration()
        val session = JournalRestoreSession { shut }
        val first = session.prepare(owner, true) { words }
        val failed = runCatching {
            session.restore(owner, first, afterReplacement = { throw AssertionError("Settled after refusal") }) {
                throw IOException()
            }
        }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertNull(owner.activeWriter.value)
        assertNull(owner.currentScopedRestoreToken())
        assertTrue(owner.isStartupBarrierOpen)
        assertEquals(before + 1, reopen().currentGeneration())
        assertTrue(runCatching { session.restore(owner, first) { done } }.isFailure)
        val second = session.prepare(owner, true) { words }
        assertEquals(done, session.restore(owner, second) { done }.done)
        assertEquals(before + 2, reopen().currentGeneration())
    }

    @Test fun aFailedCheckAnIdenticalQuestionOrAChangedHoldCannotAuthorizeTheWrongFile() = runBlocking {
        val owner = ProcessWriterAdmission()
        var hold: CoreBiohack.JournalHoldWire? = shut
        val session = JournalRestoreSession { hold }
        val first = session.prepare(owner, true) { words }
        val second = session.prepare(owner, true) { words }
        val staleCancel = runCatching { session.cancel(owner, first) { throw AssertionError() } }
        assertTrue(staleCancel.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { session.restore(owner, first) { done } }.isFailure)
        assertTrue(runCatching { session.prepare(owner, true) { throw IOException() } }.isFailure)
        assertTrue(runCatching { session.restore(owner, second) { done } }.isFailure)
        val third = session.prepare(owner, true) { words }
        hold = null
        assertTrue(runCatching { session.restore(owner, third) { done } }.isFailure)
        assertEquals(1L, owner.currentGeneration())
        val kept = session.prepare(owner, false) { words }
        owner.enterSampleMode()
        owner.exitSampleMode()
        assertTrue(runCatching { session.restore(owner, kept) { done } }.isFailure)
        assertEquals(3L, owner.currentGeneration())
    }

    @Test fun startupQuarantineAndPersistenceFailureNeverEnterTheReplacement() = runBlocking {
        var quarantine = false
        val quarantined = ProcessWriterAdmission(isRecoveryQuarantined = { quarantine })
        val closed = ProcessWriterAdmission()
        val persistenceFailure = ProcessWriterAdmission(persistGeneration = { throw IOException() })
        for (owner in listOf(
            ProcessWriterAdmission(startupBarrier = { throw IOException() }),
            persistenceFailure,
            quarantined, closed,
        )) {
            val session = JournalRestoreSession { shut }
            val checked = session.prepare(owner, true) { words }
            // The barrier or quarantine can also change after the dialog was shown.
            if (owner === quarantined) quarantine = true
            if (owner === closed) owner.closeStartupBarrier()
            val failure = runCatching {
                session.restore(owner, checked) { throw AssertionError("Native replacement ran") }
            }.exceptionOrNull()
            if (owner === persistenceFailure) {
                // A failed read-back leaves it unknown which generation made it to disk.
                assertTrue(failure is IOException)
                assertTrue(owner.generationFailure.value)
                assertTrue(owner.isQuarantined)
                assertEquals(Long.MAX_VALUE, owner.currentGeneration())
                for (kind in listOf(ProcessWriterAdmission.Kind.LIVE_MUTATION, ProcessWriterAdmission.Kind.RESTORE)) {
                    val refused = owner.admit(kind) { throw AssertionError("Quarantined writer ran") }
                    assertTrue(refused is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
                }
                assertEquals(Long.MAX_VALUE, owner.currentGeneration())
            } else {
                assertTrue(failure is IllegalStateException)
                assertFalse(owner.generationFailure.value)
                assertEquals(owner === quarantined, owner.isQuarantined)
                assertEquals(1L, owner.currentGeneration())
            }
            assertNull(owner.activeWriter.value)
            assertNull(owner.currentScopedRestoreToken())
        }
    }

    @Test fun nestedAdmissionDoesNotWaitOrAdvanceTwice() = runBlocking {
        val owner = ProcessWriterAdmission()
        val session = JournalRestoreSession { null }
        val checked = session.prepare(owner, false) { words }
        val prior = owner.beginScopedRestore("fixture")
        try {
            assertTrue(runCatching { session.restore(owner, checked) { done } }.isFailure)
            assertEquals(1L, owner.currentGeneration())
            assertEquals(prior, owner.currentScopedRestoreToken())
        } finally {
            owner.endScopedRestore(prior)
        }
        withTimeout(5_000) {
            owner.admit(ProcessWriterAdmission.Kind.RESTORE) {
                val refusal = runCatching { session.restore(owner, checked) { done } }.exceptionOrNull()
                assertTrue(refusal is IllegalStateException)
            }
        }
        assertEquals(2L, owner.currentGeneration())
        assertTrue(runCatching { session.restore(owner, checked) { done } }.isFailure)
        assertEquals(2L, owner.currentGeneration())
    }

    @Test fun cancellationWhileQueuedStopsTheRestoreButAnAdmittedReplacementFinishes() = runBlocking {
        val owner = ProcessWriterAdmission()
        val session = JournalRestoreSession { null }
        val first = session.prepare(owner, false) { words }
        val release = CompletableDeferred<Unit>()
        val writer = launch(start = CoroutineStart.UNDISPATCHED) {
            owner.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) { release.await() }
        }
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            session.restore(owner, first) { throw AssertionError("Cancelled while queued") }
        }
        waiting.cancelAndJoin()
        release.complete(Unit)
        writer.join()
        assertEquals(1L, owner.currentGeneration())

        val second = session.prepare(owner, false) { words }
        var finished = false
        val caller = launch(start = CoroutineStart.UNDISPATCHED) {
            session.restore(owner, second) {
                yield()
                finished = true
                done
            }
        }
        caller.cancelAndJoin()
        assertTrue(finished)
        assertNull(owner.activeWriter.value)
        assertEquals(2L, owner.currentGeneration())
    }
}
