import Foundation
import StrandAnalytics
import WhoopStore

/// Why a night or a nap was not saved. It names the reason and the phone words it. Nothing was written.
public enum SleepWriteRefusal: Error, Equatable, Sendable, Encodable {
    /// The times, as `SleepEditGuard` answers.
    case window(TimeWindowAnswer)
    /// The sleep is no longer stored as the page showed it: the page has to read it again.
    case sleepChanged
    /// The night is stored in parts, and the new times would leave one of them out.
    case outsideFragments
    /// The kept original of an edited night cannot be read. Another edit would replace it.
    case originalUnreadable
    /// The stages leave part of the night open, overlap, reach outside it, or have a name that is no stage.
    case stagesDoNotFill
    /// A nap added by hand is only asleep or awake.
    case napHasNoStages
    /// Nothing was changed on this sleep, or its original was not kept.
    case nothingToUndo
    /// The store did not take it. The text is for the log.
    case notSaved(String)

    /// Throws when the answer refuses. A question does not.
    static func check(_ answer: TimeWindowAnswer) throws {
        switch answer {
        case .ok, .askOverlap: return
        case .endNotAfterStart, .endsInFuture, .tooLong, .overlapsSleep: throw SleepWriteRefusal.window(answer)
        }
    }

    public var reason: String {
        switch self {
        case let .window(answer): answer.wire.name
        case .sleepChanged: "sleepChanged"
        case .outsideFragments: "outsideFragments"
        case .originalUnreadable: "originalUnreadable"
        case .stagesDoNotFill: "stagesDoNotFill"
        case .napHasNoStages: "napHasNoStages"
        case .nothingToUndo: "nothingToUndo"
        case .notSaved: "notSaved"
        }
    }

    private enum CodingKeys: String, CodingKey { case error, overlaps, maxSeconds, detail }

    /// `{"error": "<reason>"}`, with the sleep in the way, the limit or the store's own text beside it.
    public func encode(to encoder: Encoder) throws {
        var fields = encoder.container(keyedBy: CodingKeys.self)
        try fields.encode(reason, forKey: .error)
        switch self {
        case let .window(answer):
            try fields.encodeIfPresent(answer.wire.overlaps, forKey: .overlaps)
            try fields.encodeIfPresent(answer.wire.maxSeconds, forKey: .maxSeconds)
        case let .notSaved(detail): try fields.encode(detail, forKey: .detail)
        case .sleepChanged, .outsideFragments, .originalUnreadable, .stagesDoNotFill, .napHasNoStages, .nothingToUndo: break
        }
    }
}

/// A sleep as it stood before the user first changed it, kept in `coreHostState` under the row's own key. Every edit is
/// cut from it and never from the edit before, so setting the old times again gives the first night back.
struct SleepEditBase: Codable, Equatable, Sendable {
    let start, end: Int
    let stages: String?
    /// It was already the user's own: added by hand.
    let edited: Bool
    /// The user has set the stages since. New times then cut those stages, and nothing works them out again.
    var stagesByHand: Bool? = nil

    static func key(owner: String, start: Int) -> String { "sleep.editBase.v1:\(owner):\(start)" }

    /// Nil when the row was never edited, or when what it was before was not kept.
    static func kept(_ ctx: WhoopStore.SleepUndoReadContext, row: CachedSleepSession, owner: String) throws -> SleepEditBase? {
        guard row.userEdited, let text = try ctx.hostStateValue(forKey: key(owner: owner, start: row.startTs)) else { return nil }
        do { return try JSONDecoder().decode(SleepEditBase.self, from: Data(text.utf8)) }
        catch { throw SleepWriteRefusal.originalUnreadable }
    }

    /// The kept original, or the row itself.
    static func read(_ ctx: WhoopStore.SleepUndoReadContext, row: CachedSleepSession, owner: String) throws -> SleepEditBase {
        try kept(ctx, row: row, owner: owner) ?? SleepEditBase(row)
    }

    func keep(_ tx: WhoopStore.SleepUndoWriteContext, row: CachedSleepSession, owner: String) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        let text = String(decoding: try encoder.encode(self), as: UTF8.self)
        try tx.setHostStateValue(text, forKey: Self.key(owner: owner, start: row.startTs))
    }

    /// Pickers work in whole minutes: a time in the original's minute is the original, to the second.
    func snapStart(_ ts: Int) -> Int { ts / 60 == start / 60 ? start : ts }
    func snapEnd(_ ts: Int) -> Int { ts / 60 == end / 60 ? end : ts }
}

extension SleepEditBase {
    /// The user added this sleep, the app did not find it. It was theirs before any edit, at the start the row is kept
    /// under, and holds no stages that only the app can find.
    func isAddedByHand(_ row: CachedSleepSession) -> Bool {
        guard edited, start == row.startTs else { return false }
        guard let minutes = SleepStageTotals.minutes(fromStagesJSON: stages) else { return true }
        return minutes.light == 0 && minutes.deep == 0 && minutes.rem == 0
    }

    init(_ row: CachedSleepSession) {
        self.init(start: row.effectiveStartTs, end: row.endTs, stages: row.stagesJSON, edited: row.userEdited)
    }

    /// Android's first originals had no `edited`. They were kept for rows the user had already edited.
    init(from decoder: Decoder) throws {
        let fields = try decoder.container(keyedBy: CodingKeys.self)
        self.init(start: try fields.decode(Int.self, forKey: .start), end: try fields.decode(Int.self, forKey: .end),
                  stages: try fields.decodeIfPresent(String.self, forKey: .stages),
                  edited: try fields.decodeIfPresent(Bool.self, forKey: .edited) ?? true,
                  stagesByHand: try fields.decodeIfPresent(Bool.self, forKey: .stagesByHand))
    }
}

public enum CoreSleepActions {
    // Bind in this module. GooseCore declares another CoreUndo and the StrandCore enum hides the module name.
    package typealias Undo = CoreUndo

    private struct Request: Decodable {
        let deviceId, nightDate: String
        let sessionId: String?
        let sessionIds: [String]?
    }

    private struct Confirmed: Encodable {
        let ok = true
        let deviceId, nightDate, sessionId: String
        let confirmedEndEpochMs: Int
    }

    private struct Merged: Encodable {
        let ok = true
        let deviceId, nightDate: String
        let sessionIds: [String]
        let gapMinutes: Double
    }

    private struct Overrides: Encodable {
        let wakeConfirm: SleepNightOverrides.WakeConfirm?
        let splitMerge: SleepNightOverrides.SplitMerge?

        enum CodingKeys: CodingKey { case wakeConfirm, splitMerge }
        func encode(to encoder: Encoder) throws {
            var values = encoder.container(keyedBy: CodingKeys.self)
            try values.encode(wakeConfirm, forKey: .wakeConfirm)
            try values.encode(splitMerge, forKey: .splitMerge)
        }
    }

    private struct SessionWrite: Decodable {
        let deviceId: String
        let startTs, endTs: Int
        let userEdited: Bool
        let startTsAdjusted, restingHr: Int?
        let efficiency, avgHrv: Double?
        let stagesJSON, motionJSON, sleepStateJSON: String?
        let stagingSparse: Bool?
    }

    private struct SessionBatch: Decodable {
        let rows: [SessionWrite]
        let insertOnly: Bool
    }

    private struct DismissalBatch: Decodable {
        struct Row: Decodable {
            let deviceId: String
            let startTs, endTs: Int
            let managementVisible: Bool
        }

        let rows: [Row]
    }

    private struct SessionKey: Decodable {
        let deviceId: String
        let startTs: Int
    }

    private struct DeleteRequest: Decodable {
        let deviceId: String
        let startTs: Int
        let endTs: Int?
    }

    private struct UndoDeleteRequest: Decodable {
        let deviceId: String
        let startTs, endTs: Int
        let userEdited: Bool
        let startTsAdjusted, restingHr: Int?
        let efficiency, avgHrv: Double?
        let stagesJSON, motionJSON, sleepStateJSON: String?
        let stagingSparse: Bool?
        let editBase: String?
    }

    private struct Written: Encodable {
        let changes: Int
        var rowId: Int64 = -1
    }

    private struct DeleteWritten: Encodable {
        let changes: Int
        let editBase: String?
    }

