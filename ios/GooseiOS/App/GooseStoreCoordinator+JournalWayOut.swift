import CryptoKit
import Darwin
import Foundation
import GooseBiohack
import GRDB
import WhoopStore
import enum StrandCore.CoreAnalysis
import struct StrandCore.GooseClock

extension JournalContainerMarker {
    /// Reads the private container marker, mapping decode/read damage to `JournalContainerHold.locationRecordDamaged`.
    static func read(in privateDirectory: URL) throws -> JournalContainerMarker? {
        do {
            return try readRaw(in: privateDirectory)
        } catch MarkerError.damaged {
            throw JournalContainerHold.locationRecordDamaged
        }
    }
}

/// Refusal surfaced when container routing cannot safely pick or create a dose journal without risking silent data loss.
enum JournalContainerHold: Error, LocalizedError, Equatable, Sendable {
    /// Both the App Group container and private Application Support hold a populated (or non-empty unreadable) journal.
    case twoJournalsFound
    /// Private marker shows a populated journal previously lived in an App Group that is now unreachable, changed, or empty.
    case previousJournalUnreachable
    /// The private marker file exists on disk but cannot be decoded.
    case locationRecordDamaged

    private struct WireChoice: Encodable {
        let way: JournalHold.Way
        let label: String
    }

    private struct WireHold: Encodable {
        let page: String
        let title: String
        let message: String
        let choices: [WireChoice]
        let opensByItself: Bool
        let outsideTitle: String
        let outsideMessage: String
    }

    var title: String {
        switch self {
        case .twoJournalsFound:
            "Two dose journals found"
        case .previousJournalUnreachable:
            "Previous dose journal cannot be reached"
        case .locationRecordDamaged:
            "Dose journal check stopped"
        }
    }

    var message: String {
        switch self {
        case .twoJournalsFound:
            "Goose found a dose journal in two places on this iPhone and stopped rather than choosing one. "
                + "Both files stay untouched. Restore a backup to choose the doses to keep, or save the journal file first."
        case .previousJournalUnreachable:
            "App signing or shared storage access changed on this iPhone, so Goose cannot reach your previous dose journal. "
                + "Goose stopped rather than starting an empty one. Restore a backup to bring your doses back, "
                + "or reinstall with the previous signing profile and try again."
        case .locationRecordDamaged:
            "Goose could not verify where your dose journal was stored on this iPhone, so it stopped rather than starting an empty one. "
                + "Try again, or restore a backup."
        }
    }

    var ways: [JournalHold.Way] {
        switch self {
        case .twoJournalsFound:
            [.restoreBackup, .saveFile, .tryAgain]
        case .previousJournalUnreachable:
            [.restoreBackup, .tryAgain]
        case .locationRecordDamaged:
            [.tryAgain, .restoreBackup]
        }
    }

    private static func label(for way: JournalHold.Way) -> String {
        switch way {
        case .tryAgain: "Try again"
        case .restoreBackup: "Restore a backup"
        case .saveFile: "Save the journal file"
        }
    }

    var hold: JournalHold {
        let wire = WireHold(
            page: "Dose journal",
            title: title,
            message: message,
            choices: ways.map { WireChoice(way: $0, label: Self.label(for: $0)) },
            opensByItself: false,
            outsideTitle: "Dose journal not open",
            outsideMessage: "Open Goose"
        )
        if let data = try? JSONEncoder().encode(wire),
           let decoded = try? JSONDecoder().decode(JournalHold.self, from: data) {
            return decoded
        }
        if let fallback = BiohackStoreError.journalNotOpened(message).hold {
            return fallback
        }
        preconditionFailure("BiohackStoreError.journalNotOpened always carries a JournalHold")
    }

    var errorDescription: String? { message }
}

/// Unified shut reason retained by `GooseStoreCoordinator` when the journal refuses to open.
enum JournalShutReason: Error, LocalizedError, Equatable, Sendable {
    case core(BiohackStoreError)
    case container(JournalContainerHold)

    var hold: JournalHold? {
        switch self {
        case .core(let error): error.hold
        case .container(let hold): hold.hold
        }
    }

    var rawError: any Error {
        switch self {
        case .core(let error): error
        case .container(let hold): hold
        }
    }

    var errorDescription: String? { hold?.message }
}

/// Injectable container lookup so unit tests exercise all container cases on scratch directories while production uses
/// the live App Group and private Application Support directories.
struct JournalContainerEnvironment: Sendable {
    struct AppGroup: Equatable, Sendable {
        let id: String
        let directory: URL
    }

    let privateDirectory: @Sendable () -> URL
    let appGroup: @Sendable () -> AppGroup?
    let uiTestOverride: @Sendable () -> URL?
    let hasPrivateDefaultsEvidence: @Sendable () -> Bool
    let fileName: String

    init(
        privateDirectory: @escaping @Sendable () -> URL,
        appGroup: @escaping @Sendable () -> AppGroup?,
        uiTestOverride: @escaping @Sendable () -> URL? = { nil },
        fileName: String = WidgetSnapshot.biohackFileName,
        hasPrivateDefaultsEvidence: @escaping @Sendable () -> Bool = { false }
    ) {
        self.privateDirectory = privateDirectory
        self.appGroup = appGroup
        self.uiTestOverride = uiTestOverride
        self.fileName = fileName
        self.hasPrivateDefaultsEvidence = hasPrivateDefaultsEvidence
    }

    static let live = JournalContainerEnvironment(
        privateDirectory: { WidgetSnapshot.privateStoreDirectory() },
        appGroup: {
            let id = WidgetSnapshot.suiteName
            return WidgetSnapshot.sharedContainer(suiteName: id).map { AppGroup(id: id, directory: $0) }
        },
        uiTestOverride: {
            #if DEBUG
            return WidgetSnapshot.uiTestStoreDirectory()
            #else
            return nil
            #endif
        },
        fileName: WidgetSnapshot.biohackFileName,
        hasPrivateDefaultsEvidence: {
            let standard = UserDefaults.standard
            return standard.string(forKey: GooseDosePrefs.consentVersionKey) != nil
                || standard.bool(forKey: "goose.onboardingCompleted")
        }
    )

    func activeJournalURL() -> URL {
        if let override = uiTestOverride() {
            return override.appendingPathComponent(fileName)
        }
        if let group = appGroup() {
            return group.directory.appendingPathComponent(fileName)
        }
        return privateDirectory().appendingPathComponent(fileName)
    }
}

/// Exact resolved container bound to an opened `SqliteBiohackStore` instance so write-intent persistence and post-write
/// marker reconciliation always inspect and update that same store instead of re-probing global App Group state.
struct ResolvedJournalContainer: Equatable, Sendable {
    let kind: JournalContainerMarker.ContainerKind
    let groupId: String?
    let journalURL: URL
    let isTestOverride: Bool
}

enum JournalFilePresence: Equatable, Sendable {
    case absent
    case empty(revision: UInt64)
    case populated
    case orphanSidecars
    case unreadable

    var isAbsentOrEmpty: Bool {
        switch self {
        case .absent, .empty: true
        case .populated, .orphanSidecars, .unreadable: false
        }
    }

    var holdsDataOrUnreadable: Bool { !isAbsentOrEmpty }
}

/// Enforces the bidirectional journal container contract before any `SqliteBiohackStore` open can create an empty DB,
/// before any mutation is granted, and across interrupted `private -> appGroup` migrations.
enum JournalContainerResolver {
    private static let sidecarSuffixes = ["-wal", "-shm", "-journal"]

