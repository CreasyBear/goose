import Foundation

/// A day of the app: 04:00 to 04:00 on the clock on the wall. Every record of the app stands on one. A moment belongs to the day
/// which that clock showed there, less four hours, and nothing else decides it.
///
/// ```
/// CONTRACT
///   Always:   a moment is on one day and never on two, also on a journey and when the clocks change.
///   ranges:   holds the moments of the day and no other, oldest first. One stretch, as a rule. Two when the clock went back over
///             04:00 on a journey, and none when the date line took the day away.
///   moment:   a time before 04:00 is on the morning after the day's date, so it is inside the day.
/// ```
public struct GooseDay: Hashable, Comparable, Codable, Sendable {
    /// When a day begins, in seconds after midnight. Derived from the canonical `LogicalDay.defaultRolloverHour`.
    public static let startsAt = LogicalDay.defaultRolloverHour * 3_600
    private static let widestOffset = ZoneRules.widestOffset

    private static let unix = CivilDate(iso: "1970-01-01")!
    private static let oldest = CivilDate(iso: "0001-01-01")!, newest = CivilDate(iso: "9998-12-31")!

    /// The date on which it begins.
    public let date: CivilDate

    /// Nil for a date that has no day before or after it.
    public init?(_ date: CivilDate) {
        guard Self.oldest <= date, date <= Self.newest else { return nil }
        self.date = date
    }

    public init?(iso: String) {
        guard let date = CivilDate(iso: iso) else { return nil }
        self.init(date)
    }

    /// `offset` is how far the clock was from UTC at `moment`, where it happened: a dose has its own, everything else asks
    /// `ZoneHistory`. A moment outside the years 1 to 9998 is no record's, and is taken for the nearest one inside.
    public init(of moment: Int, offset: Int) {
        let real = Self.oldest.utcMidnightEpochSeconds + 86_400..<Self.newest.utcMidnightEpochSeconds
        let clock = min(max(moment, real.lowerBound), real.upperBound) + min(max(offset, -Self.widestOffset), Self.widestOffset)
        let second = clock - Self.startsAt
        date = Self.unix.addingDays((second < 0 ? second - 86_399 : second) / 86_400)!
    }

    public init(of moment: Int, in places: ZoneHistory) { self.init(of: moment, offset: places.offset(at: moment)) }

    public var iso: String { date.iso }

    /// The night that answers what was done on this day: the first one after it.
    public var night: WakeNight { WakeNight(wakeDate: date.addingDays(1)!)! }

    public func ranges(in places: ZoneHistory) -> [Range<Int>] { ranges(of: places.pieces(of: reach)) }

    /// When it begins, as if the clock on the wall showed UTC.
    private var opens: Int { date.utcMidnightEpochSeconds + Self.startsAt }
    /// All the time in which some clock on earth shows this day.
    private var reach: Range<Int> { opens - Self.widestOffset..<opens + 86_400 + Self.widestOffset }

    private func ranges(of pieces: [(span: Range<Int>, offset: Int)]) -> [Range<Int>] {
        var ranges: [Range<Int>] = []
        for piece in pieces {
            let from = max(piece.span.lowerBound, opens - piece.offset), to = min(piece.span.upperBound, opens + 86_400 - piece.offset)
            guard from < to else { continue }
            if let last = ranges.last, last.upperBound == from {
                ranges[ranges.count - 1] = last.lowerBound..<to
            } else {
                ranges.append(from..<to)
            }
        }
        return ranges
    }

    /// The moment at which the clock showed a time of this day. `second` is counted from midnight.
    public func moment(clock second: Int, in places: ZoneHistory) -> ClockMoment {
        let time = ((second % 86_400) + 86_400) % 86_400
        let clock = date.utcMidnightEpochSeconds + time + (time < Self.startsAt ? 86_400 : 0)
        let pieces = places.pieces(of: clock - Self.widestOffset..<clock + Self.widestOffset + 1)
        let found = pieces.compactMap { $0.span.contains(clock - $0.offset) ? clock - $0.offset : nil }
        if let first = found.first { return found.count == 1 ? .once(first) : .twice(first, found[1]) }
        // The clock jumped over it: the first moment at which it showed a later time.
        let jump = pieces.first { $0.span.lowerBound + $0.offset > clock }?.span.lowerBound
        return .never(jumpedAt: jump ?? clock - places.offset(at: clock))
    }

