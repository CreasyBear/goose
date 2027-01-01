import Foundation
@testable import GooseBiohack
import Testing

// Ports of the `biohack-core` JVM stats tests (`BlockBootstrapStatsTest`, `JournalCovariateBalanceTest`,
// `JournalImpactEngineTest`, `Nof1ProtocolPromotionTest`, `BiomarkerVaultCoreHelpersTest`) and the deterministic parts of
// the app's interferometer tests. Seeded inputs use `KotlinXorWow`, so every draw is the one the JVM test saw.
// (`resolveMealTiming` from `Nof1ProtocolPromotionTest` is covered by `PkLegacyAndMathTests`.)

private func day(_ y: Int, _ m: Int, _ d: Int) -> PkLocalDate { PkLocalDate(year: y, month: m, day: d)! }

// MARK: - BlockBootstrapStatsTest

private func twoYearDriftingSeries(effect: Double) -> (series: [DatedMetric], baseline: Set<String>, active: Set<String>) {
    var rng = KotlinXorWow(seed: 2026)
    let start = day(2024, 11, 1)
    var baseline = Set<String>(), active = Set<String>()
    let series = (0..<730).map { d -> DatedMetric in
        let date = start.plusDays(Int64(d)).description
        let noise = (rng.nextDouble() - 0.5) * 3.0
        let on = (700..<714).contains(d)
        if (672..<700).contains(d) { baseline.insert(date) }
        if on { active.insert(date) }
        return DatedMetric(date: date, value: 55.0 + 0.05 * Double(d) + 4.0 * sin(2.0 * Double.pi * Double(d) / 365.0) + noise + (on ? effect : 0.0))
    }
    return (series, baseline, active)
}

@Test func detrendingIsStrictlyCausalWithZeroFutureLeakage() throws {
    let start = day(2026, 1, 1)
    let original = (0..<60).map { DatedMetric(date: start.plusDays(Int64($0)).description, value: 60.0 + Double($0) * 0.2) }
    var perturbed = original
    for i in 40..<60 { perturbed[i].value += 500.0 }
    let a = try BlockBootstrapStats.detrendCausalTrailingMedian(original, windowDays: 30)
    let b = try BlockBootstrapStats.detrendCausalTrailingMedian(perturbed, windowDays: 30)
    for i in 0..<40 {
        #expect(Swift.abs(a[i].causalBaseline - b[i].causalBaseline) <= 1e-12, "baseline at day \(i) leaked future data")
        #expect(Swift.abs(a[i].residual - b[i].residual) <= 1e-12, "residual at day \(i) leaked future data")
    }
}

@Test func causalDetrendingRecoversImplantedEffectsUnderMultiYearDrift() throws {
    let neg = twoYearDriftingSeries(effect: -20.0)
    let early = kotlinAverage(neg.series.prefix(30).map(\.value))
    let rawActive = kotlinAverage(neg.series.filter { neg.active.contains($0.date) }.map(\.value))
    #expect(rawActive - early > 10.0, "drift should invert a naive cross-year comparison")
    let r = try BlockBootstrapStats.estimateDetrendedEffect(fullSeries: neg.series, baselineDates: neg.baseline, activeDates: neg.active,
                                                            metric: .hrvMs, seed: 99)
    #expect(Swift.abs(r.pointEstimate + 20.0) <= 2.0)
    #expect(r.ciUpper95 < 0.0 && r.ciLower95 < r.pointEstimate && r.pointEstimate < r.ciUpper95)
    #expect(r.meetsPracticalThreshold && r.isConfirmedFor(.decrease) && !r.isConfirmedFor(.increase))

    let pos = twoYearDriftingSeries(effect: 6.0)
    let p = try BlockBootstrapStats.estimateDetrendedEffect(fullSeries: pos.series, baselineDates: pos.baseline, activeDates: pos.active,
                                                            metric: .hrvMs, seed: 123)
    #expect(Swift.abs(p.pointEstimate - 6.0) <= 1.8)
    #expect(p.ciLower95 > 0.0 && p.meetsPracticalThreshold && p.isConfirmedFor(.increase))
}

