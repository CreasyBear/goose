import Foundation
import StrandAnalytics
import StrandCore
import WhoopStore

/// Day-scoped daytime stress for Android: DST-safe UTC epoch keying mapped via `HostTimeZone`,
/// actual sleep-anchored waking windows, adaptive 30s MG coverage gate, and no-gravity exertion masking.
public enum CoreStress {
    public struct Hour: Encodable {
        public var hour: Int, startTs: Int, level: Double?, meanHR: Double?, rmssd: Double?, masked: Bool
        public var maskReason: String?
        init(_ p: DaytimeStress.HourPoint) {
            hour = p.hour; startTs = p.startTs; level = p.level; meanHR = p.meanHR; rmssd = p.rmssd
            masked = p.maskedForActivity
            maskReason = p.maskReason?.rawValue
        }
    }

    public struct Output: Encodable {
        public var hours: [Hour], timeline: [Hour]
        public var sustainedHigh: Bool, sustainedRun: Int, dayMean: Double?, peak: Hour?
        public var activityMaskedHours: Int, highStressMinutes: Int, hrOnlyFallback: Bool
        public var usesPersonalBaseline: Bool
        public var windowStartTs: Int?, windowEndTs: Int?
        public var windowSource: String, densityMode: String
    }

    /// The union heart-rate fingerprint of today so far; empty when nothing could be read.
    public static func fingerprint(reader: StoreReader, now: Date = Date(), calendar: Calendar? = nil) async -> String {
        let start = calendar.map { Int($0.startOfDay(for: now).timeIntervalSince1970) }
            ?? HostTimeZone.startOfDayEpoch(for: now)
        return await reader.hrFingerprintUnion(from: start, to: Int(now.timeIntervalSince1970))
    }

    @MainActor
    public static func day(reader: StoreReader, personalBaseline: Bool,
                           day dayKeyArg: String? = nil,
                           now: Date = Date(),
                           calendar: Calendar? = nil) async -> Output {
        let todayKey = HostTimeZone.dayKey(for: now)
        let targetDay = (dayKeyArg?.isEmpty == false) ? dayKeyArg! : todayKey
        guard let bounds = HostTimeZone.dayBoundsEpoch(forDayKey: targetDay) else {
            return output(.empty, personal: false)
        }
        let nowTs = Int(now.timeIntervalSince1970)
        let from = bounds.start
        let to = targetDay == todayKey ? min(bounds.end - 1, nowTs) : (bounds.end - 1)
        guard to >= from else { return output(.empty, personal: false) }

        let hr = await reader.hrSamples(from: from, to: to, limit: 200_000)
        guard hr.count >= DaytimeStress.minBanked30sHRSamples else {
            return output(.empty, personal: false)
        }
        let rr = await reader.rrIntervals(from: from, to: to, limit: 200_000)
        let gravity = await reader.gravitySamplesUnion(from: from, to: to, limit: 200_000)

        let sessions = await reader.allSleepSessions(from: from - 43_200, to: to + 43_200)
        let sleepIntervals: [(start: Int, end: Int)] = sessions.compactMap { s in
            let sStart = s.effectiveStartTs
            guard s.endTs > sStart, s.endTs >= from - 900, sStart <= to else { return nil }
            return (start: sStart, end: s.endTs)
        }
        let workouts = await reader.rawWorkoutRows(from: from - 3_600, to: to + 3_600,
                                                   dismissedDetectedSpans: [])
        let workoutSpans: [Range<Int>] = workouts.compactMap { w in
            w.endTs > w.startTs ? (w.startTs..<w.endTs) : nil
        }
        let rhrMap = await reader.restingHrByDay(fromDay: targetDay, toDay: targetDay)
        let restingHR = rhrMap[targetDay]
        let maxHR = CoreAnalysis.passHRmax(overrideBpm: 0, age: StrainScorer.defaultAge,
                                           store: reader.store).bpm

        let mode: DaytimeStress.ScoringMode
        if personalBaseline {
            if let calendar {
                mode = await DaytimeStressMode.selected(repo: reader,
                                                        startOfToday: Date(timeIntervalSince1970: TimeInterval(from)),
                                                        calendar: calendar,
                                                        personalBaseline: true)
            } else {
                mode = await DaytimeStressMode.selected(repo: reader,
                                                        dayKey: targetDay,
                                                        personalBaseline: true)
            }
        } else {
            mode = .dayRelative
        }

        let result = DaytimeStress.analyze(
            hr: hr, rr: rr, gravity: gravity,
            tzOffsetSeconds: HostTimeZone.offsetSec(forEpoch: from),
            mode: mode,
            includeTimeline: true,
            sleepIntervals: sleepIntervals,
            workoutSpans: workoutSpans,
            restingHR: restingHR,
            maxHR: maxHR,
            offsetForEpoch: { HostTimeZone.offsetSec(forEpoch: $0) }
        )
        if case .baselineRelative = mode { return output(result, personal: true) }
        return output(result, personal: false)
    }

    static func output(_ r: DaytimeStress.Result, personal: Bool) -> Output {
        Output(hours: r.hours.map(Hour.init), timeline: r.timeline.map(Hour.init), sustainedHigh: r.sustainedHigh,
               sustainedRun: r.sustainedRun, dayMean: r.dayMean, peak: r.peak.map(Hour.init),
               activityMaskedHours: r.activityMaskedHours, highStressMinutes: r.highStressMinutes,
               hrOnlyFallback: r.hrOnlyFallback, usesPersonalBaseline: personal,
               windowStartTs: r.windowStartTs, windowEndTs: r.windowEndTs,
               windowSource: r.windowSource.rawValue, densityMode: r.densityMode.rawValue)
    }
}
