import Foundation
import StrandAnalytics
import WhoopStore

/// Activity detection in the daily pass and the ONE resolver every surface reads (fork decision 2026-10-31):
/// the Today prompt, the inbox rows, the logging sheet's suggestions and the notifications all ask
/// `ActivitySuggestions.resolve`, so an answer given in one place is the answer everywhere and a span is
/// never offered twice. Suggestions are shown, never scored.
package enum ActivitySuggestions {

    /// How many days the inbox lists.
    package static let listDays = 14
    /// A suggestion is asked about only once the stored data reaches this far past its end. By then it can no
    /// longer grow: the walk track waits out `walkStopMinutes`, the heart-rate track `joinGapMinutes`.
    package static let settleSeconds = 15 * 60
    /// Newest minute the last `refresh` read, by device. The stored spans end where their data ended, so the wait
    /// is measured here and not on the clock: a span computed mid-walk looks finished as time passes.
    static func dataThroughCursor(_ deviceId: String) -> String { "activityCandidates.dataThrough:" + deviceId }
    /// Share of a suggestion a logged workout must cover for the suggestion to count as logged.
    package static let loggedCoverage = 0.5

    package enum State: Equatable, Sendable {
        case open
        case answered(ActivitySuggestionAnswer.Answer)
        /// A workout from any source already covers it, so it is never asked about.
        case logged
    }

    package struct Suggestion: Equatable, Sendable, Identifiable {
        package let track: ActivityCandidates.Track
        package let start: Int
        package let end: Int
        package let avgBpm: Int?
        package let load: Double
        package let kinds: [ActivityDetectionScore.Kind]
        package let ruleVersion: String
        package let state: State
        /// Whether it is asked about at the wearer's level (`ActivityCandidates.Candidate.asks`).
        package let asks: Bool
        /// Newest minute of data the suggestion was computed against; nil before a refresh recorded one.
        package let dataThrough: Int?

        package var id: String { "\(track.rawValue):\(start)" }
        package var durationMinutes: Int { (end - start) / 60 }
        package var likelyKind: ActivityDetectionScore.Kind { kinds.first ?? .other }
        /// Whether the data already reaches `settleSeconds` past its end.
        package func isSettled(now: Int) -> Bool { end + settleSeconds <= min(now, dataThrough ?? now) }
    }

    package struct Settings: Equatable, Sendable {
        package var level: ActivityCandidates.Level
        package var walks: Bool
        package init(level: ActivityCandidates.Level = .balanced, walks: Bool = true) {
            self.level = level
            self.walks = walks
        }
    }

    /// Every stored suggestion with its state. `legacyDismissed` are the spans the old Today card was told
    /// to forget; they stay forgotten. Walk suggestions are left out when walks are switched off.
    package static func resolve(candidates: [ActivityCandidateRow], answers: [ActivitySuggestionAnswer],
                               workouts: [WorkoutRow], legacyDismissed: [Range<Int>] = [],
                               settings: Settings, dataThrough: Int? = nil) -> [Suggestion] {
        let logged = workouts.filter { WorkoutSource.classify($0.source) != .detected && $0.endTs > $0.startTs }
        return candidates.compactMap { row in
            guard let track = ActivityCandidates.Track(rawValue: row.track), row.endTs > row.startTs else { return nil }
            if track == .walk, !settings.walks { return nil }
            if legacyDismissed.contains(where: { $0.lowerBound < row.endTs && row.startTs < $0.upperBound }) { return nil }
            let length = Double(row.endTs - row.startTs)
            let covered = logged.contains { w in
                Double(max(0, min(w.endTs, row.endTs) - max(w.startTs, row.startTs))) / length >= loggedCoverage
            }
            let state: State
            let own = self.answers(answers, track: track == .walk ? .walk : .heartRate, start: row.startTs, end: row.endTs)
            if let a = own.max(by: { $0.answeredAtTs < $1.answeredAtTs }) {
                state = .answered(a.answer)
            } else {
                state = covered ? .logged : .open
            }
            let candidate = ActivityCandidates.Candidate(
                track: track, start: row.startTs, end: row.endTs, avgBpm: row.avgBpm, peakBpm: row.peakBpm,
                load: row.load, cadence: row.cadence, locomotionShare: row.locomotionShare, kinds: [])
            return Suggestion(track: track, start: row.startTs, end: row.endTs, avgBpm: row.avgBpm, load: row.load,
                              kinds: row.kinds.compactMap(ActivityDetectionScore.Kind.init(rawValue:)),
                              ruleVersion: row.ruleVersion, state: state, asks: candidate.asks(at: settings.level),
                              dataThrough: dataThrough)
        }
    }

    /// The answers a span resolves to: those of its track over the same stretch, not only those with its exact
    /// start. A new rule can move a start or join two spans, and what the wearer said still stands.
    package static func answers(_ all: [ActivitySuggestionAnswer], track: ActivitySuggestionAnswer.Track,
                               start: Int, end: Int) -> [ActivitySuggestionAnswer] {
        all.filter { $0.track == track && $0.candidateStartTs < end && $0.candidateEndTs > start }
    }

    /// What the Today prompt and a notification ask about: open suggestions above the level that are settled,
    /// newest first. `snoozed` are ids the wearer put off with "Later" in this launch.
    package static func toAsk(_ all: [Suggestion], now: Int, snoozed: Set<String> = []) -> [Suggestion] {
        all.filter { $0.state == .open && $0.asks && $0.isSettled(now: now) && !snoozed.contains($0.id) }
            .sorted { $0.start > $1.start }
    }

    /// The inbox rows: the last `listDays` days, open first (newest first), then answered and logged ones.
    package static func inbox(_ all: [Suggestion], now: Int) -> [Suggestion] {
        let recent = all.filter { $0.end > now - listDays * 86_400 && $0.isSettled(now: now) }
        let open = recent.filter { $0.state == .open }.sorted { $0.start > $1.start }
        let rest = recent.filter { $0.state != .open }.sorted { $0.start > $1.start }
        return open + rest
    }

    /// The logging sheet's chips for a day: every open suggestion of that day, below the level too, so a
    /// wearer logging by hand can pick the span the detector saw.
    package static func forSheet(_ all: [Suggestion], dayStart: Int, dayEnd: Int) -> [Suggestion] {
        all.filter { $0.state == .open && $0.start < dayEnd && $0.end > dayStart }.sorted { $0.start < $1.start }
    }

    /// What the last `refresh` of this device saw, for `resolve`.
    package static func dataThrough(store: WhoopStore, deviceId: String) async throws -> Int? {
        try await store.cursor(dataThroughCursor(deviceId))
    }

    /// The answer row for a suggestion, with what was shown and when.
    package static func answer(_ s: Suggestion, _ answer: ActivitySuggestionAnswer.Answer, sport: String?,
                              origin: ActivitySuggestionAnswer.Origin, shownAt: Int?, now: Int,
                              workout: ActivitySuggestionAnswer.WorkoutKey?) -> ActivitySuggestionAnswer {
        ActivitySuggestionAnswer(
            track: s.track == .walk ? .walk : .heartRate, candidateStartTs: s.start, candidateEndTs: s.end,
            answer: answer, sport: sport, origin: origin, shownKind: s.likelyKind.rawValue, shownScore: s.load,
            modelVersion: s.ruleVersion, startWeightVersion: ActivityCandidates.ruleVersion,
            shownAtTs: shownAt, answeredAtTs: now, workout: workout)
    }

    // MARK: - Daily pass

    /// The stored switch for activity detection (the same key the old Today card used, so a wearer who had
    /// it on keeps it on). Off, the pass computes nothing and every surface stays empty.
    package static let enabledKey = "noopAutoDetectWorkouts"
    package static let walksKey = "noop.activityDetection.walks"
    package static let levelKey = "noop.activityDetection.level"
    package static let notificationsKey = "noop.activityDetection.notifications"

    /// How many recent days every pass recomputes. Older days of the window are recomputed only when the
    /// rule changed, since their data no longer moves.
    package static let refreshDays = 3

    /// Recomputes the suggestions of the recent days (`GooseDay`) from the stored minutes and writes them. Each day reads
    /// only the two weeks before it for the everyday level and the resting heart rate measured that morning
    /// (else the day before), so a day's suggestions never depend on a later day.
    @discardableResult
    package static func refresh(store: WhoopStore, deviceId: String, computedId: String, hrMax: Int, now: Int)
        async throws -> [ActivityCandidates.Candidate] {
        let today = GooseDay(of: now)
        func start(daysAgo: Int) -> Int { today.adding(-daysAgo)?.span?.lowerBound ?? now - daysAgo * 86_400 }
        let windowStart = start(daysAgo: listDays - 1)
        let stored = try await store.activityCandidates(deviceId: deviceId, from: windowStart, to: now + 1)
        let stale = stored.isEmpty || stored.contains { $0.ruleVersion != ActivityCandidates.ruleVersion }
        let daysBack = (stale ? listDays : refreshDays) - 1

        let readFrom = start(daysAgo: daysBack) - 14 * 86_400
        let minutes = try await activityMinutes(store: store, deviceId: deviceId, computedId: computedId,
                                                from: readFrom, to: now + 1)
        let restingByDay = try await restingByDay(store: store, deviceId: deviceId, computedId: computedId,
                                                  from: GooseDay(of: readFrom).iso, to: today.iso)

        var found: [ActivityCandidates.Candidate] = []
        for back in (0...daysBack).reversed() {
            guard let day = today.adding(-back), let span = day.span,
                  let rest = restingByDay[day.iso] ?? day.adding(-1).flatMap({ restingByDay[$0.iso] }) else { continue }
            let dayMinutes = day.only(slice(minutes, span.lowerBound, span.upperBound)) { $0.ts }
            let everyday = ActivityCandidates.everydayHRR(history: slice(minutes, span.lowerBound - 14 * 86_400, span.lowerBound),
                                                          restingHR: rest, hrMax: hrMax)
            found += ActivityCandidates.candidates(dayMinutes, restingHR: rest, hrMax: hrMax, everydayHRR: everyday)
        }
        try await store.replaceActivityCandidates(deviceId: deviceId, from: start(daysAgo: daysBack), to: now + 1,
                                                  rows: found.map { row($0, deviceId: deviceId) })
        if let newest = minutes.last?.ts { try await store.setCursor(dataThroughCursor(deviceId), newest) }
        return found
    }

    /// The stored row of a computed candidate.
    package static func row(_ c: ActivityCandidates.Candidate, deviceId: String) -> ActivityCandidateRow {
        ActivityCandidateRow(deviceId: deviceId, track: c.track.rawValue, startTs: c.start, endTs: c.end,
                             ruleVersion: ActivityCandidates.ruleVersion, avgBpm: c.avgBpm, peakBpm: c.peakBpm,
                             load: c.load, cadence: c.cadence, locomotionShare: c.locomotionShare,
                             kinds: c.kinds.map(\.rawValue))
    }

    /// Resting heart rate by day: what the daily pass computed, else what the strap's own rows carry (an
    /// imported day), so a day the pass has not scored yet is not skipped.
    static func restingByDay(store: WhoopStore, deviceId: String, computedId: String,
                             from: String, to: String) async throws -> [String: Int] {
        var out: [String: Int] = [:]
        for d in try await store.dailyMetrics(deviceId: deviceId, from: from, to: to) { out[d.day] = d.restingHr ?? out[d.day] }
        for d in try await store.dailyMetrics(deviceId: computedId, from: from, to: to) where d.restingHr != nil {
            out[d.day] = d.restingHr
        }
        return out
    }

    /// The minutes the tracks read: heart rate where at least 30 seconds were measured, the strap's step
    /// minutes where a step stream exists, and sleep from the stored sessions.
    static func activityMinutes(store: WhoopStore, deviceId: String, computedId: String,
                                from: Int, to: Int) async throws -> [ActivityCandidates.Minute] {
        let hr = try await store.hrBuckets(deviceId: deviceId, from: from, to: to, bucketSeconds: 60)
        let steps = try await store.stepMinutes(deviceId: deviceId, from: from, to: to)
        var sleep: [(start: Int, end: Int)] = []
        for id in Set([deviceId, computedId]) {
            sleep += try await store.sleepSessions(deviceId: id, from: from - 86_400, to: to, limit: 10_000)
                .map { ($0.startTs, $0.endTs) }
        }
        sleep.sort { $0.start < $1.start }
        let bpmByMinute = Dictionary(hr.filter { $0.sampleSeconds >= 30 }.map { ($0.ts, $0.bpm) },
                                     uniquingKeysWith: { a, _ in a })
        let stepByMinute = Dictionary(steps.map { ($0.ts, $0) }, uniquingKeysWith: { a, _ in a })
        var sleepIndex = 0
        return Set(bpmByMinute.keys).union(stepByMinute.keys).sorted().map { ts in
            while sleepIndex < sleep.count, sleep[sleepIndex].end <= ts { sleepIndex += 1 }
            let asleep = sleep[sleepIndex...].prefix { $0.start <= ts }.contains { ts < $0.end }
            let st = stepByMinute[ts]
            return ActivityCandidates.Minute(ts: ts, bpm: bpmByMinute[ts], steps: st?.steps,
                                             walkSeconds: st?.walkSeconds, runSeconds: st?.runSeconds,
                                             classSeconds: st?.classSeconds, asleep: asleep)
        }
    }

    static func slice(_ minutes: [ActivityCandidates.Minute], _ from: Int, _ to: Int) -> [ActivityCandidates.Minute] {
        func first(_ bound: Int) -> Int {
            var lo = 0, hi = minutes.count
            while lo < hi { let mid = (lo + hi) / 2; if minutes[mid].ts >= bound { hi = mid } else { lo = mid + 1 } }
            return lo
        }
        return Array(minutes[first(from) ..< first(to)])
    }
}
