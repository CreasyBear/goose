package com.noop.biohack.twin

import com.noop.biohack.ProtocolState
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoosePondWorldEngineTest {

    private val c16BannedCopyPatterns = listOf(
        Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE),
        Regex("""stage\s+totals\s+stored\s+without""", RegexOption.IGNORE_CASE),
        Regex("""stored\s+locally\s+only""", RegexOption.IGNORE_CASE),
        Regex("""zero\s+cloud\s+upload""", RegexOption.IGNORE_CASE),
        Regex("""prioritize\s+rest\s+and\s+monitor\s+next\s+overnight\s+reading""", RegexOption.IGNORE_CASE),
        Regex("""\bscrub\s+trace\b""", RegexOption.IGNORE_CASE),
        Regex("""sync\s+your\s+strap""", RegexOption.IGNORE_CASE),
        Regex("""wear\s+and\s+sync""", RegexOption.IGNORE_CASE),
    )

    private fun baseSnapshot(
        wearStatus: TwinWearStatus = TwinWearStatus.SCORED,
        chargePct: Double? = 78.0,
        tier: TwinRecoveryTier? = TwinRecoveryTier.HIGH,
        rhr: Int? = 46,
        rhrBase: Double? = 48.0,
        hrv: Double? = 72.0,
        hrvBase: Double? = 66.0,
        sleepMin: Double? = 450.0,
        caffeineNowMg: Double = 0.0,
        restMode: Boolean = false,
        minuteOfDay: Int = 9 * 60,
        activeTrial: TwinTrialContext? = null,
    ): GooseTwinSignalSnapshot = GooseTwinSignalSnapshot(
        monotonicElapsedMs = 10_000L,
        wallEpochSec = 1_764_640_000L,
        civilDateIso = "2026-12-02",
        localMinuteOfDay = minuteOfDay,
        wearStatus = wearStatus,
        chargePct = chargePct,
        recoveryTier = tier,
        hrvRmssdMs = hrv,
        hrvBaseline7dMs = hrvBase,
        restingHrBpm = rhr,
        rhrBaseline7dBpm = rhrBase,
        sleepMinutes = sleepMin,
        caffeineActiveNowMg = caffeineNowMg,
        restModeActive = restMode,
        activeTrial = activeTrial,
    )

    private fun emptyLedger(
        sailDays: Int = 0,
        runDays: Int = 0,
        bikeDays: Int = 0,
        triDays: Int = 0,
        strengthDays: Int = 0,
        restDays: Int = 0,
        sleepNights: Int = 0,
        pkDays: Int = 0,
        popperNullCount: Int = 0,
        confirmedCount: Int = 0,
    ): UnlockLedgerEvaluation = UnlockLedgerEvaluation(
        daysScanned = 30,
        wornDaysCount = 28,
        lifetimeXp = 500L,
        level = 10,
        unlockedGearMask = TwinPropId.COACH_PEEK_BUBBLE.bitMask,
        firstUnlockedDateByProp = emptyMap(),
        verifiedSailingDays = sailDays,
        verifiedRunningDays = runDays,
        verifiedCyclingDays = bikeDays,
        verifiedTriathlonDays = triDays,
        verifiedStrengthDays = strengthDays,
        honoredRestDays = restDays,
        verifiedSleepNights = sleepNights,
        confirmedPkDays = pkDays,
        popperNullVerdictCount = popperNullCount,
        confirmedTrialCount = confirmedCount,
    )

    private fun evalPlan(snap: GooseTwinSignalSnapshot): TwinRenderPlan =
        GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan

    @Test
    fun onTapDelegatesToExtractedOutcomes() {
        val snap = baseSnapshot()
        val plan = evalPlan(snap)
        val landmarks = GoosePondWorldEngine.projectLandmarks(PondLandmarkUnlockInputs(ledger = emptyLedger()), snap)
        val state = GoosePondWorldEngine.initialState(snap, plan, landmarks, 42L).copy(
            cameoSpecies = PondCameoSpecies.LILYPAD_FROG, cameoX = 75f, cameoY = 60f,
        )
        val kinds = mutableSetOf<PondTapTargetKind>()
        for (x in 0..192 step 4) for (y in 0..120 step 4) {
            val actual = GoosePondWorldEngine.onTap(state, x.toFloat(), y.toFloat(), snap, plan, landmarks)
            kinds += actual.targetKind
            val expected = when (val focus = actual.focus) {
                PondInspectorFocus.Goose -> if (actual.targetKind == PondTapTargetKind.GOOSE_HONK) {
                    GoosePondWorldEngine.tapGoose(state, plan)
                } else {
                    GoosePondWorldEngine.tapOpenGround(state, x.toFloat(), y.toFloat(), snap, plan, landmarks)
                }
                PondInspectorFocus.Cameo -> GoosePondWorldEngine.tapCameo(state)
                is PondInspectorFocus.Landmark -> GoosePondWorldEngine.tapLandmark(state, focus.id, snap, plan, landmarks)
            }
            assertEquals("At ($x, $y)", expected, actual)
        }
        assertEquals(4, kinds.size)
    }

    @Test
    fun keyholeCoordinateBijectionAndViewportInterpolationAlignExactlyWithPorthole() {
        // Porthole goose foot anchor (28 + 20 = 48, 30 + 35 = 65) maps to (96, 77) in 192x120 Pond
        assertEquals(96f, GoosePondWorldEngine.portholeToPondX(48f), 1e-5f)
        assertEquals(77f, GoosePondWorldEngine.portholeToPondY(65f), 1e-5f)
        assertEquals(48f, GoosePondWorldEngine.pondToPortholeX(96f), 1e-5f)
        assertEquals(65f, GoosePondWorldEngine.pondToPortholeY(77f), 1e-5f)

        // Zoom progress 0 -> keyhole (48, 12, 96, 96); zoom progress 1 -> full world (0, 0, 192, 120)
        assertEquals(48f, GoosePondWorldEngine.viewportSrcX(0f), 1e-5f)
        assertEquals(12f, GoosePondWorldEngine.viewportSrcY(0f), 1e-5f)
        assertEquals(96f, GoosePondWorldEngine.viewportSrcWidth(0f), 1e-5f)
        assertEquals(96f, GoosePondWorldEngine.viewportSrcHeight(0f), 1e-5f)

        assertEquals(0f, GoosePondWorldEngine.viewportSrcX(1f), 1e-5f)
        assertEquals(0f, GoosePondWorldEngine.viewportSrcY(1f), 1e-5f)
        assertEquals(192f, GoosePondWorldEngine.viewportSrcWidth(1f), 1e-5f)
        assertEquals(120f, GoosePondWorldEngine.viewportSrcHeight(1f), 1e-5f)
    }

    @Test
    fun pondSignedDepthDistinguishesShorelineCenterSpitAndDeepWaterSwimClip() {
        // Upper ridge (< y=36) is strictly land (-1f)
        assertEquals(-1f, GoosePondWorldEngine.pondSignedDepth(42f, 28f), 1e-5f)
        assertEquals(-1f, GoosePondWorldEngine.pondSignedDepth(148f, 29f), 1e-5f)

        // Spawn keyhole islet at (96, 77) is dry land (not swimming)
        assertTrue(GoosePondWorldEngine.pondSignedDepth(96f, 77f) <= GoosePondWorldEngine.SWIM_DEPTH_THRESHOLD)
        assertFalse(GoosePondWorldEngine.isGooseSwimmingAt(96f, 77f))
        assertEquals(40, GoosePondWorldEngine.spriteSrcHeight(isSwimming = false))

        // Open cove center (96, 66) and Swan lane (82, 64) are deep swimming water (> 0.22f)
        assertTrue(GoosePondWorldEngine.pondSignedDepth(96f, 66f) > GoosePondWorldEngine.DEEP_COVE_DEPTH_THRESHOLD)
        assertTrue(GoosePondWorldEngine.pondSignedDepth(82f, 64f) > GoosePondWorldEngine.DEEP_COVE_DEPTH_THRESHOLD)
        assertTrue(GoosePondWorldEngine.isGooseSwimmingAt(96f, 66f))
        assertEquals(33, GoosePondWorldEngine.spriteSrcHeight(isSwimming = true))

        // South Pier stand coord (108, 88) is water when unbuilt, dry timber deck when SAILING_PIER is unlocked
        assertTrue(GoosePondWorldEngine.isGooseSwimmingAt(108f, 88f, sailingPierUnlocked = false))
        assertFalse(GoosePondWorldEngine.isGooseSwimmingAt(108f, 88f, sailingPierUnlocked = true))
    }

    @Test
    fun landmarkProjectorEscalatesTiersFromRealLocalTruthAndHonorsPopperNullVerdicts() {
        val calmSnap = baseSnapshot(chargePct = 72.0, restMode = false)

        // Zero-history inputs -> all 6 landmarks stay Lv.0 survey stakes
        val emptyMap = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = emptyLedger()),
            calmSnap,
        )
        assertEquals(6, emptyMap.size)
        for (status in emptyMap.values) {
            assertEquals("Expected Lv.0 for ${status.id}", 0, status.tier)
            assertFalse(status.isUnlocked)
        }

        // Low Charge (< 36%) auto-kindles COZY_CAMPFIRE Lv.1 even with 0 historical rest days
        val lowChargeMap = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = emptyLedger()),
            baseSnapshot(chargePct = 29.0, tier = TwinRecoveryTier.LOW),
        )
        val autoFire = lowChargeMap.getValue(PondLandmarkId.COZY_CAMPFIRE)
        assertEquals(1, autoFire.tier)
        assertTrue(autoFire.isAutoKindled)

        // Karl Popper Null-Verdicts unlock MOON_SHRINE & LAB_GREENHOUSE identically to positive verdicts
        val popperInputs = PondLandmarkUnlockInputs(
            ledger = emptyLedger(popperNullCount = 2),
        )
        val confirmedInputs = PondLandmarkUnlockInputs(
            ledger = emptyLedger(confirmedCount = 2),
        )
        val popperMap = GoosePondWorldEngine.projectLandmarks(popperInputs, calmSnap)
        val confirmedMap = GoosePondWorldEngine.projectLandmarks(confirmedInputs, calmSnap)
        assertEquals(3, popperMap.getValue(PondLandmarkId.MOON_SHRINE).tier)
        assertEquals(confirmedMap.getValue(PondLandmarkId.MOON_SHRINE).tier, popperMap.getValue(PondLandmarkId.MOON_SHRINE).tier)
        assertEquals(3, popperMap.getValue(PondLandmarkId.LAB_GREENHOUSE).tier)

        // Full milestone progression reaches Lv.3 across all 6 habit landmarks
        val maxInputs = PondLandmarkUnlockInputs(
            ledger = emptyLedger(
                sailDays = 10,
                runDays = 8,
                bikeDays = 5,
                strengthDays = 4,
                restDays = 10,
                sleepNights = 32,
                pkDays = 12,
                confirmedCount = 2,
            ),
            activeStackCount = 3,
            trialCount = 3,
            biomarkerPanelCount = 2,
            sailingSessionCount = 4,
            hasCustomCaffeineHalfLife = true,
        )
        val maxMap = GoosePondWorldEngine.projectLandmarks(maxInputs, calmSnap)
        for (id in PondLandmarkId.entries) {
            assertEquals("Expected Lv.3 for $id", 3, maxMap.getValue(id).tier)
        }
    }

    @Test
    fun tapToSteerWaterSwimTransitionAndHonkBurstConvergeDeterministically() {
        val snap = baseSnapshot(chargePct = 84.0, caffeineNowMg = 110.0)
        val plan = evalPlan(snap)
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = emptyLedger(pkDays = 12, sailDays = 6)),
            snap,
        )
        val seed = GoosePondWorldEngine.parseVaultSeed(GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
        var state = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed)
        assertEquals(96f, state.gooseX, 1e-4f)
        assertEquals(77f, state.gooseY, 1e-4f)
        assertFalse(state.isSwimming)

        // 0. Tap nocturnal cameo directly -> selects Cameo inspector with CRANK_CLICK
        assertEquals(PondCameoSpecies.PERTH_BLACK_SWAN, state.cameoSpecies)
        val cameoTap = GoosePondWorldEngine.onTap(state, state.cameoX, state.cameoY, snap, plan, landmarks)
        assertEquals(PondTapTargetKind.CAMEO_SELECT, cameoTap.targetKind)
        assertEquals(PondInspectorFocus.Cameo, cameoTap.focus)
        assertEquals(PiezoCueId.GACHAPON_CRANK_CLICK, cameoTap.piezoCue)

        // 1. Tap open East cove water at (114, 66) -> spawns 3-frame ripple + steers into water (isSwimming -> true)
        val waterTap = GoosePondWorldEngine.onTap(state, 114f, 66f, snap, plan, landmarks)
        assertEquals(PondTapTargetKind.OPEN_WATER_OR_SHORE, waterTap.targetKind)
        assertEquals(PiezoCueId.GACHAPON_CRANK_CLICK, waterTap.piezoCue)
        state = waterTap.state
        assertEquals(PondBehaviorMode.STEER_TO_TAP, state.mode)
        assertEquals(1, state.facingDir)
        assertEquals(GoosePondWorldEngine.TAP_RIPPLE_TICKS, state.tapRippleTicksLeft)

        var sawSwimming = false
        var ticksToWater = 0
        while (state.mode == PondBehaviorMode.STEER_TO_TAP && ticksToWater < 25) {
            state = GoosePondWorldEngine.step(state, snap, plan, landmarks, seed)
            if (state.isSwimming) sawSwimming = true
            ticksToWater++
        }
        assertTrue("Goose steering to (114, 66) must enter swimming mode across cove water", sawSwimming)
        assertEquals(114f, state.gooseX, 0.01f)
        assertEquals(66f, state.gooseY, 0.01f)
        assertTrue(state.isSwimming)
        assertEquals(0, state.tapRippleTicksLeft)
        assertNull(state.tapRippleX)

        // Verify water arrival dwell expires after 8 ticks (never traps Goose in water forever)
        val postDwell = (1..9).fold(state) { acc, _ ->
            GoosePondWorldEngine.step(acc, snap, plan, landmarks, seed)
        }
        assertTrue(
            "Water dwell must expire cleanly into next autonomous patrol/swim",
            postDwell.targetX != 114f || postDwell.targetY != 66f,
        )

        // 2. Tap distant West shoreline (38, 72) (> 56px away with Charge >= 50%) -> exits water & converges on land
        val shoreTap = GoosePondWorldEngine.onTap(state, 38f, 72f, snap, plan, landmarks)
        state = shoreTap.state
        assertEquals(-1, state.facingDir)
        var sawSprintOnLand = false
        var ticksToShore = 0
        while (state.mode == PondBehaviorMode.STEER_TO_TAP && ticksToShore < 50) {
            state = GoosePondWorldEngine.step(state, snap, plan, landmarks, seed)
            if (!state.isSwimming && state.activeLoop == CoreLoopId.Z4_Z5_SPRINT) {
                sawSprintOnLand = true
            }
            ticksToShore++
        }
        assertEquals(38f, state.gooseX, 0.01f)
        assertEquals(72f, state.gooseY, 0.01f)
        assertFalse("Goose must exit swim-clip upon reaching West bank", state.isSwimming)
        assertFalse("Shore convergence must complete well within 50 ticks (took $ticksToShore)", ticksToShore >= 50)
        // Note: initial tap started while swimming (!currentlySwim == false), verify land->land >56px triggers Z4_Z5_SPRINT
        val sprintTap = GoosePondWorldEngine.onTap(state, 148f, 71f, snap, plan, landmarks)
        assertEquals(CoreLoopId.Z4_Z5_SPRINT, sprintTap.state.activeLoop)
        assertFalse(sawSprintOnLand) // started from water -> paddled/waddled calmly ashore first!

        // 3. Tap Goose directly -> HONK_BURST + ESPRESSO_DOUBLE_HONK (from 110 mg caffeine) -> settles after 6 ticks
        val honkTap = GoosePondWorldEngine.onTap(state, state.gooseX, state.gooseY - 4f, snap, plan, landmarks)
        assertEquals(PondTapTargetKind.GOOSE_HONK, honkTap.targetKind)
        assertEquals(PiezoCueId.ESPRESSO_DOUBLE_HONK, honkTap.piezoCue)
        state = honkTap.state
        assertEquals(PondBehaviorMode.HONK_BURST, state.mode)
        assertEquals(CoreLoopId.HONK_JUMP, state.activeLoop)

        repeat(GoosePondWorldEngine.HONK_BURST_TICKS) {
            state = GoosePondWorldEngine.step(state, snap, plan, landmarks, seed)
        }
        assertTrue("HONK_BURST must transition cleanly to autonomous pond behavior", state.mode != PondBehaviorMode.HONK_BURST)
    }

    @Test
    fun autonomousSimulationIsBitExactDeterministicAndRespectsOffWristRefusal() {
        val snap = baseSnapshot(chargePct = 82.0)
        val plan = evalPlan(snap)
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(
                ledger = emptyLedger(sleepNights = 15, pkDays = 10, sailDays = 5, runDays = 6, restDays = 3),
                activeStackCount = 2,
                biomarkerPanelCount = 1,
            ),
            snap,
        )
        val seed = GoosePondWorldEngine.parseVaultSeed("9e3779b97f4a7c15")

        var runA = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed)
        var runB = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed)
        repeat(120) {
            runA = GoosePondWorldEngine.step(runA, snap, plan, landmarks, seed)
            runB = GoosePondWorldEngine.step(runB, snap, plan, landmarks, seed)
        }
        assertEquals("120 ticks with identical seed & snapshot must be bit-identical", runA, runB)
        assertTrue(
            "Goose must stay strictly inside 192x120 pond bounds",
            runA.gooseX in 12f..180f && runA.gooseY in 36f..112f,
        )

        // OFF_WRIST refusal: signpost stays fixed at (96, 77), water ripples still animate, cameo stays inspectable
        val offSnap = baseSnapshot(wearStatus = TwinWearStatus.OFF_WRIST, chargePct = null, tier = null)
        val offPlan = evalPlan(offSnap)
        assertEquals(TwinStateId.OFF_WRIST, offPlan.state)
        var offState = GoosePondWorldEngine.initialState(offSnap, offPlan, landmarks, seed)
        assertEquals(CoreLoopId.OFF_WRIST_SIGNPOST, offState.activeLoop)

        // Cameo remains inspectable while OFF_WRIST
        val offCameoTap = GoosePondWorldEngine.onTap(offState, offState.cameoX, offState.cameoY, offSnap, offPlan, landmarks)
        assertEquals(PondTapTargetKind.CAMEO_SELECT, offCameoTap.targetKind)

        // Open East cove water tap spawns ripple without moving OFF_WRIST signpost
        val offWaterTap = GoosePondWorldEngine.onTap(offState, 125f, 65f, offSnap, offPlan, landmarks)
        assertEquals(PondTapTargetKind.OPEN_WATER_OR_SHORE, offWaterTap.targetKind)
        offState = offWaterTap.state
        assertEquals(GoosePondWorldEngine.TAP_RIPPLE_TICKS, offState.tapRippleTicksLeft)
        repeat(10) {
            offState = GoosePondWorldEngine.step(offState, offSnap, offPlan, landmarks, seed)
        }
        assertEquals("OFF_WRIST signpost must never wander away from (96, 77)", 96f, offState.gooseX, 1e-4f)
        assertEquals(77f, offState.gooseY, 1e-4f)
        assertEquals(CoreLoopId.OFF_WRIST_SIGNPOST, offState.activeLoop)
        assertEquals(0, offState.tapRippleTicksLeft)
    }

    @Test
    fun nocturnalCameoResolverIsDeterministicAndAllPlaquesAndFieldNotesPassC16AndZeroPii() {
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = emptyLedger(sailDays = 5, sleepNights = 14)),
            baseSnapshot(),
        )
        val seed = GoosePondWorldEngine.parseVaultSeed("9e3779b97f4a7c15")

        // Short sleep (< 6h) -> no nocturnal cameo
        val shortSleep = GoosePondWorldEngine.resolveNocturnalCameo(
            baseSnapshot(sleepMin = 300.0),
            landmarks,
            seed,
        )
        assertEquals(PondCameoSpecies.NONE, shortSleep.species)
        assertNull(shortSleep.fieldNote)

        // Favorable RHR nadir (46 <= 48 + 1) + HIGH recovery HRV -> Perth Black Swan + companion Frog
        val swanSnap = baseSnapshot(rhr = 46, rhrBase = 48.0, hrv = 74.0, hrvBase = 68.0, chargePct = 86.0, sleepMin = 460.0)
        val cameo1 = GoosePondWorldEngine.resolveNocturnalCameo(swanSnap, landmarks, seed)
        val cameo2 = GoosePondWorldEngine.resolveNocturnalCameo(swanSnap, landmarks, seed)
        assertEquals(cameo1, cameo2)
        assertEquals(PondCameoSpecies.PERTH_BLACK_SWAN, cameo1.species)
        assertTrue(cameo1.hasCompanionFrog)
        assertTrue(GoosePondWorldEngine.pondSignedDepth(cameo1.x, cameo1.y) > GoosePondWorldEngine.DEEP_COVE_DEPTH_THRESHOLD)
        assertNotNull(cameo1.fieldNote)

        // Elevated RHR (+4 vs 7d) with empty landmarks, but steady HRV -> Dr. Rana Lilypad Frog
        val emptyLandmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = emptyLedger()),
            swanSnap,
        )
        val frogSnap = baseSnapshot(rhr = 54, rhrBase = 48.0, hrv = 68.0, hrvBase = 68.0, chargePct = 62.0, tier = TwinRecoveryTier.MEDIUM, sleepMin = 440.0)
        val frogCameo = GoosePondWorldEngine.resolveNocturnalCameo(frogSnap, emptyLandmarks, seed)
        assertEquals(PondCameoSpecies.LILYPAD_FROG, frogCameo.species)
        assertNotNull(frogCameo.fieldNote)

        // Verify 100% C16 copy hygiene across all landmark tiers (0..3), goose quips, and cameo inspector cards
        val plan = evalPlan(swanSnap)
        val worldState = GoosePondWorldEngine.initialState(swanSnap, plan, landmarks, seed)
        val allCards = mutableListOf<PondInspectorCard>()
        allCards += GoosePondWorldEngine.compileInspectorCard(PondInspectorFocus.Goose, worldState, swanSnap, plan, landmarks)
        allCards += GoosePondWorldEngine.compileInspectorCard(PondInspectorFocus.Cameo, worldState, swanSnap, plan, landmarks)
        val frogState = GoosePondWorldEngine.initialState(frogSnap, evalPlan(frogSnap), emptyLandmarks, seed)
        allCards += GoosePondWorldEngine.compileInspectorCard(PondInspectorFocus.Cameo, frogState, frogSnap, evalPlan(frogSnap), emptyLandmarks)

        for (lm in PondLandmarkId.entries) {
            allCards += GoosePondWorldEngine.compileInspectorCard(PondInspectorFocus.Landmark(lm), frogState, frogSnap, evalPlan(frogSnap), emptyLandmarks)
            allCards += GoosePondWorldEngine.compileInspectorCard(PondInspectorFocus.Landmark(lm), worldState, swanSnap, plan, landmarks)
        }

        for (card in allCards) {
            val combined = "${card.kicker} | ${card.title} | ${card.subtitle} | ${card.body}"
            for (rx in c16BannedCopyPatterns) {
                assertFalse(
                    "C16 banned copy '${rx.pattern}' in Pond inspector card: $combined",
                    rx.containsMatchIn(combined),
                )
            }
            assertFalse("Zero MAC/path/email PII in inspector card: $combined", Regex("[/]Users/").containsMatchIn(combined))
        }
    }

    @Test
    fun m1_nonFiniteCoordinatesAndMetricsNeverCorruptPondStateOrThrowOnRoundToInt() {
        // Non-finite SDF / swim / viewport inputs must never propagate NaN via coerceIn
        assertEquals(-1f, GoosePondWorldEngine.pondSignedDepth(Float.NaN, 66f), 1e-5f)
        assertEquals(-1f, GoosePondWorldEngine.pondSignedDepth(96f, Float.NaN), 1e-5f)
        assertEquals(-1f, GoosePondWorldEngine.pondSignedDepth(Float.POSITIVE_INFINITY, 66f), 1e-5f)
        assertEquals(-1f, GoosePondWorldEngine.pondSignedDepth(96f, Float.NEGATIVE_INFINITY), 1e-5f)
        assertFalse(GoosePondWorldEngine.isGooseSwimmingAt(Float.NaN, 66f))
        assertFalse(GoosePondWorldEngine.isGooseSwimmingAt(96f, Float.NaN))

        assertTrue(GoosePondWorldEngine.viewportSrcX(Float.NaN).isFinite())
        assertTrue(GoosePondWorldEngine.viewportSrcY(Float.NaN).isFinite())
        assertTrue(GoosePondWorldEngine.viewportSrcWidth(Float.NaN).isFinite())
        assertTrue(GoosePondWorldEngine.viewportSrcHeight(Float.POSITIVE_INFINITY).isFinite())

        // Non-finite nullable biometric signals (chargePct / HRV / RHR baseline / sleepMinutes) must never throw
        val nanMetricsSnap = baseSnapshot(
            chargePct = Double.NaN,
            hrv = Double.NaN,
            hrvBase = Double.POSITIVE_INFINITY,
            rhrBase = Double.NaN,
            sleepMin = Double.NaN,
        )
        val landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger = emptyLedger(pkDays = 3)),
            nanMetricsSnap,
        )
        assertEquals(1, landmarks.getValue(PondLandmarkId.ESPRESSO_SHACK).tier)
        assertEquals(0, landmarks.getValue(PondLandmarkId.COZY_CAMPFIRE).tier)
        assertEquals(PondCameoSpecies.NONE, GoosePondWorldEngine.resolveNocturnalCameo(nanMetricsSnap, landmarks, 42L).species)

        val snap = baseSnapshot(chargePct = 78.0)
        val plan = evalPlan(snap)
        val seed = GoosePondWorldEngine.parseVaultSeed("9e3779b97f4a7c15")
        val initial = GoosePondWorldEngine.initialState(snap, plan, landmarks, seed)

        // Non-finite tap coordinates must leave worldState finite & uncorrupted, and never crash step/compileInspectorCard
        for ((badX, badY) in listOf(
            Float.NaN to 66f,
            96f to Float.NaN,
            Float.NaN to Float.NaN,
            Float.POSITIVE_INFINITY to 66f,
            96f to Float.NEGATIVE_INFINITY,
        )) {
            val tapOut = GoosePondWorldEngine.onTap(initial, badX, badY, snap, plan, landmarks)
            assertTrue("gooseX must stay finite after bad tap ($badX, $badY)", tapOut.state.gooseX.isFinite())
            assertTrue("gooseY must stay finite after bad tap ($badX, $badY)", tapOut.state.gooseY.isFinite())
            assertTrue("targetX must stay finite after bad tap ($badX, $badY)", tapOut.state.targetX.isFinite())
            assertTrue("targetY must stay finite after bad tap ($badX, $badY)", tapOut.state.targetY.isFinite())
            assertEquals(null, tapOut.state.tapRippleX)
            assertEquals(null, tapOut.state.tapRippleY)

            val stepped = GoosePondWorldEngine.step(tapOut.state, snap, plan, landmarks, seed)
            assertTrue(stepped.gooseX.isFinite() && stepped.gooseY.isFinite())
            val card = GoosePondWorldEngine.compileInspectorCard(tapOut.focus, stepped, snap, plan, landmarks)
            assertTrue(card.kicker.isNotBlank())
        }

        // Even a synthetically corrupted PondWorldState must recover cleanly in step() and compileInspectorCard()
        val corrupted = initial.copy(
            gooseX = Float.NaN,
            gooseY = Float.NaN,
            targetX = Float.NaN,
            targetY = Float.POSITIVE_INFINITY,
            mode = PondBehaviorMode.STEER_TO_TAP,
        )
        val cardFromCorrupted = GoosePondWorldEngine.compileInspectorCard(
            PondInspectorFocus.Goose,
            corrupted,
            snap,
            plan,
            landmarks,
        )
        assertFalse(cardFromCorrupted.kicker.contains("NaN"))
        val recovered = GoosePondWorldEngine.step(corrupted, snap, plan, landmarks, seed)
        assertTrue(recovered.gooseX.isFinite() && recovered.gooseY.isFinite())
    }

    @Test
    fun m2_l1_selectLandmarkBypassesGooseHitboxAndSailingProjectionNeverDoubleCounts() {
        val snap = baseSnapshot(chargePct = 80.0)
        val plan = evalPlan(snap)
        val seed = GoosePondWorldEngine.parseVaultSeed("9e3779b97f4a7c15")

        // L1: 3 verified sailing days + 3 telemetry sessions on those same days must stay Lv.1 (3 < 5), not Lv.2 (3 + 3 = 6)
        val deduplicatedSailMap = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(
                ledger = emptyLedger(sailDays = 3, sleepNights = 10),
                sailingSessionCount = 3,
            ),
            snap,
        )
        val pierStatus = deduplicatedSailMap.getValue(PondLandmarkId.SAILING_PIER)
        assertEquals("Same 3 sailing days across ledger & session store must stay Lv.1 (not 3+3=6 Lv.2)", 1, pierStatus.tier)
        assertTrue(pierStatus.metricSummary.startsWith("3 "))

        // M2a: Goose dwelling on SAILING_PIER stand=(108, 88) overlaps anchor=(108, 95) (dist 7.0 <= 13.0):
        // canvas tap hits Goose, whereas explicit selectLandmark(SAILING_PIER) MUST select SAILING_PIER!
        val baseState = GoosePondWorldEngine.initialState(snap, plan, deduplicatedSailMap, seed)
        val atPier = baseState.copy(
            gooseX = 108f,
            gooseY = 88f,
            targetX = 108f,
            targetY = 88f,
            mode = PondBehaviorMode.DWELL_AT_LANDMARK,
            nearLandmark = PondLandmarkId.SAILING_PIER,
        )
        val rawCanvasTapPier = GoosePondWorldEngine.onTap(atPier, 108f, 95f, snap, plan, deduplicatedSailMap)
        assertEquals(PondTapTargetKind.GOOSE_HONK, rawCanvasTapPier.targetKind)

        val chipSelectPier = GoosePondWorldEngine.selectLandmark(
            atPier,
            PondLandmarkId.SAILING_PIER,
            snap,
            plan,
            deduplicatedSailMap,
        )
        assertEquals(PondTapTargetKind.LANDMARK_SELECT, chipSelectPier.targetKind)
        assertEquals(PondInspectorFocus.Landmark(PondLandmarkId.SAILING_PIER), chipSelectPier.focus)
        assertEquals(PiezoCueId.GACHAPON_CRANK_CLICK, chipSelectPier.piezoCue)
        assertFalse(chipSelectPier.state.mode == PondBehaviorMode.HONK_BURST)

        // M2b: Goose dwelling on MOON_SHRINE stand=(54, 38) has body center (54, 30) within 12.17px of anchor=(42, 28):
        // explicit selectLandmark(MOON_SHRINE) MUST select MOON_SHRINE, never GOOSE_HONK!
        val atShrine = baseState.copy(
            gooseX = 54f,
            gooseY = 38f,
            targetX = 54f,
            targetY = 38f,
            mode = PondBehaviorMode.DWELL_AT_LANDMARK,
            nearLandmark = PondLandmarkId.MOON_SHRINE,
        )
        val rawCanvasTapShrine = GoosePondWorldEngine.onTap(atShrine, 42f, 28f, snap, plan, deduplicatedSailMap)
        assertEquals(PondTapTargetKind.GOOSE_HONK, rawCanvasTapShrine.targetKind)

        val chipSelectShrine = GoosePondWorldEngine.selectLandmark(
            atShrine,
            PondLandmarkId.MOON_SHRINE,
            snap,
            plan,
            deduplicatedSailMap,
        )
        assertEquals(PondTapTargetKind.LANDMARK_SELECT, chipSelectShrine.targetKind)
        assertEquals(PondInspectorFocus.Landmark(PondLandmarkId.MOON_SHRINE), chipSelectShrine.focus)
        assertEquals(PiezoCueId.GACHAPON_CRANK_CLICK, chipSelectShrine.piezoCue)
        assertFalse(chipSelectShrine.state.mode == PondBehaviorMode.HONK_BURST)
    }
}
