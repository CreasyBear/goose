import Foundation
import GRDB
@testable import GooseBiohack
import Testing

@Test func routeKineticsDifferFromOralAndPreserveNegativeControls() throws {
    let caf = PkCompoundCatalog.caffeine
    let now: Int64 = 1_800_000_000
    let meal = now - 900  // triggers oral fedEffect

    let oral = try #require(try PkSolver.resolveDoseKinetics(
        caf, PkDoseInput(id: "d-po", compoundId: "caffeine", quantity: DoseQuantity(100, .mg),
                         takenAtEpochSec: now, route: .oral, fedState: .auto),
        mealEpochsSec: [meal]))
    let subq = try #require(try PkSolver.resolveDoseKinetics(
        caf, PkDoseInput(id: "d-sc", compoundId: "caffeine", quantity: DoseQuantity(100, .mg),
                         takenAtEpochSec: now, route: .subcutaneous, fedState: .auto),
        mealEpochsSec: [meal]))
    let sublingual = try #require(try PkSolver.resolveDoseKinetics(
        caf, PkDoseInput(id: "d-sl", compoundId: "caffeine", quantity: DoseQuantity(100, .mg),
                         takenAtEpochSec: now, route: .sublingual, fedState: .auto),
        mealEpochsSec: [meal]))
    let im = try #require(try PkSolver.resolveDoseKinetics(
        caf, PkDoseInput(id: "d-im", compoundId: "caffeine", quantity: DoseQuantity(100, .mg),
                         takenAtEpochSec: now, route: .intramuscular, fedState: .auto),
        mealEpochsSec: [meal]))
    let nasal = try #require(try PkSolver.resolveDoseKinetics(
        caf, PkDoseInput(id: "d-in", compoundId: "caffeine", quantity: DoseQuantity(100, .mg),
                         takenAtEpochSec: now, route: Route.fromCodeOrDefault("intranasal"), fedState: .auto),
        mealEpochsSec: [meal]))
    let transdermal = try #require(try PkSolver.resolveDoseKinetics(
        caf, PkDoseInput(id: "d-td", compoundId: "caffeine", quantity: DoseQuantity(100, .mg),
                         takenAtEpochSec: now, route: .transdermal, fedState: .auto),
        mealEpochsSec: [meal]))

    // Oral gets fed lag (0.25 h); parenteral/mucosal routes ignore oral meal lag and produce distinct ka/F.
    #expect(oral.lagHours == 0.25)
    #expect(subq.lagHours == 0.25) // depot lag, NOT fed lag
    #expect(sublingual.lagHours == 0.0)
    #expect(sublingual.kaPerHour > oral.kaPerHour)
    #expect(im.kaPerHour > subq.kaPerHour)
    #expect(nasal.kaPerHour > subq.kaPerHour)
    #expect(transdermal.kaPerHour < subq.kaPerHour)
    #expect(transdermal.bioavailability < subq.bioavailability)

    // Custom route override takes precedence over default route scaling.
    var customCaf = caf
    customCaf.routeOverrides[.subcutaneous] = RouteKinetics(
        route: .subcutaneous, bioavailability: 0.77, tmaxHours: 4.0, lagHours: 0.5,
        absorptionKind: .slowDepot, appliesFedEffect: false)
    let customSubq = try #require(try PkSolver.resolveDoseKinetics(
        customCaf, PkDoseInput(id: "d-sc2", compoundId: "caffeine", quantity: DoseQuantity(100, .mg),
                               takenAtEpochSec: now, route: .subcutaneous, fedState: .fed),
        mealEpochsSec: [meal]))
    #expect(customSubq.bioavailability == 0.77)
    #expect(customSubq.lagHours == 0.5)

    // Negative control: wrong unit family fails closed.
    #expect(throws: PkInvalidArgument.self) {
        _ = try PkSolver.resolveDoseKinetics(
            caf, PkDoseInput(id: "bad-unit", compoundId: "caffeine", quantity: DoseQuantity(100, .iu),
                             takenAtEpochSec: now, route: .subcutaneous),
            mealEpochsSec: [])
    }
}

