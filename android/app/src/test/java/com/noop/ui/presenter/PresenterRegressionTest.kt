package com.noop.ui.presenter

import com.noop.analytics.spacetime.MicroRrBeat
import com.noop.domain.GooseLogic

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.noop.data.WorkoutRow
import com.noop.domain.WorkoutEditing
import com.noop.ui.capture.GooseCaptureDeck
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.RR_PLAY_TAG
import com.noop.ui.designsystem.RR_STOP_LABEL
import com.noop.ui.designsystem.RrPaginatedRead
import com.noop.ui.designsystem.SpacetimeTrendWindow
import com.noop.ui.glossary.GooseSourceLabel
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PresenterRegressionTest {
    @org.junit.Before fun installFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.install() }
    @org.junit.After fun tearDownFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.uninstall() }
    @get:Rule val compose = createComposeRule()

    @Test
    fun silo1_canonicalSessionStrainAndCrossSourceDedupAgreeAcrossTodayAndStrain() {
        // Imported Running session storing 44.76 Effort (44.76 * 0.21 = 9.40 -> "9.4" WHOOP strain, NOT 21.0!).
        val effortFor94 = 9.4 / 0.21
        val healthConnectRun = WorkoutRow(
            deviceId = "strap-1",
            startTs = 1_760_000_000L,
            endTs = 1_760_002_520L,
            sport = "Running",
            source = "health-connect",
            durationS = 2_520.0,
            energyKcal = 420.0,
            avgHr = 154,
            maxHr = 176,
            strain = effortFor94,
        )
        val duplicateImport = healthConnectRun.copy(source = "apple-health", avgHr = null)

        val resolved = GooseLogic.resolveSessionStrain21(healthConnectRun)
        assertEquals(9.4, checkNotNull(resolved), 0.05)
        assertEquals("9.4", GooseLogic.formatSessionStrain(healthConnectRun))

        val deduped = WorkoutEditing.dedupCrossSource(listOf(duplicateImport, healthConnectRun))
        assertEquals(1, deduped.size)
        assertEquals("9.4", GooseLogic.formatSessionStrain(deduped.single()))
    }

    @Test
    fun silo2_canonicalOfflineProvenanceNoteMatchesAcrossTodayTimelineAndMore() {
        assertEquals(
            "Offline · imported",
            GooseSourceLabel.formatLocalHistoryOfflineNote(
                lastSyncEpochSec = null,
                hasLocalHistory = true,
                isImported = true,
                latestDayLabel = "Dec 16",
            ),
        )
        assertEquals(
            "Offline · Dec 16",
            GooseSourceLabel.formatLocalHistoryOfflineNote(
                lastSyncEpochSec = 0L,
                hasLocalHistory = true,
                isImported = false,
                latestDayLabel = "Dec 16",
            ),
        )
        assertNull(
            GooseSourceLabel.formatLocalHistoryOfflineNote(
                lastSyncEpochSec = 1_760_000_000L,
                hasLocalHistory = true,
                isImported = true,
                latestDayLabel = "Dec 16",
            ),
        )
    }

    @Test
    fun silo3_foodCaptureSubModesSwitchDeterministicallyOnFirstTap() {
        compose.setContent {
            GooseTheme {
                GooseCaptureDeck(
                    selectedDate = LocalDate.of(2026, 12, 16),
                    initialMode = CaptureMode.Food,
                    zone = ZoneOffset.UTC,
                    onDismiss = {},
                    onCommitted = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("food-capture-methods").assertIsDisplayed()

        compose.onNodeWithText("Macros").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Calories (kcal)").assertIsDisplayed()

        compose.onNodeWithText("OCR").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Food name").assertIsDisplayed()

        compose.onNodeWithText("Barcode").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Enter barcode digits").performScrollTo().assertIsDisplayed()

        compose.onNodeWithText("Search").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Search foods").assertIsDisplayed()
    }

    @Test
    fun rrBackStopsPlaybackAndClosesScreen() {
        val hourStart = LocalDate.of(2026, 12, 16).atTime(2, 0).toEpochSecond(ZoneOffset.UTC)
        val read = RrPaginatedRead(
            rows = (0L until 30L).map { sec -> (hourStart + sec) to 1_000.0 },
            fromEpochSec = hourStart,
            toEpochSec = hourStart + 3_600L,
            truncated = false,
        )
        var closed = false
        compose.setContent {
            GooseTheme {
                RrOscilloscopePreviewHost(
                    result = read,
                    sourceLabel = "Measured R-R",
                    zone = ZoneOffset.UTC,
                    onClose = { closed = true },
                )
            }
        }
        compose.onNodeWithTag(RR_PLAY_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(RR_STOP_LABEL).assertIsDisplayed()

        compose.onNodeWithContentDescription("Back").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertTrue(closed)
        compose.onNodeWithText(RR_STOP_LABEL).assertDoesNotExist()
    }

    @Test
    fun timeline36hScaleSwitchingRoutesCleanlyTo21dAnd90dTrends() {
        val router = GooseRouter()
        lateinit var holder: androidx.compose.runtime.saveable.SaveableStateHolder
        compose.setContent {
            holder = rememberSaveableStateHolder()
        }
        compose.runOnIdle {
            router.openTrends(SpacetimeTrendWindow.D90, holder)
        }
        assertEquals(GooseDoor.Trends, router.door)
        assertEquals(SpacetimeTrendWindow.D90, router.trendsWindow)

        compose.runOnIdle {
            router.openTrends(SpacetimeTrendWindow.D21, holder)
        }
        assertEquals(GooseDoor.Trends, router.door)
        assertEquals(SpacetimeTrendWindow.D21, router.trendsWindow)
    }

    @Test
    fun p1R2_4_unifiedRrPlaybackSingleMonotonicOriginAndOnStop(): Unit = runBlocking {
        val primary = listOf(
            MicroRrBeat(offsetSec = 0.0, rrMs = 500.0, deltaLogRr = 0.0),
            MicroRrBeat(offsetSec = 0.5, rrMs = 500.0, deltaLogRr = 0.0),
            MicroRrBeat(offsetSec = 1.0, rrMs = 500.0, deltaLogRr = 0.0),
            MicroRrBeat(offsetSec = 1.5, rrMs = 500.0, deltaLogRr = 0.0),
            MicroRrBeat(offsetSec = 2.0, rrMs = 500.0, deltaLogRr = 0.0),
        )
        val compare = listOf(
            MicroRrBeat(offsetSec = 0.0, rrMs = 400.0, deltaLogRr = 0.0),
            MicroRrBeat(offsetSec = 0.4, rrMs = 400.0, deltaLogRr = 0.0),
            MicroRrBeat(offsetSec = 0.8, rrMs = 400.0, deltaLogRr = 0.0),
            MicroRrBeat(offsetSec = 1.2, rrMs = 400.0, deltaLogRr = 0.0),
            MicroRrBeat(offsetSec = 1.6, rrMs = 400.0, deltaLogRr = 0.0),
        )
        var virtualClockMs = 10_000L
        var compareEnabled = false
        val emitted = mutableListOf<Triple<Boolean, Double, Long>>()

        runUnifiedRrPlayback(
            primaryBeats = primary,
            compareBeats = compare,
            startOffsetSec = 0.5,
            isCompareEnabled = { compareEnabled },
            isPlaying = { true },
            nowElapsedMs = { virtualClockMs },
            sleepMs = { dt -> virtualClockMs += dt },
        ) { isPrimary, offsetSec ->
            emitted += Triple(isPrimary, offsetSec, virtualClockMs - 10_000L)
            if (isPrimary && offsetSec >= 1.0) {
                compareEnabled = true
            }
        }

        // Scrub start offset 0.5 skips 0.0 beat; toggling compare on at t=500ms joins compare at offset >= 1.2 without resetting to 0.0.
        assertTrue(emitted.any { it.first && it.second == 0.5 && it.third == 0L })
        assertTrue(emitted.none { !it.first && it.second < 0.8 })
        assertTrue(emitted.any { !it.first && it.third >= 500L })

        // Verify ON_STOP stops active playback immediately.
        val hourStart = LocalDate.of(2026, 12, 16).atTime(2, 0).toEpochSecond(ZoneOffset.UTC)
        val read = RrPaginatedRead(
            rows = (0L until 30L).map { sec -> (hourStart + sec) to 1_000.0 },
            fromEpochSec = hourStart,
            toEpochSec = hourStart + 3_600L,
            truncated = false,
        )
        val lifecycleOwner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                GooseTheme {
                    RrOscilloscopePreviewHost(
                        result = read,
                        sourceLabel = "Measured R-R",
                        zone = ZoneOffset.UTC,
                    )
                }
            }
        }
        compose.onNodeWithTag(RR_PLAY_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(RR_STOP_LABEL).assertIsDisplayed()

        compose.runOnUiThread { lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP) }
        compose.waitForIdle()
        compose.onNodeWithText("Play R-R Rhythm").assertIsDisplayed()
    }
}
