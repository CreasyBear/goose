import Foundation

/// A usual day's burn, shared by the iPhone and the Android core. The Energy page's ring fills to it, its history draws it as a
/// dashed line, Today's Energy card compares against it, and the iPhone's diet plan starts from it, so they cannot disagree.
///
/// It is the median of the measured days when there are as many as a mean needs (`MeanStretch`): 14 of the last 30. With fewer it is
/// what the formula gives for the wearer's body, and `basis` says so. It never stands on one day, or on days that were guessed.
/// Analysis migration required: no.
public struct EnergyUsualDay: Equatable, Sendable, Codable {
    public enum Basis: String, Sendable, Codable { case measured, formula }

    /// nil without enough measured days and without a formula for this body.
    public let kcal: Double?
    public let basis: Basis?
    /// The measured days there are, and how many the median needs.
    public let measuredDays: Int
    package let neededDays: Int

    /// `days` are the finished days of the last `windowDays`; `formulaKcal` is `EnergyPlanning.formulaTdee`.
    public init(days: [BurnDay], windowDays: Int, formulaKcal: Double?) {
        let measured = days.filter(\.countsAsMeasured).map(\.totalKcal).sorted(), middle = measured.count / 2
        measuredDays = measured.count
        neededDays = MeanStretch(days: windowDays).daysNeeded
        if measuredDays >= neededDays {
            kcal = measured.count.isMultiple(of: 2) ? (measured[middle - 1] + measured[middle]) / 2 : measured[middle]
            basis = .measured
        } else {
            kcal = formulaKcal
            basis = formulaKcal == nil ? nil : .formula
        }
    }
}