@Test func horizonEnginePreservesCivilTimeAcrossDstHandlesCyclingEndDateAndAlignedStepShift() throws {
    // Spring-forward transition on 2026-03-08 (-5h -> -4h at 07:00 UTC) and fall-back on 2026-11-01 (-4h -> -5h at 06:00 UTC).
    let dst = PkZone.transitions(initialOffsetSec: -18_000, [
        .init(epochSec: 1_772_953_200, offsetSec: -14_400),  // 2026-03-08 02:00 EST -> EDT
        .init(epochSec: 1_793_512_800, offsetSec: -18_000),  // 2026-11-01 02:00 EDT -> EST
    ])
    let march6 = try #require(PkLocalDate(iso: "2026-03-06"))
    let eightAmMarch6 = dst.epochSec(ofLocalSeconds: march6.epochDay * 86_400 + 8 * 3_600)
    let march12End = dst.epochSec(ofLocalSeconds: march6.plusDays(6).epochDay * 86_400 + 23 * 3_600)

    let cycled = try DoseSchedule(
        id: "sched-cycle", compoundId: "l_theanine", startEpochSec: eightAmMarch6, active: true,
        steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24,
                              durationDays: 14, targetLocalMin: 8 * 60)],
        route: .oral, formulation: .immediateRelease,
        endEpochSec: march12End, cycleOnDays: 5, cycleOffDays: 2, cycleAnchorDayIso: "2026-03-06")

    let eval = try #require(try PkHorizonEngine.evaluateHorizon(
        compound: PkCompoundCatalog.lTheanine, confirmedDoses: [], schedule: cycled,
        startEpochSec: eightAmMarch6,
        endEpochSec: dst.epochSec(ofLocalSeconds: march6.plusDays(10).epochDay * 86_400 + 23 * 3_600),
        asOfEpochSec: eightAmMarch6 - 1, stepSec: 3_600, zone: dst))

    // Days 0..4 (Mar 6..10) ON; Mar 11..12 OFF; past endEpochSec nothing planned.
    #expect(eval.plannedDoses.map(\.dayIso) == ["2026-03-06", "2026-03-07", "2026-03-08", "2026-03-09", "2026-03-10"])
    // Every planned dose post-DST still lands at exact 08:00 local wall clock.
    for dose in eval.plannedDoses {
        let localMin = PkLocalDate.floorMod(dst.localSeconds(atEpoch: dose.epochSec), 86_400) / 60
        #expect(localMin == 8 * 60)
    }
    let mar11 = try #require(eval.days.first { $0.dayIso == "2026-03-11" })
    #expect(mar11.kind == .cycleOff && mar11.plannedDoseCanonical == 0.0)

    // A draft of two days is two days of 04:00 to 04:00. A dose at 01:00 is of the evening before, and so is its band.
    let night = try DoseSchedule(id: "night", compoundId: "l_theanine", startEpochSec: dst.epochSec(ofLocalSeconds: march6.epochDay * 86_400 + 21 * 3_600),
                                 steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 14, targetLocalMin: 60)])
    let draft = try #require(try PkHorizonEngine.draftPreview(
        compound: PkCompoundCatalog.lTheanine, schedule: night, fromDayIso: "2026-03-06", toDayIso: "2026-03-07",
        asOfEpochSec: eightAmMarch6, zone: dst))
    #expect(draft.startEpochSec == dst.epochSec(ofLocalSeconds: march6.epochDay * 86_400 + 4 * 3_600))
    #expect(draft.days.map(\.dayIso) == ["2026-03-06", "2026-03-07"] && draft.plannedDoses.map(\.dayIso) == ["2026-03-06", "2026-03-07"])
    #expect(draft.days.allSatisfy { $0.plannedDoseCanonical == 200 })

    // ACTUAL_DOSE_ALIGNED: the step waits for its doses. A weekly shot that slipped two days moves none of the days after it.
    let sunday = try #require(PkLocalDate(iso: "2026-10-04"))
    let sunday8am = dst.epochSec(ofLocalSeconds: sunday.epochDay * 86_400 + 8 * 3_600)
    let weekly = try DoseSchedule(
        id: "glp1", compoundId: "tirzepatide_sc", startEpochSec: sunday8am, active: true,
        steps: [
            TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(2.5, .mg), intervalHours: 168, durationDays: 14, label: "2.5 mg", targetLocalMin: 8 * 60),
            TitrationStep(stepIndex: 1, doseQuantity: DoseQuantity(5.0, .mg), intervalHours: 168, durationDays: 28, label: "5.0 mg", targetLocalMin: 8 * 60),
        ],
        route: .subcutaneous, stepAdvanceMode: .actualDoseAligned)
    // Confirmed shot 1 on Day 0 (Oct 4), shot 2 late on Day 9 (Oct 13 instead of Oct 11).
    let oct13 = sunday.plusDays(9)
    let confirmed2 = try PkDoseInput(
        id: "shot-2", compoundId: "tirzepatide_sc", quantity: DoseQuantity(2.5, .mg),
        takenAtEpochSec: dst.epochSec(ofLocalSeconds: oct13.epochDay * 86_400 + 9 * 3_600),
        route: .subcutaneous, scheduleId: "glp1")
    let confirmed1 = try PkDoseInput(
        id: "shot-1", compoundId: "tirzepatide_sc", quantity: DoseQuantity(2.5, .mg),
        takenAtEpochSec: sunday8am, route: .subcutaneous, scheduleId: "glp1")

    let future = try PkHorizonEngine.generatePlannedDoses(
        schedule: weekly, confirmedDoses: [confirmed1, confirmed2],
        afterEpochSec: confirmed2.takenAtEpochSec + 3_600,
        untilEpochSec: confirmed2.takenAtEpochSec + 20 * 86_400, zone: dst)
    // The next shot is on the program's own day, Oct 18, and is of step 1 (5.0 mg) after 2 actual doses.
    #expect(future.first?.dayIso == "2026-10-18")
    #expect(future.first?.stepIndex == 1)
    #expect(future.first?.quantity == DoseQuantity(5.0, .mg))
}

