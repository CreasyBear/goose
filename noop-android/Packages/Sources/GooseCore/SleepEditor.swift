import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore

private typealias StrandCoreUndo = CoreSleepActions.Undo

/// A time change can restage the night. It must never carry a second stage edit.
public enum SleepEditIntent: Codable, Sendable, Equatable {
    case none
    case times(start: Int, end: Int, original: [StageSegment])
    case stages(original: [StageSegment], proposed: [StageSegment])
    case undo(original: [StageSegment])
    case delete(original: [StageSegment])
}

public enum SleepEditorError: Error, Sendable, Equatable { case stale }

public struct SleepEditorRead: Codable, Sendable, Equatable {
    public let ref: NightRef
    public let zoneIdentifier: String
    public let original: [StageSegment]
    public let gaps: [Int]
    public let start, end: Int
    public let stages: [StageSegment]
    public let conflict: String?
    public let canUndo, canDelete: Bool
    public let changedStretches: Int

    public var hasNewTimes: Bool { start != ref.startTs || end != ref.endTs }

    public func changingStage(at index: Int, to stage: String) -> SleepEditIntent? {
        guard !hasNewTimes, stages.indices.contains(index), !gaps.contains(index) else { return nil }
        var next = stages
        next[index].stage = stage
        return next == original ? SleepEditIntent.none : .stages(original: original, proposed: next)
    }

    /// Preserve seconds and the selected occurrence of a repeated minute. For another
    /// minute, walk the local calendar from the opposite endpoint across midnight.
    public func changingTime(bedtime: Bool, minute: Int, later: Bool? = nil) -> SleepEditIntent? {
        guard changedStretches == 0, (0..<1440).contains(minute), let zone = TimeZone(identifier: zoneIdentifier) else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let anchor = Date(timeIntervalSince1970: Double(bedtime ? end : start))
        let own = bedtime ? ref.startTs : ref.endTs
        let parts = DateComponents(hour: minute / 60, minute: minute % 60, second: 0)
        var candidates: [Int] = []
        for offset in [0, bedtime ? -1 : 1] {
            guard let day = calendar.date(byAdding: .day, value: offset, to: calendar.startOfDay(for: anchor)) else { return nil }
            let matches = [Calendar.RepeatedTimePolicy.first, .last].compactMap { occurrence -> Int? in
                guard let date = calendar.nextDate(after: day.addingTimeInterval(-1), matching: parts,
                                                   matchingPolicy: .strict, repeatedTimePolicy: occurrence),
                      calendar.isDate(date, inSameDayAs: day) else { return nil }
                let seconds = Int(date.timeIntervalSince1970)
                return seconds / 60 == own / 60 ? own : seconds
            }
            // A skipped minute has no occurrence on this day. Never silently roll it forward.
            guard !matches.isEmpty else { return nil }
            candidates = matches.filter { bedtime ? $0 < end : $0 > start }.sorted()
            if !candidates.isEmpty { break }
        }
        guard let first = candidates.first, let last = candidates.last else { return nil }
        let exact = later == nil && candidates.contains(own) ? own : ((later ?? bedtime) ? last : first)
        let lo = bedtime ? exact : start, hi = bedtime ? end : exact
        if lo == ref.startTs && hi == ref.endTs { return SleepEditIntent.none }
        return .times(start: lo, end: hi, original: original)
    }
}

public struct SleepCommitReceipt: Codable, Sendable, Equatable {
    public let undoId, kind, name: String
    public let madeAtMs, endsAtMs, generation: Int64
}

public struct SleepEditor: Sendable {
    private let store: WhoopStore
    private let now: Int
    private let zoneIdentifier: String

    public init(store: WhoopStore, now: Int, zoneIdentifier: String) {
        self.store = store
        self.now = now
        self.zoneIdentifier = zoneIdentifier
    }

    public static func stageSeries(from first: String, through day: PkLocalDate, zone: PkZone, reader: StoreReader) async throws
        -> [String: [(day: String, value: Double?)]] {
        try await CoreSleepActions.stageSeries(first: first, last: day.description,
                                               from: Int(day.plusDays(-92).atStartOfDay(zone)),
                                               to: Int(day.plusDays(1).atStartOfDay(zone)), reader: reader)
    }

