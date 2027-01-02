package com.noop

import android.app.Application
import android.content.Context
import com.noop.biohack.JournalStart
import com.noop.core.CoreStoreAvailability.State
import com.noop.prefs.NoopPrefs
import com.noop.ui.device.Terms
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class LiveAccessTest {
    private val open = LiveAccess(true, false, true, true, State.Open, JournalStart.Known, false)

    @Test fun unresolvedOrFailedAdoptionCannotConstructOptionalReaders() {
        val host = RuntimeEnvironment.getApplication()
        val app = android.app.Instrumentation.newApplication(NoopApplication::class.java, host) as NoopApplication
        val launch = com.noop.ui.LaunchViewModel(app)
        assertNull(launch.liveViewModel())
        app.adoptionResolved(false)
        app.startLiveIfAllowed()
        assertNull(launch.liveViewModel())
        assertFalse(app.liveStartup.active)
        assertFalse(app.isRepositoryBuilt())
        assertFalse(app.isBleInitialized())
        assertNull(app.bleExecutionThreadOrNull())
    }

    @Test fun optionalLaunchWaitsForCurrentConsentAndLateReadinessAndRunsOnce() = runTest {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("launch-test", Context.MODE_PRIVATE)
        val writer = ProcessWriterAdmission()
        var facts = open
        val startup = LiveStartup {
            facts.copy(consent = NoopPrefs.consentAccepted(prefs, Terms.CURRENT_VERSION)).allows(writer)
        }
        var starts = 0
        fun attempt() { if (startup.begin()) starts++ }
        val reconnect = async(start = CoroutineStart.UNDISPATCHED) { startup.awaitAdmission() }
        attempt()
        assertTrue(NoopPrefs.commitConsent(prefs, "expired", Instant.EPOCH))
        attempt()
        assertTrue(NoopPrefs.commitConsent(prefs, Terms.CURRENT_VERSION, Instant.EPOCH))
        for (blocked in listOf(
            open.copy(startupReady = false), open.copy(adoptionReady = false),
            open.copy(store = State.Opening), open.copy(store = State.Unavailable),
            open.copy(journal = JournalStart.Asking), open.copy(journal = JournalStart.NoAnswer),
            open.copy(held = true), open.copy(safeMode = true),
        )) {
            facts = blocked
            attempt()
        }
        assertEquals(0, starts)
        assertFalse(reconnect.isCompleted)
        facts = open
        attempt()
        attempt()
        assertEquals(1, starts)
        assertTrue(reconnect.await())
        facts = open.copy(held = true)
        assertFalse(startup.awaitAdmission())
    }

    @Test fun currentDecisionCanBeRecheckedInsideTakeAndRejectsSampleRestoreAndQuarantine() = runTest {
        var quarantine = false
        val writer = ProcessWriterAdmission(isRecoveryQuarantined = { quarantine })
        val take = writer.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION) {
            assertTrue(open.allows(writer))
            assertFalse(open.copy(consent = false).allows(writer))
            assertFalse(open.copy(adoptionReady = false).allows(writer))
            val restore = writer.beginScopedRestore("fixture")
            assertFalse(open.allows(writer))
            writer.endScopedRestore(restore)
        }
        assertTrue(take is ProcessWriterAdmission.AdmissionResult.Executed)
        writer.enterSampleMode(LocalDate.of(2026, 4, 1))
        assertFalse(open.allows(writer))
        writer.exitSampleMode()
        writer.closeStartupBarrier()
        assertFalse(open.allows(writer))
        writer.openStartupBarrier()
        assertTrue(open.allows(writer))
        quarantine = true
        assertFalse(open.allows(writer))
    }
}
