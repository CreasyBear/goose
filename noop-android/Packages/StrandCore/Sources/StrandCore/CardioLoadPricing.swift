import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

// Moved from the app (Android plan B3 step 4): the cardio lane's per-session load (Banister's TRIMP over heart-rate
// reserve), its ledger and the time-in-zone split. The app's `Repository` owns the memo cache, passes the
// wearer's maximum heart rate and sex, and schedules the passes (`Strand/Data/TrainingCardioLoad.swift`).

package struct TrainingCardioLoad: Equatable, Sendable {
    package enum Source: String, Sendable {
        case noopBand = "noop_band", healthKitWorkout = "healthkit_workout"
        /// Estimated from the session's average heart rate (Banister's original form). Never a measured
        /// load: the history shows it marked as estimated, and no band or comparison reads it.
        case averageHeartRate = "avg_hr"
    }

    package let sessionId: String
    package let trimp: Double
    package let effort: Double
    package let source: Source
    package let coveredMinutes: Int
    package let possibleMinutes: Int

    package init(sessionId: String, trimp: Double, effort: Double, source: Source, coveredMinutes: Int,
                possibleMinutes: Int) {
        self.sessionId = sessionId; self.trimp = trimp; self.effort = effort; self.source = source
        self.coveredMinutes = coveredMinutes; self.possibleMinutes = possibleMinutes
    }

    package var coverage: Double { possibleMinutes > 0 ? Double(coveredMinutes) / Double(possibleMinutes) : 0 }
}

/// What one pricing pass produced: the load per session, plus the sessions it deliberately did not
/// price because another session already described the same minutes of heart rate.
///
/// The distinction matters for the coverage line: a session skipped as a duplicate is not a session
/// with missing data, and counting it as one would report a gap the wearer cannot close.
package struct TrainingCardioLoadResolution: Sendable {
    package var loads: [String: TrainingCardioLoad] = [:]
    /// Sessions whose window was already priced by another session (an unresolved duplicate pair).
    package var duplicateSessionIds: Set<String> = []
    /// Sessions left unpriced because the pass ran out of its heart-rate budget.
    package var deferredSessionIds: Set<String> = []
    /// Sessions without a usable trace, estimated from their average heart rate. Kept apart from `loads`
    /// so nothing that compares or classifies load can read an estimate by accident.
    package var estimates: [String: TrainingCardioLoad] = [:]

    /// Files a load where it belongs: a measured one in `loads`, an estimate in `estimates`.
    package init() {}

    package mutating func record(_ load: TrainingCardioLoad) {
        if load.source == .averageHeartRate { estimates[load.sessionId] = load } else { loads[load.sessionId] = load }
    }
}

/// How a period's training time was distributed across the heart-rate zones, and what that rests on.
///
/// The distribution is the question a weekly total cannot answer: 300 minutes of cardio is a different
/// week depending on whether it was all in zone 2 or half of it in zone 4. It is reported as measured
/// time, never as a verdict — the polarised and threshold models disagree about the ideal shape, and
/// which one applies depends on the sport, the season and the athlete.
package struct CardioZoneSplit: Equatable, Sendable {
    /// Minutes in zones 1 through 5.
    package let minutes: [Double]
    /// Sessions whose trace covered them well enough to bin.
    package let sessionsRead: Int
    /// Sessions that could have contributed — the denominator the card must show beside the split.
    package let sessionsPossible: Int
    /// True when any part of the split came from once-a-minute averages rather than a dense trace.
    package let usedMinuteBuckets: Bool

    package var total: Double { minutes.reduce(0, +) }

    package init(minutes: [Double], sessionsRead: Int, sessionsPossible: Int, usedMinuteBuckets: Bool) {
        self.minutes = minutes; self.sessionsRead = sessionsRead; self.sessionsPossible = sessionsPossible
        self.usedMinuteBuckets = usedMinuteBuckets
    }
}