@Test func movingBlockBootstrapIsDeterministicAndRespectsPracticalThresholds() throws {
    let base = [-0.8, 0.2, 0.5, -0.3, 0.1, -0.4, 0.6, -0.2, 0.3, 0.0, -0.5, 0.5]
    let act = [1.1, 1.3, 0.9, 1.2, 1.0, 1.4, 0.8, 1.1, 1.2, 1.0, 1.3, 0.9]
    let r1 = try BlockBootstrapStats.movingBlockBootstrap(baselineResiduals: base, activeResiduals: act, metric: .hrvMs, seed: 4242)
    let r2 = try BlockBootstrapStats.movingBlockBootstrap(baselineResiduals: base, activeResiduals: act, metric: .hrvMs, seed: 4242)
    #expect(r1 == r2)
    #expect(r1.ciLower95 > 0.0 && !r1.meetsPracticalThreshold && !r1.isConfirmedFor(.increase))
    #expect(PrimaryMetric.allCases.map(\.practicalThreshold) == [3.0, 1.5, 10.0, 5.0])
    #expect(throws: PkInvalidArgument.self) {
        try BlockBootstrapStats.movingBlockBootstrap(baselineResiduals: [], activeResiduals: act, metric: .hrvMs)
    }
    #expect(throws: PkInvalidArgument.self) {
        try BlockBootstrapStats.movingBlockBootstrap(baselineResiduals: base, activeResiduals: act, metric: .hrvMs, iterations: 99)
    }
}

// MARK: - JournalCovariateBalanceTest

private let balanceDates = (0..<24).map { day(2025, 1, 2).plusDays(Int64($0)) }
private let balanceYes = Array(balanceDates.prefix(10))
private let balanceNo = Array(balanceDates.dropFirst(10))
private let balancePrior: [PkLocalDate: Double] = Dictionary(uniqueKeysWithValues: balanceDates.enumerated().map { i, d in
    (d.plusDays(-1), Double(i % 2) + (i < 10 ? -1.0 : 0.0))
})

@Test func covariateBalanceJoinsThePriorDayWithAStrictThreshold() throws {
    func balance(_ limit: Double) -> JournalCovariateBalance {
        JournalCovariateBalance.evaluate(yesDates: balanceYes, noDates: balanceNo, series: [.hrv: balancePrior], threshold: limit)
    }
    let row = try #require(balance(0.35).driver)
    #expect(row.yesCovered == 10 && row.noCovered == 14)
    let smd = try #require(row.smd)
    #expect(Swift.abs(smd - (-1 / (6.0 / 22).squareRoot())) <= 1e-10)
    #expect(balance(-smd).driver == nil)
}

@Test func covariateBalanceDriverIsTheGreatestAbsoluteDifference() throws {
    let resting = balancePrior.mapValues { $0 }.reduce(into: [PkLocalDate: Double]()) { out, kv in
        out[kv.key] = balanceYes.contains(kv.key.plusDays(1)) ? kv.value + 4.0 : kv.value
    }
    let row = try #require(JournalCovariateBalance.evaluate(yesDates: balanceYes, noDates: balanceNo,
                                                            series: [.hrv: balancePrior, .restingHr: resting], threshold: 0.35).driver)
    #expect(row.covariate == .restingHr)
    #expect(Swift.abs(try #require(row.smd) - 3 / (6.0 / 22).squareRoot()) <= 1e-10)
}

@Test func sparseDegenerateAndUntimedCovariatesAreUnavailable() {
    var resting = balancePrior
    resting[balanceYes[0].plusDays(-1)] = .nan
    let b = JournalCovariateBalance.evaluate(yesDates: balanceYes, noDates: balanceNo,
                                             series: [.hrv: balancePrior.mapValues { _ in 4.0 }, .restingHr: resting], threshold: 0.35)
    #expect(b.driver == nil)
    #expect(b.measures.allSatisfy { $0.smd == nil })
    #expect(b.measures.first { $0.covariate == .restingHr }?.yesCovered == 9)
}

@Test func invalidPValuesCountTowardFamilySizeWithoutTakingRanks() {
    let values = [-Double.infinity, 0.018, .infinity, .nan, -0.2, 1.5, 0.018]
    let correction = FalseDiscoveryRate.benjaminiYekutieli(values, q: 0.10)
    let harmonic = (1...7).reduce(0.0) { $0 + 1.0 / Double($1) }
    for i in values.indices {
        let expected = values[i] == 0.018 ? 0.018 * 7 / 2 * harmonic : 1.0
        #expect(Swift.abs(correction.adjusted[i] - expected) <= 1e-12)
        #expect(!correction.rejected[i])
    }
    #expect(FalseDiscoveryRate.benjaminiYekutieli([0.01, -Double.infinity, 0.01], q: 0.10).rejected == [true, false, true])
    let empty = FalseDiscoveryRate.benjaminiYekutieli([], q: 0.10)
    #expect(empty.adjusted.isEmpty && empty.rejected.isEmpty)
}

