package com.noop.biohack.twin

import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Pure-JVM `192×120` Pocket Pond topography, read-time 6-landmark projector, analytic `O(1)`
 * RHR-nadir nocturnal cameo resolver, and `5.0 Hz` (`200 ms`) autonomous wander/swim/steer FSM.
 *
 * Zero Android, Compose, SQLite, JNI, wall-clock, or network imports.
 */
object GoosePondWorldEngine {
    const val POND_WIDTH: Float = 192f
    const val POND_HEIGHT: Float = 120f
    const val WORLD_TICK_PERIOD_MS: Long = 200L

    // Rangefinder keyhole mapping: Today's 96x96 porthole maps 1:1 to (48..144, 12..108)
    const val KEYHOLE_LEFT: Float = 48f
    const val KEYHOLE_TOP: Float = 12f
    const val KEYHOLE_SIZE: Float = 96f
    const val KEYHOLE_GOOSE_FOOT_X: Float = 96f
    const val KEYHOLE_GOOSE_FOOT_Y: Float = 77f

    const val SHORE_TOP_Y: Float = 36f
    const val COVE_CENTER_X: Float = 96f
    const val COVE_CENTER_Y: Float = 69f
    private const val COVE_RX: Float = 53f
    private const val COVE_RY: Float = 24.5f
    private const val SPIT_RX: Float = 7.5f
    private const val SPIT_RY: Float = 3.8f

    const val SWIM_DEPTH_THRESHOLD: Float = 0.08f
    const val DEEP_COVE_DEPTH_THRESHOLD: Float = 0.22f
    const val CHAR_FULL_SRC_ROWS: Int = 40
    const val CHAR_SWIM_SRC_ROWS: Int = 33

    const val GOOSE_TAP_HIT_RADIUS: Float = 13f
    const val LANDMARK_TAP_HIT_RADIUS: Float = 14f
    const val CAMEO_TAP_HIT_RADIUS: Float = 12f
    const val SPRINT_DISTANCE_THRESHOLD: Float = 56f
    const val TAP_RIPPLE_TICKS: Int = 6
    const val HONK_BURST_TICKS: Int = 6

    private const val WALK_SPEED_PX: Float = 2.1f
    private const val SPRINT_SPEED_PX: Float = 3.4f
    private const val SWIM_SPEED_PX: Float = 1.65f
    private const val DINGHY_SPEED_PX: Float = 1.15f
    private const val SWAN_SPEED_PX: Float = 0.55f

    private val ALL_LILYPADS: List<PondFloraPoint> = listOf(
        PondFloraPoint(x = 64, y = 62, hasBloom = true),
        PondFloraPoint(x = 121, y = 58, hasBloom = true),
        PondFloraPoint(x = 76, y = 81, hasBloom = false),
        PondFloraPoint(x = 86, y = 53, hasBloom = false),
        PondFloraPoint(x = 130, y = 75, hasBloom = true),
        PondFloraPoint(x = 60, y = 74, hasBloom = false),
    )

    private val ALL_REEDS: List<PondFloraPoint> = listOf(
        PondFloraPoint(x = 52, y = 55),
        PondFloraPoint(x = 136, y = 56),
        PondFloraPoint(x = 67, y = 87),
        PondFloraPoint(x = 56, y = 58),
        PondFloraPoint(x = 139, y = 60),
        PondFloraPoint(x = 124, y = 86),
    )

    private val SHORE_PATROL_WAYPOINTS: Array<FloatArray> = arrayOf(
        floatArrayOf(96f, 77f),
        floatArrayOf(70f, 43f),
        floatArrayOf(122f, 43f),
        floatArrayOf(46f, 76f),
        floatArrayOf(146f, 75f),
        floatArrayOf(82f, 95f),
        floatArrayOf(114f, 94f),
    )

    private val COVE_SWIM_WAYPOINTS: Array<FloatArray> = arrayOf(
        floatArrayOf(80f, 63f),
        floatArrayOf(112f, 64f),
        floatArrayOf(96f, 62f),
        floatArrayOf(84f, 71f),
        floatArrayOf(110f, 71f),
    )

    fun portholeToPondX(portholeX: Float): Float = KEYHOLE_LEFT + portholeX

    fun portholeToPondY(portholeY: Float): Float = KEYHOLE_TOP + portholeY

    fun pondToPortholeX(pondX: Float): Float = pondX - KEYHOLE_LEFT

    fun pondToPortholeY(pondY: Float): Float = pondY - KEYHOLE_TOP

    private fun sanitizeZoom(zoomOutProgress: Float): Float =
        if (zoomOutProgress.isFinite()) zoomOutProgress.coerceIn(0f, 1f) else 1f

    /** Interpolates camera source rect from `(48, 12, 96, 96)` (`t=0`) to `(0, 0, 192, 120)` (`t=1`). */
    fun viewportSrcX(zoomOutProgress: Float): Float = KEYHOLE_LEFT * (1f - sanitizeZoom(zoomOutProgress))

    fun viewportSrcY(zoomOutProgress: Float): Float = KEYHOLE_TOP * (1f - sanitizeZoom(zoomOutProgress))

    fun viewportSrcWidth(zoomOutProgress: Float): Float {
        val t = sanitizeZoom(zoomOutProgress)
        return KEYHOLE_SIZE + (POND_WIDTH - KEYHOLE_SIZE) * t
    }

    fun viewportSrcHeight(zoomOutProgress: Float): Float {
        val t = sanitizeZoom(zoomOutProgress)
        return KEYHOLE_SIZE + (POND_HEIGHT - KEYHOLE_SIZE) * t
    }

    /**
     * Zero-allocation signed depth over the `192×120` Pocket Pond:
     * - `> 0.08f` = swimming cove water (clips bottom 7 sprite rows + draws `COVE_RIPPLE`)
     * - `<= 0.08f` = dry shoreline land or center keyhole stepping-stone islet at `(96, 77)`
     */
    fun pondSignedDepth(x: Float, y: Float): Float {
        if (!x.isFinite() || !y.isFinite() || y < SHORE_TOP_Y) return -1f
        val dx = (x - COVE_CENTER_X) / COVE_RX
        val dy = (y - COVE_CENTER_Y) / COVE_RY
        val theta = atan2(dy, dx)
        val wave = 0.08f * sin(2f * theta + 0.5f) + 0.05f * cos(3f * theta - 0.4f)
        val basin = 1f - (hypot(dx, dy) + wave)
        val spitR = hypot((x - KEYHOLE_GOOSE_FOOT_X) / SPIT_RX, (y - KEYHOLE_GOOSE_FOOT_Y) / SPIT_RY)
        val spitDepth = (spitR - 1f) * 0.75f
        return min(basin, spitDepth)
    }

    fun isGooseSwimmingAt(x: Float, y: Float, sailingPierUnlocked: Boolean = false): Boolean {
        if (!x.isFinite() || !y.isFinite()) return false
        if (sailingPierUnlocked && x in 103f..113f && y in 85f..96f) {
            return false
        }
        return pondSignedDepth(x, y) > SWIM_DEPTH_THRESHOLD
    }

    fun spriteSrcHeight(isSwimming: Boolean): Int =
        if (isSwimming) CHAR_SWIM_SRC_ROWS else CHAR_FULL_SRC_ROWS

    fun frameDivisorFor(mode: PondBehaviorMode, loop: CoreLoopId): Int = when {
        mode == PondBehaviorMode.HONK_BURST || loop == CoreLoopId.HONK_JUMP -> 1
        loop == CoreLoopId.Z4_Z5_SPRINT -> 1
        mode == PondBehaviorMode.SWIM_COVE || loop == CoreLoopId.WADDLE -> 2
        mode == PondBehaviorMode.NAP_BY_CAMPFIRE || loop == CoreLoopId.SLEEP_LOAF -> 3
        else -> 3
    }

