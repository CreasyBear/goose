import Foundation
@testable import GooseAppState
import GooseBiohack
import Testing

// The body context threaded through the snapshot builders (PK parity spec §1.1). Two promises: a caller that passes no
// body gets exactly the answer it got before (`PkBodyContext.standard`, through every path including the JSON one
// Android uses), and a real body moves the ethanol rows and nothing else.

private let bedtime: Int64 = 1_773_007_200 // 2026-03-08 22:00 UTC, fixture 01's bedtime
private let now: Int64 = bedtime - 3_600 // 21:00
private let dayStart: Int64 = 1_772_942_400 // 2026-03-08 04:00 UTC
private let heavyMan = PkBodyContext.resolved(weightKg: 92.0, sex: "male")

private let doses: [GooseDoseRecord] = [
    GooseDoseRecord(id: "caf-1", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: bedtime - 13 * 3_600),
    GooseDoseRecord(id: "caf-2", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: bedtime - 8 * 3_600),
    GooseDoseRecord(id: "eth-1", compoundId: "ethanol", amount: 14, unit: .g, takenAtEpochSec: bedtime - 3 * 3_600),
    GooseDoseRecord(id: "eth-2", compoundId: "ethanol", amount: 14, unit: .g, takenAtEpochSec: bedtime - 90 * 60),
]

private func substancesInputs(_ body: PkBodyContext? = nil) -> SubstancesInputs {
    let zone = GooseZoneRecord.utc
    guard let body else {
        return SubstancesInputs(zone: zone, riverStartEpochSec: dayStart, riverEndEpochSec: dayStart + 86_400,
                                nowEpochSec: now, bedtimeEpochSec: bedtime, doses: doses)
    }
    return SubstancesInputs(zone: zone, riverStartEpochSec: dayStart, riverEndEpochSec: dayStart + 86_400,
                            nowEpochSec: now, bedtimeEpochSec: bedtime, doses: doses, bodyContext: body)
}

private func todayInputs(_ body: PkBodyContext? = nil) -> TodayInputs {
    guard let body else {
        return TodayInputs(zone: .utc, nowEpochSec: now, plannedBedtimeEpochSec: bedtime, doses: doses)
    }
    return TodayInputs(zone: .utc, nowEpochSec: now, plannedBedtimeEpochSec: bedtime, doses: doses, bodyContext: body)
}

private func sortedJSON<T: Encodable>(_ value: T) throws -> Data {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
    return try encoder.encode(value)
}

private func jsonRoundTrip<T: Codable>(_ value: T) throws -> T {
    try JSONDecoder().decode(T.self, from: try sortedJSON(value))
}

// MARK: - What is assumed is said

@Test func anAnswerSaysTheWeightAndTheBedtimeThatNobodyGave() throws {
    let bare = try TodaySnapshot.answer(TodayInputs(zone: .utc, nowEpochSec: now, doses: doses))
    #expect(bare.weightAssumed == "Assumes 75 kg" && bare.bedtimeAssumed == "23:00 assumed")
    #expect(bare.snapshot.bedtimeEpochSec == dayStart + 19 * 3_600)
    let core = CoreTodaySnapshot(bare, onBoard: .none)
    #expect(core.weightAssumed == bare.weightAssumed && core.bedtimeAssumed == bare.bedtimeAssumed)

    let given = try TodaySnapshot.answer(todayInputs(heavyMan))
    #expect(given.weightAssumed == nil && given.bedtimeAssumed == nil && given.snapshot.bedtimeEpochSec == bedtime)

    // Only the level of alcohol depends on the weight.
    let coffee = doses.filter { $0.compoundId == "caffeine" }
    #expect(try TodaySnapshot.answer(TodayInputs(zone: .utc, nowEpochSec: now, doses: coffee)).weightAssumed == nil)
    #expect(try SubstancesSnapshot.answer(substancesInputs()).weightAssumed == "Assumes 75 kg")
    #expect(try SubstancesSnapshot.answer(substancesInputs(heavyMan)).weightAssumed == nil)
    // The overlay's lane of alcohol is worked out for that weight as well.
    func overlay(_ input: SubstancesInputs) throws -> PkOverlaySnapshot {
        try PkOverlaySnapshot.build(input, startEpochSec: dayStart, endEpochSec: dayStart + 86_400, compoundIds: PkOverlaySnapshot.compoundIds(input))
    }
    #expect(try overlay(substancesInputs()).weightAssumed == "Assumes 75 kg")
    #expect(try overlay(substancesInputs(heavyMan)).weightAssumed == nil)
    #expect(try !PkBodyContext(weightKg: 75).isWeightAssumed)
}

// MARK: - The default is today's answer

