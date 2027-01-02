package com.noop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.corebridge.MarkersAndECGAdapter
import com.noop.corebridge.MarkersAndECGAdapter.Recording
import com.noop.data.GoldenFixtureLoader
import com.noop.ui.ECGArchivePage
import com.noop.ui.ECGCapturePage
import com.noop.ui.ECGCapturePageIntent
import com.noop.ui.ECGDetailPage
import com.noop.ui.ECGDetailPageIntent
import com.noop.ui.ECGRead
import com.noop.ui.MarkerLibrary
import com.noop.ui.biohack.markerHistory
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.device.ECGDeleteQuestion
import com.noop.ui.device.EcgCaptureLifetime
import com.noop.mgcore.CapturePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class MarkerAndECGIT {
    @get:Rule val compose = createComposeRule()

    private fun draws(id: String) =
        GoldenFixtureLoader.loadV4(InstrumentationRegistry.getInstrumentation().targetContext, id).trends.biomarkerDraws

    @Test fun frozenHistoryUsesSourceUnitsAndPreviousDraw() {
        val source = draws("07_dense_mixed_models").filter { it.markerKey == "apob" }
        val read = markerHistory(emptyList(), emptyList(), source.reversed(), "apob")
        val history = read.histories.getValue("apob")
        assertEquals(listOf("2026-12-17", "2026-11-19", "2026-10-15", "2026-09-10"), history.map { it.day })
        assertEquals(listOf("68 mg/dL", "75 mg/dL", "84 mg/dL", "96 mg/dL"), history.map { it.result })
        assertEquals(listOf("-7 mg/dL vs 2026-11-19", "-9 mg/dL vs 2026-10-15", "-12 mg/dL vs 2026-09-10", null),
            history.map { it.delta })
        compose.setContent { GooseTheme { MarkerLibrary(read) {} } }
        compose.onNodeWithTag("marker.delta.apob.2026-12-17").assertExists()
        val missing = markerHistory(emptyList(), emptyList(), source.filter { it.date != "2026-11-19" }, "apob")
        assertNull(missing.histories.getValue("apob").first().delta)
        val mixed = source.map { if (it.date == "2026-11-19") it.copy(unit = "mg/L") else it }
        val changed = markerHistory(emptyList(), emptyList(), mixed, "apob").histories.getValue("apob")
        assertEquals("75 mg/L", changed[1].result)
        assertNull(changed.first().delta)
    }

    @Test fun frozenLimitKeepsItsTextAndSpokenDirectionAndBlocksBothDeltas() {
        val source = draws("07_dense_mixed_models")
        val apob = source.filter { it.markerKey == "apob" }
        val limited = apob.map {
            if (it.date == "2026-11-19") it.copy(value = 0.5, valueText = "<0.50") else it
        }
        val qualitative = source.first { it.markerKey == "hla_b27" }
        val read = markerHistory(emptyList(), emptyList(), limited + qualitative, "apob")
        val rows = read.histories.getValue("apob")
        assertEquals("<0.50 mg/dL", rows[1].result)
        assertNull(rows[1].delta)
        assertNull(rows[0].delta)
        assertEquals("-12 mg/dL vs 2026-09-10", rows[2].delta)
        assertEquals(qualitative.valueText, read.histories.getValue("hla_b27").first().value)
        compose.setContent { GooseTheme { MarkerLibrary(read) {} } }
        compose.onNodeWithContentDescription("Less than 0.50 mg/dL", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("marker.delta.apob.2026-12-17").assertDoesNotExist()
        compose.onNodeWithTag("marker.delta.apob.2026-11-19").assertDoesNotExist()
    }

    @Test fun emptySnapshotHasNoPlaceholderResults() {
        val read = markerHistory(emptyList(), emptyList(), draws("00_zero_compounds"), "apob")
        compose.setContent { GooseTheme { MarkerLibrary(read) {} } }
        compose.onNodeWithTag("markers.empty").assertExists()
        compose.onNodeWithTag("marker.apob").assertDoesNotExist()
    }

    @Test fun sampleCannotCaptureExportOrDelete() {
        val read = ECGRead(sample = true, selected = ECGRead.Strip("r1", 3, 62))
        compose.setContent {
            GooseTheme {
                androidx.compose.foundation.layout.Column {
                    ECGArchivePage(read) { error("Archive action in Sample") }
                    ECGDetailPage(read) { error("Detail action in Sample") }
                    ECGCapturePage(read) { error("Unexpected capture") }
                }
            }
        }
        compose.onNodeWithTag("ecg.record").assertIsNotEnabled()
        compose.onNodeWithTag("ecg.start").assertIsNotEnabled()
        compose.onNodeWithTag("ecg.controls").assertDoesNotExist()
        compose.onNodeWithTag("ecg.delete").assertDoesNotExist()
        compose.onNodeWithTag("ecg.backup").assertDoesNotExist()
    }

    @Test fun recordingRequiresLiveBondConsentAndIdleTransfer() {
        fun gate(sample: Boolean = false, connected: Boolean = true, mg: Boolean = true,
                 busy: Boolean = false, consent: Boolean = true) =
            MarkersAndECGAdapter.recording(sample, connected, mg, busy, consent)
        assertEquals(Recording.SAMPLE, gate(sample = true))
        assertEquals(Recording.OFFLINE, gate(connected = false))
        assertEquals(Recording.NEEDS_MG, gate(mg = false))
        assertEquals(Recording.BUSY, gate(busy = true))
        assertEquals(Recording.NEEDS_CONSENT, gate(consent = false))
        assertEquals(Recording.READY, gate())
        val events = mutableListOf<ECGCapturePageIntent>()
        compose.setContent {
            GooseTheme {
                var active by remember { mutableStateOf(false) }
                ECGCapturePage(ECGRead(sample = false, canStop = active)) {
                    events += it
                    active = it == ECGCapturePageIntent.Start
                }
            }
        }
        compose.onNodeWithTag("ecg.start").performClick()
        compose.onNodeWithTag("ecg.stop").performClick()
        compose.onNodeWithTag("ecg.close").performClick()
        compose.runOnIdle {
            assertEquals(listOf(ECGCapturePageIntent.Start, ECGCapturePageIntent.Stop, ECGCapturePageIntent.Close), events)
        }
    }

    @Test fun dismissStopsQueuedOrLiveCaptureOnceAndLeavesSavedSessionAlone() {
        val events = mutableListOf<String>()
        val lifetime = EcgCaptureLifetime { events.add("stop") }
        lifetime.dispose(CapturePhase.Idle)
        lifetime.start { events.add("submit") }
        lifetime.dispose(CapturePhase.Idle)
        lifetime.dispose(CapturePhase.Arming)
        assertEquals(listOf("submit", "stop"), events)
        lifetime.start { events.add("submit") }
        lifetime.observed(CapturePhase.Recording)
        lifetime.dispose(CapturePhase.Recording)
        assertEquals(listOf("submit", "stop", "submit", "stop"), events)
        lifetime.start { events.add("submit") }
        lifetime.observed(CapturePhase.Persisting)
        lifetime.dispose(CapturePhase.Completed)
        assertEquals("submit", events.last())
    }

    @Test fun detailOnlyDeletesAfterConfirmation() {
        var deletes = 0
        compose.setContent {
            GooseTheme {
                var confirm by remember { mutableStateOf(false) }
                ECGDetailPage(ECGRead(sample = false, selected = ECGRead.Strip("r1", 3, 62))) {
                    confirm = it == ECGDetailPageIntent.RequestDeletion
                }
                if (confirm) ECGDeleteQuestion("r1", onConfirm = { deletes++; confirm = false }, onDismiss = { confirm = false })
            }
        }
        compose.onNodeWithTag("ecg.delete").performClick()
        compose.onNodeWithText("Keep").performClick()
        compose.runOnIdle { assertEquals(0, deletes) }
        compose.onNodeWithTag("ecg.delete").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.runOnIdle { assertEquals(1, deletes) }
    }
}
