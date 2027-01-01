package com.noop.biohack.twin

import com.noop.biohack.ConfounderType
import java.util.EnumMap

/**
 * Immutable state-machine memory carried across evaluations (`SM-25`).
 * Zero mutable globals, zero wall-clock reads, 100% deterministic replay.
 */
data class TwinMachineMemory(
    val committedState: TwinStateId = TwinStateId.IDLE_PERCH,
    val stateEnteredAtMs: Long = 0L,
    val committedBackdrop: TwinBackdropId = TwinBackdropId.DAY_COVE,
    val z4AboveSinceMs: Long? = null,
    val z4BelowSinceMs: Long? = null,
    val opticalLockSinceMs: Long? = null,
    val caffeinePeakLatch: Boolean = false,
    val espressoPropLatch: Boolean = false,
    val wiredEyeLatch: Boolean = false,
    val lowChargeLoafLatch: Boolean = false,
    val postMealLatch: Boolean = false,
    val greenWaddleLatch: Boolean = false,
    val lastHonkImpulseId: Long = 0L,
    val honkStartedAtMs: Long = -10_000L,
)

data class TwinMachineStep(
    val memory: TwinMachineMemory,
    val plan: TwinRenderPlan,
)

/**
 * `SM-25` — Pure-JVM Silly Goose Digital Twin State Machine (`P0..P8` priority ladder).
 *
 * Enforces:
 * - Asymmetric Schmitt hysteresis & sustained cardiac/optical gates (`SchmittHysteresisResolver`)
 * - Minimum dwell locks preventing flicker during threshold oscillation
 * - Honest `OFF_WRIST` refusal (`[ GONE HONKIN' ]`, `0 fps`, empty sockets)
 * - Bateman caffeine bedtime collision (`night && max(caffNow, caffBed) >= 28.0 mg` -> `BATEMAN_WIRED_EYE`)
 * - Orthogonal stateless confounder prop stacking (e.g., `MINING_HEADLAMP_0142` + `LAB_GOGGLES` + `MOKA_ESPRESSO_POT`)
 * - `HONK_JUMP` 750 ms burst + 750 ms refractory impulse overlay
 */
object GooseTwinStateMachine {

