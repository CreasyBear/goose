import Foundation

/// Per-session wall and monotonic clock dependency.
///
/// CONTRACT: GooseClock.snapshot()
///   Requires: `now` and `zone` closures return finite `Date` and valid `TimeZone` values for the session.
///   Ensures:  returns one immutable `Snapshot` capturing `(instant, zone, source, sessionRevision, mode)` so all
///             day keys and open-horizon bounds inside one read observe a single instant and timezone without
///             querying `Date()` or `HostTimeZone` process globals again.
///   Invariant: independent sessions (including concurrent live and fixed/sample sessions in different timezones)
///              share zero mutable clock state; `monotonicInstant()` always reads the monotonic clock rather than
///              pinned sample wall time.
public struct GooseClock: Sendable {
    public enum Source: String, Sendable, Equatable, Codable {
        case live
        case sample
        case fixed

        public static var system: Source { .live }
    }

    public enum Mode: String, Sendable, Equatable, Codable {
        case live
        case sample
    }

    public struct Snapshot: Sendable, Equatable {
        private static let unixEpochDate = CivilDate(iso: "1970-01-01")!
        private static let minCivilDate = CivilDate(iso: "0000-01-01")!
        private static let maxCivilDate = CivilDate(iso: "9999-12-31")!

        public let instant: Date
        public let zone: TimeZone
        public let source: Source
        public let sessionRevision: UInt64
        public let mode: Mode

        public init(
            instant: Date,
            zone: TimeZone,
            source: Source,
            sessionRevision: UInt64,
            mode: Mode
        ) {
            self.instant = instant
            self.zone = zone
            self.source = source
            self.sessionRevision = sessionRevision
            self.mode = mode
        }

        public var epochSeconds: Int64 {
            Int64(floor(instant.timeIntervalSince1970))
        }

        public var epochMillis: Int64 {
            Int64((instant.timeIntervalSince1970 * 1_000.0).rounded())
        }

        /// Seconds east of UTC in `zone` at `instant`.
        public var offsetSeconds: Int {
            zone.secondsFromGMT(for: instant)
        }

        /// Civil midnight-to-midnight date in `zone` at `instant`.
        public var civilDate: CivilDate {
            let localSec = epochSeconds + Int64(offsetSeconds)
            let days = localSec >= 0 ? localSec / 86_400 : (localSec - 86_399) / 86_400
            return Self.unixEpochDate.addingDays(Int(clamping: days))
                ?? (days < 0 ? Self.minCivilDate : Self.maxCivilDate)
        }

        /// `yyyy-MM-dd` civil date in `zone` at `instant`.
        public var civilDayKey: String {
            civilDate.iso
        }

        /// Biological day attributed to `instant` in `zone` at `rolloverHour` (defaults to `04:00`).
        public func logicalDay(rolloverHour: Int = LogicalDay.defaultRolloverHour) -> LogicalDay {
            precondition((0..<24).contains(rolloverHour), "Rollover hour must be in 0...23")
            if rolloverHour == LogicalDay.defaultRolloverHour {
                let day = GooseDay(of: Int(clamping: epochSeconds), offset: offsetSeconds)
                return LogicalDay(civilDate: day.date, rolloverHour: rolloverHour)
            }
            let shifted = epochSeconds + Int64(offsetSeconds) - Int64(rolloverHour) * 3_600
            let days = shifted >= 0 ? shifted / 86_400 : (shifted - 86_399) / 86_400
            let date = Self.unixEpochDate.addingDays(Int(clamping: days))
                ?? (days < 0 ? Self.minCivilDate : Self.maxCivilDate)
            return LogicalDay(civilDate: date, rolloverHour: rolloverHour)
        }

        /// `yyyy-MM-dd` biological day in `zone` at `04:00` local rollover.
        public var logicalDayKey: String {
            GooseDay(of: Int(clamping: epochSeconds), offset: offsetSeconds).iso
        }
    }

