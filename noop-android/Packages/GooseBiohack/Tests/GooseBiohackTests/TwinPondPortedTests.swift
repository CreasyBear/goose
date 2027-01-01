import Foundation
@testable import GooseBiohack
import Testing

// Port of `biohack-core/src/test/.../twin/GoosePondWorldEngineTest.kt`.

private typealias Pond = GoosePondWorldEngine

private func pondSnap(wearStatus: TwinWearStatus = .scored, chargePct: Double? = 78, tier: TwinRecoveryTier? = .high, rhr: Int? = 46,
                      rhrBase: Double? = 48, hrv: Double? = 72, hrvBase: Double? = 66, sleepMin: Double? = 450, caffeineNowMg: Double = 0,
                      restMode: Bool = false, minuteOfDay: Int = 9 * 60) throws -> GooseTwinSignalSnapshot {
    try GooseTwinSignalSnapshot(monotonicElapsedMs: 10_000, wallEpochSec: 1_764_640_000, civilDateIso: "2026-12-02", localMinuteOfDay: minuteOfDay,
                                wearStatus: wearStatus, chargePct: chargePct, recoveryTier: tier, hrvRmssdMs: hrv, hrvBaseline7dMs: hrvBase,
                                restingHrBpm: rhr, rhrBaseline7dBpm: rhrBase, sleepMinutes: sleepMin, caffeineActiveNowMg: caffeineNowMg,
                                restModeActive: restMode)
}

private func ledger(sail: Int = 0, run: Int = 0, bike: Int = 0, tri: Int = 0, strength: Int = 0, rest: Int = 0, sleep: Int = 0, pk: Int = 0,
                    popper: Int = 0, confirmed: Int = 0) -> UnlockLedgerEvaluation {
    UnlockLedgerEvaluation(daysScanned: 30, wornDaysCount: 28, lifetimeXp: 500, level: 10, verifiedSailingDays: sail, verifiedRunningDays: run,
                           verifiedCyclingDays: bike, verifiedTriathlonDays: tri, verifiedStrengthDays: strength, honoredRestDays: rest,
                           verifiedSleepNights: sleep, confirmedPkDays: pk, popperNullVerdictCount: popper, confirmedTrialCount: confirmed)
}

private func evalPlan(_ snap: GooseTwinSignalSnapshot) -> TwinRenderPlan { GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan }

@Test func pondOnTapDelegatesToExtractedOutcomes() throws {
    let snap = try pondSnap()
    let plan = evalPlan(snap)
    let landmarks = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger()), snap)
    var state = Pond.initialState(snap, plan, landmarks, vaultSeed: 42)
    state.cameoSpecies = .lilypadFrog
    state.cameoX = 75
    state.cameoY = 60
    var kinds = Set<PondTapTargetKind>()
    var mismatches: [String] = []
    for x in stride(from: 0, through: 192, by: 4) {
        for y in stride(from: 0, through: 120, by: 4) {
            let actual = Pond.onTap(state, tapWorldX: Float(x), tapWorldY: Float(y), snap, plan, landmarks)
            kinds.insert(actual.targetKind)
            let expected: PondTapOutcome = switch actual.focus {
            case .goose: actual.targetKind == .gooseHonk ? Pond.tapGoose(state, plan)
                : Pond.tapOpenGround(state, Float(x), Float(y), snap, plan, landmarks)
            case .cameo: Pond.tapCameo(state)
            case .landmark(let id): Pond.tapLandmark(state, id, snap, plan, landmarks)
            }
            if expected != actual { mismatches.append("(\(x), \(y))") }
        }
    }
    #expect(mismatches.isEmpty, "\(mismatches)")
    #expect(kinds.count == 4)
}