@Test func benjaminiYekutieliUsesTheFullFamilyHarmonicFactor() {
    let p = [0.03, 0.04, 0.8, 0.9]
    let by = FalseDiscoveryRate.benjaminiYekutieli(p, q: 0.10)
    #expect(FalseDiscoveryRate.rejected(p, q: 0.10) == [true, true, false, false])
    #expect(by.rejected.allSatisfy { !$0 })
    #expect(Swift.abs(by.adjusted[0] - 0.08 * (1 + 0.5 + 1.0 / 3 + 0.25)) <= 1e-12)
    #expect(by.adjusted[3] == 1.0)
}

// MARK: - JournalImpactEngineTest

@Test func positiveIntervalCanPassBhAndFailBy() throws {
    let days = (0...100).map { day(2024, 1, 1).plusDays(Int64($0)) }
    var rng = KotlinXorWow(intSeed: 15)
    let rows = days.dropFirst(20).map { JournalBehaviorRow(date: $0, canonical: "habit", answeredYes: rng.nextBoolean()) }
    let yes = Set(rows.filter { $0.answeredYes == true }.map(\.date))
    var series: [PkLocalDate: Double] = [:]
    for d in days { series[d] = rng.nextDouble() + (yes.contains(d) ? 0.12 : 0.0) }
    let result = try JournalImpactEngine.evaluate(outcomesByName: ["outcome": series], journalRows: rows, bootstrapIterations: 500)
    #expect(result.count == 1)
    let row = try #require(result.first)
    #expect(try #require(row.ciLow) > 0)
    let family = try (0...2).map { lag -> Double in
        let obs = try JournalImpactEngine.extractObservations(outcomeSeries: series, journalRows: rows, canonical: "habit",
                                                              outcome: "outcome", lagDays: lag).observations
        return JournalImpactEngine.neweyWestStudentT(obs.filter(\.answeredYes).map { ($0.behaviorDate, $0.residualValue) },
                                                     obs.filter { !$0.answeredYes }.map { ($0.behaviorDate, $0.residualValue) }).1
    }
    #expect(FalseDiscoveryRate.rejected(family, q: 0.10)[row.lagDays])
    #expect(Swift.abs(try #require(row.adjustedP) - 0.15199122153327888) <= 1e-10)
    #expect(!row.byRejected && !row.fdrSignificant)
}

@Test func wearGapProducesZeroFalsePositivesViaHonestAbstention() throws {
    let start = day(2024, 1, 1)
    var rng = KotlinXorWow(seed: 9090)
    var hrv: [PkLocalDate: Double] = [:]
    var rows: [JournalBehaviorRow] = []
    for i in 0..<150 {
        let d = start.plusDays(Int64(i))
        hrv[d] = 65.0 + (rng.nextDouble() - 0.5) * 3.0
        if (40..<140).contains(i) { rows.append(JournalBehaviorRow(date: d, canonical: "post_gap_placebo", answeredYes: false)) }
    }
    for i in 195..<215 {
        let d = start.plusDays(Int64(i))
        hrv[d] = 77.0 + (rng.nextDouble() - 0.5) * 3.0
        if (195..<207).contains(i) { rows.append(JournalBehaviorRow(date: d, canonical: "post_gap_placebo", answeredYes: true)) }
    }
    let dated = hrv.sorted { $0.key < $1.key }.map { DatedMetric(date: $0.key.description, value: $0.value) }
    let detrended = try BlockBootstrapStats.detrendCausalTrailingMedian(dated)
    func point(_ offset: Int64) -> DetrendedPoint? { detrended.first { $0.date == start.plusDays(offset).description } }
    #expect(point(195)?.abstained == true, "first day after the 45-day gap must abstain")
    #expect(point(201)?.abstained == true, "day +6 after the gap must abstain")
    #expect(point(202)?.abstained == false, "day +7 after the gap resumes")
    let result = try JournalImpactEngine.evaluate(outcomesByName: ["hrv": hrv], journalRows: rows, seed: 1234)
    #expect(result.allSatisfy { !$0.fdrSignificant })
}

