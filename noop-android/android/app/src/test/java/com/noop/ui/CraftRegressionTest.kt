package com.noop.ui

import com.noop.analytics.spacetime.GooseSpacetimeMicroEngine
import com.noop.analytics.spacetime.computeRrAutonomicFacts
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.domain.logicalDayNow
import com.noop.data.CoreDay
import com.noop.data.CoreMetric
import com.noop.data.TodayBaselines

import com.noop.domain.DatasetKey

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkDoseInput
import com.noop.core.CoreRead
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.BarMode
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.GooseBar
import com.noop.ui.designsystem.GooseBentoPair
import com.noop.ui.designsystem.GooseMeter
import com.noop.ui.designsystem.GooseNumeral
import com.noop.ui.designsystem.GooseOrb
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseScale
import com.noop.ui.designsystem.GooseScreen
import com.noop.ui.designsystem.GooseSheet
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.MeterSpec
import com.noop.ui.designsystem.OrbSpec
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.RrPaginatedRead
import com.noop.ui.designsystem.RrPlaybackOutput
import com.noop.ui.designsystem.ScaleSpec
import com.noop.ui.designsystem.ScreenMode
import com.noop.ui.designsystem.SheetSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.SpacetimeSeamEvent
import com.noop.ui.designsystem.SpacetimeSeamModel
import com.noop.ui.designsystem.SpacetimeTrendWindow
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.designsystem.buildRrIntervalsModel
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.RrOscilloscopeUiModel
import com.noop.ui.presenter.evaluateTimelineCutoffCaffeineState
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.ui.instruments.RrOscilloscopeScreen
import com.noop.ui.today.TodayTimeStreamEngine
import com.noop.ui.today.buildSampleFixture
import com.noop.ui.concierge.buildBiometricSnapshot
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class CraftRegressionTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun mf2_todayBaselinesAndBiometricSnapshotNeverConflateRestPercentWithSleepMinutes() {
        val date = LocalDate.of(2026, 11, 20)
        val day = CoreDay(
            day = date.toString(),
            charge = 78.0,
            effort = 48.0,
            rest = 84.0,
            sleepMinutes = 462.0,
            deepMinutes = 90.0,
            remMinutes = 105.0,
            lightMinutes = 267.0,
            efficiency = 91.0,
            restingHr = 52,
            hrv = 68.0,
            respRate = 14.5,
            spo2 = 97.5,
            skinTempDev = 0.05,
            steps = 7500,
        )

        val poisonedLegacyOnly = mapOf(
            CoreMetric.Rest to 82.0,
            CoreMetric.Charge to 74.0,
            CoreMetric.Hrv to 63.0,
            CoreMetric.RestingHr to 53.0,
        )
        val parsedPoisoned = TodayBaselines.fromLegacyMap(poisonedLegacyOnly)
        assertNull("CoreMetric.Rest % must never populate sleepActualMin", parsedPoisoned.sleepActualMin)

        val properLegacy = mapOf(
            CoreMetric.SleepMinutes to 450.0,
            CoreMetric.Rest to 82.0,
            CoreMetric.Charge to 74.0,
            CoreMetric.Hrv to 63.0,
            CoreMetric.RestingHr to 53.0,
        )
        val parsedProper = TodayBaselines.fromLegacyMap(properLegacy)
        assertEquals(450.0, parsedProper.sleepActualMin?.value ?: -1.0, 1e-6)

        val snapWithMinutes = GooseTodaySnapshot(
            datasetKey = DatasetKey("strap-1", "today", "24h", "UTC", 1L),
            date = date,
            day = day,
            baselines = properLegacy,
            hrPoints = emptyList(),
            journalCount = 0,
            provenance = null,
            chargeProvenance = null,
        )
        val bio = requireNotNull(buildBiometricSnapshot(date, snapWithMinutes))
        assertEquals(450.0, bio.sleepBaseline7dMinutes ?: -1.0, 1e-6)

        val snapWithoutSleepMinutes = snapWithMinutes.copy(
            baselines = poisonedLegacyOnly,
            typedBaselines = parsedPoisoned,
        )
        val bioNoSleepMin = requireNotNull(buildBiometricSnapshot(date, snapWithoutSleepMinutes))
        assertNull(
            "BiometricSnapshot.sleepBaseline7dMinutes must never fall back to % rest (~82)",
            bioNoSleepMin.sleepBaseline7dMinutes,
        )
    }

    @Test
    fun timelineAndTimeStreamDeduplicateDoseIdsWithoutDoublingCaffeine() {
        val zone = ZoneId.of("UTC")
        val date = LocalDate.of(2026, 11, 20)
        val dayStartSec = date.atStartOfDay(zone).toEpochSecond()
        val doseEpochSec = dayStartSec + 9L * 3600L
        val bedtimeEpochSec = dayStartSec + 22L * 3600L

        val caffeineDose = PkDoseInput(
            id = "caff-am-1",
            compoundId = "caffeine",
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = doseEpochSec,
        )
        val singleMg = TodayTimeStreamEngine.evaluateCaffeineAtEpochMg(
            doses = listOf(caffeineDose),
            mealEpochsSec = emptyList(),
            evalEpochSec = bedtimeEpochSec,
            caffeine = ClinicalCatalog.CAFFEINE,
        )
        val dupedMg = TodayTimeStreamEngine.evaluateCaffeineAtEpochMg(
            doses = listOf(caffeineDose, caffeineDose),
            mealEpochsSec = emptyList(),
            evalEpochSec = bedtimeEpochSec,
            caffeine = ClinicalCatalog.CAFFEINE,
        )
        assertEquals("Overlapping dose IDs must never double-count mg", singleMg, dupedMg, 1e-6)

        val model = SpacetimeSeamModel(
            windowStartEpochSec = dayStartSec,
            windowDurationSec = 28L * 3_600L,
            axisTicks = listOf(0f to "00:00", 1f to "04:00"),
            nowFraction = 0.5f,
            nowClockLabel = "14:00",
            defaultBedtimeFraction = (bedtimeEpochSec - dayStartSec).toFloat() / (28f * 3600f),
            sleepSegments = emptyList(),
            hrSamples = emptyList(),
            pkTrajectories = emptyList(),
            events = emptyList(),
        )
        val state = evaluateTimelineCutoffCaffeineState(
            model = model,
            doses = listOf(caffeineDose),
            mealEpochsSec = emptyList(),
            cutoffEpochSec = bedtimeEpochSec,
            caffeine = ClinicalCatalog.CAFFEINE,
        )
        val dupedState = evaluateTimelineCutoffCaffeineState(
            model = model,
            doses = listOf(caffeineDose, caffeineDose),
            mealEpochsSec = emptyList(),
            cutoffEpochSec = bedtimeEpochSec,
            caffeine = ClinicalCatalog.CAFFEINE,
        )
        assertEquals(singleMg, state.bedtimeCaffeineMg, 1e-4)
        assertEquals(state.bedtimeCaffeineMg, dupedState.bedtimeCaffeineMg, 1e-4)

        // Gate 1 N-1: the wearer's own half-life moves this number, exactly as a half-life stamped on the dose would.
        val slow = ClinicalCatalog.CAFFEINE.withUserOverrideHalfLife(9.0)
        val slowState = evaluateTimelineCutoffCaffeineState(
            model = model,
            doses = listOf(caffeineDose),
            mealEpochsSec = emptyList(),
            cutoffEpochSec = bedtimeEpochSec,
            caffeine = slow,
        )
        assertTrue("a 9 h half-life leaves more on board", slowState.bedtimeCaffeineMg > state.bedtimeCaffeineMg + 1.0)
        val stamped = TodayTimeStreamEngine.evaluateCaffeineAtEpochMg(
            listOf(caffeineDose.copy(overrideHalfLifeHours = 9.0)), emptyList(), bedtimeEpochSec, ClinicalCatalog.CAFFEINE,
        )
        assertEquals(stamped, slowState.bedtimeCaffeineMg, 1e-6)
    }

    @Test
    fun sampleStressParityAndHourlyRrOscilloscopeVariationAndNextHourDisabled() {
        val date = LocalDate.of(2026, 11, 20)
        val zone = ZoneId.of("UTC")
        val sleepStart = date.atTime(23, 0).minusDays(1).atZone(zone).toEpochSecond()
        val fixture = buildSampleFixture(anchorDate = date, zone = zone)
        assertNull(
            "In-memory sample sandbox must leave daytimeStressMean null instead of fabricating a synthetic wave",
            fixture.anchorRecord.daytimeStressMean,
        )
        assertTrue(
            "Every in-memory sample day record must keep daytimeStressMean unpopulated until core scoring runs",
            fixture.days.all { it.daytimeStressMean == null },
        )

        val winStart = sleepStart + 3600L
        val pair0 = GooseSpacetimeMicroEngine.buildDemoPair(winStart, hourOffset = 0)
        val pairPrev = GooseSpacetimeMicroEngine.buildDemoPair(winStart - 3600L, hourOffset = -1)
        assertNotEquals(
            "Different hourOffset values must produce distinct RR beat sequences",
            pair0.first.beats.take(20).map { it.rrMs },
            pairPrev.first.beats.take(20).map { it.rrMs },
        )

        val rawRead = RrPaginatedRead(
            rows = pair0.first.beats.map { b -> (winStart + b.offsetSec.toLong()) to b.rrMs },
            fromEpochSec = winStart,
            toEpochSec = winStart + 3600L,
        )
        val intervals = buildRrIntervalsModel(rawRead, title = "Sample", sourceLabel = "Demo")
        val facts = computeRrAutonomicFacts(intervals.trace)
        val rrModel = RrOscilloscopeUiModel(
            isLoading = false,
            selectedDate = date,
            hourOffset = 0,
            windowStartEpochSec = winStart,
            windowClockLabel = "00:00–01:00",
            intervalsModel = intervals,
            compareTrace = pair0.second,
            compareEnabled = false,
            facts = facts,
            provenanceLine = "Demo",
            truncationNotice = null,
            rrPlot = null,
            stagePlot = null,
            isPlaying = false,
            pulseActive = false,
            playbackOutput = RrPlaybackOutput.Silent,
            canStepForward = false,
        )
        compose.setContent {
            GooseTheme {
                RrOscilloscopeScreen(model = rrModel, onEvent = {})
            }
        }
        compose.onNodeWithTag("rr_hour_next_v2").assertIsNotEnabled()
    }

    @Test
    fun deepLinkEffectDoesNotJumpDayOrClearBackstackOnInvalidPageLink() {
        assertNull(
            resolveValidGooseLinkAction(
                GooseLinkAction.Page("definitely-not-a-valid-route"),
                workouts = emptyList(),
            ),
        )

        val bus = GooseDeepLinkBus(
            SavedStateHandle(
                mapOf(GooseDeepLinkBus.PENDING to arrayListOf(GooseLinkAction.Page("invalid-unparseable-route").encode())),
            ),
        )
        val yesterday = logicalDayNow().minusDays(1L)
        lateinit var router: GooseRouter
        compose.setContent {
            GooseTheme {
                val saveable = rememberSaveableStateHolder()
                val holder = remember {
                    GooseRouter(initialEpochDay = yesterday.toEpochDay()).apply {
                        push(GooseRoute.RecoveryDetail(), sampleActive = false, onBlockedInSample = {})
                    }
                }
                router = holder
                GooseShellDeepLinkEffect(
                    deepLinks = bus,
                    router = holder,
                    saveableStateHolder = saveable,
                    workouts = emptyList(),
                    activeBlockers = emptySet(),
                    holdLinks = false,
                    sampleActive = false,
                    onBlockedInSample = {},
                )
            }
        }
        compose.waitForIdle()

        assertEquals("Invalid Page link must not jump selectedDate away from yesterday", yesterday, router.selectedDate)
        assertEquals("Invalid Page link must preserve existing backstack", 1, router.stack.size)
    }

    @Test
    fun mf4_core14PrimitivesExposeRootModifierWithoutWrapperBox() {
        compose.setContent {
            GooseTheme {
                GooseScreen(ScreenMode.Instrument, listState = rememberLazyListState(), modifier = Modifier.testTag("root_screen")) {
                    item {
                        GooseBar(
                            BarMode.Top(back = Action("b", "Back")),
                            Core14Type.Title("Core", "Bar", 20),
                            leading = {},
                            trailing = {},
                            modifier = Modifier.testTag("root_bar"),
                        ) {}
                    }
                    item {
                        GooseSurface(Tier.Instrument, Wash.None, false, modifier = Modifier.testTag("root_surface")) {
                            GooseNumeral("72", "%", Core14Type.Focal(24), "72 percent", modifier = Modifier.testTag("root_numeral"))
                        }
                    }
                    item {
                        GooseOrb(OrbSpec(OrbSpec.Kind.Action, "+", Action("orb", "Add")), modifier = Modifier.testTag("root_orb")) {}
                    }
                    item {
                        GoosePill(
                            PillSpec(PillSpec.Kind.Segmented, listOf(Action("a", "One"), Action("b", "Two"))),
                            modifier = Modifier.testTag("root_pill"),
                        ) {}
                    }
                    item {
                        GooseRow(RowSpec(RowSpec.Mode.Standard, "Row"), leading = {}, trailing = {}, modifier = Modifier.testTag("root_row")) {}
                    }
                    item {
                        GoosePlot(
                            PlotSpec(PlotSpec.Mode.Line, 0L..1000L, emptyList(), spoken = "Plot", id = "p"),
                            twin = {},
                            modifier = Modifier.testTag("root_plot").fillMaxWidth().height(80.dp),
                        ) {}
                    }
                    item {
                        GooseScale(
                            ScaleSpec(ScaleSpec.Mode.PillRuler, ScaleSpec.Axis.Horizontal, 0L, 100L, 48L, 4L, id = "s", label = "Scale"),
                            modifier = Modifier.testTag("root_scale"),
                        ) {}
                    }
                    item {
                        GooseMeter(
                            MeterSpec(MeterSpec.Mode.Led, listOf(0.5), 0.0..1.0, Signal.Recovery, "50 percent"),
                            modifier = Modifier.testTag("root_meter"),
                        )
                    }
                    item {
                        GooseBentoPair(
                            first = { Box(Modifier.testTag("bento_l").fillMaxWidth().height(20.dp)) },
                            second = { Box(Modifier.testTag("bento_r").fillMaxWidth().height(20.dp)) },
                            modifier = Modifier.testTag("root_bento"),
                        )
                    }
                    item {
                        GooseSheet(
                            SheetSpec(SheetSpec.Kind.Drawer, "sh", listOf("main"), true, 0.dp, true),
                            pane = {},
                            footer = {},
                            modifier = Modifier.testTag("root_sheet").fillMaxWidth().height(260.dp),
                            preview = { Box(Modifier.testTag("root_sheet_preview")) },
                        ) {}
                    }
                }
            }
        }
        compose.onNodeWithTag("root_screen").assertIsDisplayed()
        for (tag in listOf(
            "root_bar", "root_surface", "root_numeral", "root_orb", "root_pill",
            "root_row", "root_plot", "root_scale", "root_meter", "root_bento", "root_sheet",
        )) {
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).assertIsDisplayed()
        }
    }
}