@Test func injectionSiteRotationReconstitutionAndDueStackUndoContracts() async throws {
    let baseTime: Int64 = 1_800_007_200  // 2027-01-15 10:00 UTC
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { baseTime })

    // Reconstitute 10mg vial with 2mL -> 5 mg/mL; target 250 mcg (0.25 mg) = 0.05 mL = 5 U-100 units, 40 doses.
    let rec = try await store.reconstituteAndActivateVial(try ReconstituteVialInput(
        compoundId: "tirzepatide_sc", label: "Tirz 10mg Vial #1", vialMg: 10.0, diluentMl: 2.0,
        targetDoseAmount: 250, targetDoseUnit: .mcg, lowThresholdDoses: 4, shelfLifeDays: 28,
        route: .subcutaneous, reconstitutedAtEpochSec: baseTime - 7 * 86_400))
    #expect(abs(rec.math.u100SyringeUnits - 5.0) < 1e-6)
    #expect(rec.math.wholeDosesPerVial == 40)
    #expect(rec.lot.remainingAmount == 10.0)

    // Log 2 prior doses on abdomenUL & abdomenUR to test rotation advisor.
    try await store.logDose(try DoseEvent(
        "prev-1", "tirzepatide_sc", "Tirzepatide", 0.25, baseTime - 14 * 86_400, 120,
        route: .subcutaneous, injectionSite: .abdomenUL))
    try await store.logDose(try DoseEvent(
        "prev-2", "tirzepatide_sc", "Tirzepatide", 0.25, baseTime - 7 * 86_400, 120,
        route: .subcutaneous, injectionSite: .abdomenUR))
    let uses = try await store.siteUses(nowEpochSec: baseTime)
    let advised = try #require(InjectionSiteRotationAdvisor.recommendNextSite(route: .subcutaneous, uses: uses, nowEpochSec: baseTime))
    #expect(advised.recommendedSite == .abdomenLR)
    // Negative control: oral route does not need parenteral site rotation.
    #expect(InjectionSiteRotationAdvisor.recommendNextSite(route: .oral, uses: uses, nowEpochSec: baseTime) == nil)

    // Create a multi-item morning stack program due today.
    let program = try ProgramRecord(
        id: "prog-am", title: "Morning Focus & Metabolic", kind: .stack,
        startDayIso: "2027-01-15", cycleOnDays: 5, cycleOffDays: 2, rotateInjectionSites: true)
    let schedA = try DoseSchedule(
        id: "sched-a", compoundId: "tirzepatide_sc", startEpochSec: baseTime - 1_800, active: true,
        steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(250, .mcg), intervalHours: 24, durationDays: 30, targetLocalMin: 9 * 60 + 30)],
        route: .subcutaneous, programId: program.id, cycleOnDays: 5, cycleOffDays: 2, rotateInjectionSites: true)
    let schedB = try DoseSchedule(
        id: "sched-b", compoundId: "l_theanine", startEpochSec: baseTime - 1_800, active: true,
        steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 30, targetLocalMin: 9 * 60 + 30)],
        route: .oral, programId: program.id, cycleOnDays: 5, cycleOffDays: 2)
    _ = try await store.saveProgramBundle(program, stackRecipe: nil, schedules: [schedA, schedB], trial: nil)

    let state = try await DoseDueSlots.resolve(store: store, nowSec: baseTime, zone: .utc)
    #expect(state.due.count == 2)
    #expect(state.takeable == nil)  // legacy single-item widget shortcut remains nil when >1 due
    #expect(state.takeableGroups.count == 1)
    let group = try #require(state.takeableGroups.first)
    #expect(group.recommendedSitesByScheduleId["sched-a"] == .abdomenLR)

    // P1-6: Omitting `lotDecisions` (`.notRecorded`) MUST NEVER silently debit any vial.
    let lotBeforeCommit = try #require(try await store.getInventoryLot(rec.lot.id)).remainingAmount
    let unpickedRes = try await IntakeCommit.takeAsPrinted(
        slotKeys: group.doses.map(\.slotKey), store: store, nowMs: baseTime * 1_000, zone: .utc)
    guard case .committed(let unpickedReceipt) = unpickedRes else {
        Issue.record("Expected group commit without lot decision to succeed"); return
    }
    #expect(try await store.getInventoryLot(rec.lot.id)?.remainingAmount == lotBeforeCommit)
    let undoneUnpicked = try await store.takeBack(
        doses: unpickedReceipt.itemReceipts.map(\.doseId), nowMs: baseTime * 1_000 + 1_000)
    #expect(undoneUnpicked == .done)

    // Explicit `lotDecisions: .confirmed` debits vial lot by 0.25 mg cleanly.
    let commitRes = try await IntakeCommit.takeAsPrinted(
        slotKeys: group.doses.map(\.slotKey),
        lotDecisions: ["sched-a": .confirmed(lotId: rec.lot.id, presetId: nil, source: .userPicked)],
        store: store, nowMs: baseTime * 1_000 + 2_000, zone: .utc)
    guard case .committed(let receipt) = commitRes else {
        Issue.record("Expected group commit to succeed"); return
    }
    #expect(receipt.itemReceipts.count == 2)
    let lotAfterCommit = try #require(try await store.getInventoryLot(rec.lot.id)).remainingAmount
    #expect(abs(lotAfterCommit - (lotBeforeCommit - 0.25)) < 1e-6)

    // Re-tap is idempotent (.notTakeable / .alreadyLogged).
    let replay = try await IntakeCommit.takeAsPrinted(
        slotKeys: group.doses.map(\.slotKey), store: store, nowMs: baseTime * 1_000 + 2_500, zone: .utc)
    #expect(replay != .committed(receipt))

    // Negative control: Undo past 15 minutes returns .tooLate and leaves DB & lot unchanged.
    let expired = try await store.takeBack(
        doses: receipt.itemReceipts.map(\.doseId), nowMs: baseTime * 1_000 + 2_000 + IntakeCommit.undoWindowMs)
    #expect(expired == .tooLate)
    #expect(try await store.getInventoryLot(rec.lot.id)?.remainingAmount == lotAfterCommit)

    // Undo inside < 15 minutes removes both stack doses AND restores exact lot + aggregate inventory balance!
    let undone = try await store.takeBack(
        doses: receipt.itemReceipts.map(\.doseId), nowMs: baseTime * 1_000 + 60_000)
    #expect(undone == .done)
    let lotAfterUndo = try #require(try await store.getInventoryLot(rec.lot.id)).remainingAmount
    #expect(abs(lotAfterUndo - lotBeforeCommit) < 1e-6)
    let reopenedState = try await DoseDueSlots.resolve(store: store, nowSec: baseTime, zone: .utc)
    #expect(reopenedState.takeableGroups.count == 1)

    // Negative control: cycle-off day (day 5 = Jan 20 in 5-on/2-off) suppresses due slots completely.
    let day5Epoch = baseTime + 5 * 86_400
    let cycleOffState = try await DoseDueSlots.resolve(store: store, nowSec: day5Epoch, zone: .utc)
    #expect(cycleOffState.due.isEmpty)
}