    fun evaluate(
        prev: TwinMachineMemory,
        snap: GooseTwinSignalSnapshot,
    ): TwinMachineStep {
        val nowMs = snap.monotonicElapsedMs

        // 1. Sustained cardiac & optical timers (reset cleanly on backward clock skew)
        val bpm = snap.liveBpm
        // Without zones there is no zone judgement: no rate is in zone 4, and no chosen target zone counts.
        val z4 = snap.z4ThresholdBpm
        val z4AboveSince = when {
            z4 != null && bpm != null && bpm >= z4 -> prev.z4AboveSinceMs?.takeIf { it <= nowMs } ?: nowMs
            else -> null
        }
        val z4BelowSince = when {
            z4 == null || bpm == null || bpm <= z4 - SchmittHysteresisResolver.Z4_EXIT_DELTA_BPM -> prev.z4BelowSinceMs?.takeIf { it <= nowMs } ?: nowMs
            else -> null
        }
        val opticalSince = if (
            snap.wearStatus != TwinWearStatus.OFF_WRIST &&
            (bpm != null || snap.wearStatus == TwinWearStatus.SCORED)
        ) {
            prev.opticalLockSinceMs?.takeIf { it <= nowMs } ?: nowMs
        } else {
            null
        }

        // 2. Continuous asymmetric Schmitt latches
        val maxNightCaff = maxOf(snap.caffeineActiveNowMg, snap.caffeineAtBedtimeMg)
        val inNightBand = SchmittHysteresisResolver.isInNightPreBedWindow(
            localMinuteOfDay = snap.localMinuteOfDay,
            plannedBedtimeMinuteOfDay = snap.plannedBedtimeMinuteOfDay,
            inSleepWindow = snap.inSleepWindow,
        )
        val wiredLatch = if (!inNightBand) {
            false
        } else {
            SchmittHysteresisResolver.schmittHigh(
                prev = prev.wiredEyeLatch,
                value = maxNightCaff,
                enterAtOrAbove = SchmittHysteresisResolver.WIRED_CAFF_ENTER_MG,
                exitAtOrBelow = SchmittHysteresisResolver.WIRED_CAFF_EXIT_MG,
            )
        }

        val caffPeakLatch = SchmittHysteresisResolver.schmittHigh(
            prev = prev.caffeinePeakLatch,
            value = snap.caffeineActiveNowMg,
            enterAtOrAbove = SchmittHysteresisResolver.PEAK_CAFF_ENTER_MG,
            exitAtOrBelow = SchmittHysteresisResolver.PEAK_CAFF_EXIT_MG,
        )
        val espressoLatch = SchmittHysteresisResolver.schmittHigh(
            prev = prev.espressoPropLatch,
            value = snap.caffeineActiveNowMg,
            enterAtOrAbove = SchmittHysteresisResolver.ESPRESSO_PROP_ENTER_MG,
            exitAtOrBelow = SchmittHysteresisResolver.ESPRESSO_PROP_EXIT_MG,
        )
        val finiteChargePct = snap.chargePct?.takeIf { it.isFinite() }
        val lowChargeLatch = SchmittHysteresisResolver.schmittLow(
            prev = prev.lowChargeLoafLatch,
            value = finiteChargePct,
            enterBelow = SchmittHysteresisResolver.LOW_CHARGE_ENTER_PCT,
            exitAtOrAbove = SchmittHysteresisResolver.LOW_CHARGE_EXIT_PCT,
        )
        val greenChargeLatch = SchmittHysteresisResolver.schmittHigh(
            prev = prev.greenWaddleLatch,
            value = finiteChargePct ?: 0.0,
            enterAtOrAbove = SchmittHysteresisResolver.GREEN_CHARGE_ENTER_PCT,
            exitAtOrBelow = SchmittHysteresisResolver.GREEN_CHARGE_EXIT_PCT,
        )
        val mealElapsedSec = snap.lastMealEpochSec?.let { snap.wallEpochSec - it }
        val mealLatch = SchmittHysteresisResolver.schmittMealElapsed(prev.postMealLatch, mealElapsedSec)

        // 3. Evaluate P0..P8 physiological candidate state
        val wasOffWrist = prev.committedState == TwinStateId.OFF_WRIST
        val offWristActive = if (snap.wearStatus == TwinWearStatus.OFF_WRIST) {
            true
        } else if (wasOffWrist) {
            val relockedLongEnough = snap.wearStatus == TwinWearStatus.SCORED ||
                (opticalSince != null && (nowMs - opticalSince) >= SchmittHysteresisResolver.OPTICAL_RELOCK_MS)
            !relockedLongEnough
        } else {
            false
        }

        val wasSprinting = prev.committedState == TwinStateId.Z4_Z5_SPRINT
        val z4Active = if (z4 == null) {
            false
        } else if (wasSprinting) {
            val exitedLongEnough = (snap.activeWorkoutZone ?: 0) < 4 &&
                z4BelowSince != null &&
                (nowMs - z4BelowSince) >= SchmittHysteresisResolver.Z4_EXIT_SUSTAIN_MS
            !exitedLongEnough
        } else {
            (snap.activeWorkoutZone ?: 0) >= 4 ||
                (z4AboveSince != null && (nowMs - z4AboveSince) >= SchmittHysteresisResolver.Z4_ENTER_SUSTAIN_MS)
        }

        val breathActive = snap.breathPacerActive ||
            (
                snap.lastBreathCompletedEpochSec != null &&
                    (snap.wallEpochSec - snap.lastBreathCompletedEpochSec) in 0L until SchmittHysteresisResolver.BREATH_LINGER_MAX_SEC
                )

        val loafActive = snap.restModeActive || snap.inSleepWindow || lowChargeLatch
        val sailedEarlierToday = TwinModality.SAILING in snap.verifiedTodayModalities
        val sailingStateActive = snap.sailingActiveNow || (sailedEarlierToday && !wiredLatch && !loafActive)

        val rawTargetState = when {
            offWristActive -> TwinStateId.OFF_WRIST
            z4Active -> TwinStateId.Z4_Z5_SPRINT
            breathActive -> TwinStateId.BREATHWORK_FLOAT
            sailingStateActive -> TwinStateId.SAILING_REGATTA
            wiredLatch -> TwinStateId.BATEMAN_WIRED_EYE
            loafActive -> TwinStateId.SLEEP_LOAF
            mealLatch -> TwinStateId.POST_MEAL_PECK_GULP
            caffPeakLatch -> TwinStateId.CAFFEINE_PEAK
            else -> TwinStateId.IDLE_PERCH
        }

        // 4. Enforce minimum dwell lock (higher priorities preempt immediately; relaxation waits for dwell)
        val settledState = SchmittHysteresisResolver.resolveDwellLockedState(
            current = prev.committedState,
            rawTarget = rawTargetState,
            stateEnteredAtMs = prev.stateEnteredAtMs,
            nowMs = nowMs,
        )
        val nextStateEnteredAt = if (settledState != prev.committedState || nowMs < prev.stateEnteredAtMs) {
            nowMs
        } else {
            prev.stateEnteredAtMs
        }

        // 5. HONK_JUMP tap impulse & 750 ms refractory gate
        val tapRequested = snap.honkTapImpulseId > prev.lastHonkImpulseId
        val sinceLastHonk = nowMs - prev.honkStartedAtMs
        val refractoryClear = sinceLastHonk < 0L || sinceLastHonk >= SchmittHysteresisResolver.HONK_REFRACTORY_MS
        val triggerNewHonk = tapRequested && refractoryClear
        val honkStartedAt = when {
            triggerNewHonk -> nowMs
            sinceLastHonk < 0L -> nowMs - SchmittHysteresisResolver.HONK_DURATION_MS
            else -> prev.honkStartedAtMs
        }
        val inHonkBurst = (nowMs - honkStartedAt) in 0L until SchmittHysteresisResolver.HONK_DURATION_MS

        val baseLoop = resolveCoreLoop(
            state = settledState,
            snap = snap,
            greenChargeLatch = greenChargeLatch,
        )
        val honkBurstActive = inHonkBurst && settledState != TwinStateId.OFF_WRIST
        val finalLoop = if (honkBurstActive) CoreLoopId.HONK_JUMP else baseLoop

        val piezoCue: PiezoCueId? = if (triggerNewHonk) {
            when {
                settledState == TwinStateId.OFF_WRIST -> PiezoCueId.OFF_WRIST_SAD_HONK
                caffPeakLatch || settledState == TwinStateId.BATEMAN_WIRED_EYE -> PiezoCueId.ESPRESSO_DOUBLE_HONK
                settledState == TwinStateId.SLEEP_LOAF -> PiezoCueId.SLEEPY_LOAF_MURMUR
                else -> PiezoCueId.CLASSIC_HONK
            }
        } else {
            null
        }

        // 6. Backdrop with 15-minute solar hysteresis
        val backdrop = SchmittHysteresisResolver.resolveBackdropWithHysteresis(
            prev = prev.committedBackdrop,
            localMinuteOfDay = snap.localMinuteOfDay,
            sailingStateActive = settledState == TwinStateId.SAILING_REGATTA,
            sleepOrRestActive = settledState == TwinStateId.SLEEP_LOAF || settledState == TwinStateId.BATEMAN_WIRED_EYE,
        )

        // 7. Orthogonal 6-Socket Paper-Doll Rig + Eye-Bridge Overlay + Confounder Detector
        val rigAssembly = resolveSocketsAndConfounders(
            snap = snap,
            state = settledState,
            espressoLatch = espressoLatch,
            mealLatch = mealLatch,
            sailingContext = settledState == TwinStateId.SAILING_REGATTA || snap.sailingActiveNow || sailedEarlierToday,
        )

        // 8. Hardware Frame Period (0L during OFF_WRIST & IDLE_PERCH 14s stillness latch!)
        val framePeriodMs = when (finalLoop) {
            CoreLoopId.OFF_WRIST_SIGNPOST -> 0L
            CoreLoopId.IDLE_PERCH -> {
                val phase = ((nowMs - nextStateEnteredAt).coerceAtLeast(0L)) % SchmittHysteresisResolver.IDLE_CYCLE_MS
                if (phase < SchmittHysteresisResolver.IDLE_PERCH_STILL_MS) 0L else 250L
            }
            CoreLoopId.WADDLE -> if (settledState == TwinStateId.CAFFEINE_PEAK || caffPeakLatch) 166L else 200L
            else -> finalLoop.defaultFramePeriodMs
        }

        val trialActive = snap.activeTrial?.isInActiveInterventionPhase == true
        val accentRole = when {
            trialActive && rigAssembly.hasConfounderStack -> TwinSignalAccentRole.WARNING_AMBER
            trialActive -> TwinSignalAccentRole.LAB_MINT
            settledState == TwinStateId.Z4_Z5_SPRINT -> TwinSignalAccentRole.STRAIN_COBALT
            settledState == TwinStateId.BREATHWORK_FLOAT || settledState == TwinStateId.SLEEP_LOAF ->
                TwinSignalAccentRole.SLEEP_SLATE
            finiteChargePct != null -> TwinSignalAccentRole.RECOVERY_TIER
            else -> TwinSignalAccentRole.NONE_COPPER_ONLY
        }

        val nextMem = TwinMachineMemory(
            committedState = settledState,
            stateEnteredAtMs = nextStateEnteredAt,
            committedBackdrop = backdrop,
            z4AboveSinceMs = z4AboveSince,
            z4BelowSinceMs = z4BelowSince,
            opticalLockSinceMs = opticalSince,
            caffeinePeakLatch = caffPeakLatch,
            espressoPropLatch = espressoLatch,
            wiredEyeLatch = wiredLatch,
            lowChargeLoafLatch = lowChargeLatch,
            postMealLatch = mealLatch,
            greenWaddleLatch = greenChargeLatch,
            lastHonkImpulseId = maxOf(prev.lastHonkImpulseId, snap.honkTapImpulseId),
            honkStartedAtMs = honkStartedAt,
        )

        return TwinMachineStep(
            memory = nextMem,
            plan = TwinRenderPlan(
                state = settledState,
                species = snap.cosmetics.species,
                loop = finalLoop,
                backdrop = backdrop,
                framePeriodMs = framePeriodMs,
                sockets = rigAssembly.sockets,
                eyeOverlay = rigAssembly.eyeOverlay,
                stackedProps = rigAssembly.stackedProps,
                signalAccent = accentRole,
                detectedConfounderToFlag = rigAssembly.unloggedConfounder,
                hasConfounderStack = rigAssembly.hasConfounderStack,
                piezoCueOnTransition = piezoCue,
                honkBurstActive = honkBurstActive,
            ),
        )
    }

