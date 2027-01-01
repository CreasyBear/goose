import Foundation
import GRDB
import StrandAnalytics
import WhoopStore

/// Small, shared snapshot of user sleep inputs. The watermark starts a pass; the day digest decides what to scan.
struct SleepAnalysisInputs: Sendable {
    private struct Span: Sendable {
        let start: Int, end: Int, signature: String

        func overlaps(_ from: Int, _ to: Int) -> Bool { start <= to && end > from }
    }

    private let rows: [Span]
    let dismissals: [Range<Int>]
    private let deviceIds: [String]
    private let settingsDismissals: [Range<Int>]
    private let overridesByDay: [String: [String]]
    let watermark: String

    private static func whoopIds(_ deviceIds: [String]) -> [String] {
        let active = deviceIds.first ?? MetricResolver.whoopSource
        let raw = StoreReader.resolveSourceIDs(for: .raw, activeDeviceId: active, registeredWhoopIds: deviceIds)
        let computed = StoreReader.resolveSourceIDs(for: .computed, activeDeviceId: active, registeredWhoopIds: deviceIds)
        return Set((raw + computed).map(\.value)).sorted()
    }

    private static func scope(_ ids: [String]) -> String {
        """
        (deviceId IN (\(Array(repeating: "?", count: ids.count).joined(separator: ",")))
            OR deviceId GLOB 'whoop-*'
            OR deviceId IN (SELECT id FROM pairedDevice WHERE upper(brand) = 'WHOOP')
            OR deviceId IN (SELECT id || '-noop' FROM pairedDevice WHERE upper(brand) = 'WHOOP'))
        """
    }

    static func workoutDismissals(store: WhoopStore, deviceIds: [String]) async throws -> [String] {
        try await store.workoutDismissalSpans(whoopScopeIds: whoopIds(deviceIds))
    }

    /// The hours in which a deletion hides a sleep. THE reading of `dismissedSleep`, for the pages and the scorer.
    static func sleepDismissals(ctx: WhoopStore.SleepUndoReadContext, deviceIds: [String]) throws -> [(id: String, start: Int, end: Int)] {
        try inForce(try storedSleepDismissals(ctx: ctx, deviceIds: deviceIds), ctx: ctx, deviceIds: deviceIds)
    }

    /// The hours in which a deletion hides a sleep stored under `owner` (`CoreRead.visibleSleepRows`).
    /// Only tombstones of `owner` itself (plus canonical `"my-whoop"` when `includeCanonicalDismissals` is true
    /// for a computed strap lane) apply here, so deleting a strap night (`whoop-1234-noop`) never hides a
    /// surviving `healthImport` fallback night under `"my-whoop"`.
    static func laneSleepDismissals(ctx: WhoopStore.SleepUndoReadContext, owner: String,
                                    includeCanonicalDismissals: Bool) throws -> [(id: String, start: Int, end: Int)] {
        let secondary = includeCanonicalDismissals ? MetricResolver.whoopSource : owner
        let stored = try ctx.laneStoredSleepDismissals(owner: owner, secondaryOwner: secondary)
        return try inForce(stored, ctx: ctx, deviceIds: [DeviceOrigin.physicalId(from: owner)])
    }

    /// What a page or the scorer takes from these deletions: their hours without those of the sleeps the user set. What the
    /// user says they slept stands above a deletion for as long as that sleep is there. The stored deletion stays whole, so
    /// it counts again when the sleep goes or moves, and what the app found there does not come back. Only a sleep that these
    /// devices' readers can see stands above anything.
    static func inForce(_ deletions: [(id: String, start: Int, end: Int)], ctx: WhoopStore.SleepUndoReadContext,
                        deviceIds: [String]) throws -> [(id: String, start: Int, end: Int)] {
        let ids = whoopIds(deviceIds)
        guard let from = deletions.map(\.start).min(), let to = deletions.map(\.end).max() else { return [] }
        let own = try ctx.userEditedSleepSpans(whoopScopeIds: ids, overlappingFrom: from, to: to)
        return subtractEditedSpans(own, from: deletions)
    }

    private static func subtractEditedSpans(
        _ own: [(start: Int, end: Int)],
        from deletions: [(id: String, start: Int, end: Int)]
    ) -> [(id: String, start: Int, end: Int)] {
        deletions.flatMap { deletion -> [(id: String, start: Int, end: Int)] in
            var left: [(id: String, start: Int, end: Int)] = [], start = deletion.start
            for sleep in own where sleep.start < deletion.end && start < sleep.end {
                if start < sleep.start { left.append((id: deletion.id, start: start, end: sleep.start)) }
                start = sleep.end
            }
            if start < deletion.end { left.append((id: deletion.id, start: start, end: deletion.end)) }
            return left
        }
    }

