import Foundation
import WhoopStore

/// Explicit actions are keyed by the owning sleep row's device and local wake date.
package struct SleepNightOverrides: Sendable {
    package struct WakeConfirm: Codable, Equatable, Sendable {
        package let version: Int
        package let deviceId, nightDate, sessionId: String
        package let confirmedEndEpochMs, confirmedAtEpochMs: Int
    }

    package struct SplitMerge: Codable, Equatable, Sendable {
        package let version: Int
        package let deviceId, nightDate: String
        package let sessionIds: [String]
        package let createdAtEpochMs: Int
    }

    package enum ActionError: String, Error {
        case invalidArguments, sessionChanged, unknownSession, invalidEnvelope
    }

    private let owner: SleepOverrideDevice
    private let deviceId, nightDate: String

    package init(deviceId: String, nightDate: String) throws {
        guard let owner = SleepOverrideDevice(deviceId), nightDate.utf8.count == 10,
              let midnight = HostTimeZone.startOfDayEpoch(forDayKey: nightDate),
              HostTimeZone.dayKey(forEpoch: midnight + 43200) == nightDate else { throw ActionError.invalidArguments }
        self.owner = owner
        self.deviceId = deviceId
        self.nightDate = nightDate
    }

    private func key(_ kind: SleepOverrideDevice.Kind) -> String { owner.prefix(kind) + nightDate }

    package static func sessionId(_ row: CachedSleepSession) -> String? {
        guard let id = row.deviceId, SleepOverrideDevice.isValid(id) else { return nil }
        return "\(id):\(row.startTs)"
    }

    private func payload(_ kind: SleepOverrideDevice.Kind, in store: WhoopStore) throws -> Data? {
        try store.hostStateTextData(forKey: key(kind))
    }

    package static func confirmed(_ row: CachedSleepSession, store: WhoopStore, fallbackOwner: String? = nil) -> Bool {
        guard let owner = row.deviceId ?? fallbackOwner, (1...253402300799).contains(row.endTs),
              let record = try? readWakeConfirm(store: store, deviceId: owner, nightDate: HostTimeZone.dayKey(forEpoch: row.endTs))
        else { return false }
        return isWakeConfirmed(record: record, currentSessionId: "\(owner):\(row.startTs)", currentEndEpochMs: row.endTs * 1000)
    }

    package static func wakeGroup(_ rows: [CachedSleepSession], reader: StoreReader, now: Int) async throws -> [CachedSleepSession] {
        guard let first = rows.first else { return [] }
        if let ids = try splitIDs(rows, store: reader.store), let group = applySplitMerge(groups: rows, override: ids) { return group }
        let offset = HostTimeZone.offsetSec(forEpoch: first.endTs)
        let habitual = try await reader.habitualMidsleepSecChecked(from: now - 4000 * 86_400, to: now + 86_400, offsetSec: offset)
        return SleepNight.mainGroup(rows, offsetSec: offset, habitualMidsleepSec: habitual)
    }

    /// The blocks the wearer joined for the day of `rows`, nil when they joined none, or none that still fit. Throws when that could
    /// not be read.
    package static func splitIDs(_ rows: [CachedSleepSession], store: WhoopStore) throws -> Set<String>? {
        guard let first = rows.first else { return nil }
        let day = HostTimeZone.dayKey(forEpoch: first.endTs)
        let owners = Set(rows.compactMap(\.deviceId))
        var newest: SplitMerge?
        for owner in owners.sorted() {
            guard SleepOverrideDevice(owner) != nil,
                  let candidate = try readSplitMerge(store: store, deviceId: owner, nightDate: day),
                  applySplitMerge(groups: rows, override: Set(candidate.sessionIds)) != nil else { continue }
            if newest == nil || candidate.createdAtEpochMs > newest!.createdAtEpochMs { newest = candidate }
        }
        return newest.map { Set($0.sessionIds) }
    }

    package static func readWakeConfirm(store: WhoopStore, deviceId: String, nightDate: String) throws -> WakeConfirm? {
        try Self(deviceId: deviceId, nightDate: nightDate).readWakeConfirm(store: store)
    }

    package func readWakeConfirm(store: WhoopStore) throws -> WakeConfirm? {
        let data = try payload(.wakeConfirm, in: store)
        guard let data, let r = try? owner.decodeWake(data, nightDate: nightDate) else { return nil }
        return WakeConfirm(version: 1, deviceId: deviceId, nightDate: nightDate, sessionId: "\(deviceId):\(r.startTs)",
                           confirmedEndEpochMs: r.confirmedEndEpochMs, confirmedAtEpochMs: r.confirmedAtEpochMs)
    }

    package static func isWakeConfirmed(record: WakeConfirm?, currentSessionId: String, currentEndEpochMs: Int) -> Bool {
        guard let record, record.sessionId == currentSessionId else { return false }
        let (limit, overflow) = record.confirmedEndEpochMs.addingReportingOverflow(300_000)
        return overflow || currentEndEpochMs <= limit
    }

    package static func readSplitMerge(store: WhoopStore, deviceId: String, nightDate: String) throws -> SplitMerge? {
        try Self(deviceId: deviceId, nightDate: nightDate).readSplitMerge(store: store)
    }

    package func readSplitMerge(store: WhoopStore) throws -> SplitMerge? {
        guard let data = try payload(.splitMerge, in: store),
              let r = try? owner.decodeSplit(data, nightDate: nightDate) else { return nil }
        return SplitMerge(version: 1, deviceId: deviceId, nightDate: nightDate,
                          sessionIds: r.starts.map { "\(deviceId):\($0)" }, createdAtEpochMs: r.createdAtEpochMs)
    }

    /// Revalidate all members together on every use. Partial matches fall back to automatic grouping.
    package static func applySplitMerge(groups: [CachedSleepSession], override ids: Set<String>?) -> [CachedSleepSession]? {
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
    package static func wakeGaps(in group: [CachedSleepSession]) -> [Range<Int>] {
        guard let first = group.first else { return [] }
        var coveredThrough = first.endTs
        var gaps: [Range<Int>] = []
        for row in group.dropFirst() {
            if coveredThrough < row.effectiveStartTs { gaps.append(coveredThrough..<row.effectiveStartTs) }
            coveredThrough = max(coveredThrough, row.endTs)
        }
        return gaps
    }

    private func parseSessionStart(_ id: String) -> Int? {
        let prefix = deviceId + ":"
        guard id.hasPrefix(prefix),
              let start = Int(id.dropFirst(prefix.count)),
              start >= 0,
              id == "\(deviceId):\(start)" else {
            return nil
        }
        return start
    }

    package func confirmWake(store: WhoopStore, sessionId: String, endEpochMs: Int, nowEpochMs: Int) async throws {
        guard let start = parseSessionStart(sessionId) else { throw ActionError.sessionChanged }
        let confirmed = try await store.confirmSleepWakeTransaction(
            owner: owner,
            deviceId: deviceId,
            nightDate: nightDate,
            startTs: start,
            endEpochMs: endEpochMs,
            nowEpochMs: nowEpochMs,
            wakeDayForEndTs: HostTimeZone.dayKey(forEpoch:)
        )
        guard confirmed else { throw ActionError.sessionChanged }
    }

    package func mergeSplit(store: WhoopStore, sessionIds: [String], nowEpochMs: Int) async throws -> [CachedSleepSession] {
        let ids = Set(sessionIds)
        guard (2...64).contains(sessionIds.count), ids.count >= 2 else { throw ActionError.invalidArguments }
        let starts = ids.compactMap(parseSessionStart)
        guard starts.count == ids.count else { throw ActionError.unknownSession }
        guard let group = try await store.mergeSleepSplitTransaction(
            owner: owner,
            deviceId: deviceId,
            nightDate: nightDate,
            starts: starts,
            nowEpochMs: nowEpochMs,
            wakeDayForEndTs: HostTimeZone.dayKey(forEpoch:),
            validateGroup: { rows in
                guard let merged = Self.applySplitMerge(groups: rows, override: ids) else {
                    throw ActionError.invalidEnvelope
                }
                return merged
            }
        ) else {
            throw ActionError.unknownSession
        }
        return group
    }

    package func clear(_ kind: SleepOverrideDevice.Kind, store: WhoopStore) throws -> Bool {
        try store.deleteThrowing(key(kind)) > 0
    }
}
