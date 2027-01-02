package com.noop.biohack.twin

import com.noop.biohack.ConfounderType
import com.noop.biohack.ProtocolState
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GooseTwinStateMachineTest {

    private fun baseSnap(
        monotonicMs: Long = 0L,
        wallSec: Long = 1_800_000_000L,
        localMin: Int = 720, // 12:00
        plannedBedMin: Int = 1380, // 23:00
        inSleepWindow: Boolean = false,
        wearStatus: TwinWearStatus = TwinWearStatus.SCORED,
        chargePct: Double? = 60.0,
        liveBpm: Int? = null,
        z4ThresholdBpm: Int? = 152,
        activeWorkoutZone: Int? = null,
        breathPacerActive: Boolean = false,
        lastBreathCompletedEpochSec: Long? = null,
        caffeineNowMg: Double = 0.0,
        caffeineBedMg: Double = 0.0,
        lastMealEpochSec: Long? = null,
        restModeActive: Boolean = false,
        sailingActiveNow: Boolean = false,
        verifiedTodayModalities: Set<TwinModality> = emptySet(),
        activeTrial: TwinTrialContext? = null,
        hasUnseenCoachCue: Boolean = false,
        honkTapImpulseId: Long = 0L,
        cosmetics: EquippedTwinCosmetics = EquippedTwinCosmetics(
            unlockedGearMask = TwinPropId.entries.fold(0L) { acc, p -> acc or p.bitMask },
        ),
    ): GooseTwinSignalSnapshot = GooseTwinSignalSnapshot(
        monotonicElapsedMs = monotonicMs,
        wallEpochSec = wallSec,
        civilDateIso = "2026-12-01",
        localMinuteOfDay = localMin,
        plannedBedtimeMinuteOfDay = plannedBedMin,
        inSleepWindow = inSleepWindow,
        wearStatus = wearStatus,
        chargePct = chargePct,
        liveBpm = liveBpm,
        z4ThresholdBpm = z4ThresholdBpm,
        activeWorkoutZone = activeWorkoutZone,
        breathPacerActive = breathPacerActive,
        lastBreathCompletedEpochSec = lastBreathCompletedEpochSec,
        caffeineActiveNowMg = caffeineNowMg,
        caffeineAtBedtimeMg = caffeineBedMg,
        lastMealEpochSec = lastMealEpochSec,
        restModeActive = restModeActive,
        sailingActiveNow = sailingActiveNow,
        verifiedTodayModalities = verifiedTodayModalities,
        activeTrial = activeTrial,
        hasUnseenCoachCue = hasUnseenCoachCue,
        honkTapImpulseId = honkTapImpulseId,
        cosmetics = cosmetics,
    )

    @Test
    fun withoutZonesNoHeartRateAndNoTargetZoneIsASprint() {
        var memory = TwinMachineMemory()
        for (ms in 0L..30_000L step 1_000L) {
            val step = GooseTwinStateMachine.evaluate(
                memory,
                baseSnap(monotonicMs = ms, liveBpm = 200, z4ThresholdBpm = null, activeWorkoutZone = 5),
            )
            assertNotEquals(TwinStateId.Z4_Z5_SPRINT, step.plan.state)
            memory = step.memory
        }
    }

    @Test
    fun z4SprintRequires8sSustainedEntryAnd15sDeadbandExit() {
        var mem = TwinMachineMemory()

        // Step 1..3: 154 bpm (>= 152) at t=0, 5_000, 7_999 -> must NOT sprint yet
        for (t in listOf(0L, 5_000L, 7_999L)) {
            val step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = t, liveBpm = 154))
            mem = step.memory
            assertEquals(TwinStateId.IDLE_PERCH, step.plan.state)
        }

        // t = 8_000 ms -> enters Z4_Z5_SPRINT (125 ms / 8 fps)
        var step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 8_000L, liveBpm = 154))
        mem = step.memory
        assertEquals(TwinStateId.Z4_Z5_SPRINT, step.plan.state)
        assertEquals(CoreLoopId.Z4_Z5_SPRINT, step.plan.loop)
        assertEquals(125L, step.plan.framePeriodMs)
        assertEquals(TwinPropId.TERRY_SWEATBAND, step.plan.sockets[SocketSlot.HEAD])
        assertEquals(TwinPropId.SPEED_LINES_AURA, step.plan.sockets[SocketSlot.AURA])

        // Drop to 148 bpm (inside 147..151 hysteresis deadband) for 60s -> stays sprinting indefinitely
        step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 68_000L, liveBpm = 148))
        mem = step.memory
        assertEquals(TwinStateId.Z4_Z5_SPRINT, step.plan.state)

        // Drop to 145 bpm (<= 152 - 6 = 146) at t = 70_000, hold through 84_999 -> still sprinting
        step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 70_000L, liveBpm = 145))
        mem = step.memory
        assertEquals(TwinStateId.Z4_Z5_SPRINT, step.plan.state)

        step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 84_999L, liveBpm = 145))
        mem = step.memory
        assertEquals(TwinStateId.Z4_Z5_SPRINT, step.plan.state)

        // t = 85_000 ms (15s sustained below 146 bpm & > 20s dwell) -> exits cleanly
        step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 85_000L, liveBpm = 145))
        assertEquals(TwinStateId.IDLE_PERCH, step.plan.state)
    }

    @Test
    fun batemanBedtimeCollisionTriggersWiredEyeAndClearsBelow22mg() {
        var mem = TwinMachineMemory()

        // 22:15 (1335), plannedBedtime 23:00 (1380), 27.9 mg -> NOT wired yet
        var step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 0L, localMin = 1335, caffeineBedMg = 27.9),
        )
        mem = step.memory
        assertEquals(TwinStateId.IDLE_PERCH, step.plan.state)

        // 28.0 mg -> immediately preempts into BATEMAN_WIRED_EYE + Blanket + Moka Pot
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 1_000L, localMin = 1335, caffeineBedMg = 28.0),
        )
        mem = step.memory
        assertEquals(TwinStateId.BATEMAN_WIRED_EYE, step.plan.state)
        assertEquals(CoreLoopId.BATEMAN_WIRED_EYE, step.plan.loop)
        assertEquals(TwinBackdropId.NIGHT_CAMPFIRE_COVE, step.plan.backdrop)
        assertEquals(TwinPropId.KNITTED_BAYER_BLANKET, step.plan.sockets[SocketSlot.BACK])
        assertEquals(TwinPropId.MOKA_ESPRESSO_POT, step.plan.sockets[SocketSlot.BEAK])

        // Decays to 25.0 mg after 90s -> holds inside 22..28 mg deadband
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 91_000L, localMin = 1350, caffeineBedMg = 25.0, inSleepWindow = true),
        )
        mem = step.memory
        assertEquals(TwinStateId.BATEMAN_WIRED_EYE, step.plan.state)

        // Decays to 21.9 mg after 180s -> relaxes to SLEEP_LOAF
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 181_000L, localMin = 1380, caffeineBedMg = 21.9, inSleepWindow = true),
        )
        assertEquals(TwinStateId.SLEEP_LOAF, step.plan.state)
    }

    @Test
    fun morningWakeRolloverClearsBatemanWiredEyeEvenWithResidualCaffeine() {
        var mem = TwinMachineMemory()
        // 05:20 (320) in sleep window with 30 mg caffeine -> BATEMAN_WIRED_EYE
        var step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 0L, localMin = 320, inSleepWindow = true, caffeineNowMg = 30.0),
        )
        mem = step.memory
        assertEquals(TwinStateId.BATEMAN_WIRED_EYE, step.plan.state)

        // 06:05 (365) awake (!inSleepWindow) after 90s dwell -> clears wired-eye cleanly
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 90_000L, localMin = 365, inSleepWindow = false, caffeineNowMg = 30.0),
        )
        assertEquals(TwinStateId.IDLE_PERCH, step.plan.state)
    }

    @Test
    fun offWristHonestRefusalRequires10sOpticalRelockAndNeverFakesMood() {
        var mem = TwinMachineMemory()
        var step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 0L, wearStatus = TwinWearStatus.OFF_WRIST, caffeineNowMg = 120.0),
        )
        mem = step.memory
        assertEquals(TwinStateId.OFF_WRIST, step.plan.state)
        assertEquals(CoreLoopId.OFF_WRIST_SIGNPOST, step.plan.loop)
        assertEquals(0L, step.plan.framePeriodMs)
        assertEquals(TwinRenderPlan.OFF_WRIST_SIGNPOST_LABEL, step.plan.offWristSignLabel)
        assertTrue(step.plan.sockets.isEmpty())
        assertTrue(step.plan.stackedProps.isEmpty())

        // Optical HR starts settling at t = 12_000
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 12_000L, wearStatus = TwinWearStatus.SETTLING, liveBpm = 64),
        )
        mem = step.memory
        assertEquals(TwinStateId.OFF_WRIST, step.plan.state)

        // At 9.999s after relock -> still OFF_WRIST
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 21_999L, wearStatus = TwinWearStatus.SETTLING, liveBpm = 64),
        )
        mem = step.memory
        assertEquals(TwinStateId.OFF_WRIST, step.plan.state)

        // At 10.000s sustained optical lock -> exits cleanly
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 22_000L, wearStatus = TwinWearStatus.SETTLING, liveBpm = 64),
        )
        assertEquals(TwinStateId.IDLE_PERCH, step.plan.state)
        assertNull(step.plan.offWristSignLabel)
    }

    @Test
    fun honkImpulseEnforces750msRefractoryAndRespectsOffWrist() {
        var mem = TwinMachineMemory()
        // Enter SLEEP_LOAF
        var step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 0L, restModeActive = true))
        mem = step.memory
        assertEquals(TwinStateId.SLEEP_LOAF, step.plan.state)

        // Tap #1 at t = 1_000 ms -> HONK_JUMP + SLEEPY_LOAF_MURMUR
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 1_000L, restModeActive = true, honkTapImpulseId = 1L),
        )
        mem = step.memory
        assertEquals(TwinStateId.SLEEP_LOAF, step.plan.state)
        assertEquals(CoreLoopId.HONK_JUMP, step.plan.loop)
        assertTrue(step.plan.honkBurstActive)
        assertEquals(PiezoCueId.SLEEPY_LOAF_MURMUR, step.plan.piezoCueOnTransition)

        // Spam tap #2 at t = 1_300 ms (within 750ms refractory) -> no second cue
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 1_300L, restModeActive = true, honkTapImpulseId = 2L),
        )
        mem = step.memory
        assertEquals(CoreLoopId.HONK_JUMP, step.plan.loop)
        assertNull(step.plan.piezoCueOnTransition)

        // At t = 1_750 ms -> burst ends, restores SLEEP_LOAF
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 1_750L, restModeActive = true, honkTapImpulseId = 2L),
        )
        mem = step.memory
        assertEquals(CoreLoopId.SLEEP_LOAF, step.plan.loop)
        assertFalse(step.plan.honkBurstActive)

        // Off-wrist tap plays sad honk while keeping signpost static
        step = GooseTwinStateMachine.evaluate(
            mem,
            baseSnap(monotonicMs = 3_000L, wearStatus = TwinWearStatus.OFF_WRIST, honkTapImpulseId = 3L),
        )
        assertEquals(TwinStateId.OFF_WRIST, step.plan.state)
        assertEquals(CoreLoopId.OFF_WRIST_SIGNPOST, step.plan.loop)
        assertFalse(step.plan.honkBurstActive)
        assertEquals(PiezoCueId.OFF_WRIST_SAD_HONK, step.plan.piezoCueOnTransition)
    }

    @Test
    fun lowCharge34To36DeadbandPreventsLoafJitter() {
        var mem = TwinMachineMemory()
        val sequence = listOf(
            0L to 33.4,
            90_000L to 35.2,
            180_000L to 33.5,
            270_000L to 35.9,
            360_000L to 36.0,
        )
        val states = sequence.map { (t, charge) ->
            val step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = t, chargePct = charge))
            mem = step.memory
            step.plan.state
        }
        assertEquals(
            listOf(
                TwinStateId.SLEEP_LOAF,
                TwinStateId.SLEEP_LOAF,
                TwinStateId.SLEEP_LOAF,
                TwinStateId.SLEEP_LOAF,
                TwinStateId.IDLE_PERCH,
            ),
            states,
        )
    }

    @Test
    fun remainingCoreStatesBreathworkSailingPostMealCaffeinePeakAndIdlePerch() {
        // 1. BREATHWORK_FLOAT
        val breathStep = GooseTwinStateMachine.evaluate(
            TwinMachineMemory(),
            baseSnap(monotonicMs = 0L, breathPacerActive = true),
        )
        assertEquals(TwinStateId.BREATHWORK_FLOAT, breathStep.plan.state)
        assertEquals(CoreLoopId.BREATHWORK_FLOAT, breathStep.plan.loop)
        assertEquals(250L, breathStep.plan.framePeriodMs)

        // 2. SAILING_REGATTA
        val sailStep = GooseTwinStateMachine.evaluate(
            TwinMachineMemory(),
            baseSnap(monotonicMs = 0L, sailingActiveNow = true, verifiedTodayModalities = setOf(TwinModality.SAILING)),
        )
        assertEquals(TwinStateId.SAILING_REGATTA, sailStep.plan.state)
        assertEquals(TwinBackdropId.OPEN_WATER_REGATTA, sailStep.plan.backdrop)
        assertEquals(TwinPropId.CAPTAINS_HAT, sailStep.plan.sockets[SocketSlot.HEAD])
        assertEquals(TwinPropId.TACKING_DINGHY_MOUNT, sailStep.plan.sockets[SocketSlot.MOUNT])
        assertEquals(TwinPropId.SEA_SPRAY_AURA, sailStep.plan.sockets[SocketSlot.AURA])

        // 3. POST_MEAL_PECK_GULP (holds across 60..75 min deadband)
        var mealMem = TwinMachineMemory()
        var mealStep = GooseTwinStateMachine.evaluate(
            mealMem,
            baseSnap(monotonicMs = 0L, wallSec = 13_599L, lastMealEpochSec = 10_000L),
        )
        mealMem = mealStep.memory
        assertEquals(TwinStateId.POST_MEAL_PECK_GULP, mealStep.plan.state)
        assertEquals(TwinPropId.SOURDOUGH_LOAF, mealStep.plan.sockets[SocketSlot.BEAK])

        mealStep = GooseTwinStateMachine.evaluate(
            mealMem,
            baseSnap(monotonicMs = 310_000L, wallSec = 14_100L, lastMealEpochSec = 10_000L),
        )
        mealMem = mealStep.memory
        assertEquals(TwinStateId.POST_MEAL_PECK_GULP, mealStep.plan.state)

        mealStep = GooseTwinStateMachine.evaluate(
            mealMem,
            baseSnap(monotonicMs = 620_000L, wallSec = 14_500L, lastMealEpochSec = 10_000L),
        )
        assertEquals(TwinStateId.IDLE_PERCH, mealStep.plan.state)

        // 4. CAFFEINE_PEAK (85 mg enter, 65 mg exit, 166 ms 6 fps cadence)
        var caffMem = TwinMachineMemory()
        var caffStep = GooseTwinStateMachine.evaluate(
            caffMem,
            baseSnap(monotonicMs = 0L, caffeineNowMg = 92.0),
        )
        caffMem = caffStep.memory
        assertEquals(TwinStateId.CAFFEINE_PEAK, caffStep.plan.state)
        assertEquals(CoreLoopId.WADDLE, caffStep.plan.loop)
        assertEquals(166L, caffStep.plan.framePeriodMs)
        assertEquals(TwinPropId.MOKA_ESPRESSO_POT, caffStep.plan.sockets[SocketSlot.BEAK])

        caffStep = GooseTwinStateMachine.evaluate(
            caffMem,
            baseSnap(monotonicMs = 40_000L, caffeineNowMg = 70.0), // inside 65..85 deadband
        )
        caffMem = caffStep.memory
        assertEquals(TwinStateId.CAFFEINE_PEAK, caffStep.plan.state)

        caffStep = GooseTwinStateMachine.evaluate(
            caffMem,
            baseSnap(monotonicMs = 80_000L, caffeineNowMg = 64.0),
        )
        assertEquals(TwinStateId.IDLE_PERCH, caffStep.plan.state)
    }

    @Test
    fun idlePerchDutyCycleHaltsTickerAt0FpsFor14sOutOf15_5s() {
        var mem = TwinMachineMemory()
        var haltedSamples = 0
        var blinkSamples = 0
        for (t in 0L until 15_500L step 500L) {
            val step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = t, chargePct = 55.0))
            mem = step.memory
            assertEquals(TwinStateId.IDLE_PERCH, step.plan.state)
            assertEquals(CoreLoopId.IDLE_PERCH, step.plan.loop)
            if (step.plan.framePeriodMs == 0L) haltedSamples++ else {
                assertEquals(250L, step.plan.framePeriodMs)
                blinkSamples++
            }
        }
        assertEquals(28, haltedSamples)
        assertEquals(3, blinkSamples)
    }

    @Test
    fun orthogonalConfounderPropStackingStacksHeadlampGogglesMokaPotAndCoachBubbleSimultaneously() {
        val trial = TwinTrialContext(
            trialId = "T-104",
            compoundName = "Mg L-Threonate",
            state = ProtocolState.ACTIVE_STACK,
            activeDayNumber = 9,
            loggedConfoundersToday = emptySet(),
        )
        // 01:42 awake (102 min) + active N-of-1 trial + 110 mg caffeine + meal 45m before 02:30 bedtime
        val step = GooseTwinStateMachine.evaluate(
            TwinMachineMemory(),
            baseSnap(
                monotonicMs = 0L,
                wallSec = 1_800_000_000L,
                localMin = 102, // 01:42
                plannedBedMin = 150, // 02:30 (48m to bed -> LATE_MEAL risk)
                inSleepWindow = false,
                caffeineNowMg = 110.0,
                caffeineBedMg = 70.0,
                lastMealEpochSec = 1_800_000_000L - 1_200L, // 20m ago
                activeTrial = trial,
            ),
        )
        val plan = step.plan
        assertTrue(plan.hasConfounderStack)
        assertEquals(ConfounderType.LATE_MEAL, plan.detectedConfounderToFlag)
        assertEquals(TwinSignalAccentRole.WARNING_AMBER, plan.signalAccent)
        assertEquals(TwinPropId.MINING_HEADLAMP_0142, plan.sockets[SocketSlot.HEAD])
        assertEquals(TwinPropId.LAB_GOGGLES, plan.eyeOverlay)
        assertEquals(TwinPropId.MOKA_ESPRESSO_POT, plan.sockets[SocketSlot.BEAK])
        assertEquals(TwinPropId.COACH_PEEK_BUBBLE, plan.sockets[SocketSlot.AURA])
        assertTrue(
            plan.stackedProps.containsAll(
                setOf(
                    TwinPropId.MINING_HEADLAMP_0142,
                    TwinPropId.LAB_GOGGLES,
                    TwinPropId.MOKA_ESPRESSO_POT,
                    TwinPropId.COACH_PEEK_BUBBLE,
                ),
            ),
        )
    }

    @Test
    fun backwardClockSkewResetsSustainedCardiacAndOpticalTimersCleanly() {
        // 1. Z4 entry timer resets cleanly when clock steps backward
        var mem = TwinMachineMemory()
        var step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 50_000L, liveBpm = 160))
        mem = step.memory
        assertEquals(TwinStateId.IDLE_PERCH, step.plan.state)

        // Clock steps back to 1_000L -> timer must reset to 1_000L, not stay stuck at 50_000L
        step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 1_000L, liveBpm = 160))
        mem = step.memory
        assertEquals(1_000L, mem.z4AboveSinceMs)
        assertEquals(TwinStateId.IDLE_PERCH, step.plan.state)

        // 8s after reset (9_000L) -> enters Z4_Z5_SPRINT cleanly
        step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 9_000L, liveBpm = 160))
        mem = step.memory
        assertEquals(TwinStateId.Z4_Z5_SPRINT, step.plan.state)

        // 2. Z4 exit timer also resets cleanly on backward skew
        step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 40_000L, liveBpm = 130))
        mem = step.memory
        step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 5_000L, liveBpm = 130))
        mem = step.memory
        assertEquals(5_000L, mem.z4BelowSinceMs)
        step = GooseTwinStateMachine.evaluate(mem, baseSnap(monotonicMs = 25_000L, liveBpm = 130))
        assertEquals(TwinStateId.IDLE_PERCH, step.plan.state)

        // 3. OFF_WRIST optical relock timer resets cleanly on backward skew
        var offMem = GooseTwinStateMachine.evaluate(
            TwinMachineMemory(),
            baseSnap(monotonicMs = 100_000L, wearStatus = TwinWearStatus.OFF_WRIST),
        ).memory
        offMem = GooseTwinStateMachine.evaluate(
            offMem,
            baseSnap(monotonicMs = 120_000L, wearStatus = TwinWearStatus.SETTLING, liveBpm = 62),
        ).memory
        // Backward skew to 2_000L resets opticalLockSinceMs to 2_000L -> unlocks at 12_000L
        offMem = GooseTwinStateMachine.evaluate(
            offMem,
            baseSnap(monotonicMs = 2_000L, wearStatus = TwinWearStatus.SETTLING, liveBpm = 62),
        ).memory
        assertEquals(2_000L, offMem.opticalLockSinceMs)
        val unlocked = GooseTwinStateMachine.evaluate(
            offMem,
            baseSnap(monotonicMs = 12_000L, wearStatus = TwinWearStatus.SETTLING, liveBpm = 62),
        )
        assertEquals(TwinStateId.IDLE_PERCH, unlocked.plan.state)
    }

    @Test
    fun nonFiniteChargeAndDayStrainFailClosedWithoutSpuriousPropsOrAccents() {
        val trial = TwinTrialContext("T-104", "Mg L-Threonate", ProtocolState.ACTIVE_STACK, 5)
        val snap = baseSnap(
            monotonicMs = 0L,
            localMin = 720,
            chargePct = Double.POSITIVE_INFINITY,
            activeTrial = trial,
        ).copy(dayStrain = Double.POSITIVE_INFINITY)

        val step = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap)
        assertNull("Infinite dayStrain must not equip TERRY_SWEATBAND", step.plan.sockets[SocketSlot.HEAD])
        assertNull("Infinite dayStrain must not flag EXTREME_STRAIN", step.plan.detectedConfounderToFlag)
        assertEquals(TwinPropId.LAB_GOGGLES, step.plan.eyeOverlay)

        // Without active trial, infinite/NaN chargePct must not trigger shades or RECOVERY_TIER
        val noTrialStep = GooseTwinStateMachine.evaluate(
            TwinMachineMemory(),
            baseSnap(monotonicMs = 0L, localMin = 720, chargePct = Double.POSITIVE_INFINITY),
        )
        assertNull(noTrialStep.plan.eyeOverlay)
        assertEquals(TwinSignalAccentRole.NONE_COPPER_ONLY, noTrialStep.plan.signalAccent)
        assertEquals(CoreLoopId.IDLE_PERCH, noTrialStep.plan.loop)
    }

    @Test
    fun eyeOverlayIsNotDuplicatedIntoHeadSocketAndInvalidPinsAndInactiveTrialsAreGated() {
        // L1: Active trial with no crown hat -> LAB_GOGGLES in eyeOverlay ONLY (not duplicated into sockets[HEAD])
        val activeTrial = TwinTrialContext("T-104", "Mg L-Threonate", ProtocolState.ACTIVE_STACK, 4)
        val activeStep = GooseTwinStateMachine.evaluate(
            TwinMachineMemory(),
            baseSnap(monotonicMs = 0L, localMin = 720, chargePct = 55.0, activeTrial = activeTrial),
        )
        assertNull(activeStep.plan.sockets[SocketSlot.HEAD])
        assertEquals(TwinPropId.LAB_GOGGLES, activeStep.plan.eyeOverlay)
        assertTrue(TwinPropId.LAB_GOGGLES in activeStep.plan.stackedProps)
        assertEquals(TwinSignalAccentRole.LAB_MINT, activeStep.plan.signalAccent)

        // L2: Cross-socket pins (mount prop in headPin, head prop in mountPin, eye-bridge prop in headPin) are ignored
        val allUnlocked = TwinPropId.entries.fold(0L) { acc, p -> acc or p.bitMask }
        val badPins = EquippedTwinCosmetics(
            unlockedGearMask = allUnlocked,
            pinnedHeadOverride = TwinPropId.TACKING_DINGHY_MOUNT,
            pinnedMountOverride = TwinPropId.CAPTAINS_HAT,
        )
        val pinStep = GooseTwinStateMachine.evaluate(
            TwinMachineMemory(),
            baseSnap(monotonicMs = 0L, localMin = 720, chargePct = 55.0, cosmetics = badPins),
        )
        assertNull(pinStep.plan.sockets[SocketSlot.HEAD])
        assertNull(pinStep.plan.sockets[SocketSlot.MOUNT])

        // L3: Non-active trial states (HYPOTHESIS, BASELINE_GATE, CONFIRMED) never emit LAB_MINT or LAB_GOGGLES
        for (phase in listOf(ProtocolState.HYPOTHESIS, ProtocolState.BASELINE_GATE, ProtocolState.CONFIRMED, ProtocolState.NEGATIVE)) {
            val inactiveStep = GooseTwinStateMachine.evaluate(
                TwinMachineMemory(),
                baseSnap(
                    monotonicMs = 0L,
                    localMin = 720,
                    chargePct = 55.0,
                    activeTrial = TwinTrialContext("T-105", "Glycine", phase, 1),
                ),
            )
            assertNull("Phase $phase must not equip LAB_GOGGLES", inactiveStep.plan.eyeOverlay)
            assertEquals("Phase $phase must not emit LAB_MINT", TwinSignalAccentRole.RECOVERY_TIER, inactiveStep.plan.signalAccent)
        }
    }
}
