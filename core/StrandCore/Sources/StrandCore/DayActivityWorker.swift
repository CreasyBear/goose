import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// THE measure of what was done on a day: strain, steps, energy, sessions, and the bouts the strap saw. The daily pass and the quick
/// refresh of today both ask here, and `LiveEffortScore` counts the same hours. Sleep, Recovery and Rest are the night's, not the day's.
///
/// ```
/// CONTRACT
///   Before:   every read of a day's readings can be repeated: nothing here writes.
///   Always:   a day is the one of `GooseDay`, from 04:00 to 04:00 where the wearer was. A reading, a step and a session count on one day
///             and never on two, also on a journey and when the clocks change.
///   After:    there is an answer for every day that was asked for. A day whose time was read again has the figures of all the readings
///             there are. Any other day has what is stored, and so has a day of which fewer readings are left than stand behind that.
///   Failure:  a read that fails throws, and nobody gets a part. What could not be read is not absent, so the caller writes nothing.
/// ```
///
/// Large folds of raw samples run here and never on the UI actor.
public actor DayActivityWorker {
    public static let pageSize = 10_000
    /// A strap that sent no step reading for this long was not worn.
    static let stepHoleSeconds = 1_800
    /// A day began with a sleep before recipe 40, and this said with which. Nothing reads it any more. A pass takes it out of the days
    /// it writes.
    static let retiredOnsetKey = "day_cycle_onset_ts"

    public init() {}

    public struct Day: Sendable {
        /// What is known of the day: its night from this pass, or the row that is stored.
        public let row: DailyMetric
        /// The sleeps of its night as this pass found them. Nil takes the stored ones.
        public let sleeps: [CachedSleepSession]?
        /// The strap that the day is from.
        public let owner: String
        /// This pass read the day's night, because something about the day has moved.
        public let isRead: Bool
        /// Some of its readings are gone, so what is stored stands unless there is more now (`DailyAnalysis.StoredDays`).
        public let stays: Bool

        public init(row: DailyMetric, sleeps: [CachedSleepSession]?, owner: String, isRead: Bool, stays: Bool = false) {
            (self.row, self.sleeps, self.owner, self.isRead, self.stays) = (row, sleeps, owner, isRead, stays)
        }
    }

    /// What every day is measured with. A figure that can change over the years is by day.
    public struct Inputs: Sendable {
        /// The straps that can count steps, the lowest number first.
        public var straps: [(owner: String, priority: Int)]
        /// Whose heart rate counts beside that of the day's own strap, the first one first.
        public var heartRateOwners: [String]
        /// The recorded and imported sessions.
        public var workouts: [WorkoutRow]
        /// Their time, in which heart rate below 50 % of the reserve counts toward strain (#2438).
        public var effortWorkoutSpans: [Range<Int>]
        public var dismissedBouts: [Range<Int>] = []
        public var strengthSessions: [StrengthEffort.Session] = []
        public var editedSleeps: [CachedSleepSession] = []
        public var profile: UserProfile
        public var weightByDay: [String: Double] = [:]
        /// No entry means there is no maximum, and then no strain.
        public var maxHRByDay: [String: MaxHeartRate.Resolved]
        /// Every measured night, for a day whose own night has no resting rate (`RestingHeartRate`).
        public var restingByDay: [String: Double] = [:]
        public var peakMETByDay: [String: Double] = [:]
        public var now: Int

        public init(straps: [(owner: String, priority: Int)], heartRateOwners: [String], workouts: [WorkoutRow],
                    effortWorkoutSpans: [Range<Int>], profile: UserProfile, maxHRByDay: [String: MaxHeartRate.Resolved], now: Int) {
            self.straps = straps; self.heartRateOwners = heartRateOwners; self.workouts = workouts
            self.effortWorkoutSpans = effortWorkoutSpans; self.profile = profile; self.maxHRByDay = maxHRByDay; self.now = now
        }
    }

    public struct Activity: Sendable {
        public var strain: Double?
        public var steps: Int?
        public var activeKcal: Double?
        /// The seconds of heart rate that strain and energy rest on.
        public var coverageSeconds: Int?
        /// The sessions that began on the day. Nil when nobody can say: no reading, or no maximum heart rate to find one with.
        public var sessions: Int?
        /// What the strap saw, when the day was measured now.
        public var bouts: [ExerciseSession] = []
        public var funnel: WorkoutDetector.DetectionFunnel?

        init() {}

        init(stored row: DailyMetric) {
            strain = row.strain; steps = row.steps; activeKcal = row.activeKcalEst
            coverageSeconds = row.energyCoverageSeconds; sessions = row.exerciseCount
        }

        /// The night of `row` with this day.
        public func applied(to row: DailyMetric) -> DailyMetric {
            DailyMetric(day: row.day, totalSleepMin: row.totalSleepMin, efficiency: row.efficiency,
                        deepMin: row.deepMin, remMin: row.remMin, lightMin: row.lightMin,
                        disturbances: row.disturbances, restingHr: row.restingHr, avgHrv: row.avgHrv,
                        recovery: row.recovery, strain: strain, exerciseCount: sessions,
                        spo2Pct: row.spo2Pct, skinTempDevC: row.skinTempDevC, respRateBpm: row.respRateBpm,
                        steps: steps, activeKcalEst: activeKcal, spo2Red: row.spo2Red,
                        spo2Ir: row.spo2Ir, avgSdnn: row.avgSdnn, energyCoverageSeconds: coverageSeconds,
                        skinTempC: row.skinTempC, sleepHrOnly: row.sleepHrOnly)
        }
    }

    // MARK: - The measure

    public func measure(_ days: [Day], with inputs: Inputs, store: WhoopStore,
                        trace: (@Sendable (String) -> Void)? = nil) async throws -> [String: Activity] {
        await acquire()
        defer { release() }
        try Task.checkCancellation()
        let read = Set(days.filter(\.isRead).map(\.row.day))
        let asleep = try await sleeps(of: days, inputs: inputs, store: store)
        var measured: [String: Activity] = [:]
        for day in days {
            try Task.checkCancellation()
            let key = day.row.day, stored = Activity(stored: day.row)
            // The night of the next date reads all the time of this day too, so whatever came in for that time since shows there.
            guard let date = GooseDay(iso: key), day.isRead || date.adding(1).map({ read.contains($0.iso) }) == true else {
                measured[key] = stored
                continue
            }
            do {
                let ranges = date.ranges(until: inputs.now)
                var now = try await effort(of: day, in: ranges, inputs: inputs, store: store)
                now.steps = try await steps(of: day, in: ranges, isOpen: date.span.map { inputs.now < $0.upperBound } ?? false,
                                            asleep: asleep, inputs: inputs, store: store, trace: trace)
                measured[key] = day.isRead && !day.stays ? now : Self.fuller(now, stored, stays: day.stays)
            } catch {
                if !(error is CancellationError) { trace?("dayActivity day=\(key) status=error error=databaseRead") }
                throw error
            }
        }
        return measured
    }

    /// What stands for a day that was not scored again from its own readings: what was found now, when at least as much stands behind it.
    /// A day whose readings are partly gone keeps its figures, and the higher strain, because each of the two saw a part of the day.
    private static func fuller(_ now: Activity, _ stored: Activity, stays: Bool) -> Activity {
        let isEmpty = stored.strain == nil && stored.steps == nil && stored.activeKcal == nil
        guard let found = now.coverageSeconds, found >= stored.coverageSeconds ?? (isEmpty ? 0 : .max) else {
            var kept = stored
            if stays { kept.strain = StrainScorer.effectiveEffort(live: now.strain, stored: stored.strain) }
            return kept
        }
        guard stays else { return now }
        var next = now
        next.strain = StrainScorer.effectiveEffort(live: now.strain, stored: stored.strain)
        next.steps = now.steps ?? stored.steps
        return next
    }

    /// Strain, energy, bouts and sessions.
    private func effort(of day: Day, in ranges: [Range<Int>], inputs: Inputs, store: WhoopStore) async throws -> Activity {
        let key = day.row.day
        let owners = ([day.owner] + inputs.heartRateOwners).reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
        let resting = day.row.restingHr.map(Double.init) ?? RestingHeartRate.forDay(key, nights: inputs.restingByDay)?.bpm
        let maxHR = inputs.maxHRByDay[key]?.bpm
        // The body the wearer had on the day, not the one they have now.
        var profile = inputs.profile
        profile.weightKg = inputs.weightByDay[key] ?? profile.weightKg
        let peakMET = EnergyModelRefresh.peakMET(on: key, in: inputs.peakMETByDay)
        func touches(_ span: Range<Int>) -> Bool { ranges.contains { $0.overlaps(span) } }
        let spans = inputs.effortWorkoutSpans.filter(touches), dismissed = inputs.dismissedBouts.filter(touches)
        let strength = StrengthEffort.load(inputs.strengthSessions, startingIn: ranges)

        // The count and the newest moment of each strap's heart rate witness it, so yesterday is worked out once and not on every pass (#2293).
        var witness: [String] = []
        for owner in owners {
            for range in ranges {
                let hr = try await store.hrFingerprint(deviceId: owner, from: range.lowerBound, to: range.upperBound - 1)
                let motion = try await store.stepDiagnosticMotionCounts(deviceId: owner, from: range.lowerBound, to: range.upperBound)
                witness.append("\(owner)=\(range.lowerBound):\(hr.count):\(hr.maxTs):\(motion.gravity)")
            }
        }
        func list(_ spans: [Range<Int>]) -> String { spans.map { "\($0.lowerBound)-\($0.upperBound)" }.sorted().joined(separator: ",") }
        let signature = [witness.joined(separator: ","), "rhr=\(resting.map { "\($0)" } ?? "nil")", "max=\(maxHR.map { "\($0)" } ?? "nil")",
                         "met=\(peakMET.map { "\($0)" } ?? "nil")", "workouts=\(list(spans))", "dismissed=\(list(dismissed))",
                         profile.cacheKey, "strength=\(strength.bitPattern)"].joined(separator: "|")
        var activity: Activity
        if let hit = efforts[key], hit.signature == signature {
            counts.effortHits += 1
            activity = hit.activity
        } else {
            counts.effortMisses += 1
            let hr = try await heartRate(of: owners, in: ranges, store: store)
            // Without a maximum heart rate no bout can be found, so there is nothing to read the movement for.
            let gravity: [GravitySample] = try await maxHR == nil || hr.isEmpty ? [] : movement(of: owners, in: ranges, store: store)
            let effort = AnalyticsEngine.dayEffort(hr: hr, gravity: gravity, restingHR: resting, maxHR: maxHR, profile: profile,
                                                   peakMET: peakMET, workoutSpans: spans, dismissedBouts: dismissed,
                                                   strengthLoad: strength)
            let energy = AnalyticsEngine.dayEnergy(hr: hr, profile: profile, maxHR: maxHR, restingHR: resting)
            activity = Activity()
            activity.strain = effort.strain; activity.bouts = effort.bouts; activity.funnel = effort.funnel
            activity.activeKcal = energy.kcal; activity.coverageSeconds = energy.coverageSeconds
            efforts[key] = (signature, activity)
        }
        activity.sessions = sessions(beginningIn: ranges, bouts: activity.bouts, dismissed: dismissed, workouts: inputs.workouts,
                                     canFind: maxHR != nil && activity.coverageSeconds != nil)
        return activity
    }

    /// A session counts on the day it begins, and a bout that is part of a recorded session is that session.
    private func sessions(beginningIn ranges: [Range<Int>], bouts: [ExerciseSession], dismissed: [Range<Int>],
                          workouts: [WorkoutRow], canFind: Bool) -> Int? {
        func begins(_ start: Int) -> Bool { ranges.contains { $0.contains(start) } }
        let recorded = workouts.filter { begins($0.startTs) }.map { $0.startTs ..< max($0.startTs, $0.endTs) }
        let found = bouts.map { $0.start ..< $0.end }.filter { bout in
            begins(bout.lowerBound) && !dismissed.contains { $0.overlaps(bout) }
                && !workouts.contains { $0.startTs < bout.upperBound && bout.lowerBound < $0.endTs }
        }
        let count = Set(recorded + found).count
        return canFind || count > 0 ? count : nil
    }

    /// One reading a second. Two straps on one body have the same heart, so where both read, the first one counts.
    private func heartRate(of owners: [String], in ranges: [Range<Int>], store: WhoopStore) async throws -> [HRSample] {
        var byMoment: [Int: HRSample] = [:]
        for owner in owners {
            for range in ranges {
                try Task.checkCancellation()
                for row in try await store.hrSamples(deviceId: owner, from: range.lowerBound, to: range.upperBound - 1, limit: Int.max)
                where byMoment[row.ts] == nil { byMoment[row.ts] = row }
            }
        }
        return byMoment.values.sorted { $0.ts < $1.ts }
    }

    /// The movement of one wrist: that of the first strap that has any. Two straps do not lie the same way, and a change from the one to
    /// the other would look like a move.
    private func movement(of owners: [String], in ranges: [Range<Int>], store: WhoopStore) async throws -> [GravitySample] {
        for owner in owners {
            var rows: [GravitySample] = []
            for range in ranges {
                try Task.checkCancellation()
                rows += try await store.gravitySamples(deviceId: owner, from: range.lowerBound, to: range.upperBound - 1, limit: Int.max)
            }
            if !rows.isEmpty { return rows }
        }
        return []
    }

    // MARK: - Steps

    /// Nil when no strap counted. `isOpen`: the day goes on.
    private func steps(of day: Day, in ranges: [Range<Int>], isOpen: Bool, asleep: [SleepSession], inputs: Inputs, store: WhoopStore,
                       trace: (@Sendable (String) -> Void)?) async throws -> Int? {
        let key = day.row.day
        var priorities = Dictionary(inputs.straps.map { ($0.owner, $0.priority) }, uniquingKeysWith: min)
        priorities[day.owner] = priorities[day.owner] ?? priorities.values.min() ?? 0
        var segments: [PhysiologicalSteps.OwnerSegment] = []
        for range in ranges {
            let stretches = try await coverage(of: priorities, in: range, store: store)
            segments += PhysiologicalSteps.ownerSegments(in: range, coverage: stretches, fallbackOwner: day.owner)
        }
        guard !segments.isEmpty else { return nil }
        let owners = segments.enumerated().map { index, segment in
            "\(segment.owner):\(segment.onset)-\(isOpen && index == segments.count - 1 ? 0 : segment.endExclusive)"
        }.joined(separator: ",")
        var revisions: [String] = []
        for segment in segments {
            revisions.append(await store.stepDataRevisionSignature(deviceId: segment.owner, from: segment.onset, to: segment.endExclusive))
        }
        let sleeps = asleep.filter { sleep in ranges.contains { sleep.end > $0.lowerBound && sleep.start < $0.upperBound } }
            .sorted { $0.start < $1.start }
        let slept = sleeps.map { sleep in
            "\(sleep.start)-\(sleep.end):" + sleep.stages.sorted { $0.start < $1.start }
                .map { "\($0.start)-\($0.end)=\($0.stage)" }.joined(separator: ":")
        }.joined(separator: "|")
        let signature = "\(owners)|revisions=\(revisions.joined(separator: "|"))|sleeps=\(slept)"
        let counted: CountedSteps
        if let hit = stepCounts[key], hit.signature == signature {
            counts.stepHits += 1
            counted = hit
        } else {
            counts.stepMisses += 1
            counted = try await tally(segments, signature: signature, asleep: sleeps, store: store)
            stepCounts[key] = counted
        }
        guard counted.isCounted else { return nil }
        let count = counted.count
        let steps = Int((Double(count.totalTicks) / max(inputs.profile.stepTicksPerStep, 0.5)).rounded())
        trace?("daySteps day=\(key) status=\(isOpen ? "open" : "closed") owner=\(owners) pages=\(counted.pages) samples=\(counted.samples) "
            + "totalTicks=\(count.totalTicks) outside=\(count.acceptedOutsideSleepTicks) "
            + "awakeGap=\(count.acceptedAwakeGapTicks) sleepBout=\(count.acceptedSleepBoutTicks) "
            + "rejectedIsolatedSleep=\(count.rejectedIsolatedSleepTicks) "
            + "rejectedClass=\(count.rejectedActivityClassTicks) "
            + "rejectedImplausible=\(count.rejectedImplausibleTicks) "
            + "gravitySamples=\(count.gravitySamplesAvailable) auxSamples=\(count.auxSamplesAvailable) "
            + "ticksPerStep=\(inputs.profile.stepTicksPerStep) scaledSteps=\(steps)")
        return steps
    }

    /// Where each strap counted. Where more than one did, each has the stretches it counted in and not the time between them, so the
    /// steps of a strap worn at noon are not lost to the one worn in the morning and the evening.
    private func coverage(of priorities: [String: Int], in range: Range<Int>, store: WhoopStore) async throws
        -> [PhysiologicalSteps.OwnerCoverage] {
        var whole: [PhysiologicalSteps.OwnerCoverage] = []
        for (owner, priority) in priorities {
            let span = try await store.stepTimestampCoverage(deviceId: owner, from: range.lowerBound, to: range.upperBound)
            if let first = span.first, let last = span.last {
                whole.append(.init(owner: owner, onset: first, endExclusive: min(last + 1, range.upperBound), priority: priority))
            }
        }
        guard whole.count > 1 else { return whole }
        var stretches: [PhysiologicalSteps.OwnerCoverage] = []
        for strap in whole {
            var first = strap.onset, last = strap.onset
            func close() {
                stretches.append(.init(owner: strap.owner, onset: first, endExclusive: last + 1, priority: strap.priority))
            }
            for sample in try await store.stepSamples(deviceId: strap.owner, from: strap.onset, to: strap.endExclusive - 1, limit: Int.max) {
                if sample.ts - last > Self.stepHoleSeconds { close(); first = sample.ts }
                last = sample.ts
            }
            close()
        }
        return stretches
    }

    private func tally(_ segments: [PhysiologicalSteps.OwnerSegment], signature: String, asleep: [SleepSession],
                       store: WhoopStore) async throws -> CountedSteps {
        var counted = CountedSteps(signature: signature)
        for (index, segment) in segments.enumerated() {
            let hasClasses = try await store.hasStepActivityClasses(
                deviceId: segment.owner, from: segment.onset, to: segment.endExclusive)
            let accumulator = SleepAwareStepCounter.Accumulator(sleepSessions: asleep, hasActivityClasses: hasClasses)
            var samples = 0
            // The counter runs on over 04:00, so the first step of a day is told from the last reading of the day before.
            if index == 0, let before = try await store.stepSampleBefore(deviceId: segment.owner, before: segment.onset) {
                accumulator.acceptPage([before]); samples += 1
            }
            var cursor = segment.onset - 1
            while cursor < segment.endExclusive {
                try Task.checkCancellation()
                let page = try await store.stepSamplesPage(deviceId: segment.owner, afterExclusive: cursor,
                                                           endExclusive: segment.endExclusive, limit: Self.pageSize)
                guard let last = page.last else { break }
                accumulator.acceptPage(page); counted.pages += 1; samples += page.count
                guard last.ts >= cursor else { break }
                cursor = last.ts
                if page.count < Self.pageSize { break }
            }
            let motion = try? await store.stepDiagnosticMotionCounts(
                deviceId: segment.owner, from: segment.onset, to: segment.endExclusive)
            accumulator.observeMotion(gravityCount: motion?.gravity ?? 0, auxCount: motion?.aux ?? 0)
            counted.samples += samples
            if samples >= 2 { counted.isCounted = true }
            counted.count = counted.count.adding(accumulator.finish())
        }
        return counted
    }

    /// Every sleep that lies in the days: as this pass found it, else as it is stored, and always as the user corrected it.
    private func sleeps(of days: [Day], inputs: Inputs, store: WhoopStore) async throws -> [SleepSession] {
        func night(_ sleep: CachedSleepSession) -> String { HostTimeZone.dayKey(forEpoch: sleep.endTs) }
        func session(_ sleep: CachedSleepSession, edit: CachedSleepSession? = nil) -> SleepSession {
            let hours = edit ?? sleep
            return SleepSession(start: hours.effectiveStartTs, end: hours.endTs, efficiency: sleep.efficiency ?? 0,
                                stages: AnalyticsEngine.decodeStages(sleep.stagesJSON), restingHR: sleep.restingHr, avgHRV: sleep.avgHrv)
        }
        let edits = Dictionary(grouping: inputs.editedSleeps, by: night)
        var byNight: [String: [SleepSession]] = [:]
        for day in days {
            guard let sleeps = day.sleeps else { continue }
            let edited = Dictionary((edits[day.row.day] ?? []).map { ($0.startTs, $0) }, uniquingKeysWith: { first, _ in first })
            let detected = Set(sleeps.map(\.startTs))
            byNight[day.row.day] = sleeps.map { session($0, edit: edited[$0.startTs]) }
                + edited.values.filter { !detected.contains($0.startTs) }.map {
                    SleepSession(start: $0.effectiveStartTs, end: $0.endTs, efficiency: 0, stages: [], restingHR: nil, avgHRV: nil)
                }
        }
        let spans = days.compactMap { GooseDay(iso: $0.row.day)?.span }
        guard let from = spans.map(\.lowerBound).min(), let to = spans.map(\.upperBound).max() else { return byNight.values.flatMap { $0 } }
        for strap in inputs.straps.sorted(by: { ($0.priority, $0.owner) < ($1.priority, $1.owner) }) {
            let stored = try await store.sleepSessions(deviceId: strap.owner + "-noop", from: from - 2 * 86_400, to: to, limit: Int.max)
            for (date, rows) in Dictionary(grouping: stored, by: night) where byNight[date] == nil {
                byNight[date] = rows.map { session($0) }
            }
        }
        return byNight.values.flatMap { $0 }
    }

    // MARK: - What was worked out before

    private struct CountedSteps {
        let signature: String
        var count = SleepAwareStepCounter.Count.empty
        var pages = 0, samples = 0
        /// Whether there was a counter to read. A strap without one has no steps, which is not none.
        var isCounted = false
        init(signature: String) { self.signature = signature }
    }

    public struct CacheStats: Sendable, Equatable {
        public var efforts = 0, stepCounts = 0
        public var effortHits = 0, effortMisses = 0, stepHits = 0, stepMisses = 0
    }

    private var efforts: [String: (signature: String, activity: Activity)] = [:]
    private var stepCounts: [String: CountedSteps] = [:]
    private var counts = CacheStats()

    public func invalidateCache() async {
        await acquire()
        defer { release() }
        efforts.removeAll(); stepCounts.removeAll(); counts = CacheStats()
    }

    /// Lets go of the days before `day`, which no pass asks for any more.
    public func forget(before day: String) {
        efforts = efforts.filter { $0.key >= day }
        stepCounts = stepCounts.filter { $0.key >= day }
    }

    public func cacheStats() -> CacheStats {
        var stats = counts
        stats.efforts = efforts.count; stats.stepCounts = stepCounts.count
        return stats
    }

    // Actor reentrancy at database awaits must not interleave two passes over this cache.
    private var computing = false
    private var pending: [CheckedContinuation<Void, Never>] = []

    private func acquire() async {
        if computing {
            await withCheckedContinuation { pending.append($0) }
        } else { computing = true }
    }

    private func release() {
        if pending.isEmpty { computing = false }
        else { pending.removeFirst().resume() }
    }
}

/// The worker writes trace lines; the engine drains them after the awaited computation.
/// A lock also makes the Sendable callback safe if tracing gains another producer.
public final class DayActivityTraceBuffer: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [String] = []
    public init() {}
    public func append(_ line: String) { lock.lock(); defer { lock.unlock() }; storage.append(line) }
    public var lines: [String] { lock.lock(); defer { lock.unlock() }; return storage }
}
