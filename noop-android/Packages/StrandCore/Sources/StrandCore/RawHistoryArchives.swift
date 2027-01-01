import Foundation
import WhoopProtocol
import WhoopStore

/// One `RawHistoryArchive` for each strap, and which of them an updated app reads again.
///
///     <root>/rejected-history/<strap>/     what one strap sent; the name of the folder says which one. Its high-rate records are in it too
///     <root>/rejected_history.jsonl        written by builds that did not keep the straps apart
///
/// `root` is `<AppSupport>/com.noopapp.noop/` on iOS and the app's files folder on Android.
public struct RawHistoryArchives: Sendable {
    public static let directoryName = "rejected-history"

    /// `root` on Apple's systems. It is named here and not made: when it cannot be made, the write fails and the strap
    /// keeps the block. A folder for temporary files instead would let the system delete what the strap has freed.
    public static let appRoot = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("com.noopapp.noop", isDirectory: true)

    public let root: URL
    private let limits: RawHistoryArchive.Limits
    private let subLagInterp: @Sendable () -> Bool

    /// `limits` hold for each strap's archive.
    public init(root: URL, limits: RawHistoryArchive.Limits = .init(),
                subLagInterp: @escaping @Sendable () -> Bool = { false }) {
        self.root = root
        self.limits = limits
        self.subLagInterp = subLagInterp
    }

    private var folder: URL { root.appendingPathComponent(Self.directoryName, isDirectory: true) }

    /// Where the frames of `deviceId` are, or will be.
    public func directory(for deviceId: String) -> URL {
        folder.appendingPathComponent(Self.folderName(deviceId), isDirectory: true)
    }

    /// The archive for what `deviceId` sends.
    public func archive(for deviceId: String) -> RawHistoryArchive {
        RawHistoryArchive(directory: directory(for: deviceId), root: root, limits: limits, subLagInterp: subLagInterp)
    }

    /// Every strap that has an archive. None when nothing was ever kept; throws when the folder is there and cannot
    /// be read, which is not the same.
    public func straps() throws -> [(deviceId: String, directory: URL)] {
        guard FileManager.default.fileExists(atPath: folder.path) else { return [] }
        return try FileManager.default.contentsOfDirectory(atPath: folder.path).sorted().compactMap { name in
            Self.deviceId(name).map { ($0, folder.appendingPathComponent(name, isDirectory: true)) }
        }
    }

    /// An id can hold signs that no folder may have, so the folder is named by its bytes. The name alone says whose
    /// records they are: a file beside them that says it could be missing, and then nobody would find them.
    private static func folderName(_ deviceId: String) -> String {
        let name = Data(deviceId.utf8).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
        return name.isEmpty ? "default" : name
    }

    /// The id a folder is named for; nil for a folder that is not one of these.
    private static func deviceId(_ folderName: String) -> String? {
        var base64 = folderName.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        base64 += String(repeating: "=", count: (4 - base64.count % 4) % 4)
        guard let bytes = Data(base64Encoded: base64), let id = String(data: bytes, encoding: .utf8),
              Self.folderName(id) == folderName else { return nil }
        return id
    }

    /// An archive that this version of the app has not read again yet, and the strap its records belong to.
    public struct Unread {
        public let deviceId: String
        public let archive: RawHistoryArchive
        fileprivate let mark: URL

        /// Call it once the rows are stored, and not when `RawHistoryArchive.replay` threw. When the mark itself
        /// cannot be written, the archive is read once more at the next start, which changes nothing.
        public func markRead(by appVersion: String) { try? Data(appVersion.utf8).write(to: mark, options: .atomic) }
    }

    /// The archives to read again: each one once for each version of the app. The old file does not say which strap a
    /// record came from. With one registered WHOOP it can only be that one; with more it is left alone, because a
    /// record filed under the wrong strap is worse than one that waits. `whoops` holds the ids of every registered
    /// WHOOP, retired ones too, and `active` is used when there are none yet.
    public func unread(by appVersion: String, whoops: [String], active: String) throws -> [Unread] {
        try all(whoops: whoops, active: active).filter { (try? String(contentsOf: $0.mark, encoding: .utf8)) != appVersion }
    }

    private func all(whoops: [String], active: String) throws -> [Unread] {
        var all = try straps().map {
            Unread(deviceId: $0.deviceId, archive: archive(for: $0.deviceId),
                   mark: $0.directory.appendingPathComponent("replayed_by"))
        }
        let old = [RawHistoryArchive.fileName, RawHistoryArchive.undatedDirectoryName].map { root.appendingPathComponent($0).path }
        if whoops.count <= 1, old.contains(where: { FileManager.default.fileExists(atPath: $0) }) {
            all.append(Unread(deviceId: whoops.first ?? active,
                              archive: RawHistoryArchive(directory: root, limits: limits, subLagInterp: subLagInterp),
                              mark: root.appendingPathComponent("rejected_history.replayed_by")))
        }
        return all
    }

    /// Stores the records of every strap that had no day and have one now (`RawHistoryArchive.dateUndated`), and returns how many
    /// were new. Ask after a sync and before the scores are made. It reads no archive about which nothing new is known.
    public func dateWhatWaits(into store: BackfillStoreWriting, whoops: [String], active: String) async throws -> (rows: Int, failed: Int) {
        var rows = 0, failed = 0
        for one in try all(whoops: whoops, active: active) {
            do { rows += try await one.archive.dateUndated(into: store, deviceId: one.deviceId) } catch { failed += 1 }
        }
        return (rows, failed)
    }

    /// Whether `replay` or `dateWhatWaits` stored rows that are in no score yet. They can be older than the days that a pass looks at, so
    /// the next one is a `Settings.historyRescore`. It outlasts the app, because the same rows are not found new again. The number goes
    /// to `areScored` when that pass is through.
    public static func unscored(in store: WhoopStore) async throws -> Int? {
        try await store.cursor(RawHistoryArchive.unscoredCursor).flatMap { $0 > 0 ? $0 : nil }
    }

    /// Rows that came while the pass ran have another number, and wait for the next one.
    public static func areScored(_ noted: Int, in store: WhoopStore) async throws {
        try await store.removeCursor(RawHistoryArchive.unscoredCursor, ifEqualTo: noted)
    }

    /// Reads every unread archive into the store. One that fails is not marked, is read again at the next start, and
    /// does not keep the others waiting. Throws when it cannot even say which archives there are.
    ///
    /// The rows are on the disk before the archive is marked. An archive that is marked is not read again by this version, and
    /// a phone that lost its power in between would have neither.
    public func replay(into store: BackfillStoreWriting, by appVersion: String, whoops: [String],
                       active: String) async throws -> (rows: Int, failed: Int) {
        var rows = 0, failed = 0
        for one in try unread(by: appVersion, whoops: whoops, active: active) {
            do {
                let new = try await one.archive.replay(into: store, deviceId: one.deviceId)
                // This write takes everything before it to the disk (`WhoopStore.setCursor`). The value stays.
                try await store.setCursor(WhoopStore.strapTrimCursor, try await store.cursor(WhoopStore.strapTrimCursor) ?? 0)
                one.markRead(by: appVersion)
                rows += new
            } catch {
                failed += 1
            }
        }
        return (rows, failed)
    }
}
