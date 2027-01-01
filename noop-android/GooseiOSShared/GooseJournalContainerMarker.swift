import Darwin
import Foundation

/// Durable record stored in the app's private Application Support directory (which never moves when signing or App Group
/// entitlements change) tracking which container owns the wearer's dose journal, whether a mutation intent is in flight,
/// whether user entries were established there, and the deterministic content fingerprint of the journal snapshot.
struct JournalContainerMarker: Codable, Equatable, Sendable {
    enum ContainerKind: String, Codable, Equatable, Sendable {
        case appGroup
        case `private`
    }

    enum MarkerError: Error, Equatable, Sendable {
        case damaged
    }

    static let fileName = ".goose-journal-container.json"
    /// Companion durable write-intent file kept inside the App Group container by external/widget writers before commit.
    static let widgetWriteIntentFileName = ".goose-widget-write-intent.json"

    var schemaVersion: Int = 1
    var containerKind: ContainerKind
    var groupId: String?
    var populated: Bool
    /// Durable intent persisted BEFORE granting any journal mutation so an interrupted first write cannot be mistaken
    /// for an unpopulated fresh container on the next launch.
    var writeIntentPending: Bool = false
    /// Non-nil only while a verified `private -> appGroup` migration is retiring the private source file, so an interrupted
    /// cleanup converges idempotently on relaunch instead of looking like an unrelated dual-journal conflict.
    var pendingPrivateCleanupTargetGroupId: String? = nil
    /// Deterministic SHA-256 content fingerprint of the canonical persisted journal rows, schema version, and revision.
    var snapshotFingerprint: String? = nil
    /// Exact SHA-256 content fingerprint of the snapshot promoted during a `private -> appGroup` migration so crash
    /// recovery distinguishes divergent stores even when row counts and revisions match.
    var migratedSnapshotFingerprint: String? = nil

    init(
        schemaVersion: Int = 1,
        containerKind: ContainerKind,
        groupId: String?,
        populated: Bool,
        writeIntentPending: Bool = false,
        pendingPrivateCleanupTargetGroupId: String? = nil,
        snapshotFingerprint: String? = nil,
        migratedSnapshotFingerprint: String? = nil
    ) {
        self.schemaVersion = schemaVersion
        self.containerKind = containerKind
        self.groupId = groupId
        self.populated = populated
        self.writeIntentPending = writeIntentPending
        self.pendingPrivateCleanupTargetGroupId = pendingPrivateCleanupTargetGroupId
        self.snapshotFingerprint = snapshotFingerprint
        self.migratedSnapshotFingerprint = migratedSnapshotFingerprint
    }

    enum CodingKeys: String, CodingKey {
        case schemaVersion
        case containerKind
        case groupId
        case populated
        case writeIntentPending
        case pendingPrivateCleanupTargetGroupId
        case snapshotFingerprint
        case migratedSnapshotFingerprint
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        schemaVersion = try container.decode(Int.self, forKey: .schemaVersion)
        containerKind = try container.decode(ContainerKind.self, forKey: .containerKind)
        groupId = try container.decodeIfPresent(String.self, forKey: .groupId)
        populated = try container.decode(Bool.self, forKey: .populated)
        writeIntentPending = try container.decodeIfPresent(Bool.self, forKey: .writeIntentPending) ?? false
        pendingPrivateCleanupTargetGroupId = try container.decodeIfPresent(String.self, forKey: .pendingPrivateCleanupTargetGroupId)
        snapshotFingerprint = try container.decodeIfPresent(String.self, forKey: .snapshotFingerprint)
        migratedSnapshotFingerprint = try container.decodeIfPresent(String.self, forKey: .migratedSnapshotFingerprint)
    }

    /// Whether this marker protects its recorded container (private or App Group) from silently falling back to a fresh
    /// empty store.
    var isProtected: Bool {
        populated || writeIntentPending || pendingPrivateCleanupTargetGroupId != nil
    }

    /// Whether this marker protects an App Group container from silently falling back to a fresh empty store.
    var protectsAppGroup: Bool {
        containerKind == .appGroup && isProtected
    }

    /// Whether this marker protects a private Application Support container from silently falling back to a fresh empty store.
    var protectsPrivate: Bool {
        containerKind == .private && isProtected
    }

    static func fileURL(in privateDirectory: URL) -> URL {
        privateDirectory.appendingPathComponent(fileName)
    }

    static func readRaw(in privateDirectory: URL) throws -> JournalContainerMarker? {
        let url = fileURL(in: privateDirectory)
        var info = stat()
        if lstat(url.path, &info) != 0 {
            let code = errno
            if code == ENOENT { return nil }
            throw POSIXError(.init(rawValue: code) ?? .EIO)
        }
        let data: Data
        do {
            data = try Data(contentsOf: url)
        } catch let error as CocoaError where error.code == .fileReadNoPermission {
            throw error
        } catch let error as POSIXError where [.EACCES, .EPERM].contains(error.code) {
            throw error
        } catch {
            throw MarkerError.damaged
        }
        guard let decoded = try? JSONDecoder().decode(JournalContainerMarker.self, from: data),
              decoded.schemaVersion == 1,
              (decoded.containerKind == .private || !(decoded.groupId ?? "").isEmpty)
        else {
            throw MarkerError.damaged
        }
        return decoded
    }