    enum MigrationInterruptionPoint: Sendable {
        case afterDestinationPromotedBeforePrivateDelete
        case afterPrivateDeleteBeforeMarkerCleared
    }

    /// Test-only hook for deterministic process-interruption simulation during migration phases. Nil in production.
    @TaskLocal static var migrationInterruption: (@Sendable (MigrationInterruptionPoint) throws -> Void)? = nil

    struct SnapshotIdentity: Equatable, Sendable {
        let userVersion: Int
        let applicationId: Int32
        let rowCounts: [String: Int]
        let fingerprint: String
    }

    static func resolve(in environment: JournalContainerEnvironment) throws -> ResolvedJournalContainer {
        if let override = environment.uiTestOverride() {
            try FileManager.default.createDirectory(at: override, withIntermediateDirectories: true)
            return ResolvedJournalContainer(
                kind: .private,
                groupId: nil,
                journalURL: override.appendingPathComponent(environment.fileName),
                isTestOverride: true
            )
        }

        let fm = FileManager.default
        let privateDir = environment.privateDirectory()
        try fm.createDirectory(at: privateDir, withIntermediateDirectories: true)
        protectAccessibleAfterFirstUnlock(privateDir)

        let marker = try JournalContainerMarker.read(in: privateDir)
        let privateJournal = privateDir.appendingPathComponent(environment.fileName)
        let privateProbe = try probeJournalPresence(at: privateJournal)

        let group = environment.appGroup()
        var groupJournal: URL?
        var groupProbe: JournalFilePresence?
        if let group {
            try fm.createDirectory(at: group.directory, withIntermediateDirectories: true)
            protectAccessibleAfterFirstUnlock(group.directory)
            removeStaleMigrationTemps(in: group.directory, fileName: environment.fileName)
            let url = group.directory.appendingPathComponent(environment.fileName)
            groupJournal = url
            groupProbe = try probeJournalPresence(at: url)
        }

        // Step 1 — Validate ANY protected App Group marker BEFORE selecting, migrating, or rewriting a destination.
        if let marker, marker.protectsAppGroup {
            guard let group, let groupJournal, let groupProbe else {
                throw JournalContainerHold.previousJournalUnreachable
            }
            if let oldGroupId = marker.groupId, group.id != oldGroupId {
                throw JournalContainerHold.previousJournalUnreachable
            }
            switch groupProbe {
            case .absent, .orphanSidecars, .empty(revision: 0):
                throw JournalContainerHold.previousJournalUnreachable
            case .empty:
                // Pending first App Group write with empty target is ambiguous -> hold rather than opening empty.
                if marker.writeIntentPending && !marker.populated {
                    throw JournalContainerHold.previousJournalUnreachable
                }
            case .unreadable:
                if marker.writeIntentPending {
                    throw JournalContainerHold.previousJournalUnreachable
                }
            case .populated:
                break
            }
            if let cleanupTarget = marker.pendingPrivateCleanupTargetGroupId {
                guard group.id == cleanupTarget, groupProbe == .populated else {
                    throw JournalContainerHold.previousJournalUnreachable
                }
                return try recoverPromotedAppGroupMigration(
                    marker: marker,
                    privateDirectory: privateDir,
                    privateJournal: privateJournal,
                    group: group,
                    groupJournal: groupJournal
                )
            }
        }

        // Step 2 — Validate ANY protected private marker BEFORE selecting, migrating, or rewriting a destination
        // (whether App Group is absent OR newly granted).
        if let marker, marker.protectsPrivate {
            // Interrupted migration BEFORE Phase C promoted `containerKind` from `.private` to `.appGroup`:
            // converge idempotently only when both containers match the exact migrated snapshot fingerprint under the lock.
            if let targetGroupId = marker.pendingPrivateCleanupTargetGroupId,
               let group, let groupJournal, let groupProbe,
               group.id == targetGroupId, groupProbe == .populated {
                return try recoverPrePromotionMigration(
                    marker: marker,
                    privateDirectory: privateDir,
                    privateJournal: privateJournal,
                    group: group,
                    groupJournal: groupJournal
                )
            }

            switch privateProbe {
            case .absent, .orphanSidecars, .empty(revision: 0):
                throw JournalContainerHold.previousJournalUnreachable
            case .empty:
                // Revision > 0 empty private store: hold on ambiguous first write or unexplained disappearance of a
                // previously fingerprinted populated snapshot.
                if marker.writeIntentPending && !marker.populated {
                    throw JournalContainerHold.previousJournalUnreachable
                }
                if !marker.writeIntentPending, marker.snapshotFingerprint != nil {
                    throw JournalContainerHold.previousJournalUnreachable
                }
                if let groupProbe, groupProbe.holdsDataOrUnreadable {
                    throw JournalContainerHold.twoJournalsFound
                }
                let expected = JournalContainerMarker(
                    containerKind: .private,
                    groupId: nil,
                    populated: true,
                    writeIntentPending: false,
                    pendingPrivateCleanupTargetGroupId: nil,
                    snapshotFingerprint: nil,
                    migratedSnapshotFingerprint: nil
                )
                if marker != expected {
                    try expected.write(to: privateDir)
                }
                return ResolvedJournalContainer(
                    kind: .private,
                    groupId: nil,
                    journalURL: privateJournal,
                    isTestOverride: false
                )
            case .unreadable:
                if let groupProbe, groupProbe.holdsDataOrUnreadable {
                    throw JournalContainerHold.twoJournalsFound
                }
                if marker.writeIntentPending {
                    throw JournalContainerHold.previousJournalUnreachable
                }
                // Do not overwrite the marker or create a fresh DB in App Group; let SqliteBiohackStore surface damage hold.
                return ResolvedJournalContainer(
                    kind: .private,
                    groupId: nil,
                    journalURL: privateJournal,
                    isTestOverride: false
                )
            case .populated:
                guard let privateIdentity = try verifiedSnapshotIdentity(at: privateJournal) else {
                    throw JournalContainerHold.previousJournalUnreachable
                }
                if !marker.writeIntentPending,
                   let expectedFingerprint = marker.snapshotFingerprint,
                   privateIdentity.fingerprint != expectedFingerprint {
                    throw JournalContainerHold.previousJournalUnreachable
                }
            }
        }

        // Step 3 — Never pass orphan SQLite sidecars (`-wal`/`-shm`/`-journal` without main DB) to `SqliteBiohackStore`,
        // which would silently create a fresh empty main DB on top of orphaned sidecar state.
        if privateProbe == .orphanSidecars || groupProbe == .orphanSidecars {
            throw JournalContainerHold.locationRecordDamaged
        }

        // Step 4 — Markerless upgrade guard: if no container marker exists yet, inspect private installation evidence
        // (propagating permission/I/O errors as a hold instead of swallowing them as absence).
        if marker == nil, privateProbe.isAbsentOrEmpty {
            let groupConfirmed: Bool
            switch groupProbe {
            case .populated, .unreadable:
                groupConfirmed = true
            case .empty(let revision):
                groupConfirmed = revision > 0
            case .absent, .orphanSidecars, nil:
                groupConfirmed = false
            }
            if !groupConfirmed {
                let hasEvidence: Bool
                do {
                    hasEvidence = try hasPriorPrivateInstallationEvidence(in: environment)
                } catch {
                    throw JournalContainerHold.locationRecordDamaged
                }
                if hasEvidence {
                    throw JournalContainerHold.previousJournalUnreachable
                }
            }
        }

        if let group, let groupJournal, let groupProbe {
            // Case 4 — Both containers hold a populated (or non-empty unreadable) journal: refuse silent pick.
            if privateProbe.holdsDataOrUnreadable && groupProbe.holdsDataOrUnreadable {
                throw JournalContainerHold.twoJournalsFound
            }

            // Case 3 — Group appears later while private holds a verified populated journal and App Group is absent/empty:
            // checked-copy migration into App Group, verifying integrity & full content fingerprint before updating
            // the marker or retiring the private source.
            if privateProbe == .populated && groupProbe.isAbsentOrEmpty {
                let expectedSourceFingerprint: String? =
                    (marker?.containerKind == .private && marker?.writeIntentPending == false)
                    ? marker?.snapshotFingerprint
                    : nil
                try migratePrivateJournalToAppGroup(
                    from: privateJournal,
                    to: groupJournal,
                    groupId: group.id,
                    privateDirectory: privateDir,
                    expectedSourceFingerprint: expectedSourceFingerprint
                )
                return ResolvedJournalContainer(
                    kind: .appGroup,
                    groupId: group.id,
                    journalURL: groupJournal,
                    isTestOverride: false
                )
            }

            // If private holds a damaged/unreadable non-empty file while App Group is empty, do not silently start an
            // empty journal in App Group: let SqliteBiohackStore inspect `privateJournal` and report its damage hold.
            if privateProbe == .unreadable && groupProbe.isAbsentOrEmpty {
                return ResolvedJournalContainer(
                    kind: .private,
                    groupId: nil,
                    journalURL: privateJournal,
                    isTestOverride: false
                )
            }

            // Case 1 — Group granted, journal in App Group (or fresh install with both empty).
            if groupProbe != .unreadable {
                let hasRows = groupProbe == .populated
                let isPopulated = hasRows || (marker?.protectsAppGroup == true && marker?.populated == true)
                let fingerprint: String?
                if hasRows {
                    guard let identity = try verifiedSnapshotIdentity(at: groupJournal) else {
                        return ResolvedJournalContainer(
                            kind: .appGroup,
                            groupId: group.id,
                            journalURL: groupJournal,
                            isTestOverride: false
                        )
                    }
                    fingerprint = identity.fingerprint
                } else {
                    fingerprint = nil
                }
                let expected = JournalContainerMarker(
                    containerKind: .appGroup,
                    groupId: group.id,
                    populated: isPopulated,
                    writeIntentPending: false,
                    pendingPrivateCleanupTargetGroupId: nil,
                    snapshotFingerprint: fingerprint,
                    migratedSnapshotFingerprint: nil
                )
                if marker != expected {
                    try expected.write(to: privateDir)
                }
            }
            return ResolvedJournalContainer(
                kind: .appGroup,
                groupId: group.id,
                journalURL: groupJournal,
                isTestOverride: false
            )
        }

        // Case 2 — Group missing, journal in private (protected private sources were already validated above).
        if privateProbe != .unreadable {
            let isPopulated = privateProbe == .populated
            let fingerprint: String?
            if isPopulated {
                guard let identity = try verifiedSnapshotIdentity(at: privateJournal) else {
                    return ResolvedJournalContainer(
                        kind: .private,
                        groupId: nil,
                        journalURL: privateJournal,
                        isTestOverride: false
                    )
                }
                fingerprint = identity.fingerprint
            } else {
                fingerprint = nil
            }
            let expected = JournalContainerMarker(
                containerKind: .private,
                groupId: nil,
                populated: isPopulated,
                writeIntentPending: false,
                pendingPrivateCleanupTargetGroupId: nil,
                snapshotFingerprint: fingerprint,
                migratedSnapshotFingerprint: nil
            )
            if marker != expected {
                try expected.write(to: privateDir)
            }
        }
        return ResolvedJournalContainer(
            kind: .private,
            groupId: nil,
            journalURL: privateJournal,
            isTestOverride: false
        )
    }

