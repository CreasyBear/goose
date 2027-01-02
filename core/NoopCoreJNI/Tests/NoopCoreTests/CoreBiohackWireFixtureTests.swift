import Foundation
import GooseAppState
import GooseBiohack
@testable import NoopCore
import XCTest

/// The Swift half of the shared wire fixtures for the PK operations spec §2 adds (and `biohack.reconstituteVial`, which
/// the core always had and the Android bridge never did). For each operation there are two files under `Fixtures/`:
/// `pk-<op>-args.json`, which this test decodes into the operation's argument struct and the Android bridge *writes*
/// (`CoreBiohackPkWireTest`), and `pk-<op>-response.json`, which this test produces from a response value and the
/// Android bridge *reads*. A key one side spells differently, or gives a different type, parts the two tests instead of
/// becoming a silent zero on a screen.
final class CoreBiohackWireFixtureTests: XCTestCase {

    private func fixture(_ name: String) throws -> Data {
        let url = try XCTUnwrap(Bundle.module.url(forResource: name, withExtension: "json", subdirectory: "Fixtures"),
                                "missing fixture \(name).json")
        return try Data(contentsOf: url)
    }

    private func object(_ data: Data) throws -> NSDictionary {
        try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? NSDictionary)
    }

    private func args<T: Decodable>(_ name: String, _ type: T.Type) throws -> T {
        try JSONDecoder().decode(T.self, from: try fixture(name))
    }

    /// The operation's own encoder (`CoreGoose.encoder`, which omits a nil optional) against the fixture.
    private func assertEncodes<T: Encodable>(_ value: T, _ name: String, file: StaticString = #filePath, line: UInt = #line) throws {
        let produced = try object(try CoreGoose.encoder.encode(value))
        XCTAssertEqual(produced, try object(try fixture(name)), name, file: file, line: line)
    }

    // MARK: biohack.caffeineAtBedtime

    func testCaffeineAtBedtimeWireMatchesTheSharedFixtures() throws {
        let input = try args("pk-caffeineAtBedtime-args", CoreBiohack.CaffeineAtBedtimeArgs.self)
        XCTAssertEqual(input.dbPath, "/data/goose_biohack.sqlite")
        XCTAssertEqual(input.zone?.offsetSec, 28_800)
        XCTAssertEqual(input.nowEpochSec, 1_772_911_800)
        XCTAssertEqual(input.bedtimeEpochSec, 1_772_895_600)
        XCTAssertEqual(input.mealEpochsSec ?? [], [1_772_907_300])
        XCTAssertEqual(input.overrideHalfLifeHours, 6.0)
        XCTAssertEqual(input.extraDoses?.count, 1)
        XCTAssertEqual(input.extraDoses?.first?.compoundId, "caffeine")
        XCTAssertEqual(input.extraDoses?.first?.amount, 100.0)
        XCTAssertEqual(input.extraDoses?.first?.unit, .mg)
        XCTAssertEqual(input.extraDoses?.first?.takenAtEpochSec, 1_772_827_500)
        XCTAssertEqual(input.extraDoses?.first?.fedState, .auto)

        try assertEncodes(CoreBiohack.CaffeineAtBedtimeResponse(
            residualMgAtBedtime: 9.359646560694186,
            totalDailyMg: 100.0,
            riskTier: CaffeineRiskTier.low.rawValue,
            hoursSinceLastDose: 18.916666666666668,
            summary: "9 mg residual at bedtime · below sleep-architecture threshold",
            depotMgAtBedtime: 0.25,
            totalBodyMgAtBedtime: 9.609646560694186,
            clearBelowCautionEpochSec: 1_772_847_735,
            hasUnknownDose: false,
            provenanceTier: PkProvenanceTier.peerReviewedClinical.rawValue,
            todayDoseCount: 1,
            dosesLeftOut: nil
        ), "pk-caffeineAtBedtime-response")

        // The only dose cannot be used: an amount nobody knows is absent, and it is no 0.
        let iu = try PkDoseInput(id: "iu", compoundId: "caffeine", quantity: DoseQuantity(100, .iu), takenAtEpochSec: 1_772_827_500)
        try assertEncodes(CoreBiohack.CaffeineAtBedtimeResponse(
            residualMgAtBedtime: nil,
            totalDailyMg: nil,
            riskTier: nil,
            hoursSinceLastDose: 8.75,
            summary: "1 dose left out, not in mg",
            depotMgAtBedtime: nil,
            totalBodyMgAtBedtime: nil,
            clearBelowCautionEpochSec: nil,
            hasUnknownDose: false,
            provenanceTier: PkProvenanceTier.peerReviewedClinical.rawValue,
            todayDoseCount: 1,
            dosesLeftOut: PkCompoundCatalog.caffeine.usable([iu]).leftOut
        ), "pk-caffeineAtBedtime-leftout-response")
    }

    // MARK: biohack.caffeineOnBoard

    func testCaffeineOnBoardWireMatchesTheSharedFixtures() throws {
        let input = try args("pk-caffeineOnBoard-args", CoreBiohack.CaffeineOnBoardArgs.self)
        XCTAssertEqual(input.nowEpochSec, 1_772_911_800)
        XCTAssertEqual(input.atEpochSec, 1_772_911_800)
        XCTAssertEqual(input.mealEpochsSec ?? [], [1_772_907_300])

        try assertEncodes(CoreBiohack.CaffeineOnBoardResponse(
            activeMg: 5.308382148559553, specId: "caffeine", halfLifeHours: 5.5
        ), "pk-caffeineOnBoard-response")
    }

    // MARK: biohack.mealTiming

    func testMealTimingWireMatchesTheSharedFixtures() throws {
        let input = try args("pk-mealTiming-args", CoreBiohack.MealTimingArgs.self)
        XCTAssertEqual(input.dayIso, "2026-03-07")
        XCTAssertEqual(input.bedtimeEpochSec, 1_772_895_600)
        XCTAssertEqual(input.rhrNadirOffsetHours, 3.5)
        XCTAssertEqual(input.foodLogLastMealEpochSec, 1_772_884_800)
        XCTAssertEqual(input.manualOverrideEpochSec, 1_772_881_200)

        try assertEncodes(CoreBiohack.MealTimingResponse(
            lastMealEpochSec: 1_772_881_200,
            source: MealTimingSource.manualOverride.rawValue,
            assessment: CoreBiohack.MealTimingResponse.AssessmentWire(
                lastMealToBedtimeHours: 4.0,
                classification: MealTimingClass.optimalFasted.rawValue,
                countsAsConfounder: false,
                rhrNadirOffsetHours: 3.5,
                nadirDelayed: false,
                summary: "Last meal 4.0 h before bed"
            )
        ), "pk-mealTiming-response")
    }

    // MARK: biohack.dosePreview

    func testDosePreviewWireMatchesTheSharedFixtures() throws {
        let input = try args("pk-dosePreview-args", CoreBiohack.DosePreviewArgs.self)
        XCTAssertEqual(input.draft.compoundId, "caffeine")
        XCTAssertEqual(input.draft.amount, 100.0)
        XCTAssertEqual(input.draft.route, .oral)
        XCTAssertEqual(input.draft.formulation, .immediateRelease)
        // The one key of this op that nothing else exercises: `mealsForDoseWindow` unions it with the logged meals, and
        // a Swift rename would silently drop the caller's meals instead of failing.
        XCTAssertEqual(input.mealEpochsSec ?? [], [1_772_820_000])
        XCTAssertEqual(input.bedtimeEpochSec, 1_772_895_600)
        XCTAssertEqual(input.displayUnit, .mg)
        XCTAssertEqual(input.steps, 48)
        XCTAssertEqual(input.bodyWeightKg, 92.0)
        XCTAssertEqual(input.bodySex, "male")

        try assertEncodes(CoreBiohack.DosePreviewResponse(
            compoundId: "caffeine",
            startEpochSec: 1_772_827_500,
            horizonSec: 43_200,
            bedtimeEpochSec: 1_772_895_600,
            displayUnit: .mg,
            isKinetic: true,
            baseline: [0.0, 0.0, 0.0],
            projected: [0.0, 90.07114, 78.90992],
            bedtimeFraction: 0.6666666666666666,
            bedtimeBaselineDisplay: 0.0,
            bedtimeTotalDisplay: 37.04746,
            bedtimeDeltaDisplay: 37.04746,
            bedtimeTotalCanonicalMg: 37.04746,
            peakCanonical: 90.07114,
            displayUnitLabel: "mg",
            clearBelowEpochSec: 1_772_847_735
        ), "pk-dosePreview-response")
    }

    // MARK: biohack.steadyState

    func testSteadyStateWireMatchesTheSharedFixtures() throws {
        let input = try args("pk-steadyState-args", CoreBiohack.SteadyStateArgs.self)
        XCTAssertEqual(input.compoundId, "semaglutide")
        XCTAssertEqual(input.doseCanonical, 0.25)
        XCTAssertEqual(input.bioavailability, 0.89)
        XCTAssertEqual(input.halfLifeHours, 165.0)
        XCTAssertEqual(input.timeToPeakHours, 36.0)
        XCTAssertEqual(input.intervalHours, 168.0)
        XCTAssertEqual(input.currentCentralCanonical, 0.3)

        try assertEncodes(CoreBiohack.SteadyStateResponse(
            compoundId: "semaglutide",
            intervalHours: 168.0,
            accumulationRatio: 2.0,
            steadyStateTmaxHours: 36.0,
            steadyStateTroughCanonical: 0.2225,
            steadyStatePeakCanonical: 0.445,
            hoursTo90Pct: 548.0,
            hoursTo95Pct: 713.0,
            hoursTo97Pct: 835.0,
            exactWashoutHoursTo3Pct: 835.0,
            currentFractionOfSteadyStatePeak: 0.6741573033707865
        ), "pk-steadyState-response")
    }

    // MARK: biohack.trialProtocolAdvice

    func testTrialProtocolAdviceWireMatchesTheSharedFixtures() throws {
        let input = try args("pk-trialProtocolAdvice-args", CoreBiohack.TrialProtocolAdviceArgs.self)
        XCTAssertEqual(input.compoundId, "semaglutide")
        XCTAssertEqual(input.overrideHalfLifeHours, 165.0)
        XCTAssertEqual(input.defaultWashoutDays, 7)
        // A catalog compound travels as its id; the optional `customSpec` is absent and decodes as nil.
        XCTAssertNil(input.customSpec)

        try assertEncodes(CoreBiohack.TrialProtocolAdviceResponse(
            compoundId: "semaglutide",
            recommendedWashoutDays: 26,
            exactWashoutHours: 835.0,
            steadyStateRampDays: 30,
            isTissueStored: false,
            isNonKinetic: false,
            rationale: "Washout 26 d (5 half-lives)"
        ), "pk-trialProtocolAdvice-response")
    }

    // MARK: biohack.regimeShifts

    func testRegimeShiftsWireMatchesTheSharedFixtures() throws {
        let input = try args("pk-regimeShifts-args", CoreBiohack.RegimeShiftsArgs.self)
        XCTAssertEqual(input.values.count, 15)
        XCTAssertTrue(input.values[7] == nil, "the missing day stays a hole")
        XCTAssertEqual(input.values[0], 50.0)
        XCTAssertEqual(input.minSegmentLength, 7)
        XCTAssertEqual(input.maxShifts, 1)

        try assertEncodes(CoreBiohack.RegimeShiftsResponse(
            segments: [
                CoreBiohack.RegimeShiftsResponse.SegmentWire(
                    start: 0, end: 7, firstDayIndex: 0, lastDayIndex: 6, mean: 50.0, stdDev: 0.5),
                CoreBiohack.RegimeShiftsResponse.SegmentWire(
                    start: 7, end: 14, firstDayIndex: 8, lastDayIndex: 14, mean: 60.0, stdDev: 0.5),
            ],
            shifts: [
                CoreBiohack.RegimeShiftsResponse.ShiftWire(
                    dayIndex: 8, preMean: 50.0, postMean: 60.0, delta: 10.0, pooledSd: 0.5, snr: 20.0),
            ]
        ), "pk-regimeShifts-response")
    }

    // MARK: biohack.spo2Deviation

    func testSpo2DeviationWireMatchesTheSharedFixtures() throws {
        let input = try args("pk-spo2Deviation-args", CoreBiohack.Spo2DeviationArgs.self)
        XCTAssertEqual(input.recentPct ?? [], [96.0, 95.5, 96.5, 96.0, 97.0])
        XCTAssertEqual(input.valuePct, 94.5)

        try assertEncodes(CoreBiohack.Spo2DeviationResponse(personalMedian: 96.0, zScore: -2.0),
                          "pk-spo2Deviation-response")
    }

    // MARK: biohack.reconstituteVial

    func testReconstituteVialWireMatchesTheSharedFixtures() throws {
        let input = try args("pk-reconstituteVial-args", CoreBiohack.ReconstituteVialArgs.self)
        XCTAssertEqual(input.compoundId, "semaglutide")
        XCTAssertEqual(input.label, "Vial A")
        XCTAssertEqual(input.vialMg, 5.0)
        XCTAssertEqual(input.diluentMl, 2.0)
        XCTAssertEqual(input.targetDoseAmount, 0.25)
        XCTAssertEqual(input.targetDoseUnit, .mg)
        XCTAssertEqual(input.lowThresholdDoses, 3)
        XCTAssertEqual(input.shelfLifeDays, 28)
        XCTAssertEqual(input.route, .subcutaneous)
        XCTAssertEqual(input.formulation, .immediateRelease)
        XCTAssertEqual(input.reconstitutedAtEpochSec, 1_772_880_000)
        XCTAssertEqual(input.deactivatePreviousLots, true)

        try assertEncodes(CoreBiohack.ReconstituteVialResponse(
            presetId: "preset-1",
            lotId: "lot-1",
            compoundId: "semaglutide",
            label: "Vial A",
            concentrationMgPerMl: 2.5,
            drawMl: 0.1,
            u100SyringeUnits: 10.0,
            wholeDosesPerVial: 20,
            remainingAmountMg: 5.0,
            expiresAtEpochSec: 1_775_299_200
        ), "pk-reconstituteVial-response")
    }

    // MARK: goose.substancesCore

    /// Sample Mode has no dose file for `biohack.snapshot24h` to open, so `goose.substancesCore` is its engine and
    /// takes the doses as arguments — and with them the wearer's own compounds and half-life overrides, which the
    /// store-opening op reads for itself. Android writes `customCompounds` from its store in the catalogue shape both
    /// sides ship (`BiohackJsonCodec.encodeCustomCompound`); this is that shape decoded as the `PkCompoundSpec` the op
    /// resolves a dose against.
    func testSubstancesCoreArgsCarryTheWearersOwnCompoundsAndOverrides() throws {
        let input = try args("pk-substancesCore-args", SubstancesInputs.self)
        XCTAssertEqual(input.zone.offsetSec, 28_800)
        XCTAssertEqual(input.riverStartEpochSec, 1_772_827_200)
        XCTAssertEqual(input.riverEndEpochSec, 1_772_913_600)
        XCTAssertEqual(input.nowEpochSec, 1_772_911_800)
        XCTAssertEqual(input.bedtimeEpochSec, 1_772_895_600)
        XCTAssertEqual(input.doses.count, 1)
        XCTAssertEqual(input.mealEpochsSec, [1_772_907_300])
        XCTAssertEqual(input.forecastDays, 7)

        let custom = try XCTUnwrap(input.customCompounds.first)
        XCTAssertEqual(custom.id, "my_nootropic")
        XCTAssertEqual(custom.name, "My Nootropic")
        XCTAssertEqual(custom.category, .custom)
        XCTAssertEqual(custom.unitFamily, .mass)
        XCTAssertEqual(custom.defaultDose.amount, 200.0)
        XCTAssertEqual(custom.defaultDose.unit, .mg)
        XCTAssertEqual(custom.halfLifeHours, 4.0)
        XCTAssertEqual(custom.provenance.sourceTier, .userCustom)
        // Which is the point of the key: without it the op resolves a dose of this compound to nothing.
        XCTAssertEqual(GoosePkSampling.resolveSpec("my_nootropic", customCompounds: input.customCompounds)?.id, "my_nootropic")

        XCTAssertEqual(input.compoundOverrides.first?.compoundId, "caffeine")
        XCTAssertEqual(input.compoundOverrides.first?.overrideHalfLifeHours, 6.0)
        XCTAssertEqual(input.compoundOverrides.first?.note, "Slow metaboliser")
    }

    // MARK: biohack.snapshot24h

    /// The part of the answer Android's hand-written `JSONObject` decoder reads for the Doses deck. Beyond the id and
    /// the level the deck needs three keys — the unit it prints, the wearer's own half-life and what the engine says
    /// is left an hour out — and the lenient decoder turns a misspelt one into a zero on the screen rather than a
    /// failure, so both halves of the fixture spell them here.
    private struct Snapshot24hAnswer: Decodable {
        let sampleCount: Int
        let rivers: [SubstancesSnapshot.River]
        let onBoard: [SubstancesSnapshot.OnBoard]
        let onBoardMassTotalMg: Double
    }

    func testSnapshot24hAnswerCarriesTheUnitLabelTheHalfLifeAndTheHourFraction() throws {
        let answer = try args("pk-snapshot24h-response", Snapshot24hAnswer.self)
        XCTAssertEqual(answer.sampleCount, 2)
        XCTAssertEqual(answer.onBoardMassTotalMg, 21.0)

        let river = try XCTUnwrap(answer.rivers.first)
        XCTAssertEqual(river.compoundId, "caffeine")
        XCTAssertEqual(river.slot, 3)
        XCTAssertEqual(river.displayUnitLabel, "mg")
        XCTAssertEqual(river.peakCanonical, 96.25)
        XCTAssertEqual(river.centralSamples.values, [40.0, 20.0])
        XCTAssertEqual(river.totalSamples.values, [41.0, 21.0])

        let onBoard = try XCTUnwrap(answer.onBoard.first)
        XCTAssertEqual(onBoard.compoundId, "caffeine")
        XCTAssertEqual(onBoard.displayUnitLabel, "mg")
        XCTAssertEqual(onBoard.activeNowCanonical, 20.0)
        XCTAssertEqual(onBoard.clearBelowEpochSec, 1_772_931_600)
        XCTAssertEqual(onBoard.halfLifeHours, 5.5)
        XCTAssertEqual(try XCTUnwrap(onBoard.fractionRemainingInOneHour), 0.8815892, accuracy: 1e-7)
    }
}
