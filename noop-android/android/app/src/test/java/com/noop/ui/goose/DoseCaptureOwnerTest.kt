package com.noop.ui.goose


import com.noop.ui.biohack.*
import android.app.Application
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.pk.ClinicalCatalog
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DoseCaptureOwnerTest {
    /** D48-2: see `DoseCalendarRecreationTest`; a queued AndroidUiDispatcher dispatch must not outlive the test. */
    @org.junit.After fun drainMainLooper() {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private val context = RuntimeEnvironment.getApplication()
    private val spec = ClinicalCatalog.CAFFEINE
    private val backend = CoreFoodIntakeBackend(context)
    private val day = "2026-12-02"

    @Test fun coffeeSearchSelectsCaffeineOffline() {
        val other = spec.copy(id = "authored-coffee", name = "Coffee")
        val choices = listOf(other, spec)
        assertEquals(listOf(spec.id), filterCompoundsForPicker(listOf(spec), "  CoFfEe  ").map { it.id })
        assertEquals(listOf(other, spec), filterCompoundsForPicker(choices, "Coffee"))
        assertEquals(listOf(spec), filterCompoundsForPicker(choices, "Caffeine"))
        assertEquals(choices, filterCompoundsForPicker(choices, " "))
        assertTrue(filterCompoundsForPicker(choices, "absent").isEmpty())
    }

    @Test fun unreadablePendingRowIsSkippedAndVaultImportDropsPendingRows() {
        FakeCoreBiohackSeam.openStore(context, "pending-src.sqlite").use { src ->
            src.saveRecovery("unknown", """{"kind":"fromANewerBuild"}""")
            src.saveRecovery("broken", """{"kind":"acceptedDose","draft":"x","day":"d","at":1}""")
            assertTrue(pendingIntakeReceipts(src, backend, 1L, ZoneOffset.UTC, Dispatchers.Unconfined).isEmpty())
            FakeCoreBiohackSeam.openStore(context, "pending-dst.sqlite").use { dst ->
                dst.importBackupJson(src.exportBackupJson(1))
                assertTrue(dst.recoveries().isEmpty())
            }
        }
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
