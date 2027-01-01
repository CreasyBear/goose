import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

extension DailyAnalysis {
    /// The days that Goose scored before this pass, for the question whether one of them may be replaced.
    ///
    /// THE rule: what was scored once goes only when it is scored again from its own readings, or when the user deletes it. Too
    /// few readings to score a day is no day without a score, and a night that is not found where no reading is left was slept all
    /// the same. Readings that are there and do not count, such as those of a strap on a table, are its own readings too.
    /// `scanWindow` asks this for every day it walks, and nothing in a pass writes over a day that stays or removes it.
    struct StoredDays: Sendable {
        /// Ends the signature of a day that stays (`DayScanFingerprint`). While nothing about the day has moved, it stays without being
        /// read again. Without it every pass would read the whole day to find once more that its readings are gone.
        static let mark = "|stays=1"

        /// The first reading of a strap can come some time after the wearer lay down.
        static let latestStart = 30 * 60

        let rows: [String: DailyMetric]
        /// The days that a fold made from the daily figures of an import (`persistScoreWindow`). They follow the import.
        let folded: Set<String>
        /// The nights that Goose found, without those the user deleted.
        let nights: [CachedSleepSession]
        /// The hours of the nights that the user deleted.
        let deletions: [Range<Int>]
        private let sleepInputs: SleepAnalysisInputs

        /// A day that stays, and `row` is what is stored for it from now on: `stored`, unless the user or the rest of the day changed it.
        struct Kept: Sendable {
            let stored: DailyMetric
            let row: DailyMetric
            let nights: [CachedSleepSession]
            let nightDeleted: Bool
            /// What the day was judged by in this pass. Nil when it was not read.
            var seen: Seen? = nil
        }

        struct Seen: Sendable {
            let owner: String, probe: AnalysisInputRevision, signature: String
        }

        /// A day stays, or it is scored again, and then `lost` are the sleeps on it that have no readings left. They are not found
        /// again and stay too.
        struct Verdict: Sendable {
            var stays: Kept?
            let lost: Set<Int>
        }

        static func read(rows: [String: DailyMetric], sleepInputs: SleepAnalysisInputs, store: WhoopStore, computedId: String,
                         from: Int, to: Int) async throws -> StoredDays {
            let nights = try await store.sleepSessions(deviceId: computedId, from: from, to: to, limit: Int.max)
            let imports = MetricResolver.wearableImportSources
            let folded = try await store.daysWithRecoveryProvenance(deviceId: computedId, sourceIds: imports)
            return StoredDays(rows: rows, folded: folded,
                              nights: nights.filter { !$0.isAddedByHand && !sleepInputs.suppresses($0) },
                              deletions: sleepInputs.dismissals, sleepInputs: sleepInputs)
        }

        /// The days whose night the user brought back while this pass was under way. The pass worked them out without it, so it writes
        /// nothing on them. The Undo gave the day its figures again and marked it as changed, and the next pass reads it anew.
        func nightsBack(_ ctx: WhoopStore.SleepUndoReadContext) throws -> Set<String> {
            Set(try sleepInputs.takenBack(ctx).flatMap { DailyAnalysis.days(ofNightEnding: $0.upperBound) })
        }

        /// Whether the stored day stays. `hr` is all the heart rate there is for it, `owner` the strap that it is from, and `scored`
        /// what this pass makes of it: nil when that is too little to score.
        func judge(_ day: String, offsetSec: Int, habitualMidsleepSec: Int?, hr: [HRSample], owner: String,
                   scored: AnalyticsEngine.DayResult?, store: WhoopStore) async throws -> Verdict {
            let own = nights(of: day, offsetSec: offsetSec)
            var lost: Set<Int> = []
            for sleep in own {
                if try await !hasReadings(sleep, hr: hr, owner: owner, scored: scored, store: store) { lost.insert(sleep.startTs) }
            }
            // A row without a figure has nothing to keep.
            guard let row = rows[day], !folded.contains(day), row.holdsAFigure else { return Verdict(stays: nil, lost: lost) }
            // The readings around a day can be there when of the day itself there is none. Where there are any of its own, they were read
            // and do not count.
            let midnight = DailyAnalysis.midnightForDayKey(day, offsetSec: offsetSec) ?? 0
            let isThere = hr.contains { $0.ts >= midnight && $0.ts < midnight + 86_400 }
            guard let scored, isThere || scored.daily.totalSleepMin != nil else {
                let deleted = own.isEmpty && deletions.contains { AnalyticsEngine.dayString($0.upperBound, offsetSec: offsetSec) == day }
                return Verdict(stays: Kept(stored: row, row: deleted ? row.withoutItsNight() : row, nights: own, nightDeleted: deleted),
                               lost: lost)
            }
            // The day's figures are those of its main night. A nap whose readings are gone stays as it is and holds back no score.
            guard !lost.isDisjoint(with: mainNight(of: own, offsetSec: offsetSec, habitualMidsleepSec: habitualMidsleepSec)) else {
                return Verdict(stays: nil, lost: lost)
            }
            return Verdict(stays: Kept(stored: row, row: row, nights: own, nightDeleted: false), lost: lost)
        }