    fun spriteFrameIndex(state: PondWorldState, frameCount: Int): Int {
        if (frameCount <= 1) return 0
        if (state.mode == PondBehaviorMode.HONK_BURST) {
            val elapsed = (HONK_BURST_TICKS - state.modeTicksRemaining).coerceAtLeast(0)
            return elapsed % frameCount
        }
        val div = frameDivisorFor(state.mode, state.activeLoop)
        return (state.tick / div) % frameCount
    }

    fun tapRippleFrameIndex(ticksLeft: Int): Int {
        val clamped = ticksLeft.coerceIn(1, TAP_RIPPLE_TICKS)
        val elapsed = TAP_RIPPLE_TICKS - clamped
        return (elapsed / 2).coerceIn(0, 2)
    }

    fun isNightBackdrop(snap: GooseTwinSignalSnapshot, plan: TwinRenderPlan): Boolean =
        plan.backdrop == TwinBackdropId.NIGHT_CAMPFIRE_COVE ||
            snap.inSleepWindow ||
            snap.localMinuteOfDay >= 19 * 60 ||
            snap.localMinuteOfDay < 5 * 60 + 30

    fun resolveEcologyTier(snap: GooseTwinSignalSnapshot): PondEcologyTier {
        val charge = snap.chargePct?.takeIf { it.isFinite() }
        return when {
            snap.restModeActive || (charge != null && charge < 36.0) -> PondEcologyTier.REST
            snap.recoveryTier == TwinRecoveryTier.HIGH || (charge != null && charge >= SchmittHysteresisResolver.GREEN_CHARGE_ENTER_PCT) -> PondEcologyTier.HIGH
            else -> PondEcologyTier.STEADY
        }
    }

    fun activeLilypads(ecology: PondEcologyTier): List<PondFloraPoint> = when (ecology) {
        PondEcologyTier.HIGH -> ALL_LILYPADS
        PondEcologyTier.STEADY -> ALL_LILYPADS.subList(0, 3)
        PondEcologyTier.REST -> ALL_LILYPADS.subList(0, 2)
    }

    fun activeReeds(ecology: PondEcologyTier): List<PondFloraPoint> = when (ecology) {
        PondEcologyTier.HIGH -> ALL_REEDS
        PondEcologyTier.STEADY -> ALL_REEDS.subList(0, 4)
        PondEcologyTier.REST -> ALL_REEDS.subList(0, 2)
    }

    fun parseVaultSeed(vaultSeedHex: String): Long {
        val clean = vaultSeedHex.trim().removePrefix("0x").removePrefix("0X")
        if (clean.isEmpty()) return DEFAULT_VAULT_SEED_LONG
        return try {
            java.lang.Long.parseUnsignedLong(clean.take(16), 16)
        } catch (_: NumberFormatException) {
            DEFAULT_VAULT_SEED_LONG
        }
    }

    private const val DEFAULT_VAULT_SEED_LONG: Long = -0x61c8864680b583ebL // 0x9e3779b97f4a7c15UL

    private fun parseCivilEpochDay(civilDateIso: String): Long = try {
        LocalDate.parse(civilDateIso).toEpochDay()
    } catch (_: Throwable) {
        0L
    }

    /**
     * Pure read-time projection of all 6 habit landmarks (`Lv.0` survey stake .. `Lv.3` monument).
     * Honors Karl Popper Null-Verdicts (`popperNullVerdictCount`) identically to positive verdicts.
     */
    fun projectLandmarks(
        inputs: PondLandmarkUnlockInputs,
        snap: GooseTwinSignalSnapshot,
    ): Map<PondLandmarkId, PondLandmarkStatus> {
        val ledger = inputs.ledger
        val out = LinkedHashMap<PondLandmarkId, PondLandmarkStatus>(6)

        // 1. MOON_SHRINE (Sleep nights + audited N-of-1 trials, honoring Popper null verdicts equally)
        val verdicts = maxOf(inputs.auditedVerdictCount, ledger.confirmedTrialCount + ledger.popperNullVerdictCount)
        val totalTrials = maxOf(inputs.trialCount, verdicts, if (snap.activeTrial != null) 1 else 0)
        val sleepNights = ledger.verifiedSleepNights
        val moonTier = when {
            sleepNights >= 30 || verdicts >= 2 -> 3
            sleepNights >= 14 || verdicts >= 1 -> 2
            sleepNights >= 3 || totalTrials >= 1 -> 1
            else -> 0
        }
        out[PondLandmarkId.MOON_SHRINE] = PondLandmarkStatus(
            id = PondLandmarkId.MOON_SHRINE,
            tier = moonTier,
            metricSummary = "$sleepNights sleep nights · $verdicts audited verdicts",
            plaqueCopy = if (moonTier > 0) {
                "Lv.$moonTier Lunar Basin · $sleepNights verified sleep nights and $verdicts N-of-1 verdicts (null verdicts honored equally)."
            } else {
                "North Ridge survey stake · Earned after 3 verified sleep nights (>= 7h) or 1 N-of-1 protocol."
            },
        )

        // 2. ESPRESSO_SHACK (Confirmed PK days + personal half-life override)
        val pkDays = ledger.confirmedPkDays
        val espressoTier = when {
            pkDays >= 30 || (pkDays >= 1 && inputs.hasCustomCaffeineHalfLife) -> 3
            pkDays >= 10 -> 2
            pkDays >= 1 -> 1
            else -> 0
        }
        val activeMg = (snap.caffeineActiveNowMg.takeIf { it.isFinite() } ?: 0.0)
            .coerceAtLeast(0.0)
            .roundToInt()
        out[PondLandmarkId.ESPRESSO_SHACK] = PondLandmarkStatus(
            id = PondLandmarkId.ESPRESSO_SHACK,
            tier = espressoTier,
            metricSummary = "$pkDays PK days · $activeMg mg active now",
            plaqueCopy = if (espressoTier > 0) {
                val hlNote = if (inputs.hasCustomCaffeineHalfLife) "personal half-life calibrated" else "Bateman kinetics active"
                "Lv.$espressoTier Braun Kiosk · $pkDays PK days logged ($hlNote · $activeMg mg circulating)."
            } else {
                "Northeast Terrace survey stake · Earned on first logged pharmacokinetic dose curve."
            },
        )

        // 3. SAILING_PIER (Distinct verified sailing days, falling back to distinct telemetry session days)
        val sailEffective = maxOf(
            ledger.verifiedSailingDays.coerceAtLeast(0),
            inputs.sailingSessionCount.coerceAtLeast(0),
        )
        val sailTier = when {
            sailEffective >= 10 -> 3
            sailEffective >= 5 -> 2
            sailEffective >= 1 -> 1
            else -> 0
        }
        out[PondLandmarkId.SAILING_PIER] = PondLandmarkStatus(
            id = PondLandmarkId.SAILING_PIER,
            tier = sailTier,
            metricSummary = "$sailEffective maritime sessions",
            plaqueCopy = if (sailTier > 0) {
                "Lv.$sailTier Fremantle Jetty · $sailEffective maritime sessions logged; autonomous cove dinghy deployed."
            } else {
                "South Pier survey stake · Earned after 1 verified sailing workout or telemetry session."
            },
        )

        // 4. COZY_CAMPFIRE (Rest Mode / low Charge < 36% auto-kindles; permanent tiers from honoredRestDays)
        val finiteCharge = snap.chargePct?.takeIf { it.isFinite() }
        val autoKindled = snap.restModeActive || (finiteCharge != null && finiteCharge < 36.0)
        val restDays = ledger.honoredRestDays
        val fireTier = when {
            restDays >= 10 -> 3
            restDays >= 3 -> 2
            restDays >= 1 || autoKindled -> 1
            else -> 0
        }
        out[PondLandmarkId.COZY_CAMPFIRE] = PondLandmarkStatus(
            id = PondLandmarkId.COZY_CAMPFIRE,
            tier = fireTier,
            isAutoKindled = autoKindled && restDays == 0,
            metricSummary = if (autoKindled) "Rest hearth active · $restDays rest days" else "$restDays honored rest days",
            plaqueCopy = if (fireTier > 0) {
                val kindledTag = if (autoKindled) "Warm ember hearth active for recovery conservation" else "Driftwood hearth banked"
                "Lv.$fireTier Shore Hearth · $kindledTag ($restDays honored low-strain rest days)."
            } else {
                "West Bank survey stake · Kindles automatically on Charge < 36% or honored Rest Mode days."
            },
        )

        // 5. CEDAR_TRACK (Verified run + bike + tri + strength workout days)
        val workoutDays = ledger.verifiedRunningDays +
            ledger.verifiedCyclingDays +
            ledger.verifiedTriathlonDays +
            ledger.verifiedStrengthDays
        val trackTier = when {
            workoutDays >= 15 -> 3
            workoutDays >= 5 -> 2
            workoutDays >= 1 -> 1
            else -> 0
        }
        out[PondLandmarkId.CEDAR_TRACK] = PondLandmarkStatus(
            id = PondLandmarkId.CEDAR_TRACK,
            tier = trackTier,
            metricSummary = "$workoutDays verified training days",
            plaqueCopy = if (trackTier > 0) {
                "Lv.$trackTier Cedar Sauna & Loop · $workoutDays optical/GPS/strength training days verified."
            } else {
                "East Clearing survey stake · Earned after 1 provenance-verified run, ride, triathlon, or strength day."
            },
        )

        // 6. LAB_GREENHOUSE (Active stack, biomarker panels, N-of-1 trials & verdicts)
        val panels = inputs.biomarkerPanelCount
        val inActivePhase = snap.activeTrial?.isInActiveInterventionPhase == true
        val labTier = when {
            panels >= 2 || verdicts >= 2 -> 3
            inActivePhase || (panels >= 1 && totalTrials >= 1) || verdicts >= 1 -> 2
            inputs.activeStackCount >= 1 || panels >= 1 || totalTrials >= 1 -> 1
            else -> 0
        }
        out[PondLandmarkId.LAB_GREENHOUSE] = PondLandmarkStatus(
            id = PondLandmarkId.LAB_GREENHOUSE,
            tier = labTier,
            metricSummary = "${inputs.activeStackCount} stack · $panels panels · $totalTrials trials",
            plaqueCopy = if (labTier > 0) {
                "Lv.$labTier Geodesic Conservatory · $panels biomarker panels, ${inputs.activeStackCount} stack items, $totalTrials N-of-1 protocols."
            } else {
                "Southwest Spit survey stake · Earned via active supplement stack, bloodwork panel, or N-of-1 protocol."
            },
        )

        return out
    }

