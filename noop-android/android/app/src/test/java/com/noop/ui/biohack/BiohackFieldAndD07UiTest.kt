package com.noop.ui.biohack

import android.app.Application
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkDoseActivityDetailSnapshot
import com.noop.biohack.PkDoseNightContext
import com.noop.biohack.PkNocturnalSleepRaw
import com.noop.biohack.PkSnapshotLoader
import com.noop.biohack.PkTelemetrySource
import com.noop.biohack.pk.DoseNightOnsetSource
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkDayBodyOutcome
import com.noop.biohack.pk.PkEngine
import com.noop.biohack.pk.PkSimilarDayMatch
import com.noop.biohack.pk.Route
import com.noop.core.CoreRead
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseWaterfallStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class BiohackFieldAndD07UiTest {
    init {
        // The Compose 1.6 test rule waits for pending global writes before installing its frame clock.
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private class StubTelemetry(
        private val meals: List<Long> = emptyList(),
    ) : PkTelemetrySource {
        override fun readBodyContext(): PkBodyContext = PkBodyContext(weightKg = 75.0, sex = "male")
        override fun readMealEpochsForDays(dayKeys: List<String>): List<Long> = meals
        override fun readDailySeries(metric: CoreRead.Metric, fromDayIso: String, toDayIso: String): Map<String, Double> = emptyMap()
        override fun readNocturnalSleepAndHr(day: LocalDate, zone: ZoneId): PkNocturnalSleepRaw? = null
    }

    @Before
    fun use12HourClockForEveningTickCheck() {
        Settings.System.putString(
            RuntimeEnvironment.getApplication().contentResolver,
            Settings.System.TIME_12_24,
            "12",
        )
    }

    @After
    fun restoreClock() {
        ModelClock.formats = GooseDateFormats(is24Hour = true, locale = Locale.UK)
        Snapshot.sendApplyNotifications()
    }

    @Test
    fun doseDetailSurfacesClearanceInterferometerLowestHrAndUsualLinesAt130PercentFontScale() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 5)
        val takenAt = day.atTime(9, 0).atZone(zone).toEpochSecond()
        val sleepStart = day.atTime(23, 0).atZone(zone).toEpochSecond()
        val sleepEnd = day.plusDays(1).atTime(6, 30).atZone(zone).toEpochSecond()
        val dose = createDoseEventForSpec(
            id = "caf-ui",
            spec = PkCompoundCatalog.CAFFEINE,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = takenAt,
        )
        val curve = PkEngine.evaluateCurve(
            compound = PkCompoundCatalog.CAFFEINE,
            doses = listOf(dose.toPkDoseInput()),
            startEpochSec = takenAt,
            endEpochSec = sleepEnd,
            stepSec = 900L,
        )
        val similar = (1L..3L).map { idx ->
            PkSimilarDayMatch(
                referenceDose = dose.copy(id = "caf-$idx", takenAtEpochSec = takenAt - idx * 86_400L),
                matchTierLabel = "Similar",
                timeDiffMinutes = 10,
                doseDiffPct = 0.0,
                outcome = PkDayBodyOutcome(
                    dayIso = day.minusDays(idx).toString(),
                    deepMinutes = 68.0 + idx,
                    restingHrBpm = 56.0 + idx,
                    hrvMs = 54.0 + idx,
                    recoveryPct = 45.0,
                ),
            )
        }
        val without = (10L..15L).map { idx ->
            PkDayBodyOutcome(
                dayIso = day.minusDays(idx).toString(),
                deepMinutes = 86.0,
                restingHrBpm = 52.0,
                hrvMs = 75.0,
                recoveryPct = 78.0,
            )
        }
        val detail = PkDoseActivityDetailSnapshot(
            dose = dose,
            compound = PkCompoundCatalog.CAFFEINE,
            isLongActingWeekly = false,
            windowStartEpochSec = takenAt - 3_600L,
            windowEndEpochSec = sleepEnd,
            activeWindowStartEpochSec = takenAt,
            activeWindowEndEpochSec = takenAt + 5 * 3_600L,
            curve = curve,
            mealEpochsSec = emptyList(),
            sessionNotes = emptyList(),
            activeWorkouts = emptyList(),
            activeWindowMeanHrBpm = null,
            activeWindowPeakHrBpm = null,
            daytimeStressMean = null,
            thatNight = PkDoseNightContext(
                sleepStartEpochSec = sleepStart,
                sleepEndEpochSec = sleepEnd,
                asleepMinutes = 420.0,
                deepMinutes = 70.0,
                remMinutes = 90.0,
                restingHrBpm = 55.0,
                hrvMs = 54.0,
                recoveryPct = 44.0,
                rhrNadirOffsetHours = 3.0,
                wakeDate = day.plusDays(1),
                onsetSource = DoseNightOnsetSource.MEASURED,
            ),
            thisDayOutcome = PkDayBodyOutcome(
                dayIso = day.toString(),
                deepMinutes = 70.0,
                restingHrBpm = 55.0,
                hrvMs = 54.0,
                recoveryPct = 44.0,
            ),
            similarDays = similar,
        )
        val hrSeries = listOf(sleepStart + 600L to 62.0, sleepStart + 10_800L to 52.0, sleepEnd - 600L to 59.0)
        val usual = PkSevenDayUsualBaseline(deepMinutes = 88.0, restingHrBpm = 53.0, hrvMs = 68.0, recoveryPct = 80.0)

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    DoseDetailContent(
                        state = DoseDetailState.Content(
                            snapshot = detail,
                            revision = 1,
                            stale = false,
                            measuredSleepHrSeries = hrSeries,
                            rhrNadirEpochSec = sleepStart + 10_800L,
                            sevenDayBaseline = usual,
                            withoutOutcomes = without,
                        ),
                        zone = zone,
                        onEvent = {},
                    )
                }
            }
        }

        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("36h clearance", ignoreCase = true))
        compose.onNodeWithText("36h clearance", ignoreCase = true).assertIsDisplayed()
        compose.onAllNodes(hasText("half-life ≈", substring = true)).onFirst().assertIsDisplayed()
        val hasClearanceScope = compose.onAllNodes(hasText("This dose now:", substring = true)).fetchSemanticsNodes().isNotEmpty() ||
            compose.onAllNodes(hasText("This dose cleared", substring = true)).fetchSemanticsNodes().isNotEmpty()
        assertTrue("Expected scope-labelled clearance summary", hasClearanceScope)
        compose.onAllNodes(hasText("t½", substring = true)).fetchSemanticsNodes().let {
            assertTrue("Must never display banned half-life glyph", it.isEmpty())
        }

        // Toggle Week tab in DoseHeroMajor
        compose.onNodeWithText("Week").performScrollTo().performClick()
        compose.waitForIdle()

        // Nocturnal telemetry mirrors workout HR block
        list.performScrollToNode(hasText("Overnight lowest HR"))
        compose.onNodeWithText("Overnight lowest HR").assertIsDisplayed()
        compose.onNodeWithText("Overnight RHR · lowest").assertExists()

        // CausalInterferometer section with plain-text metric switch, underpowered caveat, & working accordion
        list.performScrollToNode(hasText("Mornings after vs nights without"))
        compose.onNodeWithText("Mornings after vs nights without").assertIsDisplayed()
        compose.onAllNodes(hasText("Too few nights", substring = true)).onFirst().assertIsDisplayed()
        compose.onNodeWithText("HRV").performScrollTo().performClick()
        compose.onNodeWithText("RHR").performScrollTo().performClick()
        compose.onNodeWithText("Deep sleep").performScrollTo().performClick()
        list.performScrollToNode(hasText("How this is calculated"))
        compose.onNodeWithText("How this is calculated").performScrollTo().performClick()
        list.performScrollToNode(hasText("Sample size"))
        compose.onAllNodes(hasText("Sample size")).onFirst().assertIsDisplayed()

        // Earlier doses 7-day usual summary never clips mid-dot
        list.performScrollToNode(hasText("Deep sleep 88m · Resting HR 53", substring = true))
        compose.onNodeWithText("7-day usual").assertIsDisplayed()
        compose.onAllNodes(hasText("Deep sleep 88m · Resting HR 53", substring = true)).onFirst().assertIsDisplayed()
        compose.onAllNodes(hasText("Resting HR 53 ·", substring = true)).fetchSemanticsNodes().let {
            assertTrue("Must not leave trailing middot before line wrap", it.isEmpty())
        }
    }

    @Test
    fun doseDetailNonKineticOmitsSevenDayClearanceStrip() {
        val zone = ZoneOffset.UTC
        val dose = DoseEvent("nk-1", "caffeine", "Caffeine", 80.0, 3_600L, 5.5)
        val detail = PkDoseActivityDetailSnapshot(
            dose = dose,
            compound = PkCompoundCatalog.CAFFEINE,
            isLongActingWeekly = false,
            windowStartEpochSec = 0L,
            windowEndEpochSec = 86_400L,
            activeWindowStartEpochSec = 3_600L,
            activeWindowEndEpochSec = 18_000L,
            curve = com.noop.biohack.pk.PkCurveResult.NonKinetic("caffeine", "Fixture"),
            mealEpochsSec = emptyList(),
            sessionNotes = emptyList(),
            activeWorkouts = emptyList(),
            activeWindowMeanHrBpm = null,
            activeWindowPeakHrBpm = null,
            daytimeStressMean = null,
            thatNight = PkDoseNightContext(),
            thisDayOutcome = PkDayBodyOutcome("1970-01-01"),
            similarDays = emptyList(),
        )
        compose.setContent {
            GooseTheme {
                DoseDetailContent(
                    state = DoseDetailState.Content(detail, revision = 1, stale = false),
                    zone = zone,
                    onEvent = {},
                )
            }
        }
        compose.onNodeWithText("Intake timeline").assertIsDisplayed()
        compose.onNodeWithText("Caffeine · 80\u00A0mg").assertIsDisplayed()
        compose.onNodeWithText("7-day clearance").assertDoesNotExist()
    }

    @Test
    fun doseLoggerHidesNextIn7DaysFromScheduledSection() {
        val controller = DoseLoggerController.decodeState("{}", PkCompoundCatalog.CAFFEINE, 0L)
        controller.loaded = DoseLoggerLoadedSnapshot(
            initialized = true,
            recentCompoundIds = setOf("caffeine"),
            dueSchedules = listOf(
                PkScheduledDoseSuggestion(
                    scheduleId = "due_1",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    stepIndex = 0,
                    stepLabel = "Morning",
                    quantity = DoseQuantity(95.0, DoseUnit.MG),
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    intervalHours = 24.0,
                    dueLabel = "Due now",
                    isDue = true,
                ),
                PkScheduledDoseSuggestion(
                    scheduleId = "future_7d",
                    compoundId = PkCompoundCatalog.SEMAGLUTIDE_SC.id,
                    compoundName = "Semaglutide",
                    stepIndex = 0,
                    stepLabel = "Weekly",
                    quantity = DoseQuantity(0.5, DoseUnit.MG),
                    route = Route.SUBCUTANEOUS,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    intervalHours = 168.0,
                    dueLabel = "Next in 7 days",
                    isDue = false,
                ),
            ),
        )

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    Box(Modifier.fillMaxSize()) {
                        DoseStackAndCabinetBody(
                            controller = controller,
                            selectedDate = LocalDate.of(2026, 12, 5),
                            dayKey = "2026-12-05",
                            zone = ZoneOffset.UTC,
                            effectiveTakenAtEpochSec = 1_780_000_000L,
                            showTopChrome = false,
                            editingDose = null,
                            activeStaging = IntakeStagingState.Empty,
                            isSharedTray = true,
                            onUpdateStaging = {},
                            onTakenAtChange = {},
                            onCommitItems = { _, _ -> },
                            onSaveEditedDose = {},
                            onDeleteEditedDose = {},
                            onOpenAnalytics = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("Due now").assertIsDisplayed()
        compose.onNodeWithText("Next in 7 days").assertDoesNotExist()
    }

    @Test
    fun substancesDayMajorRetainsEveningMealCalloutAt130PercentFontScale(): Unit = runBlocking {
        ModelClock.formats = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 5)
        val meal1915 = day.atTime(19, 15).atZone(zone).toEpochSecond()
        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "caf-d07",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(95.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "caf-d07-2",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(60.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(14, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(meals = listOf(meal1915)), Dispatchers.Unconfined)
        val snapshot = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val model = GoosePkVerticalWaterfallMath.buildDayModel(
            snapshot = snapshot,
            zone = zone,
            nowEpochSec = day.atTime(18, 0).atZone(zone).toEpochSecond(),
        )

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    LazyColumn(Modifier.fillMaxSize()) {
                        item {
                            SubstancesDayMajor(
                                loading = false,
                                model = model,
                                snapshot = snapshot,
                                selectedIds = emptySet(),
                                onToggle = {},
                                holder = GooseWaterfallStateHolder(),
                                zone = zone,
                                nextScheduled = null,
                                showEstimateDetails = false,
                                onToggleEstimateDetails = {},
                                onOpenDose = null,
                            )
                        }
                    }
                }
            }
        }

        compose.onNodeWithText("CAFFEINE AT BEDTIME").assertExists()
        compose.onNodeWithTag("pk_waterfall").assertExists()
        val waterfallBounds = compose.onNodeWithTag("pk_waterfall").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected pk_waterfall height >= 450.dp so SpectralField and waterfall are not crushed, was ${waterfallBounds.bottom - waterfallBounds.top}",
            waterfallBounds.bottom - waterfallBounds.top >= 450.dp,
        )
        compose.onNodeWithText("Meal 7:15\u00A0PM").assertExists()
    }

    @Test
    fun substancesDayMajorSeparatesEveningTheanineAndBedtimeCalloutsAt130PercentFontScale(): Unit = runBlocking {
        ModelClock.formats = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 5)
        val meals = listOf(
            day.atTime(7, 30).atZone(zone).toEpochSecond(),
            day.atTime(12, 45).atZone(zone).toEpochSecond(),
            day.atTime(19, 15).atZone(zone).toEpochSecond(),
        )
        val store = InMemoryBiohackStore()
        store.logDose(
            createDoseEventForSpec(
                id = "caf-am",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(120.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(8, 15).atZone(zone).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "caf-pm",
                spec = PkCompoundCatalog.CAFFEINE,
                quantity = DoseQuantity(110.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(16, 15).atZone(zone).toEpochSecond(),
            ),
        )
        store.logDose(
            createDoseEventForSpec(
                id = "theanine-pm",
                spec = PkCompoundCatalog.L_THEANINE,
                quantity = DoseQuantity(200.0, DoseUnit.MG),
                takenAtEpochSec = day.atTime(21, 30).atZone(zone).toEpochSecond(),
            ),
        )
        val loader = PkSnapshotLoader(store, StubTelemetry(meals = meals), Dispatchers.Unconfined)
        val snapshot = loader.load24hSnapshot(day, zone, stepSec = 900L)
        val model = GoosePkVerticalWaterfallMath.buildDayModel(
            snapshot = snapshot,
            zone = zone,
            nowEpochSec = day.atTime(12, 0).atZone(zone).toEpochSecond(),
        )

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    LazyColumn(Modifier.fillMaxSize()) {
                        item {
                            SubstancesDayMajor(
                                loading = false,
                                model = model,
                                snapshot = snapshot,
                                selectedIds = emptySet(),
                                onToggle = {},
                                holder = GooseWaterfallStateHolder(),
                                zone = zone,
                                nextScheduled = null,
                                showEstimateDetails = false,
                                onToggleEstimateDetails = {},
                                onOpenDose = {},
                            )
                        }
                    }
                }
            }
        }

        val theaninePeakBounds = compose.onNode(
            hasText("peak 10:15\u00A0PM", substring = true) and hasAnyAncestor(hasTestTag("pk_waterfall")),
            useUnmergedTree = true,
        ).getUnclippedBoundsInRoot()
        val bedtimeBounds = compose.onNode(
            hasText("Bedtime 11:00\u00A0PM", substring = true) and hasAnyAncestor(hasTestTag("pk_waterfall")),
            useUnmergedTree = true,
        ).getUnclippedBoundsInRoot()
        assertTrue(
            "Expected L-Theanine peak bottom (${theaninePeakBounds.bottom}) <= Bedtime top (${bedtimeBounds.top})",
            theaninePeakBounds.bottom <= bedtimeBounds.top,
        )
    }
}
