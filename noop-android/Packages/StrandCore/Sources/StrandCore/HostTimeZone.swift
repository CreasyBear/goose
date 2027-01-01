import Foundation
import StrandAnalytics

/// Thread-safe per-instant timezone resolver for platforms where `TimeZone.current` defaults to UTC
/// or `FoundationEssentials` lacks `/usr/share/zoneinfo/`.
///
/// A moment has the clock of the place where the phone was then (`use`). So what happened before a flight stays on its day. For
/// the place where the phone is, or when no store has said where it was, the resolution order for an epoch second `ts` is:
/// 1. Kotlin-supplied DST transition table `[[epochSec, offsetSec], ...]` when configured and covering `ts`.
/// 2. IANA `TimeZone(identifier: tzId)` per-instant `secondsFromGMT(for:)`.
/// 3. Earliest transition offset (if a transition table was supplied without IANA resolution).
/// 4. Fixed `tzOffsetSec` fallback.
/// 5. System `TimeZone.current.secondsFromGMT(for:)`.
public enum HostTimeZone {
    private struct State: Sendable {
        var tzId: String?
        var cachedTimeZone: TimeZone?
        var fallbackOffsetSec: Int?
        var transitions: [(epochSec: Int64, offsetSec: Int)] = []
        var places: ZoneHistory?

        var identifier: String? { tzId ?? cachedTimeZone?.identifier }
    }

    private final class StateLock: @unchecked Sendable {
        private let lock = NSLock()
        private var state = State()

        func withLock<T>(_ body: (inout State) -> T) -> T {
            lock.lock()
            defer { lock.unlock() }
            return body(&state)
        }
    }

    private static let stateLock = StateLock()

    /// An admitted read may outlive a session switch or use a different clock from the phone.
    /// Keep its zone and its own store's travel history together across suspension points.
    @TaskLocal private static var session: State?
    private static var current: State { session ?? stateLock.withLock { $0 } }

    package static func withSessionZone<T: Sendable>(_ zone: TimeZone, history: ZoneHistory?,
                                                    operation: () async -> T) async -> T {
        let state = State(tzId: zone.identifier, cachedTimeZone: zone, places: history)
        return await $session.withValue(state, operation: operation)
    }

    /// Configure host timezone rules. Passing all nil resets to system `TimeZone.current`.
    public static func configure(tzId: String? = nil,
                                 tzOffsetSec: Int? = nil,
                                 transitions: [[Int64]]? = nil) {
        let trimmedId = tzId?.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanId = (trimmedId?.isEmpty == false) ? trimmedId : nil
        let resolvedZone = cleanId.flatMap { TimeZone(identifier: $0) }
        let parsedTransitions: [(epochSec: Int64, offsetSec: Int)] = (transitions ?? [])
            .compactMap { pair in
                guard pair.count >= 2 else { return nil }
                return (epochSec: pair[0], offsetSec: Int(pair[1]))
            }
            .sorted { $0.epochSec < $1.epochSec }

        stateLock.withLock { state in
            state.tzId = cleanId
            state.cachedTimeZone = resolvedZone
            state.fallbackOffsetSec = tzOffsetSec
            state.transitions = parsedTransitions
        }
    }

    /// Where the phone was, from the wearer's store (`ZoneHistory.follow`). It stays until another store says it, or `reset`.
    public static func use(_ places: ZoneHistory) { stateLock.withLock { $0.places = places } }

    /// Whether the host has told its zone. On Android the core knows none before that, and takes UTC.
    public static var isConfigured: Bool {
        let s = current
        return s.identifier != nil || !s.transitions.isEmpty || s.fallbackOffsetSec != nil
    }

    /// Update only the fixed fallback offset while clearing IANA / transition overrides (or reset when nil).
    public static func setFallbackOffsetSec(_ offsetSec: Int?) {
        stateLock.withLock { state in
            state.tzId = nil
            state.cachedTimeZone = nil
            state.transitions = []
            state.fallbackOffsetSec = offsetSec
        }
    }