    /**
     * `O(1)` deterministic [SplitMix64] nocturnal visitor resolver (`0` background timers).
     */
    fun resolveNocturnalCameo(
        snap: GooseTwinSignalSnapshot,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
        vaultSeed: Long,
    ): PondNocturnalCameo {
        val sleepMin = snap.sleepMinutes?.takeIf { it.isFinite() } ?: 0.0
        if (sleepMin < 360.0) return PondNocturnalCameo()

        val epochDay = parseCivilEpochDay(snap.civilDateIso)
        val rhr = snap.restingHrBpm
        val rhrBase = snap.rhrBaseline7dBpm?.takeIf { it.isFinite() }
        val hrv = snap.hrvRmssdMs?.takeIf { it.isFinite() }
        val hrvBase = snap.hrvBaseline7dMs?.takeIf { it.isFinite() } ?: hrv

        val primaryMix = SplitMix64.mix(vaultSeed, epochDay xor (rhr ?: 0).toLong())
        val rollKey = ((hrv ?: 0.0).roundToLong() shl 12) xor sleepMin.roundToLong()
        val unitRoll = SplitMix64.unitDouble(primaryMix, rollKey)

        val rhrNadirFavorable = rhr != null && rhrBase != null && rhr.toDouble() <= rhrBase + 1.0
        val pierOrShrineBuilt = landmarks[PondLandmarkId.SAILING_PIER]?.isUnlocked == true ||
            landmarks[PondLandmarkId.MOON_SHRINE]?.isUnlocked == true
        val swanAppears = rhrNadirFavorable || (pierOrShrineBuilt && unitRoll < 0.60)

        val hrvSteady = hrv != null && hrvBase != null && hrv >= hrvBase * 0.95
        val highRecovery = (snap.chargePct?.takeIf { it.isFinite() } ?: 0.0) >= 75.0 ||
            snap.recoveryTier == TwinRecoveryTier.HIGH

        if (swanAppears) {
            val swanX = 70f + (SplitMix64.unitDouble(primaryMix, 17L).toFloat() * 10f)
            val swanY = 61f + (SplitMix64.unitDouble(primaryMix, 31L).toFloat() * 3f)
            val rhrDetail = if (rhr != null && rhrBase != null) {
                val delta = (rhr.toDouble() - rhrBase).roundToInt()
                val sign = if (delta >= 0) "+" else ""
                "Last night RHR $rhr bpm ($sign$delta vs 7d)"
            } else if (rhr != null) {
                "Last night RHR $rhr bpm"
            } else {
                val h = sleepMin.toInt() / 60
                val m = sleepMin.toInt() % 60
                String.format(Locale.US, "Overnight sleep %dh %02dm", h, m)
            }
            return PondNocturnalCameo(
                species = PondCameoSpecies.PERTH_BLACK_SWAN,
                x = swanX,
                y = swanY,
                facingDir = if ((primaryMix and 1L) == 0L) -1 else 1,
                fieldNote = "$rhrDetail · Perth Black Swan glided in before dawn.",
                hasCompanionFrog = hrvSteady && highRecovery,
                companionFrogX = 64f,
                companionFrogY = 62f,
            )
        }

        if (hrvSteady && hrv != null) {
            val padChoices = activeLilypads(resolveEcologyTier(snap))
            val padIdx = ((primaryMix ushr 8).toInt() and 0x7FFFFFFF) % padChoices.size
            val pad = padChoices[padIdx]
            val hrvDetail = if (snap.hrvBaseline7dMs?.isFinite() == true) {
                val d = (hrv - snap.hrvBaseline7dMs).roundToInt()
                val sign = if (d >= 0) "+" else ""
                "Last night HRV ${hrv.roundToInt()} ms ($sign$d vs 7d)"
            } else {
                "Last night HRV ${hrv.roundToInt()} ms"
            }
            return PondNocturnalCameo(
                species = PondCameoSpecies.LILYPAD_FROG,
                x = pad.x.toFloat(),
                y = (pad.y - 1).toFloat(),
                facingDir = 1,
                fieldNote = "$hrvDetail · Dr. Rana perched on lotus pad #${padIdx + 1}.",
            )
        }

        return PondNocturnalCameo()
    }