@Test func keyholeCoordinateBijectionAndViewportInterpolationAlignExactlyWithPorthole() {
    #expect(Pond.portholeToPondX(48) == 96 && Pond.portholeToPondY(65) == 77 && Pond.pondToPortholeX(96) == 48 && Pond.pondToPortholeY(77) == 65)
    #expect([Pond.viewportSrcX(0), Pond.viewportSrcY(0), Pond.viewportSrcWidth(0), Pond.viewportSrcHeight(0)] == [48, 12, 96, 96])
    #expect([Pond.viewportSrcX(1), Pond.viewportSrcY(1), Pond.viewportSrcWidth(1), Pond.viewportSrcHeight(1)] == [0, 0, 192, 120])
}

@Test func pondSignedDepthDistinguishesShorelineCenterSpitAndDeepWaterSwimClip() {
    #expect(Pond.pondSignedDepth(42, 28) == -1 && Pond.pondSignedDepth(148, 29) == -1)
    #expect(Pond.pondSignedDepth(96, 77) <= Pond.swimDepthThreshold && !Pond.isGooseSwimmingAt(96, 77))
    #expect(Pond.spriteSrcHeight(isSwimming: false) == 40 && Pond.spriteSrcHeight(isSwimming: true) == 33)
    #expect(Pond.pondSignedDepth(96, 66) > Pond.deepCoveDepthThreshold && Pond.pondSignedDepth(82, 64) > Pond.deepCoveDepthThreshold)
    #expect(Pond.isGooseSwimmingAt(96, 66))
    #expect(Pond.isGooseSwimmingAt(108, 88, sailingPierUnlocked: false) && !Pond.isGooseSwimmingAt(108, 88, sailingPierUnlocked: true))
}

@Test func landmarkProjectorEscalatesTiersFromRealLocalTruthAndHonorsPopperNullVerdicts() throws {
    let calm = try pondSnap(chargePct: 72)
    let empty = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger()), calm)
    #expect(empty.count == 6 && empty.values.allSatisfy { $0.tier == 0 && !$0.isUnlocked })
    let lowCharge = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger()), try pondSnap(chargePct: 29, tier: .low))
    #expect(lowCharge[.cozyCampfire]?.tier == 1 && lowCharge[.cozyCampfire]?.isAutoKindled == true)
    let popper = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger(popper: 2)), calm)
    let confirmed = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger(confirmed: 2)), calm)
    #expect(popper[.moonShrine]?.tier == 3 && confirmed[.moonShrine]?.tier == 3 && popper[.labGreenhouse]?.tier == 3)
    let full = Pond.projectLandmarks(PondLandmarkUnlockInputs(
        ledger: ledger(sail: 10, run: 8, bike: 5, strength: 4, rest: 10, sleep: 32, pk: 12, confirmed: 2), activeStackCount: 3, trialCount: 3,
        biomarkerPanelCount: 2, sailingSessionCount: 4, hasCustomCaffeineHalfLife: true), calm)
    let belowMax = PondLandmarkId.allCases.filter { full[$0]?.tier != 3 }
    #expect(belowMax.isEmpty)
}