@Test func inputsDefaultToTheStandardBodyAndKeepTheirWireShape() throws {
    #expect(substancesInputs().bodyContext == .standard)
    #expect(todayInputs().bodyContext == .standard)
    // The body is not part of the JSON form: the encoded inputs are byte-identical with or without one, and a decoded
    // value carries the standard body.
    #expect(try sortedJSON(substancesInputs(heavyMan)) == sortedJSON(substancesInputs()))
    #expect(try sortedJSON(todayInputs(heavyMan)) == sortedJSON(todayInputs()))
    #expect(try jsonRoundTrip(substancesInputs(heavyMan)).bodyContext == .standard)
    #expect(try jsonRoundTrip(todayInputs(heavyMan)).bodyContext == .standard)
    #expect(try jsonRoundTrip(substancesInputs()) == substancesInputs())
    #expect(try jsonRoundTrip(todayInputs()) == todayInputs())
}

@Test func substancesWithNoBodyEqualsTheStandardBodyOnEveryPath() throws {
    let implicit = try SubstancesSnapshot.build(substancesInputs())
    #expect(implicit == (try SubstancesSnapshot.build(substancesInputs(.standard))))
    #expect(implicit == (try SubstancesSnapshot.build(jsonRoundTrip(substancesInputs()))))
    #expect(try sortedJSON(implicit) == sortedJSON(try SubstancesSnapshot.build(substancesInputs(.standard))))
    #expect(implicit.onBoard.contains { $0.compoundId == "ethanol" })
    #expect(implicit.rivers.contains { $0.compoundId == "ethanol" })
}

@Test func todayWithNoBodyEqualsTheStandardBodyOnEveryPath() throws {
    let implicit = try TodaySnapshot.build(todayInputs())
    #expect(implicit == (try TodaySnapshot.build(todayInputs(.standard))))
    #expect(implicit == (try TodaySnapshot.build(jsonRoundTrip(todayInputs()))))
    #expect(try sortedJSON(implicit) == sortedJSON(try TodaySnapshot.build(todayInputs(.standard))))
    #expect(implicit.channels.contains { $0.compoundId == "ethanol" })
}

@Test func overlayWithNoBodyEqualsTheStandardBody() throws {
    let ids = PkOverlaySnapshot.compoundIds(substancesInputs())
    let implicit = try PkOverlaySnapshot.build(substancesInputs(), startEpochSec: dayStart, endEpochSec: dayStart + 86_400,
                                               compoundIds: ids)
    let explicit = try PkOverlaySnapshot.build(substancesInputs(.standard), startEpochSec: dayStart,
                                               endEpochSec: dayStart + 86_400, compoundIds: ids)
    #expect(implicit == explicit)
    #expect(Set(implicit.lanes.map(\.compoundId)) == ["caffeine", "ethanol"])
}

@Test func caffeineOnBoardIgnoresTheBody() throws {
    let inputs = try doses.map { try $0.pkInput() }
    for epoch in [now, bedtime] {
        let plain = try GoosePkSampling.caffeineMg(at: epoch, doses: inputs, meals: [], spec: PkCompoundCatalog.caffeine)
        let bodied = try GoosePkSampling.caffeineMg(at: epoch, doses: inputs, meals: [], spec: PkCompoundCatalog.caffeine,
                                                    bodyContext: heavyMan)
        #expect(plain > 0 && plain == bodied)
    }
}

// MARK: - A real body moves the ethanol rows and only them

@Test func aRealBodyMovesOnlyTheEthanolRowsOfSubstances() throws {
    let standard = try SubstancesSnapshot.build(substancesInputs())
    let heavy = try SubstancesSnapshot.build(substancesInputs(heavyMan))

    #expect(standard.rivers.first { $0.compoundId == "caffeine" } == heavy.rivers.first { $0.compoundId == "caffeine" })
    #expect(standard.onBoard.first { $0.compoundId == "caffeine" } == heavy.onBoard.first { $0.compoundId == "caffeine" })

    let ethStandard = try #require(standard.onBoard.first { $0.compoundId == "ethanol" })
    let ethHeavy = try #require(heavy.onBoard.first { $0.compoundId == "ethanol" })
    #expect(ethHeavy.activeNowCanonical < ethStandard.activeNowCanonical)
    // The heavier body clears sooner, so its "cleared by" is earlier.
    #expect(try #require(ethHeavy.clearBelowEpochSec) < (try #require(ethStandard.clearBelowEpochSec)))
    let riverStandard = try #require(standard.rivers.first { $0.compoundId == "ethanol" })
    let riverHeavy = try #require(heavy.rivers.first { $0.compoundId == "ethanol" })
    #expect(riverHeavy.peakCanonical < riverStandard.peakCanonical)
    // Spec §1.1: the exact peak is 0.0290 g/dL against 0.0407; the river samples 512 points, so it can only read lower.
    #expect(riverHeavy.peakCanonical <= 0.028972 && riverStandard.peakCanonical <= 0.040740)
}