    /**
     * Creates initial [PondWorldState] aligned with Today's `168dp` porthole keyhole `(96f, 77f)`.
     */
    fun initialState(
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
        vaultSeed: Long,
    ): PondWorldState {
        val cameo = resolveNocturnalCameo(snap, landmarks, vaultSeed)
        val offWrist = plan.state == TwinStateId.OFF_WRIST
        val startLoop = when {
            offWrist -> CoreLoopId.OFF_WRIST_SIGNPOST
            plan.loop == CoreLoopId.HONK_JUMP -> CoreLoopId.IDLE_PERCH
            else -> plan.loop
        }
        return PondWorldState(
            tick = 0,
            gooseX = KEYHOLE_GOOSE_FOOT_X,
            gooseY = KEYHOLE_GOOSE_FOOT_Y,
            targetX = KEYHOLE_GOOSE_FOOT_X,
            targetY = KEYHOLE_GOOSE_FOOT_Y,
            facingDir = 1,
            mode = PondBehaviorMode.PERCH_IDLE,
            modeTicksRemaining = if (offWrist) 60 else 4,
            activeLoop = startLoop,
            isSwimming = false,
            cameoSpecies = cameo.species,
            cameoX = cameo.x,
            cameoY = cameo.y,
            cameoFacingDir = cameo.facingDir,
            cameoFieldNote = cameo.fieldNote,
            hasCompanionFrog = cameo.hasCompanionFrog,
            companionFrogX = cameo.companionFrogX,
            companionFrogY = cameo.companionFrogY,
        )
    }

    /**
     * Advances the `192×120` Pocket Pond world by one `200 ms` (`5.0 Hz`) tick.
     * Pure scalar arithmetic (`0` Android calls, deterministic for identical `(state, snap, vaultSeed)`).
     */
    fun step(
        rawState: PondWorldState,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
        vaultSeed: Long,
    ): PondWorldState {
        val state = if (
            rawState.gooseX.isFinite() &&
            rawState.gooseY.isFinite() &&
            rawState.targetX.isFinite() &&
            rawState.targetY.isFinite() &&
            rawState.dinghyX.isFinite() &&
            rawState.dinghyY.isFinite() &&
            rawState.cameoX.isFinite() &&
            rawState.cameoY.isFinite()
        ) {
            rawState
        } else {
            val gx = if (rawState.gooseX.isFinite()) rawState.gooseX.coerceIn(12f, 180f) else KEYHOLE_GOOSE_FOOT_X
            val gy = if (rawState.gooseY.isFinite()) rawState.gooseY.coerceIn(SHORE_TOP_Y, 112f) else KEYHOLE_GOOSE_FOOT_Y
            rawState.copy(
                gooseX = gx,
                gooseY = gy,
                targetX = if (rawState.targetX.isFinite()) rawState.targetX.coerceIn(12f, 180f) else gx,
                targetY = if (rawState.targetY.isFinite()) rawState.targetY.coerceIn(SHORE_TOP_Y, 112f) else gy,
                dinghyX = if (rawState.dinghyX.isFinite()) rawState.dinghyX.coerceIn(62f, 130f) else 88f,
                dinghyY = if (rawState.dinghyY.isFinite()) rawState.dinghyY.coerceIn(61f, 69f) else 65f,
                cameoX = if (rawState.cameoX.isFinite()) rawState.cameoX.coerceIn(66f, 118f) else 76f,
                cameoY = if (rawState.cameoY.isFinite()) rawState.cameoY.coerceIn(SHORE_TOP_Y, 112f) else 63f,
                tapRippleX = rawState.tapRippleX?.takeIf { it.isFinite() },
                tapRippleY = rawState.tapRippleY?.takeIf { it.isFinite() },
            )
        }
        val nextTick = (state.tick + 1) and 0x3FFFFFFF
        val nextRippleLeft = (state.tapRippleTicksLeft - 1).coerceAtLeast(0)
        val nextRippleX = if (nextRippleLeft > 0) state.tapRippleX?.takeIf { it.isFinite() } else null
        val nextRippleY = if (nextRippleLeft > 0) state.tapRippleY?.takeIf { it.isFinite() } else null

        val pierUnlocked = landmarks[PondLandmarkId.SAILING_PIER]?.isUnlocked == true
        var dX = state.dinghyX
        var dY = state.dinghyY
        var dDir = state.dinghyDir
        if (pierUnlocked) {
            val candX = dX + dDir * DINGHY_SPEED_PX
            if (pondSignedDepth(candX, dY) < 0.24f || candX !in 62f..130f) {
                dDir = -dDir
                val laneShift = ((SplitMix64.mix(vaultSeed, nextTick.toLong()) ushr 16) and 0x7L).toInt() - 3
                dY = (65f + laneShift).coerceIn(61f, 69f)
            } else {
                dX = candX
            }
        }

        var cX = state.cameoX
        var cDir = state.cameoFacingDir
        if (state.cameoSpecies == PondCameoSpecies.PERTH_BLACK_SWAN) {
            val candSwanX = cX + cDir * SWAN_SPEED_PX
            if (pondSignedDepth(candSwanX, state.cameoY) < DEEP_COVE_DEPTH_THRESHOLD || candSwanX !in 66f..118f) {
                cDir = -cDir
            } else {
                cX = candSwanX
            }
        }

        // Epistemic refusal: OFF_WRIST leaves wooden [GONE HONKIN'] signpost stationary at (96, 77)
        if (plan.state == TwinStateId.OFF_WRIST) {
            return state.copy(
                tick = nextTick,
                gooseX = KEYHOLE_GOOSE_FOOT_X,
                gooseY = KEYHOLE_GOOSE_FOOT_Y,
                targetX = KEYHOLE_GOOSE_FOOT_X,
                targetY = KEYHOLE_GOOSE_FOOT_Y,
                mode = PondBehaviorMode.PERCH_IDLE,
                modeTicksRemaining = 30,
                activeLoop = CoreLoopId.OFF_WRIST_SIGNPOST,
                isSwimming = false,
                nearLandmark = null,
                tapRippleX = nextRippleX,
                tapRippleY = nextRippleY,
                tapRippleTicksLeft = nextRippleLeft,
                dinghyX = dX,
                dinghyY = dY,
                dinghyDir = dDir,
                cameoX = cX,
                cameoFacingDir = cDir,
            )
        }

        // Moving modes: STEER_TO_TAP, WALK_TO_LANDMARK, SWIM_COVE
        if (
            state.mode == PondBehaviorMode.STEER_TO_TAP ||
            state.mode == PondBehaviorMode.WALK_TO_LANDMARK ||
            state.mode == PondBehaviorMode.SWIM_COVE
        ) {
            val dx = state.targetX - state.gooseX
            val dy = state.targetY - state.gooseY
            val dist = hypot(dx, dy)
            val currentlySwimming = isGooseSwimmingAt(state.gooseX, state.gooseY, pierUnlocked)
            val speed = when {
                currentlySwimming -> SWIM_SPEED_PX
                state.activeLoop == CoreLoopId.Z4_Z5_SPRINT -> SPRINT_SPEED_PX
                else -> WALK_SPEED_PX
            }

            if (dist <= speed) {
                val arrivedX = state.targetX.coerceIn(12f, 180f)
                val arrivedY = state.targetY.coerceIn(SHORE_TOP_Y, 112f)
                val arrivedSwim = isGooseSwimmingAt(arrivedX, arrivedY, pierUnlocked)
                val nearLm = nearestUnlockedLandmark(arrivedX, arrivedY, landmarks)
                val nextMode = when {
                    nearLm == PondLandmarkId.COZY_CAMPFIRE -> PondBehaviorMode.NAP_BY_CAMPFIRE
                    nearLm != null -> PondBehaviorMode.DWELL_AT_LANDMARK
                    else -> PondBehaviorMode.PERCH_IDLE
                }
                val settledLoop = resolveDwellLoop(nextMode, nearLm, arrivedSwim, plan)
                val dwellTicks = if (arrivedSwim) 8 else 14
                return state.copy(
                    tick = nextTick,
                    gooseX = arrivedX,
                    gooseY = arrivedY,
                    mode = nextMode,
                    modeTicksRemaining = dwellTicks,
                    activeLoop = settledLoop,
                    isSwimming = arrivedSwim,
                    nearLandmark = nearLm,
                    tapRippleX = nextRippleX,
                    tapRippleY = nextRippleY,
                    tapRippleTicksLeft = nextRippleLeft,
                    dinghyX = dX,
                    dinghyY = dY,
                    dinghyDir = dDir,
                    cameoX = cX,
                    cameoFacingDir = cDir,
                )
            }

            val stepRatio = speed / dist
            val nextX = (state.gooseX + dx * stepRatio).coerceIn(12f, 180f)
            val nextY = (state.gooseY + dy * stepRatio).coerceIn(SHORE_TOP_Y, 112f)
            val nextSwim = isGooseSwimmingAt(nextX, nextY, pierUnlocked)
            val nextFacing = if (abs(dx) > 0.25f) (if (dx >= 0f) 1 else -1) else state.facingDir
            val moveLoop = when {
                nextSwim -> CoreLoopId.WADDLE
                state.mode == PondBehaviorMode.STEER_TO_TAP && state.activeLoop == CoreLoopId.Z4_Z5_SPRINT && dist > 18f ->
                    CoreLoopId.Z4_Z5_SPRINT
                plan.state == TwinStateId.Z4_Z5_SPRINT -> CoreLoopId.Z4_Z5_SPRINT
                else -> CoreLoopId.WADDLE
            }
            val effMode = if (state.mode == PondBehaviorMode.STEER_TO_TAP) {
                PondBehaviorMode.STEER_TO_TAP
            } else if (nextSwim) {
                PondBehaviorMode.SWIM_COVE
            } else {
                PondBehaviorMode.WALK_TO_LANDMARK
            }

            return state.copy(
                tick = nextTick,
                gooseX = nextX,
                gooseY = nextY,
                facingDir = nextFacing,
                mode = effMode,
                activeLoop = moveLoop,
                isSwimming = nextSwim,
                nearLandmark = nearestUnlockedLandmark(nextX, nextY, landmarks),
                tapRippleX = nextRippleX,
                tapRippleY = nextRippleY,
                tapRippleTicksLeft = nextRippleLeft,
                dinghyX = dX,
                dinghyY = dY,
                dinghyDir = dDir,
                cameoX = cX,
                cameoFacingDir = cDir,
            )
        }

        // Stationary / burst modes with bounded hold-tick budgets
        val remaining = state.modeTicksRemaining - 1
        if (remaining > 0) {
            return state.copy(
                tick = nextTick,
                modeTicksRemaining = remaining,
                isSwimming = isGooseSwimmingAt(state.gooseX, state.gooseY, pierUnlocked),
                tapRippleX = nextRippleX,
                tapRippleY = nextRippleY,
                tapRippleTicksLeft = nextRippleLeft,
                dinghyX = dX,
                dinghyY = dY,
                dinghyDir = dDir,
                cameoX = cX,
                cameoFacingDir = cDir,
            )
        }

        return chooseNextAutonomousTarget(
            state = state.copy(
                tick = nextTick,
                tapRippleX = nextRippleX,
                tapRippleY = nextRippleY,
                tapRippleTicksLeft = nextRippleLeft,
                dinghyX = dX,
                dinghyY = dY,
                dinghyDir = dDir,
                cameoX = cX,
                cameoFacingDir = cDir,
            ),
            snap = snap,
            plan = plan,
            landmarks = landmarks,
            vaultSeed = vaultSeed,
            pierUnlocked = pierUnlocked,
        )
    }