    /// Persists the resolved container and a durable recoverable first-write intent BEFORE granting any journal mutation.
    /// Never swallows read or write errors: any failure blocks the mutation and holds the journal for recovery.
    static func persistWriteIntent(
        for resolved: ResolvedJournalContainer,
        in environment: JournalContainerEnvironment
    ) throws {
        guard !resolved.isTestOverride, environment.uiTestOverride() == nil else { return }
        let privateDir = environment.privateDirectory()
        let existing = try JournalContainerMarker.read(in: privateDir)
        if let existing {
            guard existing.containerKind == resolved.kind,
                  existing.groupId == resolved.groupId,
                  existing.pendingPrivateCleanupTargetGroupId == nil
            else {
                throw JournalContainerHold.previousJournalUnreachable
            }
        }
        let next = JournalContainerMarker(
            containerKind: resolved.kind,
            groupId: resolved.groupId,
            populated: existing?.populated ?? false,
            writeIntentPending: true,
            pendingPrivateCleanupTargetGroupId: nil,
            snapshotFingerprint: existing?.snapshotFingerprint,
            migratedSnapshotFingerprint: nil
        )
        try next.write(to: privateDir)
    }

    /// Reconciles the container marker immediately AFTER `SqliteBiohackStore.init` finishes open-time schema migrations,
    /// compound-place assignment, schedule settlement, and expired undo-log pruning on that exact opened store.
    /// Never swallows marker read/write errors.
    static func reconcileMarkerAfterOpen(
        for resolved: ResolvedJournalContainer,
        store: SqliteBiohackStore,
        in environment: JournalContainerEnvironment
    ) throws {
        guard !resolved.isTestOverride, environment.uiTestOverride() == nil else { return }
        let privateDir = environment.privateDirectory()
        let existing = try JournalContainerMarker.read(in: privateDir)
        if let existing {
            guard existing.containerKind == resolved.kind,
                  existing.groupId == resolved.groupId,
                  existing.pendingPrivateCleanupTargetGroupId == nil
            else {
                throw JournalContainerHold.previousJournalUnreachable
            }
        }
        let (presence, identity) = try readPresenceAndIdentity(from: store)
        let populated: Bool
        let fingerprint: String?
        switch presence {
        case .populated:
            guard let identity else { throw JournalContainerHold.locationRecordDamaged }
            populated = true
            fingerprint = identity.fingerprint
        case .absent, .empty:
            populated = existing?.populated ?? false
            fingerprint = nil
        case .orphanSidecars, .unreadable:
            throw JournalContainerHold.locationRecordDamaged
        }
        let expected = JournalContainerMarker(
            containerKind: resolved.kind,
            groupId: resolved.groupId,
            populated: populated,
            writeIntentPending: false,
            pendingPrivateCleanupTargetGroupId: nil,
            snapshotFingerprint: fingerprint,
            migratedSnapshotFingerprint: nil
        )
        if existing != expected {
            try expected.write(to: privateDir)
        }
    }

