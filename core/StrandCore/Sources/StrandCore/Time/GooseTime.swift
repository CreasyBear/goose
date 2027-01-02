import Foundation
import StrandAnalytics

/// A proleptic Gregorian calendar date with a four-digit ISO year (0000...9999).
public struct CivilDate: Hashable, Sendable, Codable, Comparable {
    fileprivate static let epochDays: ClosedRange<Int> = {
        let first = LocalCalendarDate(year: 0, month: 1, day: 1).daysSinceEpoch
        let last = LocalCalendarDate(year: 9999, month: 12, day: 31).daysSinceEpoch
        return first...last
    }()
    fileprivate let epochDay: Int

    fileprivate init(epochDay: Int) { self.epochDay = epochDay }

    public init?(iso: String) {
        var bytes = iso.utf8.makeIterator()
        func digits(_ count: Int) -> Int? {
            var number = 0
            for _ in 0..<count {
                guard let byte = bytes.next(), (48...57).contains(byte) else { return nil }
                number = number * 10 + Int(byte - 48)
            }
            return number
        }
        guard let year = digits(4), bytes.next() == 45,
              let month = digits(2), (1...12).contains(month), bytes.next() == 45,
              let day = digits(2), (1...31).contains(day), bytes.next() == nil else { return nil }
        let date = LocalCalendarDate(year: year, month: month, day: day)
        let epochDay = date.daysSinceEpoch
        guard LocalCalendarDate(daysSinceEpoch: epochDay) == date else { return nil }
        self.init(epochDay: epochDay)
    }

    /// The `yyyy-MM-dd` key used by the existing date formatters and stores.
    public var iso: String { LocalCalendarDate(daysSinceEpoch: epochDay).key }

    /// UTC midnight for this date, not local midnight in the captured or host zone.
    public var utcMidnightEpochSeconds: Int { epochDay * 86_400 }

    /// Returns nil if the resulting date is outside the four-digit ISO range.
    public func addingDays(_ days: Int) -> CivilDate? {
        let (result, overflow) = epochDay.addingReportingOverflow(days)
        guard !overflow, Self.epochDays.contains(result) else { return nil }
        return CivilDate(epochDay: result)
    }

    public func days(to other: CivilDate) -> Int { other.epochDay - epochDay }

    public static func < (lhs: Self, rhs: Self) -> Bool { lhs.epochDay < rhs.epochDay }

    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        guard let date = Self(iso: try container.decode(String.self)) else {
            throw DecodingError.dataCorruptedError(in: container, debugDescription: "Expected a valid YYYY-MM-DD date")
        }
        self = date
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(iso)
    }
}

/// A wall-clock day attributed to the date on which its rollover occurred.
public struct LogicalDay: Hashable, Sendable, Codable, Comparable {
    public static let defaultRolloverHour = 4
    public static let rolloverHour = defaultRolloverHour
    private static let widestOffset = ZoneRules.widestOffset
    public let civilDate: CivilDate
    public let rolloverHour: Int

    /// The `yyyy-MM-dd` of the day of `now` (`GooseDay`).
    public static func key(_ now: Date) -> String { GooseDay(of: now).iso }

    /// `rolloverHour` must be a local hour in 0...23.
    public init(civilDate: CivilDate, rolloverHour: Int = Self.defaultRolloverHour) {
        precondition((0..<24).contains(rolloverHour), "Rollover hour must be in 0...23")
        self.civilDate = civilDate
        self.rolloverHour = rolloverHour
    }

    package init(of moment: Int, in places: ZoneHistory) {
        let day = GooseDay(of: moment, in: places)
        self.init(civilDate: day.date, rolloverHour: Self.defaultRolloverHour)
    }