@Test func adherenceTrialAutoObserverAndProgramRollupEndToEnd() async throws {
    let d0 = try #require(PkLocalDate(iso: "2026-10-01"))
    let midnight0 = d0.atStartOfDay(.utc)
    let schedule = try DoseSchedule(
        id: "prog-sched", compoundId: "magnesium_glycinate",
        startEpochSec: midnight0 + 21 * 3_600, active: true,
        steps: [
            TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 5, label: "Ramp"),
            TitrationStep(stepIndex: 1, doseQuantity: DoseQuantity(400, .mg), intervalHours: 24, durationDays: 5, label: "Target"),
        ],
        route: .oral, programId: "prog-mag", cycleOnDays: 5, cycleOffDays: 2, cycleAnchorDayIso: "2026-10-01")
    let program = try ProgramRecord(
        id: "prog-mag", title: "Mag Glycinate Sleep", kind: .cycle,
        startDayIso: "2026-10-01", cycleOnDays: 5, cycleOffDays: 2)

    // Log 4 of first 5 ON days + 0 on OFF days (Oct 6, 7), then 2 ON days in week 2.
    var doses: [DoseEvent] = []
    for offset in [0, 1, 2, 4, 7, 8] {
        let ep = d0.plusDays(Int64(offset)).atStartOfDay(.utc) + 21 * 3_600 + 900
        doses.append(try DoseEvent("d-\(offset)", "magnesium_glycinate", "Magnesium Glycinate",
                                   offset < 5 ? 200 : 400, ep, 12.0, scheduleId: schedule.id, programId: program.id))
    }
    let cal = try AdherenceCalendarEvaluator.evaluate(
        schedules: [schedule], doses: doses, fromDayIso: "2026-10-01", toDayIso: "2026-10-10",
        todayIso: "2026-10-10", zone: .utc)
    #expect(cal.cycleOffDays == 2)
    #expect(cal.missedDays == 2) // day 3 (Oct 4) and day 9 (Oct 10)
    #expect(cal.completeDays == 6)

    // Wearable baseline (14d prior) vs on-program metrics + body weights.
    var metrics: [WearableDayObservationInput] = []
    var weights: [BodyWeightDaySample] = []
    for off in (-14)..<0 {
        let iso = d0.plusDays(Int64(off)).description
        metrics.append(WearableDayObservationInput(dayIso: iso, recoveryPct: 70, restingHrBpm: 56, hrvMs: 55, deepSleepMin: 80))
        weights.append(BodyWeightDaySample(dayIso: iso, weightKg: 80.0))
    }
    for off in 0..<10 {
        let iso = d0.plusDays(Int64(off)).description
        metrics.append(WearableDayObservationInput(dayIso: iso, recoveryPct: 80, restingHrBpm: 53, hrvMs: 65, deepSleepMin: 95))
        weights.append(BodyWeightDaySample(dayIso: iso, weightKg: 78.5))
    }
    let rollup = try ProgramResponseRollup.evaluate(
        program: program, schedules: [schedule], doses: doses, compoundSpecs: PkCompoundCatalog.all,
        metrics: metrics, bodyWeights: weights, todayIso: "2026-10-10", zone: .utc)
    #expect(rollup.preProgramBaselineDays == 14)
    #expect(abs((rollup.overallHrvDelta.deltaMean ?? 0) - 10.0) < 1e-6)
    #expect(abs((rollup.overallRhrDelta.deltaMean ?? 0) - (-3.0)) < 1e-6)
    #expect(abs((rollup.bodyWeightKgDelta.deltaMean ?? 0) - (-1.5)) < 1e-6)
    #expect(rollup.stepRollups.count == 2)

    // A rest or sick day is on neither side. When those cannot be read nothing is compared, and the banner says so.
    func leaving(_ days: Set<String>?) throws -> ProgramResponseSummary {
        try ProgramResponseRollup.evaluate(
            program: program, schedules: [schedule], doses: doses, compoundSpecs: PkCompoundCatalog.all,
            metrics: metrics, bodyWeights: weights, todayIso: "2026-10-10", zone: .utc, leavingOut: days)
    }
    let rested = try leaving([d0.plusDays(-1).description, d0.description])
    #expect(rested.overallHrvDelta.baselineSampleCount == 13 && rested.overallHrvDelta.onProgramSampleCount == 9)
    let unread = try leaving(nil)
    #expect(unread.overallHrvDelta.isAbstained && unread.bodyWeightKgDelta.isAbstained)
    #expect(unread.progressBanner?.hasPrefix("NOT LOADED") == true)

    // 7 nights of the 14 before, 5 of the 10 days on the program and 2 weigh-ins on each side are enough. One fewer on a side is
    // none, and that side keeps its count.
    func short(_ nightsBefore: Int, _ nightsOn: Int, _ weighInsOn: Int) throws -> ProgramResponseSummary {
        // Both lists hold the 14 days before, then the ten on the program.
        return try ProgramResponseRollup.evaluate(
            program: program, schedules: [schedule], doses: doses, compoundSpecs: PkCompoundCatalog.all,
            metrics: Array(metrics[(14 - nightsBefore)..<(14 + nightsOn)]), bodyWeights: Array(weights[12..<(14 + weighInsOn)]),
            todayIso: "2026-10-10", zone: .utc)
    }
    let enough = try short(7, 5, 2), fewBefore = try short(6, 5, 1), fewOn = try short(7, 4, 2)
    #expect(enough.overallHrvDelta.deltaMean == 10 && enough.bodyWeightKgDelta.deltaMean == -1.5 && enough.progressBanner == nil)
    #expect([enough.overallHrvDelta.baselineNeeded, enough.overallHrvDelta.onProgramNeeded] == [7, 5] as [Int])
    #expect(fewBefore.overallHrvDelta.isAbstained && fewBefore.overallHrvDelta.baselineMean == nil)
    #expect(fewBefore.overallHrvDelta.onProgramMean == 65 && fewBefore.overallHrvDelta.baselineSampleCount == 6)
    #expect(fewBefore.bodyWeightKgDelta.isAbstained && fewBefore.bodyWeightKgDelta.onProgramSampleCount == 1)
    #expect(fewOn.overallHrvDelta.isAbstained && fewOn.overallHrvDelta.onProgramSampleCount == 4)
    #expect(fewOn.progressBanner == "BUILDING: 7/14 baseline, needs 7 · 4 active days, needs 5")

    // Negative control: empty metrics & empty weight history stays strictly abstained (never 0-filled!).
    let emptyRollup = try ProgramResponseRollup.evaluate(
        program: program, schedules: [schedule], doses: doses, compoundSpecs: PkCompoundCatalog.all,
        metrics: [], bodyWeights: [], todayIso: "2026-10-10", zone: .utc)
    #expect(emptyRollup.overallHrvDelta.isAbstained)
    #expect(emptyRollup.overallHrvDelta.deltaMean == nil)
    #expect(emptyRollup.bodyWeightKgDelta.isAbstained)
    #expect(emptyRollup.progressBanner?.hasPrefix("BUILDING:") == true)

    // TrialAutoObserver: washout breach resets clean streak to 0.
    var trial = try Nof1ProtocolEngine.createFrozenTrial(
        trialId: "T-201", hypothesisId: "H-201", hypothesisStatement: "Mag improves HRV",
        competingHypothesis: "Null", compound: "magnesium_glycinate", doseMg: 200,
        timingRule: "21:00", primaryMetric: .hrvMs, expectedDirection: .increase,
        baselineDaysRequired: 3, activeDaysRequired: 3, washoutDays: 3, frozenAtEpochSec: midnight0 - 10 * 86_400)
    trial = try Nof1ProtocolEngine.beginBaselineGate(trial, nowSec: midnight0 - 10 * 86_400)
    let baseSync = try TrialAutoObserver.sync(trial: trial, metrics: metrics, doses: doses, zone: .utc, upToDayIso: "2026-09-30")
    #expect(baseSync.readyToAdvanceTo == .activeStack)
    trial = try Nof1ProtocolEngine.startActiveStack(baseSync.trial, nowSec: midnight0)
    let activeSync = try TrialAutoObserver.sync(trial: trial, metrics: metrics, doses: doses, zone: .utc, upToDayIso: "2026-10-05")
    #expect(activeSync.readyToAdvanceTo == .washout)
    trial = try Nof1ProtocolEngine.beginWashout(activeSync.trial, nowSec: d0.plusDays(6).atStartOfDay(.utc))
    // Day +7 (8 October) had an accidental logged dose (washout breach)! The night that answers it ended on 9 October.
    let washMetrics = [
        WearableDayObservationInput(dayIso: "2026-10-07", hrvMs: 62),
        WearableDayObservationInput(dayIso: "2026-10-08", hrvMs: 60),
        WearableDayObservationInput(dayIso: "2026-10-09", hrvMs: 58),
    ]
    let washSync = try TrialAutoObserver.sync(trial: trial, metrics: washMetrics, doses: doses, zone: .utc, upToDayIso: "2026-10-09")
    #expect(washSync.trial.washoutObservations.map(\.date) == ["2026-10-07", "2026-10-08"])
    #expect(washSync.trial.washoutObservations.map(\.metricValue) == [60, 58])
    #expect(washSync.trial.washoutBreachCount == 1)
    #expect(washSync.trial.consecutiveCleanWashoutDays == 0)
}

