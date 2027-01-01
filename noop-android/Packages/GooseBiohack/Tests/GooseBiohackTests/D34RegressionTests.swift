@testable import GooseBiohack
import Testing

// R6-01b-3 review D34: B1 (Int64 traps in the forecast / 64-bit Kotlin `Int` fields), B2 (`Double??` defaults),
// B3 (combining marks in `JournalQuantity`).

private let asOf: Int64 = 1_760_000_000

private func schedule(_ steps: [TitrationStep], start: Int64 = asOf + 60) throws -> DoseSchedule {
    try DoseSchedule(id: "s1", compoundId: "caffeine", startEpochSec: start, steps: steps)
}

@Test func b1TitrationStepRefusesDurationsOutsideKotlinInt() throws {
    let huge = TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: Int.max / 1000)
    expectInvalid { try huge.validate() }
    let atLimit = TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: Int(Int32.max))
    try atLimit.validate()
    expectInvalid { try TitrationStep(stepIndex: Int(Int32.max) + 1, doseQuantity: DoseQuantity(1, .mg), intervalHours: 1, durationDays: 1).validate() }
    // The JSON codecs run the same check, so a stored step past Kotlin `Int` never decodes.
    let json = #"{"id":"s","compoundId":"caffeine","startEpochSec":0,"steps":[{"stepIndex":0,"doseAmount":1,"doseUnit":"MG","intervalHours":24,"durationDays":9223372036854775}]}"#
    expectInvalid { _ = try BiohackJsonCodec.decodeSchedule(json) }
}

/// Both expansions: the civil-day one every caller uses, and the frozen fixed-step one the parity traces use.
private let planners: [@Sendable (DoseSchedule, Int64, Int) throws -> [PkDoseInput]] = [
    { try PkForecast.generatePlannedDoses(schedule: $0, asOfEpochSec: $1, horizonDays: $2, zone: .utc) },
    { try PkForecast.legacyFixedStepPlannedDoses(schedule: $0, asOfEpochSec: $1, horizonDays: $2) },
]

@Test(arguments: planners.indices) func b1PlannedDosesSaturateInsteadOfTrappingOnHugeDurations(_ k: Int) throws {
    let plan = planners[k]
    // An unvalidated step (memberwise init) whose `durationDays * 86_400` overflows Int64 used to SIGTRAP.
    let first = TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: Int.max / 1000)
    let last = TitrationStep(stepIndex: 1, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 7)
    let planned = try plan(try schedule([first, last]), asOf, 14)
    #expect(planned.count == 14)  // the first step never ends inside the 14-day horizon
    #expect(planned.allSatisfy { $0.quantity.amount == 100 })
    #expect(planned.first?.takenAtEpochSec == asOf + 60)
    // A negative duration that overflows ends the step at once, as a negative span would in Kotlin.
    let negative = TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: Int.min / 1000)
    let afterNegative = try plan(try schedule([negative, last]), asOf, 14)
    // Fixed steps end it before its first dose; civil days give every step at least its own day.
    #expect(afterNegative.dropFirst(k == 0 ? 1 : 0).allSatisfy { $0.quantity.amount == 200 })
}

@Test(arguments: planners.indices) func b1HugeIntervalStopsAtTheHorizonWithoutWrapping(_ k: Int) throws {
    let plan = planners[k]
    // `intervalHours * 3600` saturates to Int64.max; the next `cursor += interval` used to trap.
    let step = TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 1e300, durationDays: 1)
    let planned = try plan(try schedule([step]), asOf, 14)
    #expect(planned.map(\.takenAtEpochSec) == [asOf + 60])
    let big = TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: Double(Int64.max) / 7200, durationDays: 1)
    #expect(try plan(try schedule([big]), asOf, 14).count == 1)
}

@Test(arguments: planners.indices) func b1HorizonOverflowThrows(_ k: Int) throws {
    let plan = planners[k]
    let step = TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: 1)
    expectInvalid { _ = try plan(try schedule([step]), asOf, Int.max / 1000) }
    expectInvalid {
        _ = try plan(try schedule([step], start: .max - 10), .max - 100, 14)
    }
    expectInvalid {
        _ = try PkForecast.projectAdherentTail(compound: PkCompoundCatalog.caffeine, confirmedDoses: [], schedule: try schedule([step]),
                                               asOfEpochSec: .max - 100, horizonDays: 14, zone: .utc)
    }
}

