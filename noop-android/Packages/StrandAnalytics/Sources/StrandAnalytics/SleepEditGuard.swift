import Foundation

/// What a start and an end belong to.
public enum TimeWindowKind: String, Codable, Sendable { case night, nap, workout }

/// A stored night, nap or workout that a new start and end are compared with.
public struct StoredWindow: Codable, Sendable, Equatable {
    public let kind: TimeWindowKind
    /// The row's own id: `<device>:<start>`, with `:<sport>` after it for a workout.
    public let id: String
    public let start, end: Int

    public init(kind: TimeWindowKind, id: String, start: Int, end: Int) {
        self.kind = kind; self.id = id; self.start = start; self.end = end
    }
}

public enum TimeWindowAnswer: Equatable, Sendable {
    case ok, endNotAfterStart, endsInFuture
    case tooLong(maxSeconds: Int)
    /// Refused: nobody sleeps twice at once.
    case overlapsSleep(StoredWindow)
    /// Not refused: two workouts can overlap, so the user is asked.
    case askOverlap(StoredWindow)

    /// What Android gets: the name of the case, with the record in the way or the limit beside it.
    package var wire: (name: String, overlaps: StoredWindow?, maxSeconds: Int?) {
        switch self {
        case .ok: ("ok", nil, nil)
        case .endNotAfterStart: ("endNotAfterStart", nil, nil)
        case .endsInFuture: ("endsInFuture", nil, nil)
        case let .tooLong(maxSeconds): ("tooLong", nil, maxSeconds)
        case let .overlapsSleep(other): ("overlapsSleep", other, nil)
        case let .askOverlap(other): ("askOverlap", other, nil)
        }
    }
}

enum GooseInstantError: Error, Equatable, Sendable {
    case outOfBounds(Int)
}

public struct GooseInstant: Comparable, Hashable, Sendable {
    static let validEpochSecondsRange: ClosedRange<Int> = 0...253_402_300_799

    public let epochSeconds: Int

    public init(validatingEpochSeconds value: Int) throws {
        guard Self.validEpochSecondsRange.contains(value) else {
            throw GooseInstantError.outOfBounds(value)
        }
        self.epochSeconds = value
    }

    public static func < (lhs: Self, rhs: Self) -> Bool {
        lhs.epochSeconds < rhs.epochSeconds
    }
}

/// The one rule for a start and an end, for a night, a nap or a workout, typed or recorded. It says what is wrong and
/// never changes a time. The writes ask it with what the store holds: `CoreSleepActions`.
public enum SleepEditGuard {
    /// A night that took a wrong date would otherwise put its stages and totals on days it does not belong to (#406).
    public static let maxSeconds = 24 * 3600

    package static func check(_ kind: TimeWindowKind, start: GooseInstant, end: GooseInstant, now: GooseInstant, stored: [StoredWindow]) -> TimeWindowAnswer {
        guard end > start else { return .endNotAfterStart }
        guard end <= now else { return .endsInFuture }
        let (duration, overflow) = end.epochSeconds.subtractingReportingOverflow(start.epochSeconds)
        guard !overflow, duration <= maxSeconds else { return .tooLong(maxSeconds: maxSeconds) }
        let other = stored
            .filter { ($0.kind == .workout) == (kind == .workout) && start.epochSeconds < $0.end && $0.start < end.epochSeconds }
            .min { ($0.start, $0.id) < ($1.start, $1.id) }
        guard let other else { return .ok }
        return kind == .workout ? .askOverlap(other) : .overlapsSleep(other)
    }

    package static func check(_ kind: TimeWindowKind, start: Int, end: Int, now: Int,
                             stored: [StoredWindow]) -> TimeWindowAnswer {
        guard end > start else { return .endNotAfterStart }
        guard end <= now else { return .endsInFuture }
        let (duration, overflow) = end.subtractingReportingOverflow(start)
        guard !overflow, duration <= maxSeconds else { return .tooLong(maxSeconds: maxSeconds) }
        guard let checkedStart = try? GooseInstant(validatingEpochSeconds: start),
              let checkedEnd = try? GooseInstant(validatingEpochSeconds: end),
              let checkedNow = try? GooseInstant(validatingEpochSeconds: now) else {
            return start < 0 ? .endNotAfterStart : .endsInFuture
        }
        return check(kind, start: checkedStart, end: checkedEnd, now: checkedNow, stored: stored)
    }
}