    private fun resolveCoreLoop(
        state: TwinStateId,
        snap: GooseTwinSignalSnapshot,
        greenChargeLatch: Boolean,
    ): CoreLoopId = when (state) {
        TwinStateId.OFF_WRIST -> CoreLoopId.OFF_WRIST_SIGNPOST
        TwinStateId.Z4_Z5_SPRINT -> CoreLoopId.Z4_Z5_SPRINT
        TwinStateId.BREATHWORK_FLOAT -> CoreLoopId.BREATHWORK_FLOAT
        TwinStateId.SAILING_REGATTA -> CoreLoopId.WADDLE
        TwinStateId.BATEMAN_WIRED_EYE -> CoreLoopId.BATEMAN_WIRED_EYE
        TwinStateId.SLEEP_LOAF -> CoreLoopId.SLEEP_LOAF
        TwinStateId.POST_MEAL_PECK_GULP -> CoreLoopId.POST_MEAL_PECK_GULP
        TwinStateId.CAFFEINE_PEAK -> CoreLoopId.WADDLE
        TwinStateId.IDLE_PERCH ->
            if (snap.activeWorkoutModality != null || greenChargeLatch) CoreLoopId.WADDLE else CoreLoopId.IDLE_PERCH
    }

    private data class RigAssembly(
        val sockets: Map<SocketSlot, TwinPropId>,
        val eyeOverlay: TwinPropId?,
        val stackedProps: Set<TwinPropId>,
        val unloggedConfounder: ConfounderType?,
        val hasConfounderStack: Boolean,
    )