    public func sleepEditor(_ ref: NightRef, draft: SleepEditIntent) async throws -> SleepEditorRead {
        try Task.checkCancellation()
        guard TimeZone(identifier: zoneIdentifier) != nil else { throw SleepEditorError.stale }
        let saved = try await CoreSleepActions.editorSnapshot(ref, store: store)
        var start = ref.startTs, end = ref.endTs, stages = saved.spans, conflict: String?
        switch draft {
        case .none: break
        case .delete(let original), .undo(let original):
            guard original == saved.spans else { throw SleepWriteRefusal.sleepChanged }
        case let .times(lo, hi, original):
            guard original == saved.spans else { throw SleepWriteRefusal.sleepChanged }
            guard (0..<253_402_300_799).contains(lo), (0..<253_402_300_799).contains(hi) else { throw SleepWriteRefusal.sleepChanged }
            start = lo
            end = hi
            do {
                let answer = try await CoreSleepActions.checkWindow(.night, start: lo, end: hi, strapId: ref.ownerId,
                                                                    editing: ref, store: store, now: now)
                if answer != .ok { conflict = answer.wire.name }
            } catch SleepWriteRefusal.outsideFragments {
                conflict = SleepWriteRefusal.outsideFragments.reason
            }
        case let .stages(original, proposed):
            guard original == saved.spans else { throw SleepWriteRefusal.sleepChanged }
            guard proposed.count == original.count, proposed.indices.allSatisfy({ i in
                proposed[i].start == original[i].start && proposed[i].end == original[i].end &&
                    (proposed[i] == original[i] || (!saved.gaps.contains(i) &&
                        ["light", "deep", "rem", "wake", "unscored"].contains(proposed[i].stage)))
            }) else { throw SleepWriteRefusal.stagesDoNotFill }
            stages = proposed
        }
        try Task.checkCancellation()
        let changed = zip(stages, saved.spans).filter { $0 != $1 }.count
        let clean = start == ref.startTs && end == ref.endTs && changed == 0
        return SleepEditorRead(ref: ref, zoneIdentifier: zoneIdentifier, original: saved.spans, gaps: saved.gaps,
                               start: start, end: end, stages: stages, conflict: conflict,
                               canUndo: clean && saved.canUndo, canDelete: clean, changedStretches: changed)
    }

    /// The Undo row is the durable receipt. Reconcile a lost response before looking up
    /// the old bounds, which a successful time change or delete has already removed.
    public func commitSleepEdit(_ ref: NightRef, intent: SleepEditIntent, expectedGeneration: Int64,
                                actualGeneration: Int64, actionId: String) async throws -> SleepCommitReceipt {
        try Task.checkCancellation()
        guard expectedGeneration == actualGeneration, !actionId.isEmpty, actionId.utf8.count <= 128,
              let zone = TimeZone(identifier: zoneIdentifier), (0..<253_402_300_799).contains(now)
        else { throw SleepEditorError.stale }
        let stamp = Int64(now) * 1000
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let prefix = UndoTap.prefix + "sleep-" + ColdBlockCodec.sha256Hex(Data(actionId.utf8)) + "-"
        let payload = try encoder.encode(ref) + encoder.encode(intent) + encoder.encode(expectedGeneration)
        let id = prefix + ColdBlockCodec.sha256Hex(payload)
        func receipt() async throws -> SleepCommitReceipt? {
            let taps = try await StrandCoreUndo.list(store: store, nowMs: stamp)
            guard let tap = taps.first(where: { $0.id.hasPrefix(prefix) }) else { return nil }
            guard tap.id == id else { throw SleepEditorError.stale }
            let operation = CanBeUndone.operation(tap, zone: .timeZone(zone), nowMs: stamp)
            return SleepCommitReceipt(undoId: tap.id, kind: tap.kind, name: operation.name, madeAtMs: tap.madeAtMs,
                                      endsAtMs: tap.endsAtMs, generation: actualGeneration)
        }
        let previous = try await receipt()
        if let previous { return previous }
        let read = try await sleepEditor(ref, draft: intent)
        switch intent {
        case .none: throw SleepWriteRefusal.sleepChanged
        case .times:
            guard read.hasNewTimes else { throw SleepWriteRefusal.sleepChanged }
            try await CoreSleepActions.editNight(ref, start: read.start, end: read.end, store: store, now: now,
                                                 undoId: id, expected: read.original)
        case .stages:
            guard read.changedStretches > 0 else { throw SleepWriteRefusal.sleepChanged }
            try await CoreSleepActions.editStages(ref, stages: read.stages, store: store, now: now,
                                                  undoId: id, expected: read.original)
        case .undo:
            guard read.canUndo else { throw SleepWriteRefusal.nothingToUndo }
            try await CoreSleepActions.undoEdit(ref, store: store, now: now, undoId: id, expected: read.original)
        case .delete:
            _ = try await CoreSleepActions.deleteNight(ref, store: store, nowMs: stamp, undoId: id, expected: read.original)
        }
        guard let committed = try await receipt() else { throw SleepWriteRefusal.sleepChanged }
        return committed
    }
}

public func sleepEditor(_ ref: NightRef, draft: SleepEditIntent, store: WhoopStore, now: Int,
                        zoneIdentifier: String) async throws -> SleepEditorRead {
    try await SleepEditor(store: store, now: now, zoneIdentifier: zoneIdentifier).sleepEditor(ref, draft: draft)
}
