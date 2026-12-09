package com.noop.ui.goose


import com.noop.ui.GooseRoute
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.biohack.ModelClock
import com.noop.ui.workoutHistoryTarget
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import com.noop.biohack.JournalQuantity
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.data.WorkoutRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class PreviousHistoryTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @org.junit.Before
    fun use24HourClock() {
        android.provider.Settings.System.putString(
            org.robolectric.RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.System.TIME_12_24,
            "24",
        )
        com.noop.ui.biohack.ModelClock.formats = com.noop.ui.designsystem.GooseDateFormats(
            is24Hour = true,
            locale = java.util.Locale.UK,
        )
    }
    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 11, 29)
    private val at = day.atTime(8, 30).toEpochSecond(zone)

    @Test fun sessionStartsAtCallerAndOldestOpensItsOwnRecordAfterRestoration() {
        val rows = (0..10).map { i ->
            val t = at - i * 86400L * 4
            WorkoutRow("fixture", t, t + 1740, "Running", "manual", avgHr = 128 + i, strain = 45.0 + (i * 11 % 35))
        }
        val anchor = rows[4]
        val page = sessionHistory(workoutHistoryTarget(anchor), rows + anchor.copy(sport = "Cycling"), 1, zone)!!
        assertEquals(rows.size, page.chart!!.points.size)
        assertEquals(29.0, anchor.sessionMinutes(), 0.0)
        var opened: GooseRoute? = null
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            GooseTheme { PreviousHistoryContent("Previous sessions", HistoryPageState.Content(page), zone, {}, { opened = it }, {}) }
        }
        compose.onNodeWithText("Running · Fri, Nov 13 · 08:30").assertIsDisplayed()
        compose.onNodeWithText("Fri, Nov 13 · 08:30").performScrollTo().performClick()
        assertEquals(anchor, (opened as GooseRoute.Drilldown).workoutSnapshot)
        compose.onNodeWithText("View all 11 sessions").performScrollTo().performClick()
        compose.onNodeWithText("Oldest").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("11 sessions · Page 2 of 2").assertIsDisplayed()
        compose.onNodeWithText("Tue, Oct 20 · 08:30").performScrollTo().performClick()
        assertEquals(rows.last(), (opened as GooseRoute.Drilldown).workoutSnapshot)
        compose.onNodeWithText("Previous doses").assertDoesNotExist()
    }

    @Test fun dosePlotAndCompleteLogOpenExactTiedEntriesAndTheirOriginalDates() {
        val spec = PkCompoundCatalog.CAFFEINE
        val recent = DoseEvent("current", "caffeine", "Caffeine", 100.0, at, 5.0)
        val doses = listOf(recent, recent.copy(id = "previous-b", takenAtEpochSec = at - 86400, note = "Afternoon"),
            recent.copy(id = "previous-a", takenAtEpochSec = at - 86400, note = "Morning"),
            recent.copy(id = "oldest", takenAtEpochSec = at - 931L * 86400))
        val overlay = measuredMonth(spec, doses)
        val page = doseHistory("current", doses, spec.id, overlay, 1, zone)
        var opened: GooseRoute? = null
        compose.setContent {
            GooseTheme { PreviousHistoryContent("Previous doses", HistoryPageState.Content(page), zone, {}, { opened = it }, {}) }
        }
        compose.onNodeWithText("NIGHT RESTING HEART RATE").assertIsDisplayed()
        assertEquals(2, page.chart!!.markers.count { it.label == "Dose" })
        compose.onNodeWithText("Compound history").performScrollTo().performClick()
        assertEquals(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90, day.toEpochDay(), spec.id), opened)
        compose.onNodeWithText("Log").performClick()
        compose.onNodeWithText("100 mg · Oral · Morning").performClick()
        assertEquals(GooseRoute.DoseDetail("previous-a", day.minusDays(1).toEpochDay()), opened)
        compose.onNodeWithText("100 mg · Oral · Afternoon").performClick()
        assertEquals(GooseRoute.DoseDetail("previous-b", day.minusDays(1).toEpochDay()), opened)
    }

    @Test fun pinnedSessionKeepsItsDateAcrossLogAndRestoration() {
        val runs = (0..2).map { daysAgo ->
            val start = at - daysAgo * 86400L
            WorkoutRow("fixture", start, start + 1800, "Running", "manual", strain = 48.0 + daysAgo)
        }
        val page = sessionHistory(workoutHistoryTarget(runs.first()), runs, 1, zone)!!
        val restoration = StateRestorationTester(compose)
        restoration.setContent { GooseTheme { PreviousHistoryContent("Previous sessions", HistoryPageState.Content(page), zone, {}, {}, {}) } }
        compose.onNodeWithContentDescription("Session strain,", substring = true).performTouchInput {
            click(Offset(width * 0.45f, center.y))
        }
        compose.onNodeWithText("Nov 28, 2026").assertIsDisplayed()
        compose.onNodeWithText("Log").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Overview").performClick()
        compose.onNodeWithText("Nov 28, 2026").assertIsDisplayed()
    }

    @Test fun firstDoseKeepsTheEntryWhenThereIsNoNightOverlay() {
        val only = DoseEvent("drink", "ethanol", "Alcohol", 10.0, at, 0.0, doseUnknown = true)
        val page = doseHistory(only.id, listOf(only), null, null, 1, zone)
        compose.setContent {
            GooseTheme { PreviousHistoryContent("Previous doses", HistoryPageState.Content(page), zone, {}, {}, {}) }
        }
        compose.onNodeWithText("Only recorded dose.").assertIsDisplayed()
        compose.onNodeWithText("Amount unrecorded · Oral").assertIsDisplayed()
    }

    @Test fun literalDoseKeepsItsEnteredQuantityAndHasNoAssumedRouteInTheLog() {
        val dose = DoseEvent("custom", "morning-blend", "Morning blend", 0.0, at, 0.0,
            doseUnknown = true, journalQuantity = JournalQuantity("2", "scoops"))
        val page = doseHistory(dose.id, listOf(dose), null, null, 1, zone)
        compose.setContent { GooseTheme { PreviousHistoryContent("Previous doses", HistoryPageState.Content(page), zone, {}, {}, {}) } }
        compose.onNodeWithText("Log").performClick()
        compose.onNodeWithText("2 scoops").assertIsDisplayed()
        compose.onNodeWithText("Oral", substring = true).assertDoesNotExist()
    }

    @Test fun largeTextKeepsTheUnmatchedDoseAndBackReachable() {
        val anchor = DoseEvent("low", "caffeine", "Caffeine", 20.0, at, 5.0)
        val earlier = anchor.copy(id = "high", doseAmount = 400.0, takenAtEpochSec = at - 3 * 86400)
        val page = doseHistory(anchor.id, listOf(anchor, earlier), "caffeine", null, 1, zone)
        var opened: GooseRoute? = null
        var returned = false
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                GooseTheme { PreviousHistoryContent("Previous doses", HistoryPageState.Content(page), zone, { returned = true }, { opened = it }, {}) }
            }
        }
        compose.onNodeWithText("Log").performClick()
        compose.onNodeWithText("400 mg · Oral").performScrollTo().performClick()
        assertEquals(GooseRoute.DoseDetail("high", day.minusDays(3).toEpochDay()), opened)
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(true, returned)
    }

    private fun measuredMonth(spec: PkCompoundSpec, doses: List<DoseEvent>): PkOverlaySnapshot {
        val start = day.minusDays(29)
        val rhr = listOf(58, 57, 57, 58, 56, 55, 56, 58, 60, 63, 64, 62, 59, 58, 60,
            59, 57, 58, 56, 55, 56, 58, 59, 57, 56, 56, 58, 57, 55, 56)
        val nights = rhr.mapIndexed { index, bpm -> start.plusDays(index.toLong()).toString() to bpm.toDouble() }.toMap()
        val summary = PkEngine.evaluateBiometricOverlay(spec, doses.map(DoseEvent::toPkDoseInput), nights, emptyMap(),
            start.toString(), day.toString())
        return PkOverlaySnapshot(spec, start.toString(), day.toString(), 30, doses.minOf { it.takenAtEpochSec },
            doses, summary, null, null)
    }

    @Test fun doseHistoryShowsMeasuredNightsWithTheModelledWeeklyDoseSeries() {
        val spec = PkCompoundCatalog.SEMAGLUTIDE_SC
        val doses = listOf(0, 7, 14, 22, 29, 36).mapIndexed { i, daysAgo ->
            val amount = if (i < 2) 0.5 else 0.25
            DoseEvent("weekly-$i", spec.id, spec.name, amount, at - daysAgo * 86400L, 168.0,
                route = spec.defaultRoute)
        }
        val page = doseHistory(doses.first().id, doses, spec.id, measuredMonth(spec, doses), 1, zone)
        val chart = requireNotNull(page.chart)
        assertEquals(30, chart.points.count { it.isMeasured })
        assertEquals(4, chart.markers.count { it.label == "Dose" })
        compose.setContent { GooseTheme { PreviousHistoryContent("Previous doses", HistoryPageState.Content(page), zone, {}, {}, {}) } }
        compose.onNodeWithText("NIGHT RESTING HEART RATE").assertIsDisplayed()
        compose.onNodeWithText("14-day avg").assertIsDisplayed()
        capture("previous-doses")
    }

    @Test fun allRunsShowSelectedStrainAndThePersonalRange() {
        val daysAgo = listOf(0, 3, 5, 8, 10, 14, 17, 19, 23, 25, 29, 33, 35, 39, 42, 46, 49, 52, 55, 59, 62, 66, 69, 72)
        val minutes = listOf(54, 31, 45, 62, 38, 35, 57, 42, 25, 41, 48, 62, 42, 33, 54, 44, 30, 49, 32, 36, 41, 29, 34, 27)
        val avgHr = listOf(153, 137, 147, 157, 142, 136, 151, 144, 129, 138, 150, 155, 144, 136, 147, 140, 135, 149, 138, 146, 141, 132, 143, 135)
        val efforts = listOf(65, 36, 53, 75, 43, 38, 62, 47, 25, 42, 58, 71, 49, 36, 57, 45, 33, 56, 36, 43, 42, 31, 39, 29)
        val runs = daysAgo.mapIndexed { i, days ->
            val start = at - days * 86400L
            WorkoutRow("synthetic", start, start + minutes[i] * 60L, "Running", "manual",
                avgHr = avgHr[i], strain = efforts[i].toDouble())
        }
        val page = sessionHistory(workoutHistoryTarget(runs.first()), runs, 1, zone)!!
        compose.setContent { GooseTheme { PreviousHistoryContent("Previous sessions", HistoryPageState.Content(page), zone, {}, {}, {}) } }
        compose.onNodeWithText("SESSION STRAIN").assertIsDisplayed()
        compose.onNodeWithText("Usual", substring = true).assertIsDisplayed()
        capture("previous-sessions")
    }

    @Test fun wearerWithOnlyOneDetectedActivityHasNoLoggingPrompts() {
        val detected = WorkoutRow("synthetic", at, at + 35 * 60L, "detected", "synthetic-noop", avgHr = 131, strain = 43.0)
        val page = sessionHistory(workoutHistoryTarget(detected), listOf(detected), 1, zone)!!
        compose.setContent { GooseTheme { PreviousHistoryContent("Previous sessions", HistoryPageState.Content(page), zone, {}, {}, {}) } }
        compose.onNodeWithText("Only recorded session.").assertIsDisplayed()
        compose.onNodeWithText("dose", substring = true, ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("food", substring = true, ignoreCase = true).assertDoesNotExist()
        capture("wear-only")
    }

    private fun capture(name: String) {
        val scroll = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNode()
        val extent = scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        assertTrue("History must fit in two screens", extent <= scroll.boundsInRoot.height)
        val dir = System.getenv("S4_SCREENS")?.let(::File) ?: return
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
