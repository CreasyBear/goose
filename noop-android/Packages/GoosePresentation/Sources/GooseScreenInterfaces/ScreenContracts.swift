import Foundation

/// Exhaustive closed load state shared across screen projections (`DC-OWN-3670`).
@frozen
public enum LoadState: Sendable, Equatable, Hashable {
    case loading
    case missing
    case ready
    case failed
}

/// Presentation-side logical day value (`YYYY-MM-DD` paired with local rollover hour in `0...23`).
/// No public raw constructor and no string-literal conformance (`DC-OWN-3654`).
public struct LogicalDay: Hashable, Sendable, Comparable {
    public static let defaultRolloverHour = 4

    public let isoDate: String
    public let rolloverHour: Int

    private init(isoDate: String, rolloverHour: Int) {
        self.isoDate = isoDate
        self.rolloverHour = rolloverHour
    }

    public static func parse(isoDate: String, rolloverHour: Int = Self.defaultRolloverHour) -> LogicalDay? {
        guard (0..<24).contains(rolloverHour), Self.isValidProlepticIsoDate(isoDate) else {
            return nil
        }
        return LogicalDay(isoDate: isoDate, rolloverHour: rolloverHour)
    }

    public static func < (lhs: LogicalDay, rhs: LogicalDay) -> Bool {
        (lhs.isoDate, lhs.rolloverHour) < (rhs.isoDate, rhs.rolloverHour)
    }

    private static func isValidProlepticIsoDate(_ candidate: String) -> Bool {
        var bytes = candidate.utf8.makeIterator()
        func parseDigits(_ count: Int) -> Int? {
            var value = 0
            for _ in 0..<count {
                guard let byte = bytes.next(), (48...57).contains(byte) else { return nil }
                value = value * 10 + Int(byte - 48)
            }
            return value
        }
        guard let year = parseDigits(4), bytes.next() == 45,
              let month = parseDigits(2), (1...12).contains(month), bytes.next() == 45,
              let day = parseDigits(2), bytes.next() == nil else {
            return false
        }
        let maxDay: Int
        switch month {
        case 1, 3, 5, 7, 8, 10, 12:
            maxDay = 31
        case 4, 6, 9, 11:
            maxDay = 30
        case 2:
            let isLeap = (year.isMultiple(of: 4) && !year.isMultiple(of: 100)) || year.isMultiple(of: 400)
            maxDay = isLeap ? 29 : 28
        default:
            return false
        }
        return (1...maxDay).contains(day)
    }
}

/// Branded presentation identifier for a strap or imported source (`DC-OWN-3655`).
/// Distinct nominal type from `CompoundId`; no public raw constructor.
public struct StrapId: Hashable, Sendable {
    public let rawIdentifier: String

    private init(rawIdentifier: String) {
        self.rawIdentifier = rawIdentifier
    }

    public static func parse(_ candidate: String) -> StrapId? {
        guard !candidate.isEmpty,
              candidate == candidate.trimmingCharacters(in: .whitespacesAndNewlines),
              !candidate.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) else {
            return nil
        }
        return StrapId(rawIdentifier: candidate)
    }
}

/// Branded presentation identifier for a compound (`DC-OWN-3655`).
/// Distinct nominal type from `StrapId`; no public raw constructor.
public struct CompoundId: Hashable, Sendable {
    public let canonicalSlug: String

    private init(canonicalSlug: String) {
        self.canonicalSlug = canonicalSlug
    }

    public static func parse(_ candidate: String) -> CompoundId? {
        guard !candidate.isEmpty,
              !candidate.unicodeScalars.contains(where: {
                  CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0)
              }) else {
            return nil
        }
        return CompoundId(canonicalSlug: candidate.lowercased())
    }
}

/// Branded presentation instant in epoch milliseconds with validated UTC offset minutes (`DC-OWN-3657`).
/// No public raw constructor and no integer-literal conformance.
public struct GooseInstant: Hashable, Sendable, Comparable {
    private static let maxRepresentableEpochSeconds: Int64 = 253_402_300_799

    public let epochMilliseconds: Int64
    public let utcOffsetMinutes: Int