@Test func detectsATrueHabitGatesSparseOnesAsBuildingAndDropsUnlogged() throws {
    let start = day(2025, 1, 1)
    var rng = KotlinXorWow(seed: 5150)
    var hrv: [PkLocalDate: Double] = [:]
    var rows: [JournalBehaviorRow] = []
    let habit = Set((50..<260).filter { $0 % 5 == 0 }.map { start.plusDays(Int64($0)) })
    for i in 0..<270 {
        let d = start.plusDays(Int64(i))
        hrv[d] = 72.0 - 10.0 * (Double(i) / 365.0) + (rng.nextDouble() - 0.5) * 4.0 + (habit.contains(d.plusDays(-1)) ? -8.0 : 0.0)
        guard (50..<260).contains(i) else { continue }
        rows.append(JournalBehaviorRow(date: d, canonical: "late_alcohol", answeredYes: habit.contains(d), displayName: "Late Alcohol"))
        if (60..<66).contains(i) {
            rows.append(JournalBehaviorRow(date: d, canonical: "sparse_habit", answeredYes: true))
        } else if (66..<90).contains(i) {
            rows.append(JournalBehaviorRow(date: d, canonical: "sparse_habit", answeredYes: false))
        }
        if (100..<130).contains(i) { rows.append(JournalBehaviorRow(date: d, canonical: "unlogged_only", answeredYes: nil)) }
        for decoy in 1...4 where (i + decoy) % 2 == 0 {
            rows.append(JournalBehaviorRow(date: d, canonical: "decoy_\(decoy)", answeredYes: rng.nextBoolean()))
        }
    }
    let result = try JournalImpactEngine.evaluate(outcomesByName: ["hrv": hrv], journalRows: rows)
    let trueRow = try #require(result.first { $0.canonical == "late_alcohol" })
    #expect(trueRow.status == .ranked && trueRow.lagDays == 1)
    #expect(Swift.abs(try #require(trueRow.effectDelta) + 8.0) <= 2.0)
    #expect(trueRow.excludesZero && trueRow.fdrSignificant)
    #expect(try #require(trueRow.adjustedP) >= (try #require(trueRow.pValue)))
    let sparse = try #require(result.first { $0.canonical == "sparse_habit" })
    #expect(sparse.effectDelta == nil && sparse.ciLow == nil && sparse.ciHigh == nil && !sparse.excludesZero && !sparse.fdrSignificant)
    guard case .building(let nYes, _, let target) = sparse.status else {
        Issue.record("sparse habit must be Building")
        return
    }
    #expect(nYes == 6 && target == 10)
    #expect(!result.contains { $0.canonical == "unlogged_only" })
    #expect(!result.contains { $0.canonical.hasPrefix("decoy_") && $0.fdrSignificant })
}

// MARK: - Nof1ProtocolPromotionTest

@Test func journalOutcomesMapOnlyExactEndpoints() {
    #expect(Nof1ProtocolEngine.primaryMetricForJournalOutcome("HRV (ms)") == .hrvMs)
    #expect(Nof1ProtocolEngine.primaryMetricForJournalOutcome("Resting HR") == .rhrBpm)
    #expect(Nof1ProtocolEngine.primaryMetricForJournalOutcome("Deep Sleep") == .deepSleepMin)
    #expect(Nof1ProtocolEngine.primaryMetricForJournalOutcome("Recovery %") == .recoveryPct)
    #expect(Nof1ProtocolEngine.primaryMetricForJournalOutcome("Sleep (min)") == nil)
    #expect(Nof1ProtocolEngine.primaryMetricForJournalOutcome("Unknown Metric") == nil)
}

private let rankedMagnesium = JournalImpactRow(canonical: "magnesium", displayName: "Magnesium", outcome: "HRV (ms)", nYes: 16, nNo: 18,
                                               lagDays: 1, effectDelta: 5.4, ciLow: 2.1, ciHigh: 8.7, excludesZero: true,
                                               fdrSignificant: true, feverDaysExcluded: 1, status: .ranked)