    /// Reconciles the container marker AFTER a journal mutation by inspecting that exact same store (`store` when open,
    /// else `resolved.journalURL`). Never swallows probe or marker write errors.
    static func reconcileMarkerAfterWrite(
        for resolved: ResolvedJournalContainer,
        store: SqliteBiohackStore? = nil,
        in environment: JournalContainerEnvironment
    ) throws {
        guard !resolved.isTestOverride, environment.uiTestOverride() == nil else { return }
        let privateDir = environment.privateDirectory()
        let existing = try JournalContainerMarker.read(in: privateDir)
        if let existing {
            guard existing.containerKind == resolved.kind,
                  existing.groupId == resolved.groupId,
                  existing.pendingPrivateCleanupTargetGroupId == nil
            else {
                throw JournalContainerHold.previousJournalUnreachable
            }
        }
        let presence: JournalFilePresence
        let identity: SnapshotIdentity?
        if let store {
            (presence, identity) = try readPresenceAndIdentity(from: store)
        } else {
            presence = try probeJournalPresence(at: resolved.journalURL)
            identity = presence == .populated ? try verifiedSnapshotIdentity(at: resolved.journalURL) : nil
        }
        let populated: Bool
        let fingerprint: String?
        switch presence {
        case .populated:
            guard let identity else {
                throw JournalContainerHold.locationRecordDamaged
            }
            populated = true
            fingerprint = identity.fingerprint
        case .absent, .empty:
            populated = existing?.populated ?? false
            fingerprint = nil
        case .orphanSidecars, .unreadable:
            throw JournalContainerHold.locationRecordDamaged
        }
        let next = JournalContainerMarker(
            containerKind: resolved.kind,
            groupId: resolved.groupId,
            populated: populated,
            writeIntentPending: false,
            pendingPrivateCleanupTargetGroupId: nil,
            snapshotFingerprint: fingerprint,
            migratedSnapshotFingerprint: nil
        )
        try next.write(to: privateDir)
    }

    /// Inspects private installation evidence when starting without a container marker file (e.g. upgrading from a prior
    /// install that pre-dated `.goose-journal-container.json`).
    /// Propagates filesystem permission and I/O errors instead of treating them as confirmed absence; only `ENOENT` /
    /// file-not-found counts as absence.
    static func hasPriorPrivateInstallationEvidence(in environment: JournalContainerEnvironment) throws -> Bool {
        if environment.hasPrivateDefaultsEvidence() {
            return true
        }
        let privateDir = environment.privateDirectory()
        let candidateFiles = [
            privateDir.appendingPathComponent("Goose", isDirectory: true).appendingPathComponent("whoop.sqlite"),
            privateDir.appendingPathComponent("Goose", isDirectory: true).appendingPathComponent("whoop.sqlite-wal"),
            privateDir.appendingPathComponent("whoop.sqlite"),
            privateDir.appendingPathComponent("whoop.sqlite-wal"),
            privateDir.appendingPathComponent("goose-offload-ledger.json"),
            privateDir.appendingPathComponent("Goose", isDirectory: true).appendingPathComponent("goose-offload-ledger.json"),
        ]
        for file in candidateFiles {
            if let size = try fileSizeIfPresent(file.path), size > 0 {
                return true
            }
        }
        let candidateDirectories = [
            privateDir.appendingPathComponent(".goose-pre-migration", isDirectory: true),
            privateDir.appendingPathComponent("Goose", isDirectory: true).appendingPathComponent("strap-log", isDirectory: true),
        ]
        for directory in candidateDirectories {
            if let items = try directoryEntriesIfPresent(at: directory), !items.isEmpty {
                return true
            }
        }
        if let rootItems = try directoryEntriesIfPresent(at: privateDir),
           rootItems.contains(where: { $0.hasSuffix(".noopbak") }) {
            return true
        }
        return false
    }

    private static func directoryEntriesIfPresent(at directory: URL) throws -> [String]? {
        var info = stat()
        if lstat(directory.path, &info) != 0 {
            let code = errno
            if code == ENOENT { return nil }
            throw POSIXError(.init(rawValue: code) ?? .EIO)
        }
        do {
            return try FileManager.default.contentsOfDirectory(atPath: directory.path)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return nil
        } catch let error as POSIXError where error.code == .ENOENT {
            return nil
        }
    }

    /// Reconciles container state after the wearer explicitly confirms a backup restore in `wayOut(.restore)`.
    /// Any conflicting secondary journal in `private` is archived into `.goose-pre-migration` (30-day retention, never deleted)
    /// and the private marker is updated to the restored active container so `wayOut(.open)` opens cleanly.
    static func reconcileAfterExplicitRestore(in environment: JournalContainerEnvironment, nowMs: Int64) throws {
        guard environment.uiTestOverride() == nil else { return }
        let privateDir = environment.privateDirectory()
        let privateJournal = privateDir.appendingPathComponent(environment.fileName)
        if let group = environment.appGroup() {
            let groupJournal = group.directory.appendingPathComponent(environment.fileName)
            if groupJournal.standardizedFileURL.path != privateJournal.standardizedFileURL.path {
                try archiveSecondaryJournalIfPresent(at: privateJournal, nowMs: nowMs)
            }
            let presence = try probeJournalPresence(at: groupJournal)
            let isPopulated = presence == .populated
            let fingerprint = isPopulated ? try verifiedSnapshotIdentity(at: groupJournal)?.fingerprint : nil
            try JournalContainerMarker(
                containerKind: .appGroup,
                groupId: group.id,
                populated: isPopulated,
                writeIntentPending: false,
                pendingPrivateCleanupTargetGroupId: nil,
                snapshotFingerprint: fingerprint,
                migratedSnapshotFingerprint: nil
            ).write(to: privateDir)
        } else {
            let presence = try probeJournalPresence(at: privateJournal)
            let isPopulated = presence == .populated
            let fingerprint = isPopulated ? try verifiedSnapshotIdentity(at: privateJournal)?.fingerprint : nil
            try JournalContainerMarker(
                containerKind: .private,
                groupId: nil,
                populated: isPopulated,
                writeIntentPending: false,
                pendingPrivateCleanupTargetGroupId: nil,
                snapshotFingerprint: fingerprint,
                migratedSnapshotFingerprint: nil
            ).write(to: privateDir)
        }
    }

    static func probeJournalPresence(at journalURL: URL) throws -> JournalFilePresence {
        let path = journalURL.path
        let mainSize = try fileSizeIfPresent(path)
        let walSize = try fileSizeIfPresent(path + "-wal")
        let shmSize = try fileSizeIfPresent(path + "-shm")
        let rollbackSize = try fileSizeIfPresent(path + "-journal")
        let hasAnySidecar = walSize != nil || shmSize != nil || rollbackSize != nil

        if mainSize == nil {
            return hasAnySidecar ? .orphanSidecars : .absent
        }
        if mainSize == 0 {
            return hasAnySidecar ? .orphanSidecars : .absent
        }

        do {
            return try withReadOnlyDatabase(at: journalURL, label: "goose_journal_container_probe_ro") { queue in
                try queue.read { db in try readPresence(db) }
            }
        } catch let busy as BiohackStoreError where busy == .journalInUse {
            throw busy
        } catch {
            return .unreadable
        }
    }

    private static func readPresence(_ db: Database) throws -> JournalFilePresence {
        let tables = try String.fetchAll(
            db,
            sql: "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'"
        )
        for table in tables {
            if try Row.fetchOne(db, sql: "SELECT 1 FROM \(table.quotedDatabaseIdentifier) LIMIT 1") != nil {
                return .populated
            }
        }
        let rawAppId = try Int32.fetchOne(db, sql: "PRAGMA application_id") ?? 0
        let revision = UInt64(UInt32(bitPattern: rawAppId))
        return .empty(revision: revision)
    }