    package static func resolving(utcSeconds: Int, tzOffsetSeconds: Int,
                                  rolloverHour: Int = Self.defaultRolloverHour) -> LogicalDay {
        precondition((0..<24).contains(rolloverHour), "Rollover hour must be in 0...23")
        let shifted = utcSeconds + tzOffsetSeconds - rolloverHour * 3_600
        let epochDay = (shifted < 0 ? shifted - 86_399 : shifted) / 86_400
        return LogicalDay(civilDate: CivilDate(epochDay: epochDay), rolloverHour: rolloverHour)
    }

    package func ranges(in places: ZoneHistory) -> [Range<Int>] {
        if rolloverHour == Self.defaultRolloverHour, let day = GooseDay(civilDate) {
            return day.ranges(in: places)
        }
        let opens = civilDate.utcMidnightEpochSeconds + rolloverHour * 3_600
        let reach = opens - Self.widestOffset..<opens + 86_400 + Self.widestOffset
        var ranges: [Range<Int>] = []
        for piece in places.pieces(of: reach) {
            let from = max(piece.span.lowerBound, opens - piece.offset)
            let to = min(piece.span.upperBound, opens + 86_400 - piece.offset)
            guard from < to else { continue }
            if let last = ranges.last, last.upperBound == from {
                ranges[ranges.count - 1] = last.lowerBound..<to
            } else {
                ranges.append(from..<to)
            }
        }
        return ranges
    }

    package func moment(clock second: Int, in places: ZoneHistory) -> ClockMoment {
        if rolloverHour == Self.defaultRolloverHour, let day = GooseDay(civilDate) {
            return day.moment(clock: second, in: places)
        }
        let rolloverSeconds = rolloverHour * 3_600
        let time = ((second % 86_400) + 86_400) % 86_400
        let clock = civilDate.utcMidnightEpochSeconds + time + (time < rolloverSeconds ? 86_400 : 0)
        let pieces = places.pieces(of: clock - Self.widestOffset..<clock + Self.widestOffset + 1)
        let found = pieces.compactMap { $0.span.contains(clock - $0.offset) ? clock - $0.offset : nil }
        if let first = found.first { return found.count == 1 ? .once(first) : .twice(first, found[1]) }
        let jump = pieces.first { $0.span.lowerBound + $0.offset > clock }?.span.lowerBound
        return .never(jumpedAt: jump ?? clock - places.offset(at: clock))
    }

    public static func < (lhs: Self, rhs: Self) -> Bool {
        (lhs.civilDate, lhs.rolloverHour) < (rhs.civilDate, rhs.rolloverHour)
    }

    private enum CodingKeys: String, CodingKey { case civilDate, rolloverHour }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        let hour = try container.decode(Int.self, forKey: .rolloverHour)
        guard (0..<24).contains(hour) else {
            throw DecodingError.dataCorruptedError(forKey: .rolloverHour, in: container, debugDescription: "Expected an hour in 0...23")
        }
        self.init(civilDate: try container.decode(CivilDate.self, forKey: .civilDate), rolloverHour: hour)
    }
}

/// The overnight physiology and dose-outcome key, named by the local wake date.
public struct WakeNight: Hashable, Sendable, Codable, Comparable {
    public let wakeDate: CivilDate

    /// The first representable civil date cannot name a night with a preceding evening.
    public init?(wakeDate: CivilDate) {
        guard wakeDate.epochDay > CivilDate.epochDays.lowerBound else { return nil }
        self.wakeDate = wakeDate
    }

    fileprivate init(precedingEveningEpochDay: Int) {
        wakeDate = CivilDate(epochDay: precedingEveningEpochDay + 1)
    }

    public var precedingEveningDate: CivilDate { CivilDate(epochDay: wakeDate.epochDay - 1) }

    public static func < (lhs: Self, rhs: Self) -> Bool { lhs.wakeDate < rhs.wakeDate }

    private enum CodingKeys: String, CodingKey { case wakeDate }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        guard let night = Self(wakeDate: try container.decode(CivilDate.self, forKey: .wakeDate)) else {
            throw DecodingError.dataCorruptedError(forKey: .wakeDate, in: container, debugDescription: "Expected a date with a preceding evening")
        }
        self = night
    }
}