@Test func tapToSteerWaterSwimTransitionAndHonkBurstConvergeDeterministically() throws {
    let snap = try pondSnap(chargePct: 84, caffeineNowMg: 110)
    let plan = evalPlan(snap)
    let landmarks = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger(sail: 6, pk: 12)), snap)
    let seed = Pond.parseVaultSeed(GooseTwinPersistedState.defaultVaultSeedHex)
    var state = Pond.initialState(snap, plan, landmarks, vaultSeed: seed)
    #expect(state.gooseX == 96 && state.gooseY == 77 && !state.isSwimming)
    #expect(state.cameoSpecies == .perthBlackSwan)
    let cameoTap = Pond.onTap(state, tapWorldX: state.cameoX, tapWorldY: state.cameoY, snap, plan, landmarks)
    #expect(cameoTap.targetKind == .cameoSelect && cameoTap.focus == .cameo && cameoTap.piezoCue == .gachaponCrankClick)

    let waterTap = Pond.onTap(state, tapWorldX: 114, tapWorldY: 66, snap, plan, landmarks)
    #expect(waterTap.targetKind == .openWaterOrShore && waterTap.piezoCue == .gachaponCrankClick)
    state = waterTap.state
    #expect(state.mode == .steerToTap && state.facingDir == 1 && state.tapRippleTicksLeft == Pond.tapRippleTicks)
    var sawSwimming = false
    var ticks = 0
    while state.mode == .steerToTap && ticks < 25 {
        state = Pond.step(state, snap, plan, landmarks, vaultSeed: seed)
        sawSwimming = sawSwimming || state.isSwimming
        ticks += 1
    }
    #expect(sawSwimming && abs(state.gooseX - 114) <= 0.01 && abs(state.gooseY - 66) <= 0.01 && state.isSwimming)
    #expect(state.tapRippleTicksLeft == 0 && state.tapRippleX == nil)
    var postDwell = state
    for _ in 1...9 { postDwell = Pond.step(postDwell, snap, plan, landmarks, vaultSeed: seed) }
    #expect(postDwell.targetX != 114 || postDwell.targetY != 66, "water dwell must expire")

    state = Pond.onTap(state, tapWorldX: 38, tapWorldY: 72, snap, plan, landmarks).state
    #expect(state.facingDir == -1)
    var sawSprintOnLand = false
    ticks = 0
    while state.mode == .steerToTap && ticks < 50 {
        state = Pond.step(state, snap, plan, landmarks, vaultSeed: seed)
        sawSprintOnLand = sawSprintOnLand || (!state.isSwimming && state.activeLoop == .z4Z5Sprint)
        ticks += 1
    }
    #expect(abs(state.gooseX - 38) <= 0.01 && abs(state.gooseY - 72) <= 0.01 && !state.isSwimming && ticks < 50)
    #expect(Pond.onTap(state, tapWorldX: 148, tapWorldY: 71, snap, plan, landmarks).state.activeLoop == .z4Z5Sprint)
    #expect(!sawSprintOnLand)

    let honk = Pond.onTap(state, tapWorldX: state.gooseX, tapWorldY: state.gooseY - 4, snap, plan, landmarks)
    #expect(honk.targetKind == .gooseHonk && honk.piezoCue == .espressoDoubleHonk)
    state = honk.state
    #expect(state.mode == .honkBurst && state.activeLoop == .honkJump)
    for _ in 0..<Pond.honkBurstTicks { state = Pond.step(state, snap, plan, landmarks, vaultSeed: seed) }
    #expect(state.mode != .honkBurst)
}

@Test func autonomousSimulationIsBitExactDeterministicAndRespectsOffWristRefusal() throws {
    let snap = try pondSnap(chargePct: 82)
    let plan = evalPlan(snap)
    let landmarks = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger(sail: 5, run: 6, rest: 3, sleep: 15, pk: 10),
                                                                    activeStackCount: 2, biomarkerPanelCount: 1), snap)
    let seed = Pond.parseVaultSeed("9e3779b97f4a7c15")
    var a = Pond.initialState(snap, plan, landmarks, vaultSeed: seed)
    var b = a
    for _ in 0..<120 {
        a = Pond.step(a, snap, plan, landmarks, vaultSeed: seed)
        b = Pond.step(b, snap, plan, landmarks, vaultSeed: seed)
    }
    #expect(a == b)
    #expect((12...180).contains(a.gooseX) && (36...112).contains(a.gooseY))

    let offSnap = try pondSnap(wearStatus: .offWrist, chargePct: nil, tier: nil)
    let offPlan = evalPlan(offSnap)
    #expect(offPlan.state == .offWrist)
    var off = Pond.initialState(offSnap, offPlan, landmarks, vaultSeed: seed)
    #expect(off.activeLoop == .offWristSignpost)
    #expect(Pond.onTap(off, tapWorldX: off.cameoX, tapWorldY: off.cameoY, offSnap, offPlan, landmarks).targetKind == .cameoSelect)
    let water = Pond.onTap(off, tapWorldX: 125, tapWorldY: 65, offSnap, offPlan, landmarks)
    #expect(water.targetKind == .openWaterOrShore)
    off = water.state
    #expect(off.tapRippleTicksLeft == Pond.tapRippleTicks)
    for _ in 0..<10 { off = Pond.step(off, offSnap, offPlan, landmarks, vaultSeed: seed) }
    #expect(off.gooseX == 96 && off.gooseY == 77 && off.activeLoop == .offWristSignpost && off.tapRippleTicksLeft == 0)
}

