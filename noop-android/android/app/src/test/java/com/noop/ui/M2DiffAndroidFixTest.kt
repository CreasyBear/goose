package com.noop.ui

import com.noop.biohack.BiologicalDayWindow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.ble.redactStrapLogPii
import com.noop.concierge.ConciergeActionCard
import com.noop.concierge.ConciergeCardExecutor
import com.noop.concierge.ConciergeCommand
import com.noop.concierge.ConciergeCommitResult
import com.noop.concierge.ConciergeCommitSink
import com.noop.concierge.ConciergeConfidence
import com.noop.concierge.ConciergePhoneAlarmWriteResult
import com.noop.concierge.ConciergeProvenance
import com.noop.concierge.MealCardItem
import com.noop.core.CoreRead
import com.noop.core.CoreUserInputs
import com.noop.data.JournalStore
import com.noop.data.ToolsAndMoreStore.loadExperimentsDayOffMain
import com.noop.data.ToolsAndMoreStore.saveCheckInDraft
import com.noop.food.FoodDataPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.readmodel.CheckInStored
import com.noop.readmodel.FoodCaptureState
import com.noop.readmodel.FoodSettingsState
import com.noop.ui.capture.GooseCaptureDeck
import com.noop.ui.designsystem.GoosePlot
import com.noop.ui.designsystem.GooseShapes
import com.noop.ui.designsystem.GooseSheet
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.SheetSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.rememberPlotSyncCursor
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.DateScope
import com.noop.ui.presenter.GooseModal
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.isBlockedInSample
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.TodayTimeStreamEngine
import com.noop.ui.capture.resolveCaptureTimeState
import com.noop.ui.twin.GoosePiezoPatch
import com.noop.ui.twin.GoosePiezoSynth
import com.noop.ui.twin.PiezoSynthParams
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [34],
    application = TestBleApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-xhdpi",
)
class M2DiffAndroidFixTest {

