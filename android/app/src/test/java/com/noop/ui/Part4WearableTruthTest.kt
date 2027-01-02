package com.noop.ui

import com.noop.alarm.WindDownPlan
import com.noop.biohack.format.GooseStrapState
import com.noop.ble.control.StrapOperationalTruth
import com.noop.ui.designsystem.GooseStrapWording
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseDialClock
import com.noop.core.CoreGooseWire
import com.noop.core.CoreRead
import com.noop.ui.recovery.RecoveryDay
import com.noop.ui.recovery.RecoveryPageFixture
import com.noop.ui.recovery.RecoveryWords
import com.noop.ui.today.GooseTodayScreen
import com.noop.ui.today.TodayGolden
import com.noop.ui.today.TodayTestDay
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
import java.time.LocalDate
import java.time.ZoneId
import android.app.Application
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule

/**
 * Regression checks for Part 4 WHOOP wearable truth (`audit-whoop-wearable-opus56.md`):
 * - Scored today on Recovery is NOT treated as open and stays inside the 7-night average.
 * - More strap status handles connected / syncing / scanning / unpaired / offline honestly.
 * - Sleep Planner default tier matches `WindDownPlan.FULL` (100%).
 * - A user with a strap and no doses has their night and their Recovery on Today's dial.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class Part4WearableTruthTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun scoredTodayIsNotOpenAndRemainsIn7NightAverage() {
        val today = RecoveryPageFixture.date
        val seven = listOf(60.0, 65.0, 70.0, 72.0, 68.0, 75.0, 81.0)
        val scored = RecoveryPageFixture.day(seven)
        assertTrue(scored.isSettled)
        assertEquals(seven, RecoveryDay.RANGES.first().let { count -> (count - 1 downTo 0).map { scored.scoreOf(today.minusDays(it.toLong())) } })

        // An open night takes no part, and the last score is shown under its own date.
        val open = RecoveryPageFixture.day(listOf(null, 68.0, null, null, null, null, 81.0), settled = false)
        assertNull(open.scoreOf(today))
        assertEquals(today.minusDays(5) to 68.0, RecoveryWords.lastScore(open))
    }

    @Test
    fun theStrapStateComesFromWhatThePhoneKnows() {
        val linked = StrapStatusChrome(connected = true, batteryPct = 74.0)
        fun state(chrome: StrapStatusChrome) = GooseStrapWording.state(chrome)
        assertEquals(GooseStrapState.Connected(74.0), state(linked))
        assertEquals(GooseStrapState.Syncing, state(linked.copy(backfilling = true)))
        assertEquals(GooseStrapState.Connecting, state(linked.copy(linkReady = false)))
        // Looking for a strap is not a link, and neither is working through history that arrived before.
        assertEquals(GooseStrapState.NotConnected, state(StrapStatusChrome(scanning = true, analyzingHistory = true, batteryPct = 74.0)))
        assertEquals(GooseStrapState.NonePaired, state(StrapStatusChrome(paired = false)))
        assertEquals(GooseStrapState.BluetoothOff, state(StrapStatusChrome(blockedBy = StrapOperationalTruth.Status.RADIO_OFF)))
        assertEquals(GooseStrapState.NotAllowed, state(StrapStatusChrome(blockedBy = StrapOperationalTruth.Status.REVOKED)))
    }

    @Test
    fun windDownPlanFullDefaultMatchesSleepPlanner100Percent() {
        assertEquals(100, WindDownPlan.FULL)
        val wake = java.time.ZonedDateTime.of(2026, 12, 21, 6, 45, 0, 0, ZoneId.of("UTC"))
        val bed = WindDownPlan.bedBy(wake, tonightMinutes = 480, tierPercent = WindDownPlan.FULL)
        assertEquals(22, bed.hour)
        assertEquals(45, bed.minute)
    }

    @Test
    fun whoopOnlyTodayDialEmitsSleepArcAndRecoveryWithZeroDoses() {
        val zone = ZoneId.of("UTC")
        val day = LocalDate.of(2026, 12, 20)
        val sleepStart = day.minusDays(1).atTime(23, 0).atZone(zone).toEpochSecond()
        val sleepEnd = day.atTime(7, 0).atZone(zone).toEpochSecond()
        val now = day.atTime(10, 30).atZone(zone).toEpochSecond()
        val golden = TodayGolden.core(TodayTestDay.golden("00_zero_compounds"))
        val base = golden.copy(
            core = golden.core.copy(
                dayIso = day.toString(), windowStartEpochSec = day.atTime(4, 0).atZone(zone).toEpochSecond(),
                windowEndEpochSec = day.plusDays(1).atTime(4, 0).atZone(zone).toEpochSecond(), nowEpochSec = now,
                sleepArc = CoreGooseWire.Span(sleepStart, sleepEnd),
            ),
        )
        val read = CoreRead.Day(
            day = day.toString(), charge = 78.0, effort = 30.0, rest = null, sleepMinutes = 465.0, deepMinutes = null, remMinutes = null, lightMinutes = null,
            efficiency = null, restingHr = 52, hrv = 64.0, respRate = null, spo2 = null, skinTempDev = null, steps = null,
        )
        val snapshot = TodayGolden.ofDay(day, zone, read).copy(todayCore = base)
        compose.setContent {
            GooseTheme { GooseTodayScreen(TodayGolden.model(snapshot, zone, now, storedDays = 21), onEvent = {}, choices = null) }
        }
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Recovery, 78 percent", substring = true), useUnmergedTree = true).assertExists()
        val dial = compose.onNode(hasContentDescription("Day dial", substring = true)).fetchSemanticsNode()
            .config[SemanticsProperties.ContentDescription].joinToString()
        assertTrue(dial, "Last night, ${GooseDialClock.words(sleepStart, sleepEnd, zone)}" in dial)
        // No dose and no compound stand on it: after the night come only now and bed.
        assertEquals(listOf("Day dial", "Last night", "Now", "Bed"), dial.split(". ").map { it.substringBefore(",") })
    }
}
