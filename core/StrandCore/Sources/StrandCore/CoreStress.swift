import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// Day-scoped daytime stress for Android: DST-safe UTC epoch keying mapped via `HostTimeZone`,
/// actual sleep-anchored waking windows, adaptive 30s MG coverage gate, and no-gravity exertion masking.
public enum CoreStress {
    public struct Hour: Encodable, Sendable {
        public var hour: Int, startTs: Int, level: Double?, meanHR: Double?, rmssd: Double?, masked: Bool
        public var maskReason: String?
        init(_ p: DaytimeStress.HourPoint) {
            hour = p.hour; startTs = p.startTs; level = p.level; meanHR = p.meanHR; rmssd = p.rmssd
            masked = p.maskedForActivity
            maskReason = p.maskReason?.rawValue
        }
    }

    /// Measured minutes in each band. The three add up to the total. `mediumFrom` and `highFrom` are the limits, of 0 to 3.
    public struct Minutes: Encodable, Sendable {
        public var low, medium, high, total: Int
        public var mediumFrom = DaytimeStress.mediumBandFloor, highFrom = DaytimeStress.highBandFloor
    }

    public struct Output: Encodable, Sendable {
        public var hours: [Hour], timeline: [Hour]
        public var sustainedHigh: Bool, sustainedRun: Int, dayMean: Double?, peak: Hour?
        /// `highStressMinutes` is 0 on a day with nothing measured, for a page that cannot take a missing one yet.
        /// `minutes` is missing then, and `missingReason` says why.
        public var activityMaskedHours: Int, highStressMinutes: Int, hrOnlyFallback: Bool
        public var usesPersonalBaseline: Bool
        public var windowStartTs: Int?, windowEndTs: Int?
        public var windowSource: String, densityMode: String
        public var minutes: Minutes?
        /// Why the day has no figure: a reason of an hour, `invalid_day`, or `not_yet` for a day that has not begun.
        public var missingReason: String?
        /// Why there is no `dayMean` although hours are scored. The hours still show.
        public var dayMeanMissing: MissingFigure? = nil
        /// The hours that were scored, and how many the mean of a day needs. An hour with movement is measured and not
        /// scored.
        public var hoursScored = 0, hoursNeeded = MeasuredEnough.dayHours
        /// The store could not be read. The day is then not empty, but unknown.
        public var error: String?
    }

    /// The union heart-rate fingerprint of today so far; empty when nothing could be read.
    public static func fingerprint(reader: StoreReader, now: Date = Date()) async -> String {
        let (from, to) = LiveEffortScore.window(now: now)
        return await reader.hrFingerprintUnion(from: from, to: to)
    }