@Test func promotionBuildsAFrozenTrialWithDirectionAndOpensTheBaselineGate() throws {
    let promoted = try Nof1ProtocolEngine.promoteFromJournalImpact(rankedMagnesium, trialId: "T-201", hypothesisId: "H-201",
                                                                   frozenAtEpochSec: 1_760_000_000)
    #expect(promoted.state == .baselineGate)
    #expect(promoted.protocolSpec.trialId == "T-201" && promoted.protocolSpec.hypothesisId == "H-201")
    #expect(promoted.protocolSpec.compound == "Magnesium" && promoted.protocolSpec.primaryMetric == .hrvMs)
    #expect(promoted.protocolSpec.expectedDirection == .increase)
    #expect(promoted.protocolSpec.hypothesisStatement.contains("+5.4 ms") && promoted.protocolSpec.notes.contains("magnesium"))
    #expect(promoted.transitions.count == 1)
    // Nobody typed an amount. The 1 mg that older builds stored with such a trial is none either.
    #expect(promoted.protocolSpec.doseMg == 0 && promoted.protocolSpec.dose == nil)
    func older(_ dose: Double, _ notes: String) throws -> DoseQuantity? {
        try Nof1ProtocolEngine.createFrozenTrial(
            trialId: "T-1", hypothesisId: "H-1", hypothesisStatement: "", competingHypothesis: "", compound: "Magnesium", doseMg: dose, timingRule: "",
            primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: 1, notes: notes).protocolSpec.dose
    }
    #expect(try older(1, promoted.protocolSpec.notes) == nil)
    #expect(try older(1, "") == DoseQuantity(1, .mg))
    #expect(try older(400, promoted.protocolSpec.notes) == DoseQuantity(400, .mg))

    var negative = rankedMagnesium
    negative.canonical = "late_meal"
    negative.displayName = "Late Meal"
    negative.outcome = "Resting HR"
    negative.lagDays = 0
    negative.effectDelta = -2.2
    let decrease = try Nof1ProtocolEngine.promoteFromJournalImpact(negative, trialId: "T-202", hypothesisId: "H-202",
                                                                   frozenAtEpochSec: 1_760_000_500, openBaselineGate: false)
    #expect(decrease.state == .hypothesis && decrease.protocolSpec.primaryMetric == .rhrBpm)
    #expect(decrease.protocolSpec.expectedDirection == .decrease)
}

@Test func promotionRejectsBuildingUnderpoweredAndUnmappedFindings() {
    var building = rankedMagnesium
    building.nYes = 6
    building.nNo = 12
    building.effectDelta = nil
    building.status = .building(nYes: 6, nNo: 12, target: 10)
    var underpowered = building
    underpowered.effectDelta = 4.0
    underpowered.status = .ranked
    underpowered.nYes = 9
    underpowered.nNo = 15
    var totalSleep = underpowered
    totalSleep.outcome = "Sleep (min)"
    totalSleep.nYes = 15
    for finding in [building, underpowered, totalSleep] {
        #expect(throws: PkInvalidArgument.self) {
            try Nof1ProtocolEngine.promoteFromJournalImpact(finding, trialId: "T-203", hypothesisId: "H-203", frozenAtEpochSec: 1_760_000_000)
        }
    }
}

@Test func monotonicIdsAndSupersedeKeepOneActiveTrial() throws {
    let t104 = try Nof1ProtocolEngine.beginBaselineGate(
        try Nof1ProtocolEngine.createFrozenTrial(trialId: "T-104", hypothesisId: "H-104", hypothesisStatement: "Active", competingHypothesis: "H0",
                                                 compound: "Mg L-Threonate", doseMg: 144.0, timingRule: "Pre-bed", primaryMetric: .hrvMs,
                                                 expectedDirection: .increase, frozenAtEpochSec: 1_760_000_000),
        nowSec: 1_760_000_000)
    #expect(Nof1ProtocolEngine.nextMonotonicIdNumber(trials: [t104], evidence: []) == 105)
    #expect(Nof1ProtocolEngine.nextMonotonicIdNumber(trials: [], evidence: []) == 101)
    let closed = try Nof1ProtocolEngine.supersedeActiveTrial(t104, nowSec: 1_760_001_000, replacedByTrialId: "T-105")
    #expect(closed.state == .inconclusive && !closed.state.isActiveTrial && closed.state.isTerminal)
    #expect(closed.transitions.last?.note.contains("T-105") == true)
    #expect(throws: KotlinIllegalState.self) { try Nof1ProtocolEngine.startActiveStack(t104, nowSec: 1) }
    #expect(throws: KotlinIllegalState.self) {
        try Nof1ProtocolEngine.recordObservation(closed, DailyTrialObservation(date: "2026-01-01", metricValue: 1))
    }
}

// MARK: - BiomarkerVaultCoreHelpersTest

@Test func unitTokensNormalizeMicroSignAndCaseWithoutConverting() {
    #expect(BiomarkerVault.canonicalUnitToken("  MG/dL ") == "mg/dl")
    #expect(BiomarkerVault.canonicalUnitToken("µg/dL") == "ug/dl")
    #expect(BiomarkerVault.canonicalUnitToken("μg/dL") == "ug/dl")
    #expect(BiomarkerVault.canonicalUnitToken("ug/dL") == "ug/dl")
    #expect(BiomarkerVault.canonicalUnitToken("   ").isEmpty)
    #expect(BiomarkerVault.areUnitsCompatible("µg/dL", "ug/dL") && BiomarkerVault.areUnitsCompatible("MG/DL", "mg/dL"))
    #expect(!BiomarkerVault.areUnitsCompatible("mg/dL", "mmol/L") && !BiomarkerVault.areUnitsCompatible("ng/mL", "nmol/L"))
    #expect(!BiomarkerVault.areUnitsCompatible("%", "mmol/mol") && !BiomarkerVault.areUnitsCompatible("", "mg/dL"))
}