    private static func readPresenceAndIdentity(from store: SqliteBiohackStore) throws -> (JournalFilePresence, SnapshotIdentity?) {
        try store.writer.read { db in
            let presence = try readPresence(db)
            guard presence == .populated else { return (presence, nil) }
            return (.populated, try readSnapshotIdentity(db))
        }
    }

    /// Opens a strictly read-only SQLite connection to `url`. When a WAL-mode database lacks a `-shm` index,
    /// SQLite returns `SQLITE_CANTOPEN` on read-only opens; instead of opening the live file read-write (which would
    /// alter WAL/header bytes), this copies the file and any `-wal` sidecar into a disposable temporary directory,
    /// switches only the temporary copy to rollback mode, inspects it read-only, and deletes the scratch folder.
    private static func withReadOnlyDatabase<T>(
        at url: URL,
        label: String,
        _ inspect: (DatabaseQueue) throws -> T
    ) throws -> T {
        var roConfig = GRDB.Configuration()
        roConfig.readonly = true
        roConfig.busyMode = .timeout(2)
        roConfig.observesSuspensionNotifications = false
        roConfig.label = label
        do {
            let queue = try DatabaseQueue(path: url.path, configuration: roConfig)
            defer { try? queue.close() }
            return try inspect(queue)
        } catch let error as DatabaseError {
            if [.SQLITE_BUSY, .SQLITE_LOCKED].contains(error.resultCode) {
                throw BiohackStoreError.journalInUse
            }
            guard [.SQLITE_CANTOPEN, .SQLITE_READONLY].contains(error.resultCode),
                  NoopBakArchive.isWalModeFile(url.path)
            else {
                throw error
            }
            let fm = FileManager.default
            let scratchDir = fm.temporaryDirectory.appendingPathComponent("goose-probe-\(UUID().uuidString)", isDirectory: true)
            try fm.createDirectory(at: scratchDir, withIntermediateDirectories: true)
            defer { try? fm.removeItem(at: scratchDir) }
            let copyURL = scratchDir.appendingPathComponent(url.lastPathComponent)
            try fm.copyItem(at: url, to: copyURL)
            let walPath = url.path + "-wal"
            if fm.fileExists(atPath: walPath) {
                try fm.copyItem(atPath: walPath, toPath: copyURL.path + "-wal")
            }
            var copyConfig = GRDB.Configuration()
            copyConfig.busyMode = .timeout(2)
            copyConfig.observesSuspensionNotifications = false
            copyConfig.label = label + "_copy"
            let copyQueue = try DatabaseQueue(path: copyURL.path, configuration: copyConfig)
            do {
                try copyQueue.writeWithoutTransaction { db in
                    _ = try String.fetchOne(db, sql: "PRAGMA journal_mode=DELETE")
                }
                try copyQueue.close()
            } catch {
                try? copyQueue.close()
                throw error
            }
            let readQueue = try DatabaseQueue(path: copyURL.path, configuration: roConfig)
            defer { try? readQueue.close() }
            return try inspect(readQueue)
        }
    }

    private static func recoverPromotedAppGroupMigration(
        marker: JournalContainerMarker,
        privateDirectory: URL,
        privateJournal: URL,
        group: JournalContainerEnvironment.AppGroup,
        groupJournal: URL
    ) throws -> ResolvedJournalContainer {
        let lock = try acquireExclusiveStoreLock(in: group.directory)
        defer { withExtendedLifetime(lock) {} }

        let lockedGroupProbe = try probeJournalPresence(at: groupJournal)
        let lockedPrivateProbe = try probeJournalPresence(at: privateJournal)
        guard lockedGroupProbe == .populated,
              let groupIdentity = try verifiedSnapshotIdentity(at: groupJournal)
        else {
            throw JournalContainerHold.previousJournalUnreachable
        }
        if let expectedMigrated = marker.migratedSnapshotFingerprint,
           groupIdentity.fingerprint != expectedMigrated {
            if lockedPrivateProbe.holdsDataOrUnreadable {
                throw JournalContainerHold.twoJournalsFound
            }
            throw JournalContainerHold.previousJournalUnreachable
        }

        switch lockedPrivateProbe {
        case .populated:
            guard let privateIdentity = try verifiedSnapshotIdentity(at: privateJournal),
                  privateIdentity == groupIdentity
            else {
                throw JournalContainerHold.twoJournalsFound
            }
            try removeJournalAndSidecars(at: privateJournal)
            try syncPath(privateDirectory)
        case .orphanSidecars, .unreadable:
            throw JournalContainerHold.twoJournalsFound
        case .absent, .empty:
            break
        }

        try JournalContainerMarker(
            containerKind: .appGroup,
            groupId: group.id,
            populated: true,
            writeIntentPending: false,
            pendingPrivateCleanupTargetGroupId: nil,
            snapshotFingerprint: groupIdentity.fingerprint,
            migratedSnapshotFingerprint: nil
        ).write(to: privateDirectory)
        return ResolvedJournalContainer(
            kind: .appGroup,
            groupId: group.id,
            journalURL: groupJournal,
            isTestOverride: false
        )
    }

    private static func recoverPrePromotionMigration(
        marker: JournalContainerMarker,
        privateDirectory: URL,
        privateJournal: URL,
        group: JournalContainerEnvironment.AppGroup,
        groupJournal: URL
    ) throws -> ResolvedJournalContainer {
        let lock = try acquireExclusiveStoreLock(in: group.directory)
        defer { withExtendedLifetime(lock) {} }

        let lockedGroupProbe = try probeJournalPresence(at: groupJournal)
        let lockedPrivateProbe = try probeJournalPresence(at: privateJournal)
        guard lockedGroupProbe == .populated,
              lockedPrivateProbe == .populated,
              let groupIdentity = try verifiedSnapshotIdentity(at: groupJournal),
              let privateIdentity = try verifiedSnapshotIdentity(at: privateJournal),
              groupIdentity == privateIdentity,
              (marker.migratedSnapshotFingerprint == nil || marker.migratedSnapshotFingerprint == groupIdentity.fingerprint)
        else {
            throw JournalContainerHold.twoJournalsFound
        }

        // Promote App Group marker BEFORE retiring the private source.
        try JournalContainerMarker(
            containerKind: .appGroup,
            groupId: group.id,
            populated: true,
            writeIntentPending: false,
            pendingPrivateCleanupTargetGroupId: group.id,
            snapshotFingerprint: groupIdentity.fingerprint,
            migratedSnapshotFingerprint: groupIdentity.fingerprint
        ).write(to: privateDirectory)

        try removeJournalAndSidecars(at: privateJournal)
        try syncPath(privateDirectory)

        try JournalContainerMarker(
            containerKind: .appGroup,
            groupId: group.id,
            populated: true,
            writeIntentPending: false,
            pendingPrivateCleanupTargetGroupId: nil,
            snapshotFingerprint: groupIdentity.fingerprint,
            migratedSnapshotFingerprint: nil
        ).write(to: privateDirectory)

        return ResolvedJournalContainer(
            kind: .appGroup,
            groupId: group.id,
            journalURL: groupJournal,
            isTestOverride: false
        )
    }