        /// The parts of the main night, of the sleeps in which any sleep is known: a block without any gave the day nothing.
        private func mainNight(of own: [CachedSleepSession], offsetSec: Int, habitualMidsleepSec: Int?) -> [Int] {
            let slept = own.filter { DailyAnalysis.hoursAsleep($0) != nil }
            let parts = SleepStageTotals.mainNightGroupIndices(
                slept.map { SleepStageTotals.NightBlock(start: $0.effectiveStartTs, end: $0.endTs) }, offsetSec: offsetSec,
                habitualMidsleepSec: habitualMidsleepSec)
            return (parts ?? []).map { slept[$0].startTs }
        }

        func untouched(_ row: DailyMetric, offsetSec: Int) -> Kept {
            Kept(stored: row, row: row, nights: nights(of: row.day, offsetSec: offsetSec), nightDeleted: false)
        }

        private func nights(of day: String, offsetSec: Int) -> [CachedSleepSession] {
            nights.filter { AnalyticsEngine.dayString($0.endTs, offsetSec: offsetSec) == day }
        }

        /// Whether the store still has what this night was scored from: the strap's readings go back to its start, and the night was
        /// found again or its hours hold enough to look for it in.
        private func hasReadings(_ night: CachedSleepSession, hr: [HRSample], owner: String, scored: AnalyticsEngine.DayResult?,
                                 store: WhoopStore) async throws -> Bool {
            if let first = try await store.firstHeartRateTs(deviceId: owner), first > night.startTs + Self.latestStart { return false }
            if scored?.cachedSleep.contains(where: { $0.startTs < night.endTs && night.startTs < $0.endTs }) == true { return true }
            let enough = DailyAnalysis.minHrSamples
            if hr.lazy.filter({ $0.ts >= night.startTs && $0.ts <= night.endTs }).prefix(enough).count == enough { return true }
            return try await store.gravitySamples(deviceId: owner, from: night.startTs, to: night.endTs, limit: 2).count == 2
        }
    }
}

extension DailyAnalysis {
    /// What a scored night has beside its daily row. A pass that takes a night off its day removes these with it.
    nonisolated static let nightMetricKeys = ["sleep_performance", "sleep_need_min", "sleep_consistency"]
        + NightReadingKeys.all + ChargeProvenanceKeys.all + SleepProvenanceKeys.all

    /// The days that a night with this end can be counted for, wherever the phone was. For whoever has to be sure to have the right one.
    nonisolated static func days(ofNightEnding end: Int) -> [String] {
        Array(Set([-12, 0, 14].map { AnalyticsEngine.dayString(end, offsetSec: $0 * 3_600) }))
    }
}

extension DailyMetric {
    /// Whether anything was measured or scored on this day. A sleep of nothing is no figure.
    var holdsAFigure: Bool {
        restingHr != nil || steps != nil || (totalSleepMin ?? 0) > 0 || [avgHrv, recovery, strain, activeKcalEst].contains { $0 != nil }
    }

    /// The same day after the user deleted its night: what was done awake stays.
    func withoutItsNight() -> DailyMetric {
        DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil,
                    restingHr: nil, avgHrv: nil, recovery: nil, strain: strain, exerciseCount: exerciseCount,
                    steps: steps, activeKcalEst: activeKcalEst, energyCoverageSeconds: energyCoverageSeconds)
    }
}
