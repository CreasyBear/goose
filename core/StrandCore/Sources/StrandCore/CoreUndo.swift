import Foundation
import StrandAnalytics
import WhoopStore

/// THE Undo of what the user did to a workout, a night, a nap, a recording, an answer or a food of their own (`states.md`, "Delete and
/// Undo"). `UndoCopies` keeps what a tap changed. This says what stands in the way, puts it back, and has the day scored again.
///
/// One Undo takes back one tap, whole or not at all, for 15 minutes, also after the app was closed. What the user did to the same thing
/// since has to go first. What Goose worked out since, and what the strap or an import brought, is in nobody's way: it is written over, and
/// worked out again. After a restore nothing from before it can be undone, because a backup holds no copies.
public enum CoreUndo {
    /// The one length of an Undo. The dose journal takes it from here.
    public static let windowMs = UndoTap.windowMs

    /// What can still be undone, the newest first.
    public static func list(store: WhoopStore, nowMs: Int64? = nil) async throws -> [UndoTap] {
        let resolvedNowMs = nowMs ?? store.clockNowMs()
        return try await store.withSleepUndoRead { ctx in try ctx.undoableTaps(nowMs: resolvedNowMs) }
    }

    public static func undo(_ id: String, store: WhoopStore, nowMs: Int64? = nil) async throws -> UndoCopies.Answer {
        let resolvedNowMs = nowMs ?? store.clockNowMs()
        return try await store.withSleepUndoWrite { tx -> UndoCopies.Answer in
            let read = tx.read
            guard let kept = try read.undoKept(id: id) else { return .notFound }
            guard kept.tap.isOpen(at: resolvedNowMs) else { return .tooLate }
            if let answer = try read.undoInTheWay(of: kept, nowMs: resolvedNowMs) { return answer }
            switch kept.tap.thing {
            case .night, .nap:
                if let answer = try CoreSleepActions.inTheWay(read, of: kept, store: store, nowMs: resolvedNowMs) { return answer }
                try CoreSleepActions.putBack(tx, kept)
            case .workout:
                if let later = try read.laterWorkoutTapSameStartAndSport(since: kept) {
                    return .changedSince(later, atMs: later.madeAtMs)
                }
                try tx.putBackUndoKept(kept)
            case .recording, .answer, .food:
                try tx.putBackUndoKept(kept)
            }
            try tx.forgetUndoTap(id)
            return .done(kept.tap)
        }
    }
}

// MARK: - The figures of a night

/// A scored night whose readings are gone stays (`DailyAnalysis.StoredDays`), and only the user's delete takes its figures off the day. So a
/// delete keeps them, and its Undo gives them back. Without that the night would come back and its day would not: the next pass has no
/// readings to work the figures out from, and keeps the day as it stands, without them.
///
/// Where the readings are there, the next pass works all of it out again, and what is put back here stands until then.
extension CoreSleepActions {
    /// What a day has from the time awake. The rest of its row is of the night.
    private static let awake: Set<String> = ["strain", "exerciseCount", "steps", "activeKcalEst", "energyCoverageSeconds"]

    /// Imported sleep summary columns on `dailyMetric` (`DailyMetric.takingSleepFields`). Non-sleep columns (`recovery`, `strain`,
    /// `restingHr`, `avgHrv`, `avgSdnn`, `spo2*`, `skinTemp*`, `respRateBpm`, `steps`, `activeKcalEst`, `exerciseCount`,
    /// `energyCoverageSeconds`) are never cleared or overwritten by sleep delete/Undo.
    static let importedSleepDailyColumns = [
        "totalSleepMin", "efficiency", "deepMin", "remMin", "lightMin", "disturbances", "sleepHrOnly",
    ]

    /// Imported sleep summary keys written to `metricSeries` under non-computed source IDs (`WhoopImporter` / `GooseSamplePerson`).
    static let importedSleepMetricKeys = [
        "sleep_total_min", "asleep_min", "in_bed_min", "sleep_deep_min", "sleep_rem_min",
        "sleep_light_min", "awake_min", "sleep_efficiency", "sleep_performance",
        "sleep_consistency", "sleep_debt_min", "restorative_min", "restorative_pct",
        "hours_vs_needed_pct",
    ]

    /// All computed (`%-noop`) day keys a pass can take figures off when nights ending at `ends` are removed.
    static func figureDays(ofNightsEnding ends: [Int]) -> [String] {
        Set(ends.flatMap(DailyAnalysis.days(ofNightEnding:))).sorted()
    }

    /// Gives each computed (`%-noop`) day the figures of its night again, where a pass has taken or changed them since.
    /// The time awake stays as it is now.
    static func putFiguresBack(_ tx: WhoopStore.SleepUndoWriteContext, _ kept: UndoCopies.Kept) throws {
        try tx.putBackNightFigures(kept, awakeColumns: awake, nightMetricKeys: DailyAnalysis.nightMetricKeys)
    }
}
