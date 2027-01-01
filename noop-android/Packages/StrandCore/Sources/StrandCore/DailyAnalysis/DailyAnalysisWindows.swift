import Foundation
import WhoopProtocol
import WhoopStore
import StrandAnalytics

extension DailyAnalysis {
    /// The END of the window the sleep pipeline reads for the night that finishes on `dayStart`'s day.
    ///
    /// A PAST day reads through to the next local midnight: the night may end any time before it — late
    /// sleepers, weekend lie-ins, shift workers who wake well after noon. A hard `dayStart + 18h` (6 PM)
    /// bound truncated the read at exactly 18:00 and reported a flat 18:00 wake (#500).
    ///
    /// **#500 follow-up — the half that was left broken.** TODAY kept the 18:00 cap, on the reasoning that
    /// "the store clamps to `now` anyway". That holds only for someone who wakes in the MORNING. A
    /// day-sleeper — asleep ~12:00, awake ~20:00 — is still inside today when they wake, so the cap cut the
    /// read three hours short and reported a flat 18:00 wake for the entire evening. At the next local
    /// midnight the day became PAST, the other branch took over, and the SAME night silently re-scored to
    /// the real time. That is exactly the reported symptom: *"it shows 18:00 every day no matter what time
    /// I wake up, then as soon as it hits 00:01 it updates to the actual wake time."* Not offload lag, not
    /// a stager gate, not clock drift — this bound.
    ///
    /// Today is now capped at `now`, which keeps the only property the old bound was there for — never read
    /// past the present — and is what that original comment already assumed was happening. It stops the
    /// window from asserting that nobody wakes after 6 PM.
    package nonisolated static func sleepReadWindowEnd(dayStart: Int, nowLocalMidnight: Int, now: Int) -> Int {
        sleepReadWindowEnd(dayBounds: dayStart..<(dayStart + 86_400), nowLocalMidnight: nowLocalMidnight, now: now)
    }

    nonisolated static func sleepReadWindowEnd(dayBounds: Range<Int>, nowLocalMidnight: Int, now: Int) -> Int {
        let nextMidnight = dayBounds.upperBound
        return dayBounds.lowerBound < nowLocalMidnight ? nextMidnight : min(nextMidnight, now)
    }

    nonisolated static func sleepReadWindow(dayStart: Int, nowLocalMidnight: Int, now: Int) -> (from: Int, to: Int) {
        sleepReadWindow(dayBounds: dayStart..<(dayStart + 86_400), nowLocalMidnight: nowLocalMidnight, now: now)
    }

    nonisolated static func sleepReadWindow(dayBounds: Range<Int>, nowLocalMidnight: Int, now: Int) -> (from: Int, to: Int) {
        (dayBounds.lowerBound - StreamReadCap.lookbackSeconds,
         sleepReadWindowEnd(dayBounds: dayBounds, nowLocalMidnight: nowLocalMidnight, now: now))
    }