    private static func migratePrivateJournalToAppGroup(
        from sourceURL: URL,
        to destinationURL: URL,
        groupId: String,
        privateDirectory: URL,
        expectedSourceFingerprint: String? = nil
    ) throws {
        let fm = FileManager.default
        let destDirectory = destinationURL.deletingLastPathComponent()
        let lock = try acquireExclusiveStoreLock(in: destDirectory)
        defer { withExtendedLifetime(lock) {} }

        // Recheck both locations under the exclusive lock before staging or replacement.
        let lockedSourceProbe = try probeJournalPresence(at: sourceURL)
        let lockedDestProbe = try probeJournalPresence(at: destinationURL)
        if lockedDestProbe.holdsDataOrUnreadable {
            throw JournalContainerHold.twoJournalsFound
        }
        guard lockedSourceProbe == .populated else {
            throw BiohackStoreError.journalCopyFailed("Source journal was no longer populated under exclusive lock.")
        }

        let tmpURL = destDirectory.appendingPathComponent(".\(destinationURL.lastPathComponent).migrating-\(UUID().uuidString).tmp")
        defer { try? fm.removeItem(at: tmpURL) }

        var srcConfig = GRDB.Configuration()
        srcConfig.busyMode = .timeout(5)
        srcConfig.observesSuspensionNotifications = false
        srcConfig.label = "goose_journal_container_migrate_src"
        let srcQueue = try DatabaseQueue(path: sourceURL.path, configuration: srcConfig)
        let sourceIdentity: SnapshotIdentity
        do {
            sourceIdentity = try srcQueue.writeWithoutTransaction { db in
                _ = try? Row.fetchOne(db, sql: "PRAGMA wal_checkpoint(PASSIVE)")
                let identity = try readSnapshotIdentity(db)
                try db.execute(sql: "VACUUM INTO ?", arguments: [tmpURL.path])
                return identity
            }
            try srcQueue.close()
        } catch {
            try? srcQueue.close()
            throw BiohackStoreError.keepingShut(error, path: sourceURL.path)
        }

        guard sourceIdentity.rowCounts.values.contains(where: { $0 > 0 }) else {
            throw BiohackStoreError.journalCopyFailed("Source journal had no rows during migration.")
        }
        if let expectedSourceFingerprint, sourceIdentity.fingerprint != expectedSourceFingerprint {
            throw JournalContainerHold.previousJournalUnreachable
        }

        // Phase A: Record intent with the exact migrated snapshot fingerprint BEFORE placing the destination copy.
        try JournalContainerMarker(
            containerKind: .private,
            groupId: nil,
            populated: true,
            writeIntentPending: false,
            pendingPrivateCleanupTargetGroupId: groupId,
            snapshotFingerprint: sourceIdentity.fingerprint,
            migratedSnapshotFingerprint: sourceIdentity.fingerprint
        ).write(to: privateDirectory)

        // Phase B: Verify temporary copy integrity, schema version, journal revision, row counts, and SHA-256 fingerprint.
        guard try verifySnapshot(at: tmpURL, matches: sourceIdentity) else {
            throw BiohackStoreError.journalCopyFailed("The migrated journal copy did not read back whole.")
        }

        copyProtectionAttributes(from: sourceURL, to: tmpURL)
        protectAccessibleAfterFirstUnlock(tmpURL)
        try syncPath(tmpURL)

        // Recheck destination immediately before replacement while still holding the exclusive lock.
        if (try probeJournalPresence(at: destinationURL)).holdsDataOrUnreadable {
            throw JournalContainerHold.twoJournalsFound
        }

        // Remove any 0-row empty SQLite placeholder and its sidecars at destination before atomic rename.
        try removeJournalAndSidecars(at: destinationURL)
        guard rename(tmpURL.path, destinationURL.path) == 0 else {
            throw BiohackStoreError.journalCopyFailed("Could not place migrated journal into shared storage.")
        }
        protectAccessibleAfterFirstUnlock(destinationURL)
        try syncPath(destDirectory)

        // Re-verify the placed destination file in its final path before updating the marker or touching the source.
        guard try verifySnapshot(at: destinationURL, matches: sourceIdentity) else {
            throw BiohackStoreError.journalCopyFailed("Placed shared journal failed post-move verification.")
        }

        copyKeptPreMigrationJournalsIfPresent(from: privateDirectory, to: destDirectory)

        // Phase C: Promote the `appGroup` marker as authoritative BEFORE deleting the private source file.
        try JournalContainerMarker(
            containerKind: .appGroup,
            groupId: groupId,
            populated: true,
            writeIntentPending: false,
            pendingPrivateCleanupTargetGroupId: groupId,
            snapshotFingerprint: sourceIdentity.fingerprint,
            migratedSnapshotFingerprint: sourceIdentity.fingerprint
        ).write(to: privateDirectory)

        try migrationInterruption?(.afterDestinationPromotedBeforePrivateDelete)

        // Recheck BOTH locations immediately before retiring the private source under the exclusive lock.
        guard try verifySnapshot(at: destinationURL, matches: sourceIdentity),
              try verifySnapshot(at: sourceURL, matches: sourceIdentity)
        else {
            throw JournalContainerHold.twoJournalsFound
        }

        // Phase D: Retire the private source file now that both destination journal and marker are verified and durable.
        try removeJournalAndSidecars(at: sourceURL)
        try syncPath(privateDirectory)

        try migrationInterruption?(.afterPrivateDeleteBeforeMarkerCleared)

        // Phase E: Clear cleanup pending now that private source retirement is durable.
        try JournalContainerMarker(
            containerKind: .appGroup,
            groupId: groupId,
            populated: true,
            writeIntentPending: false,
            pendingPrivateCleanupTargetGroupId: nil,
            snapshotFingerprint: sourceIdentity.fingerprint,
            migratedSnapshotFingerprint: nil
        ).write(to: privateDirectory)
    }

    static func verifiedSnapshotIdentity(at url: URL) throws -> SnapshotIdentity? {
        do {
            return try withReadOnlyDatabase(at: url, label: "goose_journal_container_verify") { queue in
                try queue.read { db in
                    let integrity = try String.fetchAll(db, sql: "PRAGMA integrity_check")
                    guard integrity.map({ $0.lowercased() }) == ["ok"] else { return nil }
                    return try readSnapshotIdentity(db)
                }
            }
        } catch let busy as BiohackStoreError where busy == .journalInUse {
            throw busy
        } catch {
            return nil
        }
    }