@Test func v5SqliteDatabaseUpgradesToV6AndVaultRoundTripsLosslessly() async throws {
    let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("v5-up-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tmp) }
    let dbPath = tmp.appendingPathComponent("legacy_v5.sqlite").path

    // Construct a minimal v5 database manually.
    let seed = try DatabaseQueue(path: dbPath)
    let v5Dose = try DoseEvent("v5-d1", "caffeine", "Caffeine", 100, 1_760_000_000, 5.5, utcOffsetSeconds: 0)
    let v5DosePayload = try BiohackJsonCodec.encodeDose(v5Dose)
    try await seed.write { db in
        try db.execute(sql: "CREATE TABLE stack_items (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE dose_logs (id TEXT PRIMARY KEY, takenAt INTEGER NOT NULL, payload TEXT NOT NULL, dose_amount REAL, dose_unit TEXT NOT NULL DEFAULT 'MG', route TEXT NOT NULL DEFAULT 'ORAL', formulation TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE', fed_state TEXT NOT NULL DEFAULT 'AUTO', schedule_id TEXT, dose_unknown INTEGER NOT NULL DEFAULT 0, note TEXT NOT NULL DEFAULT '', override_half_life_hours REAL, source_kind TEXT NOT NULL DEFAULT 'MANUAL', external_ref_id TEXT, user_modified INTEGER NOT NULL DEFAULT 0)")
        try db.execute(sql: "CREATE TABLE trials (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE evidence_ledger (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE metabolic_logs (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE sailing_sessions (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE biomarker_panels (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE pk_custom_compounds (id TEXT PRIMARY KEY, name TEXT NOT NULL, category TEXT NOT NULL, unit_family TEXT NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE pk_compound_overrides (compound_id TEXT PRIMARY KEY, override_half_life_hours REAL NOT NULL, note TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0)")
        try db.execute(sql: "CREATE TABLE pk_dose_schedules (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, start_epoch_sec INTEGER NOT NULL, active INTEGER NOT NULL, route TEXT NOT NULL, formulation TEXT NOT NULL, note TEXT NOT NULL DEFAULT '', payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE pk_schedule_steps (schedule_id TEXT NOT NULL, step_index INTEGER NOT NULL, dose_amount REAL NOT NULL, dose_unit TEXT NOT NULL, interval_hours REAL NOT NULL, duration_days INTEGER NOT NULL, label TEXT NOT NULL DEFAULT '', PRIMARY KEY (schedule_id, step_index))")
        try db.execute(sql: "CREATE TABLE pk_dose_notes (id TEXT PRIMARY KEY, dose_id TEXT NOT NULL, recorded_at INTEGER NOT NULL, mood TEXT, intensity INTEGER, tags_json TEXT NOT NULL DEFAULT '[]', text TEXT NOT NULL DEFAULT '')")
        try db.execute(sql: "CREATE TABLE pk_food_suppressions (external_ref_id TEXT PRIMARY KEY, reason TEXT NOT NULL, suppressed_at INTEGER NOT NULL)")
        try db.execute(sql: "CREATE TABLE pk_presets (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, label TEXT NOT NULL, mode TEXT NOT NULL, unit_strength_mg REAL, vial_mg REAL, diluent_ml REAL, default_count_or_dose REAL NOT NULL, unit TEXT NOT NULL DEFAULT 'MG', created_at INTEGER NOT NULL DEFAULT 0)")
        try db.execute(sql: "CREATE TABLE pk_inventory (compound_id TEXT PRIMARY KEY, unit_label TEXT NOT NULL, remaining_amount REAL NOT NULL, low_threshold REAL NOT NULL DEFAULT 0.0, updated_at INTEGER NOT NULL DEFAULT 0)")
        try db.execute(sql: "CREATE TABLE pk_intake_recovery (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        try db.execute(sql: "CREATE TABLE pk_dose_captures (id TEXT PRIMARY KEY, compound_id TEXT NOT NULL, payload TEXT NOT NULL)")
        try db.execute(sql: "INSERT INTO dose_logs (id, takenAt, payload, dose_amount, dose_unit) VALUES ('v5-d1', 1760000000, ?, 100.0, 'MG')", arguments: [v5DosePayload])
        try db.execute(sql: "PRAGMA user_version = 5")
    }
    try seed.close()

    let upgraded = try SqliteBiohackStore(path: dbPath, zone: .utc, clock: { 1_800_000_000 })
    #expect(try await upgraded.getDoseById("v5-d1")?.doseAmount == 100.0)

    // Write v6 records & verify round-trip through a second store via v6 vault JSON.
    let recipe = try StackRecipeRecord(
        id: "rec-1", name: "Peptide AM",
        items: [try StackRecipeItem(compoundId: "tirzepatide_sc", doseAmount: 2.5, doseUnit: .mg, route: .subcutaneous)],
        pinned: true)
    try await upgraded.saveStackRecipe(recipe)
    let behaviour = try CustomBehaviourRecord(id: "beh-1", title: "Red Light", prompt: "20m panel?", linkedConfounder: nil)
    try await upgraded.saveCustomBehaviour(behaviour)
    let lotRes = try await upgraded.reconstituteAndActivateVial(try ReconstituteVialInput(
        compoundId: "tirzepatide_sc", label: "Vial A", vialMg: 10.0, diluentMl: 2.0,
        targetDoseAmount: 2.5, targetDoseUnit: .mg, shelfLifeDays: 28, route: .subcutaneous, reconstitutedAtEpochSec: 1_800_000_000))

    let vaultJson = try await upgraded.exportBackupJson(nowMs: 1_800_000_000_000)
    let mirror = try SqliteBiohackStore(path: nil, zone: .utc, clock: { 1_800_000_000 })
    let summary = try await mirror.importBackupJson(vaultJson)
    #expect(summary.schemaVersion == 6)
    #expect(summary.stackRecipeCount == 1)
    #expect(summary.inventoryLotCount == 1)
    #expect(summary.customBehaviourCount == 1)
    #expect(try await mirror.listStackRecipes() == [recipe])
    #expect(try await mirror.listCustomBehaviours() == [behaviour])
    #expect(try await mirror.getInventoryLot(lotRes.lot.id) == lotRes.lot)
    #expect(try await mirror.exportBackupJson(nowMs: 1_800_000_000_000) == vaultJson)
}