    /// Resolve the first Unix second belonging to `civilDate` in `timeZone`.
    private nonisolated static func startOfDayEpoch(for civilDate: CivilDate, timeZone: TimeZone) -> Int {
        let utcMid = civilDate.utcMidnightEpochSeconds
        func offset(at ts: Int) -> Int {
            timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(ts)))
        }
        let before = offset(at: utcMid - 86_400)
        let after = offset(at: utcMid + 86_400)
        let firstCand = min(utcMid - before, utcMid - after)
        let secondCand = max(utcMid - before, utcMid - after)
        for cand in (firstCand == secondCand ? [firstCand] : [firstCand, secondCand]) {
            if cand + offset(at: cand) == utcMid && (cand - 1) + offset(at: cand - 1) < utcMid {
                return cand
            }
        }
        var lo = firstCand - 7_200
        var hi = secondCand + 7_200
        while lo + 1 < hi {
            let mid = lo + (hi - lo) / 2
            if mid + offset(at: mid) >= utcMid {
                hi = mid
            } else {
                lo = mid
            }
        }
        return hi
    }

    /// Resolve the half-open civil wake-day bounds `[start, end)` for `day` in `timeZone`,
    /// computing next local midnight independently so 23 h and 25 h DST days preserve their exact span.
    package nonisolated static func civilDayBounds(forDayKey day: String, timeZone: TimeZone) -> Range<Int>? {
        guard let date = CivilDate(iso: day),
              let nextDate = date.addingDays(1) else { return nil }
        let start = startOfDayEpoch(for: date, timeZone: timeZone)
        let end = startOfDayEpoch(for: nextDate, timeZone: timeZone)
        guard start < end else { return nil }
        return start..<end
    }

    /// Resolve the half-open civil wake-day bounds `[start, end)` for `day`.
    /// When an explicit captured `offsetSec` is supplied, uses that captured offset's 24 h day;
    /// otherwise queries `HostTimeZone.dayBoundsEpoch` so 23 h / 25 h DST days meet without gap or overlap.
    nonisolated static func civilDayBounds(forDayKey day: String, offsetSec: Int? = nil) -> Range<Int>? {
        if let offsetSec, let start = midnightForDayKey(day, offsetSec: offsetSec) {
            return start..<(start + 86_400)
        }
        if let bounds = HostTimeZone.dayBoundsEpoch(forDayKey: day), bounds.start < bounds.end {
            return bounds.start..<bounds.end
        }
        return nil
    }

    /// Resolve the half-open civil window `[fromStart, toEnd)` spanning `fromDay...toDay`.
    nonisolated static func civilWindowBounds(fromDay: String, toDay: String, offsetSec: Int? = nil) -> Range<Int>? {
        guard let lower = civilDayBounds(forDayKey: fromDay, offsetSec: offsetSec)?.lowerBound,
              let upper = civilDayBounds(forDayKey: toDay, offsetSec: offsetSec)?.upperBound,
              lower < upper else { return nil }
        return lower..<upper
    }

    /// Extract the captured UTC offset (`tz=<offsetSec>`) stored in `DayScanFingerprint.semanticSignature`
    /// so timezone travel never rewrites or shifts historical scored day boundaries across rescans.
    package nonisolated static func recordedTzOffset(fromSemanticSignature signature: String?) -> Int? {
        guard let signature, !signature.isEmpty else { return nil }
        for token in signature.split(separator: "|") where token.hasPrefix("tz=") {
            return Int(token.dropFirst(3))
        }
        return nil
    }

    /// Resolve a scan day's calendar key, midnight start, and UTC offset, preferring a previously
    /// captured offset from `resolvedTzByDay` while preserving `localDay` DST rules for newly
    /// captured days.
    nonisolated static func resolveScanDay(
        daysBefore: Int,
        nowLocalMidnight: Int,
        nowOffset: Int,
        resolvedTzByDay: [String: Int],
        offsetAt: (Int) -> Int = DailyAnalysis.deviceOffset(at:)
    ) -> (day: String, dayStart: Int, dayTzOffset: Int) {
        let local = localDay(daysBefore: daysBefore, nowLocalMidnight: nowLocalMidnight,
                             nowOffset: nowOffset, offsetAt: offsetAt)
        let day = AnalyticsEngine.dayString(local.start, offsetSec: local.offsetSec)
        if let recordedTz = resolvedTzByDay[day],
           let recordedStart = midnightForDayKey(day, offsetSec: recordedTz) {
            return (day: day, dayStart: recordedStart, dayTzOffset: recordedTz)
        }
        return (day: day, dayStart: local.start, dayTzOffset: local.offsetSec)
    }

    /// Resolve the same day index and local offset as the daily scan, including transition days.
    package nonisolated static func sleepReadWindow(forDay day: String, now: Int, tzOffset: Int? = nil) -> (from: Int, to: Int)? {
        let currentOffset = deviceOffset(at: now)
        let midnight = HostTimeZone.dayBoundsEpoch(forDayKey: HostTimeZone.dayKey(forEpoch: now))?.start
            ?? midnightLocal(now, offsetSec: currentOffset)
        if let tzOffset, let bounds = civilDayBounds(forDayKey: day, offsetSec: tzOffset) {
            return sleepReadWindow(dayBounds: bounds, nowLocalMidnight: midnight, now: now)
        }
        if let bounds = civilDayBounds(forDayKey: day, offsetSec: nil) {
            return sleepReadWindow(dayBounds: bounds, nowLocalMidnight: midnight, now: now)
        }
        guard let utcDay = HostTimeZone.utcMidnightEpoch(forDayKey: day) else { return nil }
        let daysBefore = (midnight + currentOffset - utcDay) / 86_400
        let (start, _) = localDay(daysBefore: daysBefore, nowLocalMidnight: midnight, nowOffset: currentOffset)
        return sleepReadWindow(dayStart: start, nowLocalMidnight: midnight, now: now)
    }
    /// The local midnight of the calendar day `daysBefore` days before today, and that day's UTC offset, from
    /// the time-zone rules for the day itself (AI-34). `nowLocalMidnight` is today's local midnight at
    /// `nowOffset`. Resolves the exact local midnight boundary across 23 h / 25 h DST transitions via `offsetAt`
    /// while reading the day's representative offset at noon when midnight is unambiguous.
    /// `offsetAt` is injectable for tests; it returns the UTC offset in force at a unix second.
    nonisolated static func localDay(daysBefore: Int, nowLocalMidnight: Int, nowOffset: Int,
                                     offsetAt: (Int) -> Int = DailyAnalysis.deviceOffset(at:)) -> (start: Int, offsetSec: Int) {
        let localMidnightWall = (nowLocalMidnight + nowOffset) - daysBefore * 86_400
        let offsetBefore = offsetAt(localMidnightWall - 2 * 86_400)
        let offsetAfter = offsetAt(localMidnightWall + 2 * 86_400)
        var candidates = [localMidnightWall - offsetBefore, localMidnightWall - offsetAfter].sorted()
        if candidates.count == 2 && candidates[0] == candidates[1] {
            candidates.removeLast()
        }
        for candidate in candidates where candidate + offsetAt(candidate) == localMidnightWall {
            return (candidate, offsetAt(candidate))
        }
        let naive = nowLocalMidnight - daysBefore * 86_400
        let dayOffset = offsetAt(naive + 43_200)
        return (naive - (dayOffset - nowOffset), dayOffset)
    }

    /// The device's UTC offset in force at a unix second.
    nonisolated static func deviceOffset(at ts: Int) -> Int {
        HostTimeZone.offsetSec(forEpoch: ts)
    }

    /// The UTC offset of a `yyyy-MM-dd` day (at its noon), for the per-day helpers outside the scan loop.
    nonisolated static func utcOffset(forDayKey day: String,
                                      offsetAt: (Int) -> Int = DailyAnalysis.deviceOffset(at:)) -> Int {
        let parts = day.split(separator: "-").compactMap { Int($0) }
        var utc = Calendar(identifier: .gregorian)
        utc.timeZone = TimeZone(secondsFromGMT: 0)!
        guard parts.count == 3,
              let start = utc.date(from: DateComponents(year: parts[0], month: parts[1], day: parts[2])) else {
            return offsetAt(Int(Date().timeIntervalSince1970))
        }
        return offsetAt(Int(start.timeIntervalSince1970) + 43_200)
    }

    /// Floor a unix-seconds timestamp to 00:00:00 of its UTC calendar day. Mirrors the Android
    /// DailyAnalysis.midnightUtc; the floorMod form is correct for any sign.
    package nonisolated static func midnightUtc(_ ts: Int) -> Int { ts - floorMod(ts, 86_400) }

    /// Floor a unix-seconds timestamp to 00:00:00 of its LOCAL calendar day (#277). `offsetSec` is
    /// seconds EAST of UTC. Shift into local time, floor to the local day, shift back:
    /// `ts - floorMod(ts + offsetSec, 86400)`. floorMod keeps the floor correct for negative offsets
    /// and negative timestamps. `offsetSec == 0` reduces exactly to `midnightUtc`. Mirrors the
    /// Android DailyAnalysis.midnightLocal byte-for-byte.
    /// Fixed-UTC `yyyy-MM-dd` parser — the inverse direction of `AnalyticsEngine.dayString`. Cached
    /// because a `DateFormatter` is expensive to build and this is called per scanned day.
    private nonisolated static let dayKeyParser: DateFormatter = {
        let f = DateFormatter()
        f.calendar = Calendar(identifier: .gregorian)
        f.timeZone = TimeZone(secondsFromGMT: 0)
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd"
        return f
    }()

    /// LOCAL midnight (unix seconds) of a `yyyy-MM-dd` key, the exact inverse of
    /// `AnalyticsEngine.dayString(_:offsetSec:)`: that one formats `ts + offsetSec` with a fixed-UTC
    /// formatter, so the local midnight of a key is its UTC midnight minus the offset. nil for a
    /// malformed key, so a caller skips that day rather than deleting an unintended window — the same
    /// nil-tolerant-over-fail-fast rule `dayStartUtcSeconds` follows.
    package nonisolated static func midnightForDayKey(_ day: String, offsetSec: Int) -> Int? {
        guard let d = dayKeyParser.date(from: day) else { return nil }
        return Int(d.timeIntervalSince1970) - offsetSec
    }

    /// The OLDEST day key a `maxDays` scan window covers, as the store's `yyyy-MM-dd` text key. The scan
    /// walks `offset in 0..<maxDays` back from `nowLocalMidnight`, so the oldest day is `maxDays - 1` days
    /// back — the same arithmetic the loop itself does, named once so the per-day-skip preloads read
    /// exactly the window the loop will visit.
    package nonisolated static func dayKeyBound(_ nowLocalMidnight: Int, maxDays: Int, tzOffset: Int) -> String {
        AnalyticsEngine.dayString(nowLocalMidnight - (maxDays - 1) * 86_400, offsetSec: tzOffset)
    }

    package nonisolated static func midnightLocal(_ ts: Int, offsetSec: Int) -> Int {
        ts - floorMod(ts + offsetSec, 86_400)
    }

    /// Euclidean modulo (result has the sign of the divisor) , matches Kotlin/Java Math.floorMod, so
    /// the LOCAL-midnight floor is identical across platforms for any sign of ts/offset. Swift's `%`
    /// is a remainder (sign of the dividend), which would mis-floor negative inputs.
    nonisolated private static func floorMod(_ a: Int, _ b: Int) -> Int {
        let r = a % b
        return (r != 0 && (r < 0) != (b < 0)) ? r + b : r
    }
}
