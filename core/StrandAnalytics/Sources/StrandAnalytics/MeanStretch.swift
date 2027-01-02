/// How many readings a mean, or a change between two means, rests on at least. A "30 day" mean of four days misleads. Every answer
/// that shows or compares such a mean asks this, says how many readings each side has, and has no number of its own.
///
/// | How it is measured | A mean needs | So |
/// | --- | --- | --- |
/// | By the strap, each night | Half of its stretch, never fewer than 4 days, and 14 are always enough | 4 of 7, 7 of 14, 14 of 30, 14 of 90 |
/// | By hand, when the wearer chooses: body weight, body fat, the waist | 2 readings on each side of a change | |
///
/// A number that is neither of the two lines is a case of its own, with the reason beside it. So this file has every number that
/// decides whether a mean shows.
///
/// The usual range is no such mean. It takes the last nights with a reading, however long ago (`usualRangeMinimum`).
public enum MeanStretch: Equatable, Sendable {
    case byStrap(days: Int)
    case byHand(days: Int)
    /// Aligned Nights, the dose nights of a compound. Three: below them no average and no effect shows (TRENDS-024).
    case doseNights
    /// Aligned Nights, one night before or after the dose, over those dose nights. Two: where a reading is missing the mean of the
    /// other two stands and says that it rests on two (TRENDS-026).
    case nightAroundDoses
    /// The weigh-ins of the last three weeks behind the weekly step of a diet plan (`DietAdjust.weekly`). Five, more than a change
    /// in weight needs, because the step is saved in the plan and changes what the wearer eats.
    case weeklyStep
    /// Those of them in the last week. Three, so that the step answers how the weight moves now. The others lie before it, as many
    /// as a side needs that is measured by hand (`readingsByHand`), so there is always something to compare with.
    case weeklyStepLastWeek
    /// The nights behind an AgeLess age, over half a year. Thirty, more than a mean of it needs, because an age is stated from them.
    case nightsBehindAge

    public static let week = MeanStretch.byStrap(days: 7)
    public static let month = MeanStretch.byStrap(days: 30)
    public static let quarter = MeanStretch.byStrap(days: 90)

    /// The second line: the fewest readings on each side of a change in what the wearer measures by hand.
    package static let readingsByHand = 2

    /// What the strap measures each night.
    public init(days: Int) { self = .byStrap(days: days) }

    /// The length of the stretch in days, with those that have no reading. 0 for nights that are not in a row.
    public var length: Int {
        switch self {
        case let .byStrap(days), let .byHand(days): days
        case .doseNights, .nightAroundDoses: 0
        case .weeklyStep: 21
        case .weeklyStepLastWeek: 7
        case .nightsBehindAge: 182
        }
    }

    public var daysNeeded: Int {
        switch self {
        case let .byStrap(days): min(14, max(4, (days + 1) / 2))
        case .byHand: Self.readingsByHand
        case .doseNights: 3
        case .nightAroundDoses: 2
        case .weeklyStep: 5
        case .weeklyStepLastWeek: 3
        case .nightsBehindAge: 30
        }
    }

    /// The readings of this stretch, or none when there are fewer than it needs: for a median or a spread, as `mean` for a mean.
    package func enough(_ readings: [Double]) -> [Double] { readings.count >= daysNeeded ? readings : [] }

    /// The mean of the readings of this stretch, nil when there are fewer than it needs.
    public func mean(_ readings: [Double]) -> Double? {
        readings.count >= daysNeeded ? readings.reduce(0, +) / Double(readings.count) : nil
    }
}
