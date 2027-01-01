package com.noop.ui.sleep

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.noop.ProcessWriterAdmission
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreStoreError
import com.noop.core.NightRef
import com.noop.core.StoreFailure
import com.noop.domain.GooseSessionClocks
import com.noop.readmodel.SleepEditIntent
import com.noop.ui.SleepEditorSession
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.trends.GooseBaselines
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SleepEditorAdmissionTest {
    @get:Rule val compose = createComposeRule()
    private val date = LocalDate.of(2026, 12, 22)
    private val zone = ZoneId.of("Australia/Perth")
    private val now = date.atTime(21, 0).atZone(zone).toInstant()
    private val wake = date.atTime(7, 0).atZone(zone).toEpochSecond()
    private val start = wake - 8 * 3600
    private val ref = NightRef("fixture", start, wake, "physicalStrap", date.toString(), start, wake)
    private val night = CoreRead.Night(start, wake, null, null, null, false, emptyList(), nightRef = ref, dayIso = date.toString())
    private val writer = ProcessWriterAdmission()

    private fun session(sample: Boolean) = SleepEditorSession(
        ref, zone, writer, writer.currentGeneration(), CoreReaderState.readerScopeSnapshot(), sample,
    )

    private fun showNight(actions: SleepPageActions) {
        val day = SleepNightDay(
            date, night = CoreRead.NightOfDay(night, null),
            spans = mapOf(7 to SleepSpan(GooseBaselines.CoreMean(null, needed = 4), 0, 0, 0)),
        )
        compose.setContent {
            GooseTheme {
                SleepNightPage(
                    SleepPage(date, date, now.epochSecond, zone, RecoveryRead.Done(day), RecoveryRead.Loading, RecoveryRead.Loading),
                    actions,
                )
            }
        }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Edit this night"))
    }

    @Test fun aNightWithoutAnEditorExplainsWhyTheLinkIsOff() {
        showNight(SleepPageActions())
        compose.onNodeWithText("Edit this night").assertIsNotEnabled()
        compose.onNodeWithText("This night is read-only.").assertIsDisplayed()
    }

    @Test fun pinnedNightExplainsTheDisabledEntryEvenWithAnOldCallback() {
        val pinned = session(sample = true)
        showNight(SleepPageActions(editUnavailable = pinned.blocked()?.message, edit = { error("Unexpected editor") }))
        compose.onNodeWithText("Edit this night").assertIsNotEnabled()
        compose.onNodeWithText("Sleep is read-only in this sample.").assertIsDisplayed()
    }

    @Test fun aWritableNightOpensTheDisplayedRecord() {
        var opened: NightRef? = null
        showNight(SleepPageActions(edit = { opened = it.displayedRef }))
        compose.onNodeWithText("Edit this night").assertIsEnabled().performClick()
        assertEquals(ref, opened)
    }

    @Test fun restoredSampleEditorExplainsReadOnlyAndCanOnlyClose() {
        val pinned = session(sample = true)
        var closed = false
        compose.setContent {
            GooseTheme {
                SleepEditorHost(night, pinned, date, { _, _ -> error("Unexpected commit") }, { closed = true })
            }
        }
        compose.onNodeWithText("Sleep is read-only in this sample.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("Save").assertDoesNotExist()
        compose.onNodeWithContentDescription("Close").performClick()
        assertTrue(closed)
    }

    private suspend fun refused(expected: CoreStoreError, body: suspend () -> Unit) {
        val failure = runCatching { body() }.exceptionOrNull()
        assertEquals(expected, (failure as? StoreFailure)?.reason)
    }

    @Test fun pinnedSampleRefusesPreviewAndMutationWithoutReportingAChangedRecord() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.fixed(now, zone, isSample = true))) {
            val pinned = session(sample = true)
            var writes = 0
            refused(CoreStoreError.Refused) { pinned.preview(SleepEditIntent.None, null) }
            refused(CoreStoreError.Refused) { pinned.admit { writes++ } }
            assertEquals(0, writes)
        }

    @Test fun differentReaderWithTheSameWriterStillRefusesTheOldNightAsStale() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.live(zone))) {
            val reader = CoreReaderState.readerScopeSnapshot()
            val previous = reader.copy(scope = reader.scope.copy(activeDeviceId = "former-fixture"))
            val stale = SleepEditorSession(ref, zone, writer, writer.currentGeneration(), previous, false)
            refused(CoreStoreError.Stale) { stale.preview(SleepEditIntent.None, null) }
            refused(CoreStoreError.Stale) { stale.admit { error("Unexpected write") } }
        }

    @Test fun ordinaryClockAllowsOnlyTheCurrentSourceAcrossSampleEntryAndExit() =
        runBlocking(GooseSessionClocks.element(GooseSessionClocks.live(zone))) {
            val original = session(sample = false)
            var writes = 0
            original.admit { writes++ }
            writer.enterSampleMode(date)
            refused(CoreStoreError.Refused) { original.admit { writes++ } }
            val inSample = session(sample = false)
            refused(CoreStoreError.Refused) { inSample.preview(SleepEditIntent.None, null) }
            writer.exitSampleMode()
            refused(CoreStoreError.Stale) { original.admit { writes++ } }
            refused(CoreStoreError.Stale) { inSample.admit { writes++ } }
            session(sample = false).admit { writes++ }
            assertEquals(2, writes)
        }
}
