import Foundation

/// Swift port of `biohack-core` `PkSteadyStateView` (`PkPresentationCurves.kt`): the steady-state projection a
/// Substances overlay draws, named for the screen that asks. A straight delegate to `PkSteadyState`, as in Kotlin.
package enum PkSteadyStateView {
    package static func evaluate(doseCanonical: Double, bioavailability: Double, halfLifeHours: Double,
                                timeToPeakHours: Double, intervalHours: Double,
                                currentCentralCanonical: Double? = nil) throws -> SteadyStateSummary {
        try PkSteadyState.evaluateSteadyState(doseCanonical: doseCanonical, bioavailability: bioavailability,
                                              halfLifeHours: halfLifeHours, timeToPeakHours: timeToPeakHours,
                                              intervalHours: intervalHours, currentCentralCanonical: currentCentralCanonical)
    }
}

/// Swift port of `biohack-core` `PkTrialProtocolAdvice` (`PkPresentationCurves.kt`): the N-of-1 protocol advice the
/// Lab screen shows, named for the screen that asks. A straight delegate to `PkEngine.adviseTrialProtocol`, as in
/// Kotlin, where every argument is explicit (no defaults on the wrapper).
package enum PkTrialProtocolAdvice {
    package static func advise(compoundId: String, customSpec: PkCompoundSpec?, overrideHalfLifeHours: Double?,
                              defaultWashoutDays: Int) throws -> PkTrialAdvice {
        try PkEngine.adviseTrialProtocol(compoundId, customSpec: customSpec, overrideHalfLifeHours: overrideHalfLifeHours,
                                         defaultWashoutDays: defaultWashoutDays)
    }
}