    private let nowClosure: @Sendable () -> Date
    private let zoneClosure: @Sendable (Date) -> TimeZone
    private let monotonicClosure: @Sendable () -> ContinuousClock.Instant
    private let captureOverride: (@Sendable () -> Snapshot)?

    public let source: Source
    public let sessionRevision: UInt64
    public let mode: Mode

    public init(
        now: @escaping @Sendable () -> Date,
        zone: @escaping @Sendable (Date) -> TimeZone,
        monotonicNow: @escaping @Sendable () -> ContinuousClock.Instant = { ContinuousClock.now },
        source: Source,
        sessionRevision: UInt64,
        mode: Mode
    ) {
        self.nowClosure = now
        self.zoneClosure = zone
        self.monotonicClosure = monotonicNow
        self.captureOverride = nil
        self.source = source
        self.sessionRevision = sessionRevision
        self.mode = mode
    }

    package init(capture: @escaping @Sendable () -> Snapshot) {
        let initial = capture()
        self.nowClosure = { capture().instant }
        self.zoneClosure = { _ in capture().zone }
        self.monotonicClosure = { ContinuousClock.now }
        self.captureOverride = capture
        self.source = initial.source
        self.sessionRevision = initial.sessionRevision
        self.mode = initial.mode
    }

    public static func defaultHostZone(at instant: Date) -> TimeZone {
        let epochSec = Int64(floor(instant.timeIntervalSince1970))
        let hostOffset = HostTimeZone.phoneOffsetSec(forEpoch: epochSec)
        if let named = TimeZone(identifier: HostTimeZone.currentIdentifier),
           named.secondsFromGMT(for: instant) == hostOffset {
            return named
        }
        return TimeZone(secondsFromGMT: hostOffset) ?? .gmt
    }

    public static func live(
        sessionRevision: UInt64 = 0,
        zone: @escaping @Sendable (Date) -> TimeZone = GooseClock.defaultHostZone
    ) -> GooseClock {
        GooseClock(
            now: { Date() },
            zone: zone,
            source: .live,
            sessionRevision: sessionRevision,
            mode: .live
        )
    }

    public static func sample(
        nowMs: Int64,
        sessionRevision: UInt64 = 0,
        zone: @escaping @Sendable (Date) -> TimeZone = GooseClock.defaultHostZone
    ) -> GooseClock {
        let instant = Date(timeIntervalSince1970: Double(nowMs) / 1_000.0)
        return GooseClock(
            now: { instant },
            zone: zone,
            source: .sample,
            sessionRevision: sessionRevision,
            mode: .sample
        )
    }

    public static func fixed(
        instant: Date,
        zone: TimeZone = .gmt,
        source: Source = .fixed,
        sessionRevision: UInt64 = 0,
        mode: Mode = .live
    ) -> GooseClock {
        GooseClock(
            now: { instant },
            zone: { _ in zone },
            source: source,
            sessionRevision: sessionRevision,
            mode: mode
        )
    }

    public func snapshot() -> Snapshot {
        if let captureOverride {
            return captureOverride()
        }
        let instant = nowClosure()
        return Snapshot(
            instant: instant,
            zone: zoneClosure(instant),
            source: source,
            sessionRevision: sessionRevision,
            mode: mode
        )
    }

    public func commitInstant() -> Date {
        if let captureOverride {
            return captureOverride().instant
        }
        return nowClosure()
    }

    public func monotonicInstant() -> ContinuousClock.Instant {
        monotonicClosure()
    }

    public func nowMs() -> Int64 {
        Int64((commitInstant().timeIntervalSince1970 * 1_000.0).rounded())
    }
}

/// Separate monotonic provider for timeouts, pass budgets and elapsed progress estimates.
package protocol DeadlineClock: Sendable {
    func nowNanos() -> UInt64
}

package struct SystemDeadlineClock: DeadlineClock {
    package init() {}

    package func nowNanos() -> UInt64 {
        DispatchTime.now().uptimeNanoseconds
    }
}