/// The memo of `CardioLoadPricing.price`, owned by the app across passes: loads keyed by canonical session,
/// window, maximum and data revision, and the sessions that could not be priced at all. Without the second
/// set a session too recent to be final and without any heart rate was computed again on every pass, so the
/// ledger backfill, which runs until a pass computes nothing, never ended.
package actor CardioLoadCache {
    private var memo: [String: TrainingCardioLoad] = [:]
    private var unpriceable: Set<String> = []

    package init() {}

    package func load(for key: String) -> TrainingCardioLoad? { memo[key] }
    package func remember(_ load: TrainingCardioLoad, for key: String) { memo[key] = load }
    package func isUnpriceable(_ key: String) -> Bool { unpriceable.contains(key) }
    package func markUnpriceable(_ key: String) { unpriceable.insert(key) }
    package func removeAll() {
        memo.removeAll()
        unpriceable.removeAll()
    }
}

package enum CardioLoadPricing {
    /// The version of `cardioLoadMethod`; bump it when that method's arithmetic changes. It is part of the
    /// ledger key and the in-memory memo key, so a new build cannot reuse a result produced by other
    /// semantics. Counted per method: a new method starts again at 1.
    ///
    /// 2 (2026-10-30): Banister's published coefficients travel as a pair (`StrainScorer.BanisterCoefficients`,
    /// upstream #2835): a woman is priced with 0.86·e^(1.67x) instead of the men's 0.64 beside her exponent, and
    /// a profile without a sex with the mean pair 0.75·e^(1.795x). Men's loads are unchanged; every row is
    /// priced again (`AnalysisRecipe.RebuildStep.cardioLoad`, and the ledger backfill for a store past it).
    package static let cardiovascularLoadRecipeVersion = 2
    /// Sessions shorter than this are not priced: a TRIMP over a couple of minutes is dominated by the
    /// ramp in and out, and the coverage rule below could not tell a real trace from two stray samples.
    package static let cardioLoadMinimumSeconds = 600
    /// How many sessions one pass will COMPUTE from raw heart rate. Each computation is its own indexed
    /// range read, so an unbounded pass over a decade of history would stall the screen it feeds. Loads
    /// already in the ledger cost no computation and do not count; the newest missing sessions are
    /// computed first, and `backfillCardioLoadLedger` fills the rest in the background.
    package static let cardioLoadSessionBudget = 300
    /// The method name stored with every ledger row. The version is `cardiovascularLoadRecipeVersion`.
    ///
    /// Banister's TRIMP over heart-rate reserve (P4, analysis recipe AI-9). Rows of the former
    /// `edwards-hrmax` method stay in the table untouched — history is never deleted — but are no longer
    /// read: the two methods have different scales, and one lane may not mix them.
    package static let cardioLoadMethod = "banister-hrr"
    /// How long after a session ends its heart rate may still change. A strap banks history and offloads
    /// it later, and a watch syncs its workout HR on its own schedule, so a load computed sooner is kept
    /// only as a provisional row and computed again; one computed after this is final.
    package static let cardioLoadFinalAfterSeconds = 7 * 86_400

    /// The shared pricing pass, moved from `Repository` (the app passes the wearer's maximum and sex, its data
    /// revision for the memo key, and its cache). `recompute` ignores the ledger's answers (while keeping any row whose raw
    /// heart rate can no longer be read); otherwise final rows answer and only the rest is computed.
    ///
    /// Without a maximum or a resting heart rate nothing is computed. The ledger still answers, except in a
    /// `recompute`, which takes the stored load out: it was priced against a rate nobody measured. Such a row is never
    /// final (`ledgerRowIsFinal`), so the session is priced as soon as there are both.
    package static func price(_ sessions: [UnifiedTrainingSession], reader: StoreReader?, maxHR: Double?, sex: String,
                             dataRevision: Int, cache: CardioLoadCache, budget initialBudget: Int,
                             recompute: Bool) async -> (resolution: TrainingCardioLoadResolution, computed: Int) {
        let store = reader?.store
        let rawIds = reader?.sourceIDs(for: .raw).map(\.value) ?? []
        let now = Int(Date().timeIntervalSince1970)
        var resolution = TrainingCardioLoadResolution()
        // Resting heart rate is read once, and only if something is actually computed: a pass the ledger
        // answers entirely should cost no daily-row read.
        var restingByDay: [String: Double]?
        var appleRestingByDay: [String: Double] = [:]

        // Newest first, and where two sessions describe the same window the better-evidenced one claims
        // it: more components first, then the longer window, then the id so the choice is deterministic.
        let ordered = sessions
            .filter { $0.row.endTs - $0.row.startTs >= Self.cardioLoadMinimumSeconds }
            .sorted { lhs, rhs in
                if lhs.row.startTs != rhs.row.startTs { return lhs.row.startTs > rhs.row.startTs }
                if lhs.components.count != rhs.components.count {
                    return lhs.components.count > rhs.components.count
                }
                let lhsSpan = lhs.row.endTs - lhs.row.startTs, rhsSpan = rhs.row.endTs - rhs.row.startTs
                if lhsSpan != rhsSpan { return lhsSpan > rhsSpan }
                return lhs.id < rhs.id
            }
        let ledger = (try? await store?.trainingSessionLoads(
            sessionIds: ordered.map(\.id), method: Self.cardioLoadMethod,
            methodVersion: Self.cardiovascularLoadRecipeVersion)) ?? [:]

        var priced: [(start: Int, end: Int)] = []
        var budget = initialBudget
        var computed = 0
        var written: [TrainingSessionLoadRow] = []
        for session in ordered {
            let start = session.row.startTs
            let end = session.row.endTs
            if priced.contains(where: { Self.describesSameMinutes($0, (start, end)) }) {
                resolution.duplicateSessionIds.insert(session.id)
                continue
            }
            let fingerprint = Self.cardioLoadFingerprint(session: session)
            let stored = ledger[session.id]
            if !recompute, let stored, Self.ledgerRowIsFinal(stored, fingerprint: fingerprint, sessionEnd: end) {
                if let load = Self.cardioLoad(from: stored) {
                    resolution.record(load)
                    priced.append((start, end))
                }
                continue
            }
            guard let maxHR else {
                if recompute, stored?.trimp != nil {
                    written.append(Self.ledgerRow(for: session, load: nil, fingerprint: fingerprint,
                                                  maxHR: nil, restingHR: nil, computedAt: now))
                }
                continue
            }
            let memoKey = Self.cardioLoadMemoKey(session: session, maxHR: maxHR, sex: sex, dataRevision: dataRevision)
            if !recompute, let memo = await cache.load(for: memoKey) {
                resolution.record(memo)
                priced.append((start, end))
                continue
            }
            if !recompute, await cache.isUnpriceable(memoKey) { continue }
            guard budget > 0 else {
                resolution.deferredSessionIds.insert(session.id)
                continue
            }
            budget -= 1
            computed += 1

            if restingByDay == nil {
                let fromDay = Self.dayKey(ordered.last?.row.startTs ?? start, offsetDays: -30)
                let toDay = Self.dayKey(ordered.first?.row.endTs ?? end, offsetDays: 30)
                restingByDay = await reader?.restingHrByDay(fromDay: fromDay, toDay: toDay) ?? [:]
                var apple: [String: Double] = [:]
                for metric in (try? await store?.dailyMetrics(deviceId: MetricResolver.appleHealthSource,
                                                               from: fromDay, to: toDay)) ?? [] {
                    if let value = metric.restingHr, value > 0 { apple[metric.day] = Double(value) }
                }
                appleRestingByDay = apple
            }
            guard let resting = RestingHeartRate.around(Self.dayKey(start, offsetDays: 0),
                                                        nights: restingByDay ?? [:],
                                                        appleWatch: appleRestingByDay)?.bpm else {
                if recompute, stored?.trimp != nil {
                    written.append(Self.ledgerRow(for: session, load: nil, fingerprint: fingerprint,
                                                  maxHR: maxHR, restingHR: nil, computedAt: now))
                }
                // Not asked again until the data moves (the key holds the revision), so a backfill can end.
                await cache.markUnpriceable(memoKey)
                continue
            }
            let band = await reader?.hrSamples(deviceIds: rawIds, from: start, to: end, limit: 20_000) ?? []
            var load = Self.makeCardioLoad(sessionId: session.id, samples: band,
                                           start: start, end: end, source: .noopBand,
                                           maxHR: maxHR, restingHR: resting, sex: sex)
            if load == nil, let store {
                let samples = await Self.healthKitMinuteTrace(for: session, store: store)
                load = Self.makeCardioLoad(sessionId: session.id, samples: samples,
                                           start: start, end: end, source: .healthKitWorkout,
                                           maxHR: maxHR, restingHR: resting, sex: sex)
            }
            if load == nil, recompute, let stored, let kept = Self.cardioLoad(from: stored),
               kept.source != .averageHeartRate {
                // The raw heart rate is gone; the stored answer is the only one left. Keep it untouched.
                resolution.record(kept)
                priced.append((start, end))
                continue
            }
            if load == nil {
                load = Self.averageHeartRateLoad(for: session, maxHR: maxHR, restingHR: resting, sex: sex)
            }
            written.append(Self.ledgerRow(for: session, load: load, fingerprint: fingerprint,
                                          maxHR: maxHR, restingHR: resting, computedAt: now))
            guard let load else {
                await cache.markUnpriceable(memoKey)
                continue
            }
            resolution.record(load)
            await cache.remember(load, for: memoKey)
            priced.append((start, end))
        }
        if !written.isEmpty { try? await store?.upsertTrainingSessionLoads(written) }
        return (resolution, computed)
    }

    /// Time in each heart-rate zone across a set of sessions, in minutes.
    ///
    /// The SAME source rule as pricing: the band's own samples describe a session wherever they cover
    /// it, and only otherwise do HealthKit's minute buckets stand in. Sources are never stitched — here
    /// a seam would not merely blur a total, it would move minutes from one zone into another.
    ///
    /// Zones come from the CALLER's zone set (`CoreRead.heartRateZones`) and are never derived here: a second
    /// resolver would let the same heart rate read zone 2 on one screen and zone 3 on the next.
    ///
    /// Nil when nothing in the window carried a usable trace, so a screen shows nothing rather than five
    /// empty bars.
    package static func sessionZoneMinutes(for sessions: [UnifiedTrainingSession], reader: StoreReader?,
                                          zoneSet: HRZoneSet, duplicates: Set<String> = []) async -> CardioZoneSplit? {
        let store = reader?.store
        var seconds = [Double](repeating: 0, count: 5)
        var read = 0
        var possible = 0
        var usedBuckets = false
        var budget = Self.cardioLoadSessionBudget
        var binned: [(start: Int, end: Int)] = []

        for session in sessions.sorted(by: { $0.row.startTs > $1.row.startTs }) {
            let start = session.row.startTs
            let end = session.row.endTs
            guard !duplicates.contains(session.id),
                  end - start >= Self.cardioLoadMinimumSeconds,
                  !binned.contains(where: { Self.describesSameMinutes($0, (start, end)) }) else { continue }
            possible += 1
            guard budget > 0 else { continue }
            budget -= 1

            var samples = await reader?.hrSamples(from: start, to: end, limit: 20_000) ?? []
            var fromBuckets = false
            if !Self.hasUsableCoverage(samples, start: start, end: end), let store {
                samples = await Self.healthKitMinuteTrace(for: session, store: store)
                fromBuckets = true
            }
            guard Self.hasUsableCoverage(samples, start: start, end: end) else { continue }

            let split = HRZones.timeInZone(samples, zoneSet: zoneSet)
            for index in 0..<min(seconds.count, split.seconds.count) { seconds[index] += split.seconds[index] }
            read += 1
            if fromBuckets { usedBuckets = true }
            binned.append((start, end))
        }

        guard read > 0, seconds.reduce(0, +) > 0 else { return nil }
        return CardioZoneSplit(minutes: seconds.map { $0 / 60 }, sessionsRead: read,
                               sessionsPossible: possible, usedMinuteBuckets: usedBuckets)
    }

    /// What a stored load was computed from. Deliberately NOT the HR maximum: a changed profile does not
    /// rewrite history on its own (it is recorded in `hrmaxUsed` and recomputed only on request), and not
    /// the data revision, which moves on every refresh. The window and the components are what make a
    /// different session out of the same id.
    package static func cardioLoadFingerprint(session: UnifiedTrainingSession) -> String {
        let components = session.components.map {
            "\($0.id):\($0.row.source):\($0.row.startTs):\($0.row.endTs)"
        }.sorted().joined(separator: ",")
        return "\(session.row.startTs)|\(session.row.endTs)|\(components)"
    }
    /// A row answers only for the same inputs, and only once it was computed late enough that the
    /// session's heart rate can no longer arrive (`cardioLoadFinalAfterSeconds`). A row written without a
    /// maximum (0) or a resting heart rate answers for nothing: it is waiting for one.
    package static func ledgerRowIsFinal(_ row: TrainingSessionLoadRow, fingerprint: String,
                                             sessionEnd: Int) -> Bool {
        row.hrmaxUsed > 0 && row.restingHrUsed != nil && row.inputFingerprint == fingerprint
            && row.computedAtTs >= sessionEnd + cardioLoadFinalAfterSeconds
    }
    package static func ledgerRow(for session: UnifiedTrainingSession, load: TrainingCardioLoad?,
                                      fingerprint: String, maxHR: Double?, restingHR: Double?,
                                      computedAt: Int) -> TrainingSessionLoadRow {
        TrainingSessionLoadRow(sessionId: session.id, method: cardioLoadMethod,
                               methodVersion: cardiovascularLoadRecipeVersion,
                               startTs: session.row.startTs, endTs: session.row.endTs,
                               trimp: load?.trimp, effort: load?.effort,
                               hrSource: load?.source.rawValue ?? "none",
                               coveredMinutes: load?.coveredMinutes ?? 0,
                               possibleMinutes: load?.possibleMinutes ?? 0,
                               hrmaxUsed: maxHR ?? 0, restingHrUsed: restingHR,
                               inputFingerprint: fingerprint, computedAtTs: computedAt)
    }
    /// The load a row stores, or nil for a row that records an unpriceable session.
    package static func cardioLoad(from row: TrainingSessionLoadRow) -> TrainingCardioLoad? {
        guard let trimp = row.trimp, let effort = row.effort,
              let source = TrainingCardioLoad.Source(rawValue: row.hrSource) else { return nil }
        return TrainingCardioLoad(sessionId: row.sessionId, trimp: trimp, effort: effort, source: source,
                                  coveredMinutes: row.coveredMinutes, possibleMinutes: row.possibleMinutes)
    }
    /// Every input that can change a session's result. Keeping the key builder testable makes stale
    /// reuse after an HR-max or profile edit, source switch, fusion change or data refresh detectable.
    /// Resting heart rate is covered by the data revision: it only changes when daily rows do.
    package static func cardioLoadMemoKey(session: UnifiedTrainingSession, maxHR: Double, sex: String = "",
                                              dataRevision: Int,
                                              recipeVersion: Int = cardiovascularLoadRecipeVersion) -> String {
        let components = session.components.map {
            "\($0.id):\($0.row.source):\($0.row.startTs):\($0.row.endTs)"
        }.sorted().joined(separator: ",")
        return "\(cardioLoadMethod)v\(recipeVersion)|r\(dataRevision)|hr\(maxHR)|\(sex)|\(session.id)|"
            + "\(session.row.startTs)|\(session.row.endTs)|\(components)"
    }
    /// The resting heart rate a session is priced with, 0 when no night was measured: `RestingHeartRate.around`, which
    /// holds the rule. Left for `TrainingVO2max.estimates`, which nobody calls; the value used is in the ledger row.
    package static func cardioLoadRestingHR(day: String, restingByDay: [String: Double],
                                                appleByDay: [String: Double] = [:]) -> Double {
        RestingHeartRate.around(day, nights: restingByDay, appleWatch: appleByDay)?.bpm ?? 0
    }
    /// The key `offsetDays` dates from the day of a timestamp.
    package static func dayKey(_ ts: Int, offsetDays: Int) -> String {
        WeeklyDigestEngine.addDays(GooseDay(of: ts).iso, offsetDays)
    }
    /// An estimate from the session's average heart rate, for a session whose trace could not be read.
    package static func averageHeartRateLoad(for session: UnifiedTrainingSession, maxHR: Double,
                                                 restingHR: Double, sex: String) -> TrainingCardioLoad? {
        guard let average = session.row.avgHr, average > 0 else { return nil }
        let seconds = session.row.durationS ?? Double(session.row.endTs - session.row.startTs)
        guard let trimp = StrainScorer.banisterAverageTRIMP(minutes: seconds / 60, averageHR: Double(average),
                                                            maxHR: maxHR, restingHR: restingHR, sex: sex)
        else { return nil }
        return TrainingCardioLoad(sessionId: session.id, trimp: trimp,
                                  effort: StrainScorer.banisterLaneEffort(trimp, sex: sex), source: .averageHeartRate,
                                  coveredMinutes: 0, possibleMinutes: max(1, Int(ceil(seconds / 60))))
    }
    /// True when two windows are the same bout: they overlap by more than half of the shorter one —
    /// the same test cross-source dedup uses, so the two layers cannot disagree about what a twin is.
    package static func describesSameMinutes(_ a: (start: Int, end: Int),
                                                 _ b: (start: Int, end: Int)) -> Bool {
        let overlap = min(a.end, b.end) - max(a.start, b.start)
        guard overlap > 0 else { return false }
        let shorter = max(1, min(a.end - a.start, b.end - b.start))
        return Double(overlap) > 0.5 * Double(shorter)
    }
    /// The minute-averaged trace HealthKit stored for a session, as heart-rate samples.
    ///
    /// HealthKit keeps one averaged value per minute for a workout, so each bucket is emitted twice
    /// thirty seconds apart — enough to give the minute its width for both TRIMP and time-in-zone, and
    /// not enough to resolve anything shorter, which is why every surface built on it says so.
    ///
    /// Both Apple Health spellings are read: early rows were stored as `apple_health`, and skipping them
    /// would silently drop this fallback for every workout imported back then.
    package static func healthKitMinuteTrace(for session: UnifiedTrainingSession,
                                                 store: WhoopStore) async -> [HRSample] {
        var byMinute: [Int: WorkoutHeartRateBucketRow] = [:]
        for component in session.components where WorkoutSource.isAppleHealth(component.row.source) {
            let rows = (try? await store.workoutHeartRateBuckets(componentKey: component.id)) ?? []
            for row in rows where byMinute[row.bucketStart] == nil { byMinute[row.bucketStart] = row }
        }
        return byMinute.values.sorted { $0.bucketStart < $1.bucketStart }.flatMap { bucket in
            [HRSample(ts: bucket.bucketStart, bpm: Int(bucket.bpm.rounded())),
             HRSample(ts: bucket.bucketStart + 30, bpm: Int(bucket.bpm.rounded()))]
        }
    }
    /// Minutes of the window a trace actually carries a reading for, and how many it could.
    package static func traceCoverage(_ samples: [HRSample], start: Int, end: Int)
    -> (covered: Int, possible: Int) {
        WorkoutHeartRateFill.coverage(samples, start: start, end: end)
    }
    /// Whether a trace describes enough of a window to price the session's load: enough of it for an average
    /// (`MeasuredEnough`), and ten minutes at least, as strain needs.
    ///
    /// One rule, shared by pricing and the zone split, so the two can never disagree about which
    /// sessions they were able to read.
    package static func hasUsableCoverage(_ samples: [HRSample], start: Int, end: Int) -> Bool {
        let coverage = traceCoverage(samples, start: start, end: end)
        return coverage.covered >= 10 && MeasuredEnough.ofSession(covered: coverage.covered, possible: coverage.possible)
    }
    package static func makeCardioLoad(sessionId: String, samples: [HRSample],
                                           start: Int, end: Int,
                                           source: TrainingCardioLoad.Source,
                                           maxHR: Double, restingHR: Double, sex: String) -> TrainingCardioLoad? {
        let coverage = traceCoverage(samples, start: start, end: end)
        guard hasUsableCoverage(samples, start: start, end: end),
              let load = StrainScorer.banisterTrainingLoad(samples, maxHR: maxHR, restingHR: restingHR, sex: sex)
        else { return nil }
        return TrainingCardioLoad(sessionId: sessionId, trimp: load.trimp, effort: load.effort,
                                  source: source, coveredMinutes: coverage.covered,
                                  possibleMinutes: coverage.possible)
    }
}
