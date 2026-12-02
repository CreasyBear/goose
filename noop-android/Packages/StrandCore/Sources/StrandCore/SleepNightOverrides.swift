import Foundation
import GRDB
import WhoopStore

/// Explicit actions are keyed by the owning sleep row's device and local wake date.
public struct SleepNightOverrides {
    public struct WakeConfirm: Codable, Equatable, Sendable {
        public let version: Int
        public let deviceId, nightDate, sessionId: String
        public let confirmedEndEpochMs, confirmedAtEpochMs: Int
    }

    public struct SplitMerge: Codable, Equatable, Sendable {
        public let version: Int
        public let deviceId, nightDate: String
        public let sessionIds: [String]
        public let createdAtEpochMs: Int
    }

    public enum ActionError: String, Error {
        case invalidArguments, sessionChanged, unknownSession, invalidEnvelope
    }

    private let owner: SleepOverrideDevice
    private let deviceId, nightDate: String

    public init(deviceId: String, nightDate: String) throws {
        guard let owner = SleepOverrideDevice(deviceId), nightDate.utf8.count == 10,
              let midnight = HostTimeZone.startOfDayEpoch(forDayKey: nightDate),
              HostTimeZone.dayKey(forEpoch: midnight + 43200) == nightDate else { throw ActionError.invalidArguments }
        self.owner = owner
        self.deviceId = deviceId
        self.nightDate = nightDate
    }

    private func key(_ kind: SleepOverrideDevice.Kind) -> String { owner.prefix(kind) + nightDate }

    public static func sessionId(_ row: CachedSleepSession) -> String? {
        guard let id = row.deviceId, SleepOverrideDevice.isValid(id) else { return nil }
        return "\(id):\(row.startTs)"
    }

    private func payload(_ kind: SleepOverrideDevice.Kind, in db: Database) throws -> Data? {
        guard try db.tableExists("coreHostState") else { return nil }
        return try Data.fetchOne(db, sql: "SELECT CAST(value AS BLOB) FROM coreHostState WHERE key = ? AND typeof(value) = 'text'",
                                 arguments: [key(kind)])
    }

    public static func confirmed(_ row: CachedSleepSession, store: WhoopStore, fallbackOwner: String? = nil) -> Bool {
        guard let owner = row.deviceId ?? fallbackOwner, (1...253402300799).contains(row.endTs),
              let record = try? readWakeConfirm(store: store, deviceId: owner, nightDate: HostTimeZone.dayKey(forEpoch: row.endTs))
        else { return false }
        return isWakeConfirmed(record: record, currentSessionId: "\(owner):\(row.startTs)", currentEndEpochMs: row.endTs * 1000)
    }

    public static func wakeGroup(_ rows: [CachedSleepSession], reader: StoreReader, now: Int) async -> [CachedSleepSession] {
        guard let first = rows.first else { return [] }
        if let ids = splitIDs(rows, store: reader.store), let group = applySplitMerge(groups: rows, override: ids) { return group }
        let offset = HostTimeZone.offsetSec(forEpoch: first.endTs)
        let habitual = await reader.habitualMidsleepSec(from: now - 4000 * 86_400, to: now + 86_400, offsetSec: offset)
        return SleepNight.mainGroup(rows, offsetSec: offset, habitualMidsleepSec: habitual)
    }

    public static func splitIDs(_ rows: [CachedSleepSession], store: WhoopStore) -> Set<String>? {
        guard let first = rows.first else { return nil }
        let day = HostTimeZone.dayKey(forEpoch: first.endTs)
        let owners = Set(rows.compactMap(\.deviceId))
        var newest: SplitMerge?
        for owner in owners.sorted() {
            guard let candidate = try? readSplitMerge(store: store, deviceId: owner, nightDate: day),
                  applySplitMerge(groups: rows, override: Set(candidate.sessionIds)) != nil else { continue }
            if newest == nil || candidate.createdAtEpochMs > newest!.createdAtEpochMs { newest = candidate }
        }
        return newest.map { Set($0.sessionIds) }
    }

    public static func readWakeConfirm(store: WhoopStore, deviceId: String, nightDate: String) throws -> WakeConfirm? {
        try Self(deviceId: deviceId, nightDate: nightDate).readWakeConfirm(store: store)
    }

    public func readWakeConfirm(store: WhoopStore) throws -> WakeConfirm? {
        let data = try store.registryWriter.read { db in try payload(.wakeConfirm, in: db) }
        guard let data, let r = try? owner.decodeWake(data, nightDate: nightDate) else { return nil }
        return WakeConfirm(version: 1, deviceId: deviceId, nightDate: nightDate, sessionId: "\(deviceId):\(r.startTs)",
                           confirmedEndEpochMs: r.confirmedEndEpochMs, confirmedAtEpochMs: r.confirmedAtEpochMs)
    }

    public static func isWakeConfirmed(record: WakeConfirm?, currentSessionId: String, currentEndEpochMs: Int) -> Bool {
        guard let record, record.sessionId == currentSessionId else { return false }
        let (limit, overflow) = record.confirmedEndEpochMs.addingReportingOverflow(300_000)
        return overflow || currentEndEpochMs <= limit
    }

