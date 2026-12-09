package com.noop.ui.goose


import com.noop.ui.designsystem.STRAIN_WEEK_CHART_TAG
import com.noop.ui.designsystem.buildNamedWeek
import com.noop.ui.biohack.*
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.prefs.TemperatureUnit
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.noop.biohack.DoseEvent
import com.noop.core.CoreChargeRange
import com.noop.core.CoreRead
import androidx.compose.ui.unit.dp
import com.noop.data.NamedWeekRange
import com.noop.data.WorkoutRow
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

    @Test fun usualRange() {
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Column {
                    GooseUsualRangeTrack(CoreChargeRange.Range(51.0, 59.0, 43.0, 20.0, 75.0), "rhr",
                        GooseTheme.tokens.contentSecondary)
                }
            }
        }
        screenshot(view, "recovery")
    }

    @Test fun populatedWeekPages() = renderDiary(logged = true)
    @Test fun strapOnlyWeekPages() = renderDiary(logged = false)

    private fun renderDiary(logged: Boolean) {
        val diary = GooseRealisticFixture
        val doses = if (logged) diary.doses else emptyList()
        val workouts = if (logged) diary.workouts else emptyList()
        val model = buildNamedWeek(diary.range, diary.today, diary.effort, workouts, doses, diary.nights)
        val day = diary.selected
        val effort = diary.effort.single { it.day == day.toString() }.value
        val data = StrainDetailData(CoreRead.parseDay("""{"day":"$day","effort":$effort}"""), diary.heartRate(day), null)
        val pk = PkDisplayFixture()
        doses.forEach(pk.store::logDose)
        val levels = runBlocking {
            weekLevels(pk.loader.loadActiveAtWindow(diary.range.startSec, diary.range.endExclusiveSec - 1,
                diary.range.monday, zone), diary.range)
        }
        lateinit var view: View
        var substances by mutableStateOf(false)
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                if (substances) SubstancesWeekContent(model, levels, diary.range, day, diary.today, {}, {}, { _, _ -> }, {}, {})
                else StrainDayContent(selectedDate = day, todayDate = diary.today, range = diary.range,
                    zone = zone, week = model, section = null, onSection = {}, onSelectDate = {},
                    onOpenSubstancesWeek = {}, onRetry = {}, activityConfirmation = {}, workouts = workouts,
                    coreRevision = 1, data = data, onBack = {}, onStartActivity = {}, onAddPastActivity = {},
                    onOpenWorkout = {}, onOpenTimeline = {}, onOpenDoseDetail = { _, _ -> }, onOpenBodyLoadPk = {},
                    onOpenProgression = {}, onOpenMuscleProgression = {}, onDecideAmbiguousPair = { _, _ -> })
            }
        }
        val state = if (logged) "full" else "strap-only"
        compose.onNodeWithTag(STRAIN_MAJOR_TAG).assertExists()
        screenshot(view, "strain-week-$state")
        compose.runOnIdle { substances = true }
        compose.onNodeWithText(if (logged) "12 entries · 7 logged days" else "0 entries · 0 logged days").assertExists()
        screenshot(view, "substances-week-$state")
    }

    @Test fun selectAndScrubChangeTheDayTraceAndOpenOnlyItsEntries() {
        var selected by mutableStateOf(tue)
        var section by mutableStateOf<StrainSection?>(null)
        var workout: WorkoutRow? = null
        var opened: Pair<String, Long>? = null
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            val day = week.days[selected.dayOfWeek.value - 1]
            val start = day.date.atTime(7, 0).toEpochSecond(zone)
            val data = StrainDetailData(CoreRead.parseDay("""{"day":"${day.date}","effort":${if (selected == tue) 40 else 25}}"""),
                (0..120).map { i ->
                    val bpm = if (i in 60..66) 156.0 else if (i in 24..49) 125.0 else 76.0
                    CoreRead.HeartPoint(start + i * 300, bpm)
                }, null)
            GooseTheme {
                StrainDayContent(selectedDate = selected, todayDate = thu, range = range, zone = zone, week = week,
                    section = section, onSection = { section = it },
                    onSelectDate = { selected = it }, onOpenSubstancesWeek = {}, onRetry = {}, activityConfirmation = {},
                    workouts = listOf(lift), coreRevision = 1, data = data,
                    onBack = {}, onStartActivity = {}, onAddPastActivity = {}, onOpenWorkout = { workout = it },
                    onOpenTimeline = {}, onOpenDoseDetail = { id, epoch -> opened = id to epoch }, onOpenBodyLoadPk = {},
                    onOpenProgression = {}, onOpenMuscleProgression = {}, onDecideAmbiguousPair = { _, _ -> })
            }
        }
        screenshot(view, "strain-day")
        compose.onNodeWithTag(STRAIN_MAJOR_TAG).assertExists()
        compose.onNodeWithText("STRAIN").assertExists()
        // Starting an activity belongs to today only; a past day can still add one after the fact.
        compose.onNodeWithText("Start activity").assertDoesNotExist()
        compose.onNodeWithText("Add past activity").performScrollTo().assertExists()
        fun scrollDayTo(text: String) {
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
        }
        // The zones and the readiness figures sit one tap in, behind the Strain target door.
        scrollDayTo("Strain target")
        compose.onNodeWithText("Strain target").performClick()
        compose.onNodeWithText("READINESS FOR LOAD").assertExists()
        compose.onNodeWithText("HEART RATE ZONES").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("Back", ignoreCase = true).performClick()
        compose.onNodeWithText("WHOOP CSV baseline", substring = true).assertDoesNotExist()
        scrollDayTo("Lift")
        compose.onNodeWithText("Lift", ignoreCase = true).performScrollTo().performClick()
        assertEquals(lift, workout)
        scrollDayTo("Week and 8 weeks")
        compose.onNodeWithText("Week and 8 weeks").performClick()
        compose.onNodeWithText("Tue, Dec 1 · strain 8.4 / 21").assertExists()
        compose.onNodeWithContentDescription("Thu, Dec 3").performScrollTo().performClick()
        compose.onNodeWithText("Thu, Dec 3 · strain 5.3 / 21").assertExists()
        compose.onNodeWithContentDescription("Back", ignoreCase = true).performClick()
        compose.onNodeWithText("Lift", ignoreCase = true).assertDoesNotExist()
        scrollDayTo("Start activity")
        compose.onNodeWithText("Start activity").assertExists()
        scrollDayTo("Add past activity")
        compose.onNodeWithText("Add past activity").assertExists()
        scrollDayTo("Week and 8 weeks")
        compose.onNodeWithText("Week and 8 weeks").performClick()
        // The plot is the chart width minus its 42 dp axis gutter; Tuesday is the second of seven slots.
        compose.onNodeWithTag(STRAIN_WEEK_CHART_TAG).performScrollTo().performTouchInput {
            click(Offset((width - 42.dp.toPx()) * 1.5f / 7f, height * 0.4f))
        }
        compose.onNodeWithContentDescription("Tue, Dec 1").assertIsSelected()
        compose.onNodeWithContentDescription("Back", ignoreCase = true).performClick()
        scrollDayTo("Strain target")
        compose.onNodeWithText("Strain target").performClick()
        compose.onNodeWithText("READINESS FOR LOAD").assertExists()
        // The page header names the day in the phone's own date order.
        compose.onNodeWithText(GooseDateFormats(is24Hour = true).weekdayDayMonth(tue)).assertExists()
        compose.onNodeWithContentDescription("Back", ignoreCase = true).performClick()
        scrollDayTo("Week and 8 weeks")
        compose.onNodeWithText("Week and 8 weeks").performClick()
        compose.onNodeWithContentDescription("Tue, Dec 1").assertIsSelected()
        compose.onNodeWithText("8 weeks", ignoreCase = true).performScrollTo().performClick()
        compose.onNodeWithText("6.8 · 2/7 days").assertExists()
        screenshot(view, "strain-eight-weeks")
    }

    @Test fun strainDoseRowOpensItsDoseAndDay() {
        var opened: Pair<String, Long>? = null
        val row = GoosePkActivityRowModel("tied-1", "caffeine", thuTime, "Caffeine · 80 mg", "09:00", "")
        compose.setContent { GooseTheme {
            StrainSubstancesBlock(listOf(row), thu.toEpochDay(), { id, day -> opened = id to day }, {})
        } }
        compose.onNodeWithText("Caffeine · 80 mg").performClick()
        assertEquals("tied-1" to thu.toEpochDay(), opened)
    }

    @Test fun substancesWeekCountsBothDosesAndOpensTheirOwnDate() {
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
            GooseTheme {
                SubstancesWeekContent(week, levels, range, selected, thu, { selected = it }, {},
                    { id, epoch -> opened = id to epoch }, {}, {})
            }
        }
        screenshot(view, "substances-week")
        compose.onNodeWithText("2 entries · 1 logged day").assertExists()
        compose.onNodeWithText("55.3 bpm avg · 4 nights").assertExists()
        compose.onNodeWithText(formatConsumerDoseTitle(week.days[3].doses.last())).performClick()
        assertEquals("tied-2" to thu.toEpochDay(), opened)
        compose.onNodeWithContentDescription("Fri, Dec 4").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Tue, Dec 1").performClick()
        compose.onNodeWithText(formatConsumerDoseTitle(week.days[3].doses.first())).assertDoesNotExist()
    }
}
