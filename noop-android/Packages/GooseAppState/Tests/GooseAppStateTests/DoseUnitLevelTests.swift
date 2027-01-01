import Testing
@testable import GooseAppState
import GooseBiohack

// A level's number and its unit have to agree for a compound dosed in µg or g, not only in mg (DOSES-103, DOSES-054).

private let takenAt: Int64 = 1_772_985_600  // 2026-03-08 16:00 UTC

private func custom(_ id: String, _ unit: DoseUnit, amount: Double) throws -> PkCompoundSpec {
    try NewCompound(requestId: id, name: id, unit: unit, route: .oral, halfLifeHours: 6, usualAmount: amount).spec()
}

@Test func aLevelIsLabelledInTheUnitItIsIn() throws {
    // The same 0.25 mg, once as a compound the wearer doses in µg and once as one they dose in mg.
    let micro = try custom("custom_micro", .mcg, amount: 250)
    let milli = try custom("custom_milli", .mg, amount: 0.25)
    let gram = try custom("custom_gram", .g, amount: 5)
    let doses = [
        GooseDoseRecord(id: "a", compoundId: micro.id, amount: 250, unit: .mcg, takenAtEpochSec: takenAt),
        GooseDoseRecord(id: "b", compoundId: milli.id, amount: 0.25, unit: .mg, takenAtEpochSec: takenAt),
        GooseDoseRecord(id: "c", compoundId: gram.id, amount: 5, unit: .g, takenAtEpochSec: takenAt),
    ]
    let customs = [micro, milli, gram]
    let now = takenAt + 2 * 3_600
    let page = try SubstancesSnapshot.build(SubstancesInputs(
        zone: .utc, riverStartEpochSec: takenAt - 3_600, riverEndEpochSec: takenAt + 86_400, nowEpochSec: now,
        doses: doses, customCompounds: customs))
    let onBoard = Dictionary(uniqueKeysWithValues: page.onBoard.map { ($0.compoundId, $0) })
    let microLevel = try #require(onBoard[micro.id]), milliLevel = try #require(onBoard[milli.id])
    #expect(microLevel.activeNowCanonical > 0 && microLevel.activeNowCanonical < 0.25)
    #expect(abs(microLevel.activeNowCanonical - milliLevel.activeNowCanonical) < 1e-9)
    #expect(page.onBoard.map(\.displayUnitLabel) == ["mg", "mg", "mg"])
    #expect(page.rivers.map(\.displayUnitLabel) == ["mg", "mg", "mg"])

    let today = try TodaySnapshot.build(TodayInputs(zone: .utc, nowEpochSec: now, doses: doses, customCompounds: customs))
    let channel = try #require(today.channels.first { $0.compoundId == micro.id })
    #expect(channel.displayUnitLabel == "mg" && channel.peakInHistoryCanonical < 0.25)

    // The same levels in the units the wearer doses in.
    let compounds = GooseCompoundResolver(customCompounds: customs)
    let shown = try #require(compounds.doseUnitLevel(microLevel.activeNowCanonical, compoundId: micro.id))
    #expect(shown.unitLabel == "µg")
    #expect(abs(shown.value - microLevel.activeNowCanonical * 1_000) < 1e-9)
    let gramLevel = try #require(onBoard[gram.id])
    let grams = try #require(compounds.doseUnitLevel(gramLevel.activeNowCanonical, compoundId: gram.id))
    #expect(grams.unitLabel == "g" && grams.value > 1 && grams.value < 5)
    #expect(compounds.doseUnitLevel(1, compoundId: "nobody_knows")?.unitLabel == nil)
}

@Test func aProgramsLevelsAreLabelledInTheUnitTheyAreIn() throws {
    let micro = try custom("custom_micro", .mcg, amount: 250)
    let schedule = try DoseSchedule(id: "s", compoundId: micro.id, startEpochSec: takenAt,
                                    steps: [TitrationStep(stepIndex: 0, doseQuantity: micro.defaultDose, intervalHours: 24, durationDays: 7)])
    let horizon = try #require(try PkHorizonEngine.evaluateHorizon(
        compound: micro, confirmedDoses: [], schedule: schedule, startEpochSec: takenAt, endEpochSec: takenAt + 3 * 86_400,
        asOfEpochSec: takenAt - 1, zone: .utc))
    #expect(horizon.displayUnit == .mg)
    #expect(horizon.overallPeakCanonical > 0 && horizon.overallPeakCanonical < 0.5)
}

@Test func aBloodAlcoholLevelHasNoDoseUnit() {
    let level = GoosePkSampling.doseUnitLevel(0.04, PkCompoundCatalog.findByIdOrAlias("ethanol")!)
    #expect(level.value == 0.04 && level.unitLabel == "g/dL")
}

@Test func aNameTheUserTypedFindsItsCompoundAndAnIdDoesNot() throws {
    let nad = try NewCompound(requestId: "form", name: "NAD", unit: .mg, route: .subcutaneous).spec()
    let compounds = GooseCompoundResolver(customCompounds: [nad])
    #expect(compounds.spec(named: " nad ")?.id == nad.id && compounds.spec(named: "CAFFEINE")?.id == "caffeine")
    #expect(compounds.spec(named: "NAD+") == nil && compounds.spec(named: nad.id) == nil)
}