    private init(epochMilliseconds: Int64, utcOffsetMinutes: Int) {
        self.epochMilliseconds = epochMilliseconds
        self.utcOffsetMinutes = utcOffsetMinutes
    }

    public static func fromEpochMilliseconds(_ epochMilliseconds: Int64, utcOffsetMinutes: Int = 0) -> GooseInstant? {
        guard epochMilliseconds >= 0,
              (-720...840).contains(utcOffsetMinutes),
              epochMilliseconds / 1_000 <= Self.maxRepresentableEpochSeconds else {
            return nil
        }
        return GooseInstant(epochMilliseconds: epochMilliseconds, utcOffsetMinutes: utcOffsetMinutes)
    }

    public static func fromEpochSeconds(_ epochSeconds: Int64, utcOffsetMinutes: Int = 0) -> GooseInstant? {
        guard epochSeconds >= 0, epochSeconds <= Self.maxRepresentableEpochSeconds else { return nil }
        let (ms, overflow) = epochSeconds.multipliedReportingOverflow(by: 1_000)
        guard !overflow else { return nil }
        return fromEpochMilliseconds(ms, utcOffsetMinutes: utcOffsetMinutes)
    }

    public static func < (lhs: GooseInstant, rhs: GooseInstant) -> Bool {
        (lhs.epochMilliseconds, lhs.utcOffsetMinutes) < (rhs.epochMilliseconds, rhs.utcOffsetMinutes)
    }
}

/// Pre-formatted vital readout carrying display digits, unit label, and spoken VoiceOver text (`DC-OWN-3658`).
/// No public raw constructor and no numeric-literal conformance.
public struct VitalReadout: Hashable, Sendable {
    public let formattedValue: String
    public let unitLabel: String
    public let spokenLabel: String

    private init(formattedValue: String, unitLabel: String, spokenLabel: String) {
        self.formattedValue = formattedValue
        self.unitLabel = unitLabel
        self.spokenLabel = spokenLabel
    }

    public static func formatted(value: String, unit: String, spoken: String) -> VitalReadout? {
        let trimmedValue = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedSpoken = spoken.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedValue.isEmpty, !trimmedSpoken.isEmpty else { return nil }
        return VitalReadout(
            formattedValue: trimmedValue,
            unitLabel: unit.trimmingCharacters(in: .whitespacesAndNewlines),
            spokenLabel: trimmedSpoken
        )
    }
}

/// Immutable value-only day projection consumed by pure renderers (`DC-OWN-3648`, `DC-OWN-3653`, `DC-OWN-3661`, `DC-OWN-3662`).
/// Exposes zero store handles (`registryWriter`), Undo mutators (`undo`), or transport ACK authorities (`acknowledgeHistory`).
public struct DayState: Equatable, Hashable, Sendable {
    public let day: LogicalDay
    public let strap: StrapId
    public let loadState: LoadState
    public let capturedAt: GooseInstant

    private init(day: LogicalDay, strap: StrapId, loadState: LoadState, capturedAt: GooseInstant) {
        self.day = day
        self.strap = strap
        self.loadState = loadState
        self.capturedAt = capturedAt
    }

    public static func snapshot(
        day: LogicalDay,
        strap: StrapId,
        loadState: LoadState,
        capturedAt: GooseInstant
    ) -> DayState {
        DayState(day: day, strap: strap, loadState: loadState, capturedAt: capturedAt)
    }
}

/// Immutable read context supplied by the host shell to screen renderers (`DC-OWN-3648`, `DC-OWN-3659`, `DC-OWN-3660`).
/// Exposes zero ambient `launchNow` clock fields or mutable store handles.
public struct ReadContext: Equatable, Hashable, Sendable {
    public let day: DayState
    public let capturedAt: GooseInstant
    public let sessionRevision: UInt64

    private init(day: DayState, capturedAt: GooseInstant, sessionRevision: UInt64) {
        self.day = day
        self.capturedAt = capturedAt
        self.sessionRevision = sessionRevision
    }

    public static func scoped(day: DayState, sessionRevision: UInt64 = 0) -> ReadContext {
        ReadContext(day: day, capturedAt: day.capturedAt, sessionRevision: sessionRevision)
    }
}
