package com.noop.ui.goose

import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme


import com.noop.ui.presenter.GooseRoute
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.biohack.ModelClock
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import com.noop.biohack.JournalQuantity
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.ClinicalCatalog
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
    @get:org.junit.Rule val sessionClock = com.noop.domain.SessionClockRule()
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
            locale = java.util.Locale.UK,
        )
    }

    /** A date shows its year once it is six months away, so these tests hold the day still. */
    @org.junit.Before
    fun holdTheDay() = sessionClock.pin(java.time.Instant.ofEpochSecond(at + 3_600))

    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 11, 29)
    private val at = day.atTime(8, 30).toEpochSecond(zone)

    @Test fun dosePlotAndCompleteLogOpenExactTiedEntriesAndTheirOriginalDates() {
        val spec = ClinicalCatalog.CAFFEINE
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
        compose.onNodeWithText("Night resting heart rate").performScrollTo().assertIsDisplayed()
        assertEquals(2, page.chart!!.markers.count { it.label == "Dose" })
        compose.onNodeWithText("Compound history").performScrollTo().performClick()
        assertEquals(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90, day.toEpochDay(), spec.id), opened)
        compose.onNodeWithText("Log").performClick()
        compose.onNodeWithText("100 mg · Oral · Morning").performClick()
        assertEquals(GooseRoute.DoseDetail("previous-a", day.minusDays(1).toEpochDay()), opened)
        compose.onNodeWithText("100 mg · Oral · Afternoon").performClick()
        assertEquals(GooseRoute.DoseDetail("previous-b", day.minusDays(1).toEpochDay()), opened)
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
        val spec = ClinicalCatalog.SEMAGLUTIDE_SC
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
        compose.onNodeWithText("Night resting heart rate").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("14-day avg").assertIsDisplayed()
        capture("previous-doses")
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
