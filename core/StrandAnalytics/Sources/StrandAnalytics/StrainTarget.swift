import Foundation

/// The strain that suits a day, from its Recovery, on the scale that a page shows: 0 to 21. The one rule for every page and reminder.
///
/// It rests on WHOOP's own words for the strain of a day (light under 10, moderate from 10, high from 14, all out from 18), one for each
/// colour of its Recovery. That is a convention and no measurement: nobody has shown that a body is better off inside it, and it knows
/// nothing of the wearer but the score. So it is a target and no limit, and without a score there is none.
public struct StrainTarget: Codable, Equatable, Sendable {
    public let low: Double
    public let high: Double

    /// `recovery` is the score, 0 to 100.
    public init(recovery: Double) {
        switch RecoveryScorer.band(Optional(recovery)) {
        case .green: (low, high) = (14, 18)
        case .yellow: (low, high) = (10, 14)
        case .red, .none: (low, high) = (0, 10)
        }
    }
}
