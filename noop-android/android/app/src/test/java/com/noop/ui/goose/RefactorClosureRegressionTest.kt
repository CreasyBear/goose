package com.noop.ui.goose

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.noop.ui.daytimeline.BiologicalDayTrackData
import com.noop.ui.daytimeline.DayClockBiologicalView
import com.noop.ui.daytimeline.DaySleepRibbonSeg
import com.noop.ui.daytimeline.DaySleepRibbonStage
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSleepVernierCaliper
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.ScreenMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RefactorClosureRegressionTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun sleepVernierCaliperUsesLatestCallbackAcrossThreeStepDrag() {
        var totalMinutes by mutableIntStateOf(0)
        rule.setContent {
            val shown = totalMinutes
            GooseTheme {
                GooseSleepVernierCaliper(
                    leftLabel = "22:00",
                    centerLabel = "caliper",
                    rightLabel = "06:00",
                    onStepMinutes = { totalMinutes = shown + it },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                )
            }
        }
        val node = rule.onNodeWithText("caliper")
        node.performTouchInput { down(center) }
        repeat(3) {
            node.performTouchInput { moveBy(Offset(-42f, 0f)) }
            rule.waitForIdle()
        }
        node.performTouchInput { up() }
        rule.waitForIdle()
        // A stale captured callback (reading shown = 0 every step) produces 5 instead of 15.
        assertEquals(15, totalMinutes)
    }

    @Test
    fun dayClockScreenHasZeroNestedBiologicalOverviewLazyItem() {
        val selectedDate = LocalDate.of(2026, 12, 20)
        val zone = ZoneOffset.UTC
        val bioStartMs = selectedDate.atTime(4, 0).atZone(zone).toInstant().toEpochMilli()
        val bioEndMs = selectedDate.plusDays(1).atTime(4, 0).atZone(zone).toInstant().toEpochMilli()
        val hrSamples = (0..16).map { idx ->
            PlotSpec.Sample(bioStartMs + idx * 5_400_000L, 56.0 + (idx % 5) * 6.0, source = "Strap")
        }
        val bpcSamples = (0..16).map { idx ->
            PlotSpec.Sample(bioStartMs + idx * 5_400_000L, (0.8 - idx * 0.04).coerceAtLeast(0.0), source = "BPC-157")
        }

        fun buildOverviewData(includeMealsMetric: Boolean): BiologicalDayTrackData = BiologicalDayTrackData(
            selectedDate = selectedDate,
            zone = zone,
            bioStartMs = bioStartMs,
            bioEndMs = bioEndMs,
            measuredCutoffMs = bioEndMs - 1_800_000L,
            gapEndMs = bioEndMs,
            hrSamples = hrSamples,
            averageHrBpm = 64,
            sleepHrBpm = 51,
            dayHrBpm = 69,
            peakHrBpm = 148,
            primaryCompoundLabel = "BPC-157 \u00B7 EXPOSURE",
            primaryExposureSamples = bpcSamples,
            primaryCompoundId = "bpc_157",
            secondaryExposureLabel = null,
            secondaryExposureSamples = emptyList(),
            secondaryCompoundId = null,
            sleepSegments = listOf(DaySleepRibbonSeg(0f, 0.14f, DaySleepRibbonStage.Deep)),
            sleepSummaryLabel = "Sleep: 7h 25m",
            mealHourOffsets = if (includeMealsMetric) listOf(4.5f, 14.0f) else emptyList(),
            mealsSummaryLabel = if (includeMealsMetric) "Meals: 08:30 \u00B7 18:00" else "Meals: none",
        )

        var includeMeals by mutableStateOf(true)
        rule.setContent {
            GooseTheme {
                // DayClockScreen owns the list. Only the non-scrolling tracks belong in its item.
                GooseScreen(mode = ScreenMode.Instrument, listState = rememberLazyListState()) {
                    item(key = "day_bio_tracks", contentType = "bio_tracks") {
                        val data = buildOverviewData(includeMealsMetric = includeMeals)
                        DayClockBiologicalView(
                            data = data,
                            startDateLabel = "20 Dec",
                            endDateLabel = "21 Dec",
                            cutoffLabel = "03:30",
                            endClockLabel = "04:00",
                            gapMinutes = 30,
                            hasGap = true,
                            gapRanges = listOf(data.measuredCutoffMs..data.gapEndMs),
                            hrDomain = 50.0..90.0,
                            hrMid = 70,
                            cutoffFraction = 47f / 48f,
                            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4),
                        )
                    }
                    items(18, key = { "timeline_event_$it" }) { idx ->
                        Box(Modifier.fillMaxWidth().height(56.dp)) {
                            Text("Day event row $idx")
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        // Positive: one accessible Biological Overview section renders at the top, each supplied metric appears once,
        // and scrolling down the complete long day reveals zero duplicate nested overview instances.
        assertEquals(1, rule.onAllNodesWithText("BPC-157 \u00B7 EXPOSURE").fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodesWithText("Meals: 08:30 \u00B7 18:00").fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodesWithText("Sleep: 7h 25m").fetchSemanticsNodes().size)

        val timeline = rule.onNode(hasScrollToIndexAction())
        timeline.performScrollToNode(hasText("Day event row 17"))
        rule.waitForIdle()
        rule.onNodeWithText("Day event row 17").assertIsDisplayed()
        assertTrue(rule.onAllNodesWithText("BPC-157 \u00B7 EXPOSURE").fetchSemanticsNodes().size <= 1)

        // Scroll back to overview and remove the Meals metric -> remaining metric still renders once and removed value appears 0 times.
        timeline.performScrollToNode(hasText("BPC-157 \u00B7 EXPOSURE"))
        rule.runOnIdle { includeMeals = false }
        rule.waitForIdle()
        assertEquals(1, rule.onAllNodesWithText("BPC-157 \u00B7 EXPOSURE").fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodesWithText("Sleep: 7h 25m").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("Meals: 08:30 \u00B7 18:00").fetchSemanticsNodes().size)
    }

    @Test
    fun nonDueActiveScheduleStillWarnsInProgramStudio() {
        val zone = java.time.ZoneOffset.UTC
        val day = java.time.LocalDate.of(2026, 12, 20)
        val spec = com.noop.biohack.pk.ClinicalCatalog.TIRZEPATIDE_SC
        val nowSec = day.atTime(12, 0).atZone(zone).toEpochSecond()
        val sched = com.noop.biohack.pk.DoseSchedule(
            id = "sched_tirz_weekly",
            compoundId = spec.id,
            startEpochSec = day.minusDays(7).atTime(8, 0).atZone(zone).toEpochSecond(),
            active = true,
            steps = listOf(com.noop.biohack.pk.TitrationStep(0, com.noop.biohack.pk.DoseQuantity(2.5, com.noop.biohack.pk.DoseUnit.MG), 168.0, 28, "2.5 mg weekly")),
            route = spec.defaultRoute,
            formulation = spec.defaultFormulation,
        )
        // Dosed today -> schedule is NOT due, yet MUST remain in activeScheduleCompoundIds.
        val dosedToday = com.noop.biohack.DoseEvent(
            id = "dose_today_1",
            compoundId = spec.id,
            compoundName = spec.name,
            doseMg = 2.5,
            takenAtEpochSec = nowSec - 3_600L,
            halfLifeHours = spec.halfLifeHours ?: 120.0,
            doseAmount = 2.5,
            doseUnit = com.noop.biohack.pk.DoseUnit.MG,
            route = spec.defaultRoute,
            scheduleId = sched.id,
            externalRefId = "sched:${sched.id}:$day",
        )
        val store = com.noop.biohack.InMemoryBiohackStore().apply { upsertSchedule(sched); logDose(dosedToday) }
        val due = kotlinx.coroutines.runBlocking {
            com.noop.data.DueReads.day(com.noop.data.CannedDue.source(store, zone), listOf(spec), nowSec)
        }
        assertTrue("Expected dosed-today weekly schedule to NOT be due", due.items.isEmpty())
        val activeIds = listOf(sched).mapTo(mutableSetOf()) { it.compoundId }
        val snapshot = com.noop.ui.biohack.DoseLoggerLoadedSnapshot(
            initialized = true,
            dueSchedules = com.noop.ui.today.DueRows.suggestions(due, listOf(sched), zone),
            activeScheduleCompoundIds = activeIds,
        )
        assertTrue("dueSchedules must be empty after dosing today", snapshot.dueSchedules.isEmpty())
        assertTrue("activeScheduleCompoundIds must still include ${spec.id}", spec.id in snapshot.activeScheduleCompoundIds)

        rule.setContent {
            GooseTheme {
                com.noop.ui.biohack.ProgramEditorHost(
                    selectedDate = day,
                    zone = zone,
                    allCompounds = listOf(spec),
                    initialCompoundId = spec.id,
                    recentCompoundIds = emptySet(),
                    onAnswerReminders = {},
                    onSaveSchedule = {},
                    existingScheduleCompoundIds = snapshot.activeScheduleCompoundIds,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("An active schedule already exists", substring = true).assertExists()
    }

    /** The form stands in a sheet that scrolls. As a sheet of its own in there its fields had no height, and no swipe showed them. */
    @Test
    fun everyFieldOfTheProgramFormCanBeReachedInItsSheet() {
        val spec = com.noop.biohack.pk.ClinicalCatalog.CAFFEINE
        rule.setContent {
            GooseTheme {
                com.noop.ui.designsystem.GooseSheet(
                    model = com.noop.ui.designsystem.SheetSpec(
                        com.noop.ui.designsystem.SheetSpec.Kind.Drawer, "form", listOf("dose", "schedule"), false, 0.dp, false,
                        titles = mapOf("schedule" to com.noop.ui.designsystem.Core14Type.Title("Dose", "schedule")),
                    ),
                    pane = {
                        com.noop.ui.biohack.ProgramEditorHost(
                            selectedDate = java.time.LocalDate.of(2026, 12, 22),
                            zone = java.time.ZoneId.of("UTC"),
                            allCompounds = listOf(spec),
                            initialCompoundId = spec.id,
                            recentCompoundIds = emptySet(),
                            onAnswerReminders = {},
                            onSaveSchedule = {},
                        )
                    },
                    footer = {},
                    send = {},
                )
            }
        }
        rule.waitForIdle()
        for (field in listOf("SCHEDULE KIND", "Route", "START TIME (HH:mm)", "STEPS", "+ Add step", "Save schedule draft")) {
            rule.onNodeWithText(field).performScrollTo().assertIsDisplayed()
        }
    }
}
