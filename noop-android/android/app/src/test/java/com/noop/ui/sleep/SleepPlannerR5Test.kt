package com.noop.ui.sleep

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * DESIGN-SPEC-R5 §1: the planner's words for every tier and state, and the night ruler's labels, which must never
 * touch each other, the now line, the smart window or any span, at 1.0x and 1.3x, after midnight and on a DST night.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SleepPlannerR5Test {

    @get:Rule val compose = createComposeRule()

    private val clock: (LocalTime) -> String = { "%02d:%02d".format(it.hour, it.minute) }
    private val clock12: (LocalTime) -> String = { java.time.format.DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US).format(it) }
    private fun plain(s: String) = s.replace(NB, ' ').replace(WJ.toString(), "")
    private val need = GooseSleepNeedBreakdown(needMinutes = 480, debtMinutes = 80, nights = 3, tonightMinutes = 560)

    // ---- Words ------------------------------------------------------------------------------------------------

    @Test fun theContextLineAlwaysSaysWhatTheChosenTierGives() {
        assertEquals("Tonight 9h 20m = 8h 00m need + 1h 20m debt", plain(GooseSleepPlannerLogic.plannerContext(100, need, 480, true)))
        assertEquals("7h 56m in bed · 85% of tonight's 9h 20m", plain(GooseSleepPlannerLogic.plannerContext(85, need, 480, true)))
        assertEquals("6h 32m in bed · 70% of tonight's 9h 20m", plain(GooseSleepPlannerLogic.plannerContext(70, need, 480, true)))
        assertEquals("No sleep ledger yet · 8h 00m planner need", plain(GooseSleepPlannerLogic.plannerContext(100, null, 480, true)))
        assertEquals("6h 48m in bed · 85% of your 8h 00m planner need", plain(GooseSleepPlannerLogic.plannerContext(85, null, 480, true)))
        assertEquals("Reading your sleep ledger…", GooseSleepPlannerLogic.plannerContext(100, null, 480, false))
    }

    @Test fun theSourceLineNamesWhereTheMinutesCameFrom() {
        assertEquals("Need and debt from your sleep ledger · 3 nights", plain(GooseSleepPlannerLogic.plannerSource(100, need, true)!!))
        assertEquals("Tonight 9h 20m = 8h 00m need + 1h 20m debt · from your sleep ledger",
            plain(GooseSleepPlannerLogic.plannerSource(85, need, true)!!))
        assertTrue(GooseSleepPlannerLogic.plannerSource(100, null, true)!!.startsWith("Planner need"))
        assertNull("nothing is claimed while the ledger loads", GooseSleepPlannerLogic.plannerSource(100, null, false))
    }

    private val utc = ZoneOffset.UTC
    private val wake = ZonedDateTime.of(2026, 12, 9, 6, 30, 0, 0, utc)
    private val deadline = wake.plusMinutes(30)
    private val bed = wake.minusMinutes(560)
    private val windDown = bed.minusMinutes(45)

    private fun readout(now: ZonedDateTime, phoneOn: Boolean = true, exact: Boolean = true) = plain(
        GooseSleepPlannerLogic.plannerReadout(now, wake, deadline, windDown, bed, 560, phoneOn, exact, null, clock),
    )

    @Test fun theReadoutTakesOneCaseAtATime() {
        assertEquals("Now 19:42 · wind-down in 43 min · alarm by 07:00", readout(ZonedDateTime.of(2026, 12, 8, 19, 42, 0, 0, utc)))
        assertEquals("Now 20:50 · bed in 20 min · alarm by 07:00", readout(ZonedDateTime.of(2026, 12, 8, 20, 50, 0, 0, utc)))
        assertEquals("Wake window open · rings by 07:00", readout(wake.plusMinutes(5)))
        assertEquals("Phone alarm off · bed-by uses earliest wake 06:30", readout(wake.minusHours(10), phoneOn = false))
        assertEquals("Window set · phone can't ring yet · allow exact alarms below", readout(wake.minusHours(10), exact = false))
    }

    /** A1 (`01h`, `01i`): the strap line never promises a phone alarm that cannot ring. */
    @Test fun theStrapSubtitleOnlyPromisesAPhoneAlarmThatCanRing() {
        fun sub(phone: Boolean, exact: Boolean) = plain(GooseSleepPlannerLogic.strapBuzzSubtitle("WHOOP 4.0", "06:30", "07:00", phone, exact))
        assertEquals("WHOOP 4.0 buzzes at 06:30 · the phone rings by 07:00", sub(phone = true, exact = true))
        assertEquals("WHOOP 4.0 buzzes at 06:30 · phone can't ring yet", sub(phone = true, exact = false))
        assertEquals("WHOOP 4.0 buzzes at 06:30 · no phone alarm", sub(phone = false, exact = true))
        assertFalse("exact alarms denied: the phone cannot ring", "the phone rings by" in sub(phone = true, exact = false))
        assertFalse("no phone alarm: nothing rings", "rings by" in sub(phone = false, exact = false))
    }

    /** B3: at 06:45 inside today's 06:30–07:00 window the screen reads today's window, so the open-window readout shows. */
    @Test fun anOpenWindowIsTheOneThePlannerReads() {
        val at = ZonedDateTime.of(2026, 12, 9, 6, 45, 0, 0, utc) // a Wednesday
        val start = GooseSleepPlannerLogic.openWindowStart(at, 30, emptySet()) { 6 * 60 + 30 }
        assertEquals(wake, start)
        assertEquals("Wake window open · rings by 07:00", readout(at))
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

    @Test fun aClocksBackNightSaysSoAndMarksTheRuler() {
        val berlin = ZoneId.of("Europe/Berlin")
        val dstWake = ZonedDateTime.of(2026, 10, 25, 6, 30, 0, 0, berlin)
        val change = GooseSleepPlannerLogic.clockChangeBetween(dstWake.minusHours(12), dstWake)
        assertNotNull(change)
        assertTrue(change!!.back)
        val line = GooseSleepPlannerLogic.plannerReadout(dstWake.minusHours(12), dstWake, dstWake.plusMinutes(30),
            dstWake.minusMinutes(605), dstWake.minusMinutes(560), 560, true, true, change, clock)
        assertEquals("Clocks go back tonight · 9h 20m in bed includes the extra hour", plain(line))
        val ruler = GooseSleepPlannerLogic.nightRuler(dstWake.minusHours(12), dstWake, dstWake.plusMinutes(30), 560, 100, 45, true, clock)
        assertEquals("clocks back 03:00 → 02:00 · window 06:30–07:00", plain(ruler.caption))
        assertNotNull(ruler.clockChange)
        // On the instant timeline the Full bed-by reads 22:10 on the wall clock.
        assertEquals("wind-down 21:25 · bed 22:10", ruler.tiers.first().callout)
    }

    @Test fun valuesNeverSplitFromTheirUnitsOrPrepositions() {
        val lines = listOf(
            GooseSleepPlannerLogic.plannerContext(85, need, 480, true),
            GooseSleepPlannerLogic.plannerContext(100, need, 480, true),
            GooseSleepPlannerLogic.plannerSource(100, need, true)!!,
            GooseSleepPlannerLogic.plannerReadout(ZonedDateTime.of(2026, 12, 8, 19, 42, 0, 0, utc), wake, deadline, windDown, bed, 560, true, true, null, clock),
            GooseSleepPlannerLogic.plannerReadout(wake, wake, deadline, windDown, bed, 560, false, true, null, clock),
        )
        val split = Regex("""\d[hm%]? \d|\d (min|nights?)\b|\b(by|wake|of) \d|\d+% of""")
        lines.forEach { assertNull("a value splits from its unit in: $it", split.find(it)) }
    }

    @Test fun seventyPercentCrossesMidnight() {
        val lateWake = ZonedDateTime.of(2026, 12, 9, 6, 45, 0, 0, utc)
        val ruler = GooseSleepPlannerLogic.nightRuler(lateWake.minusHours(11), lateWake, lateWake.plusMinutes(30), 560, 70, 45, true, clock)
        assertEquals("wind-down 23:28 · bed 00:13", ruler.tiers.last().callout)
        assertTrue("the chosen 70 % row carries the wind-down", ruler.tiers.last().windDown != null)
        assertTrue(ruler.tiers.take(2).all { it.windDown == null })
    }

    // ---- Night ruler layout -----------------------------------------------------------------------------------

    /** One composition per test, so each case swaps the ruler, tier and font scale in place. */
    private val shown = mutableStateOf<Triple<GooseSleepPlannerLogic.NightRuler, Int, Float>?>(null)

    private fun showRuler(ruler: GooseSleepPlannerLogic.NightRuler, selected: Int, fontScale: Float) {
        if (shown.value == null) compose.setContent {
            val (r, tier, scale) = shown.value ?: return@setContent
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, scale)) {
                GooseTheme {
                    NightRulerPlot(r, tier, windowOutlined = false, onSelect = {},
                        modifier = Modifier.padding(horizontal = GooseSpacing.S16).fillMaxWidth().height(260.dp))
                }
            }
        }
        shown.value = Triple(ruler, selected, fontScale)
        compose.waitForIdle()
    }

    private fun bounds(tag: String): List<Rect> =
        compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }

    private fun Rect.overlaps(o: Rect) = left < o.right && o.left < right && top < o.bottom && o.top < bottom

    /** Every chart label against every other label, every track (spans, band, now tick, DST tick), the now line and the window. */
    private fun assertNoCollisions(ruler: GooseSleepPlannerLogic.NightRuler, case: String) {
        // A dropped hour is composed but never placed: it has no area and is not drawn.
        val texts = bounds(RULER_TEXT_TAG).filter { it.width > 0f }
        val tracks = bounds(RULER_TRACK_TAG)
        assertEquals(case, 3, tracks.size)
        assertTrue("$case: labels were placed", texts.size >= 5)
        for (i in texts.indices) for (j in i + 1 until texts.size) {
            assertFalse("$case: labels ${texts[i]} and ${texts[j]} overlap", texts[i].overlaps(texts[j]))
        }
        texts.forEach { t -> tracks.forEach { assertFalse("$case: label $t crosses a track $it", t.overlaps(it)) } }
        val track = tracks.first()
        val inset = with(compose.density) { GooseSpacing.S4.toPx() }
        fun x(f: Float) = track.left + inset + f * (track.width - inset * 2f)
        val axisTop = tracks.maxOf { it.bottom }
        texts.filter { it.bottom <= axisTop }.forEach { t ->
            ruler.now?.let { assertFalse("$case: label $t sits on the now line", x(it) in t.left..t.right) }
            ruler.window?.let { w -> assertFalse("$case: label $t enters the window", t.left < x(w.endInclusive) && x(w.start) < t.right) }
            assertTrue("$case: label $t runs off the plot", t.left >= track.left - 0.5f && t.right <= track.right + 0.5f)
        }
        // A placed label is shown whole: never cut to `bed 9:…`.
        compose.onAllNodesWithTag(RULER_TEXT_TAG, useUnmergedTree = true).fetchSemanticsNodes().filter { it.boundsInRoot.width > 0f }.forEach { node ->
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            val layout = layouts.single()
            assertFalse("$case: '${layout.layoutInput.text}' is cut",
                layout.isLineEllipsized(0) || layout.size.width < layout.multiParagraph.maxIntrinsicWidth - 0.5f)
        }
    }

    @Test fun rulerLabelsNeverCollideAcrossTiersScalesMidnightAndDst() {
        val cases = buildList {
            for (tier in listOf(100, 85, 70)) for (scale in listOf(1f, 1.3f)) {
                add(Triple("tier $tier at ${scale}x", scale,
                    GooseSleepPlannerLogic.nightRuler(ZonedDateTime.of(2026, 12, 8, 19, 42, 0, 0, utc), wake, deadline, 560, tier, 45, true, clock) to tier))
            }
            val late = ZonedDateTime.of(2026, 12, 9, 6, 45, 0, 0, utc)
            for (scale in listOf(1f, 1.3f)) {
                add(Triple("after midnight at ${scale}x", scale,
                    GooseSleepPlannerLogic.nightRuler(late.minusHours(11), late, late.plusMinutes(30), 560, 70, 45, true, clock) to 70))
            }
            // After midnight with `now` inside the chosen span, on the phone's 12-hour clock (`wind-down 8:51 PM · bed 9:36 PM`).
            for (scale in listOf(1f, 1.3f)) {
                add(Triple("now inside the span after midnight at ${scale}x", scale,
                    GooseSleepPlannerLogic.nightRuler(wake.withHour(1).withMinute(15), wake, deadline, 534, 100, 45, true, clock12) to 100))
            }
            val berlin = ZonedDateTime.of(2026, 10, 25, 6, 30, 0, 0, ZoneId.of("Europe/Berlin"))
            for (scale in listOf(1f, 1.3f)) {
                add(Triple("DST at ${scale}x", scale,
                    GooseSleepPlannerLogic.nightRuler(berlin.minusHours(11), berlin, berlin.plusMinutes(30), 560, 100, 45, true, clock) to 100))
            }
        }
        for ((case, scale, pair) in cases) {
            val (ruler, tier) = pair
            showRuler(ruler, tier, scale)
            assertNoCollisions(ruler, case)
        }
    }

    @Test fun placementSlidesALabelOutOfAnObstacleAndDropsACrowdedHour() {
        // A 100 px label anchored at 40 with an obstacle over 30..80 goes right of it.
        val spots = placeRulerTexts(listOf(100, 40), listOf(40f, 95f), listOf(false, true), 400, listOf(30f..80f), 8f)
        assertEquals(80 to 100, spots[0])
        assertNull("an hour centred under a placed label is dropped, not moved", spots[1])
        // A 120 px call-out that fits no gap whole takes its 60 px short form; with no fallback it is dropped, never cut.
        val squeezed = placeRulerTexts(listOf(120), listOf(10f), listOf(false), 200, listOf(90f..130f), 8f, fallbacks = listOf(60))
        assertEquals(10 to 60, squeezed[0])
        assertNull(placeRulerTexts(listOf(120), listOf(10f), listOf(false), 200, listOf(90f..130f), 8f)[0])
    }

    // ---- Morning read-back (A3) -------------------------------------------------------------------------------

    @Test fun theNightHeadlineIsSleepVsNeedAndTheMinorsAgree() {
        val date = LocalDate.of(2026, 12, 3)
        val start = date.minusDays(1).atTime(22, 30).toEpochSecond(ZoneOffset.UTC)
        val end = date.atTime(6, 30).toEpochSecond(ZoneOffset.UTC)
        val night = CoreRead.Night(start, end, 0.94, 50, 65.0, false, listOf(CoreRead.Night.Stage("light", start, end)))
        val day = CoreRead.parseDay("""{"day":"2026-12-03","rest":88,"sleepMinutes":450}""")
        val debt = CoreSleepDebt.Ledger(
            nightCount = 7, onTarget = false, isDebt = true, deltas = listOf(-82.0), headline = "", tag = "", read = "",
            balanceText = "1h 22m", needText = "8h 20m", tone = "", balanceMin = -82.0, needMin = 500.0,
        )
        val snapshot = GooseSleepSnapshot(date, day, night, emptyList(), emptyList(), emptyList(), null, sleepDebt = debt)
        val state = com.noop.ui.SleepStateReducer.reduce(false, date, day, night)
        compose.setContent {
            GooseTheme {
                Column(Modifier.fillMaxSize()) {
                    SleepNightPage(date, state, snapshot, null, {}, {}, false, {}, { _, _ -> }, {}, {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("SLEEP VS NEED").assertExists()
        compose.onNodeWithText("\u00A0of\u00A08h\u00A020m\u00A0needed · in\u00A0bed\u00A0", substring = true).assertExists()
        compose.onNodeWithText("% of need", substring = true).assertExists()
        compose.onNodeWithText("Need last night").assertExists()
    }

    @Test fun theWakeReadBackWrapsOnlyBetweenClauses() {
        val kept = keepClauses("Alarm at deadline 07:00 · phone restarted overnight, smart wake paused")
        assertEquals(listOf("Alarm${NB}at${NB}deadline${NB}07:00", "phone${NB}restarted${NB}overnight,${NB}smart${NB}wake${NB}paused"), kept.split(" · "))
    }
}
