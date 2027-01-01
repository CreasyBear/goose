package com.noop.ui.twin

import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.GooseSpacing

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.noop.biohack.AcwrBand
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.BlockBootstrapResult
import com.noop.biohack.CardiacDriftSeverity
import com.noop.biohack.DoseEvent
import com.noop.biohack.EffectDirection
import com.noop.biohack.EvidenceEntry
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ProtocolState
import com.noop.biohack.SailingSessionReport
import com.noop.biohack.StackCompound
import com.noop.biohack.StoredSailingSession
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GoosePondAtlasLut
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.PondBehaviorMode
import com.noop.biohack.twin.PondInspectorCard
import com.noop.biohack.twin.PondInspectorFocus
import com.noop.biohack.twin.PondLandmarkId
import com.noop.biohack.twin.PondLandmarkUnlockInputs
import com.noop.biohack.twin.PondSceneHit
import com.noop.biohack.twin.PondScenePoint
import com.noop.biohack.twin.PondSceneProjection
import com.noop.biohack.twin.PondTapTargetKind
import com.noop.biohack.twin.QuipPortal
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinRecoveryTier
import com.noop.biohack.twin.TwinTrialContext
import com.noop.biohack.twin.TwinWearStatus
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.LocalGooseReducedMotion
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Contract & regression suite for `RC-H12.2` Pocket Pond World (`GoosePondWorldOverlay`,
 * long-press hook in `GooseTwinDialAperture`, modal occlusion `0 fps` gate, off-Main unlock
 * projection, portal bus routing, and `C14`/`C16` source hygiene).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp")
class GoosePondWorldContractTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun clearPortalBus() {
        TwinPortalNavBus.consume()
    }

    private fun renderViewToBitmap(view: View): Bitmap {
        val w = view.width.coerceAtLeast(320)
        val h = view.height.coerceAtLeast(480)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        return bmp
    }

    private fun matchesArgb(pixel: Int, target: Color, tolerance: Int = 18): Boolean {
        val tr = (target.red * 255f).toInt()
        val tg = (target.green * 255f).toInt()
        val tb = (target.blue * 255f).toInt()
        return abs(android.graphics.Color.red(pixel) - tr) <= tolerance &&
            abs(android.graphics.Color.green(pixel) - tg) <= tolerance &&
            abs(android.graphics.Color.blue(pixel) - tb) <= tolerance
    }

    private fun sampleSnapshot(dateIso: String = "2026-12-02"): GooseTwinSignalSnapshot =
        GooseTwinSignalSnapshot(
            monotonicElapsedMs = 5_000L,
            wallEpochSec = 1_764_666_000L,
            civilDateIso = dateIso,
            localMinuteOfDay = 9 * 60 + 30,
            wearStatus = TwinWearStatus.SCORED,
            chargePct = 82.0,
            recoveryTier = TwinRecoveryTier.HIGH,
            hrvRmssdMs = 70.0,
            hrvBaseline7dMs = 65.0,
            restingHrBpm = 47,
            rhrBaseline7dBpm = 48.5,
            sleepMinutes = 455.0,
            caffeineActiveNowMg = 95.0,
        )

    @Test
    fun modalOcclusionFreezesTodayPortholeAtZeroFpsAndPreserves168dpKeyholeGeometry() {
        assertEquals(196, TWIN_DIAL_OUTER_DP)
        assertEquals(168, TWIN_PORTHOLE_DIAMETER_DP)
        assertEquals(96, STAGE_LOGICAL_PX)
        assertEquals(28, CHAR_LOGICAL_X)
        assertEquals(30, CHAR_LOGICAL_Y)

        // Exact keyhole foot coordinate bijection: (48 + (28+20), 12 + (30+35)) == (96, 77)
        val portholeFootX = (CHAR_LOGICAL_X + 20).toFloat()
        val portholeFootY = (CHAR_LOGICAL_Y + 35).toFloat()
        assertEquals(
            GoosePondWorldEngine.KEYHOLE_GOOSE_FOOT_X,
            GoosePondWorldEngine.portholeToPondX(portholeFootX),
            1e-5f,
        )
        assertEquals(
            GoosePondWorldEngine.KEYHOLE_GOOSE_FOOT_Y,
            GoosePondWorldEngine.portholeToPondY(portholeFootY),
            1e-5f,
        )
        assertEquals(GoosePondAtlasLut.KEYHOLE_SRC_X.toFloat(), GoosePondWorldEngine.KEYHOLE_LEFT, 1e-5f)
        assertEquals(GoosePondAtlasLut.KEYHOLE_SRC_Y.toFloat(), GoosePondWorldEngine.KEYHOLE_TOP, 1e-5f)

        // Occlusion gate freezes Today porthole when Pond modal is open
        assertTrue(
            shouldRunTwinTicker(
                lifecycleStarted = true,
                isHeroVisible = true,
                isScrolling = false,
                reducedMotion = false,
                loop = CoreLoopId.WADDLE,
                honkFramesLeft = 4,
                isModalOccluded = false,
            ),
        )
        assertFalse(
            "Today porthole ticker must freeze at 0 fps while occluded by Pond modal",
            shouldRunTwinTicker(
                lifecycleStarted = true,
                isHeroVisible = true,
                isScrolling = false,
                reducedMotion = false,
                loop = CoreLoopId.Z4_Z5_SPRINT,
                honkFramesLeft = 6,
                isModalOccluded = true,
            ),
        )
    }

    @Test
    fun pondWorldTickerHonorsResumedAndReducedMotionGatesAndTerminatesOnCancel() = runTest {
        assertTrue(shouldRunPondWorldTicker(lifecycleResumed = true, reducedMotion = false))
        assertFalse(shouldRunPondWorldTicker(lifecycleResumed = false, reducedMotion = false))
        assertFalse(shouldRunPondWorldTicker(lifecycleResumed = true, reducedMotion = true))

        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList())),
            snap,
        )
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed),
            initialLandmarks = landmarks,
        )
        val tickState = mutableIntStateOf(0)

        val job = launch {
            runPondWorldTickerLoop(
                holder = holder,
                snapshot = snap,
                plan = plan,
                vaultSeed = seed,
                tickState = tickState,
            )
        }
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("5.0 Hz loop must emit exactly 5 ticks over 1,000 ms", 5, tickState.intValue)
        assertEquals(5, holder.worldState.tick)

        // Dismissing modal cancels LaunchedEffect -> 0 further ticks
        job.cancel()
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(5, tickState.intValue)
        assertEquals(5, holder.worldState.tick)

        val interval = GoosePondWorldEngine.WORLD_TICK_PERIOD_MS
        val restarted = launch { runPondWorldTickerLoop(holder, snap, plan, seed, tickState) }
        advanceTimeBy(interval - 1)
        runCurrent()
        assertEquals(5, tickState.intValue)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(6, tickState.intValue)
        restarted.cancel()

        launch { runPondWorldTickerLoop(holder, snap, plan, seed, tickState, reducedMotion = true) }
        advanceTimeBy(interval * 10)
        runCurrent()
        assertEquals(6, tickState.intValue)
        assertEquals(6, holder.worldState.tick)
    }

    @Test
    @Config(sdk = [34])
    fun dialogWindowOptsOutOfSystemFitAndKeepsTransparentBars() {
        try {
            Robolectric.buildActivity(android.app.Activity::class.java).setup().use { controller ->
                val dialog = android.app.Dialog(controller.get())
                val window = requireNotNull(dialog.window)
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                applyPondWindowAttributes(window)
                val attrs = window.attributes
                assertEquals(-1, attrs.width)
                assertEquals(-1, attrs.height)
                assertEquals(0, attrs.fitInsetsTypes)
                assertEquals(android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS,
                    attrs.layoutInDisplayCutoutMode)
                assertEquals(0, attrs.flags and android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                assertEquals(android.graphics.Color.TRANSPARENT, window.statusBarColor)
                assertEquals(android.graphics.Color.TRANSPARENT, window.navigationBarColor)
                assertFalse(window.isNavigationBarContrastEnforced)
                assertFalse(window.isStatusBarContrastEnforced)
            }
        } finally {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun feedDispatchesOpenGroundEvenWhenGooseIsOnWaypoint() {
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList())), snap,
        )
        val state = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed).copy(gooseX = 96f, gooseY = 62f)
        val holder = PondWorldSessionHolder(state, landmarks)
        val feed = com.noop.biohack.twin.PondSceneHit.Ground(com.noop.biohack.twin.PondScenePoint(96f, 62f))
        val (outcome, _) = holder.handleSceneHit(feed, true, snap, plan)
        assertEquals(PondTapTargetKind.OPEN_WATER_OR_SHORE, outcome.targetKind)
        assertEquals(96f, outcome.state.targetX, 0f)
        assertEquals(62f, outcome.state.targetY, 0f)
        assertTrue(holder.showFeedCrumbs)
    }

    @Test
    fun offMainPondUnlockAssemblerProjectsAllSixHabitLandmarksAndWritesIdempotentEnvelope() {
        val store = InMemoryBiohackStore()
        val date = LocalDate.of(2026, 12, 2)
        val zone = ZoneOffset.UTC

        store.upsertStackCompound(
            StackCompound(
                id = "mag_glycinate",
                name = "Magnesium Glycinate",
                defaultDoseMg = 400.0,
                halfLifeHours = 12.0,
                timingLabel = "Evening",
                active = true,
            ),
        )
        store.upsertCompoundOverride(
            PkCompoundOverride(
                compoundId = ClinicalCatalog.CAFFEINE.id,
                overrideHalfLifeHours = 4.8,
                note = "Personal Bateman fit",
                updatedAtEpochSec = 1_764_600_000L,
            ),
        )
        store.logDose(
            DoseEvent(
                id = "d1",
                compoundId = ClinicalCatalog.CAFFEINE.id,
                compoundName = "Caffeine",
                doseMg = 120.0,
                takenAtEpochSec = date.minusDays(1).atTime(8, 0).toEpochSecond(ZoneOffset.UTC),
                halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
            ),
        )
        store.saveBiomarkerPanel(
            BiomarkerPanel(
                panelId = "panel-1",
                date = "2026-11-15",
                labName = "Synthetic Lab",
                readings = listOf(BiomarkerReading("apob", "ApoB", 74.0, "mg/dL", "2026-11-15")),
            ),
        )
        store.saveSailingSession(
            StoredSailingSession(
                report = SailingSessionReport(
                    sessionId = "sail-1",
                    title = "Fremantle Inshore Race",
                    startedAtSec = date.minusDays(2).atTime(13, 0).toEpochSecond(ZoneOffset.UTC),
                    durationSec = 7_200L,
                    avgHr = 128.0,
                    peakHr = 166.0,
                    zoneMinutes = mapOf(1 to 30.0, 2 to 50.0, 3 to 25.0, 4 to 15.0),
                    isometricZ1Z2BasePct = 66.7,
                    anaerobicZ4Z5Pct = 12.5,
                    tackBursts = emptyList(),
                    peakBurstHr = 166.0,
                    firstWindowBaselineHr = 122.0,
                    finalWindowBaselineHr = 126.0,
                    cardiacDriftPct = 3.2,
                    driftSeverity = CardiacDriftSeverity.LOW,
                    estimatedFluidLossLiters = 1.4,
                    estimatedSodiumLossMg = 1100.0,
                    sessionLoadScore = 84.0,
                    acuteLoad7d = 84.0,
                    chronicLoad28d = 80.0,
                    acwr = 1.05,
                    acwrBand = AcwrBand.SWEET_SPOT,
                    distanceNm = 11.4,
                    avgSpeedKnots = 5.7,
                    maxSpeedKnots = 9.2,
                ),
            ),
        )
        store.saveEvidence(
            EvidenceEntry(
                evidenceId = "E-POPPER-1",
                trialId = "T-1",
                hypothesisId = "H-1",
                compound = "Ashwagandha",
                doseMg = 300.0,
                primaryMetric = PrimaryMetric.HRV_MS,
                expectedDirection = EffectDirection.INCREASE,
                verdict = ProtocolState.NEGATIVE,
                effect = BlockBootstrapResult(
                    metric = PrimaryMetric.HRV_MS,
                    pointEstimate = -0.2,
                    ciLower95 = -2.4,
                    ciUpper95 = 2.0,
                    baselineMeanResidual = 0.0,
                    activeMeanResidual = -0.2,
                    baselineCount = 7,
                    activeCount = 7,
                    blockLengthDays = 3,
                    bootstrapIterations = 1000,
                    practicalThreshold = 3.0,
                ),
                adherencePct = 95.0,
                confounderOverlapPct = 5.0,
                observedConfounders = emptySet(),
                washoutCleanDays = 7,
                auditedAtEpochSec = 1_764_300_000L,
                rationale = "Null effect preserved",
            ),
        )

        val runStart = date.minusDays(2).atTime(7, 0).toEpochSecond(ZoneOffset.UTC)
        val workouts = listOf(
            WorkoutRow(
                deviceId = "strap-1",
                startTs = runStart,
                endTs = runStart + 2_400L,
                sport = "Running",
                source = "strap",
                durationS = 2_400.0,
                avgHr = 148,
                maxHr = 172,
                strain = 12.4,
                distanceM = 7_500.0,
                zonesJSON = "[120,600,900,600,180]",
            ),
        )
        val sleepPoints = listOf(
            CoreRead.Point(date.minusDays(3).toString(), 460.0),
            CoreRead.Point(date.minusDays(2).toString(), 450.0),
            CoreRead.Point(date.minusDays(1).toString(), 470.0),
        )
        val chargePoints = listOf(
            CoreRead.Point(date.minusDays(3).toString(), 28.0), // low-Charge rest day
            CoreRead.Point(date.minusDays(2).toString(), 74.0),
            CoreRead.Point(date.minusDays(1).toString(), 80.0),
        )
        val effortPoints = listOf(
            CoreRead.Point(date.minusDays(3).toString(), 4.2),
            CoreRead.Point(date.minusDays(2).toString(), 13.1),
            CoreRead.Point(date.minusDays(1).toString(), 6.0),
        )

        val inputs = assemblePondUnlockInputsPure(
            store = store,
            selectedDate = date,
            workouts = workouts,
            sleepPoints = sleepPoints,
            chargePoints = chargePoints,
            effortPoints = effortPoints,
            zone = zone,
        )
        val projected = GoosePondWorldEngine.projectLandmarks(inputs, sampleSnapshot())
        for (lm in PondLandmarkId.entries) {
            assertTrue("Expected $lm unlocked from synthetic history", projected.getValue(lm).isUnlocked)
        }
        assertEquals("Custom half-life + PK dose escalates Espresso Shack to Lv.3", 3, projected.getValue(PondLandmarkId.ESPRESSO_SHACK).tier)
        assertEquals("Popper null verdict escalates Moon-Shrine to Lv.2", 2, projected.getValue(PondLandmarkId.MOON_SHRINE).tier)

        // Verify blocking sidecar wrapper writes "pond_world_v1" idempotently without touching "twin_vault_v1"
        val loadedBlocking = readPondUnlockInputsBlocking(ctx(), store, date, workouts, zone)
        assertNotNull(loadedBlocking)
        val pondJson1 = store.readTwinStateJson(POND_WORLD_STATE_KEY)
        assertNotNull("Expected pond_world_v1 sidecar envelope", pondJson1)
        assertTrue(pondJson1!!.contains("\"visits\":1"))
        assertNull("pond_world_v1 must not clobber twin_vault_v1", store.readTwinStateJson())

        // Second open on same civil day does not increment visit counter
        readPondUnlockInputsBlocking(ctx(), store, date, workouts, zone)
        assertEquals(pondJson1, store.readTwinStateJson(POND_WORLD_STATE_KEY))
    }

    @Test
    fun sessionHolderTapMatrixAndPortalBusRouteEveryDestinationCleanly() {
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(
                ledger = ActivityUnlockLedger.evaluate(emptyList()),
                activeStackCount = 2,
            ),
            snap,
        )
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed),
            initialLandmarks = landmarks,
        )

        // Tap Goose -> HONK_BURST
        val (honkOut, honkCard) = holder.handleWorldTap(96f, 75f, snap, plan)
        assertEquals(PondTapTargetKind.GOOSE_HONK, honkOut.targetKind)
        assertEquals(PondBehaviorMode.HONK_BURST, holder.worldState.mode)
        assertTrue(honkCard.kicker.contains("HONK BURST"))

        // Select unlocked LAB_GREENHOUSE chip -> focuses Landmark + steers Goose toward SW Spit
        val (lmOut, lmCard) = holder.selectLandmarkChip(PondLandmarkId.LAB_GREENHOUSE, snap, plan)
        assertEquals(PondTapTargetKind.LANDMARK_SELECT, lmOut.targetKind)
        assertEquals(PondInspectorFocus.Landmark(PondLandmarkId.LAB_GREENHOUSE), holder.focus)
        assertEquals(QuipPortal.NOF1_LAB, lmCard.portal)
        assertEquals(PondBehaviorMode.STEER_TO_TAP, holder.worldState.mode)

        // Verify portal routing & consent gating
        var dismissed = 0
        var recoveryOpened = 0
        var slabOpened = 0

        dispatchPondPortalNavigation(
            portal = QuipPortal.RECOVERY_DETAIL,
            onDismissPond = { dismissed++ },
            onOpenRecovery = { recoveryOpened++ },
            onOpenSymbioteSlab = { slabOpened++ },
        )
        assertEquals(1, dismissed)
        assertEquals(1, recoveryOpened)
        assertNull(TwinPortalNavBus.consume())

        // FLAG_TRIAL_CONFOUNDER opens the deterministic symbiote slab
        dispatchPondPortalNavigation(
            portal = QuipPortal.FLAG_TRIAL_CONFOUNDER,
            onDismissPond = { dismissed++ },
            onOpenRecovery = { recoveryOpened++ },
            onOpenSymbioteSlab = { slabOpened++ },
        )
        assertEquals(1, slabOpened)

        // Retired Sailing portal redirects cleanly to NOF1_LAB
        dispatchPondPortalNavigation(
            portal = QuipPortal.SAILING_TELEMETRY,
            onDismissPond = { dismissed++ },
            onOpenRecovery = { recoveryOpened++ },
            onOpenSymbioteSlab = { slabOpened++ },
        )
        assertEquals(QuipPortal.NOF1_LAB, TwinPortalNavBus.consume())
        assertNull(TwinPortalNavBus.consume())
    }

    /** Feed starts one inset below the dock top. Measuring from there includes the bottom safe area. */
    private fun portraitProjection(): PondSceneProjection {
        val scene = compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove")
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val feed = compose.onNodeWithContentDescription("Feed").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val reserve = (scene.bottom - feed.top).roundToInt() +
            with(compose.density) { GooseSpacing.S4.roundToPx() + PondHudMargin.roundToPx() }
        return requireNotNull(PondSceneProjection.create(scene.width.roundToInt(), scene.height.roundToInt(), reserveBottom = reserve))
    }

    @Test
    fun inspectPanelUsesACardOrPanelShape() {
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(
                ledger = ActivityUnlockLedger.evaluate(emptyList()),
                activeStackCount = 2,
            ),
            snap,
        )
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed),
            initialLandmarks = landmarks,
        )
        val tickState = mutableIntStateOf(0)
        var inspectOpenState by mutableStateOf(false)
        val bitmapTwin = androidx.compose.ui.graphics.ImageBitmap(640, 480)
        val bitmapPond = androidx.compose.ui.graphics.ImageBitmap(384, 192)

        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalGooseReducedMotion provides true) {
                    var inspectOpen by remember { mutableStateOf(false) }
                    var card by remember {
                        mutableStateOf(
                            GoosePondWorldEngine.compileInspectorCard(
                                focus = holder.focus,
                                state = holder.worldState,
                                snap = snap,
                                plan = plan,
                                landmarks = holder.landmarks,
                            ),
                        )
                    }
                    inspectOpenState = inspectOpen
                    GoosePondWindowContent(
                        snapshot = snap,
                        plan = plan,
                        holder = holder,
                        twinAtlas = bitmapTwin,
                        pondTiles = bitmapPond,
                        mono = false,
                        tickState = tickState,
                        inspectOpen = inspectOpen,
                        bioluminescentColor = GooseDarkTokens.signalLabActive,
                        onInspect = { inspectOpen = !inspectOpen },
                        onWeatherTick = {},
                        onHoverLandmarkTick = {},
                        onHit = { hit, feed ->
                            val (_, nextCard) = holder.handleSceneHit(hit, feed, snap, plan)
                            card = nextCard
                            if (hit is PondSceneHit.Landmark) inspectOpen = true
                            tickState.intValue = (tickState.intValue + 1) and 0x7FFF
                        },
                        onDismiss = {},
                    ) {
                        GoosePondInspectContent(
                            card = card,
                            plan = plan,
                            mono = false,
                            landmarks = holder.landmarks,
                            unlockedCount = holder.landmarks.values.count { it.isUnlocked },
                            onToggleMono = {},
                            onSelectLandmark = { lm ->
                                val (_, nextCard) = holder.selectLandmarkChip(lm, snap, plan)
                                card = nextCard
                            },
                            onNavigatePortal = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val projection = portraitProjection()

        // Open inspector by tapping the seeded unlocked LAB_GREENHOUSE landmark in the live scene.
        val labSlot = holder.landmarks.getValue(PondLandmarkId.LAB_GREENHOUSE).slot
        val labScreen = projection.project(labSlot.anchorX.toFloat(), labSlot.anchorY.toFloat())
        compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove").performTouchInput {
            click(Offset(labScreen.x, labScreen.y))
        }
        compose.waitForIdle()
        assertTrue("Tapping unlocked landmark must open inspector panel", inspectOpenState)
        assertEquals(PondInspectorFocus.Landmark(PondLandmarkId.LAB_GREENHOUSE), holder.focus)
        assertEquals(labSlot.standX, holder.worldState.targetX, 0.01f)
        assertEquals(labSlot.standY, holder.worldState.targetY, 0.01f)

        val expectedCard = GoosePondWorldEngine.compileInspectorCard(
            focus = PondInspectorFocus.Landmark(PondLandmarkId.LAB_GREENHOUSE),
            state = holder.worldState,
            snap = snap,
            plan = plan,
            landmarks = holder.landmarks,
        )
        // The bounded inspector scrolls separately from the scene. Measure both lines at the same scroll position.
        val subtitle = compose.onNodeWithText(expectedCard.subtitle, useUnmergedTree = true).performScrollTo()
        val titleBounds = compose.onNodeWithText(expectedCard.title, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val subtitleBounds = subtitle.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val feedBounds = compose.onNodeWithContentDescription("Feed").fetchSemanticsNode().boundsInRoot
        val hideButtonBounds = compose.onNodeWithContentDescription("Inspect").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("Hide", useUnmergedTree = true).assertIsDisplayed()
        assertTrue("Inspector title and subtitle must sit inside a bounded visible panel above the dock",
            titleBounds.width > 0f && subtitleBounds.top >= titleBounds.bottom && subtitleBounds.bottom <= feedBounds.top)
        assertTrue("Accessible close/hide toggle must expose >= 48dp touch target",
            hideButtonBounds.width / compose.density.density >= 47.5f &&
                hideButtonBounds.height / compose.density.density >= 47.5f)

        // Negative falsifier: close inspector via its accessible Inspect/Hide toggle and tap bare water.
        compose.onNodeWithContentDescription("Inspect").performClick()
        compose.waitForIdle()
        assertFalse("Accessible Hide action must close inspector panel", inspectOpenState)

        val bareWater = projection.project(122f, 65f)
        val waterTarget = requireNotNull(samplePlayableWaterPoint(projection, bareWater.x, bareWater.y))
        compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove").performTouchInput {
            click(Offset(bareWater.x, bareWater.y))
        }
        compose.waitForIdle()
        assertFalse("Tapping bare water must leave inspector closed", inspectOpenState)
        assertEquals(PondInspectorFocus.Goose, holder.focus)
        assertEquals(waterTarget.x, holder.worldState.targetX, 0.01f)
        assertEquals(waterTarget.y, holder.worldState.targetY, 0.01f)
        assertTrue(
            "No inspector card or prior landmark title may remain mounted after close",
            compose.onAllNodesWithText(expectedCard.title, useUnmergedTree = true).fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "Prior landmark metric summary must be unmounted after close",
            compose.onAllNodesWithText(expectedCard.subtitle, useUnmergedTree = true).fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun m2_l1_selectLandmarkChipBypassesDwellingGooseAndSameDaySailingDeduplicates() {
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)

        // L1: 3 days with BOTH a Sailing WorkoutRow and StoredSailingSession (+ duplicate afternoon session)
        // must count as 3 distinct maritime days (Lv.1), then 2 additional distinct session days reach 5 (Lv.2)
        val store = InMemoryBiohackStore()
        val baseDate = LocalDate.of(2026, 12, 2)
        val zone = ZoneOffset.UTC
        val sailingWorkouts = ArrayList<WorkoutRow>()

        for (dayOffset in 1L..3L) {
            val day = baseDate.minusDays(dayOffset)
            val morningSec = day.atTime(9, 0).toEpochSecond(ZoneOffset.UTC)
            val afternoonSec = day.atTime(14, 0).toEpochSecond(ZoneOffset.UTC)
            sailingWorkouts += WorkoutRow(
                deviceId = "strap-1",
                startTs = morningSec,
                endTs = morningSec + 5_400L,
                sport = "Sailing",
                source = "strap",
                durationS = 5_400.0,
                avgHr = 126,
                maxHr = 162,
                strain = 11.2,
                distanceM = 14_000.0,
                zonesJSON = "[600,2400,1800,600,0]",
            )
            store.saveSailingSession(buildTestSailingSession("sail-$dayOffset-am", morningSec))
            if (dayOffset == 1L) {
                store.saveSailingSession(buildTestSailingSession("sail-$dayOffset-pm", afternoonSec))
            }
        }

        val sleepPts = (1L..3L).map { CoreRead.Point(baseDate.minusDays(it).toString(), 460.0) }
        val threeDayInputs = assemblePondUnlockInputsPure(
            store = store,
            selectedDate = baseDate,
            workouts = sailingWorkouts,
            sleepPoints = sleepPts,
            chargePoints = emptyList(),
            effortPoints = emptyList(),
            zone = zone,
        )
        val threeDayLandmarks = GoosePondWorldEngine.projectLandmarks(threeDayInputs, snap)
        assertEquals(
            "3 distinct sailing days across WorkoutRow + StoredSailingSession must stay Lv.1 (not double-counted to Lv.2)",
            1,
            threeDayLandmarks.getValue(PondLandmarkId.SAILING_PIER).tier,
        )

        // Add 2 distinct telemetry-only sailing days -> 5 distinct days -> Lv.2
        store.saveSailingSession(buildTestSailingSession("sail-4", baseDate.minusDays(4).atTime(13, 0).toEpochSecond(ZoneOffset.UTC)))
        store.saveSailingSession(buildTestSailingSession("sail-5", baseDate.minusDays(5).atTime(13, 0).toEpochSecond(ZoneOffset.UTC)))
        val fiveDayInputs = assemblePondUnlockInputsPure(
            store = store,
            selectedDate = baseDate,
            workouts = sailingWorkouts,
            sleepPoints = sleepPts,
            chargePoints = emptyList(),
            effortPoints = emptyList(),
            zone = zone,
        )
        val fiveDayLandmarks = GoosePondWorldEngine.projectLandmarks(fiveDayInputs, snap)
        assertEquals(2, fiveDayLandmarks.getValue(PondLandmarkId.SAILING_PIER).tier)

        // M2: Walk Goose onto SAILING_PIER stand=(108, 88) and MOON_SHRINE stand=(54, 38), then tap quick-strip chips
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, fiveDayLandmarks, seed),
            initialLandmarks = fiveDayLandmarks,
        )

        // Steer to SAILING_PIER and step until dwelling at (108, 88)
        holder.selectLandmarkChip(PondLandmarkId.SAILING_PIER, snap, plan)
        var pierSteps = 0
        while (holder.worldState.mode == PondBehaviorMode.STEER_TO_TAP && pierSteps < 30) {
            holder.stepWorldTick(snap, plan, seed)
            pierSteps++
        }
        assertEquals(108f, holder.worldState.gooseX, 0.01f)
        assertEquals(88f, holder.worldState.gooseY, 0.01f)

        val (pierChipOut, pierCard) = holder.selectLandmarkChip(PondLandmarkId.SAILING_PIER, snap, plan)
        assertEquals(PondTapTargetKind.LANDMARK_SELECT, pierChipOut.targetKind)
        assertEquals(PondInspectorFocus.Landmark(PondLandmarkId.SAILING_PIER), holder.focus)
        assertEquals(QuipPortal.SAILING_TELEMETRY, pierCard.portal)
        assertFalse(holder.worldState.mode == PondBehaviorMode.HONK_BURST)

        // Steer to MOON_SHRINE and step until dwelling at (54, 38)
        holder.selectLandmarkChip(PondLandmarkId.MOON_SHRINE, snap, plan)
        var shrineSteps = 0
        while (holder.worldState.mode == PondBehaviorMode.STEER_TO_TAP && shrineSteps < 60) {
            holder.stepWorldTick(snap, plan, seed)
            shrineSteps++
        }
        assertEquals(54f, holder.worldState.gooseX, 0.01f)
        assertEquals(38f, holder.worldState.gooseY, 0.01f)

        val (shrineChipOut, shrineCard) = holder.selectLandmarkChip(PondLandmarkId.MOON_SHRINE, snap, plan)
        assertEquals(PondTapTargetKind.LANDMARK_SELECT, shrineChipOut.targetKind)
        assertEquals(PondInspectorFocus.Landmark(PondLandmarkId.MOON_SHRINE), holder.focus)
        assertEquals(QuipPortal.SLEEP_DETAIL, shrineCard.portal)
        assertFalse(holder.worldState.mode == PondBehaviorMode.HONK_BURST)
    }

    @Test
    fun l2_initialUnlockedLandmarkCountReflectsAutoKindledCampfireAndStoreLoadsInsideIo() {
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val emptyInputs = PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList()))

        // Low Charge (< 36%) auto-kindles COZY_CAMPFIRE on frame 0 before Dispatchers.IO finishes
        val lowChargeSnap = sampleSnapshot().copy(chargePct = 29.0, recoveryTier = TwinRecoveryTier.LOW)
        val lowPlan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), lowChargeSnap).plan
        val lowBootstrap = GoosePondWorldEngine.projectLandmarks(emptyInputs, lowChargeSnap)
        val lowHolder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(lowChargeSnap, lowPlan, lowBootstrap, seed),
            initialLandmarks = lowBootstrap,
        )
        assertEquals(
            "Header/strip initial unlockedCount must immediately reflect auto-kindled COZY_CAMPFIRE (1/6, not 0/6)",
            1,
            initialUnlockedLandmarkCount(lowHolder),
        )

        // Normal Charge (82%) with empty ledger starts cleanly at 0/6
        val highSnap = sampleSnapshot()
        val highPlan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), highSnap).plan
        val highBootstrap = GoosePondWorldEngine.projectLandmarks(emptyInputs, highSnap)
        val highHolder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(highSnap, highPlan, highBootstrap, seed),
            initialLandmarks = highBootstrap,
        )
        assertEquals(0, initialUnlockedLandmarkCount(highHolder))
    }

    @Test
    fun r3_neuralObsidianPondContractsEnforceSurfaceVoidHairlineZeroMonoAndBioluminescence() {
        val tokens = GooseDarkTokens
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val unlockedLandmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(
                ledger = ActivityUnlockLedger.evaluate(emptyList()),
                activeStackCount = 2,
            ),
            snap,
        )
        val emptyLandmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList())),
            snap,
        )
        val activeHolder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, unlockedLandmarks, seed),
            initialLandmarks = unlockedLandmarks,
        ).also {
            it.selectLandmarkChip(PondLandmarkId.LAB_GREENHOUSE, snap, plan)
            it.spawnRipple(96f, 62f)
        }
        val inactiveHolder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, emptyLandmarks, seed),
            initialLandmarks = emptyLandmarks,
        )

        var activeScene by mutableStateOf(true)
        val fixedTick = mutableIntStateOf(4)
        var hostView: View? = null
        val bitmapTwin = androidx.compose.ui.graphics.ImageBitmap(640, 480)
        val bitmapPond = androidx.compose.ui.graphics.ImageBitmap(384, 192)

        compose.setContent {
            hostView = LocalView.current
            GooseTheme {
                CompositionLocalProvider(LocalGooseReducedMotion provides true) {
                    GoosePondWindowContent(
                        snapshot = snap,
                        plan = plan,
                        holder = if (activeScene) activeHolder else inactiveHolder,
                        twinAtlas = bitmapTwin,
                        pondTiles = bitmapPond,
                        mono = false,
                        tickState = fixedTick,
                        inspectOpen = false,
                        bioluminescentColor = if (activeScene) tokens.signalLabActive else tokens.borderGraticule,
                        onInspect = {},
                        onWeatherTick = {},
                        onHoverLandmarkTick = {},
                        onHit = { _, _ -> },
                        onDismiss = {},
                        inspect = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        // Verify HUD roles remain legible and displayed with zero raw overrides or banned copy.
        for (hudLabel in listOf("Feed", "Honk", "Still", "Inspect")) {
            val node = compose.onNodeWithText(hudLabel, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            val layout = requireNotNull(layouts.firstOrNull())
            assertFalse("HUD label '$hudLabel' must not ellipsize", layout.isLineEllipsized(0))
        }

        fun countMintGlowAndBorder(bmp: Bitmap): Triple<Int, Int, Int> {
            var voidCount = 0
            var borderCount = 0
            var glowCount = 0
            for (y in 0 until bmp.height step 2) {
                for (x in 0 until bmp.width step 2) {
                    val px = bmp.getPixel(x, y)
                    if (matchesArgb(px, tokens.surfaceVoid, tolerance = 10)) {
                        voidCount++
                    } else {
                        val r = android.graphics.Color.red(px)
                        val g = android.graphics.Color.green(px)
                        val b = android.graphics.Color.blue(px)
                        if (g - r >= 22 && g >= 70) {
                            glowCount++
                        } else if (abs(r - g) <= 16 && abs(g - b) <= 22 && g >= 20) {
                            borderCount++
                        }
                    }
                }
            }
            return Triple(voidCount, borderCount, glowCount)
        }

        val activeBmp = renderViewToBitmap(requireNotNull(hostView))
        val (activeVoid, activeBorder, activeGlow) = countMintGlowAndBorder(activeBmp)
        assertTrue("Expected dominant surfaceVoid background pixels, got $activeVoid", activeVoid > 1_000)
        assertTrue("Expected visible water/survey graticule border pixels, got $activeBorder", activeBorder > 20)
        assertTrue("Expected active bioluminescent glow pixels on unlocked landmark & cove, got $activeGlow", activeGlow > 25)

        // Negative falsifier: remove the active landmark & active glow while keeping the exact same camera and clock.
        compose.runOnUiThread {
            Snapshot.withMutableSnapshot { activeScene = false }
        }
        compose.waitForIdle()
        val inactiveBmp = renderViewToBitmap(requireNotNull(hostView))
        val (inactiveVoid, inactiveBorder, inactiveGlow) = countMintGlowAndBorder(inactiveBmp)
        assertEquals("Removing active landmark bioluminescence must clear chromatic glow pixels", 0, inactiveGlow)
        assertTrue("surfaceVoid field must persist at same camera and clock", inactiveVoid > 1_000)
        assertTrue("Water/survey graticule border must persist when active glow is removed, got $inactiveBorder", inactiveBorder > 20)

        // Bioluminescent tint resolution: explicit override > caffeine > ethanol > active trial > sleep > fallback
        val custom = tokens.compoundPalette[0]
        assertEquals(custom, resolvePondBioluminescentColor(sampleSnapshot(), tokens, overrideColor = custom))
        assertEquals(
            GooseCompoundColors.forCompound(ClinicalCatalog.CAFFEINE.id, tokens),
            resolvePondBioluminescentColor(sampleSnapshot().copy(caffeineActiveNowMg = 65.0), tokens),
        )
        assertEquals(
            GooseCompoundColors.forCompound(ClinicalCatalog.ETHANOL.id, tokens),
            resolvePondBioluminescentColor(sampleSnapshot().copy(caffeineActiveNowMg = 0.0, caffeineAtBedtimeMg = 0.0, ethanolActiveDuringSleep = true), tokens),
        )
        val trial = TwinTrialContext("T-12", "Magnesium", ProtocolState.ACTIVE_STACK, 4)
        assertEquals(
            GooseCompoundColors.forCompound("Magnesium", tokens),
            resolvePondBioluminescentColor(sampleSnapshot().copy(caffeineActiveNowMg = 0.0, caffeineAtBedtimeMg = 0.0, activeTrial = trial), tokens),
        )
        assertEquals(
            tokens.lineBedtime,
            resolvePondBioluminescentColor(sampleSnapshot().copy(caffeineActiveNowMg = 0.0, caffeineAtBedtimeMg = 0.0, inSleepWindow = true), tokens),
        )
    }

    @Test
    fun waterTapInitiatesCurvedTrajectoryTrailingVWakeAndWaterPlopSampling() {
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList())),
            snap,
        )
        val startX = 74f
        val startY = 64f
        val targetX = 124f
        val targetY = 65f
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed)
                .copy(gooseX = startX, gooseY = startY, isSwimming = true),
            initialLandmarks = landmarks,
        )

        val (outcome, _) = holder.handleSceneHit(
            PondSceneHit.Ground(PondScenePoint(targetX, targetY)),
            feed = false,
            snap = snap,
            plan = plan,
        )
        assertEquals(PondTapTargetKind.OPEN_WATER_OR_SHORE, outcome.targetKind)
        assertTrue("Water tap must activate curved trajectory", holder.curveActive)
        assertTrue("Water tap must queue compound ripple", holder.activeRippleCount() >= 1)

        var maxPerpDeviation = 0f
        var maxWakeCount = 0
        val chordDx = targetX - startX
        val chordDy = targetY - startY
        val chordLen = hypot(chordDx, chordDy)
        var step = 0
        while (holder.worldState.mode == PondBehaviorMode.STEER_TO_TAP && step < 40) {
            holder.stepWorldTick(snap, plan, seed)
            val gx = holder.worldState.gooseX
            val gy = holder.worldState.gooseY
            val perp = abs((gx - startX) * chordDy - (gy - startY) * chordDx) / chordLen
            if (perp > maxPerpDeviation) maxPerpDeviation = perp
            val wakes = holder.activeWakeCount()
            if (wakes > maxWakeCount) maxWakeCount = wakes
            step++
        }

        assertTrue("Expected tap steer to arrive cleanly within 40 ticks (took $step)", step in 5..35)
        assertTrue("Curved swim trajectory must bow laterally (> 1.5f), got $maxPerpDeviation", maxPerpDeviation > 1.5f)
        assertTrue("Swimming must leave trailing pixel V-wake ripples, got $maxWakeCount", maxWakeCount >= 3)
        assertEquals(targetX, holder.worldState.gooseX, 0.25f)
        assertEquals(targetY, holder.worldState.gooseY, 0.25f)

        val projection = PondSceneProjection.create(1080, 2200, 200)!!
        val waterScreen = projection.project(96f, 62f)
        val skyScreen = projection.project(40f, 8f)
        assertNotNull(samplePlayableWaterPoint(projection, waterScreen.x, waterScreen.y))
        assertNull(samplePlayableWaterPoint(projection, skyScreen.x, skyScreen.y))

        // Exercise live GoosePondWindowContent water tap vs HUD / unplayable sky tap with a bounded PCM plop sink.
        val liveHolder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed)
                .copy(gooseX = 74f, gooseY = 64f, isSwimming = true),
            initialLandmarks = landmarks,
        )
        val tickState = mutableIntStateOf(0)
        val plopSink = mutableListOf<ShortArray>()
        val bitmapTwin = androidx.compose.ui.graphics.ImageBitmap(640, 480)
        val bitmapPond = androidx.compose.ui.graphics.ImageBitmap(384, 192)
        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalGooseReducedMotion provides true) {
                    GoosePondWindowContent(
                        snapshot = snap,
                        plan = plan,
                        holder = liveHolder,
                        twinAtlas = bitmapTwin,
                        pondTiles = bitmapPond,
                        mono = false,
                        tickState = tickState,
                        inspectOpen = false,
                        bioluminescentColor = GooseDarkTokens.signalLabActive,
                        onInspect = {},
                        onWeatherTick = {},
                        onHoverLandmarkTick = {},
                        onHit = { hit, feed ->
                            liveHolder.handleSceneHit(hit, feed, snap, plan)
                            tickState.intValue = (tickState.intValue + 1) and 0x7FFF
                            if (hit is PondSceneHit.Ground &&
                                GoosePondWorldEngine.pondSignedDepth(hit.point.x, hit.point.y) > 0f
                            ) {
                                plopSink += GoosePiezoSynth.synthesizePcm16(GoosePiezoPatch.WATER_PLOP)
                            }
                        },
                        onDismiss = {},
                        inspect = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        val liveProj = portraitProjection()
        val tapWater = liveProj.project(122f, 65f)
        compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove").performTouchInput {
            click(Offset(tapWater.x, tapWater.y))
        }
        compose.waitForIdle()
        assertEquals("Playable water tap must emit exactly one bounded WATER_PLOP cue", 1, plopSink.size)
        assertEquals(1433, plopSink.single().size)
        assertTrue(plopSink.single().maxOf { abs(it.toInt()) } in 300 until 32_000)

        val targetAfterWaterX = liveHolder.worldState.targetX
        val targetAfterWaterY = liveHolder.worldState.targetY
        val wakesAfterWaterTap = liveHolder.activeWakeCount()

        // Negative falsifier: tap the HUD button and an invalid sky coordinate above the horizon.
        compose.onNodeWithContentDescription("Inspect").performClick()
        compose.waitForIdle()
        val tapSky = liveProj.project(40f, 6f)
        compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove").performTouchInput {
            click(Offset(tapSky.x, tapSky.y))
        }
        compose.waitForIdle()
        assertEquals("HUD or invalid sky tap must emit zero WATER_PLOP cues", 1, plopSink.size)
        assertEquals("HUD or invalid sky tap must emit zero new swim wakes", wakesAfterWaterTap, liveHolder.activeWakeCount())
        assertEquals(targetAfterWaterX, liveHolder.worldState.targetX, 0.01f)
        assertEquals(targetAfterWaterY, liveHolder.worldState.targetY, 0.01f)
    }

    @Test
    fun waterDragRecordsCausticWakeTrailAndSteersGooseToTrackWake() {
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList())),
            snap,
        )
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed),
            initialLandmarks = landmarks,
        )

        // Sky / dry ground points are ignored by water drag wake buffer
        holder.recordDragWakePoint(20f, 10f, plan)
        assertEquals(0, holder.activeDragWakeCount())

        val trail = listOf(
            78f to 64f,
            86f to 62f,
            96f to 61f,
            108f to 63f,
            118f to 66f,
        )
        for ((wx, wy) in trail) {
            holder.recordDragWakePoint(wx, wy, plan)
        }
        assertEquals(trail.size, holder.activeDragWakeCount())
        assertEquals(PondBehaviorMode.STEER_TO_TAP, holder.worldState.mode)
        assertEquals(118f, holder.worldState.targetX, 0.01f)
        assertEquals(66f, holder.worldState.targetY, 0.01f)

        repeat(POND_DRAG_WAKE_MAX_AGE_TICKS + 2) {
            holder.stepWorldTick(snap, plan, seed)
        }
        assertEquals(0, holder.activeDragWakeCount())
    }

    @Test
    fun directGooseTapSpawnsFeatherPuffParticlesDropletsAndRippleBurst() {
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList())),
            snap,
        )
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed),
            initialLandmarks = landmarks,
        )

        val (honkOut, _) = holder.handleSceneHit(PondSceneHit.Goose, false, snap, plan)
        assertEquals(PondTapTargetKind.GOOSE_HONK, honkOut.targetKind)
        assertEquals(PondBehaviorMode.HONK_BURST, holder.worldState.mode)
        assertTrue("Direct goose tap must spawn 4..6 feather puff particles", holder.activeParticleCount(kindFilter = 0) in 4..6)
        assertTrue("Direct goose tap must spawn ripple burst", holder.activeRippleCount() >= 1)

        val swimHolder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed)
                .copy(gooseX = 96f, gooseY = 62f, isSwimming = true),
            initialLandmarks = landmarks,
        )
        swimHolder.handleSceneHit(PondSceneHit.Goose, false, snap, plan)
        assertTrue(swimHolder.activeParticleCount(kindFilter = 0) in 4..6)
        assertTrue("Swimming goose tap must also spawn splash droplets", swimHolder.activeParticleCount(kindFilter = 1) >= 3)

        repeat(10) {
            swimHolder.stepWorldTick(snap, plan, seed)
        }
        assertEquals(0, swimHolder.activeParticleCount())
    }

    @Test
    fun threeCrumbFeedTossesTimedPlopsAndPecksCrumbsSequentiallyZeroOneTwo() = runTest {
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = ActivityUnlockLedger.evaluate(emptyList())),
            snap,
        )
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed)
                .copy(gooseX = 70f, gooseY = 64f, isSwimming = true),
            initialLandmarks = landmarks,
        )

        val (outcome, _) = holder.handleSceneHit(
            PondSceneHit.Ground(PondScenePoint(96f, 62f)),
            feed = true,
            snap = snap,
            plan = plan,
        )
        assertEquals(PondTapTargetKind.OPEN_WATER_OR_SHORE, outcome.targetKind)
        assertEquals(96f, outcome.state.targetX, 0f)
        assertEquals(62f, outcome.state.targetY, 0f)
        assertTrue(holder.showFeedCrumbs)
        assertEquals(2, holder.crumbState[0])
        assertEquals(1, holder.crumbState[1])
        assertEquals(1, holder.crumbState[2])

        val tickState = mutableIntStateOf(0)
        val landedIndices = mutableListOf<Int>()
        val seqJob = launch {
            runFeedCrumbSplashSequence(holder, tickState) { landedIndices += it }
        }
        runCurrent()
        assertEquals(listOf(0), landedIndices)
        advanceTimeBy(149L)
        runCurrent()
        assertEquals(listOf(0), landedIndices)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(0, 1), landedIndices)
        assertEquals(2, holder.crumbState[1])
        advanceTimeBy(149L)
        runCurrent()
        assertEquals(listOf(0, 1), landedIndices)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(0, 1, 2), landedIndices)
        assertEquals(2, holder.crumbState[2])
        assertTrue(seqJob.isCompleted)

        repeat(75) {
            holder.stepWorldTick(snap, plan, seed)
        }
        assertEquals(3, holder.peckOrderCount)
        assertEquals(listOf(0, 1, 2), holder.peckOrderLog.toList())
        assertFalse(holder.showFeedCrumbs)
    }

    @Test
    fun pondHudShowsAllReadableActionLabelsAtFontScale1And1Point3WithoutClippingAnd48dpTargets() {
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(
                ledger = ActivityUnlockLedger.evaluate(emptyList()),
                activeStackCount = 2,
            ),
            snap,
        )
        val longPortalLabel = "Open N-of-1 trial archive and washout ledger"
        val longFixtureCard = PondInspectorCard(
            kicker = "SW SPIT · LV.1 LANDMARK",
            title = "N-of-1 Lab Greenhouse & Washout Ledger",
            subtitle = "2 active stack compounds · block bootstrap clean",
            body = "Long synthetic telemetry note verifying multi-line wrapping and vertical scroll reachability inside the narrow inspector slab at 1.3x scale.",
            portal = QuipPortal.NOF1_LAB,
            portalBadgeLabel = longPortalLabel,
        )

        var fontScaleState by mutableFloatStateOf(1.0f)
        var narrowViewport by mutableStateOf(false)
        var inspectOpenState by mutableStateOf(false)
        var dockSize by mutableStateOf(IntSize.Zero)
        val navigatedPortals = mutableListOf<QuipPortal>()
        compose.setContent {
            GooseTheme {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = fontScaleState)) {
                    Box(if (narrowViewport) Modifier.width(320.dp) else Modifier) {
                        GoosePondHud(
                            snapshot = snap,
                            plan = plan,
                            isNight = true,
                            landscape = false,
                            inspectOpen = inspectOpenState,
                            weather = PondWeather.Still,
                            dockSize = dockSize,
                            onDockSize = { dockSize = it },
                            onFeed = {},
                            onHonk = {},
                            onWeather = {},
                            onInspect = { inspectOpenState = !inspectOpenState },
                            onDismiss = {},
                        ) {
                            GoosePondInspectContent(
                                card = longFixtureCard,
                                plan = plan,
                                mono = false,
                                landmarks = landmarks,
                                unlockedCount = 1,
                                onToggleMono = {},
                                onSelectLandmark = {},
                                onNavigatePortal = { navigatedPortals += it },
                            )
                        }
                    }
                }
            }
        }

        for (scale in listOf(1.0f, 1.3f)) {
            compose.runOnUiThread {
                Snapshot.withMutableSnapshot { fontScaleState = scale }
            }
            compose.waitForIdle()

            val expectedLabels = listOf("Feed" to "Feed", "Honk" to "Honk", "Still" to "Weather", "Inspect" to "Inspect")
            val topByLabel = HashMap<String, Float>()
            for ((label, desc) in expectedLabels) {
                val textNode = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
                val layouts = mutableListOf<TextLayoutResult>()
                textNode.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                val layout = requireNotNull(layouts.firstOrNull()) { "Missing TextLayoutResult for $label" }
                assertFalse("'$label' overflowed height at fontScale=$scale", layout.didOverflowHeight)
                assertFalse("'$label' ellipsized at fontScale=$scale", layout.isLineEllipsized(0))
                assertTrue(
                    "'$label' clipped horizontally at fontScale=$scale",
                    layout.getLineRight(0) <= layout.multiParagraph.width + 0.5f,
                )
                topByLabel[label] = textNode.boundsInRoot.top

                val buttonBounds = compose.onNodeWithContentDescription(desc).fetchSemanticsNode().boundsInRoot
                val widthDp = buttonBounds.width / compose.density.density
                val heightDp = buttonBounds.height / compose.density.density
                assertTrue("$desc button width $widthDp dp < 48dp at fontScale=$scale", widthDp >= 47.5f)
                assertTrue("$desc button height $heightDp dp < 48dp at fontScale=$scale", heightDp >= 47.5f)
            }

            if (scale > 1.15f) {
                assertTrue(
                    "Expected 2x2 reflow at fontScale=$scale ([Feed|Honk] over [Still|Inspect])",
                    topByLabel.getValue("Still") > topByLabel.getValue("Feed") + 10f &&
                        topByLabel.getValue("Inspect") > topByLabel.getValue("Honk") + 10f,
                )
            } else {
                assertTrue(
                    "Expected horizontal 4-action bar at fontScale=$scale",
                    abs(topByLabel.getValue("Still") - topByLabel.getValue("Feed")) < 4f,
                )
            }
        }

        // Negative falsifier: mount long supported fixture at narrow 320dp + 1.3x scale, require wrap/scroll, and fire action.
        compose.runOnUiThread {
            Snapshot.withMutableSnapshot {
                narrowViewport = true
                fontScaleState = 1.3f
                inspectOpenState = true
            }
        }
        compose.waitForIdle()

        val bodyNode = compose.onNodeWithText(longFixtureCard.body, useUnmergedTree = true).fetchSemanticsNode()
        val bodyLayouts = mutableListOf<TextLayoutResult>()
        bodyNode.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(bodyLayouts)
        val bodyLayout = requireNotNull(bodyLayouts.firstOrNull())
        assertTrue("Long fixture body must wrap across multiple lines at 320dp / 1.3x", bodyLayout.lineCount >= 2)
        assertFalse("Long fixture body must not overflow height", bodyLayout.didOverflowHeight)

        compose.onNodeWithText(longPortalLabel).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(listOf(QuipPortal.NOF1_LAB), navigatedPortals)
    }

    @Test
    fun pondSceneTapLandmarkOpensInspectorAndWaterDragTracksLiveWakeInComposeUi() {
        val snap = sampleSnapshot()
        val plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(
                ledger = ActivityUnlockLedger.evaluate(emptyList()),
                activeStackCount = 2,
            ),
            snap,
        )
        val holder = PondWorldSessionHolder(
            initialState = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed),
            initialLandmarks = landmarks,
        )
        val tickState = mutableIntStateOf(0)
        var inspectOpenState by mutableStateOf(false)
        var dragEvents = 0

        val bitmapTwin = androidx.compose.ui.graphics.ImageBitmap(640, 480)
        val bitmapPond = androidx.compose.ui.graphics.ImageBitmap(384, 192)
        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalGooseReducedMotion provides true) {
                    var inspectOpen by remember { mutableStateOf(false) }
                    var inspectorCard by remember {
                        mutableStateOf(
                            GoosePondWorldEngine.compileInspectorCard(
                                focus = holder.focus,
                                state = holder.worldState,
                                snap = snap,
                                plan = plan,
                                landmarks = holder.landmarks,
                            ),
                        )
                    }
                    inspectOpenState = inspectOpen
                    Box(Modifier.fillMaxSize()) {
                        GoosePondWindowContent(
                            snapshot = snap,
                            plan = plan,
                            holder = holder,
                            twinAtlas = bitmapTwin,
                            pondTiles = bitmapPond,
                            mono = false,
                            tickState = tickState,
                            inspectOpen = inspectOpen,
                            bioluminescentColor = GooseDarkTokens.signalLabActive,
                            onInspect = { inspectOpen = !inspectOpen },
                            onWeatherTick = {},
                            onHoverLandmarkTick = {},
                            onWaterDrag = { pt, _ ->
                                dragEvents++
                                holder.recordDragWakePoint(pt.x, pt.y, plan)
                                tickState.intValue = (tickState.intValue + 1) and 0x7FFF
                            },
                            onHit = { hit, feed ->
                                val (_, nextCard) = holder.handleSceneHit(hit, feed, snap, plan)
                                inspectorCard = nextCard
                                if (hit is PondSceneHit.Landmark) inspectOpen = true
                                tickState.intValue = (tickState.intValue + 1) and 0x7FFF
                            },
                            onDismiss = {},
                        ) {
                            GoosePondInspectContent(
                                card = inspectorCard,
                                plan = plan,
                                mono = false,
                                landmarks = holder.landmarks,
                                unlockedCount = holder.landmarks.values.count { it.isUnlocked },
                                onToggleMono = {},
                                onSelectLandmark = { lm ->
                                    val (_, nextCard) = holder.selectLandmarkChip(lm, snap, plan)
                                    inspectorCard = nextCard
                                },
                                onNavigatePortal = {},
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        val projection = portraitProjection()

        // Drag finger across playable cove water -> caustic wake trail + tracking while inspector stays closed
        val dragStart = projection.project(68f, 64f)
        val dragEnd = projection.project(122f, 65f)
        compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove").performTouchInput {
            swipe(Offset(dragStart.x, dragStart.y), Offset(dragEnd.x, dragEnd.y), durationMillis = 120L)
        }
        compose.waitForIdle()
        assertTrue("Expected water drag wake samples from swipe, got $dragEvents", dragEvents > 0)
        assertTrue(holder.activeDragWakeCount() > 0)
        assertFalse("Water drag must leave inspector closed", inspectOpenState)

        // Even a locked shrine opens its survey stake in the inspector.
        val shrineAnchor = holder.landmarks.getValue(PondLandmarkId.MOON_SHRINE).slot
        val shrineScreen = projection.project(shrineAnchor.anchorX.toFloat(), shrineAnchor.anchorY.toFloat())
        compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove").performTouchInput {
            click(Offset(shrineScreen.x, shrineScreen.y))
        }
        compose.waitForIdle()
        assertEquals(PondInspectorFocus.Landmark(PondLandmarkId.MOON_SHRINE), holder.focus)
        assertTrue("Tapping landmark must open telemetry inspector", inspectOpenState)

        // Negative falsifier: start a drag across the open inspector panel; it must not leak a wake or switch landmarks.
        val dragEventsBeforeInspectorSwipe = dragEvents
        val wakeCountBeforeInspectorSwipe = holder.activeDragWakeCount()
        compose.onNodeWithText(PondLandmarkId.MOON_SHRINE.displayName, useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed().performTouchInput {
                swipe(
                    start = Offset(left + 12f, centerY),
                    end = Offset((right - 12f).coerceAtLeast(left + 24f), centerY),
                    durationMillis = 120L,
                )
            }
        compose.waitForIdle()
        assertEquals(
            "Dragging over the open inspector panel must not leak water drag events",
            dragEventsBeforeInspectorSwipe,
            dragEvents,
        )
        assertEquals(
            "Dragging over the open inspector panel must not add water drag wake points",
            wakeCountBeforeInspectorSwipe,
            holder.activeDragWakeCount(),
        )
        assertEquals(
            "Dragging over the open inspector panel must keep MOON_SHRINE focused",
            PondInspectorFocus.Landmark(PondLandmarkId.MOON_SHRINE),
            holder.focus,
        )
    }

    private fun buildTestSailingSession(sessionId: String, startedAtSec: Long): StoredSailingSession =
        StoredSailingSession(
            report = SailingSessionReport(
                sessionId = sessionId,
                title = "Fremantle Inshore Session",
                startedAtSec = startedAtSec,
                durationSec = 5_400L,
                avgHr = 126.0,
                peakHr = 162.0,
                zoneMinutes = mapOf(1 to 20.0, 2 to 40.0, 3 to 20.0, 4 to 10.0),
                isometricZ1Z2BasePct = 66.7,
                anaerobicZ4Z5Pct = 11.1,
                tackBursts = emptyList(),
                peakBurstHr = 162.0,
                firstWindowBaselineHr = 121.0,
                finalWindowBaselineHr = 125.0,
                cardiacDriftPct = 3.3,
                driftSeverity = CardiacDriftSeverity.LOW,
                estimatedFluidLossLiters = 1.1,
                estimatedSodiumLossMg = 900.0,
                sessionLoadScore = 76.0,
                acuteLoad7d = 76.0,
                chronicLoad28d = 72.0,
                acwr = 1.05,
                acwrBand = AcwrBand.SWEET_SPOT,
                distanceNm = 9.5,
                avgSpeedKnots = 5.4,
                maxSpeedKnots = 8.8,
            ),
        )
}