    /**
     * Directly selects [landmarkId] (e.g., from the Landmark Quick-Strip chip bar or Step 3 of [onTap]),
     * bypassing Goose/Cameo spatial hit-testing so dwelling near `SAILING_PIER` or `MOON_SHRINE`
     * never hijacks explicit landmark selection into `GOOSE_HONK`.
     */
    fun selectLandmark(
        state: PondWorldState,
        landmarkId: PondLandmarkId,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    ): PondTapOutcome {
        val offWrist = plan.state == TwinStateId.OFF_WRIST
        val status = landmarks[landmarkId]
        val slot = status?.slot ?: landmarkId.defaultSlot
        val safeGooseX = if (state.gooseX.isFinite()) state.gooseX.coerceIn(12f, 180f) else KEYHOLE_GOOSE_FOOT_X
        val safeGooseY = if (state.gooseY.isFinite()) state.gooseY.coerceIn(SHORE_TOP_Y, 112f) else KEYHOLE_GOOSE_FOOT_Y
        val pierUnlocked = landmarks[PondLandmarkId.SAILING_PIER]?.isUnlocked == true

        val nextState = if (!offWrist && status?.isUnlocked == true) {
            val dx = slot.standX - safeGooseX
            val dist = hypot(dx, slot.standY - safeGooseY)
            if (dist <= 1.5f) {
                val arrivedSwim = isGooseSwimmingAt(slot.standX, slot.standY, pierUnlocked)
                val dwellMode = if (landmarkId == PondLandmarkId.COZY_CAMPFIRE) {
                    PondBehaviorMode.NAP_BY_CAMPFIRE
                } else {
                    PondBehaviorMode.DWELL_AT_LANDMARK
                }
                state.copy(
                    gooseX = slot.standX,
                    gooseY = slot.standY,
                    targetX = slot.standX,
                    targetY = slot.standY,
                    mode = dwellMode,
                    modeTicksRemaining = maxOf(state.modeTicksRemaining, 14),
                    activeLoop = resolveDwellLoop(dwellMode, landmarkId, arrivedSwim, plan),
                    isSwimming = arrivedSwim,
                    nearLandmark = landmarkId,
                )
            } else {
                val currentlySwim = isGooseSwimmingAt(safeGooseX, safeGooseY, pierUnlocked)
                val sprint = !currentlySwim && dist > SPRINT_DISTANCE_THRESHOLD && (snap.chargePct ?: 0.0) >= 50.0
                state.copy(
                    gooseX = safeGooseX,
                    gooseY = safeGooseY,
                    targetX = slot.standX,
                    targetY = slot.standY,
                    facingDir = if (abs(dx) > 0.25f) (if (dx >= 0f) 1 else -1) else state.facingDir,
                    mode = PondBehaviorMode.STEER_TO_TAP,
                    activeLoop = if (sprint) CoreLoopId.Z4_Z5_SPRINT else CoreLoopId.WADDLE,
                )
            }
        } else {
            if (state.gooseX == safeGooseX && state.gooseY == safeGooseY) state else state.copy(gooseX = safeGooseX, gooseY = safeGooseY)
        }
        return PondTapOutcome(
            state = nextState,
            targetKind = PondTapTargetKind.LANDMARK_SELECT,
            focus = PondInspectorFocus.Landmark(landmarkId),
            piezoCue = PiezoCueId.GACHAPON_CRANK_CLICK,
        )
    }