    func write(to privateDirectory: URL) throws {
        try FileManager.default.createDirectory(at: privateDirectory, withIntermediateDirectories: true)
        Self.protectAccessibleAfterFirstUnlock(privateDirectory)
        let destination = Self.fileURL(in: privateDirectory)
        let temp = privateDirectory.appendingPathComponent(".\(Self.fileName).\(UUID().uuidString).tmp")
        defer { try? FileManager.default.removeItem(at: temp) }
        let encoded = try JSONEncoder().encode(self)
        try encoded.write(to: temp, options: .atomic)
        Self.protectAccessibleAfterFirstUnlock(temp)
        try Self.syncPath(temp)
        guard rename(temp.path, destination.path) == 0 else {
            throw POSIXError(.init(rawValue: errno) ?? .EIO)
        }
        Self.protectAccessibleAfterFirstUnlock(destination)
        try Self.syncPath(privateDirectory)
    }

    /// Durable write-intent record written inside the App Group store directory by external/widget writers before
    /// committing a journal mutation, guaranteeing no widget commit proceeds when the container is unwritable.
    struct WidgetWriteIntent: Codable, Equatable, Sendable {
        var schemaVersion: Int = 1
        var generation: Int64
        var recordedAtMs: Int64
        var committed: Bool
    }

    enum MarkerWritePhase: Sendable {
        case widgetIntentPreCommit
        case widgetIntentPostCommit
        case appGroupIntentPreCommit
        case appGroupMarkerReconcile
    }

    /// Test-only fault-injection hook for deterministic post-commit marker failure verification. Nil in production.
    @TaskLocal static var writeFault: (@Sendable (MarkerWritePhase) throws -> Void)? = nil

    static func writeWidgetIntent(_ intent: WidgetWriteIntent, in storeDirectory: URL) throws {
        try writeFault?(intent.committed ? .widgetIntentPostCommit : .widgetIntentPreCommit)
        let destination = storeDirectory.appendingPathComponent(widgetWriteIntentFileName)
        let temp = storeDirectory.appendingPathComponent(".\(widgetWriteIntentFileName).\(UUID().uuidString).tmp")
        defer { try? FileManager.default.removeItem(at: temp) }
        let encoded = try JSONEncoder().encode(intent)
        try encoded.write(to: temp, options: .atomic)
        var excluded = temp
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? excluded.setResourceValues(values)
        Self.protectAccessibleAfterFirstUnlock(temp)
        try Self.syncPath(temp)
        guard rename(temp.path, destination.path) == 0 else {
            throw POSIXError(.init(rawValue: errno) ?? .EIO)
        }
        Self.protectAccessibleAfterFirstUnlock(destination)
        try Self.syncPath(storeDirectory)
    }

    /// Persists a durable `writeIntentPending = true` marker in `privateDirectory` for an in-process external/widget
    /// write before SQLite mutation, failing closed if the existing marker is damaged or belongs to another container.
    static func persistAppGroupWriteIntent(groupId: String, in privateDirectory: URL) throws {
        try writeFault?(.appGroupIntentPreCommit)
        let existing = try readRaw(in: privateDirectory)
        if let existing {
            guard existing.containerKind == .appGroup,
                  existing.groupId == groupId,
                  existing.pendingPrivateCleanupTargetGroupId == nil
            else {
                throw MarkerError.damaged
            }
        }
        let next = JournalContainerMarker(
            containerKind: .appGroup,
            groupId: groupId,
            populated: existing?.populated ?? false,
            writeIntentPending: true,
            pendingPrivateCleanupTargetGroupId: nil,
            snapshotFingerprint: existing?.snapshotFingerprint,
            migratedSnapshotFingerprint: nil
        )
        try next.write(to: privateDirectory)
    }

    /// Reconciles the private marker after an in-process external/widget mutation inspected the same store.
    static func reconcileAppGroupMarker(groupId: String, populated: Bool, in privateDirectory: URL) throws {
        try writeFault?(.appGroupMarkerReconcile)
        let existing = try readRaw(in: privateDirectory)
        if let existing {
            guard existing.containerKind == .appGroup,
                  existing.groupId == groupId,
                  existing.pendingPrivateCleanupTargetGroupId == nil
            else {
                throw MarkerError.damaged
            }
        }
        let next = JournalContainerMarker(
            containerKind: .appGroup,
            groupId: groupId,
            populated: populated || (existing?.populated ?? false),
            writeIntentPending: false,
            pendingPrivateCleanupTargetGroupId: nil,
            snapshotFingerprint: populated ? existing?.snapshotFingerprint : nil,
            migratedSnapshotFingerprint: nil
        )
        try next.write(to: privateDirectory)
    }

    static func protectAccessibleAfterFirstUnlock(_ url: URL) {
        #if os(iOS)
        try? FileManager.default.setAttributes(
            [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
            ofItemAtPath: url.path
        )
        #endif
    }

    static func syncPath(_ url: URL) throws {
        let fd = open(url.path, O_RDONLY | O_CLOEXEC)
        guard fd >= 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
        defer { _ = close(fd) }
        guard fsync(fd) == 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
    }
}
