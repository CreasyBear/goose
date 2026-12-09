package com.noop.ui.twin

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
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
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.twin.ActivityUnlockLedger
import com.noop.biohack.twin.CoreLoopId
import com.noop.biohack.twin.GoosePondAtlasLut
import com.noop.biohack.twin.GoosePondWorldEngine
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.PondBehaviorMode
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
import com.noop.ui.goose.GooseDarkTokens
import com.noop.ui.goose.GooseNoForgeBounceGuardTest
import com.noop.ui.goose.GooseTokenBoundaryTest
import java.io.File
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

    private fun locateAppDir(): File {
        val candidates = listOf(
            File("."),
            File("app"),
            File("android/app"),
            File("noop-android/android/app"),
        )
        return requireNotNull(candidates.firstOrNull { File(it, "src/main/java/com/noop/ui/twin").isDirectory }) {
            "Unable to locate android/app directory"
        }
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
                compoundId = PkCompoundCatalog.CAFFEINE.id,
                overrideHalfLifeHours = 4.8,
                note = "Personal Bateman fit",
                updatedAtEpochSec = 1_764_600_000L,
            ),
        )
        store.logDose(
            DoseEvent(
                id = "d1",
                compoundId = PkCompoundCatalog.CAFFEINE.id,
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
        var coachOpened = 0
        var slabOpened = 0

        dispatchPondPortalNavigation(
            portal = QuipPortal.RECOVERY_DETAIL,
            onDismissPond = { dismissed++ },
            onOpenRecovery = { recoveryOpened++ },
            onOpenCoach = { coachOpened++ },
            onOpenSymbioteSlab = { slabOpened++ },
        )
        assertEquals(1, dismissed)
        assertEquals(1, recoveryOpened)
        assertNull(TwinPortalNavBus.consume())

        // PRIVATE_COACH blocked when askCoachAllowed == false
        dispatchPondPortalNavigation(
            portal = QuipPortal.PRIVATE_COACH,
            onDismissPond = { dismissed++ },
            onOpenRecovery = { recoveryOpened++ },
            onOpenCoach = { coachOpened++ },
            onOpenSymbioteSlab = { slabOpened++ },
            askCoachAllowed = false,
        )
        assertEquals(0, coachOpened)

        // SAILING_TELEMETRY posts to TwinPortalNavBus and consumes exactly once
        dispatchPondPortalNavigation(
            portal = QuipPortal.SAILING_TELEMETRY,
            onDismissPond = { dismissed++ },
            onOpenRecovery = { recoveryOpened++ },
            onOpenCoach = { coachOpened++ },
            onOpenSymbioteSlab = { slabOpened++ },
        )
        assertEquals(QuipPortal.SAILING_TELEMETRY, TwinPortalNavBus.consume())
        assertNull(TwinPortalNavBus.consume())
    }

    @Test
    fun inspectPanelUsesACardOrPanelShape() {
        val hud = File(locateAppDir(), "src/main/java/com/noop/ui/twin/GoosePondHud.kt").readText()
        val inspect = hud.substringAfter("if (inspectOpen) {").substringBefore("inspect()")
        val panelSurface = Regex("""\.pondHudSurface\(\s*shape\s*=\s*GooseShapes\.(Card|Panel|Sheet)\s*,?\s*\)""")
        assertTrue("Inspect needs a card or panel surface so its corners do not clip the content", panelSurface.containsMatchIn(inspect))
    }

    @Test
    fun pondOverlayAndHostPassTokenBoundaryZeroRawSpC16CopyAndLifecycleDisposalContracts() {
        val appDir = locateAppDir()
        val twinDir = File(appDir, "src/main/java/com/noop/ui/twin")
        val overlayFile = File(twinDir, "GoosePondWorldOverlay.kt")
        val apertureFile = File(twinDir, "GooseTwinDialAperture.kt")
        val hostFile = File(twinDir, "GooseTwinTodayHost.kt")
        assertTrue("Missing GoosePondWorldOverlay.kt", overlayFile.isFile)

        val tokenGuard = GooseTokenBoundaryTest()
        val copyGuard = GooseNoForgeBounceGuardTest()
        val sceneFile = File(twinDir, "GoosePondScene.kt")
        val hudFile = File(twinDir, "GoosePondHud.kt")
        val twinFiles = listOf(overlayFile, apertureFile, hostFile, sceneFile, hudFile)
        for (f in twinFiles) {
            val src = f.readText(Charsets.UTF_8)
            val colorViolations = tokenGuard.scanFileForRawColorViolations(f.name, src, allowInsideGoosePrimitives = false)
            assertTrue("Raw color violations in ${f.name}: $colorViolations", colorViolations.isEmpty())
            assertEquals(
                "Zero raw fontSize = ...sp allowed in ${f.name}",
                0,
                tokenGuard.countRawFontSizeSpOverrides(src, allowInsideGooseType = false),
            )
            val copyViolations = copyGuard.scanStringLiteralsForBannedCopy(f.name, src)
            assertTrue("C16 banned copy in ${f.name}: $copyViolations", copyViolations.isEmpty())
        }

        val overlaySrc = overlayFile.readText(Charsets.UTF_8)
        val sceneSrc = sceneFile.readText()
        assertTrue(sceneSrc.contains("FilterQuality.None"))
        assertTrue(sceneSrc.contains("drawWithCache"))
        assertTrue(sceneSrc.contains("onDrawBehind"))
        assertTrue(overlaySrc.contains("usePlatformDefaultWidth = true"))
        assertTrue(overlaySrc.contains("GoosePiezoSynth.stopAll()"))
        assertFalse(twinDir.listFiles().orEmpty().filter { it.extension == "kt" }
            .any { it.readText().contains("FLAG_LAYOUT_NO_LIMITS") })
        assertTrue(overlaySrc.contains("repeatOnLifecycle(Lifecycle.State.RESUMED)"))
        assertTrue(overlaySrc.contains("withContext(Dispatchers.IO)"))
        assertTrue(overlaySrc.contains("Dialog("))
        assertFalse("GoosePondWorldOverlay.kt must never use runCatching", overlaySrc.contains("runCatching"))

        val apertureSrc = apertureFile.readText(Charsets.UTF_8)
        assertTrue(apertureSrc.contains("onLongPress"))
        assertTrue(apertureSrc.contains("onLongClick(label = \"Open Pocket Pond world\")"))

        val hostSrc = hostFile.readText(Charsets.UTF_8)
        assertTrue("Pond modal must mount strictly inside if (pondWorldOpen) for 0B closed disposal", hostSrc.contains("if (pondWorldOpen)"))
        assertTrue(hostSrc.substringAfter("if (pondWorldOpen) {")
            .substringBefore("GoosePondWorldModalHost(")
            .contains("RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)"))
        assertTrue(hostSrc.contains("GoosePondWorldModalHost("))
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

        // Verify BiohackStoreProvider.get(context) executes strictly inside withContext(Dispatchers.IO)
        val overlayFile = File(locateAppDir(), "src/main/java/com/noop/ui/twin/GoosePondWorldOverlay.kt")
        val src = overlayFile.readText(Charsets.UTF_8)
        val ioBlockRegex = Regex("""withContext\(Dispatchers\.IO\)\s*\{[^}]*BiohackStoreProvider\.get\(context\)""", RegexOption.DOT_MATCHES_ALL)
        assertTrue(
            "BiohackStoreProvider.get(context) must be called inside withContext(Dispatchers.IO)",
            ioBlockRegex.containsMatchIn(src),
        )
        assertTrue(
            "unlockedCount state must initialize via initialUnlockedLandmarkCount(holder)",
            src.contains("initialUnlockedLandmarkCount(holder)"),
        )
    }

    @Test
    fun r3_neuralObsidianPondContractsEnforceSurfaceVoidHairlineZeroMonoAndBioluminescence() {
        val appDir = locateAppDir()
        val twinDir = File(appDir, "src/main/java/com/noop/ui/twin")
        val overlayFile = File(twinDir, "GoosePondWorldOverlay.kt")
        val hudFile = File(twinDir, "GoosePondHud.kt")
        val slabFile = File(twinDir, "GooseSymbioteCoachSlab.kt")
        val sceneFile = File(twinDir, "GoosePondScene.kt")
        val synthFile = File(twinDir, "GoosePiezoSynth.kt")

        val tokenGuard = GooseTokenBoundaryTest()
        val copyGuard = GooseNoForgeBounceGuardTest()
        val monoRegex = Regex("""\b(?:GooseMonoFamily|MonoMetric|MonoValue|MonoValueStrong|MonoLabel|MonoCaption|MonoTick)\b""")

        for (file in listOf(overlayFile, hudFile, slabFile, sceneFile, synthFile)) {
            val src = file.readText(Charsets.UTF_8)
            assertTrue(
                "Raw color violations in ${file.name}",
                tokenGuard.scanFileForRawColorViolations(file.name, src, allowInsideGoosePrimitives = false).isEmpty(),
            )
            assertEquals(
                "Zero raw fontSize = ...sp allowed in ${file.name}",
                0,
                tokenGuard.countRawFontSizeSpOverrides(src, allowInsideGooseType = false),
            )
            assertTrue(
                "C16 banned copy in ${file.name}",
                copyGuard.scanStringLiteralsForBannedCopy(file.name, src).isEmpty(),
            )
            assertFalse("Zero Mono* allowed in ${file.name}", monoRegex.containsMatchIn(src))
        }

        val overlaySrc = overlayFile.readText(Charsets.UTF_8)
        assertTrue(overlaySrc.contains("surfaceVoid"))
        assertTrue(overlaySrc.contains("bioluminescentColor: Color = Color.Unspecified"))
        assertFalse("GoosePondWorldOverlay.kt must never use runCatching", overlaySrc.contains("runCatching"))

        val hudSrc = hudFile.readText(Charsets.UTF_8)
        assertTrue(hudSrc.contains("surfaceVoid"))
        assertTrue(hudSrc.contains("0.5.dp"))
        assertTrue(hudSrc.contains("borderGraticule"))
        assertFalse("GoosePondHud.kt must not use GooseShapes.Pill", hudSrc.contains("GooseShapes.Pill"))

        val slabSrc = slabFile.readText(Charsets.UTF_8)
        assertTrue(slabSrc.contains("surfaceVoid"))
        assertTrue(slabSrc.contains("0.5.dp"))
        assertTrue(slabSrc.contains("borderGraticule"))
        assertFalse("GooseSymbioteCoachSlab.kt must not use GooseShapes.Pill", slabSrc.contains("GooseShapes.Pill"))

        val sceneSrc = sceneFile.readText(Charsets.UTF_8)
        assertTrue(sceneSrc.contains("surfaceVoid"))
        assertTrue(sceneSrc.contains("0.5.dp"))
        assertTrue(sceneSrc.contains("borderGraticule"))
        assertTrue(sceneSrc.contains("lineNow"))
        assertTrue(sceneSrc.contains("LocalGooseReducedMotion"))

        // Bioluminescent tint resolution: explicit override > caffeine > ethanol > active trial > sleep > fallback
        val tokens = GooseDarkTokens
        val custom = tokens.compoundPalette[0]
        assertEquals(custom, resolvePondBioluminescentColor(sampleSnapshot(), tokens, overrideColor = custom))
        assertEquals(
            GooseCompoundColors.forCompound(PkCompoundCatalog.CAFFEINE.id, tokens),
            resolvePondBioluminescentColor(sampleSnapshot().copy(caffeineActiveNowMg = 65.0), tokens),
        )
        assertEquals(
            GooseCompoundColors.forCompound(PkCompoundCatalog.ETHANOL.id, tokens),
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

        val overlaySrc = File(locateAppDir(), "src/main/java/com/noop/ui/twin/GoosePondWorldOverlay.kt").readText()
        assertTrue(overlaySrc.contains("GoosePiezoPatch.WATER_PLOP"))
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
        val hudSrc = File(locateAppDir(), "src/main/java/com/noop/ui/twin/GoosePondHud.kt").readText()
        assertFalse("GoosePondHud must not hide labels on fontScale >= 1.15f", hudSrc.contains("density.fontScale >= 1.15f"))
        assertFalse("GoosePondHud must never pass .takeUnless { compact } to hide action labels", hudSrc.contains(".takeUnless"))

        var fontScaleState by mutableFloatStateOf(1.0f)
        var dockSize by mutableStateOf(IntSize.Zero)
        compose.setContent {
            GooseTheme {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = fontScaleState)) {
                    GoosePondHud(
                        snapshot = snap,
                        plan = plan,
                        isNight = true,
                        landscape = false,
                        inspectOpen = false,
                        weather = PondWeather.Still,
                        dockSize = dockSize,
                        onDockSize = { dockSize = it },
                        onFeed = {},
                        onHonk = {},
                        onWeather = {},
                        onInspect = {},
                        onDismiss = {},
                        inspect = {},
                    )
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
                                holder.handleSceneHit(hit, feed, snap, plan)
                                if (hit is PondSceneHit.Landmark) inspectOpen = true
                                tickState.intValue = (tickState.intValue + 1) and 0x7FFF
                            },
                            onDismiss = {},
                            inspect = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val sceneBounds = compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove")
            .fetchSemanticsNode().boundsInRoot
        val feedBounds = compose.onNodeWithContentDescription("Feed").fetchSemanticsNode().boundsInRoot
        val marginPx = with(compose.density) { PondHudMargin.roundToPx() }
        val dockPadPx = with(compose.density) { 4.dp.roundToPx() }
        val dockHeightPx = feedBounds.height.roundToInt() + dockPadPx
        val projection = PondSceneProjection.create(
            sceneBounds.width.roundToInt(),
            sceneBounds.height.roundToInt(),
            reserveBottom = dockHeightPx + 2 * marginPx,
        )!!

        // Drag finger across playable cove water -> caustic wake trail + tracking
        val dragStart = projection.project(68f, 64f)
        val dragEnd = projection.project(122f, 65f)
        compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove").performTouchInput {
            swipe(Offset(dragStart.x, dragStart.y), Offset(dragEnd.x, dragEnd.y), durationMillis = 120L)
        }
        compose.waitForIdle()
        assertTrue("Expected water drag wake samples from swipe, got $dragEvents", dragEvents > 0)
        assertTrue(holder.activeDragWakeCount() > 0)

        // Tap landmark -> focuses landmark, steers goose, and opens inspector (inspectOpen = true)
        val shrineAnchor = PondLandmarkId.MOON_SHRINE.defaultSlot
        val shrineScreen = projection.project(shrineAnchor.anchorX.toFloat(), shrineAnchor.anchorY.toFloat())
        compose.onNodeWithContentDescription("Pocket Pond 192 by 120 biometric cove").performTouchInput {
            click(Offset(shrineScreen.x, shrineScreen.y))
        }
        compose.waitForIdle()
        assertEquals(PondInspectorFocus.Landmark(PondLandmarkId.MOON_SHRINE), holder.focus)
        assertTrue("Tapping landmark must open telemetry inspector", inspectOpenState)

        // Static drawWithCache remember keys must exclude tick/holder/weather/hoveredLandmark
        val sceneSrc = File(locateAppDir(), "src/main/java/com/noop/ui/twin/GoosePondScene.kt").readText()
        val drawCacheRemember = sceneSrc.substringAfter("val drawing = remember(").substringBefore(") {")
        assertFalse(drawCacheRemember.contains("tick"))
        assertFalse(drawCacheRemember.contains("holder"))
        assertFalse(drawCacheRemember.contains("weather"))
        assertFalse(drawCacheRemember.contains("hoveredLandmark"))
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