    /**
     * Handles interactive taps inside the `192×120` Pond viewport:
     * 1. Goose hit (`<= 13f`) -> `HONK_BURST` + state-matched piezo honk + TARS quip
     * 2. Cameo hit (`<= 12f`) -> `CRANK_CLICK` + nocturnal field note inspector
     * 3. Landmark / survey stake hit (`<= 14f`) -> `CRANK_CLICK` + steer to landmark + plaque
     * 4. Open water / shore `(tapX, tapY)` -> 3-frame `TAP_WATER_RIPPLE` + `STEER_TO_TAP`
     */
    fun onTap(
        state: PondWorldState,
        tapWorldX: Float,
        tapWorldY: Float,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    ): PondTapOutcome {
        if (!tapWorldX.isFinite() || !tapWorldY.isFinite()) {
            return PondTapOutcome(
                state = state,
                targetKind = PondTapTargetKind.OPEN_WATER_OR_SHORE,
                focus = PondInspectorFocus.Goose,
                piezoCue = PiezoCueId.GACHAPON_CRANK_CLICK,
            )
        }
        val x = tapWorldX.coerceIn(0f, POND_WIDTH)
        val y = tapWorldY.coerceIn(0f, POND_HEIGHT)
        val safeGooseX = if (state.gooseX.isFinite()) state.gooseX.coerceIn(12f, 180f) else KEYHOLE_GOOSE_FOOT_X
        val safeGooseY = if (state.gooseY.isFinite()) state.gooseY.coerceIn(SHORE_TOP_Y, 112f) else KEYHOLE_GOOSE_FOOT_Y

        // 1. Tap Goose (or OFF_WRIST signpost at 96,77)
        val gooseDist = hypot(x - safeGooseX, y - (safeGooseY - 8f))
        val footDist = hypot(x - safeGooseX, y - safeGooseY)
        if (min(gooseDist, footDist) <= GOOSE_TAP_HIT_RADIUS) {
            return tapGoose(state, plan)
        }

        // 2. Tap Nocturnal Cameo
        if (state.cameoSpecies != PondCameoSpecies.NONE) {
            val cameoDist = if (state.cameoX.isFinite() && state.cameoY.isFinite()) {
                hypot(x - state.cameoX, y - state.cameoY)
            } else {
                Float.MAX_VALUE
            }
            val compFrogDist = if (state.hasCompanionFrog && state.companionFrogX.isFinite() && state.companionFrogY.isFinite()) {
                hypot(x - state.companionFrogX, y - state.companionFrogY)
            } else {
                Float.MAX_VALUE
            }
            if (min(cameoDist, compFrogDist) <= CAMEO_TAP_HIT_RADIUS) {
                return tapCameo(state)
            }
        }

        // 3. Tap Landmark or Survey Stake Slot
        var bestLandmark: PondLandmarkId? = null
        var bestSlotDist = Float.MAX_VALUE
        for (lm in PondLandmarkId.entries) {
            val slot = landmarks[lm]?.slot ?: lm.defaultSlot
            val d = hypot(x - slot.anchorX.toFloat(), y - slot.anchorY.toFloat())
            if (d <= LANDMARK_TAP_HIT_RADIUS && d < bestSlotDist) {
                bestSlotDist = d
                bestLandmark = lm
            }
        }
        if (bestLandmark != null) {
            return tapLandmark(state, bestLandmark, snap, plan, landmarks)
        }

        return tapOpenGround(state, x, y, snap, plan, landmarks)
    }

    fun tapGoose(state: PondWorldState, plan: TwinRenderPlan): PondTapOutcome {
        val safeGooseX = if (state.gooseX.isFinite()) state.gooseX.coerceIn(12f, 180f) else KEYHOLE_GOOSE_FOOT_X
        val safeGooseY = if (state.gooseY.isFinite()) state.gooseY.coerceIn(SHORE_TOP_Y, 112f) else KEYHOLE_GOOSE_FOOT_Y
        if (plan.state == TwinStateId.OFF_WRIST) {
            return PondTapOutcome(
                state = state,
                targetKind = PondTapTargetKind.GOOSE_HONK,
                focus = PondInspectorFocus.Goose,
                piezoCue = PiezoCueId.OFF_WRIST_SAD_HONK,
            )
        }
        val cue = resolveTapHonkCue(plan)
        return PondTapOutcome(
            state = state.copy(
                gooseX = safeGooseX,
                gooseY = safeGooseY,
                mode = PondBehaviorMode.HONK_BURST,
                modeTicksRemaining = HONK_BURST_TICKS,
                activeLoop = CoreLoopId.HONK_JUMP,
            ),
            targetKind = PondTapTargetKind.GOOSE_HONK,
            focus = PondInspectorFocus.Goose,
            piezoCue = cue,
        )
    }

    fun tapCameo(state: PondWorldState): PondTapOutcome {
        return PondTapOutcome(
            state = state,
            targetKind = PondTapTargetKind.CAMEO_SELECT,
            focus = PondInspectorFocus.Cameo,
            piezoCue = PiezoCueId.GACHAPON_CRANK_CLICK,
        )
    }

    fun tapLandmark(
        state: PondWorldState,
        id: PondLandmarkId,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    ): PondTapOutcome = selectLandmark(state, id, snap, plan, landmarks)

    fun tapOpenGround(
        state: PondWorldState,
        x: Float,
        y: Float,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    ): PondTapOutcome {
        val safeGooseX = if (state.gooseX.isFinite()) state.gooseX.coerceIn(12f, 180f) else KEYHOLE_GOOSE_FOOT_X
        val safeGooseY = if (state.gooseY.isFinite()) state.gooseY.coerceIn(SHORE_TOP_Y, 112f) else KEYHOLE_GOOSE_FOOT_Y
        val clampedX = x.coerceIn(12f, 180f)
        val clampedY = y.coerceIn(SHORE_TOP_Y, 112f)
        if (plan.state == TwinStateId.OFF_WRIST) {
            return PondTapOutcome(
                state = state.copy(
                    tapRippleX = clampedX,
                    tapRippleY = clampedY,
                    tapRippleTicksLeft = TAP_RIPPLE_TICKS,
                ),
                targetKind = PondTapTargetKind.OPEN_WATER_OR_SHORE,
                focus = PondInspectorFocus.Goose,
                piezoCue = PiezoCueId.GACHAPON_CRANK_CLICK,
            )
        }

        val dx = clampedX - safeGooseX
        val dist = hypot(dx, clampedY - safeGooseY)
        val pierUnlocked = landmarks[PondLandmarkId.SAILING_PIER]?.isUnlocked == true
        val currentlySwim = isGooseSwimmingAt(safeGooseX, safeGooseY, pierUnlocked)
        val sprint = !currentlySwim && dist > SPRINT_DISTANCE_THRESHOLD && (snap.chargePct ?: 0.0) >= 50.0
        return PondTapOutcome(
            state = state.copy(
                gooseX = safeGooseX,
                gooseY = safeGooseY,
                targetX = clampedX,
                targetY = clampedY,
                facingDir = if (abs(dx) > 0.25f) (if (dx >= 0f) 1 else -1) else state.facingDir,
                mode = PondBehaviorMode.STEER_TO_TAP,
                activeLoop = if (sprint) CoreLoopId.Z4_Z5_SPRINT else CoreLoopId.WADDLE,
                tapRippleX = clampedX,
                tapRippleY = clampedY,
                tapRippleTicksLeft = TAP_RIPPLE_TICKS,
            ),
            targetKind = PondTapTargetKind.OPEN_WATER_OR_SHORE,
            focus = PondInspectorFocus.Goose,
            piezoCue = PiezoCueId.GACHAPON_CRANK_CLICK,
        )
    }

