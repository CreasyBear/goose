import Foundation
import GooseBiohack
import StrandAnalytics
import StrandCore

/// The last 30 days of one measurement against the 90 days before them: the one answer for the page of 30 days against 90.
///
/// The 30 are not among the 90, so no day stands on both sides. A day that is not over is on neither, and neither is a rest or
/// sick day. A side that rests on fewer than `needed` days has no average, and then there is no change.
///
/// The sheet of 7-day changes asks the same of the last 7 days against the 30 before them (`recent: .week, earlier: .month`).
public struct MonthChange: Codable, Equatable, Sendable {
    public static let recentDays = MeanStretch.month.length, earlierDays = MeanStretch.quarter.length
    /// The fewest days either average rests on: the stricter of the two stretches, so that a page has one number to name.
    public static let needed = max(MeanStretch.month.daysNeeded, MeanStretch.quarter.daysNeeded)
    /// What the pages of the two phones show.
    public static let metrics: [CoreRead.Metric] = [.charge, .sleepMinutes, .hrv, .restingHr, .spo2, .respRate, .skinTemp]
    /// What the sheet of 7-day changes shows.
    public static let weekMetrics: [CoreRead.Metric] = [.charge, .sleepMinutes, .hrv, .restingHr, .spo2]

    public struct Side: Codable, Equatable, Sendable {
        /// nil when it would rest on fewer than `needed` days.
        public let mean: Double?
        /// The days with a value that counts.
        public let days: Int
        /// The fewest that a mean over this stretch rests on (`MeanStretch`).
        public let needed: Int
        /// The rest and sick days of this stretch (`CoreRead.daysLeftOut`), so that a page can say why days are missing.
        public let leftOut: Int
    }

    public let recent: Side
    public let earlier: Side
    /// `recent` less `earlier`, nil when one of them has no average.
    public let change: Double?

    /// From one value a day. `day` is the last of the recent days. nil when it is no day.
    public static func over(_ values: [(day: String, value: Double?)], through day: String, leavingOut: Set<String>,
                            recent: MeanStretch = .month, earlier: MeanStretch = .quarter) -> MonthChange? {
        guard let last = PkLocalDate(iso: day) else { return nil }
        let byDay = Dictionary(values.map { ($0.day, $0.value) }, uniquingKeysWith: { _, later in later })
        /// The stretch that ends `back` days before `day`.
        func side(_ stretch: MeanStretch, back: Int) -> Side {
            let days = (back..<back + stretch.length).map { last.plusDays(-Int64($0)).description }
            let counted = days.filter { !leavingOut.contains($0) }
            let stats = GooseBaselineStats.over(counted.map { byDay[$0].flatMap { $0 } })
            let needed = stretch.daysNeeded
            return Side(mean: stats.count >= needed ? stats.mean : nil, days: stats.count, needed: needed,
                        leftOut: days.count - counted.count)
        }
        let now = side(recent, back: 0), before = side(earlier, back: recent.length)
        return MonthChange(recent: now, earlier: before, change: now.mean.flatMap { mean in before.mean.map { mean - $0 } })
    }

    /// Every one of `metrics` from the wearer's own store, `day` being the last of the recent days. Throws when a value or the rest
    /// and sick days could not be read: there is no number then, and the page says "Not loaded".
    public static func read(_ metrics: [CoreRead.Metric] = MonthChange.metrics, through day: String, recent: MeanStretch = .month,
                            earlier: MeanStretch = .quarter, reader: StoreReader) async throws -> [CoreRead.Metric: MonthChange] {
        guard let last = PkLocalDate(iso: day) else { throw GooseSnapshotError.invalid("day") }
        let from = last.plusDays(Int64(1 - recent.length - earlier.length)).description
        let leftOut = try await CoreRead.daysLeftOut(from: from, to: day, reader: reader)
        var changes: [CoreRead.Metric: MonthChange] = [:]
        for metric in metrics {
            let points = try await CoreRead.seriesChecked(metric, from: from, to: day, reader: reader).filter { !$0.isOpen }
            changes[metric] = over(metric.comparable(points), through: day, leavingOut: leftOut, recent: recent, earlier: earlier)
        }
        return changes
    }
}

extension CoreRead.Metric {
    /// One value a day, of one kind. An import holds the temperature of the skin, the strap how far it is from usual, and an
    /// average of both says nothing. The kind of the newest one stays.
    func comparable(_ points: [CoreRead.Point]) -> [(day: String, value: Double?)] {
        let values: [Double?] = points.map { $0.value }
        guard self == .skinTemp, let newest = points.last?.value else { return zip(points, values).map { ($0.day, $1) } }
        return zip(points, VitalBands.skinTempHistory(matching: newest, in: values)).map { ($0.day, $1) }
    }
}