    @org.junit.Before fun installFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.install() }
    @org.junit.After fun tearDownFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.uninstall() }
    @get:Rule val compose = createComposeRule()

    private lateinit var app: NoopApplication

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as NoopApplication
    }

    @After
    fun tearDown() = runBlocking {
        val admission = NoopApplication.writerAdmissionOrNull(app)
        if (admission?.isSampleMode == true) {
            admission.exitSampleMode()
        }
    }

    @Test
    fun p0_1_redactStrapLogPiiStripsMacAndSerialBeforeCrashLogModal() {
        val raw = "Crash at strap AA:BB:CC:DD:EE:FF device WHP-98765432 user owner@example.com"
        val redacted = redactStrapLogPii(raw)
        assertFalse(redacted.contains("AA:BB:CC:DD:EE:FF"))
        val modal = GooseModal.CrashLog(trace = redacted)
        assertEquals(redacted, modal.trace)
    }

    @Test
    fun p0_2_foodBarcodeAndCoachRespectSampleSandbox() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val day = LocalDate.of(2026, 4, 2)
        val prefs = FoodDataPrefs(app)
        prefs.mode = FoodDataPrefs.ONLINE
        prefs.unknownBarcodesOnline = true
        admission.enterSampleMode(day)

        // In Sample Mode, FoodDataPrefs forces local-only NONE and disables online barcode lookups.
        assertEquals(FoodDataPrefs.NONE, prefs.mode)
        assertFalse(prefs.unknownBarcodesOnline)
        val settingsProj = prefs.toFoodSettingsProjection(1L, 1L, day.toString(), "UTC")
        assertEquals("sample", settingsProj.source)
        assertFalse(settingsProj.consent)
        assertFalse(settingsProj.online)

        val settingsState = FoodSettingsState(
            generation = settingsProj.generation,
            sourceRevision = settingsProj.sourceRevision,
            dayISO = settingsProj.dayISO,
            zoneID = settingsProj.zoneID,
            source = settingsProj.source,
            missingReasons = settingsProj.missingReasons,
            consent = settingsProj.consent,
            metric = settingsProj.metric,
            revision = settingsProj.revision,
            packCounts = settingsProj.packCounts,
            countries = settingsProj.countries,
            pinnedNutrients = settingsProj.pinnedNutrients,
            online = settingsProj.online,
            estimates = settingsProj.estimates,
            writeBack = settingsProj.writeBack,
        )
        val captureState = FoodCaptureState(
            generation = 1L,
            sourceRevision = 1L,
            dayISO = day.toString(),
            zoneID = "UTC",
            source = "sample",
            missingReasons = listOf("sample_read_only"),
            draftId = "sample-draft",
            barcode = "4008400404127",
            requiresConsent = false,
            canSubmit = false,
            rankedIds = listOf("sample_oats_yogurt"),
            portionsG = listOf(240.0),
            sources = listOf("sample"),
            warnings = emptyList(),
        )
        compose.setContent {
            GooseTheme {
                Column {
                    FoodSettingsPage(state = settingsState, send = {})
                    FoodCapturePage(state = captureState, send = {})
                }
            }
        }
        compose.onNodeWithText(
            "Sample Mode: preferences and imports are read-only so your personal store is never modified.",
        ).assertIsDisplayed()
        compose.onNodeWithText("Online nutrition consent").assertIsDisplayed()
    }

    @Test
    fun p0_3_conciergeExecutorBlocksCommitInSampleMode() = runBlocking {
        var writeCount = 0
        val dummySink = object : ConciergeCommitSink {
            override suspend fun logFoodCart(
                lines: List<com.noop.concierge.ConciergeCartWriteLine>,
                atEpochSec: Long,
                mealSlot: String?,
                fallbackOrigin: String,
                photoId: String?,
            ): Int {
                writeCount++; return 1
            }

            override suspend fun logFoodQuick(
                name: String,
                kcal: Double,
                proteinG: Double?,
                carbsG: Double?,
                fatG: Double?,
                atEpochSec: Long,
                mealSlot: String?,
                origin: String,
                photoId: String?,
            ): Int {
                writeCount++; return 1
            }

            override suspend fun saveCheckIn(
                dayKey: String,
                proposals: List<com.noop.biohack.JournalProposal>,
                caffeineDoses: List<com.noop.biohack.CaffeineDoseProposal>,
                mealTiming: com.noop.biohack.MealTimingProposal?,
                dailyNoteText: String?,
                saveDailyNote: Boolean,
                provenanceTag: String,
                formId: String,
            ): CheckInStored {
                writeCount++; return CheckInStored(1)
            }

            override suspend fun setMood(dayKey: String, score: Double) { writeCount++ }

            override suspend fun applyPhoneAlarm(command: ConciergeCommand.SetPhoneAlarm): ConciergePhoneAlarmWriteResult {
                writeCount++; return ConciergePhoneAlarmWriteResult(true, false, "")
            }

            override suspend fun applyRestMode(command: ConciergeCommand.SetRestMode): Boolean { writeCount++; return true }

            override suspend fun applyTravelMode(command: ConciergeCommand.SetTravelMode): Boolean { writeCount++; return true }

            override suspend fun removeQueuedPhoto(jobId: String) {}

            override fun noteDataChanged() {}
        }
        val executor = ConciergeCardExecutor(sink = dummySink, sampleModeBlocked = { true })
        val card = ConciergeActionCard.MealCard(
            cardId = "c1",
            dayKey = "2026-04-02",
            createdAtEpochMs = 1775116800000L,
            rawInput = "Eggs",
            provenance = ConciergeProvenance.TEXT_PARSED,
            confidence = ConciergeConfidence.HIGH,
            confirmed = true,
            items = listOf(
                MealCardItem(
                    foodId = "f1",
                    name = "Eggs",
                    grams = 150.0,
                    kcal = 210.0,
                    proteinG = 18.0,
                    carbsG = 1.0,
                    fatG = 15.0,
                    origin = "quick",
                    estimated = false,
                ),
            ),
            loggedAtEpochSec = 1775116800L,
            totalKcal = 210.0,
            proteinG = 18.0,
            carbsG = 1.0,
            fatG = 15.0,
        )
        val result = executor.commit(card)
        assertTrue(result is ConciergeCommitResult.Failed)
        assertEquals(0, writeCount)
    }

    @Test
    fun p0_4_and_p0_5_dietPlanAndJournalDraftIsolatedInSample() = runBlocking {
        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val day = LocalDate.of(2026, 4, 2)
        admission.enterSampleMode(day)

        val fixture = GooseSampleSandbox.fixtureFor(app, day, ZoneOffset.UTC)
        val snap = JournalStore.loadDietPlanData(app, day.toString(), ZoneOffset.UTC, sample = com.noop.ui.presenter.JournalPresenter.sampleSourceOrNull(app, day, fixture.zone))
        assertNotNull(snap)
        assertEquals(day.toString(), snap.dayKey)
        assertEquals(FoodDataPrefs.NONE, snap.foodDataMode)

        val draftResult = saveCheckInDraft(
            context = app,
            store = CoreUserInputs(app),
            dayKey = day.toString(),
            confirmedProposals = emptyList(),
            caffeineDoses = emptyList(),
            mealTiming = null,
            dailyNoteText = "Sample note",
            saveDailyNote = true,
            metabolicMutex = Mutex(),
            zone = ZoneOffset.UTC,
        )
        assertTrue(draftResult.isFailure)
    }

    @Test
    fun p0_6_recoverySampleDayUsesSolidCharge78NeverCalibrating() {
        val day = CoreRead.Day(
            day = "2026-04-02",
            charge = 78.0,
            effort = 11.4,
            rest = 84.0,
            sleepMinutes = 456.0,
            deepMinutes = 98.0,
            remMinutes = 104.0,
            lightMinutes = 254.0,
            efficiency = 91.0,
            restingHr = 53,
            hrv = 65.0,
            respRate = 14.3,
            spo2 = 97.5,
            skinTempDev = -0.1,
            steps = 8400,
            heroSource = listOf("sample-goose-01"),
            chargeConfidence = "solid",
            chargeBaselineNights = 14,
            sleepSettled = true,
        )
        val reduced = RecoveryStateReducer.reduce(
            loading = false,
            day = day,
            drivers = null,
            provenance = null,
            temp = TemperatureUnit.CELSIUS,
        )
        assertTrue("Expected RecoveryUiState.Scored, got $reduced", reduced is RecoveryUiState.Scored)
        val scored = reduced as RecoveryUiState.Scored
        assertEquals(78.0, scored.score, 0.01)
    }

    @Test
    fun p0_7_and_p0_8_p0_9_p0_10_sampleRoutesAndLoadersIsolated() = runBlocking {
        assertTrue(GooseRoute.BloodworkVault().isBlockedInSample())
        assertTrue(GooseRoute.BiohackLab.isBlockedInSample())
        assertTrue(GooseRoute.Healthspan.isBlockedInSample())
        assertTrue(GooseRoute.LiveHrStress.isBlockedInSample())

        val admission = requireNotNull(NoopApplication.writerAdmissionOrNull(app))
        val day = LocalDate.of(2026, 4, 2)
        admission.enterSampleMode(day)

        val lab = loadExperimentsDayOffMain(app, day, ZoneOffset.UTC, Mutex())
        assertNotNull(lab)
    }

    @Test
    fun p1_3_piezoPrimaryPlayPhaseBeatSynthesizesTone() {
        val pcmPrimary = GoosePiezoSynth.synthesizePcm16(
            GoosePiezoPatch.CRANK_CLICK,
            PiezoSynthParams(
                durationMs = 15,
                fStartHz = 920f,
                fPeakHz = 1240f,
                fEndHz = 680f,
                peakFrac = 0.20f,
                dutyCycle = 0.42f,
                formantMix = 0.14f,
                peakGain = 0.22f,
            ),
        )
        assertTrue("Primary R-R beat PCM must contain non-zero samples", pcmPrimary.any { it != 0.toShort() })
    }

    @Test
    fun p1_4_anAfternoonDoseRaisesCutoffMgAndPinCursorRetainsRelease() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 4, 2)
        val winStart = BiologicalDayWindow.of(day, zone).startEpochSec
        val bedtime = day.atTime(22, 30).atZone(zone).toEpochSecond()
        val morningCaff = PkDoseInput(
            id = "base-caff",
            compoundId = ClinicalCatalog.CAFFEINE.id,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
        )
        val afternoonCaff = PkDoseInput(
            id = "afternoon-caff",
            compoundId = ClinicalCatalog.CAFFEINE.id,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(15, 0).atZone(zone).toEpochSecond(),
        )
        // A second logged dose in the afternoon is still on board at bedtime; the morning one alone is not as much.
        val baseMg = TodayTimeStreamEngine.evaluateCaffeineAtEpochMg(listOf(morningCaff), emptyList(), bedtime, ClinicalCatalog.CAFFEINE)
        val bothMg = TodayTimeStreamEngine.evaluateCaffeineAtEpochMg(listOf(morningCaff, afternoonCaff), emptyList(), bedtime, ClinicalCatalog.CAFFEINE)
        assertTrue("an afternoon dose must raise the bedtime concentration ($bothMg > $baseMg)", bothMg > baseMg)

        var lastScrub: Long? = null
        compose.setContent {
            GooseTheme {
                val syncCursor = rememberPlotSyncCursor(null)
                GoosePlot(
                    model = PlotSpec(
                        mode = PlotSpec.Mode.Line,
                        domain = winStart * 1000L..(winStart + 86_400L) * 1000L,
                        lanes = listOf(
                            PlotSpec.Lane(
                                id = "caff",
                                signal = Signal.Strain,
                                samples = listOf(
                                    PlotSpec.Sample(winStart * 1000L, 10.0),
                                    PlotSpec.Sample((winStart + 86_400L) * 1000L, 2.0),
                                ),
                            ),
                        ),
                        cursor = null,
                        spoken = "36h timeline plot",
                        pinCursorOnRelease = true,
                    ),
                    twin = {},
                    syncCursor = syncCursor,
                ) { ev ->
                    lastScrub = (ev.command as? com.noop.ui.designsystem.Event.Command.Scrub)?.epochMs
                }
            }
        }
        compose.onRoot().performTouchInput { swipeRight() }
        compose.waitForIdle()
        assertNotNull("pinCursorOnRelease=true must retain non-null cursor after release", lastScrub)
    }

    @Test
    fun p1_5_captureTakenWheel0230LogicalDayResolvesFollowingCalendarDay() {
        val day = LocalDate.of(2026, 4, 2)
        val picked = resolveCaptureTimeState(day, LocalTime.of(2, 30), ZoneOffset.UTC, logical = true)
        val resolved = Instant.ofEpochMilli(picked.resolvedInstant!!.toEpochMilli()).atZone(ZoneOffset.UTC).toLocalDate()
        assertEquals(day.plusDays(1), resolved)
    }

    @Test
    fun p1_7_modalsSupportPocketPondAndDatePicker() {
        val pondModal = GooseModal.PocketPond
        val pickerModal = GooseModal.DatePicker(scope = DateScope.Shared)
        assertTrue(pondModal === GooseModal.PocketPond)
        assertEquals(DateScope.Shared, pickerModal.scope)
    }

    @Test
    fun p1_8_captureActivityInSampleDisplaysSandboxNotice() {
        compose.setContent {
            GooseTheme {
                GooseCaptureDeck(
                    selectedDate = LocalDate.of(2026, 4, 2),
                    initialMode = CaptureMode.Activity,
                    isSample = true,
                    onDismiss = {},
                    onCommitted = {},
                )
            }
        }
        compose.onNodeWithText("Live workouts, past workouts, and naps require your own data").assertIsDisplayed()
    }

    @Test
    fun p1_9_visualCraftShapesUpdatedAndStatusStripRendersCleanly() {
        assertEquals(RoundedCornerShape(14.dp), GooseShapes.Control)
        assertEquals(RoundedCornerShape(18.dp), GooseShapes.VitalTile)
        compose.setContent {
            GooseTheme {
                Column {
                    GooseState(
                        StateSpec(
                            kind = StateSpec.Kind.StatusBanner,
                            message = "Camera permission needed",
                            status = StateSpec.Status.Warning,
                        ),
                        send = {},
                    )
                    GooseSheet(
                        model = SheetSpec(
                            kind = SheetSpec.Kind.Undo,
                            sessionId = "undo-1",
                            stackKeys = emptyList(),
                            dirty = false,
                            keyboardInset = 0.dp,
                            canCommit = false,
                            receiptId = "r1",
                            undoMessage = "Caffeine skipped",
                            undoLabel = "Undo",
                        ),
                        pane = {},
                        footer = {},
                        send = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Camera permission needed").assertIsDisplayed()
        compose.onNodeWithTag("undo_toast_banner").assertIsDisplayed()
        compose.onNodeWithTag("undo_toast_action").assertIsDisplayed()
    }
}