/// A Unix timestamp and the offset in force at capture, independent of the viewer's timezone.
public struct CaptureInstant: Hashable, Sendable, Codable, Comparable {
    public let utcSeconds: Int
    /// Minutes east of UTC.
    public let tzOffsetMinutes: Int

    /// Requires nonnegative Unix seconds and a local date with room for the following wake date.
    public init?(utcSeconds: Int, tzOffsetMinutes: Int) {
        guard utcSeconds >= 0, (-720...840).contains(tzOffsetMinutes) else { return nil }
        let (localSeconds, overflow) = utcSeconds.addingReportingOverflow(tzOffsetMinutes * 60)
        guard !overflow, localSeconds / 86_400 < CivilDate.epochDays.upperBound else { return nil }
        self.utcSeconds = utcSeconds
        self.tzOffsetMinutes = tzOffsetMinutes
    }

    /// Bridges seconds-east-of-UTC offsets, e.g. from `HostTimeZone.offsetSec(forEpoch:)`.
    /// Offsets that cannot be represented in whole minutes are rejected, not rounded.
    public init?(utcSeconds: Int, tzOffsetSeconds: Int) {
        guard tzOffsetSeconds.isMultiple(of: 60) else { return nil }
        self.init(utcSeconds: utcSeconds, tzOffsetMinutes: tzOffsetSeconds / 60)
    }

    public var tzOffsetSeconds: Int { tzOffsetMinutes * 60 }

    public var civilDate: CivilDate { CivilDate(epochDay: midnightEpochDay) }

    /// The day rolls at the specified local hour (0...23), delegated to `LogicalDay` using the captured offset.
    public func logicalDay(rolloverHour: Int = LogicalDay.defaultRolloverHour) -> LogicalDay {
        LogicalDay.resolving(utcSeconds: utcSeconds, tzOffsetSeconds: tzOffsetSeconds, rolloverHour: rolloverHour)
    }

    /// Pair a dose with the same civil morning before rollover, or the next morning at/after it.
    /// For a known wake event, use `WakeNight(wakeDate: civilDate)` instead.
    public func wakeNight(rolloverHour: Int = LogicalDay.defaultRolloverHour) -> WakeNight {
        let day = logicalDay(rolloverHour: rolloverHour)
        return WakeNight(precedingEveningEpochDay: day.civilDate.epochDay)
    }

    private var midnightEpochDay: Int {
        let shifted = utcSeconds + tzOffsetSeconds
        return (shifted < 0 ? shifted - 86_399 : shifted) / 86_400
    }

    public static func < (lhs: Self, rhs: Self) -> Bool {
        (lhs.utcSeconds, lhs.tzOffsetMinutes) < (rhs.utcSeconds, rhs.tzOffsetMinutes)
    }

    private enum CodingKeys: String, CodingKey { case utcSeconds, tzOffsetMinutes }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        guard let instant = Self(utcSeconds: try container.decode(Int.self, forKey: .utcSeconds),
                                 tzOffsetMinutes: try container.decode(Int.self, forKey: .tzOffsetMinutes)) else {
            throw DecodingError.dataCorrupted(.init(codingPath: container.codingPath, debugDescription: "Invalid capture timestamp or offset"))
        }
        self = instant
    }
}

/// Identifies the stored owner and group behind a displayed sleep night or nap.
public struct NightRef: Hashable, Sendable, Codable {
    public let ownerId: String
    public let startTs: Int
    public let endTs: Int
    public let originKind: String
    public let logicalDay: String
    public let groupStartTs: Int
    public let groupEndTs: Int

    public init(ownerId: String, startTs: Int, endTs: Int, originKind: String,
                logicalDay: String, groupStartTs: Int, groupEndTs: Int) {
        self.ownerId = ownerId
        self.startTs = startTs
        self.endTs = endTs
        self.originKind = originKind
        self.logicalDay = logicalDay
        self.groupStartTs = groupStartTs
        self.groupEndTs = groupEndTs
    }
}
