package com.noop.ui.sleep

import android.app.AlarmManager
import android.app.Application
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownScheduler
import com.noop.alarm.WindDownStore
import com.noop.biohack.Bedtime
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseStrapAlarm
import com.noop.biohack.format.strapAlarm
import com.noop.biohack.logicalDayNow
import com.noop.biohack.pk.DoseUnit
import com.noop.core.TonightNeed
import com.noop.data.GoldenFixtureBoot
import com.noop.prefs.NoopPrefs
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.SampleContext
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.device.StrapAlarmShown
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.TodayScale
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/** The window of the wake alarm, and what the planner says for what the core and the alarms answer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
class SleepPlannerTest {
    @get:org.junit.Rule val sessionClock = com.noop.domain.SessionClockRule()
    @get:Rule val compose = createComposeRule()
    private val utc = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 12, 22)
    private fun at(day: LocalDate, hour: Int, minute: Int = 0) = day.atTime(hour, minute).toEpochSecond(utc)

    private val need = TonightNeed(baseMinutes = 480, strainMinutes = null, debtMinutes = 30, napMinutes = 20, totalMinutes = 490, nights = 12)
    private val off = GooseStrapAlarm(GooseStrapAlarm.State.Off, alarmSec = null, mayRingSec = null, sentAtSec = null, isReachable = true, isTriedAgain = false)

    @After
    fun tearDown() {
        GoldenFixtureBoot.processNameOverride = null
    }

    private fun pumpMainUntil(timeoutMillis: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
            if (condition()) return
            if (System.nanoTime() > deadline) throw AssertionError("Condition not met within ${timeoutMillis}ms")
            Thread.sleep(16L)
        }
    }

    private fun runCleanupSteps(primary: Throwable?, steps: List<() -> Unit>): Throwable? {
        var failure: Throwable? = primary
        for (step in steps) {
            try {
                step()
            } catch (cleanupError: Throwable) {
                if (failure == null) {
                    failure = cleanupError
                } else if (failure !== cleanupError) {
                    failure.addSuppressed(cleanupError)
                }
            }
        }
        return failure
    }

    private inline fun <T> withProtectedCleanup(
        cleanups: List<() -> Unit>,
        block: () -> T,
    ): T {
        var primary: Throwable? = null
        try {
            return block()
        } catch (t: Throwable) {
            primary = t
            throw t
        } finally {
            val failure = runCleanupSteps(primary, cleanups)
            if (primary == null && failure != null) {
                throw failure
            }
        }
    }

    private fun releaseApplicationOwner(app: NoopApplication) {
        val field = NoopApplication::class.java.getDeclaredField("instance").apply { isAccessible = true }
        if (field.get(null) === app) {
            field.set(null, null)
        }
        assertNotSame(app, NoopApplication.instanceOrNull())
    }

    /** Per-test factory binding [AppViewModel] directly to this test's [app] instance. */
    private fun createAppViewModel(store: ViewModelStore, app: NoopApplication): AppViewModel =
        ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]

    private fun tonight(rings: Long? = null, isOn: Boolean = false, need: TonightNeed? = this.need) = SleepTonight(
        bed = Bedtime(at(today, 23), Bedtime.Source.Planned, "Planned bedtime"),
        wake = SleepWake(at(today.plusDays(1), 7), 420, java.util.Calendar.WEDNESDAY, hasOwnTime = false), target = SleepTarget.Peak, need = need,
        nightsForDebt = 7, nightsForNeed = 7, rings = rings, isPhoneAlarmOn = isOn, asleepMinutes = 460.0, nightsRecorded = 85,
    )

    private fun strap(alarm: GooseStrapAlarm) = StrapAlarmShown(
        GooseFormatter.strapAlarm(alarm, at(today, 21), utc, today), question = null, isOff = alarm.state == GooseStrapAlarm.State.Off, canBeChecked = false,
    )

    /** B3: at 06:45 inside today's 06:30–07:00 window the screen reads today's window, and not tomorrow's. */
    @Test fun anOpenWindowIsTheOneThePlannerReads() {
        val at = ZonedDateTime.of(2026, 12, 9, 6, 45, 0, 0, utc) // a Wednesday
        val start = GooseSleepPlannerLogic.openWindowStart(at, 30, emptySet()) { 6 * 60 + 30 }
        assertEquals(ZonedDateTime.of(2026, 12, 9, 6, 30, 0, 0, utc), start)
        assertNull("before the window opens there is none", GooseSleepPlannerLogic.openWindowStart(at.minusMinutes(20), 30, emptySet()) { 6 * 60 + 30 })
        assertNull("at the deadline it has closed", GooseSleepPlannerLogic.openWindowStart(at.plusMinutes(15), 30, emptySet()) { 6 * 60 + 30 })
        assertNull("a day the alarm is off has no window", GooseSleepPlannerLogic.openWindowStart(at, 30, setOf(java.util.Calendar.MONDAY)) { 6 * 60 + 30 })
        // A late window that opened yesterday evening and runs past midnight is still open.
        val lateStart = GooseSleepPlannerLogic.openWindowStart(at.withHour(0).withMinute(10), 30, emptySet()) { 23 * 60 + 50 }
        assertEquals(ZonedDateTime.of(2026, 12, 8, 23, 50, 0, 0, utc), lateStart)
    }

    /**
     * Round 4 A1: a window that crosses midnight belongs to the day its deadline falls on, as the scheduler arms it
     * (#1858). Keyed on the start day instead, these would promise an 00:20 alarm that never rings.
     */
    @Test fun aWindowPastMidnightIsKeyedOnItsDeadlineDay() {
        fun at(day: Int, h: Int, m: Int) = ZonedDateTime.of(2026, 12, day, h, m, 0, 0, utc) // 6 Dec 2026 is a Sunday
        val mondayLate: (Int) -> Int = { if (it == java.util.Calendar.MONDAY) 23 * 60 + 50 else 6 * 60 + 30 }
        // Monday's own time 23:50 means the window opens Sunday 23:50 and rings Monday 00:20.
        assertNull("no Tuesday 00:20 alarm exists", GooseSleepPlannerLogic.openWindowStart(at(7, 23, 55), 30, emptySet(), mondayLate))
        assertEquals(at(6, 23, 50), GooseSleepPlannerLogic.openWindowStart(at(7, 0, 10), 30, emptySet(), mondayLate))
        assertEquals(at(6, 23, 50), GooseSleepPlannerLogic.openWindowStart(at(6, 23, 55), 30, emptySet(), mondayLate))

        val sundayOnly = setOf(java.util.Calendar.SUNDAY)
        val late: (Int) -> Int = { 23 * 60 + 50 }
        assertNull("no Monday 00:20 alarm on a Sunday-only schedule", GooseSleepPlannerLogic.openWindowStart(at(6, 23, 55), 30, sundayOnly, late))
        assertEquals(at(5, 23, 50), GooseSleepPlannerLogic.openWindowStart(at(6, 0, 10), 30, sundayOnly, late))
    }

    /** SLEEP-029, 032 and 034: the parts are listed and add up, a default is said to be one, and an unknown debt is no 0. */
    @Test fun thePartsOfTonightsNeedAddUp() {
        assertEquals(need.totalMinutes, need.baseMinutes + (need.strainMinutes ?: 0) + need.debtMinutes!! - need.napMinutes)
        val parts = SleepWords.parts(need, nightsForDebt = 7, nightsForNeed = 7)
        assertEquals(listOf("Your own need", "Added for strain", "Added for sleep debt", "Taken off for naps", "Tonight's need"), parts.map { it.title })
        assertEquals(GooseShown.Value(GooseFormatter.duration(490.0)), parts.last().shown)
        val early = SleepWords.parts(TonightNeed(baseMinutes = 480, debtMinutes = null, totalMinutes = 480, baseIsDefault = true, nights = 1), 7, 7)
        assertTrue(early.first().detail!!.startsWith("8h is the default need."))
        assertEquals(GooseShown.Missing(GooseMissing.TooFewNights(1, 7)), early[2].shown)
    }

    /** SLEEP-041: it says when something rings, and that nothing does when the planned morning has no alarm. */
    @Test fun theAlarmRowNeverPromisesARingThatDoesNotCome() {
        val nothing = SleepWords.alarm(tonight(), strap(off), "Alarms off", utc, today)
        assertEquals("Off" to "Nothing rings at 07:00", nothing.value to nothing.detail)
        val rings = SleepWords.alarm(tonight(rings = at(today.plusDays(1), 7, 30), isOn = true), strap(off), "Phone 07:00 to 07:30", utc, today)
        assertEquals("Wed 23 Dec, 07:30" to "Phone 07:00 to 07:30", rings.value to rings.detail)
        val later = SleepWords.alarm(tonight(rings = at(today.plusDays(6), 7, 30), isOn = true), strap(off), "Phone 07:00 to 07:30", utc, today)
        assertEquals("Mon 28 Dec, 07:30" to "Nothing rings at 07:00", later.value to later.detail)
        val refused = SleepWords.alarm(tonight(isOn = true), strap(off), "Phone alarm needs permission", utc, today)
        assertEquals(Triple(null, "Phone alarm needs permission", GooseTone.Middle), Triple(refused.value, refused.detail, refused.tone))
    }

    /** SLEEP-040: a bedtime that is behind says so, with the sleep that is still possible. */
    @Test fun aBedtimeThatHasPassedSaysHowMuchSleepIsLeft() {
        compose.setContent {
            GooseTheme { SleepPlannerPage(SleepPlannerPageData(today, at(today.plusDays(1), 1, 20), utc, RecoveryRead.Done(tonight())), SleepPlannerActions()) }
        }
        compose.onNodeWithText("Bedtime has passed. 5h 40m of sleep is still possible").assertIsDisplayed()
    }

    /** SLEEP-035: the target is chosen in its own sheet, which does nothing for the one that is chosen already. */
    @Test fun aTargetIsChosenOnce() {
        val chosen = mutableListOf<SleepTarget>()
        compose.setContent {
            GooseTheme {
                SleepPlannerPage(SleepPlannerPageData(today, at(today, 21), utc, RecoveryRead.Done(tonight())), SleepPlannerActions(setTarget = { chosen += it }))
            }
        }
        val row = hasText("Target") and hasClickAction()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(row)
        compose.onNode(row).performClick()
        compose.onNode(hasText("Perform") and hasClickAction()).performClick()
        assertEquals(listOf(SleepTarget.Perform), chosen)
    }

    @Test fun aReadThatFailedSaysSo() {
        var tries = 0
        compose.setContent {
            GooseTheme { SleepPlannerPage(SleepPlannerPageData(today, at(today, 21), utc, RecoveryRead.NotLoaded), SleepPlannerActions(retry = { tries++ })) }
        }
        compose.onNodeWithText("Tonight did not load").assertIsDisplayed()
        compose.onAllNodesWithText("Planned bedtime").assertCountEquals(0)
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, tries)
    }

    /** A7: on a clocks-back evening in Europe/Berlin (24 -> 25 Oct 2026), 23:30 CEST to 06:30 CET renders the full 8h in bed and real remaining sleep. */
    @Test fun aClocksBackNightInBerlinRendersTrueElapsedHoursOnThePlannerPage() {
        val berlin = ZoneId.of("Europe/Berlin")
        val evening = LocalDate.of(2026, 10, 24)
        val bedSec = ZonedDateTime.of(2026, 10, 24, 23, 30, 0, 0, berlin).toEpochSecond()
        val wakeSec = ZonedDateTime.of(2026, 10, 25, 6, 30, 0, 0, berlin).toEpochSecond()
        val fallBackTonight = SleepTonight(
            bed = Bedtime(bedSec, Bedtime.Source.Planned, "Planned bedtime"),
            wake = SleepWake(wakeSec, 6 * 60 + 30, java.util.Calendar.SUNDAY, hasOwnTime = false),
            target = SleepTarget.Peak, need = need.copy(totalMinutes = 480),
            nightsForDebt = 7, nightsForNeed = 7, rings = null, isPhoneAlarmOn = false, asleepMinutes = 460.0, nightsRecorded = 85,
        )
        assertEquals(480.0, fallBackTonight.inBedMinutes, 0.001)

        var nowSec by mutableLongStateOf(ZonedDateTime.of(2026, 10, 24, 21, 0, 0, 0, berlin).toEpochSecond())
        compose.setContent {
            GooseTheme {
                SleepPlannerPage(
                    SleepPlannerPageData(evening, nowSec, berlin, RecoveryRead.Done(fallBackTonight)),
                    SleepPlannerActions(),
                )
            }
        }
        // GooseFigure's FirstThatFits attaches width-probe candidates and places only the chosen one;
        // Android's AccessibilityNodeProvider (TalkBack) omits unplaced nodes, while ComposeUiTest queries all attached nodes.
        val placed = SemanticsMatcher("is placed") { it.layoutInfo.isPlaced }
        compose.onNode(hasContentDescription("Bedtime tonight, 8h in bed, 23:30") and placed).assertIsDisplayed()
        compose.onNode(hasContentDescription("Wake up, 06:30, Sun 25 Oct") and placed).assertIsDisplayed()
        compose.onNodeWithText("Planned bedtime").assertIsDisplayed()
        compose.onNodeWithContentDescription("Planned sleep, 23:30 to 06:30").assertIsDisplayed()

        // During the first 02:30 (CEST, +02:00) vs the repeated 02:30 (CET, +01:00), remaining sleep shifts from 5h to 4h.
        val first0230 = ZonedDateTime.of(2026, 10, 25, 2, 30, 0, 0, berlin).withEarlierOffsetAtOverlap().toEpochSecond()
        val second0230 = ZonedDateTime.of(2026, 10, 25, 2, 30, 0, 0, berlin).withLaterOffsetAtOverlap().toEpochSecond()
        fun moveTo(instant: Long) {
            try {
                compose.runOnIdle { nowSec = instant }
                compose.waitForIdle()
            } catch (failure: Throwable) {
                // Preserve the first failure and its original timeout, even if a diagnostic is unavailable.
                runCatching {
                    val roots = android.view.inspector.WindowInspector.getGlobalWindowViews()
                    val idlers = runCatching {
                        val registry = Class.forName("androidx.test.espresso.IdlingRegistry")
                        registry.getMethod("getResources").invoke(registry.getMethod("getInstance").invoke(null))
                    }.getOrElse { it.toString() }
                    val recomposers = androidx.compose.runtime.Recomposer.runningRecomposers.value
                    val frames = Thread.getAllStackTraces().filterValues { trace ->
                        trace.any { "Choreographer" in it.className || "FrameClock" in it.className }
                    }.mapValues { it.value.joinToString() }
                    failure.addSuppressed(AssertionError("At $instant roots=$roots idlers=$idlers " +
                        "recomposers=${recomposers.map { it.changeCount to it.hasPendingWork }} frameOwners=$frames"))
                }.onFailure { failure.addSuppressed(it) }
                throw failure
            }
        }
        moveTo(first0230)
        compose.onNodeWithText("Bedtime has passed. 5h of sleep is still possible").assertIsDisplayed()
        moveTo(second0230)
        compose.onNodeWithText("Bedtime has passed. 4h of sleep is still possible").assertIsDisplayed()
    }

    /** D10 UI parity & transition: distinct live (06:15 / Get by) vs sample (07:00 / Peak) values switch cleanly and close open sheets on transition. */
    @Test fun sampleModeRestrictsWakeAndAlarmRowsAndClosesOpenWakeSheetOnTransition() {
        var inSample by mutableStateOf(false)
        val chosenWake = mutableListOf<Int>()
        val chosenTarget = mutableListOf<SleepTarget>()
        var alarmOpens = 0
        val liveTonight = SleepTonight(
            bed = Bedtime(at(today, 22, 45), Bedtime.Source.Planned, "Planned bedtime"),
            wake = SleepWake(at(today.plusDays(1), 6, 15), 6 * 60 + 15, java.util.Calendar.WEDNESDAY, hasOwnTime = false),
            target = SleepTarget.GetBy,
            need = need,
            nightsForDebt = 7,
            nightsForNeed = 7,
            rings = null,
            isPhoneAlarmOn = false,
            asleepMinutes = 460.0,
            nightsRecorded = 85,
        )
        val sampleTonight = tonight() // 07:00 wake, SleepTarget.Peak (100%)
        val liveAlarm = SleepWords.alarm(liveTonight, strap(off), "Alarms off", utc, today)

        compose.setContent {
            GooseTheme {
                SleepPlannerPage(
                    page = SleepPlannerPageData(
                        today = today,
                        now = at(today, 21),
                        zone = utc,
                        tonight = RecoveryRead.Done(if (inSample) sampleTonight else liveTonight),
                        alarm = if (inSample) null else liveAlarm,
                        inSample = inSample,
                    ),
                    actions = SleepPlannerActions(
                        setWake = { chosenWake += it },
                        setTarget = { chosenTarget += it },
                        openAlarm = { alarmOpens++ },
                    ),
                )
            }
        }

        // 1. Live mode (!inSample): shows distinct live 06:15 wake and Get by target; tapping Wake up opens WakeSheet.
        val wakeRow = hasText("Wake up")
        val alarmRow = hasText("Wake alarm")
        val targetRow = hasText("Target") and hasClickAction()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(wakeRow)
        compose.onNode(wakeRow and hasText("06:15") and hasClickAction()).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Moves bedtime by the same amount").assertIsDisplayed()
        compose.onAllNodesWithText("07:00").assertCountEquals(0)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(targetRow)
        compose.onNode(targetRow and hasText("Get by")).assertIsDisplayed()
        compose.onAllNodesWithText("Peak").assertCountEquals(0)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(alarmRow)
        compose.onNode(alarmRow and hasText("Nothing rings at 06:15") and hasClickAction()).assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, alarmOpens)

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(wakeRow)
        compose.onNode(wakeRow and hasClickAction()).performClick()
        compose.onNodeWithText("Use 06:15").assertIsDisplayed()

        // 2. Transition into sample mode while WakeSheet is open: WakeSheet unmounts immediately; live 06:15 / Get by are gone; sample 07:00 / Peak render.
        inSample = true
        compose.waitForIdle()
        compose.onAllNodesWithText("Use 06:15").assertCountEquals(0)
        compose.onAllNodesWithText("Use 07:00").assertCountEquals(0)
        compose.onAllNodesWithText("Moves bedtime by the same amount").assertCountEquals(0)
        compose.onAllNodesWithText("06:15").assertCountEquals(0)
        compose.onAllNodesWithText("Get by").assertCountEquals(0)
        compose.onAllNodesWithText("Nothing rings at 06:15").assertCountEquals(0)
        compose.onAllNodes(wakeRow and hasClickAction()).assertCountEquals(0)
        compose.onNode(wakeRow and hasText("07:00") and hasText(NOT_IN_SAMPLE)).assertIsDisplayed()
        compose.onNode(wakeRow).performClick()
        compose.onAllNodesWithText("Use 07:00").assertCountEquals(0)

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(targetRow)
        compose.onNode(targetRow and hasText("Peak")).assertIsDisplayed()

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(alarmRow)
        compose.onNode(alarmRow and hasText(NOT_IN_SAMPLE)).assertIsDisplayed().assertIsNotEnabled()
        compose.onNode(alarmRow).performClick()
        assertEquals(1, alarmOpens)
        compose.onAllNodesWithText(NOT_IN_SAMPLE).assertCountEquals(2)

        // Target remains selectable in sample mode without opening WakeSheet or navigating to Wrist alerts.
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(targetRow)
        compose.onNode(targetRow).performClick()
        compose.onNode(hasText("Perform") and hasClickAction()).performClick()
        assertEquals(listOf(SleepTarget.Perform), chosenTarget)
        assertEquals(emptyList<Int>(), chosenWake)
        assertEquals(1, alarmOpens)

        // 3. Transition back to live mode: sheets stay closed, sample 07:00 / Peak disappear, and live 06:15 / Get by links return.
        inSample = false
        compose.waitForIdle()
        compose.onAllNodesWithText("Use 06:15").assertCountEquals(0)
        compose.onAllNodesWithText("Use 07:00").assertCountEquals(0)
        compose.onAllNodesWithText("07:00").assertCountEquals(0)
        compose.onAllNodesWithText("Peak").assertCountEquals(0)
        compose.onAllNodesWithText(NOT_IN_SAMPLE).assertCountEquals(0)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(wakeRow)
        compose.onNode(wakeRow and hasText("06:15") and hasClickAction()).assertIsDisplayed().assertIsEnabled()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(targetRow)
        compose.onNode(targetRow and hasText("Get by")).assertIsDisplayed()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(alarmRow)
        compose.onNode(alarmRow and hasText("Nothing rings at 06:15") and hasClickAction()).assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(2, alarmOpens)
    }

    /**
     * D10 mode-keyed state & suspended replacement reads (Finding 3): switching live -> sample or sample -> live
     * immediately clears the previous mode's loaded wake time, target, bedtime, caffeine readout, and open sheets
     * while the replacement read is still suspended in flight.
     */
    @Test
    @Config(sdk = [34], application = TestBleApplication::class, qualifiers = "w412dp-h915dp-mdpi")
    fun modeTransitionsClearPreviousLoadedValuesImmediatelyWhileReplacementReadsSuspend() {
        val app = RuntimeEnvironment.getApplication() as NoopApplication
        val vmStore = ViewModelStore()
        var viewModelRef: AppViewModel? = null
        var mounted by mutableStateOf(false)
        var cancelPendingGates: (() -> Unit)? = null

        withProtectedCleanup(
            cleanups = listOf(
                {
                    if (mounted) {
                        compose.runOnIdle { mounted = false }
                        compose.waitForIdle()
                    }
                },
                { cancelPendingGates?.invoke() },
                { viewModelRef?.let { vm -> runBlocking { vm.sampleSandbox.exit() } } },
                { vmStore.clear() },
                { GoldenFixtureBoot.processNameOverride = null },
                { shadowOf(Looper.getMainLooper()).idle() },
                { app.onTerminate() },
                { releaseApplicationOwner(app) },
            ),
        ) {
            assertSame(app, NoopApplication.instanceOrNull())
            val zone = ZoneId.systemDefault()
            val pinnedEvening = LocalDate.of(2026, 12, 22).atTime(21, 0).atZone(zone).toInstant()
            sessionClock.pin(pinnedEvening)
            val activeToday = logicalDayNow(zone)
            assertEquals(LocalDate.of(2026, 12, 22), activeToday)

            SmartAlarmStore.from(app).apply {
                enabled = false
                targetMinutes = 6 * 60 + 15 // 06:15 live wake
                targetOverrides = emptyMap()
            }
            WindDownStore.from(app).apply {
                enabled = false
                tierPercent = SleepTarget.GetBy.percent // Get by (70%) live target
            }

            val liveBedSec = activeToday.atTime(22, 45).atZone(zone).toEpochSecond()
            val liveWakeSec = activeToday.plusDays(1).atTime(6, 15).atZone(zone).toEpochSecond()
            val liveTonight = SleepTonight(
                bed = Bedtime(liveBedSec, Bedtime.Source.Planned, "Planned bedtime"),
                wake = SleepWake(liveWakeSec, 6 * 60 + 15, java.util.Calendar.WEDNESDAY, hasOwnTime = false),
                target = SleepTarget.GetBy,
                need = need.copy(totalMinutes = 450),
                nightsForDebt = 7,
                nightsForNeed = 7,
                rings = liveWakeSec,
                isPhoneAlarmOn = true,
                asleepMinutes = 435.0,
                nightsRecorded = 62,
            )
            val liveCaffeine = SleepCaffeine(
                bed = liveBedSec,
                curve = null,
                atBed = GooseShown.Value(GooseFormatter.level(42.0, DoseUnit.MG)),
                note = "Above 25 mg limit",
                noteTone = GooseTone.Middle,
                track = TodayScale.track(TodayScale.CaffeineAtBed, marker = 42.0, band = 0.0..25.0),
                limit = 25.0,
                clearAt = null,
                isOnBoard = true,
            )

            val sampleBedSec = activeToday.atTime(23, 0).atZone(zone).toEpochSecond()
            val sampleWakeSec = activeToday.plusDays(1).atTime(7, 0).atZone(zone).toEpochSecond()
            val sampleTonight = SleepTonight(
                bed = Bedtime(sampleBedSec, Bedtime.Source.Planned, "Planned bedtime"),
                wake = SleepWake(sampleWakeSec, SAMPLE_PLANNER_WAKE_MINUTE, java.util.Calendar.WEDNESDAY, hasOwnTime = false),
                target = SleepTarget.Peak,
                need = need.copy(totalMinutes = 480),
                nightsForDebt = 7,
                nightsForNeed = 7,
                rings = null,
                isPhoneAlarmOn = false,
                asleepMinutes = 468.0,
                nightsRecorded = 90,
            )
            val sampleCaffeine = SleepCaffeine(
                bed = sampleBedSec,
                curve = null,
                atBed = GooseShown.Value(GooseFormatter.level(18.0, DoseUnit.MG)),
                note = "Within 25 mg limit",
                noteTone = GooseTone.None,
                track = TodayScale.track(TodayScale.CaffeineAtBed, marker = 18.0, band = 0.0..25.0),
                limit = 25.0,
                clearAt = null,
                isOnBoard = true,
            )

            val gates = object {
                @Volatile var liveTonightDeferred = CompletableDeferred(liveTonight)
                @Volatile var liveCaffeineDeferred = CompletableDeferred(liveCaffeine)
                @Volatile var sampleTonightDeferred = CompletableDeferred<SleepTonight>()
                @Volatile var sampleCaffeineDeferred = CompletableDeferred<SleepCaffeine>()
                @Volatile var liveEnteredDeferred = CompletableDeferred<Unit>()
                @Volatile var sampleEnteredDeferred = CompletableDeferred<Unit>()
            }
            cancelPendingGates = {
                gates.liveTonightDeferred.cancel()
                gates.liveCaffeineDeferred.cancel()
                gates.sampleTonightDeferred.cancel()
                gates.sampleCaffeineDeferred.cancel()
                gates.liveEnteredDeferred.cancel()
                gates.sampleEnteredDeferred.cancel()
            }

            val viewModel = createAppViewModel(vmStore, app).also { viewModelRef = it }
            assertSame(app, viewModel.noopApp)
            assertSame(app.writerAdmission, NoopApplication.writerAdmissionOrNull(app))
            assertFalse(GooseSampleSandbox.isSampleActive(app))
            val placed = SemanticsMatcher("is placed") { it.layoutInfo.isPlaced }
            val caffeineRow = hasContentDescription("Caffeine at bed", substring = true)
            val liveCaffeineSpoken = "Caffeine at bed, 42 mg estimated, Above 25 mg limit"
            val sampleCaffeineSpoken = "Caffeine at bed, 18 mg estimated, Within 25 mg limit"
            val loadingCaffeineSpoken = "Caffeine at bed, Loading"

            mounted = true
            compose.setContent {
                if (mounted) {
                    GooseTheme {
                        GooseSleepPlannerHost(
                            viewModel = viewModel,
                            readTonight = { _, sampleMode, _, _, _, _ ->
                                if (sampleMode) {
                                    gates.sampleEnteredDeferred.complete(Unit)
                                    gates.sampleTonightDeferred.await()
                                } else {
                                    gates.liveEnteredDeferred.complete(Unit)
                                    gates.liveTonightDeferred.await()
                                }
                            },
                            readCaffeine = { _, sampleMode, _, _ ->
                                if (sampleMode) {
                                    gates.sampleCaffeineDeferred.await()
                                } else {
                                    gates.liveCaffeineDeferred.await()
                                }
                            },
                        )
                    }
                }
            }

            // 0. Settled initial LIVE mode: distinct live 06:15 wake, 22:45 bedtime, Get by (70%) target, live alarm, and live caffeine render.
            pumpMainUntil {
                compose.onAllNodes(hasContentDescription("Bedtime tonight, 7h 30m in bed, 22:45") and placed)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasContentDescription("Wake up, 06:15", substring = true) and placed).assertIsDisplayed()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Wake up"))
            compose.onNode(hasText("Wake up") and hasText("06:15") and hasClickAction()).assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("Moves bedtime by the same amount").assertIsDisplayed()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Target"))
            compose.onNode(hasText("Target") and hasText("Get by") and hasClickAction()).assertIsDisplayed()
            compose.onNodeWithText("70% of what you need").assertIsDisplayed()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Wake alarm"))
            compose.onNode(hasText("Wake alarm") and hasText("Wed 23 Dec, 06:15") and hasClickAction()).assertIsDisplayed().assertIsEnabled()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(caffeineRow)
            pumpMainUntil {
                compose.onAllNodesWithContentDescription(liveCaffeineSpoken).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(liveCaffeineSpoken).assertIsDisplayed()
            compose.onAllNodes(hasContentDescription("Within 25 mg limit", substring = true)).assertCountEquals(0)

            // Open WakeSheet in live mode right before switching to prove open live sheets reset across the transition.
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Wake up"))
            compose.onNode(hasText("Wake up") and hasClickAction()).performClick()
            compose.onNodeWithText("Use 06:15").assertIsDisplayed()

            // 1. Direction 1 (LIVE -> SAMPLE) while replacement sample read is SUSPENDED:
            //    Live 06:15, 22:45, Get by, 70%, Wed 23 Dec 06:15, live caffeine, and open WakeSheet must disappear immediately.
            gates.sampleTonightDeferred = CompletableDeferred()
            gates.sampleCaffeineDeferred = CompletableDeferred()
            gates.sampleEnteredDeferred = CompletableDeferred()
            compose.runOnIdle {
                runBlocking { viewModel.sampleSandbox.enter(activeToday) }
            }
            assertTrue(GooseSampleSandbox.isSampleActive(app))
            pumpMainUntil { gates.sampleEnteredDeferred.isCompleted }
            assertFalse("Sample replacement read must still be suspended", gates.sampleTonightDeferred.isCompleted)

            compose.onAllNodesWithText("Use 06:15").assertCountEquals(0)
            compose.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
            compose.onNode(hasContentDescription("Bedtime tonight, Loading") and placed).assertIsDisplayed()
            compose.onAllNodes(hasContentDescription("22:45", substring = true) and placed).assertCountEquals(0)
            compose.onAllNodes(hasContentDescription("06:15", substring = true) and placed).assertCountEquals(0)

            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Wake up"))
            compose.onNode(hasText("Wake up") and hasText(NOT_IN_SAMPLE)).assertIsDisplayed()
            compose.onAllNodes(hasText("Wake up") and hasClickAction()).assertCountEquals(0)
            compose.onAllNodesWithText("06:15").assertCountEquals(0)
            compose.onAllNodesWithText("Moves bedtime by the same amount").assertCountEquals(0)

            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Target"))
            compose.onAllNodesWithText("Get by").assertCountEquals(0)
            compose.onAllNodesWithText("70% of what you need").assertCountEquals(0)

            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Wake alarm"))
            compose.onNode(hasText("Wake alarm") and hasText(NOT_IN_SAMPLE)).assertIsDisplayed().assertIsNotEnabled()
            compose.onAllNodesWithText("Wed 23 Dec, 06:15").assertCountEquals(0)

            compose.onNode(hasScrollToNodeAction()).performScrollToNode(caffeineRow)
            compose.onNodeWithContentDescription(loadingCaffeineSpoken).assertIsDisplayed()
            compose.onAllNodes(hasContentDescription("Above 25 mg limit", substring = true)).assertCountEquals(0)
            compose.onAllNodes(hasContentDescription("42 mg", substring = true)).assertCountEquals(0)
            compose.onAllNodes(hasContentDescription("Within 25 mg limit", substring = true)).assertCountEquals(0)

            // Complete the suspended sample reads -> distinct sample 07:00 (Fact + Not in sample data) and Peak (100%) render.
            compose.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
            gates.sampleTonightDeferred.complete(sampleTonight)
            gates.sampleCaffeineDeferred.complete(sampleCaffeine)
            pumpMainUntil {
                compose.onAllNodes(hasContentDescription("Bedtime tonight, 8h in bed, 23:00") and placed)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasContentDescription("Wake up, 07:00", substring = true) and placed).assertIsDisplayed()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Wake up"))
            compose.onNode(hasText("Wake up") and hasText("07:00") and hasText(NOT_IN_SAMPLE)).assertIsDisplayed()
            compose.onAllNodes(hasText("Wake up") and hasClickAction()).assertCountEquals(0)
            compose.onAllNodesWithText("06:15").assertCountEquals(0)
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Target"))
            compose.onNode(hasText("Target") and hasText("Peak") and hasClickAction()).assertIsDisplayed()
            compose.onNodeWithText("All of what you need").assertIsDisplayed()
            compose.onAllNodesWithText("Get by").assertCountEquals(0)
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(caffeineRow)
            pumpMainUntil {
                compose.onAllNodesWithContentDescription(sampleCaffeineSpoken).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(sampleCaffeineSpoken).assertIsDisplayed()
            compose.onAllNodes(hasContentDescription("Above 25 mg limit", substring = true)).assertCountEquals(0)
            compose.onAllNodes(hasContentDescription("42 mg", substring = true)).assertCountEquals(0)

            // Open TargetSheet in sample mode right before exiting to prove sample sheets also unmount on sample -> live.
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Target"))
            compose.onNode(hasText("Target") and hasClickAction()).performClick()
            compose.onNode(hasText("Perform") and hasClickAction()).assertIsDisplayed()

            // 2. Direction 2 (SAMPLE -> LIVE) while replacement live read is SUSPENDED:
            //    Sample 07:00, 23:00, Peak, All of what you need, Not in sample data, sample caffeine, and open TargetSheet disappear immediately.
            gates.liveTonightDeferred = CompletableDeferred()
            gates.liveCaffeineDeferred = CompletableDeferred()
            gates.liveEnteredDeferred = CompletableDeferred()
            compose.runOnIdle {
                runBlocking { viewModel.sampleSandbox.exit() }
            }
            assertFalse(GooseSampleSandbox.isSampleActive(app))
            pumpMainUntil { gates.liveEnteredDeferred.isCompleted }
            assertFalse("Live replacement read must still be suspended", gates.liveTonightDeferred.isCompleted)

            compose.onAllNodes(hasText("Perform") and hasClickAction()).assertCountEquals(0)
            compose.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
            compose.onNode(hasContentDescription("Bedtime tonight, Loading") and placed).assertIsDisplayed()
            compose.onAllNodes(hasContentDescription("23:00", substring = true) and placed).assertCountEquals(0)
            compose.onAllNodes(hasContentDescription("07:00", substring = true) and placed).assertCountEquals(0)

            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Wake up"))
            compose.onAllNodesWithText("07:00").assertCountEquals(0)
            compose.onAllNodesWithText(NOT_IN_SAMPLE).assertCountEquals(0)

            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Target"))
            compose.onAllNodesWithText("Peak").assertCountEquals(0)
            compose.onAllNodesWithText("All of what you need").assertCountEquals(0)

            compose.onNode(hasScrollToNodeAction()).performScrollToNode(caffeineRow)
            compose.onNodeWithContentDescription(loadingCaffeineSpoken).assertIsDisplayed()
            compose.onAllNodes(hasContentDescription("Within 25 mg limit", substring = true)).assertCountEquals(0)
            compose.onAllNodes(hasContentDescription("18 mg", substring = true)).assertCountEquals(0)
            compose.onAllNodes(hasContentDescription("Above 25 mg limit", substring = true)).assertCountEquals(0)

            // Complete the suspended live reads -> live interactive 06:15, Get by (70%), and Wed 23 Dec 06:15 render again.
            compose.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
            gates.liveTonightDeferred.complete(liveTonight)
            gates.liveCaffeineDeferred.complete(liveCaffeine)
            pumpMainUntil {
                compose.onAllNodes(hasContentDescription("Bedtime tonight, 7h 30m in bed, 22:45") and placed)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasContentDescription("Wake up, 06:15", substring = true) and placed).assertIsDisplayed()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Wake up"))
            compose.onNode(hasText("Wake up") and hasText("06:15") and hasClickAction()).assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("Moves bedtime by the same amount").assertIsDisplayed()
            compose.onAllNodesWithText("07:00").assertCountEquals(0)
            compose.onAllNodesWithText(NOT_IN_SAMPLE).assertCountEquals(0)
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Target"))
            compose.onNode(hasText("Target") and hasText("Get by") and hasClickAction()).assertIsDisplayed()
            compose.onNodeWithText("70% of what you need").assertIsDisplayed()
            compose.onAllNodesWithText("Peak").assertCountEquals(0)
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Wake alarm"))
            compose.onNode(hasText("Wake alarm") and hasText("Wed 23 Dec, 06:15") and hasClickAction()).assertIsDisplayed().assertIsEnabled()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(caffeineRow)
            pumpMainUntil {
                compose.onAllNodesWithContentDescription(liveCaffeineSpoken).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(liveCaffeineSpoken).assertIsDisplayed()
            compose.onAllNodes(hasContentDescription("Within 25 mg limit", substring = true)).assertCountEquals(0)
            compose.onAllNodes(hasContentDescription("18 mg", substring = true)).assertCountEquals(0)
        }
    }

    @Test
    @Config(sdk = [34], application = TestBleApplication::class, qualifiers = "w412dp-h915dp-mdpi")
    fun sampleTargetSurvivesBackAndRemountOnlyForTheSameSession() {
        val app = RuntimeEnvironment.getApplication() as NoopApplication
        val owners = ViewModelStore()
        var mounted by mutableStateOf<AppViewModel?>(null)
        withProtectedCleanup(
            cleanups = listOf(
                { compose.runOnIdle { mounted = null }; compose.waitForIdle() },
                { GoldenFixtureBoot.processNameOverride = null },
                { if (app.writerAdmission.isSampleMode) runBlocking { app.writerAdmission.exitSampleMode() } },
                { owners.clear() },
                { shadowOf(Looper.getMainLooper()).idle() },
                { app.onTerminate() },
                { releaseApplicationOwner(app) },
            ),
        ) {
            sessionClock.pin(today.atTime(21, 0).atZone(ZoneId.systemDefault()).toInstant())
            val live = WindDownStore.from(app).apply {
                enabled = false
                tierPercent = SleepTarget.Perform.percent
            }
            val alarm = SmartAlarmStore.from(app).apply { enabled = false; targetMinutes = 375 }
            val owner = createAppViewModel(owners, app)
            compose.setContent {
                mounted?.let { vm ->
                    GooseTheme {
                        GooseSleepPlannerHost(
                            viewModel = vm,
                            onBack = { mounted = null },
                            readTonight = { context, _, date, zone, now, target ->
                                SleepTonight.read(context, date, zone, now, target, readTonightNeed = { null })
                            },
                            readCaffeine = { _, _, _, _ -> kotlinx.coroutines.awaitCancellation() },
                        )
                    }
                }
            }
            val row = hasText("Target") and hasClickAction()
            fun expectTarget(target: SleepTarget) {
                compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Target"))
                pumpMainUntil { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(row and hasText(target.text)).assertIsDisplayed()
            }
            fun open(vm: AppViewModel, expected: SleepTarget) {
                compose.runOnIdle { mounted = vm }
                pumpMainUntil {
                    compose.onAllNodesWithContentDescription("Wake up, ", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                expectTarget(expected)
            }
            fun chooseGetBy() {
                compose.onNode(row).performClick()
                compose.onNode(hasText("Get by") and hasClickAction()).performClick()
                expectTarget(SleepTarget.GetBy)
                compose.onNodeWithText("70% of what you need").assertIsDisplayed()
            }
            fun back() {
                compose.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
                compose.onNodeWithContentDescription("Back").performClick()
                compose.onNodeWithTag(SLEEP_PLANNER_TAG).assertDoesNotExist()
            }

            GoldenFixtureBoot.processNameOverride = app.packageName + SampleContext.PROCESS_SUFFIX
            assertTrue(inSample())
            open(owner, SleepTarget.Peak)
            chooseGetBy()
            back()
            open(owner, SleepTarget.GetBy)
            back()
            assertEquals(SleepTarget.Perform.percent, live.tierPercent)
            assertEquals(375, alarm.targetMinutes)

            // A new Sample activity owns a fresh view model, even with the same pinned date.
            owners.clear()
            val next = createAppViewModel(owners, app)
            open(next, SleepTarget.Peak)
            back()
            GoldenFixtureBoot.processNameOverride = null
            open(next, SleepTarget.Perform)
            back()

            // In-process sessions can reuse that same view model across exit and re-entry.
            runBlocking { next.sampleSandbox.enter(today) }
            open(next, SleepTarget.Peak)
            chooseGetBy()
            back()
            open(next, SleepTarget.GetBy)
            back()
            runBlocking {
                next.sampleSandbox.exit()
                next.sampleSandbox.enter(today)
            }
            open(next, SleepTarget.Peak)
            assertEquals(SleepTarget.Perform.percent, live.tierPercent)
            assertEquals(375, alarm.targetMinutes)
        }
    }

    /** D10 signal 1 (`inSample() == true`): isolates read-time sync, live alarm reads, writes, scheduling, BLE, and stale callbacks. */
    @Test
    @Config(sdk = [34], application = TestBleApplication::class, qualifiers = "w412dp-h915dp-mdpi")
    fun sampleProcessSignalIsolatesPlannerReadsWritesSchedulingAndBle() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as NoopApplication
        var previousExactAlarms: Boolean? = null
        withProtectedCleanup(
            cleanups = listOf(
                { GoldenFixtureBoot.processNameOverride = null },
                { NoopPrefs.setBuzzWhoop4WithAlarm(app, false) },
                { previousExactAlarms?.let(ShadowAlarmManager::setCanScheduleExactAlarms) },
                { shadowOf(Looper.getMainLooper()).idle() },
                { app.onTerminate() },
                { releaseApplicationOwner(app) },
            ),
        ) {
            assertSame(app, NoopApplication.instanceOrNull())
            previousExactAlarms = app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            NoopPrefs.setBuzzWhoop4WithAlarm(app, true)
            val liveAlarm = SmartAlarmStore.from(app).apply {
                enabled = true
                targetMinutes = 320 // 05:20 initial live wake before positive control
                targetOverrides = mapOf(java.util.Calendar.WEDNESDAY to 315)
            }
            val liveWindDown = WindDownStore.from(app).apply {
                enabled = true
                tierPercent = SleepTarget.Perform.percent
                sleepNeedMinutes = 510
                ledgerTonightMinutes = 505
            }
            fun scheduled() = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms
                .map { it.triggerAtMs to shadowOf(it.operation).savedIntent.action }

            val tonightState = mutableStateOf<RecoveryRead<SleepTonight>>(RecoveryRead.Done(tonight()))
            val sampleTargetState = mutableStateOf(SleepTarget.Peak)
            var tries = 0
            var alarmOpens = 0
            var liveWakeCalls = 0
            var liveScheduleCalls = 0
            // Capture callbacks BEFORE inSample() flips true to prove both live positive wiring and invocation-time sample isolation.
            val actions = buildSleepPlannerActions(
                context = app,
                isSampleActive = { isSamplePlannerMode(app) },
                tonightState = tonightState,
                sampleTargetState = sampleTargetState,
                onTriesChanged = { tries++ },
                applyLiveWake = { _, minute ->
                    liveWakeCalls++
                    liveAlarm.targetMinutes = minute
                    SmartAlarmScheduler.arm(app, liveAlarm)
                    app.ble.phoneAlarmTapped()
                },
                scheduleLiveWindDown = { store ->
                    liveScheduleCalls++
                    WindDownScheduler.schedule(app, store, liveAlarm.targetMinutes, liveAlarm.targetOverrides)
                },
                onOpenAlarm = { alarmOpens++ },
            )

            // 1. Live positive control BEFORE processNameOverride: proves callbacks drive live prefs, scheduler, navigation, and BLE alarm taps.
            assertFalse(inSample())
            assertFalse(GooseSampleSandbox.isSampleActive(app))
            assertFalse(isSamplePlannerMode(app))
            shadowOf(Looper.getMainLooper()).idle()
            val bleTapsBeforeLiveControl = app.ble.assembly.commands.strapAlarm.timesTapped

            actions.setWake(330) // 05:30 live user wake
            actions.openAlarm()
            actions.setTarget(SleepTarget.GetBy)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(1, liveWakeCalls)
            assertEquals(1, alarmOpens)
            assertEquals(1, liveScheduleCalls)
            assertEquals(2, tries)
            assertEquals(bleTapsBeforeLiveControl + 1, app.ble.assembly.commands.strapAlarm.timesTapped)
            assertEquals(330, SmartAlarmStore.from(app).targetMinutes)
            assertEquals(SleepTarget.GetBy.percent, WindDownStore.from(app).tierPercent)

            // Snapshot clean live baseline right before entering `:sample` process mode, with non-null loaded tonightState.
            tonightState.value = RecoveryRead.Done(tonight())
            val alarmsBefore = scheduled()
            assertTrue(alarmsBefore.size >= 2)
            val bleTapsBeforeSample = app.ble.assembly.commands.strapAlarm.timesTapped
            val wakeCallsBeforeSample = liveWakeCalls
            val scheduleCallsBeforeSample = liveScheduleCalls
            val alarmOpensBeforeSample = alarmOpens
            val triesBeforeSample = tries

            // 2. Flip `:sample` process signal (`inSample() == true`): all live reads, writes, schedules, navigation, and BLE taps stop.
            GoldenFixtureBoot.processNameOverride = app.packageName + SampleContext.PROCESS_SUFFIX
            assertTrue(inSample())
            assertFalse(GooseSampleSandbox.isSampleActive(app))

            val readInSample = SleepTonight.read(
                context = app,
                today = today,
                zone = utc,
                now = Instant.ofEpochSecond(at(today, 21)),
                sampleTarget = sampleTargetState.value,
                readTonightNeed = { need },
            )
            assertEquals(SAMPLE_PLANNER_WAKE_MINUTE, readInSample.wake.minute)
            assertFalse(readInSample.wake.hasOwnTime)
            assertFalse(readInSample.isPhoneAlarmOn)
            assertNull(readInSample.rings)
            assertEquals(SleepTarget.Peak, readInSample.target)
            // Read-time sync was suppressed: WindDownStore kept live 505 / 510 instead of mutating to need.totalMinutes (490).
            assertEquals(505, WindDownStore.from(app).ledgerTonightMinutes)
            assertEquals(510, WindDownStore.from(app).sleepNeedMinutes)

            actions.setWake(360)
            actions.openAlarm()
            actions.setTarget(SleepTarget.Perform)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(SleepTarget.Perform, sampleTargetState.value)
            assertEquals(triesBeforeSample + 1, tries)
            assertEquals(alarmOpensBeforeSample, alarmOpens)
            assertEquals(wakeCallsBeforeSample, liveWakeCalls)
            assertEquals(scheduleCallsBeforeSample, liveScheduleCalls)
            assertEquals(bleTapsBeforeSample, app.ble.assembly.commands.strapAlarm.timesTapped)
            assertEquals(330, SmartAlarmStore.from(app).targetMinutes)
            assertEquals(mapOf(java.util.Calendar.WEDNESDAY to 315), SmartAlarmStore.from(app).targetOverrides)
            assertEquals(SleepTarget.GetBy.percent, WindDownStore.from(app).tierPercent)
            assertEquals(alarmsBefore, scheduled())
        }
    }

    /** D10 signal 2 (`GooseSampleSandbox.isSampleActive(context) == true`): isolates live stores/BLE across enter -> exit transitions. */
    @Test
    @Config(sdk = [34], application = TestBleApplication::class, qualifiers = "w412dp-h915dp-mdpi")
    fun sampleSandboxSignalIsolatesPlannerAcrossModeTransitionsAndRestoresLiveBehaviourOnExit() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as NoopApplication
        var previousExactAlarms: Boolean? = null
        val vmStore = ViewModelStore()
        var viewModelRef: AppViewModel? = null

        withProtectedCleanup(
            cleanups = listOf(
                { viewModelRef?.let { vm -> runBlocking { vm.sampleSandbox.exit() } } },
                { vmStore.clear() },
                { NoopPrefs.setBuzzWhoop4WithAlarm(app, false) },
                { previousExactAlarms?.let(ShadowAlarmManager::setCanScheduleExactAlarms) },
                { shadowOf(Looper.getMainLooper()).idle() },
                { app.onTerminate() },
                { releaseApplicationOwner(app) },
            ),
        ) {
            assertSame(app, NoopApplication.instanceOrNull())
            previousExactAlarms = app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            NoopPrefs.setBuzzWhoop4WithAlarm(app, true)
            val liveAlarm = SmartAlarmStore.from(app).apply {
                enabled = true
                targetMinutes = 345 // 05:45 live user wake
                targetOverrides = mapOf(java.util.Calendar.WEDNESDAY to 330)
            }
            val liveWindDown = WindDownStore.from(app).apply {
                enabled = true
                tierPercent = SleepTarget.GetBy.percent
                sleepNeedMinutes = 500
                ledgerTonightMinutes = 515
            }
            SmartAlarmScheduler.arm(app, liveAlarm)
            WindDownScheduler.schedule(app, liveWindDown, wakeMinutes = 345, perDayWake = liveAlarm.targetOverrides)
            fun scheduled() = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms
                .map { it.triggerAtMs to shadowOf(it.operation).savedIntent.action }
            val alarmsBefore = scheduled()
            assertTrue(alarmsBefore.size >= 2)

            val viewModel = createAppViewModel(vmStore, app).also { viewModelRef = it }
            assertSame(app, viewModel.noopApp)
            assertSame(app.writerAdmission, NoopApplication.writerAdmissionOrNull(app))
            assertFalse(inSample())
            assertFalse(GooseSampleSandbox.isSampleActive(app))

            val tonightState = mutableStateOf<RecoveryRead<SleepTonight>>(RecoveryRead.Done(tonight()))
            val sampleTargetState = mutableStateOf(SleepTarget.Peak)
            var alarmOpens = 0
            // Build production AppViewModel-backed actions while still in LIVE mode.
            val actions = buildSleepPlannerActions(
                context = app,
                viewModel = viewModel,
                tonightState = tonightState,
                sampleTargetState = sampleTargetState,
                onTriesChanged = {},
                onOpenAlarm = { alarmOpens++ },
            )

            // Enter GooseSampleSandbox (inSample() remains false; GooseSampleSandbox.isSampleActive(app) becomes true).
            viewModel.sampleSandbox.enter(today)
            shadowOf(Looper.getMainLooper()).idle()
            val bleTapsInSample = app.ble.assembly.commands.strapAlarm.timesTapped
            assertFalse(inSample())
            assertTrue(GooseSampleSandbox.isSampleActive(app))

            val sandboxRead = SleepTonight.read(
                context = app,
                today = today,
                zone = utc,
                now = Instant.ofEpochSecond(at(today, 21)),
                sampleTarget = SleepTarget.Peak,
                readTonightNeed = { need },
            )
            assertEquals(SAMPLE_PLANNER_WAKE_MINUTE, sandboxRead.wake.minute)
            assertFalse(sandboxRead.wake.hasOwnTime)
            assertFalse(sandboxRead.isPhoneAlarmOn)
            assertNull(sandboxRead.rings)
            assertEquals(SleepTarget.Peak, sandboxRead.target)
            assertEquals(515, WindDownStore.from(app).ledgerTonightMinutes)

            // Stale live-captured callbacks invoked during active GooseSampleSandbox must not touch live stores, schedulers, navigation, or BLE.
            tonightState.value = RecoveryRead.Done(sandboxRead)
            actions.setWake(390)
            actions.openAlarm()
            actions.setTarget(SleepTarget.Perform)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(SleepTarget.Perform, sampleTargetState.value)
            assertEquals(0, alarmOpens)
            assertEquals(bleTapsInSample, app.ble.assembly.commands.strapAlarm.timesTapped)
            assertEquals(345, SmartAlarmStore.from(app).targetMinutes)
            assertEquals(mapOf(java.util.Calendar.WEDNESDAY to 330), SmartAlarmStore.from(app).targetOverrides)
            assertEquals(SleepTarget.GetBy.percent, WindDownStore.from(app).tierPercent)
            assertEquals(alarmsBefore, scheduled())

            // Exit GooseSampleSandbox back to live mode: live callbacks work again without restriction.
            viewModel.sampleSandbox.exit()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(GooseSampleSandbox.isSampleActive(app))

            val liveRead = SleepTonight.read(
                context = app,
                today = today,
                zone = utc,
                now = Instant.ofEpochSecond(at(today, 21)),
                readTonightNeed = { need },
            )
            assertEquals(330, liveRead.wake.minute)
            assertTrue(liveRead.wake.hasOwnTime)
            assertTrue(liveRead.isPhoneAlarmOn)
            assertEquals(SleepTarget.GetBy, liveRead.target)
            assertEquals(need.totalMinutes, WindDownStore.from(app).ledgerTonightMinutes)

            val bleTapsAfterExit = app.ble.assembly.commands.strapAlarm.timesTapped
            tonightState.value = RecoveryRead.Done(liveRead)
            actions.setWake(340)
            actions.openAlarm()
            actions.setTarget(SleepTarget.Perform)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, alarmOpens)
            assertEquals(bleTapsAfterExit + 1, app.ble.assembly.commands.strapAlarm.timesTapped)
            assertEquals(mapOf(java.util.Calendar.WEDNESDAY to 340), SmartAlarmStore.from(app).targetOverrides)
            assertEquals(SleepTarget.Perform.percent, WindDownStore.from(app).tierPercent)
        }
    }
}
