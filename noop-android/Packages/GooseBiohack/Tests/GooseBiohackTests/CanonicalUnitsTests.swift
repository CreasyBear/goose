import Foundation
import GooseBiohack
import Testing

@Test func doseUnitsConvertToCanonicalFamilies() throws {
    let tenGrams = try #require(Milligrams(10_000))
    let tenMilligrams = try #require(Milligrams(10))
    let quarterMilligram = try #require(Milligrams(0.25))
    let volume = try #require(Milliliters(3))
    let units = try #require(InternationalUnits(400))
    #expect(CanonicalDoseAmount(amount: 10, unit: .g) == .milligrams(tenGrams))
    #expect(CanonicalDoseAmount(amount: 10, unit: .mg) == .milligrams(tenMilligrams))
    #expect(CanonicalDoseAmount(amount: 10, unit: .g) != .milligrams(tenMilligrams))
    #expect(CanonicalDoseAmount(amount: 250, unit: .mcg) == .milligrams(quarterMilligram))
    #expect(CanonicalDoseAmount(amount: 3, unit: .ml) == .milliliters(volume))
    #expect(CanonicalDoseAmount(amount: 400, unit: .iu) == .internationalUnits(units))
}

@Test func ethanolThresholdIsTenGramsNotTenMilligrams() throws {
    let threshold = CanonicalUnits.ethanolConfounderThreshold
    let below = try #require(Milligrams(9_999))
    let at = try #require(Milligrams(10_000))
    #expect(below < threshold)
    #expect(at >= threshold)
    #expect(at == threshold)
}

@Test func canonicalAmountsRejectInvalidScalarsAndConversionOverflow() {
    for invalid in [Double.nan, .infinity, -.infinity, -1] {
        for unit in DoseUnit.allCases {
            #expect(CanonicalDoseAmount(amount: invalid, unit: unit) == nil)
        }
        #expect(Milligrams(invalid) == nil)
        #expect(Milliliters(invalid) == nil)
        #expect(InternationalUnits(invalid) == nil)
        #expect(Milliseconds(invalid) == nil)
        #expect(BeatsPerMinute(invalid) == nil)
        #expect(CanonicalDoseAmount(activity: invalid) == nil)
        #expect(Percentage(invalid) == nil)
    }
    #expect(CanonicalDoseAmount(amount: -.leastNonzeroMagnitude, unit: .mcg) == nil)
    #expect(CanonicalDoseAmount(amount: .greatestFiniteMagnitude, unit: .g) == nil)
    #expect(CanonicalDoseAmount(amount: 0, unit: .g) != nil)
    #expect(Percentage(100.0001) == nil)
    #expect(Percentage(0)?.value == 0)
    #expect(Percentage(100)?.value == 100)
}

@Test func canonicalUnitsValidateDecodedValues() throws {
    let encoder = JSONEncoder()
    let decoder = JSONDecoder()
    let dose = try #require(CanonicalDoseAmount(amount: 250, unit: .mcg))
    let activity = try #require(CanonicalDoseAmount(activity: 2))
    #expect(try decoder.decode(CanonicalDoseAmount.self, from: encoder.encode(dose)) == dose)
    #expect(try decoder.decode(CanonicalDoseAmount.self, from: encoder.encode(activity)) == activity)
    #expect(throws: DecodingError.self) { try decoder.decode(Milligrams.self, from: Data("-1".utf8)) }
    #expect(throws: DecodingError.self) { try decoder.decode(Percentage.self, from: Data("101".utf8)) }
    #expect(throws: DecodingError.self) {
        try decoder.decode(CanonicalDoseAmount.self, from: Data(#"{"unit":"activity","value":-1}"#.utf8))
    }
    #expect(throws: EncodingError.self) { try encoder.encode(CanonicalDoseAmount.activity(-1)) }
}

@Test func cleanWashoutUsesCivilDayDistanceAndStopsAtAnInvalidWireKey() throws {
    var trial = try Nof1ProtocolEngine.createFrozenTrial(
        trialId: "T-1", hypothesisId: "H-1", hypothesisStatement: "Test", competingHypothesis: "H0",
        compound: "Test compound", doseMg: 100, timingRule: "Pre-bed", primaryMetric: .hrvMs,
        expectedDirection: .increase, washoutDays: 2, frozenAtEpochSec: 1)
    trial.state = .washout
    for date in ["2024-03-01", "2024-02-27", "2024-02-29"] {
        trial = try Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(date: date, metricValue: 50, doseTaken: false))
    }
    #expect(trial.consecutiveCleanWashoutDays == 2)
    #expect(try Nof1ProtocolEngine.enterVerdictAudit(trial, nowSec: 2).state == .verdictAudit)
    trial = try Nof1ProtocolEngine.recordObservation(trial, DailyTrialObservation(date: "2024-04-31", metricValue: 50, doseTaken: false))
    #expect(trial.consecutiveCleanWashoutDays == 0)
    #expect(throws: KotlinIllegalState.self) { try Nof1ProtocolEngine.enterVerdictAudit(trial, nowSec: 2) }
}