@Test func b1KotlinIntBoundsOnKineticModelInts() throws {
    let model = KineticModel.tissueStore(.init(linkedBiomarkerKey: "ferritin", steadyStateWeeks: 1...Int(Int32.max) + 1, washoutDays: 7))
    expectInvalid { try model.validate() }
    let sat = KineticModel.tissueSaturation(.init(maintenanceDaysToSaturation: Int.max, loadingDoseGramsPerDay: 20,
                                                   loadingDaysToSaturation: 5, washoutDays: 30))
    expectInvalid { try sat.validate() }
}

@Test func b2ExplicitNoneSuppressesTheCatalogThreshold() throws {
    let doses = [try dose("c", "caffeine", 200, .mg, asOf)]
    let byDefault = try #require(try PkEngine.evaluateCurve(compound: PkCompoundCatalog.caffeine, doses: doses, startEpochSec: asOf,
                                                            endEpochSec: asOf + 86_400).systemic)
    #expect(byDefault.clearBelowThresholdEpochSec != nil)
    let none = try #require(try PkEngine.evaluateCurve(compound: PkCompoundCatalog.caffeine, doses: doses, startEpochSec: asOf,
                                                       endEpochSec: asOf + 86_400, clearBelowThresholdCanonical: .none).systemic)
    #expect(none.clearBelowThresholdEpochSec == nil && none.clearBelowLowEpochSec == nil && none.clearBelowHighEpochSec == nil)
    let explicit = try #require(try PkEngine.evaluateCurve(compound: PkCompoundCatalog.caffeine, doses: doses, startEpochSec: asOf,
                                                           endEpochSec: asOf + 86_400, clearBelowThresholdCanonical: .value(25)).systemic)
    #expect(explicit.clearBelowThresholdEpochSec != nil && explicit.clearBelowThresholdEpochSec != byDefault.clearBelowThresholdEpochSec)
}

@Test func b2ExplicitNoneSpecSkipsTheCatalogLookup() throws {
    func caf(_ id: String, _ day: Int64, _ mg: Double) throws -> DoseEvent { try DoseEvent(id, "caffeine", "Caffeine", mg, asOf - day * 86_400, 5) }
    let target = try caf("t", 0, 100)
    let candidates = try (1...5).map { try caf("c\($0)", Int64($0), 100) }
    let outcome = try PkDayBodyOutcome(dayIso: "2025-10-01", sleepPerfPct: 80, restingHrBpm: 55, hrvMs: 50, recoveryPct: 60)
    let outcomes = Dictionary(uniqueKeysWithValues: candidates.map { (PkLocalDate(epochSec: $0.takenAtEpochSec, zone: .utc).description, outcome) })
    let looked = try PkSimilarDayMatcher.findSimilarDays(targetDose: target, candidateDoses: candidates, outcomesByDayIso: outcomes)
    let none = try PkSimilarDayMatcher.findSimilarDays(targetDose: target, candidateDoses: candidates, outcomesByDayIso: outcomes, compoundSpec: .none)
    let explicit = try PkSimilarDayMatcher.findSimilarDays(targetDose: target, candidateDoses: candidates, outcomesByDayIso: outcomes,
                                                          compoundSpec: .value(PkCompoundCatalog.caffeine))
    #expect(looked == explicit && !looked.isEmpty)
    _ = none  // `.none` is accepted and is not the catalog-lookup case (Kotlin then resolves by canonical id)
}

@Test func b3JournalQuantityRejectsCombiningMarks() throws {
    #expect(!JournalQuantity.isValid(amount: "1\u{0301}", unit: "scoop"))
    #expect(!JournalQuantity.isValid(amount: "\u{0661}", unit: "scoop"))  // Arabic-Indic one: not an ASCII digit
    #expect(throws: PkInvalidArgument.self) { try JournalQuantity(amount: "2\u{0301}.5", unit: "cup") }
    #expect(JournalQuantity.isValid(amount: "1.5", unit: "cup"))
    #expect(JournalQuantity.isValid(amount: ".5", unit: "cup"))
    #expect(!JournalQuantity.isValid(amount: "0.0", unit: "cup"))
    #expect(!JournalQuantity.isValid(amount: "1..5", unit: "cup"))
    #expect(!JournalQuantity.isValid(amount: "2", unit: " "))
}
