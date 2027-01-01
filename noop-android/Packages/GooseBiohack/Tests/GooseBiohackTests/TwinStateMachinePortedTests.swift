import Foundation
@testable import GooseBiohack
import Testing

// Port of `biohack-core/src/test/.../twin/GooseTwinStateMachineTest.kt`.

let allTwinGear = TwinPropId.allCases.reduce(Int64(0)) { $0 | $1.bitMask }

func twinBaseSnap(_ monotonicMs: Int64 = 0, wallSec: Int64 = 1_800_000_000, localMin: Int = 720, plannedBedMin: Int = 1380,
                  inSleepWindow: Bool = false, wearStatus: TwinWearStatus = .scored, chargePct: Double? = 60.0, liveBpm: Int? = nil,
                  z4ThresholdBpm: Int? = 152, activeWorkoutZone: Int? = nil, breathPacerActive: Bool = false, caffeineNowMg: Double = 0, caffeineBedMg: Double = 0,
                  lastMealEpochSec: Int64? = nil, restModeActive: Bool = false, sailingActiveNow: Bool = false,
                  verifiedTodayModalities: Set<TwinModality> = [], dayStrain: Double? = nil, activeTrial: TwinTrialContext? = nil,
                  hasUnseenCoachCue: Bool = false, honkTapImpulseId: Int64 = 0,
                  cosmetics: EquippedTwinCosmetics = EquippedTwinCosmetics(unlockedGearMask: allTwinGear)) throws -> GooseTwinSignalSnapshot {
    try GooseTwinSignalSnapshot(
        monotonicElapsedMs: monotonicMs, wallEpochSec: wallSec, civilDateIso: "2026-12-01", localMinuteOfDay: localMin,
        plannedBedtimeMinuteOfDay: plannedBedMin, inSleepWindow: inSleepWindow, wearStatus: wearStatus, chargePct: chargePct,
        dayStrain: dayStrain, liveBpm: liveBpm, z4ThresholdBpm: z4ThresholdBpm, activeWorkoutZone: activeWorkoutZone, breathPacerActive: breathPacerActive,
        caffeineActiveNowMg: caffeineNowMg, caffeineAtBedtimeMg: caffeineBedMg, lastMealEpochSec: lastMealEpochSec,
        restModeActive: restModeActive, sailingActiveNow: sailingActiveNow, verifiedTodayModalities: verifiedTodayModalities,
        activeTrial: activeTrial, hasUnseenCoachCue: hasUnseenCoachCue, honkTapImpulseId: honkTapImpulseId, cosmetics: cosmetics)
}

/// Runs snapshots in order from a fresh memory and returns every plan.
private func run(_ snaps: [GooseTwinSignalSnapshot], from start: TwinMachineMemory = TwinMachineMemory()) -> (plans: [TwinRenderPlan], memory: TwinMachineMemory) {
    var mem = start
    var plans: [TwinRenderPlan] = []
    for s in snaps {
        let step = GooseTwinStateMachine.evaluate(mem, s)
        mem = step.memory
        plans.append(step.plan)
    }
    return (plans, mem)
}

@Test func withoutZonesNoHeartRateAndNoTargetZoneIsASprint() throws {
    let snaps = try stride(from: Int64(0), through: 30_000, by: 1_000).map {
        try twinBaseSnap($0, liveBpm: 200, z4ThresholdBpm: nil, activeWorkoutZone: 5)
    }
    #expect(run(snaps).plans.allSatisfy { $0.state != .z4Z5Sprint })
}

@Test func z4SprintRequires8sSustainedEntryAnd15sDeadbandExit() throws {
    let seq: [(Int64, Int)] = [(0, 154), (5_000, 154), (7_999, 154), (8_000, 154), (68_000, 148), (70_000, 145), (84_999, 145), (85_000, 145)]
    let r = run(try seq.map { try twinBaseSnap($0.0, liveBpm: $0.1) })
    #expect(r.plans.map(\.state) == [.idlePerch, .idlePerch, .idlePerch, .z4Z5Sprint, .z4Z5Sprint, .z4Z5Sprint, .z4Z5Sprint, .idlePerch])
    let sprint = r.plans[3]
    #expect(sprint.loop == .z4Z5Sprint && sprint.framePeriodMs == 125)
    #expect(sprint.sockets[.head] == .terrySweatband && sprint.sockets[.aura] == .speedLinesAura)
}