    private fun resolveSocketsAndConfounders(
        snap: GooseTwinSignalSnapshot,
        state: TwinStateId,
        espressoLatch: Boolean,
        mealLatch: Boolean,
        sailingContext: Boolean,
    ): RigAssembly {
        if (state == TwinStateId.OFF_WRIST) {
            return RigAssembly(
                sockets = emptyMap(),
                eyeOverlay = null,
                stackedProps = emptySet(),
                unloggedConfounder = null,
                hasConfounderStack = false,
            )
        }

        val out = EnumMap<SocketSlot, TwinPropId>(SocketSlot::class.java)
        val c = snap.cosmetics
        val finiteChargePct = snap.chargePct?.takeIf { it.isFinite() } ?: 0.0
        val finiteDayStrain = snap.dayStrain?.takeIf { it.isFinite() } ?: 0.0
        val awake01to05 = !snap.inSleepWindow && snap.localMinuteOfDay in 60..299
        val trialActive = snap.activeTrial?.isInActiveInterventionPhase == true

        // Acute protocol confounder detector for active N-of-1 trials
        val unloggedConfounder: ConfounderType? = if (trialActive) {
            val already = snap.activeTrial?.loggedConfoundersToday.orEmpty()
            val minutesToBed = ((snap.plannedBedtimeMinuteOfDay - snap.localMinuteOfDay) + 1440) % 1440
            val lateMealRisk = mealLatch && minutesToBed in 0..120
            when {
                snap.feverFlagged && ConfounderType.FEVER !in already -> ConfounderType.FEVER
                snap.ethanolActiveDuringSleep && ConfounderType.ALCOHOL !in already -> ConfounderType.ALCOHOL
                lateMealRisk && ConfounderType.LATE_MEAL !in already -> ConfounderType.LATE_MEAL
                finiteDayStrain >= 16.5 && ConfounderType.EXTREME_STRAIN !in already ->
                    ConfounderType.EXTREME_STRAIN
                else -> null
            }
        } else {
            null
        }

        val hasConfounderStack = trialActive && (
            unloggedConfounder != null ||
                awake01to05 ||
                (snap.localMinuteOfDay >= 1080 && snap.caffeineAtBedtimeMg >= 50.0)
            )

        // Derived HEAD+(1,+2) eye-bridge overlay stacks orthogonally beneath crown hats (never duplicated into sockets[HEAD])
        val eyeOverlay: TwinPropId? = when {
            trialActive -> TwinPropId.LAB_GOGGLES
            finiteChargePct >= SchmittHysteresisResolver.GREEN_CHARGE_ENTER_PCT && snap.localMinuteOfDay in 480..1080 &&
                c.isUnlocked(TwinPropId.POLARIZED_YACHT_SHADES) -> TwinPropId.POLARIZED_YACHT_SHADES
            else -> null
        }

        // HEAD crown socket priority: Acute 01:42 Headlamp > Sprint/High-Strain Sweatband > Modality Hat > Sleep Cap > Crown > Pinned
        val headItem: TwinPropId? = when {
            awake01to05 -> TwinPropId.MINING_HEADLAMP_0142
            state == TwinStateId.Z4_Z5_SPRINT || finiteDayStrain >= 14.5 -> TwinPropId.TERRY_SWEATBAND
            TwinModality.TRIATHLON in snap.verifiedTodayModalities && c.isUnlocked(TwinPropId.TRI_AERO_HELMET) ->
                TwinPropId.TRI_AERO_HELMET
            sailingContext && state != TwinStateId.SLEEP_LOAF && state != TwinStateId.BATEMAN_WIRED_EYE &&
                c.isUnlocked(TwinPropId.CAPTAINS_HAT) -> TwinPropId.CAPTAINS_HAT
            state == TwinStateId.SLEEP_LOAF && c.isUnlocked(TwinPropId.SLEEP_CAP) -> TwinPropId.SLEEP_CAP
            snap.latestFalsifiedTrialId != null && c.isUnlocked(TwinPropId.TINFOIL_NOOTROPIC_CROWN) ->
                TwinPropId.TINFOIL_NOOTROPIC_CROWN
            c.pinnedHeadOverride != null &&
                c.pinnedHeadOverride.primarySocket == SocketSlot.HEAD &&
                !c.pinnedHeadOverride.isEyeBridgeOverlay &&
                c.isUnlocked(c.pinnedHeadOverride) -> c.pinnedHeadOverride
            else -> null
        }
        if (headItem != null) {
            out[SocketSlot.HEAD] = headItem
        }

        // BEAK socket: Espresso PK > Post-meal Sourdough > Strength Kettlebell > Chimera Mad Lab
        val beakItem: TwinPropId? = when {
            espressoLatch || state == TwinStateId.BATEMAN_WIRED_EYE || state == TwinStateId.CAFFEINE_PEAK ->
                TwinPropId.MOKA_ESPRESSO_POT
            state == TwinStateId.POST_MEAL_PECK_GULP -> TwinPropId.SOURDOUGH_LOAF
            TwinModality.STRENGTH in snap.verifiedTodayModalities && c.isUnlocked(TwinPropId.TINY_KETTLEBELL) ->
                TwinPropId.TINY_KETTLEBELL
            snap.chimeraSecondary == SpeciationLineage.MAD_LAB -> TwinPropId.MOKA_ESPRESSO_POT
            else -> null
        }
        if (beakItem != null) out[SocketSlot.BEAK] = beakItem

        // BACK socket: Rest/Sleep Blanket > Occam's Razor Crest > Cycling Drafting Cape
        val backItem: TwinPropId? = when {
            state == TwinStateId.SLEEP_LOAF || state == TwinStateId.BATEMAN_WIRED_EYE || snap.restModeActive ->
                TwinPropId.KNITTED_BAYER_BLANKET
            snap.latestFalsifiedTrialId != null && c.isUnlocked(TwinPropId.OCCAMS_RAZOR_CREST) ->
                TwinPropId.OCCAMS_RAZOR_CREST
            TwinModality.CYCLING in snap.verifiedTodayModalities && c.isUnlocked(TwinPropId.DRAFTING_TUCK_CAPE) ->
                TwinPropId.DRAFTING_TUCK_CAPE
            else -> null
        }
        if (backItem != null) out[SocketSlot.BACK] = backItem

        // FEET socket: Carbon Running Shoes when Running unlocked & active/verified today
        if (
            (snap.activeWorkoutModality == TwinModality.RUNNING || TwinModality.RUNNING in snap.verifiedTodayModalities) &&
            c.isUnlocked(TwinPropId.CARBON_RUNNING_SHOES)
        ) {
            out[SocketSlot.FEET] = TwinPropId.CARBON_RUNNING_SHOES
        }

        // MOUNT socket: Tacking Dinghy > Road Bicycle > Campfire Chair (Rest Mode) > Pinned
        val mountItem: TwinPropId? = when {
            state == TwinStateId.SAILING_REGATTA && c.isUnlocked(TwinPropId.TACKING_DINGHY_MOUNT) ->
                TwinPropId.TACKING_DINGHY_MOUNT
            (TwinModality.CYCLING in snap.verifiedTodayModalities || TwinModality.TRIATHLON in snap.verifiedTodayModalities) &&
                c.isUnlocked(TwinPropId.PIXEL_ROAD_BICYCLE) &&
                state != TwinStateId.SLEEP_LOAF && state != TwinStateId.BATEMAN_WIRED_EYE ->
                TwinPropId.PIXEL_ROAD_BICYCLE
            snap.restModeActive && c.isUnlocked(TwinPropId.CAMPFIRE_CHAIR) -> TwinPropId.CAMPFIRE_CHAIR
            c.pinnedMountOverride != null &&
                c.pinnedMountOverride.primarySocket == SocketSlot.MOUNT &&
                c.isUnlocked(c.pinnedMountOverride) -> c.pinnedMountOverride
            else -> null
        }
        if (mountItem != null) out[SocketSlot.MOUNT] = mountItem

        // AURA socket: Coach [···] / Confounder Alert > Sprint Speed-Lines > Sailing Spray > Strength Chalk
        val auraItem: TwinPropId? = when {
            snap.hasUnseenCoachCue || hasConfounderStack -> TwinPropId.COACH_PEEK_BUBBLE
            state == TwinStateId.Z4_Z5_SPRINT && c.isUnlocked(TwinPropId.SPEED_LINES_AURA) ->
                TwinPropId.SPEED_LINES_AURA
            state == TwinStateId.SAILING_REGATTA && c.isUnlocked(TwinPropId.SEA_SPRAY_AURA) ->
                TwinPropId.SEA_SPRAY_AURA
            TwinModality.STRENGTH in snap.verifiedTodayModalities && c.isUnlocked(TwinPropId.CHALK_CLAP_AURA) ->
                TwinPropId.CHALK_CLAP_AURA
            else -> null
        }
        if (auraItem != null) out[SocketSlot.AURA] = auraItem

        val stacked = LinkedHashSet<TwinPropId>()
        stacked.addAll(out.values)
        if (eyeOverlay != null) stacked.add(eyeOverlay)

        return RigAssembly(
            sockets = out,
            eyeOverlay = eyeOverlay,
            stackedProps = stacked,
            unloggedConfounder = unloggedConfounder,
            hasConfounderStack = hasConfounderStack,
        )
    }
}