    public static func readSplitMerge(store: WhoopStore, deviceId: String, nightDate: String) throws -> SplitMerge? {
        try Self(deviceId: deviceId, nightDate: nightDate).readSplitMerge(store: store)
    }

    public func readSplitMerge(store: WhoopStore) throws -> SplitMerge? {
        try store.registryWriter.read { db in try splitRecord(in: db) }
    }

    private func splitRecord(in db: Database) throws -> SplitMerge? {
        guard let data = try payload(.splitMerge, in: db),
              let r = try? owner.decodeSplit(data, nightDate: nightDate) else { return nil }
        return SplitMerge(version: 1, deviceId: deviceId, nightDate: nightDate,
                          sessionIds: r.starts.map { "\(deviceId):\($0)" }, createdAtEpochMs: r.createdAtEpochMs)
    }

    /// Revalidate all members together on every use. Partial matches fall back to automatic grouping.
    public static func applySplitMerge(groups: [CachedSleepSession], override ids: Set<String>?) -> [CachedSleepSession]? {
        guard let ids, (2...64).contains(ids.count) else { return nil }
        let selected = groups.filter { row in sessionId(row).map(ids.contains) == true }
            .sorted { ($0.effectiveStartTs, $0.startTs) < ($1.effectiveStartTs, $1.startTs) }
        guard Set(selected.compactMap(sessionId)) == ids, selected.count == ids.count,
              let first = selected.first, let end = selected.map(\.endTs).max(),
              selected.allSatisfy({ $0.effectiveStartTs >= 0 && $0.endTs > $0.effectiveStartTs }),
              zip(selected, selected.dropFirst()).allSatisfy({ $0.endTs <= $1.effectiveStartTs }),
              end - first.effectiveStartTs <= 18 * 3600,
              selected.allSatisfy(SleepNight.stagesFitExplicitBounds) else { return nil }
        return selected
    }

    /// Exact uncovered intervals in a chronologically ordered group. Overlapping rows introduce no gap.
    public static func wakeGaps(in group: [CachedSleepSession]) -> [Range<Int>] {
        guard let first = group.first else { return [] }
        var coveredThrough = first.endTs
        var gaps: [Range<Int>] = []
        for row in group.dropFirst() {
            if coveredThrough < row.effectiveStartTs { gaps.append(coveredThrough..<row.effectiveStartTs) }
            coveredThrough = max(coveredThrough, row.endTs)
        }
        return gaps
    }

    private func session(_ id: String, db: Database) throws -> CachedSleepSession? {
        let prefix = deviceId + ":"
        guard id.hasPrefix(prefix), let start = Int(id.dropFirst(prefix.count)), start >= 0,
              id == "\(deviceId):\(start)",
              let row = try WhoopStore.sleepSessions(db: db, deviceId: deviceId, from: start, to: start, limit: 1).first,
              (1...253402300799).contains(row.endTs), HostTimeZone.dayKey(forEpoch: row.endTs) == nightDate else { return nil }
        return row
    }

    private func save<T: Encodable>(_ record: T, kind: SleepOverrideDevice.Kind, db: Database) throws {
        let raw = String(decoding: try JSONEncoder().encode(record), as: UTF8.self)
        try WhoopStore.set(db: db, key: key(kind), value: raw)
    }

    public func confirmWake(store: WhoopStore, sessionId: String, endEpochMs: Int, nowEpochMs: Int) async throws {
        try await store.registryWriter.write { db in
            guard let row = try session(sessionId, db: db), row.endTs * 1000 == endEpochMs else {
                throw ActionError.sessionChanged
            }
            try save(SleepOverrideDevice.StoredWake(deviceToken: owner.token, nightDate: nightDate, startTs: row.startTs,
                                confirmedEndEpochMs: endEpochMs, confirmedAtEpochMs: nowEpochMs), kind: .wakeConfirm, db: db)
        }
    }

    public func mergeSplit(store: WhoopStore, sessionIds: [String], nowEpochMs: Int) async throws -> [CachedSleepSession] {
        let ids = Set(sessionIds)
        guard (2...64).contains(sessionIds.count), ids.count >= 2 else { throw ActionError.invalidArguments }
        return try await store.registryWriter.write { db in
            let rows = try ids.compactMap { try session($0, db: db) }
            guard rows.count == ids.count else { throw ActionError.unknownSession }
            guard let group = Self.applySplitMerge(groups: rows, override: ids) else { throw ActionError.invalidEnvelope }
            let previous = try splitRecord(in: db)
            if previous?.sessionIds != group.compactMap(Self.sessionId) {
                try save(SleepOverrideDevice.StoredSplit(deviceToken: owner.token, nightDate: nightDate,
                                     starts: group.map(\.startTs), createdAtEpochMs: nowEpochMs), kind: .splitMerge, db: db)
            }
            return group
        }
    }

    public func clear(_ kind: SleepOverrideDevice.Kind, store: WhoopStore) throws -> Bool {
        try store.deleteThrowing(key(kind)) > 0
    }
}
