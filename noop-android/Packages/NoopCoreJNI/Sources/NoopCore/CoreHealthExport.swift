import Foundation
import WhoopStore

/// Health Connect export delta ledger bridge over `WhoopStore.healthExportVersion` (backported from
/// `DX23876/noop` `961d0d40d` + `ed6693fa0`, zero DB migrations).
///
/// Android keys are namespaced with `"hc|"` inside the shared `healthExportVersion` table so a `.noopbak`
/// backup round-tripped between Apple HealthKit and Android Health Connect never collides, and the default
/// `versionFloor` is in epoch seconds to match Health Connect `Metadata.clientRecordVersion` units.
public enum CoreHealthExport {
    public static let prefix = "hc|"

    public struct Planned: Encodable, Equatable, Sendable {
        public let id: String
        public let revision: Int
        public let needsSave: Bool

        public init(id: String, revision: Int, needsSave: Bool) {
            self.id = id
            self.revision = revision
            self.needsSave = needsSave
        }
    }

    public static func plan(
        store: WhoopStore,
        items: [(id: String, fingerprint: String)],
        versionFloor: Int = Int(Date().timeIntervalSince1970)
    ) async throws -> [Planned] {
        let valid = items.filter { !$0.id.isEmpty }
        guard !valid.isEmpty else { return [] }
        let floor = max(1, versionFloor)
        let scoped = valid.map { (id: prefix + $0.id, fingerprint: $0.fingerprint) }
        let versions = try await store.planHealthExports(scoped, versionFloor: floor)
        return versions.map { v in
            let rawId = v.id.hasPrefix(prefix) ? String(v.id.dropFirst(prefix.count)) : v.id
            return Planned(id: rawId, revision: v.revision, needsSave: v.needsSave)
        }
    }

    public static func commit(
        store: WhoopStore,
        versions: [(id: String, revision: Int)]
    ) async throws {
        let scoped = versions.compactMap { item -> HealthSyncState.ExportVersion? in
            guard !item.id.isEmpty else { return nil }
            return HealthSyncState.ExportVersion(id: prefix + item.id, revision: item.revision, needsSave: false)
        }
        guard !scoped.isEmpty else { return }
        try await store.commitHealthExports(scoped)
    }

    public static func invalidate(
        store: WhoopStore,
        ids: [String]
    ) async throws {
        let scoped = ids.filter { !$0.isEmpty }.map { prefix + $0 }
        guard !scoped.isEmpty else { return }
        try await store.invalidateHealthExports(ids: scoped)
    }

    static func run(_ op: String, args: [String: Any], store: WhoopStore) async -> String {
        switch op {
        case "health.planExports":
            let rawItems = args["items"] as? [[String: Any]] ?? []
            let items: [(id: String, fingerprint: String)] = rawItems.compactMap { row in
                guard let id = row["id"] as? String, !id.isEmpty else { return nil }
                let fp = row["fingerprint"] as? String ?? ""
                return (id: id, fingerprint: fp)
            }
            let floor = (args["versionFloor"] as? NSNumber)?.intValue ?? Int(Date().timeIntervalSince1970)
            do {
                let planned = try await plan(store: store, items: items, versionFloor: floor)
                struct Wire: Encodable { let versions: [Planned] }
                return CoreRead.json(Wire(versions: planned))
            } catch {
                return #"{"error":"healthExportPlanFailed"}"#
            }
        case "health.commitExports":
            let rawVersions = args["versions"] as? [[String: Any]] ?? []
            let versions: [(id: String, revision: Int)] = rawVersions.compactMap { row in
                guard let id = row["id"] as? String, !id.isEmpty,
                      let rev = (row["revision"] as? NSNumber)?.intValue else { return nil }
                return (id: id, revision: rev)
            }
            do {
                try await commit(store: store, versions: versions)
                return #"{"ok":true}"#
            } catch {
                return #"{"error":"healthExportCommitFailed"}"#
            }
        case "health.invalidateExports":
            let ids = (args["ids"] as? [String] ?? []).filter { !$0.isEmpty }
            do {
                try await invalidate(store: store, ids: ids)
                return #"{"ok":true}"#
            } catch {
                return #"{"error":"healthExportInvalidateFailed"}"#
            }
        default:
            return #"{"error":"unknownOp"}"#
        }
    }
}