@Test func batemanBedtimeCollisionTriggersWiredEyeAndClearsBelow22mg() throws {
    let r = run([try twinBaseSnap(0, localMin: 1335, caffeineBedMg: 27.9), try twinBaseSnap(1_000, localMin: 1335, caffeineBedMg: 28.0),
                 try twinBaseSnap(91_000, localMin: 1350, inSleepWindow: true, caffeineBedMg: 25.0),
                 try twinBaseSnap(181_000, localMin: 1380, inSleepWindow: true, caffeineBedMg: 21.9)])
    #expect(r.plans.map(\.state) == [.idlePerch, .batemanWiredEye, .batemanWiredEye, .sleepLoaf])
    let wired = r.plans[1]
    #expect(wired.loop == .batemanWiredEye && wired.backdrop == .nightCampfireCove)
    #expect(wired.sockets[.back] == .knittedBayerBlanket && wired.sockets[.beak] == .mokaEspressoPot)
}

@Test func morningWakeRolloverClearsBatemanWiredEyeEvenWithResidualCaffeine() throws {
    let r = run([try twinBaseSnap(0, localMin: 320, inSleepWindow: true, caffeineNowMg: 30),
                 try twinBaseSnap(90_000, localMin: 365, caffeineNowMg: 30)])
    #expect(r.plans.map(\.state) == [.batemanWiredEye, .idlePerch])
}

@Test func offWristHonestRefusalRequires10sOpticalRelockAndNeverFakesMood() throws {
    let r = run([try twinBaseSnap(0, wearStatus: .offWrist, caffeineNowMg: 120),
                 try twinBaseSnap(12_000, wearStatus: .settling, liveBpm: 64),
                 try twinBaseSnap(21_999, wearStatus: .settling, liveBpm: 64),
                 try twinBaseSnap(22_000, wearStatus: .settling, liveBpm: 64)])
    #expect(r.plans.map(\.state) == [.offWrist, .offWrist, .offWrist, .idlePerch])
    let off = r.plans[0]
    #expect(off.loop == .offWristSignpost && off.framePeriodMs == 0 && off.offWristSignLabel == TwinRenderPlan.offWristSignpostLabel)
    #expect(off.sockets.isEmpty && off.stackedProps.isEmpty)
    #expect(r.plans[3].offWristSignLabel == nil)
}

@Test func honkImpulseEnforces750msRefractoryAndRespectsOffWrist() throws {
    let r = run([try twinBaseSnap(0, restModeActive: true), try twinBaseSnap(1_000, restModeActive: true, honkTapImpulseId: 1),
                 try twinBaseSnap(1_300, restModeActive: true, honkTapImpulseId: 2), try twinBaseSnap(1_750, restModeActive: true, honkTapImpulseId: 2),
                 try twinBaseSnap(3_000, wearStatus: .offWrist, honkTapImpulseId: 3)])
    #expect(r.plans[0].state == .sleepLoaf)
    #expect(r.plans[1].state == .sleepLoaf && r.plans[1].loop == .honkJump && r.plans[1].honkBurstActive)
    #expect(r.plans[1].piezoCueOnTransition == .sleepyLoafMurmur)
    #expect(r.plans[2].loop == .honkJump && r.plans[2].piezoCueOnTransition == nil)
    #expect(r.plans[3].loop == .sleepLoaf && !r.plans[3].honkBurstActive)
    #expect(r.plans[4].state == .offWrist && r.plans[4].loop == .offWristSignpost && !r.plans[4].honkBurstActive)
    #expect(r.plans[4].piezoCueOnTransition == .offWristSadHonk)
}

/// Red ends at 33.5 (`RecoveryScorer.band`): 33.4 is shown as 33 % and red, 33.5 as 34 % and yellow. The goose lies down on
/// red only, and gets up at 36.
@Test func lowChargeDeadbandUpTo36PreventsLoafJitter() throws {
    #expect(run([try twinBaseSnap(0, chargePct: 33.5)]).plans.map(\.state) == [.idlePerch])
    let seq: [(Int64, Double)] = [(0, 33.4), (90_000, 35.2), (180_000, 33.5), (270_000, 35.9), (360_000, 36.0)]
    let r = run(try seq.map { try twinBaseSnap($0.0, chargePct: $0.1) })
    #expect(r.plans.map(\.state) == [.sleepLoaf, .sleepLoaf, .sleepLoaf, .sleepLoaf, .idlePerch])
}