    /// Explicit edits are fingerprinted by the scorer. Do not stamp a device-wide raw revision.
    public static func mutate(_ op: String, json: String, store: WhoopStore) async -> String {
        let data = Data(json.utf8)
        do {
            return try await store.withSleepUndoWrite { tx -> String in
                let decoder = JSONDecoder()
                switch op {
                case "sleep.writeSessions":
                    let batch = try decoder.decode(SessionBatch.self, from: data)
                    // Whole rows are what a strap or an import found. A sleep the user sets goes through `addNap` or
                    // `editNight`, which check its times.
                    if batch.rows.contains(where: \.userEdited) {
                        throw SleepWriteRefusal.notSaved("a sleep the user set is not written here")
                    }
                    let outcome = try tx.writeUneditedSleepSessionBatch(
                        batch.rows.map { row in
                            WhoopStore.SleepUndoWriteContext.UneditedSleepSessionWriteRow(
                                deviceId: row.deviceId, startTs: row.startTs, endTs: row.endTs, userEdited: row.userEdited,
                                startTsAdjusted: row.startTsAdjusted, restingHr: row.restingHr, efficiency: row.efficiency,
                                avgHrv: row.avgHrv, stagesJSON: row.stagesJSON, motionJSON: row.motionJSON,
                                sleepStateJSON: row.sleepStateJSON, stagingSparse: row.stagingSparse
                            )
                        },
                        insertOnly: batch.insertOnly
                    )
                    return CoreRead.json(Written(changes: outcome.changes, rowId: outcome.lastRowId))
                case "sleep.writeDismissals":
                    let rows = try decoder.decode(DismissalBatch.self, from: data).rows
                    let count = try tx.insertDismissedSleepBatch(rows.map {
                        (deviceId: $0.deviceId, startTs: $0.startTs, endTs: $0.endTs, managementVisible: $0.managementVisible)
                    })
                    return CoreRead.json(Written(changes: count))
                case "sleep.deleteSession", "sleep.deleteDismissal":
                    let key = try decoder.decode(SessionKey.self, from: data)
                    let changes = op == "sleep.deleteSession"
                        ? try tx.deleteSleepSessionRow(deviceId: key.deviceId, startTs: key.startTs)
                        : try tx.deleteDismissedSleepRow(deviceId: key.deviceId, startTs: key.startTs)
                    return CoreRead.json(Written(changes: changes))
                case "sleep.delete":
                    let req = try decoder.decode(DeleteRequest.self, from: data)
                    let row = try storedRow(tx.read, owner: req.deviceId, start: req.startTs)
                    if let row {
                        try remove(tx, row, owner: req.deviceId)
                    } else if let end = req.endTs, end > req.startTs {
                        // The scorer replaced the row after the page read it. The hours the page showed go all the same.
                        try mark(tx, owner: req.deviceId, start: req.startTs, end: end)
                    } else {
                        return CoreRead.json(DeleteWritten(changes: 0, editBase: nil))
                    }
                    // This caller keeps the original itself and gives it back with `sleep.undoDelete`.
                    let key = SleepEditBase.key(owner: req.deviceId, start: req.startTs)
                    let original = try tx.read.hostStateValue(forKey: key)
                    _ = try tx.deleteHostStateValue(forKey: key)
                    return CoreRead.json(DeleteWritten(changes: row == nil ? 0 : 1, editBase: original))
                case "sleep.undoDelete":
                    let req = try decoder.decode(UndoDeleteRequest.self, from: data)
                    let rowId = try restore(tx, DeletedSleep(
                        row: CachedSleepSession(startTs: req.startTs, endTs: req.endTs, efficiency: req.efficiency,
                                                restingHr: req.restingHr, avgHrv: req.avgHrv, stagesJSON: req.stagesJSON,
                                                userEdited: req.userEdited, startTsAdjusted: req.startTsAdjusted,
                                                stagingSparse: req.stagingSparse, deviceId: req.deviceId),
                        motionJSON: req.motionJSON, sleepStateJSON: req.sleepStateJSON,
                        editBase: req.editBase.flatMap { $0.isEmpty ? nil : $0 }), store: store)
                    return CoreRead.json(Written(changes: 1, rowId: rowId))
                default:
                    preconditionFailure("Unregistered sleep mutation")
                }
            }
        } catch let refusal as SleepWriteRefusal {
            return CoreRead.json(refusal)
        } catch {
            return CoreRead.json(["error": "sleepWriteFailed", "detail": String(describing: error)])
        }
    }