@Test func nocturnalCameoResolverIsDeterministicAndAllPlaquesAndFieldNotesPassC16() throws {
    let landmarks = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger(sail: 5, sleep: 14)), try pondSnap())
    let seed = Pond.parseVaultSeed("9e3779b97f4a7c15")
    let short = Pond.resolveNocturnalCameo(try pondSnap(sleepMin: 300), landmarks, vaultSeed: seed)
    #expect(short.species == .none && short.fieldNote == nil)

    let swanSnap = try pondSnap(chargePct: 86, rhr: 46, rhrBase: 48, hrv: 74, hrvBase: 68, sleepMin: 460)
    let c1 = Pond.resolveNocturnalCameo(swanSnap, landmarks, vaultSeed: seed)
    #expect(c1 == Pond.resolveNocturnalCameo(swanSnap, landmarks, vaultSeed: seed))
    #expect(c1.species == .perthBlackSwan && c1.hasCompanionFrog && c1.fieldNote != nil)
    #expect(Pond.pondSignedDepth(c1.x, c1.y) > Pond.deepCoveDepthThreshold)

    let emptyLandmarks = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger()), swanSnap)
    let frogSnap = try pondSnap(chargePct: 62, tier: .medium, rhr: 54, rhrBase: 48, hrv: 68, hrvBase: 68, sleepMin: 440)
    let frog = Pond.resolveNocturnalCameo(frogSnap, emptyLandmarks, vaultSeed: seed)
    #expect(frog.species == .lilypadFrog && frog.fieldNote != nil)

    let plan = evalPlan(swanSnap), frogPlan = evalPlan(frogSnap)
    let world = Pond.initialState(swanSnap, plan, landmarks, vaultSeed: seed)
    let frogWorld = Pond.initialState(frogSnap, frogPlan, emptyLandmarks, vaultSeed: seed)
    var cards = [Pond.compileInspectorCard(.goose, world, swanSnap, plan, landmarks), Pond.compileInspectorCard(.cameo, world, swanSnap, plan, landmarks),
                 Pond.compileInspectorCard(.cameo, frogWorld, frogSnap, frogPlan, emptyLandmarks)]
    for lm in PondLandmarkId.allCases {
        cards.append(Pond.compileInspectorCard(.landmark(lm), frogWorld, frogSnap, frogPlan, emptyLandmarks))
        cards.append(Pond.compileInspectorCard(.landmark(lm), world, swanSnap, plan, landmarks))
    }
    let offending = cards.map { "\($0.kicker) | \($0.title) | \($0.subtitle) | \($0.body)" }
        .filter { text in c16BannedCopy.contains { $0.containsMatch(in: text) } || text.contains("/Users/") }
    #expect(offending.isEmpty, "\(offending)")
}