    public static func < (lhs: Self, rhs: Self) -> Bool { lhs.date < rhs.date }

    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        guard let day = Self(try container.decode(CivilDate.self)) else {
            throw DecodingError.dataCorruptedError(in: container, debugDescription: "Expected a day with one before and one after it")
        }
        self = day
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(date)
    }
}

// MARK: - Where the wearer was

/// The day of a reading, a workout or a figure, by the clock where the wearer was then (`HostTimeZone`). Whatever is counted by the day
/// asks here, for the day of a moment and for the moments of a day, so nothing counts on two days and nothing on none.
extension GooseDay {
    public init(of moment: Int) { self.init(of: moment, offset: HostTimeZone.offsetSec(forEpoch: moment)) }

    public init(of moment: Date) { self.init(of: Int(floor(moment.timeIntervalSince1970))) }

    public var ranges: [Range<Int>] { ranges(of: HostTimeZone.pieces(of: reach)) }

    /// What of the day is over at `now`, with the reading of this second. Empty before the day begins.
    public func ranges(until now: Int) -> [Range<Int>] {
        ranges.compactMap { $0.lowerBound <= now ? $0.lowerBound..<min($0.upperBound, now + 1) : nil }
    }

    /// From its first moment to its last, for whoever reads one span. Nil for a day that the date line took away.
    public var span: Range<Int>? {
        let ranges = self.ranges
        guard let first = ranges.first, let last = ranges.last else { return nil }
        return first.lowerBound..<last.upperBound
    }

    /// The hour that the clock on the wall showed, 0 to 23.
    public static func clockHour(of moment: Int) -> Int {
        let second = (moment + HostTimeZone.offsetSec(forEpoch: moment)) % 86_400
        return (second < 0 ? second + 86_400 : second) / 3_600
    }

    /// Which hour of the day it is when the clock shows `clockHour`: 0 is the one from 04:00 to 05:00, and 23 the one before 04:00.
    public static func hour(clockHour: Int) -> Int { (clockHour - startsAt / 3_600 + 24) % 24 }

    /// `rows` without those of another day, for whoever read the whole `span`. On a journey an hour of tomorrow can lie in the middle.
    public func only<Row>(_ rows: [Row], at moment: (Row) -> Int) -> [Row] {
        let ranges = self.ranges
        return ranges.count == 1 ? rows : rows.filter { row in ranges.contains { $0.contains(moment(row)) } }
    }

    /// The day `count` dates later.
    public func adding(_ count: Int) -> GooseDay? { date.addingDays(count).flatMap { GooseDay($0) } }

    /// Every day from `first` to `last`, both included.
    public static func days(from first: GooseDay, to last: GooseDay) -> [GooseDay] {
        first <= last ? (0...first.date.days(to: last.date)).compactMap { first.adding($0) } : []
    }
}

/// What became of a time that somebody picked on a day.
public enum ClockMoment: Equatable, Sendable {
    case once(Int)
    /// The clock went back over it, so it showed it twice. Only the user knows which one is meant.
    case twice(Int, Int)
    /// The clock jumped over it at that moment.
    case never(jumpedAt: Int)
}

/// The day it is now, and the nights a page speaks of. Made once from one `now`, so no two words on a page can be of two days.
public struct Today: Equatable, Sendable {
    public let day: GooseDay
    /// When this day is over, if the wearer stays where they are.
    public let turnsAt: Int
    /// The night whose date is today. Before 04:00 it is still the one of the morning before.
    public let lastNight: WakeNight
    /// One date earlier, whether anything is stored for it or not.
    public let nightBefore: WakeNight
    /// The one to come.
    public let tonight: WakeNight
    public let zoneId: String
    public let offsetSec: Int

    public init(at now: Int, in places: ZoneHistory) {
        day = GooseDay(of: now, in: places)
        turnsAt = day.ranges(in: places).first { $0.contains(now) }?.upperBound ?? now + 86_400
        lastNight = WakeNight(wakeDate: day.date)!
        nightBefore = WakeNight(wakeDate: day.date.addingDays(-1)!)!
        tonight = day.night
        zoneId = places.zone(at: now).id
        offsetSec = places.offset(at: now)
    }
}