    /**
     * Overlays contextual landmark dwell props onto [basePlan] without overwriting active
     * physiological confounder sockets or `OFF_WRIST` refusal.
     */
    fun effectivePondRenderPlan(
        basePlan: TwinRenderPlan,
        state: PondWorldState,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    ): TwinRenderPlan {
        if (basePlan.state == TwinStateId.OFF_WRIST) return basePlan
        val near = state.nearLandmark?.takeIf { landmarks[it]?.isUnlocked == true }
        val sockets = LinkedHashMap(basePlan.sockets)
        var eyeOverlay = basePlan.eyeOverlay

        // Swimming across the cove sheds land mounts/footwear cleanly
        if (state.isSwimming) {
            sockets.remove(SocketSlot.MOUNT)
            sockets.remove(SocketSlot.FEET)
        } else if (near != null && (state.mode == PondBehaviorMode.DWELL_AT_LANDMARK || state.mode == PondBehaviorMode.NAP_BY_CAMPFIRE)) {
            when (near) {
                PondLandmarkId.ESPRESSO_SHACK -> {
                    sockets.putIfAbsent(SocketSlot.BEAK, TwinPropId.MOKA_ESPRESSO_POT)
                }
                PondLandmarkId.SAILING_PIER -> {
                    sockets.putIfAbsent(SocketSlot.HEAD, TwinPropId.CAPTAINS_HAT)
                }
                PondLandmarkId.COZY_CAMPFIRE -> {
                    sockets.putIfAbsent(SocketSlot.BACK, TwinPropId.KNITTED_BAYER_BLANKET)
                }
                PondLandmarkId.CEDAR_TRACK -> {
                    sockets.putIfAbsent(SocketSlot.HEAD, TwinPropId.TERRY_SWEATBAND)
                    sockets.putIfAbsent(SocketSlot.FEET, TwinPropId.CARBON_RUNNING_SHOES)
                }
                PondLandmarkId.LAB_GREENHOUSE -> {
                    if (eyeOverlay == null) eyeOverlay = TwinPropId.LAB_GOGGLES
                }
                PondLandmarkId.MOON_SHRINE -> {
                    sockets.putIfAbsent(SocketSlot.HEAD, TwinPropId.SLEEP_CAP)
                }
            }
        }

        return basePlan.copy(
            loop = state.activeLoop,
            sockets = sockets,
            eyeOverlay = eyeOverlay,
            honkBurstActive = state.mode == PondBehaviorMode.HONK_BURST,
        )
    }

    /**
     * Compiles the bottom Epistemic Plaque / Quip card for the active [PondInspectorFocus].
     */
    fun compileInspectorCard(
        focus: PondInspectorFocus,
        state: PondWorldState,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    ): PondInspectorCard = when (focus) {
        PondInspectorFocus.Goose -> {
            val effPlan = effectivePondRenderPlan(plan, state, landmarks)
            val quip = GooseQuipCompiler.compile(snap, effPlan)
            val gx = if (state.gooseX.isFinite()) state.gooseX.roundToInt() else KEYHOLE_GOOSE_FOOT_X.toInt()
            val gy = if (state.gooseY.isFinite()) state.gooseY.roundToInt() else KEYHOLE_GOOSE_FOOT_Y.toInt()
            val activityLabel = when {
                plan.state == TwinStateId.OFF_WRIST -> "OFF-WRIST SIGNPOST · (96, 77)"
                state.mode == PondBehaviorMode.HONK_BURST -> "HONK BURST!"
                state.isSwimming -> "SWIMMING COVE · ($gx, $gy)"
                state.nearLandmark != null -> "AT ${state.nearLandmark.shortLabel.uppercase(Locale.US)}"
                else -> "${state.mode.name.replace('_', ' ')} · ($gx, $gy)"
            }
            PondInspectorCard(
                kicker = "POCKET POND · $activityLabel",
                title = if (plan.state == TwinStateId.OFF_WRIST) TwinRenderPlan.OFF_WRIST_SIGNPOST_LABEL else "Silly Goose",
                subtitle = "State ${plan.state.name.replace('_', ' ')}",
                body = quip.text,
                portal = quip.portal,
                portalBadgeLabel = quip.portalBadgeLabel,
            )
        }

        is PondInspectorFocus.Landmark -> {
            val lm = focus.id
            val status = landmarks[lm] ?: PondLandmarkStatus(
                id = lm,
                tier = 0,
                metricSummary = "Unbuilt slot",
                plaqueCopy = "Unbuilt shoreline survey stake.",
            )
            val tierTag = if (status.tier > 0) "LV.${status.tier} LANDMARK" else "UNBUILT SURVEY STAKE"
            PondInspectorCard(
                kicker = "${status.slot.compassLabel.uppercase(Locale.US)} · $tierTag",
                title = lm.displayName,
                subtitle = status.metricSummary,
                body = status.plaqueCopy,
                portal = lm.portal,
                portalBadgeLabel = lm.portalBadgeLabel,
            )
        }

        PondInspectorFocus.Cameo -> {
            val speciesTitle = when (state.cameoSpecies) {
                PondCameoSpecies.PERTH_BLACK_SWAN -> "Perth Black Swan"
                PondCameoSpecies.LILYPAD_FROG -> "Dr. Rana · Lilypad Frog"
                PondCameoSpecies.NONE -> "Quiet Cove Water"
            }
            val portal = when (state.cameoSpecies) {
                PondCameoSpecies.PERTH_BLACK_SWAN -> QuipPortal.SLEEP_DETAIL
                PondCameoSpecies.LILYPAD_FROG -> QuipPortal.RECOVERY_DETAIL
                PondCameoSpecies.NONE -> QuipPortal.NONE
            }
            val badge = when (state.cameoSpecies) {
                PondCameoSpecies.PERTH_BLACK_SWAN -> "SLEEP ›"
                PondCameoSpecies.LILYPAD_FROG -> "RECOVERY ›"
                PondCameoSpecies.NONE -> null
            }
            PondInspectorCard(
                kicker = "NOCTURNAL VISITOR · RHR-NADIR CAMEO",
                title = speciesTitle,
                subtitle = if (state.hasCompanionFrog) "Accompanied by Dr. Rana on lotus pad" else "Overnight biometric visitor",
                body = state.cameoFieldNote ?: "Cove calm overnight.",
                portal = portal,
                portalBadgeLabel = badge,
            )
        }
    }

    private fun resolveTapHonkCue(plan: TwinRenderPlan): PiezoCueId =
        plan.piezoCueOnTransition ?: when (plan.state) {
            TwinStateId.OFF_WRIST -> PiezoCueId.OFF_WRIST_SAD_HONK
            TwinStateId.CAFFEINE_PEAK,
            TwinStateId.BATEMAN_WIRED_EYE,
            -> PiezoCueId.ESPRESSO_DOUBLE_HONK
            TwinStateId.SLEEP_LOAF -> PiezoCueId.SLEEPY_LOAF_MURMUR
            else -> PiezoCueId.CLASSIC_HONK
        }

    private fun nearestUnlockedLandmark(
        x: Float,
        y: Float,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
    ): PondLandmarkId? {
        var best: PondLandmarkId? = null
        var bestDist = 18f
        for ((id, status) in landmarks) {
            if (!status.isUnlocked) continue
            val dStand = hypot(x - status.slot.standX, y - status.slot.standY)
            val dAnchor = hypot(x - status.slot.anchorX.toFloat(), y - status.slot.anchorY.toFloat())
            val d = min(dStand, dAnchor)
            if (d <= bestDist) {
                bestDist = d
                best = id
            }
        }
        return best
    }