@Test func nonFiniteCoordinatesAndMetricsNeverCorruptPondState() throws {
    #expect(Pond.pondSignedDepth(.nan, 66) == -1 && Pond.pondSignedDepth(96, .nan) == -1)
    #expect(Pond.pondSignedDepth(.infinity, 66) == -1 && Pond.pondSignedDepth(96, -.infinity) == -1)
    #expect(!Pond.isGooseSwimmingAt(.nan, 66) && !Pond.isGooseSwimmingAt(96, .nan))
    #expect(Pond.viewportSrcX(.nan).isFinite && Pond.viewportSrcY(.nan).isFinite && Pond.viewportSrcWidth(.nan).isFinite)
    #expect(Pond.viewportSrcHeight(.infinity).isFinite)

    let nanSnap = try pondSnap(chargePct: .nan, rhrBase: .nan, hrv: .nan, hrvBase: .infinity, sleepMin: .nan)
    let landmarks = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger(pk: 3)), nanSnap)
    #expect(landmarks[.espressoShack]?.tier == 1 && landmarks[.cozyCampfire]?.tier == 0)
    #expect(Pond.resolveNocturnalCameo(nanSnap, landmarks, vaultSeed: 42).species == .none)

    let snap = try pondSnap(chargePct: 78)
    let plan = evalPlan(snap)
    let seed = Pond.parseVaultSeed("9e3779b97f4a7c15")
    let initial = Pond.initialState(snap, plan, landmarks, vaultSeed: seed)
    let bad: [(Float, Float)] = [(.nan, 66), (96, .nan), (.nan, .nan), (.infinity, 66), (96, -.infinity)]
    for (x, y) in bad {
        let out = Pond.onTap(initial, tapWorldX: x, tapWorldY: y, snap, plan, landmarks)
        #expect(out.state.gooseX.isFinite && out.state.gooseY.isFinite && out.state.targetX.isFinite && out.state.targetY.isFinite)
        #expect(out.state.tapRippleX == nil && out.state.tapRippleY == nil)
        let stepped = Pond.step(out.state, snap, plan, landmarks, vaultSeed: seed)
        #expect(stepped.gooseX.isFinite && stepped.gooseY.isFinite)
        #expect(!Pond.compileInspectorCard(out.focus, stepped, snap, plan, landmarks).kicker.isKotlinBlankUTF16)
    }
    var corrupted = initial
    corrupted.gooseX = .nan
    corrupted.gooseY = .nan
    corrupted.targetX = .nan
    corrupted.targetY = .infinity
    corrupted.mode = .steerToTap
    #expect(!Pond.compileInspectorCard(.goose, corrupted, snap, plan, landmarks).kicker.contains("NaN"))
    let recovered = Pond.step(corrupted, snap, plan, landmarks, vaultSeed: seed)
    #expect(recovered.gooseX.isFinite && recovered.gooseY.isFinite)
}

@Test func selectLandmarkBypassesGooseHitboxAndSailingProjectionNeverDoubleCounts() throws {
    let snap = try pondSnap(chargePct: 80)
    let plan = evalPlan(snap)
    let seed = Pond.parseVaultSeed("9e3779b97f4a7c15")
    let map = Pond.projectLandmarks(PondLandmarkUnlockInputs(ledger: ledger(sail: 3, sleep: 10), sailingSessionCount: 3), snap)
    #expect(map[.sailingPier]?.tier == 1 && map[.sailingPier]?.metricSummary.hasPrefix("3 ") == true)

    let base = Pond.initialState(snap, plan, map, vaultSeed: seed)
    for (lm, gx, gy, tapX, tapY) in [(PondLandmarkId.sailingPier, Float(108), Float(88), Float(108), Float(95)),
                                     (PondLandmarkId.moonShrine, 54, 38, 42, 28)] {
        var at = base
        at.gooseX = gx
        at.gooseY = gy
        at.targetX = gx
        at.targetY = gy
        at.mode = .dwellAtLandmark
        at.nearLandmark = lm
        #expect(Pond.onTap(at, tapWorldX: tapX, tapWorldY: tapY, snap, plan, map).targetKind == .gooseHonk, "\(lm) canvas tap")
        let chip = Pond.selectLandmark(at, lm, snap, plan, map)
        #expect(chip.targetKind == .landmarkSelect && chip.focus == .landmark(lm) && chip.piezoCue == .gachaponCrankClick)
        #expect(chip.state.mode != .honkBurst)
    }
}
