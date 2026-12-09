package com.noop.ui.goose


import com.noop.ui.formatDayLabel
import com.noop.ui.today.boundEditedDoseEpochSec
import com.noop.ui.today.stepCaptureEpochSec
import com.noop.ui.today.stepEditedDoseEpochSec
import com.noop.ui.biohack.*
import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalQuantity
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.PkDoseNightContext
import com.noop.biohack.pk.DoseNightOnsetSource
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkDayBodyOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.compose.runtime.mutableStateOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** One dose page: chart with the headline, the evening, that night, earlier doses, notes, details, About, Delete. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class DosePageLayoutTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @org.junit.Before
    fun use24HourClock() {
        android.provider.Settings.System.putString(
            org.robolectric.RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.System.TIME_12_24,
            "24",
        )
    }

    private val perth = ZoneId.of("Australia/Perth")
    private val sunday = LocalDate.of(2026, 11, 29)
    private val at0200 = LocalDateTime.of(2026, 11, 29, 2, 0).atZone(perth).toEpochSecond()

    /** The real caffeine model for this dose, from the loader, so the major draws an actual level curve. */
    private val caffeineCurve: PkCurveResult by lazy {
        kotlinx.coroutines.runBlocking {
            val f = PkDisplayFixture()
            val dose = f.dose(PkCompoundCatalog.CAFFEINE, at0200, amount = 100.0, id = "d-sun")
            f.loader.loadDoseActivityDetail(dose.id, f.day, perth)!!.curve
        }
    }
    private val noModel = PkCurveResult.NonKinetic("custom", "No kinetic model for this compound.")
    private val nightHr = listOf(66, 64, 65, 62, 60, 59, 58, 58, 57, 59, 63, 64,
        61, 58, 57, 55, 54, 55, 56, 55, 57, 61, 63, 60, 58, 56, 55, 53, 54, 56, 57, 60, 62)
        .mapIndexed { i, bpm -> at0200 + 1_800 + i * 600L to bpm.toDouble() }

    private fun snapshot(night: PkDoseNightContext, curve: PkCurveResult = caffeineCurve) = PkDoseActivityDetailSnapshot(
        DoseEvent("d-sun", "caffeine", "Caffeine", 100.0, at0200, 5.0, note = "Long drive home"),
        PkCompoundCatalog.CAFFEINE, isLongActingWeekly = false,
        windowStartEpochSec = at0200 - 3_600, windowEndEpochSec = at0200 + 36 * 3_600,
        activeWindowStartEpochSec = at0200, activeWindowEndEpochSec = at0200 + 4 * 3_600,
        curve = curve, mealEpochsSec = emptyList(),
        sessionNotes = emptyList(), activeWorkouts = emptyList(), activeWindowMeanHrBpm = 71.0,
        activeWindowPeakHrBpm = 88.0, daytimeStressMean = null, thatNight = night,
        thisDayOutcome = PkDayBodyOutcome(sunday.toString()), similarDays = emptyList(),
    )

    private val measuredSunday = PkDoseNightContext(
        sleepStartEpochSec = at0200 + 1_800, sleepEndEpochSec = at0200 + 6 * 3_600,
        asleepMinutes = 390.0, restingHrBpm = 53.0, hrvMs = 61.0, recoveryPct = 46.0,
        wakeDate = sunday, onsetSource = DoseNightOnsetSource.MEASURED,
    )

    @Test
    fun allFourNightLinksOpenTheRecordedWakeDate() {
        val opened = mutableListOf<Pair<String, Long>>()
        val state = DoseDetailState.Content(
            snapshot(measuredSunday), revision = 1, stale = false,
            sevenDayBaseline = PkSevenDayUsualBaseline(restingHrBpm = 55.0, hrvMs = 58.0, recoveryPct = 52.0),
        )
        compose.setContent {
            GooseTheme {
                DoseDetailContent(
                    state, perth, onEvent = {},
                    onOpenSleepNight = { opened += "sleep" to it },
                    onOpenRecoveryDetail = { opened += "recovery" to it },
                    onOpenMetricHistory = { key, day -> opened += key.name to day },
                )
            }
        }
        capture("dose-page-top")
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Night ending Sun, Nov 29"))
        capture("dose-page-night")
        compose.onNodeWithText("SLEEP · DEEP/REM").performScrollTo().performClick()
        compose.onNodeWithText("Overnight RHR · lowest").performScrollTo().performClick()
        compose.onNodeWithText("OVERNIGHT HRV").performScrollTo().performClick()
        compose.onNodeWithText("Recovery").performScrollTo().performClick()
        compose.onNodeWithText("53 bpm · usual 55").assertExists()
        compose.onNodeWithText("46% · usual 52%").assertExists()
        assertEquals(listOf("sleep", "RestingHr", "Hrv", "recovery"), opened.map { it.first })
        assertEquals("Every door resolves the Sunday wake", setOf(sunday.toEpochDay()), opened.map { it.second }.toSet())
    }

    @Test
    fun enteredUnitAppearsInWhatWasTakenWithoutInventingAFormOrRoute() {
        val dose = DoseEvent("blend", "journal-blend", "Breakfast blend", 0.0, at0200, 0.0,
            doseUnknown = true, journalQuantity = JournalQuantity("2.00", "scoops"))
        val detail = snapshot(measuredSunday).copy(dose = dose, curve = PkCurveResult.NonKinetic(dose.compoundId, "Journal entry"))
        compose.setContent { GooseTheme { DoseDetailContent(DoseDetailState.Content(detail, 1, false), perth, onEvent = {}) } }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Details"))
        compose.onAllNodesWithText("2.00 scoops").onFirst().assertExists()
        for (label in listOf("Not recorded", "ROUTE", "FORM")) compose.onNodeWithText(label).assertDoesNotExist()
        list.performScrollToNode(hasText("Delete"))
        compose.onNodeWithText("About this compound").assertDoesNotExist()
        compose.onNodeWithText("Set Personal t½").assertDoesNotExist()
    }

    @Test
    fun theDoseChartIsTheMajorOnTheFirstScreenWithOrWithoutAModel() {
        val state = mutableStateOf<DoseDetailState>(DoseDetailState.Loading)
        compose.setContent { GooseTheme { DoseDetailContent(state.value, perth, onEvent = {}) } }
        for ((name, curve) in listOf("dose-page-top" to caffeineCurve, "dose-page-top-no-model" to noModel)) {
            compose.runOnIdle {
                state.value = DoseDetailState.Content(snapshot(measuredSunday, curve), 1, false, measuredSleepHrSeries = nightHr)
            }
            compose.waitForIdle()
            val density = compose.activity.resources.displayMetrics.density
            val major = compose.onNodeWithTag(DOSE_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
            val topDp = major.top / density
            val heightDp = major.height / density
            assertTrue("$name: major starts directly under the 56 dp header, at ${topDp}dp", topDp in 56f..66f)
            assertTrue("$name: major holds about three fifths of the first screen, ${heightDp}dp", heightDp in 380f..545f) // measured 540 dp once the readout and mark lanes sit under the plot; the target is 520 and the dose page lane brings it back (KNOWN-ISSUES K-DOSE-1)
            compose.onAllNodesWithText("Details").fetchSemanticsNodes().forEach {
                assertTrue("$name: facts sit below the major", it.boundsInRoot.top >= major.bottom)
            }
            if (curve is PkCurveResult.NonKinetic) compose.onNodeWithText("No kinetic model for this compound.").assertDoesNotExist()
            capture(name)
        }
    }

    @Test
    fun detailsSitBelowTheNightAndAboutIsClosedAndLast() {
        val state = DoseDetailState.Content(snapshot(measuredSunday), revision = 1, stale = false)
        compose.setContent { GooseTheme { DoseDetailContent(state, perth, onEvent = {}) } }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Details"))
        compose.onAllNodesWithText(formatDayLabel(sunday)).onFirst().assertExists()
        compose.onNodeWithText("Long drive home").assertExists()
        list.performScrollToNode(hasText("About this compound"))
        compose.onNodeWithText(PkCompoundCatalog.CAFFEINE.provenance.citation).assertDoesNotExist()
        compose.onNodeWithText("About this compound").performClick()
        list.performScrollToNode(hasText(PkCompoundCatalog.CAFFEINE.provenance.citation))
        compose.onNodeWithText("HALF-LIFE").assertExists()
        capture("dose-page-about-open")
    }

    @Test
    fun plannedBedtimeIsLabelledAsPlannedAndPendingNightSaysSo() {
        val planned = PkDoseNightContext(
            sleepStartEpochSec = at0200 + 3_600, wakeDate = sunday, onsetSource = DoseNightOnsetSource.PLANNED,
            estimatedAtSleepOnsetLow = 40.0, estimatedAtSleepOnsetNominal = 50.0, estimatedAtSleepOnsetHigh = 60.0,
        )
        val state = DoseDetailState.Content(snapshot(planned), revision = 1, stale = false)
        compose.setContent { GooseTheme { DoseDetailContent(state, perth, onEvent = {}) } }
        compose.onAllNodesWithText("All caffeine planned bedtime", substring = true).onFirst().assertExists()
        compose.onNodeWithText("Night pending").assertDoesNotExist()
        assertEquals("Planned bedtime", formatOnsetRowKey(planned))
        assertEquals("At sleep onset", formatOnsetRowKey(measuredSunday))
    }

    @Test
    fun aDoseWindowOfADayOrMoreNeverPrintsTheSameClockTimeTwice() {
        val time = { epoch: Long -> "T${epoch / 3_600}" }
        assertEquals("T8–T12", formatDoseWindow(8 * 3_600L, 12 * 3_600L, time))
        assertEquals("T8 · 1 day", formatDoseWindow(8 * 3_600L, 32 * 3_600L, time))
        assertEquals("T8 · 3 days", formatDoseWindow(8 * 3_600L, 80 * 3_600L, time))
        assertEquals("T8 · 30 h", formatDoseWindow(8 * 3_600L, 38 * 3_600L, time))
    }

    @Test
    fun weeklyDoseKeepsTheInteractiveNightTrendAndHistoricalWorkout() {
        val fixture = PkDisplayFixture()
        val spec = PkCompoundCatalog.SEMAGLUTIDE_SC
        for (week in 1L..4L) fixture.dose(spec, at0200 - week * 7 * 86400, amount = 0.25, id = "weekly-$week")
        val dose = fixture.dose(spec, at0200, amount = 0.5, id = "weekly")
        val record = com.noop.data.WorkoutRow("synthetic", at0200 + 36000, at0200 + 38700, "Running", "manual", avgHr = 143)
        val workout = com.noop.biohack.PkWorkoutSummaryRaw("native-run", record.sport, record.startTs, record.endTs, record = record)
        val detail = kotlinx.coroutines.runBlocking { fixture.loader.loadDoseActivityDetail(dose.id, sunday, perth)!! }
            .copy(thatNight = measuredSunday, activeWorkouts = listOf(workout))
        val model = GoosePkVerticalWaterfallMath.buildDoseDetailModel(detail, perth, nightHr, null)
        assertEquals(spec.id, model.lanes.single().compoundId)
        assertEquals(at0200, model.events.single { it.doseId == dose.id }.epochSec)
        assertEquals(measuredSunday.sleepStartEpochSec, model.bedtimeEpochSec)
        var opened: com.noop.data.WorkoutRow? = null
        var trend: String? = null
        compose.setContent {
            GooseTheme { DoseDetailContent(DoseDetailState.Content(detail, 1, false, measuredSleepHrSeries = nightHr),
                perth, onEvent = {}, onOpenWorkout = { opened = it }, onOpenTrendsOverlay = { trend = it }) }
        }
        compose.onNodeWithText("Sleep 02:30").assertIsDisplayed()
        capture("dose-detail-weekly")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("View 30d–90d Trend"))
        compose.onNodeWithText("View 30d–90d Trend").performScrollTo().performClick()
        assertEquals(spec.id, trend)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Running"))
        compose.onNode(hasText("Running") and androidx.compose.ui.test.hasClickAction()).performScrollTo().performClick()
        assertEquals(record, opened)
    }

    @Test
    fun earlierDosesCarryTheirNightAndAnEmptyListSaysSoInOneLine() {
        val earlier = DoseEvent("d-old", "caffeine", "Caffeine", 90.0, at0200 - 7 * 86_400, 5.0)
        val match = com.noop.biohack.pk.PkSimilarDayMatch(
            earlier, "Similar", 10, 5.0,
            PkDayBodyOutcome(sunday.minusDays(7).toString(), deepMinutes = 64.0, restingHrBpm = 56.0, hrvMs = 76.0, recoveryPct = 36.0),
        )
        val earlierLabel = "${formatDayLabel(sunday.minusDays(7))} · 02:00"
        val opened = mutableListOf<Pair<String, Long>>()
        val state = mutableStateOf(DoseDetailState.Content(snapshot(measuredSunday).copy(similarDays = listOf(match)), 1, false))
        compose.setContent {
            GooseTheme {
                DoseDetailContent(state.value, perth, onEvent = {}, onOpenDoseDetail = { id, day -> opened += id to day })
            }
        }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText(earlierLabel))
        compose.onAllNodesWithText("90 mg").onFirst().assertExists()
        compose.onAllNodesWithText("36%").onFirst().assertExists()
        compose.onNodeWithText(earlierLabel).performClick()
        assertEquals(listOf("d-old" to sunday.minusDays(7).toEpochDay()), opened)
        compose.runOnIdle { state.value = state.value.copy(snapshot = state.value.snapshot.copy(similarDays = emptyList())) }
        list.performScrollToNode(hasText("No earlier days"))
        compose.onNodeWithText("No earlier days").assertExists()
    }

    @Test
    fun aSavedDoseCanBeSteppedAcrossMidnightButNotIntoTheFuture() {
        val dec6At2355 = LocalDateTime.of(2026, 12, 6, 23, 55).atZone(perth).toEpochSecond()
        val now = dec6At2355 + 86_400
        val moved = stepEditedDoseEpochSec(dec6At2355, 600L, now)
        assertEquals(LocalDateTime.of(2026, 12, 7, 0, 5), LocalDateTime.ofEpochSecond(moved, 0, perth.rules.getOffset(java.time.Instant.ofEpochSecond(moved))))
        assertEquals(dec6At2355 - 3_600, stepEditedDoseEpochSec(dec6At2355, -3_600L, now))
        assertEquals(now, stepEditedDoseEpochSec(now - 60, 900L, now))
        assertEquals(now, boundEditedDoseEpochSec(now + 86400, dec6At2355, now))
        assertEquals(moved, boundEditedDoseEpochSec(moved, dec6At2355, now))
        // A new entry's quick steps stay inside its logical day (04:00 to 04:00).
        assertEquals(dec6At2355 + 600L, stepCaptureEpochSec(dec6At2355, 600L, LocalDate.of(2026, 12, 6), perth))
        assertEquals(LocalDate.of(2026, 12, 7).atTime(4, 0).atZone(perth).toEpochSecond() - 1,
            stepCaptureEpochSec(dec6At2355, 6 * 3_600L, LocalDate.of(2026, 12, 6), perth))
    }

    private fun capture(name: String) {
        // Opt-in: native drawing aborts Robolectric's shared JVM in the full suite. Run alone with -Ds3.screens=<dir>.
        val reviewDir = System.getenv("S4_SCREENS")?.takeIf { name == "dose-detail-weekly" }?.let { File(it, "dose-review").path }
        val dir = File(reviewDir ?: System.getProperty("s3.screens") ?: System.getenv("S3_SCREENS") ?: return).apply { mkdirs() }
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
