package com.noop.ui.goose

import com.noop.data.buildNamedWeek

import com.noop.ui.designsystem.GooseTheme


import com.noop.ui.journal.NamedWeekPanel
import com.noop.ui.journal.STRAIN_WEEK_CHART_TAG
import com.noop.ui.biohack.*
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.IndicationInstance
import androidx.compose.foundation.Indication
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.noop.biohack.DoseEvent
import com.noop.core.BaselineAvailability
import com.noop.core.BaselinePoint
import com.noop.core.CoreRead
import com.noop.core.CoreStoreError
import com.noop.core.MetricBaseline
import com.noop.core.ReadResult
import com.noop.core.Result
import com.noop.core.StorePort
import com.noop.core.WeekBaselinesReply
import com.noop.core.WeekBaselinesRequest
import com.noop.core.WeekZone
import com.noop.data.NamedWeekRange
import com.noop.data.NamedWeekSources
import com.noop.data.WorkoutRow
import com.noop.data.week
import com.noop.data.withCoreMeans
import com.noop.domain.ReadContext
import com.noop.readmodel.MetricId
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NamedWeekScreenTest {
    @get:Rule val compose = createComposeRule()
    private val zone = ZoneOffset.UTC
    private val thu = LocalDate.parse("2026-12-03")
    private val range = NamedWeekRange.containing(thu, zone)
    private val tue = thu.minusDays(2)
    private val midday = tue.atTime(12, 0).toEpochSecond(zone)
    private val lift = WorkoutRow("fixture", midday, midday + 1800, "Lift", "manual", avgHr = 140)
    private fun dose(id: String, whenTaken: Long, amount: Double) =
        DoseEvent(id, "caffeine", "Caffeine", amount, whenTaken, 5.0)
    private val thuTime = thu.atTime(9, 0).toEpochSecond(zone)
    private val previousEffort = (1L..8L).flatMap { weeksAgo ->
        (0L..4L).map { weekday ->
            CoreRead.Point(range.monday.minusWeeks(weeksAgo).plusDays(weekday).toString(), 24.0 + (weeksAgo * 3 + weekday * 4) % 35)
        }
    }
    private val week = buildNamedWeek(range, thu,
        previousEffort + listOf(CoreRead.Point(tue.toString(), 40.0), CoreRead.Point(thu.toString(), 25.0)),
        listOf(lift), listOf(dose("tied-1", thuTime, 80.0), dose("tied-2", thuTime, 100.0)),
        listOf(54, 57, 55, 55).mapIndexed { day, bpm ->
            val wake = range.monday.plusDays(day.toLong()).atTime(7, 0).toEpochSecond(zone)
            CoreRead.Night(wake - 8 * 3600, wake, null, bpm, null, false, emptyList())
        })

    private fun screenshot(view: View, name: String) {
        val directory = System.getenv("NOOP_WEEK_PROOF_DIR") ?: return
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun populatedWeekPages() = renderDiary(logged = true)
    @Test fun strapOnlyWeekPages() = renderDiary(logged = false)

    private fun renderDiary(logged: Boolean) {
        val diary = GooseRealisticFixture
        val doses = if (logged) diary.doses else emptyList()
        val workouts = if (logged) diary.workouts else emptyList()
        val model = buildNamedWeek(diary.range, diary.today, diary.effort, workouts, doses, diary.nights)
        val day = diary.selected
        val pk = PkDisplayFixture()
        doses.forEach(pk.store::logDose)
        val levels = runBlocking {
            weekLevels(pk.loader.loadActiveAtWindow(diary.range.startSec, diary.range.endExclusiveSec - 1,
                diary.range.monday, zone), diary.range)
        }
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            PressWithoutShaderTheme {
                SubstancesWeekContent(model, levels, diary.range, day, diary.today, {}, {}, { _, _ -> }, {}, {})
            }
        }
        val state = if (logged) "full" else "strap-only"
        compose.onNodeWithText(if (logged) "12 entries · 7 logged days" else "0 entries · 0 logged days").assertExists()
        screenshot(view, "substances-week-$state")
    }

    @Test fun talkBackClearCursorDropsTheStrainWeekPin() {
        var selected by mutableStateOf(tue)
        compose.setContent { PressWithoutShaderTheme {
            Column { NamedWeekPanel(week, selected, thu, false, { selected = it }, {}, false, {}) }
        } }
        val plot = compose.onNode(hasAnyAncestor(hasTestTag(STRAIN_WEEK_CHART_TAG)) and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        plot.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        // The day row pins Tuesday: the plot now reads the pinned day as its state.
        compose.onNodeWithContentDescription("Tue, Dec 1").performClick()
        plot.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription))
        val clear = plot.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "Clear cursor" }
        compose.runOnIdle { clear.action() }
        // The pin is gone (no needle, no reading, Back no longer held); the day stays selected.
        plot.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        compose.onNodeWithContentDescription("Tue, Dec 1").assertIsSelected()
        assertEquals(tue, selected)
    }

    @Test fun talkBackStepOntoAFutureDayLeavesNoNeedleOrCalloutThere() {
        lateinit var view: View
        var selected by mutableStateOf(thu)
        compose.setContent {
            view = LocalView.current
            PressWithoutShaderTheme { Column { NamedWeekPanel(week, selected, thu, false, { selected = it }, {}, false, {}) } }
        }
        val plot = compose.onNode(hasAnyAncestor(hasTestTag(STRAIN_WEEK_CHART_TAG)) and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        // The needle (and the callout's rim) are coreNeedle red; nothing else on this plot is.
        fun redIn(day: Int): Boolean {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            compose.runOnIdle { view.draw(Canvas(bitmap)) }
            val bounds = plot.fetchSemanticsNode().boundsInRoot
            val x = (bounds.left + bounds.width * (day + .5f) / 7f).toInt()
            val red = (x - 3..x + 3).any { px ->
                (bounds.top.toInt() until bounds.bottom.toInt()).any { py ->
                    val c = bitmap.getPixel(px.coerceIn(0, bitmap.width - 1), py.coerceIn(0, bitmap.height - 1))
                    android.graphics.Color.red(c) > 200 && android.graphics.Color.green(c) < 110 && android.graphics.Color.blue(c) < 100
                }
            }
            bitmap.recycle()
            return red
        }
        // Today, Thursday, pinned from the day row: the needle stands on it.
        compose.onNodeWithContentDescription("Thu, Dec 3").performClick()
        assertTrue("the pinned day shows the needle", redIn(3))
        // TalkBack's Next time lands on Friday, after today: the screen refuses the pin, so no needle stands anywhere.
        val next = plot.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "Next time" }
        compose.runOnIdle { next.action() }
        plot.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        assertFalse("no needle or callout on the future Friday", redIn(4))
        assertFalse("and none left on Thursday", redIn(3))
        assertEquals(thu, selected)
    }

    @Test fun strainDoseRowOpensItsDoseAndDay() {
        var opened: Pair<String, Long>? = null
        val row = GoosePkActivityRowModel("tied-1", "caffeine", thuTime, "Caffeine · 80 mg", "09:00", "")
        compose.setContent { PressWithoutShaderTheme {
            StrainSubstancesBlock(listOf(row), thu.toEpochDay(), { id, day -> opened = id to day }, {})
        } }
        compose.onNodeWithText("Caffeine · 80 mg").performClick()
        assertEquals("tied-1" to thu.toEpochDay(), opened)
    }

    @Test fun nightsShowDoseDatesForBothWindowsWhenSteppingBackAWeek() {
        val today = LocalDate.parse("2026-12-22")
        var selected by mutableStateOf(today)
        val loggedDay = today.minusWeeks(1)
        val logged = dose("earlier", loggedDay.atTime(9, 0).toEpochSecond(zone), 80.0)
        var opened: Pair<String, Long>? = null
        var openedDay: Long? = null
        compose.setContent {
            val calendar = NamedWeekRange.containing(selected, zone)
            val model = buildNamedWeek(calendar, today, emptyList(), emptyList(), listOf(logged), emptyList())
            PressWithoutShaderTheme {
                SubstancesWeekContent(model, emptyList(), calendar, selected, today, { selected = it }, {},
                    { id, day -> opened = id to day }, { openedDay = it }, {})
            }
        }

        fun checkWindow(days: Int, dates: String, first: String, last: String) {
            compose.onNodeWithText("$days days").assertIsSelected()
            val label = compose.onNodeWithText("Dose dates · $dates").assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            val firstRow = compose.onNodeWithText(first).assertIsDisplayed()
            assertTrue(label.fetchSemanticsNode().boundsInRoot.bottom <= firstRow.fetchSemanticsNode().boundsInRoot.top)
            compose.onNodeWithText(last).assertExists()
            compose.onAllNodesWithText("Morning of", substring = true).assertCountEquals(days)
        }

        checkWindow(7, "16 to 22 Dec", "16 Dec", "22 Dec")
        compose.onNodeWithText("Calendar week · Dec 21 – Dec 27 2026").assertExists()
        compose.onNodeWithContentDescription("Next week").assertIsNotEnabled()
        compose.onNodeWithText("30 days").performClick()
        checkWindow(30, "23 Nov to 22 Dec", "23 Nov", "22 Dec")
        compose.onNodeWithContentDescription("Previous week").performClick()
        checkWindow(30, "16 Nov to 15 Dec", "16 Nov", "15 Dec")
        compose.onNodeWithText("7 days").performClick()
        checkWindow(7, "9 to 15 Dec", "9 Dec", "15 Dec")
        compose.onNodeWithText("Calendar week · Dec 14 – Dec 20 2026").assertExists()
        compose.onNodeWithText("15 Dec  ›", substring = true).performScrollTo().performClick()
        assertEquals("earlier" to loggedDay.toEpochDay(), opened)
        compose.onNodeWithText("Open day").performScrollTo().performClick()
        assertEquals(loggedDay.toEpochDay(), openedDay)
    }

    @Test fun doseMorningsDistinguishAbsentSessionsFromOpenFutureAndFailedReads() {
        val today = LocalDate.parse("2026-12-22")
        val calendar = NamedWeekRange.containing(today, zone)
        val reading = ReadContext(today.atTime(21, 0).toInstant(zone), zone)
        fun night(day: Int, bpm: Int?, settled: Boolean): CoreRead.Night {
            val wake = today.withDayOfMonth(day).atTime(7, 0).toEpochSecond(zone)
            return CoreRead.Night(wake - 8 * 3600, wake, null, bpm, null, false, emptyList(), settled = settled)
        }
        var nights by mutableStateOf<ReadResult<List<CoreRead.Night>>>(
            ReadResult.Ready(listOf(night(19, null, true), night(20, 95, false), night(22, 53, true))),
        )
        compose.setContent {
            val sources = NamedWeekSources(reading, ReadResult.Missing, emptyList(), nights)
            PressWithoutShaderTheme {
                SubstancesWeekContent(sources.week(calendar, emptyList()), emptyList(), calendar, today, today,
                    {}, {}, { _, _ -> }, {}, {}, sources = sources)
            }
        }

        compose.onNodeWithText("0 doses · Morning of 21 Dec · No sleep session recorded").assertIsDisplayed()
        compose.onAllNodesWithText("No sleep session recorded", substring = true).assertCountEquals(3)
        compose.onNodeWithText("0 doses · Morning of 19 Dec").assertExists() // Settled, no heart rate.
        compose.onNodeWithText("0 doses · Morning of 20 Dec").assertExists()
        compose.onNodeWithText("0 doses · Morning of 23 Dec").assertExists()
        compose.onAllNodesWithText("Pending").assertCountEquals(2)
        compose.onNodeWithText("95 bpm", substring = true).assertDoesNotExist()
        compose.onNodeWithText("53 bpm").assertIsDisplayed()

        compose.runOnIdle { nights = ReadResult.Failed(CoreStoreError.Unavailable, op = "read.nights") }
        compose.onAllNodesWithText("Not loaded").assertCountEquals(7)
        compose.onNodeWithText("No sleep session recorded", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Pending").assertDoesNotExist()
        compose.onNodeWithText("53 bpm").assertDoesNotExist()
    }

    @Test fun substancesWeekCountsBothDosesAndOpensTheirOwnDate() {
        // Supply the core's unrounded reply only for the four dated wake readings.
        val baselines = object : StorePort by StorePort {
            override suspend fun weekBaselines(request: WeekBaselinesRequest): Result<WeekBaselinesReply, CoreStoreError> {
                assertEquals(WeekZone.UTC, request.zone)
                val points = request.series.single { it.id == MetricId.RestingHr }.points
                val measured = request.shownDay == range.monday.plusWeeks(1)
                if (measured) {
                    assertEquals(listOf(54.0, 57.0, 55.0, 55.0).mapIndexed { index, value ->
                        BaselinePoint(range.monday.plusDays(index.toLong()), value)
                    }, points)
                } else assertTrue(points.isEmpty())
                val pulse = MetricBaseline(
                    MetricId.RestingHr, if (measured) 55.25 else null, points.size, 4,
                    if (measured) BaselineAvailability.Ready else BaselineAvailability.TooFewDays, points,
                )
                return Result.Ok(WeekBaselinesReply(request.shownDay, 4, listOf(pulse)))
            }
        }
        val projected = runBlocking { week.withCoreMeans(baselinePort = baselines) }
        val fixture = PkDisplayFixture()
        week.days[3].doses.forEach(fixture.store::logDose)
        val levels = runBlocking {
            weekLevels(fixture.loader.loadActiveAtWindow(range.startSec, thuTime + 8 * 3600, range.monday, zone), range)
        }
        assertEquals("Caffeine", levels.single().name)
        assertEquals(1f, levels.single().points.maxOf { it.y })
        var selected by mutableStateOf(thu)
        var opened: Pair<String, Long>? = null
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            PressWithoutShaderTheme {
                SubstancesWeekContent(projected, levels, range, selected, thu, { selected = it }, {},
                    { id, epoch -> opened = id to epoch }, {}, {})
            }
        }
        screenshot(view, "substances-week")
        compose.onNodeWithText("2 entries · 1 logged day").assertExists()
        compose.onNodeWithText("55.3 bpm avg · 4 nights").assertExists()
        compose.onNodeWithText(formatConsumerDoseTitle(week.days[3].doses.last())).performScrollTo().performClick()
        assertEquals("tied-2" to thu.toEpochDay(), opened)
        compose.onNodeWithContentDescription("Fri, Dec 4").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Tue, Dec 1").performScrollTo().performClick()
        compose.onNodeWithText(formatConsumerDoseTitle(week.days[3].doses.first())).assertDoesNotExist()
    }
}

/**
 * [GooseTheme] with a press indication that draws no shader, for this test's hosts only. The app keeps Material's ripple
 * (`MaterialTheme` provides it as `LocalIndication`, and the week rows' `selectable` use it); on API 33 and up that
 * ripple is a `RuntimeShader` (`RippleShader`), and Robolectric's native graphics crashed the whole test JVM on it when
 * this class ran inside the suite (gate 2). Provided inside the theme, so it replaces the theme's ripple for every
 * default-indication control on these screens, and nothing in the app changes.
 */
@Composable
private fun PressWithoutShaderTheme(content: @Composable () -> Unit) {
    GooseTheme { CompositionLocalProvider(LocalIndication provides PressWithoutShader, content = content) }
}

/** A press indication that only draws the content: no ripple, no shader. */
private object PressWithoutShader : Indication {
    private object Instance : IndicationInstance {
        override fun ContentDrawScope.drawIndication() {
            drawContent()
        }
    }

    @Composable
    override fun rememberUpdatedInstance(interactionSource: InteractionSource): IndicationInstance = Instance
}
