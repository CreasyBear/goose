package com.noop.ui.goose

import com.noop.ui.biohack.*

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class FoodReviewRegressionTest {
    private val day = java.time.LocalDate.of(2026, 12, 3)
    /** D48-2: see `DoseCalendarRecreationTest`; a queued AndroidUiDispatcher dispatch must not outlive the test. */
    @org.junit.After fun drainMainLooper() {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test fun deniedUndoKeepsTheTechnicalReasonOutOfTheReceipt() = runBlocking {
        val receipt = UndoableCommitReceipt("undo", day.toString(), 1000, summaryLabel = "Logged dose",
            insertedDoseIds = listOf("D"), insertedFoodIds = emptyList())
        receipt.boundRollback = { _, _ -> throw android.database.sqlite.SQLiteDatabaseLockedException("database is locked (code 5 SQLITE_BUSY)") }
        val failed = receipt.undo(1001) as IntakeUndoResult.Failed
        assertEquals(JournalFailureKind.Busy, failed.kind)
        assertFalse(failed.message.contains("SQLITE"))
        assertTrue(failed.message.contains("busy", ignoreCase = true))
    }

}