@Test func remainingCoreStatesBreathworkSailingPostMealCaffeinePeakAndIdlePerch() throws {
    let breath = GooseTwinStateMachine.evaluate(TwinMachineMemory(), try twinBaseSnap(breathPacerActive: true)).plan
    #expect(breath.state == .breathworkFloat && breath.loop == .breathworkFloat && breath.framePeriodMs == 250)

    let sail = GooseTwinStateMachine.evaluate(TwinMachineMemory(), try twinBaseSnap(sailingActiveNow: true, verifiedTodayModalities: [.sailing])).plan
    #expect(sail.state == .sailingRegatta && sail.backdrop == .openWaterRegatta)
    #expect(sail.sockets[.head] == .captainsHat && sail.sockets[.mount] == .tackingDinghyMount && sail.sockets[.aura] == .seaSprayAura)

    let meal = run([try twinBaseSnap(0, wallSec: 13_599, lastMealEpochSec: 10_000), try twinBaseSnap(310_000, wallSec: 14_100, lastMealEpochSec: 10_000),
                    try twinBaseSnap(620_000, wallSec: 14_500, lastMealEpochSec: 10_000)])
    #expect(meal.plans.map(\.state) == [.postMealPeckGulp, .postMealPeckGulp, .idlePerch])
    #expect(meal.plans[0].sockets[.beak] == .sourdoughLoaf)

    let caff = run([try twinBaseSnap(0, caffeineNowMg: 92), try twinBaseSnap(40_000, caffeineNowMg: 70), try twinBaseSnap(80_000, caffeineNowMg: 64)])
    #expect(caff.plans.map(\.state) == [.caffeinePeak, .caffeinePeak, .idlePerch])
    #expect(caff.plans[0].loop == .waddle && caff.plans[0].framePeriodMs == 166 && caff.plans[0].sockets[.beak] == .mokaEspressoPot)
}

@Test func idlePerchDutyCycleHaltsTickerAt0FpsFor14sOutOf15_5s() throws {
    let r = run(try stride(from: Int64(0), to: 15_500, by: 500).map { try twinBaseSnap($0, chargePct: 55) })
    #expect(r.plans.allSatisfy { $0.state == .idlePerch && $0.loop == .idlePerch })
    #expect(r.plans.filter { $0.framePeriodMs == 0 }.count == 28)
    #expect(r.plans.filter { $0.framePeriodMs == 250 }.count == 3)
}

@Test func orthogonalConfounderPropStackingStacksHeadlampGogglesMokaPotAndCoachBubbleSimultaneously() throws {
    let trial = TwinTrialContext(trialId: "T-104", compoundName: "Mg L-Threonate", state: .activeStack, activeDayNumber: 9)
    let plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), try twinBaseSnap(
        0, wallSec: 1_800_000_000, localMin: 102, plannedBedMin: 150, caffeineNowMg: 110, caffeineBedMg: 70,
        lastMealEpochSec: 1_800_000_000 - 1_200, activeTrial: trial)).plan
    #expect(plan.hasConfounderStack && plan.detectedConfounderToFlag == .lateMeal && plan.signalAccent == .warningAmber)
    #expect(plan.sockets[.head] == .miningHeadlamp0142 && plan.eyeOverlay == .labGoggles)
    #expect(plan.sockets[.beak] == .mokaEspressoPot && plan.sockets[.aura] == .coachPeekBubble)
    #expect(Set([TwinPropId.miningHeadlamp0142, .labGoggles, .mokaEspressoPot, .coachPeekBubble]).isSubset(of: plan.stackedProps))
}