@Test func aRealBodyMovesOnlyTheEthanolChannelOfToday() throws {
    let standard = try TodaySnapshot.build(todayInputs())
    let heavy = try TodaySnapshot.build(todayInputs(heavyMan))
    #expect(standard.caffeine == heavy.caffeine)
    #expect(standard.channels.first { $0.compoundId == "caffeine" } == heavy.channels.first { $0.compoundId == "caffeine" })
    let ethStandard = try #require(standard.channels.first { $0.compoundId == "ethanol" })
    let ethHeavy = try #require(heavy.channels.first { $0.compoundId == "ethanol" })
    #expect(ethHeavy.peakInHistoryCanonical < ethStandard.peakInHistoryCanonical)
    #expect(ethHeavy.rawCanonicalSamples != ethStandard.rawCanonicalSamples)
}

@Test func aRealBodyMovesOnlyTheEthanolLaneOfTheOverlay() throws {
    let ids = ["caffeine", "ethanol"]
    let standard = try PkOverlaySnapshot.build(substancesInputs(), startEpochSec: dayStart, endEpochSec: dayStart + 86_400,
                                               compoundIds: ids)
    let heavy = try PkOverlaySnapshot.build(substancesInputs(heavyMan), startEpochSec: dayStart,
                                            endEpochSec: dayStart + 86_400, compoundIds: ids)
    #expect(standard.lanes.first { $0.compoundId == "caffeine" } == heavy.lanes.first { $0.compoundId == "caffeine" })
    let ethStandard = try #require(standard.lanes.first { $0.compoundId == "ethanol" })
    let ethHeavy = try #require(heavy.lanes.first { $0.compoundId == "ethanol" })
    #expect(ethHeavy.peakCanonical < ethStandard.peakCanonical)
}

// MARK: - Food day (the ethanol channel drawn from logged alcohol)

private func foodDayInputs(_ body: PkBodyContext? = nil) -> FoodDayInputs {
    let entries = [
        GooseFoodEntry(id: "espresso", loggedAtEpochSec: bedtime - 8 * 3_600, name: "Coffee, espresso", grams: 60, kcal: 2,
                       proteinG: 0.1, carbsG: 0, fatG: 0),
        GooseFoodEntry(id: "beer", loggedAtEpochSec: bedtime - 3 * 3_600, name: "Craft beer", grams: 355, kcal: 150,
                       proteinG: 1.6, carbsG: 13, fatG: 0, alcoholG: 14),
    ]
    let midnight: Int64 = 1_772_928_000 // 2026-03-08 00:00 UTC
    guard let body else { return FoodDayInputs(dayIso: "2026-03-08", dayStartEpochSec: midnight, entries: entries) }
    return FoodDayInputs(dayIso: "2026-03-08", dayStartEpochSec: midnight, entries: entries, bodyContext: body)
}

@Test func foodDayWithNoBodyEqualsTheStandardBodyAndKeepsItsWireShape() throws {
    #expect(foodDayInputs().bodyContext == .standard)
    #expect(try sortedJSON(foodDayInputs(heavyMan)) == sortedJSON(foodDayInputs()))
    #expect(try jsonRoundTrip(foodDayInputs(heavyMan)).bodyContext == .standard)
    #expect(try jsonRoundTrip(foodDayInputs()) == foodDayInputs())
    let implicit = try FoodDaySnapshot.build(foodDayInputs())
    #expect(implicit == (try FoodDaySnapshot.build(foodDayInputs(.standard))))
    #expect(implicit == (try FoodDaySnapshot.build(jsonRoundTrip(foodDayInputs()))))
    #expect(Set(implicit.derived.map(\.compoundId)) == ["caffeine", "ethanol"])
}

@Test func aRealBodyMovesOnlyTheFoodDayEthanolChannel() throws {
    let standard = try FoodDaySnapshot.build(foodDayInputs())
    let heavy = try FoodDaySnapshot.build(foodDayInputs(heavyMan))
    #expect(standard.derived.first { $0.compoundId == "caffeine" } == heavy.derived.first { $0.compoundId == "caffeine" })
    #expect(standard.intakeKcalPerHour == heavy.intakeKcalPerHour && standard.totals == heavy.totals)
    let ethStandard = try #require(standard.derived.first { $0.compoundId == "ethanol" })
    let ethHeavy = try #require(heavy.derived.first { $0.compoundId == "ethanol" })
    // One 14 g drink: the peak is about 0.0304 g/dL for the standard body and 0.0224 for 92 kg male, read through the
    // 512-sample grid, so each can only come out at or below its exact value.
    let peakStandard = Double(ethStandard.canonicalSamples.values.max() ?? 0)
    let peakHeavy = Double(ethHeavy.canonicalSamples.values.max() ?? 0)
    #expect(peakHeavy < peakStandard)
    #expect(peakHeavy <= 14.0 / (10.0 * 92.0 * 0.68) + 1e-6 && peakStandard <= 14.0 / (10.0 * 75.0 * 0.615) + 1e-6)
}
