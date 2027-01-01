package com.noop.ui.biohack

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import com.noop.ui.capture.CaptureTimeState
import com.noop.ui.capture.resolveCaptureTimeState
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The capture sheet's time gate, as `CapturePresenter` uses it: [captureTimeBlockReason] says why Log is refused for
 * each of the five time states, and [rememberDoseCaptureZones] keeps the picked time, and a time-zone change, across a
 * saved-state restore.
 *
 * New York, 2025: clocks went forward at 02:00 on 9 March (02:00-02:59 never happened) and back at 02:00 on
 * 2 November (01:00-01:59 happened twice, first at UTC-4, then at UTC-5).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DoseCaptureTimeGateTest {
    @get:Rule val compose = createComposeRule()

    private val ny: ZoneId = ZoneId.of("America/New_York")
    private val gapDay: LocalDate = LocalDate.of(2025, 3, 9)
    private val repeatedDay: LocalDate = LocalDate.of(2025, 11, 2)
    private val formatTime: (LocalTime) -> String = { it.toString() }
    private val now: Long = Instant.parse("2025-12-01T12:00:00Z").epochSecond

    private fun reason(state: CaptureTimeState, zone: ZoneId = ny, nowEpochSec: Long = now) =
        captureTimeBlockReason(state, zone, nowEpochSec, formatTime)

    @Test
    fun unselectedAsksForATimeAndNeverGoesStale() {
        val state = CaptureTimeState.Unselected(gapDay, ny)
        assertEquals("Set a time for this day", reason(state))
        // A zone change re-homes an unpicked day instead of asking to confirm a time nobody picked.
        assertEquals("Set a time for this day", reason(state, zone = ZoneOffset.UTC))
    }

    @Test
    fun aSkippedWallTimeIsRefusedByName() {
        val state = resolveCaptureTimeState(gapDay, LocalTime.of(2, 30), ny)
        assertTrue(state is CaptureTimeState.Gap)
        assertEquals(LocalDateTime.of(2025, 3, 9, 2, 30), (state as CaptureTimeState.Gap).localDateTime)
        assertEquals("02:30 was skipped by a clock change", reason(state))
    }

    @Test
    fun aRepeatedWallTimeWaitsForOneOfItsTwoOffsets() {
        val state = resolveCaptureTimeState(repeatedDay, LocalTime.of(1, 30), ny)
        assertTrue(state is CaptureTimeState.Repeated)
        state as CaptureTimeState.Repeated
        assertEquals(ZoneOffset.ofHours(-4), state.earlierOffset)
        assertEquals(ZoneOffset.ofHours(-5), state.laterOffset)
        assertEquals("01:30 happens twice: choose first or second", reason(state))

        // The second 01:30 (UTC-5) is 06:30 UTC; once chosen it may be logged.
        val second = state.chooseOffset(state.laterOffset)
        assertTrue(second is CaptureTimeState.Resolved)
        assertEquals(Instant.parse("2025-11-02T06:30:00Z"), (second as CaptureTimeState.Resolved).instant)
        assertNull(reason(second))
        val first = state.chooseOffset(state.earlierOffset) as CaptureTimeState.Resolved
        assertEquals(Instant.parse("2025-11-02T05:30:00Z"), first.instant)
    }

    @Test
    fun aTimePickedInAnotherZoneWaitsToBeConfirmed() {
        val picked = CaptureTimeState.Resolved(Instant.parse("2025-11-02T06:30:00Z"), ny)
        assertEquals("Time zone changed: confirm the time", reason(picked, zone = ZoneOffset.UTC))
        val gap = resolveCaptureTimeState(gapDay, LocalTime.of(2, 30), ny)
        assertEquals("Time zone changed: confirm the time", reason(gap, zone = ZoneOffset.UTC))
        val stale = CaptureTimeState.Stale(ny, ZoneOffset.UTC, picked)
        assertEquals("Time zone changed: confirm the time", reason(stale, zone = ZoneOffset.UTC))
    }

    @Test
    fun aResolvedTimeIsLoggedUnlessItIsMoreThanAMinuteAhead() {
        assertNull(reason(CaptureTimeState.Resolved(Instant.parse("2025-11-02T06:30:00Z"), ny)))
        assertNull(reason(CaptureTimeState.Resolved(Instant.ofEpochSecond(now + 60L), ny)))
        assertEquals("That time is still ahead", reason(CaptureTimeState.Resolved(Instant.ofEpochSecond(now + 61L), ny)))
    }

    /** DOSES-021: a zone change under the open sheet keeps the picked instant and holds Log until it is confirmed. */
    @Test
    fun aZoneChangeUnderTheSheetAsksForTheTimeAgain() {
        var zone by mutableStateOf<ZoneId>(ZoneOffset.UTC)
        val picked = Instant.now().epochSecond - 7_200L
        compose.setContent {
            com.noop.ui.designsystem.GooseTheme {
                com.noop.ui.capture.GooseCaptureDeck(
                    selectedDate = com.noop.domain.logicalDayNow(ZoneOffset.UTC), initialCompoundId = "caffeine", initialAtEpochSec = picked,
                    isSample = true, zone = zone, onDismiss = {}, onCommitted = {},
                )
            }
        }
        // The amount is the wearer's to type: none stands in the form when it opens.
        compose.onNodeWithTag("log.amount").performTextReplacement("100")
        compose.waitForIdle()
        compose.onNodeWithText("Log 100 mg").assertIsEnabled()
        compose.runOnIdle { zone = ZoneOffset.ofHours(9) }
        compose.waitForIdle()
        compose.onNodeWithText("Time zone changed: confirm the time").assertIsNotEnabled()
    }

    /** DOSES-021: a screen reading the phone's zone hears about a change while it is open. */
    @Test
    fun theDeviceZoneFollowsThePhone() {
        val before = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Tokyo"))
            var seen: ZoneId? = null
            compose.setContent { seen = rememberDeviceZone() }
            compose.runOnIdle { assertEquals(ZoneId.of("Asia/Tokyo"), seen) }
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Australia/Perth"))
            compose.runOnIdle {
                org.robolectric.RuntimeEnvironment.getApplication().sendBroadcast(android.content.Intent(android.content.Intent.ACTION_TIMEZONE_CHANGED))
            }
            // The main thread delivers the broadcast, so it has to run before the state can be read.
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.waitForIdle()
            assertEquals(ZoneId.of("Australia/Perth"), seen)
        } finally {
            java.util.TimeZone.setDefault(before)
        }
    }

    @Test
    fun theSkippedTimeAndAZoneChangeBothSurviveSavedStateRestore() {
        var date by mutableStateOf(gapDay)
        var zone by mutableStateOf<ZoneId>(ny)
        var zones: DoseCaptureZoneState? = null
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            zones = rememberDoseCaptureZones(date, zone, initialEpochSec = now, editing = false)
        }

        // A day already over opens with no time.
        compose.runOnIdle { assertEquals(CaptureTimeState.Unselected(gapDay, ny), zones!!.timeState) }

        val gap = resolveCaptureTimeState(gapDay, LocalTime.of(2, 30), ny)
        compose.runOnIdle { zones!!.timeState = gap }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(gap, zones!!.timeState)
            assertEquals("02:30 was skipped by a clock change", reason(zones!!.timeState, zone = zones!!.zoneId))
        }

        // Another day is a new capture: the picked time does not follow it.
        compose.runOnIdle { date = repeatedDay }
        compose.runOnIdle { assertEquals(CaptureTimeState.Unselected(repeatedDay, ny), zones!!.timeState) }

        val repeated = resolveCaptureTimeState(repeatedDay, LocalTime.of(1, 30), ny) as CaptureTimeState.Repeated
        val second = repeated.chooseOffset(repeated.laterOffset)
        compose.runOnIdle { zones!!.timeState = second }
        compose.runOnIdle { assertNull(reason(zones!!.timeState, zone = zones!!.zoneId)) }

        // The zone changes under the sheet: the time is kept but must be confirmed, before and after a restore.
        compose.runOnIdle { zone = ZoneOffset.UTC }
        val stale = CaptureTimeState.Stale(ny, ZoneOffset.UTC, second)
        compose.runOnIdle {
            assertEquals(stale, zones!!.timeState)
            assertEquals(ZoneOffset.UTC, zones!!.zoneId)
            assertEquals("Time zone changed: confirm the time", reason(zones!!.timeState, zone = zones!!.zoneId))
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(stale, zones!!.timeState)
            assertEquals("Time zone changed: confirm the time", reason(zones!!.timeState, zone = zones!!.zoneId))
        }
    }
}
