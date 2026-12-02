package com.noop.ui.goose.twin

import android.content.Context
import androidx.compose.runtime.mutableIntStateOf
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
import com.noop.biohack.twin.PondTapTargetKind
import com.noop.biohack.twin.QuipPortal
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinRecoveryTier
import com.noop.biohack.twin.TwinWearStatus
import com.noop.core.CoreRead
import com.noop.data.WorkoutRow
import com.noop.ui.goose.GooseNoForgeBounceGuardTest
import com.noop.ui.goose.GooseTokenBoundaryTest
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Contract & regression suite for `RC-H12.2` Pocket Pond World (`GoosePondWorldOverlay`,
 * long-press hook in `GooseTwinDialAperture`, modal occlusion `0 fps` gate, off-Main unlock
 * projection, portal bus routing, and `C14`/`C16` source hygiene).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GoosePondWorldContractTest {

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
        return requireNotNull(candidates.firstOrNull { File(it, "src/main/java/com/noop/ui/goose/twin").isDirectory }) {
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
        val hud = File(locateAppDir(), "src/main/java/com/noop/ui/goose/twin/GoosePondHud.kt").readText()
        val inspect = hud.substringAfter("if (inspectOpen) {").substringBefore("inspect()")
        val panelSurface = Regex("""\.pondHudSurface\(\s*shape\s*=\s*GooseShapes\.(Card|Panel|Sheet)\s*,?\s*\)""")
        assertTrue("Inspect needs a card or panel surface so its corners do not clip the content", panelSurface.containsMatchIn(inspect))
    }

    @Test
    fun pondOverlayAndHostPassTokenBoundaryZeroRawSpC16CopyAndLifecycleDisposalContracts() {
        val appDir = locateAppDir()
        val twinDir = File(appDir, "src/main/java/com/noop/ui/goose/twin")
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
        val overlayFile = File(locateAppDir(), "src/main/java/com/noop/ui/goose/twin/GoosePondWorldOverlay.kt")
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