@Test func markerKeysMapCrpCustomPrefixesAndPercentTokens() {
    let cases = ["crp": "hs_crp", "hs-CRP": "hs_crp", "custom_apob": "apob", "custom_free_testosterone": "free_t",
                 "custom_omega_3_index": "omega_3", "custom_am_cortisol": "cortisol", "bp_systolic": "bp_systolic",
                 "custom_xyz": "custom_xyz", "Fasting Insulin": "fasting_insulin", "LYMPH %": "lymph_pct"]
    for (input, key) in cases { #expect(BiomarkerVault.canonicalMarkerKey(input) == key, "\(input)") }
    #expect(BiomarkerVault.specFor("custom_xyz") == nil && BiomarkerVault.specFor("crp") != nil)
    let vault = BiomarkerReading(markerKey: "fasting_insulin", displayName: "Fasting Insulin", value: 4.2, unit: "uIU/mL", date: "2026-10-15")
    let lab = BiomarkerReading(markerKey: "custom_fasting_insulin", displayName: "Fasting Insulin", value: 4.2, unit: "uIU/mL", date: "2026-10-15")
    #expect(BiomarkerVault.readingDedupKey(vault) == BiomarkerVault.readingDedupKey(lab))
}

@Test func mergeDeduplicatesIdenticalReadingsAndKeepsDistinctUnits() {
    let vault = [BiomarkerPanel(panelId: "vault_1", date: "2026-10-15", labName: "Biohack Lab", readings: [
        BiomarkerReading(markerKey: "hs_crp", displayName: "hs-CRP", value: 0.5, unit: "mg/L", date: "2026-10-15", labName: "Biohack Lab"),
        BiomarkerReading(markerKey: "vitamin_d", displayName: "Vitamin D", value: 60.0, unit: "ng/mL", date: "2026-10-15", labName: "Biohack Lab"),
    ])]
    let core = [BiomarkerPanel(panelId: "core_1", date: "2026-10-15", labName: "Lab Book", readings: [
        BiomarkerReading(markerKey: "crp", displayName: "C-reactive protein (CRP)", value: 0.5, unit: "mg/L", date: "2026-10-15", labName: "Lab Book"),
        BiomarkerReading(markerKey: "vitamin_d", displayName: "Vitamin D", value: 150.0, unit: "nmol/L", date: "2026-10-15", labName: "Lab Book"),
        BiomarkerReading(markerKey: "ldl", displayName: "LDL cholesterol", value: 2.1, unit: "mmol/L", date: "2026-10-15", labName: "Lab Book"),
    ])]
    let merged = BiomarkerVault.mergePanelsUnitSafe(primaryPanels: vault, secondaryPanels: core)
    let all = merged.flatMap(\.readings)
    #expect(all.count == 4)
    #expect(all.filter { $0.markerKey == "hs_crp" }.count == 1 && all.filter { $0.markerKey == "ldl" }.count == 1)
    #expect(Set(all.filter { $0.markerKey == "vitamin_d" }.map(\.unit)) == ["ng/mL", "nmol/L"])
    #expect(BiomarkerVault.mergePanelsUnitSafe(primaryPanels: merged, secondaryPanels: core).flatMap(\.readings).count == all.count)
}

@Test func csvRejectsNonFiniteNumbersAndJavaFloatSuffixes() {
    let csv = """
        date,marker,value,unit,lab
        2026-11-01,ApoB,NaN,mg/dL,Lab X
        2026-11-01,hs-CRP,Infinity,mg/L,Lab X
        2026-11-01,Ferritin,-Infinity,ng/mL,Lab X
        2026-11-01,Vitamin D,1e999,ng/mL,Lab X
        2026-11-01,HbA1c,5.1f,%,Lab X
        2026-11-01,Omega-3 Index,9.2,%,Lab X
        """
    let panels = BiomarkerVault.parseCsv(csv)
    #expect(panels.count == 1 && panels.first?.readings.count == 1)
    #expect(panels.first?.readings.first?.markerKey == "omega_3" && panels.first?.readings.first?.value == 9.2)
    #expect(kotlinToDoubleOrNull("0x1.8p1") == 3.0 && kotlinToDoubleOrNull("0x1") == nil && kotlinToDoubleOrNull(" -2.5e1 ") == -25.0)
}

@Test func sameDayDistinctUnitsKeepPrimaryPrecedenceAndDoNotPoisonTheDelta() throws {
    let primary = [
        BiomarkerPanel(panelId: "p_old", date: "2026-05-12", labName: "Biohack Lab", readings: [
            BiomarkerReading(markerKey: "vitamin_d", displayName: "Vitamin D", value: 38.0, unit: "ng/mL", date: "2026-05-12", labName: "Biohack Lab")]),
        BiomarkerPanel(panelId: "p_new", date: "2026-10-20", labName: "Biohack Lab", readings: [
            BiomarkerReading(markerKey: "vitamin_d", displayName: "Vitamin D", value: 64.0, unit: "ng/mL", date: "2026-10-20", labName: "Biohack Lab")]),
    ]
    let secondary = [BiomarkerPanel(panelId: "c_new", date: "2026-10-20", labName: "Lab Book CSV", readings: [
        BiomarkerReading(markerKey: "vitamin_d", displayName: "Vitamin D", value: 160.0, unit: "nmol/L", date: "2026-10-20", labName: "Lab Book CSV")])]
    let deltas = BiomarkerVault.computeLongitudinalDeltas(BiomarkerVault.mergePanelsUnitSafe(primaryPanels: primary, secondaryPanels: secondary))
    let vitD = try #require(deltas.first { $0.markerKey == "vitamin_d" })
    #expect(vitD.latestDate == "2026-10-20" && vitD.latestValue == 64.0 && vitD.unit == "ng/mL" && vitD.latestBand == .optimal)
    #expect(vitD.previousDate == "2026-05-12" && vitD.previousValue == 38.0 && vitD.absoluteDelta == 26.0)
    #expect(throws: PkInvalidArgument.self) { try BiomarkerVault.selectCanonicalReadingForDate([], spec: nil) }
}

// MARK: - Interferometer (app `NeuralCortexPrimitivesTest` / `BiohackInterferometerAndClearanceTest`, deterministic parts)

@Test func welchToneIsNeutralWhenZeroIsInsideTheIntervalAndColoredOtherwise() {
    let overlap = CausalInterferometerMath.computeWelchEffect(withDose: [48, 52, 50, 49, 51], withoutDose: [47, 53, 50, 48, 52],
                                                              polarity: .higherIsFavorable)
    #expect(overlap.ciLow <= 0 && overlap.ciHigh >= 0 && overlap.tone == .neutralSilver)
    let zero = CausalInterferometerMath.computeWelchEffect(withDose: [50, 50, 50], withoutDose: [50, 50, 50], polarity: .lowerIsFavorable)
    #expect(zero.ciLow == 0 && zero.ciHigh == 0 && zero.tone == .neutralSilver)
    #expect(CausalInterferometerMath.computeWelchEffect(withDose: [65], withoutDose: [40, 42, 41], polarity: .higherIsFavorable).tone == .neutralSilver)

    let high: [Float] = [62, 64, 63, 65, 61], low: [Float] = [48, 50, 49, 47, 51]
    #expect(CausalInterferometerMath.computeWelchEffect(withDose: high, withoutDose: low, polarity: .higherIsFavorable).tone == .favorableEmerald)
    #expect(CausalInterferometerMath.computeWelchEffect(withDose: low, withoutDose: high, polarity: .higherIsFavorable).tone == .unfavorableAmber)
    #expect(CausalInterferometerMath.computeWelchEffect(withDose: low, withoutDose: high, polarity: .lowerIsFavorable).tone == .favorableEmerald)
    #expect(CausalInterferometerMath.computeWelchEffect(withDose: high, withoutDose: low, polarity: .lowerIsFavorable).tone == .unfavorableAmber)
}

@Test func silvermanBandwidthAndKdeStayFiniteAndPositive() {
    let bw = CausalInterferometerMath.silvermanBandwidth([55, 55, 55])
    #expect(bw > 0 && bw.isFinite)
    let grid = (0..<32).map { 40 + Float($0) }
    let kde = CausalInterferometerMath.evaluateSilvermanKde([50, 52, 54, 55, 58], grid: grid)
    #expect(kde.count == grid.count && kde.allSatisfy { $0.isFinite && $0 >= 0 } && (kde.max() ?? 0) > 0)
}

@Test func interferometerPowerGateNeedsFourteenNights() throws {
    let low = (0..<20).map { 50 + Float($0 % 2) }
    func hrv(_ nights: Int) -> [InterferometerTabSeries] {
        [InterferometerTabSeries(metricKey: "hrv", withSamples: (0..<nights).map { 80 + Float($0 % 2) }, withoutSamples: low, polarity: .higherIsFavorable),
         InterferometerTabSeries(metricKey: "rhr", withSamples: low, withoutSamples: low, polarity: .lowerIsFavorable),
         InterferometerTabSeries(metricKey: "deep", withSamples: low, withoutSamples: low, polarity: .higherIsFavorable)]
    }
    let under = try #require(CausalInterferometerMath.computeAdjustedInterferometerEffects(hrv(13))["hrv"])
    #expect(!under.isPowered && under.tone == .neutralSilver)
    let powered = try #require(CausalInterferometerMath.computeAdjustedInterferometerEffects(hrv(14))["hrv"])
    #expect(powered.isPowered && powered.tone == .favorableEmerald && powered.adjustedCiLow > 0)
}

/// Twenty nights with a dose against three without it: three say nothing. The page is told which side is short and by how much.
@Test func aComparisonNeedsFourNightsWithoutTheDose() throws {
    let with = (0..<20).map { 80 + Float($0 % 2) }
    func effect(without: Int) throws -> HonestInterferometerEffect {
        try #require(CausalInterferometerMath.computeHonestInterferometerEffects([InterferometerTabSeries(
            metricKey: "hrv", withSamples: with, withoutSamples: (0..<without).map { 50 + Float($0 % 2) }, polarity: .higherIsFavorable)])["hrv"])
    }
    let three = try effect(without: 3), four = try effect(without: 4)
    #expect(!three.isCalibrated && three.meanDiff == nil && three.progressLabel == "BUILDING 3/4 WITHOUT")
    #expect(four.isCalibrated && four.meanDiff != nil && four.progressLabel == "CALIBRATED 20/14")
    #expect(CausalInterferometerMath.evaluateSilvermanKdeIfCalibrated(withSamples: with, withoutSamples: [50, 51, 50], grid: [50, 60]) == nil)

    let few = ComparedNights(nWith: 13, nWithout: 0), short = ComparedNights(nWith: 14, nWithout: 3)
    #expect(few.have == 13 && few.need == 14 && !few.isShortWithout && short.have == 3 && short.need == 4 && short.isShortWithout)
    #expect(ComparedNights(nWith: 14, nWithout: 4).isEnough)
}