    public static func day(reader: StoreReader, personalBaseline: Bool,
                           day dayKeyArg: String? = nil,
                           now: Date = Date()) async -> Output {
        let targetDay = dayKeyArg.flatMap { $0.isEmpty ? nil : $0 } ?? GooseDay(of: now).iso
        guard let date = GooseDay(iso: targetDay), let span = date.span else {
            return output(.empty, personal: false, missing: "invalid_day")
        }
        let from = span.lowerBound, to = min(span.upperBound - 1, Int(now.timeIntervalSince1970))
        guard to >= from else { return output(.empty, personal: false, missing: "not_yet") }
        // The hours asleep, the workouts and the rest and sick days are left out of the figure. Without one of them it would be another.
        let hr: [HRSample], sessions: [CachedSleepSession], workouts: [WorkoutRow], rhrMap: [String: Double]
        let measuredLevel: String?
        var leftOut: Set<String>?
        do {
            measuredLevel = try reader.store.getThrowing(MaxHeartRate.measuredLevelKey)
            hr = date.only(try await reader.hrSamplesChecked(from: from, to: to, limit: 200_000)) { $0.ts }
            sessions = try await reader.allSleepSessionsChecked(from: from - 43_200, to: to + 43_200)
            workouts = try await reader.rawWorkoutRowsChecked(from: from - 3_600, to: to + 3_600, dismissedDetectedSpans: [])
            rhrMap = try await reader.restingHrByDayChecked(fromDay: targetDay, toDay: targetDay)
            // A day too thin to score one hour needs no baseline, and must not say that it used one.
            if personalBaseline && hr.count >= MeasuredEnough.hourMinutes {
                leftOut = try await CoreRead.daysLeftOut(from: DaytimeStressMode.firstBaselineDay(for: targetDay), to: targetDay, reader: reader)
            }
        } catch {
            return output(.empty, personal: false, error: "storeFailed")
        }
        let rr = date.only(await reader.rrIntervals(from: from, to: to, limit: 200_000)) { $0.ts }
        let gravity = date.only(await reader.gravitySamplesUnion(from: from, to: to, limit: 200_000)) { $0.ts }

        let sleepIntervals: [(start: Int, end: Int)] = sessions.compactMap { s in
            let sStart = s.effectiveStartTs
            guard s.endTs > sStart, s.endTs >= from - 900, sStart <= to else { return nil }
            return (start: sStart, end: s.endTs)
        }
        let workoutSpans: [Range<Int>] = workouts.compactMap { w in
            w.endTs > w.startTs ? (w.startTs..<w.endTs) : nil
        }
        let restingHR = rhrMap[targetDay]
        // The user's own maximum, or one from their age. Without either there is none, and it is not made up.
        let profile = CoreAnalysis.loadLastProfile(from: reader.store)
        let maxHR: Double? = profile.age > 0 || profile.hrMaxOverride > 0
            ? CoreAnalysis.passHRmax(overrideBpm: profile.hrMaxOverride, age: profile.age,
                storedLevel: measuredLevel).bpm : nil
        let mode = await DaytimeStressMode.selected(repo: reader, dayKey: targetDay, personalBaseline: leftOut != nil,
                                                    leavingOut: leftOut ?? [])
        let readThrough = await reader.unionLatestHRSampleTs()

        let result = DaytimeStress.analyze(
            hr: hr, rr: rr, gravity: gravity,
            tzOffsetSeconds: HostTimeZone.offsetSec(forEpoch: from),
            mode: mode,
            includeTimeline: true,
            sleepIntervals: sleepIntervals,
            workoutSpans: workoutSpans,
            restingHR: restingHR,
            maxHR: maxHR,
            window: from..<(to + 1),
            readThrough: readThrough,
            offsetForEpoch: { HostTimeZone.offsetSec(forEpoch: $0) }
        )
        if case .baselineRelative = mode { return output(result, personal: true) }
        return output(result, personal: false)
    }

    public static func output(_ r: DaytimeStress.Result, personal: Bool, missing: String? = nil, error: String? = nil) -> Output {
        let nothing = r.scored.isEmpty && error == nil ? missing ?? (r.missingReason ?? .noReadings).rawValue : nil
        return Output(hours: r.hours.map(Hour.init), timeline: r.timeline.map(Hour.init), sustainedHigh: r.sustainedHigh,
               sustainedRun: r.sustainedRun, dayMean: r.dayMean, peak: r.peak.map(Hour.init),
               activityMaskedHours: r.activityMaskedHours, highStressMinutes: r.highStressMinutes,
               hrOnlyFallback: r.hrOnlyFallback, usesPersonalBaseline: personal,
               windowStartTs: r.windowStartTs, windowEndTs: r.windowEndTs,
               windowSource: r.windowSource.rawValue, densityMode: r.densityMode.rawValue,
               minutes: r.scored.isEmpty ? nil : Minutes(low: r.lowStressMinutes, medium: r.mediumStressMinutes,
                                                         high: r.highStressMinutes, total: r.measuredMinutes),
               missingReason: nothing, dayMeanMissing: r.dayMeanMissing, hoursScored: r.scored.count, error: error)
    }
}
