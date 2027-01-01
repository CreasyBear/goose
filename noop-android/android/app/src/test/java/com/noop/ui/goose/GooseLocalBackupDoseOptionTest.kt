package com.noop.ui.goose

import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash


import com.noop.ui.biohack.deleteDose
import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.DoseEvent
import com.noop.ingest.DoseCsvSnapshot
import com.noop.ui.device.CsvSummaryExport
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w390dp-h840dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseLocalBackupDoseOptionTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val compose = createComposeRule()

    @Test fun availabilityTracksOnlyActualDoses() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = context.getDatabasePath(BiohackStoreProvider.DEFAULT_DB_NAME)
        assertFalse(db.exists())
        assertFalse(DoseCsvSnapshot.hasDoses(context))
        assertFalse(db.exists())
        FakeCoreBiohackSeam.install()
        val store = BiohackStoreProvider.openOrShut(context)
        assertFalse(DoseCsvSnapshot.hasDoses(context))
        store.logDose(DoseEvent("test", "tea", "Tea", 10.0, 60, 5.0))
        assertTrue(DoseCsvSnapshot.hasDoses(context))
        assertTrue(store.deleteDose("test"))
        assertFalse(DoseCsvSnapshot.hasDoses(context))
    }

    @Test fun emptySourceKeepsTheOrdinaryExportAndNoDoseControls() {
        val snapshot = DoseCsvSnapshot.from(emptyList(), ZoneOffset.UTC)
        val choices = mutableListOf<String?>()
        val included = mutableStateOf(false)
        compose.setContent {
            GooseTheme {
                Column {
                    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
                        Column {
                            CsvSummaryExport(false, included.value, Result.success(snapshot), {}, choices::add)
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Export options").assertDoesNotExist()
        compose.onNodeWithText("Include doses").assertDoesNotExist()
        compose.onNodeWithText("Export CSV summary").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf<String?>(null), choices)
        compose.runOnIdle { included.value = true }
        compose.onNodeWithText("Export options").assertDoesNotExist()
        compose.onNodeWithText("Include doses").assertDoesNotExist()
        compose.onNodeWithText("Export CSV summary").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(null, null), choices)
    }

    @Test fun legacyJournalPlaceholderIsBlankWhileRecordedRouteSurvives() {
        val snapshot = DoseCsvSnapshot.from(listOf(
            """{"id":"a","takenAtEpochSec":0,"compoundName":"Blend","route":"ORAL","journalQuantity":{"amount":"2.50","unit":"scoops"}}""",
            """{"id":"b","takenAtEpochSec":0,"compoundName":"Tea","route":"ORAL","doseAmount":10,"doseUnit":"MG"}""",
        ), ZoneOffset.UTC)
        assertEquals(listOf(
            "1970-01-01T00:00:00Z,Blend,2.50,scoops,,,a,",
            "1970-01-01T00:00:00Z,Tea,10,mg,Oral,,b,",
        ), snapshot.confirmedCsv(snapshot.digest).lineSequence().drop(1).filter(String::isNotEmpty).toList())
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