    /// Clear all host overrides and revert to `TimeZone.current`.
    public static func reset() {
        stateLock.withLock { state in
            state = State()
        }
    }

    /// Configured IANA identifier, or `TimeZone.current.identifier` when unset.
    public static var currentIdentifier: String {
        let s = current
        if let id = s.identifier { return id }
        if let fallback = s.fallbackOffsetSec {
            return TimeZone(secondsFromGMT: fallback)?.identifier
                ?? "UTC\(fallback >= 0 ? "+" : "")\(fallback)"
        }
        return TimeZone.current.identifier
    }

    /// Seconds east of UTC in force at Unix epoch second `ts`, where the phone was then.
    public static func offsetSec(forEpoch ts: Int64) -> Int {
        if let left = current.places?.left(at: Int(clamping: ts)), left.id.isEmpty || left.id != currentIdentifier {
            return left.offset(at: Int(clamping: ts))
        }
        return phoneOffsetSec(forEpoch: ts)
    }

    /// The same for the zone the phone is in now, whatever the moment.
    static func phoneOffsetSec(forEpoch ts: Int64) -> Int {
        let s = current

        if !s.transitions.isEmpty {
            if let idx = latestTransitionIndex(in: s.transitions, atOrBefore: ts) {
                return s.transitions[idx].offsetSec
            }
            if let tz = s.cachedTimeZone {
                return tz.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(ts)))
            }
            return s.transitions[0].offsetSec
        }
        if let tz = s.cachedTimeZone {
            return tz.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(ts)))
        }
        if let fallback = s.fallbackOffsetSec {
            return fallback
        }
        return TimeZone.current.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(ts)))
    }

    public static func offsetSec(forEpoch ts: Int) -> Int {
        offsetSec(forEpoch: Int64(ts))
    }

    /// `span`, cut wherever the clock on the wall jumped where the phone was then: on a journey, or by the rules of the zone. In the
    /// order of time, without a hole, and two pieces that follow each other have two offsets.
    static func pieces(of span: Range<Int>) -> [(span: Range<Int>, offset: Int)] {
        // A journey is noted to the second. No zone changes its clock twice in six hours, so between two marks there is one change at most.
        let journeys = current.places?.stays.map(\.from).filter { span.contains($0) } ?? []
        let marks = Set(journeys + Array(stride(from: span.lowerBound, to: span.upperBound, by: 6 * 3_600)) + [span.upperBound]).sorted()
        var pieces: [(span: Range<Int>, offset: Int)] = []
        func add(_ part: Range<Int>, _ offset: Int) {
            if let last = pieces.last, last.offset == offset {
                pieces[pieces.count - 1].span = last.span.lowerBound..<part.upperBound
            } else {
                pieces.append((part, offset))
            }
        }
        for (from, to) in zip(marks, marks.dropFirst()) {
            let first = offsetSec(forEpoch: from), last = offsetSec(forEpoch: to - 1)
            // `first` still holds at `before`, and from `jump` on it does not.
            var before = from, jump = first == last ? to : to - 1
            while first != last, jump - before > 1 {
                let middle = before + (jump - before) / 2
                if offsetSec(forEpoch: middle) == first { before = middle } else { jump = middle }
            }
            add(from..<jump, first)
            if jump < to { add(jump..<to, last) }
        }
        return pieces
    }

    public static func offsetSec(forDate date: Date) -> Int {
        offsetSec(forEpoch: Int64(floor(date.timeIntervalSince1970)))
    }

    public static func currentOffsetSec(at now: Date = Date()) -> Int {
        offsetSec(forDate: now)
    }

    /// Resolved `TimeZone` for calendar formatting at `date`.
    public static func resolvedTimeZone(at date: Date = Date()) -> TimeZone {
        let s = current

        if s.transitions.isEmpty, let tz = s.cachedTimeZone {
            return tz
        }
        if !s.transitions.isEmpty || s.fallbackOffsetSec != nil {
            let offset = offsetSec(forDate: date)
            if let fixed = TimeZone(secondsFromGMT: offset) {
                return fixed
            }
        }
        if let tz = s.cachedTimeZone {
            return tz
        }
        return TimeZone.current
    }

    /// Gregorian calendar anchored to `resolvedTimeZone(at:)`.
    public static func calendar(at date: Date = Date()) -> Calendar {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = resolvedTimeZone(at: date)
        return cal
    }

    /// Calendar in the host zone now: the default for every food calendar parameter, since
    /// `Calendar.current` is UTC inside the Android core.
    public static var calendar: Calendar { calendar(at: Date()) }

    /// Noon on civil day `day` in `calendar`'s zone, so a day key never slides to a neighbouring local day.
    public static func noon(forDayKey day: String, calendar: Calendar = HostTimeZone.calendar) -> Date? {
        let parts = day.split(separator: "-").compactMap { Int($0) }
        guard parts.count == 3 else { return nil }
        return calendar.date(from: DateComponents(year: parts[0], month: parts[1], day: parts[2], hour: 12))
    }

    /// Local `yyyy-MM-dd` key at Unix epoch second `ts`, using the offset in force at `ts`.
    public static func dayKey(forEpoch ts: Int) -> String {
        AnalyticsEngine.dayString(ts, offsetSec: offsetSec(forEpoch: ts))
    }

    /// Local `yyyy-MM-dd` key for `date`, using the offset in force at `date`.
    public static func dayKey(for date: Date) -> String {
        dayKey(forEpoch: Int(floor(date.timeIntervalSince1970)))
    }

    /// Local midnight (Unix seconds) for a `yyyy-MM-dd` calendar day, resolving DST transitions cleanly.
    public static func startOfDayEpoch(forDayKey day: String) -> Int? {
        guard let utcMid = utcMidnightEpoch(forDayKey: day) else { return nil }
        let guess = utcMid - offsetSec(forEpoch: utcMid)
        return utcMid - offsetSec(forEpoch: guess)
    }

    /// Local midnight (Unix seconds) for the local calendar day containing `date`.
    public static func startOfDayEpoch(for date: Date) -> Int {
        let key = dayKey(for: date)
        if let exact = startOfDayEpoch(forDayKey: key) {
            return exact
        }
        let ts = Int(floor(date.timeIntervalSince1970))
        let off = offsetSec(forEpoch: ts)
        let r = (ts + off) % 86_400
        let mod = r < 0 ? r + 86_400 : r
        return ts - mod
    }

    /// Half-open `[start, end)` Unix epoch bounds of local calendar day `day` (`yyyy-MM-dd`).
    public static func dayBoundsEpoch(forDayKey day: String) -> (start: Int, end: Int)? {
        guard let start = startOfDayEpoch(forDayKey: day) else { return nil }
        let nextDay = HealthspanWindow.dayKey(day, plus: 1)
        let end = startOfDayEpoch(forDayKey: nextDay) ?? (start + 86_400)
        return (start, max(start + 1, end))
    }

    /// Pure civil-day UTC midnight epoch seconds for `yyyy-MM-dd` (no DateFormatter / timezone dependency).
    public static func utcMidnightEpoch(forDayKey day: String) -> Int? {
        let parts = day.split(separator: "-")
        guard parts.count == 3,
              let y = Int(parts[0]), let m = Int(parts[1]), let d = Int(parts[2]),
              (1...12).contains(m), (1...31).contains(d) else { return nil }
        let yy = m <= 2 ? y - 1 : y
        let era = (yy >= 0 ? yy : yy - 399) / 400
        let yoe = yy - era * 400
        let doy = (153 * (m > 2 ? m - 3 : m + 9) + 2) / 5 + d - 1
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        let epochDay = era * 146_097 + doe - 719_468
        return epochDay * 86_400
    }

    private static func latestTransitionIndex(in transitions: [(epochSec: Int64, offsetSec: Int)],
                                              atOrBefore ts: Int64) -> Int? {
        guard !transitions.isEmpty, ts >= transitions[0].epochSec else { return nil }
        var lo = 0
        var hi = transitions.count - 1
        while lo < hi {
            let mid = (lo + hi + 1) >> 1
            if transitions[mid].epochSec <= ts {
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        return lo
    }
}
