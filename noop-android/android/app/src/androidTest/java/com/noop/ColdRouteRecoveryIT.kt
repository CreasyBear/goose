package com.noop

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.noop.core.CoreRoomAdoption
import com.noop.readmodel.AdoptionState
import com.noop.ui.GooseDeepLinkBus
import com.noop.ui.GooseLinkAction
import com.noop.ui.GooseShortcut
import com.noop.ui.MainActivity
import com.noop.ui.ValidatedGooseLink
import com.noop.ui.adoptionState
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.resume
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Fresh native owners over the same scratch directory. No mounted journal or application prefs. */
@RunWith(AndroidJUnit4::class)
class ColdRouteRecoveryIT {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val directory = File(context.cacheDir, UUID.randomUUID().toString()).apply { check(mkdirs()) }

    @After fun clean() { directory.deleteRecursively() }

    private fun reopen(): ProcessWriterAdmission {
        val marker = WriterGenerationFile(directory)
        return ProcessWriterAdmission(initialGeneration = marker.read(), persistGeneration = marker::store)
    }

    private fun bus(owner: ProcessWriterAdmission) = GooseDeepLinkBus(SavedStateHandle()).apply {
        attach(directory, owner)
    }

    private fun view(uri: String, generation: Long) =
        Intent(Intent.ACTION_VIEW, Uri.parse(uri), context, MainActivity::class.java)
            .putExtra("generation", generation).addCategory("com.noop.widget.source.$generation")

    @Test fun pendingLoggerAndTodaySurviveTwoRestartsAndCannotBeConsumedTwice() {
        val owner = reopen()
        val generation = owner.advanceGeneration()
        val first = bus(owner)
        first.unlocked.value = false
        repeat(2) { first.accept(view("goose://shortcut/dose", generation)) }
        first.accept(Intent(Intent.ACTION_VIEW, Uri.parse("goose://today")))
        assertFalse(first.ready())
        assertEquals(2, first.pending.value.size)
        val second = bus(reopen())
        val logger = second.pending.value.first()
        assertEquals(GooseLinkAction.Shortcut(GooseShortcut.Dose), second.consume(logger))
        assertNull(second.consume(logger))
        val third = bus(reopen())
        val today = third.pending.value.single()
        assertEquals(GooseLinkAction.Shortcut(GooseShortcut.Today), third.consume(today))
        assertTrue(bus(reopen()).pending.value.isEmpty())
        assertEquals(generation, reopen().currentGeneration())
    }

    @Test fun rejectsWrongSourceStaleRetryAndAnOldPublicationAtDelivery() = runBlocking {
        val owner = reopen()
        val delivery = bus(owner)
        val generation = owner.currentGeneration()
        delivery.accept(view("goose://shortcut/dose", generation).putExtra("generation", generation + 1))
        delivery.accept(view("goose://today", generation).apply { removeCategory("com.noop.widget.source.$generation") })
        delivery.accept(view("goose://today", generation).apply { removeExtra("generation") })
        delivery.accept(view("goose://today", generation).putExtra("generation", "1"))
        delivery.accept(view("goose://today", generation).setAction(Intent.ACTION_SEND))
        delivery.accept(view("goose://shortcut/dose?take=1", generation))
        assertTrue(delivery.pending.value.isEmpty())
        delivery.accept(view("goose://shortcut/dose", generation))
        owner.enterSampleMode()
        owner.exitSampleMode()
        val next = reopen()
        assertEquals(generation + 2, next.currentGeneration())
        val restored = bus(next)
        assertNull(restored.consume(restored.pending.value.single()))
        restored.accept(view("goose://shortcut/dose", generation))
        assertTrue(restored.pending.value.isEmpty())
        val result = next.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, generation) { fail("stale retry") }
        assertTrue(result is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
        val link = ValidatedGooseLink.Page(GooseRoute.Stress, generation)
        assertNull(resume(link, next.currentGeneration()))
        assertEquals(GooseRoute.Stress, resume(link, generation))
        assertNull(resume(ValidatedGooseLink.Page(GooseRoute.Diagnostics, generation), generation))
    }

    @Test fun eachRestoreAdvancesBeforeImportAndNeverAgainForNestedOrScopedCalls() = runBlocking {
        val owner = reopen()
        var expected = owner.currentGeneration()
        // TooLarge retains the admitted generation for the explicit second confirmation.
        repeat(2) {
            val result = owner.admitWithLease(ProcessWriterAdmission.Kind.RESTORE, expected) { lease ->
                assertEquals(expected + 1, reopen().currentGeneration())
                owner.admit(ProcessWriterAdmission.Kind.RESTORE, lease = lease) {
                    assertEquals(expected + 1, owner.currentGeneration())
                }
                val token = owner.beginScopedRestore("fixture")
                try { owner.publishStoreGeneration(token.nextGeneration) }
                finally { owner.endScopedRestore(token) }
                owner.currentGeneration()
            }
            assertTrue(result is ProcessWriterAdmission.AdmissionResult.Executed)
            expected += 1
            assertEquals(expected, reopen().currentGeneration())
        }
    }

    @Test fun aWipeCannotReviveAnOldRemoteView() {
        val published = reopen().currentGeneration()
        assertEquals(published, reopen().currentGeneration())
        check(directory.deleteRecursively() && directory.mkdirs())
        val replacement = reopen()
        assertNotEquals(published, replacement.currentGeneration())
        val links = bus(replacement)
        links.accept(view("goose://today", published))
        assertTrue(links.pending.value.isEmpty())
    }

    @Test fun failedGenerationWriteRefusesTheImportBeforeItStarts() = runBlocking {
        var attempts = 0
        val owner = ProcessWriterAdmission(persistGeneration = {
            attempts++
            throw java.io.IOException("fixture")
        })
        val previous = owner.currentGeneration()
        var imported = false
        val failure = runCatching {
            owner.admit(ProcessWriterAdmission.Kind.RESTORE, previous) { imported = true }
        }
        assertTrue(failure.exceptionOrNull() is java.io.IOException)
        assertFalse(imported)
        assertTrue(owner.generationFailure.value)
        assertTrue(owner.isQuarantined)
        assertEquals(Long.MAX_VALUE, owner.currentGeneration())
        for (kind in listOf(ProcessWriterAdmission.Kind.LIVE_MUTATION, ProcessWriterAdmission.Kind.RESTORE)) {
            val refused = owner.admit(kind) { throw AssertionError("Quarantined writer ran") }
            assertTrue(refused is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
        }
        assertEquals(1, attempts)
        assertEquals(Long.MAX_VALUE, owner.currentGeneration())
        assertNull(owner.activeWriter.value)
        assertNull(owner.currentScopedRestoreToken())
    }

    @Test fun adoptionFailureNeverOpensTheShell() {
        assertEquals(AdoptionState.Failed, adoptionState(CoreRoomAdoption.Outcome.Failed("fixture")))
        assertEquals(AdoptionState.Open, adoptionState(CoreRoomAdoption.Outcome.NotNeeded))
        assertEquals(AdoptionState.Restart, adoptionState(CoreRoomAdoption.Outcome.Adopted(0)))
    }
}