    private fun resolveDwellLoop(
        mode: PondBehaviorMode,
        nearLandmark: PondLandmarkId?,
        isSwimming: Boolean,
        plan: TwinRenderPlan,
    ): CoreLoopId {
        if (isSwimming) return CoreLoopId.WADDLE
        if (mode == PondBehaviorMode.NAP_BY_CAMPFIRE || plan.state == TwinStateId.SLEEP_LOAF) {
            return CoreLoopId.SLEEP_LOAF
        }
        if (plan.state == TwinStateId.BATEMAN_WIRED_EYE) {
            return CoreLoopId.BATEMAN_WIRED_EYE
        }
        if (nearLandmark == PondLandmarkId.MOON_SHRINE || plan.state == TwinStateId.BREATHWORK_FLOAT) {
            return CoreLoopId.BREATHWORK_FLOAT
        }
        if (plan.state == TwinStateId.POST_MEAL_PECK_GULP) {
            return CoreLoopId.POST_MEAL_PECK_GULP
        }
        return CoreLoopId.IDLE_PERCH
    }

    private fun chooseNextAutonomousTarget(
        state: PondWorldState,
        snap: GooseTwinSignalSnapshot,
        plan: TwinRenderPlan,
        landmarks: Map<PondLandmarkId, PondLandmarkStatus>,
        vaultSeed: Long,
        pierUnlocked: Boolean,
    ): PondWorldState {
        val epochDay = parseCivilEpochDay(snap.civilDateIso)
        val mix = SplitMix64.mix(vaultSeed, (epochDay shl 20) xor state.tick.toLong())
        val uChoice = SplitMix64.unitDouble(mix, 1L)
        val uSub = SplitMix64.unitDouble(mix, 2L)

        val isAm = snap.localMinuteOfDay in 330..690
        val isNight = isNightBackdrop(snap, plan)
        val lowChargeOrRest = snap.restModeActive || ((snap.chargePct?.takeIf { it.isFinite() } ?: 100.0) < 36.0)

        val unlocked = PondLandmarkId.entries.filter { landmarks[it]?.isUnlocked == true }

        // ~30% chance to paddle across open cove water (unless resting in low-Charge loaf)
        if (!lowChargeOrRest && uChoice < 0.30) {
            val wp = COVE_SWIM_WAYPOINTS[(uSub * COVE_SWIM_WAYPOINTS.size).toInt().coerceIn(0, COVE_SWIM_WAYPOINTS.lastIndex)]
            val dx = wp[0] - state.gooseX
            return state.copy(
                targetX = wp[0],
                targetY = wp[1],
                facingDir = if (abs(dx) > 0.25f) (if (dx >= 0f) 1 else -1) else state.facingDir,
                mode = PondBehaviorMode.SWIM_COVE,
                modeTicksRemaining = 24,
                activeLoop = CoreLoopId.WADDLE,
                isSwimming = isGooseSwimmingAt(state.gooseX, state.gooseY, pierUnlocked),
            )
        }

        // Weighted landmark selection when at least 1 habit landmark is unlocked
        if (unlocked.isNotEmpty() && uChoice < 0.82) {
            var totalWeight = 0.0
            val weights = DoubleArray(unlocked.size)
            for (i in unlocked.indices) {
                val lm = unlocked[i]
                var w = 1.0
                when (lm) {
                    PondLandmarkId.ESPRESSO_SHACK ->
                        if (isAm || snap.caffeineActiveNowMg >= 25.0) w *= 2.0
                    PondLandmarkId.MOON_SHRINE ->
                        if (isNight) w *= 2.0
                    PondLandmarkId.COZY_CAMPFIRE ->
                        if (lowChargeOrRest || isNight) w *= 2.4
                    PondLandmarkId.SAILING_PIER ->
                        if (snap.sailingActiveNow || TwinModality.SAILING in snap.verifiedTodayModalities) w *= 1.9
                    PondLandmarkId.CEDAR_TRACK ->
                        if ((snap.dayStrain ?: 0.0) >= 8.0 || snap.verifiedTodayModalities.isNotEmpty()) w *= 1.8
                    PondLandmarkId.LAB_GREENHOUSE ->
                        if (snap.activeTrial != null) w *= 1.8
                }
                if (lm == state.nearLandmark && unlocked.size > 1) {
                    w *= 0.35 // Prefer visiting another shoreline landmark rather than staying put forever
                }
                weights[i] = w
                totalWeight += w
            }

            var cursor = uSub * totalWeight
            var picked = unlocked.last()
            for (i in unlocked.indices) {
                cursor -= weights[i]
                if (cursor <= 0.0) {
                    picked = unlocked[i]
                    break
                }
            }
            val slot = landmarks[picked]?.slot ?: picked.defaultSlot
            val dx = slot.standX - state.gooseX
            val dist = hypot(dx, slot.standY - state.gooseY)
            if (dist <= 2.5f) {
                val dwellMode = if (picked == PondLandmarkId.COZY_CAMPFIRE) {
                    PondBehaviorMode.NAP_BY_CAMPFIRE
                } else {
                    PondBehaviorMode.DWELL_AT_LANDMARK
                }
                return state.copy(
                    mode = dwellMode,
                    modeTicksRemaining = 14,
                    activeLoop = resolveDwellLoop(dwellMode, picked, false, plan),
                    nearLandmark = picked,
                )
            }
            val sprint = plan.state == TwinStateId.Z4_Z5_SPRINT ||
                (picked == PondLandmarkId.CEDAR_TRACK && dist > SPRINT_DISTANCE_THRESHOLD && (snap.chargePct ?: 0.0) >= 60.0)
            return state.copy(
                targetX = slot.standX,
                targetY = slot.standY,
                facingDir = if (abs(dx) > 0.25f) (if (dx >= 0f) 1 else -1) else state.facingDir,
                mode = PondBehaviorMode.WALK_TO_LANDMARK,
                modeTicksRemaining = 40,
                activeLoop = if (sprint) CoreLoopId.Z4_Z5_SPRINT else CoreLoopId.WADDLE,
                isSwimming = isGooseSwimmingAt(state.gooseX, state.gooseY, pierUnlocked),
            )
        }

        // Open shoreline patrol waypoint (ensures zero-landmark ponds still feel alive)
        val wpIdx = (uSub * SHORE_PATROL_WAYPOINTS.size).toInt().coerceIn(0, SHORE_PATROL_WAYPOINTS.lastIndex)
        val wp = SHORE_PATROL_WAYPOINTS[wpIdx]
        val dx = wp[0] - state.gooseX
        val dist = hypot(dx, wp[1] - state.gooseY)
        if (dist <= 2.5f) {
            return state.copy(
                mode = PondBehaviorMode.PERCH_IDLE,
                modeTicksRemaining = 10,
                activeLoop = resolveDwellLoop(PondBehaviorMode.PERCH_IDLE, state.nearLandmark, false, plan),
            )
        }
        return state.copy(
            targetX = wp[0],
            targetY = wp[1],
            facingDir = if (abs(dx) > 0.25f) (if (dx >= 0f) 1 else -1) else state.facingDir,
            mode = PondBehaviorMode.WALK_TO_LANDMARK,
            modeTicksRemaining = 36,
            activeLoop = if (plan.state == TwinStateId.Z4_Z5_SPRINT) CoreLoopId.Z4_Z5_SPRINT else CoreLoopId.WADDLE,
            isSwimming = isGooseSwimmingAt(state.gooseX, state.gooseY, pierUnlocked),
        )
    }
}
