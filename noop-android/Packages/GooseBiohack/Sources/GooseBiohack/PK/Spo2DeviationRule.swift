import Foundation
import StrandAnalytics

/// Swift port of `biohack-core` `Spo2DeviationRule` (`GooseSeriesStats.kt`): the overnight-SpO2 deviation rule, the
/// wearer's own trailing median and the z-score away from it, with the population fallback for a wearer who has not
/// worn the strap enough nights yet.
///
/// The constants are Kotlin's, unchanged. `nil` is still the honest median below `minimumNights`.
package enum Spo2DeviationRule {
    /// Nights of Health Connect SpO2 before a personal median means anything (`MINIMUM_NIGHTS`).
    package static let minimumNights = 5
    /// The personal spread, in percentage points, the z-score is measured in (`PERSONAL_SIGMA_PCT`).
    package static let personalSigmaPct = 0.75
    /// The population spread used while there is no personal median (`POPULATION_SIGMA_PCT`).
    package static let populationSigmaPct = 1.25
    /// The population centre used while there is no personal median (`POPULATION_CENTRE_PCT`).
    package static let populationCentrePct = 96.5

    /// The trailing personal median, or `nil` below `minimumNights` measured nights.
    package static func personalMedian(_ recentNights: [Double]) -> Double? {
        let admitted = Baselines.admitSequentialSamples(
            recentNights.map(Optional.init),
            minimumCount: minimumNights
        )
        guard admitted.missingReason == nil else { return nil }
        return median(admitted.values, minimumCount: minimumNights)
    }

    /// How far below the wearer's own median (or the population centre) tonight's reading is, in sigmas.
    package static func zScore(_ spo2Pct: Double, personalMedian: Double?) -> Double {
        if let personalMedian {
            return (personalMedian - spo2Pct) / personalSigmaPct
        }
        return (populationCentrePct - spo2Pct) / populationSigmaPct
    }

    /// Kotlin `GooseSeriesStats.median(values, minimumCount)`: the median of the finite values (the mean of the two
    /// middle ones for an even count); `nil` below `minimumCount` finite values or when there are none.
    static func median(_ values: [Double], minimumCount: Int = 1) -> Double? {
        let sorted = values.filter(\.isFinite).sorted()
        if sorted.count < minimumCount || sorted.isEmpty { return nil }
        let mid = sorted.count / 2
        return sorted.count % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2.0
    }
}
