package com.noop.ui.presenter

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import com.noop.biohack.DoseEvent
import com.noop.core.CoreRead
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.GooseSessionClocks
import com.noop.domain.logicalDayNow
import com.noop.ui.StressPage
import com.noop.ui.StressRead
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.strain.StrainActions
import com.noop.ui.strain.StrainContent
import com.noop.ui.strain.StrainDay
import com.noop.ui.strain.StrainPage
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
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
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class M4PhysiologyAndRolloverTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    @Test
    fun logicalDayEpochBoundsFollows0400Rollover() {
        val zone = ZoneOffset.UTC
        val dec10 = LocalDate.of(2026, 12, 10)
        val (startSec, endSec) = PhysiologyPresenter.logicalDayEpochBounds(dec10, zone)

        assertEquals(dec10.atTime(4, 0).toEpochSecond(zone), startSec)
        assertEquals(dec10.plusDays(1L).atTime(4, 0).toEpochSecond(zone), endSec)

        val twoAmNextMorning = dec10.plusDays(1L).atTime(2, 30).toEpochSecond(zone)
        val fourAmNextMorning = dec10.plusDays(1L).atTime(4, 0).toEpochSecond(zone)
        assertTrue("02:30 next morning belongs to dec10 logical window", twoAmNextMorning in startSec until endSec)
        assertFalse("04:00 next morning opens next logical day", fourAmNextMorning in startSec until endSec)
    }

    @Test
    fun groupDosesByLogicalDayPlaces0230DoseInPreviousLogicalDay() {
        val zone = ZoneOffset.UTC
        val dec10 = LocalDate.of(2026, 12, 10)
        val dec11 = dec10.plusDays(1L)

        val preMidnight = DoseEvent(
            id = "d1",
            compoundId = "magnesium",
            compoundName = "Magnesium",
            doseMg = 200.0,
            takenAtEpochSec = dec10.atTime(22, 0).toEpochSecond(zone),
            halfLifeHours = 6.0,
        )
        val afterMidnightPreRollover = DoseEvent(
            id = "d2",
            compoundId = "melatonin",
            compoundName = "Melatonin",
            doseMg = 1.0,
            takenAtEpochSec = dec11.atTime(2, 30).toEpochSecond(zone),
            halfLifeHours = 1.0,
        )
        val afterRollover = DoseEvent(
            id = "d3",
            compoundId = "caffeine",
            compoundName = "Caffeine",
            doseMg = 100.0,
            takenAtEpochSec = dec11.atTime(4, 5).toEpochSecond(zone),
            halfLifeHours = 5.0,
        )

        val grouped = TrendsAndPhysiologyStore.groupDosesByLogicalDay(
            listOf(preMidnight, afterMidnightPreRollover, afterRollover),
            zone,
        )
        assertEquals(listOf("d1", "d2"), grouped[dec10].orEmpty().map { it.id })
        assertEquals(listOf("d3"), grouped[dec11].orEmpty().map { it.id })
    }

    @Test
    fun breatheSessionTimerPreservesElapsedAcrossRotationAndPauses() {
        val initial = BreatheSessionTimerState()
        assertEquals(0L, initial.currentElapsedMs(5_000L))

        // Simulated rotation keeps startedAtElapsedRealtimeMs + accumulatedElapsedMs intact
        val running = initial.startOrResume(nowElapsedRealtimeMs = 10_000L)
        val savedAfterRotate = BreatheSessionTimerState(
            running = running.running,
            startedAtElapsedRealtimeMs = running.startedAtElapsedRealtimeMs,
            accumulatedElapsedMs = running.accumulatedElapsedMs,
        )
        assertEquals(32_500L, savedAfterRotate.currentElapsedMs(42_500L))

        val paused = savedAfterRotate.pause(nowElapsedRealtimeMs = 50_000L)
        assertFalse(paused.running)
        assertEquals(40_000L, paused.currentElapsedMs(65_000L))

        val resumed = paused.startOrResume(nowElapsedRealtimeMs = 70_000L)
        assertEquals(55_000L, resumed.currentElapsedMs(85_000L))
        assertEquals(0L, resumed.reset().currentElapsedMs(90_000L))
    }

    @Test
    fun breathHapticsPreferencePersistsAcrossReads() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(PhysiologyPresenter.breathHapticsEnabled(app))

        PhysiologyPresenter.setBreathHapticsEnabled(app, false)
        assertFalse(PhysiologyPresenter.breathHapticsEnabled(app))

        PhysiologyPresenter.setBreathHapticsEnabled(app, true)
        assertTrue(PhysiologyPresenter.breathHapticsEnabled(app))
    }

    @Test
    fun sleepDeleteUndoReceiptRetainsSummaryAndExecutesRollback() {
        var rolledBack = false
        val receipt = PhysiologyPresenter.buildSleepDeleteUndoReceipt(
            dayKey = "2026-12-10",
            summaryLabel = "Sleep deleted · 7h 30m",
            receiptId = "sleep_del_1",
            rollback = {
                rolledBack = true
                null
            },
        )
        assertEquals("Sleep deleted · 7h 30m", receipt.summaryLabel)
        assertEquals(6_000L, receipt.undoWindowMs)
        val restored = runBlocking { receipt.boundRollback?.invoke(receipt.committedAtEpochMs + 100L, true) }
        assertTrue(restored is IntakeUndoResult.Undone)
        assertTrue(rolledBack)
    }

    @Test
    fun m4ScreensUseLogicalDayNowNotCivilLocalDateNow() {
        val zone = ZoneId.of("UTC")
        val dec10 = LocalDate.of(2026, 12, 10)
        val dec11 = LocalDate.of(2026, 12, 11)

        // Seed distinct Stress & Strain readings on Dec 10 vs Dec 11 around the 04:00 logical rollover boundary.
        val stressByDay = mapOf(
            dec10 to 1.1,
            dec11 to 2.4,
        )
        val effortByDay = mapOf(
            dec10 to 60.0, // 60.0 * 0.21 = 12.6 of 21
            dec11 to 20.0, // 20.0 * 0.21 = 4.2 of 21
        )
        val emptySummaries = StrainDay.RANGES.associateWith { emptyList<String>() }

        fun coreDayFor(day: LocalDate): CoreRead.Day = CoreRead.Day(
            day = day.toString(),
            charge = 75.0,
            effort = effortByDay.getValue(day),
            rest = 84.0,
            sleepMinutes = 450.0,
            deepMinutes = 90.0,
            remMinutes = 100.0,
            lightMinutes = 260.0,
            efficiency = 0.91,
            restingHr = 52,
            hrv = 68.0,
            respRate = 14.2,
            spo2 = 98.0,
            skinTempDev = 0.0,
            steps = 5_000,
        )

        // Freeze injected session clock at 03:59 local time on civil Dec 11 -> logical day is still Dec 10.
        val preRolloverInstant = dec11.atTime(3, 59).atZone(zone).toInstant()
        val preRolloverLogicalDay = GooseSessionClocks.withScoped(GooseSessionClocks.fixed(preRolloverInstant, zone)) {
            logicalDayNow()
        }
        assertEquals("At 03:59 before 04:00 rollover, logicalDayNow() must resolve to Dec 10", dec10, preRolloverLogicalDay)

        var activeLogicalDay by mutableStateOf(preRolloverLogicalDay)
        var activeNowEpochSec by mutableStateOf(preRolloverInstant.epochSecond)

        compose.setContent {
            GooseTheme {
                val day = activeLogicalDay
                Column {
                    StressPage(
                        read = StressRead(
                            source = day.toString(),
                            mean = stressByDay.getValue(day),
                            timeZone = zone,
                            note = "Average while awake",
                            sample = false,
                            liveLink = false,
                            retry = false,
                        ),
                        send = {},
                    )
                    StrainContent(
                        page = StrainPage(
                            day = day,
                            today = day,
                            now = activeNowEpochSec,
                            zone = zone,
                            read = RecoveryRead.Done(
                                StrainDay(
                                    date = day,
                                    row = coreDayFor(day),
                                    summaries = emptySummaries,
                                ),
                            ),
                        ),
                        actions = StrainActions(),
                    )
                }
            }
        }
        compose.waitForIdle()

        // Positive: at 03:59 both Stress and Strain display Dec 10's seeded values (1.1 and 12.6) rather than civil Dec 11.
        compose.onNodeWithContentDescription("1.1 / 3").assertIsDisplayed()
        val placed = SemanticsMatcher("placed strain figure") { it.layoutInfo.isPlaced }
        compose.onNode(hasContentDescription("12.6 of 21") and placed).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithContentDescription("2.4 / 3").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithContentDescription("4.2 of 21").fetchSemanticsNodes().size)

        // Negative control: advance injected clock 1 minute to 04:00 -> logicalDayNow() crosses rollover to Dec 11,
        // and both screens switch together to Dec 11's values with zero stale Dec 10 readings retained.
        val postRolloverInstant = dec11.atTime(4, 0).atZone(zone).toInstant()
        val postRolloverLogicalDay = GooseSessionClocks.withScoped(GooseSessionClocks.fixed(postRolloverInstant, zone)) {
            logicalDayNow()
        }
        assertEquals("At 04:00 rollover, logicalDayNow() must advance to Dec 11", dec11, postRolloverLogicalDay)

        compose.runOnIdle {
            activeLogicalDay = postRolloverLogicalDay
            activeNowEpochSec = postRolloverInstant.epochSecond
        }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("2.4 / 3").assertIsDisplayed()
        compose.onNode(hasContentDescription("4.2 of 21") and placed).assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithContentDescription("1.1 / 3").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithContentDescription("12.6 of 21").fetchSemanticsNodes().size)
    }
}
