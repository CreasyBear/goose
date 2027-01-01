package com.noop.ui

import android.annotation.SuppressLint
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.BiologicalDayWindow
import com.noop.domain.logicalDay
import com.noop.ui.presenter.GooseIntakeGateway

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.NoopApplication
import com.noop.ProcessSampleSession
import com.noop.TestBleApplication
import com.noop.analytics.WorkoutSport
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkPendingScheduleItem
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.core.ActivitySuggestions
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.data.JournalStore
import com.noop.domain.logicalDayNow
import com.noop.prefs.NoopPrefs
import com.noop.readmodel.FoodCaptureRequest
import com.noop.ui.biohack.DoseWriteOwner
import com.noop.ui.biohack.DoseWriteState
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.JournalFailureKind
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.SubstancesUndoFooter
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.deleteDose
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.field.PkFieldMilestone
import com.noop.ui.designsystem.field.PkMilestoneKind
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.TodayUiModel
import com.noop.ui.presenter.isBlockedInSample
import com.noop.ui.presenter.rememberTimeline36hPresenter
import com.noop.ui.presenter.rememberTodayPresenter
import com.noop.ui.presenter.resolveTodayHeroScrubFocus
import com.noop.ui.biohack.MarkerLibraryRoute
import com.noop.ui.strain.guardManualWorkoutMutation
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.GooseTodayScreen
import com.noop.ui.instruments.Timeline36hScreen
import com.noop.ui.today.TodayAnswer
import com.noop.ui.today.TodayReads
import com.noop.ui.today.TodayDoseWriteController
import com.noop.ui.today.TodayDoseWriteOutcome
import com.noop.ui.today.TodayDoseWriteState
import com.noop.ui.today.loadCircadian36hWindow
import com.noop.ui.twin.POND_WORLD_STATE_KEY
import com.noop.ui.twin.readPondUnlockInputsBlocking
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Deterministic regression tests for Cold-Eval R1 repair items:
 * P0-1..P0-4, P1-3, P1-4, P1-5, P1-11, and P1-12.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [34],
    application = TestBleApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-xhdpi",
)
class SampleModeRegressionTest {
    @get:org.junit.Rule val sessionClock = com.noop.domain.SessionClockRule()
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    @get:Rule val viewModels = com.noop.ui.ViewModelStoreRule()

    private lateinit var app: NoopApplication

    @Before
    fun setUp() {
        com.noop.biohack.FakeCoreBiohackSeam.install()
        app = RuntimeEnvironment.getApplication() as NoopApplication
    }

    @After
    fun tearDown() {
        FoodAdapter.resetForTest()
        runBlocking {
            val admission = NoopApplication.writerAdmissionOrNull(app)
            if (admission?.isSampleMode == true) {
                admission.exitSampleMode()
            }
            runCatching { Shadows.shadowOf(Looper.getMainLooper()).idle() }
        }
    }