@Test func backwardClockSkewResetsSustainedCardiacAndOpticalTimersCleanly() throws {
    var r = run([try twinBaseSnap(50_000, liveBpm: 160), try twinBaseSnap(1_000, liveBpm: 160)])
    #expect(r.plans.map(\.state) == [.idlePerch, .idlePerch])
    #expect(r.memory.z4AboveSinceMs == 1_000)
    r = run([try twinBaseSnap(9_000, liveBpm: 160), try twinBaseSnap(40_000, liveBpm: 130), try twinBaseSnap(5_000, liveBpm: 130)], from: r.memory)
    #expect(r.plans[0].state == .z4Z5Sprint)
    #expect(r.memory.z4BelowSinceMs == 5_000)
    #expect(GooseTwinStateMachine.evaluate(r.memory, try twinBaseSnap(25_000, liveBpm: 130)).plan.state == .idlePerch)

    let off = run([try twinBaseSnap(100_000, wearStatus: .offWrist), try twinBaseSnap(120_000, wearStatus: .settling, liveBpm: 62),
                   try twinBaseSnap(2_000, wearStatus: .settling, liveBpm: 62)])
    #expect(off.memory.opticalLockSinceMs == 2_000)
    #expect(GooseTwinStateMachine.evaluate(off.memory, try twinBaseSnap(12_000, wearStatus: .settling, liveBpm: 62)).plan.state == .idlePerch)
}

@Test func nonFiniteChargeAndDayStrainFailClosedWithoutSpuriousPropsOrAccents() throws {
    let trial = TwinTrialContext(trialId: "T-104", compoundName: "Mg L-Threonate", state: .activeStack, activeDayNumber: 5)
    let plan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), try twinBaseSnap(chargePct: .infinity, dayStrain: .infinity, activeTrial: trial)).plan
    #expect(plan.sockets[.head] == nil, "infinite dayStrain must not equip TERRY_SWEATBAND")
    #expect(plan.detectedConfounderToFlag == nil && plan.eyeOverlay == .labGoggles)
    let noTrial = GooseTwinStateMachine.evaluate(TwinMachineMemory(), try twinBaseSnap(chargePct: .infinity)).plan
    #expect(noTrial.eyeOverlay == nil && noTrial.signalAccent == .noneCopperOnly && noTrial.loop == .idlePerch)
}

@Test func eyeOverlayIsNotDuplicatedIntoHeadSocketAndInvalidPinsAndInactiveTrialsAreGated() throws {
    let active = GooseTwinStateMachine.evaluate(TwinMachineMemory(), try twinBaseSnap(
        chargePct: 55, activeTrial: TwinTrialContext(trialId: "T-104", compoundName: "Mg L-Threonate", state: .activeStack, activeDayNumber: 4))).plan
    #expect(active.sockets[.head] == nil && active.eyeOverlay == .labGoggles && active.stackedProps.contains(.labGoggles))
    #expect(active.signalAccent == .labMint)
    let badPins = EquippedTwinCosmetics(unlockedGearMask: allTwinGear, pinnedHeadOverride: .tackingDinghyMount, pinnedMountOverride: .captainsHat)
    let pin = GooseTwinStateMachine.evaluate(TwinMachineMemory(), try twinBaseSnap(chargePct: 55, cosmetics: badPins)).plan
    #expect(pin.sockets[.head] == nil && pin.sockets[.mount] == nil)
    for phase: ProtocolState in [.hypothesis, .baselineGate, .confirmed, .negative] {
        let p = GooseTwinStateMachine.evaluate(TwinMachineMemory(), try twinBaseSnap(
            chargePct: 55, activeTrial: TwinTrialContext(trialId: "T-105", compoundName: "Glycine", state: phase, activeDayNumber: 1))).plan
        #expect(p.eyeOverlay == nil && p.signalAccent == .recoveryTier, "phase \(phase)")
    }
}

@Test func signalSnapshotRejectsOutOfRangeInputsLikeKotlinRequire() {
    #expect(throws: PkInvalidArgument.self) { try twinBaseSnap(localMin: 1440) }
    #expect(throws: PkInvalidArgument.self) { try twinBaseSnap(plannedBedMin: -1) }
    #expect(throws: PkInvalidArgument.self) { try twinBaseSnap(caffeineNowMg: .nan) }
    #expect(throws: PkInvalidArgument.self) { try twinBaseSnap(caffeineBedMg: -1) }
}