    private static func readSnapshotIdentity(_ db: Database) throws -> SnapshotIdentity {
        let userVersion = try Int.fetchOne(db, sql: "PRAGMA user_version") ?? 0
        let applicationId = try Int32.fetchOne(db, sql: "PRAGMA application_id") ?? 0
        var counts: [String: Int] = [:]
        var hasher = SHA256()
        hasher.update(data: Data("v1|uv=\(userVersion)|app=\(applicationId)\n".utf8))

        let tables = try String.fetchAll(
            db,
            sql: "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name ASC"
        )
        for table in tables {
            let infoRows = try Row.fetchAll(db, sql: "PRAGMA table_info(\(table.quotedDatabaseIdentifier))")
            let columns: [String] = infoRows.map { $0["name"] as String }
            let rows = try Row.fetchAll(db, sql: "SELECT * FROM \(table.quotedDatabaseIdentifier)")
            counts[table] = rows.count

            var encodedRows: [Data] = []
            encodedRows.reserveCapacity(rows.count)
            for row in rows {
                var rowData = Data()
                for column in columns {
                    let value: DatabaseValue = row[column]
                    switch value.storage {
                    case .null:
                        rowData.append(contentsOf: "N;".utf8)
                    case .int64(let integer):
                        rowData.append(contentsOf: "I\(integer);".utf8)
                    case .double(let number):
                        rowData.append(contentsOf: "D\(number.bitPattern);".utf8)
                    case .string(let text):
                        rowData.append(contentsOf: "S\(text.utf8.count):".utf8)
                        rowData.append(contentsOf: text.utf8)
                        rowData.append(contentsOf: ";".utf8)
                    case .blob(let bytes):
                        let b64 = bytes.base64EncodedString()
                        rowData.append(contentsOf: "B\(bytes.count):".utf8)
                        rowData.append(contentsOf: b64.utf8)
                        rowData.append(contentsOf: ";".utf8)
                    }
                }
                encodedRows.append(rowData)
            }
            encodedRows.sort { $0.lexicographicallyPrecedes($1) }

            hasher.update(data: Data("T:\(table)|C:\(columns.joined(separator: ","))|R:\(encodedRows.count)\n".utf8))
            for encoded in encodedRows {
                hasher.update(data: Data("L:\(encoded.count):".utf8))
                hasher.update(data: encoded)
                hasher.update(data: Data("\n".utf8))
            }
        }

        let digest = hasher.finalize().map { String(format: "%02x", $0) }.joined()
        return SnapshotIdentity(
            userVersion: userVersion,
            applicationId: applicationId,
            rowCounts: counts,
            fingerprint: digest
        )
    }

    private static func verifySnapshot(at url: URL, matches expected: SnapshotIdentity) throws -> Bool {
        try verifiedSnapshotIdentity(at: url) == expected
    }

    private static func acquireExclusiveStoreLock(in directory: URL) throws -> GooseStoreFileLock {
        for _ in 0..<40 {
            do {
                return try GooseStoreFileLock(directory: directory, exclusive: true)
            } catch let busy as POSIXError where [.EAGAIN, .EBUSY].contains(busy.code) {
                usleep(50_000)
            }
        }
        throw BiohackStoreError.journalInUse
    }

    private static func archiveSecondaryJournalIfPresent(at journalURL: URL, nowMs: Int64) throws {
        let fm = FileManager.default
        let mainSize = try fileSizeIfPresent(journalURL.path)
        let walSize = try fileSizeIfPresent(journalURL.path + "-wal")
        let shmSize = try fileSizeIfPresent(journalURL.path + "-shm")
        let rollbackSize = try fileSizeIfPresent(journalURL.path + "-journal")
        guard mainSize != nil || walSize != nil || shmSize != nil || rollbackSize != nil else { return }

        let folder = journalURL.deletingLastPathComponent()
        if mainSize == nil && walSize == nil && rollbackSize == nil {
            if shmSize != nil {
                try? fm.removeItem(atPath: journalURL.path + "-shm")
                try syncPath(folder)
            }
            return
        }
        let copiesDir = folder.appendingPathComponent(".goose-pre-migration", isDirectory: true)
        try fm.createDirectory(at: copiesDir, withIntermediateDirectories: true)
        let version = headerUserVersion(of: journalURL)
        let name = journalURL.lastPathComponent
        var stamp = max(1, nowMs)
        func targetBase() -> URL {
            copiesDir.appendingPathComponent("\(name)-\(JournalCopy.Kind.didNotOpen.rawValue)-v\(version)-\(stamp).sqlite")
        }
        while fm.fileExists(atPath: targetBase().path) { stamp &+= 1 }
        let keptBase = targetBase().path
        for suffix in ["-wal", "-journal", ""] where (try fileSizeIfPresent(journalURL.path + suffix)) != nil {
            try fm.moveItem(atPath: journalURL.path + suffix, toPath: keptBase + suffix)
            var archived = URL(fileURLWithPath: keptBase + suffix)
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try? archived.setResourceValues(values)
        }
        if fm.fileExists(atPath: journalURL.path + "-shm") {
            try? fm.removeItem(atPath: journalURL.path + "-shm")
        }
        try syncPath(copiesDir)
        try syncPath(folder)
    }

    private static func headerUserVersion(of file: URL) -> Int {
        guard let handle = FileHandle(forReadingAtPath: file.path) else { return 0 }
        defer { try? handle.close() }
        guard let head = try? handle.read(upToCount: 64), head.count == 64 else { return 0 }
        let magic = String(decoding: head.prefix(16), as: UTF8.self)
        guard magic == "SQLite format 3\0" else { return 0 }
        return [UInt8](head)[60..<64].reduce(0) { ($0 << 8) | Int($1) }
    }

    private static func copyKeptPreMigrationJournalsIfPresent(from sourceDir: URL, to destDir: URL) {
        let fm = FileManager.default
        let srcCopies = sourceDir.appendingPathComponent(".goose-pre-migration", isDirectory: true)
        guard fm.fileExists(atPath: srcCopies.path),
              let names = try? fm.contentsOfDirectory(atPath: srcCopies.path), !names.isEmpty else { return }
        let dstCopies = destDir.appendingPathComponent(".goose-pre-migration", isDirectory: true)
        try? fm.createDirectory(at: dstCopies, withIntermediateDirectories: true)
        for name in names {
            let dst = dstCopies.appendingPathComponent(name)
            if !fm.fileExists(atPath: dst.path) {
                try? fm.copyItem(at: srcCopies.appendingPathComponent(name), to: dst)
                var values = URLResourceValues()
                values.isExcludedFromBackup = true
                var excluded = dst
                try? excluded.setResourceValues(values)
            }
        }
    }

    private static func removeStaleMigrationTemps(in directory: URL, fileName: String) {
        let fm = FileManager.default
        let prefix = ".\(fileName).migrating-"
        guard let names = try? fm.contentsOfDirectory(atPath: directory.path) else { return }
        for name in names where name.hasPrefix(prefix) && name.hasSuffix(".tmp") {
            try? fm.removeItem(at: directory.appendingPathComponent(name))
        }
    }

    private static func removeJournalAndSidecars(at journalURL: URL) throws {
        let fm = FileManager.default
        for suffix in sidecarSuffixes + [""] {
            let target = journalURL.path + suffix
            if (try fileSizeIfPresent(target)) != nil {
                try fm.removeItem(atPath: target)
            }
        }
    }

    private static func fileSizeIfPresent(_ path: String) throws -> Int64? {
        var info = stat()
        guard lstat(path, &info) == 0 else {
            let code = errno
            if code == ENOENT { return nil }
            throw POSIXError(.init(rawValue: code) ?? .EIO)
        }
        return Int64(info.st_size)
    }

    private static func copyProtectionAttributes(from source: URL, to destination: URL) {
        guard let sourceAttrs = try? FileManager.default.attributesOfItem(atPath: source.path) else { return }
        var attrs: [FileAttributeKey: Any] = [:]
        if let perms = sourceAttrs[.posixPermissions] {
            attrs[.posixPermissions] = perms
        }
        if !attrs.isEmpty {
            try? FileManager.default.setAttributes(attrs, ofItemAtPath: destination.path)
        }
    }

    static func protectAccessibleAfterFirstUnlock(_ url: URL) {
        JournalContainerMarker.protectAccessibleAfterFirstUnlock(url)
    }

    static func syncPath(_ url: URL) throws {
        try JournalContainerMarker.syncPath(url)
    }
}