    public static func run(_ op: String, json: String, store: WhoopStore) async -> String {
        guard json.utf8.count <= 65536 else { return #"{"error":"invalidArguments"}"# }
        let data = Data(json.utf8)
        let r: Request
        let endEpochMs: Int?
        do {
            endEpochMs = try SleepActionJSON.validatedWakeEpochMs(json)
            r = try JSONDecoder().decode(Request.self, from: data)
        } catch { return #"{"error":"invalidArguments"}"# }
        let now = Int(Date().timeIntervalSince1970 * 1000)
        do {
            let scope = try SleepNightOverrides(deviceId: r.deviceId, nightDate: r.nightDate)
            switch op {
            case "sleep.confirmWake":
                guard let id = r.sessionId, id.utf8.count <= 280, let end = endEpochMs else {
                    return #"{"error":"invalidArguments"}"#
                }
                try await scope.confirmWake(store: store, sessionId: id, endEpochMs: end, nowEpochMs: now)
                return CoreRead.json(Confirmed(deviceId: r.deviceId, nightDate: r.nightDate, sessionId: id,
                                               confirmedEndEpochMs: end))
            case "sleep.clearWakeConfirm", "sleep.unmergeSplit":
                let cleared = try scope.clear(op == "sleep.unmergeSplit" ? .splitMerge : .wakeConfirm, store: store)
                return CoreRead.json(["ok": true, "cleared": cleared])
            case "sleep.mergeSplit":
                guard let ids = r.sessionIds, ids.allSatisfy({ (1...280).contains($0.utf8.count) }) else {
                    return #"{"error":"invalidArguments"}"#
                }
                let group = try await scope.mergeSplit(store: store, sessionIds: ids, nowEpochMs: now)
                let ordered = group.compactMap(SleepNightOverrides.sessionId)
                let gap = SleepNightOverrides.wakeGaps(in: group).reduce(0) { $0 + $1.count }
                return CoreRead.json(Merged(deviceId: r.deviceId, nightDate: r.nightDate, sessionIds: ordered,
                                            gapMinutes: Double(gap) / 60))
            case "sleep.listOverrides":
                return CoreRead.json(Overrides(
                    wakeConfirm: try scope.readWakeConfirm(store: store),
                    splitMerge: try scope.readSplitMerge(store: store)))
            default: return #"{"error":"unknownOperation"}"#
            }
        } catch let error as SleepNightOverrides.ActionError {
            return CoreRead.json(["error": error.rawValue])
        } catch { return #"{"error":"storeFailed"}"# }
    }
}

// MARK: - The times of a night or a nap

extension CoreSleepActions {
    struct Edited: Sendable { let parts: Int, changed: Bool }

    /// One stored part of a night, the original it is cut from, and the times an edit gives it.
    private struct PlannedPart: Equatable, Sendable {
        let row: CachedSleepSession
        let original: SleepEditBase
        let start, end: Int
        /// The times and the stages that the app found.
        var isOriginal: Bool { original.stagesByHand != true && start == original.start && end == original.end }
        var keepsItsTimes: Bool { start == row.effectiveStartTs && end == row.endTs }

        /// The user's own stages at the new times. Hours that an earlier edit cut off come back as the app found them.
        var stagesByHand: String? {
            guard !keepsItsTimes else { return row.stagesJSON }
            let found = AnalyticsEngine.decodeStages(original.stages)
            let all = CoreSleepActions.clip(found, from: 0, to: row.effectiveStartTs)
                + AnalyticsEngine.decodeStages(row.stagesJSON) + CoreSleepActions.clip(found, from: row.endTs, to: Int.max)
            return SleepWindowReclip.reclipPreservingUnscored(stagesJSON: AnalyticsEngine.encodeStages(all),
                                                              sessionStart: start, oldEnd: end, newStart: start, newEnd: end)
        }
    }

    private static func clip(_ stages: [StageSegment], from start: Int, to end: Int) -> [StageSegment] {
        stages.compactMap { stage in
            let from = max(stage.start, start), to = min(stage.end, end)
            return from < to ? StageSegment(start: from, end: to, stage: stage.stage) : nil
        }
    }

    /// Daily stage measurements, with the stored wake minutes superseded by a
    /// measured night when present. Both native readers use this precedence.
    public static func stageSeries(first: String, last: String, from: Int, to: Int, reader: StoreReader) async throws
        -> [String: [(day: String, value: Double?)]] {
        let rows = try await CoreRead.dailyRowsChecked(from: first, to: last, reader: reader).sorted { $0.day < $1.day }
        var awake: [String: Double] = [:]
        for id in reader.importedReadIds + reader.computedReadIds {
            for point in try await reader.store.metricSeries(deviceId: id, key: "awake_min", from: first, to: last) where awake[point.day] == nil {
                awake[point.day] = point.value
            }
        }
        for night in try await CoreRead.nightsChecked(from: from, to: to, reader: reader) where night.dayIso <= last {
            if let minutes = night.minutes { awake[night.dayIso] = minutes.wake }
        }
        return [
            "deep": rows.map { ($0.day, $0.deepMin) }, "rem": rows.map { ($0.day, $0.remMin) }, "light": rows.map { ($0.day, $0.lightMin) },
            "awake": awake.sorted { $0.key < $1.key }.map { ($0.key, Optional($0.value)) },
        ]
    }

    /// Fill holes within a stored part without awarding sleep. A gap between parts has no
    /// writable row and stays awake, as required by editStages.
    private static func filled(_ spans: [StageSegment], from start: Int, to end: Int) -> [StageSegment] {
        var result: [StageSegment] = [], cursor = start
        for span in spans.sorted(by: { $0.start < $1.start }) {
            let lo = max(cursor, span.start), hi = min(end, span.end)
            guard hi > lo else { continue }
            if cursor < lo { result.append(StageSegment(start: cursor, end: lo, stage: "unscored")) }
            result.append(StageSegment(start: lo, end: hi, stage: span.stage == "awake" ? "wake" : span.stage))
            cursor = hi
        }
        if cursor < end { result.append(StageSegment(start: cursor, end: end, stage: "unscored")) }
        return result
    }

    public static func editorSegments(_ night: CoreRead.Night) -> [StageSegment] {
        filled(night.stages.map { StageSegment(start: $0.start, end: $0.end, stage: $0.stage) },
               from: night.startTs, to: night.endTs)
    }

    private static func timeline(_ rows: [CachedSleepSession], _ ref: NightRef) throws -> (spans: [StageSegment], gaps: [Int]) {
        var spans: [StageSegment] = [], gaps: [Int] = [], cursor = ref.startTs
        for row in rows.sorted(by: { $0.effectiveStartTs < $1.effectiveStartTs }) where row.endTs > ref.startTs {
            let start = max(ref.startTs, row.effectiveStartTs)
            guard start >= cursor, row.endTs <= ref.endTs else { throw SleepWriteRefusal.sleepChanged }
            if start > cursor {
                gaps.append(spans.count)
                spans.append(StageSegment(start: cursor, end: start, stage: "wake"))
            }
            spans += filled(AnalyticsEngine.decodeStages(row.stagesJSON), from: start, to: row.endTs)
            cursor = row.endTs
        }
        guard cursor == ref.endTs, !spans.isEmpty else { throw SleepWriteRefusal.sleepChanged }
        return (spans, gaps)
    }

    package static func editorSnapshot(_ ref: NightRef, store: WhoopStore) async throws
        -> (spans: [StageSegment], gaps: [Int], canUndo: Bool) {
        try await store.withSleepUndoRead { ctx in
            let rows = try CoreRead.sleepRows(ctx, for: ref)
            let result = try timeline(rows, ref)
            let edited = try rows.contains { try SleepEditBase.kept(ctx, row: $0, owner: ref.ownerId) != nil }
            return (result.spans, result.gaps, edited)
        }
    }

    /// A ref identifies the interval, but cannot detect another stage edit with unchanged times.
    private static func validate(_ expected: [StageSegment]?, rows: [CachedSleepSession], ref: NightRef) throws {
        try Task.checkCancellation()
        if let expected, try timeline(rows, ref).spans != expected { throw SleepWriteRefusal.sleepChanged }
    }

    /// Gives a night or a nap new times. The stages are worked out again from the readings, by the stager the user chose.
    public static func editNight(_ ref: NightRef, start: Int, end: Int, store: WhoopStore, now: Int,
                                 undoId: String = UndoTap.newId(), expected: [StageSegment]? = nil) async throws {
        try await reported {
            let settings = CoreAnalysis.loadLastSettings(from: store)
            _ = try await edit(ref, start: start, end: end, staging: .init(method: settings.sleepStagerMethod,
                                                                           motionAwareWake: settings.motionAwareWake),
                               store: store, now: now, undoId: undoId, expected: expected)
        }
    }

    /// Adds a nap that the app did not find, once, beside the nights the app keeps for that strap. Without readings for those
    /// hours it is saved with its length and nothing about being asleep. The same nap a second time is already there.
    public static func addNap(strapId: String, start: Int, end: Int, store: WhoopStore, now: Int,
                              undoId: String = UndoTap.newId()) async throws {
        try await reported {
            let owner = DeviceOrigin.computedId(for: strapId)
            @Sendable func window(_ ctx: WhoopStore.SleepUndoReadContext) throws -> Range<Int>? {
                do {
                    let fitted = try clear([(start: start, end: end)], .nap, ctx: ctx, reader: sources(ctx, owner: owner, store: store),
                                           owner: owner, now: now)
                    return fitted[0].start..<fitted[0].end
                } catch let SleepWriteRefusal.window(.overlapsSleep(other))
                            where other.kind == .nap && other.start / 60 == start / 60 && other.end / 60 == end / 60 {
                    return nil
                }
            }
            guard let hours = try await store.withSleepUndoRead({ ctx in try window(ctx) }) else { return }
            let measured = try await EditedSleepHeal.napStages(store: store, deviceId: DeviceOrigin.physicalId(from: owner),
                                                               start: hours.lowerBound, end: hours.upperBound)
            let stages = measured ?? AnalyticsEngine.encodeStages(
                [StageSegment(start: hours.lowerBound, end: hours.upperBound, stage: "unscored")])
            let minutes = SleepStageTotals.minutes(fromStagesJSON: stages)
            let efficiency = minutes.flatMap { $0.asleep > 0 ? $0.asleep / $0.inBed : nil }
            try await store.withSleepUndoWrite { tx in
                guard try window(tx.read) == hours else { throw SleepWriteRefusal.sleepChanged }
                // A night whose start was moved is still kept under the start the app found. That second is taken.
                var key = hours.lowerBound
                while try storedRow(tx.read, owner: owner, start: key) != nil { key += 1 }
                let nap = CachedSleepSession(startTs: key, endTs: hours.upperBound, efficiency: efficiency, restingHr: nil, avgHrv: nil,
                                             stagesJSON: stages, userEdited: true, deviceId: owner)
                let tap = UndoTap(.nap, .added, id: undoId, moment: key, day: StoreReader.sleepEndDayKey(nap.endTs), nowMs: Int64(now) * 1_000)
                try change(tx, tap, [nap], owner: owner) {
                    _ = try tx.deleteHostStateValue(forKey: SleepEditBase.key(owner: owner, start: key))
                    try tx.insertManualSleepSession(deviceId: owner, startTs: key, endTs: hours.upperBound,
                                                    efficiency: efficiency, stagesJSON: stages)
                }
            }
        }
    }

    /// Sets the stages of a night, one of them or all. The list covers the night as the page shows it, from its first
    /// second to its last. The night counts as edited, and its original is kept for `undoEdit`.
    public static func editStages(_ ref: NightRef, stages: [StageSegment], store: WhoopStore, now: Int,
                                  undoId: String = UndoTap.newId(), expected: [StageSegment]? = nil) async throws {
        try await reported {
            try await store.withSleepUndoWrite { tx in
                // A part that ends before the shown night is a stretch awake in bed that the page leaves out.
                let rows = try CoreRead.sleepRows(tx.read, for: ref).filter { $0.endTs > ref.startTs }
                try validate(expected, rows: rows, ref: ref)
                guard let night = span(rows) else { throw SleepWriteRefusal.sleepChanged }
                try SleepWriteRefusal.check(SleepEditGuard.check(.night, start: night.startTs, end: night.endTs, now: now, stored: []))
                var proposal = stages
                if expected != nil, night.startTs < ref.startTs, let first = rows.first(where: { $0.effectiveStartTs == night.startTs }) {
                    let prefix = filled(AnalyticsEngine.decodeStages(first.stagesJSON), from: night.startTs, to: ref.startTs)
                    proposal = prefix + stages
                }
                let list = joined(proposal)
                guard list.first?.start == night.startTs, list.last?.end == night.endTs else { throw SleepWriteRefusal.stagesDoNotFill }
                // Between two parts the page shows the night as awake, and no row holds those hours.
                let inside = rows.reduce(0) { $0 + asleep(clip(list, from: $1.effectiveStartTs, to: $1.endTs)) }
                guard inside == asleep(list) else { throw SleepWriteRefusal.stagesDoNotFill }
                let tap = try Self.tap(.changed, rows, owner: ref.ownerId, id: undoId, ctx: tx.read, nowMs: Int64(now) * 1_000)
                try change(tx, tap, rows, owner: ref.ownerId) {
                    for row in rows {
                        let mine = clip(list, from: row.effectiveStartTs, to: row.endTs)
                        let stored = AnalyticsEngine.decodeStages(row.stagesJSON)
                        let originalSpans = expected == nil ? stored : filled(stored, from: row.effectiveStartTs, to: row.endTs)
                        guard mine != joined(originalSpans) else { continue }
                        var original = try SleepEditBase.read(tx.read, row: row, owner: ref.ownerId)
                        let text = AnalyticsEngine.encodeStages(mine)
                        try checkStages(text, mine, row, isNap: original.isAddedByHand(row))
                        original.stagesByHand = true
                        try original.keep(tx, row: row, owner: ref.ownerId)
                        try tx.updateSleepSessionEditedStages(deviceId: ref.ownerId, startTs: row.startTs, stagesJSON: text)
                        try tx.markAnalysisInputsChanged(deviceId: ref.ownerId,
                                                         timestamps: CoreWrite.daySpan(row.effectiveStartTs, row.endTs))
                    }
                }
            }
        }
    }

    /// Puts back the times and stages that the app found, or that the user gave a nap when adding it. Refused when the hours
    /// it takes back hold a sleep the user set since.
    public static func undoEdit(_ ref: NightRef, store: WhoopStore, now: Int = Int(Date().timeIntervalSince1970),
                                undoId: String = UndoTap.newId(), expected: [StageSegment]? = nil) async throws {
        try await reported {
            try await store.withSleepUndoWrite { tx in
                let rows = try CoreRead.sleepRows(tx.read, for: ref)
                guard !rows.isEmpty else { throw SleepWriteRefusal.sleepChanged }
                try validate(expected, rows: rows, ref: ref)
                let found = try rows.filter { try !SleepEditBase.read(tx.read, row: $0, owner: ref.ownerId).isAddedByHand($0) }
                let tap = try Self.tap(.changed, rows, owner: ref.ownerId, id: undoId, ctx: tx.read, nowMs: Int64(now) * 1_000)
                let undone = try change(tx, tap, rows, owner: ref.ownerId) { () -> Bool in
                    var undone = false
                    for row in rows {
                        guard let original = try SleepEditBase.kept(tx.read, row: row, owner: ref.ownerId) else { continue }
                        // Hours the sleep has now are its own. Only hours it gets back can hold another one, and that can be a nap
                        // the user joined to this night.
                        if original.start < row.effectiveStartTs || row.endTs < original.end {
                            try refuseOverlap(tx.read, owner: ref.ownerId, start: original.start, end: original.end,
                                              editing: found.contains(row) ? found : [row], store: store)
                        }
                        if !original.edited { try lift(tx, owner: ref.ownerId, start: original.start, end: original.end) }
                        try tx.updateSleepSessionWindowAndStages(
                            deviceId: ref.ownerId, startTs: row.startTs,
                            startTsAdjusted: original.start == row.startTs ? nil : original.start,
                            endTs: original.end, userEdited: original.edited, stagesJSON: original.stages
                        )
                        _ = try tx.deleteHostStateValue(forKey: SleepEditBase.key(owner: ref.ownerId, start: row.startTs))
                        try tx.markAnalysisInputsChanged(deviceId: ref.ownerId, timestamps: CoreWrite.daySpan(
                            min(original.start, row.effectiveStartTs), max(original.end, row.endTs)))
                        undone = true
                    }
                    return undone
                }
                guard undone else { throw SleepWriteRefusal.nothingToUndo }
            }
        }
    }

    /// In order of time, with neighbours of one stage as one.
    private static func joined(_ stages: [StageSegment]) -> [StageSegment] {
        stages.sorted { $0.start < $1.start }.reduce(into: []) { list, next in
            let stage = next.stage == "awake" ? "wake" : next.stage
            if let last = list.last, last.end == next.start, last.stage == stage {
                list[list.count - 1].end = next.end
            } else {
                list.append(StageSegment(start: next.start, end: next.end, stage: stage))
            }
        }
    }

    /// Seconds that are not awake.
    private static func asleep(_ stages: [StageSegment]) -> Int {
        stages.reduce(0) { $1.stage == "wake" ? $0 : $0 + $1.end - $1.start }
    }

    /// `text` has to fill the row without a gap or an overlap, with stages that `SleepStageTotals` can count.
    private static func checkStages(_ text: String?, _ stages: [StageSegment], _ row: CachedSleepSession, isNap: Bool) throws {
        guard let first = stages.first, let last = stages.last, first.start == row.effectiveStartTs, last.end == row.endTs,
              zip(stages, stages.dropFirst()).allSatisfy({ $0.end == $1.start }),
              let minutes = SleepStageTotals.minutes(fromStagesJSON: text),
              Int(((minutes.inBed + minutes.unscored) * 60).rounded()) == row.endTs - row.effectiveStartTs
        else { throw SleepWriteRefusal.stagesDoNotFill }
        guard !isNap || minutes.light + minutes.deep + minutes.rem == 0 else { throw SleepWriteRefusal.napHasNoStages }
    }

    /// The answer a write would give now, for a page to show before Save. A night or a nap that is being changed is
    /// named by `editing`, a workout by the id of its row (`StoredWindow.id`): neither is in its own way.
    public static func checkWindow(_ kind: TimeWindowKind, start: Int, end: Int, strapId: String, editing: NightRef? = nil,
                                   replacing workoutId: String? = nil, store: WhoopStore,
                                   now: Int) async throws -> TimeWindowAnswer {
        try await store.withSleepUndoRead { ctx -> TimeWindowAnswer in
            do {
                if let editing {
                    _ = try plan(ctx, editing, start: start, end: end, store: store, now: now)
                    return .ok
                }
                let owner = DeviceOrigin.computedId(for: strapId)
                let reader = try sources(ctx, owner: owner, store: store)
                if kind == .workout {
                    let stored = try storedWorkouts(ctx, reader: reader, from: start, to: end).filter { $0.id != workoutId }
                    return checkedWindowDecision(kind, start: start, end: end, now: now, stored: stored)
                }
                _ = try clear([(start: start, end: end)], kind, ctx: ctx, reader: reader, owner: owner, now: now)
                return .ok
            } catch let SleepWriteRefusal.window(answer) {
                return answer
            }
        }
    }

    /// Gives a stored night or nap new times. Throws `SleepWriteRefusal`, or the store's own error; either way nothing
    /// changed. Twice with the same times changes nothing the second time.
    static func edit(_ ref: NightRef, start: Int, end: Int, staging: EditedSleepHeal.Staging, store: WhoopStore,
                     now: Int, undoId: String, expected: [StageSegment]? = nil) async throws -> Edited {
        let planned = try await store.withSleepUndoRead { ctx in
            try plan(ctx, ref, start: start, end: end, store: store, now: now)
        }
        var measuredStages: [String?] = []
        for part in planned {
            // A nap the user joined to the night is not staged again because the night has new times.
            if planned.count > 1, part.keepsItsTimes, part.original.isAddedByHand(part.row) {
                measuredStages.append(part.row.stagesJSON); continue
            }
            if part.isOriginal { measuredStages.append(part.original.stages); continue }
            if part.original.stagesByHand == true { measuredStages.append(part.stagesByHand); continue }
            let strap = DeviceOrigin.physicalId(from: ref.ownerId)
            let measured = part.original.isAddedByHand(part.row)
                ? try await EditedSleepHeal.napStages(store: store, deviceId: strap, start: part.start, end: part.end)
                : try await EditedSleepHeal.measuredStages(store: store, deviceId: strap, start: part.start, end: part.end,
                                                           staging: staging)
            measuredStages.append(measured ?? SleepWindowReclip.reclipPreservingUnscored(
                stagesJSON: part.original.stages, sessionStart: part.original.start, oldEnd: part.original.end,
                newStart: part.start, newEnd: part.end))
        }
        let newStages = measuredStages
        return try await store.withSleepUndoWrite { tx -> Edited in
            // Planned again in the write's own transaction: a sleep stored since then is seen, and refuses it.
            guard try plan(tx.read, ref, start: start, end: end, store: store, now: now) == planned
            else { throw SleepWriteRefusal.sleepChanged }
            let rows = planned.map(\.row)
            try validate(expected, rows: rows, ref: ref)
            let tap = try Self.tap(.changed, rows, owner: ref.ownerId, id: undoId, ctx: tx.read, nowMs: Int64(now) * 1_000)
            let changed = try change(tx, tap, rows, owner: ref.ownerId, from: start, to: end) { () -> Bool in
                var changed = false
                for (part, stages) in zip(planned, newStages) {
                    let row = part.row, edited = part.isOriginal ? part.original.edited : true
                    guard part.start != row.effectiveStartTs || part.end != row.endTs || edited != row.userEdited ||
                          stages != row.stagesJSON else { continue }
                    if part.isOriginal {
                        _ = try tx.deleteHostStateValue(forKey: SleepEditBase.key(owner: ref.ownerId, start: row.startTs))
                    } else {
                        try part.original.keep(tx, row: row, owner: ref.ownerId)
                    }
                    if !edited { try lift(tx, owner: ref.ownerId, start: part.start, end: part.end) }
                    try tx.updateSleepSessionWindowAndStages(
                        deviceId: ref.ownerId, startTs: row.startTs,
                        startTsAdjusted: part.start == row.startTs ? nil : part.start,
                        endTs: part.end, userEdited: edited, stagesJSON: stages
                    )
                    changed = true
                }
                return changed
            }
            if changed {
                try tx.markAnalysisInputsChanged(deviceId: ref.ownerId, timestamps:
                    planned.flatMap { [$0.start, $0.end] } + [ref.groupStartTs, ref.groupEndTs])
            }
            return Edited(parts: planned.count, changed: changed)
        }
    }

    /// What an edit writes for each stored part of `ref`, or why it may not. The first part takes the new start and the last
    /// one the new end. Every edge in between stays where it is now, and not where the app first found it: the hours the user
    /// cut off there can hold a nap that they joined to the night since (`SleepNightOverrides.mergeSplit`).
    private static func plan(_ ctx: WhoopStore.SleepUndoReadContext, _ ref: NightRef, start: Int, end: Int, store: WhoopStore,
                             now: Int) throws -> [PlannedPart] {
        let rows = try CoreRead.sleepRows(ctx, for: ref)
        let parts = try rows.map { (row: $0, original: try SleepEditBase.read(ctx, row: $0, owner: ref.ownerId)) }
            .sorted { $0.row.effectiveStartTs < $1.row.effectiveStartTs }
        guard let first = parts.first, let last = parts.last else { throw SleepWriteRefusal.sleepChanged }
        let kind: TimeWindowKind = parts.allSatisfy({ $0.original.isAddedByHand($0.row) }) ? .nap : .night
        let lo = first.original.snapStart(start), hi = last.original.snapEnd(end)
        try SleepWriteRefusal.check(SleepEditGuard.check(kind, start: lo, end: hi, now: now, stored: []))
        guard parts.count == 1 || parts.allSatisfy({ $0.row.effectiveStartTs < hi && lo < $0.row.endTs })
        else { throw SleepWriteRefusal.outsideFragments }
        let windows = try clear(parts.indices.map { i in
            (start: i == 0 ? lo : max(lo, parts[i].row.effectiveStartTs),
             end: i == parts.count - 1 ? hi : min(hi, parts[i].row.endTs))
        }, kind, ctx: ctx, reader: sources(ctx, owner: ref.ownerId, store: store), owner: ref.ownerId, editing: rows, now: now)
        return zip(parts, windows).map { PlannedPart(row: $0.row, original: $0.original, start: $1.start, end: $1.end) }
    }

    /// The times that `windows` may be stored with, or the refusal. Called inside the write's own transaction, so it
    /// compares with what is stored at that moment and not with a list a page read earlier.
    ///
    /// Pages show whole minutes: a nap that starts at 07:00 looks clear of a night that ended at 07:00:30. The scorer
    /// drops a night that shares one second with a sleep the user set, so the new edge moves to the stored one.
    private static func clear(_ windows: [(start: Int, end: Int)], _ kind: TimeWindowKind, ctx: WhoopStore.SleepUndoReadContext,
                              reader: StoreReader, owner: String, editing: [CachedSleepSession] = [],
                              now: Int) throws -> [(start: Int, end: Int)] {
        guard let from = windows.map(\.start).min(), let to = windows.map(\.end).max() else { return [] }
        let others = try sleeps(ctx, reader: reader, owner: owner, from: from, to: to, editing: editing)
        return try windows.map { window in
            var (start, end) = window
            for other in others {
                if start < other.end, start / 60 == other.end / 60 { start = other.end }
                if end > other.start, end / 60 == other.start / 60 { end = other.start }
            }
            try SleepWriteRefusal.check(checkedWindowDecision(kind, start: start, end: end, now: now, stored: others))
            return (start: start, end: end)
        }
    }

    private static func checkedWindowDecision(_ kind: TimeWindowKind, start: Int, end: Int, now: Int,
                                              stored: [StoredWindow]) -> TimeWindowAnswer {
        guard end > start else { return .endNotAfterStart }
        guard end <= now else { return .endsInFuture }
        let (duration, overflow) = end.subtractingReportingOverflow(start)
        guard !overflow, duration <= SleepEditGuard.maxSeconds else {
            return .tooLong(maxSeconds: SleepEditGuard.maxSeconds)
        }
        guard let checkedStart = try? GooseInstant(validatingEpochSeconds: start),
              let checkedEnd = try? GooseInstant(validatingEpochSeconds: end),
              let checkedNow = try? GooseInstant(validatingEpochSeconds: now) else {
            return start < 0 ? .endNotAfterStart : .endsInFuture
        }
        return SleepEditGuard.check(kind, start: checkedStart, end: checkedEnd, now: checkedNow, stored: stored)
    }

    /// Every sleep that a new window may not touch. A night stored in parts is one sleep. Left out are the night being
    /// edited, the copy of it that another source holds (`SleepSessionDedup`), what the user deleted, and blocks with
    /// too little sleep for a page to show them.
    private static func sleeps(_ ctx: WhoopStore.SleepUndoReadContext, reader: StoreReader, owner: String, from: Int, to: Int,
                               editing: [CachedSleepSession]) throws -> [StoredWindow] {
        let raw = reader.sourceIDs(for: .raw).map(\.value)
        let hidden = try SleepAnalysisInputs.sleepDismissals(ctx: ctx, deviceIds: raw).map { (start: $0.start, end: $0.end) }
        func visible(_ ids: [String]) throws -> [CachedSleepSession] {
            try ids.flatMap { id -> [CachedSleepSession] in
                try ctx.sleepSessions(deviceId: id, from: from - 2 * 86_400, to: to + 86_400, limit: 4000)
                    .filter { $0.endTs > $0.effectiveStartTs && !DismissedSleepSpans.isSuppressed(
                        sessionStart: $0.effectiveStartTs, sessionEnd: $0.endTs, windows: hidden) }
            }
        }
        let imported = try visible(raw), computed = try visible(reader.sourceIDs(for: .computed).map(\.value))
        // What the pages show, and the rows of this owner that an import hides: the scorer still reads those.
        let shown = StoreReader.mergedSleepSessions(imported: imported, computed: computed)
        let shownIds = Set(shown.map(rowId)), editingIds = Set(editing.map(rowId))
        let rows = shown + (imported + computed).filter { $0.deviceId == owner && !shownIds.contains(rowId($0)) }
        let byHand = Set(try (rows + editing).filter { row in
            try readableOriginal(ctx, row, owner: row.deviceId ?? owner)?.isAddedByHand(row) == true
        }.map(rowId))
        let before = span(editing.filter { !byHand.contains(rowId($0)) })

        var windows: [StoredWindow] = []
        for day in Dictionary(grouping: rows, by: { "\($0.deviceId ?? owner) \(StoreReader.sleepEndDayKey($0.endTs))" }).values {
            let night = SleepNight.mainGroup(day.filter { !byHand.contains(rowId($0)) },
                                             offsetSec: HostTimeZone.offsetSec(forEpoch: day[0].endTs))
            let nightIds = Set(night.map(rowId))
            let naps = day.filter { row in
                !nightIds.contains(rowId(row)) && (row.userEdited || SleepNight.asleepMinutes(
                    row.stagesJSON, effectiveStartTs: row.effectiveStartTs) >= SleepNight.napMinAsleepMinutes)
            }
            for (kind, parts) in [(TimeWindowKind.night, night)] + naps.map({ (TimeWindowKind.nap, [$0]) }) {
                let rest = parts.filter { !editingIds.contains(rowId($0)) }
                guard let first = rest.first, let whole = span(rest) else { continue }
                if let before, first.deviceId != owner, !byHand.contains(rowId(first)),
                   SleepSessionDedup.isDuplicate(whole, before) { continue }
                windows.append(StoredWindow(kind: kind, id: rowId(first), start: whole.startTs, end: whole.endTs))
            }
        }
        return windows
    }

    /// The workouts on the list that lie in the hours `from` to `to`.
    static func storedWorkouts(_ ctx: WhoopStore.SleepUndoReadContext, reader: StoreReader, from: Int, to: Int) throws -> [StoredWindow] {
        let ids = StoreReader.workoutNamespaces(rawIds: reader.sourceIDs(for: .raw).map(\.value))
        let result = try ctx.overlappingWorkoutsAndDismissals(namespaces: ids, from: from, to: to)
        return result.workouts.compactMap { entry in
            guard !WorkoutSource.isDismissed(entry.row, spans: result.dismissed) else { return nil }
            return StoredWindow(
                kind: .workout,
                id: CoreWrite.id(of: WorkoutKey(deviceId: entry.deviceId, startTs: entry.row.startTs, sport: entry.row.sport)),
                start: entry.row.startTs,
                end: entry.row.endTs
            )
        }
    }

    /// The ids a page reads for this owner, with every WHOOP that was ever paired.
    static func sources(_ ctx: WhoopStore.SleepUndoReadContext, owner: String, store: WhoopStore) throws -> StoreReader {
        StoreReader(store: store, activeDeviceId: DeviceOrigin.physicalId(from: owner),
                    registeredWhoopIds: try ctx.registeredWhoopDeviceIds())
    }

    private static func rowId(_ row: CachedSleepSession) -> String { "\(row.deviceId ?? ""):\(row.startTs)" }

    /// From the first start to the last end.
    private static func span(_ rows: [CachedSleepSession]) -> CachedSleepSession? {
        guard let start = rows.map(\.effectiveStartTs).min(), let end = rows.map(\.endTs).max() else { return nil }
        return CachedSleepSession(startTs: start, endTs: end, efficiency: nil, restingHr: nil, avgHrv: nil, stagesJSON: nil)
    }
}

// MARK: - Taking a night or a nap out, and bringing it back

/// One stored part of a deleted night, as it was, for Android's old page of the night: it gives this back to `sleep.undoDelete`. Every other
/// Undo goes by the tap (`CoreUndo`).
struct DeletedSleep: Encodable, Equatable, Sendable {
    let row: CachedSleepSession
    let motionJSON, sleepStateJSON: String?
    /// The kept original, when the user had changed the night.
    let editBase: String?

    func encode(to encoder: Encoder) throws {
        try row.encode(to: encoder)
        var fields = encoder.container(keyedBy: CodingKeys.self)
        try fields.encodeIfPresent(motionJSON, forKey: .motionJSON)
        try fields.encodeIfPresent(sleepStateJSON, forKey: .sleepStateJSON)
        try fields.encodeIfPresent(editBase, forKey: .editBase)
    }

    private enum CodingKeys: String, CodingKey { case motionJSON, sleepStateJSON, editBase }
}

extension CoreSleepActions {
    /// Deletes a night or a nap, all its parts at once. `CoreUndo` brings it back.
    @discardableResult
    public static func deleteNight(_ ref: NightRef, store: WhoopStore, now: Int) async throws -> UndoTap {
        try await deleteNight(ref, store: store, nowMs: Int64(now) * 1_000)
    }

    /// Deletes a night or a nap at millisecond resolution (`nowMs`), defaulting to `store.clockNowMs()`.
    @discardableResult
    public static func deleteNight(_ ref: NightRef, store: WhoopStore, nowMs: Int64? = nil,
                                   undoId: String = UndoTap.newId(), expected: [StageSegment]? = nil) async throws -> UndoTap {
        let resolvedNowMs = nowMs ?? store.clockNowMs()
        return try await reported {
            guard let tap = try await store.withSleepUndoWrite({ tx in try delete(tx, ref, nowMs: resolvedNowMs, undoId: undoId, expected: expected).tap })
            else { throw SleepWriteRefusal.sleepChanged }
            return tap
        }
    }

    /// No tap and no part when the night is not stored as the page showed it.
    static func delete(_ tx: WhoopStore.SleepUndoWriteContext, _ ref: NightRef, nowMs: Int64, undoId: String = UndoTap.newId(),
                       expected: [StageSegment]? = nil) throws -> (tap: UndoTap?, parts: [DeletedSleep]) {
        let rows = try CoreRead.sleepRows(tx.read, for: ref)
        try validate(expected, rows: rows, ref: ref)
        guard let tap = try Self.tap(.deleted, rows, owner: ref.ownerId, id: undoId, ctx: tx.read, nowMs: nowMs) else { return (nil, []) }
        return try changeWithDynamicCopies(tx, tap, rows, owner: ref.ownerId) { recordCopy in
            let deleted = try rows.map { row in
                let tracks = try tx.read.sleepSessionTracks(owner: ref.ownerId, startTs: row.startTs)
                let original = row.userEdited
                    ? try tx.read.hostStateValue(forKey: SleepEditBase.key(owner: ref.ownerId, start: row.startTs)) : nil
                try remove(tx, row, owner: ref.ownerId)
                return DeletedSleep(row: row, motionJSON: tracks?.motionJSON, sleepStateJSON: tracks?.sleepStateJSON,
                                    editBase: original)
            }
            if let day = tap.day, let maxEnd = rows.map(\.endTs).max() {
                try clearImportedSleepSummaryIfNoSurvivingSessions(
                    tx,
                    owner: ref.ownerId,
                    day: day,
                    fallbackEndTs: maxEnd,
                    recordCopy: recordCopy
                )
            }
            return (tap, deleted)
        }
    }

    /// Unbounded query over `sleepSession` bounded on `endTs` (no `LIMIT` cap) returning all stored sessions for `owner`
    /// whose wake timestamp resolves to logical `day`.
    private static func sleepSessionsEndingOnDay(
        _ ctx: WhoopStore.SleepUndoReadContext,
        owner: String,
        day: String,
        fallbackEndTs: Int
    ) throws -> [CachedSleepSession] {
        let anchor = HostTimeZone.startOfDayEpoch(forDayKey: day) ?? fallbackEndTs
        let lowerEnd = anchor - 2 * 86_400
        let upperEnd = anchor + 3 * 86_400
        return try ctx.sleepSessionsInEndClosedRange(owner: owner, endFrom: lowerEnd, endToInclusive: upperEnd)
            .filter { StoreReader.sleepEndDayKey($0.endTs) == day }
    }

    /// Clears imported sleep summary columns on `dailyMetric` and imported sleep keys on `metricSeries` strictly for
    /// `(owner, day)` when `owner` is a non-computed source and zero active (non-dismissed) `sleepSession` rows remain on `day`.
    /// When a sibling session survives, performs zero writes and records zero Undo copies.
    /// When zero sessions survive, records non-figure field-scoped `UndoCopies.Copy` entries strictly for the sleep columns
    /// and `metricSeries` rows that actually existed and were cleared.
    private static func clearImportedSleepSummaryIfNoSurvivingSessions(
        _ tx: WhoopStore.SleepUndoWriteContext,
        owner: String,
        day: String,
        fallbackEndTs: Int,
        recordCopy: (UndoCopies.Copy) -> Void
    ) throws {
        guard !owner.isEmpty, !day.isEmpty,
              !owner.hasSuffix(DeviceRegistryStore.computedSuffix) else { return }
        let remainingOnDay = try sleepSessionsEndingOnDay(tx.read, owner: owner, day: day, fallbackEndTs: fallbackEndTs)
        if !remainingOnDay.isEmpty {
            let dismissals = try SleepAnalysisInputs.sleepDismissals(
                ctx: tx.read,
                deviceIds: [DeviceOrigin.physicalId(from: owner)]
            ).map { (start: $0.start, end: $0.end) }
            let hasSurvivingSession = remainingOnDay.contains { session in
                session.endTs > session.effectiveStartTs && !DismissedSleepSpans.isSuppressed(
                    sessionStart: session.effectiveStartTs,
                    sessionEnd: session.endTs,
                    windows: dismissals
                )
            }
            if hasSurvivingSession { return }
        }
        try tx.clearImportedSleepSummary(
            owner: owner,
            day: day,
            dailyColumns: importedSleepDailyColumns,
            metricKeys: importedSleepMetricKeys,
            recordCopy: recordCopy
        )
    }

    /// Takes one row out and marks its hours as deleted: the hours the app found and the hours the user set. Without the
    /// marker the next scoring finds the night again. A sleep the user added by hand gets none: nothing finds it again, and
    /// the marker would hide a later night in those hours. A deletion that was under it is still there and counts again.
    ///
    /// The kept original stays under its key. Only an edited row reads it, so it waits for undo and misleads nobody.
    private static func remove(_ tx: WhoopStore.SleepUndoWriteContext, _ row: CachedSleepSession, owner: String) throws {
        let hours = try deletedHours(tx.read, row, owner: owner)
        _ = try tx.deleteSleepSessionRow(deviceId: owner, startTs: row.startTs)
        if !hours.addedByHand { try markDeleted(tx, owner: owner, start: hours.start, end: hours.end) }
        try tx.markAnalysisInputsChanged(deviceId: owner, timestamps: CoreWrite.daySpan(hours.start, hours.end))
    }

    /// Puts one row back and takes back the marker that `remove` made. Returns its rowid.
    private static func restore(_ tx: WhoopStore.SleepUndoWriteContext, _ deleted: DeletedSleep, store: WhoopStore) throws -> Int64 {
        let row = deleted.row, owner = row.deviceId ?? ""
        // Brought back already. A second undo must not reach for another deletion.
        if try storedRow(tx.read, owner: owner, start: row.startTs) == row {
            return try tx.read.sleepSessionRowId(owner: owner, startTs: row.startTs) ?? 0
        }
        if let editBase = deleted.editBase {
            try tx.setHostStateValue(editBase, forKey: SleepEditBase.key(owner: owner, start: row.startTs))
        }
        try refuseOverlap(tx.read, owner: owner, start: row.effectiveStartTs, end: row.endTs, editing: [row], store: store)
        let hours = try deletedHours(tx.read, row, owner: owner)
        if !hours.addedByHand { try unmark(tx, row, owner: owner, start: hours.start, end: hours.end) }
        let rowId = try tx.upsertFullSleepSession(owner: owner, row: row, motionJSON: deleted.motionJSON,
                                                  sleepStateJSON: deleted.sleepStateJSON)
        try tx.markAnalysisInputsChanged(deviceId: owner, timestamps: CoreWrite.daySpan(hours.start, hours.end))
        for kept in try tx.read.whoTookAwaySleepSession(owner: owner, startTs: row.startTs) {
            let checkNowMs = store.clockNowMs()
            if try tx.read.undoInTheWay(of: kept, nowMs: checkNowMs) != nil
                || tx.read.hasImportedSleepSummaryConflict(
                    of: kept,
                    dailyColumns: importedSleepDailyColumns,
                    metricKeys: importedSleepMetricKeys
                ) {
                throw SleepWriteRefusal.sleepChanged
            }
            for copy in kept.copies where !copy.isFigure && (copy.table == "dailyMetric" || copy.table == "metricSeries") {
                if let before = copy.before {
                    try tx.putBackUndoCopyRow(table: copy.table, key: copy.key, before: before)
                }
            }
            try putFiguresBack(tx, kept)
            try tx.forgetUndoTap(kept.tap.id)
        }
        return rowId
    }

    /// For times that were stored before: only a sleep set in those hours since can be in the way.
    private static func refuseOverlap(_ ctx: WhoopStore.SleepUndoReadContext, owner: String, start: Int, end: Int,
                                      editing: [CachedSleepSession], store: WhoopStore) throws {
        let others = try sleeps(ctx, reader: sources(ctx, owner: owner, store: store), owner: owner, from: start, to: end, editing: editing)
        let answer = SleepEditGuard.check(.night, start: start, end: end, now: end, stored: others)
        if case .overlapsSleep = answer { throw SleepWriteRefusal.window(answer) }
    }

    /// The hours a deletion stands for.
    private static func deletedHours(_ ctx: WhoopStore.SleepUndoReadContext, _ row: CachedSleepSession,
                                     owner: String) throws -> (start: Int, end: Int, addedByHand: Bool) {
        let original = try readableOriginal(ctx, row, owner: owner)
        return (start: min(row.startTs, row.effectiveStartTs, original?.start ?? row.startTs),
                end: max(row.endTs, original?.end ?? row.endTs), addedByHand: original?.isAddedByHand(row) == true)
    }

    /// Only an edit has to stop at an original that cannot be read. Anything else goes on without it.
    private static func readableOriginal(_ ctx: WhoopStore.SleepUndoReadContext, _ row: CachedSleepSession, owner: String) throws -> SleepEditBase? {
        do { return try SleepEditBase.read(ctx, row: row, owner: owner) }
        catch SleepWriteRefusal.originalUnreadable { return nil }
    }

    /// The marker of one deletion. It is never joined to another, or the undo of the one would take back both: when a deletion
    /// starts in that very second already, this one starts a second before it.
    private static func markDeleted(_ tx: WhoopStore.SleepUndoWriteContext, owner: String, start: Int, end: Int) throws {
        var from = start
        while let held = try tx.read.dismissedSleepEndTs(owner: owner, startTs: from), held != end { from -= 1 }
        try mark(tx, owner: owner, start: from, end: end)
    }

    private static func mark(_ tx: WhoopStore.SleepUndoWriteContext, owner: String, start: Int, end: Int, visible: Bool = true) throws {
        try tx.upsertDismissedSleepMarker(owner: owner, start: start, end: end, visible: visible)
    }

    /// THE undo of one deletion: it takes back the marker of these very hours. Another deletion that the user made inside them
    /// stays, such as a nap in hours that the night was only made to cover later.
    private static func unmark(_ tx: WhoopStore.SleepUndoWriteContext, _ row: CachedSleepSession, owner: String, start: Int, end: Int) throws {
        // Its own start, or the first free second before it (`markDeleted`).
        let removed = try tx.deleteLatestMatchingDismissedSleepMarker(owner: owner, end: end, startWindow: (start - 60)...start)
        // An older build joined it to a marker with the same start. A sleep the app found shows only without that one.
        if removed == 0, !row.userEdited { try lift(tx, owner: owner, start: start, end: end, joinedAt: start) }
    }

    /// Takes back every deletion between `start` and `end`, for a sleep that the app found and that the user brings back there:
    /// the pages and the scorer hide every such sleep that touches a marker. A sleep the user set needs none of this
    /// (`SleepAnalysisInputs.inForce`). With `joinedAt` only the marker that starts there.
    private static func lift(_ tx: WhoopStore.SleepUndoWriteContext, owner: String, start: Int, end: Int, joinedAt: Int? = nil) throws {
        let markers = try SleepAnalysisInputs.storedSleepDismissals(ctx: tx.read, deviceIds: [DeviceOrigin.physicalId(from: owner)])
        for marker in markers where marker.start < end && start < marker.end && marker.start == joinedAt ?? marker.start {
            let visible = try tx.read.dismissedSleepManagementVisible(owner: marker.id, startTs: marker.start) ?? true
            _ = try tx.deleteDismissedSleepRow(deviceId: marker.id, startTs: marker.start)
            if marker.start < start { try mark(tx, owner: marker.id, start: marker.start, end: start, visible: visible) }
            if end < marker.end { try mark(tx, owner: marker.id, start: end, end: marker.end, visible: visible) }
        }
    }

    // MARK: What a tap keeps

    /// The tap on these parts of one sleep, nil when there are none. It is a nap when the user added it, or when no part of it is of the
    /// main night of its day.
    private static func tap(_ act: UndoTap.Act, _ rows: [CachedSleepSession], owner: String, id: String = UndoTap.newId(),
                            ctx: WhoopStore.SleepUndoReadContext, nowMs: Int64) throws -> UndoTap? {
        guard let whole = span(rows) else { return nil }
        let day = StoreReader.sleepEndDayKey(whole.endTs)
        let ofTheDay = try sleepSessionsEndingOnDay(ctx, owner: owner, day: day, fallbackEndTs: whole.endTs)
        let night = Set(SleepNight.mainGroup(ofTheDay, offsetSec: HostTimeZone.offsetSec(forEpoch: whole.endTs)).map(\.startTs))
        let isNap = night.isDisjoint(with: rows.map(\.startTs))
        return UndoTap(isNap ? .nap : .night, act, id: id, moment: whole.startTs, day: day, nowMs: nowMs)
    }

    /// Makes one change to parts of a sleep, and keeps for its Undo what it can touch: the parts, what each was before its first edit, the
    /// deletions in those hours, and what Goose worked out of the night. `from` and `to` are the new hours of an edit.
    private static func change<T>(_ tx: WhoopStore.SleepUndoWriteContext, _ tap: UndoTap?, _ rows: [CachedSleepSession], owner: String,
                                  from: Int? = nil, to: Int? = nil, _ write: () throws -> T) throws -> T {
        try changeWithDynamicCopies(tx, tap, rows, owner: owner, from: from, to: to) { _ in try write() }
    }

    private static func changeWithDynamicCopies<T>(
        _ tx: WhoopStore.SleepUndoWriteContext,
        _ tap: UndoTap?,
        _ rows: [CachedSleepSession],
        owner: String,
        from: Int? = nil,
        to: Int? = nil,
        _ write: ((UndoCopies.Copy) -> Void) throws -> T
    ) throws -> T {
        let starts = rows.map(\.startTs)
        var hours: [(start: Int, end: Int)] = []
        for row in rows {
            let gone = try deletedHours(tx.read, row, owner: owner)
            hours.append((start: gone.start, end: gone.end))
        }
        guard let start = (hours.map(\.start) + [from].compactMap { $0 }).min(),
              let end = (hours.map(\.end) + [to].compactMap { $0 }).max() else {
            return try write { _ in }
        }
        return try tx.recordSleepUndoChanges(
            tap: tap,
            owner: owner,
            sessionStarts: starts,
            editBaseKeys: starts.map { SleepEditBase.key(owner: owner, start: $0) },
            dismissalWindow: (start: start, end: end),
            figureDays: figureDays(ofNightsEnding: hours.map(\.end)),
            nightMetricKeys: DailyAnalysis.nightMetricKeys,
            write
        )
    }

    // MARK: The Undo of a tap

    /// What stands in the way of an Undo that gives a sleep hours back: another sleep in them, or a deletion made since that would hide it,
    /// or newer imported sleep summary data written on the cleared day since the delete.
    /// Hours that it has now are its own.
    static func inTheWay(_ ctx: WhoopStore.SleepUndoReadContext, of kept: UndoCopies.Kept, store: WhoopStore, nowMs: Int64) throws -> UndoCopies.Answer? {
        if try ctx.hasImportedSleepSummaryConflict(
            of: kept,
            dailyColumns: importedSleepDailyColumns,
            metricKeys: importedSleepMetricKeys
        ) {
            return .changedSince(kept.tap, atMs: nowMs)
        }
        let changes = kept.copies.filter { $0.table == "sleepSession" }
        let parts = changes.compactMap { $0.before.map(WhoopStore.SleepUndoReadContext.decodeKeptSleepSession) }
        for change in changes {
            guard let row = change.before.map(WhoopStore.SleepUndoReadContext.decodeKeptSleepSession),
                  let owner = row.deviceId else { continue }
            if let now = change.after.map(WhoopStore.SleepUndoReadContext.decodeKeptSleepSession),
               now.effectiveStartTs <= row.effectiveStartTs, row.endTs <= now.endTs { continue }
            do {
                try refuseOverlap(ctx, owner: owner, start: row.effectiveStartTs, end: row.endTs, editing: parts, store: store)
            } catch let SleepWriteRefusal.window(.overlapsSleep(other)) {
                let id = other.id.split(separator: ":"), start = id.last.flatMap { Int($0) } ?? other.start
                let deviceId = id.dropLast().joined(separator: ":")
                let later = try ctx.laterTapOnSleepSession(deviceId: deviceId, startTs: start, than: kept)
                let tap = later ?? UndoTap(other.kind == .nap ? .nap : .night, .added, moment: other.start,
                                           day: StoreReader.sleepEndDayKey(other.end), nowMs: nowMs)
                return .changedSince(tap, atMs: tap.madeAtMs)
            }
            // What the user set stands above every deletion (`SleepAnalysisInputs.inForce`).
            guard !row.userEdited else { continue }
            for gone in try SleepAnalysisInputs.storedSleepDismissals(ctx: ctx, deviceIds: [DeviceOrigin.physicalId(from: owner)])
            where gone.start < row.endTs && row.effectiveStartTs < gone.end {
                if let later = try ctx.laterTapOnDismissedSleep(deviceId: gone.id, startTs: gone.start, than: kept) {
                    return .changedSince(later, atMs: later.madeAtMs)
                }
            }
        }
        return nil
    }

    /// Puts back all that a tap on a sleep changed, with the figures of its day, and has the day scored again.
    static func putBack(_ tx: WhoopStore.SleepUndoWriteContext, _ kept: UndoCopies.Kept) throws {
        try tx.putBackUndoKept(kept)
        try putFiguresBack(tx, kept)
        for change in kept.copies where change.table == "sleepSession" {
            let rows = [change.before, change.after].compactMap { $0.map(WhoopStore.SleepUndoReadContext.decodeKeptSleepSession) }
            guard let hours = span(rows), let owner = rows.first?.deviceId else { continue }
            try tx.markAnalysisInputsChanged(deviceId: owner, timestamps: CoreWrite.daySpan(hours.startTs, hours.endTs))
        }
    }

    private static func storedRow(_ ctx: WhoopStore.SleepUndoReadContext, owner: String, start: Int) throws -> CachedSleepSession? {
        try ctx.sleepSessions(deviceId: owner, from: start, to: start, limit: 1).first
    }

    /// Every failure a phone gets has a reason. The store's own become `notSaved`.
    private static func reported<T>(_ work: () async throws -> T) async throws -> T {
        do { return try await work() }
        catch is CancellationError { throw CancellationError() }
        catch let refusal as SleepWriteRefusal { throw refusal }
        catch { throw SleepWriteRefusal.notSaved(String(describing: error)) }
    }
}