    @Test
    fun ephemeralTodayNeverFillsMissingFixtureAnswersFromLiveStores() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.of("Australia/Perth")
        val day = LocalDate.of(2026, 5, 10)
        admission.enterSampleMode(day)
        val reading = com.noop.domain.ReadContext(day.atTime(14, 0).atZone(zone).toInstant(), zone, isSample = true)
        for (date in listOf(day, day.minusDays(1))) {
            val reads = TodayReads.readForSource(app, date, date == day, reading) {
                error("Ephemeral Sample requested store-backed Today answers")
            }
            assertEquals(date, reads.date)
            assertNull(requireNotNull(reads.stress.value).mean)
            assertEquals(TodayAnswer.Failed, reads.checkIn)
            assertEquals(TodayAnswer.Failed, reads.ranges)
            assertEquals(TodayAnswer.Failed, reads.week)
            if (date == day) assertEquals(TodayAnswer.Known(null), reads.pastDoses)
            else assertEquals(TodayAnswer.Failed, reads.pastDoses)
        }
    }

    @Test
    fun todayDiscardsAStoreReadAfterASampleRoundTrip() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.of("Australia/Perth")
        val day = LocalDate.of(2026, 5, 10)
        val reading = com.noop.domain.ReadContext(day.atTime(14, 0).atZone(zone).toInstant(), zone)
        val initial = TodayReads.readForSource(app, day, true, reading) { TodayReads(date = day) }
        assertEquals(day, initial.date)
        val late = TodayReads.readForSource(app, day, true, reading) {
            admission.enterSampleMode(day)
            admission.exitSampleMode()
            TodayReads(date = day)
        }
        assertNull(late.date)
        assertEquals(TodayAnswer.Loading, late.stress)
    }

    @Test
    fun p0_1_sampleCommitStagedIntakeRoutesToSessionAndReversesCleanly() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.of("Australia/Perth")
        val day = LocalDate.of(2026, 5, 1)
        val epochSec = day.atTime(10, 15).atZone(zone).toEpochSecond()
        admission.enterSampleMode(day)

        val liveBefore = BiohackStoreProvider.openOrShut(app).dosesForWindow(0L, 4_000_000_000L).size
        val caffeineSpec = requireNotNull(ClinicalCatalog.findByIdOrAlias("caffeine"))
        val commitReceipt = GooseIntakeGateway.commitStagedIntake(
            context = app,
            items = listOf(
                StagedIntakeItem.Dose(
                    key = "dose:caffeine",
                    compoundSpec = caffeineSpec,
                    label = "Espresso shot",
                    quantity = DoseQuantity(95.0, DoseUnit.MG),
                ),
                StagedIntakeItem.Food(
                    key = "food:oatmeal",
                    label = "Oatmeal bowl",
                    origin = "test",
                    quickKcal = 320.0,
                    quickProteinG = 12.0,
                    quickCarbsG = 52.0,
                    quickFatG = 6.0,
                ),
            ),
            epochSec = epochSec,
            mealSlot = "morning",
            zone = zone,
            namedStack = null,
        ).getOrThrow()

        assertEquals(1, commitReceipt.insertedDoseIds.size)
        assertEquals(1, commitReceipt.insertedFoodIds.size)

        val session = admission.sampleSession.value
        assertEquals(1, session.loggedDoses.size)
        assertEquals("caffeine", session.loggedDoses.first().compoundId)
        assertEquals(1, session.loggedFoods.size)
        assertEquals("morning", session.loggedFoods.first().mealSlot)

        // Live SQLite store must stay completely untouched.
        val liveAfter = BiohackStoreProvider.openOrShut(app).dosesForWindow(0L, 4_000_000_000L).size
        assertEquals(liveBefore, liveAfter)

        // Undo must reverse both sample dose and sample food.
        val undoOutcome = commitReceipt.undo(System.currentTimeMillis(), enforceWindow = false)
        assertTrue("Expected Undone outcome, got $undoOutcome", undoOutcome is IntakeUndoResult.Undone)
        assertTrue(admission.sampleSession.value.loggedDoses.isEmpty())
        assertTrue(admission.sampleSession.value.loggedFoods.isEmpty())
    }

    @Test
    fun sampleFoodFormUsesOnlyTheFixtureForHistoryAndSearch() = runBlocking {
        val day = LocalDate.of(2026, 5, 1)
        val zone = ZoneId.of("Australia/Perth")
        val generation = requireNotNull(NoopApplication.writerAdmissionOrNull(app)).enterSampleMode(day)
        val fixture = GooseSampleSandbox.fixtureFor(app, day, zone)
        val historyDays = JournalStore.loadFoodHistoryDays(app, day.toString(), 14L, sample = com.noop.ui.presenter.JournalPresenter.sampleSourceOrNull(app, day, fixture.zone))
        val yesterdayMeals = historyDays.single { it.day == "2026-04-30" }.meals
        assertEquals(3, yesterdayMeals.size)
        assertTrue(yesterdayMeals.flatMap { it.entries }.all { it.day == "2026-04-30" })
        val yogurt = fixture.sampleFoodRecents().single { it.first.id == "sample_oats_yogurt" }
        assertEquals(240.0, requireNotNull(yogurt.second), 0.0)
        assertEquals(380.0, yogurt.first.scaled(240.0).getValue("energy_kcal"), 0.0001)

        val calls = mutableListOf<String>()
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, _ -> calls.add(op); null }
        val request = FoodCaptureRequest(
            generation = generation,
            sessionId = "sample",
            sourceRevision = FoodAdapter.currentRevision(),
            nowSec = day.atStartOfDay(zone).toEpochSecond(),
            dayISO = day.toString(),
            zoneID = zone.id,
            entryId = null,
            consent = true,
            selectedEpochSec = null,
            query = "oats",
            stagedLineIds = emptyList(),
        )
        val captureRes = com.noop.ui.presenter.loadSampleFoodCapture(app, request)
        assertTrue(captureRes.toString(), captureRes is Result.Ok)
        val projected = (captureRes as Result.Ok).value
        assertEquals("sample", projected.source)
        assertFalse(projected.requiresConsent)
        assertEquals(listOf("sample_oats_yogurt"), projected.rankedIds)
        val oats = requireNotNull((projected.rankedIds as com.noop.readmodel.RankedFoodIds).itemAt(0))
        assertEquals(240.0, requireNotNull(projected.portionsG.single()), 0.0)
        assertEquals(380.0, oats.scaled(240.0).getValue("energy_kcal"), 0.0001)
        assertEquals(com.noop.core.CoreStoreError.Stale, com.noop.ui.presenter.loadSampleFoodCapture(
            app, request.copy(generation = generation - 1)).errorOrNull())
        assertTrue("Sample capture reached live core: $calls", calls.isEmpty())
    }

    @Test
    fun sampleUndoChecksTheSessionAndAllRowsBeforeRemovingEitherKind() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.of("Australia/Perth")
        val day = LocalDate.of(2026, 5, 1)
        val epoch = day.atTime(10, 15).atZone(zone).toEpochSecond()
        suspend fun log(kcal: Double = 320.0) = GooseIntakeGateway.commitStagedIntake(
            app, listOf(
                StagedIntakeItem.Dose("dose", ClinicalCatalog.CAFFEINE, "Coffee", DoseQuantity(95.0, DoseUnit.MG)),
                StagedIntakeItem.Food("meal", "Oats", quickKcal = kcal),
            ), epoch, "morning", zone, null,
        )
        admission.enterSampleMode(day)
        val empty = admission.sampleSession.value
        assertTrue(log(Double.NaN).isFailure)
        assertEquals(empty, admission.sampleSession.value)
        val old = log().getOrThrow()
        admission.exitSampleMode()
        admission.enterSampleMode(day)
        val first = log().getOrThrow()
        val before = admission.sampleSession.value
        assertEquals(1L, before.mutationRevision)
        assertEquals(old.insertedDoseIds, first.insertedDoseIds)
        assertEquals(old.insertedFoodIds, first.insertedFoodIds)
        val stale = old.undo(enforceWindow = false)
        assertTrue(stale is IntakeUndoResult.Failed && stale.isChangedSince)
        assertEquals(before, admission.sampleSession.value)

        val sibling = log().getOrThrow()
        val edited = before.loggedDoses.single().copy(note = "Changed")
        assertEquals(edited, admission.upsertSampleDose(edited))
        val afterEdit = admission.sampleSession.value
        val changed = first.undo(enforceWindow = false)
        assertTrue(changed is IntakeUndoResult.Failed && changed.isChangedSince)
        assertEquals(afterEdit, admission.sampleSession.value)
        assertEquals(IntakeUndoResult.Undone(1, 1, 0), sibling.undo(enforceWindow = false))
        val remaining = admission.sampleSession.value
        assertEquals(afterEdit.mutationRevision + 1L, remaining.mutationRevision)
        assertEquals(listOf(edited), remaining.loggedDoses)
        assertEquals(before.loggedFoods, remaining.loggedFoods)
        assertEquals(IntakeUndoResult.AlreadyUndone, sibling.undo(enforceWindow = false))
        assertEquals(remaining, admission.sampleSession.value)
    }

    @Test
    fun p0_2_doseWriteOwnerDeleteAndRejectStayWithinSampleSession() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val day = LocalDate.of(2026, 5, 1)
        val zone = ZoneId.of("Australia/Perth")
        admission.enterSampleMode(day)

        val sampleDose = requireNotNull(
            admission.logSampleDose(
                compoundId = "caffeine",
                label = "Matcha",
                amountMg = 70.0,
                takenAtEpochSec = day.atTime(9, 0).atZone(zone).toEpochSecond(),
            ),
        )
        val liveBefore = BiohackStoreProvider.openOrShut(app).dosesForWindow(0L, 4_000_000_000L).size
        val owner = DoseWriteOwner()
        var receipt: UndoableCommitReceipt? = null

        owner.deleteDose(app, sampleDose.id, day.toString()) { receipt = it }
        assertNotNull(receipt)
        assertTrue(admission.sampleSession.value.loggedDoses.isEmpty())

        val restored = requireNotNull(receipt).undo(System.currentTimeMillis(), enforceWindow = false)
        assertTrue(restored is IntakeUndoResult.Undone)
        assertEquals(1, admission.sampleSession.value.loggedDoses.size)
        assertEquals(liveBefore, BiohackStoreProvider.openOrShut(app).dosesForWindow(0L, 4_000_000_000L).size)

        owner.rejectReadOnlySample("Sample Mode is read-only for custom schedules.")
        val failed = owner.state.value as? DoseWriteState.Failed
        assertNotNull(failed)
        assertEquals(JournalFailureKind.Rejected, failed?.kind)
    }

    @Test
    fun p0_3_energyBalanceCopyMealEntriesInSampleModeUsesFixtureOnly() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.of("Australia/Perth")
        val day = LocalDate.of(2026, 5, 1)
        admission.enterSampleMode(day)

        val fixture = GooseSampleSandbox.fixtureFor(app, day, zone)
        val sourceEntry = fixture.days
            .flatMap { it.foodDay.meals }
            .flatMap { it.entries }
            .first()
        val targetDay = day.plusDays(1)

        val (copied, reconciled) = JournalStore.copyMealEntriesToDay(app, listOf(sourceEntry.id), targetDay.toString(), zone, sample = com.noop.ui.presenter.JournalPresenter.sampleSourceOrNull(app, day, fixture.zone))
        assertTrue("Expected Sample Mode meal copy to succeed in-memory", copied)
        assertTrue("Expected Sample Mode meal copy reconciliation flag true", reconciled)
        assertEquals(1, admission.sampleSession.value.loggedFoods.size)
        assertEquals(sourceEntry.name, admission.sampleSession.value.loggedFoods.first().name)

        // Unknown ID fails closed without live fallback.
        val (missingCopied, missingReconciled) = JournalStore.copyMealEntriesToDay(app, listOf("nonexistent-id"), targetDay.toString(), zone, sample = com.noop.ui.presenter.JournalPresenter.sampleSourceOrNull(app, day, fixture.zone))
        assertFalse(missingCopied)
        assertFalse(missingReconciled)
    }

    @Test
    fun p0_4_and_p1_5_manualWorkoutAndLiveWorkoutStartFailClosedInSampleMode() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        admission.enterSampleMode(LocalDate.of(2026, 5, 1))

        var persistedLive = false
        val outcome = guardManualWorkoutMutation(app) {
            persistedLive = true
            ActivitySuggestions.Outcome.Saved
        }
        assertEquals(ActivitySuggestions.Outcome.NotSaved, outcome)
        assertFalse("ManualWorkoutSheet guard must never run live persistence in Sample Mode", persistedLive)

        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]
        vm.sampleSandbox.enter(LocalDate.of(2026, 5, 1))
        vm.startWorkoutImpl(WorkoutSport.all.first(), gpsEnabled = false, targetZone = null)
        assertNull("AppViewModel.startWorkoutImpl must abort cleanly when Sample Mode is active", vm.activeWorkout.value)
    }

    @Test
    fun p1_3_zero230LocalTimeLogicalDayAgreesAcrossAllDomains() {
        val perth = ZoneId.of("Australia/Perth")
        val preRollover = ZonedDateTime.of(2026, 5, 2, 2, 30, 0, 0, perth)
        val postRollover = ZonedDateTime.of(2026, 5, 2, 4, 30, 0, 0, perth)
        val dMinusOne = LocalDate.of(2026, 5, 1)
        val civilDay = LocalDate.of(2026, 5, 2)

        assertEquals(dMinusOne, logicalDay(preRollover))
        assertEquals(civilDay, logicalDay(postRollover))
        val preWin = stressLocalDayWindowContaining(preRollover.toEpochSecond(), perth)
        val postWin = stressLocalDayWindowContaining(postRollover.toEpochSecond(), perth)
        assertEquals(dMinusOne, preWin.day)
        assertEquals(civilDay, postWin.day)
        assertTrue(preRollover.toEpochSecond() in preWin.fromEpochSecond..preWin.toEpochSecondInclusive)
        assertTrue(postRollover.toEpochSecond() in postWin.fromEpochSecond..postWin.toEpochSecondInclusive)
        assertEquals(dMinusOne, com.noop.domain.logicalDay(java.time.Instant.ofEpochSecond(preRollover.toEpochSecond()).atZone(perth)))
        assertFalse(dMinusOne.isBefore(logicalDay(preRollover)))
        assertEquals(logicalDayNow(), ProcessSampleSession().selectedDate)
    }

    @Test
    fun p1_4_sampleCircadian36hAnchorsToSelectedDate() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.of("Australia/Perth")
        val today = LocalDate.of(2026, 5, 10)
        val historical = today.minusDays(5)
        admission.enterSampleMode(today)

        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]
        val endSec = historical.plusDays(1).atStartOfDay(zone).toEpochSecond()
        val window = loadCircadian36hWindow(
            context = app,
            viewModel = vm,
            anchorEpochSec = endSec,
            isHistorical = true,
            zone = zone,
            selectedDate = historical,
        )
        assertEquals(endSec, window.measuredCutoffEpochSec)
        assertTrue(
            "Expected Sample circadian 36h window anchored to historical date to contain HR points",
            window.hrSamples.isNotEmpty(),
        )
        assertTrue(
            "All Sample circadian HR samples must belong to the historical selectedDate window",
            window.hrSamples.all { it.ts <= endSec },
        )
    }

    @Test
    fun p1_11_scrubbedDialResolvesEpochSecAndSnappedMilestoneFocus() {
        val zone = ZoneId.of("UTC")
        val window = BiologicalDayWindow.of(LocalDate.of(2026, 4, 29), zone)
        val targetSecond = 16 * 3_600 // 16:00 is half way from 04:00 to 04:00
        val targetEpoch = LocalDate.of(2026, 4, 29).atTime(16, 0).atZone(zone).toEpochSecond()
        val milestone = PkFieldMilestone(
            id = "m_noon",
            kind = PkMilestoneKind.CAFFEINE_PEAK,
            epochSec = targetEpoch,
            xFraction = 0.505f,
            label = "Peak",
        )
        val (scrubbedEpoch, focus) = resolveTodayHeroScrubFocus(
            scrubbedSecondOfDay = targetSecond,
            window = window,
            zone = zone,
            milestones = listOf(milestone),
        )
        assertEquals(targetEpoch, scrubbedEpoch)
        assertTrue(focus.active)
        assertEquals(0.5f, focus.xFraction, 0.001f)
        assertEquals(milestone, focus.snappedMilestone)

        val (clearedEpoch, clearedFocus) = resolveTodayHeroScrubFocus(null, window, zone, listOf(milestone))
        assertNull(clearedEpoch)
        assertFalse(clearedFocus.active)
        assertNull(clearedFocus.snappedMilestone)

        // 02:15 on the dial is the small hours at the *end* of this biological day, on the next calendar date. Counting
        // it from the window's start put it at 06:15 the same morning.
        val (lateEpoch, lateFocus) = resolveTodayHeroScrubFocus(2 * 3_600 + 15 * 60, window, zone)
        assertEquals(LocalDate.of(2026, 4, 30).atTime(2, 15).atZone(zone).toEpochSecond(), lateEpoch)
        assertEquals(22.25f / 24f, lateFocus.xFraction, 0.001f)
    }

    // Lint cannot resolve app types from unit-test sources, so it reads this remember as returning Unit (a false positive).
    @SuppressLint("RememberReturnType")
    @Test
    fun liveP1Hydration_sampleModeHydratesTodaySnapshotVitalsAndTileNavigation() {
        // The sample Today hydrates against "now": its 36h window, day profile and PK river all read the session clock.
        // Pinning the clock to a fixed hour of the present biological day makes the load the same size whatever hour
        // the suite runs at, so this no longer times out only in the afternoon.
        sessionClock.pin(LIVE_P1_PINNED_CLOCK())
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]
        val today = logicalDayNow()
        var latestModel: TodayUiModel? = null
        val opened = mutableListOf<GooseRoute>()

        compose.setContent {
            val router = androidx.compose.runtime.remember { GooseRouter() }
            GooseTheme {
                val (model, onEvent) = rememberTodayPresenter(
                    selectedDate = today, today = today, viewModel = vm, isSample = vm.sampleSandbox.isActive, router = router, choices = null,
                    push = { opened += it }, openDoses = {}, openFood = {}, openConcierge = {},
                )
                latestModel = model
                GooseTodayScreen(model = model, onEvent = onEvent, slots = rememberTodayScreenSlots(vm))
            }
        }
        compose.waitForIdle()

        // Enter Sample Mode from empty live state (simulating Onboarding -> Try Sample Data).
        runBlocking { admission.enterSampleMode(today) }
        compose.waitForIdle()
        try {
            // The secondary load hops back to Dispatchers.Main to publish its PK layer before it returns the stress
            // mean. `compose.waitUntil` only advances Compose frames, so under Robolectric's paused main looper that
            // hop sat queued until the 8 s timeout fired (the load itself takes well under 100 ms). Pumping the main
            // looper each poll services the hop, so the wait ends as soon as the data lands, at any hour.
            pumpMainUntil(timeoutMillis = 8_000L) {
                latestModel?.snapshot != null && latestModel?.reads?.date == today
            }
        } catch (t: Throwable) {
            throw AssertionError(
                "Timed out hydrating Sample Today: isSample=${vm.sampleSandbox.isActive}, " +
                    "read=${latestModel?.snapshot != null}, " +
                    "stress=${latestModel?.snapshot?.daytimeStressMean}, " +
                    "day=${latestModel?.day}",
                t,
            )
        }

        val hydrated = requireNotNull(latestModel)
        assertNotNull(hydrated.snapshot)
        assertNull("Base sample mode never fabricates a daytime stress mean", hydrated.snapshot?.daytimeStressMean)
        assertEquals(78.0, requireNotNull(hydrated.day?.charge), 0.1)
        assertEquals(64.0, requireNotNull(hydrated.day?.hrv), 0.1)
        assertEquals(468.0, requireNotNull(hydrated.day?.sleepMinutes), 0.1)
        // The day stores Effort on 0 to 100 (60), and the Strain row prints it as 0 to 21 (12.6), the one conversion
        // every surface uses. Fails if the sample stores the 0-21 number again, or if the conversion moves.
        assertEquals(60.0, requireNotNull(hydrated.day?.effort), 0.1)
        assertEquals(12.6, requireNotNull(com.noop.domain.GooseLogic.effortToWhoopStrain(hydrated.day?.effort)), 0.1)
        compose.onNodeWithTag("today.dial", useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasContentDescription("Recovery, 78 percent", substring = true), useUnmergedTree = true).assertExists()

        // The dial's figure and each row open their own page.
        compose.onNodeWithTag("today.vital.recovery").performClick()
        val ways = listOf("today.vital.sleep", "today.vital.strain", "today.vital.hrv", "today.row.stress")
        for (tag in ways) {
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(tag))
            // The row itself is pressed, which can stand inside the box that has the name.
            compose.onNode(hasClickAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag)))).performSemanticsAction(SemanticsActions.OnClick)
        }
        compose.waitForIdle()
        assertEquals(
            listOf(GooseRoute.RecoveryDetail::class, GooseRoute.SleepNight::class, GooseRoute.StrainDetail::class, GooseRoute.MetricHistory::class, GooseRoute.Stress::class),
            opened.map { it::class },
        )
        assertEquals("Sleep opens on the page's own day", GooseRoute.SleepNight(today.toEpochDay()), opened[1])
    }

    @Test
    fun liveP0PondSqliteAndP0A_samplePondAndMonoToggleLeaveSqliteAndPrefsUntouched() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val day = LocalDate.of(2026, 5, 1)
        val initialMono = NoopPrefs.gooseTwinMono1Bit(app)
        val liveStore = BiohackStoreProvider.openOrShut(app)
        val beforePondRow = liveStore.readTwinStateJson(POND_WORLD_STATE_KEY)

        admission.enterSampleMode(day)
        val sampleStore = GooseSampleSandbox.fixtureFor(app, day, ZoneId.of("Australia/Perth")).biohackStore
        readPondUnlockInputsBlocking(app, sampleStore, day, emptyList(), ZoneId.of("Australia/Perth"))

        assertEquals(beforePondRow, liveStore.readTwinStateJson(POND_WORLD_STATE_KEY))
        assertNotNull(admission.readSampleTwinStateJson(POND_WORLD_STATE_KEY))
        assertEquals(initialMono, NoopPrefs.gooseTwinMono1Bit(app))
    }

    @Test
    fun p0BAndP1R2_2_sampleProvenanceAndTodayDueStayIsolated() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val day = LocalDate.of(2026, 5, 1)
        val zone = ZoneId.of("Australia/Perth")
        admission.enterSampleMode(day)

        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]

        assertTrue(GooseRoute.BloodworkVault().isBlockedInSample())
        val prov = GooseIntakeGateway.readLocalHistoryProvenance(app, vm, emptyList())
        assertFalse(prov.hasLocalHistory)
        assertFalse(prov.isImported)

        compose.setContent {
            GooseTheme {
                androidx.compose.foundation.layout.Column {
                    Box(Modifier.size(412.dp, 400.dp)) {
                        MarkerLibraryRoute(viewModel = vm, selectedDate = day, onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        val liveDosesBefore = BiohackStoreProvider.openOrShut(app).dosesForWindow(0L, 4_000_000_000L).size
        val item = PkPendingScheduleItem(
            phase = com.noop.core.CoreBiohack.DueSlotPhase.DUE,
            scheduleId = "sched_sample_due",
            slotKey = "sched_sample_due:$day",
            compoundId = "caffeine",
            compoundName = "Caffeine",
            doseQuantity = DoseQuantity(100.0, DoseUnit.MG),
            scheduledEpochSec = day.atTime(8, 30).atZone(zone).toEpochSecond(),
            stepIndex = 0,
            stepLabel = "AM",
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
            halfLifeHours = 5.0,
        )
        val dummyStore = InMemoryBiohackStore(emitMutationSignal = false)
        val confirmOutcome = TodayDoseWriteController.confirmScheduleItem(
            state = TodayDoseWriteState(),
            item = item,
            streamStickySlotKey = null,
            store = dummyStore,
            nowEpochSec = item.scheduledEpochSec,
            writerAdmission = admission,
        )
        assertTrue(confirmOutcome is TodayDoseWriteOutcome.Confirmed)
        assertEquals(1, admission.sampleSession.value.loggedDoses.size)
        assertEquals(liveDosesBefore, BiohackStoreProvider.openOrShut(app).dosesForWindow(0L, 4_000_000_000L).size)

        val undoOutcome = TodayDoseWriteController.undoReceipt(
            state = confirmOutcome.state,
            undoLogged = listOf(item),
            undoSkipped = null,
            store = dummyStore,
            writerAdmission = admission,
        )
        assertTrue(undoOutcome is TodayDoseWriteOutcome.Confirmed)
        assertEquals(0, admission.sampleSession.value.loggedDoses.size)
    }

    @Test
    fun p1R2_2_sampleDoseCommitAndUndoToastClickRevertsSampleCount() {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val zone = ZoneId.of("Australia/Perth")
        val day = LocalDate.of(2026, 5, 1)
        val epochSec = day.atTime(10, 15).atZone(zone).toEpochSecond()
        runBlocking { admission.enterSampleMode(day) }

        val baselineCount = GooseSampleSandbox.fixtureFor(app, day, zone).biohackStore
            .dosesForWindow(0L, 4_000_000_000L).size
        val caffeineSpec = requireNotNull(ClinicalCatalog.findByIdOrAlias("caffeine"))
        val receipt = runBlocking {
            GooseIntakeGateway.commitStagedIntake(
                context = app,
                items = listOf(
                    StagedIntakeItem.Dose(
                        key = "dose:caffeine",
                        compoundSpec = caffeineSpec,
                        label = "Caffeine",
                        quantity = DoseQuantity(80.0, DoseUnit.MG),
                    ),
                ),
                epochSec = epochSec,
                mealSlot = null,
                zone = zone,
                namedStack = null,
            ).getOrThrow()
        }
        assertEquals(
            baselineCount + 1,
            GooseSampleSandbox.fixtureFor(app, day, zone).biohackStore.dosesForWindow(0L, 4_000_000_000L).size,
        )

        var undone = false
        compose.setContent {
            GooseTheme {
                SubstancesUndoFooter(
                    receipt = receipt,
                    onUndone = { undone = true },
                    onExpired = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("undo_toast_action", useUnmergedTree = true).performClick()
        compose.waitUntil(timeoutMillis = 3_000L) { undone }
        assertEquals(
            baselineCount,
            GooseSampleSandbox.fixtureFor(app, day, zone).biohackStore.dosesForWindow(0L, 4_000_000_000L).size,
        )
    }

    @Test
    fun liveVisual36h_singleLineHeaderSingleChipAndSampleCarryoverCurve() {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val today = logicalDayNow()
        runBlocking { admission.enterSampleMode(today) }
        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]
        var latestPkCount = 0

        compose.setContent {
            GooseTheme {
                val (model, onEvent) = rememberTimeline36hPresenter(
                    selectedDate = today,
                    viewModel = vm,
                    isSample = true,
                    onClose = {},
                    onOpenTrends = {},
                    onOpenMetric = { _, _ -> },
                    onOpenRrOscilloscope = {},
                    onOpenStrapHub = {},
                )
                latestPkCount = model.model?.pkTrajectories?.size ?: 0
                Timeline36hScreen(model = model, onEvent = onEvent)
            }
        }
        compose.waitUntil(timeoutMillis = 6_000L) { latestPkCount > 0 }
        assertNull("Sample 36h header must not leak offline imported provenance note",
            runCatching { compose.onNodeWithText("Offline · imported").fetchSemanticsNode() }.getOrNull())
        val titleBounds = compose.onNodeWithContentDescription("36h Timeline", useUnmergedTree = true)
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Expected single-line 36h Timeline title height <= 44.dp, got ${titleBounds.bottom - titleBounds.top}",
            (titleBounds.bottom - titleBounds.top).value <= 44f,
        )
    }

    /** Polls [condition], idling the main looper (cross-thread `Dispatchers.Main` posts) and Compose between polls. */
    private fun pumpMainUntil(timeoutMillis: Long, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (true) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
            if (condition()) return
            if (System.nanoTime() > deadline) error("Condition not met in $timeoutMillis ms")
            Thread.sleep(16L)
        }
    }

    private companion object {
        /** 09:30 local on the present biological day: early enough that the day's sample load is small and fixed. */
        val LIVE_P1_PINNED_CLOCK: () -> Instant = {
            val zone = ZoneId.systemDefault()
            com.noop.domain.logicalDay(java.time.ZonedDateTime.now(zone)).atTime(9, 30).atZone(zone).toInstant()
        }
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}

// The sample supplies totals and grams per serving. CoreFood.Item scales nutrients per 100 g.
private fun com.noop.ui.today.SampleDayFixture.sampleFoodRecents() =
    days.flatMap { it.foodDay.meals }.flatMap { it.entries }.sortedByDescending { it.loggedAt }
        .distinctBy { it.foodId }.mapNotNull { entry ->
            val grams = entry.grams?.takeIf { it > 0 } ?: return@mapNotNull null
            val id = entry.foodId ?: return@mapNotNull null
            val per100g = entry.per100g ?: entry.totals.mapValues { it.value * 100 / grams }
            com.noop.core.CoreFood.itemJson(id, entry.origin, entry.name, entry.brand,
                grams, entry.portionLabel, per100g, null) to grams
        }