/// One step on a way out of a journal that does not open, as its card asks for it (`GooseStoreCoordinator.wayOut`).
enum JournalStep: Sendable {
    /// Try again, and go on once a backup is restored.
    case open
    case askWhatToSave
    /// What the user picked. Nothing is replaced by it.
    case check(URL)
    /// The same for a journal that Goose kept, by its path. The Backup page asks it, while the journal is open.
    case checkKept(String)
    /// The user said yes to the one that was checked last.
    case restore
    case cancel
}

/// What came of a `JournalStep`. Every word in it is the core's.
enum JournalOutcome: Sendable, Equatable {
    case opened
    case stillShut(JournalHold)
    case toSave(JournalFilesToSave)
    case offer(JournalRestoreOffer)
    case restored(JournalRestoreDone)
    /// One line under the choices.
    case said(String, isProblem: Bool)
}

extension GooseStoreCoordinator {
    static var journalFile: URL { WidgetSnapshot.storeDirectory().appendingPathComponent(biohackFileName) }

    nonisolated static func journalHold(for error: any Error) -> JournalHold? {
        if let reason = error as? JournalShutReason { return reason.hold }
        if let container = error as? JournalContainerHold { return container.hold }
        return (error as? BiohackStoreError)?.hold
    }

    nonisolated static func widgetShutError(for error: any Error) -> BiohackStoreError? {
        if let biohack = error as? BiohackStoreError { return biohack }
        if let reason = error as? JournalShutReason {
            switch reason {
            case .core(let biohack): return biohack
            case .container(let container): return .journalNotOpened(container.message)
            }
        }
        if let container = error as? JournalContainerHold {
            return .journalNotOpened(container.message)
        }
        return nil
    }

    /// The journals kept beside the one in use, and what cannot be read in that one, for the Backup page. It reads the folder, and the
    /// journal over a connection that cannot write, so it answers also while the journal is shut.
    nonisolated static func keptJournals(sample: GooseClock.Snapshot) async -> KeptJournals? {
        let path = journalFile.path, zone = PkZone.timeZone(sample.zone)
        let nowMs = sample.epochMillis
        guard let copies = try? SqliteBiohackStore.journalCopies(beside: path) else { return nil }
        let leftOut = try? await SqliteBiohackStore(readOnlyPath: path, zone: zone, clock: { nowMs / 1_000 }).leftOutRows()
        return KeptJournals(copies, beside: path, leftOut: leftOut ?? 0, zone: zone, nowMs: nowMs)
    }

    /// One step on a way out of a journal that does not open, or back to one that Goose kept. The journal's own store is never needed
    /// for it, and only trying again opens one. The strap's store is not touched, so nights and scores go on.
    func wayOut(_ step: JournalStep, paths: GooseArchiveRestore.Paths? = nil,
                onReplacement: @escaping @MainActor @Sendable () -> Void = {}) async -> JournalOutcome {
        let journal = paths?.journal ?? containerEnvironment?.activeJournalURL() ?? Self.journalFile
        let time = sessionClock.snapshot()
        let zone = PkZone.timeZone(time.zone), nowMs = time.epochMillis
        do {
            switch step {
            case .open:
                try await openJournal()
                return .opened
            case .askWhatToSave:
                return .toSave(try JournalFile.toSave(journal.path))
            case .check(let picked):
                let copy = FileManager.default.temporaryDirectory.appendingPathComponent("goose-journal-backup-\(UUID().uuidString)")
                defer { try? FileManager.default.removeItem(at: copy) }
                Self.copy(picked, to: copy)
                return .offer(try await JournalFile.checkBackup(copy.path, for: journal.path, zone: zone, nowMs: nowMs))
            case .checkKept(let path):
                return .offer(try await JournalFile.checkCopy(path, for: journal.path, zone: zone, nowMs: nowMs))
            case .restore:
                let writer = await admission.generation
                let wasShut = shutOrOpen != .opened
                // Every day with a meal, so that its doses are worked out again over the restored journal.
                let mealDays = try await self.mealDays()
                let env = paths == nil ? containerEnvironment : nil
                let done = try await whileNothingOpensTheJournal(in: journal.deletingLastPathComponent(),
                    expectedWriter: writer, onReplacement: onReplacement) {
                    // A restore of the whole app that was cut short goes back first, or the next open would do it over this one.
                    if let paths {
                        try GooseArchiveRestore.recover(paths)
                    } else if self.defaultJournal {
                        let whole = try GooseArchiveRestore.Paths.standard()
                        try GooseArchiveRestore.recover(whole)
                    }
                    let restored = try await JournalFile.restoreChecked(journal.path, mealDays: mealDays, zone: zone, nowMs: nowMs)
                    if let env {
                        try JournalContainerResolver.reconcileAfterExplicitRestore(in: env, nowMs: nowMs)
                    }
                    return restored
                }
                if !wasShut {
                    // The app went on, so what a start would do is done here, and the pages and the widget read again.
                    await settleMealDosesAtStart()
                    await revisions.committed()
                }
                return .restored(done)
            case .cancel:
                try JournalFile.discardChecked(journal.path)
                return shutOrOpen
            }
        } catch let refusal as JournalRestoreRefusal {
            return .said(refusal.description, isProblem: true)
        } catch is GooseWriterAdmission.Refusal {
            // The app changed to other data meanwhile, which says nothing about the file.
            if case .restore = step, shutOrOpen == .opened { return .said(GooseFormatter.stepDidNotWork, isProblem: true) }
            return shutOrOpen
        } catch let container as JournalContainerHold {
            return keepShut(container, path: journal.path).hold.map(JournalOutcome.stillShut) ?? shutOrOpen
        } catch let shut as BiohackStoreError where shut.hold != nil {
            // The core opened the journal, or tried to, and this is why it stays shut.
            return keepShut(shut, path: journal.path).hold.map(JournalOutcome.stillShut) ?? shutOrOpen
        } catch {
            // The step failed, which says nothing about the file. What the card says of the journal stands.
            CoreAnalysis.PassLog.append("biohack: a step on the way out of a shut journal failed: \(error)")
            return .said(GooseFormatter.stepDidNotWork, isProblem: true)
        }
    }

    /// The days that have a meal in the food log. A backup is not put in place over meals that cannot be read.
    private func mealDays() async throws -> [String] {
        do {
            return try await withStrapStore { whoop, _ in
                Array(Set(try await whoop.foodLogEntries(from: "0000-01-01", to: "9999-12-31").map(\.day))).sorted()
            }
        } catch {
            throw JournalRestoreRefusal.mealsNotRead
        }
    }

    /// A copy that was cut short goes to the core as it is. The core finds out why, a full phone among them.
    private nonisolated static func copy(_ picked: URL, to copy: URL) {
        let acquired = picked.startAccessingSecurityScopedResource()
        defer { if acquired { picked.stopAccessingSecurityScopedResource() } }
        var failure: NSError?
        NSFileCoordinator().coordinate(readingItemAt: picked, options: [], error: &failure) {
            try? FileManager.default.copyItem(at: $0, to: copy)
        }
    }

    /// The widget opens the journal for a moment at a time, and a dose it stores then must not go into a file that is moved aside.
    nonisolated static func widgetHeldOff(from directory: URL) async throws -> GooseStoreFileLock {
        for _ in 0..<50 {
            do { return try GooseStoreFileLock(directory: directory, exclusive: true) }
            catch let busy as POSIXError where busy.code == .EAGAIN { try await Task.sleep(for: .milliseconds(100)) }
        }
        throw BiohackStoreError.journalInUse
    }
}