    /// The deletions as they are stored. Only who changes one asks for these.
    static func storedSleepDismissals(ctx: WhoopStore.SleepUndoReadContext, deviceIds: [String]) throws -> [(id: String, start: Int, end: Int)] {
        try ctx.storedSleepDismissals(whoopScopeIds: whoopIds(deviceIds))
    }

    /// Every deletion that hides a sleep now, with those that an older build kept in its settings. The same rule goes for them.
    private static func dismissals(_ ctx: WhoopStore.SleepUndoReadContext, _ deviceIds: [String],
                                   settings: [Range<Int>]) throws -> (stored: [(id: String, start: Int, end: Int)], settings: [Range<Int>]) {
        (try sleepDismissals(ctx: ctx, deviceIds: deviceIds),
         try inForce(settings.map { (id: "", start: $0.lowerBound, end: $0.upperBound) }, ctx: ctx, deviceIds: deviceIds).map { $0.start..<$0.end })
    }

    /// The deletions that these inputs were read with and that the user has undone since (`CoreUndo`). What was worked out from the inputs
    /// has no sleep in those hours, and the store has one again, so nothing of it may be written over them.
    func takenBack(_ ctx: WhoopStore.SleepUndoReadContext) throws -> [Range<Int>] {
        let now = try Self.dismissals(ctx, deviceIds, settings: settingsDismissals)
        let still = Set(now.stored.map { $0.start..<$0.end } + now.settings)
        return dismissals.filter { !still.contains($0) }
    }

    func takenBack(_ db: Database) throws -> [Range<Int>] {
        try takenBack(WhoopStore.makeSleepUndoReadContext(db))
    }

    static func read(store: WhoopStore, deviceIds: [String], from: Int, to: Int,
                     settingsDismissals: [(start: Int, end: Int)]) async throws -> Self {
        let settings = settingsDismissals.filter { $0.start < $0.end }.map { $0.start..<$0.end }
        let settingsBounds: (minStart: Int, maxEnd: Int)? = {
            guard let lo = settings.map(\.lowerBound).min(), let hi = settings.map(\.upperBound).max() else { return nil }
            return (lo, hi)
        }()
        let ids = whoopIds(deviceIds)
        let snapshot = try await store.sleepAnalysisInputSnapshotWithSettings(
            whoopScopeIds: ids,
            from: from,
            to: to,
            settingsBounds: settingsBounds
        )
        let tombstones = subtractEditedSpans(snapshot.editedSpans, from: snapshot.storedDismissals)
        let explicit = subtractEditedSpans(
            snapshot.editedSpans,
            from: settings.map { (id: "", start: $0.lowerBound, end: $0.upperBound) }
        ).map { $0.start..<$0.end }
        let dismissals = Set(tombstones.map { $0.start..<$0.end }).union(explicit)
            .sorted { ($0.lowerBound, $0.upperBound) < ($1.lowerBound, $1.upperBound) }
        var spans = snapshot.sessions.map {
            Span(start: $0.lo, end: $0.hi, signature: "row:" + ChargeModelHash.sha256Hex($0.sigJSON))
        }
        spans += tombstones.map {
            Span(start: $0.start, end: $0.end, signature: "db:\(Data($0.id.utf8).base64EncodedString()):\($0.start):\($0.end)")
        }
        spans += Set(explicit).sorted { ($0.lowerBound, $0.upperBound) < ($1.lowerBound, $1.upperBound) }.map {
            Span(start: $0.lowerBound, end: $0.upperBound, signature: "settings:\($0.lowerBound):\($0.upperBound)")
        }
        let byDay = snapshot.overrides.reduce(into: [String: [String]]()) { $0[$1.day, default: []].append($1.sig) }
        let watermark = digest(spans.map(\.signature) + snapshot.overrides.map(\.sig))
        return Self(rows: spans, dismissals: dismissals, deviceIds: deviceIds, settingsDismissals: settings,
                    overridesByDay: byDay, watermark: watermark)
    }

    func signature(day: String, from: Int, to: Int) -> String {
        Self.digest(rows.lazy.filter { $0.overlaps(from, to) }.map(\.signature) + (overridesByDay[day] ?? []))
    }

    func suppresses(_ session: CachedSleepSession) -> Bool {
        dismissals.contains { session.effectiveStartTs < $0.upperBound && $0.lowerBound < session.endTs }
    }

    private static func digest(_ inputs: [String]) -> String {
        inputs.isEmpty ? "none" : ChargeModelHash.sha256Hex(inputs.joined(separator: "\n"))
    }
}