// MARK: - Sendable

@Test func statsEnginesRunInDetachedTasksAndMatchTheCallerResult() async throws {
    let base = [-0.8, 0.2, 0.5, -0.3, 0.1, -0.4, 0.6, -0.2, 0.3, 0.0, -0.5, 0.5]
    let act = [1.1, 1.3, 0.9, 1.2, 1.0, 1.4, 0.8, 1.1, 1.2, 1.0, 1.3, 0.9]
    let local = try BlockBootstrapStats.movingBlockBootstrap(baselineResiduals: base, activeResiduals: act, metric: .hrvMs, seed: 7)
    let tabs = [InterferometerTabSeries(metricKey: "hrv", withSamples: [62, 64, 63, 65, 61], withoutSamples: [48, 50, 49, 47, 51],
                                        polarity: .higherIsFavorable)]
    let localTabs = CausalInterferometerMath.computeAdjustedInterferometerEffects(tabs)
    let results = try await withThrowingTaskGroup(of: BlockBootstrapResult.self) { group in
        for _ in 0..<6 {
            group.addTask {
                try await Task.detached {
                    try BlockBootstrapStats.movingBlockBootstrap(baselineResiduals: base, activeResiduals: act, metric: .hrvMs, seed: 7)
                }.value
            }
        }
        var out: [BlockBootstrapResult] = []
        for try await r in group { out.append(r) }
        return out
    }
    let detachedTabs = await Task.detached { CausalInterferometerMath.computeAdjustedInterferometerEffects(tabs) }.value
    let stream = await Task.detached { () -> [Int32] in
        var rng = KotlinXorWow(seed: 42)
        return (0..<16).map { _ in rng.nextInt() }
    }.value
    var rng = KotlinXorWow(seed: 42)
    #expect(results.count == 6 && results.allSatisfy { $0 == local })
    #expect(detachedTabs == localTabs)
    #expect(stream == (0..<16).map { _ in rng.nextInt() })
}
