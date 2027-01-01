import Foundation
@testable import GooseBiohack
import Testing

// The Kotlin presentation helpers ported for the `biohack.steadyState`, `biohack.trialProtocolAdvice` and
// `biohack.spo2Deviation` operations, checked against Kotlin's own reference vectors where Kotlin has a test.

// MARK: - Ported presentation wrappers (Kotlin `PkPresentationCurves.kt`)

/// Inputs and expected values from Kotlin `PkReferenceVectorsTest` (weekly semaglutide, daily liraglutide).
@Test func steadyStateViewMatchesTheKotlinReferenceVectors() throws {
    let sema = try PkSteadyStateView.evaluate(doseCanonical: 0.5, bioavailability: 0.89, halfLifeHours: 168.0,
                                              timeToPeakHours: 48.0, intervalHours: 168.0)
    #expect(near(sema.accumulationRatio, 2.000000, 1e-5))
    #expect(near(sema.steadyStateTmaxHours, 35.5605, 1e-4))
    #expect(near(sema.steadyStateTroughCanonical, 0.477931, 1e-4))
    #expect(near(sema.steadyStatePeakCanonical, 0.768548, 1e-4))
    #expect(near(sema.hoursTo90Pct / 24.0, 23.3, 0.1))
    #expect(near(sema.hoursTo95Pct / 24.0, 30.3, 0.1))
    #expect(near(sema.hoursTo97Pct / 24.0, 35.4, 0.1))
    #expect(sema.currentFractionOfSteadyStatePeak == nil)

    let lira = try PkSteadyStateView.evaluate(doseCanonical: 1.8, bioavailability: 0.55, halfLifeHours: 13.0,
                                              timeToPeakHours: 10.0, intervalHours: 24.0)
    #expect(near(lira.accumulationRatio, 1.385296, 1e-5))
    #expect(near(lira.steadyStateTmaxHours, 7.3183, 1e-4))
    #expect(near(lira.steadyStateTroughCanonical, 0.532421, 1e-4))
    #expect(near(lira.steadyStatePeakCanonical, 0.928355, 1e-4))

    // The view is a straight delegate: the same answer as the engine, invariants included.
    #expect(try PkSteadyState.evaluateSteadyState(doseCanonical: 1.8, bioavailability: 0.55, halfLifeHours: 13.0,
                                                  timeToPeakHours: 10.0, intervalHours: 24.0) == lira)
    expectInvalid {
        _ = try PkSteadyStateView.evaluate(doseCanonical: 0, bioavailability: 0.55, halfLifeHours: 13.0,
                                           timeToPeakHours: 10.0, intervalHours: 24.0)
    }
}

/// Washout days from Kotlin `PkReferenceVectorsTest` (`adviseTrialProtocol`), through the Lab-screen wrapper.
@Test func trialProtocolAdviceMatchesTheKotlinReferenceVectors() throws {
    func advise(_ id: String) throws -> PkTrialAdvice {
        try PkTrialProtocolAdvice.advise(compoundId: id, customSpec: nil, overrideHalfLifeHours: nil, defaultWashoutDays: 7)
    }
    #expect(try advise("caffeine").recommendedWashoutDays == 2)
    #expect(try advise("liraglutide_sc").recommendedWashoutDays == 4)
    #expect(try advise("tirzepatide_sc").recommendedWashoutDays == 26)
    #expect(try advise("semaglutide_sc").recommendedWashoutDays == 37)
    let creatine = try advise("creatine")
    #expect(creatine.recommendedWashoutDays == 30)
    #expect(creatine.steadyStateRampDays == 28)
    #expect(creatine.isTissueStored)

    let unmapped = try PkTrialProtocolAdvice.advise(compoundId: "not_a_compound", customSpec: nil, overrideHalfLifeHours: nil,
                                                    defaultWashoutDays: 10)
    #expect(unmapped.recommendedWashoutDays == 10)
    #expect(unmapped.isNonKinetic && unmapped.exactWashoutHours == nil && unmapped.steadyStateRampDays == nil)
}

// MARK: - Spo2DeviationRule (Kotlin `GooseSeriesStats.kt`)

// No Kotlin test exists for `Spo2DeviationRule`; the expected values are worked from its source: median of the finite
// nights (mean of the middle two for an even count), `nil` below 5 nights, z = (median - value) / 0.75, else
// (96.5 - value) / 1.25.
@Test func spo2DeviationRuleUsesThePersonalMedianFromFiveNights() {
    #expect(Spo2DeviationRule.minimumNights == 5)
    #expect(Spo2DeviationRule.personalSigmaPct == 0.75)
    #expect(Spo2DeviationRule.populationSigmaPct == 1.25)
    #expect(Spo2DeviationRule.populationCentrePct == 96.5)

    let odd = Spo2DeviationRule.personalMedian([96, 97, 95, 98, 96])
    #expect(odd == 96.0)
    #expect(near(Spo2DeviationRule.zScore(94.0, personalMedian: odd), 2.0 / 0.75, 1e-12))
    #expect(Spo2DeviationRule.personalMedian([95, 96, 96, 97, 98, 99]) == 96.5)
    // Non-finite nights do not count towards the five.
    #expect(Spo2DeviationRule.personalMedian([96, 97, .nan, 95, 98]) == nil)
    #expect(Spo2DeviationRule.personalMedian([96, 97, .nan, 95, 98, 96]) == 96.0)
}

@Test func spo2DeviationRuleFallsBackToThePopulationBelowFiveNights() {
    let median = Spo2DeviationRule.personalMedian([96, 97, 95, 98])
    #expect(median == nil)
    #expect(Spo2DeviationRule.personalMedian([]) == nil)
    #expect(near(Spo2DeviationRule.zScore(94.0, personalMedian: median), 2.0, 1e-12))
    // Above the centre the z-score is negative: the rule measures how far *below* the reading is.
    #expect(near(Spo2DeviationRule.zScore(99.0, personalMedian: nil), -2.0, 1e-12))
}
